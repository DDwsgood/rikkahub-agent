package me.rerere.locallm.litert

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Regression tests for the LiteRT callbackFlow terminal-close race (review C F12):
 * the old producer awaited a `CompletableDeferred` that the native callback completed
 * *before* calling `close()`, so the `callbackFlow` block could return while the channel
 * was still open and trip `CallbackFlowBuilder`'s `isClosedForSend` check with
 * `IllegalStateException`. `runCallbackTurn` now parks the producer in `awaitClose`, and
 * these tests exercise completion, error, cancellation, timeout, and synchronous-start
 * failure paths.
 */
class CallbackTurnFlowTest {

    @Test
    fun `completion closes the channel and delivers buffered events`() = runBlocking {
        val handleDeferred = CompletableDeferred<CallbackTurnHandle<String>>()
        var cancelCalls = 0
        val job = async {
            callbackFlow<String> {
                runCallbackTurn<String>(
                    cancelWaitTimeoutMs = 1_000,
                    onStart = { handleDeferred.complete(it) },
                    onCancel = { cancelCalls++ },
                )
            }.toList()
        }

        val handle = handleDeferred.await()
        assertTrue(handle.emit("first"))
        assertTrue(handle.emit("second"))
        handle.complete()
        handle.complete() // idempotent terminal signal

        assertEquals(
            listOf("first", "second"),
            withTimeout(2_000) { job.await() },
        )
        assertEquals(0, cancelCalls)
    }

    @Test
    fun `completion inside onStart returns an empty flow without tripping callbackFlow`() = runBlocking {
        var cancelCalls = 0
        val events = callbackFlow<String> {
            runCallbackTurn<String>(
                onStart = { it.complete() },
                onCancel = { cancelCalls++ },
            )
        }.toList()

        assertTrue(events.isEmpty())
        assertEquals(0, cancelCalls)
    }

    @Test
    fun `error close keeps events emitted before the failure and propagates the cause`() = runBlocking {
        val handleDeferred = CompletableDeferred<CallbackTurnHandle<String>>()
        val received = mutableListOf<String>()
        val thrownDeferred = CompletableDeferred<Throwable?>()
        val job = launch {
            val result = runCatching {
                callbackFlow<String> {
                    runCallbackTurn<String>(
                        cancelWaitTimeoutMs = 1_000,
                        onStart = { handleDeferred.complete(it) },
                        onCancel = { },
                    )
                }.collect { received += it }
            }
            thrownDeferred.complete(result.exceptionOrNull())
        }

        val handle = handleDeferred.await()
        assertTrue(handle.emit("before-error"))
        handle.fail(IOException("native failed"))

        val thrown = withTimeout(2_000) { thrownDeferred.await() }
        assertTrue("expected IOException, got $thrown", thrown is IOException)
        assertEquals("native failed", thrown?.message)
        assertEquals(listOf("before-error"), received)
        withTimeout(2_000) { job.join() }
    }

    @Test
    fun `native CancellationException terminal closes normally instead of failing`() = runBlocking {
        val handleDeferred = CompletableDeferred<CallbackTurnHandle<String>>()
        val job = async {
            callbackFlow<String> {
                runCallbackTurn<String>(
                    onStart = { handleDeferred.complete(it) },
                    onCancel = { },
                )
            }.toList()
        }

        val handle = handleDeferred.await()
        assertTrue(handle.emit("partial"))
        handle.fail(CancellationException("native cancelled"))

        assertEquals(listOf("partial"), withTimeout(2_000) { job.await() })
    }

    @Test
    fun `collector cancellation invokes onCancel and reports confirmation once native finishes`() = runBlocking {
        val handleDeferred = CompletableDeferred<CallbackTurnHandle<String>>()
        val started = CompletableDeferred<Unit>()
        val cancelStarted = CompletableDeferred<Unit>()
        val cancelResult = CompletableDeferred<Boolean>()
        val job = launch {
            callbackFlow<String> {
                runCallbackTurn<String>(
                    cancelWaitTimeoutMs = 2_000,
                    onStart = {
                        handleDeferred.complete(it)
                        started.complete(Unit)
                    },
                    onCancel = { cancelStarted.complete(Unit) },
                    onCancelResult = { cancelResult.complete(it) },
                )
            }.collect { }
        }

        started.await()
        val handle = handleDeferred.await()
        job.cancel()

        withTimeout(2_000) { cancelStarted.await() }
        // Native side confirms the cancel before the wait timeout.
        handle.fail(CancellationException("cancelled"))
        assertTrue(withTimeout(2_000) { cancelResult.await() })
        withTimeout(2_000) { job.join() }
        assertTrue(job.isCancelled)
    }

    @Test
    fun `cancellation timeout reports false and late terminal callbacks are harmless`() = runBlocking {
        val handleDeferred = CompletableDeferred<CallbackTurnHandle<String>>()
        val started = CompletableDeferred<Unit>()
        val cancelResult = CompletableDeferred<Boolean>()
        val job = launch {
            callbackFlow<String> {
                runCallbackTurn<String>(
                    cancelWaitTimeoutMs = 50,
                    onStart = {
                        handleDeferred.complete(it)
                        started.complete(Unit)
                    },
                    onCancel = { },
                    onCancelResult = { cancelResult.complete(it) },
                )
            }.collect { }
        }

        started.await()
        val handle = handleDeferred.await()
        job.cancel()

        assertFalse(withTimeout(2_000) { cancelResult.await() })
        withTimeout(2_000) { job.join() }

        // Late callbacks after timeout must remain harmless no-ops.
        handle.fail(IOException("late"))
        handle.complete()
        assertFalse("channel is closed after cancellation", handle.emit("after-cancel"))
    }

    @Test
    fun `repeated cross-thread completion never trips callbackFlow closed-state check`() = runBlocking {
        // Exercises both orderings (callback completes before awaitClose is entered vs while
        // it is suspended) from a different dispatcher, which is the interleaving the old
        // signal-before-close implementation could lose.
        repeat(100) {
            val handleDeferred = CompletableDeferred<CallbackTurnHandle<String>>()
            val job = async {
                callbackFlow<String> {
                    runCallbackTurn<String>(
                        cancelWaitTimeoutMs = 1_000,
                        onStart = { handleDeferred.complete(it) },
                        onCancel = { error("unexpected cancel") },
                    )
                }.toList()
            }
            val handle = handleDeferred.await()
            val completer = launch(kotlinx.coroutines.Dispatchers.Default) {
                handle.emit("x")
                handle.complete()
            }
            assertEquals(listOf("x"), withTimeout(2_000) { job.await() })
            withTimeout(2_000) { completer.join() }
        }
    }

    @Test
    fun `synchronous onStart failure propagates and does not run cancellation cleanup`() = runBlocking {
        var cancelCalls = 0
        val error = runCatching {
            callbackFlow<String> {
                runCallbackTurn<String>(
                    onStart = { throw IllegalArgumentException("bad start") },
                    onCancel = { cancelCalls++ },
                )
            }.toList()
        }.exceptionOrNull()

        assertTrue("expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertEquals(0, cancelCalls)
    }
}
