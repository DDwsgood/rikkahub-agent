package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.time.Duration.Companion.seconds

/**
 * Pins the Telegram generation-failure contract:
 *  - ChatService.startMessageTurn catches generation failures internally and completes the
 *    SendMessageResult handle with success=false while the job still ends normally;
 *  - Telegram must observe that handle (never wait out the 10s cold-start window when the turn
 *    already finished), surface the real "Generation failed: ..." text instead of the generic
 *    empty-reply hint, and mark the agent_run ledger failed with lastError.
 */
class TelegramGenerationFailureTest {

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    @Test
    fun `production failure result maps to error copy and failed ledger with lastError`() {
        val result = sendFailureResult(IllegalStateException("provider 400: bad model"))
        val failure = telegramGenerationFailureMessage(result)!!
        assertTrue("failure message must include exception type", failure.contains("IllegalStateException"))
        assertTrue("failure message must include provider detail", failure.contains("provider 400"))
        assertEquals("⚠️ Generation failed: $failure", formatTelegramGenerationFailureMessage(failure))

        assertEquals(
            "Result failure must close the ledger as failed",
            AgentRunStatus.failed,
            resolveTelegramLedgerStatus(turnCancelled = false, hasGenerationFailure = true),
        )
        assertEquals(
            "Result failure must persist the real cause as lastError",
            failure,
            resolveTelegramLedgerLastError(
                turnCancelled = false,
                resultFailureMessage = failure,
                generationException = null,
            ),
        )

        val success = SendMessageResult(success = true)
        assertNull(telegramGenerationFailureMessage(success))
        assertEquals(
            AgentRunStatus.succeeded,
            resolveTelegramLedgerStatus(turnCancelled = false, hasGenerationFailure = false),
        )
        assertNull(
            resolveTelegramLedgerLastError(
                turnCancelled = false,
                resultFailureMessage = null,
                generationException = null,
            ),
        )
    }

    @Test
    fun `cancellation wins over a failure for the ledger and an outer exception keeps its type`() {
        val failure = telegramGenerationFailureMessage(
            SendMessageResult(success = false, errorMessage = "boom")
        )
        assertEquals(
            AgentRunStatus.cancelled,
            resolveTelegramLedgerStatus(turnCancelled = true, hasGenerationFailure = true),
        )
        assertNull(
            resolveTelegramLedgerLastError(
                turnCancelled = true,
                resultFailureMessage = failure,
                generationException = IllegalStateException("boom"),
            ),
        )
        assertEquals(
            "IllegalStateException: boom",
            resolveTelegramLedgerLastError(
                turnCancelled = false,
                resultFailureMessage = null,
                generationException = IllegalStateException("boom"),
            ),
        )
        assertEquals(
            "⚠️ Generation failed: boom",
            formatTelegramGenerationFailureMessage(failure),
        )
    }

    @Test
    fun `failure message is capped for Telegram 4096 limit`() {
        val huge = "x".repeat(2_000)
        val formatted = formatTelegramGenerationFailureMessage(huge)
        val prefix = "⚠️ Generation failed: "
        assertEquals(prefix.length + 600 + 1, formatted.length)
        assertTrue(formatted.endsWith("…"))
    }

    @Test
    fun `already completed failed result returns immediately without cold start timeout`() = runTest(timeout = 10.seconds) {
        val result = CompletableDeferred(sendFailureResult(RuntimeException("network down")))
        val outcome = awaitTelegramGenerationStartOrResult(
            jobFlow = MutableStateFlow<Job?>(null),
            result = result,
            timeoutMs = 10_000L,
        )
        assertTrue(outcome is TelegramGenerationWait.AlreadyCompleted)
        val completed = (outcome as TelegramGenerationWait.AlreadyCompleted).result
        assertFalse(completed.success)
        assertEquals("RuntimeException: network down", completed.errorMessage)
        assertEquals("already-finished turn must not advance the 10s timer", 0L, testScheduler.currentTime)
    }

