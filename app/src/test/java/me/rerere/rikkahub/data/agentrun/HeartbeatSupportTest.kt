package me.rerere.rikkahub.data.agentrun

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class HeartbeatSupportTest {

    @Test
    fun `HeartbeatThrottle emits at most once per interval`() {
        var now = 1_000L
        val throttle = HeartbeatThrottle(minIntervalMs = 500L, clockMs = { now })
        assertTrue(throttle.shouldBeat())
        now = 1_200L
        assertFalse(throttle.shouldBeat())
        now = 1_499L
        assertFalse(throttle.shouldBeat())
        now = 1_500L
        assertTrue(throttle.shouldBeat())
        now = 2_000L
        assertTrue(throttle.shouldBeat(nowMs = now))
        assertFalse(throttle.shouldBeat(nowMs = now + 10))
        throttle.reset()
        assertTrue(throttle.shouldBeat(nowMs = now))
    }

    @Test
    fun `runPeriodicHeartbeat beats periodically survives errors and stops on cancel`() = runBlocking {
        val beats = AtomicInteger(0)
        val twoBeats = CompletableDeferred<Unit>()
        val job = launch {
            runPeriodicHeartbeat(
                intervalMs = 10L,
                ledgerIdProvider = { "ledger-1" },
                beat = {
                    val count = beats.incrementAndGet()
                    if (count >= 2) twoBeats.complete(Unit)
                    error("transient ledger failure")
                },
            )
        }
        withTimeout(2_000L) { twoBeats.await() }
        job.cancelAndJoin()
        assertTrue("heartbeat must keep firing after a failed beat", beats.get() >= 2)
    }

    @Test
    fun `runPeriodicHeartbeat skips when no ledger id is available`() = runBlocking {
        val beats = AtomicInteger(0)
        val job = launch {
            runPeriodicHeartbeat(
                intervalMs = 5L,
                ledgerIdProvider = { null },
                beat = { beats.incrementAndGet() },
            )
        }
        kotlinx.coroutines.delay(40)
        job.cancelAndJoin()
        assertEquals(0, beats.get())
    }
}
