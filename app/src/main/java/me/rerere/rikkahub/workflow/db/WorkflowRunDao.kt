package me.rerere.rikkahub.workflow.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface WorkflowRunDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: WorkflowRunEntity): Long

    @Query("""
        SELECT * FROM workflow_runs
        WHERE workflowId = :workflowId
        ORDER BY firedAtMs DESC
        LIMIT :limit
    """)
    suspend fun lastN(workflowId: String, limit: Int): List<WorkflowRunEntity>

    /**
     * Trim the rows for [workflowId], called at the end of every fire. Real fires (SUCCESS /
     * FAILED) and skipped ones are bounded separately: [countCountedFiresSince] and
     * [lastActualFireAtMs] enforce the daily cap and the cooldown from the real fires, so skips
     * must never push them out, and [keepFires] must be at least the largest daily cap.
     */
    @Query("""
        DELETE FROM workflow_runs
        WHERE workflowId = :workflowId
          AND rowId NOT IN (
            SELECT rowId FROM workflow_runs
            WHERE workflowId = :workflowId AND status IN ('SUCCESS', 'FAILED')
            ORDER BY firedAtMs DESC, rowId DESC
            LIMIT :keepFires
          )
          AND rowId NOT IN (
            SELECT rowId FROM workflow_runs
            WHERE workflowId = :workflowId AND status NOT IN ('SUCCESS', 'FAILED')
            ORDER BY firedAtMs DESC, rowId DESC
            LIMIT :keepSkips
          )
    """)
    suspend fun trim(workflowId: String, keepFires: Int, keepSkips: Int)

    @Query("DELETE FROM workflow_runs WHERE workflowId = :workflowId")
    suspend fun deleteAllFor(workflowId: String): Int

    @Query("SELECT COUNT(*) FROM workflow_runs WHERE workflowId = :workflowId AND firedAtMs >= :sinceMs AND status IN ('SUCCESS', 'FAILED')")
    suspend fun countCountedFiresSince(workflowId: String, sinceMs: Long): Int

    /**
     * Most-recent firedAtMs of an actual fire (SUCCESS or FAILED) — excludes the SKIPPED_*
     * statuses. Used by the cooldown gate so that a tap during cooldown doesn't push the
     * cooldown window forward (the projected `lastRunAtMs` column on the workflow row is
     * updated for every attempt and is therefore unsuitable for cooldown gating).
     */
    @Query("SELECT firedAtMs FROM workflow_runs WHERE workflowId = :workflowId AND status IN ('SUCCESS', 'FAILED') ORDER BY firedAtMs DESC LIMIT 1")
    suspend fun lastActualFireAtMs(workflowId: String): Long?
}
