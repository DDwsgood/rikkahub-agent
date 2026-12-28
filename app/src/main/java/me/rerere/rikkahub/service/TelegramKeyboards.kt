package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.telegram.TelegramChatType
import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import me.rerere.rikkahub.data.telegram.isTelegramToolApprovalAllowed
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

/**
 * Inline-keyboard primitives for the Telegram bot — tool-approval cards, the two-step
 * /model picker, and the registries that map UUIDs to short callback_data tokens (since
 * Telegram caps callback_data at 64 bytes).
 *
 * Lifecycle: every function here is pure (no service state). The state-bearing pieces —
 * sendApprovalPrompt, handleProviderPickCallback, handleModelPickCallback — remain on
 * TelegramBotService because they mutate settings, edit messages, and coordinate with
 * the chat service.
 */

/** Inline-keyboard callback_data prefix and per-scope discriminators for tool-
 *  approval prompts. Telegram caps callback_data at 64 bytes; "apv:N:<uuid>" is
 *  4 + 36 = 40 bytes, comfortably under. */
const val APPROVAL_CB_PREFIX: String = "apv:"
const val APPROVAL_CB_ONCE: String = "1"
const val APPROVAL_CB_CHAT: String = "2"
const val APPROVAL_CB_ALWAYS: String = "3"
const val APPROVAL_CB_DENY: String = "4"

/** Telegram Bot API hard cap for inline-keyboard callback_data, measured in UTF-8 bytes. */
internal const val MAX_CALLBACK_DATA_BYTES: Int = 64

internal fun callbackDataByteLength(data: String): Int = data.toByteArray(Charsets.UTF_8).size

internal fun callbackDataFits(data: String): Boolean =
    callbackDataByteLength(data) <= MAX_CALLBACK_DATA_BYTES

internal fun requireCallbackDataFits(data: String): String {
    require(callbackDataFits(data)) {
        "Telegram callback_data exceeds $MAX_CALLBACK_DATA_BYTES bytes"
    }
    return data
}

/**
 * Process-scoped registry mapping opaque toolCallIds to short callback_data tokens for
 * approval/clarify keyboards whose raw id would exceed Telegram's 64-byte callback_data cap.
 * Unlike [EscalationPickRegistry] lookups are non-consuming because one prompt keyboard has
 * multiple buttons (and a multi-question clarify keyboard reuses the same id across questions);
 * callers explicitly remove entries when the prompt is resolved/cancelled, plus TTL and size
 * bounds prevent unbounded growth even if a callback is never cleared.
 */
internal object TelegramCallbackTokenRegistry {
    const val TOKEN_TTL_MS: Long = 24L * 60 * 60 * 1000
    const val MAX_ENTRIES: Int = 256
    const val RETIRED_MAX_ENTRIES: Int = 256
    const val RETIRED_TTL_MS: Long = TOKEN_TTL_MS
    // New tokens are "~t:<process nonce>-<counter in base36>". The colon deliberately keeps
    // them disjoint from legacy raw toolCallIds shaped "~t<digits>" (which must keep working
    // as raw ids after the upgrade). Callback parsers use split(limit=...) that preserves the
    // rest of the reference verbatim, so the colons inside the token are safe.
    private const val TOKEN_PREFIX = "~t:"
    private const val TOKEN_NONCE_BYTES = 6
    private val TOKEN_REF_REGEX = Regex("""^~t:[A-Za-z0-9_-]+$""")
    private val random = SecureRandom()

    internal data class RetiredCallbackToken(
        val toolCallId: String,
        val chatId: Long?,
    )

    private data class Entry(
        val token: String,
        val toolCallId: String,
        val createdAtMs: Long,
        val protected: Boolean = false,
        val chatId: Long? = null,
    )

    private data class RetiredEntry(
        val toolCallId: String,
        val chatId: Long?,
        val retiredAtMs: Long,
    )

    private val byToolCallId = ConcurrentHashMap<String, Entry>()
    private val byToken = ConcurrentHashMap<String, Entry>()
    // Recently expired/evicted/removed token -> retired metadata, bounded and TTL-pruned. Lets
    // callback handlers cancel a pending prompt instead of only showing "expired" while leaving
    // the turn parked forever, and lets stale-but-known buttons report accurately after normal
    // resolution. Entries are also invalidated when a new prompt reuses the same toolCallId.
    private val retiredByToken = LinkedHashMap<String, RetiredEntry>()
    private val nextToken = AtomicLong(0)
    private var processNonce: String = generateNonce()

