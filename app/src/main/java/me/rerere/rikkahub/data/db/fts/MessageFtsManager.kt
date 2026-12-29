package me.rerere.rikkahub.data.db.fts

import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import java.time.Instant

data class MessageSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Instant,
    val snippet: String,
    val source: MessageSearchSource = MessageSearchSource.MESSAGE,
)

enum class MessageSearchSource(val wire: String) {
    MESSAGE("message"),
    TASK("task"),
    ARTIFACT("artifact"),
    MEMORY("memory");

    companion object {
        fun fromWire(value: String?): MessageSearchSource =
            entries.firstOrNull { it.wire == value } ?: MESSAGE
    }
}

enum class MessageSearchScope(val wire: String) {
    ALL("all"),
    MAIN_CHAT("main_chat"),
    TASKS("tasks"),
    ARTIFACTS("artifacts"),
    MEMORIES("memories");

    companion object {
        fun fromWire(value: String?): MessageSearchScope =
            entries.firstOrNull { it.wire == value } ?: ALL
    }
}

internal const val FTS_HIGHLIGHT_START = "\u0001"
internal const val FTS_HIGHLIGHT_END = "\u0002"

enum class MessageSearchSort(val orderBy: String) {
    RELEVANCE("message_fts.rank, message_fts.update_at DESC"),
    NEWEST_FIRST("message_fts.update_at DESC, message_fts.rank"),
    OLDEST_FIRST("message_fts.update_at ASC, message_fts.rank"),
}

private const val TAG = "MessageFtsManager"

/** Upper bound for one indexed row; keeps FTS size bounded while allowing tool outputs. */
internal const val MAX_INDEXED_TEXT = 32_000

private const val TASK_SESSION_MESSAGE_ID = "task_session"
private const val ARTIFACT_MESSAGE_ID_PREFIX = "artifact:"
private const val MEMORY_MESSAGE_ID_PREFIX = "memory:"

/**
 * Schema for the message_fts FTS5 virtual table. Defined here so the table-init path in
 * AppDatabaseFactory and the Doctor's "rebuild search index" repair path use the same DDL.
 * If the columns ever change, both the CREATE in AppDatabaseFactory and the INSERT in
 * [MessageFtsManager] need updating in lock-step.
 */
const val MESSAGE_FTS_CREATE_SQL = """
    CREATE VIRTUAL TABLE IF NOT EXISTS message_fts USING fts5(
        text,
        node_id UNINDEXED,
        message_id UNINDEXED,
        conversation_id UNINDEXED,
        title UNINDEXED,
        update_at UNINDEXED,
        tokenize = 'simple'
    )
"""

/**
 * Separate FTS table for long-term MemoryEntity notes. They are not tied to a message
 * conversation row, so they live beside message_fts and are merged into search results
 * under the Main Bot conversation target without polluting `deleteConversation` cleanup.
 */
const val MEMORY_FTS_CREATE_SQL = """
    CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5(
        text,
        memory_id UNINDEXED,
        owner UNINDEXED,
        title UNINDEXED,
        update_at UNINDEXED,
        tokenize = 'simple'
    )
"""

enum class FtsTable(val tableName: String) {
    MESSAGE("message_fts"),
    MEMORY("memory_fts"),
}

data class FtsResetResult(val tables: Set<FtsTable>)

private const val FTS_CORRUPT_PREFIX = "malformed inverted index for FTS5 table"

/**
 * Exact quick_check / integrity_check rows FTS5 emits for a malformed inverted index
 * (SQLite fts5 `fts5IntegrityMethod`). Deliberately an allow-list: unknown text, mixed main
 * database errors, or merely "ok" must not trigger an automatic DROP/rebuild.
 */
private val FTS_CORRUPT_PROBLEMS: Map<String, FtsTable> = mapOf(
    "$FTS_CORRUPT_PREFIX main.message_fts" to FtsTable.MESSAGE,
    "$FTS_CORRUPT_PREFIX main.memory_fts" to FtsTable.MEMORY,
)

