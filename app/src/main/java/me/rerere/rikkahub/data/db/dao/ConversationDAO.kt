package me.rerere.rikkahub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.LightConversationEntity

data class HistorySessionKind(val id: String, val kind: String)

/**
 * Scratchpad and Task conversations are internal Bot bookkeeping threads, not regular user
 * conversations. Generic list/paging/search queries exclude them; History explicitly uses
 * [getAllLightIncludingPrivate] and joins [historyKinds] so its scratchpad/task tabs still work.
 */
private const val VISIBLE_CONVERSATION_FILTER =
    "NOT EXISTS (SELECT 1 FROM task_sessions ts WHERE ts.conversation_id = conversationentity.id " +
        "AND ts.session_kind IN ('scratchpad', 'task'))"

/**
 * Strict whitelist visibility used by assistant-scoped (Web) queries: a row is visible only
 * when it has no `task_sessions` row or its row is explicitly `main_bot`. Task, Scratchpad and
 * any unknown/future session kind stay private by default, matching `SessionKind.fromWire`'s
 * fallback-to-private semantics.
 */
private const val STRICT_VISIBLE_CONVERSATION_FILTER =
    "NOT EXISTS (SELECT 1 FROM task_sessions ts WHERE ts.conversation_id = conversationentity.id " +
        "AND COALESCE(ts.session_kind, '') != 'main_bot')"

@Dao
interface ConversationDAO {
    @Query("SELECT EXISTS(SELECT 1 FROM task_sessions WHERE conversation_id = :id AND session_kind IN ('scratchpad', 'task'))")
    suspend fun isPrivateSession(id: String): Boolean

    @Query("SELECT conversation_id AS id, session_kind AS kind FROM task_sessions")
    fun historyKinds(): Flow<List<HistorySessionKind>>

