package me.rerere.rikkahub.service

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Instrumented tests for the mode='direct' worker logic.
 *
 * We intentionally avoid WorkManager TestDriver here — it requires a real device
 * process dispatch cycle and Koin bootstrap that are heavy and brittle in CI.
 * Instead, these tests drive the production pieces CronJobWorker is built from: the action
 * runner, the run commit that counts towards max_runs, and the schedule transition.
 *
 * LLM-mode integration and concurrent_skip tests are skipped:
 * - LLM mode requires ChatService + a live provider conversation — too heavy for
 *   an instrumented test without an emulated LLM server.
 * - concurrent_skip requires two concurrent workers racing the same job ID, which
 *   needs WorkManager TestDriver running real workers.
 * TODO: covered by audit/follow-up once WorkManager TestDriver scaffolding lands.
 */
@OptIn(ExperimentalUuidApi::class)
@RunWith(AndroidJUnit4::class)
class CronJobWorkerInstrumentedTest {

    private lateinit var db: AppDatabase
    private lateinit var jobRepo: ScheduledJobRepository
    private lateinit var runRepo: ScheduledJobRunRepository
    private lateinit var directRunner: DirectModeActionRunner

    // A fake assistantId used in all test jobs.
    private val fakeAssistantId = Uuid.random().toString()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        jobRepo = ScheduledJobRepository(db.scheduledJobDao())
        runRepo = ScheduledJobRunRepository(db.scheduledJobRunDao())
        directRunner = DirectModeActionRunner(Json)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // -------------------------------------------------------------------------
    // Helper — builds and inserts a minimal mode='direct' job.
    // -------------------------------------------------------------------------
    private suspend fun insertDirectJob(actionsJson: String): ScheduledJobEntity {
        val job = ScheduledJobEntity(
            id = Uuid.random().toString(),
            name = "test-job",
            assistantId = fakeAssistantId,
            scheduleType = "once",
            mode = "direct",
            actionsJson = actionsJson,
            enabled = true,
            createdAtMs = System.currentTimeMillis(),
        )
        jobRepo.upsert(job)
        return job
    }

    private var clockMs = 1_000_000L

    /** One run through the production commit path; scheduled runs also advance the job row. */
    private suspend fun runOnce(
        job: ScheduledJobEntity,
        isManual: Boolean = false,
        execute: suspend () -> Pair<String, String?>,
    ): ScheduledJobRunEntity {
        val startedAtMs = clockMs++
        val running = ScheduledJobRunEntity(
            id = Uuid.random().toString(),
            jobId = job.id,
            mode = "direct",
            scheduledAtMs = startedAtMs,
            startedAtMs = startedAtMs,
            outcome = "running",
        )
        runRepo.insert(running)
        val (outcome, error) = execute()
        val finished = running.copy(
            finishedAtMs = startedAtMs + 1, outcome = outcome, errorMessage = error?.take(500),
        )
        assertEquals(1, runRepo.updateCountingSuccess(finished, isManual))
        if (!isManual) advanceSchedule(job.id, startedAtMs)
        runRepo.trim(job.id, keep = 100)
        return requireNotNull(runRepo.getById(running.id))
    }

    private suspend fun advanceSchedule(jobId: String, nowMs: Long) =
        jobRepo.update(CronJobScheduler.afterNaturalRun(requireNotNull(jobRepo.getById(jobId)), nowMs))

    private suspend fun executeDirectJob(
        job: ScheduledJobEntity,
        availableTools: List<Tool>,
    ): ScheduledJobRunEntity = runOnce(job) {
        DirectModeActionRunner.parse(job.actionsJson!!).fold(
            onSuccess = { actions ->
                directRunner.run(actions, availableTools).let { it.finalOutcome to it.errorMessage }
            },
            onFailure = { "failed" to "actions_parse:${(it as DirectModeActionRunner.ParseError).code}" },
        )
    }

