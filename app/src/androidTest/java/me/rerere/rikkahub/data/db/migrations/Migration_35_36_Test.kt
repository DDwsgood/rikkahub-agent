package me.rerere.rikkahub.data.db.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real Android SQLite Room migration test validating v35 -> v36 ([Migration_35_36]):
 * - Replaces the legacy `message_node(conversation_id)` index with the non-unique
 *   `message_node(conversation_id, node_index)` index matching the v36 exported schema.
 * - Preserves every row, including duplicate `node_index` values and multiple conversations.
 * - Query plans for ordered/paged conversation loads use the composite index without a temp sort.
 * - Re-running the migration is idempotent.
 */
@RunWith(AndroidJUnit4::class)
class Migration_35_36_Test {

    private val testDb = "migration-35-36-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate35To36ReplacesMessageNodeIndexAndPreservesDuplicateRows() {
        helper.createDatabase(testDb, 35).use { db ->
            db.execSQL(
                "INSERT INTO `ConversationEntity` (`id`, `assistant_id`, `title`, `nodes`, `create_at`, `update_at`) " +
                    "VALUES ('conv-a', '0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'A', '[]', 1000, 1000)"
            )
            db.execSQL(
                "INSERT INTO `ConversationEntity` (`id`, `assistant_id`, `title`, `nodes`, `create_at`, `update_at`) " +
                    "VALUES ('conv-b', '0950e2dc-9bd5-4801-afa3-aa887aa36b4e', 'B', '[]', 2000, 2000)"
            )
            listOf(
                Triple("a0", "conv-a", 2),
                Triple("a1", "conv-a", 0),
                Triple("a2", "conv-a", 1),
                Triple("a3", "conv-a", 1),
                Triple("b0", "conv-b", 0),
                Triple("b1", "conv-b", 3),
            ).forEach { (id, conversationId, nodeIndex) ->
                db.execSQL(
                    "INSERT INTO `message_node` (`id`, `conversation_id`, `node_index`, `messages`, `select_index`) " +
                        "VALUES (?, ?, ?, ?, 0)",
                    arrayOf<Any?>(id, conversationId, nodeIndex, "[{\"id\":\"$id\"}]"),
                )
            }
            assertTrue("v35 fixture must start with the legacy index", indexExists(db, MESSAGE_NODE_V36_LEGACY_INDEX))
            assertFalse(indexExists(db, MESSAGE_NODE_V36_COMPOSITE_INDEX))
        }

