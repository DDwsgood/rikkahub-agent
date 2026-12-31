package me.rerere.rikkahub.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.migrations.Migration_28_29
import me.rerere.rikkahub.data.db.migrations.Migration_29_32
import me.rerere.rikkahub.data.db.migrations.Migration_30_32
import me.rerere.rikkahub.data.db.migrations.Migration_31_32
import me.rerere.rikkahub.data.db.migrations.Migration_32_33
import me.rerere.rikkahub.data.db.migrations.Migration_33_34
import me.rerere.rikkahub.data.db.migrations.Migration_34_35
import me.rerere.rikkahub.data.db.migrations.Migration_35_36
import me.rerere.rikkahub.data.db.migrations.Migration_36_37
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Regression test for issues #10 / #11: restoring an *upstream* RikkaHub 2.4.1 backup into the
 * fork crashed on the first launch after the import with
 * "duplicate column name: custom_system_prompt".
 *
 * Upstream 2.4.1 stamps its database at user_version 24, but its ConversationEntity already
 * carries custom_system_prompt / workspace_cwd / folder_id (upstream added them at its own
 * earlier versions). The fork's shared-schema-equivalent version is 27, so an un-reconciled restore
 * makes Room replay the fork's 24 -> 25 auto-migration, which re-ADDs custom_system_prompt and
 * crashes. The fork's shared tables at v27 are byte-for-byte identical to upstream's at v24, so
 * [ImportedDatabaseReconciler] adds the fork's v28 compaction table, stamps the file to v28, and
 * skips the replay.
 *
 * The test builds a faithful upstream-2.4.1 file (fork v28 shared schema, upstream's version +
 * identity, fork-only tables removed) and asserts:
 *  - without reconcile, opening it through Room reproduces the reported duplicate-column crash;
 *  - after reconcile, Room opens it cleanly, the seeded conversation survives, and every
 *    fork-only table exists and starts empty.
 */
@RunWith(AndroidJUnit4::class)
class ImportedDatabaseReconcilerTest {

    private val TEST_DB = "reconciler-upstream-241-test"

    // Upstream RikkaHub 2.4.1's actual stamp: user_version 24 plus its own (foreign) identity.
    private val UPSTREAM_VERSION = 24
    private val UPSTREAM_IDENTITY = "0ea1aaebfa031c7995c45a1e35822e1a"

    // Fork v35's stamp copied from app/schemas/me.rerere.rikkahub.data.db.AppDatabase/35.json.
    private val V35_VERSION = 35
    private val V35_IDENTITY = "e7dfbe3087129c3c5442e28fd8a790e4"

    private val FORK_ONLY_TABLES = listOf(
        "scheduled_jobs", "scheduled_job_runs", "ssh_hosts", "telegram_chats",
        "workflows", "workflow_runs", "agent_runs", "conversation_compaction",
    )

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun setUp() {
        context.deleteDatabase(TEST_DB)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(TEST_DB)
    }

