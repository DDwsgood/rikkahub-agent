package me.rerere.rikkahub.data.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Instrumented coverage for the Wave 2 data layer: DAO visibility filters, LIKE escaping,
 * MemoryDAO owner validation, FTS selected-branch/task/artifact/memory indexing and FK cascades.
 */
@OptIn(ExperimentalUuidApi::class)
@RunWith(AndroidJUnit4::class)
class Wave2DataLayerInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testDbName = "wave2-data-layer-test"
    private lateinit var database: AppDatabase
    private lateinit var conversationDao: ConversationDAO
    private lateinit var fts: MessageFtsManager

    @Before
    fun setUp() {
        context.deleteDatabase(testDbName)
        database = AppDatabaseFactory.create(context, testDbName)
        conversationDao = database.conversationDao()
        fts = MessageFtsManager(database)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(testDbName)
    }

    @Test
    fun conversationDaoExcludesPrivateSessionsUnlessExplicitlyRequested() = runBlocking {
        val main = Uuid.random().toString()
        val task = Uuid.random().toString()
        insertConversation(main, "Main chat")
        insertConversation(task, "Task chat")
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = task,
                sessionKind = SessionKind.TASK.wire,
                title = "Task chat",
                createdAtMs = 1,
                updatedAtMs = 1,
            )
        )

        assertEquals(listOf(main), conversationDao.getAllLight().first().map { it.id })
        assertEquals(setOf(main, task), conversationDao.getAllLightIncludingPrivate().first().map { it.id }.toSet())
        assertTrue(conversationDao.searchConversations("Task").first().isEmpty())
        assertEquals(listOf(main), conversationDao.getRecentConversationsOfAssistant(
            "0950e2dc-9bd5-4801-afa3-aa887aa36b4e", 10
        ).map { it.id })
    }

    @Test
    fun scheduledJobTagFilterEscapesLikeWildcards() = runBlocking {
        val now = 1L
        fun job(id: String, tags: String) = ScheduledJobEntity(
            id = id,
            name = id,
            assistantId = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e",
            scheduleType = "once",
            createdAtMs = now,
            tags = tags,
        )
        database.scheduledJobDao().upsert(job("literal-percent", "work,100%"))
        database.scheduledJobDao().upsert(job("literal-underscore", "work,a_b"))
        database.scheduledJobDao().upsert(job("normal", "work,daily"))

        // Tag filtering matches complete comma-separated tags. A bare wildcard character
        // must be treated literally (no job has the exact tag "%" or "_"), not as "match all".
        assertEquals(
            emptyList<String>(),
            database.scheduledJobDao().listFiltered("%", null, null).map { it.id },
        )
        assertEquals(
            emptyList<String>(),
            database.scheduledJobDao().listFiltered("_", null, null).map { it.id },
        )
        // Wildcard characters inside a real tag must still match that tag literally.
        assertEquals(
            listOf("literal-percent"),
            database.scheduledJobDao().listFiltered("100%", null, null).map { it.id },
        )
        assertEquals(
            listOf("literal-underscore"),
            database.scheduledJobDao().listFiltered("a_b", null, null).map { it.id },
        )
        assertEquals(
            setOf("literal-percent", "literal-underscore", "normal"),
            database.scheduledJobDao().listFiltered("work", null, null).map { it.id }.toSet(),
        )
    }

    @Test
    fun memoryDaoRejectsWrongOwnerAndUpdatesRightOwner() = runBlocking {
        val id = database.memoryDao().insertMemory(
            MemoryEntity(assistantId = "owner-a", content = "note")
        ).toInt()
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                database.memoryDao().updateContent(id, "owner-b", "hacked", null, null)
            }
        }
        val updated = database.memoryDao().updateContent(id, "owner-a", "edited", "projects", true)
        assertEquals("edited", updated.content)
        assertEquals("projects", updated.category)
        assertTrue(updated.pinned)
    }

    @Test
    fun ftsIndexesSelectedBranchTaskArtifactAndMemoryButNotScratchpad() = runBlocking {
        val convId = Uuid.random()
        val convIdStr = convId.toString()
        val stale = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("stalebranchtoken")))
        val selected = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("selectedbranchtoken")))
        val nodeId = Uuid.random().toString()

        database.conversationDao().insert(
            ConversationEntity(
                id = convIdStr,
                assistantId = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e",
                title = "Visible",
                nodes = "[]",
                createAt = 1,
                updateAt = 2,
                chatSuggestions = "[]",
                isPinned = false,
            )
        )
        database.messageNodeDao().insert(
            MessageNodeEntity(
                id = nodeId,
                conversationId = convIdStr,
                nodeIndex = 0,
                messages = JsonInstant.encodeToString(listOf(stale, selected)),
                selectIndex = 1,
            )
        )
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = convIdStr,
                sessionKind = SessionKind.TASK.wire,
                title = "tasktitletoken",
                summary = "tasksummarytoken",
                createdAtMs = 1,
                updatedAtMs = 5,
            )
        )
        database.taskArtifactDao().upsert(
            TaskArtifactEntity(
                id = "artifact-1",
                taskConversationId = convIdStr,
                type = "text",
                title = "artifacttitletoken",
                description = "artifactdescriptiontoken",
                content = "artifactcontenttoken",
                createdAtMs = 6,
            )
        )
        database.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = "owner-a",
                content = "memorynotetoken",
                updatedAtMs = 7,
            )
        )

        // A scratchpad conversation must never enter the FTS index.
        val scratchId = Uuid.random()
        val scratchIdStr = scratchId.toString()
        val scratchMessage = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("scratchsecrettoken")),
        )
        database.conversationDao().insert(
            ConversationEntity(
                id = scratchIdStr,
                assistantId = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e",
                title = "Scratch",
                nodes = "[]",
                createAt = 1,
                updateAt = 2,
                chatSuggestions = "[]",
                isPinned = false,
            )
        )
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = scratchIdStr,
                sessionKind = SessionKind.SCRATCHPAD.wire,
                createdAtMs = 1,
                updatedAtMs = 2,
            )
        )

        val assistantId = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
        val conversation = Conversation.ofId(convId, assistantId).copy(
            title = "Visible",
            messageNodes = listOf(MessageNode(id = Uuid.parse(nodeId), messages = listOf(stale, selected), selectIndex = 1)),
        )
        fts.indexConversation(conversation)
        fts.indexConversation(
            Conversation.ofId(scratchId, assistantId).copy(
                title = "Scratch",
                messageNodes = listOf(MessageNode(messages = listOf(scratchMessage), selectIndex = 0)),
            )
        )
        fts.syncAllMemories()

        val selectedHit = fts.search("selectedbranchtoken")
        assertEquals(1, selectedHit.size)
        assertEquals(nodeId, selectedHit.single().nodeId)
        assertEquals("message", selectedHit.single().source.wire)
        assertTrue("stale variant must not be indexed", fts.search("stalebranchtoken").isEmpty())

        assertEquals("task", fts.search("tasksummarytoken").single().source.wire)
        assertEquals("artifact", fts.search("artifactcontenttoken").single().source.wire)
        assertEquals("memory", fts.search("memorynotetoken").single().source.wire)
        // Scratchpad messages/titles must never be searchable.
        assertTrue("scratchpad content must not be indexed", fts.search("scratchsecrettoken").isEmpty())
        assertTrue(fts.search("Scratch").isEmpty())
        assertEquals(
            listOf(nodeId),
            fts.search("selectedbranchtoken", MessageSearchSort.NEWEST_FIRST).map { it.nodeId },
        )
    }

    @Test
    fun deletingConversationCascadesChildrenAndAgentRunHeartbeatColumnWorks() = runBlocking {
        val conv = Uuid.random().toString()
        val task = Uuid.random().toString()
        insertConversation(conv, "Parent")
        insertConversation(task, "Task")
        database.taskSessionDao().upsert(
            TaskSessionEntity(conversationId = task, sessionKind = SessionKind.TASK.wire, createdAtMs = 1, updatedAtMs = 1)
        )
        database.taskArtifactDao().upsert(
            TaskArtifactEntity(
                id = "a1", taskConversationId = task, type = "text",
                title = "t", description = "d", createdAtMs = 1,
            )
        )
        database.favoriteDao().upsert(
            FavoriteEntity(
                id = "f1", type = "node", refKey = "node:$conv:node-1", refJson = "{}",
                snapshotJson = "", createdAt = 1, updatedAt = 1, conversationId = conv,
            )
        )
        database.telegramChatDao().upsert(
            TelegramChatEntity(chatId = 1, conversationId = conv, createdAtMs = 1, lastMessageAtMs = 1)
        )
        database.scheduledJobDao().upsert(
            ScheduledJobEntity(
                id = "job-1", name = "j", assistantId = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e",
                scheduleType = "once", createdAtMs = 1,
            )
        )
        database.scheduledJobRunDao().insert(
            ScheduledJobRunEntity(
                id = "run-1", jobId = "job-1", mode = "direct", scheduledAtMs = 1,
                startedAtMs = 1, outcome = "success",
            )
        )

        database.openHelper.writableDatabase.execSQL("PRAGMA foreign_keys=ON")
        conversationDao.deleteById(conv)
        conversationDao.deleteById(task)
        assertFalse(database.favoriteDao().existsByRefKey("node:$conv:node-1"))
        assertEquals(null, database.telegramChatDao().getByConversationId(conv))
        assertEquals(null, database.taskSessionDao().getById(task))
        assertEquals(null, database.taskArtifactDao().getById("a1"))

        database.scheduledJobDao().deleteById("job-1")
        assertEquals(null, database.scheduledJobRunDao().getById("run-1"))

        val runId = "agent-hb"
        database.agentRunDao().insert(
            AgentRun(
                id = runId,
                kind = AgentRunKind.Cron.wire,
                domainId = "job:1",
                status = AgentRunStatus.running.name,
                createdAtMs = 1,
                updatedAtMs = 1,
            )
        )
        assertTrue(database.agentRunDao().touchHeartbeat(runId, 2) == 1)
        val stored = database.agentRunDao().getById(runId)!!
        assertEquals(2L, stored.heartbeatAtMs)
        assertEquals(2L, stored.updatedAtMs)
        assertTrue(database.agentRunDao().findStranded(1).isEmpty())
        assertEquals(listOf(runId), database.agentRunDao().findStranded(3).map { it.id })
    }

    @Test
    fun staleTaskSessionRecoveryRequiresBothCreatedAndUpdatedBeforeBootEpoch() = runBlocking {
        val bootEpoch = 1_000L
        val stale = Uuid.random().toString()
        val touchedAfterBoot = Uuid.random().toString()
        val newTask = Uuid.random().toString()
        listOf(stale, touchedAfterBoot, newTask).forEach { insertConversation(it, "task-$it") }
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = stale,
                sessionKind = SessionKind.TASK.wire,
                status = "running",
                createdAtMs = 100,
                updatedAtMs = 100,
            )
        )
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = touchedAfterBoot,
                sessionKind = SessionKind.TASK.wire,
                status = "running",
                createdAtMs = 100,
                updatedAtMs = 2_000,
            )
        )
        database.taskSessionDao().upsert(
            TaskSessionEntity(
                conversationId = newTask,
                sessionKind = SessionKind.TASK.wire,
                status = "running",
                createdAtMs = 2_000,
                updatedAtMs = 2_000,
            )
        )

        val count = database.taskSessionDao().markStaleActiveTasksInterrupted(
            reason = "Interrupted by app restart",
            nowMs = 3_000,
            createdBeforeMs = bootEpoch,
        )
        assertEquals(1, count)
        assertEquals("failed", database.taskSessionDao().getById(stale)!!.status)
        assertEquals("running", database.taskSessionDao().getById(touchedAfterBoot)!!.status)
        assertEquals("running", database.taskSessionDao().getById(newTask)!!.status)
    }

    @Test
    fun scheduledJobUpsertUpdatesExistingRowWithoutCascadingRunHistory() = runBlocking {
        database.openHelper.writableDatabase.execSQL("PRAGMA foreign_keys=ON")
        val repository = ScheduledJobRepository(
            dao = database.scheduledJobDao(),
            runDao = database.scheduledJobRunDao(),
            database = database,
        )
        val job = ScheduledJobEntity(
            id = "job-upsert-history",
            name = "Original",
            assistantId = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e",
            scheduleType = "cron",
            cronExpression = "@every 60s",
            createdAtMs = 1_000L,
            maxRuns = 3,
        )
        repository.upsert(job)
        val runDao = database.scheduledJobRunDao()
        val run = ScheduledJobRunEntity(
            id = "run-upsert-1",
            jobId = job.id,
            mode = "direct",
            scheduledAtMs = 5_000L,
            startedAtMs = 5_000L,
            outcome = "running",
        )
        runDao.insert(run)
        runDao.updateCountingSuccess(run.copy(finishedAtMs = 5_100L, outcome = "success"), isManual = false)

        // The snapshot being saved was read before the run was counted.
        repository.upsert(job.copy(name = "Edited", runsSoFar = 0, lastRunAtMs = 5_000L))

        val updated = repository.getById(job.id)!!
        assertEquals("Edited", updated.name)
        assertEquals(1, updated.runsSoFar)
        assertEquals(1, runDao.getRecent(job.id, 10).size)
        assertNotNull(
            "same-slot duplicate-fire guard must still see the existing run",
            runDao.getMostRecentNonSkipForSlot(job.id, 5_000L),
        )
    }

    @Test
    fun workflowUpsertUpdatesExistingRowWithoutCascadingRunHistory() = runBlocking {
        database.openHelper.writableDatabase.execSQL("PRAGMA foreign_keys=ON")
        val repository = WorkflowRepository(
            workflowDao = database.workflowDao(),
            workflowRunDao = database.workflowRunDao(),
            database = database,
        )
        val definition = WorkflowDefinition(
            id = "wf-upsert-history",
            name = "Original",
            trigger = TriggerSpec.Manual,
            actions = listOf(
                WorkflowAction(
                    tool = "post_notification",
                    args = JsonObject(emptyMap()),
                )
            ),
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        )
        repository.upsert(definition)
        val firedAtMs = 5_000L
        repository.recordFire(
            workflowId = definition.id,
            firedAtMs = firedAtMs,
            status = WorkflowRunStatus.SUCCESS,
            durationMs = 12L,
            errorMessage = null,
            zoneId = ZoneId.of("UTC"),
        )
        val before = database.workflowDao().getById(definition.id)!!
        assertEquals(1, before.runsTodayCount)

        repository.upsert(definition.copy(name = "Edited", updatedAtMs = 2_000L))

        val updated = database.workflowDao().getById(definition.id)!!
        assertEquals("Edited", updated.name)
        assertEquals(definition.createdAtMs, updated.createdAtMs)
        assertEquals(before.runsTodayCount, updated.runsTodayCount)
        assertEquals(before.runsTodayDate, updated.runsTodayDate)
        assertEquals(
            "editing a workflow must preserve its run history",
            1,
            repository.lastRuns(definition.id, limit = 10).size,
        )
        assertEquals(
            "cooldown gate must still see the last actual fire",
            firedAtMs,
            repository.lastActualFireAtMs(definition.id),
        )
        assertEquals(
            "daily cap counter must still see the prior fire",
            1,
            repository.countCountedFiresSince(definition.id, 0L),
        )
    }

    private suspend fun insertConversation(id: String, title: String) {
        conversationDao.insert(
            ConversationEntity(
                id = id,
                assistantId = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e",
                title = title,
                nodes = "[]",
                createAt = 1,
                updateAt = 2,
                chatSuggestions = "[]",
                isPinned = false,
            )
        )
    }

    private suspend fun insertWorkflow(repository: WorkflowRepository, id: String) = repository.upsert(
        WorkflowDefinition(
            id = id,
            name = id,
            trigger = TriggerSpec.Manual,
            actions = listOf(WorkflowAction(tool = "post_notification", args = JsonObject(emptyMap()))),
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        )
    )

    @Test
    fun skippedFiresNeverPushOutTheDailyCountOrCooldownAnchor() = runBlocking {
        val repository = WorkflowRepository(database.workflowDao(), database.workflowRunDao(), database)
        insertWorkflow(repository, "wf-skips")
        val utc = ZoneId.of("UTC")
        repository.recordFire("wf-skips", 5_000L, WorkflowRunStatus.SUCCESS, 1L, null, utc)
        repeat(150) { i ->
            repository.recordFire("wf-skips", 5_001L + i, WorkflowRunStatus.SKIPPED_COOLDOWN, 1L, null, utc)
        }

        assertEquals(1, repository.countCountedFiresSince("wf-skips", 0L))
        assertEquals(5_000L, repository.lastActualFireAtMs("wf-skips"))
        assertEquals("skips stay bounded", 101, repository.lastRuns("wf-skips", limit = 500).size)
    }

    @Test
    fun highDailyCapIsReachableAndFiresStayBounded() = runBlocking {
        val repository = WorkflowRepository(database.workflowDao(), database.workflowRunDao(), database)
        insertWorkflow(repository, "wf-cap")
        val runDao = database.workflowRunDao()
        repeat(1_005) { i ->
            runDao.insert(
                me.rerere.rikkahub.workflow.db.WorkflowRunEntity(
                    workflowId = "wf-cap", firedAtMs = 1_000L + i,
                    status = if (i % 2 == 0) "SUCCESS" else "FAILED", durationMs = 1L,
                )
            )
        }
        repository.recordFire("wf-cap", 5_000L, WorkflowRunStatus.FAILED, 1L, null, ZoneId.of("UTC"))

        assertEquals(1_000, repository.countCountedFiresSince("wf-cap", 0L))
        assertEquals(5_000L, repository.lastActualFireAtMs("wf-cap"))
    }

    @Test
    fun runsTodayBelongsToTheDayTheWorkflowFired() = runBlocking {
        val repository = WorkflowRepository(database.workflowDao(), database.workflowRunDao(), database)
        insertWorkflow(repository, "wf-midnight")
        val dayMs = 24L * 60 * 60 * 1000
        repository.recordFire("wf-midnight", dayMs - 1, WorkflowRunStatus.SUCCESS, 120_000L, null, ZoneId.of("UTC"))
        val row = database.workflowDao().getById("wf-midnight")!!
        assertEquals("1970-01-01", row.runsTodayDate)
        assertEquals(1, row.runsTodayCount)
    }
}