    private fun generateNonce(): String {
        val bytes = ByteArray(TOKEN_NONCE_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    /**
     * Generated short tokens are `~t:<nonce>-<base36 counter>`; legacy raw ids such as
     * `~t123` and plain raw ids stay raw. The per-process random nonce prevents a token minted
     * by a previous OS process (e.g. "~t1") from ever resolving to a new pending tool after
     * restart.
     */
    fun isTokenRef(ref: String): Boolean = TOKEN_REF_REGEX.matches(ref)

    @Synchronized
    fun register(
        toolCallId: String,
        nowMs: Long = System.currentTimeMillis(),
        protectActive: Boolean = false,
        chatId: Long? = null,
    ): String {
        pruneExpiredLocked(nowMs)
        val existing = byToolCallId[toolCallId]
        val sameChat = existing?.chatId == null || chatId == null || existing.chatId == chatId
        if (existing != null && sameChat &&
            (existing.protected || nowMs - existing.createdAtMs <= TOKEN_TTL_MS)
        ) {
            if ((protectActive && !existing.protected) ||
                (existing.chatId == null && chatId != null)
            ) {
                val upgraded = existing.copy(
                    protected = existing.protected || protectActive,
                    chatId = existing.chatId ?: chatId,
                )
                byToolCallId[toolCallId] = upgraded
                byToken[upgraded.token] = upgraded
            }
            return existing.token
        }
        if (existing != null) evictEntryLocked(existing, nowMs)
        while (byToolCallId.size >= MAX_ENTRIES) {
            // Never evict an active/pending prompt token by LRU; only retired/unprotected
            // entries are eviction candidates. If every entry is protected, allow growth
            // instead of silently breaking a live approval keyboard.
            val oldestEvictable = byToolCallId.values.filter { !it.protected }.minWithOrNull(
                compareBy<Entry> { it.createdAtMs }.thenBy { it.token }
            ) ?: break
            evictEntryLocked(oldestEvictable, nowMs)
        }
        // A fresh registration supersedes retired tombstones for the same toolCallId: an old
        // button must never be able to cancel a new prompt that reuses the provider call id.
        pruneRetiredForToolCallLocked(toolCallId)
        var token = "$TOKEN_PREFIX$processNonce-${nextToken.incrementAndGet().toString(36)}"
        while (byToken.containsKey(token)) {
            token = "$TOKEN_PREFIX$processNonce-${nextToken.incrementAndGet().toString(36)}"
        }
        val entry = Entry(
            token = token,
            toolCallId = toolCallId,
            createdAtMs = nowMs,
            protected = protectActive,
            chatId = chatId,
        )
        byToolCallId[toolCallId] = entry
        byToken[token] = entry
        retiredByToken.remove(token)
        return token
    }

    /** Non-consuming lookup. Expired/unknown unprotected tokens return null and are evicted. */
    @Synchronized
    fun resolve(token: String, nowMs: Long = System.currentTimeMillis()): String? {
        pruneRetiredLocked(nowMs)
        val entry = byToken[token] ?: return null
        if (!entry.protected && nowMs - entry.createdAtMs > TOKEN_TTL_MS) {
            evictEntryLocked(entry, nowMs)
            return null
        }
        return entry.toolCallId
    }

    /**
     * Looks up retired metadata for a recently expired/evicted/removed short token. Returns null
     * once the tombstone TTL elapses or when a live prompt currently owns the same toolCallId.
     */
    @Synchronized
    fun resolveRetired(
        token: String,
        nowMs: Long = System.currentTimeMillis(),
    ): RetiredCallbackToken? {
        pruneRetiredLocked(nowMs)
        val retired = retiredByToken[token] ?: return null
        // If a new prompt currently owns this toolCallId, the old tombstone must not be used to
        // cancel it (providers can reuse call IDs across turns/alternative responses).
        if (byToolCallId.containsKey(retired.toolCallId)) return null
        return RetiredCallbackToken(retired.toolCallId, retired.chatId)
    }

    /** Looks up the toolCallId of a recently expired/evicted/removed short token for cleanup. */
    @Synchronized
    fun resolveRetiredToolCallId(
        token: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String? = resolveRetired(token, nowMs)?.toolCallId

    @Synchronized
    fun ownerChatIdForToken(token: String, nowMs: Long = System.currentTimeMillis()): Long? {
        pruneRetiredLocked(nowMs)
        byToken[token]?.let { return it.chatId }
        return retiredByToken[token]?.chatId
    }

    @Synchronized
    fun ownerChatIdForToolCall(toolCallId: String): Long? = byToolCallId[toolCallId]?.chatId

    @Synchronized
    fun retiredCount(nowMs: Long = System.currentTimeMillis()): Int {
        pruneRetiredLocked(nowMs)
        return retiredByToken.size
    }

    @Synchronized
    fun remove(token: String, nowMs: Long = System.currentTimeMillis()) {
        pruneRetiredLocked(nowMs)
        val entry = byToken.remove(token) ?: return
        byToolCallId.remove(entry.toolCallId, entry)
        recordRetiredLocked(entry, nowMs)
    }

    /**
     * Removes the active token for [toolCallId] (resolved/cancelled/failed prompt) and records
     * a bounded, TTL-expiring retired tombstone so a late tap can still be traced to the tool
     * call for cleanup/diagnostics. The token itself no longer resolves via [resolve], so the
     * main callback path treats it as expired instead of re-applying the decision.
     */
    @Synchronized
    fun removeForToolCall(toolCallId: String, nowMs: Long = System.currentTimeMillis()) {
        pruneRetiredLocked(nowMs)
        val entry = byToolCallId.remove(toolCallId) ?: return
        byToken.remove(entry.token, entry)
        recordRetiredLocked(entry, nowMs)
    }

    @Synchronized
    fun pruneExpired(nowMs: Long = System.currentTimeMillis()) {
        pruneExpiredLocked(nowMs)
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        pruneRetiredLocked(nowMs)
        val expired = byToken.values.filter {
            !it.protected && nowMs - it.createdAtMs > TOKEN_TTL_MS
        }
        expired.forEach { evictEntryLocked(it, nowMs) }
    }

    private fun pruneRetiredLocked(nowMs: Long) {
        if (retiredByToken.isEmpty()) return
        val iterator = retiredByToken.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs - iterator.next().value.retiredAtMs > RETIRED_TTL_MS) {
                iterator.remove()
            }
        }
    }

    private fun pruneRetiredForToolCallLocked(toolCallId: String) {
        if (retiredByToken.isEmpty()) return
        val iterator = retiredByToken.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.toolCallId == toolCallId) {
                iterator.remove()
            }
        }
    }

    private fun evictEntryLocked(entry: Entry, nowMs: Long) {
        removeEntryLocked(entry)
        recordRetiredLocked(entry, nowMs)
    }

    private fun recordRetiredLocked(entry: Entry, nowMs: Long) {
        pruneRetiredLocked(nowMs)
        retiredByToken.remove(entry.token)
        retiredByToken[entry.token] = RetiredEntry(entry.toolCallId, entry.chatId, nowMs)
        while (retiredByToken.size > RETIRED_MAX_ENTRIES) {
            val oldestKey = retiredByToken.keys.firstOrNull() ?: break
            retiredByToken.remove(oldestKey)
        }
    }

    private fun removeEntryLocked(entry: Entry) {
        byToolCallId.remove(entry.toolCallId, entry)
        byToken.remove(entry.token, entry)
    }

    @Synchronized
    fun count(): Int = byToolCallId.size

    @Synchronized
    fun clear() {
        byToolCallId.clear()
        byToken.clear()
        retiredByToken.clear()
        nextToken.set(0)
        // A cleared registry behaves like a fresh process lifetime: old keyboards must never
        // collide with tokens minted afterwards.
        processNonce = generateNonce()
    }
}

