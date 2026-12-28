package me.rerere.rikkahub.utils

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CoroutineUtilsCancellationTest {

    @Test
    fun `runSuspendCatching captures failures but rethrows cancellation`() = runBlocking {
        val failure = runSuspendCatching { error("boom") }
        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull() is IllegalStateException)

        val cancellation = CancellationException("cancelled by caller")
        val thrown = try {
            runSuspendCatching { throw cancellation }
            null
        } catch (ce: CancellationException) {
            ce
        }
        assertSame(cancellation, thrown)
    }

    @Test
    fun `runCatchingCancellable rethrows cancellation`() {
        val cancellation = CancellationException("cancelled")
        val thrown = try {
            runCatchingCancellable { throw cancellation }
            null
        } catch (ce: CancellationException) {
            ce
        }
        assertSame(cancellation, thrown)
        assertTrue(runCatchingCancellable { error("boom") }.isFailure)
    }
}
