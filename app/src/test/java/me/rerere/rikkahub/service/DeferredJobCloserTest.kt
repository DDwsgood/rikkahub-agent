package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeferredJobCloserTest {

    @Test
    fun `closes immediately when there are no active jobs`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val closed = mutableListOf<String>()
            val closer = DeferredJobCloser<String>(scope = scope, dispatcher = dispatcher) { closed += it }
            val didCloseNow = closer.closeNowOrAfter("shell", emptyList())
            assertTrue(didCloseNow)
            assertEquals(listOf("shell"), closed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `defers close until every active job completes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val gate = CompletableDeferred<Unit>()
            val job = scope.launch { gate.await() }
            runCurrent()
            val closed = mutableListOf<String>()
            val closer = DeferredJobCloser<String>(scope = scope, dispatcher = dispatcher) { closed += it }

            val didCloseNow = closer.closeNowOrAfter("shell", listOf(job))
            assertFalse(didCloseNow)
            runCurrent()
            assertTrue("resource must not be closed while its job is active", closed.isEmpty())

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("shell"), closed)
            assertTrue(job.isCompleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelled but non-cooperative job still defers close until it actually exits`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val gate = CompletableDeferred<Unit>()
            val job = scope.launch {
                withContext(NonCancellable) { gate.await() }
            }
            runCurrent()
            job.cancel()
            assertFalse("cancelled job still suspended in NonCancellable must be treated as live", job.isCompleted)

            val closed = mutableListOf<String>()
            val closer = DeferredJobCloser<String>(scope = scope, dispatcher = dispatcher) { closed += it }
            assertFalse(closer.closeNowOrAfter("shell", listOf(job)))
            runCurrent()
            assertTrue("resource must not be closed just because job.isActive became false", closed.isEmpty())

            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("shell"), closed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `single trailing lambda binds to close with default dispatcher`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val closed = mutableListOf<String>()
            val closer = DeferredJobCloser<String>(scope) { closed += it }
            assertTrue(closer.closeNowOrAfter("shell", emptyList()))
            assertEquals(listOf("shell"), closed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `completed jobs are treated as inactive and close immediately`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val job = scope.launch { }
            runCurrent()
            assertTrue(job.isCompleted)
            val closed = mutableListOf<String>()
            val closer = DeferredJobCloser<String>(scope = scope, dispatcher = dispatcher) { closed += it }
            assertTrue(closer.closeNowOrAfter("shell", listOf(job)))
            assertEquals(listOf("shell"), closed)
        } finally {
            scope.cancel()
        }
    }
}
