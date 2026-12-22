package me.rerere.rikkahub.workflow.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface WorkflowDao {

    @Query("SELECT * FROM workflows ORDER BY name COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<WorkflowEntity>>

    @Query("SELECT * FROM workflows ORDER BY name COLLATE NOCASE ASC")
    suspend fun listAll(): List<WorkflowEntity>

    @Query("SELECT * FROM workflows WHERE enabled = 1 ORDER BY name COLLATE NOCASE ASC")
    suspend fun listEnabled(): List<WorkflowEntity>

    @Query("SELECT * FROM workflows WHERE id = :id")
    suspend fun getById(id: String): WorkflowEntity?

    @Query("SELECT * FROM workflows WHERE id = :id")
    fun observeById(id: String): Flow<WorkflowEntity?>

    // True upsert: Room inserts first and falls back to UPDATE on a primary-key conflict.
    // INSERT OR REPLACE would delete the parent row and cascade-delete workflow_runs.
    @Upsert
    suspend fun upsert(entity: WorkflowEntity)

    @Query("DELETE FROM workflows WHERE id = :id")
    suspend fun deleteById(id: String): Int

    @Query("UPDATE workflows SET enabled = :enabled, definitionJson = :definitionJson, updatedAtMs = :updatedAtMs WHERE id = :id")
    suspend fun setEnabled(id: String, enabled: Boolean, definitionJson: String, updatedAtMs: Long): Int

    @Query("""
        UPDATE workflows
        SET lastRunAtMs = :firedAtMs,
            lastRunStatus = :status,
            lastRunError = :errorMessage,
            runsTodayCount = :runsTodayCount,
            runsTodayDate = :runsTodayDate
        WHERE id = :id
    """)
    suspend fun recordFire(
        id: String,
        firedAtMs: Long,
        status: String,
        errorMessage: String?,
        runsTodayCount: Int,
        runsTodayDate: String,
    ): Int
}
