package me.rerere.rikkahub.data.sync

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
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
import java.io.ByteArrayInputStream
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
    fun `raw archive containing rollback journal is rejected on import without publishing`() = runBlocking {
        val main = write(File(temp.root, "journal-raw/rikka_hub"), "main-bytes")
        val journal = write(File(main.path + "-journal"), "journal-bytes")
        assertTrue(journal.isFile)
        val archive = File(temp.root, "journal-raw.zip")
        archive.outputStream().use { output ->
            SafeModeRecovery.writeRawDatabaseArchive(
                SafeModeRecovery.collectRawDatabaseFiles(main),
                output,
            )
        }
        val restore = restore()
        val error = runCatching {
            BackupManager.stageBackupArchive(
                restore = restore,
                archive = archive,
                includeDatabase = true,
                includeFiles = false,
                includeSettings = false,
                databaseName = "rikka_hub",
            )
        }.exceptionOrNull()
        assertTrue("expected RecoveryCodeException, got $error", error is RecoveryCodeException)
        assertEquals("backup_contains_journal", RecoveryErrors.codeOf(error!!))
        assertTrue(
            "journal rejection must explain external recovery: ${error.message}",
            error.message?.contains("journal") == true,
        )
        assertFalse(
            "rejected journal archive must not publish a pending restore",
            File(temp.root, "restore/pending").exists(),
        )
        assertTrue("source journal must remain untouched", journal.isFile)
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
    fun `database export snapshot failure leaves original files untouched and archives raw copies`() {
        val dir = File(temp.root, "export-fallback").apply { mkdirs() }
        val main = File(dir, "rikka_hub")
        main.writeBytes(
            "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(4096) { 0x5A },
        )
        val wal = File(dir, "rikka_hub-wal").apply { writeText("wal-original") }
        val shm = File(dir, "rikka_hub-shm").apply { writeText("shm-original") }
        val journal = File(dir, "rikka_hub-journal").apply { writeText("journal-original") }
        val files = listOf(main, wal, shm, journal)
        val fixedTime = 1_700_000_000_000L
        files.forEach { it.setLastModified(fixedTime) }
        val mtimes = files.associateWith { it.lastModified() }
        val bytes = files.associateWith { it.readBytes() }
        val destination = File(temp.root, "fallback-export.zip")
        var snapshotSawCopy = false

        val result = SafeModeRecovery.createDatabaseArchive(main, destination) { source, snapshotDestination ->
            assertFalse("snapshot destination must not be pre-created", snapshotDestination.exists())
            assertTrue("snapshot must operate on a private copy", source.canonicalPath != main.canonicalPath)
            snapshotSawCopy = true
            // Simulate SQLite removing/mutating sidecars next to its temporary copy.
            assertTrue(File(source.path + "-wal").delete())
            File(source.path + "-shm").writeText("mutated-copy")
            throw IOException("simulated corrupt database")
        }

        assertTrue(snapshotSawCopy)
        assertTrue(result.restorableByApp)
        for (file in files) {
            assertArrayEquals("original bytes changed: ${file.name}", bytes.getValue(file), file.readBytes())
            assertEquals("original mtime changed: ${file.name}", mtimes.getValue(file), file.lastModified())
        }
        assertEquals(
            "export must not add or remove files in the original directory",
            files.map { it.name }.toSet(),
            dir.listFiles().orEmpty().map { it.name }.toSet(),
        )
        ZipFile(destination).use { zip ->
            assertArrayEquals(
                bytes.getValue(main),
                zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE)))
                    .use { it.readBytes() },
            )
            assertEquals(
                "wal-original",
                zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.WAL)))
                    .use { it.readBytes().decodeToString() },
            )
            assertEquals(
                "shm-original",
                zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.SHM)))
                    .use { it.readBytes().decodeToString() },
            )
            assertEquals(
                "journal-original",
                zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.JOURNAL)))
                    .use { it.readBytes().decodeToString() },
            )
        }
        assertTrue(
            "temporary export directories must be cleaned",
            temp.root.listFiles().orEmpty().none { it.name.startsWith("safe-mode-export-") },
        )
    }

    @Test
    fun `database export snapshot success writes only standalone database and preserves originals`() {
        val dir = File(temp.root, "export-snapshot").apply { mkdirs() }
        val main = File(dir, "rikka_hub")
        main.writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(128) { 0x11 })
        val wal = File(dir, "rikka_hub-wal").apply { writeText("wal-original") }
        val shm = File(dir, "rikka_hub-shm").apply { writeText("shm-original") }
        val files = listOf(main, wal, shm)
        val fixedTime = 1_700_000_000_000L
        files.forEach { it.setLastModified(fixedTime) }
        val mtimes = files.associateWith { it.lastModified() }
        val bytes = files.associateWith { it.readBytes() }
        val destination = File(temp.root, "snapshot-export.zip")
        var snapshotDestinationPath: String? = null

        val result = SafeModeRecovery.createDatabaseArchive(main, destination) { source, snapshotDestination ->
            assertFalse("snapshot destination must not be pre-created", snapshotDestination.exists())
            assertTrue(source.canonicalPath != main.canonicalPath)
            snapshotDestination.writeText("snapshot-database-bytes")
            snapshotDestinationPath = snapshotDestination.absolutePath
        }

        assertTrue(result.restorableByApp)
        assertTrue(snapshotDestinationPath != null)
        assertFalse("snapshot temp file must be cleaned", File(snapshotDestinationPath!!).exists())
        ZipFile(destination).use { zip ->
            assertEquals(
                setOf(DatabaseBackup.ARCHIVE_DATABASE),
                zip.entries().asSequence().map { it.name }.toSet(),
            )
            assertEquals(
                "snapshot-database-bytes",
                zip.getInputStream(requireNotNull(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE)))
                    .use { it.readBytes().decodeToString() },
            )
        }
        for (file in files) {
            assertArrayEquals(bytes.getValue(file), file.readBytes())
            assertEquals(mtimes.getValue(file), file.lastModified())
        }
        assertEquals(
            files.map { it.name }.toSet(),
            dir.listFiles().orEmpty().map { it.name }.toSet(),
        )
    }

    @Test
    fun `database export rejects symlink and dangling symlink sidecars and destination`() {
        val dir = File(temp.root, "export-symlink").apply { mkdirs() }
        val main = File(dir, "rikka_hub").apply {
            writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(64))
        }
        val outside = File(temp.root, "outside-wal").apply { writeText("outside") }
        val wal = File(main.path + "-wal")
        try {
            Files.createSymbolicLink(wal.toPath(), outside.toPath())
        } catch (_: Exception) {
            return
        }
        val symlinkError = runCatching { SafeModeRecovery.collectRawDatabaseFiles(main) }.exceptionOrNull()
        assertTrue("symlink sidecar must be rejected, got $symlinkError", symlinkError is IllegalArgumentException)

        // Dangling symlink sidecar is still present under NOFOLLOW checks and must be rejected.
        Files.delete(wal.toPath())
        Files.createSymbolicLink(wal.toPath(), File(dir, "missing-wal").toPath())
        val danglingError = runCatching { SafeModeRecovery.collectRawDatabaseFiles(main) }.exceptionOrNull()
        assertTrue("dangling symlink sidecar must be rejected, got $danglingError", danglingError is IllegalArgumentException)
        val archive = File(temp.root, "dangling-sidecar.zip")
        val archiveError = runCatching {
            SafeModeRecovery.createDatabaseArchive(main, archive) { _, _ -> error("must not snapshot") }
        }.exceptionOrNull()
        assertTrue(archiveError is IllegalArgumentException)
        assertFalse(archive.exists())
        Files.delete(wal.toPath())

        // Destination dangling symlink must be refused without touching its target.
        val missingTarget = File(temp.root, "missing-target.zip")
        val destinationLink = File(temp.root, "destination-link.zip")
        Files.createSymbolicLink(destinationLink.toPath(), missingTarget.toPath())
        val destinationError = runCatching {
            SafeModeRecovery.createDatabaseArchive(main, destinationLink) { _, _ -> error("must not snapshot") }
        }.exceptionOrNull()
        assertTrue("dangling destination symlink must be rejected, got $destinationError", destinationError is IllegalArgumentException)
        assertFalse("symlink target must not be created", missingTarget.exists())
        assertTrue("destination symlink must remain untouched", Files.isSymbolicLink(destinationLink.toPath()))
    }

    @Test
    fun `import stream copy enforces size and free space limits and cleans temp files on cancellation`() = runBlocking {
        val dir = File(temp.root, "import-cache").apply { mkdirs() }
        val copied = SafeModeRecovery.copyImportStreamToTempFile(
            source = ByteArrayInputStream(ByteArray(64) { 7 }),
            directory = dir,
            maxBytes = 128,
            minFreeBytes = 0,
        )
        try {
            assertTrue(copied.isFile)
            assertEquals(64L, copied.length())
            assertArrayEquals(ByteArray(64) { 7 }, copied.readBytes())
        } finally {
            copied.delete()
        }

        val tooLarge = runCatching {
            SafeModeRecovery.copyImportStreamToTempFile(
                source = ByteArrayInputStream(ByteArray(64) { 7 }),
                directory = dir,
                maxBytes = 32,
                minFreeBytes = 0,
            )
        }.exceptionOrNull()
        assertTrue(
            "expected too_large, got $tooLarge",
            tooLarge is SafeModeCopyException && tooLarge.failure == SafeModeCopyFailure.TOO_LARGE,
        )
        assertTrue("oversized copy must delete partial temp file", dir.listFiles().orEmpty().isEmpty())

        val noSpace = runCatching {
            SafeModeRecovery.copyImportStreamToTempFile(
                source = ByteArrayInputStream(ByteArray(8)),
                directory = dir,
                maxBytes = 128,
                minFreeBytes = Long.MAX_VALUE,
            )
        }.exceptionOrNull()
        assertTrue(
            "expected insufficient_space, got $noSpace",
            noSpace is SafeModeCopyException && noSpace.failure == SafeModeCopyFailure.INSUFFICIENT_SPACE,
        )
        assertTrue(dir.listFiles().orEmpty().isEmpty())

        val cancelled = runCatching {
            SafeModeRecovery.copyImportStreamToTempFile(
                source = ByteArrayInputStream(ByteArray(64) { 7 }),
                directory = dir,
                maxBytes = 128,
                minFreeBytes = 0,
                onProgress = { total ->
                    if (total > 0) throw CancellationException("cancelled")
                },
            )
        }.exceptionOrNull()
        assertTrue("expected CancellationException, got $cancelled", cancelled is CancellationException)
        assertTrue("cancelled copy must delete partial temp file", dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `database archive restorable check aligns with restore limits`() {
        val dir = File(temp.root, "limits").apply { mkdirs() }
        val first = File(dir, "a").apply { writeBytes(ByteArray(8)) }
        val second = File(dir, "b").apply { writeBytes(ByteArray(4)) }
        assertTrue(
            SafeModeRecovery.isDatabaseArchiveRestorable(
                listOf(first, second),
                BackupZipLimits(maxEntries = 2, maxEntryBytes = 8, maxTotalBytes = 12, maxSettingsBytes = 8),
            ),
        )
        assertFalse(
            SafeModeRecovery.isDatabaseArchiveRestorable(
                listOf(first),
                BackupZipLimits(maxEntries = 2, maxEntryBytes = 7, maxTotalBytes = 12, maxSettingsBytes = 8),
            ),
        )
        assertFalse(
            SafeModeRecovery.isDatabaseArchiveRestorable(
                listOf(first, second),
                BackupZipLimits(maxEntries = 2, maxEntryBytes = 8, maxTotalBytes = 11, maxSettingsBytes = 8),
            ),
        )
        assertFalse(
            SafeModeRecovery.isDatabaseArchiveRestorable(
                listOf(first, second),
                BackupZipLimits(maxEntries = 1, maxEntryBytes = 8, maxTotalBytes = 12, maxSettingsBytes = 8),
            ),
        )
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