/**
 * Returns the damaged FTS tables only when every non-"ok" problem row is a known
 * malformed-inverted-index error for message_fts and/or memory_fts. Returns null when there
 * is no FTS corruption evidence (including just ["ok"]) or any main-database problem.
 */
internal fun classifyOnlyFtsCorruption(problems: List<String>): Set<FtsTable>? {
    if (problems.isEmpty()) return null
    val tables = mutableSetOf<FtsTable>()
    for (problem in problems) {
        if (problem == "ok") continue
        val table = FTS_CORRUPT_PROBLEMS[problem] ?: return null
        tables += table
    }
    return tables.takeIf { it.isNotEmpty() }
}

/** Result of a full `PRAGMA integrity_check` used before any destructive recovery write. */
internal sealed interface FtsIntegrityState {
    data object Healthy : FtsIntegrityState
    data class OnlyFtsCorrupt(val tables: Set<FtsTable>) : FtsIntegrityState
    data class Unsafe(val problems: List<String>) : FtsIntegrityState
    data class CheckFailed(val cause: Throwable) : FtsIntegrityState
}

class MessageFtsManager(private val database: AppDatabase) {

    private val db get() = database.openHelper.writableDatabase

    /**
     * Drop and recreate both FTS virtual tables. Use this when SQLite reports a malformed
     * inverted index (PRAGMA integrity_check) — DELETE-from-FTS5 doesn't free corrupted index
     * pages, only DROP TABLE does. Safe because both are standalone search projections.
     */
    internal suspend fun dropAndRecreate() = database.withTransaction {
        dropAndRecreateFtsTablesLocked()
    }

    private fun dropAndRecreateFtsTablesLocked() {
        db.execSQL("DROP TABLE IF EXISTS message_fts")
        db.execSQL("DROP TABLE IF EXISTS memory_fts")
        db.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
        db.execSQL(MEMORY_FTS_CREATE_SQL.trimIndent())
    }

    /**
     * Runs a full `PRAGMA integrity_check` (not `quick_check`, which skips index/UNIQUE
     * consistency checks and can hide mixed main-database corruption) and classifies it with
     * the strict FTS-only allow-list. The explicit 1000-row limit still fails closed because
     * FTS5 reports at most one xIntegrity message per virtual table; a truncated result can
     * therefore never consist solely of allowed FTS rows.
     */
    internal suspend fun checkIntegrity(): FtsIntegrityState = withContext(Dispatchers.IO) {
        val problems = try {
            db.query("PRAGMA integrity_check(1000)").use { cursor ->
                buildList<String> { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "checkIntegrity: integrity_check failed", e)
            return@withContext FtsIntegrityState.CheckFailed(e)
        }
        if (problems == listOf("ok")) return@withContext FtsIntegrityState.Healthy
        val tables = classifyOnlyFtsCorruption(problems)
            ?: return@withContext FtsIntegrityState.Unsafe(problems)
        FtsIntegrityState.OnlyFtsCorrupt(tables)
    }

    /**
     * Low-level reset helper: runs full PRAGMA integrity_check and only when every reported
     * problem is an FTS5 malformed-inverted-index error for message_fts / memory_fts drops and
     * recreates both derived FTS tables in one transaction (FTS5 xDestroy removes the shadow
     * tables). This method does not persist a recovery marker by itself; production recovery in
     * SearchIndexMaintenance always commits a durable marker before calling [dropAndRecreate].
     * Returns null when the main database itself may be corrupt or the check/DDL fails: the
     * caller must rethrow and must not perform extra writes.
     */
    internal suspend fun resetIfOnlyIndexCorrupt(): FtsResetResult? {
        val state = checkIntegrity()
        val onlyFts = state as? FtsIntegrityState.OnlyFtsCorrupt ?: run {
            Log.e(TAG, "resetIfOnlyIndexCorrupt: not an FTS-only corruption: $state")
            return null
        }
        try {
            dropAndRecreate()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "resetIfOnlyIndexCorrupt: drop/recreate failed; file preserved", e)
            return null
        }
        Log.w(TAG, "resetIfOnlyIndexCorrupt: recreated FTS tables=${onlyFts.tables}")
        return FtsResetResult(onlyFts.tables)
    }

