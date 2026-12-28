package me.rerere.rikkahub.data.sync

import android.content.Context
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import io.requery.android.database.DatabaseErrorHandler
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.db.fts.MEMORY_FTS_CREATE_SQL
import me.rerere.rikkahub.data.db.fts.MESSAGE_FTS_CREATE_SQL
import me.rerere.rikkahub.data.db.fts.classifyOnlyFtsCorruption
import me.rerere.rikkahub.data.files.FileFolders
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions

private const val TAG = "DatabaseBackup"

internal object DatabaseBackup {
    const val ARCHIVE_DATABASE = "rikka_hub.db"
    const val WAL = "rikka_hub-wal"
    const val SHM = "rikka_hub-shm"
    const val JOURNAL = "rikka_hub-journal"

    /** Prefix of private temporary directories used while copying a snapshot source. */
    internal const val SNAPSHOT_TEMP_PREFIX = "database-file-snapshot-"

    /** Test seam to simulate a VACUUM INTO failure after the destination has been created. */
    @Volatile
    internal var beforeVacuumIntoForTest: ((File) -> Unit)? = null

    /**
     * Log only: never throw from the error handler (requery's open cleanup only catches
     * SQLiteException) and never let the framework delete the staged copy's main database file.
     * SQLite itself may remove adjacent stale -wal/-shm sidecars when a failed open closes its
     * pager, so only the main file is guaranteed to remain for diagnostics. The subsequent
     * integrity_check or open failure still rejects the backup.
     */
    private val keepFilesOnCorruption = DatabaseErrorHandler { database ->
        Log.e(
            TAG,
            "normalize: corruption reported on staged database; preserving file: " +
                runCatching { database.path }.getOrNull(),
        )
    }

    /** VACUUM INTO includes committed WAL contents in a consistent, standalone snapshot. */
    fun createSnapshot(database: SupportSQLiteDatabase, destination: File) {
        val destinationPath = destination.toPath()
        require(!Files.isSymbolicLink(destinationPath)) {
            "Backup snapshot destination must not be a symbolic link"
        }
        check(!Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
            "Backup snapshot already exists"
        }
        database.execSQL("VACUUM main INTO ?", arrayOf(destination.absolutePath))
    }

