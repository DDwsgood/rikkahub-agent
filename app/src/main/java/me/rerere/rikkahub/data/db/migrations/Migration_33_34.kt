package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val TAG = "Migration_33_34"

/**
 * v33 -> v34:
 *  - Persists one-time per-task capability exceptions (`task_sessions.one_time_packs_json`).
 *  - Adds foreign-key cascades for favorites / telegram_chats / task_sessions / task_artifacts /
 *    workflow_runs / scheduled_job_runs, cleaning orphan rows before the SQLite table rebuild.
 *  - Adds missing lookup indices (ConversationEntity.folder_id, GenMediaEntity.create_at,
 *    favorites.conversation_id, telegram_chats.conversationId, workflow_runs.workflowId,
 *    scheduled_job_runs.jobId) and agent_runs.heartbeat_at_ms.
 *
 * Idempotent so restored/reconciled databases can run through it without collisions.
 */
val Migration_33_34 = object : Migration(33, 34) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 33 to 34")
        db.beginTransaction()
        try {
            applyV34Schema(SupportSchema34Db(db))
            db.setTransactionSuccessful()
            Log.i(TAG, "migrate: migrate from 33 to 34 success")
        } finally {
            db.endTransaction()
        }
    }
}

private class SupportSchema34Db(private val db: SupportSQLiteDatabase) : Schema34Db {
    override fun execSQL(sql: String) = db.execSQL(sql)

    override fun hasTable(table: String): Boolean = db.query(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
        arrayOf(table),
    ).use { it.moveToFirst() }

    override fun hasColumn(table: String, column: String): Boolean = db.query(
        "PRAGMA table_info(`$table`)",
    ).use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        var found = false
        if (nameIndex >= 0) {
            while (!found && cursor.moveToNext()) {
                found = cursor.getString(nameIndex) == column
            }
        }
        found
    }

    override fun hasCascadeForeignKey(table: String, childColumn: String, parentTable: String): Boolean =
        db.query("PRAGMA foreign_key_list(`$table`)").use { cursor ->
            val parentIdx = cursor.getColumnIndex("table")
            val fromIdx = cursor.getColumnIndex("from")
            val onDeleteIdx = cursor.getColumnIndex("on_delete")
            var found = false
            if (parentIdx >= 0 && fromIdx >= 0 && onDeleteIdx >= 0) {
                while (!found && cursor.moveToNext()) {
                    found = cursor.getString(parentIdx) == parentTable &&
                        cursor.getString(fromIdx) == childColumn &&
                        cursor.getString(onDeleteIdx).equals("CASCADE", ignoreCase = true)
                }
            }
            found
        }
}
