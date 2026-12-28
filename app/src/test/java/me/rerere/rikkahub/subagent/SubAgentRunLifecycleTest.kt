package me.rerere.rikkahub.subagent

import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.service.SendMessageResult
import me.rerere.rikkahub.service.SendMessageTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the sub-agent P2 lifecycle contract:
 *  - the REAL SendMessageResult (success / failure / cancellation) drives registry status,
 *    error text and the agent_runs ledger, never "job went null";
 *  - a successful turn with no harvested final text is a FAILED empty result;
 *  - timeout/cancellation stops AND joins the underlying ChatService generation before
 *    releasing the headless mark and writes the terminal state under NonCancellable.
 */
class SubAgentRunLifecycleTest {

    @Test
    fun `successful send result with text maps to succeeded ledger`() {
        val terminal = subAgentTerminalForSendResult(
            SendMessageResult(success = true),
            finalText = "  final answer  ",
        )
        assertEquals(SubAgentStatus.SUCCEEDED, terminal.status)
        assertEquals("final answer", terminal.result)
        assertNull(terminal.error)
        assertEquals(AgentRunStatus.succeeded, subAgentLedgerStatus(terminal.status))
    }

    @Test
    fun `failed send result maps to failed ledger with real error`() {
        val terminal = subAgentTerminalForSendResult(
            SendMessageResult(success = false, errorMessage = "IllegalStateException: provider 500"),
            finalText = "stale text must not turn failure into success",
        )
        assertEquals(SubAgentStatus.FAILED, terminal.status)
        assertNull(terminal.result)
        assertEquals("IllegalStateException: provider 500", terminal.error)
        assertEquals(AgentRunStatus.failed, subAgentLedgerStatus(terminal.status))

        val blank = subAgentTerminalForSendResult(
            SendMessageResult(success = false, errorMessage = "  "),
            finalText = "",
        )
        assertEquals(SubAgentStatus.FAILED, blank.status)
        assertEquals("generation failed", blank.error)
    }

    @Test
    fun `cancelled send result maps to cancelled ledger including legacy message`() {
        val structured = subAgentTerminalForSendResult(
            SendMessageResult(success = false, errorMessage = "cancelled: stopped by user", cancelled = true),
            finalText = "",
        )
        assertEquals(SubAgentStatus.CANCELLED, structured.status)
        assertEquals("cancelled: stopped by user", structured.error)
        assertEquals(AgentRunStatus.cancelled, subAgentLedgerStatus(structured.status))

        val legacy = subAgentTerminalForSendResult(
            SendMessageResult(success = false, errorMessage = "cancelled: replaced by newer turn"),
            finalText = "",
        )
        assertEquals(SubAgentStatus.CANCELLED, legacy.status)
        assertEquals(AgentRunStatus.cancelled, subAgentLedgerStatus(legacy.status))
    }

    @Test
    fun `successful send result with blank harvest maps to failed empty result`() {
        for (text in listOf("", "   ", "\n")) {
            val terminal = subAgentTerminalForSendResult(
                SendMessageResult(success = true),
                finalText = text,
            )
            assertEquals(SubAgentStatus.FAILED, terminal.status)
            assertNull(terminal.result)
            assertEquals(SUB_AGENT_EMPTY_RESULT_ERROR, terminal.error)
            assertEquals(AgentRunStatus.failed, subAgentLedgerStatus(terminal.status))
        }
    }

    @Test
    fun `exception and timeout mapping use unified terminal vocabulary`() {
        val cancelled = subAgentTerminalForException(CancellationException("stopped"))
        assertEquals(SubAgentStatus.CANCELLED, cancelled.status)
        assertTrue(cancelled.error!!.contains("CancellationException"))
        assertEquals(AgentRunStatus.cancelled, subAgentLedgerStatus(cancelled.status))

        val failed = subAgentTerminalForException(IllegalStateException("boom"))
        assertEquals(SubAgentStatus.FAILED, failed.status)
        assertEquals("IllegalStateException: boom", failed.error)
        assertEquals(AgentRunStatus.failed, subAgentLedgerStatus(failed.status))

        val timeout = subAgentTimeoutTerminal(300)
        assertEquals(SubAgentStatus.TIMED_OUT, timeout.status)
        assertEquals("exceeded 300-second cap", timeout.error)
        assertEquals(AgentRunStatus.failed, subAgentLedgerStatus(timeout.status))
    }

