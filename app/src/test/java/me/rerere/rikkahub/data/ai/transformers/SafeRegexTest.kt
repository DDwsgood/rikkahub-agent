package me.rerere.rikkahub.data.ai.transformers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SafeRegexTest {

    @Test
    fun `contains and replace work for normal patterns`() {
        assertTrue(SafeRegex.contains("needle", "a needle in haystack"))
        assertFalse(SafeRegex.contains("needle", "nothing here"))
        assertEquals("a dog b", SafeRegex.replace("cat", "dog", "a cat b"))
        assertNull("invalid pattern returns null", SafeRegex.replace("[", "x", "input"))
    }

    @Test
    fun `contains caps input to the recent slice while replace skips oversized input`() {
        val longInput = "prefix-needle" + "x".repeat(SafeRegex.MAX_MATCH_INPUT_CHARS)
        assertFalse(
            "prefix outside the bounded recent slice is not scanned",
            SafeRegex.contains("prefix-needle", longInput),
        )
        assertTrue(
            "content inside the recent slice is still scanned",
            SafeRegex.contains("x+$", longInput),
        )
        assertNull(
            "replace must not hand unbounded input to a user regex",
            SafeRegex.replace("x+", "y", longInput),
        )
    }

    @Test
    fun `pathological regex times out with conservative fallback and is circuit-broken`() {
        val pattern = "a+a+a+a+a+a+a+a+a+a+a+b"
        val input = "a".repeat(29) + "!"
        val started = System.nanoTime()
        val matched = SafeRegex.contains(pattern, input, timeoutMs = 25L)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertFalse("timed out match must conservatively return no-match", matched)
        assertTrue("timeout must return promptly, took ${elapsedMs}ms", elapsedMs < 1_000L)

        // Subsequent calls for the timed-out pattern fail fast without queuing another task.
        val secondStarted = System.nanoTime()
        assertFalse(SafeRegex.contains(pattern, input, timeoutMs = 25L))
        assertNull(SafeRegex.replace(pattern, "z", input, timeoutMs = 25L))
        val secondElapsedMs = (System.nanoTime() - secondStarted) / 1_000_000L
        assertTrue("circuit-broken pattern must not wait on timeout, took ${secondElapsedMs}ms", secondElapsedMs < 100L)
    }

    @Test
    fun `concurrent evaluations run on the bounded daemon worker pool`() {
        val threads = 24
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val failures = AtomicInteger(0)
        val tasks = (0 until threads).map { i ->
            pool.submit {
                start.await(2, TimeUnit.SECONDS)
                val ok = SafeRegex.contains("item-$i", "value item-$i end", timeoutMs = 1_000L)
                val replaced = SafeRegex.replace("item-$i", "x", "value item-$i end", timeoutMs = 1_000L)
                if (!ok || replaced != "value x end") failures.incrementAndGet()
            }
        }
        start.countDown()
        tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        pool.shutdownNow()
        assertEquals(0, failures.get())
        assertTrue(
            "worker pool must stay bounded (got ${SafeRegex.poolThreadCountForTest()})",
            SafeRegex.poolThreadCountForTest() <= 2,
        )
    }
}
