package me.rerere.rikkahub.service

import kotlinx.coroutines.Job
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.uuid.Uuid

/**
 * Round 4 P1 (R2): Telegram /stop on the shared Main Bot must clean pending tool approvals
 * owned by that Telegram turn, without stopping an unrelated phone-owned pending turn.
 */
class OwnedTurnStopDecisionTest {

    @Test
    fun `idle Telegram pending turn with completed initial job is owned and stoppable`() {
        assertTrue(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = Job(),
                currentJob = null,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 101L,
                requestingTelegramChatId = 101L,
            )
        )
    }

    @Test
    fun `idle Telegram turn without owned job is stoppable when chat matches`() {
        assertTrue(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = null,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 101L,
                requestingTelegramChatId = 101L,
            )
        )
    }

    @Test
    fun `active owned job is stoppable`() {
        val job = Job()
        assertTrue(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = job,
                currentJob = job,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 101L,
                requestingTelegramChatId = 101L,
            )
        )
    }

    @Test
    fun `phone active or pending turn on shared Main Bot is never stopped by Telegram`() {
        val phoneJob = Job()
        val telegramJob = Job()
        assertFalse(
            "A different active phone job must not be stopped",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = telegramJob,
                currentJob = phoneJob,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
            )
        )
        assertFalse(
            "A phone-owned pending approval (no active job) must not be cancelled",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = Job(),
                currentJob = null,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
            )
        )
        assertFalse(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = phoneJob,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
            )
        )
    }

    @Test
    fun `another Telegram chat pending turn is not stopped`() {
        assertFalse(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = Job(),
                currentJob = null,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 202L,
                requestingTelegramChatId = 101L,
            )
        )
    }

    @Test
    fun `owner scoped generation stop never matches a newer resumed turn token`() {
        assertTrue(shouldStopGenerationForOwner("old-turn", "old-turn"))
        assertFalse("stale task cancel must not stop newer resumed turn", shouldStopGenerationForOwner("old-turn", "new-turn"))
        assertFalse(shouldStopGenerationForOwner("old-turn", null))
        assertTrue("untargeted generic stop remains wildcard", shouldStopGenerationForOwner(null, "any-turn"))
        assertTrue(shouldStopGenerationForOwner(null, null))
    }

    @Test
    fun `non-main conversation remains stoppable regardless of turn origin`() {
        assertTrue(
            shouldStopOwnedConversation(
                conversationId = Uuid.random(),
                ownedJob = null,
                currentJob = null,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
            )
        )
        assertTrue(
            "non-main approval-resume job must be stopped even when ownedJob is stale",
            shouldStopOwnedConversation(
                conversationId = Uuid.random(),
                ownedJob = Job(),
                currentJob = Job(),
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
            )
        )
    }

    @Test
    fun `approval resumed current job owned by same Telegram chat is stoppable`() {
        val initialCompletedJob = Job()
        val resumedJob = Job()
        val ownerToken = telegramTurnOwnerToken(101L)
        assertTrue(
            "currentJob from the same Telegram chat must be stopped even if ownedJob is stale/completed",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = initialCompletedJob,
                currentJob = resumedJob,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 101L,
                requestingTelegramChatId = 101L,
                activeTurnOwnerToken = ownerToken,
            )
        )
        assertTrue(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = resumedJob,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 101L,
                requestingTelegramChatId = 101L,
                activeTurnOwnerToken = ownerToken,
            )
        )
        assertTrue(
            "owner token identifies the Telegram turn even before origin is stamped",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = resumedJob,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
                activeTurnOwnerToken = ownerToken,
            )
        )
    }

    @Test
    fun `stale telegram origin never stops a new phone job without a telegram owner token`() {
        val staleOwnedJob = Job()
        val phoneJob = Job()
        assertFalse(
            "stale origin/chat id from a previous Telegram turn must not stop a new phone turn",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = staleOwnedJob,
                currentJob = phoneJob,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 101L,
                requestingTelegramChatId = 101L,
                activeTurnOwnerToken = null,
            ),
        )
        assertFalse(
            "a non-Telegram owner token must not be treated as Telegram-owned",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = staleOwnedJob,
                currentJob = phoneJob,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 101L,
                requestingTelegramChatId = 101L,
                activeTurnOwnerToken = "task:other",
            ),
        )
        assertTrue(phoneJob.isActive)
    }

    @Test
    fun `unhydrated restart empty session cleanup is allowed but never overrides live job protection`() {
        assertTrue(
            isUnhydratedRestartEmptySession(
                hydrated = false,
                messageCount = 0,
                currentJob = null,
                activeJobCount = 0,
                activeTurnOwnerToken = null,
            )
        )
        assertFalse(
            isUnhydratedRestartEmptySession(
                hydrated = true,
                messageCount = 0,
                currentJob = null,
                activeJobCount = 0,
                activeTurnOwnerToken = null,
            )
        )
        assertFalse(
            isUnhydratedRestartEmptySession(
                hydrated = false,
                messageCount = 1,
                currentJob = null,
                activeJobCount = 0,
                activeTurnOwnerToken = null,
            )
        )
        val phoneJob = Job()
        assertFalse(
            isUnhydratedRestartEmptySession(
                hydrated = false,
                messageCount = 0,
                currentJob = phoneJob,
                activeJobCount = 1,
                activeTurnOwnerToken = null,
            )
        )
        assertFalse(
            isUnhydratedRestartEmptySession(
                hydrated = false,
                messageCount = 0,
                currentJob = null,
                activeJobCount = 0,
                activeTurnOwnerToken = "task:live",
            )
        )
        assertTrue(
            "unhydrated MAIN_BOT session with no job allows post-restart /stop pending cleanup",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = null,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
                activeTurnOwnerToken = null,
                allowUnhydratedRestartPendingCleanup = true,
            )
        )
        assertFalse(
            "restart cleanup flag must never stop a live phone job",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = Job(),
                currentJob = phoneJob,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
                activeTurnOwnerToken = null,
                allowUnhydratedRestartPendingCleanup = true,
            )
        )
    }

    @Test
    fun `current job belonging to another Telegram chat or phone is protected`() {
        val foreignJob = Job()
        val ownedJob = Job()
        assertFalse(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = ownedJob,
                currentJob = foreignJob,
                activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
                activeTurnTelegramChatId = 202L,
                requestingTelegramChatId = 101L,
            )
        )
        assertFalse(
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = ownedJob,
                currentJob = foreignJob,
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = 101L,
            )
        )
    }

    @Test
    fun `steerMessage decision rejects pending approval instead of falling back to a new send turn`() {
        assertEquals(
            SteerMessageDecision.SteerActiveJob,
            decideSteerMessage(
                hasActiveGenerationJob = true,
                hasPendingApproval = false,
                fallbackToSend = true,
            ),
        )
        assertEquals(
            SteerMessageDecision.PendingApproval,
            decideSteerMessage(
                hasActiveGenerationJob = false,
                hasPendingApproval = true,
                fallbackToSend = true,
            ),
        )
        assertEquals(
            SteerMessageDecision.PendingApproval,
            decideSteerMessage(
                hasActiveGenerationJob = true,
                hasPendingApproval = true,
                fallbackToSend = true,
            ),
        )
        assertEquals(
            SteerMessageDecision.NotGenerating,
            decideSteerMessage(
                hasActiveGenerationJob = false,
                hasPendingApproval = false,
                fallbackToSend = false,
            ),
        )
        assertEquals(
            SteerMessageDecision.FallbackSend,
            decideSteerMessage(
                hasActiveGenerationJob = false,
                hasPendingApproval = false,
                fallbackToSend = true,
            ),
        )
    }

    @Test
    fun `Telegram stop and auto-cancel pass the originating chat id and generic stop cleans pending tools`() {
        val commandSource = repoFile("src/main/java/me/rerere/rikkahub/service/TelegramCommandHandlers.kt").readText()
        val ownedStopCall = Regex(
            """stopGenerationForOwnedTurn\(convId,\s*ownedJob,\s*requestingTelegramChatId\s*=\s*chatId\)""",
        )
        val stopStart = commandSource.indexOf("internal suspend fun TelegramBotService.handleStopCommand(")
        val stopEnd = commandSource.indexOf("internal suspend fun TelegramBotService.handleStatusCommand(", stopStart)
        assertTrue("could not locate handleStopCommand", stopStart >= 0 && stopEnd > stopStart)
        assertTrue(
            "handleStopCommand must pass the originating chat id",
            ownedStopCall.containsMatchIn(commandSource.substring(stopStart, stopEnd)),
        )
        val autoStart = commandSource.indexOf("internal suspend fun TelegramBotService.autoCancelStuckTurn(")
        val autoEnd = commandSource.indexOf("internal data class TelegramRescueImageTarget", autoStart)
        assertTrue("could not locate autoCancelStuckTurn", autoStart >= 0 && autoEnd > autoStart)
        assertTrue(
            "autoCancelStuckTurn must pass the originating chat id",
            ownedStopCall.containsMatchIn(commandSource.substring(autoStart, autoEnd)),
        )

        val chatServiceSource = repoFile("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText()
        val chatStopStart = chatServiceSource.indexOf("suspend fun stopGeneration(")
        val stopOutcomeStart = chatServiceSource.indexOf("private suspend fun stopGenerationOutcome(", chatStopStart)
        val chatStopEnd = chatServiceSource.indexOf("suspend fun stopGenerationForOwnedTurn(", stopOutcomeStart)
        assertTrue(chatStopStart >= 0 && stopOutcomeStart > chatStopStart)
        assertTrue(chatStopEnd > stopOutcomeStart)
        val stopWrapperBody = chatServiceSource.substring(chatStopStart, stopOutcomeStart)
        assertTrue(
            "stopGeneration must delegate to the stop outcome implementation",
            stopWrapperBody.contains("stopGenerationOutcome("),
        )
        val stopOutcomeBody = chatServiceSource.substring(stopOutcomeStart, chatStopEnd)
        assertTrue(
            "stopGeneration outcome must cancel pending tools",
            stopOutcomeBody.contains("cancelPendingToolsByUser("),
        )
        val ownedStopBody = chatServiceSource.substring(chatStopEnd)
        assertTrue(
            "stopGenerationForOwnedTurn must use the ownership decision",
            ownedStopBody.contains("shouldStopOwnedConversation("),
        )
        assertFalse(
            "stale ownedJob !== currentJob early return must be removed",
            ownedStopBody.contains("currentJob !== ownedJob"),
        )
        assertTrue(
            "owned stop must delegate to stopGeneration with an owner-scoped request",
            ownedStopBody.contains("stopGeneration(") &&
                ownedStopBody.contains("TelegramOwnedTurnStopRequest("),
        )
        val engineSource = repoFile("src/main/java/me/rerere/rikkahub/data/bot/TaskSessionEngine.kt").readText()
        val steerDeliveryStart = engineSource.indexOf("private suspend fun deliverActiveTaskSteer(")
        val steerDeliveryEnd = engineSource.indexOf("suspend fun steerTaskDetailed(", steerDeliveryStart)
        assertTrue("could not locate deliverActiveTaskSteer", steerDeliveryStart >= 0 && steerDeliveryEnd > steerDeliveryStart)
        assertTrue(
            "TaskSessionEngine must never allow steerMessage fallback to sendMessage",
            engineSource.substring(steerDeliveryStart, steerDeliveryEnd).contains("fallbackToSend = false"),
        )
        val steerStart = chatServiceSource.indexOf("fun steerMessage(")
        val steerEnd = chatServiceSource.indexOf("private fun launchSteerContinuation", steerStart)
        assertTrue(steerStart >= 0 && steerEnd > steerStart)
        val steerBody = chatServiceSource.substring(steerStart, steerEnd)
        assertTrue(
            "steerMessage must consult the pending-approval decision before fallback send",
            steerBody.contains("decideSteerMessage("),
        )
        assertTrue(steerBody.contains("SteerMessageDecision.PendingApproval"))
    }

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }
}
