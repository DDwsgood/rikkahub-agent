package me.rerere.rikkahub.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 24 — JVM unit tests for [TelegramPollStallTracker]. Pure time/counter logic, no
 * Android, no coroutines, deterministic via an injected clock.
 */
class TelegramPollStallTrackerTest {

    private class FakeClock(var now: Long = 10_000L) {
        val read: () -> Long = { now }
    }

    @Test
    fun `a fresh tracker is not stalled`() {
        val clock = FakeClock()
        val tracker = TelegramPollStallTracker(clock.read)
        assertFalse(tracker.isStalled())
        assertEquals(0L, tracker.millisSinceLastUpdate())
        clock.now += 89_999L
        assertFalse(tracker.isStalled())
        clock.now += 1L
        assertFalse("threshold is strictly exceeded before reporting a stall", tracker.isStalled())
        clock.now += 1L
        assertTrue(tracker.isStalled())
    }

    @Test
    fun `isStalled is true once the threshold is exceeded`() {
        val clock = FakeClock()
        val tracker = TelegramPollStallTracker(clock.read)
        clock.now += 10L
        assertFalse("exactly at threshold is not stalled", tracker.isStalled(thresholdMs = 10L))
        clock.now += 1L
        assertTrue("threshold + 1ms must report a stall", tracker.isStalled(thresholdMs = 10L))
    }

    @Test
    fun `markUpdate resets the stall clock`() {
        val clock = FakeClock()
        val tracker = TelegramPollStallTracker(clock.read)
        clock.now += 30L
        assertTrue(tracker.isStalled(thresholdMs = 10L))
        tracker.markUpdate()
        assertEquals(0L, tracker.millisSinceLastUpdate())
        assertFalse("markUpdate should reset the silence window", tracker.isStalled(thresholdMs = 10L))
        clock.now += 15L
        assertTrue(tracker.isStalled(thresholdMs = 10L))
    }

    @Test
    fun `default threshold is 90 seconds`() {
        assertEquals(90_000L, TelegramPollStallTracker.DEFAULT_STALL_THRESHOLD_MS)
    }

    @Test
    fun `restartCount starts at zero and increments on onPollLoopRestarted`() {
        val tracker = TelegramPollStallTracker(FakeClock().read)
        assertEquals(0, tracker.restartCount)
        tracker.onPollLoopRestarted()
        tracker.onPollLoopRestarted()
        assertEquals(2, tracker.restartCount)
    }
}
