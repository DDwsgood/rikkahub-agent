package me.rerere.rikkahub.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class SafeModeRecoveryInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File

    @Before fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "safe-mode-recovery-test-").toFile()
    }

    @After fun tearDown() {
        directory.deleteRecursively()
    }

    private fun open(file: File): SQLiteDatabase = SQLiteDatabase.openDatabase(
        SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(file.path, SQLiteDatabase.CREATE_IF_NECESSARY),
        ),
        null,
        null,
    )

    private fun createWalDatabase(file: File): SQLiteDatabase = open(file).apply {
        enableWriteAheadLogging()
        query("PRAGMA wal_autocheckpoint=0").use { assertTrue(it.moveToFirst()) }
        execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, text TEXT)")
        query("PRAGMA wal_checkpoint(TRUNCATE)").use { assertTrue(it.moveToFirst()) }
        execSQL("INSERT INTO messages(text) VALUES ('committed only in WAL')")
        assertTrue(File(file.path + "-wal").length() > 0)
    }

    @Test fun databaseExportUsesConsistentSnapshotForLiveWalDatabase() {
        val source = File(directory, "live-db")
        val archive = File(directory, "db-export.zip")
        createWalDatabase(source).use { writer ->
            writer.version = 12
            val wal = File(source.path + "-wal")
            val shm = File(source.path + "-shm")
            val sourceFiles = listOfNotNull(source, wal.takeIf { it.isFile }, shm.takeIf { it.isFile })
            val beforeBytes = sourceFiles.associateWith { it.readBytes() }
            val beforeMtimes = sourceFiles.associateWith { it.lastModified() }
            val result = SafeModeRecovery.createDatabaseArchive(context, source, archive)
            assertTrue(result.restorableByApp)
            ZipFile(archive).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                assertEquals(setOf(DatabaseBackup.ARCHIVE_DATABASE), names)
                val extracted = File(directory, "snapshot")
                zip.getInputStream(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE)).use { input ->
                    extracted.outputStream().use { output -> input.copyTo(output) }
                }
                DatabaseBackup.normalize(context, extracted)
                open(extracted).use { snapshot ->
                    assertEquals(12, snapshot.version)
                    assertEquals(
                        "committed only in WAL",
                        snapshot.stringForQuery("SELECT text FROM messages", null),
                    )
                }
            }
            assertTrue("source database must be preserved", source.isFile)
            assertTrue("source WAL must be preserved", wal.exists())
            for (file in sourceFiles) {
                assertArrayEquals(
                    "export must not modify ${file.name}",
                    beforeBytes.getValue(file),
                    file.readBytes(),
                )
                assertEquals(
                    "export must not touch mtime of ${file.name}",
                    beforeMtimes.getValue(file),
                    file.lastModified(),
                )
            }
        }
    }

    @Test fun corruptDatabaseExportFallsBackToRawFilesIncludingSidecars() {
        val source = File(directory, "corrupt-db").apply { writeText("not a database") }
        val wal = File(source.path + "-wal").apply { writeText("wal-bytes") }
        val shm = File(source.path + "-shm").apply { writeText("shm-bytes") }
        val journal = File(source.path + "-journal").apply { writeText("journal-bytes") }
        val archive = File(directory, "corrupt-export.zip")

        SafeModeRecovery.createDatabaseArchive(context, source, archive)

        ZipFile(archive).use { zip ->
            assertEquals("not a database", zip.getInputStream(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE)).use { it.readBytes().decodeToString() })
            assertEquals("wal-bytes", zip.getInputStream(zip.getEntry(DatabaseBackup.WAL)).use { it.readBytes().decodeToString() })
            assertEquals("shm-bytes", zip.getInputStream(zip.getEntry(DatabaseBackup.SHM)).use { it.readBytes().decodeToString() })
            assertEquals("journal-bytes", zip.getInputStream(zip.getEntry(DatabaseBackup.JOURNAL)).use { it.readBytes().decodeToString() })
        }
        assertTrue("raw export must preserve all original files", source.isFile && wal.isFile && shm.isFile && journal.isFile)
    }

    @Test fun corruptSqliteExportPreservesSidecarsForRawFallback() {
        val source = File(directory, "corrupt-sqlite")
        source.writeBytes(
            "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(4096) { 0x5A }
        )
        val wal = File(source.path + "-wal").apply { writeText("wal-original") }
        val shm = File(source.path + "-shm").apply { writeText("shm-original") }
        val journal = File(source.path + "-journal").apply { writeText("journal-original") }
        val sourceFiles = listOf(source, wal, shm, journal)
        val fixedTime = 1_700_000_000_000L
        sourceFiles.forEach { it.setLastModified(fixedTime) }
        val beforeBytes = sourceFiles.associateWith { it.readBytes() }
        val beforeMtimes = sourceFiles.associateWith { it.lastModified() }
        val archive = File(directory, "corrupt-sqlite-export.zip")

        SafeModeRecovery.createDatabaseArchive(context, source, archive)

        ZipFile(archive).use { zip ->
            assertArrayEquals(
                beforeBytes.getValue(source),
                zip.getInputStream(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE)).use { it.readBytes() },
            )
            assertEquals(
                "wal-original",
                zip.getInputStream(zip.getEntry(DatabaseBackup.WAL)).use { it.readBytes().decodeToString() },
            )
            assertEquals(
                "shm-original",
                zip.getInputStream(zip.getEntry(DatabaseBackup.SHM)).use { it.readBytes().decodeToString() },
            )
            assertEquals(
                "journal-original",
                zip.getInputStream(zip.getEntry(DatabaseBackup.JOURNAL)).use { it.readBytes().decodeToString() },
            )
        }
        for (file in sourceFiles) {
            assertTrue("source file must remain: ${file.name}", file.isFile)
            assertArrayEquals("source bytes changed: ${file.name}", beforeBytes.getValue(file), file.readBytes())
            assertEquals("source mtime changed: ${file.name}", beforeMtimes.getValue(file), file.lastModified())
        }
        assertFalse(
            "temporary export dirs must be cleaned",
            directory.listFiles().orEmpty().any { it.name.startsWith("safe-mode-export-") },
        )
    }

    @Test fun databaseExportRejectsSymlinkAndDanglingSymlinkSidecarsAndDestination() {
        val source = File(directory, "symlink-db")
        source.writeBytes(
            "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(4096) { 0x5A }
        )
        val outside = File(directory, "outside-wal").apply { writeText("outside") }
        val wal = File(source.path + "-wal")
        Files.createSymbolicLink(wal.toPath(), outside.toPath())
        val symlinkError = runCatching {
            SafeModeRecovery.collectRawDatabaseFiles(source)
        }.exceptionOrNull()
        assertTrue("symlink sidecar must be rejected, got $symlinkError", symlinkError is IllegalArgumentException)
        Files.delete(wal.toPath())

        Files.createSymbolicLink(wal.toPath(), File(directory, "missing-wal").toPath())
        val danglingError = runCatching {
            SafeModeRecovery.collectRawDatabaseFiles(source)
        }.exceptionOrNull()
        assertTrue("dangling symlink sidecar must be rejected, got $danglingError", danglingError is IllegalArgumentException)
        val archive = File(directory, "dangling-sidecar.zip")
        val exportError = runCatching {
            SafeModeRecovery.createDatabaseArchive(context, source, archive)
        }.exceptionOrNull()
        assertTrue(exportError is IllegalArgumentException)
        assertFalse(archive.exists())
        Files.delete(wal.toPath())

        val missingTarget = File(directory, "missing-destination.zip")
        val destinationLink = File(directory, "destination-link.zip")
        Files.createSymbolicLink(destinationLink.toPath(), missingTarget.toPath())
        val destinationError = runCatching {
            SafeModeRecovery.createDatabaseArchive(context, source, destinationLink)
        }.exceptionOrNull()
        assertTrue(
            "dangling destination symlink must be rejected, got $destinationError",
            destinationError is IllegalArgumentException,
        )
        assertFalse("symlink target must not be created", missingTarget.exists())
    }

    @Test fun databaseExportFailsForMissingFileWithoutCreatingArchive() {
        val archive = File(directory, "missing-export.zip")
        val error = runCatching {
            SafeModeRecovery.createDatabaseArchive(context, File(directory, "missing-db"), archive)
        }.exceptionOrNull()
        assertTrue("missing database must fail, got $error", error is IllegalArgumentException)
        assertFalse("missing database must not create archive", archive.exists())
    }
}
