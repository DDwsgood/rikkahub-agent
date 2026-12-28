package me.rerere.rikkahub.service

import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredJobCloserTest {

    @Test
    fun `closes immediately when there are no active jobs`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val closed = mutableListOf<String>()
            val closer = DeferredJobCloser<String>(scope) { closed += it }
            val didCloseNow = closer.closeNowOrAfter("shell", emptyList())
            assertTrue(didCloseNow)
            assertEquals(listOf("shell"), closed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `defers close until every active job completes`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gate = CompletableDeferred<Unit>()
            val job = scope.launch { gate.await() }
            val closed = Collections.synchronizedList(mutableListOf<String>())
            val closer = DeferredJobCloser<String>(scope) { closed += it }

            val didCloseNow = closer.closeNowOrAfter("shell", listOf(job))
            assertFalse(didCloseNow)
            delay(50)
            assertTrue("resource must not be closed while its job is active", closed.isEmpty())

            gate.complete(Unit)
            withTimeout(2_000L) {
                while (closed.isEmpty()) delay(5)
            }
            assertEquals(listOf("shell"), closed)
            assertTrue(job.isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelled but non-cooperative job still defers close until it actually exits`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val gate = CompletableDeferred<Unit>()
            val job = scope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
            }
            delay(20)
            job.cancel()
            assertFalse("cancelled job still suspended in NonCancellable must be treated as live", job.isCompleted)

            val closed = Collections.synchronizedList(mutableListOf<String>())
            val closer = DeferredJobCloser<String>(scope) { closed += it }
            assertFalse(closer.closeNowOrAfter("shell", listOf(job)))
            delay(50)
            assertTrue("resource must not be closed just because job.isActive became false", closed.isEmpty())

            gate.complete(Unit)
            withTimeout(2_000L) {
                while (closed.isEmpty()) delay(5)
            }
            assertEquals(listOf("shell"), closed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `completed jobs are treated as inactive and close immediately`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val job = scope.launch { }
            job.join()
            val closed = mutableListOf<String>()
            val closer = DeferredJobCloser<String>(scope) { closed += it }
            assertTrue(closer.closeNowOrAfter("shell", listOf(job)))
            assertEquals(listOf("shell"), closed)
        } finally {
            scope.cancel()
        }
    }
}
