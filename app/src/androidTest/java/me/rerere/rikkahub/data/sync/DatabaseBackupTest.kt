package me.rerere.rikkahub.data.sync

import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.fts.MESSAGE_FTS_CREATE_SQL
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
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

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

    private fun snapshotTempDirs(): Set<String> =
        context.cacheDir.listFiles().orEmpty()
            .filter { it.name.startsWith(DatabaseBackup.SNAPSHOT_TEMP_PREFIX) }
            .map { it.name }
            .toSet()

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
            val wal = File(source.path + "-wal")
            val shm = File(source.path + "-shm")
            assertTrue(wal.length() > 0)
            val sourceFiles = listOfNotNull(source, wal.takeIf { it.isFile }, shm.takeIf { it.isFile })
            val fixedTime = 1_700_000_000_000L
            sourceFiles.forEach { it.setLastModified(fixedTime) }
            val beforeBytes = sourceFiles.associateWith { it.readBytes() }
            val beforeMtimes = sourceFiles.associateWith { it.lastModified() }
            val beforeFileKeys = sourceFiles.associateWith { file ->
                Files.readAttributes(
                    file.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).fileKey()
            }
            val tempBefore = snapshotTempDirs()
            DatabaseBackup.createFileSnapshot(context, source, snapshot)
            assertEquals(
                "snapshot must not leave private temporary directories",
                tempBefore,
                snapshotTempDirs(),
            )
            assertFalse("snapshot must be standalone without WAL", File(snapshot.path + "-wal").exists())
            assertFalse("snapshot must be standalone without SHM", File(snapshot.path + "-shm").exists())
            assertTrue("source WAL must be preserved", wal.exists())
            for (file in sourceFiles) {
                assertArrayEquals(
                    "snapshot must not modify ${file.name}",
                    beforeBytes.getValue(file),
                    file.readBytes(),
                )
                assertEquals(
                    "snapshot must not touch mtime of ${file.name}",
                    beforeMtimes.getValue(file),
                    file.lastModified(),
                )
                val beforeKey = beforeFileKeys.getValue(file)
                if (beforeKey != null) {
                    val afterKey = Files.readAttributes(
                        file.toPath(),
                        BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    ).fileKey()
                    assertEquals(
                        "snapshot must not replace source inode ${file.name}",
                        beforeKey,
                        afterKey,
                    )
                }
            }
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
            assertEquals(
                "normalize must not leave private temporary directories",
                tempBefore,
                snapshotTempDirs(),
            )
        }
    }

    @Test fun fileSnapshotRejectsExistingDestinationDanglingSymlinkAndSidecarSymlink() {
        val source = File(directory, "reject-source")
        open(source).use { db ->
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, text TEXT)")
        }
        val existing = File(directory, "existing-destination").apply { writeText("keep") }
        val existingError = runCatching {
            DatabaseBackup.createFileSnapshot(context, source, existing)
        }.exceptionOrNull()
        assertTrue("existing destination must be rejected, got $existingError", existingError != null)
        assertEquals("existing destination must not be deleted", "keep", existing.readText())

        val missingTarget = File(directory, "missing-symlink-target")
        val destinationLink = File(directory, "destination-symlink")
        try {
            java.nio.file.Files.createSymbolicLink(destinationLink.toPath(), missingTarget.toPath())
        } catch (_: Exception) {
            return
        }
        val linkError = runCatching {
            DatabaseBackup.createFileSnapshot(context, source, destinationLink)
        }.exceptionOrNull()
        assertTrue("dangling destination symlink must be rejected, got $linkError", linkError != null)
        assertFalse("symlink target must not be created", missingTarget.exists())

        // A sidecar symlink next to the source must be rejected before SQLite opens it.
        val outside = File(directory, "outside-sidecar").apply { writeText("outside") }
        val sourceWal = File(source.path + "-wal")
        java.nio.file.Files.createSymbolicLink(sourceWal.toPath(), outside.toPath())
        val tempBefore = snapshotTempDirs()
        val sidecarError = runCatching {
            DatabaseBackup.createFileSnapshot(context, source, File(directory, "sidecar-snapshot"))
        }.exceptionOrNull()
        assertTrue("sidecar symlink must be rejected, got $sidecarError", sidecarError is IllegalArgumentException)
        assertEquals("outside sidecar target must stay unchanged", "outside", outside.readText())
        assertEquals(
            "rejected sidecar symlink must not leave private temporary dirs",
            tempBefore,
            snapshotTempDirs(),
        )

        // A dangling -wal symlink next to the source is also present under NOFOLLOW and rejected.
        java.nio.file.Files.delete(sourceWal.toPath())
        java.nio.file.Files.createSymbolicLink(
            sourceWal.toPath(),
            File(directory, "missing-wal-target").toPath(),
        )
        val danglingWalError = runCatching {
            DatabaseBackup.createFileSnapshot(context, source, File(directory, "dangling-wal-snapshot"))
        }.exceptionOrNull()
        assertTrue(
            "dangling sidecar symlink must be rejected, got $danglingWalError",
            danglingWalError is IllegalArgumentException,
        )
        assertFalse(
            "dangling sidecar symlink must not create destination",
            File(directory, "dangling-wal-snapshot").exists(),
        )
        assertFalse(
            "dangling symlink target must not be created",
            File(directory, "missing-wal-target").exists(),
        )
        java.nio.file.Files.delete(sourceWal.toPath())

        // Every sidecar suffix must reject a dangling symlink without creating the link target.
        for (suffix in listOf("-shm", "-journal")) {
            val link = File(source.path + suffix)
            val missing = File(directory, "missing${suffix}-target")
            // requery SQLite can leave a real rollback journal after open(); replace it with the
            // dangling symlink this case is testing.
            java.nio.file.Files.deleteIfExists(link.toPath())
            java.nio.file.Files.createSymbolicLink(link.toPath(), missing.toPath())
            val destination = File(directory, "dangling${suffix}-snapshot")
            val danglingError = runCatching {
                DatabaseBackup.createFileSnapshot(context, source, destination)
            }.exceptionOrNull()
            assertTrue(
                "dangling $suffix sidecar must be rejected, got $danglingError",
                danglingError is IllegalArgumentException,
            )
            assertFalse("dangling $suffix sidecar must not create destination", destination.exists())
            assertFalse("dangling $suffix symlink target must not be created", missing.exists())
            java.nio.file.Files.delete(link.toPath())
        }
        assertEquals(
            "sidecar rejections must not leave private temporary dirs",
            tempBefore,
            snapshotTempDirs(),
        )
    }

    @Test fun fileSnapshotCleansPartialDestinationAfterVacuumFailure() {
        val source = File(directory, "partial-source")
        open(source).use { db ->
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, text TEXT)")
        }
        val destination = File(directory, "partial-destination")
        val tempBefore = snapshotTempDirs()
        DatabaseBackup.beforeVacuumIntoForTest = { target ->
            target.writeText("partial snapshot bytes")
            throw java.io.IOException("injected vacuum failure")
        }
        try {
            val error = runCatching {
                DatabaseBackup.createFileSnapshot(context, source, destination)
            }.exceptionOrNull()
            assertTrue("expected IOException, got $error", error is java.io.IOException)
            assertFalse(
                "failed VACUUM INTO must remove the partial destination",
                destination.exists(),
            )
            assertEquals(
                "failed VACUUM INTO must remove private temporary dirs",
                tempBefore,
                snapshotTempDirs(),
            )
        } finally {
            DatabaseBackup.beforeVacuumIntoForTest = null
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
        val tempBefore = snapshotTempDirs()
        val corruptError = runCatching {
            DatabaseBackup.createFileSnapshot(context, corrupt, corruptDestination)
        }.exceptionOrNull()
        assertTrue("corrupt database must fail, got $corruptError", corruptError != null)
        assertFalse("failed snapshot must remove partial destination", corruptDestination.exists())
        assertEquals("corrupt source must be preserved", "not a SQLite database", corrupt.readText())
        assertEquals(
            "failed snapshot must remove private temporary dirs",
            tempBefore,
            snapshotTempDirs(),
        )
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
