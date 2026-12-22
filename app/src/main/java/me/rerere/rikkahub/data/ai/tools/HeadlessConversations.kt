package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val TAG = "HeadlessConversations"
private const val PREFS_NAME = "headless_conversations"
private const val PREFS_KEY = "active_ids"
private const val PREFS_KEY_AUTO_APPROVE = "auto_approve_ids"
private const val PREFS_KEY_BROWSER_TOKENS = "browser_tokens"
private const val LEGACY_BROWSER_TOKEN = "legacy"

/**
 * Process-scoped registry of conversation ids that run "headless" — i.e. with no
 * in-app chat UI a user can tap into. Two related-but-distinct concepts live here:
 *
 *  1. **Browser-headless routing** (`isHeadless`) — should browser tools run via
 *     `HeadlessBrowserSessionPool` (no visible Activity) instead of launching the
 *     in-app `BrowserActivity`? Also gates the fast-path router skip in `ChatService`,
 *     and the sub-agent recursion guard. Set via `mark()` or `markBrowserHeadless()`.
 *
 *  2. **Auto-approval** (`shouldAutoApprove`) — should side-effecting tools
 *     (termux_run_command, ssh_exec, …) skip the user-approval gate? True only when
 *     the caller has NO approval channel at all (cron / sub-agent / workflow /
 *     skill-tester / external-automation). Set via `mark()` only.
 *
 * The Telegram bot is a deliberate split: it IS browser-headless (the user's phone
 * shouldn't get a popup whenever the LLM browses something), but it is NOT
 * auto-approval — the bot has an inline-keyboard approval flow in TelegramBotService
 * that prompts the user to approve each side-effecting tool. Without the split,
 * marking the bot conv as `mark()` (the original code) silently bypassed the
 * inline-keyboard flow because `isToolAutoApproved` was true via `isHeadless`,
 * and tools auto-fired without ever entering Pending state.
 *
 * The HARDLINE floor still applies to BOTH paths. `HardlineCommandGuard.checkTool`
 * runs BEFORE the auto-approval lookup in `GenerationHandler`, so a cron job's
 * `rm -rf /` is still blocked at the floor regardless of headless mode.
 *
 * Persistence: both sets are written to SharedPreferences so that if the process
 * is killed between mark() and unmark(), the IDs survive. On first call to
 * init(context), the prefs are read back. The startup sweep in RikkaHubApp clears
 * any orphan conversations left by killed workers.
 */
@OptIn(ExperimentalUuidApi::class)
object HeadlessConversations {

    /**
     * Guards every mutation and the SharedPreferences snapshot write. Without one lock around
     * both, two concurrent mark/unmark calls can snapshot partially-updated sets and the later
     * `apply()` can overwrite the other caller's state (lost update after process kill).
     */
    private val lock = Any()
    private val ids: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    private val autoApproveIds: MutableSet<Uuid> = ConcurrentHashMap.newKeySet()
    /** Reference-counted browser-headless owners: conversationId -> set of turn tokens. */
    private val browserTokens: ConcurrentHashMap<Uuid, MutableSet<String>> = ConcurrentHashMap()
    /** Monotonic epochs making mark()/acquireBrowserHeadless() occurrences distinguishable. */
    private val markEpochs: MutableMap<Uuid, Long> = mutableMapOf()
    private val tokenEpochs: MutableMap<Uuid, MutableMap<String, Long>> = mutableMapOf()
    /**
     * Occurrences loaded from SharedPreferences at process startup. Only these prior-process
     * orphans may be swept by RikkaHubApp; marks/tokens acquired by THIS process (even for the
     * same conversation id or token string) are never treated as sweep candidates.
     */
    private val restoredMarkEpochs: MutableMap<Uuid, Long> = mutableMapOf()
    private val restoredTokenEpochs: MutableMap<Uuid, MutableMap<String, Long>> = mutableMapOf()
    private var nextEpoch = 0L
    @Volatile private var prefs: SharedPreferences? = null

    /**
     * State captured by [snapshot] and consumed by [remove]. Marks and tokens carry the epoch
     * they had at snapshot time so cleanup never deletes an occurrence added afterwards.
     */
    @OptIn(ExperimentalUuidApi::class)
    data class Snapshot internal constructor(
        internal val markEpochs: Map<Uuid, Long>,
        internal val tokenEpochs: Map<Uuid, Map<String, Long>>,
    ) {
        val activeIds: Set<Uuid> get() = markEpochs.keys + tokenEpochs.keys
    }

