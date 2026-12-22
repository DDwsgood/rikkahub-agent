package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity

@Dao
interface ScheduledJobDao {
    @Query("SELECT * FROM scheduled_jobs ORDER BY createdAtMs DESC")
    suspend fun getAll(): List<ScheduledJobEntity>

    @Query("SELECT * FROM scheduled_jobs ORDER BY createdAtMs DESC")
    fun observeAll(): Flow<List<ScheduledJobEntity>>

    @Query("SELECT * FROM scheduled_jobs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ScheduledJobEntity?

    @Query("SELECT * FROM scheduled_jobs WHERE enabled = 1")
    suspend fun getEnabled(): List<ScheduledJobEntity>

    // True upsert: Room inserts first and falls back to UPDATE on a primary-key conflict.
    // INSERT OR REPLACE would delete the parent row and cascade-delete scheduled_job_runs.
    @Upsert
    suspend fun upsert(job: ScheduledJobEntity)

    @Update
    suspend fun update(job: ScheduledJobEntity)

    /**
     * Edits and schedule transitions write whole rows from a snapshot, while a finishing run
     * may be counting itself. Keep the stored count so a stale snapshot cannot undo it.
     */
    @Transaction
    suspend fun upsertKeepingRunCount(job: ScheduledJobEntity) =
        upsert(job.copy(runsSoFar = getById(job.id)?.runsSoFar ?: job.runsSoFar))

    /** See [upsertKeepingRunCount]. */
    @Transaction
    suspend fun updateKeepingRunCount(job: ScheduledJobEntity) =
        update(job.copy(runsSoFar = getById(job.id)?.runsSoFar ?: job.runsSoFar))

    @Query("DELETE FROM scheduled_jobs WHERE id = :id")
    suspend fun deleteById(id: String)

    /**
     * Escapes `%`, `_` and the escape character itself in the user-supplied tag before
     * matching against the comma-joined `tags` column with an explicit ESCAPE clause.
     */
    @Query("SELECT * FROM scheduled_jobs WHERE " +
           "(:tag IS NULL OR (',' || COALESCE(tags,'') || ',') LIKE '%,' || " +
           "REPLACE(REPLACE(REPLACE(:tag, '!', '!!'), '%', '!%'), '_', '!_') || ',%' ESCAPE '!') AND " +
           "(:mode IS NULL OR mode = :mode) AND " +
           "(:enabledOrNull IS NULL OR enabled = :enabledOrNull) " +
           "ORDER BY createdAtMs DESC")
    suspend fun listFiltered(tag: String?, mode: String?, enabledOrNull: Boolean?): List<ScheduledJobEntity>
}
