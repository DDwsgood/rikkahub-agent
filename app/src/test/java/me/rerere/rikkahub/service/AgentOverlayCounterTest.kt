package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AgentOverlayCounterTest {

    @Test
    fun `concurrent legacy turns only hide the overlay after the last release`() {
        val counter = OverlayRefCounter()
        val workers = 16
        val acquired = runParallel(workers) { counter.acquire() }
        assertTrue(acquired.all { it })
        assertEquals(workers, counter.activeCountForTest())
        assertFalse(counter.isEmpty())

        val hideResults = runParallel(workers) { counter.release() }
        assertEquals("only the last legacy release may hide the overlay", 1, hideResults.count { it })
        assertEquals(0, counter.activeCountForTest())
        assertTrue(counter.isEmpty())
    }

    @Test
    fun `concurrent sessions sharing a token are idempotent and hide exactly once`() {
        val counter = OverlayRefCounter()
        val workers = 16
        val acquired = runParallel(workers) { counter.acquire("conv-shared") }
        assertEquals("repeated show for the same owner must not add references", 1, acquired.count { it })
        assertEquals(1, counter.activeCountForTest())
        assertFalse(counter.isEmpty())

        val hideResults = runParallel(workers) { counter.release("conv-shared") }
        assertEquals("duplicate token releases must not hide repeatedly", 1, hideResults.count { it })
        assertEquals(0, counter.activeCountForTest())
        assertTrue(counter.isEmpty())
    }

    @Test
    fun `mixed legacy and conversation references keep the overlay alive until all owners release`() {
        val counter = OverlayRefCounter()
        val workers = 16
        runParallel(workers) { index ->
            if (index % 2 == 0) counter.acquire() else counter.acquire("conv-$index")
        }
        assertEquals(workers, counter.activeCountForTest())
        assertFalse(counter.isEmpty())

        val hideResults = runParallel(workers) { index ->
            if (index % 2 == 0) counter.release() else counter.release("conv-$index")
        }
        assertEquals(1, hideResults.count { it })
        assertEquals(0, counter.activeCountForTest())
        assertTrue(counter.isEmpty())
    }

    @Test
    fun `token references are idempotent and independent from legacy references`() {
        val counter = OverlayRefCounter()
        assertTrue(counter.acquire("conv-a"))
        assertFalse("duplicate acquire of the same token is a no-op", counter.acquire("conv-a"))
        assertTrue(counter.acquire())
        assertEquals(2, counter.activeCountForTest())
        assertFalse(counter.release("conv-a"))
        assertTrue(counter.release())
        assertTrue(counter.isEmpty())
    }

    @Test
    fun `releasing an unknown or duplicate reference never underflows or hides other owners`() {
        val counter = OverlayRefCounter()
        assertFalse("unknown token is a no-op", counter.release("missing"))
        assertFalse("legacy release with no legacy reference is a no-op", counter.release())

        assertTrue(counter.acquire("a"))
        assertTrue(counter.acquire("b"))
        assertFalse("releasing an unknown token must not hide other owners", counter.release("missing"))
        assertEquals(2, counter.activeCountForTest())
        assertFalse(counter.release("a"))
        assertTrue(counter.release("b"))
        assertFalse("duplicate release must not report another hide", counter.release("b"))
        assertEquals(0, counter.activeCountForTest())
        assertTrue(counter.isEmpty())
    }

    @Test
    fun `interleaved legacy and token releases only hide on the final reference`() {
        val counter = OverlayRefCounter()
        assertTrue(counter.acquire())
        assertTrue(counter.acquire("a"))
        assertFalse(counter.release("a"))
        assertFalse(counter.isEmpty())
        assertTrue(counter.release())
        assertTrue(counter.isEmpty())
        assertFalse(counter.release("a"))
        assertFalse(counter.release())
        assertEquals(0, counter.activeCountForTest())
    }

    private fun <T> runParallel(count: Int, block: (Int) -> T): List<T> {
        val pool = Executors.newFixedThreadPool(count)
        val ready = CountDownLatch(count)
        val go = CountDownLatch(1)
        val futures = (0 until count).map { index ->
            pool.submit<T> {
                ready.countDown()
                go.await()
                block(index)
            }
        }
        assertTrue("workers must become ready", ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        return try {
            futures.map { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
