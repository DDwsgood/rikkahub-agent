package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The user stopped this one run; the schedule that started it stays valid. */
class RunStoppedByUserException : CancellationException("Cancelled by user")

/**
 * Runs [block] in its own scope so that cancelling the run with [RunStoppedByUserException] ends
 * only the run and returns [onStopped]. Any other cancellation (the system stopping the worker,
 * the plan being disabled or deleted) still propagates.
 */
internal suspend fun <T> runStoppableByUser(
    onStopped: suspend () -> T,
    block: suspend CoroutineScope.() -> T,
): T = try {
    coroutineScope(block)
} catch (stopped: RunStoppedByUserException) {
    currentCoroutineContext().ensureActive()
    onStopped()
}
