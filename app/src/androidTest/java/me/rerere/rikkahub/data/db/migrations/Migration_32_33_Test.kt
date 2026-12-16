package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real Android SQLite Room migration test validating v32 -> v33 ([Migration_32_33]):
 * - Existing `MemoryEntity` rows survive with defaults (`category='preferences'`, `pinned=0`, `updated_at_ms=0`, `source_task_id=NULL`)
 * - Existing `conversation_compaction` rows survive with new shadow compaction & watermark columns
 * - New `task_sessions` and `task_artifacts` tables + indices are created cleanly and match schema v33
 */
@RunWith(AndroidJUnit4::class)
class Migration_32_33_Test {

    private val testDb = "migration-32-33-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate32To33PreservesExistingDataAndCreatesBotTables() {
        helper.createDatabase(testDb, 32).use { db ->
            db.execSQL(
                "INSERT INTO `ConversationEntity` (`id`, `assistant_id`, `title`, `nodes`, `create_at`, `update_at`) " +
                    "VALUES ('conv-1', '0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'Legacy Chat', '[]', 1000, 2000)"
            )
            db.execSQL(
                "INSERT INTO `MemoryEntity` (`assistant_id`, `content`) " +
                    "VALUES ('0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'User prefers concise Chinese answers')"
            )
            db.execSQL(
                "INSERT INTO `conversation_compaction` (`conversation_id`, `summary`, `tail_start_node_id`, " +
                    "`source_end_node_id`, `summary_model_id`, `is_auto`, `source_token_estimate`, `created_at`) " +
                    "VALUES ('conv-1', 'Old summary', NULL, 'node-end-1', 'model-1', 1, 1500, 2000)"
            )
        }

        val db = helper.runMigrationsAndValidate(testDb, 33, true, Migration_32_33)

        // 1. MemoryEntity survived with v33 defaults
        db.query("SELECT `content`, `category`, `pinned`, `updated_at_ms`, `source_task_id` FROM `MemoryEntity`").use { c ->
            assertTrue("Existing memory row must survive migration", c.moveToFirst())
            assertEquals("User prefers concise Chinese answers", c.getString(0))
            assertEquals("preferences", c.getString(1))
            assertEquals(0, c.getInt(2))
            assertEquals(0L, c.getLong(3))
            assertTrue(c.isNull(4))
        }

        // 2. conversation_compaction survived with v33 shadow columns
        db.query(
            "SELECT `summary`, `micro_compact_watermark_node_id`, `pending_summary`, `pending_source_token_estimate` " +
                "FROM `conversation_compaction` WHERE `conversation_id` = 'conv-1'"
        ).use { c ->
            assertTrue("Existing compaction row must survive migration", c.moveToFirst())
            assertEquals("Old summary", c.getString(0))
            assertNull(c.getString(1))
            assertNull(c.getString(2))
            assertEquals(0, c.getInt(3))
        }

        // 3. task_sessions & task_artifacts exist and accept round-trip inserts
        db.execSQL(
            "INSERT INTO `task_sessions` (`conversation_id`, `session_kind`, `trigger_source`, `title`, " +
                "`model_tier`, `granted_packs_json`, `presentation_mode`, `status`, `trip_count`, `max_trips`, " +
                "`tokens_in`, `tokens_out`, `created_at_ms`, `updated_at_ms`) " +
                "VALUES ('task-1', 'task', 'user_dispatch', 'Test Task', 'balanced', '[]', 'internal_report', 'running', 1, 15, 100, 50, 1000, 1000)"
        )
        db.execSQL(
            "INSERT INTO `task_artifacts` (`id`, `task_conversation_id`, `type`, `title`, `description`, `created_at_ms`) " +
                "VALUES ('art-1', 'task-1', 'text', 'Report', 'Summary', 1000)"
        )
        db.query("SELECT `title`, `status` FROM `task_sessions` WHERE `conversation_id` = 'task-1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Test Task", c.getString(0))
            assertEquals("running", c.getString(1))
        }
        db.query("SELECT `title`, `type` FROM `task_artifacts` WHERE `id` = 'art-1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Report", c.getString(0))
            assertEquals("text", c.getString(1))
        }
        db.close()
    }
}
