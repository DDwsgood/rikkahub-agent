package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class UserStoppedRunTest {

    @Test
    fun `stopping a registered run ends only the run and the caller continues`() = runBlocking {
        val taskId = Uuid.random()
        val started = CompletableDeferred<Unit>()
        val caller = async(Dispatchers.Default) {
            val outcome = runStoppableByUser(onStopped = { OUTCOME_CANCELLED }) {
                withContext(Dispatchers.IO) {
                    ActiveCronRunRegistry.register(taskId, currentCoroutineContext()[Job])
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            "$outcome:rescheduled"
        }
        started.await()
        assertTrue(ActiveCronRunRegistry.cancel(taskId))
        assertEquals("cancelled:rescheduled", caller.await())
        assertFalse(ActiveCronRunRegistry.isControllable(taskId))
    }

    @Test
    fun `a stopped worker still propagates its cancellation`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var continued = false
        val caller = async(Dispatchers.Default) {
            runStoppableByUser(onStopped = {}) {
                started.complete(Unit)
                awaitCancellation()
            }
            continued = true
        }
        started.await()
        caller.cancel(CancellationException("worker stopped"))
        caller.join()
        assertTrue(caller.isCancelled)
        assertFalse(continued)
    }

    @Test
    fun `user stop during a worker stop does not continue the schedule`() = runBlocking {
        val runJob = CompletableDeferred<Job>()
        var onStoppedCalled = false
        val caller = async(Dispatchers.Default) {
            runStoppableByUser(onStopped = { onStoppedCalled = true }) {
                runJob.complete(currentCoroutineContext()[Job]!!)
                try {
                    awaitCancellation()
                } finally {
                    this@async.coroutineContext[Job]!!.cancel()
                }
            }
        }
        runJob.await().cancel(RunStoppedByUserException())
        caller.join()
        assertTrue(caller.isCancelled)
        assertFalse(onStoppedCalled)
    }

    @Test
    fun `user-requested endings do not alert`() {
        assertTrue(isIntentionalNonRun(OUTCOME_CANCELLED))
        assertTrue(isIntentionalNonRun("skipped"))
        assertFalse(isIntentionalNonRun("failed"))
        assertFalse(isIntentionalNonRun("success"))
    }
}
