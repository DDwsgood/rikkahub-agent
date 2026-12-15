package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundWorkTrackerTest {
    @Test
    fun `cancel before entry releases once without stopping a concurrent generation`() = runBlocking {
        val events = mutableListOf<String>()
        val tracker = ForegroundWorkTracker({ events += "start" }, { events += "stop" })
        val finish = CompletableDeferred<Unit>()
        val active = tracker.launchLazy(this) { finish.await() }
        active.start()
        val replaced = tracker.launchLazy(this) { error("must never start") }
        replaced.cancelAndJoin()
        assertEquals(listOf("start"), events)
        finish.complete(Unit)
        active.join()
        tracker.launchLazy(this) { error("must never start") }.cancelAndJoin()
        assertEquals(listOf("start", "stop", "start", "stop"), events)
    }

    @Test
    fun `resource remains active until every operation releases`() {
        val events = mutableListOf<String>()
        val tracker = ForegroundWorkTracker(
            onFirstAcquire = { events += "start" },
            onLastRelease = { events += "stop" },
        )

        val releaseFirst = tracker.acquire()
        val releaseSecond = tracker.acquire()
        releaseFirst()

        assertEquals(listOf("start"), events)

        releaseSecond()
        assertEquals(listOf("start", "stop"), events)
    }

    @Test
    fun `releasing an operation twice does not stop another operation`() {
        val events = mutableListOf<String>()
        val tracker = ForegroundWorkTracker(
            onFirstAcquire = { events += "start" },
            onLastRelease = { events += "stop" },
        )

        val releaseFirst = tracker.acquire()
        val releaseSecond = tracker.acquire()
        releaseFirst()
        releaseFirst()
        releaseSecond()

        assertEquals(listOf("start", "stop"), events)
    }
}
