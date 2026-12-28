package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScratchShellLocksTest {

    @Test
    fun `serialized command locks exclude export and concurrent command until release`() = runBlocking {
        val locks = ScratchShellLocks()
        val exportEntered = CompletableDeferred<Unit>()
        val releaseExport = CompletableDeferred<Unit>()
        val exportJob = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withCommand {
                locks.withPrep { check(true) }
                exportEntered.complete(Unit)
                releaseExport.await()
            }
        }
        exportEntered.await()

        var commandRan = false
        val commandJob = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withCommand {
                locks.withPrep { commandRan = true }
            }
        }
        assertFalse("command must not enter while export holds the command mutex", commandRan)
        assertFalse(commandJob.isCompleted)

        // Prep-only cleanup must not deadlock against a held command lock.
        locks.withPrep { /* no-op */ }

        releaseExport.complete(Unit)
        exportJob.join()
        commandJob.join()
        assertTrue(commandRan)
    }

    @Test
    fun `lock order command then prep is deadlock free for concurrent operations`() = runBlocking {
        val locks = ScratchShellLocks()
        val first = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job1 = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withCommand {
                locks.withPrep { first.complete(Unit) }
                release.await()
            }
        }
        first.await()
        val secondRan = CompletableDeferred<Unit>()
        val job2 = launch(start = CoroutineStart.UNDISPATCHED) {
            locks.withCommand {
                locks.withPrep { secondRan.complete(Unit) }
            }
        }
        assertFalse(secondRan.isCompleted)
        release.complete(Unit)
        job1.join()
        job2.join()
        assertTrue(secondRan.isCompleted)
    }
}
