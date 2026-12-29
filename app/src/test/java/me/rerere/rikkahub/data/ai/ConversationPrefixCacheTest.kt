package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.extractDiscoveredToolNamesFromSearchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.LocalDate
import kotlin.uuid.Uuid

class ConversationPrefixCacheTest {

    private fun baseKey(
        modelId: String = "deepseek-chat",
        reasoning: ReasoningLevel = ReasoningLevel.OFF,
        tools: List<String> = listOf("ask_user", "workspace_shell"),
    ) = ConversationPrefixCache.PrefixConfigKey(
        modelId = modelId,
        reasoningLevel = reasoning,
        assistantId = Uuid.parse("00000000-0000-0000-0000-000000000001"),
        effectiveSystemPrompt = "You are helpful.",
        enableWebSearch = true,
        enableMemory = true,
        enableRecentChatsReference = true,
        workspaceId = "ws-1",
        workspaceSdcardMode = "READ_WRITE",
        workspaceShellStatus = "READY",
        sharedDirMounted = false,
        workspaceCwd = null,
        initialToolNames = tools,
        enabledSkillsSorted = listOf("a-skill", "b-skill"),
        localeTag = "zh-CN",
    )

    @Test
    fun `switching between provider and local search refreshes only stable instructions`() {
        val snapshot = ConversationPrefixCache().getOrCreate(Uuid.random(), baseKey(), true)
        val provider = ConversationPrefixCache.SearchCapabilities(true, false, false)
        val local = ConversationPrefixCache.SearchCapabilities(false, true, true)
        snapshot.freezeOrGetSystemPrompt({ "provider" }, { "initial" }, provider)
        fun switch(search: ConversationPrefixCache.SearchCapabilities, prompt: String) =
            snapshot.freezeOrGetSystemPrompt({ prompt }, { error("volatile state must stay pinned") }, search)
        assertEquals("local" to "initial", switch(local, "local"))
        assertEquals("local" to "initial", switch(local, "ignored"))
        assertEquals("provider" to "initial", switch(provider, "provider"))
    }

    @Test
    fun `setup and memory policy changes rebuild the cached prefix`() {
        val cache = ConversationPrefixCache()
        val id = Uuid.random()
        val key = baseKey()
        for (changed in listOf(
            key.copy(isSetupSession = true),
            key.copy(enableMemory = false),
            key.copy(useGlobalMemory = true),
            key.copy(enableRecentChatsReference = false),
            key.copy(memoryVersion = 1),
        )) {
            val original = cache.getOrCreate(id, key, false)
            val updated = cache.getOrCreate(id, changed, false)
            assertNotSame(original, updated)
            assertNotSame(updated, cache.getOrCreate(id, key, false))
        }
    }

    @Test
    fun `trimmed reminder anchors rebase current state once on a visible message`() {
        val snapshot = ConversationPrefixCache().getOrCreate(Uuid.random(), baseKey(), true)
        val first = Uuid.random()
        val last = Uuid.random()
        val original = "<bot_state>\nmode: A\npacks: none\n</bot_state>"
        val changed = original.replace("mode: A", "mode: B")
        val current = changed.replace("packs: none", "packs: workspace")
        snapshot.freezeOrGetSystemPrompt({ "stable" }, { original })
        snapshot.recordVolatileChangeIfFrozen(changed, first)
        snapshot.recordVolatileChangeIfFrozen(current, last)
        val expected = buildVolatileStateDeltaReminder(original, current)!!
        assertEquals(expected, snapshot.recordVolatileChangeIfFrozen(current, last, setOf(last)))
        assertEquals(emptyList<String>(), snapshot.remindersForAnchor(first))
        assertEquals(null, snapshot.recordVolatileChangeIfFrozen(current, last, setOf(last)))
        assertEquals(listOf(expected), snapshot.remindersForAnchor(last))
    }

    @Test
    fun `consecutive turns with unchanged config reuse exact pinned snapshot`() {
        val cache = ConversationPrefixCache()
        val convId = Uuid.parse("00000000-0000-0000-0000-000000000099")
        var day = LocalDate.of(2026, 11, 26)
        var battery = 85

        val turn1 = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(),
            isFreshTurn = true,
            dateProvider = { day },
            batteryProvider = { battery },
        )
        turn1.pinnedMemoryPrompt = "**Memories**\n[]"
        turn1.pinnedRecentChatsPrompt = "**Recent Chats**\n[]"

        // Simulate midnight rollover, battery drain, and memory/recent-chat edits before Turn 2
        day = LocalDate.of(2026, 11, 27)
        battery = 42

