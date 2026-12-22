package me.rerere.rikkahub.workflow.execution

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.time.ZoneId
import java.time.ZonedDateTime

class WorkflowDailyCapTest {

    private val zone = ZoneId.of("UTC")
    private val nowMs = ZonedDateTime.of(2026, 12, 21, 12, 0, 0, 0, zone)
        .toInstant().toEpochMilli()
    private val startOfDayMs = ZonedDateTime.of(2026, 12, 21, 0, 0, 0, 0, zone)
        .toInstant().toEpochMilli()

    @Test
    fun `daily cap allows below limit and blocks at limit using local midnight window`() = runBlocking {
        val seenSince = mutableListOf<Long>()
        val allowed = checkDailyCap(
            maxRunsPerDay = 3,
            nowMs = nowMs,
            zoneId = zone,
            workflowId = "wf-1",
            countCountedFiresSince = { id, since ->
                assertEquals("wf-1", id)
                seenSince += since
                if (seenSince.size == 1) 2 else 3
            },
        )
        assertEquals(DailyCapDecision.Allowed, allowed)
        assertEquals(startOfDayMs, seenSince.single())

        val blocked = checkDailyCap(
            maxRunsPerDay = 3,
            nowMs = nowMs,
            zoneId = zone,
            workflowId = "wf-1",
            countCountedFiresSince = { _, _ -> 3 },
        )
        assertEquals(DailyCapDecision.Blocked, blocked)
    }

    @Test
    fun `daily cap fails closed when the count query throws`() = runBlocking {
        val result = checkDailyCap(
            maxRunsPerDay = 5,
            nowMs = nowMs,
            zoneId = zone,
            workflowId = "wf-1",
            countCountedFiresSince = { _, _ -> throw IOException("db locked") },
        )
        assertTrue(result is DailyCapDecision.DatabaseError)
        assertEquals("db locked", (result as DailyCapDecision.DatabaseError).cause.message)
    }

    @Test
    fun `daily cap rethrows cancellation instead of treating it as a DB error`() = runBlocking {
        val thrown = runCatching {
            checkDailyCap(
                maxRunsPerDay = 5,
                nowMs = nowMs,
                zoneId = zone,
                workflowId = "wf-1",
                countCountedFiresSince = { _, _ -> throw CancellationException("cancelled") },
            )
        }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
    }

    @Test
    fun `WorkflowRepository countCountedFiresSince propagates DB failures instead of returning zero`() = runBlocking {
        val repository = WorkflowRepository(
            workflowDao = object : WorkflowDao {
                override fun observeAll(): Flow<List<WorkflowEntity>> = emptyFlow()
                override suspend fun listAll(): List<WorkflowEntity> = emptyList()
                override suspend fun listEnabled(): List<WorkflowEntity> = emptyList()
                override suspend fun getById(id: String): WorkflowEntity? = null
                override fun observeById(id: String): Flow<WorkflowEntity?> = emptyFlow()
                override suspend fun upsert(entity: WorkflowEntity) = Unit
                override suspend fun deleteById(id: String): Int = 0
                override suspend fun setEnabled(
                    id: String,
                    enabled: Boolean,
                    definitionJson: String,
                    updatedAtMs: Long,
                ): Int = 0
                override suspend fun recordFire(
                    id: String,
                    firedAtMs: Long,
                    status: String,
                    errorMessage: String?,
                    runsTodayCount: Int,
                    runsTodayDate: String,
                ): Int = 0
            },
            workflowRunDao = object : WorkflowRunDao {
                override suspend fun insert(entity: WorkflowRunEntity): Long = 0
                override suspend fun lastN(workflowId: String, limit: Int): List<WorkflowRunEntity> = emptyList()
                override suspend fun trim(workflowId: String, keepFires: Int, keepSkips: Int) = Unit
                override suspend fun deleteAllFor(workflowId: String): Int = 0
                override suspend fun countCountedFiresSince(workflowId: String, sinceMs: Long): Int {
                    throw IOException("disk I/O error")
                }
                override suspend fun lastActualFireAtMs(workflowId: String): Long? = null
            },
        )
        try {
            repository.countCountedFiresSince("wf-1", 0L)
            fail("expected DB exception to propagate (fail-closed)")
        } catch (e: IOException) {
            assertEquals("disk I/O error", e.message)
        }
    }
}
