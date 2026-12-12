package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val TAG = "Migration_x_32"

/**
 * The fork and upstream both shipped v29 and v30, but with DIFFERENT schemas:
 *  - fork v30  = fork v29 + `workspaces.sdcard_mode`
 *  - upstream v31 = `conversation_compaction` table + `ConversationEntity.chat_model_id`
 *                   + `workspaces.shell_compatibility_mode`
 *
 * One exported schema per version number therefore cannot describe both lines, so every step
 * up to v32 is hand-written and idempotent instead of being an AutoMigration. The three
 * entry points below share [ensureV32Schema], which probes before adding each piece. That
 * also covers a file restored from a backup of the *other* line, or stamped by
 * [me.rerere.rikkahub.data.db.ImportedDatabaseReconciler], which may already carry some of
 * the additions. The DDL is byte-identical to what Room generates for the v32 entities
 * (app/schemas/.../32.json), so the post-migration schema validation passes.
 */
val Migration_29_32 = object : Migration(29, 32) {
    override fun migrate(db: SupportSQLiteDatabase) = ensureV32Schema(db, 29)
}

val Migration_30_32 = object : Migration(30, 32) {
    override fun migrate(db: SupportSQLiteDatabase) = ensureV32Schema(db, 30)
}

val Migration_31_32 = object : Migration(31, 32) {
    override fun migrate(db: SupportSQLiteDatabase) = ensureV32Schema(db, 31)
}

private fun ensureV32Schema(db: SupportSQLiteDatabase, from: Int) {
    Log.i(TAG, "migrate: start migrate from $from to 32")
    db.beginTransaction()
    try {
        // Upstream 29–31 never ran the fork's 28→29 precision backfill.
        if (!hasColumn(db, "scheduled_jobs", "schedulePrecision")) {
            db.execSQL("ALTER TABLE `scheduled_jobs` ADD COLUMN `schedulePrecision` TEXT NOT NULL DEFAULT 'flexible'")
        }
        if (!hasColumn(db, "ConversationEntity", "chat_model_id")) {
            db.execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `chat_model_id` TEXT NOT NULL DEFAULT ''")
        }
        if (!hasColumn(db, "workspaces", "sdcard_mode")) {
            db.execSQL("ALTER TABLE `workspaces` ADD COLUMN `sdcard_mode` TEXT NOT NULL DEFAULT 'NONE'")
        }
        if (!hasColumn(db, "workspaces", "shell_compatibility_mode")) {
            db.execSQL("ALTER TABLE `workspaces` ADD COLUMN `shell_compatibility_mode` INTEGER NOT NULL DEFAULT 0")
        }
        if (!hasTable(db, "conversation_compaction")) {
            // Must stay identical to the entity DDL: Room validates columns, nullability,
            // primary key and the foreign key after the migration.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `conversation_compaction` (" +
                    "`conversation_id` TEXT NOT NULL, " +
                    "`summary` TEXT NOT NULL, " +
                    "`tail_start_node_id` TEXT, " +
                    "`source_end_node_id` TEXT NOT NULL, " +
                    "`summary_model_id` TEXT NOT NULL, " +
                    "`is_auto` INTEGER NOT NULL, " +
                    "`source_token_estimate` INTEGER NOT NULL, " +
                    "`created_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`conversation_id`), " +
                    "FOREIGN KEY(`conversation_id`) REFERENCES `ConversationEntity`(`id`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
        }
        db.setTransactionSuccessful()
        Log.i(TAG, "migrate: migrate from $from to 32 success")
    } finally {
        db.endTransaction()
    }
}

/** True if [table] has a column named [column]. */
private fun hasColumn(db: SupportSQLiteDatabase, table: String, column: String): Boolean =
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

/** True if a table (or view) named [table] exists. */
private fun hasTable(db: SupportSQLiteDatabase, table: String): Boolean =
    db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table)).use {
        it.moveToFirst()
    }
