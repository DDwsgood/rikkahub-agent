package me.rerere.rikkahub.data.repository

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceInstallCoordinator
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalRegistry
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellContext
import me.rerere.workspace.WorkspaceShellRunner
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPOutputStream
import kotlin.uuid.Uuid

class WorkspaceRootfsInstallCoordinationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FailingAssetsContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getAssets(): AssetManager = throw IOException("corrupt asset stream")
    }

    private class FakeWorkspaceDao(initial: List<WorkspaceEntity>) : WorkspaceDAO {
        private val state = MutableStateFlow(initial.associateBy { it.id })
        @Volatile var onShellStatus: (suspend (String, String) -> Unit)? = null

        override fun listFlow(): Flow<List<WorkspaceEntity>> = state.map { it.values.toList() }
        override suspend fun getById(id: String): WorkspaceEntity? = state.value[id]
        override suspend fun upsert(workspace: WorkspaceEntity) {
            state.value = state.value + (workspace.id to workspace)
        }
        override suspend fun getAll(): List<WorkspaceEntity> = state.value.values.toList()
        override suspend fun updateName(id: String, name: String, updatedAt: Long): Int = 0
        override suspend fun updateToolApprovals(id: String, approvals: String, updatedAt: Long): Int = 0
        override suspend fun updateSdcardMode(id: String, mode: String, updatedAt: Long) = Unit
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int {
            onShellStatus?.invoke(id, shellStatus)
            val cur = state.value[id] ?: return 0
            state.value = state.value + (id to cur.copy(shellStatus = shellStatus, updatedAt = updatedAt))
            return 1
        }
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun deleteById(id: String): Int = 0
    }

    private fun newSettingsStore(scope: CoroutineScope): SettingsStore {
        val dsFile = File(tempFolder.newFolder("coord_ds_${System.nanoTime()}"), "settings.preferences_pb")
        return SettingsStore(
            dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile },
            scope = scope,
            settingsFlowRawOverride = null,
        )
    }

    private fun writeMinimalRootfsArchive(file: File, includeAptGet: Boolean) {
        GZIPOutputStream(file.outputStream()).use { out ->
            fun entry(name: String, type: Char, data: ByteArray) {
                val header = ByteArray(512)
                name.toByteArray().copyInto(header, 0)
                "0000755".toByteArray().copyInto(header, 100)
                data.size.toString(8).padStart(11, '0').toByteArray().copyInto(header, 124)
                header[156] = type.code.toByte()
                out.write(header)
                out.write(data)
                out.write(ByteArray((512 - data.size % 512) % 512))
            }
            entry("bin/", '5', ByteArray(0))
            entry("bin/sh", '0', "#!/bin/sh\necho ok\n".toByteArray())
            entry("etc/", '5', ByteArray(0))
            if (includeAptGet) {
                entry("usr/", '5', ByteArray(0))
                entry("usr/bin/", '5', ByteArray(0))
                entry("usr/bin/apt-get", '0', "#!/bin/sh\nexit 1\n".toByteArray())
            }
            out.write(ByteArray(1024))
        }
    }

    private fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun `installCoreRootfs bumps generation and blocks terminal creation under mount lock`() = runBlocking {
        val id = Uuid.random().toString()
        val root = "wscore_${id.take(8)}"
        val workspace = WorkspaceEntity(
            id = id,
            name = "Core",
            root = root,
            createdAt = 1L,
            updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.READY.name,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dao = FakeWorkspaceDao(listOf(workspace))
        val manager = WorkspaceManager(baseDir = tempFolder.newFolder("core_install_base"))
        manager.ensureWorkspace(root)
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )
        WorkspaceTerminalRegistry.resetForTest(id)
        var finishedOldSession = 0
        assertTrue(
            WorkspaceTerminalRegistry.registerAndStartKeyed(
                workspaceId = id,
                sessionKey = "old-terminal",
                expectedGeneration = 0L,
                start = {},
                onFinish = { finishedOldSession++ },
            ),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        dao.onShellStatus = { _, status ->
            if (status == WorkspaceShellStatus.INSTALLING.name && !entered.isCompleted) {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            val install = async(Dispatchers.IO) {
                runCatching { repo.installCoreRootfs(id, FailingAssetsContext()) }
            }
            withTimeout(2_000L) { entered.await() }
            assertEquals("old terminal session must be finished on install start", 1, finishedOldSession)
            assertEquals(1L, WorkspaceTerminalRegistry.currentGeneration(id))

            val creationEntered = CompletableDeferred<Unit>()
            var snapshotGeneration = -1L
            val creation = async(Dispatchers.IO) {
                repo.withTerminalCreationLock(id) {
                    snapshotGeneration = repo.terminalBindMountsSnapshotLocked(id).generation
                    creationEntered.complete(Unit)
                }
            }
            delay(120)
            assertFalse("terminal creation must block while core install holds mount lock", creationEntered.isCompleted)
            assertFalse("install must still be paused inside the lock", install.isCompleted)

            release.complete(Unit)
            val result = withTimeout(3_000L) { install.await() }
            assertTrue("core install should fail fast on corrupt asset", result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("corrupt asset"))
            withTimeout(2_000L) { creation.await() }
            assertTrue(creationEntered.isCompleted)
            assertEquals("post-install terminal snapshot must see the bumped generation", 1L, snapshotGeneration)
            assertEquals(
                WorkspaceShellStatus.BROKEN.name,
                dao.getById(id)!!.shellStatus,
            )
        } finally {
            release.complete(Unit)
            WorkspaceTerminalRegistry.resetForTest(id)
            scope.cancel()
        }
    }

    @Test
    fun `installRootfs success is serialized with terminals and releases lock before toolchain step`() = runBlocking {
        val id = Uuid.random().toString()
        val root = "wsrootfs_${id.take(8)}"
        val workspace = WorkspaceEntity(
            id = id,
            name = "Custom",
            root = root,
            createdAt = 1L,
            updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.DISABLED.name,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dao = FakeWorkspaceDao(listOf(workspace))
        val shellStarted = CompletableDeferred<Unit>()
        val manager = WorkspaceManager(
            baseDir = tempFolder.newFolder("custom_install_base"),
            shellRunner = object : WorkspaceShellRunner {
                override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult =
                    error("unused")
                override fun start(context: WorkspaceShellContext): Process {
                    shellStarted.complete(Unit)
                    throw IllegalStateException("simulated shell unavailable")
                }
            },
        )
        manager.ensureWorkspace(root)
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )
        val archive = File(tempFolder.newFolder("custom_archive"), "rootfs.tar.gz")
        writeMinimalRootfsArchive(archive, includeAptGet = true)
        val sha = sha256Hex(archive)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rootfs.tar.gz") { exchange ->
            exchange.sendResponseHeaders(200, archive.length())
            exchange.responseBody.use { it.write(archive.readBytes()) }
            exchange.close()
        }
        server.start()
        WorkspaceTerminalRegistry.resetForTest(id)
        var finishedOldSession = 0
        assertTrue(
            WorkspaceTerminalRegistry.registerAndStartKeyed(
                workspaceId = id,
                sessionKey = "old-terminal",
                expectedGeneration = 0L,
                start = {},
                onFinish = { finishedOldSession++ },
            ),
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        dao.onShellStatus = { _, status ->
            if (status == WorkspaceShellStatus.INSTALLING.name && !entered.isCompleted) {
                entered.complete(Unit)
                release.await()
            }
        }
        try {
            val install = async(Dispatchers.IO) {
                repo.installRootfs(
                    id = id,
                    url = "http://127.0.0.1:${server.address.port}/rootfs.tar.gz",
                    expectedSha256 = sha,
                )
            }
            withTimeout(2_000L) { entered.await() }
            assertEquals(1, finishedOldSession)
            assertEquals(1L, WorkspaceTerminalRegistry.currentGeneration(id))

            val creationEntered = CompletableDeferred<Unit>()
            val creation = async(Dispatchers.IO) {
                repo.withTerminalCreationLock(id) {
                    assertEquals(1L, repo.terminalBindMountsSnapshotLocked(id).generation)
                    creationEntered.complete(Unit)
                }
            }
            delay(120)
            assertFalse("terminal creation must block during custom rootfs install", creationEntered.isCompleted)
            release.complete(Unit)

            val installed = withTimeout(5_000L) { install.await() }
            assertTrue("custom rootfs install should succeed", installed)
            withTimeout(2_000L) { creation.await() }
            assertTrue(creationEntered.isCompleted)
            assertTrue("rootfs must be installed", manager.hasRootfs(root))
            assertEquals(WorkspaceShellStatus.READY.name, dao.getById(id)!!.shellStatus)
            withTimeout(2_000L) { shellStarted.await() }
        } finally {
            release.complete(Unit)
            server.stop(0)
            WorkspaceTerminalRegistry.resetForTest(id)
            scope.cancel()
        }
    }

    @Test
    fun `startCoreInstall closes workspace terminals before installing core rootfs`() = runBlocking {
        val id = Uuid.random().toString()
        val root = "wshub_${id.take(8)}"
        val workspace = WorkspaceEntity(
            id = id,
            name = "HubCore",
            root = root,
            createdAt = 1L,
            updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.READY.name,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dao = FakeWorkspaceDao(listOf(workspace))
        val manager = WorkspaceManager(baseDir = tempFolder.newFolder("hub_core_base"))
        manager.ensureWorkspace(root)
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )
        val events = CopyOnWriteArrayList<String>()
        dao.onShellStatus = { _, status -> events += "status:$status" }
        val closeRoots = CopyOnWriteArrayList<String>()
        val coordinator = WorkspaceInstallCoordinator(
            scope = scope,
            repository = repo,
            context = FailingAssetsContext(),
            ioDispatcher = Dispatchers.IO,
            closeWorkspaceTerminals = { closedRoot ->
                closeRoots += closedRoot
                events += "close:$closedRoot"
            },
        )
        WorkspaceTerminalRegistry.resetForTest(id)
        var finishedOldSession = 0
        assertTrue(
            WorkspaceTerminalRegistry.registerAndStartKeyed(
                workspaceId = id,
                sessionKey = "old-terminal",
                expectedGeneration = 0L,
                start = {},
                onFinish = { finishedOldSession++ },
            ),
        )
        try {
            coordinator.startCoreInstall("hub-key", id, newSettingsStore(scope))
            val finalState = withTimeout(3_000L) {
                coordinator.stateFlow("hub-key").first { !it.isBusy && it.error != null }
            }
            assertTrue(finalState.error.orEmpty().contains("corrupt asset"))
            assertEquals(listOf(root), closeRoots)
            val closeIndex = events.indexOf("close:$root")
            val installStatusIndex = events.indexOf("status:${WorkspaceShellStatus.INSTALLING.name}")
            assertTrue(
                "expected close and INSTALLING events, got $events",
                closeIndex >= 0 && installStatusIndex >= 0 && closeIndex < installStatusIndex,
            )
            assertEquals(1, finishedOldSession)
            assertEquals(1L, WorkspaceTerminalRegistry.currentGeneration(id))
        } finally {
            WorkspaceTerminalRegistry.resetForTest(id)
            scope.cancel()
        }
    }

    @Test
    fun `startRootfsInstall closes workspace terminals before repository install`() = runBlocking {
        val id = Uuid.random().toString()
        val root = "wshubrootfs_${id.take(8)}"
        val workspace = WorkspaceEntity(
            id = id,
            name = "HubRootfs",
            root = root,
            createdAt = 1L,
            updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.READY.name,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dao = FakeWorkspaceDao(listOf(workspace))
        val manager = WorkspaceManager(baseDir = tempFolder.newFolder("hub_rootfs_base"))
        manager.ensureWorkspace(root)
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )
        val closeRoots = CopyOnWriteArrayList<String>()
        val coordinator = WorkspaceInstallCoordinator(
            scope = scope,
            repository = repo,
            context = FailingAssetsContext(),
            ioDispatcher = Dispatchers.IO,
            closeWorkspaceTerminals = { closedRoot -> closeRoots += closedRoot },
        )
        try {
            coordinator.startRootfsInstall(
                key = "custom-key",
                workspaceId = id,
                url = "http://example.com/rootfs.tar.gz",
                expectedSha256 = null,
            )
            val finalState = withTimeout(3_000L) {
                coordinator.stateFlow("custom-key").first { !it.isBusy && it.error != null }
            }
            assertTrue(finalState.error.orEmpty().contains("loopback"))
            assertEquals(listOf(root), closeRoots)
            assertEquals(WorkspaceShellStatus.READY.name, dao.getById(id)!!.shellStatus)
        } finally {
            scope.cancel()
        }
    }
}
