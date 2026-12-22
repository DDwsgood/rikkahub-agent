package me.rerere.rikkahub.service

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Wave 14 P1: Android forks must inherit the source session kind. A fork of the pinned Main Bot
 * (or of a Web-created MAIN_BOT row) must get a MAIN_BOT TaskSession row so its tool policy stays
 * Main Bot instead of becoming a strict-empty unscoped Bot session; scratchpads keep isolation and
 * ordinary/legacy conversations are not mis-tagged.
 */
class ForkTaskSessionPolicyTest {

    private fun settings(): Settings {
        val model = Model(
            id = Uuid.random(),
            modelId = "fork-chat",
            displayName = "Fork Chat",
            type = ModelType.CHAT,
            abilities = listOf(ModelAbility.TOOL),
        )
        return Settings(
            botModeMigrated = true,
            assistantId = DEFAULT_ASSISTANT_ID,
            assistants = listOf(Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")),
            providers = listOf(
                ProviderSetting.OpenAI(
                    name = "Test",
                    enabled = true,
                    models = listOf(model),
                )
            ),
            chatModelId = model.id,
            enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
        )
    }

    private fun assertMainBotRowMatchesSettings(row: TaskSession, settings: Settings, expectedTitle: String) {
        assertEquals(SessionKind.MAIN_BOT, row.sessionKind)
        assertEquals(TaskTriggerSource.USER_DISPATCH, row.triggerSource)
        assertEquals(expectedTitle, row.title)
        assertEquals(ModelTier.BALANCED, row.modelTier)
        assertEquals(
            me.rerere.rikkahub.data.bot.CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED),
            row.resolvedModelId,
        )
        assertEquals(settings.enabledCapabilityPacks, row.grantedPacks)
        assertTrue(row.oneTimeExceptionPacks.isEmpty())
        assertEquals(TaskPresentationMode.DIRECT_DELIVERABLE, row.presentationMode)
        assertEquals(TaskSessionStatus.RUNNING, row.status)
        assertNull(row.agentRunId)
        assertNull(row.parentConversationId)
    }

    @Test
    fun `fork of fixed Main Bot conversation persists MAIN_BOT row with Main Bot tool policy`() {
        val settings = settings()
        val source = Conversation.ofId(
            id = MAIN_BOT_CONVERSATION_ID,
            assistantId = DEFAULT_ASSISTANT_ID,
            newConversation = true,
        ).copy(title = "Pinned main chat")
        val forkId = Uuid.random()
        val forkConversation = Conversation.ofId(
            id = forkId,
            assistantId = DEFAULT_ASSISTANT_ID,
            newConversation = true,
        )
        val row = createForkTaskSessionRow(
            sourceConversation = source,
            sourceTaskSession = null,
            forkConversation = forkConversation,
            settings = settings,
            nowMs = 1234L,
        )
        assertNotNull(row)
        row!!
        assertEquals(forkId, row.conversationId)
        assertEquals(1234L, row.createdAtMs)
        assertEquals(1234L, row.updatedAtMs)
        assertEquals("Pinned main chat", row.title)
        assertMainBotRowMatchesSettings(row, settings, "Pinned main chat")

        val policy = resolveSessionToolPolicy(
            conversationId = forkId,
            row = row,
            botModeMigrated = true,
        )
        assertTrue(policy.isMainBotSession)
        assertFalse(policy.isScratchpadSession)
        assertFalse(policy.isBotUnscopedSession)
        assertFalse(policy.usesPackTools)
        assertNull(policy.activeTaskSession)
        assertEquals(settings.enabledCapabilityPacks, row.grantedPacks)
        assertTrue(
            me.rerere.rikkahub.data.ai.tools.LocalToolOption.Notification in
                me.rerere.rikkahub.data.bot.CapabilityPackCatalog.mainToolOptions(row.grantedPacks),
        )
    }

