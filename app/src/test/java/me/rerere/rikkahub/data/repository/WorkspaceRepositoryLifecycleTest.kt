package me.rerere.rikkahub.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createWorkspaceTools
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceSdcardMode
import me.rerere.workspace.WorkspaceShellContext
import me.rerere.workspace.WorkspaceShellRunner
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Concurrency & lifecycle regression tests for [WorkspaceRepository]:
 * 1. P0-2: Structured `writeRootfsText` serialized under `mountLockFor(id)` against concurrent
 *    `setSdcardMode` downgrade (`READ_WRITE -> READ_ONLY` / `READ_WRITE -> NONE`) and `delete`.
 * 2. P1-3: Foreground `executeCommand` cancelled DURING the `NonCancellable` launch critical
 *    section always cleans up its spawned process in `finally` (zero leaked processes).
 */
class WorkspaceRepositoryLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeWorkspaceDao(initial: List<WorkspaceEntity>) : WorkspaceDAO {
        private val state = MutableStateFlow(initial.associateBy { it.id })
        @Volatile var onUpsertHook: (suspend (WorkspaceEntity) -> Unit)? = null
        @Volatile var afterUpsertHook: (suspend () -> Unit)? = null

        override fun listFlow(): Flow<List<WorkspaceEntity>> = state.map { it.values.toList() }
        override suspend fun getById(id: String): WorkspaceEntity? = state.value[id]
        override suspend fun upsert(workspace: WorkspaceEntity) {
            onUpsertHook?.invoke(workspace)
            state.value = state.value + (workspace.id to workspace)
            afterUpsertHook?.invoke()
        }
        override suspend fun getAll(): List<WorkspaceEntity> = state.value.values.toList()
        override suspend fun updateName(id: String, name: String, updatedAt: Long): Int {
            val current = state.value[id] ?: return 0
            state.value = state.value + (id to current.copy(name = name, updatedAt = updatedAt))
            return 1
        }
        override suspend fun updateToolApprovals(id: String, approvals: String, updatedAt: Long): Int {
            val current = state.value[id] ?: return 0
            state.value = state.value + (id to current.copy(toolApprovals = approvals, updatedAt = updatedAt))
            return 1
        }
        override suspend fun updateSdcardMode(id: String, mode: String, updatedAt: Long) {
            val current = state.value[id] ?: return
            upsert(current.copy(sdcardMode = mode, updatedAt = updatedAt))
        }
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int {
            val current = state.value[id] ?: return 0
            state.value = state.value + (id to current.copy(shellCompatibilityMode = enabled, updatedAt = updatedAt))
            return 1
        }
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int {
            val cur = state.value[id] ?: return 0
            state.value = state.value + (id to cur.copy(shellStatus = shellStatus, updatedAt = updatedAt))
            return 1
        }
        override suspend fun deleteById(id: String): Int {
            if (id !in state.value) return 0
            state.value = state.value - id
            return 1
        }
    }

    private fun newSettingsStore(scope: CoroutineScope): SettingsStore {
        val dsFile = File(tempFolder.newFolder("ws_repo_ds_${System.nanoTime()}"), "settings.preferences_pb")
        return SettingsStore(
            dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile },
            scope = scope,
            settingsFlowRawOverride = null,
        )
    }

    @Test
    fun revokedSharedAccessTeardownDecisionOnlyMatchesRealMountRisk() {
        // Regression (W6): a workspace created without All-Files Access has stored mode NONE
        // and is not marked explicit; it never could mount /sdcard, so ON_RESUME must not
        // kill its terminals/background/managed processes.
        assertFalse(
            shouldTeardownWorkspaceForRevokedSharedAccess(
                hasAllFilesAccess = false,
                sdcardMode = WorkspaceSdcardMode.NONE,
                sharedDirEnabled = false,
                sdcardMayHaveBeenMounted = false,
                revocationAlreadyHandled = false,
            )
        )
        // If it resolved a non-NONE mount while permission was granted, revocation must teardown once.
        assertTrue(
            shouldTeardownWorkspaceForRevokedSharedAccess(
                hasAllFilesAccess = false,
                sdcardMode = WorkspaceSdcardMode.NONE,
                sharedDirEnabled = false,
                sdcardMayHaveBeenMounted = true,
                revocationAlreadyHandled = false,
            )
        )
        // Configured /sdcard or /shared workspaces still teardown when permission is revoked.
        assertTrue(
            shouldTeardownWorkspaceForRevokedSharedAccess(
                hasAllFilesAccess = false,
                sdcardMode = WorkspaceSdcardMode.READ_WRITE,
                sharedDirEnabled = false,
                sdcardMayHaveBeenMounted = false,
                revocationAlreadyHandled = false,
            )
        )
        assertTrue(
            shouldTeardownWorkspaceForRevokedSharedAccess(
                hasAllFilesAccess = false,
                sdcardMode = WorkspaceSdcardMode.NONE,
                sharedDirEnabled = true,
                sdcardMayHaveBeenMounted = false,
                revocationAlreadyHandled = false,
            )
        )
        // Once handled for this revocation, repeated ON_RESUME checks must not repeat-kill.
        assertFalse(
            shouldTeardownWorkspaceForRevokedSharedAccess(
                hasAllFilesAccess = false,
                sdcardMode = WorkspaceSdcardMode.READ_WRITE,
                sharedDirEnabled = true,
                sdcardMayHaveBeenMounted = true,
                revocationAlreadyHandled = true,
            )
        )
        // With permission granted nothing is torn down even for a configured workspace.
        assertFalse(
            shouldTeardownWorkspaceForRevokedSharedAccess(
                hasAllFilesAccess = true,
                sdcardMode = WorkspaceSdcardMode.READ_WRITE,
                sharedDirEnabled = true,
                sdcardMayHaveBeenMounted = true,
                revocationAlreadyHandled = false,
            )
        )
    }

    @Test
    fun freshRootfsPatchFailureDoesNotPublishReadyStatus() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val id = "ws-fresh-patch-fail"
        val workspace = WorkspaceEntity(
            id = id,
            name = "FreshPatchFail",
            root = "wsfreshfail",
            createdAt = 1L,
            updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.DISABLED.name,
        )
        val dao = FakeWorkspaceDao(listOf(workspace))
        val manager = WorkspaceManager(baseDir = tempFolder.newFolder("ws_fresh_patch_fail"))
        manager.ensureWorkspace("wsfreshfail")

        val tarFile = File(tempFolder.newFolder("fresh_archive"), "rootfs.tar.gz")
        java.util.zip.GZIPOutputStream(tarFile.outputStream()).use { out ->
            fun writeEntry(name: String, type: Char, data: ByteArray) {
                val header = ByteArray(512)
                name.toByteArray().copyInto(header, 0)
                "0000755".toByteArray().copyInto(header, 100)
                data.size.toString(8).padStart(11, '0').toByteArray().copyInto(header, 124)
                header[156] = type.code.toByte()
                out.write(header)
                out.write(data)
                out.write(ByteArray((512 - data.size % 512) % 512))
            }
            writeEntry("bin/", '5', ByteArray(0))
            writeEntry("bin/sh", '0', "#!/bin/sh\n".toByteArray())
            out.write(ByteArray(1024))
        }
        val sha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(tarFile.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/rootfs.tar.gz") { exchange ->
            exchange.sendResponseHeaders(200, tarFile.length())
            exchange.responseBody.use { it.write(tarFile.readBytes()) }
            exchange.close()
        }
        server.start()
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(
                manager = manager,
                patchAction = { throw IllegalStateException("simulated patch failure") },
            ),
            settingsStore = newSettingsStore(scope),
        )
        try {
            val failure = runCatching {
                repo.installRootfs(
                    id = id,
                    url = "http://127.0.0.1:${server.address.port}/rootfs.tar.gz",
                    expectedSha256 = sha,
                )
            }.exceptionOrNull()
            assertTrue("expected patch failure, got $failure", failure is IllegalStateException)
            assertFalse("failed fresh install must not leave rootfs", manager.hasRootfs("wsfreshfail"))
            assertEquals(
                "a failed fresh install must never publish READY",
                WorkspaceShellStatus.BROKEN.name,
                dao.getById(id)!!.shellStatus,
            )
        } finally {
            server.stop(0)
            scope.cancel()
        }
    }

    @Test
    fun writeRootfsTextInterleavedWithSdcardDowngradeNeverWritesUnderStalePolicy() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = tempFolder.newFolder("ws_base_p02")
        val sdcardDir = tempFolder.newFolder("ws_sdcard_p02")
        val entity = WorkspaceEntity(
            id = "ws-1",
            name = "Test",
            root = "ws1",
            createdAt = 1L,
            updatedAt = 1L,
            sdcardMode = WorkspaceSdcardMode.READ_WRITE.name,
        )
        val dao = FakeWorkspaceDao(listOf(entity))
        val manager = WorkspaceManager(baseDir = baseDir, sdcardDir = sdcardDir)
        manager.ensureWorkspace("ws1")
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )

        try {
            // Pause setSdcardMode(READ_WRITE -> READ_ONLY) inside mountLockFor("ws-1") while a
            // concurrent writeRootfsText("/sdcard/blocked.txt") starts and blocks on mountLockFor.
            val downgradeEnteredLock = CompletableDeferred<Unit>()
            val releaseDowngrade = CompletableDeferred<Unit>()
            dao.onUpsertHook = {
                downgradeEnteredLock.complete(Unit)
                releaseDowngrade.await()
            }

            val downgradeJob = async(Dispatchers.IO) {
                repo.setSdcardMode("ws-1", WorkspaceSdcardMode.READ_ONLY)
            }
            withTimeout(2_000L) { downgradeEnteredLock.await() }

            val writeJob = async(Dispatchers.IO) {
                runCatching { repo.writeRootfsText("ws-1", "/sdcard/blocked.txt", "stale-write") }
            }
            // Give writeJob time to reach mountLockFor("ws-1") before releasing downgrade
            kotlinx.coroutines.delay(50)
            releaseDowngrade.complete(Unit)

            assertTrue(downgradeJob.await())
            val writeResult = writeJob.await()
            assertTrue("Write after READ_ONLY downgrade must fail", writeResult.isFailure)
            assertTrue(writeResult.exceptionOrNull()?.message.orEmpty().contains("read-only"))
            assertFalse(File(sdcardDir, "blocked.txt").exists())

            // Now downgrade further to NONE -> write to /sdcard must also fail (never silently write linux/sdcard)
            dao.onUpsertHook = null
            assertTrue(repo.setSdcardMode("ws-1", WorkspaceSdcardMode.NONE))
            val writeNone = runCatching { repo.writeRootfsText("ws-1", "/sdcard/none.txt", "nope") }
            assertTrue("Write when sdcardMode == NONE must fail", writeNone.isFailure)
            assertFalse(File(sdcardDir, "none.txt").exists())
            assertFalse(File(manager.linuxDir("ws1"), "sdcard/none.txt").exists())

            // Unmounted /shared write must also fail loudly
            val writeShared = runCatching { repo.writeRootfsText("ws-1", "/shared/unmounted.txt", "nope") }
            assertTrue("Write when /shared is not mounted must fail", writeShared.isFailure)
            assertFalse(File(manager.linuxDir("ws1"), "shared/unmounted.txt").exists())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun committedMountDowngradeStillTerminatesOldProcessWhenCallerCancels() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val id = "ws-revoke"
        val workspace = WorkspaceEntity(
            id = id,
            name = "Revocation",
            root = id,
            createdAt = 1L,
            updatedAt = 1L,
            sdcardMode = WorkspaceSdcardMode.READ_WRITE.name,
        )
        val dao = FakeWorkspaceDao(listOf(workspace))
        val manager = WorkspaceManager(
            baseDir = tempFolder.newFolder("ws_revoke"),
            shellRunner = object : WorkspaceShellRunner {
                override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult = error("unused")
                override fun start(context: WorkspaceShellContext): Process = ProcessBuilder("sleep", "30").start()
            },
        )
        manager.ensureWorkspace(id)
        val repo = WorkspaceRepository(dao, manager, RootfsInstaller(manager), newSettingsStore(scope))
        val process = manager.startTrackedForegroundCommand(id, "sleep 30").process
        val committed = CompletableDeferred<Unit>()
        val resumeUpdate = CompletableDeferred<Unit>()
        dao.afterUpsertHook = {
            committed.complete(Unit)
            resumeUpdate.await()
        }
        try {
            val request = launch(Dispatchers.IO) { repo.setSdcardMode(id, WorkspaceSdcardMode.READ_ONLY) }
            withTimeout(2_000L) { committed.await() }
            request.cancel()
            resumeUpdate.complete(Unit)
            withTimeout(5_000L) { request.join() }
            assertTrue(process.waitFor(2, TimeUnit.SECONDS))
        } finally {
            resumeUpdate.complete(Unit)
            process.destroyForcibly()
            scope.cancel()
        }
    }

    @Test
    fun installRootfsRejectsPlaintextRemoteUrlBeforeMutatingShellStatus() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entity = WorkspaceEntity(
            id = "ws-http",
            name = "HTTP",
            root = "wshttp",
            createdAt = 1L,
            updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.READY.name,
        )
        val dao = FakeWorkspaceDao(listOf(entity))
        val manager = WorkspaceManager(baseDir = tempFolder.newFolder("ws_http_base"))
        manager.ensureWorkspace("wshttp")
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )
        try {
            val failure = runCatching {
                repo.installRootfs(
                    id = "ws-http",
                    url = "http://example.com/rootfs.tar.gz",
                    expectedSha256 = "a".repeat(64),
                )
            }.exceptionOrNull()
            assertTrue("expected IllegalArgumentException, got $failure", failure is IllegalArgumentException)
            assertTrue(failure!!.message.orEmpty().contains("https"))
            assertEquals(
                "invalid URL must be rejected before shell status becomes INSTALLING/BROKEN",
                WorkspaceShellStatus.READY.name,
                dao.getById("ws-http")!!.shellStatus,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rootfsInstallLogUrlRedactsUserInfoAndSensitiveQueryParams() {
        val redacted = WorkspaceRepository.redactRootfsUrlForLog(
            "https://alice:SUPER_SECRET_PW@example.com/rootfs.tar.gz?token=TOKEN_SECRET&mirror=ok"
        )
        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("SUPER_SECRET_PW"))
        assertFalse(redacted.contains("TOKEN_SECRET"))
        assertTrue(redacted.contains("***@example.com"))
        assertTrue(redacted.contains("mirror=ok"))
    }

    @Test
    fun defaultSha256ForUrlMapsBuiltInCoreAndUbuntuDefaultsOnly() {
        assertNotNull(
            WorkspaceRepository.defaultSha256ForUrl(me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_AARCH64_URL)
        )
        assertNotNull(
            WorkspaceRepository.defaultSha256ForUrl(me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_X86_64_URL)
        )
        assertNotNull(
            WorkspaceRepository.defaultSha256ForUrl(
                "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-amd64.tar.gz"
            )
        )
        assertNull(WorkspaceRepository.defaultSha256ForUrl("https://example.com/custom-rootfs.tar.gz"))
    }

    @Test
    fun rootfsAndPreviewReadsEnforceStreamingSizeCaps() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = tempFolder.newFolder("ws_base_read_caps")
        val entity = WorkspaceEntity(
            id = "ws-read",
            name = "Read",
            root = "wsread",
            createdAt = 1L,
            updatedAt = 1L,
        )
        val dao = FakeWorkspaceDao(listOf(entity))
        val manager = WorkspaceManager(baseDir = baseDir)
        manager.ensureWorkspace("wsread")
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )
        try {
            manager.writeRootfsTextNoFollow("wsread", "/workspace/note.txt", "0123456789")
            assertEquals(
                "0123456789",
                String(repo.readRootfsBytes("ws-read", "/workspace/note.txt", 10), Charsets.UTF_8),
            )
            assertTrue(
                "stream longer than maxBytes must fail",
                runCatching { repo.readRootfsBytes("ws-read", "/workspace/note.txt", 9) }.isFailure,
            )

            File(manager.linuxDir("wsread"), "etc/note.txt").apply {
                parentFile.mkdirs()
                writeText("hello")
            }
            assertEquals(
                "hello",
                repo.readTextForPreview("ws-read", WorkspaceStorageArea.LINUX, "etc/note.txt"),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun executeCommandCancelledDuringLaunchHandoffAlwaysTerminatesSpawnedProcess() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val baseDir = tempFolder.newFolder("ws_base_p13")
        val spawnedRef = AtomicReference<Process?>(null)
        val launchStarted = CompletableDeferred<Unit>()
        val allowLaunchReturn = CompletableDeferred<Unit>()

        val slowLaunchRunner = object : WorkspaceShellRunner {
            override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult =
                error("executeCommand must use startTrackedForegroundCommand")

            override fun start(context: WorkspaceShellContext): Process {
                val proc = ProcessBuilder("/bin/sh", "-c", "sleep 30").start()
                spawnedRef.set(proc)
                launchStarted.complete(Unit)
                // Keep launch inside NonCancellable until caller cancels the outer coroutine.
                runBlocking { allowLaunchReturn.await() }
                return proc
            }
        }

        val entity = WorkspaceEntity(id = "ws-fg", name = "FG", root = "wsfg", createdAt = 1L, updatedAt = 1L)
        val dao = FakeWorkspaceDao(listOf(entity))
        val manager = WorkspaceManager(baseDir = baseDir, shellRunner = slowLaunchRunner)
        manager.ensureWorkspace("wsfg")
        val repo = WorkspaceRepository(
            dao = dao,
            manager = manager,
            rootfsInstaller = RootfsInstaller(manager),
            settingsStore = newSettingsStore(scope),
        )

        try {
            var caughtCancellation = false
            val job = launch(Dispatchers.Default) {
                try {
                    repo.executeCommand("ws-fg", "sleep 30")
                } catch (_: CancellationException) {
                    caughtCancellation = true
                }
            }
            withTimeout(2_000L) { launchStarted.await() }
            // Cancel caller WHILE launch is still inside withContext(NonCancellable + Dispatchers.IO)
            job.cancel()
            kotlinx.coroutines.delay(50)
            allowLaunchReturn.complete(Unit)
            withTimeout(5_000L) { job.join() }

            val spawned = spawnedRef.get()
            assertNotNull("Process should have been launched before cancellation", spawned)
            assertTrue("Cancellation must propagate to outer caller", caughtCancellation)
            assertTrue(
                "Process launched during cancelled handoff must be terminated in finally",
                spawned!!.waitFor(5, TimeUnit.SECONDS),
            )
            assertFalse("Spawned process must not remain alive", spawned.isAlive)
        } finally {
            spawnedRef.get()?.let { if (it.isAlive) it.destroyForcibly() }
            scope.cancel()
        }
    }

    @Test
    fun `cached worker tools switch data mounts on grants while sharing packages and tmp`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entity = WorkspaceEntity(
            id = "worker", name = "Worker", root = "worker", createdAt = 1L, updatedAt = 1L,
            shellStatus = WorkspaceShellStatus.READY.name,
            sdcardMode = WorkspaceSdcardMode.READ_WRITE.name,
        )
        val upload = tempFolder.newFolder()
        val sdcard = tempFolder.newFolder()
        sdcard.resolve("test").writeText("phone data")
        val base = tempFolder.newFolder()
        val manager = WorkspaceManager(
            base, sdcardDir = sdcard,
            bindMounts = listOf(WorkspaceBindMount(upload, "/upload")),
            shellRunner = object : WorkspaceShellRunner {
                override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult = error("unused")
                override fun start(context: WorkspaceShellContext): Process {
                    assertFalse(context.mountWorkspace)
                    assertTrue(context.sharedWorker)
                    assertNull(context.guestTempDirOverride)
                    assertFalse(context.skipRootfsPatch)
                    assertEquals(base.resolve("worker/linux"), context.linuxDir)
                    assertTrue(context.linuxDir.resolve("usr/local/lib/pkg").isFile)
                    assertEquals(listOf("/upload"), context.bindMounts.map { it.target })
                    assertEquals(base.resolve("worker/tmp/guest/project"), context.workingDir)
                    return ProcessBuilder("sh", "-c", context.command).directory(context.workingDir).start()
                }
            },
        )
        manager.ensureWorkspace(entity.root)
        for (file in listOf("bin/sh", "usr/bin/node", "usr/bin/uv", "usr/bin/fd", "usr/local/lib/pkg")) {
            manager.linuxDir(entity.root).resolve(file).apply {
                parentFile!!.mkdirs()
                writeText(file)
                setExecutable(true)
            }
        }
        val repo = WorkspaceRepository(
            dao = FakeWorkspaceDao(listOf(entity)), manager = manager,
            rootfsInstaller = RootfsInstaller(manager), settingsStore = newSettingsStore(scope),
        )
        var granted = false
        try {
            val tools = createWorkspaceTools(entity.id, repo, "persistent") { granted }.associateBy { it.name }
            assertEquals(CapabilityPackCatalog.WORKSPACE_EXACT_TOOLS, tools.keys)
            for (tool in createWorkspaceTools(entity.id, repo)) {
                assertEquals(tool.parameters(), tools.getValue(tool.name).parameters())
                assertEquals(tool.description, tools.getValue(tool.name).description)
            }
            suspend fun call(name: String, vararg args: Pair<String, String>): String {
                val input = buildJsonObject { args.forEach { (key, value) -> put(key, value) } }
                return (tools.getValue("workspace_$name").execute(input).single() as UIMessagePart.Text).text
            }
            val file = "path" to "/tmp/project/input"
            call("create_folder", "path" to "/tmp/project")
            call("write_file", file, "text" to "original")
            call("edit_file", file, "old_text" to "original", "new_text" to "edited")
            assertTrue(call("read_folder", "path" to "/tmp/project").contains("input"))
            assertTrue(call("shell", "cwd" to "project", "command" to "cat input > output; cat output").contains("edited"))
            assertTrue(call("read_file", "path" to "/tmp/project/output").contains("edited"))
            val otherWorker = createWorkspaceTools(entity.id, repo) { false }.first { it.name == "workspace_read_file" }
            val otherRead = otherWorker.execute(buildJsonObject { put("path", "/tmp/project/output") })
            assertTrue((otherRead.single() as UIMessagePart.Text).text.contains("edited"))
            assertTrue(call("shell", "cwd" to "project", "command" to "printf '/workspace /sdcard'").contains("/workspace /sdcard"))
            assertTrue(runCatching { call("read_file", "path" to "/tmp/../sdcard/test") }.isFailure)
            assertTrue(call("shell", "command" to "true", "cwd" to "project", "background" to "true").contains("\"background\":true"))
            val persistent = "path" to "/workspace/data"
            assertTrue(runCatching { call("write_file", persistent, "text" to "blocked") }.isFailure)
            granted = true
            assertTrue(call("read_file", file).contains("edited"))
            assertTrue(call("read_file", "path" to "/sdcard/test").contains("phone data"))
            call("write_file", persistent, "text" to "persistent")
            assertTrue(call("read_file", persistent).contains("persistent"))
            granted = false
            assertTrue(runCatching { call("read_file", persistent) }.isFailure)
            assertTrue(runCatching { call("read_folder", "path" to "/sdcard") }.isFailure)
            assertTrue(call("read_file", file).contains("edited"))
        } finally {
            manager.killAllBackground(entity.root)
            scope.cancel()
        }
    }
}
