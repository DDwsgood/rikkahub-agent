package me.rerere.rikkahub.web.routes

import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.service.allowsMcpToolsForPolicy
import me.rerere.rikkahub.service.allowsWorkspaceToolsForPolicy
import me.rerere.rikkahub.service.resolveEffectivePacksForSession
import me.rerere.rikkahub.service.resolveSessionToolPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WebConversationSessionRowTest {

    private fun botSettings(
        packs: Set<CapabilityPack> = setOf(
            CapabilityPack.WORKSPACE,
            CapabilityPack.PHONE_DAILY,
            CapabilityPack.PRIVACY_EXTERNAL,
        ),
    ) = Settings(
        botModeMigrated = true,
        assistantId = DEFAULT_ASSISTANT_ID,
        assistants = listOf(Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")),
        enabledCapabilityPacks = packs,
    )

    @Test
    fun `bot mode new Web conversation gets a Main Bot session row pinned to global packs`() {
        val settings = botSettings()
        val conversationId = Uuid.random()
        val row = webConversationSessionRow(
            settings = settings,
            conversationId = conversationId,
            title = "New chat",
            nowMs = 1234L,
        )
        assertNotNull(row)
        row!!
        assertEquals(conversationId, row.conversationId)
        assertEquals(SessionKind.MAIN_BOT, row.sessionKind)
        assertEquals(TaskTriggerSource.USER_DISPATCH, row.triggerSource)
        assertEquals(settings.enabledCapabilityPacks, row.grantedPacks)
        assertEquals("New chat", row.title)
        assertEquals(1234L, row.createdAtMs)
        assertEquals(1234L, row.updatedAtMs)
        assertEquals(TaskSessionStatus.RUNNING, row.status)
    }

    @Test
    fun `pre-migration installs keep historical row-less Web conversations`() {
        val settings = botSettings().copy(botModeMigrated = false)
        assertNull(webConversationSessionRow(settings, Uuid.random(), "Legacy"))
    }

    @Test
    fun `Web Main Bot session is classified as Main Bot instead of strict-empty unscoped`() {
        val settings = botSettings()
        val conversationId = Uuid.random()
        val row = webConversationSessionRow(settings, conversationId, "Web chat")!!
        val policy = resolveSessionToolPolicy(
            conversationId = conversationId,
            row = row,
            botModeMigrated = true,
        )
        assertTrue(policy.isMainBotSession)
        assertFalse(policy.isScratchpadSession)
        assertFalse(policy.isBotUnscopedSession)
        assertFalse(policy.usesPackTools)
        assertNull(policy.activeTaskSession)

        // Main Bot never mounts direct workspace/MCP tools; capability packs gate its
        // notification/JS-skill readiness and delegated task surfaces.
        assertFalse(allowsWorkspaceToolsForPolicy(policy, row.grantedPacks))
        assertFalse(allowsMcpToolsForPolicy(policy, row.grantedPacks))
        assertTrue(resolveEffectivePacksForSession(policy, settings.enabledCapabilityPacks).isEmpty())
        val mainOptions = CapabilityPackCatalog.mainToolOptions(row.grantedPacks)
        assertTrue(LocalToolOption.Notification in mainOptions)
        assertTrue(LocalToolOption.LegacyJsSkills !in mainOptions)
    }
}
