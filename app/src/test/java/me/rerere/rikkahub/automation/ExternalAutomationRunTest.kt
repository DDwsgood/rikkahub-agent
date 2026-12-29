package me.rerere.rikkahub.automation

import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.service.SendMessageResult
import me.rerere.rikkahub.service.SendMessageTurn
import me.rerere.rikkahub.service.ensureSendMessageResultCompleted
import me.rerere.rikkahub.service.sendFailureResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Pins the external automation P1 lifecycle contract:
 *  - the REAL SendMessageResult (success / failure / cancellation) drives both the
 *    agent_runs ledger and the callback broadcast, never "job went null";
 *  - timeout stops AND joins the ChatService generation before releasing headless marks;
 *  - terminal reporting and request-id dedup are atomic/idempotent under duplicates and
 *    concurrent requests;
 *  - permission markers stay active until the generation can no longer issue tools.
 */
class ExternalAutomationRunTest {
    @Test
    fun `timeout reports while a non cooperative worker retains its mark until exit`() = runTest {
        val id = Uuid.random()
        val release = CompletableDeferred<Unit>()
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
        }
        val reports = mutableListOf<ExternalAutomationTerminal>()
        try {
            withTimeout(6_000L) {
                executeExternalAutomationTurn(
                    conversationId = id,
                    timeoutMs = 10,
                    startTurn = { SendMessageTurn(CompletableDeferred(), worker) },
                    stopGeneration = { release.await() },
                    reportTerminal = { reports += it },
                )
            }
            assertEquals(externalTimeoutTerminal(10), reports.single())
            assertTrue(HeadlessConversations.isHeadless(id))
        } finally {
            release.complete(Unit)
            worker.join()
        }
        assertFalse(HeadlessConversations.isHeadless(id))
    }


    // ---- Result / exception / timeout mapping ----

    @Test
    fun `successful send result maps to succeeded ledger and completed callback`() {
        val terminal = externalTerminalForSendResult(SendMessageResult(success = true))
        assertEquals(AgentRunStatus.succeeded, terminal.ledgerStatus)
        assertEquals("completed", terminal.callbackStatus)
        assertNull(terminal.message)
    }

    @Test
    fun `failed send result maps to failed ledger and failed callback with real error`() {
        val terminal = externalTerminalForSendResult(
            SendMessageResult(success = false, errorMessage = "IllegalStateException: provider 500")
        )
        assertEquals(AgentRunStatus.failed, terminal.ledgerStatus)
        assertEquals("failed", terminal.callbackStatus)
        assertEquals("IllegalStateException: provider 500", terminal.message)

        val blank = externalTerminalForSendResult(
            SendMessageResult(success = false, errorMessage = "  ")
        )
        assertEquals(AgentRunStatus.failed, blank.ledgerStatus)
        assertEquals("generation failed", blank.message)
    }

    @Test
    fun `cancelled send result maps to cancelled ledger and cancelled callback`() {
        val terminal = externalTerminalForSendResult(
            SendMessageResult(
                success = false,
                errorMessage = "cancelled: stopped by user",
                cancelled = true,
            )
        )
        assertEquals(AgentRunStatus.cancelled, terminal.ledgerStatus)
        assertEquals("cancelled", terminal.callbackStatus)
        assertEquals("cancelled: stopped by user", terminal.message)
    }

    @Test
    fun `legacy cancellation message still maps to cancelled`() {
        val terminal = externalTerminalForSendResult(
            SendMessageResult(success = false, errorMessage = "cancelled: replaced by newer turn")
        )
        assertEquals(AgentRunStatus.cancelled, terminal.ledgerStatus)
        assertEquals("cancelled", terminal.callbackStatus)
    }

    @Test
    fun `ChatService cancellation completions carry the structured cancelled flag`() {
        val exceptionResult = sendFailureResult(CancellationException("stopped"))
        assertFalse(exceptionResult.success)
        assertTrue(exceptionResult.cancelled)

        val handle = CompletableDeferred<SendMessageResult>()
        ensureSendMessageResultCompleted(handle, CancellationException("scope torn down"))
        assertTrue(handle.getCompleted().cancelled)
        assertFalse(handle.getCompleted().success)
    }

    @Test
    fun `outer exception maps cancellation to cancelled and failures to failed`() {
        val cancelled = externalTerminalForException(CancellationException("stopped"))
        assertEquals(AgentRunStatus.cancelled, cancelled.ledgerStatus)
        assertEquals("cancelled", cancelled.callbackStatus)
        assertTrue(cancelled.message!!.contains("CancellationException"))

        val failed = externalTerminalForException(IllegalStateException("boom"))
        assertEquals(AgentRunStatus.failed, failed.ledgerStatus)
        assertEquals("failed", failed.callbackStatus)
        assertEquals("IllegalStateException: boom", failed.message)
    }

    @Test
    fun `timeout terminal keeps the 15 minute cap message and failed callback`() {
        val terminal = externalTimeoutTerminal(EXTERNAL_GENERATION_TIMEOUT_MS)
        assertEquals(AgentRunStatus.failed, terminal.ledgerStatus)
        assertEquals("failed", terminal.callbackStatus)
        assertEquals("exceeded 15-minute generation cap", terminal.message)
    }

    // ---- Waiting on the real SendMessageResult ----

    @Test
    fun `awaitExternalGeneration returns success result without stopping the job`() = runBlocking {
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val stopCalls = AtomicInteger(0)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            awaitExternalGeneration(
                turn = SendMessageTurn(result, generation),
                timeoutMs = 1_000L,
                stopGeneration = { stopCalls.incrementAndGet() },
            )
        }
        val success = SendMessageResult(success = true)
        generation.complete()
        result.complete(success)
        val outcome = withTimeout(2_000L) { waiter.await() }
        assertEquals(ExternalGenerationOutcome.Completed(success), outcome)
        assertEquals(0, stopCalls.get())
        assertFalse(generation.isCancelled)
    }

    @Test
    fun `awaitExternalGeneration returns real failure instead of inferring success from job idle`() = runBlocking {
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val stopCalls = AtomicInteger(0)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            awaitExternalGeneration(
                turn = SendMessageTurn(result, generation),
                timeoutMs = 1_000L,
                stopGeneration = { stopCalls.incrementAndGet() },
            )
        }
        val failure = SendMessageResult(success = false, errorMessage = "RuntimeException: network down")
        generation.complete()
        result.complete(failure)
        val outcome = withTimeout(2_000L) { waiter.await() }
        assertTrue(outcome is ExternalGenerationOutcome.Completed)
        val mapped = externalTerminalForSendResult((outcome as ExternalGenerationOutcome.Completed).result)
        assertEquals(AgentRunStatus.failed, mapped.ledgerStatus)
        assertEquals("failed", mapped.callbackStatus)
        assertEquals("RuntimeException: network down", mapped.message)
        assertEquals(0, stopCalls.get())
    }

    @Test
    fun `timeout stops and cancels the generation job before returning`() = runTest(timeout = 10.seconds) {
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val stopCalls = AtomicInteger(0)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            awaitExternalGeneration(
                turn = SendMessageTurn(result, generation),
                timeoutMs = 1_000L,
                stopGeneration = { stopCalls.incrementAndGet() },
            )
        }
        testScheduler.advanceTimeBy(1_000L)
        testScheduler.runCurrent()
        val outcome = withTimeout(2_000L) { waiter.await() }
        assertEquals(ExternalGenerationOutcome.TimedOut, outcome)
        assertEquals(1, stopCalls.get())
        assertTrue("timed-out generation job must be cancelled", generation.isCancelled)
        assertTrue("timed-out generation job must be joined/complete", generation.isCompleted)
        assertFalse("timeout must not fabricate a result", result.isCompleted)
    }

    // ---- Permission mark lifetime ----

    @Test
    fun `headless mark stays active through generation and is removed after success`() = runBlocking {
        val conv = Uuid.random()
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val reported = mutableListOf<ExternalAutomationTerminal>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            executeExternalAutomationTurn(
                conversationId = conv,
                timeoutMs = 60_000L,
                startTurn = {
                    assertTrue(HeadlessConversations.isHeadless(conv))
                    assertTrue(HeadlessConversations.shouldAutoApprove(conv))
                    SendMessageTurn(result, generation)
                },
                stopGeneration = { error("success path must not stop generation") },
                reportTerminal = { reported.add(it) },
                markHeadless = { HeadlessConversations.mark(it) },
                unmarkHeadless = { HeadlessConversations.unmark(it) },
            )
        }
        try {
            assertTrue(HeadlessConversations.isHeadless(conv))
            assertTrue(HeadlessConversations.shouldAutoApprove(conv))
            generation.complete()
            result.complete(SendMessageResult(success = true))
            run.join()
            assertEquals(
                ExternalAutomationTerminal(AgentRunStatus.succeeded, "completed", null),
                reported.single(),
            )
            assertFalse(HeadlessConversations.isHeadless(conv))
            assertFalse(HeadlessConversations.shouldAutoApprove(conv))
        } finally {
            run.cancelAndJoin()
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `headless mark remains active while timeout stop is still unwinding and is released afterward`() =
        runTest(timeout = 10.seconds) {
            val conv = Uuid.random()
            val result = CompletableDeferred<SendMessageResult>()
            val generation = Job()
            val stopEntered = CompletableDeferred<Unit>()
            val stopGate = CompletableDeferred<Unit>()
            val reported = mutableListOf<ExternalAutomationTerminal>()
            val run = async(start = CoroutineStart.UNDISPATCHED) {
                executeExternalAutomationTurn(
                    conversationId = conv,
                    timeoutMs = 1_000L,
                    startTurn = { SendMessageTurn(result, generation) },
                    stopGeneration = {
                        stopEntered.complete(Unit)
                        stopGate.await()
                    },
                    reportTerminal = { reported.add(it) },
                    markHeadless = { HeadlessConversations.mark(it) },
                    unmarkHeadless = { HeadlessConversations.unmark(it) },
                )
            }
            try {
                testScheduler.runCurrent()
                assertTrue(HeadlessConversations.shouldAutoApprove(conv))
                testScheduler.advanceTimeBy(1_000L)
                testScheduler.runCurrent()
                stopEntered.await()
                assertTrue(
                    "mark must not be unmarked while the timeout stop is still in progress",
                    HeadlessConversations.shouldAutoApprove(conv),
                )
                assertTrue(HeadlessConversations.isHeadless(conv))
                stopGate.complete(Unit)
                run.await()
                assertEquals(externalTimeoutTerminal(1_000L), reported.single())
                assertTrue(generation.isCancelled)
                assertTrue(generation.isCompleted)
                assertFalse(HeadlessConversations.isHeadless(conv))
                assertFalse(HeadlessConversations.shouldAutoApprove(conv))
            } finally {
                stopGate.complete(Unit)
                run.cancelAndJoin()
                HeadlessConversations.unmark(conv)
            }
        }

    @Test
    fun `failed send result reports failed error and releases the headless mark`() = runBlocking {
        val conv = Uuid.random()
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val reported = mutableListOf<ExternalAutomationTerminal>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            executeExternalAutomationTurn(
                conversationId = conv,
                timeoutMs = 60_000L,
                startTurn = { SendMessageTurn(result, generation) },
                stopGeneration = { error("already-failed result must not stop generation") },
                reportTerminal = { reported.add(it) },
                markHeadless = { HeadlessConversations.mark(it) },
                unmarkHeadless = { HeadlessConversations.unmark(it) },
            )
        }
        try {
            generation.complete()
            result.complete(
                SendMessageResult(
                    success = false,
                    errorMessage = "IllegalStateException: provider rejected request",
                )
            )
            run.join()
            val terminal = reported.single()
            assertEquals(AgentRunStatus.failed, terminal.ledgerStatus)
            assertEquals("failed", terminal.callbackStatus)
            assertEquals("IllegalStateException: provider rejected request", terminal.message)
            assertFalse(HeadlessConversations.isHeadless(conv))
            assertFalse(HeadlessConversations.shouldAutoApprove(conv))
        } finally {
            run.cancelAndJoin()
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `cancelled send result reports cancelled and releases the headless mark`() = runBlocking {
        val conv = Uuid.random()
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val reported = mutableListOf<ExternalAutomationTerminal>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            executeExternalAutomationTurn(
                conversationId = conv,
                timeoutMs = 60_000L,
                startTurn = { SendMessageTurn(result, generation) },
                stopGeneration = { error("already-cancelled result must not stop again") },
                reportTerminal = { reported.add(it) },
                markHeadless = { HeadlessConversations.mark(it) },
                unmarkHeadless = { HeadlessConversations.unmark(it) },
            )
        }
        try {
            generation.complete()
            result.complete(
                SendMessageResult(
                    success = false,
                    errorMessage = "cancelled: stopped by user",
                    cancelled = true,
                )
            )
            run.join()
            val terminal = reported.single()
            assertEquals(AgentRunStatus.cancelled, terminal.ledgerStatus)
            assertEquals("cancelled", terminal.callbackStatus)
            assertEquals("cancelled: stopped by user", terminal.message)
            assertFalse(HeadlessConversations.isHeadless(conv))
            assertFalse(HeadlessConversations.shouldAutoApprove(conv))
        } finally {
            run.cancelAndJoin()
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `cancelling the runner stops its generation reports cancelled and unmarks`() = runBlocking {
        val conv = Uuid.random()
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val reported = mutableListOf<ExternalAutomationTerminal>()
        val stopCalls = AtomicInteger(0)
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            executeExternalAutomationTurn(
                conversationId = conv,
                timeoutMs = 60_000L,
                startTurn = { SendMessageTurn(result, generation) },
                stopGeneration = { stopCalls.incrementAndGet() },
                reportTerminal = { reported.add(it) },
                markHeadless = { HeadlessConversations.mark(it) },
                unmarkHeadless = { HeadlessConversations.unmark(it) },
            )
        }
        try {
            assertTrue(HeadlessConversations.shouldAutoApprove(conv))
            run.cancelAndJoin()
            assertEquals(1, stopCalls.get())
            assertTrue(generation.isCancelled)
            assertTrue(generation.isCompleted)
            val terminal = reported.single()
            assertEquals(AgentRunStatus.cancelled, terminal.ledgerStatus)
            assertEquals("cancelled", terminal.callbackStatus)
            assertFalse(HeadlessConversations.isHeadless(conv))
            assertFalse(HeadlessConversations.shouldAutoApprove(conv))
        } finally {
            run.cancelAndJoin()
            HeadlessConversations.unmark(conv)
        }
    }

    // ---- Idempotent terminal reporting / concurrent dedup ----

    @Test
    fun `terminal reporter writes ledger and callback once for repeated completion`() = runBlocking {
        val ledger = mutableListOf<String>()
        val callbacks = mutableListOf<String>()
        val reporter = ExternalAutomationTerminalReporter(
            markLedger = { status, message -> ledger.add("${status.name}:${message.orEmpty()}") },
            callback = { status, message -> callbacks.add("$status:${message.orEmpty()}") },
        )
        val terminal = ExternalAutomationTerminal(AgentRunStatus.failed, "failed", "boom")
        assertTrue(reporter.report(terminal))
        assertFalse(reporter.report(terminal))
        assertTrue(reporter.isReported)
        assertEquals(listOf("failed:boom"), ledger)
        assertEquals(listOf("failed:boom"), callbacks)
    }

    @Test
    fun `terminal reporter is idempotent under concurrent duplicate completion`() = runBlocking {
        val ledgerCalls = AtomicInteger(0)
        val callbackCalls = AtomicInteger(0)
        val reporter = ExternalAutomationTerminalReporter(
            markLedger = { _, _ -> ledgerCalls.incrementAndGet() },
            callback = { _, _ -> callbackCalls.incrementAndGet() },
        )
        val terminal = ExternalAutomationTerminal(AgentRunStatus.succeeded, "completed", null)
        val results = (1..64).map {
            async(Dispatchers.Default) { reporter.report(terminal) }
        }.awaitAll()
        assertEquals(1, results.count { it })
        assertEquals(1, ledgerCalls.get())
        assertEquals(1, callbackCalls.get())
    }

    @Test
    fun `request deduplicator rejects concurrent duplicate ids exactly once`() = runBlocking {
        val deduplicator = ExternalAutomationRequestDeduplicator(
            windowMs = 60_000L,
            nowMs = { 1_000L },
        )
        val results = (1..64).map {
            async(Dispatchers.Default) { deduplicator.claim("com.example.tasker", "req-1") }
        }.awaitAll()
        assertEquals(1, results.count { it })
    }

    @Test
    fun `request deduplicator scopes by caller expires after window and bypasses blanks`() {
        var now = 1_000L
        val deduplicator = ExternalAutomationRequestDeduplicator(
            windowMs = 60_000L,
            nowMs = { now },
        )
        assertTrue(deduplicator.claim("caller.a", "req-1"))
        assertFalse(deduplicator.claim("caller.a", "req-1"))
        assertTrue("different caller is a separate request", deduplicator.claim("caller.b", "req-1"))
        assertTrue("different request id is accepted", deduplicator.claim("caller.a", "req-2"))
        assertTrue("blank request id opts out of dedup", deduplicator.claim("caller.a", null))
        assertTrue("blank request id opts out of dedup", deduplicator.claim("caller.a", "   "))
        now += 60_000L
        assertTrue("expired window allows the same request id", deduplicator.claim("caller.a", "req-1"))
    }
}
