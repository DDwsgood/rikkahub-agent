package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real Android SQLite Room migration test validating v33 -> v34 ([Migration_33_34]):
 * - Existing `task_sessions` rows survive with `one_time_packs_json = '[]'`.
 * - v34 foreign-key cascades are added after cleaning orphan rows (task_sessions,
 *   task_artifacts, favorites, telegram_chats, workflow_runs, scheduled_job_runs).
 * - Missing indices and `agent_runs.heartbeat_at_ms` exist and match exported v34 schema.
 */
@RunWith(AndroidJUnit4::class)
class Migration_33_34_Test {

    private val testDb = "migration-33-34-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate33To34AddsForeignKeysIndicesAndPreservesValidRows() {
        helper.createDatabase(testDb, 33).use { db ->
            db.execSQL(
                "INSERT INTO `ConversationEntity` (`id`, `assistant_id`, `title`, `nodes`, `create_at`, `update_at`) " +
                    "VALUES ('conv-1', '0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'Main', '[]', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `ConversationEntity` (`id`, `assistant_id`, `title`, `nodes`, `create_at`, `update_at`) " +
                    "VALUES ('task-valid', '0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'Task', '[]', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `task_sessions` (`conversation_id`, `session_kind`, `trigger_source`, `title`, " +
                    "`model_tier`, `granted_packs_json`, `presentation_mode`, `status`, `trip_count`, `max_trips`, " +
                    "`tokens_in`, `tokens_out`, `created_at_ms`, `updated_at_ms`) " +
                    "VALUES ('task-valid', 'task', 'user_dispatch', 'Existing Task', 'balanced', " +
                    "'[\"workspace\"]', 'internal_report', 'running', 2, 0, 10, 20, 1000, 1000)"
            )
            // Orphan task session must be removed before adding the FK.
            db.execSQL(
                "INSERT INTO `task_sessions` (`conversation_id`, `session_kind`, `trigger_source`, `title`, " +
                    "`model_tier`, `granted_packs_json`, `presentation_mode`, `status`, `trip_count`, `max_trips`, " +
                    "`tokens_in`, `tokens_out`, `created_at_ms`, `updated_at_ms`) " +
                    "VALUES ('task-orphan', 'task', 'user_dispatch', 'Orphan', 'balanced', " +
                    "'[]', 'internal_report', 'running', 0, 0, 0, 0, 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `task_artifacts` (`id`, `task_conversation_id`, `type`, `title`, `description`, `created_at_ms`) " +
                    "VALUES ('art-valid', 'task-valid', 'text', 'Report', 'Summary', 1000)"
            )
            db.execSQL(
                "INSERT INTO `task_artifacts` (`id`, `task_conversation_id`, `type`, `title`, `description`, `created_at_ms`) " +
                    "VALUES ('art-orphan', 'missing-task', 'text', 'Orphan', 'Summary', 1000)"
            )
            db.execSQL(
                "INSERT INTO `favorites` (`id`, `type`, `ref_key`, `ref_json`, `snapshot_json`, `created_at`, `updated_at`) " +
                    "VALUES ('fav-valid', 'node', 'node:conv-1:node-1', '{}', '', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `favorites` (`id`, `type`, `ref_key`, `ref_json`, `snapshot_json`, `created_at`, `updated_at`) " +
                    "VALUES ('fav-orphan', 'node', 'node:missing:node-1', '{}', '', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `telegram_chats` (`chatId`, `conversationId`, `createdAtMs`, `lastMessageAtMs`) " +
                    "VALUES (100, 'conv-1', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `telegram_chats` (`chatId`, `conversationId`, `createdAtMs`, `lastMessageAtMs`) " +
                    "VALUES (101, 'missing-conv', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `workflows` (`id`, `name`, `definitionJson`, `createdAtMs`, `updatedAtMs`) " +
                    "VALUES ('wf-1', 'Workflow', '{}', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `workflow_runs` (`workflowId`, `firedAtMs`, `status`, `durationMs`) " +
                    "VALUES ('wf-1', 1000, 'SUCCESS', 10)"
            )
            db.execSQL(
                "INSERT INTO `workflow_runs` (`workflowId`, `firedAtMs`, `status`, `durationMs`) " +
                    "VALUES ('wf-orphan', 1000, 'SUCCESS', 10)"
            )
            db.execSQL(
                "INSERT INTO `scheduled_jobs` (`id`, `name`, `assistantId`, `scheduleType`, `enabled`, `createdAtMs`) " +
                    "VALUES ('job-1', 'Job', '0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'once', 1, 1000)"
            )
            db.execSQL(
                "INSERT INTO `scheduled_job_runs` (`id`, `jobId`, `mode`, `scheduledAtMs`, `startedAtMs`, `outcome`) " +
                    "VALUES ('run-1', 'job-1', 'direct', 1000, 1000, 'success')"
            )
            db.execSQL(
                "INSERT INTO `scheduled_job_runs` (`id`, `jobId`, `mode`, `scheduledAtMs`, `startedAtMs`, `outcome`) " +
                    "VALUES ('run-orphan', 'missing-job', 'direct', 1000, 1000, 'success')"
            )
            db.execSQL(
                "INSERT INTO `agent_runs` (`id`, `kind`, `domain_id`, `status`, `created_at_ms`, `updated_at_ms`) " +
                    "VALUES ('run-ledger', 'cron', 'job-1:1000', 'running', 1000, 1000)"
            )
        }

