package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingPersistSchedulerTest {
    @Test
    fun `schedule runs off caller and coalesces in-flight and throttled writes`() = runTest {
        val conversationId = Uuid.random()
        var now = 1_000L
        var calls = 0
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val scheduler = StreamingPersistScheduler(
            scope = backgroundScope,
            intervalMs = 500L,
            dispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { now },
            persist = {
                calls++
                started.complete(Unit)
                release.await()
                true
            },
        )

        scheduler.schedule(conversationId)
        // schedule() itself must not invoke the suspend write on the caller.
        assertEquals(0, calls)
        runCurrent()
        assertEquals(1, calls)
        assertTrue(started.isCompleted)

        // While the write is in flight, new frames coalesce instead of piling up writes.
        now += 1_000L
        scheduler.schedule(conversationId)
        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(1, calls)

        release.complete(Unit)
        runCurrent()
        assertFalse(release.isActive)

        // A successful write throttles the next schedule for the interval.
        now = 2_000L
        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(1, calls)

        now += 500L
        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(2, calls)
    }

    @Test
    fun `failed write clears in-flight slot and does not advance throttle`() = runTest {
        val conversationId = Uuid.random()
        var now = 10_000L
        var calls = 0
        var succeed = false
        val scheduler = StreamingPersistScheduler(
            scope = backgroundScope,
            intervalMs = 500L,
            dispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { now },
            persist = {
                calls++
                succeed
            },
        )

        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(1, calls)

        // The failed write must allow an immediate retry on the next frame.
        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(2, calls)

        succeed = true
        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(3, calls)

        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(3, calls)

        now += 500L
        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(4, calls)
    }

    @Test
    fun `forget and clear release throttle state`() = runTest {
        val first = Uuid.random()
        val second = Uuid.random()
        var calls = 0
        var now = 5_000L
        val scheduler = StreamingPersistScheduler(
            scope = backgroundScope,
            intervalMs = 500L,
            dispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { now },
            persist = { calls++; true },
        )

        scheduler.schedule(first)
        scheduler.schedule(second)
        runCurrent()
        assertEquals(2, calls)

        scheduler.schedule(first)
        runCurrent()
        assertEquals(2, calls)

        scheduler.forget(first)
        scheduler.schedule(first)
        runCurrent()
        assertEquals(3, calls)

        scheduler.clear()
        scheduler.schedule(second)
        runCurrent()
        assertEquals(4, calls)
    }

    @Test
    fun `schedule is a no-op when persist throws`() = runTest {
        val conversationId = Uuid.random()
        var calls = 0
        val scheduler = StreamingPersistScheduler(
            scope = backgroundScope,
            intervalMs = 500L,
            dispatcher = StandardTestDispatcher(testScheduler),
            nowMs = { 0L },
            persist = {
                calls++
                throw IllegalStateException("disk full")
            },
        )

        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(1, calls)

        // In-flight slot is cleared even on failure, so a later frame can retry.
        scheduler.schedule(conversationId)
        runCurrent()
        assertEquals(2, calls)
    }
}
