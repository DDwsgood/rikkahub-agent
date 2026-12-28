package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * P2-1/P2-3 controlled coroutine tests: an approval-resume job may register via session.setJob
 * after stopGenerationCore takes its job snapshot and still apply approval before stop enters
 * the conversation mutex. The second owner-scoped check must cancel it, while a phone turn that
 * replaces the turn in the same window remains untouched.
 */
class TelegramStopRaceTest {

    private fun pendingConversation(id: Uuid): Conversation {
        val tool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "workspace_shell",
            input = "{}",
            approvalState = ToolApprovalState.Pending,
        )
        return Conversation.ofId(id).copy(
            messageNodes = listOf(
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(tool),
                    )
                )
            )
        )
    }

    private fun blockingInitialJob(scope: CoroutineScope, release: CompletableDeferred<Unit>) =
        scope.launch(start = CoroutineStart.LAZY) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
            }
        }

    @Test
    fun `stop cancels approval-resume job that registered after snapshot and applied approval first`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, pendingConversation(id), scope, {})
        try {
            val chatId = 101L
            session.activeTurnOwnerToken = telegramTurnOwnerToken(chatId)
            session.activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM
            session.activeTurnTelegramChatId = chatId
            val convMutex = Mutex()
            val releaseInitial = CompletableDeferred<Unit>()
            val initialJob = blockingInitialJob(scope, releaseInitial)
            session.setJob(initialJob)

            var cleanupCalls = 0
            var approvalApplied = false
            val stop = scope.launch {
                // Starts on Unconfined: snapshot cancels initialJob then joinAll suspends.
                val deferred = async {
                    stopGenerationCore(
                        session = session,
                        conversationId = MAIN_BOT_CONVERSATION_ID,
                        convMutex = convMutex,
                        telegramOwnedStop = TelegramOwnedTurnStopRequest(chatId, initialJob),
                        activeSession = { session },
                        cleanupPendingTools = { active ->
                            cleanupCalls++
                            active.state.value = cancelPendingToolsByUser(active.state.value)
                        },
                    )
                }
                // Keep this coroutine alive until the test finishes.
                deferred.await()
            }
            // Wait until the stop snapshot definitely cancelled and is joining initialJob.
            while (!initialJob.isCancelled) kotlinx.coroutines.yield()

            // Resume job registers AFTER the stop snapshot, acquires convMutex first, applies
            // the pending approval, then simulates a long-running resumed generation.
            val resumeJob = scope.launch(start = CoroutineStart.LAZY) {
                convMutex.withLock {
                    val update = applyPendingToolApproval(
                        conversation = session.state.value,
                        toolCallId = "call-1",
                        approved = true,
                        requestedToolName = "workspace_shell",
                    )!!
                    session.state.value = update.updatedConversation
                }
                approvalApplied = true
                awaitCancellation()
            }
            session.setJob(resumeJob, cancelPrevious = false)
            while (!approvalApplied) kotlinx.coroutines.yield()

            releaseInitial.complete(Unit)
            stop.join()

            assertTrue("approval was applied by the late resume job before stop's mutex pass", approvalApplied)
            assertTrue("late approval-resume job must be cancelled by the second check", resumeJob.isCancelled)
            assertEquals("pending-tool cleanup must run once under the mutex", 1, cleanupCalls)
            val tool = session.state.value.currentMessages.single()
                .parts.filterIsInstance<UIMessagePart.Tool>()
                .single()
            assertTrue("approved-but-not-executed tool must be cancelled by stop cleanup", tool.isExecuted)
            assertFalse(tool.isPending)
            assertTrue(
                tool.output.filterIsInstance<UIMessagePart.Text>().single().text.contains("\"status\":\"cancelled\""),
            )
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `stop denies ownership and preserves phone turn that replaces turn before mutex`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, pendingConversation(id), scope, {})
        try {
            val chatId = 101L
            session.activeTurnOwnerToken = telegramTurnOwnerToken(chatId)
            session.activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM
            session.activeTurnTelegramChatId = chatId
            val convMutex = Mutex()
            val releaseInitial = CompletableDeferred<Unit>()
            val initialJob = blockingInitialJob(scope, releaseInitial)
            session.setJob(initialJob)

            var cleanupCalls = 0
            var outcome: StopGenerationCoreOutcome? = null
            val stop = scope.launch {
                outcome = stopGenerationCore(
                    session = session,
                    conversationId = MAIN_BOT_CONVERSATION_ID,
                    convMutex = convMutex,
                    telegramOwnedStop = TelegramOwnedTurnStopRequest(chatId, initialJob),
                    activeSession = { session },
                    cleanupPendingTools = { cleanupCalls++ },
                )
            }
            while (!initialJob.isCancelled) kotlinx.coroutines.yield()

            // A phone turn is published atomically (token cleared + origin APP + new job) while
            // stop is still waiting for the initial job join.
            val phoneJob = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.activeTurnOwnerToken = null
            session.activeTurnOrigin = ChatService.TurnOrigin.APP
            session.activeTurnTelegramChatId = null
            session.setJob(phoneJob, cancelPrevious = false)
            releaseInitial.complete(Unit)
            stop.join()

            assertTrue("ownership must be re-checked under the mutex", outcome?.ownershipDenied == true)
            assertTrue("phone turn must stay active", phoneJob.isActive)
            assertFalse("phone turn must not be cancelled", phoneJob.isCancelled)
            assertEquals("phone pending tools must not be cleaned up", 0, cleanupCalls)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `stop preserves new same-chat turn registered after snapshot with a new owner token`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, pendingConversation(id), scope, {})
        try {
            val chatId = 101L
            session.activeTurnOwnerToken = telegramTurnOwnerToken(chatId)
            session.activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM
            session.activeTurnTelegramChatId = chatId
            val convMutex = Mutex()
            val releaseInitial = CompletableDeferred<Unit>()
            val initialJob = blockingInitialJob(scope, releaseInitial)
            session.setJob(initialJob)

            var cleanupCalls = 0
            var outcome: StopGenerationCoreOutcome? = null
            val stop = scope.launch {
                outcome = stopGenerationCore(
                    session = session,
                    conversationId = MAIN_BOT_CONVERSATION_ID,
                    convMutex = convMutex,
                    telegramOwnedStop = TelegramOwnedTurnStopRequest(chatId, initialJob),
                    activeSession = { session },
                    cleanupPendingTools = { cleanupCalls++ },
                )
            }
            while (!initialJob.isCancelled) kotlinx.coroutines.yield()

            // Same chat starts a fresh turn with a new per-turn token after the stop snapshot.
            val newToken = telegramTurnOwnerToken(chatId)
            val newJob = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.activeTurnOwnerToken = newToken
            session.activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM
            session.activeTurnTelegramChatId = chatId
            session.setJob(newJob, cancelPrevious = false)
            releaseInitial.complete(Unit)
            stop.join()

            assertTrue("new same-chat turn must survive the stale stop", newJob.isActive)
            assertFalse("new same-chat turn must not be cancelled", newJob.isCancelled)
            assertEquals("stale stop must not clean up the new turn's pending tools", 0, cleanupCalls)
            assertFalse("stop did own the snapshot turn", outcome?.ownershipDenied == true)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `expected owner token stop cancels late resume job with unchanged token`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, pendingConversation(id), scope, {})
        try {
            val token = telegramTurnOwnerToken(101L)
            session.activeTurnOwnerToken = token
            session.activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM
            session.activeTurnTelegramChatId = 101L
            val convMutex = Mutex()
            val releaseInitial = CompletableDeferred<Unit>()
            val initialJob = blockingInitialJob(scope, releaseInitial)
            session.setJob(initialJob)

            var cleanupCalls = 0
            var outcome: StopGenerationCoreOutcome? = null
            val stop = scope.launch {
                outcome = stopGenerationCore(
                    session = session,
                    conversationId = MAIN_BOT_CONVERSATION_ID,
                    convMutex = convMutex,
                    expectedTurnOwnerToken = token,
                    activeSession = { session },
                    cleanupPendingTools = { cleanupCalls++ },
                )
            }
            while (!initialJob.isCancelled) kotlinx.coroutines.yield()

            // Approval-resume keeps the same turn owner token and registers a late job.
            val resumeJob = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(resumeJob, cancelPrevious = false)
            releaseInitial.complete(Unit)
            stop.join()

            assertTrue("same-token approval-resume job must be cancelled", resumeJob.isCancelled)
            assertEquals("same-token pending cleanup must still run", 1, cleanupCalls)
            assertFalse("stop owns the unchanged token turn", outcome?.ownershipDenied == true)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `owner scoped stop cleans idle owned pending turn without active job`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, pendingConversation(id), scope, {})
        try {
            val chatId = 101L
            session.hydrated = true
            session.activeTurnOwnerToken = telegramTurnOwnerToken(chatId)
            session.activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM
            session.activeTurnTelegramChatId = chatId
            var cleanupCalls = 0
            val outcome = stopGenerationCore(
                session = session,
                conversationId = MAIN_BOT_CONVERSATION_ID,
                convMutex = Mutex(),
                telegramOwnedStop = TelegramOwnedTurnStopRequest(chatId, null),
                activeSession = { session },
                cleanupPendingTools = { active ->
                    cleanupCalls++
                    active.state.value = cancelPendingToolsByUser(active.state.value)
                },
            )
            assertFalse("idle owned Telegram pending turn must be stoppable", outcome.ownershipDenied)
            assertEquals(1, cleanupCalls)
            val tool = session.state.value.currentMessages.single()
                .parts.filterIsInstance<UIMessagePart.Tool>()
                .single()
            assertTrue("pending tool must be cancelled by stop cleanup", tool.isExecuted)
            assertFalse(tool.isPending)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `owner scoped stop protects idle phone pending turn on shared main bot`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, pendingConversation(id), scope, {})
        try {
            session.hydrated = true
            session.activeTurnOrigin = ChatService.TurnOrigin.APP
            session.activeTurnTelegramChatId = null
            session.activeTurnOwnerToken = null
            var cleanupCalls = 0
            val outcome = stopGenerationCore(
                session = session,
                conversationId = MAIN_BOT_CONVERSATION_ID,
                convMutex = Mutex(),
                telegramOwnedStop = TelegramOwnedTurnStopRequest(101L, null),
                activeSession = { session },
                cleanupPendingTools = { cleanupCalls++ },
            )
            assertTrue("phone-owned idle pending turn must be denied", outcome.ownershipDenied)
            assertEquals(0, cleanupCalls)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `unhydrated empty main bot session allows restart stop pending cleanup`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        // Post-restart state: no in-memory session content yet, no job, no owner token.
        val session = ConversationSession(id, Conversation.ofId(id), scope, {})
        try {
            assertFalse(session.hydrated)
            var cleanupCalls = 0
            val outcome = stopGenerationCore(
                session = session,
                conversationId = MAIN_BOT_CONVERSATION_ID,
                convMutex = Mutex(),
                telegramOwnedStop = TelegramOwnedTurnStopRequest(101L, null),
                activeSession = { session },
                cleanupPendingTools = { cleanupCalls++ },
            )
            assertFalse("restart MAIN_BOT /stop must hydrate and clean pending tools", outcome.ownershipDenied)
            assertEquals(1, cleanupCalls)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }

    @Test
    fun `cancelResumeJobWhenDisallowed cancels published job after shutdown`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val id = Uuid.random()
        val session = ConversationSession(id, Conversation.ofId(id), scope, {})
        try {
            val job = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(job, cancelPrevious = false)
            assertTrue(cancelResumeJobWhenDisallowed(job) { false })
            assertTrue("resume job must be cancelled when callback lost authorization", job.isCancelled)

            val allowedJob = scope.launch(start = CoroutineStart.LAZY) { awaitCancellation() }
            session.setJob(allowedJob, cancelPrevious = false)
            assertFalse(cancelResumeJobWhenDisallowed(allowedJob) { true })
            assertTrue("authorized resume job must remain active", allowedJob.isActive)
        } finally {
            session.cleanup()
            scope.cancel()
        }
    }
}
