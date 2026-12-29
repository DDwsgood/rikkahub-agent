package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.ReasoningLevel
import java.time.LocalDate
import kotlin.uuid.Uuid

/**
 * Per-conversation in-memory prefix snapshot cache (survives the 5-second idle
 * [me.rerere.rikkahub.service.ConversationSession] eviction) so consecutive turns in the
 * same conversation keep a strictly invariant prompt prefix for provider KV-cache hits.
 *
 * Invalidated automatically when the conversation resets (`isFreshTurn`) or when any
 * configuration input in [PrefixConfigKey] changes (model, reasoning level, assistant,
 * system prompt, workspace state, initial tools, skills, locale, etc.).
 */
class ConversationPrefixCache(
    private val maxEntries: Int = 64,
) {
    data class PrefixConfigKey(
        val modelId: String,
        val reasoningLevel: ReasoningLevel,
        val assistantId: Uuid,
        val effectiveSystemPrompt: String,
        val enableWebSearch: Boolean,
        val enableMemory: Boolean,
        val enableRecentChatsReference: Boolean,
        val workspaceId: String?,
        val workspaceSdcardMode: String?,
        val workspaceShellStatus: String?,
        val sharedDirMounted: Boolean,
        val workspaceCwd: String?,
        val initialToolNames: List<String>,
        val enabledSkillsSorted: List<String>,
        val localeTag: String,
        val memoryVersion: Long = 0L,
        val useGlobalMemory: Boolean = false,
        val isSetupSession: Boolean = false,
    )

    data class SearchCapabilities(val builtIn: Boolean, val local: Boolean, val media: Boolean)

    class Snapshot(
        val configKey: PrefixConfigKey,
        val pinnedDate: LocalDate,
        val pinnedBatteryLevel: Int,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        @Volatile
        var lastActivityAtMs: Long = createdAtMs

        @Volatile
        var pinnedMemoryPrompt: String? = null

        @Volatile
        var pinnedRecentChatsPrompt: String? = null

        @Volatile
        var pinnedStableSystem: String? = null

        @Volatile
        var pinnedVolatileSystem: String? = null

        @Volatile
        var pinnedSystemPromptFrozen: Boolean = false

        @Volatile
        var lastKnownVolatileState: String = ""

        private val anchoredReminders = LinkedHashMap<Uuid, MutableList<String>>()
        private var pinnedSearch: SearchCapabilities? = null

        /**
         * Freezes `(stable, volatile)` on the first model call of a cache epoch so every
         * subsequent turn/step emits a byte-identical `MessageRole.SYSTEM` until idle expiry
         * or explicit cache invalidation. Changes to authorized search tools invalidate
         * only the stable instructions, keeping volatile reminders anchored.
         */
        @Synchronized
        fun freezeOrGetSystemPrompt(
            stableBuilder: () -> String,
            volatileBuilder: () -> String,
            search: SearchCapabilities? = null,
        ): Pair<String, String> {
            if (pinnedSystemPromptFrozen) {
                if (search != pinnedSearch) {
                    pinnedStableSystem = stableBuilder()
                    pinnedSearch = search
                }
                return pinnedStableSystem.orEmpty() to pinnedVolatileSystem.orEmpty()
            }
            val stable = stableBuilder()
            val volatile = volatileBuilder()
            pinnedStableSystem = stable
            pinnedSearch = search
            pinnedVolatileSystem = volatile
            lastKnownVolatileState = volatile.trim()
            pinnedSystemPromptFrozen = true
            return stable to volatile
        }

        /**
         * Compares [currentVolatile] against the last delivered volatile state. If changed
         * while the system prompt is frozen, anchors a compact OpenCode-style `<system_reminder>`
         * delta to [anchorMessageId] so the model sees the update without mutating `SYSTEM` or
         * shifting earlier KV-cache prefixes on subsequent turns.
         */
        @Synchronized
        fun recordVolatileChangeIfFrozen(
            currentVolatile: String,
            anchorMessageId: Uuid?,
            visibleMessageIds: Set<Uuid>? = null,
        ): String? {
            if (!pinnedSystemPromptFrozen || anchorMessageId == null) return null
            // Deltas depend on all earlier deltas. Rebase on the frozen prompt after
            // context trimming or a branch change removes any link in that chain.
            if (visibleMessageIds != null && !visibleMessageIds.containsAll(anchoredReminders.keys)) {
                anchoredReminders.clear()
                lastKnownVolatileState = pinnedVolatileSystem.orEmpty().trim()
            }
            val normalizedCurrent = currentVolatile.trim()
            if (normalizedCurrent == lastKnownVolatileState) return null
            val delta = buildVolatileStateDeltaReminder(
                previous = lastKnownVolatileState,
                current = normalizedCurrent,
            )
            lastKnownVolatileState = normalizedCurrent
            if (delta.isNullOrBlank()) return null
            val list = anchoredReminders.getOrPut(anchorMessageId) { mutableListOf() }
            if (list.lastOrNull() != delta) {
                list += delta
            }
            return delta
        }

        @Synchronized
        fun remindersForAnchor(messageId: Uuid): List<String> =
            anchoredReminders[messageId]?.toList().orEmpty()
    }

    private val entries = object : LinkedHashMap<Uuid, Snapshot>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, Snapshot>): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun getOrCreate(
        conversationId: Uuid,
        configKey: PrefixConfigKey,
        isFreshTurn: Boolean,
        idleRefreshMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
        dateProvider: () -> LocalDate = { LocalDate.now() },
        batteryProvider: () -> Int = { -1 },
    ): Snapshot {
        val existing = entries[conversationId]
        val expiredByIdle = existing != null &&
            idleRefreshMs > 0L &&
            (nowMs - existing.lastActivityAtMs) >= idleRefreshMs
        if (!isFreshTurn && existing != null && !expiredByIdle && existing.configKey == configKey) {
            existing.lastActivityAtMs = nowMs
            return existing
        }
        val fresh = Snapshot(
            configKey = configKey,
            pinnedDate = dateProvider(),
            pinnedBatteryLevel = batteryProvider(),
            createdAtMs = nowMs,
        )
        entries[conversationId] = fresh
        return fresh
    }

    /** Lets the next request pin a current date once its cached prefix is gone anyway. */
    @Synchronized
    fun invalidate(conversationId: Uuid) {
        entries.remove(conversationId)
    }
}