    suspend fun indexConversation(conversation: Conversation) =
        database.withTransaction { indexConversationLocked(conversation) }

    internal suspend fun indexConversationLocked(conversation: Conversation) = indexMessagesLocked(
        conversation.id.toString(), conversation.title, conversation.updateAt.toEpochMilli(), conversation.messageNodes,
    )

    internal suspend fun indexMessagesLocked(
        conversationId: String,
        title: String,
        updateAtMs: Long,
        nodes: List<MessageNode>,
    ) {
        db.execSQL("DELETE FROM message_fts WHERE conversation_id = ?", arrayOf(conversationId))
        // Source reads propagate failures so a rebuild never indexes a partial/empty projection
        // and silently clears its pending marker. In particular the privacy filter below must
        // not fail open if the task_sessions lookup fails.
        val taskSession = database.taskSessionDao().getById(conversationId)
        // Scratchpad conversations are private temporary threads: never expose their content
        // or metadata through the global full-text index.
        if (taskSession?.sessionKind == SessionKind.SCRATCHPAD.wire) {
            return
        }
        nodes.forEach { node ->
            val message = selectMessageForFts(node) ?: return@forEach
            val text = message.extractFtsText()
            if (text.isNotBlank()) {
                insertMessageRow(
                    text = text,
                    nodeId = node.id.toString(),
                    messageId = message.id.toString(),
                    conversationId = conversationId,
                    title = title,
                    updateAtMs = updateAtMs,
                )
            }
        }
        insertTaskSessionRow(conversationId, taskSession)
        insertArtifactRows(conversationId)
    }

    /**
     * Re-index only the task_session metadata row for a conversation. Called when TaskSession
     * title/summary/status changes so the FTS projection stays incremental.
     */
    suspend fun indexTaskSession(conversationId: String) = database.withTransaction {
        indexTaskSessionLocked(conversationId)
    }

    internal suspend fun indexTaskSessionLocked(conversationId: String) {
        val taskSession = database.taskSessionDao().getById(conversationId)
        if (taskSession == null) {
            deleteTaskSessionRow(conversationId)
            return
        }
        if (taskSession.sessionKind == SessionKind.SCRATCHPAD.wire) {
            // A conversation may have been inserted before its SCRATCHPAD TaskSession row;
            // purge any earlier message rows as soon as the session is classified private.
            db.execSQL("DELETE FROM message_fts WHERE conversation_id = ?", arrayOf(conversationId))
            return
        }
        deleteTaskSessionRow(conversationId)
        insertTaskSessionRow(conversationId, taskSession)
    }

    /**
     * Re-index only task_artifacts rows for a task conversation. Called after artifact
     * save/delete so rebuild and incremental paths produce identical rows.
     */
    suspend fun indexTaskArtifacts(taskConversationId: String) = database.withTransaction {
        indexTaskArtifactsLocked(taskConversationId)
    }

    /**
     * Rebuilds only the task_session/artifact projection for a conversation whose message
     * projection could not be constructed (for example malformed ConversationEntity metadata).
     * Reads only task_sessions/task_artifacts and the plain conversation title, never parsing
     * the unreadable conversation metadata. Scratchpad rows stay excluded.
     */
    internal suspend fun rebuildTaskSearchRowsForConversation(conversationId: String) =
        database.withTransaction {
            val taskSession = database.taskSessionDao().getById(conversationId)
            deleteTaskSessionRow(conversationId)
            deleteArtifactRows(conversationId)
            if (taskSession?.sessionKind == SessionKind.SCRATCHPAD.wire) return@withTransaction
            insertTaskSessionRow(conversationId, taskSession)
            insertArtifactRows(conversationId)
        }