private val LEGACY_RAW_TOKEN_REF_REGEX = Regex("""^~t\d+$""")

/** Legacy pre-nonce short callback tokens looked like `~t<digits>` and were mistaken for raw ids. */
internal fun isLegacyTelegramRawTokenRef(ref: String): Boolean =
    LEGACY_RAW_TOKEN_REF_REGEX.matches(ref)

/** Resolve the callback_data tool-call reference: short token if token-shaped, else legacy raw id. */
internal fun resolveCallbackToolCallRef(
    ref: String,
    nowMs: Long = System.currentTimeMillis(),
): String? {
    if (ref.isBlank()) return null
    if (TelegramCallbackTokenRegistry.isTokenRef(ref)) {
        return TelegramCallbackTokenRegistry.resolve(ref, nowMs)
    }
    return ref
}

internal data class TelegramApprovalCallbackData(
    val scopeChar: String,
    val toolCallId: String,
)

internal fun parseApprovalCallbackData(
    data: String,
    nowMs: Long = System.currentTimeMillis(),
): TelegramApprovalCallbackData? {
    if (!callbackDataFits(data)) return null
    if (!data.startsWith(APPROVAL_CB_PREFIX)) return null
    val parts = data.split(":", limit = 3)
    if (parts.size != 3) return null
    val scope = parts[1].takeIf { it.isNotEmpty() } ?: return null
    val toolCallId = resolveCallbackToolCallRef(parts[2], nowMs) ?: return null
    return TelegramApprovalCallbackData(scope, toolCallId)
}

