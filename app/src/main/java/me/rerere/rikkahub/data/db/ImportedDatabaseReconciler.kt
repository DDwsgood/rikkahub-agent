package me.rerere.rikkahub.data.db

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import me.rerere.rikkahub.data.db.migrations.AGENT_RUNS_V34_CREATE_SQL
import me.rerere.rikkahub.data.db.migrations.BACKFILL_INDEX_DDL as SHARED_BACKFILL_INDEX_DDL
import me.rerere.rikkahub.data.db.migrations.MESSAGE_NODE_V36_UPGRADE_SQL
import me.rerere.rikkahub.data.db.migrations.USAGE_V37_SQL
import me.rerere.rikkahub.data.db.migrations.SCHEDULED_JOB_RUNS_V34_CREATE_SQL
import me.rerere.rikkahub.data.db.migrations.Schema34Db
import me.rerere.rikkahub.data.db.migrations.TASK_ARTIFACTS_V35_CREATE_SQL
import me.rerere.rikkahub.data.db.migrations.TASK_ARTIFACTS_V35_EXPOSE_COLUMN_SQL
import me.rerere.rikkahub.data.db.migrations.TASK_SESSIONS_V34_CREATE_SQL
import me.rerere.rikkahub.data.db.migrations.TELEGRAM_CHATS_V34_CREATE_SQL
import me.rerere.rikkahub.data.db.migrations.WORKFLOW_RUNS_V34_CREATE_SQL
import me.rerere.rikkahub.data.db.migrations.applyV34Schema
import java.io.File

/**
 * Reconciles a database file that was just restored from a backup so Room can open it.
 *
 * The fork added several tables (scheduled jobs, workflows, ssh hosts, telegram chats,
 * the agent-run ledger) on top of upstream RikkaHub, and it renumbered its Room schema so
 * the same version number no longer means the same thing in the two apps. A backup exported
 * from *upstream* RikkaHub therefore breaks a fresh restore in two ways:
 *  - it is missing the fork-only tables, so Room fails its integrity check or hits "no such
 *    table: scheduled_jobs" at first query (issue #8); and
 *  - it is stamped with upstream's user_version (24 for 2.4.x), which is LOWER than the
 *    fork's schema-equivalent version (28), so Room replays the fork's 24->25 / 25->26 /
 *    26->27 auto-migrations and re-ADDs columns the file already carries, crashing with
 *    "duplicate column name: custom_system_prompt" (issues #10, #11).
 * Either way the app crashes on the very first launch after the import.
 *
 * This step runs once, right after the restore writes `rikka_hub.db`, on the raw file before
 * Room touches it:
 *  - It creates any of the fork-only tables that are missing, empty, with the exact schema
 *    Room expects (copied verbatim from app/schemas/.../37.json), so the file looks like a
 *    clean agent install for those tables.
 *  - It backfills the indices and columns that Room would normally add via the auto-migrations
 *    between the restored version and [EXPECTED_VERSION] (see [BACKFILL_INDEX_DDL] and the
 *    `chat_model_id` column below). Those auto-migrations never run on the "already current"
 *    path, since it jumps straight to [EXPECTED_VERSION] instead of walking the chain, so
 *    anything they would have added has to be recreated here too (issue #60).
 *  - It applies the shared v34 upgrade ([applyV34Schema]): foreign-key table rebuilds for
 *    favorites / telegram_chats / task_sessions / task_artifacts / workflow_runs /
 *    scheduled_job_runs, missing indices, `task_sessions.one_time_packs_json` and
 *    `agent_runs.heartbeat_at_ms`. This runs on the already-current path where Room would
 *    otherwise skip Migration_33_34.
 *  - If the file is already at the fork's current schema (stamped at the matching version, or
 *    an upstream file whose shared tables already carry every modern column), it stamps Room's
 *    user_version and identity row to the fork's current values so Room opens the file with no
 *    migration. Without this Room either replays colliding migrations or rejects the foreign
 *    hash, even though every table is now present. The shared tables match column-for-column
 *    because the fork tracks upstream's schema, so trusting the hash is sound.
 *
 * If the backup is at an older version that is not yet schema-complete, Room runs its normal
 * migrations up to current and sets the identity itself; pre-creating the tables/indices just
 * lets those migrations find them (all statements are `IF NOT EXISTS`, matching how Room's own
 * generated auto-migration SQL creates indices, so replaying them causes no conflict). Backups
 * newer than the app are left untouched (Room reports the downgrade).
 *
 * Best-effort: any failure here is logged and swallowed so a restore never half-breaks. The
 * worst case is the same pre-existing crash on next open, never data loss: there is no
 * destructive-migration fallback configured, so the restored rows always survive on disk.
 */
