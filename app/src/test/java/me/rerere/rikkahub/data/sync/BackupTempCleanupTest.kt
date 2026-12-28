package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.WebFileOwnershipStore
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

class BackupTempCleanupTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class UnusedDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw IOException("not used") }
        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences = throw IOException("not used")
    }

    private class NoopOwnershipStore : WebFileOwnershipStore {
        override suspend fun ownerOf(relativePath: String): Uuid? = null
        override suspend fun claim(relativePath: String, assistantId: Uuid) = Unit
        override suspend fun release(relativePath: String) = Unit
        override suspend fun snapshot(): Map<String, Uuid> = emptyMap()
        override suspend fun restoreFromBackup(entries: Map<String, Uuid>, filesDir: File) = Unit
        override suspend fun pruneMissing(filesDir: File) = Unit
    }

    private fun fakeContext(root: File): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File =
            File(root, "databases/$name").also { it.parentFile?.mkdirs() }
    }

    private fun newManager(context: Context, scope: CoroutineScope): BackupManager {
        val settingsStore = SettingsStore(
            dataStore = UnusedDataStore(),
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        return BackupManager(
            context = context,
            database = null,
            settingsStore = settingsStore,
            json = JsonInstant,
            webFileOwnershipStore = NoopOwnershipStore(),
        )
    }

    private fun cacheNames(context: Context): Set<String> =
        context.cacheDir.listFiles().orEmpty().map { it.name }.toSet()

    private suspend fun CoroutineScope.cancelAndAwait() {
        cancel()
        coroutineContext[Job]?.join()
    }

    private fun seedAttachment(context: Context, bytes: ByteArray = "data".toByteArray()): File {
        val upload = File(context.filesDir, "upload").apply { mkdirs() }
        return File(upload, "a.txt").apply { writeBytes(bytes) }
    }

    @Test
    fun `createBackup cancelled at return boundary cleans archive and staging`() = runBlocking {
        val root = temp.newFolder("backup-cancel-return")
        val context = fakeContext(root)
        seedAttachment(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = newManager(context, scope)
        try {
            val jobDeferred = CompletableDeferred<Job>()
            manager.beforeCreateBackupReturnHook = {
                jobDeferred.await().cancel()
            }
            val errorDeferred = CompletableDeferred<Throwable?>()
            val job = scope.launch {
                val error = runCatching {
                    manager.createBackup(includeDatabase = false, includeFiles = true, includeSettings = false)
                }.exceptionOrNull()
                errorDeferred.complete(error)
            }
            jobDeferred.complete(job)
            job.join()
            val error = errorDeferred.await()
            assertTrue("expected CancellationException, got $error", error is CancellationException)
            assertTrue(
                "cancelled backup must not leave cache temp files: ${cacheNames(context)}",
                cacheNames(context).isEmpty(),
            )
        } finally {
            manager.beforeCreateBackupReturnHook = null
            scope.cancelAndAwait()
        }
    }

    @Test
    fun `staging directory creation failure cleans created archive`() = runBlocking {
        val root = temp.newFolder("backup-staging-fail")
        val context = fakeContext(root)
        seedAttachment(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = newManager(context, scope)
        try {
            manager.createStagingDirectoryHook = { throw IOException("injected staging failure") }
            val error = runCatching {
                manager.createBackup(includeDatabase = false, includeFiles = true, includeSettings = false)
            }.exceptionOrNull()
            assertTrue("expected IOException, got $error", error is IOException)
            assertTrue(
                "staging failure must delete created archive: ${cacheNames(context)}",
                cacheNames(context).isEmpty(),
            )
        } finally {
            manager.createStagingDirectoryHook = null
            scope.cancelAndAwait()
        }
    }

    @Test
    fun `backup too large reports stable code and cleans cache temp files`() = runBlocking {
        val root = temp.newFolder("backup-too-large")
        val context = fakeContext(root)
        seedAttachment(context, ByteArray(64) { 'x'.code.toByte() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = newManager(context, scope)
        try {
            val error = runCatching {
                manager.createBackup(
                    includeDatabase = false,
                    includeFiles = true,
                    includeSettings = false,
                    limits = BackupZipLimits(
                        maxEntries = 10,
                        maxEntryBytes = 16L,
                        maxTotalBytes = 1024L,
                        maxSettingsBytes = 1024L,
                    ),
                )
            }.exceptionOrNull()
            assertTrue("expected RecoveryCodeException, got $error", error is RecoveryCodeException)
            assertEquals("backup_too_large", RecoveryErrors.codeOf(error!!))
            assertTrue(
                "oversized backup error must name the entry: ${error.message}",
                error.message?.contains("upload/a.txt") == true &&
                    error.message?.contains("exceeds size limit") == true,
            )
            assertTrue(
                "failed oversized backup must delete cache temp files: ${cacheNames(context)}",
                cacheNames(context).isEmpty(),
            )
        } finally {
            scope.cancelAndAwait()
        }
    }

    @Test
    fun `backup archive writer limits use backup_too_large code`() {
        val limits = BackupZipLimits(maxEntries = 2, maxEntryBytes = 4L, maxTotalBytes = 6L)
        val archive = File(temp.root, "writer-limit.zip")
        val entryError = runCatching {
            ZipOutputStream(archive.outputStream()).use { zip ->
                val writer = BackupArchiveWriter(zip, limits)
                writer.writeBytes("upload/a", ByteArray(5))
            }
        }.exceptionOrNull()
        assertTrue(entryError is RecoveryCodeException)
        assertEquals("backup_too_large", RecoveryErrors.codeOf(entryError!!))
        assertTrue(entryError.message?.contains("exceeds size limit") == true)

        // Simulates a database snapshot larger than the import limit without needing SQLite.
        val snapshotFile = File(temp.root, DatabaseBackup.ARCHIVE_DATABASE)
            .apply { writeBytes(ByteArray(5)) }
        val databaseError = runCatching {
            ZipOutputStream(File(temp.root, "writer-db.zip").outputStream()).use { zip ->
                val writer = BackupArchiveWriter(zip, limits)
                writer.writeFile(DatabaseBackup.ARCHIVE_DATABASE, snapshotFile)
            }
        }.exceptionOrNull()
        assertTrue("expected RecoveryCodeException, got $databaseError", databaseError is RecoveryCodeException)
        assertEquals("backup_too_large", RecoveryErrors.codeOf(databaseError!!))
        assertTrue(
            "database limit error must identify rikka_hub.db: ${databaseError.message}",
            databaseError.message?.contains(DatabaseBackup.ARCHIVE_DATABASE) == true &&
                databaseError.message?.contains("exceeds size limit") == true,
        )

        val totalError = runCatching {
            ZipOutputStream(File(temp.root, "writer-total.zip").outputStream()).use { zip ->
                val writer = BackupArchiveWriter(zip, limits)
                writer.writeBytes("upload/a", ByteArray(4))
                writer.writeBytes("upload/b", ByteArray(3))
            }
        }.exceptionOrNull()
        assertTrue(totalError is RecoveryCodeException)
        assertEquals("backup_too_large", RecoveryErrors.codeOf(totalError!!))
        assertTrue(totalError.message?.contains("total size limit") == true)

        val countError = runCatching {
            ZipOutputStream(File(temp.root, "writer-count.zip").outputStream()).use { zip ->
                val writer = BackupArchiveWriter(zip, limits.copy(maxTotalBytes = 1024L))
                repeat(3) { index -> writer.writeBytes("upload/$index", ByteArray(1)) }
            }
        }.exceptionOrNull()
        assertTrue(countError is RecoveryCodeException)
        assertEquals("backup_too_large", RecoveryErrors.codeOf(countError!!))
        assertTrue(countError.message?.contains("too many entries") == true)
    }

    @Test
    fun `successful backup keeps naming content and leaves no staging directory`() = runBlocking {
        val root = temp.newFolder("backup-success")
        val context = fakeContext(root)
        seedAttachment(context, "hello".toByteArray())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = newManager(context, scope)
        var archive: File? = null
        try {
            archive = manager.createBackup(
                includeDatabase = false,
                includeFiles = true,
                includeSettings = false,
            )
            assertTrue(archive.name.startsWith("backup_"))
            assertTrue(archive.name.endsWith(".zip"))
            ZipFile(archive).use { zip ->
                assertEquals(
                    "hello",
                    zip.getInputStream(requireNotNull(zip.getEntry("upload/a.txt")))
                        .use { it.readBytes().decodeToString() },
                )
            }
            val names = cacheNames(context)
            assertEquals("only the returned archive should remain: $names", setOf(archive.name), names)
        } finally {
            archive?.delete()
            scope.cancelAndAwait()
        }
    }
}
