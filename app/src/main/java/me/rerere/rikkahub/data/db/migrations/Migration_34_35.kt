package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val TAG = "Migration_34_35"

internal const val TASK_ARTIFACTS_V35_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `task_artifacts` (`id` TEXT NOT NULL, `task_conversation_id` TEXT NOT NULL, `type` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT NOT NULL, `uri_or_path` TEXT, `content` TEXT, `mime_type` TEXT, `created_at_ms` INTEGER NOT NULL, `expose_to_parent` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`), FOREIGN KEY(`task_conversation_id`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

internal const val TASK_ARTIFACTS_V35_EXPOSE_COLUMN_SQL =
    "ALTER TABLE `task_artifacts` ADD COLUMN `expose_to_parent` INTEGER NOT NULL DEFAULT 0"

/**
 * v34 -> v35:
 *  - Adds `task_artifacts.expose_to_parent` so workers can explicitly opt readable text artifacts
 *    into direct inclusion inside task completion reports sent to the Main Bot.
 *
 * Idempotent so restored/reconciled databases never collide on duplicate columns.
 */
val Migration_34_35 = object : Migration(34, 35) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 34 to 35")
        db.beginTransaction()
        try {
            val hasColumn = db.query("PRAGMA table_info(`task_artifacts`)").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                var found = false
                if (nameIdx >= 0) {
                    while (!found && cursor.moveToNext()) {
                        found = cursor.getString(nameIdx) == "expose_to_parent"
                    }
                }
                found
            }
            if (!hasColumn) {
                db.execSQL(TASK_ARTIFACTS_V35_EXPOSE_COLUMN_SQL)
            }
            db.setTransactionSuccessful()
            Log.i(TAG, "migrate: migrate from 34 to 35 success")
        } finally {
            db.endTransaction()
        }
    }
}
