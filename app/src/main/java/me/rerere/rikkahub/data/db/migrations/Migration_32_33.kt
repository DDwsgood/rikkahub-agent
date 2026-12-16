package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val TAG = "Migration_32_33"

/**
 * v32 -> v33: Bot Architecture migration.
 * - Creates `task_sessions` table linking conversations to isolated task runs, capability packs,
 *   model tiers, and suspend/escalation payloads.
 * - Creates `task_artifacts` table storing structured deliverables referenced via `<artifact id="..." />`.
 * - Adds categorized L1 memory columns to `MemoryEntity` (`category`, `pinned`, `updated_at_ms`, `source_task_id`).
 * - Adds Epoch MicroCompact watermark + Tier 2 Shadow Compaction columns to `conversation_compaction`.
 *
 * Written idempotently so restored/reconciled databases can safely run through it without collisions.
 */
val Migration_32_33 = object : Migration(32, 33) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 32 to 33")
        db.beginTransaction()
        try {
            if (!hasTable33(db, "task_sessions")) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `task_sessions` (" +
                        "`conversation_id` TEXT NOT NULL, " +
                        "`parent_conversation_id` TEXT, " +
                        "`agent_run_id` TEXT, " +
                        "`session_kind` TEXT NOT NULL DEFAULT 'task', " +
                        "`trigger_source` TEXT NOT NULL DEFAULT 'user_dispatch', " +
                        "`title` TEXT NOT NULL DEFAULT '', " +
                        "`model_tier` TEXT NOT NULL DEFAULT 'balanced', " +
                        "`resolved_model_id` TEXT, " +
                        "`granted_packs_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`presentation_mode` TEXT NOT NULL DEFAULT 'internal_report', " +
                        "`status` TEXT NOT NULL DEFAULT 'queued', " +
                        "`pending_request_json` TEXT, " +
                        "`summary` TEXT, " +
                        "`workspace_cwd` TEXT, " +
                        "`trip_count` INTEGER NOT NULL DEFAULT 0, " +
                        "`max_trips` INTEGER NOT NULL DEFAULT 15, " +
                        "`tokens_in` INTEGER NOT NULL DEFAULT 0, " +
                        "`tokens_out` INTEGER NOT NULL DEFAULT 0, " +
                        "`created_at_ms` INTEGER NOT NULL, " +
                        "`updated_at_ms` INTEGER NOT NULL, " +
                        "`finished_at_ms` INTEGER, " +
                        "PRIMARY KEY(`conversation_id`))"
                )
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_sessions_session_kind_updated_at_ms` ON `task_sessions` (`session_kind`, `updated_at_ms`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_sessions_status_updated_at_ms` ON `task_sessions` (`status`, `updated_at_ms`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_sessions_parent_conversation_id` ON `task_sessions` (`parent_conversation_id`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_sessions_agent_run_id` ON `task_sessions` (`agent_run_id`)")

            if (!hasTable33(db, "task_artifacts")) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `task_artifacts` (" +
                        "`id` TEXT NOT NULL, " +
                        "`task_conversation_id` TEXT NOT NULL, " +
                        "`type` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`description` TEXT NOT NULL, " +
                        "`uri_or_path` TEXT, " +
                        "`content` TEXT, " +
                        "`mime_type` TEXT, " +
                        "`created_at_ms` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_artifacts_task_conversation_id_created_at_ms` ON `task_artifacts` (`task_conversation_id`, `created_at_ms`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_task_artifacts_created_at_ms` ON `task_artifacts` (`created_at_ms`)")

            if (!hasColumn33(db, "MemoryEntity", "category")) {
                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `category` TEXT NOT NULL DEFAULT 'preferences'")
            }
            if (!hasColumn33(db, "MemoryEntity", "pinned")) {
                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `pinned` INTEGER NOT NULL DEFAULT 0")
            }
            if (!hasColumn33(db, "MemoryEntity", "updated_at_ms")) {
                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `updated_at_ms` INTEGER NOT NULL DEFAULT 0")
            }
            if (!hasColumn33(db, "MemoryEntity", "source_task_id")) {
                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `source_task_id` TEXT")
            }

            if (!hasColumn33(db, "conversation_compaction", "micro_compact_watermark_node_id")) {
                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `micro_compact_watermark_node_id` TEXT")
            }
            if (!hasColumn33(db, "conversation_compaction", "pending_summary")) {
                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_summary` TEXT")
            }
            if (!hasColumn33(db, "conversation_compaction", "pending_source_end_node_id")) {
                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_source_end_node_id` TEXT")
            }
            if (!hasColumn33(db, "conversation_compaction", "pending_tail_start_node_id")) {
                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_tail_start_node_id` TEXT")
            }
            if (!hasColumn33(db, "conversation_compaction", "pending_source_token_estimate")) {
                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_source_token_estimate` INTEGER NOT NULL DEFAULT 0")
            }

            db.setTransactionSuccessful()
            Log.i(TAG, "migrate: migrate from 32 to 33 success")
        } finally {
            db.endTransaction()
        }
    }
}

private fun hasColumn33(db: SupportSQLiteDatabase, table: String, column: String): Boolean =
    db.query("PRAGMA table_info(`$table`)").use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        var found = false
        if (nameIndex >= 0) {
            while (!found && cursor.moveToNext()) {
                found = cursor.getString(nameIndex) == column
            }
        }
        found
    }

private fun hasTable33(db: SupportSQLiteDatabase, table: String): Boolean =
    db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table)).use {
        it.moveToFirst()
    }
