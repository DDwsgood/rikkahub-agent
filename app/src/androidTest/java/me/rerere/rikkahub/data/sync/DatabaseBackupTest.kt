package me.rerere.rikkahub.data.sync

import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.fts.MESSAGE_FTS_CREATE_SQL
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class DatabaseBackupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File

    @Before fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "database-backup-test-").toFile()
    }

    @After fun tearDown() {
        directory.deleteRecursively()
    }

    private fun open(file: File): SQLiteDatabase = SQLiteDatabase.openDatabase(
        SQLiteConfiguration.configure(context, SQLiteDatabaseConfiguration(file.path, SQLiteDatabase.CREATE_IF_NECESSARY)),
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

    @Test fun legacyWalIsMergedWithoutShmAndWithoutChangingOriginalArchiveFiles() {
        val source = File(directory, "source")
        val staged = File(directory, "rikka_hub")
        createWalDatabase(source).use {
            source.copyTo(staged)
            File(source.path + "-wal").copyTo(File(staged.path + "-wal"))
        }
        DatabaseBackup.normalize(context, staged)
        assertFalse(File(staged.path + "-wal").exists())
        assertFalse(File(staged.path + "-shm").exists())
        open(staged).use {
            assertEquals("committed only in WAL", it.stringForQuery("SELECT text FROM messages", null))
        }
    }

    @Test fun snapshotContainsWalCommitsAndFtsTablesAndNeedsNoSidecars() {
        val source = File(directory, "source")
        val snapshot = File(directory, "snapshot")
        createWalDatabase(source).use {
            it.execSQL("CREATE VIRTUAL TABLE search USING fts5(text, tokenize='simple')")
            it.execSQL("INSERT INTO search(text) VALUES ('hello backup')")
            DatabaseBackup.createSnapshot(it, snapshot)
            // Subsequent writes must not appear in the already-created snapshot.
            it.execSQL("INSERT INTO messages(text) VALUES ('after snapshot')")
        }
        assertFalse(File(snapshot.path + "-wal").exists())
        assertFalse(File(snapshot.path + "-shm").exists())
        DatabaseBackup.normalize(context, snapshot)
        open(snapshot).use {
            assertEquals(1L, it.longForQuery("SELECT count(*) FROM messages", null))
            assertEquals(1L, it.longForQuery("SELECT count(*) FROM search WHERE search MATCH 'hello'", null))
        }
    }

    @Test fun corruptDatabaseIsRejected() {
        val file = File(directory, "invalid")
        file.writeText("not a SQLite database")
        File(file.path + "-wal").writeText("dummy wal")
        val failure = try {
            DatabaseBackup.normalize(context, file)
            throw AssertionError("Corrupt backup must not be published")
        } catch (e: SQLiteException) {
            e
        }
        assertTrue(
            "Corrupt backup must be rejected as not a database, got: ${failure.message}",
            failure.message.orEmpty().contains("not a database", ignoreCase = true),
        )
        // The main file is the preserved diagnostic evidence. SQLite may remove adjacent
        // stale -wal/-shm sidecars when the failed open closes its pager, so those are not
        // asserted here (the dummy WAL is intentionally present to reproduce that case).
        assertTrue("Corrupt backup main file must be preserved for diagnostics", file.isFile)
        assertEquals("not a SQLite database", file.readText())
    }

    @Test fun mixedOrdinaryIndexAndFtsCorruptionBackupIsRejected() {
        val file = File(directory, "mixed-corrupt")
        val db = open(file)
        val pageSize = db.query("PRAGMA page_size").use { c -> assertTrue(c.moveToFirst()); c.getInt(0) }
        db.execSQL("CREATE TABLE probe (id INTEGER PRIMARY KEY, value TEXT)")
        db.execSQL("CREATE INDEX idx_probe_value ON probe(value)")
        db.execSQL("INSERT INTO probe(id, value) VALUES (1, 'probe_value_aaaa')")
        val rootPage = db.query(
            "SELECT rootpage FROM sqlite_master WHERE type='index' AND name='idx_probe_value'"
        ).use { c -> assertTrue(c.moveToFirst()); c.getInt(0) }
        db.execSQL("CREATE VIRTUAL TABLE message_fts USING fts5(text)")
        db.execSQL("INSERT INTO message_fts(text) VALUES ('mixed corrupt')")
        db.execSQL("DELETE FROM message_fts_data WHERE id > 10")
        db.query("PRAGMA quick_check").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.getString(0).contains("malformed inverted index for FTS5 table main.message_fts"))
        }
        db.close()

        val bytes = file.readBytes()
        val pageStart = (rootPage - 1) * pageSize
        val pageEnd = minOf(bytes.size, pageStart + pageSize)
        val needle = "probe_value_aaaa"
        val pageText = String(bytes, pageStart, pageEnd - pageStart, Charsets.ISO_8859_1)
        val inPage = pageText.indexOf(needle)
        assertTrue("probe index key must be in its leaf page", inPage >= 0)
        bytes[pageStart + inPage + needle.length - 1] = 'b'.code.toByte()
        file.writeBytes(bytes)

        val failure = try {
            DatabaseBackup.normalize(context, file)
            throw AssertionError("Mixed FTS + index corruption backup must be rejected")
        } catch (e: IllegalStateException) {
            e
        }
        val failureMessage = failure.message.orEmpty()
        assertTrue(
            "Expected integrity-check rejection, got: $failureMessage",
            failureMessage.startsWith("Backup database failed its integrity check:"),
        )
        assertTrue(
            "Expected FTS corruption in rejection reason: $failureMessage",
            failureMessage.contains("malformed inverted index for FTS5 table main.message_fts"),
        )
        assertTrue(
            "Expected ordinary index corruption in rejection reason: $failureMessage",
            failureMessage.contains("missing from index idx_probe_value"),
        )
        assertTrue("Rejected backup file must be preserved", file.isFile)
        assertTrue("Rejected backup bytes must be preserved", file.readBytes().contentEquals(bytes))
    }

    @Test fun ftsOnlyCorruptBackupWithWalIsAcceptedAndReset() {
        val source = File(directory, "source-fts-wal")
        val staged = File(directory, "staged-fts-wal")
        val db = open(source)
        try {
            db.enableWriteAheadLogging()
            db.query("PRAGMA wal_autocheckpoint=0").use { assertTrue(it.moveToFirst()) }
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, text TEXT)")
            db.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
            db.execSQL("INSERT INTO messages(text) VALUES ('keep authoritative wal row')")
            db.execSQL(
                "INSERT INTO message_fts(text, node_id, message_id, conversation_id, title, update_at) " +
                    "VALUES ('repairable wal row', 'n1', 'm1', 'c1', 'title', '1')"
            )
            db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { assertTrue(it.moveToFirst()) }
            // Corrupt the derived inverted index in WAL only (autocheckpoint disabled).
            db.execSQL("DELETE FROM message_fts_data WHERE id > 10")
            assertTrue(File(source.path + "-wal").length() > 0)
            source.copyTo(staged, overwrite = true)
            File(source.path + "-wal").copyTo(File(staged.path + "-wal"), overwrite = true)
        } finally {
            db.close()
        }

        DatabaseBackup.normalize(context, staged)
        assertFalse(File(staged.path + "-wal").exists())
        assertFalse(File(staged.path + "-shm").exists())
        open(staged).use { normalized ->
            normalized.query("PRAGMA integrity_check(1000)").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("ok", cursor.getString(0))
                assertFalse(cursor.moveToNext())
            }
            assertEquals(1L, normalized.longForQuery("SELECT count(*) FROM messages", null))
            assertEquals(0L, normalized.longForQuery("SELECT count(*) FROM message_fts", null))
        }
    }

    @Test fun fileSnapshotReadsUncheckpointedWalPreservesVersionAndNormalizes() {
        val source = File(directory, "live-wal")
        val snapshot = File(directory, "file-snapshot")
        createWalDatabase(source).use { db ->
            db.version = 7
            assertTrue(File(source.path + "-wal").length() > 0)
            DatabaseBackup.createFileSnapshot(context, source, snapshot)
            assertFalse("snapshot must be standalone without WAL", File(snapshot.path + "-wal").exists())
            assertFalse("snapshot must be standalone without SHM", File(snapshot.path + "-shm").exists())
            assertTrue("source WAL must be preserved", File(source.path + "-wal").exists())
            SQLiteDatabase.openDatabase(
                SQLiteConfiguration.configure(
                    context,
                    SQLiteDatabaseConfiguration(snapshot.path, SQLiteDatabase.OPEN_READONLY),
                ),
                null,
                null,
            ).use { copy ->
                assertEquals(7, copy.version)
                assertEquals("committed only in WAL", copy.stringForQuery("SELECT text FROM messages", null))
            }
            DatabaseBackup.normalize(context, snapshot)
        }
    }

    @Test fun fileSnapshotRejectsMissingAndCorruptDatabaseWithoutLeavingPartialFile() {
        val missing = File(directory, "missing-db")
        val missingDestination = File(directory, "missing-snapshot")
        val missingError = runCatching {
            DatabaseBackup.createFileSnapshot(context, missing, missingDestination)
        }.exceptionOrNull()
        assertTrue("missing database must fail, got $missingError", missingError is IllegalArgumentException)
        assertFalse("missing source must not create destination", missingDestination.exists())

        val corrupt = File(directory, "corrupt-db").apply { writeText("not a SQLite database") }
        val corruptDestination = File(directory, "corrupt-snapshot")
        val corruptError = runCatching {
            DatabaseBackup.createFileSnapshot(context, corrupt, corruptDestination)
        }.exceptionOrNull()
        assertTrue("corrupt database must fail, got $corruptError", corruptError != null)
        assertFalse("failed snapshot must remove partial destination", corruptDestination.exists())
        assertEquals("corrupt source must be preserved", "not a SQLite database", corrupt.readText())
    }

    @Test fun ftsOnlyCorruptBackupIsAcceptedAndReset() {
        val file = File(directory, "fts-corrupt")
        open(file).use { db ->
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, text TEXT)")
            db.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
            db.execSQL("INSERT INTO messages(text) VALUES ('keep authoritative row')")
            db.execSQL(
                "INSERT INTO message_fts(text, node_id, message_id, conversation_id, title, update_at) " +
                    "VALUES ('repairable index row', 'n1', 'm1', 'c1', 'title', '1')"
            )
            // Corrupt only the derived FTS5 inverted index.
            db.execSQL("DELETE FROM message_fts_data WHERE id > 10")
            db.query("PRAGMA quick_check").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue(
                    cursor.getString(0).contains("malformed inverted index for FTS5 table main.message_fts")
                )
            }
        }
        DatabaseBackup.normalize(context, file)
        assertTrue("Accepted FTS-corrupt backup must still exist", file.isFile)
        open(file).use { db ->
            db.query("PRAGMA integrity_check").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("ok", cursor.getString(0))
                assertFalse(cursor.moveToNext())
            }
            // Main data survives; the damaged derived table was recreated empty for the
            // post-restore full rebuild to repopulate.
            assertEquals(1L, db.longForQuery("SELECT count(*) FROM messages", null))
            assertEquals(0L, db.longForQuery("SELECT count(*) FROM message_fts", null))
        }
    }
}
