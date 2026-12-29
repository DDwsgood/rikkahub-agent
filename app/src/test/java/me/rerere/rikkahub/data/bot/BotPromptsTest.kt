package me.rerere.rikkahub.data.bot

import me.rerere.rikkahub.data.ai.IntelligentUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class BotPromptsTest {

    @Test
    fun `buildMainBotStablePrompt covers orchestrator rules and stays byte-identical`() {
        val base1 = BotPrompts.buildMainBotStablePrompt()
        val base2 = BotPrompts.buildMainBotStablePrompt("   ")
        assertEquals(base1, base2)
        assertFalse(base1.contains("# Persona & Custom Instructions"))

        assertTrue(base1.startsWith("You are Rikkahub Bot"))
        assertTrue(base1.contains("task_dispatch"))
        assertTrue(base1.contains("Main Bot vs. Worker"))
        assertTrue(base1.contains("Never do pre-task reconnaissance"))
        assertTrue(base1.contains("memory_search"))
        assertTrue(base1.contains("memory_tool"))
        assertTrue(base1.contains("<core_memory>"))
        assertTrue(base1.contains("<recent_tasks>"))
        assertTrue(base1.contains("<artifact id=\"art_xxx\" />"))
        assertTrue(base1.contains("You own all visual & interactive `rikka-ui` presentation"))
        assertTrue(base1.contains("expose_to_parent"))
        assertTrue(base1.contains("workspace_shell"))
        assertTrue(base1.contains("full workspace toolchain"))
        assertTrue(base1.contains("same file tools"))
        assertTrue(base1.contains("share the full"))
        assertTrue(base1.contains("persistent settings"))
        assertTrue(base1.contains("global packages"))
        assertTrue(base1.contains("are not mounted"))
        assertFalse(base1.contains("minimal Alpine", ignoreCase = true))
        assertFalse(base1.contains("fresh Alpine", ignoreCase = true))
        assertFalse(base1.contains("title is forwarded", ignoreCase = true))
        assertFalse(base1.contains("title will be passed", ignoreCase = true))
        assertFalse(base1.contains("minimum", ignoreCase = true))
        assertFalse(base1.contains("browser_interact` (stateful WebView, high-risk)"))
        assertFalse(base1.contains("Worker baseline with NO packs"))
        assertFalse(base1.contains("Main Bot direct local tools"))

        val withSoul = BotPrompts.buildMainBotStablePrompt("Speak like a calm senior systems architect.")
        assertTrue(withSoul.startsWith(base1))
        assertTrue(withSoul.contains("# Persona & Custom Instructions"))
        assertTrue(withSoul.contains("Speak like a calm senior systems architect."))
    }

    @Test
    fun `main bot includes the full native UI guide once for interactive replies only`() {
        for (web in listOf(false, true)) {
            val prompt = BotPrompts.buildMainBotStablePrompt("Custom persona", webSearchEnabled = web)
            val guide = IntelligentUi.buildPrompt(web).trimEnd()
            assertTrue(prompt.contains(guide))
            assertEquals(prompt.indexOf(guide), prompt.lastIndexOf(guide))
            assertTrue(prompt.endsWith("Custom persona"))
        }
        val external = BotPrompts.buildMainBotStablePrompt(includeRikkaUi = false, webSearchEnabled = true)
        assertFalse(external.contains("## Visual & Interactive Output"))
        assertTrue(external.contains("<artifact id=\"art_xxx\" />"))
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
    fun `buildTaskWorkerStablePrompt is concise, deduplicated, and never mentions rikka-ui`() {
        for (mode in TaskPresentationMode.entries) {
            for (web in listOf(false, true)) {
                val prompt = BotPrompts.buildTaskWorkerStablePrompt(
                    presentationMode = mode,
                    webSearchEnabled = web,
                )
                assertFalse(prompt.contains("Rikkahub Bot"))
                assertTrue(prompt.contains("<user_request_verbatim>"))
                assertTrue(prompt.contains("/tmp"))
                assertTrue(prompt.contains("workspace_shell"))
                assertTrue(prompt.contains("full workspace toolchain"))
                assertTrue(prompt.contains("shared"))
                assertTrue(prompt.contains("persistent settings"))
                assertTrue(prompt.contains("global packages"))
                assertTrue(prompt.contains("are not mounted"))
                assertTrue(prompt.contains("python3"))
                assertTrue(prompt.contains("If your tools include workspace file/shell tools"))
                assertFalse(prompt.contains("fresh Alpine", ignoreCase = true))
                assertFalse(prompt.contains("minimal Alpine", ignoreCase = true))
                assertFalse(prompt.contains("Keep only projects you expect to persist in `/workspace`"))
                assertFalse(prompt.contains("check for `python3` before use", ignoreCase = true))
                assertTrue(prompt.contains("expose_to_parent=true"))
                assertTrue(prompt.contains("final direct assistant reply IS your task summary"))
                assertFalse(prompt.contains("rikka-ui", ignoreCase = true))
                assertFalse(prompt.contains("rikka_ui", ignoreCase = true))
                assertFalse(prompt.contains("## Visual & Interactive Output"))
                assertFalse(prompt.contains("STRICT ZERO-HTML / ZERO-CSS / ZERO-JS BOUNDARY"))
            }
        }
    }

    @Test
    fun `buildTaskWorkerDynamicContext formats verbatim request, scope note, context slice, and slim execution env`() {
        val withVerbatim = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Handle only Part A",
            contextSlice = "User targets Android API 26+.",
            grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            workspaceCwd = "/workspace/bench",
            userContextVerbatim = "Check /sdcard/book.epub and summarize chapter 1",
            sdcardAccessMode = "read_only",
            taskTitle = "Summarize EPUB Chapter 1",
            continuousSessionNotice = "Call conversation_history(conversation_id=\"parent\") if context is incomplete.",
        )
        assertTrue(withVerbatim.contains("<task_title>\nSummarize EPUB Chapter 1\n</task_title>"))
        assertTrue(withVerbatim.contains("<user_request_verbatim>\nCheck /sdcard/book.epub and summarize chapter 1\n</user_request_verbatim>"))
        assertTrue(withVerbatim.contains("<scope_note>\nHandle only Part A\n</scope_note>"))
        assertFalse(withVerbatim.contains("<task_brief>"))
        assertTrue(withVerbatim.contains("<context_slice>\nUser targets Android API 26+.\n</context_slice>"))
        assertTrue(withVerbatim.contains("<context_notice>\nCall conversation_history(conversation_id=\"parent\") if context is incomplete.\n</context_notice>"))
        assertTrue(withVerbatim.contains("granted_packs: workspace, phone_daily"))
        assertTrue(withVerbatim.contains("workspace_cwd: /workspace/bench"))
        assertTrue(withVerbatim.contains("sdcard_access: read_only"))
        assertFalse(withVerbatim.contains("granted_pack_tools:"))
        assertFalse(withVerbatim.contains("baseline_tool_names:"))
        assertFalse(withVerbatim.contains("max_trips:"))

        val cronBriefOnly = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Fetch weather summary",
            contextSlice = "   ",
            grantedPacks = emptySet(),
            workspaceCwd = null,
            sdcardAccessMode = "read_only",
        )
        assertFalse(cronBriefOnly.contains("<task_title>"))
        assertFalse(cronBriefOnly.contains("<user_request_verbatim>"))
        assertFalse(cronBriefOnly.contains("<context_notice>"))
        assertTrue(cronBriefOnly.contains("<task_brief>\nFetch weather summary\n</task_brief>"))
        assertFalse(cronBriefOnly.contains("<context_slice>"))
        assertTrue(cronBriefOnly.contains("granted_packs: none"))
        assertFalse(cronBriefOnly.contains("workspace_cwd:"))
        assertFalse(cronBriefOnly.contains("sdcard_access:"))
        assertFalse(cronBriefOnly.contains("granted_pack_tools:"))
        assertFalse(cronBriefOnly.contains("baseline_tool_names:"))

        // A persisted workspaceCwd must not be advertised to a task without the WORKSPACE pack
        // (worker without workspace starts in shared /tmp).
        val scratchWithoutWorkspace = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Scratch task",
            grantedPacks = emptySet(),
            workspaceCwd = "/workspace/bench",
            sdcardAccessMode = "read_only",
        )
        assertTrue(scratchWithoutWorkspace.contains("granted_packs: none"))
        assertFalse(scratchWithoutWorkspace.contains("workspace_cwd:"))
        assertFalse(scratchWithoutWorkspace.contains("sdcard_access:"))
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
