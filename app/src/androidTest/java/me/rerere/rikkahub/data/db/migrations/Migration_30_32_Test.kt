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
 * Instrumented migration tests for fork v30 and upstream v31 to v32.
 *
 * Issue #105: a database restored from an upstream 2.5.x backup can already carry
 * `workspaces.shell_compatibility_mode` (stamped v30 by `ImportedDatabaseReconciler` before it
 * learned about the column). The old `AutoMigration(from = 30, to = 31)` unconditionally
 * re-ADDed the column and crashed with "duplicate column name". This asserts:
 *  - a plain v30 database (no column yet) gains it after migrating to 32;
 *  - a v30 database whose `workspaces` table already has the column migrates to 32 without
 *    throwing, and does not end up with a duplicate column.
 */
@RunWith(AndroidJUnit4::class)
class Migration_30_32_Test {
    private val TEST_DB = "migration-30-32-test"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    fun migrate30To32_plainDatabase_addsShellCompatibilityModeColumn() {
        helper.createDatabase(TEST_DB, 30).use { db ->
            db.execSQL(
                "INSERT INTO scheduled_jobs(id,name,assistantId,scheduleType,enabled,createdAtMs,schedulePrecision) " +
                    "VALUES ('j','test','a','once',1,1000,'exact')"
            )
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 32, true, Migration_30_32)

        val cursor = db.query("SELECT * FROM workspaces LIMIT 0")
        val columns = cursor.columnNames.toList()
        cursor.close()

        assertTrue("workspaces should gain shell_compatibility_mode", columns.contains("shell_compatibility_mode"))
        db.query("SELECT schedulePrecision FROM scheduled_jobs WHERE id='j'").use {
            assertTrue(it.moveToFirst())
            assertEquals("exact", it.getString(0))
        }
        db.close()
    }

    @Test
    fun upstream31PreservesJobsAndShellModeAndAddsForkDefaults() {
        helper.createDatabase(TEST_DB, 31).use { db ->
            db.execSQL(
                "INSERT INTO scheduled_jobs(id,name,assistantId,scheduleType,enabled,createdAtMs) " +
                    "VALUES ('j','test','a','once',1,1000)"
            )
            db.execSQL(
                "INSERT INTO workspaces(id,name,root,shell_status,created_at,updated_at,shell_compatibility_mode) " +
                    "VALUES ('w','test','w','READY',1,2,1)"
            )
        }
        helper.runMigrationsAndValidate(TEST_DB, 32, true, Migration_31_32).use { db ->
            db.query("SELECT name,schedulePrecision FROM scheduled_jobs WHERE id='j'").use {
                assertTrue(it.moveToFirst())
                assertEquals("test", it.getString(0))
                assertEquals("flexible", it.getString(1))
            }
            db.query("SELECT sdcard_mode,shell_compatibility_mode FROM workspaces WHERE id='w'").use {
                assertTrue(it.moveToFirst())
                assertEquals("NONE", it.getString(0))
                assertEquals(1, it.getInt(1))
            }
        }
    }

    @Test
    fun migrate30To32_columnAlreadyPresent_migratesWithoutDuplicateColumnError() {
        helper.createDatabase(TEST_DB, 30).apply {
            // Simulates a database restored from an upstream 2.5.x backup that
            // ImportedDatabaseReconciler stamped straight to v30 before it already carried this
            // column (issue #105): the column exists even though the file is stamped at v30.
            execSQL("ALTER TABLE `workspaces` ADD COLUMN `shell_compatibility_mode` INTEGER NOT NULL DEFAULT 0")
            execSQL("ALTER TABLE `ConversationEntity` ADD COLUMN `chat_model_id` TEXT NOT NULL DEFAULT ''")
            execSQL(
                "CREATE TABLE conversation_compaction (conversation_id TEXT NOT NULL, summary TEXT NOT NULL, " +
                    "tail_start_node_id TEXT, source_end_node_id TEXT NOT NULL, summary_model_id TEXT NOT NULL, " +
                    "is_auto INTEGER NOT NULL, source_token_estimate INTEGER NOT NULL, created_at INTEGER NOT NULL, " +
                    "PRIMARY KEY(conversation_id), FOREIGN KEY(conversation_id) REFERENCES ConversationEntity(id) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(TEST_DB, 32, true, Migration_30_32)

        val cursor = db.query("SELECT * FROM workspaces LIMIT 0")
        val occurrences = cursor.columnNames.count { it == "shell_compatibility_mode" }
        cursor.close()

        assertTrue("shell_compatibility_mode should appear exactly once, not duplicated", occurrences == 1)
        db.close()
    }
}