object ImportedDatabaseReconciler {

    private const val TAG = "DbReconciler"
    private const val DB_NAME = "rikka_hub"

    /**
     * The reconciler operates on a staged restored copy. Never let the framework default
     * corruption handler delete that file: keep it for diagnostics and let reconciliation
     * fail, matching the live/staged no-delete policy in [SQLiteConfiguration].
     */
    private val keepFilesOnCorruption = object : DatabaseErrorHandler {
        override fun onCorruption(dbObj: SQLiteDatabase) {
            Log.e(
                TAG,
                "reconcile: corruption reported on staged database; preserving file: " +
                    runCatching { dbObj.path }.getOrNull(),
            )
        }
    }

    /**
     * Room's schema version and identity hash for [AppDatabase]. Both are copied verbatim
     * from app/schemas/me.rerere.rikkahub.data.db.AppDatabase/37.json (the identity hash also
     * appears in the generated AppDatabase_Impl RoomOpenDelegate). When the schema version is
     * bumped, update BOTH constants (and the table DDL below if the fork-only tables changed,
     * BACKFILL_INDEX_DDL if any entity gained/lost an index, and MODERN_COLUMN_SENTINELS if
     * newer *shared* conversation columns were added) or this reconciliation will silently stop
     * matching. `internal` so a JVM test can assert these stay in sync with the schema export.
     */
    internal const val EXPECTED_VERSION = 37
    internal const val EXPECTED_IDENTITY_HASH = "b32e635f354c633daa0e38a0cb6b01f9"

    /**
     * Columns that a restored file must already have for its shared schema to be considered
     * byte-for-byte equal to the fork's current schema. They are exactly the columns the
     * fork's 24->25 / 25->26 / 26->27 auto-migrations add (custom_system_prompt at 25,
     * workspace_cwd at 26, folder_id at 27), so a file carrying all three would collide on
     * every one of those replays. Upstream 2.4.x carries all three; a genuine fork file below
     * v27 carries only a prefix, so it still migrates normally.
     */
    private val MODERN_COLUMN_SENTINELS = listOf("custom_system_prompt", "workspace_cwd", "folder_id")

    private const val CONTEXT_COMPACTION_DDL =
        "CREATE TABLE IF NOT EXISTS `conversation_compaction` (`conversation_id` TEXT NOT NULL, `summary` TEXT NOT NULL, `tail_start_node_id` TEXT, `source_end_node_id` TEXT NOT NULL, `summary_model_id` TEXT NOT NULL, `is_auto` INTEGER NOT NULL, `source_token_estimate` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, `micro_compact_watermark_node_id` TEXT, `pending_summary` TEXT, `pending_source_end_node_id` TEXT, `pending_tail_start_node_id` TEXT, `pending_source_token_estimate` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`conversation_id`), FOREIGN KEY(`conversation_id`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

    /**
     * v32 merges upstream v31, which adds this column to `workspaces` via [me.rerere.rikkahub.data.db.migrations.Migration_31_32].
     * That migration never runs on the "already current" path below, so it has to be backfilled
     * here too (issue #105), same reasoning as `chat_model_id` further down. DDL byte-identical
     * to the migration's.
     */
    private const val SHELL_COMPATIBILITY_MODE_DDL =
        "ALTER TABLE `workspaces` ADD COLUMN `shell_compatibility_mode` INTEGER NOT NULL DEFAULT 0"

