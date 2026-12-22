package me.rerere.rikkahub

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val TEST_TIMEOUT_MS = 2_000L

@OptIn(ExperimentalUuidApi::class)
class StartupGateAndHeadlessTest {

    private fun awaitThreadBlocked(thread: Thread, timeoutMs: Long = TEST_TIMEOUT_MS) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (thread.isAlive &&
            thread.state != Thread.State.WAITING &&
            thread.state != Thread.State.TIMED_WAITING
        ) {
            if (System.nanoTime() >= deadline) {
                fail("waiter thread did not block within ${timeoutMs}ms (state=${thread.state})")
            }
            Thread.onSpinWait()
        }
        if (!thread.isAlive) fail("waiter thread exited without blocking")
    }

    private fun releaseAndResetGate() {
        runCatching { AppStartupGate.markReady() }
        runCatching { AppStartupGate.markCriticalReady() }
        AppStartupGate.resetForTest()
    }

    @Test
    fun `startup gate blocks ready waiters until markReady`() = runBlocking {
        AppStartupGate.resetForTest()
        var waiter: Deferred<Unit>? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val completed = AtomicBoolean(false)
            // UNDISPATCHED runs until awaitReady suspends on the incomplete gate: this is a
            // deterministic signal that the waiter is blocked, with no timing sleep.
            val activeWaiter = async(start = CoroutineStart.UNDISPATCHED) {
                AppStartupGate.awaitReady()
                completed.set(true)
            }
            waiter = activeWaiter
            assertFalse("waiters must stay suspended until restore completes", completed.get())
            AppStartupGate.markReady()
            withTimeout(TEST_TIMEOUT_MS) { activeWaiter.await() }
            assertTrue(completed.get())
        } finally {
            waiter?.cancel()
            releaseAndResetGate()
        }
    }

    @Test
    fun `startup gate blocking latch releases on markReady`() {
        AppStartupGate.resetForTest()
        val released = AtomicBoolean(false)
        var thread: Thread? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val worker = Thread {
                AppStartupGate.awaitReadyBlocking()
                released.set(true)
            }.apply {
                isDaemon = true
                start()
            }
            thread = worker
            awaitThreadBlocked(worker)
            assertFalse("blocking DB opener must wait for restore", released.get())
            AppStartupGate.markReady()
            worker.join(TEST_TIMEOUT_MS)
            assertFalse("blocking DB opener must wake on markReady", worker.isAlive)
            assertTrue("blocking DB opener must continue after markReady", released.get())
        } finally {
            releaseAndResetGate()
            thread?.join(TEST_TIMEOUT_MS)
        }
    }

    @Test
    fun `failStartup wakes an already blocked latch with failure`() {
        AppStartupGate.resetForTest()
        val failure = IllegalStateException("blocked")
        val thrown = AtomicReference<Throwable?>()
        var thread: Thread? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val worker = Thread {
                thrown.set(runCatching { AppStartupGate.awaitReadyBlocking() }.exceptionOrNull())
            }.apply {
                isDaemon = true
                start()
            }
            thread = worker
            awaitThreadBlocked(worker)
            assertNull("blocking waiter must not return before failStartup", thrown.get())
            AppStartupGate.failStartup(failure)
            worker.join(TEST_TIMEOUT_MS)
            assertFalse("waiter must wake", worker.isAlive)
            assertTrue(thrown.get() is IllegalStateException)
            assertTrue(thrown.get()!!.cause === failure)
        } finally {
            thread?.let { worker ->
                if (worker.isAlive) {
                    AppStartupGate.failStartup(failure)
                    worker.join(TEST_TIMEOUT_MS)
                }
            }
            releaseAndResetGate()
        }
    }

    @Test
    fun `critical gate is separate from restore gate`() = runBlocking {
        AppStartupGate.resetForTest()
        var waiter: Deferred<Unit>? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.markReady()
            val criticalDone = AtomicBoolean(false)
            val activeWaiter = async(start = CoroutineStart.UNDISPATCHED) {
                AppStartupGate.awaitCriticalReady()
                criticalDone.set(true)
            }
            waiter = activeWaiter
            assertFalse("scheduler reconcile waits for migration/sweep", criticalDone.get())
            AppStartupGate.markCriticalReady()
            withTimeout(TEST_TIMEOUT_MS) { activeWaiter.await() }
            assertTrue(criticalDone.get())
        } finally {
            waiter?.cancel()
            releaseAndResetGate()
        }
    }

    @Test
    fun `unarmed startup gate does not block tests`() = runBlocking {
        AppStartupGate.resetForTest()
        try {
            withTimeout(TEST_TIMEOUT_MS) {
                AppStartupGate.awaitReady()
                AppStartupGate.awaitCriticalReady()
            }
        } finally {
            releaseAndResetGate()
        }
    }

    @Test
    fun `failed startup restore blocks both suspend and blocking waiters and markReady cannot unblock`() = runBlocking {
        AppStartupGate.resetForTest()
        var suspendWaiter: Deferred<Result<Unit>>? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val failure = IllegalStateException("restore recovery required")
            val activeWaiter = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { AppStartupGate.awaitReady() }
            }
            suspendWaiter = activeWaiter
            assertFalse("waiter must still be suspended before failure", activeWaiter.isCompleted)

            AppStartupGate.failStartup(failure)
            val suspendResult = withTimeout(TEST_TIMEOUT_MS) { activeWaiter.await() }
            assertTrue("suspend waiter must fail instead of becoming ready", suspendResult.isFailure)
            val suspendException = suspendResult.exceptionOrNull()
            assertTrue(
                "suspend waiter must fail with the startup failure or wrap it as cause",
                suspendException === failure || suspendException?.cause === failure,
            )

            // markReady after a failure must not reopen the gate.
            AppStartupGate.markReady()
            val again = runCatching { AppStartupGate.awaitReady() }
            assertTrue(again.isFailure)

            val blockingFailure = runCatching { AppStartupGate.awaitReadyBlocking() }.exceptionOrNull()
            assertTrue("blocking DB opener must throw instead of opening half-restored data", blockingFailure is IllegalStateException)
            assertTrue(blockingFailure!!.cause === failure)
        } finally {
            suspendWaiter?.cancel()
            releaseAndResetGate()
        }
    }

    @Test
    fun `failed startup wakes critical gate waiter and future calls fail fast`() = runBlocking {
        AppStartupGate.resetForTest()
        var waiter: Deferred<Result<Unit>>? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            val failure = IllegalStateException("restore recovery required")
            val activeWaiter = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { AppStartupGate.awaitCriticalReady() }
            }
            waiter = activeWaiter
            assertFalse("critical waiter must stay suspended before failure", activeWaiter.isCompleted)

            AppStartupGate.failStartup(failure)
            val result = withTimeout(TEST_TIMEOUT_MS) { activeWaiter.await() }
            assertTrue("critical waiter must fail instead of hanging forever", result.isFailure)
            val exception = result.exceptionOrNull()
            assertTrue(
                "critical waiter must observe the startup failure",
                exception === failure || exception?.cause === failure,
            )

            val later = runCatching { AppStartupGate.awaitCriticalReady() }
            assertTrue(later.isFailure)
            assertTrue(later.exceptionOrNull() === failure)

            // Late markCriticalReady must not reopen a failed startup gate.
            AppStartupGate.markCriticalReady()
            val stillFailed = runCatching { AppStartupGate.awaitCriticalReady() }
            assertTrue(stillFailed.isFailure)
        } finally {
            waiter?.cancel()
            releaseAndResetGate()
        }
    }

    @Test
    fun `headless token refcount and precise snapshot remove do not wipe concurrent marks`() {
        val shared = Uuid.random()
        val orphan = Uuid.random()
        val addedLater = Uuid.random()
        HeadlessConversations.clearAll()
        try {
            HeadlessConversations.acquireBrowserHeadless(shared, "telegram:1")
            HeadlessConversations.acquireBrowserHeadless(shared, "telegram:2")
            assertTrue(HeadlessConversations.isHeadless(shared))
            assertFalse(HeadlessConversations.shouldAutoApprove(shared))
            HeadlessConversations.releaseBrowserHeadless(shared, "telegram:1")
            assertTrue("still held by second token", HeadlessConversations.isHeadless(shared))
            HeadlessConversations.releaseBrowserHeadless(shared, "telegram:2")
            assertFalse(HeadlessConversations.isHeadless(shared))

            HeadlessConversations.mark(orphan)
            HeadlessConversations.mark(addedLater)
            val snapshot = HeadlessConversations.snapshot()
            assertTrue(snapshot.activeIds.containsAll(setOf(orphan, addedLater)))
            // Simulate sweep taking snapshot, then a new task marking another conversation.
            HeadlessConversations.mark(Uuid.random())
            HeadlessConversations.remove(snapshot, setOf(orphan))
            assertFalse("swept id removed", HeadlessConversations.isHeadless(orphan))
            assertFalse("auto-approve removed too", HeadlessConversations.shouldAutoApprove(orphan))
            assertTrue("newly marked conversation survives precise cleanup", HeadlessConversations.isHeadless(addedLater))
            assertTrue(HeadlessConversations.shouldAutoApprove(addedLater))

            HeadlessConversations.clearAll()
            assertTrue(HeadlessConversations.activeIds().isEmpty())
        } finally {
            HeadlessConversations.clearAll()
        }
    }

    @Test
    fun `snapshot remove keeps same-conversation tokens acquired after snapshot`() {
        val shared = Uuid.random()
        val orphan = Uuid.random()
        val notHandled = Uuid.random()
        HeadlessConversations.clearAll()
        try {
            HeadlessConversations.acquireBrowserHeadless(shared, "telegram:1:old")
            HeadlessConversations.acquireBrowserHeadless(orphan, "telegram:2:old")
            HeadlessConversations.acquireBrowserHeadless(notHandled, "telegram:3:old")
            val snapshot = HeadlessConversations.snapshot()

            // New turn on the same shared conversation while the startup sweep is suspended.
            HeadlessConversations.acquireBrowserHeadless(shared, "telegram:1:new")
            HeadlessConversations.remove(snapshot, setOf(shared, orphan))

            assertTrue("new token on swept conversation must survive", HeadlessConversations.isHeadless(shared))
            assertFalse("old-only orphan conversation is cleared", HeadlessConversations.isHeadless(orphan))
            assertTrue("unhandled conversation is untouched", HeadlessConversations.isHeadless(notHandled))

            HeadlessConversations.releaseBrowserHeadless(shared, "telegram:1:new")
            assertFalse(
                "old token must have been cleared, so releasing the new token leaves no owners",
                HeadlessConversations.isHeadless(shared),
            )
        } finally {
            HeadlessConversations.clearAll()
        }
    }

    @Test
    fun `snapshot remove keeps same-conversation marks added after snapshot`() {
        val shared = Uuid.random()
        val orphan = Uuid.random()
        HeadlessConversations.clearAll()
        try {
            HeadlessConversations.mark(shared)
            HeadlessConversations.mark(orphan)
            val snapshot = HeadlessConversations.snapshot()

            // A new worker re-marks the shared conversation during the sweep window.
            HeadlessConversations.mark(shared)
            HeadlessConversations.remove(snapshot, setOf(shared, orphan))

            assertTrue("new mark on swept conversation must survive", HeadlessConversations.isHeadless(shared))
            assertTrue(
                "new auto-approve mark on swept conversation must survive",
                HeadlessConversations.shouldAutoApprove(shared),
            )
            assertFalse("old mark on orphan must be cleared", HeadlessConversations.isHeadless(orphan))
            assertFalse("old auto-approve on orphan must be cleared", HeadlessConversations.shouldAutoApprove(orphan))
        } finally {
            HeadlessConversations.clearAll()
        }
    }

    @Test
    fun `snapshot remove keeps same token re-acquired after release`() {
        val conv = Uuid.random()
        HeadlessConversations.clearAll()
        try {
            HeadlessConversations.acquireBrowserHeadless(conv, "legacy")
            val snapshot = HeadlessConversations.snapshot()
            HeadlessConversations.releaseBrowserHeadless(conv, "legacy")
            HeadlessConversations.acquireBrowserHeadless(conv, "legacy")

            HeadlessConversations.remove(snapshot, setOf(conv))

            assertTrue("re-acquired token is a new owner and must survive", HeadlessConversations.isHeadless(conv))
            HeadlessConversations.releaseBrowserHeadless(conv, "legacy")
            assertFalse(HeadlessConversations.isHeadless(conv))
        } finally {
            HeadlessConversations.clearAll()
        }
    }

    @Test
    fun `concurrent acquire and release of browser headless tokens never loses ownership`() {
        val conv = Uuid.random()
        HeadlessConversations.clearAll()
        val threads = 8
        val tokensPerThread = 50
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val start = CountDownLatch(1)
            val acquired = CountDownLatch(threads)
            val releaseHalf = CountDownLatch(1)
            val released = CountDownLatch(threads)
            repeat(threads) { t ->
                pool.execute {
                    start.await()
                    repeat(tokensPerThread) { i ->
                        HeadlessConversations.acquireBrowserHeadless(conv, "t$t:$i")
                    }
                    acquired.countDown()
                    releaseHalf.await()
                    repeat(tokensPerThread / 2) { i ->
                        HeadlessConversations.releaseBrowserHeadless(conv, "t$t:$i")
                    }
                    released.countDown()
                }
            }
            start.countDown()
            assertTrue(acquired.await(5, TimeUnit.SECONDS))
            assertTrue("all acquired tokens must keep conversation headless", HeadlessConversations.isHeadless(conv))
            assertTrue(conv in HeadlessConversations.activeIds())
            releaseHalf.countDown()
            assertTrue(released.await(5, TimeUnit.SECONDS))
            assertTrue("remaining half of tokens must still hold ownership", HeadlessConversations.isHeadless(conv))

            // Release the remaining tokens concurrently; final release clears the map entry.
            val finish = CountDownLatch(threads)
            val releaseRest = CountDownLatch(1)
            repeat(threads) { t ->
                pool.execute {
                    releaseRest.await()
                    for (i in (tokensPerThread / 2) until tokensPerThread) {
                        HeadlessConversations.releaseBrowserHeadless(conv, "t$t:$i")
                    }
                    finish.countDown()
                }
            }
            releaseRest.countDown()
            assertTrue(finish.await(5, TimeUnit.SECONDS))
            assertFalse(HeadlessConversations.isHeadless(conv))
            assertFalse(conv in HeadlessConversations.activeIds())
        } finally {
            pool.shutdownNow()
            HeadlessConversations.unmark(conv)
        }
    }
}