        val turn2 = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(),
            isFreshTurn = false,
            dateProvider = { day },
            batteryProvider = { battery },
        )

        assertSame(turn1, turn2)
        assertEquals(LocalDate.of(2026, 11, 26), turn2.pinnedDate)
        assertEquals(85, turn2.pinnedBatteryLevel)
        assertEquals("**Memories**\n[]", turn2.pinnedMemoryPrompt)
        assertEquals("**Recent Chats**\n[]", turn2.pinnedRecentChatsPrompt)
    }

    @Test
    fun `changing model, reasoning level, or tools invalidates snapshot`() {
        val cache = ConversationPrefixCache()
        val convId = Uuid.parse("00000000-0000-0000-0000-000000000098")
        val snap1 = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(),
            isFreshTurn = true,
            dateProvider = { LocalDate.of(2026, 11, 26) },
            batteryProvider = { 80 },
        )

        val snapModelChanged = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(modelId = "gpt-5"),
            isFreshTurn = false,
            dateProvider = { LocalDate.of(2026, 11, 27) },
            batteryProvider = { 70 },
        )
        assertNotSame(snap1, snapModelChanged)
        assertEquals(LocalDate.of(2026, 11, 27), snapModelChanged.pinnedDate)

        val snapReasoningChanged = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(modelId = "gpt-5", reasoning = ReasoningLevel.HIGH),
            isFreshTurn = false,
        )
        assertNotSame(snapModelChanged, snapReasoningChanged)

        val snapToolsChanged = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(modelId = "gpt-5", reasoning = ReasoningLevel.HIGH, tools = listOf("ask_user")),
            isFreshTurn = false,
        )
        assertNotSame(snapReasoningChanged, snapToolsChanged)
    }

    @Test
    fun `extractDiscoveredToolNamesFromSearchResult preserves returned order and ignores malformed payloads`() {
        val part = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "search_tools",
            input = """{"query":"sdcard"}""",
            output = listOf(
                UIMessagePart.Text("not-json"),
                UIMessagePart.Text(
                    """{"count":2,"tools":[{"name":"sdcard_read_file","category":"file"},{"name":"sdcard_list_files","category":"file"}]}"""
                ),
            ),
        )
        assertEquals(
            listOf("sdcard_read_file", "sdcard_list_files"),
            extractDiscoveredToolNamesFromSearchResult(part),
        )
    }

    @Test
    fun `frozen system prompt stays byte-identical while volatile changes emit anchored system_reminder deltas until idle refresh`() {
        val cache = ConversationPrefixCache()
        val convId = Uuid.parse("00000000-0000-0000-0000-000000000077")
        val twoHoursMs = 120 * 60_000L
        val t0 = 1_700_000_000_000L

        val initialVolatile = """
            <bot_state>
            permission_mode: AUTO_REVIEW
            enabled_packs: workspace
            workspace: Default (READY)
            </bot_state>

            <recent_tasks>
            Recent tasks (titles only; call `task_inspect(task_id)` for details):
            - [t1] Old task (succeeded)
            </recent_tasks>
        """.trimIndent()

        val snap1 = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(),
            isFreshTurn = true,
            idleRefreshMs = twoHoursMs,
            nowMs = t0,
        )
        val frozen1 = snap1.freezeOrGetSystemPrompt(
            stableBuilder = { "STABLE_V1" },
            volatileBuilder = { initialVolatile },
        )
        assertEquals("STABLE_V1" to initialVolatile, frozen1)

        // 10 minutes later: same epoch, system prompt MUST remain strictly frozen even if builders change!
        val snap2 = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(),
            isFreshTurn = false,
            idleRefreshMs = twoHoursMs,
            nowMs = t0 + 10 * 60_000L,
        )
        assertSame(snap1, snap2)
        val frozen2 = snap2.freezeOrGetSystemPrompt(
            stableBuilder = { "STABLE_MUTATED_SHOULD_NOT_APPLY" },
            volatileBuilder = { "VOLATILE_MUTATED_SHOULD_NOT_APPLY" },
        )
        assertEquals(frozen1, frozen2)

        val anchorTurn2 = Uuid.random()
        // Unchanged volatile state emits no reminder.
        assertEquals(null, snap2.recordVolatileChangeIfFrozen(initialVolatile, anchorTurn2))

        // Changed volatile state emits minimal <system_reminder> anchored to anchorTurn2.
        val updatedVolatile = """
            <bot_state>
            permission_mode: MANUAL
            enabled_packs: workspace, browser_interact
            workspace: Default (READY)
            </bot_state>

            <recent_tasks>
            Recent tasks (titles only; call `task_inspect(task_id)` for details):
            - [t1] Old task (succeeded)
            - [t2] Verify EPUB (succeeded)
            </recent_tasks>
        """.trimIndent()
        val delta = snap2.recordVolatileChangeIfFrozen(updatedVolatile, anchorTurn2)
        assertEquals(true, delta?.contains("<system_reminder>"))
        assertEquals(true, delta?.contains("permission_mode: MANUAL"))
        assertEquals(true, delta?.contains("enabled_packs: workspace, browser_interact"))
        assertEquals(false, delta?.contains("workspace: Default (READY)"))
        assertEquals(true, delta?.contains("- [t2] Verify EPUB (succeeded)"))
        assertEquals(false, delta?.contains("- [t1] Old task (succeeded)"))
        assertEquals(listOf(delta!!), snap2.remindersForAnchor(anchorTurn2))

        // Repeating the same updated volatile state emits no duplicate reminder.
        assertEquals(null, snap2.recordVolatileChangeIfFrozen(updatedVolatile, Uuid.random()))

        // After 2 hours of idle time (KV cache expired), a fresh snapshot allows updating the system prompt!
        val snapAfterIdle = cache.getOrCreate(
            conversationId = convId,
            configKey = baseKey(),
            isFreshTurn = false,
            idleRefreshMs = twoHoursMs,
            nowMs = t0 + 10 * 60_000L + twoHoursMs,
        )
        assertNotSame(snap2, snapAfterIdle)
        val refreshed = snapAfterIdle.freezeOrGetSystemPrompt(
            stableBuilder = { "STABLE_V2_AFTER_IDLE" },
            volatileBuilder = { updatedVolatile },
        )
        assertEquals("STABLE_V2_AFTER_IDLE" to updatedVolatile, refreshed)
        assertEquals(emptyList<String>(), snapAfterIdle.remindersForAnchor(anchorTurn2))
    }
}