internal data class TelegramClarifyCallbackData(
    val qIdx: Int,
    val sel: String,
    val toolCallId: String,
)

internal fun parseClarifyCallbackData(
    data: String,
    nowMs: Long = System.currentTimeMillis(),
): TelegramClarifyCallbackData? {
    if (!callbackDataFits(data)) return null
    if (!data.startsWith(CLARIFY_CB_PREFIX)) return null
    val parts = data.removePrefix(CLARIFY_CB_PREFIX).split(":", limit = 3)
    if (parts.size != 3) return null
    val qIdx = parts[0].toIntOrNull() ?: return null
    val sel = parts[1].takeIf { it.isNotEmpty() } ?: return null
    val toolCallId = resolveCallbackToolCallRef(parts[2], nowMs) ?: return null
    return TelegramClarifyCallbackData(qIdx, sel, toolCallId)
}

/** Inline-keyboard prefix for background TaskSession escalation prompts (tool approval /
 *  capability request / clarification). callback_data is "esc:<short-token>:<action>".
 *  Telegram caps callback_data at 64 bytes; the numeric token keeps this well under. */
const val ESCALATION_CB_PREFIX: String = "esc:"
const val ESCALATION_ACTION_ALLOW_ONCE: String = "a"
const val ESCALATION_ACTION_ALLOW_GLOBAL: String = "g"
const val ESCALATION_ACTION_DENY: String = "d"
const val ESCALATION_ACTION_OPTION_PREFIX: String = "o"

/** Global capability grants are restricted to private chats; groups only get once/deny. */
internal fun isEscalationActionAllowedInChat(chatType: TelegramChatType, action: String): Boolean =
    action != ESCALATION_ACTION_ALLOW_GLOBAL || chatType == TelegramChatType.PRIVATE

/**
 * Tool-approval escalation policy: Telegram configuration tools may only be approved in a
 * private chat, matching the inline-keyboard approval gate. Returns a user-facing rejection
 * message when the callback must be refused, or null when allowed.
 */
internal fun telegramEscalationToolApprovalRejection(
    chatType: TelegramChatType,
    kind: String,
    toolName: String?,
): String? {
    if (kind != me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL) return null
    return if (isTelegramToolApprovalAllowed(chatType, toolName.orEmpty())) {
        null
    } else {
        "Configuration tools require approval in a private chat"
    }
}

/**
 * Forwarding target policy for background escalations. Config-tool approvals are never
 * forwarded to group/supergroup chats (negative Telegram chat ids); non-config escalations keep
 * the existing group support.
 */
internal fun isTelegramEscalationForwardAllowed(
    chatId: Long,
    kind: String,
    toolName: String?,
): Boolean {
    if (kind != me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL) return true
    val chatType = if (chatId < 0) TelegramChatType.SUPERGROUP else TelegramChatType.PRIVATE
    return isTelegramToolApprovalAllowed(chatType, toolName.orEmpty())
}

/**
 * Picks a whitelisted forwarding chat for a background escalation. Preserves the original
 * priority (default chat -> mapped chats -> single whitelist entry), filtered by
 * [isTelegramEscalationForwardAllowed]. Returns null instead of forwarding a config-tool
 * escalation into a group or to an unauthorized destination.
 */
internal fun selectTelegramEscalationForwardChat(
    defaultChatId: Long?,
    mappedChats: List<Long>,
    whitelist: Set<Long>,
    kind: String,
    toolName: String?,
): Long? {
    if (whitelist.isEmpty()) return null
    val candidates = buildList<Long> {
        defaultChatId?.let(::add)
        addAll(mappedChats)
        if (whitelist.size == 1) add(whitelist.first())
    }
    return candidates.asSequence()
        .filter { it in whitelist }
        .distinct()
        .firstOrNull { isTelegramEscalationForwardAllowed(it, kind, toolName) }
}

internal object EscalationPickRegistry {
    /** Prompt buttons older than this are treated as expired and evicted. */
    const val TOKEN_TTL_MS: Long = 24L * 60 * 60 * 1000

    /** Hard cap so long-running Telegram services cannot accumulate orphaned tokens. */
    const val MAX_ENTRIES: Int = 256