        val db = helper.runMigrationsAndValidate(testDb, 34, true, Migration_33_34)
        try {
            // Existing valid task session survives with the persisted one-time packs default.
            db.query(
                "SELECT `title`, `granted_packs_json`, `one_time_packs_json`, `trip_count`, `tokens_in`, `tokens_out` " +
                    "FROM `task_sessions` WHERE `conversation_id` = 'task-valid'"
            ).use { c ->
                assertTrue("Existing task session row must survive migration", c.moveToFirst())
                assertEquals("Existing Task", c.getString(0))
                assertEquals("[\"workspace\"]", c.getString(1))
                assertEquals("[]", c.getString(2))
                assertEquals(2, c.getInt(3))
                assertEquals(10L, c.getLong(4))
                assertEquals(20L, c.getLong(5))
            }
            assertEquals("orphan task session removed", 0, count(db, "task_sessions", "conversation_id = 'task-orphan'"))
            assertEquals("valid artifact kept", 1, count(db, "task_artifacts", "id = 'art-valid'"))
            assertEquals("orphan artifact removed", 0, count(db, "task_artifacts", "id = 'art-orphan'"))
            assertEquals(
                "favorite conversation_id backfilled",
                "conv-1",
                string(db, "SELECT `conversation_id` FROM `favorites` WHERE `id` = 'fav-valid'"),
            )
            assertEquals("orphan favorite removed", 0, count(db, "favorites", "id = 'fav-orphan'"))
            assertEquals("valid telegram chat kept", 1, count(db, "telegram_chats", "chatId = 100"))
            assertEquals("orphan telegram chat removed", 0, count(db, "telegram_chats", "chatId = 101"))
            assertEquals("valid workflow run kept", 1, count(db, "workflow_runs", "workflowId = 'wf-1'"))
            assertEquals("orphan workflow run removed", 0, count(db, "workflow_runs", "workflowId = 'wf-orphan'"))
            assertEquals("valid scheduled run kept", 1, count(db, "scheduled_job_runs", "id = 'run-1'"))
            assertEquals("orphan scheduled run removed", 0, count(db, "scheduled_job_runs", "id = 'run-orphan'"))
            assertTrue(
                "agent_runs heartbeat_at_ms exists",
                hasColumn(db, "agent_runs", "heartbeat_at_ms"),
            )
            db.query("SELECT `heartbeat_at_ms` FROM `agent_runs` WHERE `id` = 'run-ledger'").use { c ->
                assertTrue(c.moveToFirst())
                assertTrue("legacy agent_run heartbeat defaults NULL", c.isNull(0))
            }

            // Cascades: FKs exist and deleting a conversation removes child rows.
            assertTrue(hasCascade(db, "task_sessions", "conversation_id", "ConversationEntity"))
            assertTrue(hasCascade(db, "task_artifacts", "task_conversation_id", "ConversationEntity"))
            assertTrue(hasCascade(db, "favorites", "conversation_id", "ConversationEntity"))
            assertTrue(hasCascade(db, "telegram_chats", "conversationId", "ConversationEntity"))
            assertTrue(hasCascade(db, "workflow_runs", "workflowId", "workflows"))
            assertTrue(hasCascade(db, "scheduled_job_runs", "jobId", "scheduled_jobs"))
            assertTrue(indexExists(db, "index_ConversationEntity_folder_id_is_pinned_update_at"))
            assertTrue(indexExists(db, "index_GenMediaEntity_create_at"))
            assertTrue(indexExists(db, "index_favorites_conversation_id"))
            assertTrue(indexExists(db, "index_telegram_chats_conversationId"))
            assertTrue(indexExists(db, "index_workflow_runs_workflowId"))
            assertTrue(indexExists(db, "index_scheduled_job_runs_jobId"))

            db.execSQL("PRAGMA foreign_keys=ON")
            db.execSQL("DELETE FROM `ConversationEntity` WHERE `id` = 'task-valid'")
            db.execSQL("DELETE FROM `ConversationEntity` WHERE `id` = 'conv-1'")
            assertEquals(0, count(db, "task_sessions", "conversation_id = 'task-valid'"))
            assertEquals(0, count(db, "task_artifacts", "id = 'art-valid'"))
            assertEquals(0, count(db, "favorites", "id = 'fav-valid'"))
            assertEquals(0, count(db, "telegram_chats", "chatId = 100"))
            db.execSQL("DELETE FROM `workflows` WHERE `id` = 'wf-1'")
            assertEquals(0, count(db, "workflow_runs", "workflowId = 'wf-1'"))
            db.execSQL("DELETE FROM `scheduled_jobs` WHERE `id` = 'job-1'")
            assertEquals(0, count(db, "scheduled_job_runs", "id = 'run-1'"))
        } finally {
            db.close()
        }
    }

    private fun tableExists(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String): Boolean =
        db.query("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf(table)).use {
            it.moveToFirst()
        }

    private fun hasColumn(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String, column: String): Boolean =
        db.query("PRAGMA table_info(`$table`)").use { c ->
            val idx = c.getColumnIndex("name")
            var found = false
            while (idx >= 0 && c.moveToNext()) found = found || c.getString(idx) == column
            found
        }

    private fun hasCascade(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        table: String,
        childColumn: String,
        parentTable: String,
    ): Boolean = db.query("PRAGMA foreign_key_list(`$table`)").use { c ->
        val parent = c.getColumnIndex("table")
        val from = c.getColumnIndex("from")
        val onDelete = c.getColumnIndex("on_delete")
        var found = false
        while (parent >= 0 && c.moveToNext()) {
            if (c.getString(parent) == parentTable &&
                c.getString(from) == childColumn &&
                c.getString(onDelete).equals("CASCADE", ignoreCase = true)
            ) found = true
        }
        found
    }

    private fun indexExists(db: androidx.sqlite.db.SupportSQLiteDatabase, name: String): Boolean =
        db.query("SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?", arrayOf(name)).use {
            it.moveToFirst()
        }

    private fun count(db: androidx.sqlite.db.SupportSQLiteDatabase, table: String, where: String): Int =
        db.query("SELECT COUNT(*) FROM `$table` WHERE $where").use { c ->
            check(c.moveToFirst())
            c.getInt(0)
        }

    private fun string(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String): String? =
        db.query(sql).use { c -> if (c.moveToFirst()) c.getString(0) else null }
}