    /**
     * v32 merges the fork's own `workspaces.sdcard_mode` (fork v30) with upstream's v31. An
     * upstream backup that is stamped straight to [EXPECTED_VERSION] never runs
     * Migration_31_32, so the column is backfilled here with the same DDL.
     */
    private const val SDCARD_MODE_DDL =
        "ALTER TABLE `workspaces` ADD COLUMN `sdcard_mode` TEXT NOT NULL DEFAULT 'NONE'"

    /**
     * Fork-only tables absent from an upstream backup, with their exact v34 create statements.
     * Every statement is IF NOT EXISTS so running it against a genuine agent backup (where the
     * tables already exist) is a no-op. Index creation lives in [BACKFILL_INDEX_DDL].
     */
    private val FORK_ONLY_DDL: List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `scheduled_jobs` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `prompt` TEXT, `assistantId` TEXT NOT NULL, `scheduleType` TEXT NOT NULL, `atUnixMs` INTEGER, `intervalSeconds` INTEGER, `enabled` INTEGER NOT NULL, `createdAtMs` INTEGER NOT NULL, `lastRunAtMs` INTEGER, `nextRunAtMs` INTEGER, `mode` TEXT NOT NULL DEFAULT 'llm', `actionsJson` TEXT, `cronExpression` TEXT, `timezone` TEXT, `startAtUnixMs` INTEGER, `endAtUnixMs` INTEGER, `maxRuns` INTEGER, `runsSoFar` INTEGER NOT NULL DEFAULT 0, `catchup` TEXT NOT NULL DEFAULT 'fire_once', `description` TEXT, `tags` TEXT, `schedulePrecision` TEXT NOT NULL DEFAULT 'flexible', PRIMARY KEY(`id`))",
        SCHEDULED_JOB_RUNS_V34_CREATE_SQL,
        "CREATE TABLE IF NOT EXISTS `ssh_hosts` (`name` TEXT NOT NULL, `host` TEXT NOT NULL, `port` INTEGER NOT NULL, `user` TEXT NOT NULL, `password` TEXT, `privateKey` TEXT, `passphrase` TEXT, `createdAtMs` INTEGER NOT NULL, PRIMARY KEY(`name`))",
        TELEGRAM_CHATS_V34_CREATE_SQL,
        "CREATE TABLE IF NOT EXISTS `workflows` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `description` TEXT, `enabled` INTEGER NOT NULL DEFAULT 1, `definitionJson` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `updatedAtMs` INTEGER NOT NULL, `lastRunAtMs` INTEGER, `lastRunStatus` TEXT, `lastRunError` TEXT, `runsTodayCount` INTEGER NOT NULL DEFAULT 0, `runsTodayDate` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`id`))",
        WORKFLOW_RUNS_V34_CREATE_SQL,
        AGENT_RUNS_V34_CREATE_SQL,
        TASK_SESSIONS_V34_CREATE_SQL,
        TASK_ARTIFACTS_V35_CREATE_SQL,
    )

    /**
     * Indices the fork's 27->28 auto-migration (and v34 schema) adds on tables that already
     * exist before that step (`ConversationEntity`, `MemoryEntity`) or on fork/v34 tables.
     * Those migrations never run on the "already current" path below, which stamps the file
     * straight to [EXPECTED_VERSION]: the indices would otherwise be silently missing
     * (issue #60, `Found: indices = {}` on `ConversationEntity`). Every statement is
     * `IF NOT EXISTS`, so running this against a database that already has the indices is a
     * safe no-op that touches no data.
     */
    internal val BACKFILL_INDEX_DDL: List<String> = SHARED_BACKFILL_INDEX_DDL

    /**
     * Call after a restore has written the database file, and only when the restore actually
     * included the database. Safe to call when the file is a genuine agent backup (every
     * statement is idempotent) or when the file does not exist (no-op).
     */
    fun reconcile(context: Context) {
        reconcileDatabaseFile(context.getDatabasePath(DB_NAME))
    }

    /**
     * Testable core of [reconcile]: operate on the raw db file at [dbFile] directly, so a test
     * can exercise it against a temp file instead of the app's live `rikka_hub` database.
     */
    internal fun reconcileDatabaseFile(dbFile: File) {
        if (!dbFile.exists()) {
            Log.i(TAG, "reconcile: no database file at ${dbFile.absolutePath}, skipping")
            return
        }
        try {
            SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
                keepFilesOnCorruption,
            ).use { db ->
                val version = db.version // PRAGMA user_version
                if (version > EXPECTED_VERSION) {
                    Log.w(TAG, "reconcile: backup db version $version is newer than $EXPECTED_VERSION; leaving untouched")
                    return
                }

                // A file whose shared schema already matches the fork's current schema must not
                // be migrated: Room would replay the fork's 24->27 auto-migrations and re-ADD
                // columns the file already has, crashing with "duplicate column name" (an
                // upstream 2.4.x backup stamps user_version 24 but carries every modern column;
                // see issues #10, #11). Detect that case by the sentinel columns those very
                // migrations add.
                val sharedSchemaCurrent = MODERN_COLUMN_SENTINELS.all {
                    hasColumn(db, "ConversationEntity", it)
                }
                // An upstream backup has no scheduled_jobs table; FORK_ONLY_DDL creates it
                // below with the v28 precision column, so it is safe to stamp directly. A
                // genuine fork v27 file already has the table but not the column and must be
                // allowed through Room's 27->28 auto-migration instead of being falsely stamped.
                val hasScheduledJobs = tableExists(db, "scheduled_jobs")
                val precisionSchemaReady = !hasScheduledJobs ||
                    hasColumn(db, "scheduled_jobs", "schedulePrecision")
                val alreadyCurrent = sharedSchemaCurrent && precisionSchemaReady

                db.beginTransaction()
                try {
                    FORK_ONLY_DDL.forEach(db::execSQL)

                    if (version == EXPECTED_VERSION || alreadyCurrent) {
                        // v32 adds the compaction table, chat_model_id and the two
                        // workspace columns below, through hand-written migrations that an
                        // imported upstream database or a genuine v27/v28 fork database never
                        // runs because it is stamped straight to EXPECTED_VERSION here. Create
                        // and add them before installing the identity for EXPECTED_VERSION.
                        db.execSQL(CONTEXT_COMPACTION_DDL)
                        if (!hasColumn(db, "ConversationEntity", "chat_model_id")) {
                            db.execSQL(
                                "ALTER TABLE `ConversationEntity` ADD COLUMN `chat_model_id` TEXT NOT NULL DEFAULT ''"
                            )
                        }
                        // A restored file without a `workspaces` table (pre-2.3 upstream) has
                        // nothing to add this column to; running the ALTER would fail and roll
                        // back the whole transaction, so only attempt it when the table exists.
                        if (tableExists(db, "workspaces") &&
                            !hasColumn(db, "workspaces", "shell_compatibility_mode")
                        ) {
                            db.execSQL(SHELL_COMPATIBILITY_MODE_DDL)
                        }
                        if (tableExists(db, "workspaces") &&
                            !hasColumn(db, "workspaces", "sdcard_mode")
                        ) {
                            db.execSQL(SDCARD_MODE_DDL)
                        }
                        // v33 adds Bot memory metadata and micro/shadow compaction columns.
                        if (tableExists(db, "MemoryEntity")) {
                            if (!hasColumn(db, "MemoryEntity", "category")) {
                                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `category` TEXT NOT NULL DEFAULT 'preferences'")
                            }
                            if (!hasColumn(db, "MemoryEntity", "pinned")) {
                                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `pinned` INTEGER NOT NULL DEFAULT 0")
                            }
                            if (!hasColumn(db, "MemoryEntity", "updated_at_ms")) {
                                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `updated_at_ms` INTEGER NOT NULL DEFAULT 0")
                            }
                            if (!hasColumn(db, "MemoryEntity", "source_task_id")) {
                                db.execSQL("ALTER TABLE `MemoryEntity` ADD COLUMN `source_task_id` TEXT")
                            }
                        }
                        if (tableExists(db, "conversation_compaction")) {
                            if (!hasColumn(db, "conversation_compaction", "micro_compact_watermark_node_id")) {
                                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `micro_compact_watermark_node_id` TEXT")
                            }
                            if (!hasColumn(db, "conversation_compaction", "pending_summary")) {
                                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_summary` TEXT")
                            }
                            if (!hasColumn(db, "conversation_compaction", "pending_source_end_node_id")) {
                                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_source_end_node_id` TEXT")
                            }
                            if (!hasColumn(db, "conversation_compaction", "pending_tail_start_node_id")) {
                                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_tail_start_node_id` TEXT")
                            }
                            if (!hasColumn(db, "conversation_compaction", "pending_source_token_estimate")) {
                                db.execSQL("ALTER TABLE `conversation_compaction` ADD COLUMN `pending_source_token_estimate` INTEGER NOT NULL DEFAULT 0")
                            }
                        }
                        // v34: FKs/indices, one_time_packs_json and agent_runs.heartbeat_at_ms.
                        applyV34Schema(FrameworkSchema34Db(db))
                        // v35: task_artifacts.expose_to_parent.
                        if (tableExists(db, "task_artifacts") &&
                            !hasColumn(db, "task_artifacts", "expose_to_parent")
                        ) {
                            db.execSQL(TASK_ARTIFACTS_V35_EXPOSE_COLUMN_SQL)
                        }
                        // v36: message_node lookup index becomes (conversation_id, node_index).
                        // Older fork v35 and upstream backups are stamped straight to
                        // EXPECTED_VERSION here, so this index DDL must run on this path too.
                        if (tableExists(db, "message_node")) {
                            MESSAGE_NODE_V36_UPGRADE_SQL.forEach(db::execSQL)
                        }
                        USAGE_V37_SQL.forEach(db::execSQL)
                        // No migration should run: the file is either already stamped at the
                        // fork's version, or it is an upstream file whose shared schema already
                        // matches it. Point Room's identity row and user_version at the fork so
                        // the integrity check passes now that every fork-only table is present.
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)"
                        )
                        db.execSQL(
                            "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, ?)",
                            arrayOf(EXPECTED_IDENTITY_HASH),
                        )
                        if (version != EXPECTED_VERSION) {
                            // PRAGMA user_version is transactional (SQLiteOpenHelper sets it the
                            // same way inside its own upgrade transaction), so this commits or
                            // rolls back atomically with the DDL and identity row above.
                            db.version = EXPECTED_VERSION
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                Log.i(TAG, "reconcile: reconciled imported db (version=$version, alreadyCurrent=$alreadyCurrent)")
            }
        } catch (t: Throwable) {
            // Never let reconciliation break the restore. Worst case is the pre-existing
            // behaviour (a crash on next open); the user's rows are still on disk.
            Log.w(TAG, "reconcile: failed to reconcile imported db", t)
        }
    }

    private class FrameworkSchema34Db(private val db: SQLiteDatabase) : Schema34Db {
        override fun execSQL(sql: String) = db.execSQL(sql)

        override fun hasTable(table: String): Boolean = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf(table),
        ).use { it.moveToFirst() }

        override fun hasColumn(table: String, column: String): Boolean = db.rawQuery(
            "PRAGMA table_info(`$table`)",
            null,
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
            db.rawQuery("PRAGMA foreign_key_list(`$table`)", null).use { cursor ->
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

    /** True if [table] exists and has a column named [column]. Best-effort; false on error. */
    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean {
        return try {
            FrameworkSchema34Db(db).hasColumn(table, column)
        } catch (t: Throwable) {
            Log.w(TAG, "hasColumn: failed to inspect $table.$column", t)
            false
        }
    }

    /** True if [table] exists. Best-effort; false on error. */
    private fun tableExists(db: SQLiteDatabase, table: String): Boolean {
        return try {
            FrameworkSchema34Db(db).hasTable(table)
        } catch (t: Throwable) {
            Log.w(TAG, "tableExists: failed to check $table", t)
            false
        }
    }
}
