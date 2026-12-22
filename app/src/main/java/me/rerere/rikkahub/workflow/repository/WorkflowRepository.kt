package me.rerere.rikkahub.workflow.repository

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity
import me.rerere.rikkahub.workflow.model.WorkflowConstants
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowJson
import me.rerere.rikkahub.workflow.model.WorkflowRun
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import java.time.Instant
import java.time.ZoneId

/**
 * Phase 12 — single repository covering workflows + run history. The JSON blob in
 * [WorkflowEntity.definitionJson] is the source of truth — projected columns are derived.
 *
 * Phase-17 stability — the JSON parse is hot. Every Room emission re-fetches all rows; with
 * heavy fire rates and projection-only updates (lastRunAtMs / runsTodayCount) the parser
 * was running thousands of times an hour for ~16KB blobs that hadn't actually changed.
 * The audit measured 100 parses/min for one `@every 60s` workflow with two subscribers.
 *
 * Cache strategy: keyed on `(id, updatedAtMs)`. Projection-only writes don't bump
 * updatedAtMs (Phase 12 deliberately decoupled them from the JSON), so the cache hits.
 * Bounded to 200 entries — far above realistic workflow count and survives normal churn.
 */
class WorkflowRepository(
    private val workflowDao: WorkflowDao,
    private val workflowRunDao: WorkflowRunDao,
    private val database: RoomDatabase? = null,
) {

    data class Loaded(val entity: WorkflowEntity, val definition: WorkflowDefinition)

    private val writeMutex = Mutex()

    private suspend fun <T> inTransaction(block: suspend () -> T): T =
        if (database != null) database.withTransaction { block() } else block()

    /** (id, updatedAtMs) → parsed definition. */
    private val parseCache = androidx.collection.LruCache<String, Pair<Long, WorkflowDefinition>>(200)

    private fun parseCached(row: WorkflowEntity): WorkflowDefinition? {
        val cached = parseCache.get(row.id)
        if (cached != null && cached.first == row.updatedAtMs) return cached.second
        val parsed = WorkflowJson.parseStored(row.definitionJson) ?: return null
        parseCache.put(row.id, row.updatedAtMs to parsed)
        return parsed
    }

    fun observeAll(): Flow<List<Loaded>> = workflowDao.observeAll().map { rows ->
        rows.mapNotNull { row -> parseCached(row)?.let { Loaded(row, it) } }
    }

    fun observeById(id: String): Flow<Loaded?> = workflowDao.observeById(id).map { row ->
        row?.let { parseCached(it)?.let { def -> Loaded(it, def) } }
    }

    suspend fun listAll(): List<Loaded> =
        workflowDao.listAll().mapNotNull { row ->
            parseCached(row)?.let { Loaded(row, it) }
        }

    suspend fun listEnabled(): List<Loaded> =
        workflowDao.listEnabled().mapNotNull { row ->
            parseCached(row)?.let { Loaded(row, it) }
        }

    suspend fun getById(id: String): Loaded? = workflowDao.getById(id)?.let { row ->
        parseCached(row)?.let { Loaded(row, it) }
    }

    /** Insert or update a workflow. Updates [definitionJson] from the canonical encoder. */
    suspend fun upsert(definition: WorkflowDefinition) = writeMutex.withLock {
        inTransaction {
            val entity = WorkflowEntity(
                id = definition.id,
                name = definition.name,
                description = definition.description,
                enabled = definition.enabled,
                definitionJson = WorkflowJson.encode(definition),
                createdAtMs = definition.createdAtMs,
                updatedAtMs = definition.updatedAtMs,
            )
            val existing = workflowDao.getById(definition.id)
            val merged = if (existing != null) entity.copy(
                createdAtMs = existing.createdAtMs,    // creation time is immutable
                lastRunAtMs = existing.lastRunAtMs,
                lastRunStatus = existing.lastRunStatus,
                lastRunError = existing.lastRunError,
                runsTodayCount = existing.runsTodayCount,
                runsTodayDate = existing.runsTodayDate,
            ) else entity
            workflowDao.upsert(merged)
        }
    }

    suspend fun setEnabled(id: String, enabled: Boolean) = writeMutex.withLock {
        var updatedRows = 0
        inTransaction {
            val existing = workflowDao.getById(id) ?: return@inTransaction
            val now = System.currentTimeMillis()
            val updatedJson = WorkflowJson.withEnabled(existing.definitionJson, enabled, now)
                ?: existing.definitionJson
            updatedRows = workflowDao.setEnabled(id, enabled, updatedJson, now)
        }
        // The parse cache is keyed by (id, updatedAtMs); invalidate explicitly so a same-
        // millisecond toggle can never serve a stale definition.enabled value.
        if (updatedRows > 0) parseCache.remove(id)
        updatedRows
    }

    /** Delete the workflow row and its run history atomically under the repository write lock. */
    suspend fun deleteCascading(id: String): Boolean = writeMutex.withLock {
        val deleted = inTransaction {
            workflowRunDao.deleteAllFor(id)
            workflowDao.deleteById(id) > 0
        }
        // Drop the per-workflow lock from the engine so its in-memory map can't grow
        // unbounded across LLM-driven create/delete churn. Resolved lazily because the
        // engine and repository have a circular DI relationship.
        if (deleted) {
            parseCache.remove(id)
            runCatching { engineRef?.forgetWorkflow(id) }
        }
        deleted
    }

    @Volatile private var engineRef: me.rerere.rikkahub.workflow.execution.WorkflowEngine? = null
    /**
     * Set by the DI module after both singletons exist — workaround for the circular
     * Engine-needs-Repo / Repo-needs-Engine dependency. The repository owns delete; it has
     * to notify the engine to drop in-memory caches.
     */
    fun bindEngine(engine: me.rerere.rikkahub.workflow.execution.WorkflowEngine) {
        engineRef = engine
    }

    /**
     * Record a fire — write a [WorkflowRunEntity] history row, update the projected
     * last-run columns + daily counter on the workflow, and trim history to
     * [WorkflowConstants.MAX_FIRES_HISTORY] fires and [WorkflowConstants.MAX_SKIPS_HISTORY] skips.
     */
    suspend fun recordFire(
        workflowId: String,
        firedAtMs: Long,
        status: WorkflowRunStatus,
        durationMs: Long,
        errorMessage: String?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ) = writeMutex.withLock {
        val truncatedErr = errorMessage?.take(WorkflowConstants.MAX_ERROR_LENGTH)
        inTransaction {
            workflowRunDao.insert(WorkflowRunEntity(
                workflowId = workflowId,
                firedAtMs = firedAtMs,
                status = status.name,
                durationMs = durationMs,
                errorMessage = truncatedErr,
            ))
            // Daily-cap counter: only counted if the fire was real (SUCCESS or FAILED). Skip
            // statuses don't count, per spec.
            val countsTowardCap = status == WorkflowRunStatus.SUCCESS || status == WorkflowRunStatus.FAILED
            // The day the run fired, matching the cap query, even if it finished after midnight.
            val today = Instant.ofEpochMilli(firedAtMs).atZone(zoneId).toLocalDate().toString()  // "yyyy-MM-dd"
            val current = workflowDao.getById(workflowId)
            val newCount = when {
                current == null -> if (countsTowardCap) 1 else 0
                current.runsTodayDate != today -> if (countsTowardCap) 1 else 0  // rolled over
                else -> current.runsTodayCount + (if (countsTowardCap) 1 else 0)
            }
            workflowDao.recordFire(
                id = workflowId,
                firedAtMs = firedAtMs,
                status = status.name,
                errorMessage = truncatedErr,
                runsTodayCount = newCount,
                runsTodayDate = today,
            )
            workflowRunDao.trim(
                workflowId,
                keepFires = WorkflowConstants.MAX_FIRES_HISTORY,
                keepSkips = WorkflowConstants.MAX_SKIPS_HISTORY,
            )
        }
    }

    /**
     * Fail-closed: a DB read failure propagates to the caller instead of masquerading as 0
     * counted runs (which would silently bypass the user's daily cap). WorkflowEngine catches it
     * and records a FAILED fire without running any actions.
     */
    suspend fun countCountedFiresSince(workflowId: String, sinceMs: Long): Int =
        workflowRunDao.countCountedFiresSince(workflowId, sinceMs)

    /**
     * Most-recent SUCCESS/FAILED fire — used by the cooldown gate. The projected
     * `lastRunAtMs` column is bumped on every attempt (including skips) so it can't be
     * used here without breaking cooldown semantics.
     */
    suspend fun lastActualFireAtMs(workflowId: String): Long? =
        workflowRunDao.lastActualFireAtMs(workflowId)

    suspend fun lastRuns(workflowId: String, limit: Int = 20): List<WorkflowRun> =
        workflowRunDao.lastN(workflowId, limit).map { row ->
            WorkflowRun(
                rowId = row.rowId,
                workflowId = row.workflowId,
                firedAtMs = row.firedAtMs,
                status = runCatching { WorkflowRunStatus.valueOf(row.status) }
                    .getOrDefault(WorkflowRunStatus.FAILED),
                durationMs = row.durationMs,
                errorMessage = row.errorMessage,
            )
        }
}
