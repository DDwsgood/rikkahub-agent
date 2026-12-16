package me.rerere.rikkahub.data.sync

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabase
import io.requery.android.database.sqlite.SQLiteDatabaseConfiguration
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import me.rerere.rikkahub.data.files.FileFolders
import java.io.File

internal object DatabaseBackup {
    const val ARCHIVE_DATABASE = "rikka_hub.db"
    const val WAL = "rikka_hub-wal"
    const val SHM = "rikka_hub-shm"

    /** VACUUM INTO includes committed WAL contents in a consistent, standalone snapshot. */
    fun createSnapshot(database: SupportSQLiteDatabase, destination: File) {
        check(!destination.exists()) { "Backup snapshot already exists" }
        database.execSQL("VACUUM main INTO ?", arrayOf(destination.absolutePath))
    }

    /** Only opens the staged copy. The caller must place its matching WAL beside it first. */
    fun normalize(context: Context, databaseFile: File) {
        require(databaseFile.isFile && databaseFile.length() > 0) { "Backup database is missing or empty" }
        val configuration = SQLiteConfiguration.configure(
            context,
            SQLiteDatabaseConfiguration(databaseFile.absolutePath, SQLiteDatabase.OPEN_READWRITE)
        )
        SQLiteDatabase.openDatabase(configuration, null) {
            error("Backup database is corrupt")
        }.use { database ->
            checkpoint(database)
            database.query("PRAGMA integrity_check").use { cursor ->
                check(cursor.moveToFirst() && cursor.getString(0) == "ok" && !cursor.moveToNext()) {
                    "Backup database failed its integrity check"
                }
            }
        }
        removeSidecars(databaseFile)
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
