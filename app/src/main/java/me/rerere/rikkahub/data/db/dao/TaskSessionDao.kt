package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity

@Dao
interface TaskSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TaskSessionEntity)

    @Query("SELECT * FROM task_sessions WHERE conversation_id = :conversationId LIMIT 1")
    suspend fun getById(conversationId: String): TaskSessionEntity?

    @Query("SELECT * FROM task_sessions WHERE conversation_id = :conversationId LIMIT 1")
    fun observeById(conversationId: String): Flow<TaskSessionEntity?>

    @Query("SELECT * FROM task_sessions WHERE session_kind = 'task' ORDER BY updated_at_ms DESC LIMIT :limit")
    fun observeTasksFlow(limit: Int = 200): Flow<List<TaskSessionEntity>>

    @Query("SELECT * FROM task_sessions WHERE session_kind = 'task' ORDER BY updated_at_ms DESC LIMIT :limit")
    suspend fun listTasks(limit: Int = 200): List<TaskSessionEntity>

    @Query(
        "SELECT * FROM task_sessions WHERE session_kind = 'task' " +
            "AND COALESCE(finished_at_ms, updated_at_ms) >= :sinceMs " +
            "ORDER BY COALESCE(finished_at_ms, updated_at_ms) DESC"
    )
    suspend fun listTasksSince(sinceMs: Long): List<TaskSessionEntity>

    @Query(
        "SELECT * FROM task_sessions WHERE session_kind = 'task' " +
            "AND status IN ('queued', 'running', 'awaiting_user', 'awaiting_approval') " +
            "ORDER BY CASE WHEN status IN ('awaiting_user', 'awaiting_approval') THEN 0 ELSE 1 END, updated_at_ms DESC"
    )
    fun observeActiveTasksFlow(): Flow<List<TaskSessionEntity>>

    @Query(
        "SELECT * FROM task_sessions WHERE session_kind = 'task' " +
            "AND status IN ('awaiting_user', 'awaiting_approval') " +
            "ORDER BY updated_at_ms DESC"
    )
    fun observeAwaitingTasksFlow(): Flow<List<TaskSessionEntity>>

    @Query("SELECT * FROM task_sessions WHERE session_kind = 'scratchpad' ORDER BY updated_at_ms DESC LIMIT :limit")
    fun observeScratchpadsFlow(limit: Int = 50): Flow<List<TaskSessionEntity>>

    @Query("SELECT conversation_id FROM task_sessions WHERE session_kind = 'scratchpad'")
    suspend fun listScratchpadIds(): List<String>

    @Query(
        "UPDATE task_sessions SET status = 'failed', summary = :reason, pending_request_json = NULL, " +
            "updated_at_ms = :nowMs, finished_at_ms = :nowMs " +
            "WHERE session_kind = 'task' AND status IN ('queued', 'running', 'awaiting_user', 'awaiting_approval') " +
            "AND created_at_ms < :createdBeforeMs AND updated_at_ms < :createdBeforeMs"
    )
    suspend fun markStaleActiveTasksInterrupted(
        reason: String,
        nowMs: Long,
        createdBeforeMs: Long = nowMs,
    ): Int

    @Query("UPDATE task_sessions SET title = :title, updated_at_ms = :updatedAtMs WHERE conversation_id = :conversationId")
    suspend fun updateTitle(conversationId: String, title: String, updatedAtMs: Long)

    @Query("UPDATE task_sessions SET status = :status, updated_at_ms = :updatedAtMs, finished_at_ms = :finishedAtMs WHERE conversation_id = :conversationId")
    suspend fun updateStatus(conversationId: String, status: String, updatedAtMs: Long, finishedAtMs: Long?)

    @Query("UPDATE task_sessions SET status = :status, pending_request_json = :pendingRequestJson, updated_at_ms = :updatedAtMs WHERE conversation_id = :conversationId")
    suspend fun updatePendingRequest(conversationId: String, status: String, pendingRequestJson: String?, updatedAtMs: Long)

    @Query("UPDATE task_sessions SET granted_packs_json = :grantedPacksJson, updated_at_ms = :updatedAtMs WHERE conversation_id = :conversationId")
    suspend fun updateGrantedPacks(conversationId: String, grantedPacksJson: String, updatedAtMs: Long)

    @Query(
        "UPDATE task_sessions SET granted_packs_json = :grantedPacksJson, " +
            "one_time_packs_json = :oneTimePacksJson, updated_at_ms = :updatedAtMs " +
            "WHERE conversation_id = :conversationId"
    )
    suspend fun updatePackGrants(
        conversationId: String,
        grantedPacksJson: String,
        oneTimePacksJson: String,
        updatedAtMs: Long,
    )

    @Query(
        "SELECT * FROM task_sessions WHERE session_kind = 'task' " +
            "AND status IN ('awaiting_user', 'awaiting_approval') ORDER BY updated_at_ms DESC"
    )
    suspend fun listAwaitingTasks(): List<TaskSessionEntity>

    @Query(
        "UPDATE task_sessions SET trip_count = :tripCount, tokens_in = :tokensIn, tokens_out = :tokensOut, " +
            "updated_at_ms = :updatedAtMs WHERE conversation_id = :conversationId AND agent_run_id IS :runId"
    )
    suspend fun updateProgress(
        conversationId: String, tripCount: Int, tokensIn: Long, tokensOut: Long, updatedAtMs: Long, runId: String?,
    )

    @Query("UPDATE task_sessions SET status = :status, summary = :summary, pending_request_json = NULL, updated_at_ms = :updatedAtMs, finished_at_ms = :finishedAtMs WHERE conversation_id = :conversationId")
    suspend fun markFinished(conversationId: String, status: String, summary: String?, updatedAtMs: Long, finishedAtMs: Long)

    @Query("DELETE FROM task_sessions WHERE conversation_id = :conversationId")
    suspend fun deleteById(conversationId: String)
}
