package me.rerere.rikkahub

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Pins the startup-gate + orphan-sweep race fix:
 *  - background workers/schedulers wait for the critical startup gate (and fail closed on
 *    startup failure) before touching business data;
 *  - only prior-process restored headless occurrences are sweep candidates; current-process
 *    `[Scheduled]` conversations/marks created before or during the sweep are never deleted or
 *    stripped, while genuine prior-process orphans are still cleaned up.
 */
@OptIn(ExperimentalUuidApi::class)
class StartupSweepAndWorkerGateTest {

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    private fun releaseAndResetGate() {
        runCatching { AppStartupGate.markReady() }
        runCatching { AppStartupGate.markCriticalReady() }
        AppStartupGate.resetForTest()
    }

    @Test
    fun `background startup helper waits for critical gate after restore is ready`() = runBlocking {
        AppStartupGate.resetForTest()
        var waiter: Deferred<Boolean>? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.markReady()
            val completed = AtomicBoolean(false)
            val activeWaiter = async(start = CoroutineStart.UNDISPATCHED) {
                val ok = awaitBackgroundStartupReady()
                completed.set(true)
                ok
            }
            waiter = activeWaiter
            assertFalse("worker must wait until recovery/migration/sweep finishes", activeWaiter.isCompleted)
            assertFalse(completed.get())
            AppStartupGate.markCriticalReady()
            val ok = withTimeout(2_000L) { activeWaiter.await() }
            assertTrue(ok)
            assertTrue(completed.get())
        } finally {
            waiter?.cancel()
            releaseAndResetGate()
        }
    }

    @Test
    fun `background startup helper returns false on failed startup and true when unarmed`() = runBlocking {
        AppStartupGate.resetForTest()
        try {
            assertTrue("unarmed gate must not block JVM tests", withTimeout(2_000L) { awaitBackgroundStartupReady() })
            AppStartupGate.armStartup()
            AppStartupGate.preparePendingRestore()
            AppStartupGate.failStartup(IllegalStateException("restore failed"))
            assertFalse("fail-closed startup must defer workers", withTimeout(2_000L) { awaitBackgroundStartupReady() })
        } finally {
            releaseAndResetGate()
        }
    }

    @Test
    fun `background startup helper propagates cancellation while waiting`() = runBlocking {
        AppStartupGate.resetForTest()
        var waiter: Deferred<Boolean>? = null
        try {
            AppStartupGate.armStartup()
            AppStartupGate.markReady()
            val activeWaiter = async(start = CoroutineStart.UNDISPATCHED) { awaitBackgroundStartupReady() }
            waiter = activeWaiter
            assertFalse(activeWaiter.isCompleted)
            activeWaiter.cancelAndJoin()
            assertTrue(activeWaiter.isCancelled)
        } finally {
            waiter?.cancel()
            releaseAndResetGate()
        }
    }

    @Test
    fun `worker and scheduler entry points await critical startup gate`() {
        val workerChecks = listOf(
            Triple(
                "src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt",
                "awaitBackgroundStartupReady()",
                "CronJobRunningTracker.start(jobId)",
            ),
            Triple(
                "src/main/java/me/rerere/rikkahub/service/CronReconcileWorker.kt",
                "awaitBackgroundStartupReady()",
                "repo.getEnabled()",
            ),
            Triple(
                "src/main/java/me/rerere/rikkahub/workflow/trigger/WorkflowTimeCronWorker.kt",
                "awaitBackgroundStartupReady()",
                "registry.fireFromTimeCronWorker",
            ),
        )
        for ((path, gateCall, businessCall) in workerChecks) {
            val source = repoFile(path).readText()
            val gateIndex = source.indexOf(gateCall)
            val businessIndex = source.indexOf(businessCall)
            assertTrue("$path must call $gateCall", gateIndex >= 0)
            assertTrue("$path must still contain $businessCall", businessIndex >= 0)
            assertTrue(
                "$path must await startup gate before $businessCall (gate=$gateIndex business=$businessIndex)",
                gateIndex < businessIndex,
            )
        }
        val schedulerSource = repoFile("src/main/java/me/rerere/rikkahub/service/CronJobScheduler.kt").readText()
        val scheduleStart = schedulerSource.indexOf("suspend fun scheduleAllEnabled(")
        val reconcileStart = schedulerSource.indexOf("suspend fun reconcileAllEnabled(", scheduleStart)
        assertTrue("could not locate scheduleAllEnabled", scheduleStart >= 0 && reconcileStart > scheduleStart)
        val scheduleBody = schedulerSource.substring(scheduleStart, reconcileStart)
        val scheduleGate = scheduleBody.indexOf("AppStartupGate.awaitCriticalReady()")
        val scheduleRepo = scheduleBody.indexOf("repo.getEnabled()")
        assertTrue("scheduleAllEnabled must await critical startup", scheduleGate >= 0)
        assertTrue(
            "scheduleAllEnabled must await critical startup before reading schedules",
            scheduleGate < scheduleRepo,
        )
        val reconcileBody = schedulerSource.substring(reconcileStart)
        val reconcileGate = reconcileBody.indexOf("AppStartupGate.awaitCriticalReady()")
        val reconcileRepo = reconcileBody.indexOf("repo.getEnabled()")
        assertTrue("reconcileAllEnabled must keep awaiting critical startup", reconcileGate >= 0)
        assertTrue(
            "reconcileAllEnabled must await critical startup before reading schedules",
            reconcileGate < reconcileRepo,
        )
    }

    @Test
    fun `priorProcessSnapshot excludes current marks and re-acquired tokens`() {
        val orphan = Uuid.random()
        val untouchedTokenConv = Uuid.random()
        val currentBeforeRestore = Uuid.random()
        val reacquired = Uuid.random()
        HeadlessConversations.clearAll()
        try {
            HeadlessConversations.mark(currentBeforeRestore)
            HeadlessConversations.restorePersistedStateForTest(
                persistedIds = setOf(orphan, currentBeforeRestore),
                persistedAutoApproveIds = setOf(orphan, currentBeforeRestore),
                persistedBrowserTokens = mapOf(
                    untouchedTokenConv to setOf("legacy"),
                    reacquired to setOf("legacy"),
                ),
            )
            // Current-process re-acquisition of the SAME legacy token must become a new owner.
            HeadlessConversations.acquireBrowserHeadless(reacquired, "legacy")

            val snapshot = HeadlessConversations.priorProcessSnapshot()
            assertTrue("untouched prior mark is sweepable", orphan in snapshot.activeIds)
            assertTrue("untouched prior token is sweepable", untouchedTokenConv in snapshot.activeIds)
            assertFalse("mark created by this process before restore must not be sweepable", currentBeforeRestore in snapshot.activeIds)
            assertFalse("re-acquired token by this process must not be sweepable", reacquired in snapshot.activeIds)
            assertTrue(HeadlessConversations.isUnchangedSince(snapshot, orphan))
            assertFalse(HeadlessConversations.isUnchangedSince(snapshot, reacquired))
        } finally {
            HeadlessConversations.clearAll()
        }
    }

    @Test
    fun `sweep deletes prior orphan and preserves current scheduled conversations before and during sweep`() = runBlocking {
        val oldOrphan = Uuid.random()
        val oldTokenConv = Uuid.random()
        val oldTokenScheduled = Uuid.random()
        val oldReremark = Uuid.random()
        val newBefore = Uuid.random()
        val newDuring = Uuid.random()
        HeadlessConversations.clearAll()
        try {
            HeadlessConversations.restorePersistedStateForTest(
                persistedIds = setOf(oldOrphan, oldReremark),
                persistedAutoApproveIds = setOf(oldOrphan, oldReremark),
                persistedBrowserTokens = mapOf(
                    oldTokenConv to setOf("legacy"),
                    oldTokenScheduled to setOf("legacy"),
                ),
            )
            // Current-process [Scheduled] conversation marked BEFORE the sweep snapshot.
            HeadlessConversations.mark(newBefore)
            val snapshot = HeadlessConversations.priorProcessSnapshot()
            assertTrue(oldOrphan in snapshot.activeIds)
            assertTrue(oldReremark in snapshot.activeIds)
            assertTrue(oldTokenConv in snapshot.activeIds)
            assertTrue(oldTokenScheduled in snapshot.activeIds)
            assertFalse("new current-process conversation must not be a sweep candidate", newBefore in snapshot.activeIds)

            val titles = mutableMapOf(
                oldOrphan to "[Scheduled] old orphan",
                oldTokenConv to "Regular conversation",
                oldTokenScheduled to "[Scheduled] old token orphan",
                oldReremark to "[Scheduled] old re-marked",
                newBefore to "[Scheduled] new before sweep",
            )
            val deleted = mutableListOf<Uuid>()
            val handled = sweepOrphanHeadlessEntries(
                snapshot = snapshot,
                getConversationTitle = { id ->
                    if (id == oldOrphan) {
                        // Simulate a new current-process [Scheduled] worker starting mid-sweep.
                        HeadlessConversations.mark(newDuring)
                        titles[newDuring] = "[Scheduled] new during sweep"
                    }
                    if (id == oldReremark) {
                        // Simulate a current-process turn/task re-marking an old id mid-sweep.
                        HeadlessConversations.mark(oldReremark)
                    }
                    titles[id]
                },
                deleteConversation = { id -> deleted += id },
            )

            assertEquals("only unchanged prior-process scheduled orphans are deleted", 2, deleted.size)
            assertTrue(oldOrphan in deleted)
            assertTrue(oldTokenScheduled in deleted)
            assertTrue(oldOrphan in handled)
            assertTrue(oldTokenScheduled in handled)
            assertTrue("prior token-only marker is cleaned up even for non-scheduled conv", oldTokenConv in handled)
            assertFalse("re-marked prior id must be skipped entirely", oldReremark in handled)
            assertFalse("new conversation before snapshot must not be handled", newBefore in handled)
            assertFalse("new conversation during sweep must not be handled", newDuring in handled)

            assertFalse(HeadlessConversations.isHeadless(oldOrphan))
            assertFalse(HeadlessConversations.shouldAutoApprove(oldOrphan))
            assertFalse(HeadlessConversations.isHeadless(oldTokenConv))
            assertFalse(HeadlessConversations.isHeadless(oldTokenScheduled))
            assertTrue("re-marked conversation must keep its current mark", HeadlessConversations.isHeadless(oldReremark))
            assertTrue(HeadlessConversations.shouldAutoApprove(oldReremark))
            assertTrue("conversation created before sweep must keep its mark", HeadlessConversations.isHeadless(newBefore))
            assertTrue(HeadlessConversations.shouldAutoApprove(newBefore))
            assertTrue("conversation created during sweep must keep its mark", HeadlessConversations.isHeadless(newDuring))
            assertTrue(HeadlessConversations.shouldAutoApprove(newDuring))
        } finally {
            HeadlessConversations.clearAll()
        }
    }
}
