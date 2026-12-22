package me.rerere.rikkahub.data.db.fts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

/**
 * Targeted regression tests for:
 * 1. P1-Reg-3: FTS search query joins live `ConversationEntity.title` and qualifies sort columns
 *    to avoid ambiguous `update_at` SQLite errors.
 * 2. P1-Gap-P1-1: [WorkspaceTerminalRegistry] rejects stale mount-generation registrations.
 * 3. P1-Gap-P1-8: [ConversationSession.sendExecutionMutex] + [ConversationSession.setJob] keeps
 *    3+ rapid sends strictly serialized even when a middle send is displaced immediately.
 */
class MessageFtsTitleSyncTest {

    @Test
    fun ftsSearchQueryJoinsLiveConversationTitleAndQualifiesOrderByColumns() {
        for (sort in MessageSearchSort.entries) {
            val sql = MessageFtsManager.buildSearchQuerySql(sort)
            assertTrue("Query must INNER JOIN ConversationEntity for live titles: $sql", sql.contains("INNER JOIN ConversationEntity"))
            assertTrue(sql.contains("ts.session_kind = 'scratchpad'"))
            assertTrue("Query must prefer live ConversationEntity.title: $sql", sql.contains("COALESCE(c.title, message_fts.title)"))
            assertTrue("ORDER BY must qualify message_fts.update_at to avoid ambiguity: $sql", sql.contains("message_fts.update_at"))
            assertTrue("ORDER BY must qualify message_fts.rank: $sql", sql.contains("message_fts.rank"))
        }
    }

    @Test
    fun terminalRegistryRejectsStaleMountGenerationSnapshot() {
        val wsId = "ws-gen-test-${Uuid.random()}"
        WorkspaceTerminalRegistry.resetForTest(wsId)
        try {
            val snapshotGen = WorkspaceTerminalRegistry.currentGeneration(wsId)
            assertEquals(0L, snapshotGen)

            // Mount policy changes BEFORE the first session finishes constructing & registering.
            val bumped = WorkspaceTerminalRegistry.bumpGenerationAndFinishAll(wsId)
            assertEquals(1L, bumped)
            assertEquals(1L, WorkspaceTerminalRegistry.generationFlow(wsId).value)

            // Registering with stale snapshotGen must be rejected without starting or finishing.
            var staleStarted = false
            var staleFinished = false
            assertFalse(
                WorkspaceTerminalRegistry.registerAndStartKeyed(
                    workspaceId = wsId,
                    sessionKey = "stale-session",
                    expectedGeneration = snapshotGen,
                    start = { staleStarted = true },
                    onFinish = { staleFinished = true },
                )
            )
            assertFalse(staleStarted)
            assertFalse(staleFinished)

            var started = false
            var finished = 0
            assertTrue(
                WorkspaceTerminalRegistry.registerAndStartKeyed(
                    workspaceId = wsId,
                    sessionKey = "live-session",
                    expectedGeneration = bumped,
                    start = { started = true },
                    onFinish = { finished++ },
                )
            )
            assertTrue(started)
            assertEquals(0, finished)

            // A policy bump must finish all live sessions exactly once.
            assertEquals(2L, WorkspaceTerminalRegistry.bumpGenerationAndFinishAll(wsId))
            assertEquals(1, finished)

            // An explicitly unregistered session must not be finished by a later bump.
            var unregisteredFinished = 0
            assertTrue(
                WorkspaceTerminalRegistry.registerAndStartKeyed(
                    workspaceId = wsId,
                    sessionKey = "unregistered",
                    expectedGeneration = 2L,
                    start = {},
                    onFinish = { unregisteredFinished++ },
                )
            )
            WorkspaceTerminalRegistry.unregisterKeyed(wsId, "unregistered")
            WorkspaceTerminalRegistry.bumpGenerationAndFinishAll(wsId)
            assertEquals(0, unregisteredFinished)
        } finally {
            WorkspaceTerminalRegistry.resetForTest(wsId)
        }
    }

    @Test
    fun threeRapidSendsNeverOverlapEvenWhenMiddleSendIsReplacedImmediately() = runBlocking {
        val convId = Uuid.random()
        val idleCallbacks = AtomicInteger(0)
        val session = ConversationSession(
            id = convId,
            initial = Conversation.ofId(convId, Uuid.random()),
            scope = this,
            onIdle = { idleCallbacks.incrementAndGet() },
            idleTimeoutMs = 50L,
        )

        try {
            // ConversationSession now exposes the upstream getJob()/setJob() pair (the fork's
            // replaceJob() was dropped by the merge). setJob() both cancels the displaced job and
            // starts the new one, which is exactly what ChatService.startMessageTurn does, so the
            // helper keeps the test on the production code path.
            fun replaceJob(job: Job): Job? {
                val previous = session.getJob()
                session.setJob(job)
                return previous
            }

            val firstEntered = CompletableDeferred<Unit>()
            val allowFirstUnwind = CompletableDeferred<Unit>()
            val activeConcurrency = AtomicInteger(0)
            val maxConcurrency = AtomicInteger(0)

            fun recordConcurrency(delta: Int) {
                val now = activeConcurrency.addAndGet(delta)
                maxConcurrency.accumulateAndGet(now, ::maxOf)
            }

            // Job 1 enters sendExecutionMutex and stays unwinding briefly even after cancellation
            var prev1: Job? = null
            val job1 = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                runCatching { prev1?.join() }
                session.sendExecutionMutex.withLock {
                    recordConcurrency(1)
                    firstEntered.complete(Unit)
                    try {
                        allowFirstUnwind.await()
                    } finally {
                        // Simulate slow non-cancellable cleanup before exiting
                        Thread.sleep(40)
                        recordConcurrency(-1)
                    }
                }
            }
            prev1 = replaceJob(job1)
            withTimeout(2_000L) { firstEntered.await() }

            // Job 2 is displaced by Job 3 as soon as it is registered (never reaches the mutex).
            var prev2: Job? = null
            val job2 = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                runCatching { prev2?.join() }
                session.sendExecutionMutex.withLock {
                    recordConcurrency(1)
                    recordConcurrency(-1)
                }
            }
            prev2 = replaceJob(job2)
            // Job 3 arrives immediately and cancels job2 while it is still waiting on the mutex.

            var prev3: Job? = null
            val job3 = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                runCatching { prev3?.join() }
                session.sendExecutionMutex.withLock {
                    recordConcurrency(1)
                    Thread.sleep(20)
                    recordConcurrency(-1)
                }
            }
            prev3 = replaceJob(job3)
            // Release Job 1's unwind after a tiny delay so Job 3 is definitely racing it
            Thread.sleep(25)
            allowFirstUnwind.complete(Unit)

            withTimeout(5_000L) { job3.join() }
            withTimeout(5_000L) { job1.cancelAndJoin() }
            assertEquals("At most ONE send turn may execute inside sendExecutionMutex at a time", 1, maxConcurrency.get())
            assertEquals("Rapid sends must not report the session idle", 0, idleCallbacks.get())
        } finally {
            session.cleanup()
        }
        // Cleanup must cancel the pending idle check instead of leaking its delay into the suite.
        delay(120L)
        assertEquals("cleanup must cancel the pending idle check", 0, idleCallbacks.get())
    }
}