    /**
     * Takes a consistent, standalone snapshot directly from the database file without opening
     * Room. Used when Room cannot open the live database (migration failure, downgrade install)
     * and by Safe Mode export. The source main file and every existing `-wal`/`-shm`/`-journal`
     * sidecar (validated with NOFOLLOW so symlinks/dangling links are rejected) are copied
     * byte-for-byte into a unique owner-only app-private temporary directory first, and only
     * that private copy is opened read-only and vacuumed into [destination]. The live source
     * files and source directory are never modified or checkpointed (SQLite WAL opens/shm
     * locking touches only the copy), preserving schema version and committed WAL contents.
     *
     * Copying while a live writer is active is best-effort: no cross-file lock is held across
     * the copy, so SQLite may reject a torn snapshot; callers may fall back to raw file copies.
     * If SQLite cannot open or vacuum the copy (for example because the file is corrupt), both
     * the partial destination and the private temporary copy are removed.
     */
    fun createFileSnapshot(context: Context, databaseFile: File, destination: File) {
        val destinationPath = destination.toPath()
        require(!Files.isSymbolicLink(destinationPath)) {
            "Backup snapshot destination must not be a symbolic link"
        }
        check(!Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
            "Backup snapshot already exists"
        }
        val sourcePath = databaseFile.toPath()
        require(!Files.isSymbolicLink(sourcePath)) {
            "Database file must not be a symbolic link"
        }
        require(Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
            "Database file not found"
        }
        val sourceSidecars = mutableListOf<File>()
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val sidecar = File(databaseFile.path + suffix)
            val sidecarPath = sidecar.toPath()
            if (Files.exists(sidecarPath, LinkOption.NOFOLLOW_LINKS)) {
                require(!Files.isSymbolicLink(sidecarPath)) {
                    "Database sidecar $suffix must not be a symbolic link"
                }
                require(Files.isRegularFile(sidecarPath, LinkOption.NOFOLLOW_LINKS)) {
                    "Database sidecar $suffix must be a regular file"
                }
                sourceSidecars += sidecar
            }
        }
        destination.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) { "Cannot create snapshot directory" }
        }
        val cacheDir = context.cacheDir
        check(cacheDir.isDirectory || cacheDir.mkdirs()) {
            "Cannot create snapshot temporary directory"
        }
        val tempDir = Files.createTempDirectory(cacheDir.toPath(), SNAPSHOT_TEMP_PREFIX).toFile()
        try {
            Files.setPosixFilePermissions(
                tempDir.toPath(),
                PosixFilePermissions.fromString("rwx------"),
            )
            val copiedMain = copySnapshotSourceFile(databaseFile, tempDir)
            for (sidecar in sourceSidecars) {
                copySnapshotSourceFile(sidecar, tempDir)
            }
            val configuration = SQLiteConfiguration.configure(
                context,
                SQLiteDatabaseConfiguration(copiedMain.absolutePath, SQLiteDatabase.OPEN_READONLY)
            )
            SQLiteDatabase.openDatabase(configuration, null) {
                error("Database is corrupt")
            }.use { database ->
                beforeVacuumIntoForTest?.invoke(destination)
                database.execSQL("VACUUM main INTO ?", arrayOf(destination.absolutePath))
            }
            check(Files.isRegularFile(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
                "Backup snapshot was not created"
            }
            check(deleteSnapshotTempDir(tempDir)) {
                "Could not remove snapshot temporary directory"
            }
        } catch (t: Throwable) {
            // Never leave a partial destination or private source copy behind; callers may
            // fall back to a raw file copy.
            try {
                if (Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(destinationPath)
                ) {
                    Files.delete(destinationPath)
                }
                check(!Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
                    "Could not remove partial snapshot"
                }
            } catch (cleanup: Throwable) {
                t.addSuppressed(cleanup)
            }
            if (!deleteSnapshotTempDir(tempDir)) {
                t.addSuppressed(IOException("Could not remove snapshot temporary directory"))
            }
            throw t
        }
    }

    private fun copySnapshotSourceFile(source: File, tempDir: File): File {
        val copied = File(tempDir, source.name)
        RecoveryFileOps.copyFileNoFollow(source, copied)
        return copied
    }

    private fun deleteSnapshotTempDir(tempDir: File): Boolean =
        RecoveryFileOps.deleteRecursivelyNoFollow(tempDir) &&
            !Files.exists(tempDir.toPath(), LinkOption.NOFOLLOW_LINKS)

    /** Only opens the staged copy. The caller must place its matching WAL beside it first. */
    fun normalize(context: Context, databaseFile: File) {
        require(databaseFile.isFile && databaseFile.length() > 0) { "Backup database is missing or empty" }
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(databaseFile.absolutePath, SQLiteDatabase.OPEN_READWRITE)
        )
        SQLiteDatabase.openDatabase(configuration, null, keepFilesOnCorruption).use { database ->
            checkpoint(database)
            val problems = readIntegrityProblems(database)
            when {
                problems == listOf("ok") -> Unit
                classifyOnlyFtsCorruption(problems) != null -> {
                    // Main data is intact; only the derived FTS inverted index is damaged.
                    // Reset both virtual tables (xDestroy drops their shadow tables) so the
                    // staged copy passes validation; the post-restore rebuild repopulates them.
                    try {
                        database.beginTransaction()
                        try {
                            database.execSQL("DROP TABLE IF EXISTS message_fts")
                            database.execSQL("DROP TABLE IF EXISTS memory_fts")
                            database.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
                            database.execSQL(MEMORY_FTS_CREATE_SQL.trimIndent())
                            database.setTransactionSuccessful()
                        } finally {
                            database.endTransaction()
                        }
                    } catch (e: Exception) {
                        throw IllegalStateException("Backup database FTS reset failed", e)
                    }
                    check(readIntegrityProblems(database) == listOf("ok")) {
                        "Backup database failed its integrity check after FTS reset"
                    }
                    // Flush the reset DDL so removeSidecars can delete the empty WAL.
                    checkpoint(database)
                }
                else -> error("Backup database failed its integrity check: ${problems.take(5)}")
            }
        }
        removeSidecars(databaseFile)
    }

    private fun readIntegrityProblems(database: SQLiteDatabase): List<String> =
        database.query("PRAGMA integrity_check(1000)").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    fun checkpoint(database: SupportSQLiteDatabase) {
        database.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            check(cursor.moveToFirst() && cursor.getInt(0) == 0) {
                "Could not checkpoint the backup database"
            }
        }
    }

    /**
     * P1-14: Rebases persisted `task_artifacts.uri_or_path` entries from an old device's
     * `/.../files/task_artifacts/<taskId>/<file>` path to the restoring device's `filesDir`.
     */
    fun rebaseRestoredTaskArtifactPaths(database: SupportSQLiteDatabase, filesDir: File): Int {
        val hasTable = database.query(
            "SELECT name FROM sqlite_master WHERE type='table' AND name='task_artifacts'"
        ).use { it.moveToFirst() }
        if (!hasTable) return 0

        val updates = mutableListOf<Pair<String, String>>()
        database.query(
            "SELECT id, uri_or_path FROM task_artifacts WHERE uri_or_path IS NOT NULL AND uri_or_path != ''"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0) ?: continue
                val raw = cursor.getString(1) ?: continue
                val rebased = rebaseArtifactUriOrPath(raw, filesDir)
                if (rebased != null && rebased != raw) {
                    updates += id to rebased
                }
            }
        }
        updates.forEach { (id, rebased) ->
            database.execSQL("UPDATE task_artifacts SET uri_or_path = ? WHERE id = ?", arrayOf(rebased, id))
        }
        return updates.size
    }

    internal fun rebaseArtifactUriOrPath(raw: String?, filesDir: File): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return raw
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        val normalized = if (trimmed.startsWith("file:", ignoreCase = true)) {
            runCatching { File(java.net.URI(trimmed)).path }.getOrDefault(
                trimmed.removePrefix("file://").removePrefix("file:")
            )
        } else {
            trimmed
        }.replace('\\', '/')
        val marker = "/${FileFolders.TASK_ARTIFACTS}/"
        val idx = normalized.indexOf(marker)
        if (idx < 0) return trimmed
        val relative = normalized.substring(idx + marker.length)
        val root = File(filesDir, FileFolders.TASK_ARTIFACTS)
        val target = runCatching { PendingRestore.resolveInside(root, relative) }.getOrNull() ?: return trimmed
        return target.path
    }

    fun removeSidecars(databaseFile: File) {
        // All connections must be closed and committed WAL data checkpointed before removal.
        check(File(databaseFile.path + "-wal").length() == 0L) { "Backup WAL was not fully checkpointed" }
        for (suffix in listOf("-wal", "-shm")) {
            val sidecar = File(databaseFile.path + suffix)
            check(!sidecar.exists() || sidecar.delete()) { "Could not remove staged database sidecar" }
        }
    }
}