    data class Target(
        val taskConversationId: Uuid,
        val escalationId: String,
        val kind: String,
        val createdAtMs: Long = System.currentTimeMillis(),
    )

    private val byToken = ConcurrentHashMap<String, Target>()
    private val nextToken = AtomicLong(0)

    @Synchronized
    fun register(
        taskConversationId: Uuid,
        escalationId: String,
        kind: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        pruneExpiredLocked(nowMs)
        while (byToken.size >= MAX_ENTRIES) {
            val oldest = byToken.entries.minWithOrNull(
                compareBy<Map.Entry<String, Target>> { it.value.createdAtMs }
                    .thenBy { it.key.toLongOrNull() ?: Long.MAX_VALUE }
            ) ?: break
            byToken.remove(oldest.key)
        }
        val token = nextToken.incrementAndGet().toString()
        byToken[token] = Target(taskConversationId, escalationId, kind, nowMs)
        return token
    }

    /** Looks up and consumes a token; expired or already-handled tokens return null. */
    @Synchronized
    fun resolve(token: String, nowMs: Long = System.currentTimeMillis()): Target? {
        val target = byToken.remove(token) ?: return null
        return target.takeUnless { nowMs - it.createdAtMs > TOKEN_TTL_MS }
    }

    /**
     * Non-consuming lookup used to enforce authorization/policy checks before a token is
     * consumed, so an unauthorized group tap cannot burn a config-tool approval prompt that
     * still needs to be answered in private.
     */
    @Synchronized
    fun peek(token: String, nowMs: Long = System.currentTimeMillis()): Target? {
        val target = byToken[token] ?: return null
        if (nowMs - target.createdAtMs > TOKEN_TTL_MS) {
            byToken.remove(token, target)
            return null
        }
        return target
    }

    @Synchronized
    fun remove(token: String) {
        byToken.remove(token)
    }

    @Synchronized
    fun removeForTask(taskConversationId: Uuid) {
        val matching = byToken.entries
            .filter { it.value.taskConversationId == taskConversationId }
            .map { it.key }
        matching.forEach { byToken.remove(it) }
    }

    @Synchronized
    fun pruneExpired(nowMs: Long = System.currentTimeMillis()) {
        pruneExpiredLocked(nowMs)
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val expired = byToken.entries
            .filter { nowMs - it.value.createdAtMs > TOKEN_TTL_MS }
            .map { it.key }
        expired.forEach { byToken.remove(it) }
    }

    @Synchronized
    fun count(): Int = byToken.size

    @Synchronized
    fun clear() {
        byToken.clear()
    }
}

internal fun buildEscalationApprovalKeyboard(
    token: String,
    kind: String,
    options: List<String> = emptyList(),
): JsonObject? = when (kind) {
    me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_TOOL_APPROVAL -> buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            addJsonArray {
                addJsonObject {
                    put("text", "✅ Allow once")
                    put("callback_data", requireCallbackDataFits("$ESCALATION_CB_PREFIX$token:$ESCALATION_ACTION_ALLOW_ONCE"))
                }
                addJsonObject {
                    put("text", "❌ Deny")
                    put("callback_data", requireCallbackDataFits("$ESCALATION_CB_PREFIX$token:$ESCALATION_ACTION_DENY"))
                }
            }
        })
    }
    me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST -> buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            addJsonArray {
                addJsonObject {
                    put("text", "✅ Allow once")
                    put("callback_data", requireCallbackDataFits("$ESCALATION_CB_PREFIX$token:$ESCALATION_ACTION_ALLOW_ONCE"))
                }
                addJsonObject {
                    put("text", "🌐 Allow globally")
                    put("callback_data", requireCallbackDataFits("$ESCALATION_CB_PREFIX$token:$ESCALATION_ACTION_ALLOW_GLOBAL"))
                }
                addJsonObject {
                    put("text", "❌ Deny")
                    put("callback_data", requireCallbackDataFits("$ESCALATION_CB_PREFIX$token:$ESCALATION_ACTION_DENY"))
                }
            }
        })
    }
    me.rerere.rikkahub.data.bot.TaskEscalationCoordinator.KIND_CLARIFICATION -> {
        val trimmed = options.filter { it.isNotBlank() }.take(6)
        if (trimmed.isEmpty()) null else buildJsonObject {
            put("inline_keyboard", buildJsonArray {
                trimmed.forEachIndexed { idx, opt ->
                    addJsonArray {
                        addJsonObject {
                            put("text", clampForButton(opt))
                            put(
                                "callback_data",
                                requireCallbackDataFits("$ESCALATION_CB_PREFIX$token:${ESCALATION_ACTION_OPTION_PREFIX}$idx"),
                            )
                        }
                    }
                }
            })
        }
    }
    else -> null
}