    @Test
    fun `result completing before the job StateFlow emits wins over cold start timeout`() = runTest(timeout = 10.seconds) {
        val result = CompletableDeferred<SendMessageResult>()
        val jobFlow = MutableStateFlow<Job?>(null)
        val waiter = async {
            awaitTelegramGenerationStartOrResult(
                jobFlow = jobFlow,
                result = result,
                timeoutMs = 10_000L,
            )
        }
        testScheduler.runCurrent()
        result.complete(SendMessageResult(success = false, errorMessage = "provider rejected request"))
        val outcome = withTimeout(2_000L) { waiter.await() }
        assertTrue(outcome is TelegramGenerationWait.AlreadyCompleted)
        assertEquals(
            "provider rejected request",
            (outcome as TelegramGenerationWait.AlreadyCompleted).result.errorMessage,
        )
        assertEquals("result completion must beat the 10s cold-start wait", 0L, testScheduler.currentTime)
    }

    @Test
    fun `job start is observed normally and cold start timeout is preserved`() = runTest(timeout = 10.seconds) {
        val result = CompletableDeferred<SendMessageResult>()
        val jobFlow = MutableStateFlow<Job?>(null)
        val startedWaiter = async {
            awaitTelegramGenerationStartOrResult(jobFlow, result, timeoutMs = 10_000L)
        }
        testScheduler.runCurrent()
        jobFlow.value = Job()
        val started = withTimeout(2_000L) { startedWaiter.await() }
        assertEquals(TelegramGenerationWait.Started, started)
        assertEquals(0L, testScheduler.currentTime)

        val neverResult = CompletableDeferred<SendMessageResult>()
        val timeoutWaiter = async {
            awaitTelegramGenerationStartOrResult(
                MutableStateFlow<Job?>(null),
                neverResult,
                timeoutMs = 10_000L,
            )
        }
        testScheduler.advanceTimeBy(10_000L)
        testScheduler.runCurrent()
        val timedOut = withTimeout(2_000L) { timeoutWaiter.await() }
        assertEquals(TelegramGenerationWait.TimedOut, timedOut)
    }

    @Test
    fun `Telegram handler awaits turn result and maps failure into ledger status`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt").readText()
        val handleStart = source.indexOf("private suspend fun handleLlmTurnLocked(")
        val handleEnd = source.indexOf("private fun buildAgentContextPreamble", handleStart)
        assertTrue("could not locate handleLlmTurnLocked", handleStart >= 0 && handleEnd > handleStart)
        val body = source.substring(handleStart, handleEnd)
        assertTrue("first iteration must race result completion against cold-start wait", body.contains("awaitTelegramGenerationStartOrResult("))
        assertTrue("generation cycle must await turnHandle.result after the job finishes", body.contains("turnHandle.result.await()"))
        assertTrue("ledger status must include result failure", body.contains("resolveTelegramLedgerStatus("))
        assertTrue("failure copy must use the observed result message", body.contains("formatTelegramGenerationFailureMessage"))
    }

    private class ResumeWorld {
        val job = MutableStateFlow<Job?>(null)
        val pending = MutableStateFlow(true)
        val resumes = TurnResumes()
        suspend fun await(seen: Int = 0) = awaitTelegramResume(
            jobFlow = job, currentJob = { job.value }, conversationFlow = pending,
            hasPendingApproval = { pending.value }, resumes = resumes.state, seenResumes = seen,
        )
    }

    @Test
    fun `resume wait lasts until the approval starts a generation`() = runTest {
        val world = ResumeWorld()
        val waiting = async { world.await() }
        testScheduler.runCurrent()
        assertFalse(waiting.isCompleted)
        world.job.value = Job()
        world.pending.value = false
        assertEquals(TelegramResumeWait.Started, waiting.await())
    }

    @Test
    fun `a resume that already ended is still observed with its failure`() = runTest {
        val world = ResumeWorld()
        world.pending.value = false
        world.resumes.recordFinished("HttpException: 500")
        assertEquals(TelegramResumeWait.Finished, world.await())
        assertEquals("HttpException: 500", world.resumes.state.value.failure)
    }

    @Test
    fun `an outcome already handled does not end the next wait, and a later success supersedes it`() = runTest {
        val world = ResumeWorld()
        world.resumes.recordFinished("first failed")
        val waiting = async { world.await(seen = 1) }
        testScheduler.runCurrent()
        assertFalse(waiting.isCompleted)
        world.resumes.recordFinished(null)
        assertEquals(TelegramResumeWait.Finished, waiting.await())
        assertNull(world.resumes.state.value.failure)
    }

    @Test
    fun `clearing the approvals without a resume ends the wait`() = runTest {
        val world = ResumeWorld()
        val waiting = async { world.await() }
        testScheduler.runCurrent()
        world.pending.value = false
        assertEquals(TelegramResumeWait.Abandoned, waiting.await())
    }
}
