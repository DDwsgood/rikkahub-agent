package me.rerere.rikkahub.data.telegram

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

/**
 * Telegram chat kind as reported by the Bot API (`chat.type`). Missing/unknown values are
 * deliberately represented by [UNKNOWN] so authorization fails closed for malformed updates.
 */
enum class TelegramChatType {
    PRIVATE,
    GROUP,
    SUPERGROUP,
    CHANNEL,
    UNKNOWN,
}

internal fun parseTelegramChatType(raw: String?): TelegramChatType = when (raw?.trim()?.lowercase()) {
    "private" -> TelegramChatType.PRIVATE
    "group" -> TelegramChatType.GROUP
    "supergroup" -> TelegramChatType.SUPERGROUP
    "channel" -> TelegramChatType.CHANNEL
    else -> TelegramChatType.UNKNOWN
}

/**
 * Pure inbound authorization decision.
 *
 * - Private chats keep the existing sender/chat matching behaviour: either the sender's
 *   user id or the private chat id may appear in the whitelist.
 * - Groups/supergroups require the sender's user id to be whitelisted. Having only the
 *   group chat id in the whitelist must never authorize arbitrary group members to trigger
 *   commands, switch global models, or approve tools.
 * - Channels and unknown chat types are denied by default.
 * - An empty whitelist allows nobody.
 */
internal fun isTelegramAuthorized(
    chatType: TelegramChatType,
    chatId: Long,
    senderId: Long?,
    whitelist: Set<Long>,
): Boolean {
    if (whitelist.isEmpty()) return false
    val sender = senderId ?: return false
    return when (chatType) {
        TelegramChatType.PRIVATE -> sender in whitelist || chatId in whitelist
        TelegramChatType.GROUP, TelegramChatType.SUPERGROUP -> sender in whitelist
        TelegramChatType.CHANNEL, TelegramChatType.UNKNOWN -> false
    }
}

/** String overload for callers holding the raw Bot API `chat.type` value. */
internal fun isTelegramAuthorized(
    chatType: String?,
    chatId: Long,
    senderId: Long?,
    whitelist: Set<Long>,
): Boolean = isTelegramAuthorized(parseTelegramChatType(chatType), chatId, senderId, whitelist)

/** Live config + actor authorization. `enabled` and a non-blank token are both required. */
internal fun isTelegramActorAuthorized(
    cfg: TelegramBotConfig?,
    chatType: TelegramChatType,
    chatId: Long,
    senderId: Long?,
): Boolean = cfg != null &&
    cfg.isUsable &&
    isTelegramAuthorized(chatType, chatId, senderId, cfg.whitelist)

/**
 * Per-chat authorization generation tracker. The watcher bumps a chat's generation when its
 * whitelist access is revoked or the bot is disabled; handlers capture the generation they
 * started with and must revalidate both the generation and the live DataStore config before
 * every side effect (command dispatch, mapping upsert, message send, approval card, reply).
 *
 * Pure JVM class (no Android dependencies) so stale-snapshot/revocation behaviour is unit
 * testable with a fake config provider/flow.
 */
