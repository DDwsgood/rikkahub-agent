package me.rerere.rikkahub.data.db.migrations

import android.util.Log
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

private const val TAG = "Migration_35_36"

internal const val MESSAGE_NODE_V36_LEGACY_INDEX = "index_message_node_conversation_id"
internal const val MESSAGE_NODE_V36_COMPOSITE_INDEX = "index_message_node_conversation_id_node_index"

/**
 * Exact idempotent DDL shared by [Migration_35_36] and
 * [me.rerere.rikkahub.data.db.ImportedDatabaseReconciler]. Both statements are safe to
 * re-run: the legacy index may already be gone and the composite index may already exist.
 */
internal val MESSAGE_NODE_V36_UPGRADE_SQL: List<String> = listOf(
    "DROP INDEX IF EXISTS `index_message_node_conversation_id`",
    "CREATE INDEX IF NOT EXISTS `index_message_node_conversation_id_node_index` " +
        "ON `message_node` (`conversation_id`, `node_index`)",
)

/**
 * v35 -> v36:
 *  - Replaces the `message_node(conversation_id)` index with the non-unique composite
 *    `message_node(conversation_id, node_index)` index so conversation loading/paging can
 *    satisfy `WHERE conversation_id = ? ORDER BY node_index` without a temp B-tree sort.
 *
 * Non-unique intentionally: legacy data may contain duplicate `node_index` rows per
 * conversation and the migration must not reject or alter them. Only index DDL runs here;
 * no table rows are touched. Idempotent for restored/reconciled databases.
 */
val Migration_35_36 = object : Migration(35, 36) {
    override fun migrate(db: SupportSQLiteDatabase) {
        Log.i(TAG, "migrate: start migrate from 35 to 36")
        db.beginTransaction()
        try {
            MESSAGE_NODE_V36_UPGRADE_SQL.forEach(db::execSQL)
            db.setTransactionSuccessful()
            Log.i(TAG, "migrate: migrate from 35 to 36 success")
        } finally {
            db.endTransaction()
        }
    }
}
