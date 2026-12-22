package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WorkspaceTerminalSessionManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeAppContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private open class EmptyWorkspaceDao(
        initial: List<WorkspaceEntity> = emptyList(),
    ) : WorkspaceDAO {
        private val state = MutableStateFlow(initial)
        override fun listFlow(): Flow<List<WorkspaceEntity>> = state
        override suspend fun getById(id: String): WorkspaceEntity? = state.value.firstOrNull { it.id == id }
        override suspend fun upsert(workspace: WorkspaceEntity) {}
        override suspend fun getAll(): List<WorkspaceEntity> = state.value
        override suspend fun updateName(id: String, name: String, updatedAt: Long): Int = 0
        override suspend fun updateToolApprovals(id: String, approvals: String, updatedAt: Long): Int = 0
        override suspend fun updateSdcardMode(id: String, mode: String, updatedAt: Long) {}
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun deleteById(id: String): Int = 0
    }

    @Test
    fun cancellationDuringRootfsPreparationClearsIsCreatingAndAllowsRetry() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("terminal_mgr_ds"), "settings.preferences_pb")
        val settingsStore = SettingsStore(
            dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile },
            scope = scope,
            settingsFlowRawOverride = null,
        )
        val managerWorkspace = WorkspaceManager(baseDir = tempFolder.newFolder("terminal_mgr_ws"))
        val repo = WorkspaceRepository(
            dao = EmptyWorkspaceDao(),
            manager = managerWorkspace,
            rootfsInstaller = RootfsInstaller(managerWorkspace),
            settingsStore = settingsStore,
        )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var prepareCalls = 0
        val root = "cancel-root"
        val manager = WorkspaceTerminalSessionManager(
            context = FakeAppContext(),
            appScope = scope,
            workspaceRepository = repo,
            mainDispatcher = Dispatchers.Unconfined,
            prepareTerminalRootfs = { _, _ ->
                prepareCalls++
                if (prepareCalls == 1) {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    throw CancellationException("simulated cancellation during rootfs prep")
                }
                false
            },
            createTerminalSession = { _, _, _, _, _ -> null },
        )
        try {
            manager.ensureSession(root, shellCompatibilityMode = false)
            assertTrue("prepare should start", entered.await(5, TimeUnit.SECONDS))
            val creating = withTimeout(2_000L) {
                manager.observeWorkspace(root).first { it.isCreating }
            }
            assertTrue(creating.isCreating)

            release.countDown()
            val afterCancel = withTimeout(2_000L) {
                manager.observeWorkspace(root).first { !it.isCreating }
            }
            assertFalse("cancellation must not leave isCreating=true", afterCancel.isCreating)

            // A retry must not be blocked by the stale isCreating flag.
            manager.ensureSession(root, shellCompatibilityMode = false)
            val afterRetry = withTimeout(2_000L) {
                manager.observeWorkspace(root).first {
                    !it.isCreating && it.readiness == WorkspaceTerminalReadiness.NotInstalled
                }
            }
            assertFalse(afterRetry.isCreating)
            assertEquals("retry must reach rootfs preparation again", 2, prepareCalls)
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun terminalCreationWaitsForMountLockBeforePreparingRootfs() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("terminal_lock_ds"), "settings.preferences_pb")
        val settingsStore = SettingsStore(
            dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile },
            scope = scope,
            settingsFlowRawOverride = null,
        )
        val workspace = WorkspaceEntity(
            id = "ws-lock",
            name = "Locked",
            root = "ws-lock-root",
            createdAt = 1L,
            updatedAt = 1L,
        )
        val managerWorkspace = WorkspaceManager(baseDir = tempFolder.newFolder("terminal_lock_ws"))
        val repo = WorkspaceRepository(
            dao = EmptyWorkspaceDao(listOf(workspace)),
            manager = managerWorkspace,
            rootfsInstaller = RootfsInstaller(managerWorkspace),
            settingsStore = settingsStore,
        )
        val prepareCalled = CompletableDeferred<Unit>()
        var prepareCalls = 0
        val manager = WorkspaceTerminalSessionManager(
            context = FakeAppContext(),
            appScope = scope,
            workspaceRepository = repo,
            mainDispatcher = Dispatchers.Unconfined,
            prepareTerminalRootfs = { _, _ ->
                prepareCalls++
                prepareCalled.complete(Unit)
                false
            },
            createTerminalSession = { _, _, _, _, _ -> null },
        )
        val lockEntered = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        val lockHolder = launch(Dispatchers.IO) {
            repo.withTerminalCreationLock("ws-lock") {
                lockEntered.complete(Unit)
                releaseLock.await()
            }
        }
        try {
            withTimeout(2_000L) { lockEntered.await() }
            manager.ensureSession("ws-lock-root", shellCompatibilityMode = false)
            delay(150)
            assertEquals(
                "rootfs preparation must not start while an install holds the mount lock",
                0,
                prepareCalls,
            )

            releaseLock.complete(Unit)
            withTimeout(2_000L) { prepareCalled.await() }
            val settled = withTimeout(2_000L) {
                manager.observeWorkspace("ws-lock-root").first {
                    !it.isCreating && it.readiness == WorkspaceTerminalReadiness.NotInstalled
                }
            }
            assertFalse(settled.isCreating)
            assertEquals(1, prepareCalls)
            assertFalse(manager.hasActiveTabs("ws-lock-root"))
        } finally {
            releaseLock.complete(Unit)
            withTimeout(2_000L) { lockHolder.join() }
            scope.cancel()
        }
    }

    @Test
    fun closeWorkspaceCancelsCreationWaitingOnMountLockWithoutDeadlock() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("terminal_close_lock_ds"), "settings.preferences_pb")
        val settingsStore = SettingsStore(
            dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile },
            scope = scope,
            settingsFlowRawOverride = null,
        )
        val workspace = WorkspaceEntity(
            id = "ws-close-lock",
            name = "Closing",
            root = "ws-close-lock-root",
            createdAt = 1L,
            updatedAt = 1L,
        )
        val managerWorkspace = WorkspaceManager(baseDir = tempFolder.newFolder("terminal_close_lock_ws"))
        val repo = WorkspaceRepository(
            dao = EmptyWorkspaceDao(listOf(workspace)),
            manager = managerWorkspace,
            rootfsInstaller = RootfsInstaller(managerWorkspace),
            settingsStore = settingsStore,
        )
        var prepareCalls = 0
        val manager = WorkspaceTerminalSessionManager(
            context = FakeAppContext(),
            appScope = scope,
            workspaceRepository = repo,
            mainDispatcher = Dispatchers.Unconfined,
            prepareTerminalRootfs = { _, _ ->
                prepareCalls++
                false
            },
            createTerminalSession = { _, _, _, _, _ -> null },
        )
        val lockEntered = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        val lockHolder = launch(Dispatchers.IO) {
            repo.withTerminalCreationLock("ws-close-lock") {
                lockEntered.complete(Unit)
                releaseLock.await()
            }
        }
        try {
            withTimeout(2_000L) { lockEntered.await() }
            manager.ensureSession("ws-close-lock-root", shellCompatibilityMode = false)
            delay(100)
            assertEquals(0, prepareCalls)
            // Must not wait for the mount lock held by an install; cancels the pending creation.
            withTimeout(2_000L) { manager.closeWorkspace("ws-close-lock-root") }
            assertEquals(0, prepareCalls)
            assertFalse(manager.hasActiveTabs("ws-close-lock-root"))
        } finally {
            releaseLock.complete(Unit)
            withTimeout(2_000L) { lockHolder.join() }
            scope.cancel()
        }
    }
}