/** Inline-keyboard prefix for an interactive ask_user (clarify) question. callback_data is
 *  "clr:<qIdx>:<sel>:<toolCallId>" where sel is an option index or "o" (type your own answer).
 *  toolCallId carries no colons (toolu_… form), so a limit-3 split after the prefix is safe. */
const val CLARIFY_CB_PREFIX: String = "clr:"

/** Inline-keyboard prefix for /model interactive picker. callback_data is
 *  "mdl:<short-token>" where the token is a numeric handle into ModelPickRegistry —
 *  some provider model_ids are too long to fit Telegram's 64-byte cap directly. */
const val MODEL_CB_PREFIX: String = "mdl:"

/** Inline-keyboard prefix for the /model provider step (two-step picker). callback_data
 *  is "mdp:<short-token>" → ProviderPickRegistry resolves to a provider id. A trailing
 *  "mdp:back" entry re-shows the provider step from the model step. The two-step layout
 *  exists because users with many models per provider blew past Telegram's per-message
 *  inline-keyboard cap (#1) and got no response at all. */
const val PROVIDER_CB_PREFIX: String = "mdp:"
const val PROVIDER_CB_BACK: String = "mdp:back"

/** How many models to show per page in the /model picker. Issue #1 escalation:
 *  one user reported a provider with ~256 models was rendered as a 30-row vertical
 *  wall (the prior `MODEL_PICKER_BUTTON_CAP` truncated to 30 with no way to see
 *  the rest from inside Telegram). 10 per page keeps the keyboard short and adds
 *  prev/next navigation that scales to arbitrary model counts. */
const val MODEL_PICKER_PAGE_SIZE: Int = 10

/**
 * Maximum characters of provider/model display text that we render inside one inline-
 * keyboard button label. The Bot API doesn't publish a per-button text cap, but a very
 * long user-set name causes Telegram to silently drop the WHOLE keyboard, leaving the
 * user with a message and no buttons. 40 chars + checkmark/circle marker fits comfortably
 * on a phone keyboard row. Strings longer than this are tail-elided with "…".
 */
private const val BUTTON_TEXT_MAX_CHARS = 40

/** Truncate [s] to [BUTTON_TEXT_MAX_CHARS] with a trailing ellipsis when needed. */
private fun clampForButton(s: String): String =
    if (s.length <= BUTTON_TEXT_MAX_CHARS) s
    else s.take(BUTTON_TEXT_MAX_CHARS - 1) + "…"

/**
 * Process-scoped registry mapping short numeric tokens to full model IDs. The
 * /model picker registers each visible button's model id under a fresh token, and
 * the callback handler resolves the token back. We can't put the model_id straight
 * into callback_data because Telegram caps it at 64 bytes and some provider model
 * IDs exceed the budget when combined with the prefix. Reset on every /model call.
 */
internal object ModelPickRegistry {
    private val byToken = ConcurrentHashMap<String, String>()
    private val nextId = AtomicInteger(0)
    fun register(modelId: String): String {
        val token = nextId.incrementAndGet().toString()
        byToken[token] = modelId
        return token
    }
    fun resolve(token: String): String? = byToken[token]
    fun clear() { byToken.clear() }
}

/**
 * Process-scoped registry mapping short numeric tokens to provider IDs for the
 * /model two-step picker. Same shape and rationale as ModelPickRegistry — provider
 * IDs are UUIDs and would overflow Telegram's 64-byte callback_data cap when
 * combined with the prefix. Reset on every fresh /model invocation.
 */
internal object ProviderPickRegistry {
    private val byToken = ConcurrentHashMap<String, String>()
    private val nextId = AtomicInteger(0)
    fun register(providerId: String): String {
        val token = nextId.incrementAndGet().toString()
        byToken[token] = providerId
        return token
    }
    fun resolve(token: String): String? = byToken[token]
    fun clear() { byToken.clear() }
}

/**
 * Build the tool-approval inline keyboard. In private chats there are two rows:
 *  - Row 1: ✅ Allow + ∞ Always Allow (only when ToolApprovalDefaults permits — privilege-
 *    escalation surfaces like mcp_add and skill_install_* opt out of the always-allow path).
 *  - Row 2: 💬 Allow for this conversation + ❌ Deny.
 *
 * In groups/supergroups only ✅ Allow + ❌ Deny are shown: conversation-scoped and global
 * standing grants are restricted to private chats (also enforced server-side on callback).
 */
