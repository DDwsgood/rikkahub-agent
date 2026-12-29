package me.rerere.rikkahub.data.telegram

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.telegramDataStore by preferencesDataStore(name = "telegram_bot")

// Top-level (not class members) so TelegramProxyConfigTest can round-trip a hand-built
// Preferences map directly — TelegramBotPreferences also has an internal DataStore<Preferences>
// constructor seam for JVM tests, avoiding any Android Context/Robolectric dependency.
private val K_PROXY_ENABLED = booleanPreferencesKey("proxy_enabled")
private val K_PROXY_TYPE = stringPreferencesKey("proxy_type")
private val K_PROXY_HOST = stringPreferencesKey("proxy_host")
private val K_PROXY_PORT = intPreferencesKey("proxy_port")
private val K_PROXY_USERNAME = stringPreferencesKey("proxy_username")
private val K_PROXY_PASSWORD = stringPreferencesKey("proxy_password")

internal fun readTelegramProxyConfig(p: Preferences): TelegramBotConfig =
    TelegramBotConfig(
        // proxyEnabled defaults false, so absence must read as false — p[K] == true.
        proxyEnabled = p[K_PROXY_ENABLED] == true,
        proxyType = p[K_PROXY_TYPE] ?: "SOCKS5",
        proxyHost = p[K_PROXY_HOST].orEmpty(),
        proxyPort = p[K_PROXY_PORT] ?: 0,
        proxyUsername = p[K_PROXY_USERNAME].orEmpty(),
        proxyPassword = p[K_PROXY_PASSWORD].orEmpty(),
    )

internal fun writeTelegramProxyConfig(p: MutablePreferences, cfg: TelegramBotConfig) {
    p[K_PROXY_ENABLED] = cfg.proxyEnabled
    p[K_PROXY_TYPE] = cfg.proxyType
    p[K_PROXY_HOST] = cfg.proxyHost
    p[K_PROXY_PORT] = cfg.proxyPort
    p[K_PROXY_USERNAME] = cfg.proxyUsername
    p[K_PROXY_PASSWORD] = cfg.proxyPassword
}

/** Snapshot of long-poll progress resolved against the current token. */
internal data class TelegramPollResumeState(
    val offset: Long,
    val recentUpdateIds: List<Long>,
    val tokenFingerprint: String?,
)

