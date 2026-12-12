package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies the hand-written 29→32 migration ([Migration_29_32]) on a fork v29 file: the
 * workspaces table gains `sdcard_mode` (entity default 'NONE') and
 * `shell_compatibility_mode`, ConversationEntity gains `chat_model_id`, and the
 * `conversation_compaction` table is created. There is no auto-migration for this step
 * because the fork and upstream shipped different schemas under the same version numbers.
 */
@RunWith(AndroidJUnit4::class)
class Migration_29_32_Test {

    private val testDb = "migration-29-32-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun existingWorkspaceKeepsDataAndGainsSdcardModeDefault() {
        helper.createDatabase(testDb, 29).use { db ->
            // A v29 workspace row exactly as the fork writes it (tool_approvals default included)
            db.execSQL(
                "INSERT INTO `workspaces` (`id`, `name`, `root`, `shell_status`, " +
                    "`created_at`, `updated_at`, `last_access_at`, `tool_approvals`) VALUES " +
                    "('ws-1', 'Main', 'ws-1', 'READY', 1000, 2000, NULL, '{}')"
            )
        }

        val db = helper.runMigrationsAndValidate(testDb, 32, true, Migration_29_32)

        val conversationColumns = db.query("SELECT * FROM ConversationEntity LIMIT 0").use { it.columnNames.toList() }
        assertTrue(conversationColumns.contains("chat_model_id"))
        val workspaceColumns = db.query("SELECT * FROM workspaces LIMIT 0").use { it.columnNames.toList() }
        assertTrue(workspaceColumns.contains("shell_compatibility_mode"))
        val tables = db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'conversation_compaction'").use { it.moveToFirst() }
        assertTrue(tables)

        // The column must exist with the entity default, and the existing row reads back NONE.
        val cursor = db.query("SELECT `sdcard_mode` FROM `workspaces` WHERE `id` = 'ws-1'")
        assertTrue("workspace row must survive the migration", cursor.moveToFirst())
        assertEquals("NONE", cursor.getString(0))
        cursor.close()

        // Rows inserted after the migration also carry the default.
        db.execSQL(
            "INSERT INTO `workspaces` (`id`, `name`, `root`, `shell_status`, " +
                "`created_at`, `updated_at`) VALUES ('ws-2', 'Second', 'ws-2', 'DISABLED', 3000, 3000)"
        )
        val fresh = db.query("SELECT `sdcard_mode` FROM `workspaces` WHERE `id` = 'ws-2'")
        assertTrue(fresh.moveToFirst())
        assertEquals("NONE", fresh.getString(0))
        fresh.close()

        // An explicit mode round-trips through the column.
        db.execSQL("UPDATE `workspaces` SET `sdcard_mode` = 'READ_ONLY' WHERE `id` = 'ws-2'")
        val updated = db.query("SELECT `sdcard_mode` FROM `workspaces` WHERE `id` = 'ws-2'")
        assertTrue(updated.moveToFirst())
        assertEquals("READ_ONLY", updated.getString(0))
        updated.close()

        db.close()
    }
}