private val VOLATILE_BLOCK_REGEX = Regex(
    """<(bot_state|recent_tasks)>\s*(.*?)\s*</\1>""",
    setOf(RegexOption.DOT_MATCHES_ALL),
)

/**
 * Builds a concise OpenCode-style `<system_reminder>` describing only what changed between
 * [previous] and [current] volatile system state blocks (`<bot_state>`, `<recent_tasks>`, or
 * runtime channel/context addenda). Returns `null` when both states are identical.
 */
internal fun buildVolatileStateDeltaReminder(
    previous: String?,
    current: String?,
): String? {
    val prev = previous?.trim().orEmpty()
    val curr = current?.trim().orEmpty()
    if (prev == curr) return null

    fun parseSections(raw: String): Triple<Map<String, String>, Set<String>, String> {
        val botState = linkedMapOf<String, String>()
        val recentTaskLines = linkedSetOf<String>()
        val stripped = VOLATILE_BLOCK_REGEX.replace(raw) { match ->
            val tag = match.groupValues[1]
            val body = match.groupValues[2].trim()
            if (tag == "bot_state") {
                body.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        botState[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
                    }
                }
            } else if (tag == "recent_tasks") {
                body.lines().map { it.trim() }
                    .filter { it.startsWith("- ") }
                    .forEach { recentTaskLines += it }
            }
            ""
        }.trim()
        return Triple(botState, recentTaskLines, stripped)
    }

    val (prevBotState, prevTasks, prevOther) = parseSections(prev)
    val (currBotState, currTasks, currOther) = parseSections(curr)

    val changedBotStateLines = buildList {
        val allKeys = (prevBotState.keys + currBotState.keys).distinct()
        for (key in allKeys) {
            val oldVal = prevBotState[key]
            val newVal = currBotState[key]
            if (oldVal != newVal) {
                add("$key: ${newVal ?: "none"}")
            }
        }
    }
    val addedOrUpdatedTasks = currTasks.filter { it !in prevTasks }
    val otherChanged = prevOther != currOther

    if (changedBotStateLines.isEmpty() && addedOrUpdatedTasks.isEmpty() && !otherChanged) {
        return null
    }

    return buildString {
        appendLine("<system_reminder>")
        appendLine("Session runtime state updated:")
        if (changedBotStateLines.isNotEmpty()) {
            appendLine("<bot_state_update>")
            changedBotStateLines.forEach { appendLine(it) }
            appendLine("</bot_state_update>")
        }
        if (addedOrUpdatedTasks.isNotEmpty()) {
            appendLine("<recent_tasks_update>")
            addedOrUpdatedTasks.forEach { appendLine(it) }
            appendLine("</recent_tasks_update>")
        }
        if (otherChanged) {
            appendLine("<context_update>")
            appendLine(currOther.ifEmpty { "(cleared)" })
            appendLine("</context_update>")
        }
        append("</system_reminder>")
    }
}
