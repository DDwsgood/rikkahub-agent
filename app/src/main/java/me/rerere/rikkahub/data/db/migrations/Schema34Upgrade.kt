package me.rerere.rikkahub.data.db.migrations

/**
 * Shared, idempotent v34 schema upgrade used by both [Migration_33_34] and
 * [me.rerere.rikkahub.data.db.ImportedDatabaseReconciler].
 *
 * v34 extends the one-time task capability column from Wave 1 with:
 *  - foreign-key cascades for favorites / telegram_chats / task_sessions /
 *    task_artifacts / workflow_runs / scheduled_job_runs (existing orphan rows are
 *    deleted before rebuilding child tables so SQLite FK validation succeeds), and
 *  - the missing lookup indices on ConversationEntity.folder_id, GenMediaEntity.create_at,
 *    favorites.conversation_id, telegram_chats.conversationId, workflow_runs.workflowId and
 *    scheduled_job_runs.jobId, plus agent_runs.heartbeat_at_ms.
 *
 * SQLite cannot add a FOREIGN KEY with ALTER TABLE, so affected tables follow the
 * SQLite-documented create-new / copy / drop-old / rename-new procedure. Orphans are
 * cleaned first; the rebuild therefore also works with `PRAGMA foreign_keys=ON`
 * inside Room's migration transaction. Every step probes the current schema so running
 * this routine against an already-v34 file is a no-op.
 */
internal interface Schema34Db {
    fun execSQL(sql: String)
    fun hasTable(table: String): Boolean
    fun hasColumn(table: String, column: String): Boolean
    fun hasCascadeForeignKey(table: String, childColumn: String, parentTable: String): Boolean
}

internal val BACKFILL_INDEX_DDL: List<String> = listOf(
    "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_assistant_id_is_pinned_update_at` ON `ConversationEntity` (`assistant_id`, `is_pinned`, `update_at`)",
    "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_is_pinned_update_at` ON `ConversationEntity` (`is_pinned`, `update_at`)",
    "CREATE INDEX IF NOT EXISTS `index_ConversationEntity_folder_id_is_pinned_update_at` ON `ConversationEntity` (`folder_id`, `is_pinned`, `update_at`)",
    "CREATE INDEX IF NOT EXISTS `index_MemoryEntity_assistant_id` ON `MemoryEntity` (`assistant_id`)",
    "CREATE INDEX IF NOT EXISTS `index_GenMediaEntity_create_at` ON `GenMediaEntity` (`create_at`)",
    "CREATE INDEX IF NOT EXISTS `index_scheduled_jobs_enabled` ON `scheduled_jobs` (`enabled`)",
    "CREATE INDEX IF NOT EXISTS `index_scheduled_job_runs_jobId_startedAtMs` ON `scheduled_job_runs` (`jobId`, `startedAtMs`)",
    "CREATE INDEX IF NOT EXISTS `index_scheduled_job_runs_jobId_outcome` ON `scheduled_job_runs` (`jobId`, `outcome`)",
    "CREATE INDEX IF NOT EXISTS `index_scheduled_job_runs_jobId` ON `scheduled_job_runs` (`jobId`)",
    "CREATE INDEX IF NOT EXISTS `index_favorites_type` ON `favorites` (`type`)",
    "CREATE INDEX IF NOT EXISTS `index_favorites_created_at` ON `favorites` (`created_at`)",
    "CREATE INDEX IF NOT EXISTS `index_favorites_conversation_id` ON `favorites` (`conversation_id`)",
    "CREATE INDEX IF NOT EXISTS `index_telegram_chats_conversationId` ON `telegram_chats` (`conversationId`)",
    "CREATE INDEX IF NOT EXISTS `index_workflow_runs_workflowId_firedAtMs` ON `workflow_runs` (`workflowId`, `firedAtMs`)",
    "CREATE INDEX IF NOT EXISTS `index_workflow_runs_workflowId` ON `workflow_runs` (`workflowId`)",
    "CREATE INDEX IF NOT EXISTS `index_task_sessions_session_kind_updated_at_ms` ON `task_sessions` (`session_kind`, `updated_at_ms`)",
    "CREATE INDEX IF NOT EXISTS `index_task_sessions_status_updated_at_ms` ON `task_sessions` (`status`, `updated_at_ms`)",
    "CREATE INDEX IF NOT EXISTS `index_task_sessions_parent_conversation_id` ON `task_sessions` (`parent_conversation_id`)",
    "CREATE INDEX IF NOT EXISTS `index_task_sessions_agent_run_id` ON `task_sessions` (`agent_run_id`)",
    "CREATE INDEX IF NOT EXISTS `index_task_artifacts_task_conversation_id_created_at_ms` ON `task_artifacts` (`task_conversation_id`, `created_at_ms`)",
    "CREATE INDEX IF NOT EXISTS `index_task_artifacts_created_at_ms` ON `task_artifacts` (`created_at_ms`)",
    "CREATE INDEX IF NOT EXISTS `idx_runs_status` ON `agent_runs` (`status`)",
    "CREATE INDEX IF NOT EXISTS `idx_runs_kind_dom` ON `agent_runs` (`kind`, `domain_id`)",
    "CREATE INDEX IF NOT EXISTS `idx_runs_parent` ON `agent_runs` (`parent_run_id`)",
    "CREATE INDEX IF NOT EXISTS `idx_runs_updated_at` ON `agent_runs` (`updated_at_ms`)",
)

