package me.rerere.rikkahub.data.bot

import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class BotPromptsTest {

    @Test
    fun `buildCategorizedMemoryPrompt returns empty string for empty list`() {
        assertEquals("", BotPrompts.buildCategorizedMemoryPrompt(emptyList()))
    }

    @Test
    fun `buildCategorizedMemoryPrompt groups into 4 categories with pinned first and IDs exposed`() {
        val memories = listOf(
            AssistantMemory(id = 10, content = "Weekly review every Sunday", category = "routines", pinned = false, updatedAtMs = 100L),
            AssistantMemory(id = 2, content = "Prefers concise replies", category = "preferences", pinned = false, updatedAtMs = 500L),
            AssistantMemory(id = 3, content = "Always answer in Chinese", category = "preferences", pinned = true, updatedAtMs = 100L),
            AssistantMemory(id = 7, content = "Chose Room v32 dual-path migration", category = "decisions", pinned = true, updatedAtMs = 200L),
            AssistantMemory(id = 5, content = "Building RikkaHub Bot", category = "projects", pinned = false, updatedAtMs = 300L),
            AssistantMemory(id = 9, content = "Unknown category falls back", category = "legacy_misc", pinned = false, updatedAtMs = 50L),
        )

        val prompt = BotPrompts.buildCategorizedMemoryPrompt(memories)

        assertTrue(prompt.startsWith("<bot_notes>"))
        assertTrue(prompt.endsWith("</bot_notes>"))

        val prefIdx = prompt.indexOf("### preferences")
        val projIdx = prompt.indexOf("### projects")
        val routIdx = prompt.indexOf("### routines")
        val decIdx = prompt.indexOf("### decisions")
        assertTrue(prefIdx > 0)
        assertTrue(prefIdx < projIdx)
        assertTrue(projIdx < routIdx)
        assertTrue(routIdx < decIdx)

        // Pinned entry must precede unpinned entries even with older updatedAtMs
        val pinnedPrefIdx = prompt.indexOf("- [id=3] [pinned] Always answer in Chinese")
        val unpinnedPrefIdx = prompt.indexOf("- [id=2] Prefers concise replies")
        val fallbackPrefIdx = prompt.indexOf("- [id=9] Unknown category falls back")
        assertTrue(pinnedPrefIdx in prefIdx until projIdx)
        assertTrue(pinnedPrefIdx < unpinnedPrefIdx)
        assertTrue(unpinnedPrefIdx < fallbackPrefIdx)

        // IDs exposed for all categories
        assertTrue(prompt.contains("- [id=5] Building RikkaHub Bot"))
        assertTrue(prompt.contains("- [id=10] Weekly review every Sunday"))
        assertTrue(prompt.contains("- [id=7] [pinned] Chose Room v32 dual-path migration"))
    }

    @Test
    fun `buildMainBotStablePrompt covers orchestrator rules and stays byte-identical`() {
        val base1 = BotPrompts.buildMainBotStablePrompt()
        val base2 = BotPrompts.buildMainBotStablePrompt("   ")
        assertEquals(base1, base2)
        assertFalse(base1.contains("# Persona & Custom Instructions"))

        assertTrue(base1.startsWith("You are Rikkahub Bot"))
        assertTrue(base1.contains("task_dispatch"))
        assertTrue(base1.contains("task_wait"))
        assertTrue(base1.contains("`fast`"))
        assertTrue(base1.contains("`balanced`"))
        assertTrue(base1.contains("`deep`"))
        assertTrue(base1.contains("non-scientific, non-coding"))
        assertTrue(base1.contains("extremely difficult"))
        assertTrue(base1.contains("Never do pre-task reconnaissance"))
        assertTrue(base1.contains("never attempt to handle the task yourself"))
        assertTrue(base1.contains("task_ask_clarification"))
        assertTrue(base1.contains("task_request_capability"))
        assertTrue(base1.contains("memory_search"))
        assertTrue(base1.contains("memory_tool"))
        assertTrue(base1.contains("<core_memory>"))
        assertTrue(base1.contains("<recent_tasks>"))
        assertTrue(base1.contains("<artifact id=\"art_xxx\" />"))
        assertTrue(base1.contains("Never rewrite, copy, inline, or regenerate a worker's `rikka-ui` HTML/CSS/JS"))

        val withSoul = BotPrompts.buildMainBotStablePrompt("Speak like a calm senior systems architect.")
        assertTrue(withSoul.startsWith(base1))
        assertTrue(withSoul.contains("# Persona & Custom Instructions"))
        assertTrue(withSoul.contains("Speak like a calm senior systems architect."))
    }

    @Test
    fun `buildMainBotDynamicState emits deterministic bot_state block`() {
        val stateA = BotPrompts.buildMainBotDynamicState(
            permissionMode = "ask",
            enabledPacks = setOf(CapabilityPack.PRIVACY_EXTERNAL, CapabilityPack.WORKSPACE),
            fastModelLabel = "gemini-2.5-flash",
            mainModelLabel = "claude-sonnet-4",
            deepModelLabel = "o3-high",
            workspaceSummary = "/workspace ready (Python 3.12, Node 22)",
        )
        val stateB = BotPrompts.buildMainBotDynamicState(
            permissionMode = "ask",
            enabledPacks = linkedSetOf(CapabilityPack.WORKSPACE, CapabilityPack.PRIVACY_EXTERNAL),
            fastModelLabel = "gemini-2.5-flash",
            mainModelLabel = "claude-sonnet-4",
            deepModelLabel = "o3-high",
            workspaceSummary = "/workspace ready (Python 3.12, Node 22)",
        )

        assertEquals(stateA, stateB)
        assertTrue(stateA.startsWith("<bot_state>"))
        assertTrue(stateA.endsWith("</bot_state>"))
        assertTrue(stateA.contains("permission_mode: ask"))
        assertTrue(stateA.contains("enabled_packs: workspace, privacy_external"))
        assertTrue(stateA.contains("models: fast=gemini-2.5-flash | balanced=claude-sonnet-4 | deep=o3-high"))
        assertTrue(stateA.contains("workspace: /workspace ready (Python 3.12, Node 22)"))

        val emptyPacks = BotPrompts.buildMainBotDynamicState(
            permissionMode = "strict",
            enabledPacks = emptySet(),
            fastModelLabel = "",
            mainModelLabel = "main",
            deepModelLabel = "",
            workspaceSummary = "",
        )
        assertTrue(emptyPacks.contains("enabled_packs: none"))
        assertFalse(emptyPacks.contains("baseline web-read"))
        assertTrue(emptyPacks.contains("workspace: not initialized"))
    }

    @Test
    fun `buildTaskWorkerStablePrompt omits IntelligentUi for INTERNAL_REPORT`() {
        val prompt = BotPrompts.buildTaskWorkerStablePrompt(
            presentationMode = TaskPresentationMode.INTERNAL_REPORT,
            webSearchEnabled = true,
        )

        assertFalse(prompt.contains("Rikkahub Bot"))
        assertTrue(prompt.contains("task_ask_clarification"))
        assertTrue(prompt.contains("can_parent_answer"))
        assertTrue(prompt.contains("task_request_capability"))
        assertTrue(prompt.contains("task_report(status, summary, artifacts)"))
        assertTrue(prompt.contains("offload bulk logs/data/code"))
        assertTrue(prompt.contains("`internal_report`"))
        assertFalse(prompt.contains("## Visual & Interactive Output"))
        assertFalse(prompt.contains("### Layer 2 — Sandboxed `rikka-ui`"))
    }

    @Test
    fun `buildTaskWorkerStablePrompt appends IntelligentUi ONLY for DIRECT_DELIVERABLE`() {
        val withWeb = BotPrompts.buildTaskWorkerStablePrompt(
            presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
            webSearchEnabled = true,
        )
        val withoutWeb = BotPrompts.buildTaskWorkerStablePrompt(
            presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
            webSearchEnabled = false,
        )

        assertTrue(withWeb.contains("`direct_deliverable`"))
        assertTrue(withWeb.contains("## Visual & Interactive Output (Rich UI + `rikka-ui`)"))
        assertTrue(withWeb.contains("### Layer 2 — Sandboxed `rikka-ui` Components"))
        assertTrue(withWeb.contains("[citation,domain.com](id)"))

        assertTrue(withoutWeb.contains("## Visual & Interactive Output (Rich UI + `rikka-ui`)"))
        assertFalse(withoutWeb.contains("[citation,domain.com](id)"))
        assertTrue(withoutWeb.contains("Never fabricate external URLs"))
    }

    @Test
    fun `buildTaskWorkerDynamicContext formats brief, optional context slice, and execution env`() {
        val full = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Benchmark SQLite query plans",
            contextSlice = "User targets Android API 26+.",
            grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            workspaceCwd = "/workspace/bench",
            maxTrips = 15,
        )
        assertTrue(full.contains("<task_brief>\nBenchmark SQLite query plans\n</task_brief>"))
        assertTrue(full.contains("<context_slice>\nUser targets Android API 26+.\n</context_slice>"))
        assertTrue(full.contains("granted_packs: workspace, phone_daily"))
        assertFalse(full.contains("baseline web-read"))
        assertTrue(full.contains("workspace_cwd: /workspace/bench"))
        assertFalse(full.contains("max_trips:"))

        val minimal = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Fetch weather summary",
            contextSlice = "   ",
            grantedPacks = emptySet(),
            workspaceCwd = null,
            maxTrips = 8,
        )
        assertFalse(minimal.contains("<context_slice>"))
        assertTrue(minimal.contains("granted_packs: none"))
        assertFalse(minimal.contains("baseline web-read"))
        assertTrue(minimal.contains("workspace_cwd: none"))
        assertFalse(minimal.contains("max_trips:"))
    }

    @Test
    fun `degradeArtifactTagsForPlainText converts self-closing, paired, and missing artifacts cleanly`() {
        val taskId = Uuid.parse("00000000-0000-4000-8000-000000000001")
        val artifacts = mapOf(
            "art_link" to TaskArtifact(
                id = "art_link",
                taskConversationId = taskId,
                type = ArtifactType.URL,
                title = "Release Notes",
                description = "Highlights for v2.4",
                uriOrPath = "https://example.com/v2.4",
            ),
            "art_ui" to TaskArtifact(
                id = "art_ui",
                taskConversationId = taskId,
                type = ArtifactType.RIKKA_UI,
                title = "Q4 Revenue Dashboard",
                description = "Interactive regional chart",
                content = "<div class=\"w-card\">chart</div>",
            ),
            "art_img" to TaskArtifact(
                id = "art_img",
                taskConversationId = taskId,
                type = ArtifactType.IMAGE,
                title = "Latency Plot",
                description = "",
                uriOrPath = "/workspace/latency.png",
            ),
        )

        val input = """
            已完成分析，以下是产物：
            <artifact id="art_link" />
            <artifact id="art_ui"></artifact>
            <ARTIFACT type="image" id='art_img' />
            缺失引用：<artifact id="art_missing" />
        """.trimIndent()

        val degraded = degradeArtifactTagsForPlainText(input) { artifacts[it] }

        val expected = """
            已完成分析，以下是产物：
            [Release Notes] Highlights for v2.4 (https://example.com/v2.4)
            [Q4 Revenue Dashboard] Interactive regional chart
            [Latency Plot] (/workspace/latency.png)
            缺失引用：[产物 #art_missing]
        """.trimIndent()

        assertEquals(expected, degraded)
    }
}
