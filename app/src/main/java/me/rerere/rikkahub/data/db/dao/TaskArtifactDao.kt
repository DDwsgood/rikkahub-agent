package me.rerere.rikkahub.data.db.dao

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity

/** Lightweight metadata projection omitting potentially large HTML/text `content` blobs. */
data class TaskArtifactMetaRow(
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "task_conversation_id") val taskConversationId: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "description") val description: String,
    @ColumnInfo(name = "uri_or_path") val uriOrPath: String?,
    @ColumnInfo(name = "mime_type") val mimeType: String?,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "expose_to_parent") val exposeToParent: Boolean = false,
)

/** Lightweight count projection per task conversation for drawer badges & filters. */
data class TaskArtifactCountRow(
    @ColumnInfo(name = "task_conversation_id") val taskConversationId: String,
    @ColumnInfo(name = "count") val count: Int,
)

@Dao
interface TaskArtifactDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(artifact: TaskArtifactEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(artifacts: List<TaskArtifactEntity>)

    @Query("SELECT * FROM task_artifacts WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TaskArtifactEntity?

    @Query("SELECT * FROM task_artifacts WHERE id = :id LIMIT 1")
    fun observeById(id: String): Flow<TaskArtifactEntity?>

    @Query("SELECT * FROM task_artifacts WHERE task_conversation_id = :taskConversationId ORDER BY created_at_ms ASC")
    suspend fun listForTask(taskConversationId: String): List<TaskArtifactEntity>

    @Query("SELECT * FROM task_artifacts WHERE task_conversation_id = :taskConversationId ORDER BY created_at_ms ASC")
    fun observeForTask(taskConversationId: String): Flow<List<TaskArtifactEntity>>

    @Query(
        "SELECT id, task_conversation_id, type, title, description, uri_or_path, mime_type, created_at_ms, expose_to_parent " +
            "FROM task_artifacts ORDER BY created_at_ms DESC LIMIT :limit"
    )
    fun observeRecentMeta(limit: Int = 40): Flow<List<TaskArtifactMetaRow>>

    @Query(
        "SELECT task_conversation_id, COUNT(*) AS count FROM task_artifacts GROUP BY task_conversation_id"
    )
    fun observeCountsByTask(): Flow<List<TaskArtifactCountRow>>

    @Query("DELETE FROM task_artifacts WHERE task_conversation_id = :taskConversationId")
    suspend fun deleteForTask(taskConversationId: String)
}