    internal suspend fun indexTaskArtifactsLocked(taskConversationId: String) {
        deleteArtifactRows(taskConversationId)
        val taskSession = database.taskSessionDao().getById(taskConversationId)
        if (taskSession?.sessionKind == SessionKind.SCRATCHPAD.wire) return
        insertArtifactRows(taskConversationId)
    }

    /** Remove task metadata/artifact rows for a deleted task session (no Conversation row case). */
    suspend fun deleteTaskSearchRows(conversationId: String) = database.withTransaction {
        deleteTaskSessionRow(conversationId)
        deleteArtifactRows(conversationId)
    }

    /**
     * Re-index one MemoryEntity note. `memoryId = null` deletes nothing; deleted notes are
     * removed by [indexMemory] when the row is gone.
     */
    suspend fun indexMemory(memoryId: Int) = database.withTransaction {
        indexMemoryLocked(memoryId)
    }

    internal suspend fun indexMemoryLocked(memoryId: Int) {
        val id = memoryId.toString()
        db.execSQL("DELETE FROM memory_fts WHERE memory_id = ?", arrayOf(id))
        val memory = database.memoryDao().getMemoryById(memoryId) ?: return
        val text = buildMemoryFtsText(memory)
        if (text.isNotBlank()) {
            db.execSQL(
                "INSERT INTO memory_fts(text, memory_id, owner, title, update_at) VALUES (?, ?, ?, ?, ?)",
                arrayOf(
                    text,
                    id,
                    memory.assistantId,
                    memory.category,
                    memory.updatedAtMs.toString(),
                )
            )
        }
    }

    /** Full rebuild of memory_fts (used by rebuildAllIndexes / repairAndRebuildIndexes). */
    suspend fun syncAllMemories() = database.withTransaction {
        syncAllMemoriesLocked()
    }

    internal suspend fun syncAllMemoriesLocked() {
        db.execSQL("DELETE FROM memory_fts")
        val memories = database.memoryDao().getAllMemories()
        memories.forEach { memory ->
            val text = buildMemoryFtsText(memory)
            if (text.isNotBlank()) {
                db.execSQL(
                    "INSERT INTO memory_fts(text, memory_id, owner, title, update_at) VALUES (?, ?, ?, ?, ?)",
                    arrayOf(
                        text,
                        memory.id.toString(),
                        memory.assistantId,
                        memory.category,
                        memory.updatedAtMs.toString(),
                    )
                )
            }
        }
    }

    suspend fun deleteConversation(conversationId: String) = database.withTransaction {
        db.execSQL("DELETE FROM message_fts WHERE conversation_id = ?", arrayOf(conversationId))
    }

    /**
     * Updates the unindexed `title` metadata column in `message_fts` for all indexed messages of
     * [conversationId] without re-tokenizing text or rewriting `message_node` rows.
     */
    suspend fun updateConversationTitle(conversationId: String, title: String) = database.withTransaction {
        db.execSQL(
            "UPDATE message_fts SET title = ? WHERE conversation_id = ?",
            arrayOf(title, conversationId),
        )
    }

    suspend fun deleteAll() = database.withTransaction {
        db.execSQL("DELETE FROM message_fts")
        db.execSQL("DELETE FROM memory_fts")
    }

    /**
     * Indexes task sessions & artifacts that do not own a ConversationEntity row
     * (e.g. direct-mode scheduled tasks), so full index rebuilds never drop them.
     */
    suspend fun syncOrphanTaskSessions(indexedConversationIds: Set<String>) = database.withTransaction {
        // No 500-row cap: full rebuilds must include every orphan task session/artifact row.
        val tasks = database.taskSessionDao().listTasks(limit = Int.MAX_VALUE)
        tasks.forEach { task ->
            if (task.conversationId in indexedConversationIds) return@forEach
            if (task.sessionKind == SessionKind.SCRATCHPAD.wire) return@forEach
            deleteTaskSessionRow(task.conversationId)
            deleteArtifactRows(task.conversationId)
            insertTaskSessionRow(task.conversationId, task)
            insertArtifactRows(task.conversationId)
        }
    }