    @Query("SELECT * FROM conversationentity WHERE " + VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun getAll(): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE " + VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun getAllLight(): Flow<List<LightConversationEntity>>

    /** Unfiltered list for HistoryPage, which explicitly exposes Scratchpad/Task filters. */
    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity ORDER BY is_pinned DESC, update_at DESC")
    fun getAllLightIncludingPrivate(): Flow<List<LightConversationEntity>>

    @Query("SELECT * FROM conversationentity WHERE " + VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun getAllPaging(): PagingSource<Int, ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND " + STRICT_VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistant(assistantId: String): Flow<List<ConversationEntity>>

    /** Unfiltered assistant listing used only by bulk assistant deletion. */
    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC")
    suspend fun getAllConversationsOfAssistant(assistantId: String): List<ConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE assistant_id = :assistantId AND " + STRICT_VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistantPaging(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE assistant_id = :assistantId AND folder_id = '' AND " + STRICT_VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun getUnfiledConversationsOfAssistantPaging(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE folder_id = :folderId AND assistant_id = :assistantId AND " + STRICT_VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfFolderPaging(folderId: String, assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND " + VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC LIMIT :limit")
    suspend fun getRecentConversationsOfAssistant(assistantId: String, limit: Int): List<ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE update_at >= :cutoffMs AND " + VISIBLE_CONVERSATION_FILTER + " ORDER BY update_at DESC LIMIT :limit")
    suspend fun getConversationsUpdatedSince(cutoffMs: Long, limit: Int): List<ConversationEntity>

    @Query(
        """
        SELECT c.id, c.assistant_id as assistantId, c.title, c.is_pinned as isPinned,
               c.create_at as createAt, c.update_at as updateAt, c.folder_id as folderId
        FROM conversationentity c
        LEFT JOIN task_sessions ts ON c.id = ts.conversation_id
        WHERE c.assistant_id = :assistantId
          AND (ts.session_kind IS NULL OR ts.session_kind NOT IN ('scratchpad', 'task'))
        ORDER BY c.is_pinned DESC, c.update_at DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentConversationsOfAssistantLightExcludingScratchpads(
        assistantId: String,
        limit: Int,
    ): List<LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE title LIKE '%' || :searchText || '%' AND " + VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversations(searchText: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE title LIKE '%' || :searchText || '%' AND " + VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsPaging(searchText: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId AND title LIKE '%' || :searchText || '%' AND " + STRICT_VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistant(assistantId: String, searchText: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE assistant_id = :assistantId AND title LIKE '%' || :searchText || '%' AND " + STRICT_VISIBLE_CONVERSATION_FILTER + " ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistantPaging(assistantId: String, searchText: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    fun getConversationFlowById(id: String): Flow<ConversationEntity?>

    /**
     * Single-query ownership + visibility gate for Web conversation routes: returns the row
     * only when it belongs to [assistantId] and is not a private/unknown task session.
     */
    @Query("SELECT * FROM conversationentity WHERE id = :id AND assistant_id = :assistantId AND " + STRICT_VISIBLE_CONVERSATION_FILTER)
    suspend fun getVisibleConversationOfAssistant(id: String, assistantId: String): ConversationEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id AND assistant_id = :assistantId AND " + STRICT_VISIBLE_CONVERSATION_FILTER + ")")
    suspend fun existsVisibleConversationOfAssistant(id: String, assistantId: String): Boolean

    @Query("SELECT id FROM conversationentity")
    suspend fun getAllIds(): List<String>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    suspend fun getConversationById(id: String): ConversationEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id)")
    suspend fun existsById(id: String): Boolean

    @Insert
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    @Query("DELETE FROM conversationentity WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM conversationentity")
    suspend fun deleteAll()

    @Query("SELECT * FROM conversationentity WHERE is_pinned = 1 AND " + VISIBLE_CONVERSATION_FILTER + " ORDER BY update_at DESC")
    fun getPinnedConversations(): Flow<List<ConversationEntity>>

    @Query("UPDATE conversationentity SET is_pinned = :isPinned WHERE id = :id")
    suspend fun updatePinStatus(id: String, isPinned: Boolean)

    /** Toggle is_pinned atomically in a single UPDATE — avoids read→write TOCTOU. */
    @Query("UPDATE conversationentity SET is_pinned = NOT is_pinned WHERE id = :id")
    suspend fun togglePinStatus(id: String): Int

    @Query("SELECT is_pinned FROM conversationentity WHERE id = :id")
    suspend fun getPinnedState(id: String): Int?

    @Query("UPDATE conversationentity SET folder_id = :folderId WHERE id = :id")
    suspend fun updateFolderId(id: String, folderId: String)

    /** Atomic title update on an existing row only — never inserts deleted rows or overwrites nodes. */
    @Query("UPDATE conversationentity SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: String, title: String): Int

    /** Atomic conditional title update for non-forced auto-titling — only fills a blank title. */
    @Query("UPDATE conversationentity SET title = :title WHERE id = :id AND TRIM(title) = ''")
    suspend fun updateTitleIfBlank(id: String, title: String): Int

    /** Atomic suggestions update — auxiliary suggestion generation must never rewrite messages. */
    @Query("UPDATE conversationentity SET suggestions = :suggestions WHERE id = :id")
    suspend fun updateChatSuggestions(id: String, suggestions: String): Int

    /** Atomic conversation-scoped prompt injection update (single-column family, no node rewrite). */
    @Query("UPDATE conversationentity SET mode_injection_ids = :modeInjectionIds, lorebook_ids = :lorebookIds WHERE id = :id")
    suspend fun updateInjectionIds(id: String, modeInjectionIds: String, lorebookIds: String): Int

    @Query("UPDATE conversationentity SET custom_system_prompt = :prompt WHERE id = :id")
    suspend fun updateCustomSystemPrompt(id: String, prompt: String): Int

    @Query("UPDATE conversationentity SET workspace_cwd = :cwd WHERE id = :id")
    suspend fun updateWorkspaceCwd(id: String, cwd: String): Int

    @Query("UPDATE conversationentity SET folder_id = '' WHERE folder_id = :folderId")
    suspend fun clearFolder(folderId: String)

    @Query("SELECT COUNT(*) FROM conversationentity")
    suspend fun countAll(): Int

    @Query(
        "SELECT COUNT(*) FROM conversationentity c " +
            "LEFT JOIN task_sessions ts ON c.id = ts.conversation_id " +
            "WHERE ts.session_kind IS NULL OR ts.session_kind NOT IN ('scratchpad', 'task')"
    )
    suspend fun countVisibleConversations(): Int

    @Query(
        "SELECT strftime('%Y-%m-%d', create_at/1000, 'unixepoch', 'localtime') AS day, " +
            "COUNT(*) AS count " +
            "FROM conversationentity " +
            "WHERE create_at >= :startMillis AND " + VISIBLE_CONVERSATION_FILTER + " " +
            "GROUP BY day"
    )
    suspend fun getConversationCountPerDay(startMillis: Long): List<ConversationDayCount>
}

data class ConversationDayCount(val day: String, val count: Int)
