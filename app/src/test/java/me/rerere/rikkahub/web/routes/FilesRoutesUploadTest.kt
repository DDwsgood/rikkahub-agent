package me.rerere.rikkahub.web.routes

import android.content.ContextWrapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.dao.ManagedFileDAO
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid

class FilesRoutesUploadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeDao : ManagedFileDAO {
        var onInserted: () -> Unit = {}
        val rows = linkedMapOf<Long, ManagedFileEntity>()
        override suspend fun insert(file: ManagedFileEntity): Long {
            val id = (rows.keys.maxOrNull() ?: 0L) + 1
            rows[id] = file.copy(id = id)
            onInserted()
            return id
        }
        override suspend fun update(file: ManagedFileEntity) { rows[file.id] = file }
        override suspend fun getById(id: Long) = rows[id]
        override suspend fun getByPath(relativePath: String) = rows.values.find { it.relativePath == relativePath }
        override fun listByFolder(folder: String): Flow<List<ManagedFileEntity>> =
            flowOf(rows.values.filter { it.folder == folder })
        override suspend fun deleteById(id: Long) = if (rows.remove(id) != null) 1 else 0
        override suspend fun deleteByPath(relativePath: String) =
            rows.values.removeAll { it.relativePath == relativePath }.let { if (it) 1 else 0 }
        override suspend fun deleteByFolder(folder: String) = rows.size.also { rows.clear() }
    }

    private class FakeOwnershipStore : WebFileOwnershipStore {
        val owners = linkedMapOf<String, Uuid>()
        val claimAttempts = mutableListOf<String>()
        val releaseAttempts = mutableListOf<String>()
        val releaseSuccesses = mutableListOf<String>()
        var failOnClaimAttempt: Int? = null
        var claimFailure: Throwable = IllegalStateException("simulated claim failure")
        var failOnReleaseAttempt: Int? = null
        var releaseFailure: Throwable = IOException("simulated release failure")

        override suspend fun ownerOf(relativePath: String): Uuid? = owners[relativePath]

        override suspend fun claim(relativePath: String, assistantId: Uuid) {
            claimAttempts += relativePath
            if (claimAttempts.size == failOnClaimAttempt) {
                throw claimFailure
            }
            owners[relativePath] = assistantId
        }

        override suspend fun release(relativePath: String) {
            releaseAttempts += relativePath
            if (releaseAttempts.size == failOnReleaseAttempt) {
                throw releaseFailure
            }
            owners.remove(relativePath)
            releaseSuccesses += relativePath
        }

        override suspend fun snapshot(): Map<String, Uuid> = owners.toMap()
        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) {
            owners.clear()
            owners.putAll(entries)
        }
        override suspend fun pruneMissing(filesDir: File) {
            owners.keys.removeAll { !File(filesDir, it).isFile }
        }
    }

    private class FakeReferenceStore : WebFileReferenceStore {
        override suspend fun isReferencedByVisibleConversation(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByNonVisibleConversation(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByVisibleSettings(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByOtherSettings(relativePath: String, assistantId: Uuid) = false
        override suspend fun isReferencedByDraft(relativePath: String) = false
        override suspend fun isReferencedByTaskArtifact(relativePath: String) = false
    }

    private inner class Fixture(managerOwnsOwnership: Boolean = false) : AutoCloseable {
        private val rootDir: File = tmp.newFolder("files-${Uuid.random()}")
        val filesDir: File get() = rootDir
        val dao = FakeDao()
        val ownership = FakeOwnershipStore()
        val scope = AppScope()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = this@Fixture.rootDir
        }
        val filesManager = FilesManager(
            context = context,
            repository = FilesRepository(dao),
            appScope = scope,
            webFileOwnershipStore = ownership.takeIf { managerOwnsOwnership },
        )
        val access = WebFilesAccess(ownership, FakeReferenceStore())

        fun uploadDirFiles(): List<File> =
            File(filesDir, "upload").listFiles()?.toList().orEmpty()

        override fun close() {
            scope.cancel()
        }
    }

    private fun parts(vararg names: String): List<StagedUploadPart> = names.map { name ->
        StagedUploadPart(name, "text/plain", "data-$name".toByteArray())
    }

    private suspend fun withFixture(
        managerOwnsOwnership: Boolean = false,
        block: suspend (Fixture) -> Unit,
    ) {
        val fixture = Fixture(managerOwnsOwnership)
        try {
            block(fixture)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `cancel during insert rolls back before ownership handoff`() = runBlocking {
        withFixture { f ->
            val request = launch {
                val requestJob = coroutineContext[Job]!!
                f.dao.onInserted = { requestJob.cancel() }
                handleUploadRequest(Semaphore(1), Mutex(), { parts("a.txt") }, f.filesManager, f.context, f.access) {
                    error("cancelled request must not respond")
                }
            }
            request.join()
            assertTrue(request.isCancelled)
            assertTrue(f.dao.rows.isEmpty())
            assertTrue(f.uploadDirFiles().isEmpty())
            assertTrue(f.ownership.owners.isEmpty())
        }
    }

    @Test
    fun `claim cancellation rolls back saved files rows and ownership`() = runBlocking {
        withFixture { f ->
            f.ownership.failOnClaimAttempt = 2
            f.ownership.claimFailure = CancellationException("claim cancelled")
            val error = runCatching {
                handleUploadRequest(
                    uploadPermits = Semaphore(2),
                    uploadMutex = Mutex(),
                    readParts = { parts("a.txt", "b.txt") },
                    filesManager = f.filesManager,
                    context = f.context,
                    webFilesAccess = f.access,
                    respond = { error("respond must not run after cancelled claim") },
                )
            }.exceptionOrNull()

            assertTrue("expected claim CancellationException, got $error", error is CancellationException)
            assertEquals("claim cancelled", error?.message)
            assertTrue("failed upload must not leave DB rows", f.dao.rows.isEmpty())
            assertTrue("failed upload must not leave files", f.uploadDirFiles().isEmpty())
            assertTrue("failed upload must not leave ownership", f.ownership.owners.isEmpty())
            assertEquals(2, f.ownership.releaseAttempts.size)
        }
    }

    @Test
    fun `respond cancellation still rolls back files rows and ownership under NonCancellable`() = runBlocking {
        withFixture { f ->
            val job = launch {
                handleUploadRequest(
                    uploadPermits = Semaphore(2),
                    uploadMutex = Mutex(),
                    readParts = { parts("a.txt", "b.txt") },
                    filesManager = f.filesManager,
                    context = f.context,
                    webFilesAccess = f.access,
                    respond = {
                        coroutineContext[Job]?.cancel()
                        throw CancellationException("client disconnected")
                    },
                )
            }
            job.join()

            assertTrue("upload coroutine must be cancelled", job.isCancelled)
            assertTrue("cancelled upload must not leave DB rows", f.dao.rows.isEmpty())
            assertTrue("cancelled upload must not leave files", f.uploadDirFiles().isEmpty())
            assertTrue("cancelled upload must not leave ownership", f.ownership.owners.isEmpty())
            assertEquals(2, f.ownership.releaseSuccesses.size)
        }
    }

    @Test
    fun `rollback continues after one cleanup failure and preserves the original response error`() = runBlocking {
        withFixture { f ->
            f.ownership.failOnReleaseAttempt = 1
            val failure = IOException("response failed")
            val error = runCatching {
                handleUploadRequest(
                    uploadPermits = Semaphore(2),
                    uploadMutex = Mutex(),
                    readParts = { parts("a.txt", "b.txt") },
                    filesManager = f.filesManager,
                    context = f.context,
                    webFilesAccess = f.access,
                    respond = { throw failure },
                )
            }.exceptionOrNull()

            assertTrue("original response error must be rethrown, got $error", error === failure)
            assertTrue(
                "cleanup failure must be attached as suppressed",
                error!!.suppressed.any { it.message == "simulated release failure" },
            )
            assertTrue("rollback must still delete both DB rows", f.dao.rows.isEmpty())
            assertTrue("rollback must still delete both files", f.uploadDirFiles().isEmpty())
            assertEquals("rollback must continue releasing after a failure", 2, f.ownership.releaseAttempts.size)
            assertEquals(1, f.ownership.releaseSuccesses.size)
            assertEquals("only the failed release may remain owned", 1, f.ownership.owners.size)
            assertFalse(f.ownership.owners.isEmpty())
        }
    }

    @Test
    fun `rollback with manager-managed ownership releases each upload once`() = runBlocking {
        withFixture(managerOwnsOwnership = true) { f ->
            val error = runCatching {
                handleUploadRequest(
                    uploadPermits = Semaphore(2),
                    uploadMutex = Mutex(),
                    readParts = { parts("a.txt", "b.txt") },
                    filesManager = f.filesManager,
                    context = f.context,
                    webFilesAccess = f.access,
                    respond = { throw IOException("response failed") },
                )
            }.exceptionOrNull()

            assertTrue("expected response failure, got $error", error is IOException)
            assertTrue("manager-managed rollback must delete rows and files", f.dao.rows.isEmpty())
            assertTrue(f.uploadDirFiles().isEmpty())
            assertEquals("ownership release must not be duplicated", 2, f.ownership.releaseAttempts.size)
            assertTrue(f.ownership.owners.isEmpty())
        }
    }

    @Test
    fun `concurrent uploads are bounded by upload permits`() = runBlocking {
        withFixture { f ->
            val permits = Semaphore(2)
            val mutex = Mutex()
            val activeReads = AtomicInteger()
            val maxActiveReads = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val completed = AtomicInteger()

            coroutineScope {
                val jobs = (1..4).map { index ->
                    launch(Dispatchers.Default) {
                        handleUploadRequest(
                            uploadPermits = permits,
                            uploadMutex = mutex,
                            readParts = {
                                val active = activeReads.incrementAndGet()
                                maxActiveReads.updateAndGet { maxOf(it, active) }
                                try {
                                    gate.await()
                                    parts("file-$index.txt")
                                } finally {
                                    activeReads.decrementAndGet()
                                }
                            },
                            filesManager = f.filesManager,
                            context = f.context,
                            webFilesAccess = f.access,
                            respond = { completed.incrementAndGet() },
                        )
                    }
                }
                withTimeout(5_000) {
                    while (activeReads.get() < 2) yield()
                }
                // If no permit bounded the reads, the remaining two would also enter readParts
                // and block on the gate within this window.
                withTimeoutOrNull(200) {
                    while (activeReads.get() < 4) yield()
                }
                assertEquals("at most two multipart reads may run concurrently", 2, maxActiveReads.get())
                assertFalse("no upload may complete while reads are gated", completed.get() > 0)
                gate.complete(Unit)
                jobs.joinAll()
            }

            assertEquals(4, completed.get())
            assertEquals(2, maxActiveReads.get())
            assertEquals(4, f.dao.rows.size)
            assertEquals(4, f.ownership.owners.size)
        }
    }
}