        val db = helper.runMigrationsAndValidate(testDb, 36, true, Migration_35_36)
        try {
            assertFalse(
                "legacy single-column index must be dropped",
                indexExists(db, MESSAGE_NODE_V36_LEGACY_INDEX),
            )
            assertTrue(indexExists(db, MESSAGE_NODE_V36_COMPOSITE_INDEX))
            val index = messageNodeIndexInfo(db)
            assertFalse("composite index must remain non-unique", index.unique)
            assertEquals(listOf("conversation_id", "node_index"), index.columns)

            db.query(
                "SELECT `id`, `conversation_id`, `node_index`, `messages`, `select_index` " +
                    "FROM `message_node` ORDER BY `conversation_id`, `node_index`, `id`"
            ).use { c ->
                val rows = buildList {
                    while (c.moveToNext()) {
                        add(
                            listOf(
                                c.getString(0),
                                c.getString(1),
                                c.getInt(2).toString(),
                                c.getString(3),
                                c.getInt(4).toString(),
                            )
                        )
                    }
                }
                assertEquals(
                    listOf(
                        listOf("a1", "conv-a", "0", "[{\"id\":\"a1\"}]", "0"),
                        listOf("a2", "conv-a", "1", "[{\"id\":\"a2\"}]", "0"),
                        listOf("a3", "conv-a", "1", "[{\"id\":\"a3\"}]", "0"),
                        listOf("a0", "conv-a", "2", "[{\"id\":\"a0\"}]", "0"),
                        listOf("b0", "conv-b", "0", "[{\"id\":\"b0\"}]", "0"),
                        listOf("b1", "conv-b", "3", "[{\"id\":\"b1\"}]", "0"),
                    ),
                    rows,
                )
            }

            val query = "SELECT * FROM `message_node` WHERE `conversation_id` = ? " +
                "ORDER BY `node_index` ASC LIMIT 2 OFFSET 1"
            val plan = queryPlan(
                db,
                "EXPLAIN QUERY PLAN SELECT * FROM `message_node` WHERE `conversation_id` = 'conv-a' " +
                    "ORDER BY `node_index` ASC LIMIT 2 OFFSET 1",
            )
            assertTrue(
                "query plan should use $MESSAGE_NODE_V36_COMPOSITE_INDEX, got: $plan",
                plan.any { it.contains(MESSAGE_NODE_V36_COMPOSITE_INDEX) },
            )
            assertFalse(
                "ordered paging must not need a temp B-tree, got: $plan",
                plan.any { it.contains("TEMP B-TREE", ignoreCase = true) },
            )

            val pageIds = db.query(query, arrayOf<Any?>("conv-a")).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("id"))) }
            }
            assertEquals(2, pageIds.size)

            val orderedIds = db.query(
                "SELECT `id` FROM `message_node` WHERE `conversation_id` = ? ORDER BY `node_index` ASC",
                arrayOf<Any?>("conv-a"),
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            assertEquals(setOf("a0", "a1", "a2", "a3"), orderedIds.toSet())
            assertEquals("a1", orderedIds.first())
            assertEquals("a0", orderedIds.last())

            // Re-running the migration must be a no-op on both index and rows.
            Migration_35_36.migrate(db)
            assertFalse(indexExists(db, MESSAGE_NODE_V36_LEGACY_INDEX))
            assertTrue(indexExists(db, MESSAGE_NODE_V36_COMPOSITE_INDEX))
            assertEquals(6, countRows(db, "message_node"))
        } finally {
            db.close()
        }
    }

    private data class IndexInfo(val unique: Boolean, val columns: List<String>)

    private fun messageNodeIndexInfo(db: SupportSQLiteDatabase): IndexInfo {
        val unique = db.query("PRAGMA index_list(`message_node`)").use { c ->
            val nameIdx = c.getColumnIndexOrThrow("name")
            val uniqueIdx = c.getColumnIndexOrThrow("unique")
            var found: Boolean? = null
            while (c.moveToNext()) {
                if (c.getString(nameIdx) == MESSAGE_NODE_V36_COMPOSITE_INDEX) {
                    found = c.getInt(uniqueIdx) != 0
                }
            }
            requireNotNull(found) { "missing $MESSAGE_NODE_V36_COMPOSITE_INDEX in PRAGMA index_list" }
        }
        val columns = db.query("PRAGMA index_info(`$MESSAGE_NODE_V36_COMPOSITE_INDEX`)").use { c ->
            val seqIdx = c.getColumnIndexOrThrow("seqno")
            val nameIdx = c.getColumnIndexOrThrow("name")
            val entries = mutableListOf<Pair<Int, String>>()
            while (c.moveToNext()) entries += c.getInt(seqIdx) to c.getString(nameIdx)
            entries.sortedBy { it.first }.map { it.second }
        }
        return IndexInfo(unique, columns)
    }

    private fun indexExists(db: SupportSQLiteDatabase, name: String): Boolean =
        db.query(
            "SELECT 1 FROM sqlite_master WHERE type = 'index' AND tbl_name = 'message_node' AND name = ?",
            arrayOf(name),
        ).use { it.moveToFirst() }

    private fun queryPlan(db: SupportSQLiteDatabase, sql: String): List<String> =
        db.query(sql).use { c ->
            val detailIdx = c.getColumnIndexOrThrow("detail")
            buildList { while (c.moveToNext()) add(c.getString(detailIdx)) }
        }

    private fun countRows(db: SupportSQLiteDatabase, table: String): Int =
        db.query("SELECT COUNT(*) FROM `$table`").use { c ->
            check(c.moveToFirst())
            c.getInt(0)
        }
}