    private suspend fun insertCronJob(maxRuns: Int?): ScheduledJobEntity {
        val job = ScheduledJobEntity(
            id = Uuid.random().toString(),
            name = "capped-job",
            assistantId = fakeAssistantId,
            scheduleType = "cron",
            cronExpression = "0 * * * *",
            mode = "direct",
            actionsJson = "[]",
            createdAtMs = 1L,
            maxRuns = maxRuns,
        )
        jobRepo.upsert(job)
        return job
    }

    // =========================================================================
    // Test 1 — green-path: single post_notification action → success row
    // =========================================================================
    @Test
    fun directMode_singleActionSuccess_writesSuccessRow() = runBlocking {
        // Fake tool that mimics post_notification but does nothing on device.
        val fakeNotificationTool = Tool(
            name = "post_notification",
            description = "fake",
            execute = { _ -> listOf(UIMessagePart.Text("ok")) }
        )

        val actionsJson = """
            [{"tool":"post_notification","args":{"title":"Hello","body":"World"}}]
        """.trimIndent()

        val job = insertDirectJob(actionsJson)
        val row = executeDirectJob(job, listOf(fakeNotificationTool))

        assertEquals("outcome should be success", "success", row.outcome)
        assertNotNull("finishedAtMs should be set", row.finishedAtMs)
        assertEquals("jobId should match", job.id, row.jobId)
        assertEquals("mode should be direct", "direct", row.mode)
        assertTrue("errorMessage should be null", row.errorMessage == null)
    }

    // =========================================================================
    // Test 2 — failure path: two actions, second throws → failed row with
    //          action-index in errorMessage
    // =========================================================================
    @Test
    fun directMode_secondActionThrows_writesFailedRowWithActionIndex() = runBlocking {
        val fakeSuccess = Tool(
            name = "action_ok",
            description = "fake ok",
            execute = { _ -> listOf(UIMessagePart.Text("step1 done")) }
        )
        val fakeThrowing = Tool(
            name = "action_throw",
            description = "fake throw",
            execute = { _ -> throw RuntimeException("boom") }
        )

        val actionsJson = """
            [
              {"tool":"action_ok","args":{}},
              {"tool":"action_throw","args":{}}
            ]
        """.trimIndent()

        val job = insertDirectJob(actionsJson)
        val row = executeDirectJob(job, listOf(fakeSuccess, fakeThrowing))

        assertEquals("outcome should be failed", "failed", row.outcome)
        val errMsg2 = requireNotNull(row.errorMessage) { "errorMessage should be populated" }
        assertTrue("errorMessage should mention action index 1", errMsg2.contains("action 1"))
        assertTrue(
            "errorMessage should contain exception info",
            errMsg2.contains("RuntimeException") || errMsg2.contains("boom")
        )
    }

    // =========================================================================
    // Test 3 — unavailable tool → failed row that names the missing tool
    // =========================================================================
    @Test
    fun directMode_unknownTool_writesFailedRow() = runBlocking {
        val actionsJson = """
            [{"tool":"nonexistent_tool","args":{}}]
        """.trimIndent()

        val job = insertDirectJob(actionsJson)
        val row = executeDirectJob(job, emptyList())

        assertEquals("outcome should be failed", "failed", row.outcome)
        val errMsg3 = requireNotNull(row.errorMessage) { "errorMessage should be populated for unavailable tool" }
        assertTrue("errorMessage should mention tool_unavailable", errMsg3.contains("tool_unavailable"))
        assertTrue("errorMessage should name the missing tool", errMsg3.contains("nonexistent_tool"))
    }

    // =========================================================================
    // Test 4 — malformed actionsJson → failed row with parse error code
    // =========================================================================
    @Test
    fun directMode_malformedActions_writesFailedRowWithParseError() = runBlocking {
        val job = insertDirectJob("{not-valid-json}")
        val row = executeDirectJob(job, emptyList())

        assertEquals("outcome should be failed", "failed", row.outcome)
        val errMsg4 = requireNotNull(row.errorMessage) { "errorMessage should be populated for parse error" }
        assertTrue(
            "errorMessage should contain parse error",
            errMsg4.contains("actions_parse") || errMsg4.contains("invalid_json")
        )
    }