    suspend fun search(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: String? = null,
        visibleMainBotOnly: Boolean = false,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        require(!visibleMainBotOnly || assistantId != null) {
            "visibleMainBotOnly search requires an assistantId"
        }
        val results = mutableListOf<MessageSearchResult>()
        val assistantFilter = buildAssistantFilter(assistantId)
        val memoryOwnerFilter = buildMemoryOwnerFilter(assistantId)
        val visibilityFilter = if (visibleMainBotOnly) buildVisibleMainBotFilter() else ""
        val sql = buildSearchQuerySql(sort, assistantFilter, memoryOwnerFilter, visibilityFilter)
        val params = buildSearchQueryParams(keyword, assistantId)
        val cursor = db.query(sql, params)
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = it.getString(0),
                        messageId = it.getString(1),
                        conversationId = it.getString(2),
                        title = it.getString(3),
                        updateAt = Instant.ofEpochMilli(it.getLong(4)),
                        snippet = it.getString(5),
                        source = MessageSearchSource.fromWire(it.getString(6)),
                    )
                )
            }
        }
        results
    }

    /**
     * Scoped global search covering Main Bot messages, task sessions/messages (including
     * direct-mode scheduled tasks without a ConversationEntity row), task artifacts, and
     * long-term memory notes. Uses control-char snippet markers ([FTS_HIGHLIGHT_START] /
     * [FTS_HIGHLIGHT_END]) so literal `[...]` brackets in code/markdown are never mis-highlighted.
     */
    suspend fun searchScoped(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        scope: MessageSearchScope = MessageSearchScope.ALL,
        limit: Int = 80,
        assistantId: String? = null,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        val results = mutableListOf<MessageSearchResult>()
        val assistantFilter = buildAssistantFilter(assistantId)
        val memoryOwnerFilter = buildMemoryOwnerFilter(assistantId)
        val sql = buildScopedSearchQuerySql(
            sort = sort,
            scope = scope,
            limit = limit,
            assistantFilter = assistantFilter,
            memoryOwnerFilter = memoryOwnerFilter,
        )
        val params = buildScopedSearchQueryParams(
            keyword = keyword,
            scope = scope,
            assistantId = assistantId,
        )
        val cursor = db.query(sql, params)
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = it.getString(0),
                        messageId = it.getString(1),
                        conversationId = it.getString(2),
                        title = it.getString(3),
                        updateAt = Instant.ofEpochMilli(it.getLong(4)),
                        snippet = it.getString(5),
                        source = MessageSearchSource.fromWire(it.getString(6)),
                    )
                )
            }
        }
        results
    }

    private fun insertMessageRow(
        text: String,
        nodeId: String,
        messageId: String,
        conversationId: String,
        title: String,
        updateAtMs: Long,
    ) {
        db.execSQL(
            "INSERT INTO message_fts(text, node_id, message_id, conversation_id, title, update_at) VALUES (?, ?, ?, ?, ?, ?)",
            arrayOf(text, nodeId, messageId, conversationId, title, updateAtMs.toString())
        )
    }

    private fun deleteTaskSessionRow(conversationId: String) {
        db.execSQL(
            "DELETE FROM message_fts WHERE conversation_id = ? AND message_id = ?",
            arrayOf(conversationId, TASK_SESSION_MESSAGE_ID),
        )
    }

    private fun deleteArtifactRows(conversationId: String) {
        db.execSQL(
            "DELETE FROM message_fts WHERE conversation_id = ? AND message_id LIKE ?",
            arrayOf(conversationId, "$ARTIFACT_MESSAGE_ID_PREFIX%"),
        )
    }

    private suspend fun insertTaskSessionRow(conversationId: String, taskSession: TaskSessionEntity?) {
        if (taskSession == null || taskSession.sessionKind == SessionKind.SCRATCHPAD.wire) return
        val conversationTitle = database.conversationDao().getConversationById(conversationId)?.title
            ?: taskSession.title
        val text = buildTaskSessionFtsText(taskSession)
        if (text.isBlank()) return
        insertMessageRow(
            text = text,
            nodeId = conversationId,
            messageId = TASK_SESSION_MESSAGE_ID,
            conversationId = conversationId,
            title = conversationTitle,
            updateAtMs = taskSession.updatedAtMs,
        )
    }

    private suspend fun insertArtifactRows(conversationId: String) {
        val artifacts = database.taskArtifactDao().listForTask(conversationId)
        artifacts.forEach { artifact ->
            val text = buildArtifactFtsText(artifact)
            if (text.isNotBlank()) {
                insertMessageRow(
                    text = text,
                    nodeId = conversationId,
                    messageId = "$ARTIFACT_MESSAGE_ID_PREFIX${artifact.id}",
                    conversationId = conversationId,
                    title = artifact.title,
                    updateAtMs = artifact.createdAtMs,
                )
            }
        }
    }

    private fun buildMemoryFtsText(memory: MemoryEntity): String =
        memory.content.take(MAX_INDEXED_TEXT).replaceLoneSurrogates()

    companion object {
        internal fun buildAssistantFilter(assistantId: String?): String = if (assistantId != null) {
            """
            AND EXISTS (
                SELECT 1 FROM conversationentity AS conversation
                WHERE conversation.id = message_fts.conversation_id
                  AND conversation.assistant_id = ?
            )
            """.trimIndent()
        } else {
            ""
        }

        /**
         * Filters the memory branch by owner. Global library memories (`__global__`) are shared
         * across the single-Main-Bot architecture and remain visible, while private memories
         * owned by another assistant are excluded from assistant-scoped searches.
         */
        internal fun buildMemoryOwnerFilter(assistantId: String?): String = if (assistantId != null) {
            """
            AND (memory_fts.owner = ? OR memory_fts.owner = '__global__')
            """.trimIndent()
        } else {
            ""
        }

        /**
         * Whitelist visibility for Web/Main-Bot-scoped message search: excludes Task,
         * Scratchpad and any unknown/future session kind at the SQL layer (before LIMIT), not
         * by post-filtering already-truncated results. Requires no bound parameters.
         */
        internal fun buildVisibleMainBotFilter(): String =
            """
            AND NOT EXISTS (
                SELECT 1 FROM task_sessions AS ts_visible
                WHERE ts_visible.conversation_id = c.id
                  AND COALESCE(ts_visible.session_kind, '') != 'main_bot'
            )
            """.trimIndent()

        internal fun buildSearchQueryParams(keyword: String, assistantId: String?): Array<String> = buildList {
            add(keyword)
            if (assistantId != null) add(assistantId)
            add(MAIN_BOT_CONVERSATION_ID.toString()) // memory result node_id
            add(MAIN_BOT_CONVERSATION_ID.toString()) // memory result conversation_id
            add(keyword)
            if (assistantId != null) add(assistantId) // memory branch owner filter
        }.toTypedArray()

        internal fun buildSearchQuerySql(
            sort: MessageSearchSort,
            assistantFilter: String = "",
            memoryOwnerFilter: String = "",
            visibilityFilter: String = "",
        ): String = """
            SELECT message_fts.node_id, message_fts.message_id, message_fts.conversation_id,
                   message_fts.title, message_fts.update_at, message_fts.snippet, message_fts.source
            FROM (
                SELECT message_fts.node_id AS node_id, message_fts.message_id AS message_id,
                       message_fts.conversation_id AS conversation_id,
                       COALESCE(c.title, message_fts.title) AS title,
                       message_fts.update_at AS update_at,
                       simple_snippet(message_fts, 0, '[', ']', '...', 30) AS snippet,
                       message_fts.rank AS rank,
                       CASE
                           WHEN message_fts.message_id = 'task_session'
                                AND ts_meta.session_kind = 'task' THEN 'task'
                           WHEN message_fts.message_id LIKE 'artifact:%' THEN 'artifact'
                           ELSE 'message'
                       END AS source
                FROM message_fts
                INNER JOIN ConversationEntity AS c ON c.id = message_fts.conversation_id
                LEFT JOIN task_sessions AS ts_meta ON ts_meta.conversation_id = c.id
                WHERE message_fts.text MATCH jieba_query(?)
                  AND NOT EXISTS (SELECT 1 FROM task_sessions ts
                                  WHERE ts.conversation_id = c.id AND ts.session_kind = 'scratchpad')
                $visibilityFilter
                $assistantFilter
                UNION ALL
                SELECT ? AS node_id,
                       'memory:' || CAST(m.id AS TEXT) AS message_id,
                       ? AS conversation_id,
                       m.category AS title,
                       memory_fts.update_at AS update_at,
                       simple_snippet(memory_fts, 0, '[', ']', '...', 30) AS snippet,
                       memory_fts.rank AS rank,
                       'memory' AS source
                FROM memory_fts
                INNER JOIN memoryentity m ON m.id = CAST(memory_fts.memory_id AS INTEGER)
                WHERE memory_fts.text MATCH jieba_query(?)
                $memoryOwnerFilter
            ) AS message_fts
            ORDER BY ${sort.orderBy}
            LIMIT 50
        """.trimIndent()

        internal fun buildScopedSearchQueryParams(
            keyword: String,
            scope: MessageSearchScope,
            assistantId: String? = null,
        ): Array<String> = buildList {
            if (scope != MessageSearchScope.MEMORIES) {
                add(keyword)
                if (scope == MessageSearchScope.MAIN_CHAT) {
                    add(MAIN_BOT_CONVERSATION_ID.toString())
                }
                if (assistantId != null) add(assistantId)
            }
            if (scope == MessageSearchScope.ALL || scope == MessageSearchScope.MEMORIES) {
                add(MAIN_BOT_CONVERSATION_ID.toString())
                add(MAIN_BOT_CONVERSATION_ID.toString())
                add(keyword)
                if (assistantId != null) add(assistantId)
            }
        }.toTypedArray()

        internal fun buildScopedSearchQuerySql(
            sort: MessageSearchSort,
            scope: MessageSearchScope,
            limit: Int = 80,
            assistantFilter: String = "",
            memoryOwnerFilter: String = "",
        ): String {
            val safeLimit = limit.coerceIn(1, 200)
            val branches = mutableListOf<String>()
            if (scope != MessageSearchScope.MEMORIES) {
                val scopeClause = when (scope) {
                    MessageSearchScope.ALL -> ""
                    MessageSearchScope.MAIN_CHAT ->
                        "AND message_fts.conversation_id = ? " +
                            "AND message_fts.message_id != 'task_session' " +
                            "AND message_fts.message_id NOT LIKE 'artifact:%'"
                    MessageSearchScope.TASKS ->
                        "AND ts_meta.session_kind = 'task' " +
                            "AND message_fts.message_id NOT LIKE 'artifact:%'"
                    MessageSearchScope.ARTIFACTS ->
                        "AND message_fts.message_id LIKE 'artifact:%'"
                    MessageSearchScope.MEMORIES -> ""
                }
                branches += """
                    SELECT message_fts.node_id AS node_id,
                           message_fts.message_id AS message_id,
                           message_fts.conversation_id AS conversation_id,
                           CASE
                               WHEN message_fts.message_id LIKE 'artifact:%' THEN message_fts.title
                               ELSE COALESCE(NULLIF(c.title, ''), NULLIF(ts_meta.title, ''), message_fts.title)
                           END AS title,
                           message_fts.update_at AS update_at,
                           simple_snippet(message_fts, 0, char(1), char(2), '...', 30) AS snippet,
                           message_fts.rank AS rank,
                           CASE
                               WHEN message_fts.message_id = 'task_session'
                                    AND ts_meta.session_kind = 'task' THEN 'task'
                               WHEN message_fts.message_id LIKE 'artifact:%' THEN 'artifact'
                               ELSE 'message'
                           END AS source
                    FROM message_fts
                    LEFT JOIN ConversationEntity AS c ON c.id = message_fts.conversation_id
                    LEFT JOIN task_sessions AS ts_meta ON ts_meta.conversation_id = message_fts.conversation_id
                    WHERE message_fts.text MATCH jieba_query(?)
                      AND (c.id IS NOT NULL OR ts_meta.session_kind = 'task')
                      AND COALESCE(ts_meta.session_kind, '') != 'scratchpad'
                      $scopeClause
                    $assistantFilter
                """.trimIndent()
            }
            if (scope == MessageSearchScope.ALL || scope == MessageSearchScope.MEMORIES) {
                branches += """
                    SELECT ? AS node_id,
                           'memory:' || CAST(m.id AS TEXT) AS message_id,
                           ? AS conversation_id,
                           m.category AS title,
                           memory_fts.update_at AS update_at,
                           simple_snippet(memory_fts, 0, char(1), char(2), '...', 30) AS snippet,
                           memory_fts.rank AS rank,
                           'memory' AS source
                    FROM memory_fts
                    INNER JOIN memoryentity m ON m.id = CAST(memory_fts.memory_id AS INTEGER)
                    WHERE memory_fts.text MATCH jieba_query(?)
                    $memoryOwnerFilter
                """.trimIndent()
            }
            return """
                SELECT message_fts.node_id, message_fts.message_id, message_fts.conversation_id,
                       message_fts.title, message_fts.update_at, message_fts.snippet, message_fts.source
                FROM (
                    ${branches.joinToString("\nUNION ALL\n")}
                ) AS message_fts
                ORDER BY ${sort.orderBy}
                LIMIT $safeLimit
            """.trimIndent()
        }

        /** Only the active select_index variant belongs to the conversation; fall back to 0. */
        internal fun selectMessageForFts(node: MessageNode): UIMessage? {
            val index = node.selectIndex.takeIf { it in node.messages.indices } ?: 0
            return node.messages.getOrNull(index)
        }
    }
}

