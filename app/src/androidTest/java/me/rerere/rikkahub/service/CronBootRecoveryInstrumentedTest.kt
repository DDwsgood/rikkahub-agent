package me.rerere.rikkahub.service

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Boot-time recovery of runs whose process died mid-execute, against a real Room database.
 * The WorkManager side (catch-up on boot) needs a WorkManager test driver and is not covered.
 */
@OptIn(ExperimentalUuidApi::class)
@RunWith(AndroidJUnit4::class)
class CronBootRecoveryInstrumentedTest {

    private lateinit var db: AppDatabase
    private lateinit var jobRepo: ScheduledJobRepository
    private lateinit var runRepo: ScheduledJobRunRepository

    private val fakeAssistantId = Uuid.random().toString()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        jobRepo = ScheduledJobRepository(db.scheduledJobDao())
        runRepo = ScheduledJobRunRepository(db.scheduledJobRunDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    // -------------------------------------------------------------------------
    // Helper — insert a minimal job so getById() in the sweep doesn't return null.
    // -------------------------------------------------------------------------
    private suspend fun insertJob(jobId: String) {
        jobRepo.upsert(
            ScheduledJobEntity(
                id = jobId,
                name = "sweep-test-job",
                assistantId = fakeAssistantId,
                scheduleType = "cron",
                cronExpression = "0 * * * *",
                mode = "direct",
                actionsJson = """[{"tool":"noop","args":{}}]""",
                enabled = true,
                createdAtMs = System.currentTimeMillis(),
            )
        )
    }

    private val nowMs = 1_800_000_000_000L

    private suspend fun insertRun(
        jobId: String,
        startedAgoMs: Long,
        finishedAtMs: Long? = null,
        outcome: String = "running",
    ): ScheduledJobRunEntity {
        val row = ScheduledJobRunEntity(
            id = Uuid.random().toString(),
            jobId = jobId,
            mode = "direct",
            scheduledAtMs = nowMs - startedAgoMs,
            startedAtMs = nowMs - startedAgoMs,
            finishedAtMs = finishedAtMs,
            outcome = outcome,
        )
        runRepo.insert(row)
        return row
    }

    @Test
    fun onlyExpiredUnfinishedRunsAreClosed() = runBlocking {
        insertJob("a")
        insertJob("b")
        val expiredA = insertRun("a", startedAgoMs = STRANDED_RUN_GRACE_MS + 1)
        val expiredB = insertRun("b", startedAgoMs = 3 * STRANDED_RUN_GRACE_MS)
        val recent = insertRun("a", startedAgoMs = STRANDED_RUN_GRACE_MS - 1)
        val finished = insertRun(
            "a", startedAgoMs = 4 * STRANDED_RUN_GRACE_MS, finishedAtMs = nowMs - 1_000L, outcome = "success",
        )

        val diagnostics = mutableListOf<ScheduledJobRunEntity>()
        val closed = closeStrandedRuns(runRepo, nowMs) { diagnostics += it }

        assertEquals(setOf(expiredA.id, expiredB.id), closed.map { it.id }.toSet())
        assertEquals(closed, diagnostics)
        for (row in listOf(expiredA, expiredB)) {
            val stored = runRepo.getById(row.id)!!
            assertEquals("process_killed_replay", stored.outcome)
            assertEquals(nowMs, stored.finishedAtMs)
            assertEquals("worker terminated mid-execute", stored.errorMessage)
        }
        assertEquals(recent, runRepo.getById(recent.id))
        assertEquals(finished, runRepo.getById(finished.id))
        assertEquals("an interrupted run is not a success", 0, jobRepo.getById("a")!!.runsSoFar)
    }

    @Test
    fun aDiagnosticsFailureDoesNotStopTheSweep() = runBlocking {
        insertJob("a")
        val rows = List(2) { insertRun("a", startedAgoMs = STRANDED_RUN_GRACE_MS * 2 + it) }
        closeStrandedRuns(runRepo, nowMs) { error("diagnostics unavailable") }
        rows.forEach { assertEquals("process_killed_replay", runRepo.getById(it.id)!!.outcome) }
        assertEquals(0, closeStrandedRuns(runRepo, nowMs) {}.size)
    }
}