internal fun buildApprovalKeyboard(
    toolCallId: String,
    toolName: String? = null,
    chatType: TelegramChatType = TelegramChatType.PRIVATE,
    chatId: Long? = null,
): JsonObject {
    val allScopes = listOf(APPROVAL_CB_ONCE, APPROVAL_CB_CHAT, APPROVAL_CB_ALWAYS, APPROVAL_CB_DENY)
    val rawCallbackFits = !TelegramCallbackTokenRegistry.isTokenRef(toolCallId) &&
        allScopes.all { scope -> callbackDataFits("$APPROVAL_CB_PREFIX$scope:$toolCallId") }
    val callbackRef = if (rawCallbackFits) {
        toolCallId
    } else {
        TelegramCallbackTokenRegistry.register(
            toolCallId,
            protectActive = true,
            chatId = chatId,
        )
    }
    return buildJsonObject {
        val allowsStandingGrant = toolName == null ||
            me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.allowsAlwaysAllow(toolName)
        val allowAlways = chatType == TelegramChatType.PRIVATE && allowsStandingGrant
        val allowConversation = chatType == TelegramChatType.PRIVATE && allowsStandingGrant
        put("inline_keyboard", buildJsonArray {
            // Row 1: positive scopes
            addJsonArray {
                addJsonObject {
                    put("text", "✅ Allow")
                    put("callback_data", requireCallbackDataFits("$APPROVAL_CB_PREFIX${APPROVAL_CB_ONCE}:$callbackRef"))
                }
                if (allowAlways) {
                    addJsonObject {
                        put("text", "∞ Always Allow")
                        put("callback_data", requireCallbackDataFits("$APPROVAL_CB_PREFIX${APPROVAL_CB_ALWAYS}:$callbackRef"))
                    }
                }
            }
            // Row 2: conversation-scope (private only) + deny
            addJsonArray {
                if (allowConversation) {
                    addJsonObject {
                        put("text", "💬 Allow for this conversation")
                        put("callback_data", requireCallbackDataFits("$APPROVAL_CB_PREFIX${APPROVAL_CB_CHAT}:$callbackRef"))
                    }
                }
                addJsonObject {
                    put("text", "❌ Deny")
                    put("callback_data", requireCallbackDataFits("$APPROVAL_CB_PREFIX${APPROVAL_CB_DENY}:$callbackRef"))
                }
            }
        })
    }
}

/**
 * Build the inline keyboard for one interactive ask_user (clarify) question: one button per
 * predefined option (callback "clr:<qIdx>:<optIdx>:<toolCallId>") plus a final
 * "type your own answer" button (sel = "o") that flips the entry into text-capture mode. Open-
 * ended questions (no options) skip this keyboard entirely and just await the next message.
 */
internal fun buildClarifyKeyboard(
    toolCallId: String,
    qIdx: Int,
    options: List<String>,
    chatId: Long? = null,
): JsonObject {
    val rawCallbackFits = !TelegramCallbackTokenRegistry.isTokenRef(toolCallId) &&
        options.indices.all { i -> callbackDataFits("$CLARIFY_CB_PREFIX$qIdx:$i:$toolCallId") } &&
        callbackDataFits("$CLARIFY_CB_PREFIX$qIdx:o:$toolCallId")
    val callbackRef = if (rawCallbackFits) {
        toolCallId
    } else {
        TelegramCallbackTokenRegistry.register(
            toolCallId,
            protectActive = true,
            chatId = chatId,
        )
    }
    return buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            options.forEachIndexed { i, opt ->
                addJsonArray {
                    addJsonObject {
                        put("text", clampForButton(opt))
                        put("callback_data", requireCallbackDataFits("$CLARIFY_CB_PREFIX$qIdx:$i:$callbackRef"))
                    }
                }
            }
            addJsonArray {
                addJsonObject {
                    put("text", "✍️ Other (type a reply)")
                    put("callback_data", requireCallbackDataFits("$CLARIFY_CB_PREFIX$qIdx:o:$callbackRef"))
                }
            }
        })
    }
}

/**
 * Build the inline keyboard for the /model interactive picker — step 2 of the
 * two-step flow (or the only step when only one provider is enabled). One button
 * per model, one button per row, paginated at MODEL_PICKER_PAGE_SIZE.
 *
 * Telegram caps callback_data at 64 bytes; provider/model UUIDs would overflow with
 * the prefix, so ModelPickRegistry / ProviderPickRegistry map them to short tokens.
 * Caller manages registry lifetime: re-clear ModelPickRegistry between renders of
 * different pages so stale model tokens from a prior page can't fire; ProviderPick
 * tokens stay valid through the whole picker session so back/prev/next all resolve.
 *
 * Pagination row (when totalPages > 1) reuses the PROVIDER_CB_PREFIX with the form
 * `mdp:<provider-token>:<page>` — handleProviderPickCallback parses both legacy
 * `mdp:<token>` (page 0) and the paged form.
 */