internal fun buildTaskSessionFtsText(task: TaskSessionEntity): String = buildList {
    if (task.title.isNotBlank()) add(task.title)
    task.summary?.takeIf { it.isNotBlank() }?.let { add(it) }
}.joinToString("\n").take(MAX_INDEXED_TEXT).replaceLoneSurrogates()

internal fun buildArtifactFtsText(artifact: TaskArtifactEntity): String = buildList {
    if (artifact.title.isNotBlank()) add(artifact.title)
    if (artifact.description.isNotBlank()) add(artifact.description)
    artifact.content?.takeIf { it.isNotBlank() }?.let { add(it) }
}.joinToString("\n").take(MAX_INDEXED_TEXT).replaceLoneSurrogates()

@Suppress("DEPRECATION")
private fun collectPartText(part: UIMessagePart, depth: Int = 0): String? {
    if (depth > 4) return null
    return when (part) {
        is UIMessagePart.Text -> part.text
        is UIMessagePart.Reasoning -> part.reasoning
        is UIMessagePart.Tool -> buildList {
            if (part.toolName.isNotBlank()) add(part.toolName)
            if (part.input.isNotBlank()) add(part.input)
            part.output.mapNotNullTo(this) { collectPartText(it, depth + 1) }
        }.joinToString("\n")
        is UIMessagePart.ServerTool -> buildList {
            if (part.toolName.isNotBlank()) add(part.toolName)
            part.input?.let { add(it.toString()) }
            part.output?.let { add(it.toString()) }
        }.joinToString("\n")
        is UIMessagePart.ToolCall -> listOf(part.toolName, part.arguments)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        is UIMessagePart.ToolResult -> listOf(part.toolName, part.content.toString(), part.arguments.toString())
            .filter { it.isNotBlank() }
            .joinToString("\n")
        else -> null
    }
}

internal fun UIMessage.extractFtsText(maxChars: Int = MAX_INDEXED_TEXT): String =
    parts.mapNotNull { part -> collectPartText(part)?.take(maxChars) }
        .joinToString("\n")
        .take(maxChars)
        .replaceLoneSurrogates()

@Suppress("unused")
private fun logSafe(message: String, error: Throwable? = null) {
    runCatching {
        if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
    }
}
