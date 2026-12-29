package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Pins the Cron LLM approval-timeout contract across the ENTIRE turn:
 *  - clarification/capability tools suspend inside GenerationLoop, so the result handle never
 *    completes and the generation job stays active; pending escalation time still consumes the
 *    30-minute budget and fails closed;
 *  - active generation never consumes the paused-only budget, and fast normal completion is
 *    unaffected;
 *  - timeout finalization runs NonCancellable, cancels the suspended escalation + turn job,
 *    marks the TaskSession FAILED exactly once, and notifies watchers.
 */
class CronTurnApprovalTimeoutTest {

    private fun sampleTask(id: Uuid) = TaskSession(
        conversationId = id,
        parentConversationId = MAIN_BOT_CONVERSATION_ID,
        agentRunId = null,
        sessionKind = SessionKind.TASK,
        triggerSource = TaskTriggerSource.CRON,
        title = "cron test",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = emptySet(),
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = TaskSessionStatus.RUNNING,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    private class InMemoryTaskSessionDao : TaskSessionDao {
        val rows = ConcurrentHashMap<String, TaskSessionEntity>()
        val markFinishedCalls = AtomicInteger(0)

        override suspend fun upsert(entity: TaskSessionEntity) {
            rows[entity.conversationId] = entity
        }

        override suspend fun getById(conversationId: String): TaskSessionEntity? = rows[conversationId]

        override fun observeById(conversationId: String): Flow<TaskSessionEntity?> = emptyFlow()

        override fun observeTasksFlow(limit: Int): Flow<List<TaskSessionEntity>> = emptyFlow()

        override suspend fun listTasksSince(sinceMs: Long): List<TaskSessionEntity> = emptyList()
        override suspend fun listTasks(limit: Int): List<TaskSessionEntity> = emptyList()

        override fun observeActiveTasksFlow(): Flow<List<TaskSessionEntity>> = emptyFlow()

        override fun observeAwaitingTasksFlow(): Flow<List<TaskSessionEntity>> = emptyFlow()

        override fun observeScratchpadsFlow(limit: Int): Flow<List<TaskSessionEntity>> = emptyFlow()

        override suspend fun listScratchpadIds(): List<String> = emptyList()

        override suspend fun markStaleActiveTasksInterrupted(
            reason: String,
            nowMs: Long,
            createdBeforeMs: Long,
        ): Int = 0

        override suspend fun updateTitle(conversationId: String, title: String, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(title = title, updatedAtMs = updatedAtMs) }
        }

        override suspend fun updateStatus(
            conversationId: String,
            status: String,
            updatedAtMs: Long,
            finishedAtMs: Long?,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(status = status, updatedAtMs = updatedAtMs, finishedAtMs = finishedAtMs)
            }
        }

