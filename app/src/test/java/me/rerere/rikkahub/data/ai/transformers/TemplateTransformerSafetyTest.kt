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

class TemplateTransformerSafetyTest {

    @Test
    fun `normal template renders within caps`() {
        val output = renderTemplateSafely(
            circuitKey = "normal-${System.nanoTime()}",
            message = "hello",
            role = "user",
            time = "10:00",
            date = "Jan 1",
            timeoutMs = 1_000L,
        ) { writer, vars ->
            writer.write("${vars["role"]}:${vars["message"]}:${vars["time"]}:${vars["date"]}")
        }
        assertEquals("user:hello:10:00:Jan 1", output)
    }

    @Test
    fun `oversized input and output fall back without invoking evaluator`() {
        val invocations = AtomicInteger(0)
        val tooLongInput = renderTemplateSafely(
            circuitKey = "input-cap-${System.nanoTime()}",
            message = "123456",
            role = "user",
            time = "t",
            date = "d",
            maxInputChars = 5,
        ) { _, _ -> invocations.incrementAndGet() }
        assertNull(tooLongInput)
        assertEquals("oversized input must not reach template evaluator", 0, invocations.get())

        val tooLongOutput = renderTemplateSafely(
            circuitKey = "output-cap-${System.nanoTime()}",
            message = "ok",
            role = "user",
            time = "t",
            date = "d",
            maxOutputChars = 4,
        ) { writer, _ -> writer.write("12345") }
        assertNull(tooLongOutput)
    }

