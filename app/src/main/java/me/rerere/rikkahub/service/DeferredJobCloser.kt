package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Closes a resource that must not be deleted while owner jobs are still running.
 *
 * When no owner job is active the close runs immediately (bounded by the caller's context).
 * Otherwise the resource is detached from its registry by the caller and a supervised
 * background cleanup waits for every listed job before invoking [close]. A non-cooperative
 * job that never completes therefore leaks the resource rather than having it deleted while
 * still in use, and cancellation of the caller never cuts the cleanup short.
 */
internal class DeferredJobCloser<T>(
    private val scope: CoroutineScope,
    private val close: suspend (T) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    /**
     * @return true if [target] was closed before returning, false if cleanup was scheduled
     * after the currently active [waitForJobs] complete.
     */
    suspend fun closeNowOrAfter(target: T, waitForJobs: List<Job>): Boolean {
        // A cancelled-but-non-cooperative job is in Cancelling state (isActive == false) yet
        // still running; only jobs that have actually completed are safe to ignore.
        val active = waitForJobs.filter { !it.isCompleted }.distinct()
        if (active.isEmpty()) {
            withContext(NonCancellable) { close(target) }
            return true
        }
        scope.launch(dispatcher) {
            for (job in active) {
                withContext(NonCancellable) {
                    try {
                        job.join()
                    } catch (_: CancellationException) {
                        // NonCancellable means only the job's own state matters; continue
                        // joining the remaining jobs and clean up once they are all done.
                    } catch (_: Throwable) {
                    }
                }
            }
            withContext(NonCancellable) {
                try {
                    close(target)
                } catch (_: Throwable) {
                }
            }
        }
        return false
    }
}