internal fun buildModelKeyboard(
    allModels: List<Pair<ProviderSetting, Model>>,
    page: Int,
    providerToken: String,
    currentModelId: Uuid?,
    showBackButton: Boolean,
): JsonObject {
    val pageStart = page * MODEL_PICKER_PAGE_SIZE
    val pageSlice = allModels.drop(pageStart).take(MODEL_PICKER_PAGE_SIZE)
    val hasPrev = page > 0
    val hasNext = pageStart + MODEL_PICKER_PAGE_SIZE < allModels.size
    return buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            pageSlice.forEach { (_, model) ->
                val name = clampForButton(model.displayName.ifBlank { model.modelId })
                val marker = if (model.id == currentModelId) "✅" else "◯"
                val token = ModelPickRegistry.register(model.id.toString())
                addJsonArray {
                    addJsonObject {
                        put("text", "$marker $name")
                        put("callback_data", requireCallbackDataFits("$MODEL_CB_PREFIX$token"))
                    }
                }
            }
            if (hasPrev || hasNext) {
                // Prev + Next on the SAME row so the keyboard stays compact even on
                // small phone screens; absent buttons are simply omitted (Telegram
                // renders the surviving button(s) full-width).
                addJsonArray {
                    if (hasPrev) {
                        addJsonObject {
                            put("text", "← Prev")
                            put("callback_data", requireCallbackDataFits("$PROVIDER_CB_PREFIX$providerToken:${page - 1}"))
                        }
                    }
                    if (hasNext) {
                        addJsonObject {
                            put("text", "Next →")
                            put("callback_data", requireCallbackDataFits("$PROVIDER_CB_PREFIX$providerToken:${page + 1}"))
                        }
                    }
                }
            }
            if (showBackButton) {
                addJsonArray {
                    addJsonObject {
                        put("text", "← Back to providers")
                        put("callback_data", PROVIDER_CB_BACK)
                    }
                }
            }
        })
    }
}

/** Build the "Models in <provider> — page X/Y — tap to switch:" header. Page count
 *  is suppressed when totalPages == 1 so users with small model lists don't see
 *  noise. */
internal fun buildModelPickerText(
    currentHeader: String,
    providerName: String?,  // null in single-provider mode (header doesn't repeat the name)
    modelCount: Int,
    page: Int,
): String {
    val totalPages = maxOf(1, (modelCount + MODEL_PICKER_PAGE_SIZE - 1) / MODEL_PICKER_PAGE_SIZE)
    return buildString {
        append(currentHeader)
        if (providerName != null) {
            append("Models in <b>")
            append(TelegramHtmlRenderer.escape(providerName))
            append("</b>")
        } else {
            append("Tap to switch")
        }
        if (totalPages > 1) {
            append(" — page ")
            append(page + 1)
            append("/")
            append(totalPages)
        }
        append(":")
    }
}

/**
 * Build the step-1 keyboard for the two-step /model picker — one button per
 * enabled chat-model-bearing provider. Tapping fires PROVIDER_CB_PREFIX + token.
 * Same registry/token rationale as [buildModelKeyboard]: provider IDs are UUIDs
 * and would overflow callback_data when combined with the prefix.
 */
internal fun buildProviderKeyboard(
    providers: List<ProviderSetting>,
    currentProviderId: Uuid?,
): JsonObject {
    return buildJsonObject {
        put("inline_keyboard", buildJsonArray {
            providers.forEach { p ->
                val marker = if (p.id == currentProviderId) "✅" else "◯"
                val token = ProviderPickRegistry.register(p.id.toString())
                val chatModelCount = p.models.count { it.type == ModelType.CHAT }
                // Clamp the provider name only, not the count suffix — a clamped name
                // followed by " (12)" stays under the per-button cap even if the user
                // gave the provider an absurdly long name.
                val clampedName = clampForButton(p.name)
                addJsonArray {
                    addJsonObject {
                        put("text", "$marker $clampedName ($chatModelCount)")
                        put("callback_data", requireCallbackDataFits("$PROVIDER_CB_PREFIX$token"))
                    }
                }
            }
        })
    }
}
