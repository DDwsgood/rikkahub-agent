package me.rerere.rikkahub.data.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import org.junit.After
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
            SafeModeRecovery.createDatabaseArchive(context, source, archive)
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
            assertTrue("source WAL must be preserved", File(source.path + "-wal").exists())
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
        val archive = File(directory, "corrupt-sqlite-export.zip")

        SafeModeRecovery.createDatabaseArchive(context, source, archive)

        ZipFile(archive).use { zip ->
            assertEquals(
                "wal-original",
                zip.getInputStream(zip.getEntry(DatabaseBackup.WAL)).use { it.readBytes().decodeToString() },
            )
            assertEquals(
                "shm-original",
                zip.getInputStream(zip.getEntry(DatabaseBackup.SHM)).use { it.readBytes().decodeToString() },
            )
            assertTrue(zip.getEntry(DatabaseBackup.ARCHIVE_DATABASE) != null)
        }
        assertTrue("source files must remain", source.isFile && wal.isFile && shm.isFile)
        assertEquals("wal-original", wal.readText())
        assertEquals("shm-original", shm.readText())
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