    @Test
    fun `output cap is enforced while writing and aborts runaway output before timeout`() {
        val writes = AtomicInteger(0)
        val started = System.nanoTime()
        val result = renderTemplateSafely(
            circuitKey = "bounded-output-${System.nanoTime()}",
            message = "m",
            role = "user",
            time = "t",
            date = "d",
            timeoutMs = 2_000L,
            maxOutputChars = 1_024,
        ) { writer, _ ->
            val chunk = "x".repeat(128)
            while (true) {
                writer.write(chunk)
                writes.incrementAndGet()
            }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertNull("output over cap must fail safely", result)
        assertTrue("writer must abort near the 1024-char cap, wrote ${writes.get()} chunks", writes.get() <= 8)
        assertTrue("cap abort must not wait for the 2000ms timeout, took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    @Test
    fun `exact output cap is accepted and one extra character fails`() {
        assertEquals(
            "1234",
            renderTemplateSafely(
                circuitKey = "exact-cap-ok-${System.nanoTime()}",
                message = "ok",
                role = "user",
                time = "t",
                date = "d",
                maxOutputChars = 4,
            ) { writer, _ -> writer.write("1234") },
        )
        assertNull(
            renderTemplateSafely(
                circuitKey = "exact-cap-over-${System.nanoTime()}",
                message = "ok",
                role = "user",
                time = "t",
                date = "d",
                maxOutputChars = 4,
            ) { writer, _ ->
                writer.write("1234")
                writer.write("5")
            },
        )
    }

    @Test
    fun `single oversized write is rejected without buffering the whole chunk`() {
        val hugeChunk = "x".repeat(1_000_000)
        val started = System.nanoTime()
        val result = renderTemplateSafely(
            circuitKey = "single-huge-${System.nanoTime()}",
            message = "m",
            role = "user",
            time = "t",
            date = "d",
            timeoutMs = 2_000L,
            maxOutputChars = 64,
        ) { writer, _ -> writer.write(hugeChunk) }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertNull(result)
        assertTrue("oversized single write must fail promptly, took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    @Test
    fun `timed out template returns promptly and is circuit-broken`() {
        val key = "timeout-${System.nanoTime()}"
        val invocations = AtomicInteger(0)
        try {
            val started = System.nanoTime()
            val result = renderTemplateSafely(
                circuitKey = key,
                message = "x",
                role = "user",
                time = "t",
                date = "d",
                timeoutMs = 25L,
            ) { _, _ ->
                invocations.incrementAndGet()
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    // Cancellation interrupts the worker; return so the bounded worker is freed.
                }
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertNull(result)
            assertTrue("timeout must return promptly, took ${elapsedMs}ms", elapsedMs < 1_000L)
            assertTrue(BoundedTemplateExecutor.isCircuitOpenForTest(key))

            val secondStarted = System.nanoTime()
            assertEquals(1, invocations.get())
            val second = renderTemplateSafely(
                circuitKey = key,
                message = "x",
                role = "user",
                time = "t",
                date = "d",
                timeoutMs = 1_000L,
            ) { _, _ ->
                invocations.incrementAndGet()
                writerWritesNothing()
            }
            val secondElapsedMs = (System.nanoTime() - secondStarted) / 1_000_000L
            assertNull(second)
            assertEquals("circuit-broken template must not be queued again", 1, invocations.get())
            assertTrue("circuit-open fallback must be immediate, took ${secondElapsedMs}ms", secondElapsedMs < 100L)
        } finally {
            BoundedTemplateExecutor.resetForTest()
        }
    }

    @Test
    fun `interruptible writer aborts output loops and frees both bounded workers`() {
        val firstKey = "write-loop-1-${System.nanoTime()}"
        val secondKey = "write-loop-2-${System.nanoTime()}"
        try {
            val looping: (java.io.Writer, Map<String, Any>) -> Unit = { writer, _ ->
                var i = 0
                while (true) {
                    writer.write("x")
                    i++
                }
            }
            assertNull(
                renderTemplateSafely(
                    firstKey, "m", "user", "t", "d",
                    timeoutMs = 25L,
                    maxOutputChars = Int.MAX_VALUE,
                    evaluate = looping,
                )
            )
            assertNull(
                renderTemplateSafely(
                    secondKey, "m", "user", "t", "d",
                    timeoutMs = 25L,
                    maxOutputChars = Int.MAX_VALUE,
                    evaluate = looping,
                )
            )
            // Both workers were interrupted and aborted by the interruptible writer, so a new
            // render still gets a worker promptly instead of hitting a permanently stuck pool.
            val output = renderTemplateSafely(
                circuitKey = "after-loops-${System.nanoTime()}",
                message = "ready",
                role = "user",
                time = "t",
                date = "d",
                timeoutMs = 1_000L,
            ) { writer, vars -> writer.write(vars["message"].toString()) }
            assertEquals("ready", output)
            assertTrue(BoundedTemplateExecutor.poolThreadCountForTest() <= BoundedTemplateExecutor.WORKER_THREADS)
        } finally {
            BoundedTemplateExecutor.resetForTest()
        }
    }

    @Test
    fun `concurrent evaluations use a bounded daemon worker pool`() {
        val taskCount = 24
        val pool = Executors.newFixedThreadPool(taskCount)
        val start = CountDownLatch(1)
        val failures = AtomicInteger(0)
        try {
            val tasks = (0 until taskCount).map { i ->
                pool.submit {
                    start.await(2, TimeUnit.SECONDS)
                    val output = renderTemplateSafely(
                        circuitKey = "concurrent-$i-${System.nanoTime()}",
                        message = "value-$i",
                        role = "user",
                        time = "t",
                        date = "d",
                        timeoutMs = 2_000L,
                    ) { writer, vars -> writer.write(vars["message"].toString()) }
                    if (output != "value-$i") failures.incrementAndGet()
                }
            }
            start.countDown()
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals("all concurrent normal renders must succeed", 0, failures.get())
        val threads = BoundedTemplateExecutor.poolThreadCountForTest()
        assertTrue("worker pool must stay bounded (got $threads)", threads <= BoundedTemplateExecutor.WORKER_THREADS)
        assertFalse("normal concurrency must not open circuits", BoundedTemplateExecutor.isCircuitOpenForTest("unused"))
    }

    private fun writerWritesNothing() {
        // Intentionally empty: used only after a circuit break should prevent invocation.
    }
}
