package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity

/**
 * Web-scoped task feed queries. Visibility is evaluated in SQL before LIMIT/OFFSET so hidden
 * tasks (other assistants, private/unknown session parents, missing parents) can never crowd
 * out visible tasks and no per-row N+1 lookup is needed.
 */
@Dao
interface TaskWebDao {
    @Query(
        "SELECT ts.* FROM task_sessions ts " +
            "JOIN conversationentity c ON c.id = ts.parent_conversation_id " +
            "WHERE ts.session_kind = 'task' " +
            "AND ts.parent_conversation_id IS NOT NULL " +
            "AND c.assistant_id = :assistantId " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM task_sessions parent_ts WHERE parent_ts.conversation_id = c.id " +
            "AND COALESCE(parent_ts.session_kind, '') != 'main_bot'" +
            ") " +
            "ORDER BY ts.updated_at_ms DESC, ts.conversation_id DESC " +
            "LIMIT :limit OFFSET :offset"
    )
    suspend fun listVisibleTasksForAssistant(
        assistantId: String,
        limit: Int,
        offset: Int,
    ): List<TaskSessionEntity>

    @Query(
        "SELECT ts.* FROM task_sessions ts " +
            "JOIN conversationentity c ON c.id = ts.parent_conversation_id " +
            "WHERE ts.conversation_id = :taskId " +
            "AND ts.session_kind = 'task' " +
            "AND ts.parent_conversation_id IS NOT NULL " +
            "AND c.assistant_id = :assistantId " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM task_sessions parent_ts WHERE parent_ts.conversation_id = c.id " +
            "AND COALESCE(parent_ts.session_kind, '') != 'main_bot'" +
            ") " +
            "LIMIT 1"
    )
    suspend fun getVisibleTaskForAssistant(
        taskId: String,
        assistantId: String,
    ): TaskSessionEntity?
}
