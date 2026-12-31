package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// Keep this distinct from upstream usage_record: its columns and historical scope differ.
internal val USAGE_V37_SQL = listOf(
    "CREATE TABLE IF NOT EXISTS `bot_usage_record` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
        "`created_at` INTEGER NOT NULL, `source` TEXT NOT NULL, `channel` TEXT NOT NULL, " +
        "`model_id` TEXT NOT NULL, `model_name` TEXT NOT NULL, `task_id` TEXT, `run_id` TEXT, " +
        "`prompt_tokens` INTEGER, `completion_tokens` INTEGER, `cached_tokens` INTEGER)",
    "CREATE INDEX IF NOT EXISTS `index_bot_usage_record_created_at` ON `bot_usage_record` (`created_at`)",
    "CREATE INDEX IF NOT EXISTS `index_bot_usage_record_task_id` ON `bot_usage_record` (`task_id`)",
)

val Migration_36_37 = object : Migration(36, 37) {
    override fun migrate(db: SupportSQLiteDatabase) = USAGE_V37_SQL.forEach(db::execSQL)
}
