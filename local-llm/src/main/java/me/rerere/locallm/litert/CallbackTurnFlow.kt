package me.rerere.locallm.litert

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Controls exposed to a callback-driven generation started inside [runCallbackTurn].
 *
 * Callbacks may invoke these from any thread. [complete] and [fail] are idempotent: only the
 * first terminal signal closes the channel and releases [runCallbackTurn]'s cancellation
 * waiters.
 */
internal class CallbackTurnHandle<T>(
    private val sendEvent: (T) -> Boolean,
    private val onComplete: () -> Unit,
    private val onFail: (Throwable) -> Unit,
) {
    /** Non-blocking send; returns false if the collector is already gone. */
    fun emit(event: T): Boolean = sendEvent(event)

    /** Normal terminal callback. Closes the flow channel and wakes cancel waiters. */
    fun complete() = onComplete()

    /** Error terminal callback. Closes the channel with [cause] and wakes cancel waiters. */
    fun fail(cause: Throwable) = onFail(cause)
}

/**
 * Runs one callback-driven turn inside a [callbackFlow] producer using [awaitClose] as the
 * final suspension.
 *
 * Why not wait on a `CompletableDeferred` and let the block return: the native callback used
 * to do `terminalSignal.complete(); close()` in that order, so the producer could resume
 * from the deferred and return from the `callbackFlow` block before `close()` executed on
 * the callback thread. `CallbackFlowBuilder.collectTo` checks `isClosedForSend` after the
 * block returns and throws `IllegalStateException` in that window. Here [awaitClose] only
 * resumes once the channel is actually closed ([CallbackTurnHandle.complete] / [fail] close
 * the channel before signalling waiters, and collector cancellation closes it too), so the
 * producer can never beat the channel closure.
 *
 * On collector cancellation before the terminal callback, [onCancel] runs and then the
 * terminal signal is awaited in a `NonCancellable` block up to [cancelWaitTimeoutMs].
 * [onCancelResult] receives `true` when the native callback confirmed completion in time and
 * `false` on timeout; callers use that to mark state that must not be reused (e.g. force a
 * cold conversation rebuild and ignore late callbacks).
 *
 * If [onStart] throws synchronously (for example the SDK rejects `sendMessageAsync`), the
 * exception propagates and closes the flow; [onCancel] is not invoked because no
 * cancellation happened.
 */
internal suspend fun <T> ProducerScope<T>.runCallbackTurn(
    cancelWaitTimeoutMs: Long = 5_000L,
    onStart: (CallbackTurnHandle<T>) -> Unit,
    onCancel: () -> Unit,
    onCancelResult: (confirmed: Boolean) -> Unit = {},
) {
    val terminalSignal = CompletableDeferred<Unit>()
    val finished = AtomicBoolean(false)

    fun finish(cause: Throwable?) {
        if (!finished.compareAndSet(false, true)) return
        if (cause == null || cause is CancellationException) {
            close()
        } else {
            close(cause)
        }
        // Complete after close: the producer waits on awaitClose for channel closure, while
        // cancellation cleanup waits on terminalSignal.
        terminalSignal.complete(Unit)
    }

    val handle = CallbackTurnHandle<T>(
        sendEvent = { trySend(it).isSuccess },
        onComplete = { finish(null) },
        onFail = { finish(it) },
    )

    try {
        onStart(handle)
    } catch (t: Throwable) {
        finished.set(true)
        terminalSignal.complete(Unit)
        throw t
    }

    try {
        awaitClose()
    } finally {
        if (!finished.get()) {
            onCancel()
            val confirmed = withContext(NonCancellable) {
                withTimeoutOrNull(cancelWaitTimeoutMs) {
                    terminalSignal.await()
                    true
                } ?: false
            }
            onCancelResult(confirmed)
        }
    }
}
