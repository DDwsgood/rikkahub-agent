package me.rerere.rikkahub.ui.pages.extensions.workspace

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceInstallSchedulerTest {

    @Test
    fun `same kind claim from another key joins the in-flight job and shares state`() {
        val scheduler = WorkspaceInstallScheduler()
        val first = scheduler.claim("key-a", "ws-1", WorkspaceInstallScheduler.Kind.CORE)
        val slot = (first as WorkspaceInstallScheduler.Claim.Started).slot
        val second = scheduler.claim("key-b", "ws-1", WorkspaceInstallScheduler.Kind.CORE)
        val joined = second as WorkspaceInstallScheduler.Claim.Joined
        assertTrue(joined.slot === slot)
        assertTrue(scheduler.isRunning("key-a"))
        assertTrue(scheduler.isRunning("key-b"))
        assertTrue(scheduler.isWorkspaceRunning("ws-1"))

        scheduler.update("key-a") { it.copy(installingCore = false, error = "boom") }
        val states = scheduler.states.value
        assertEquals("boom", states["key-a"]?.error)
        assertEquals("joined key must observe the same state", "boom", states["key-b"]?.error)
        assertFalse(states["key-b"]?.installingCore ?: true)

        scheduler.update("key-b") { it.copy(resultMessage = "done") }
        assertEquals(
            "updates through a joined key must also reach the owner",
            "done",
            scheduler.states.value["key-a"]?.resultMessage,
        )

        scheduler.finish(slot)
        assertFalse(scheduler.isRunning("key-a"))
        assertFalse(scheduler.isRunning("key-b"))
        assertFalse(scheduler.isWorkspaceRunning("ws-1"))

        val next = scheduler.claim("key-c", "ws-1", WorkspaceInstallScheduler.Kind.ROOTFS)
        assertTrue(next is WorkspaceInstallScheduler.Claim.Started)
    }

    @Test
    fun `same key cannot overlap jobs and different workspaces stay independent`() {
        val scheduler = WorkspaceInstallScheduler()
        val first = scheduler.claim("key-a", "ws-1", WorkspaceInstallScheduler.Kind.CORE)
        assertTrue(first is WorkspaceInstallScheduler.Claim.Started)
        val firstSlot = (first as WorkspaceInstallScheduler.Claim.Started).slot
        assertTrue(
            scheduler.claim("key-a", "ws-2", WorkspaceInstallScheduler.Kind.CORE)
                is WorkspaceInstallScheduler.Claim.Ignored
        )
        val other = scheduler.claim("key-b", "ws-2", WorkspaceInstallScheduler.Kind.TOOLCHAIN)
        assertTrue(other is WorkspaceInstallScheduler.Claim.Started)
        assertFalse((other as WorkspaceInstallScheduler.Claim.Started).slot === firstSlot)
        assertTrue(scheduler.isWorkspaceRunning("ws-1"))
        assertTrue(scheduler.isWorkspaceRunning("ws-2"))
        scheduler.finish(firstSlot)
        assertTrue(scheduler.isRunning("key-b"))
        assertFalse(scheduler.isRunning("key-a"))
    }

    @Test
    fun `different kind on same workspace is queued and runs after predecessor`() {
        val scheduler = WorkspaceInstallScheduler()
        val coreSlot = (scheduler.claim("key-core", "ws-1", WorkspaceInstallScheduler.Kind.CORE)
            as WorkspaceInstallScheduler.Claim.Started).slot
        val rootfsClaim = scheduler.claim("key-rootfs", "ws-1", WorkspaceInstallScheduler.Kind.ROOTFS)
        assertTrue(
            "a different kind must not be treated as a same-kind join",
            rootfsClaim is WorkspaceInstallScheduler.Claim.Queued,
        )
        val rootfsSlot = (rootfsClaim as WorkspaceInstallScheduler.Claim.Queued).slot
        assertFalse(rootfsSlot === coreSlot)
        assertEquals(WorkspaceInstallScheduler.Kind.ROOTFS, rootfsSlot.kind)
        assertTrue(scheduler.isRunning("key-core"))
        assertTrue(scheduler.isRunning("key-rootfs"))
        assertTrue(scheduler.isWorkspaceRunning("ws-1"))

        val entered = CountDownLatch(1)
        val acquired = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread {
            try {
                runBlocking {
                    entered.countDown()
                    assertTrue(scheduler.awaitTurn(rootfsSlot))
                    acquired.countDown()
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(
                "queued different kind must wait until the active workspace job finishes",
                acquired.await(200, TimeUnit.MILLISECONDS),
            )
            scheduler.update("key-core") { it.copy(error = "core-error") }
            assertEquals("core-error", scheduler.states.value["key-core"]?.error)
            assertNull(
                "predecessor state updates must not leak into a different-kind slot",
                scheduler.states.value["key-rootfs"]?.error,
            )
            scheduler.finish(coreSlot)
            assertTrue(acquired.await(5, TimeUnit.SECONDS))
            assertTrue(scheduler.isRunning("key-rootfs"))
            assertTrue(scheduler.isWorkspaceRunning("ws-1"))
            scheduler.finish(rootfsSlot)
            assertFalse(scheduler.isWorkspaceRunning("ws-1"))
            assertFalse(scheduler.isRunning("key-rootfs"))
        } finally {
            scheduler.finish(coreSlot)
            scheduler.finish(rootfsSlot)
            worker.join(5_000)
        }
        assertNull(failure.get())
    }

    @Test
    fun `bindWorkspace moves a synthetic main workspace claim onto the created workspace`() {
        val scheduler = WorkspaceInstallScheduler()
        val claim = scheduler.claim(
            "key-a",
            WorkspaceInstallCoordinator.MAIN_WORKSPACE_CLAIM_KEY,
            WorkspaceInstallScheduler.Kind.CORE,
        ) as WorkspaceInstallScheduler.Claim.Started
        assertTrue(scheduler.bindWorkspace(claim.slot, "ws-created"))
        assertTrue(scheduler.isWorkspaceRunning("ws-created"))
        // Synthetic key stays aliased while the job is in flight so a concurrent null-workspace
        // request joins instead of creating a second workspace.
        assertTrue(scheduler.isWorkspaceRunning(WorkspaceInstallCoordinator.MAIN_WORKSPACE_CLAIM_KEY))

        val joined = scheduler.claim("key-b", "ws-created", WorkspaceInstallScheduler.Kind.CORE)
        assertTrue(joined is WorkspaceInstallScheduler.Claim.Joined)
        assertTrue((joined as WorkspaceInstallScheduler.Claim.Joined).slot === claim.slot)
        val joinedSynthetic = scheduler.claim(
            "key-c",
            WorkspaceInstallCoordinator.MAIN_WORKSPACE_CLAIM_KEY,
            WorkspaceInstallScheduler.Kind.CORE,
        )
        assertTrue(joinedSynthetic is WorkspaceInstallScheduler.Claim.Joined)
        assertTrue((joinedSynthetic as WorkspaceInstallScheduler.Claim.Joined).slot === claim.slot)
        val queuedToolchain = scheduler.claim(
            "key-d",
            "ws-created",
            WorkspaceInstallScheduler.Kind.TOOLCHAIN,
        )
        assertTrue(queuedToolchain is WorkspaceInstallScheduler.Claim.Queued)
        val queuedSlot = (queuedToolchain as WorkspaceInstallScheduler.Claim.Queued).slot
        assertFalse(queuedSlot === claim.slot)

        scheduler.finish(claim.slot)
        assertFalse(scheduler.isWorkspaceRunning(WorkspaceInstallCoordinator.MAIN_WORKSPACE_CLAIM_KEY))
        assertFalse(scheduler.isRunning("key-a"))
        assertFalse(scheduler.isRunning("key-b"))
        assertFalse(scheduler.isRunning("key-c"))
        assertTrue(scheduler.isRunning("key-d"))
        assertTrue(scheduler.isWorkspaceRunning("ws-created"))
        scheduler.finish(queuedSlot)
        assertFalse(scheduler.isWorkspaceRunning("ws-created"))
        assertFalse(scheduler.isRunning("key-d"))
    }

    @Test
    fun `bindWorkspace merges a same-kind synthetic claim into an existing concrete job`() {
        val scheduler = WorkspaceInstallScheduler()
        val synthetic = scheduler.claim(
            "key-a",
            WorkspaceInstallCoordinator.MAIN_WORKSPACE_CLAIM_KEY,
            WorkspaceInstallScheduler.Kind.CORE,
        ) as WorkspaceInstallScheduler.Claim.Started
        val existing = scheduler.claim(
            "key-b",
            "ws-42",
            WorkspaceInstallScheduler.Kind.CORE,
        ) as WorkspaceInstallScheduler.Claim.Started
        scheduler.update("key-b") { it.copy(error = "existing-progress") }

        assertFalse(scheduler.bindWorkspace(synthetic.slot, "ws-42"))
        assertTrue(scheduler.isRunning("key-a"))
        assertTrue(scheduler.isRunning("key-b"))
        assertEquals("existing-progress", scheduler.states.value["key-a"]?.error)

        // Finishing the abandoned synthetic slot must not tear down the merged live slot.
        scheduler.finish(synthetic.slot)
        assertTrue(scheduler.isRunning("key-b"))
        assertTrue(scheduler.isRunning("key-a"))
        scheduler.finish(existing.slot)
        assertFalse(scheduler.isRunning("key-a"))
        assertFalse(scheduler.isRunning("key-b"))
        assertFalse(scheduler.isWorkspaceRunning("ws-42"))
    }

    @Test
    fun `bindWorkspace queues a different-kind synthetic claim behind existing concrete job`() {
        val scheduler = WorkspaceInstallScheduler()
        val synthetic = scheduler.claim(
            "key-a",
            WorkspaceInstallCoordinator.MAIN_WORKSPACE_CLAIM_KEY,
            WorkspaceInstallScheduler.Kind.CORE,
        ) as WorkspaceInstallScheduler.Claim.Started
        val existing = scheduler.claim(
            "key-b",
            "ws-42",
            WorkspaceInstallScheduler.Kind.ROOTFS,
        ) as WorkspaceInstallScheduler.Claim.Started
        scheduler.update("key-b") { it.copy(error = "rootfs-busy") }

        assertTrue(
            "different-kind bind must keep its own slot and queue behind the existing one",
            scheduler.bindWorkspace(synthetic.slot, "ws-42"),
        )
        assertTrue(scheduler.isRunning("key-a"))
        assertTrue(scheduler.isRunning("key-b"))
        assertNull(scheduler.states.value["key-a"]?.error)
        assertEquals("rootfs-busy", scheduler.states.value["key-b"]?.error)

        val entered = CountDownLatch(1)
        val acquired = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val worker = Thread {
            try {
                runBlocking {
                    entered.countDown()
                    assertTrue(scheduler.awaitTurn(synthetic.slot))
                    acquired.countDown()
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(
                "bound different-kind slot must wait behind existing workspace job",
                acquired.await(200, TimeUnit.MILLISECONDS),
            )
            scheduler.finish(existing.slot)
            assertTrue(acquired.await(5, TimeUnit.SECONDS))
            assertTrue(scheduler.isRunning("key-a"))
            assertFalse(scheduler.isRunning("key-b"))
            scheduler.finish(synthetic.slot)
            assertFalse(scheduler.isRunning("key-a"))
            assertFalse(scheduler.isWorkspaceRunning("ws-42"))
            assertFalse(scheduler.isWorkspaceRunning(WorkspaceInstallCoordinator.MAIN_WORKSPACE_CLAIM_KEY))
        } finally {
            scheduler.finish(existing.slot)
            scheduler.finish(synthetic.slot)
            worker.join(5_000)
        }
        assertNull(failure.get())
    }

    @Test
    fun `concurrent claims for the same workspace start exactly one job`() {
        val scheduler = WorkspaceInstallScheduler()
        val threads = 16
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val claims = Collections.synchronizedList(mutableListOf<WorkspaceInstallScheduler.Claim>())
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { i ->
                pool.submit {
                    ready.countDown()
                    go.await()
                    claims += scheduler.claim("key-$i", "shared-ws", WorkspaceInstallScheduler.Kind.CORE)
                    done.countDown()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        val started = claims.filterIsInstance<WorkspaceInstallScheduler.Claim.Started>()
        val joined = claims.filterIsInstance<WorkspaceInstallScheduler.Claim.Joined>()
        assertEquals("only one job may start for a workspace", 1, started.size)
        assertEquals(threads - 1, joined.size)
        assertTrue(joined.all { it.slot === started.single().slot })
        scheduler.finish(started.single().slot)
        assertFalse(scheduler.isWorkspaceRunning("shared-ws"))
        repeat(threads) { i -> assertFalse(scheduler.isRunning("key-$i")) }
    }

    @Test
    fun `concurrent mixed kind claims queue one slot per kind and join duplicates`() {
        val scheduler = WorkspaceInstallScheduler()
        val threads = 16
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val claims = Collections.synchronizedList(mutableListOf<WorkspaceInstallScheduler.Claim>())
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(threads) { i ->
                val kind = if (i % 2 == 0) {
                    WorkspaceInstallScheduler.Kind.CORE
                } else {
                    WorkspaceInstallScheduler.Kind.TOOLCHAIN
                }
                pool.submit {
                    ready.countDown()
                    go.await()
                    claims += scheduler.claim("key-$i", "shared-ws", kind)
                    done.countDown()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        val started = claims.filterIsInstance<WorkspaceInstallScheduler.Claim.Started>()
        val queued = claims.filterIsInstance<WorkspaceInstallScheduler.Claim.Queued>()
        val joined = claims.filterIsInstance<WorkspaceInstallScheduler.Claim.Joined>()
        assertEquals("one kind owns the workspace first", 1, started.size)
        assertEquals("the other kind must be queued, not dropped", 1, queued.size)
        assertEquals(threads - 2, joined.size)
        val slots = listOf(started.single().slot, queued.single().slot)
        val coreSlot = slots.single { it.kind == WorkspaceInstallScheduler.Kind.CORE }
        val toolchainSlot = slots.single { it.kind == WorkspaceInstallScheduler.Kind.TOOLCHAIN }
        assertFalse(coreSlot === toolchainSlot)
        assertEquals(7, joined.count { it.slot === coreSlot })
        assertEquals(7, joined.count { it.slot === toolchainSlot })
        assertTrue(joined.all { it.slot === coreSlot || it.slot === toolchainSlot })
        scheduler.finish(started.single().slot)
        assertTrue(scheduler.isRunning(queued.single().slot.ownerKey))
        scheduler.finish(queued.single().slot)
        assertFalse(scheduler.isWorkspaceRunning("shared-ws"))
        repeat(threads) { i -> assertFalse(scheduler.isRunning("key-$i")) }
    }
}