class TelegramBotPreferences internal constructor(
    private val store: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.telegramDataStore)

    private val K_TOKEN = stringPreferencesKey("token")
    private val K_ENABLED = booleanPreferencesKey("enabled")
    private val K_DEFAULT_CHAT_ID = longPreferencesKey("default_chat_id")
    private val K_WHITELIST = stringPreferencesKey("whitelist")
    private val K_ASSISTANT_ID = stringPreferencesKey("assistant_id")
    private val K_CUSTOM_COMMANDS = stringPreferencesKey("custom_commands")
    private val K_STREAM_SCREENSHOTS = booleanPreferencesKey("stream_screenshots")
    // Long-poll update_id offset survives process death. Without this, an OEM kill
    // followed by a restart would re-process up to 24 h of cached updates (Telegram
    // retains unconfirmed updates server-side) — the user would see the bot replying
    // to messages from yesterday on every cold start. Kept out of TelegramBotConfig
    // because it's runtime state, not user-facing configuration.
    private val K_LAST_OFFSET = longPreferencesKey("last_offset")
    // SHA-256 fingerprint of the token that K_LAST_OFFSET belongs to. update_id is a
    // per-bot monotonically increasing value; reusing bot A's offset after switching to
    // bot B makes bot B silently ignore its own low-numbered updates.
    private val K_LAST_OFFSET_TOKEN_HASH = stringPreferencesKey("last_offset_token_hash")
    // Bounded ring of recently processed update_ids (oldest -> newest, comma-separated),
    // persisted atomically with the offset to suppress duplicate dispatch after crashes,
    // restarts, or poll-loop stall recycles.
    private val K_RECENT_UPDATE_IDS = stringPreferencesKey("recent_update_ids")

    val flow = store.data.map { p -> readConfig(p) }

    suspend fun current(): TelegramBotConfig = flow.first()

    internal suspend fun disableIfCurrent(expectedToken: String): Boolean {
        var disabled = false
        store.edit { p ->
            if (p[K_TOKEN] == expectedToken && p[K_ENABLED] == true) {
                p[K_ENABLED] = false
                disabled = true
            }
        }
        return disabled
    }

    suspend fun update(fn: (TelegramBotConfig) -> TelegramBotConfig) {
        store.edit { p ->
            val cur = readConfig(p)
            val next = fn(cur)
            p[K_TOKEN] = next.token
            p[K_ENABLED] = next.enabled
            if (next.defaultChatId != null) p[K_DEFAULT_CHAT_ID] = next.defaultChatId
            else p.remove(K_DEFAULT_CHAT_ID)
            p[K_WHITELIST] = next.whitelist.sorted().joinToString(",")
            if (next.assistantId != null) p[K_ASSISTANT_ID] = next.assistantId
            else p.remove(K_ASSISTANT_ID)
            if (next.customCommands.isNotEmpty()) {
                p[K_CUSTOM_COMMANDS] = serializeCustomCommands(next.customCommands)
            } else p.remove(K_CUSTOM_COMMANDS)
            p[K_STREAM_SCREENSHOTS] = next.streamScreenshots
            writeTelegramProxyConfig(p, next)
            if (next.token != cur.token) {
                resetPollStateForToken(p, next.token)
            }
        }
    }

    /**
     * Atomically replace the token and clear all poll progress bound to the old token.
     * Used by telegram_set_token only after the new token has passed getMe verification.
     * Other config (whitelist/proxy/commands/etc.) is preserved.
     */
    suspend fun setTokenAndResetPollState(token: String) {
        store.edit { p ->
            p[K_TOKEN] = token
            resetPollStateForToken(p, token)
        }
    }

    private fun resetPollStateForToken(p: MutablePreferences, token: String) {
        val fp = telegramTokenFingerprint(token)
        if (fp != null) p[K_LAST_OFFSET_TOKEN_HASH] = fp
        else p.remove(K_LAST_OFFSET_TOKEN_HASH)
        p[K_LAST_OFFSET] = 0L
        p.remove(K_RECENT_UPDATE_IDS)
    }

    private fun readConfig(p: Preferences): TelegramBotConfig {
        val proxy = readTelegramProxyConfig(p)
        return TelegramBotConfig(
            token = p[K_TOKEN].orEmpty(),
            enabled = p[K_ENABLED] == true,
            defaultChatId = p[K_DEFAULT_CHAT_ID],
            whitelist = parseWhitelist(p[K_WHITELIST].orEmpty()),
            assistantId = p[K_ASSISTANT_ID],
            customCommands = parseCustomCommands(p[K_CUSTOM_COMMANDS].orEmpty()),
            // Default to true — preference key absent on first launch means "stream on",
            // matching the default in TelegramBotConfig.
            streamScreenshots = p[K_STREAM_SCREENSHOTS] != false,
            proxyEnabled = proxy.proxyEnabled,
            proxyType = proxy.proxyType,
            proxyHost = proxy.proxyHost,
            proxyPort = proxy.proxyPort,
            proxyUsername = proxy.proxyUsername,
            proxyPassword = proxy.proxyPassword,
        )
    }

    /**
     * Resolve persisted poll progress for the current token and repair legacy/mismatched
     * metadata:
     *  - legacy rows without a fingerprint bind the current token's fingerprint while
     *    keeping the old offset (upgrade does not lose progress);
     *  - a token mismatch resets offset to 0 and clears the recent-update-id ring;
     *  - blank token always resolves to offset 0 / empty recent IDs.
     */
    internal suspend fun pollResumeState(): TelegramPollResumeState {
        val snapshot = store.data.first()
        val token = snapshot[K_TOKEN].orEmpty()
        val currentFp = telegramTokenFingerprint(token)
        val storedOffset = snapshot[K_LAST_OFFSET] ?: 0L
        val storedFp = snapshot[K_LAST_OFFSET_TOKEN_HASH]
        val offset = resolveResumedOffset(storedOffset, storedFp, token)
        val bindingMatches = currentFp != null && storedFp == currentFp
        val recent = if (bindingMatches) {
            parseRecentUpdateIds(snapshot[K_RECENT_UPDATE_IDS])
        } else {
            emptyList()
        }

        if (currentFp != null && storedFp != currentFp) {
            store.edit { p ->
                val freshFp = telegramTokenFingerprint(p[K_TOKEN].orEmpty())
                if (freshFp != currentFp) return@edit
                if (p[K_LAST_OFFSET_TOKEN_HASH].isNullOrBlank()) {
                    // Legacy upgrade: bind the current token but keep the already stored
                    // offset so the user doesn't replay unconfirmed updates.
                    p[K_LAST_OFFSET_TOKEN_HASH] = currentFp
                    val stored = p[K_LAST_OFFSET] ?: 0L
                    if (stored < 0L) p[K_LAST_OFFSET] = 0L
                    p.remove(K_RECENT_UPDATE_IDS)
                } else {
                    // Token changed outside the normal update path (or stale metadata):
                    // never carry another bot's offset/dedup ring forward.
                    p[K_LAST_OFFSET_TOKEN_HASH] = currentFp
                    p[K_LAST_OFFSET] = 0L
                    p.remove(K_RECENT_UPDATE_IDS)
                }
            }
        }

        return TelegramPollResumeState(
            offset = offset,
            recentUpdateIds = recent,
            tokenFingerprint = currentFp,
        )
    }

    /** Last update_id confirmed to Telegram, bound to the current token fingerprint. */
    suspend fun lastOffset(): Long = pollResumeState().offset

    /**
     * Atomically advance offset + recent-update-id ring, but only if the stored token still
     * matches [expectedTokenFingerprint]. Guards against a stale poll batch (for bot A)
     * overwriting progress after the user replaced the token with bot B.
     */
    internal suspend fun commitPollProgress(
        expectedTokenFingerprint: String,
        offset: Long,
        recentUpdateIds: Collection<Long>,
    ): Boolean {
        var committed = false
        store.edit { p ->
            val currentFp = telegramTokenFingerprint(p[K_TOKEN].orEmpty())
            if (currentFp == null || currentFp != expectedTokenFingerprint) {
                committed = false
                return@edit
            }
            p[K_LAST_OFFSET] = offset.coerceAtLeast(0L)
            p[K_LAST_OFFSET_TOKEN_HASH] = currentFp
            val serialized = serializeRecentUpdateIds(recentUpdateIds)
            if (serialized.isEmpty()) p.remove(K_RECENT_UPDATE_IDS)
            else p[K_RECENT_UPDATE_IDS] = serialized
            committed = true
        }
        return committed
    }

    /** Explicit reset for runtime token change detected by the poll loop. */
    internal suspend fun resetPollProgress() {
        store.edit { p ->
            resetPollStateForToken(p, p[K_TOKEN].orEmpty())
        }
    }

    /**
     * Persist after every successful getUpdates cycle. Binds the current token fingerprint
     * so legacy/plain callers stay compatible; pollLoop uses [commitPollProgress] to also
     * persist the recent-update-id dedup ring in the same atomic DataStore edit.
     */
    suspend fun setLastOffset(offset: Long) {
        store.edit { p ->
            val fp = telegramTokenFingerprint(p[K_TOKEN].orEmpty())
            if (fp == null) {
                p[K_LAST_OFFSET] = 0L
                p.remove(K_LAST_OFFSET_TOKEN_HASH)
                p.remove(K_RECENT_UPDATE_IDS)
                return@edit
            }
            val previousFp = p[K_LAST_OFFSET_TOKEN_HASH]
            p[K_LAST_OFFSET] = offset.coerceAtLeast(0L)
            p[K_LAST_OFFSET_TOKEN_HASH] = fp
            if (previousFp != fp) p.remove(K_RECENT_UPDATE_IDS)
        }
    }

    private fun parseWhitelist(s: String): Set<Long> =
        s.split(",").mapNotNull { it.trim().toLongOrNull() }.toSet()

    /** "name|description\nname|description" → list of pairs. Empty input → empty list. */
    private fun parseCustomCommands(s: String): List<Pair<String, String>> {
        if (s.isBlank()) return emptyList()
        return s.split("\n").mapNotNull { line ->
            val idx = line.indexOf('|')
            if (idx <= 0 || idx == line.lastIndex) null
            else line.substring(0, idx) to line.substring(idx + 1)
        }
    }

    private fun serializeCustomCommands(list: List<Pair<String, String>>): String =
        list.joinToString("\n") { "${it.first}|${it.second}" }
}