    /**
     * Must be called once during app startup (before any worker fires) to restore
     * any IDs that were persisted before a process kill. Safe to call multiple times.
     */
    fun init(context: Context) {
        synchronized(lock) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs = p
            p.getString(PREFS_KEY, null)?.split(',')?.forEach { raw ->
                if (raw.isNotBlank()) {
                    runCatching {
                        restoreMarkLocked(Uuid.parse(raw.trim()))
                    }.onFailure { Log.w(TAG, "init: could not parse stored UUID '$raw'") }
                }
            }
            p.getString(PREFS_KEY_AUTO_APPROVE, null)?.split(',')?.forEach { raw ->
                if (raw.isNotBlank()) {
                    runCatching { autoApproveIds.add(Uuid.parse(raw.trim())) }
                        .onFailure { Log.w(TAG, "init: could not parse stored auto-approve UUID '$raw'") }
                }
            }
            p.getString(PREFS_KEY_BROWSER_TOKENS, null)?.split(';')?.forEach { entry ->
                val parts = entry.split('|', limit = 2)
                if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                    runCatching {
                        restoreBrowserTokenLocked(Uuid.parse(parts[0].trim()), parts[1])
                    }.onFailure { Log.w(TAG, "init: could not parse stored browser token '$entry'") }
                }
            }
            Log.d(TAG, "init: restored ${ids.size} headless IDs + ${autoApproveIds.size} auto-approve IDs + ${browserTokens.size} tokenized browser-headless conversations from prefs")
        }
    }

    /**
     * Test seam mirroring the SharedPreferences restore in [init] without requiring an Android
     * Context. Restored occurrences are recorded as prior-process ownership so
     * [priorProcessSnapshot] / [isUnchangedSince] can distinguish them from new current-process
     * marks and tokens.
     */
    internal fun restorePersistedStateForTest(
        persistedIds: Set<Uuid>,
        persistedAutoApproveIds: Set<Uuid> = persistedIds,
        persistedBrowserTokens: Map<Uuid, Set<String>> = emptyMap(),
    ) {
        synchronized(lock) {
            persistedIds.forEach { restoreMarkLocked(it) }
            autoApproveIds.addAll(persistedAutoApproveIds)
            persistedBrowserTokens.forEach { (conv, tokens) ->
                tokens.forEach { restoreBrowserTokenLocked(conv, it) }
            }
        }
    }

    /** Caller must hold [lock]. Only records IDs that were not already marked by this process. */
    private fun restoreMarkLocked(id: Uuid) {
        if (ids.add(id)) {
            val epoch = ++nextEpoch
            markEpochs[id] = epoch
            restoredMarkEpochs[id] = epoch
        }
    }

    /** Caller must hold [lock]. Only records tokens that were not already acquired by this process. */
    private fun restoreBrowserTokenLocked(conv: Uuid, token: String) {
        val alreadyPresent = browserTokens[conv]?.contains(token) == true
        browserTokens.compute(conv) { _, existing ->
            (existing ?: ConcurrentHashMap.newKeySet()).also { it.add(token) }
        }
        val epochs = tokenEpochs.getOrPut(conv) { mutableMapOf() }
        if (!alreadyPresent) {
            val epoch = epochs[token] ?: (++nextEpoch).also { epochs[token] = it }
            restoredTokenEpochs.getOrPut(conv) { mutableMapOf() }[token] = epoch
        }
    }

    /**
     * Mark FULLY headless: no in-app UI AND no other approval channel. Tools
     * auto-approve. Use for cron / sub-agent / workflow / skill-tester /
     * external-automation flows.
     */
    fun mark(conversationId: Uuid) {
        synchronized(lock) {
            ids.add(conversationId)
            autoApproveIds.add(conversationId)
            markEpochs[conversationId] = ++nextEpoch
            restoredMarkEpochs.remove(conversationId)
            persistIdsLocked()
        }
    }

    /**
     * Mark BROWSER-headless only: the conversation has no in-app UI (so browser
     * tools should run pool-headless and the fast-path router should be skipped),
     * but the caller has its OWN approval channel and tools must still go through
     * the per-tool approval gate. Use for the Telegram bot, which prompts the
     * user via inline keyboards.
     */
    fun markBrowserHeadless(conversationId: Uuid) {
        acquireBrowserHeadless(conversationId, LEGACY_BROWSER_TOKEN)
    }

    /**
     * Token-scoped browser-headless mark for shared conversations (notably
     * MAIN_BOT_CONVERSATION_ID used concurrently by phone + one or more Telegram turns).
     * Each owner acquires its own token and only releases that token; the conversation stays
     * browser-headless until the final owner releases it.
     */
    fun acquireBrowserHeadless(conversationId: Uuid, token: String) {
        val normalized = token.ifBlank { LEGACY_BROWSER_TOKEN }
        synchronized(lock) {
            // compute() makes "create-or-reuse set + add token" atomic with release/unmark so a
            // concurrently removed empty set can never become an orphan the map no longer owns.
            browserTokens.compute(conversationId) { _, existing ->
                (existing ?: ConcurrentHashMap.newKeySet()).also { it.add(normalized) }
            }
            val epochs = tokenEpochs.getOrPut(conversationId) { mutableMapOf() }
            // Every acquisition is a fresh current-process occurrence: re-acquiring the same
            // token (or a legacy token restored from prefs) must advance the epoch so an
            // in-flight prior-process snapshot sweep can never remove this owner.
            epochs[normalized] = ++nextEpoch
            restoredTokenEpochs[conversationId]?.let { restored ->
                restored.remove(normalized)
                if (restored.isEmpty()) restoredTokenEpochs.remove(conversationId)
            }
            // Deliberately NOT added to autoApproveIds.
            persistIdsLocked()
        }
    }

    fun releaseBrowserHeadless(conversationId: Uuid, token: String) {
        val normalized = token.ifBlank { LEGACY_BROWSER_TOKEN }
        synchronized(lock) {
            if (!browserTokens.containsKey(conversationId)) return
            var removed = false
            browserTokens.compute(conversationId) { _, existing ->
                if (existing == null) return@compute null
                removed = existing.remove(normalized)
                if (existing.isEmpty()) null else existing
            }
            if (removed) {
                tokenEpochs[conversationId]?.remove(normalized)
                restoredTokenEpochs[conversationId]?.let { restored ->
                    restored.remove(normalized)
                    if (restored.isEmpty()) restoredTokenEpochs.remove(conversationId)
                }
                if (browserTokens[conversationId] == null) {
                    tokenEpochs.remove(conversationId)
                }
            }
            persistIdsLocked()
        }
    }

    fun unmark(conversationId: Uuid) {
        synchronized(lock) {
            ids.remove(conversationId)
            autoApproveIds.remove(conversationId)
            markEpochs.remove(conversationId)
            restoredMarkEpochs.remove(conversationId)
            browserTokens.remove(conversationId)
            tokenEpochs.remove(conversationId)
            restoredTokenEpochs.remove(conversationId)
            persistIdsLocked()
        }
    }

    /**
     * True if this conversation is browser-headless (caller has no in-app chat UI).
     * Used by browser-tool routing, the fast-path router skip, and the sub-agent
     * recursion guard. Returns true for BOTH `mark()` and `markBrowserHeadless()` callers.
     */
    fun isHeadless(conversationId: Uuid): Boolean =
        conversationId in ids || browserTokens[conversationId]?.isNotEmpty() == true

    /**
     * True if side-effecting tools should auto-approve in this conversation.
     * Returns true ONLY for `mark()` callers (no approval channel at all).
     * Telegram bot conversations marked via `markBrowserHeadless()` return false
     * here so the inline-keyboard approval flow in TelegramBotService can fire.
     */
    fun shouldAutoApprove(conversationId: Uuid): Boolean = conversationId in autoApproveIds

    /**
     * Returns a snapshot of all currently-active IDs (both headless variants).
     * Used by the startup sweep to detect orphans from killed workers.
     */
    fun activeIds(): Set<Uuid> = synchronized(lock) {
        ids.toSet() + browserTokens.keys.toSet()
    }

    /** Captures the current marks/tokens and their epochs for precise later cleanup. */
    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            markEpochs = markEpochs.toMap(),
            tokenEpochs = browserTokens.keys.associateWith { conversationId ->
                val currentTokens = browserTokens[conversationId].orEmpty()
                tokenEpochs[conversationId].orEmpty().filterKeys { it in currentTokens }
            },
        )
    }

    /**
     * Snapshot containing ONLY prior-process occurrences restored at [init] that are still
     * untouched (same epoch). Marks/tokens acquired by the current process are excluded even
     * when they happened before the startup sweep takes its snapshot.
     */
    fun priorProcessSnapshot(): Snapshot = synchronized(lock) {
        val marks = restoredMarkEpochs.filter { (id, epoch) -> markEpochs[id] == epoch }
        val tokens = buildMap {
            for ((conv, restored) in restoredTokenEpochs) {
                val currentTokens = browserTokens[conv].orEmpty()
                val currentEpochs = tokenEpochs[conv].orEmpty()
                val matching = restored.filter { (token, epoch) ->
                    token in currentTokens && currentEpochs[token] == epoch
                }
                if (matching.isNotEmpty()) put(conv, matching)
            }
        }
        Snapshot(markEpochs = marks, tokenEpochs = tokens)
    }

    /**
     * True only when [conversationId]'s current marks/tokens for this snapshot are EXACTLY the
     * occurrences captured in [snapshot] — no re-mark, no additional token, no epoch bump from a
     * current-process acquisition. Used by the startup sweep to re-check right before deleting a
     * prior-process `[Scheduled]` conversation so a concurrent current-process owner is never
     * deleted or stripped.
     */
    fun isUnchangedSince(snapshot: Snapshot, conversationId: Uuid): Boolean = synchronized(lock) {
        val snapshotMarkEpoch = snapshot.markEpochs[conversationId]
        val currentMarkEpoch = markEpochs[conversationId]
        if (snapshotMarkEpoch != null) {
            if (currentMarkEpoch != snapshotMarkEpoch) return false
        } else if (currentMarkEpoch != null) {
            return false
        }
        val snapshotTokens = snapshot.tokenEpochs[conversationId].orEmpty()
        val currentTokens = browserTokens[conversationId]
        val currentEpochs = tokenEpochs[conversationId].orEmpty()
        if (snapshotTokens.isEmpty()) {
            return currentTokens.isNullOrEmpty()
        }
        if (currentTokens == null || currentTokens.size != snapshotTokens.size) return false
        if (currentTokens != snapshotTokens.keys) return false
        if (currentEpochs.size != snapshotTokens.size) return false
        snapshotTokens.all { (token, epoch) -> currentEpochs[token] == epoch }
    }

    /**
     * Clears both in-memory sets and the persisted prefs.
     * Retained for destructive resets/tests; startup cleanup uses [remove] so headless
     * markers added during the sweep are never wiped.
     */
    fun clearAll() {
        synchronized(lock) {
            ids.clear()
            autoApproveIds.clear()
            markEpochs.clear()
            restoredMarkEpochs.clear()
            browserTokens.clear()
            tokenEpochs.clear()
            restoredTokenEpochs.clear()
            persistIdsLocked()
        }
    }

    /**
     * Precise orphan cleanup: removes only marks/tokens that existed in [snapshot] for the
     * supplied [conversationIds] and were not re-added since the snapshot. Concurrent markers
     * or tokens added during the sweep (including for the same conversation id) survive.
     */
    fun remove(snapshot: Snapshot, conversationIds: Set<Uuid>) {
        if (conversationIds.isEmpty()) return
        synchronized(lock) {
            var changed = false
            conversationIds.forEach { id ->
                val snapshotMarkEpoch = snapshot.markEpochs[id]
                if (snapshotMarkEpoch != null && markEpochs[id] == snapshotMarkEpoch) {
                    if (ids.remove(id)) changed = true
                    if (autoApproveIds.remove(id)) changed = true
                    markEpochs.remove(id)
                    restoredMarkEpochs.remove(id)
                }
                val snapshotTokens = snapshot.tokenEpochs[id].orEmpty()
                if (snapshotTokens.isNotEmpty()) {
                    val currentTokens = browserTokens[id]
                    if (currentTokens != null) {
                        val currentEpochs = tokenEpochs[id]
                        snapshotTokens.forEach { (token, snapshotEpoch) ->
                            if (currentTokens.contains(token) &&
                                currentEpochs?.get(token) == snapshotEpoch
                            ) {
                                if (currentTokens.remove(token)) {
                                    currentEpochs?.remove(token)
                                    restoredTokenEpochs[id]?.remove(token)
                                    changed = true
                                }
                            }
                        }
                        restoredTokenEpochs[id]?.let { restored ->
                            if (restored.isEmpty()) restoredTokenEpochs.remove(id)
                        }
                        if (currentTokens.isEmpty()) {
                            if (browserTokens.remove(id) != null) changed = true
                            tokenEpochs.remove(id)
                        }
                    }
                }
            }
            if (changed) persistIdsLocked()
        }
    }

    /**
     * Compatibility overload: snapshots current state atomically and removes exactly those
     * occurrences for [conversationIds] without touching later additions.
     */
    fun remove(conversationIds: Set<Uuid>) {
        if (conversationIds.isEmpty()) return
        remove(snapshot(), conversationIds)
    }

    /** Caller must hold [lock] so the written snapshot is consistent with the mutation. */
    private fun persistIdsLocked() {
        val p = prefs ?: return
        val tokenEntries = browserTokens.entries.flatMap { (conv, tokens) ->
            tokens.sorted().map { token -> "${conv}|$token" }
        }
        p.edit()
            .putString(PREFS_KEY, ids.joinToString(",") { it.toString() })
            .putString(PREFS_KEY_AUTO_APPROVE, autoApproveIds.joinToString(",") { it.toString() })
            .putString(PREFS_KEY_BROWSER_TOKENS, tokenEntries.joinToString(";"))
            .apply()
    }
}
