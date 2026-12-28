package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipFile

class SafeModeRecoveryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun fakeContext(root: File): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
        override fun getDatabasePath(name: String): File =
            File(root, "databases/$name").also { it.parentFile?.mkdirs() }
    }

    private fun write(file: File, text: String): File {
        file.parentFile?.mkdirs()
        file.writeText(text)
        return file
    }

    private fun restore() = PendingRestore(
        root = File(temp.root, "restore"),
        databaseFile = File(temp.root, "databases/rikka_hub"),
        filesDir = File(temp.root, "files"),
    )

    @Test
    fun `raw database archive contains main and all sidecar bytes exactly`() {
        val main = write(File(temp.root, "raw/rikka_hub"), "main-bytes")
        val wal = write(File(temp.root, "raw/rikka_hub-wal"), "wal-bytes")
        val shm = write(File(temp.root, "raw/rikka_hub-shm"), "shm-bytes")
        val journal = write(File(temp.root, "raw/rikka_hub-journal"), "journal-bytes")

        val files = SafeModeRecovery.collectRawDatabaseFiles(main)
        val archive = File(temp.root, "raw-export.zip")
        archive.outputStream().use { output ->
            SafeModeRecovery.writeRawDatabaseArchive(files, output)
        }

        ZipFile(archive).use { zip ->
            assertEquals("main-bytes", zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE))).use { it.readBytes().decodeToString() })
            assertEquals("wal-bytes", zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.WAL))).use { it.readBytes().decodeToString() })
            assertEquals("shm-bytes", zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.SHM))).use { it.readBytes().decodeToString() })
            assertEquals("journal-bytes", zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.JOURNAL))).use { it.readBytes().decodeToString() })
        }
        assertTrue("raw export must not delete originals", main.isFile && wal.isFile && shm.isFile && journal.isFile)
    }

    @Test
    fun `raw database archive works without optional sidecars`() {
        val main = write(File(temp.root, "only/rikka_hub"), "main")
        val files = SafeModeRecovery.collectRawDatabaseFiles(main)
        assertNull(files.wal)
        assertNull(files.shm)
        assertNull(files.journal)
        val bytes = ByteArrayOutputStream()
        SafeModeRecovery.writeRawDatabaseArchive(files, bytes)
        ZipFile(File(temp.root, "only.zip").also { it.writeBytes(bytes.toByteArray()) }).use { zip ->
            assertEquals(1, zip.size())
            assertEquals("main", zip.getInputStream(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE)).use { it.readBytes().decodeToString() })
        }
    }

    @Test
    fun `collect raw files rejects missing main file and sidecar symlink`() {
        val missing = runCatching {
            SafeModeRecovery.collectRawDatabaseFiles(File(temp.root, "missing/rikka_hub"))
        }.exceptionOrNull()
        assertTrue("expected IllegalArgumentException, got $missing", missing is IllegalArgumentException)

        val main = write(File(temp.root, "symlink/rikka_hub"), "main")
        val outside = write(File(temp.root, "outside-wal"), "outside")
        val link = File(main.path + "-wal")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (e: Exception) {
            return // Filesystem does not support symlinks; missing-file coverage remains.
        }
        val error = runCatching {
            SafeModeRecovery.collectRawDatabaseFiles(main)
        }.exceptionOrNull()
        assertTrue("symlinked sidecar must be rejected, got $error", error is IllegalArgumentException)
    }

    @Test
    fun `raw database archive can be staged and failure rolls back original database`() = runBlocking {
        val restore = restore()
        val liveDatabase = write(File(temp.root, "databases/rikka_hub"), "old database")
        val liveWal = write(File(temp.root, "databases/rikka_hub-wal"), "old wal")

        val sourceMain = write(File(temp.root, "source/rikka_hub"), "new database")
        val sourceWal = write(File(temp.root, "source/rikka_hub-wal"), "new wal")
        val archive = File(temp.root, "raw.zip")
        archive.outputStream().use { output ->
            SafeModeRecovery.writeRawDatabaseArchive(
                SafeModeRecovery.collectRawDatabaseFiles(sourceMain),
                output,
            )
        }
        assertTrue(sourceWal.isFile)

        var stagedMain = ""
        var stagedWal = ""
        BackupManager.stageBackupArchive(
            restore = restore,
            archive = archive,
            includeDatabase = true,
            includeFiles = false,
            includeSettings = false,
            databaseName = "rikka_hub",
        ) { stagedDatabase, _, _ ->
            stagedMain = stagedDatabase.readText()
            stagedWal = File(stagedDatabase.path + "-wal").readText()
        }
        assertEquals("new database", stagedMain)
        assertEquals("new wal", stagedWal)
        assertFalse(File(temp.root, "restore/pending/payload/database/rikka_hub-shm").exists())
        assertEquals("old database", liveDatabase.readText())
        assertEquals("old wal", liveWal.readText())

        val error = runCatching {
            restore.applyWithOwnership(
                beforeCommit = { throw IOException("disk full") },
                restoreSettings = {},
            )
        }.exceptionOrNull()
        assertTrue("expected RestoreFailedException, got $error", error is RestoreFailedException)
        assertEquals("old database", liveDatabase.readText())
        assertEquals("old wal", liveWal.readText())
        assertFalse(File(temp.root, "restore/pending").exists())
    }

    @Test
    fun `raw settings copy preserves exact bytes and rejects missing or directory input`() {
        val source = File(temp.root, "settings.preferences_pb")
        val bytes = ByteArray(256) { (it * 31).toByte() }
        source.writeBytes(bytes)
        val output = ByteArrayOutputStream()
        SafeModeRecovery.copyRawSettingsFile(source, output)
        assertArrayEquals(bytes, output.toByteArray())

        val missing = runCatching {
            SafeModeRecovery.copyRawSettingsFile(File(temp.root, "missing.preferences_pb"), ByteArrayOutputStream())
        }.exceptionOrNull()
        assertTrue(missing is IllegalArgumentException)

        val directory = temp.newFolder("settings-dir")
        val directoryError = runCatching {
            SafeModeRecovery.copyRawSettingsFile(directory, ByteArrayOutputStream())
        }.exceptionOrNull()
        assertTrue(directoryError is IllegalArgumentException)
    }

    @Test
    fun `write failure in raw archive propagates and keeps source data intact`() {
        val main = write(File(temp.root, "failure/rikka_hub"), "important-data")
        val files = SafeModeRecovery.collectRawDatabaseFiles(main)
        val failingOutput = object : OutputStream() {
            override fun write(b: Int) {
                throw IOException("disk full")
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                throw IOException("disk full")
            }
        }
        val error = runCatching {
            SafeModeRecovery.writeRawDatabaseArchive(files, failingOutput)
        }.exceptionOrNull()
        assertTrue("expected IOException, got $error", error is IOException)
        assertEquals("important-data", main.readText())
    }

    @Test
    fun `file classification detects zip sqlite and rejects unknown or missing input`() = runBlocking {
        val zip = write(File(temp.root, "archive.zip"), "not really zip")
        assertFalse("plain text must not be classified as zip", SafeModeRecovery.isZipFile(zip))
        val realZip = File(temp.root, "real.zip")
        java.util.zip.ZipOutputStream(realZip.outputStream()).use { it.putNextEntry(java.util.zip.ZipEntry("x")); it.closeEntry() }
        assertTrue(SafeModeRecovery.isZipFile(realZip))

        val sqliteHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(100)
        val sqlite = File(temp.root, "db.sqlite").apply { writeBytes(sqliteHeader) }
        assertTrue(SafeModeRecovery.isSqliteDatabaseFile(sqlite))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            File(temp.root, "datastore/settings.preferences_pb").apply { parentFile?.mkdirs() }
        }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        try {
            val manager = BackupManager(fakeContext(temp.root), null, store, JsonInstant)
            val missingError = runCatching {
                SafeModeRecovery.stageImportedFile(manager, File(temp.root, "missing-file"))
            }.exceptionOrNull()
            assertTrue("missing import must fail: $missingError", missingError is IllegalArgumentException)

            val empty = File(temp.root, "empty").apply { writeBytes(ByteArray(0)) }
            val emptyError = runCatching {
                SafeModeRecovery.stageImportedFile(manager, empty)
            }.exceptionOrNull()
            assertTrue("empty import must fail: $emptyError", emptyError is IllegalArgumentException)

            val unknownError = runCatching {
                SafeModeRecovery.stageImportedFile(manager, zip)
            }.exceptionOrNull()
            assertTrue(
                "unknown import must fail with clear message: $unknownError",
                unknownError is IllegalArgumentException &&
                    unknownError.message?.contains("not a backup archive or SQLite database") == true,
            )
            assertFalse("rejected imports must not publish a pending restore", File(temp.root, "no-backup/backup-restore/pending").exists())
        } finally {
            scope.cancel()
        }
    }
}
