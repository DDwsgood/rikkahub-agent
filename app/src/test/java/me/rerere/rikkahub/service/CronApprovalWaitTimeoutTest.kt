package me.rerere.rikkahub.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.bot.awaitGenerationAndApprovalsIdleWithApprovalTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Pins the Cron approval-wait contract: the 30-minute budget applies ONLY to cumulative time
 * paused waiting for an unanswered approval/clarification. Active generation after approval
 * (or between approvals) must never be killed with a misleading approval_timeout.
 *
 * Uses kotlinx-coroutines-test virtual time with an injected monotonic clock so paused/active
 * transitions and the budget boundary are deterministic instead of relying on real-time delays.
 */
class CronApprovalWaitTimeoutTest {

    @Test
    fun `unanswered approval wait still fails closed after budget`() = runTest(timeout = 10.seconds) {
        val jobFlow = MutableStateFlow<Job?>(null)
        val paused = MutableStateFlow(true)
        val idle = withTimeout(2_000L) {
            awaitGenerationAndApprovalsIdleWithApprovalTimeout(
                generationJobFlow = jobFlow,
                isPausedFlow = paused,
                approvalTimeoutMs = 120L,
                nowMs = { testScheduler.currentTime },
            )
        }
        assertFalse("Unresolved approval wait must time out fail-closed", idle)
        assertEquals(120L, testScheduler.currentTime)
    }

    @Test
    fun `approved long-running generation is never killed by approval budget`() = runTest(timeout = 10.seconds) {
        val jobFlow = MutableStateFlow<Job?>(null)
        val paused = MutableStateFlow(true)
        val waiter = async {
            awaitGenerationAndApprovalsIdleWithApprovalTimeout(
                generationJobFlow = jobFlow,
                isPausedFlow = paused,
                approvalTimeoutMs = 150L,
                nowMs = { testScheduler.currentTime },
            )
        }
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(40L)
        testScheduler.runCurrent()

        val activeGeneration = Job()
        jobFlow.value = activeGeneration
        paused.value = false
        testScheduler.runCurrent()

        // Active generation runs for twice the approval-wait budget.
        testScheduler.advanceTimeBy(300L)
        testScheduler.runCurrent()
        assertTrue("Active generation must not consume the approval-wait timeout", waiter.isActive)

        activeGeneration.complete()
        jobFlow.value = null
        testScheduler.runCurrent()
        assertTrue(withTimeout(2_000L) { waiter.await() })
    }

    @Test
    fun `cumulative paused waits time out while interspersed active generation does not`() = runTest(timeout = 10.seconds) {
        val jobFlow = MutableStateFlow<Job?>(null)
        val paused = MutableStateFlow(true)
        val waiter = async {
            awaitGenerationAndApprovalsIdleWithApprovalTimeout(
                generationJobFlow = jobFlow,
                isPausedFlow = paused,
                approvalTimeoutMs = 200L,
                nowMs = { testScheduler.currentTime },
            )
        }
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(110L)
        testScheduler.runCurrent()

        val activeGeneration = Job()
        jobFlow.value = activeGeneration
        paused.value = false
        testScheduler.runCurrent()
        // Longer than the entire budget, but active → must not time out.
        testScheduler.advanceTimeBy(150L)
        testScheduler.runCurrent()
        assertTrue("Interspersed active generation must not consume budget", waiter.isActive)

        paused.value = true
        testScheduler.runCurrent()
        // 110ms already consumed while paused; 80ms more stays below the 200ms budget.
        testScheduler.advanceTimeBy(80L)
        testScheduler.runCurrent()
        assertTrue("Waiter must remain active below the cumulative paused budget", waiter.isActive)
        // Crossing the cumulative 200ms paused budget → fail closed.
        testScheduler.advanceTimeBy(20L)
        testScheduler.runCurrent()
        val idle = withTimeout(2_000L) { waiter.await() }
        assertFalse("Cumulative approval waits must still be bounded", idle)
        activeGeneration.complete()
    }

    @Test
    fun `cancelling the waiter propagates cancellation cleanly`() = runTest(timeout = 10.seconds) {
        val waiter = launch {
            awaitGenerationAndApprovalsIdleWithApprovalTimeout(
                generationJobFlow = MutableStateFlow<Job?>(null),
                isPausedFlow = MutableStateFlow(true),
                approvalTimeoutMs = 10_000L,
                nowMs = { testScheduler.currentTime },
            )
        }
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(40L)
        testScheduler.runCurrent()
        withTimeout(2_000L) { waiter.cancelAndJoin() }
        assertTrue(waiter.isCancelled)
    }

    @Test
    fun `idle non-paused state completes immediately without consuming budget`() = runTest(timeout = 10.seconds) {
        val idle = withTimeout(500L) {
            awaitGenerationAndApprovalsIdleWithApprovalTimeout(
                generationJobFlow = MutableStateFlow<Job?>(null),
                isPausedFlow = MutableStateFlow(false),
                approvalTimeoutMs = 10_000L,
                nowMs = { testScheduler.currentTime },
            )
        }
        assertTrue(idle)
        assertEquals("Idle completion must not consume virtual time", 0L, testScheduler.currentTime)
    }
}