    @Test
    fun withoutReconcile_upstream241Backup_reproducesDuplicateColumnCrash() {
        createUpstream241Backup(conversationId = "c1")

        val room = Room.databaseBuilder(context, AppDatabase::class.java, TEST_DB)
            .allowMainThreadQueries()
            .addMigrations(
                Migration_28_29,
                Migration_29_32,
                Migration_30_32,
                Migration_31_32,
                Migration_32_33,
                Migration_33_34,
                Migration_34_35,
                Migration_35_36,
                Migration_36_37,
            )
            .build()
        try {
            // Forcing the db open replays the 24 -> 25 auto-migration; this is where the
            // reported crash fired.
            room.openHelper.writableDatabase
                .query("SELECT COUNT(*) FROM ConversationEntity").use { it.moveToFirst() }
            fail("expected Room to crash replaying the 24 -> 25 migration on an upstream 2.4.1 file")
        } catch (expected: Throwable) {
            val chain = generateSequence<Throwable>(expected) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" | ")
            assertTrue(
                "expected a duplicate-column failure on custom_system_prompt, got: $chain",
                chain.contains("custom_system_prompt") || chain.contains("duplicate column"),
            )
        } finally {
            room.close()
        }
    }

    @Test
    fun afterReconcile_upstream241Backup_opensAndKeepsData() {
        createUpstream241Backup(conversationId = "c1")

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(TEST_DB))

        val room = Room.databaseBuilder(context, AppDatabase::class.java, TEST_DB)
            .allowMainThreadQueries()
            .build()
        try {
            val db = room.openHelper.writableDatabase // opens + validates now; no migration runs

            db.query("SELECT title FROM ConversationEntity WHERE id = 'c1'").use { c ->
                assertTrue("seeded conversation row should survive the restore", c.moveToFirst())
                assertEquals("hello", c.getString(0))
            }

            for (table in FORK_ONLY_TABLES) {
                db.query("SELECT COUNT(*) FROM `$table`").use { c ->
                    assertTrue("fork-only table $table should exist after reconcile", c.moveToFirst())
                    assertEquals("fork-only table $table should start empty", 0, c.getInt(0))
                }
            }
        } finally {
            room.close()
        }
    }

    @Test
    fun afterReconcile_forkV35Backup_swapsMessageNodeIndexAndPassesRoomValidation() {
        val room = Room.databaseBuilder(context, AppDatabase::class.java, TEST_DB)
            .allowMainThreadQueries()
            .build()
        try {
            val db = room.openHelper.writableDatabase
            db.execSQL(
                "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at) " +
                    "VALUES ('c-v35', '0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'hello', '[]', 1000, 1000)"
            )
            listOf("n0" to 0, "n1" to 1, "n2" to 1).forEach { (id, nodeIndex) ->
                db.execSQL(
                    "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index) " +
                        "VALUES (?, 'c-v35', ?, '[]', 0)",
                    arrayOf<Any?>(id, nodeIndex),
                )
            }
        } finally {
            room.close()
        }

        val dbFile = context.getDatabasePath(TEST_DB)
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            // Downgrade the fresh v36 file to the exact v35 shape for message_node.
            raw.execSQL("DROP INDEX IF EXISTS `index_message_node_conversation_id_node_index`")
            raw.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_message_node_conversation_id` " +
                    "ON `message_node` (`conversation_id`)"
            )
            raw.execSQL(
                "UPDATE room_master_table SET identity_hash = ? WHERE id = 42",
                arrayOf<Any?>(V35_IDENTITY),
            )
            raw.version = V35_VERSION
            raw.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }

        ImportedDatabaseReconciler.reconcileDatabaseFile(dbFile)

        // Opening without migrations validates both the v36 schema and the stamped identity hash.
        val reopened = Room.databaseBuilder(context, AppDatabase::class.java, TEST_DB)
            .allowMainThreadQueries()
            .build()
        try {
            val db = reopened.openHelper.writableDatabase
            val indexNames = db.query("PRAGMA index_list(`message_node`)").use { c ->
                val nameIdx = c.getColumnIndexOrThrow("name")
                buildList { while (c.moveToNext()) add(c.getString(nameIdx)) }
            }
            assertFalse(
                "legacy index must be removed after reconcile: $indexNames",
                indexNames.contains("index_message_node_conversation_id"),
            )
            assertTrue(
                "composite index must exist after reconcile: $indexNames",
                indexNames.contains("index_message_node_conversation_id_node_index"),
            )
            val columns = db.query("PRAGMA index_info(`index_message_node_conversation_id_node_index`)").use { c ->
                val seqIdx = c.getColumnIndexOrThrow("seqno")
                val nameIdx = c.getColumnIndexOrThrow("name")
                val entries = mutableListOf<Pair<Int, String>>()
                while (c.moveToNext()) entries += c.getInt(seqIdx) to c.getString(nameIdx)
                entries.sortedBy { it.first }.map { it.second }
            }
            assertEquals(listOf("conversation_id", "node_index"), columns)
            val nonUnique = db.query("PRAGMA index_list(`message_node`)").use { c ->
                val nameIdx = c.getColumnIndexOrThrow("name")
                val uniqueIdx = c.getColumnIndexOrThrow("unique")
                var found = false
                while (c.moveToNext()) {
                    if (c.getString(nameIdx) == "index_message_node_conversation_id_node_index") {
                        found = c.getInt(uniqueIdx) == 0
                    }
                }
                found
            }
            assertTrue("message_node composite index must be non-unique", nonUnique)
            val ids = db.query(
                "SELECT id FROM message_node WHERE conversation_id = 'c-v35' ORDER BY node_index, id"
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            assertEquals(listOf("n0", "n1", "n2"), ids)
            val plan = db.query(
                "EXPLAIN QUERY PLAN SELECT * FROM message_node WHERE conversation_id = 'c-v35' " +
                    "ORDER BY node_index ASC LIMIT 2 OFFSET 1"
            ).use { c ->
                val detailIdx = c.getColumnIndexOrThrow("detail")
                buildList { while (c.moveToNext()) add(c.getString(detailIdx)) }
            }
            assertTrue(
                "plan should use the composite index, got: $plan",
                plan.any { it.contains("index_message_node_conversation_id_node_index") },
            )
            assertFalse(
                "ordered paging must not need a temp B-tree, got: $plan",
                plan.any { it.contains("TEMP B-TREE", ignoreCase = true) },
            )
        } finally {
            reopened.close()
        }
    }

    @Test
    fun afterReconcile_upstreamBackupMissingShellCompatibilityColumn_endsStampedWithColumn() {
        createUpstream25xBackup(conversationId = "c2", withShellCompatibilityColumn = false)

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(TEST_DB))

        SQLiteDatabase.openDatabase(
            context.getDatabasePath(TEST_DB).absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { raw ->
            assertEquals(
                "reconcile should stamp the file to EXPECTED_VERSION",
                ImportedDatabaseReconciler.EXPECTED_VERSION,
                raw.version,
            )
            raw.rawQuery("PRAGMA table_info(`workspaces`)", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                val names = generateSequence { if (cursor.moveToNext()) cursor.getString(nameIndex) else null }.toList()
                assertEquals(
                    "shell_compatibility_mode should be backfilled exactly once",
                    1,
                    names.count { it == "shell_compatibility_mode" },
                )
            }
        }
    }

    @Test
    fun afterReconcile_upstreamBackupAlreadyHasShellCompatibilityColumn_isLeftIntact() {
        createUpstream25xBackup(conversationId = "c3", withShellCompatibilityColumn = true)

        ImportedDatabaseReconciler.reconcileDatabaseFile(context.getDatabasePath(TEST_DB))

        SQLiteDatabase.openDatabase(
            context.getDatabasePath(TEST_DB).absolutePath,
            null,
            SQLiteDatabase.OPEN_READONLY,
        ).use { raw ->
            assertEquals(ImportedDatabaseReconciler.EXPECTED_VERSION, raw.version)
            raw.rawQuery("PRAGMA table_info(`workspaces`)", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                val names = generateSequence { if (cursor.moveToNext()) cursor.getString(nameIndex) else null }.toList()
                assertEquals(
                    "a pre-existing shell_compatibility_mode column must not be duplicated",
                    1,
                    names.count { it == "shell_compatibility_mode" },
                )
            }
        }
    }

    /**
     * Writes a file that looks like an upstream RikkaHub 2.5.x backup: start from a genuine fork
     * v32 database (Room creates every table and stamps the v31 identity), seed a conversation,
     * then downgrade the file on disk by dropping the fork-only tables, stamping a foreign
     * (upstream) version + identity, and optionally stripping `workspaces.shell_compatibility_mode`
     * to reproduce a restore that predates the reconciler's issue #105 fix.
     */
    private fun createUpstream25xBackup(conversationId: String, withShellCompatibilityColumn: Boolean) {
        val room = Room.databaseBuilder(context, AppDatabase::class.java, TEST_DB)
            .allowMainThreadQueries()
            .build()
        try {
            room.openHelper.writableDatabase.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) " +
                    "VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>(conversationId, "hello", "[]", 1_000L, 1_000L),
            )
        } finally {
            room.close() // checkpoints WAL so the raw handle below sees a settled file
        }

        val dbFile = context.getDatabasePath(TEST_DB)
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            FORK_ONLY_TABLES.forEach { raw.execSQL("DROP TABLE IF EXISTS `$it`") }
            if (!withShellCompatibilityColumn) {
                // SQLite has no portable DROP COLUMN across the SQLite versions bundled with
                // every supported Android version, so rebuild the table without it instead.
                raw.execSQL("ALTER TABLE `workspaces` RENAME TO `workspaces_old`")
                raw.execSQL(
                    "CREATE TABLE `workspaces` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `root` TEXT NOT NULL, " +
                        "`shell_status` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, " +
                        "`last_access_at` INTEGER, `tool_approvals` TEXT NOT NULL DEFAULT '{}', PRIMARY KEY(`id`))"
                )
                raw.execSQL(
                    "INSERT INTO `workspaces` (id, name, root, shell_status, created_at, updated_at, last_access_at, tool_approvals) " +
                        "SELECT id, name, root, shell_status, created_at, updated_at, last_access_at, tool_approvals FROM `workspaces_old`"
                )
                raw.execSQL("DROP TABLE `workspaces_old`")
            }
            raw.execSQL(
                "UPDATE room_master_table SET identity_hash = ? WHERE id = 42",
                arrayOf<Any?>(UPSTREAM_IDENTITY),
            )
            raw.version = UPSTREAM_VERSION // an upstream-style stamp, below EXPECTED_VERSION
        }
    }

    /**
     * Writes a file that looks exactly like an upstream RikkaHub 2.4.1 backup: start from a
     * genuine fork v28 database (Room creates every table and stamps the v28 identity), seed a
     * conversation, then downgrade the file on disk by dropping the fork-only tables and
     * stamping upstream's user_version + identity.
     */
    private fun createUpstream241Backup(conversationId: String) {
        val room = Room.databaseBuilder(context, AppDatabase::class.java, TEST_DB)
            .allowMainThreadQueries()
            .build()
        try {
            room.openHelper.writableDatabase.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) " +
                    "VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any?>(conversationId, "hello", "[]", 1_000L, 1_000L),
            )
        } finally {
            room.close() // checkpoints WAL so the raw handle below sees a settled file
        }

        val dbFile = context.getDatabasePath(TEST_DB)
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            FORK_ONLY_TABLES.forEach { raw.execSQL("DROP TABLE IF EXISTS `$it`") }
            raw.execSQL(
                "UPDATE room_master_table SET identity_hash = ? WHERE id = 42",
                arrayOf<Any?>(UPSTREAM_IDENTITY),
            )
            raw.version = UPSTREAM_VERSION // PRAGMA user_version = 24
        }
    }
}
