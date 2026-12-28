package me.rerere.rikkahub.service

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.telegram.TelegramPollStallTracker
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase 24 — JVM unit tests for [TelegramPollStallChecker].
 *
 * The pure [TelegramPollStallChecker.decide] function carries the load-bearing logic
 * (healthy / restart / escalate), so it is tested directly. The monitor loop is driven on
 * virtual time with an injected clock so no wall-clock sleeps are needed.
 */
class TelegramPollStallCheckerTest {

    private fun checker(
        tracker: TelegramPollStallTracker,
        onRestart: () -> Unit = {},
        onEscalate: () -> Unit = {},
        intervalMs: Long = TelegramPollStallChecker.CHECK_INTERVAL_MS,
        thresholdMs: Long = TelegramPollStallTracker.DEFAULT_STALL_THRESHOLD_MS,
        nowMillis: () -> Long = { System.currentTimeMillis() },
    ) = TelegramPollStallChecker(tracker, onRestart, onEscalate, intervalMs, thresholdMs, nowMillis)

    @Test
    fun `decide returns NONE when not stalled`() {
        val c = checker(TelegramPollStallTracker())
        assertEquals(TelegramPollStallChecker.Action.NONE, c.decide(stalled = false, restartCountInWindow = 0))
        assertEquals(
            "even a high restart count is irrelevant when healthy",
            TelegramPollStallChecker.Action.NONE,
            c.decide(stalled = false, restartCountInWindow = 99),
        )
    }

    @Test
    fun `decide restarts the poll loop when stalled under the flap ceiling`() {
        val c = checker(TelegramPollStallTracker())
        assertEquals(
            TelegramPollStallChecker.Action.RESTART_POLL_LOOP,
            c.decide(stalled = true, restartCountInWindow = 0),
        )
        assertEquals(
            TelegramPollStallChecker.Action.RESTART_POLL_LOOP,
            c.decide(stalled = true, restartCountInWindow = TelegramPollStallTracker.FLAP_RESTART_CEILING - 1),
        )
    }

    @Test
    fun `decide escalates when stalled and at or over the flap ceiling`() {
        val c = checker(TelegramPollStallTracker())
        assertEquals(
            TelegramPollStallChecker.Action.ESCALATE,
            c.decide(stalled = true, restartCountInWindow = TelegramPollStallTracker.FLAP_RESTART_CEILING),
        )
        assertEquals(
            TelegramPollStallChecker.Action.ESCALATE,
            c.decide(stalled = true, restartCountInWindow = TelegramPollStallTracker.FLAP_RESTART_CEILING + 10),
        )
    }

    @Test
    fun `monitor restarts the poll loop on a virtual clock stall`() = runTest {
        val tracker = TelegramPollStallTracker { testScheduler.currentTime }
        var restarts = 0
        val c = checker(
            tracker = tracker,
            onRestart = { restarts++ },
            intervalMs = 20L,
            thresholdMs = 1L,
            nowMillis = { testScheduler.currentTime },
        )
        val job = launch { c.monitor() }
        testScheduler.advanceTimeBy(20L)
        testScheduler.runCurrent()
        assertEquals(1, restarts)
        assertEquals(1, tracker.restartCount)

        // monitor resets the tracker baseline after a restart; one silence window later it stalls again.
        testScheduler.advanceTimeBy(20L)
        testScheduler.runCurrent()
        assertEquals(2, restarts)
        assertEquals(2, tracker.restartCount)
        job.cancelAndJoin()
    }

    @Test
    fun `monitor does nothing while the tracker stays fresh on a virtual clock`() = runTest {
        val tracker = TelegramPollStallTracker { testScheduler.currentTime }
        var restarts = 0
        var escalations = 0
        val c = checker(
            tracker = tracker,
            onRestart = { restarts++ },
            onEscalate = { escalations++ },
            intervalMs = 20L,
            thresholdMs = 10_000L,
            nowMillis = { testScheduler.currentTime },
        )
        val job = launch { c.monitor() }
        testScheduler.advanceTimeBy(200L)
        testScheduler.runCurrent()
        assertEquals(0, restarts)
        assertEquals(0, escalations)
        job.cancelAndJoin()
    }

    @Test
    fun `monitor escalates after repeated restarts cross the flap ceiling`() = runTest {
        val tracker = TelegramPollStallTracker { testScheduler.currentTime }
        var restarts = 0
        var escalations = 0
        val c = checker(
            tracker = tracker,
            onRestart = { restarts++ },
            onEscalate = { escalations++ },
            intervalMs = 20L,
            thresholdMs = 1L,
            nowMillis = { testScheduler.currentTime },
        )
        val job = launch { c.monitor() }
        repeat(TelegramPollStallTracker.FLAP_RESTART_CEILING) {
            testScheduler.advanceTimeBy(20L)
            testScheduler.runCurrent()
        }
        assertEquals(TelegramPollStallTracker.FLAP_RESTART_CEILING, restarts)
        assertEquals(0, escalations)
        testScheduler.advanceTimeBy(20L)
        testScheduler.runCurrent()
        assertEquals(1, escalations)
        assertEquals(TelegramPollStallTracker.FLAP_RESTART_CEILING, restarts)
        job.cancelAndJoin()
    }
}