    @Test
    fun `fork of Web-created MAIN_BOT session row persists MAIN_BOT row with same policy`() {
        val settings = settings()
        val sourceId = Uuid.random()
        val source = Conversation.ofId(
            id = sourceId,
            assistantId = DEFAULT_ASSISTANT_ID,
            newConversation = true,
        ).copy(title = "Web chat")
        val sourceRow = TaskSession(
            conversationId = sourceId,
            parentConversationId = null,
            agentRunId = null,
            sessionKind = SessionKind.MAIN_BOT,
            triggerSource = TaskTriggerSource.USER_DISPATCH,
            title = "Web chat",
            modelTier = ModelTier.BALANCED,
            resolvedModelId = null,
            grantedPacks = settings.enabledCapabilityPacks,
            presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
            status = TaskSessionStatus.RUNNING,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )
        val forkId = Uuid.random()
        val forkConversation = Conversation.ofId(
            id = forkId,
            assistantId = DEFAULT_ASSISTANT_ID,
            newConversation = true,
        )
        val row = createForkTaskSessionRow(
            sourceConversation = source,
            sourceTaskSession = sourceRow,
            forkConversation = forkConversation,
            settings = settings,
            nowMs = 2222L,
        )
        assertNotNull(row)
        row!!
        assertEquals(forkId, row.conversationId)
        assertMainBotRowMatchesSettings(row, settings, "Web chat")
        val policy = resolveSessionToolPolicy(forkId, row, botModeMigrated = true)
        assertTrue(policy.isMainBotSession)
        assertFalse(policy.isBotUnscopedSession)
        assertFalse(policy.usesPackTools)
    }

    @Test
    fun `fork of ordinary legacy conversation does not create a mis-tagged session row`() {
        val settings = settings()
        val sourceId = Uuid.random()
        val source = Conversation.ofId(
            id = sourceId,
            assistantId = Uuid.random(),
            newConversation = true,
        ).copy(title = "Legacy chat")
        val forkId = Uuid.random()
        val forkConversation = Conversation.ofId(
            id = forkId,
            assistantId = DEFAULT_ASSISTANT_ID,
            newConversation = true,
        )
        assertNull(
            createForkTaskSessionRow(
                sourceConversation = source,
                sourceTaskSession = null,
                forkConversation = forkConversation,
                settings = settings,
            )
        )
        val policy = resolveSessionToolPolicy(forkId, row = null, botModeMigrated = true)
        assertFalse(policy.isMainBotSession)
        assertFalse(policy.isScratchpadSession)
        assertTrue(policy.isBotUnscopedSession)
        assertTrue(policy.usesPackTools)
    }

    @Test
    fun `fork of scratchpad keeps isolated scratchpad row semantics`() {
        val settings = settings()
        val sourceId = Uuid.random()
        val source = Conversation.ofId(id = sourceId, assistantId = DEFAULT_ASSISTANT_ID)
        val sourceRow = TaskSession(
            conversationId = sourceId,
            parentConversationId = null,
            agentRunId = null,
            sessionKind = SessionKind.SCRATCHPAD,
            triggerSource = TaskTriggerSource.USER_DISPATCH,
            title = "Scratch",
            modelTier = ModelTier.FAST,
            resolvedModelId = null,
            grantedPacks = setOf(CapabilityPack.WORKSPACE),
            presentationMode = TaskPresentationMode.INTERNAL_REPORT,
            status = TaskSessionStatus.SUCCEEDED,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )
        val forkConversation = Conversation.ofId(id = Uuid.random(), assistantId = DEFAULT_ASSISTANT_ID)
        val row = createForkTaskSessionRow(
            sourceConversation = source,
            sourceTaskSession = sourceRow,
            forkConversation = forkConversation,
            settings = settings,
            nowMs = 3333L,
        )
        assertNotNull(row)
        row!!
        assertEquals(SessionKind.SCRATCHPAD, row.sessionKind)
        assertEquals(emptySet<CapabilityPack>(), row.grantedPacks)
        assertEquals(TaskSessionStatus.SUCCEEDED, row.status)
        assertEquals(3333L, row.finishedAtMs)
        assertEquals(ModelTier.FAST, row.modelTier)
        val policy = resolveSessionToolPolicy(forkConversation.id, row, botModeMigrated = true)
        assertTrue(policy.isScratchpadSession)
        assertFalse(policy.isMainBotSession)
    }
}