private const val FAVORITES_UNIQUE_INDEX_DDL =
    "CREATE UNIQUE INDEX IF NOT EXISTS `index_favorites_ref_key` ON `favorites` (`ref_key`)"

internal const val FAVORITES_V34_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `favorites` (`id` TEXT NOT NULL, `type` TEXT NOT NULL, `ref_key` TEXT NOT NULL, `ref_json` TEXT NOT NULL, `snapshot_json` TEXT NOT NULL, `meta_json` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `conversation_id` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`conversation_id`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

internal const val TELEGRAM_CHATS_V34_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `telegram_chats` (`chatId` INTEGER NOT NULL, `conversationId` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `lastMessageAtMs` INTEGER NOT NULL, PRIMARY KEY(`chatId`), FOREIGN KEY(`conversationId`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

internal const val TASK_SESSIONS_V34_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `task_sessions` (`conversation_id` TEXT NOT NULL, `parent_conversation_id` TEXT, `agent_run_id` TEXT, `session_kind` TEXT NOT NULL DEFAULT 'task', `trigger_source` TEXT NOT NULL DEFAULT 'user_dispatch', `title` TEXT NOT NULL DEFAULT '', `model_tier` TEXT NOT NULL DEFAULT 'balanced', `resolved_model_id` TEXT, `granted_packs_json` TEXT NOT NULL DEFAULT '[]', `one_time_packs_json` TEXT NOT NULL DEFAULT '[]', `presentation_mode` TEXT NOT NULL DEFAULT 'internal_report', `status` TEXT NOT NULL DEFAULT 'queued', `pending_request_json` TEXT, `summary` TEXT, `workspace_cwd` TEXT, `trip_count` INTEGER NOT NULL DEFAULT 0, `max_trips` INTEGER NOT NULL DEFAULT 15, `tokens_in` INTEGER NOT NULL DEFAULT 0, `tokens_out` INTEGER NOT NULL DEFAULT 0, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, `finished_at_ms` INTEGER, PRIMARY KEY(`conversation_id`), FOREIGN KEY(`conversation_id`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

internal const val TASK_ARTIFACTS_V34_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `task_artifacts` (`id` TEXT NOT NULL, `task_conversation_id` TEXT NOT NULL, `type` TEXT NOT NULL, `title` TEXT NOT NULL, `description` TEXT NOT NULL, `uri_or_path` TEXT, `content` TEXT, `mime_type` TEXT, `created_at_ms` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`task_conversation_id`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

internal const val WORKFLOW_RUNS_V34_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `workflow_runs` (`rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `workflowId` TEXT NOT NULL, `firedAtMs` INTEGER NOT NULL, `status` TEXT NOT NULL, `durationMs` INTEGER NOT NULL, `errorMessage` TEXT, FOREIGN KEY(`workflowId`) REFERENCES `workflows`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

internal const val SCHEDULED_JOB_RUNS_V34_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `scheduled_job_runs` (`id` TEXT NOT NULL, `jobId` TEXT NOT NULL, `mode` TEXT NOT NULL, `scheduledAtMs` INTEGER NOT NULL, `startedAtMs` INTEGER NOT NULL, `finishedAtMs` INTEGER, `outcome` TEXT NOT NULL, `conversationId` TEXT, `errorMessage` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`jobId`) REFERENCES `scheduled_jobs`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"

internal const val AGENT_RUNS_V34_CREATE_SQL =
    "CREATE TABLE IF NOT EXISTS `agent_runs` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `domain_id` TEXT NOT NULL, `parent_run_id` TEXT, `status` TEXT NOT NULL, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, `started_at_ms` INTEGER, `finished_at_ms` INTEGER, `last_error` TEXT, `metadata_json` TEXT, `heartbeat_at_ms` INTEGER, PRIMARY KEY(`id`))"

internal fun applyV34Schema(db: Schema34Db) {
    // 1. Ensure fork-only / rebuilt tables exist with their v34 definitions.
    if (!db.hasTable("favorites")) {
        db.execSQL(FAVORITES_V34_CREATE_SQL)
    }
    if (!db.hasTable("telegram_chats")) {
        db.execSQL(TELEGRAM_CHATS_V34_CREATE_SQL)
    }
    if (!db.hasTable("task_sessions")) {
        db.execSQL(TASK_SESSIONS_V34_CREATE_SQL)
    } else if (!db.hasColumn("task_sessions", "one_time_packs_json")) {
        db.execSQL("ALTER TABLE `task_sessions` ADD COLUMN `one_time_packs_json` TEXT NOT NULL DEFAULT '[]'")
    }
    if (!db.hasTable("task_artifacts")) {
        db.execSQL(TASK_ARTIFACTS_V34_CREATE_SQL)
    }
    if (!db.hasTable("workflow_runs")) {
        db.execSQL(WORKFLOW_RUNS_V34_CREATE_SQL)
    }
    if (!db.hasTable("scheduled_job_runs")) {
        db.execSQL(SCHEDULED_JOB_RUNS_V34_CREATE_SQL)
    }
    if (!db.hasTable("agent_runs")) {
        db.execSQL(AGENT_RUNS_V34_CREATE_SQL)
    } else if (!db.hasColumn("agent_runs", "heartbeat_at_ms")) {
        db.execSQL("ALTER TABLE `agent_runs` ADD COLUMN `heartbeat_at_ms` INTEGER")
    }

    // 2. favorites: add + backfill conversation_id, remove dangling rows, rebuild with FK.
    if (db.hasTable("favorites")) {
        if (!db.hasColumn("favorites", "conversation_id")) {
            db.execSQL("ALTER TABLE `favorites` ADD COLUMN `conversation_id` TEXT")
        }
        // Legacy rows only stored ref_key ("node:<conversationId>:<nodeId>" / "message:...").
        db.execSQL(
            "UPDATE `favorites` SET `conversation_id` = " +
                "substr(`ref_key`, instr(`ref_key`, ':') + 1, " +
                "instr(substr(`ref_key`, instr(`ref_key`, ':') + 1), ':') - 1) " +
                "WHERE `conversation_id` IS NULL " +
                "AND instr(`ref_key`, ':') > 0 " +
                "AND instr(substr(`ref_key`, instr(`ref_key`, ':') + 1), ':') > 0"
        )
        db.execSQL(
            "DELETE FROM `favorites` WHERE `type` IN ('node', 'message') AND (" +
                "`conversation_id` IS NULL OR `conversation_id` NOT IN " +
                "(SELECT `id` FROM `ConversationEntity`))"
        )
        if (!db.hasCascadeForeignKey("favorites", "conversation_id", "ConversationEntity")) {
            rebuildTable(
                db = db,
                table = "favorites",
                newTable = "favorites_v34_new",
                createSql = FAVORITES_V34_CREATE_SQL
                    .replace("CREATE TABLE IF NOT EXISTS `favorites`", "CREATE TABLE `favorites_v34_new`"),
                columns = listOf(
                    "id", "type", "ref_key", "ref_json", "snapshot_json",
                    "meta_json", "created_at", "updated_at", "conversation_id",
                ),
            )
        }
        db.execSQL(FAVORITES_UNIQUE_INDEX_DDL)
    }

    // 3. telegram_chats -> ConversationEntity(id) CASCADE.
    if (!db.hasCascadeForeignKey("telegram_chats", "conversationId", "ConversationEntity")) {
        db.execSQL(
            "DELETE FROM `telegram_chats` WHERE `conversationId` NOT IN " +
                "(SELECT `id` FROM `ConversationEntity`)"
        )
        rebuildTable(
            db = db,
            table = "telegram_chats",
            newTable = "telegram_chats_v34_new",
            createSql = TELEGRAM_CHATS_V34_CREATE_SQL
                .replace("CREATE TABLE IF NOT EXISTS `telegram_chats`", "CREATE TABLE `telegram_chats_v34_new`"),
            columns = listOf("chatId", "conversationId", "createdAtMs", "lastMessageAtMs"),
        )
    }

    // 4. task_sessions -> ConversationEntity(id) CASCADE.
    if (!db.hasCascadeForeignKey("task_sessions", "conversation_id", "ConversationEntity")) {
        db.execSQL(
            "DELETE FROM `task_sessions` WHERE `conversation_id` NOT IN " +
                "(SELECT `id` FROM `ConversationEntity`)"
        )
        rebuildTable(
            db = db,
            table = "task_sessions",
            newTable = "task_sessions_v34_new",
            createSql = TASK_SESSIONS_V34_CREATE_SQL
                .replace("CREATE TABLE IF NOT EXISTS `task_sessions`", "CREATE TABLE `task_sessions_v34_new`"),
            columns = listOf(
                "conversation_id", "parent_conversation_id", "agent_run_id", "session_kind",
                "trigger_source", "title", "model_tier", "resolved_model_id",
                "granted_packs_json", "one_time_packs_json", "presentation_mode", "status",
                "pending_request_json", "summary", "workspace_cwd", "trip_count", "max_trips",
                "tokens_in", "tokens_out", "created_at_ms", "updated_at_ms", "finished_at_ms",
            ),
        )
    }

    // 5. task_artifacts -> ConversationEntity(id) CASCADE.
    if (!db.hasCascadeForeignKey("task_artifacts", "task_conversation_id", "ConversationEntity")) {
        db.execSQL(
            "DELETE FROM `task_artifacts` WHERE `task_conversation_id` NOT IN " +
                "(SELECT `id` FROM `ConversationEntity`)"
        )
        rebuildTable(
            db = db,
            table = "task_artifacts",
            newTable = "task_artifacts_v34_new",
            createSql = TASK_ARTIFACTS_V34_CREATE_SQL
                .replace("CREATE TABLE IF NOT EXISTS `task_artifacts`", "CREATE TABLE `task_artifacts_v34_new`"),
            columns = listOf(
                "id", "task_conversation_id", "type", "title", "description",
                "uri_or_path", "content", "mime_type", "created_at_ms",
            ),
        )
    }

    // 6. workflow_runs -> workflows(id) CASCADE.
    if (!db.hasCascadeForeignKey("workflow_runs", "workflowId", "workflows")) {
        db.execSQL(
            "DELETE FROM `workflow_runs` WHERE `workflowId` NOT IN " +
                "(SELECT `id` FROM `workflows`)"
        )
        rebuildTable(
            db = db,
            table = "workflow_runs",
            newTable = "workflow_runs_v34_new",
            createSql = WORKFLOW_RUNS_V34_CREATE_SQL
                .replace("CREATE TABLE IF NOT EXISTS `workflow_runs`", "CREATE TABLE `workflow_runs_v34_new`"),
            columns = listOf("rowId", "workflowId", "firedAtMs", "status", "durationMs", "errorMessage"),
        )
    }

    // 7. scheduled_job_runs -> scheduled_jobs(id) CASCADE.
    if (!db.hasCascadeForeignKey("scheduled_job_runs", "jobId", "scheduled_jobs")) {
        db.execSQL(
            "DELETE FROM `scheduled_job_runs` WHERE `jobId` NOT IN " +
                "(SELECT `id` FROM `scheduled_jobs`)"
        )
        rebuildTable(
            db = db,
            table = "scheduled_job_runs",
            newTable = "scheduled_job_runs_v34_new",
            createSql = SCHEDULED_JOB_RUNS_V34_CREATE_SQL
                .replace("CREATE TABLE IF NOT EXISTS `scheduled_job_runs`", "CREATE TABLE `scheduled_job_runs_v34_new`"),
            columns = listOf(
                "id", "jobId", "mode", "scheduledAtMs", "startedAtMs", "finishedAtMs",
                "outcome", "conversationId", "errorMessage",
            ),
        )
    }

    // 8. All missing/non-unique indices (idempotent; rebuilds drop their old indices).
    BACKFILL_INDEX_DDL.forEach(db::execSQL)
}

private fun rebuildTable(
    db: Schema34Db,
    table: String,
    newTable: String,
    createSql: String,
    columns: List<String>,
) {
    db.execSQL("DROP TABLE IF EXISTS `$newTable`")
    db.execSQL(createSql)
    val columnList = columns.joinToString(", ") { "`$it`" }
    db.execSQL("INSERT INTO `$newTable` ($columnList) SELECT $columnList FROM `$table`")
    db.execSQL("DROP TABLE `$table`")
    db.execSQL("ALTER TABLE `$newTable` RENAME TO `$table`")
}
