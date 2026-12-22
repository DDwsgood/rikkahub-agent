package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity

@Dao
interface ScheduledJobRunDao {
    @Query("SELECT * FROM scheduled_job_runs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ScheduledJobRunEntity?

    @Query("SELECT * FROM scheduled_job_runs WHERE jobId = :jobId ORDER BY startedAtMs DESC LIMIT :limit")
    suspend fun getRecent(jobId: String, limit: Int): List<ScheduledJobRunEntity>

    @Query("SELECT * FROM scheduled_job_runs WHERE jobId = :jobId ORDER BY startedAtMs DESC LIMIT :limit")
    fun observeRecent(jobId: String, limit: Int): Flow<List<ScheduledJobRunEntity>>

    @Query("SELECT * FROM scheduled_job_runs WHERE finishedAtMs IS NULL AND startedAtMs < :stalenessMs")
    suspend fun getStranded(stalenessMs: Long): List<ScheduledJobRunEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: ScheduledJobRunEntity)

    @Update
    suspend fun update(row: ScheduledJobRunEntity): Int

    /**
     * Trim history for a single job, retaining the [keep] most-recent successful rows and the
     * [keep] most-recent rows of every other outcome (both by startedAtMs). Runs at the end of
     * every fire so growth stays bounded, at no more than 2 * [keep] rows per job.
     *
     * History is display data only: max_runs is enforced against
     * [ScheduledJobEntity.runsSoFar][me.rerere.rikkahub.data.db.entity.ScheduledJobEntity.runsSoFar],
     * see [updateCountingSuccess].
     */
    @Query(
        "DELETE FROM scheduled_job_runs WHERE jobId = :jobId " +
            "AND id NOT IN (SELECT id FROM scheduled_job_runs WHERE jobId = :jobId " +
            "AND outcome = 'success' ORDER BY startedAtMs DESC LIMIT :keep) " +
            "AND id NOT IN (SELECT id FROM scheduled_job_runs WHERE jobId = :jobId " +
            "AND outcome <> 'success' ORDER BY startedAtMs DESC LIMIT :keep)"
    )
    suspend fun trim(jobId: String, keep: Int)

    @Query("DELETE FROM scheduled_job_runs WHERE jobId = :jobId")
    suspend fun deleteAllForJob(jobId: String)

    /**
     * Most-recent run row for a job whose scheduled slot is EXACTLY [slotMs] and whose
     * outcome is not a skip record ('concurrent_skip' / 'skipped_catchup'). Skip rows are
     * excluded so a newer concurrent_skip can never mask the real same-slot run row.
     * Used by the worker's duplicate-fire guard: for a natural slot, ANY such row means the
     * slot already executed (or is in flight), so a re-fire — in particular the exact-
     * backend safety backup, which may arrive well outside the short replay window — must
     * not execute the slot a second time.
     */
    @Query(
        "SELECT * FROM scheduled_job_runs WHERE jobId = :jobId AND scheduledAtMs = :slotMs " +
            "AND outcome NOT IN ('concurrent_skip', 'skipped_catchup') " +
            "ORDER BY startedAtMs DESC LIMIT 1"
    )
    suspend fun getMostRecentNonSkipForSlot(jobId: String, slotMs: Long): ScheduledJobRunEntity?

    @Query("UPDATE scheduled_jobs SET runsSoFar = runsSoFar + 1 WHERE id = :jobId")
    suspend fun incrementRunsSoFar(jobId: String)

    /**
     * Write the terminal [row] and, when a scheduled run turns successful, count it towards
     * max_runs in the same transaction. A row that is already 'success' is never counted again,
     * so committing the same run twice is harmless. Manual runs pass [isManual] and never count.
     */
    @Transaction
    suspend fun updateCountingSuccess(row: ScheduledJobRunEntity, isManual: Boolean): Int {
        val previous = getById(row.id) ?: return 0
        val updated = update(row)
        if (updated == 1 && !isManual && row.outcome == "success" && previous.outcome != "success") {
            incrementRunsSoFar(row.jobId)
        }
        return updated
    }
}