    @Test
    fun directMode_errorEnvelope_failsAndStopsTheSequence() = runBlocking {
        var laterCalls = 0
        val denied = Tool(name = "post_notification", description = "fake", execute = {
            listOf(UIMessagePart.Text("""{"error":"notification permission not granted"}"""))
        })
        val later = Tool(name = "later", description = "fake", execute = {
            laterCalls++
            listOf(UIMessagePart.Text("ok"))
        })
        val job = insertDirectJob("""[{"tool":"post_notification","args":{}},{"tool":"later","args":{}}]""")
        val row = executeDirectJob(job, listOf(denied, later))

        assertEquals("failed", row.outcome)
        assertTrue(row.errorMessage!!.startsWith("action 0"))
        assertEquals(0, laterCalls)
        assertEquals("a failed run must not use up max_runs", 0, jobRepo.getById(job.id)!!.runsSoFar)
    }

    @Test
    fun maxRuns_stopsExactlyAtTheLimit_beyondHistoryRetention() = runBlocking {
        for (limit in listOf(100, 101, 102)) {
            val job = insertCronJob(maxRuns = limit)
            repeat(limit) { i ->
                assertTrue("limit=$limit stopped early after $i runs", jobRepo.getById(job.id)!!.enabled)
                runOnce(job) { "success" to null }
            }
            val after = jobRepo.getById(job.id)!!
            assertEquals(limit, after.runsSoFar)
            assertEquals(false, after.enabled)
            assertEquals(100, runRepo.getRecent(job.id, 500).size)
        }
    }

    @Test
    fun maxRuns_ignoresManualAndFailedRuns() = runBlocking {
        val job = insertCronJob(maxRuns = 1)
        runOnce(job, isManual = true) { "success" to null }
        runOnce(job) { "failed" to "boom" }
        val before = jobRepo.getById(job.id)!!
        assertEquals(0, before.runsSoFar)
        assertTrue("the scheduled run must still be allowed", before.enabled)

        runOnce(job) { "success" to null }
        assertEquals(false, jobRepo.getById(job.id)!!.enabled)
    }

    @Test
    fun manualRun_leavesTheScheduleUntouched() = runBlocking {
        val job = insertCronJob(maxRuns = null)
        runOnce(job) { "success" to null }
        val before = jobRepo.getById(job.id)!!
        val row = runOnce(job, isManual = true) { "success" to null }
        assertEquals("success", row.outcome)
        assertEquals(before, jobRepo.getById(job.id))
    }

    @Test
    fun committingTheSameRunTwice_countsOnce_andSurvivesAnInterruptedAdvance() = runBlocking {
        val job = insertCronJob(maxRuns = 1)
        val running = ScheduledJobRunEntity(
            id = "run-1", jobId = job.id, mode = "direct",
            scheduledAtMs = 10L, startedAtMs = 10L, outcome = "running",
        )
        runRepo.insert(running)
        val done = running.copy(finishedAtMs = 11L, outcome = "success")
        runRepo.updateCountingSuccess(done, isManual = false)
        runRepo.updateCountingSuccess(done, isManual = false)

        // The process died before the schedule advanced: the limit already holds.
        val job2 = jobRepo.getById(job.id)!!
        assertEquals(1, job2.runsSoFar)
        assertTrue(CronJobScheduler.isMaxRunsReached(job2))
        assertEquals(null, CronJobScheduler.nextRunMs(job2, nowMs = 20L))
    }

    // TODO: LLM-mode integration test — skipped because it requires ChatService +
    //       a live provider conversation loop. Covered by audit/follow-up.
    //
    // TODO: concurrent_skip test — skipped because it requires WorkManager
    //       TestDriver dispatching two real workers racing the same job ID.
    //       Covered by audit/follow-up once WorkManager TestDriver scaffolding lands.
}