internal class TelegramAuthGate(
    private val configProvider: suspend () -> TelegramBotConfig,
) {
    private val generations = ConcurrentHashMap<Long, AtomicLong>()

    fun generationFor(chatId: Long): Long = generations[chatId]?.get() ?: 0L

    fun bumpGeneration(chatId: Long) {
        generations.computeIfAbsent(chatId) { AtomicLong(0) }.incrementAndGet()
    }

    /**
     * Re-read the live persisted config and authorize the actor. Returns null on read error,
     * disabled/blank-token config, stale generation, or unauthorized actor.
     */
    suspend fun currentAuthorizedConfig(
        chatType: TelegramChatType,
        chatId: Long,
        senderId: Long?,
        expectedGeneration: Long? = null,
    ): TelegramBotConfig? {
        if (expectedGeneration != null && generationFor(chatId) != expectedGeneration) return null
        val cfg = try {
            configProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        if (!isTelegramActorAuthorized(cfg, chatType, chatId, senderId)) return null
        if (expectedGeneration != null && generationFor(chatId) != expectedGeneration) return null
        return cfg
    }

    /**
     * Run [mutation] only when the actor is still authorized under the live config and the
     * expected generation still matches. Used for Telegram conversation/mapping creation so a
     * revoked chat cannot have its mapping resurrected by an in-flight old handler.
     */
    suspend fun authorizeAndMutate(
        chatType: TelegramChatType,
        chatId: Long,
        senderId: Long?,
        expectedGeneration: Long? = null,
        mutation: suspend () -> Unit,
    ): Boolean {
        if (currentAuthorizedConfig(chatType, chatId, senderId, expectedGeneration) == null) return false
        if (expectedGeneration != null && generationFor(chatId) != expectedGeneration) return false
        mutation()
        return true
    }
}

/** Telegram bot-configuration tools: per-call approval only, never Always Allow / auto-review. */
internal val TELEGRAM_CONFIG_TOOL_NAMES: Set<String> = setOf(
    "telegram_set_token",
    "telegram_enable",
    "telegram_disable",
    "telegram_add_whitelist",
    "telegram_remove_whitelist",
    "telegram_set_default_chat",
    "telegram_set_assistant",
    "telegram_set_commands",
    "telegram_delete_commands",
)

internal fun isTelegramConfigTool(toolName: String): Boolean = toolName in TELEGRAM_CONFIG_TOOL_NAMES

/** Inline-keyboard approval scopes, mirroring TelegramKeyboards callback discriminators. */
enum class TelegramApprovalScopeChoice {
    ONCE,
    CONVERSATION,
    ALWAYS,
    DENY,
}

/**
 * Conversation-wide and global Always-Allow grants are only allowed in private chats.
 * Once/Deny remain available to any authorized actor (including whitelisted group members).
 */
internal fun isTelegramApprovalScopeAllowed(
    chatType: TelegramChatType,
    scope: TelegramApprovalScopeChoice,
): Boolean = when (scope) {
    TelegramApprovalScopeChoice.ONCE, TelegramApprovalScopeChoice.DENY -> true
    TelegramApprovalScopeChoice.CONVERSATION, TelegramApprovalScopeChoice.ALWAYS ->
        chatType == TelegramChatType.PRIVATE
}

/**
 * Telegram configuration tools can only be approved in a private chat; otherwise a group
 * approval card could expose sensitive arguments (e.g. bot token) or let a group chat mutate
 * the bot's global configuration.
 */
internal fun isTelegramToolApprovalAllowed(
    chatType: TelegramChatType,
    toolName: String,
): Boolean = chatType == TelegramChatType.PRIVATE || !isTelegramConfigTool(toolName)

/**
 * Outbound destinations are restricted to the current whitelist or the configured default
 * chat. The default chat is kept as an explicitly configured destination for cron/status
 * style outbound calls (notification forwarding further requires it to be whitelisted).
 */
internal fun isTelegramOutboundChatAllowed(cfg: TelegramBotConfig, chatId: Long): Boolean =
    chatId == cfg.defaultChatId || chatId in cfg.whitelist

/**
 * Notification forwarding policy: the bot must be usable (enabled + non-blank token), the
 * source package must be whitelisted for forwarding, and the default chat must still be in
 * the Telegram whitelist. Returns the target chat id or null when forwarding is denied.
 */
internal fun resolveTelegramNotificationForwardChatId(
    tg: TelegramBotConfig?,
    packageName: String,
    packageWhitelist: Set<String>,
): Long? {
    if (tg == null || !tg.isUsable) return null
    if (packageName !in packageWhitelist) return null
    val chatId = tg.defaultChatId ?: return null
    if (chatId !in tg.whitelist) return null
    return chatId
}

/**
 * Controlled local roots allowed for Telegram outbound media. Reuses the same canonical
 * allowlist strategy as artifact delivery (task artifacts, chat files, uploads, agent
 * workspace, and app-private cache). Arbitrary local paths (e.g. /sdcard photos, app
 * databases) are intentionally excluded.
 */
internal fun telegramOutboundMediaRoots(filesDir: File, cacheDir: File): List<File> = listOf(
    File(filesDir, "task_artifacts"),
    File(filesDir, "chat_files"),
    File(filesDir, "upload"),
    File(filesDir, "workspace"),
    File(filesDir, "workspaces"),
    cacheDir,
)

/**
 * Whitelist-change revocation decision for maps/calls tracked per chat.
 *
 * Private chats (positive chat ids in Telegram) are revoked when removed from the whitelist.
 * Group/supergroup chat ids are negative; group access is controlled by sender whitelisting,
 * so a mapping is only dropped when the whitelist becomes empty (no sender can use the group
 * anymore). An active turn is invalidated whenever its last authorized sender disappears.
 */
internal fun isTelegramChatRevokedOnWhitelistChange(
    chatId: Long,
    whitelist: Set<Long>,
    activeSenderIds: Set<Long>,
): Boolean {
    if (whitelist.isEmpty()) return true
    if (activeSenderIds.any { it !in whitelist }) return true
    return chatId >= 0 && chatId !in whitelist
}

internal fun isTelegramChatRevokedOnWhitelistChange(
    chatId: Long,
    whitelist: Set<Long>,
    lastAuthorizedSenderId: Long?,
): Boolean = isTelegramChatRevokedOnWhitelistChange(
    chatId = chatId,
    whitelist = whitelist,
    activeSenderIds = lastAuthorizedSenderId?.let { setOf(it) } ?: emptySet(),
)

internal fun shouldDeleteTelegramMappingOnWhitelistChange(
    chatId: Long,
    whitelist: Set<Long>,
): Boolean {
    if (whitelist.isEmpty()) return true
    // Telegram group/supergroup chat ids are negative; their mappings are keyed by group
    // chat while authorization is sender-based. Only private chats are revoked by chat id.
    return chatId >= 0 && chatId !in whitelist
}

/**
 * Tracks the set of whitelisted senders observed in each chat. Group/supergroup chats can
 * legitimately have multiple whitelisted senders; a single last-sender slot would miss a
 * revocation of an earlier active sender after another sender sent a message.
 */
internal class TelegramActiveSenderTracker {
    private val sendersByChat = ConcurrentHashMap<Long, MutableSet<Long>>()

    fun record(chatId: Long, senderId: Long?) {
        if (senderId == null) return
        sendersByChat.computeIfAbsent(chatId) {
            java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        }.add(senderId)
    }

    fun sendersFor(chatId: Long): Set<Long> = sendersByChat[chatId]?.toSet() ?: emptySet()

    fun chatIds(): Set<Long> = sendersByChat.keys.toSet()

    fun clearChat(chatId: Long) {
        sendersByChat.remove(chatId)
    }

    fun clearAll() {
        sendersByChat.clear()
    }

    /** Removes senders no longer in [whitelist]; returns the removed sender ids. */
    fun pruneToWhitelist(chatId: Long, whitelist: Set<Long>): Set<Long> {
        val senders = sendersByChat[chatId] ?: return emptySet()
        val removed = senders.filter { it !in whitelist }.toSet()
        if (removed.isNotEmpty()) {
            senders.removeAll(removed)
            if (senders.isEmpty()) sendersByChat.remove(chatId, senders)
        }
        return removed
    }
}

/** Chat ids whose mapping/active turn is revoked by the latest whitelist snapshot. */
internal fun planTelegramWhitelistRevocations(
    candidateChats: Collection<Long>,
    whitelist: Set<Long>,
    activeSenderIdsForChat: (Long) -> Set<Long>,
): Set<Long> = candidateChats
    .asSequence()
    .distinct()
    .filter { chatId ->
        isTelegramChatRevokedOnWhitelistChange(
            chatId = chatId,
            whitelist = whitelist,
            activeSenderIds = activeSenderIdsForChat(chatId),
        )
    }
    .toSet()

/**
 * Live authorization for Telegram screenshot streaming. Requires a usable config (enabled +
 * non-blank token) and a whitelisted destination: private chat id in the whitelist, or for a
 * group/supergroup at least one currently recorded active sender in the whitelist (group chat
 * id alone never authorizes group streaming).
 */
internal fun isTelegramScreenStreamChatAuthorized(
    cfg: TelegramBotConfig?,
    chatId: Long,
    activeSenderIds: Set<Long>,
): Boolean {
    if (cfg == null || !cfg.isUsable) return false
    if (chatId == 0L) return false
    return if (chatId > 0) {
        chatId in cfg.whitelist
    } else {
        activeSenderIds.any { it in cfg.whitelist }
    }
}
