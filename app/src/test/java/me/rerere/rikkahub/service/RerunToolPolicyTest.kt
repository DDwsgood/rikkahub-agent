package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class RerunToolPolicyTest {

    private fun task(
        id: Uuid,
        kind: SessionKind = SessionKind.TASK,
        granted: Set<CapabilityPack> = emptySet(),
        oneTime: Set<CapabilityPack> = emptySet(),
    ) = TaskSession(
        conversationId = id,
        parentConversationId = MAIN_BOT_CONVERSATION_ID,
        agentRunId = null,
        sessionKind = kind,
        triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = "t",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = granted,
        oneTimeExceptionPacks = oneTime,
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = TaskSessionStatus.RUNNING,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    @Test
    fun `bot mode unscoped non-main session uses strict empty packs and blocks workspace and mcp`() {
        val conversationId = Uuid.random()
        val policy = resolveSessionToolPolicy(
            conversationId = conversationId,
            row = null,
            botModeMigrated = true,
        )
        assertFalse(policy.isMainBotSession)
        assertFalse(policy.isScratchpadSession)
        assertTrue(policy.isBotUnscopedSession)
        assertTrue(policy.usesPackTools)
        assertEquals(null, policy.activeTaskSession)

        val global = setOf(
            CapabilityPack.WORKSPACE,
            CapabilityPack.PHONE_DAILY,
            CapabilityPack.PRIVACY_EXTERNAL,
        )
        val packs = resolveEffectivePacksForSession(policy, global)
        assertTrue(packs.isEmpty())
        assertFalse(allowsWorkspaceToolsForPolicy(policy, packs))
        assertFalse(allowsMcpToolsForPolicy(policy, packs))
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("workspace_shell", packs))
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("sdcard_read_file", packs))
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("mcp__abc_github__list", packs))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("search_web", packs))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("run_js", packs))
    }

    @Test
    fun `legacy mode non-bot rowless session keeps legacy full surface`() {
        val policy = resolveSessionToolPolicy(Uuid.random(), row = null, botModeMigrated = false)
        assertFalse(policy.usesPackTools)
        assertTrue(allowsWorkspaceToolsForPolicy(policy, packs = null))
        assertTrue(allowsMcpToolsForPolicy(policy, packs = null))
    }

    @Test
    fun `task session effective packs include one-time exceptions even when global pack is off`() {
        val id = Uuid.random()
        val row = task(
            id,
            granted = setOf(CapabilityPack.WORKSPACE),
            oneTime = setOf(CapabilityPack.PRIVACY_EXTERNAL),
        )
        val policy = resolveSessionToolPolicy(id, row, botModeMigrated = true)
        assertTrue(policy.usesPackTools)
        assertEquals(row, policy.activeTaskSession)

        val effective = resolveEffectivePacksForSession(
            policy,
            liveGlobalEnabledPacks = setOf(CapabilityPack.WORKSPACE),
            liveTrackedAuthorizedPacks = null,
        )
        assertEquals(
            setOf(CapabilityPack.WORKSPACE, CapabilityPack.PRIVACY_EXTERNAL),
            effective,
        )
        assertTrue(allowsWorkspaceToolsForPolicy(policy, effective))
        assertTrue(allowsMcpToolsForPolicy(policy, effective))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("workspace_shell", effective))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("mcp__abc_github__list", effective))
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("browser_click", effective))

        // Tracked engine result (already includes live one-time revocation) wins verbatim.
        val tracked = resolveEffectivePacksForSession(
            policy,
            liveGlobalEnabledPacks = setOf(CapabilityPack.WORKSPACE),
            liveTrackedAuthorizedPacks = setOf(CapabilityPack.BROWSER_INTERACT),
        )
        assertEquals(setOf(CapabilityPack.BROWSER_INTERACT), tracked)
    }

    @Test
    fun `scratchpad uses global packs and main bot is never pack scoped`() {
        val scratchId = Uuid.random()
        val scratchPolicy = resolveSessionToolPolicy(
            scratchId,
            task(scratchId, kind = SessionKind.SCRATCHPAD),
            botModeMigrated = true,
        )
        assertTrue(scratchPolicy.isScratchpadSession)
        assertTrue(scratchPolicy.usesPackTools)
        val global = setOf(CapabilityPack.PHONE_DAILY)
        assertEquals(
            global,
            resolveEffectivePacksForSession(scratchPolicy, liveGlobalEnabledPacks = global),
        )
        assertFalse(allowsWorkspaceToolsForPolicy(scratchPolicy, global))
        assertFalse(allowsMcpToolsForPolicy(scratchPolicy, global))

        val mainRow = task(MAIN_BOT_CONVERSATION_ID, kind = SessionKind.MAIN_BOT)
        val mainPolicy = resolveSessionToolPolicy(
            MAIN_BOT_CONVERSATION_ID,
            mainRow,
            botModeMigrated = true,
        )
        assertTrue(mainPolicy.isMainBotSession)
        assertFalse(mainPolicy.usesPackTools)
        assertFalse(allowsWorkspaceToolsForPolicy(mainPolicy, emptySet()))
        assertFalse(allowsMcpToolsForPolicy(mainPolicy, emptySet()))
    }

    @Test
    fun `main bot conversation resolves the pinned default assistant row over legacy drift`() {
        val legacy = me.rerere.rikkahub.data.model.Assistant(
            id = Uuid.random(),
            name = "Legacy",
            chatModelId = Uuid.random(),
        )
        val pinned = me.rerere.rikkahub.data.model.Assistant(
            id = me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID,
            name = "Bot",
        )
        val settings = Settings(
            assistantId = legacy.id,
            assistants = listOf(legacy, pinned),
        )
        assertEquals(
            pinned.id,
            resolveConversationAssistant(settings, MAIN_BOT_CONVERSATION_ID, legacy.id).id,
        )
        val otherConversation = Uuid.random()
        assertEquals(
            legacy.id,
            resolveConversationAssistant(settings, otherConversation, legacy.id).id,
        )
        // Missing DEFAULT row falls back to the conversation's assistant / current assistant.
        val withoutDefault = settings.copy(assistants = listOf(legacy))
        assertEquals(
            legacy.id,
            resolveConversationAssistant(withoutDefault, MAIN_BOT_CONVERSATION_ID, null).id,
        )
    }

    @Test
    fun `bot mode pins task and legacy conversations to Main Bot config over assistant id drift`() {
        val legacy = me.rerere.rikkahub.data.model.Assistant(
            id = Uuid.random(),
            name = "Legacy",
            workspaceId = Uuid.random(),
            enabledSkills = setOf("legacy-skill"),
            mcpServers = setOf(Uuid.random()),
            enableMemory = false,
        )
        val pinned = me.rerere.rikkahub.data.model.Assistant(
            id = me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID,
            name = "Bot",
            workspaceId = Uuid.random(),
            enabledSkills = setOf("main-skill"),
            mcpServers = setOf(Uuid.random()),
            enableMemory = true,
        )
        val settings = Settings(
            botModeMigrated = true,
            assistantId = legacy.id,
            assistants = listOf(legacy, pinned),
        )
        val taskConversation = Uuid.random()
        val resolved = resolveConversationAssistant(settings, taskConversation, legacy.id)
        assertEquals(pinned.id, resolved.id)
        assertEquals(pinned.workspaceId, resolved.workspaceId)
        assertEquals(pinned.enabledSkills, resolved.enabledSkills)
        assertEquals(pinned.mcpServers, resolved.mcpServers)
        assertTrue(resolved.enableMemory)
    }

    @Test
    fun `run_js is baseline for workers and JS skill helper only matches enabled compatibility js skills`() {
        assertTrue("run_js" in CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS)
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("run_js", emptySet()))
        assertTrue(LocalToolOption.JsSkills in CapabilityPackCatalog.localToolOptionsFor(emptySet()))
        val skillDir = java.io.File("/tmp/skill-test")
        val jsSkill = me.rerere.rikkahub.data.files.SkillMetadata(
            name = "calculate-hash",
            description = "hash",
            compatibility = "js",
            skillDir = skillDir,
        )
        val anySkill = jsSkill.copy(name = "plain", compatibility = "any")
        assertTrue(CapabilityPackCatalog.hasEnabledJsSkill(setOf("calculate-hash"), listOf(jsSkill, anySkill)))
        assertFalse(CapabilityPackCatalog.hasEnabledJsSkill(emptySet(), listOf(jsSkill, anySkill)))
        assertFalse(CapabilityPackCatalog.hasEnabledJsSkill(setOf("plain"), listOf(jsSkill, anySkill)))

        val mainPrompt = me.rerere.rikkahub.data.bot.BotPrompts.buildMainBotStablePrompt()
        assertTrue(mainPrompt.contains("Main Bot vs. Worker"))
        assertTrue(mainPrompt.contains("skills"))
        val workerPrompt = me.rerere.rikkahub.data.bot.BotPrompts.buildTaskWorkerStablePrompt(
            presentationMode = me.rerere.rikkahub.data.bot.TaskPresentationMode.INTERNAL_REPORT,
            webSearchEnabled = true,
        )
        assertTrue(workerPrompt.contains("<user_request_verbatim>"))
        assertFalse(workerPrompt.contains("rikka-ui", ignoreCase = true))
    }

    @Test
    fun `dynamic pack delta and scratch fallback fail closed across grant revoke and global off`() {
        val granted = resolveDynamicTaskPackDelta(emptySet(), setOf(CapabilityPack.WORKSPACE))
        assertEquals(setOf(CapabilityPack.WORKSPACE), granted.addedPacks)
        assertTrue(granted.removedPacks.isEmpty())

        val revoked = resolveDynamicTaskPackDelta(setOf(CapabilityPack.WORKSPACE), emptySet())
        assertTrue(revoked.addedPacks.isEmpty())
        assertEquals(setOf(CapabilityPack.WORKSPACE), revoked.removedPacks)

        val globalWorkspace = setOf(CapabilityPack.WORKSPACE)
        assertTrue(
            shouldProvideScratchFallbackAfterPackChange(
                delta = revoked,
                isActiveTask = true,
                globalEnabledPacks = globalWorkspace,
                currentPacks = emptySet(),
                boundWorkspaceReady = true,
            ),
        )
        assertFalse(
            shouldProvideScratchFallbackAfterPackChange(
                delta = revoked,
                isActiveTask = false,
                globalEnabledPacks = globalWorkspace,
                currentPacks = emptySet(),
                boundWorkspaceReady = true,
            ),
        )
        assertFalse(
            shouldProvideScratchFallbackAfterPackChange(
                delta = revoked,
                isActiveTask = true,
                globalEnabledPacks = emptySet(),
                currentPacks = emptySet(),
                boundWorkspaceReady = true,
            ),
        )
        assertFalse(
            shouldProvideScratchFallbackAfterPackChange(
                delta = revoked,
                isActiveTask = true,
                globalEnabledPacks = globalWorkspace,
                currentPacks = emptySet(),
                boundWorkspaceReady = false,
            ),
        )
        assertFalse(
            "granting WORKSPACE must not fall back to scratch",
            shouldProvideScratchFallbackAfterPackChange(
                delta = granted,
                isActiveTask = true,
                globalEnabledPacks = globalWorkspace,
                currentPacks = setOf(CapabilityPack.WORKSPACE),
                boundWorkspaceReady = true,
            ),
        )
        assertFalse(
            "scratch must stay unavailable while WORKSPACE is still effective",
            shouldProvideScratchFallbackAfterPackChange(
                delta = revoked,
                isActiveTask = true,
                globalEnabledPacks = globalWorkspace,
                currentPacks = setOf(CapabilityPack.WORKSPACE),
                boundWorkspaceReady = true,
            ),
        )
    }
}