        override suspend fun updatePendingRequest(
            conversationId: String,
            status: String,
            pendingRequestJson: String?,
            updatedAtMs: Long,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(status = status, pendingRequestJson = pendingRequestJson, updatedAtMs = updatedAtMs)
            }
        }

        override suspend fun updateGrantedPacks(
            conversationId: String,
            grantedPacksJson: String,
            updatedAtMs: Long,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(grantedPacksJson = grantedPacksJson, updatedAtMs = updatedAtMs)
            }
        }

        override suspend fun updatePackGrants(
            conversationId: String,
            grantedPacksJson: String,
            oneTimePacksJson: String,
            updatedAtMs: Long,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(
                    grantedPacksJson = grantedPacksJson,
                    oneTimePacksJson = oneTimePacksJson,
                    updatedAtMs = updatedAtMs,
                )
            }
        }

        override suspend fun listAwaitingTasks(): List<TaskSessionEntity> =
            rows.values.filter { it.status in setOf("awaiting_user", "awaiting_approval") }

        override suspend fun updateProgress(
            conversationId: String,
            tripCount: Int,
            tokensIn: Long,
            tokensOut: Long,
            updatedAtMs: Long,
            runId: String?,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                if (old.agentRunId != runId) return@computeIfPresent old
                old.copy(
                    tripCount = tripCount,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                    updatedAtMs = updatedAtMs,
                )
            }
        }

        override suspend fun markFinished(
            conversationId: String,
            status: String,
            summary: String?,
            updatedAtMs: Long,
            finishedAtMs: Long,
        ) {
            markFinishedCalls.incrementAndGet()
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(
                    status = status,
                    summary = summary,
                    pendingRequestJson = null,
                    updatedAtMs = updatedAtMs,
                    finishedAtMs = finishedAtMs,
                )
            }
        }

        override suspend fun deleteById(conversationId: String) {
            rows.remove(conversationId)
        }
    }

    @Test
    fun `suspended clarification or capability tool times out, cancels turn job, and marks FAILED once`() = runTest(timeout = 10.seconds) {
        val cases = listOf(
            TaskEscalationCoordinator.KIND_CLARIFICATION to PendingTaskEscalation(
                id = "esc_clar",
                kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
                question = "Which output format?",
                canParentAnswer = false,
            ),
            TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST to PendingTaskEscalation(
                id = "esc_cap",
                kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                blockingReason = "Need browser interaction",
                requestedPack = CapabilityPack.BROWSER_INTERACT,
            ),
        )
        for ((kind, escalation) in cases) {
            val dao = InMemoryTaskSessionDao()
            val repo = TaskSessionRepository(dao)
            val coordinator = TaskEscalationCoordinator(repo)
            val convId = Uuid.random()
            repo.upsert(sampleTask(convId))
            val sendResult = CompletableDeferred<SendMessageResult>()
            // Models GenerationLoop's tool execute block suspending inside the generation job
            // on awaitEscalation(deferred.await()). The result handle stays incomplete.
            val turnJob = launch(start = CoroutineStart.UNDISPATCHED) {
                val resolution = if (kind == TaskEscalationCoordinator.KIND_CLARIFICATION) {
                    coordinator.awaitClarification(convId, escalation)
                } else {
                    coordinator.awaitCapabilityGrant(convId, escalation)
                }
                sendResult.complete(
                    when (resolution) {
                        is me.rerere.rikkahub.data.bot.EscalationResolution.Cancelled ->
                            SendMessageResult(success = false, errorMessage = "cancelled: ${resolution.reason}")
                        else -> SendMessageResult(success = true)
                    }
                )
            }
            testScheduler.runCurrent()
            assertNotNull("pending escalation must be registered before waiting", coordinator.getPending(convId))
            assertFalse("result must still be pending while the tool is suspended", sendResult.isCompleted)

            val outcome = withTimeout(2_000L) {
                awaitCronTurnResultWithPausedTimeout(
                    turn = SendMessageTurn(sendResult, turnJob),
                    isPausedFlow = coordinator.isPausedFlow(convId),
                    approvalTimeoutMs = 120L,
                    nowMs = { testScheduler.currentTime },
                )
            }
            assertTrue("pending escalation must exhaust the paused budget", outcome is CronTurnWaitOutcome.ApprovalTimedOut)
            assertEquals(120L, (outcome as CronTurnWaitOutcome.ApprovalTimedOut).pausedUsedMs)
            assertFalse("helper itself leaves cancellation to finalization", turnJob.isCancelled)

            val stopCalls = AtomicInteger(0)
            val notifyCalls = AtomicInteger(0)
            val errMsg = "approval_timeout: pending approval was not resolved within 1800s"
            finalizeCronApprovalTimeout(
                conversationId = convId,
                turnJob = turnJob,
                errorMessage = errMsg,
                cancelAllForTask = { id, reason -> coordinator.cancelAllForTask(id, reason) },
                stopGeneration = { stopCalls.incrementAndGet() },
                markTaskFailed = { id, message -> repo.markFinished(id, TaskSessionStatus.FAILED, message) },
                notifyTaskStateChanged = { notifyCalls.incrementAndGet() },
            )

            assertTrue("timeout must cancel the suspended generation/turn job", turnJob.isCancelled)
            assertNull("pending escalation must be cleared", coordinator.getPending(convId))
            assertEquals(1, stopCalls.get())
            assertEquals(1, notifyCalls.get())
            assertEquals("terminal failure must be written exactly once", 1, dao.markFinishedCalls.get())
            val finished = repo.getById(convId)
            assertNotNull(finished)
            val finalSession = finished!!
            assertEquals(TaskSessionStatus.FAILED, finalSession.status)
            assertEquals(errMsg, finalSession.summary)
            assertNull(coordinator.getPending(convId))
        }
    }

    @Test
    fun `fast normal completion returns Completed without timeout or job cancellation`() = runTest(timeout = 10.seconds) {
        val result = CompletableDeferred<SendMessageResult>()
        val turnJob = launch {
            delay(5L)
            result.complete(SendMessageResult(success = true))
        }
        val outcome = awaitCronTurnResultWithPausedTimeout(
            turn = SendMessageTurn(result, turnJob),
            isPausedFlow = MutableStateFlow(false),
            approvalTimeoutMs = 120L,
            nowMs = { testScheduler.currentTime },
        )
        assertTrue(outcome is CronTurnWaitOutcome.Completed)
        val completed = outcome as CronTurnWaitOutcome.Completed
        assertTrue(completed.result.success)
        assertEquals(0L, completed.pausedUsedMs)
        assertFalse(turnJob.isCancelled)
    }

    @Test
    fun `long active generation does not consume the paused approval budget`() = runTest(timeout = 10.seconds) {
        val result = CompletableDeferred<SendMessageResult>()
        val turnJob = launch {
            delay(500L)
            result.complete(SendMessageResult(success = true))
        }
        val outcome = awaitCronTurnResultWithPausedTimeout(
            turn = SendMessageTurn(result, turnJob),
            isPausedFlow = MutableStateFlow(false),
            approvalTimeoutMs = 120L,
            nowMs = { testScheduler.currentTime },
        )
        assertTrue("active generation longer than the budget must still complete", outcome is CronTurnWaitOutcome.Completed)
        assertEquals(0L, (outcome as CronTurnWaitOutcome.Completed).pausedUsedMs)
        assertEquals(500L, testScheduler.currentTime)
        assertFalse(turnJob.isCancelled)
    }

    @Test
    fun `cumulative paused time is reported for carry-over while active time is not charged`() = runTest(timeout = 10.seconds) {
        val paused = MutableStateFlow(true)
        val result = CompletableDeferred<SendMessageResult>()
        val waiter = async {
            awaitCronTurnResultWithPausedTimeout(
                turn = SendMessageTurn(result, Job()),
                isPausedFlow = paused,
                approvalTimeoutMs = 300L,
                nowMs = { testScheduler.currentTime },
            )
        }
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(80L)
        testScheduler.runCurrent()
        assertTrue(waiter.isActive)

        paused.value = false
        testScheduler.runCurrent()
        // Active generation for well over the entire budget must not time out.
        testScheduler.advanceTimeBy(1_000L)
        testScheduler.runCurrent()
        assertTrue(waiter.isActive)

        result.complete(SendMessageResult(success = true))
        val outcome = withTimeout(2_000L) { waiter.await() }
        assertTrue(outcome is CronTurnWaitOutcome.Completed)
        assertEquals(80L, (outcome as CronTurnWaitOutcome.Completed).pausedUsedMs)
    }

    @Test
    fun `finalization is NonCancellable and still marks FAILED after caller cancellation`() = runBlocking {
        val dao = InMemoryTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val convId = Uuid.random()
        repo.upsert(sampleTask(convId))
        val turnJob = launch(start = CoroutineStart.UNDISPATCHED) { CompletableDeferred<Unit>().await() }
        var stopCalled = false
        val finalizer = launch {
            finalizeCronApprovalTimeout(
                conversationId = convId,
                turnJob = turnJob,
                errorMessage = "approval_timeout",
                cancelAllForTask = { _, _ -> },
                stopGeneration = { stopCalled = true },
                markTaskFailed = { id, message -> repo.markFinished(id, TaskSessionStatus.FAILED, message) },
                notifyTaskStateChanged = {},
            )
        }
        // Wait until the finalizer starts then interrupt the caller; NonCancellable must finish.
        withTimeout(1_000L) { while (finalizer.isActive && !stopCalled) kotlinx.coroutines.yield() }
        finalizer.cancel()
        withTimeout(2_000L) { finalizer.join() }
        assertTrue(stopCalled)
        assertEquals(TaskSessionStatus.FAILED, repo.getById(convId)?.status)
    }
}