    @Test
    fun `awaitSubAgentTurn returns real failure instead of inferring success from idle job`() = runBlocking {
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val stopCalls = AtomicInteger(0)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            awaitSubAgentTurn(
                turn = SendMessageTurn(result, generation),
                timeoutMs = 1_000L,
                stopGeneration = { stopCalls.incrementAndGet() },
            )
        }
        val failure = SendMessageResult(success = false, errorMessage = "RuntimeException: network down")
        generation.complete()
        result.complete(failure)
        val outcome = withTimeout(2_000L) { waiter.await() }
        assertEquals(SubAgentTurnWaitOutcome.Completed(failure), outcome)
        assertEquals("failed result must not stop an already-finished generation", 0, stopCalls.get())
        assertFalse(generation.isCancelled)
        assertTrue(generation.isCompleted)
    }

    @Test
    fun `timeout stops and joins generation before reporting timed out and unmarking`() =
        runTest(timeout = 10.seconds) {
            val conv = Uuid.random()
            val result = CompletableDeferred<SendMessageResult>()
            val generation = Job()
            val stopCalls = AtomicInteger(0)
            val terminals = mutableListOf<SubAgentTerminal>()
            val run = async(start = CoroutineStart.UNDISPATCHED) {
                executeSubAgentTurn(
                    conversationId = conv,
                    timeoutSeconds = 1,
                    startTurn = { SendMessageTurn(result, generation) },
                    stopGeneration = { stopCalls.incrementAndGet() },
                    harvestFinalText = { error("timeout must not harvest") },
                    reportTerminal = { terminals.add(it) },
                    markHeadless = { HeadlessConversations.mark(it) },
                    unmarkHeadless = { HeadlessConversations.unmark(it) },
                )
            }
            try {
                testScheduler.runCurrent()
                assertTrue(HeadlessConversations.isHeadless(conv))
                testScheduler.advanceTimeBy(1_000L)
                testScheduler.runCurrent()
                run.await()
                assertEquals(1, stopCalls.get())
                assertTrue("timed-out generation job must be cancelled", generation.isCancelled)
                assertTrue("timed-out generation job must be joined/complete", generation.isCompleted)
                assertFalse("timeout must not fabricate a SendMessageResult", result.isCompleted)
                assertEquals(
                    SubAgentTerminal(
                        status = SubAgentStatus.TIMED_OUT,
                        error = "exceeded 1-second cap",
                    ),
                    terminals.single(),
                )
                assertFalse(HeadlessConversations.isHeadless(conv))
                assertFalse(HeadlessConversations.shouldAutoApprove(conv))
            } finally {
                run.cancelAndJoin()
                HeadlessConversations.unmark(conv)
            }
        }

    @Test
    fun `headless mark stays active while timeout stop unwinds and is released afterward`() =
        runTest(timeout = 10.seconds) {
            val conv = Uuid.random()
            val result = CompletableDeferred<SendMessageResult>()
            val generation = Job()
            val stopEntered = CompletableDeferred<Unit>()
            val stopGate = CompletableDeferred<Unit>()
            val terminals = mutableListOf<SubAgentTerminal>()
            val run = async(start = CoroutineStart.UNDISPATCHED) {
                executeSubAgentTurn(
                    conversationId = conv,
                    timeoutSeconds = 1,
                    startTurn = { SendMessageTurn(result, generation) },
                    stopGeneration = {
                        stopEntered.complete(Unit)
                        stopGate.await()
                    },
                    harvestFinalText = { error("timeout must not harvest") },
                    reportTerminal = { terminals.add(it) },
                    markHeadless = { HeadlessConversations.mark(it) },
                    unmarkHeadless = { HeadlessConversations.unmark(it) },
                )
            }
            try {
                testScheduler.runCurrent()
                testScheduler.advanceTimeBy(1_000L)
                testScheduler.runCurrent()
                stopEntered.await()
                assertTrue(
                    "headless mark must stay active until generation stop finishes",
                    HeadlessConversations.isHeadless(conv),
                )
                assertTrue(HeadlessConversations.shouldAutoApprove(conv))
                stopGate.complete(Unit)
                run.await()
                assertEquals(SubAgentStatus.TIMED_OUT, terminals.single().status)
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
    fun `hung stop and non-cooperative generation detach after bounded waits and keep headless until exit`() =
        runTest(timeout = 10.seconds) {
            val conv = Uuid.random()
            val result = CompletableDeferred<SendMessageResult>()
            val blocker = CompletableDeferred<Unit>()
            val generation = Job()
            CoroutineScope(generation).launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { blocker.await() }
            }
            val terminals = mutableListOf<SubAgentTerminal>()
            val run = async(start = CoroutineStart.UNDISPATCHED) {
                executeSubAgentTurn(
                    conversationId = conv,
                    timeoutSeconds = 1,
                    startTurn = { SendMessageTurn(result, generation) },
                    // Non-cooperative stop call: must not hang cleanup forever.
                    stopGeneration = { CompletableDeferred<Unit>().await() },
                    harvestFinalText = { error("timeout must not harvest") },
                    reportTerminal = { terminals.add(it) },
                    markHeadless = { HeadlessConversations.mark(it) },
                    unmarkHeadless = { HeadlessConversations.unmark(it) },
                    stopTimeoutMs = 100L,
                    joinTimeoutMs = 100L,
                )
            }
            try {
                testScheduler.runCurrent()
                testScheduler.advanceTimeBy(1_000L)
                testScheduler.runCurrent()
                // Stop timeout (100ms) + join timeout (100ms) must both run on virtual time.
                testScheduler.advanceUntilIdle()
                withTimeout(1_000L) { run.await() }
                assertTrue("generation job must have been cancelled", generation.isCancelled)
                assertFalse("non-cooperative generation must not block cleanup forever", generation.isCompleted)
                assertEquals(
                    SubAgentTerminal(status = SubAgentStatus.TIMED_OUT, error = "exceeded 1-second cap"),
                    terminals.single(),
                )
                assertTrue(
                    "headless must stay active while detached generation can still issue tools",
                    HeadlessConversations.isHeadless(conv),
                )
                blocker.complete(Unit)
                generation.join()
                assertTrue(generation.isCompleted)
                testScheduler.runCurrent()
                assertFalse("headless must be released once the detached generation exits", HeadlessConversations.isHeadless(conv))
            } finally {
                blocker.complete(Unit)
                run.cancelAndJoin()
                generation.cancel()
                HeadlessConversations.unmark(conv)
            }
        }

    @Test
    fun `successful turn reports harvested text and releases headless mark`() = runBlocking {
        val conv = Uuid.random()
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val terminals = mutableListOf<SubAgentTerminal>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            executeSubAgentTurn(
                conversationId = conv,
                timeoutSeconds = 60,
                startTurn = {
                    assertTrue(HeadlessConversations.isHeadless(conv))
                    assertTrue(HeadlessConversations.shouldAutoApprove(conv))
                    SendMessageTurn(result, generation)
                },
                stopGeneration = { error("completed result must not stop generation") },
                harvestFinalText = { "  final summary  " },
                reportTerminal = { terminals.add(it) },
                markHeadless = { HeadlessConversations.mark(it) },
                unmarkHeadless = { HeadlessConversations.unmark(it) },
            )
        }
        try {
            generation.complete()
            result.complete(SendMessageResult(success = true))
            run.join()
            assertEquals(
                SubAgentTerminal(SubAgentStatus.SUCCEEDED, result = "final summary"),
                terminals.single(),
            )
            assertFalse(HeadlessConversations.isHeadless(conv))
            assertFalse(HeadlessConversations.shouldAutoApprove(conv))
        } finally {
            run.cancelAndJoin()
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `failed send result reports failed without stopping and releases headless mark`() = runBlocking {
        val conv = Uuid.random()
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val stopCalls = AtomicInteger(0)
        val terminals = mutableListOf<SubAgentTerminal>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            executeSubAgentTurn(
                conversationId = conv,
                timeoutSeconds = 60,
                startTurn = { SendMessageTurn(result, generation) },
                stopGeneration = { stopCalls.incrementAndGet() },
                harvestFinalText = { error("failed result must not harvest") },
                reportTerminal = { terminals.add(it) },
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
            assertEquals(0, stopCalls.get())
            val terminal = terminals.single()
            assertEquals(SubAgentStatus.FAILED, terminal.status)
            assertEquals("IllegalStateException: provider rejected request", terminal.error)
            assertFalse(HeadlessConversations.isHeadless(conv))
        } finally {
            run.cancelAndJoin()
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `empty successful turn reports failed empty result and releases headless mark`() = runBlocking {
        val conv = Uuid.random()
        val result = CompletableDeferred<SendMessageResult>()
        val generation = Job()
        val terminals = mutableListOf<SubAgentTerminal>()
        val run = launch(start = CoroutineStart.UNDISPATCHED) {
            executeSubAgentTurn(
                conversationId = conv,
                timeoutSeconds = 60,
                startTurn = { SendMessageTurn(result, generation) },
                stopGeneration = { error("empty successful result must not stop generation") },
                harvestFinalText = { "   " },
                reportTerminal = { terminals.add(it) },
                markHeadless = { HeadlessConversations.mark(it) },
                unmarkHeadless = { HeadlessConversations.unmark(it) },
            )
        }
        try {
            generation.complete()
            result.complete(SendMessageResult(success = true))
            run.join()
            val terminal = terminals.single()
            assertEquals(SubAgentStatus.FAILED, terminal.status)
            assertEquals(SUB_AGENT_EMPTY_RESULT_ERROR, terminal.error)
            assertNull(terminal.result)
            assertFalse(HeadlessConversations.isHeadless(conv))
        } finally {
            run.cancelAndJoin()
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `cancelling the runner stops generation reports cancelled under NonCancellable and unmarks`() =
        runBlocking {
            val conv = Uuid.random()
            val result = CompletableDeferred<SendMessageResult>()
            val generation = Job()
            val stopCalls = AtomicInteger(0)
            val terminals = mutableListOf<SubAgentTerminal>()
            val run = launch(start = CoroutineStart.UNDISPATCHED) {
                executeSubAgentTurn(
                    conversationId = conv,
                    timeoutSeconds = 60,
                    startTurn = { SendMessageTurn(result, generation) },
                    stopGeneration = { stopCalls.incrementAndGet() },
                    harvestFinalText = { error("cancelled turn must not harvest") },
                    reportTerminal = { terminals.add(it) },
                    markHeadless = { HeadlessConversations.mark(it) },
                    unmarkHeadless = { HeadlessConversations.unmark(it) },
                )
            }
            try {
                assertTrue(HeadlessConversations.isHeadless(conv))
                run.cancelAndJoin()
                assertEquals(1, stopCalls.get())
                assertTrue("cancelled generation job must be cancelled", generation.isCancelled)
                assertTrue("cancelled generation job must be joined/complete", generation.isCompleted)
                val terminal = terminals.single()
                assertEquals(SubAgentStatus.CANCELLED, terminal.status)
                assertTrue(terminal.error!!.contains("CancellationException"))
                assertEquals(AgentRunStatus.cancelled, subAgentLedgerStatus(terminal.status))
                assertFalse(HeadlessConversations.isHeadless(conv))
                assertFalse(HeadlessConversations.shouldAutoApprove(conv))
            } finally {
                run.cancelAndJoin()
                HeadlessConversations.unmark(conv)
            }
        }
}
