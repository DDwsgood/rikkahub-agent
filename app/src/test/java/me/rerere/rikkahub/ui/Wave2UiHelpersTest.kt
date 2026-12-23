package me.rerere.rikkahub.ui

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ContextArchiver
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantRegex
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.mainMemoryOwner
import me.rerere.rikkahub.ui.pages.bot.resolveCitationUrl
import me.rerere.rikkahub.ui.pages.chat.isMainBotChatSession
import me.rerere.rikkahub.ui.pages.chat.isTtsAutoPlayAllowedForSession
import me.rerere.rikkahub.ui.pages.chat.isVoiceModeAllowedForSession
import me.rerere.rikkahub.ui.pages.chat.resolveChatSessionKind
import me.rerere.rikkahub.ui.pages.extensions.addPromptKeyword
import me.rerere.rikkahub.ui.pages.extensions.isValidRegexPattern
import me.rerere.rikkahub.ui.pages.extensions.validateAssistantRegex
import me.rerere.rikkahub.ui.pages.extensions.skills.isEditableSkillTextFile
import me.rerere.rikkahub.ui.pages.extensions.workspace.RootfsInstallInputError
import me.rerere.rikkahub.ui.pages.extensions.workspace.isHttpsArchiveUrl
import me.rerere.rikkahub.ui.pages.extensions.workspace.isValidSha256Hex
import me.rerere.rikkahub.ui.pages.extensions.workspace.validateRootfsInstallInput
import me.rerere.rikkahub.ui.pages.setting.McpImportIssue
import me.rerere.rikkahub.ui.pages.setting.McpJsonImporter
import me.rerere.rikkahub.ui.pages.setting.McpValueError
import me.rerere.rikkahub.ui.pages.setting.isValidMcpHttpUrl
import me.rerere.rikkahub.ui.pages.setting.isValidMcpName
import me.rerere.rikkahub.ui.pages.setting.buildMcpEnvMap
import me.rerere.rikkahub.ui.pages.setting.normalizeMcpEnvEntries
import me.rerere.rikkahub.ui.pages.setting.validateMcpEnvDraft
import me.rerere.rikkahub.ui.pages.setting.validateMcpEnvEntries
import me.rerere.rikkahub.ui.pages.setting.validateMcpHeaderEntries
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotAssistant
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotChatModel
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotReasoning
import me.rerere.rikkahub.ui.pages.setting.bot.withMainBotModel
import me.rerere.rikkahub.ui.pages.setting.bot.withMainBotReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class Wave2UiHelpersTest {

    // --- Single-Bot helpers --------------------------------------------------------------

    @Test
    fun `main bot helpers ignore drifted assistantId and write DEFAULT_ASSISTANT_ID row`() {
        val main = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main", chatModelId = null)
        val driftedModelId = Uuid.random()
        val drifted = Assistant(id = Uuid.random(), name = "Old", chatModelId = driftedModelId)
        val modelId = Uuid.random()
        val settings = Settings(
            assistantId = drifted.id,
            assistants = listOf(main, drifted),
            chatModelId = Uuid.random(),
        )

        assertEquals(DEFAULT_ASSISTANT_ID, settings.mainBotAssistant().id)
        val updated = settings.withMainBotModel(modelId)
        assertEquals(modelId, updated.chatModelId)
        assertEquals(modelId, updated.assistants.first { it.id == DEFAULT_ASSISTANT_ID }.chatModelId)
        assertEquals(driftedModelId, updated.assistants.first { it.id == drifted.id }.chatModelId)
        assertFalse(updated.assistants.first { it.id == drifted.id }.chatModelId == modelId)

        val reasoned = updated.withMainBotReasoningLevel(modelId, ReasoningLevel.HIGH)
        assertEquals(ReasoningLevel.HIGH, reasoned.mainBotReasoning(reasoned.mainBotChatModel()))
        assertEquals(ReasoningLevel.HIGH, reasoned.modelReasoningLevels[modelId])
        assertEquals(ReasoningLevel.HIGH, reasoned.defaultChatReasoning)
    }

    @Test
    fun `main bot helpers fall back to current assistant row when DEFAULT row is missing`() {
        val legacy = Assistant(id = Uuid.random(), name = "Legacy")
        val settings = Settings(assistantId = legacy.id, assistants = listOf(legacy))
        assertEquals(legacy.id, settings.mainBotAssistant().id)
    }

    @Test
    fun `main memory owner switches between shared and bot-local stores`() {
        val shared = Settings(
            assistants = listOf(
                Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main", useGlobalMemory = true),
            ),
        )
        assertEquals(MemoryRepository.GLOBAL_MEMORY_ID, shared.mainMemoryOwner())

        val local = Settings(
            assistants = listOf(
                Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main", useGlobalMemory = false),
            ),
        )
        assertEquals(DEFAULT_ASSISTANT_ID.toString(), local.mainMemoryOwner())

        // Toggling back to shared restores the global library without losing the mapping.
        val backToShared = Settings(
            assistants = local.assistants.map { it.copy(useGlobalMemory = true) },
        )
        assertEquals(MemoryRepository.GLOBAL_MEMORY_ID, backToShared.mainMemoryOwner())
    }

    @Test
    fun `main tool options include run_js only when workspace or phone daily enabled`() {
        assertFalse(me.rerere.rikkahub.data.ai.tools.LocalToolOption.JsSkills in
            CapabilityPackCatalog.mainToolOptions(emptySet()))
        assertTrue(me.rerere.rikkahub.data.ai.tools.LocalToolOption.JsSkills in
            CapabilityPackCatalog.mainToolOptions(setOf(CapabilityPack.WORKSPACE)))
        assertTrue(me.rerere.rikkahub.data.ai.tools.LocalToolOption.JsSkills in
            CapabilityPackCatalog.mainToolOptions(setOf(CapabilityPack.PHONE_DAILY)))
        assertFalse(me.rerere.rikkahub.data.ai.tools.LocalToolOption.JsSkills in
            CapabilityPackCatalog.mainToolOptions(setOf(CapabilityPack.BROWSER_INTERACT)))
        assertTrue("run_js" in CapabilityPackCatalog.workerToolsForPack(CapabilityPack.WORKSPACE))
    }

    // --- SessionKind helpers -------------------------------------------------------------

    @Test
    fun `session kind resolution distinguishes main scratchpad task and ordinary forks`() {
        assertEquals(SessionKind.MAIN_BOT, resolveChatSessionKind(true, null))
        assertEquals(
            "persisted MAIN_BOT rows (Web-created/forked Main Bot conversations) resolve as Main Bot",
            SessionKind.MAIN_BOT,
            resolveChatSessionKind(false, SessionKind.MAIN_BOT),
        )
        assertEquals(SessionKind.MAIN_BOT, resolveChatSessionKind(true, SessionKind.MAIN_BOT))
        assertEquals(SessionKind.SCRATCHPAD, resolveChatSessionKind(false, SessionKind.SCRATCHPAD))
        assertEquals(SessionKind.TASK, resolveChatSessionKind(false, SessionKind.TASK))
        assertNull(resolveChatSessionKind(false, null))
        assertTrue(isMainBotChatSession(isMainBotById = true, sessionKind = null))
        assertTrue(isMainBotChatSession(isMainBotById = false, sessionKind = SessionKind.MAIN_BOT))
        assertTrue(ContextArchiver.ownsArchive(MAIN_BOT_CONVERSATION_ID))
        assertFalse(ContextArchiver.ownsArchive(Uuid.random()))
        assertFalse(isMainBotChatSession(isMainBotById = false, sessionKind = SessionKind.SCRATCHPAD))
        assertFalse(isMainBotChatSession(isMainBotById = false, sessionKind = SessionKind.TASK))
        assertFalse(isMainBotChatSession(isMainBotById = false, sessionKind = null))
        assertTrue(isVoiceModeAllowedForSession(null))
        assertTrue(isVoiceModeAllowedForSession(SessionKind.MAIN_BOT))
        assertFalse(isVoiceModeAllowedForSession(SessionKind.TASK))
        assertTrue(isTtsAutoPlayAllowedForSession(SessionKind.SCRATCHPAD))
        assertFalse(isTtsAutoPlayAllowedForSession(SessionKind.TASK))
    }

    // --- MCP import / editor validation --------------------------------------------------

    @Test
    fun `mcp name rejects empty and invalid chars`() {
        assertFalse(isValidMcpName(""))
        assertFalse(isValidMcpName("has space"))
        assertFalse(isValidMcpName("bad-name"))
        assertTrue(isValidMcpName("server1"))
    }

    @Test
    fun `mcp url requires http or https and valid host`() {
        assertTrue(isValidMcpHttpUrl("https://example.com/mcp"))
        assertTrue(isValidMcpHttpUrl("http://localhost:3000/sse"))
        assertFalse(isValidMcpHttpUrl(""))
        assertFalse(isValidMcpHttpUrl("ftp://example.com"))
        assertFalse(isValidMcpHttpUrl("https://exa mple.com"))
        assertFalse(isValidMcpHttpUrl("not a url"))
    }

    @Test
    fun `mcp header and env validation reject blank duplicate invalid and control chars`() {
        assertNull(validateMcpHeaderEntries(listOf("Authorization" to "Bearer x")))
        assertEquals(McpValueError.BlankKey, validateMcpHeaderEntries(listOf("" to "x")))
        assertEquals(McpValueError.DuplicateKey, validateMcpHeaderEntries(listOf("X-A" to "1", "x-a" to "2")))
        assertEquals(McpValueError.InvalidHeaderName, validateMcpHeaderEntries(listOf("Bad Name" to "1")))
        assertEquals(McpValueError.ControlCharacter, validateMcpHeaderEntries(listOf("X-A" to "a\r\nb")))
        assertNull(validateMcpHeaderEntries(listOf("X-A" to "a\tb")))
        assertNull(validateMcpEnvEntries(listOf("PATH" to "/bin")))
        assertEquals(McpValueError.DuplicateKey, validateMcpEnvEntries(listOf("A" to "1", "A" to "2")))
        assertEquals(McpValueError.BlankKey, validateMcpEnvEntries(listOf(" " to "1")))
        assertEquals(McpValueError.ControlCharacter, validateMcpEnvEntries(listOf("A" to "x\u0000y")))
    }

    @Test
    fun `mcp env draft validation blocks duplicates and trim collisions before save`() {
        assertEquals(
            McpValueError.DuplicateKey,
            validateMcpEnvDraft(listOf("FOO" to "1", "FOO" to "2")),
        )
        assertEquals(
            McpValueError.DuplicateKey,
            validateMcpEnvDraft(listOf("FOO" to "1", " FOO " to "2")),
        )
        assertEquals(
            McpValueError.BlankKey,
            validateMcpEnvDraft(listOf("   " to "1")),
        )
        assertEquals(
            McpValueError.ControlCharacter,
            validateMcpEnvDraft(listOf("A" to "x\u0000y")),
        )
        assertEquals(
            McpValueError.ControlCharacter,
            validateMcpEnvDraft(listOf("A\t" to "1")),
        )
        assertNull(validateMcpEnvDraft(listOf(" FOO " to "1", "BAR" to "2")))
        assertEquals(
            listOf("FOO" to "1", "BAR" to "2"),
            normalizeMcpEnvEntries(listOf(" FOO " to "1", "BAR" to "2")),
        )
        assertNull(
            "trim collision must refuse to build a lossy persisted env map",
            buildMcpEnvMap(listOf("FOO" to "1", " FOO " to "2")),
        )
        assertNull(buildMcpEnvMap(listOf("FOO" to "1", "FOO" to "2")))
        assertEquals(
            mapOf("FOO" to "1", "BAR" to "2"),
            buildMcpEnvMap(listOf(" FOO " to "1", "BAR" to "2")),
        )
    }

    @Test
    fun `mcp json import infers stdio default workspace and reports partial issues`() {
        val workspaceId = "11111111-1111-4111-8111-111111111111"
        val json = """
            {
              "mcpServers": {
                "stdioServer": {
                  "command": "node",
                  "args": ["server.js"],
                  "env": {"A": "1"}
                },
                "goodHttp": {
                  "url": "https://example.com/mcp",
                  "headers": {"Authorization": "Bearer token"}
                },
                "bad name": {"url": "https://example.com/mcp"},
                "badUrl": {"type": "sse", "url": "ftp://example.com"},
                "badHeaders": {"url": "https://example.com/mcp", "headers": "not-an-object"}
              }
            }
        """.trimIndent()
        val result = McpJsonImporter(
            defaultWorkspaceId = workspaceId,
            validWorkspaceIds = setOf(workspaceId),
        ).parse(json)

        assertEquals(2, result.configs.size)
        val stdio = result.configs.filterIsInstance<McpServerConfig.StdioTransportServer>().single()
        assertEquals("stdioServer", stdio.commonOptions.name)
        assertEquals(workspaceId, stdio.workspaceId)
        assertEquals("node", stdio.command)
        assertEquals(listOf("server.js"), stdio.args)
        val http = result.configs.filterIsInstance<McpServerConfig.StreamableHTTPServer>().single()
        assertEquals("https://example.com/mcp", http.url)
        assertTrue(result.issues.any { it is McpImportIssue.InvalidName })
        assertTrue(result.issues.any { it is McpImportIssue.InvalidUrl })
        assertTrue(result.issues.any { it is McpImportIssue.InvalidFields })
    }

    @Test
    fun `mcp json import rejects duplicates and missing workspace without crashing`() {
        val json = """
            {"mcpServers": {
              "dup": {"url": "https://example.com/a"},
              "DUP": {"url": "https://example.com/b"},
              "stdioNoWorkspace": {"type": "stdio", "command": "node"},
              "missingCommand": {"type": "stdio", "workspace_id": "ws"}
            }}
        """.trimIndent()
        val result = McpJsonImporter().parse(json)
        assertEquals(1, result.configs.size)
        assertTrue(result.issues.any { it is McpImportIssue.DuplicateName })
        assertTrue(result.issues.any { it is McpImportIssue.WorkspaceRequired })
        assertTrue(result.issues.any { it is McpImportIssue.CommandRequired })
    }

    @Test
    fun `mcp export round trips through importer`() {
        val workspaceId = "22222222-2222-4222-8222-222222222222"
        val configs = listOf(
            McpServerConfig.StreamableHTTPServer(
                commonOptions = me.rerere.rikkahub.data.ai.mcp.McpCommonOptions(
                    name = "web",
                    headers = listOf("Authorization" to "Bearer x"),
                ),
                url = "https://example.com/mcp",
            ),
            McpServerConfig.StdioTransportServer(
                commonOptions = me.rerere.rikkahub.data.ai.mcp.McpCommonOptions(name = "local"),
                workspaceId = workspaceId,
                command = "node",
                args = listOf("a.js"),
                env = mapOf("K" to "V"),
            ),
        )
        val importer = McpJsonImporter(
            defaultWorkspaceId = workspaceId,
            validWorkspaceIds = setOf(workspaceId),
        )
        val exported = importer.export(configs)
        val parsed = importer.parse(exported)
        assertTrue(parsed.issues.isEmpty())
        assertEquals(2, parsed.configs.size)
        val web = parsed.configs.filterIsInstance<McpServerConfig.StreamableHTTPServer>().single()
        val local = parsed.configs.filterIsInstance<McpServerConfig.StdioTransportServer>().single()
        assertEquals("web", web.commonOptions.name)
        assertEquals("https://example.com/mcp", web.url)
        assertEquals(workspaceId, local.workspaceId)
    }

    // --- Workspace rootfs validation -----------------------------------------------------

    @Test
    fun `rootfs install input requires https and sha for custom urls`() {
        val goodSha = "a".repeat(64)
        assertTrue(isHttpsArchiveUrl("https://example.com/rootfs.tar.gz"))
        assertFalse(isHttpsArchiveUrl("http://example.com/rootfs.tar.gz"))
        assertFalse(isHttpsArchiveUrl("https://exa mple.com/rootfs.tar.gz"))
        assertTrue(isValidSha256Hex(goodSha))
        assertFalse(isValidSha256Hex("xyz"))
        assertEquals(
            RootfsInstallInputError.None,
            validateRootfsInstallInput("https://example.com/a.tar.gz", "", builtinSha256 = goodSha),
        )
        assertEquals(
            RootfsInstallInputError.Sha256Required,
            validateRootfsInstallInput("https://example.com/a.tar.gz", "", builtinSha256 = null),
        )
        assertEquals(
            RootfsInstallInputError.Sha256Invalid,
            validateRootfsInstallInput("https://example.com/a.tar.gz", "bad", builtinSha256 = null),
        )
        assertEquals(
            RootfsInstallInputError.InvalidUrl,
            validateRootfsInstallInput("http://example.com/a.tar.gz", goodSha, builtinSha256 = null),
        )
    }

    // --- Prompt / regex validation -------------------------------------------------------

    @Test
    fun `prompt keyword helper rejects blank and duplicates and trims`() {
        assertEquals(listOf("a", "b"), addPromptKeyword(listOf("a"), " b "))
        assertNull(addPromptKeyword(listOf("a"), " a "))
        assertNull(addPromptKeyword(listOf("a"), "   "))
        assertTrue(isValidRegexPattern("foo.*bar"))
        assertFalse(isValidRegexPattern("("))
        assertTrue(validateAssistantRegex(AssistantRegex(id = Uuid.random(), name = "r", findRegex = "a+")))
        assertFalse(validateAssistantRegex(AssistantRegex(id = Uuid.random(), name = "", findRegex = "a+")))
        assertFalse(validateAssistantRegex(AssistantRegex(id = Uuid.random(), name = "r", findRegex = "(")))
    }

    // --- Skill editor / citations --------------------------------------------------------

    @Test
    fun `only text-like skill files are editable`() {
        assertTrue(isEditableSkillTextFile("SKILL.md"))
        assertTrue(isEditableSkillTextFile("scripts/index.js"))
        assertFalse(isEditableSkillTextFile("assets/chart.umd.js.min")) // extension is min
        assertFalse(isEditableSkillTextFile("assets/image.png"))
    }

    @Test
    fun `citation resolver finds url in search_web tool output`() {
        val toolOutput = """{"items":[{"id":"c1","url":"https://example.com/one"}]}"""
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "t1",
                    toolName = "search_web",
                    input = "{}",
                    output = listOf(UIMessagePart.Text(toolOutput)),
                )
            ),
        )
        assertEquals("https://example.com/one", resolveCitationUrl(listOf(message), "c1"))
        assertNull(resolveCitationUrl(listOf(message), "missing"))
    }
}
