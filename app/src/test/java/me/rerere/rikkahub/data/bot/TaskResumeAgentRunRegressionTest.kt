package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.agentrun.FakeAgentRunDao
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.SendMessageResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Regression tests for resuming a terminal TaskSession: the resumed turn must open a NEW
 * in-flight agent_runs row (never reuse the old terminal row), persist it on the task session,
 * route heartbeat/approval/terminal updates to it, preserve the old row as history, roll back
 * cleanly on failure, and let boot recovery discover a stranded resumed turn.
 */
class TaskResumeAgentRunRegressionTest {

    @Test
    fun `resumed terminal task opens new running agent run and updates it through completion`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        HeadlessConversations.markBrowserHeadless(parentId)
        val release = CompletableDeferred<Unit>()
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val started = CompletableDeferred<Unit>()
            val engine = harness.newEngine()
            engine.taskTurnExecutorForTest = { session ->
                started.complete(Unit)
                release.await()
                TaskExecutionRegistry.reportStepProgress(session.conversationId, 2, 10, 5)
                engine.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(
                        status = TaskSessionStatus.SUCCEEDED,
                        summary = "resumed done",
                    ),
                )
                SendMessageResult(success = true)
            }

            val outcome = engine.steerTaskDetailed(taskId, "continue the task")
            assertEquals(SteerTaskOutcome.Steered, outcome)
            withTimeout(2_000L) { started.await() }

            val resumed = harness.taskRepo.getById(taskId)!!
            val newRunId = resumed.agentRunId
            assertNotNull("resumed session must persist a new agent run id", newRunId)
            assertNotEquals("resumed turn must not reuse the terminal run id", oldRunId, newRunId)
            assertEquals(TaskSessionStatus.RUNNING, resumed.status)
            assertEquals("ledger map must point at the new row", newRunId, engine.ledgerIdForTest(taskId))

            val newRow = harness.runRepo.getById(newRunId!!)!!
            assertEquals(AgentRunStatus.running.name, newRow.status)
            assertEquals(AgentRunKind.SubAgent.wire, newRow.kind)
            assertEquals(taskId.toString(), newRow.domainId)
            assertNull("main-bot parent has no ledger row", newRow.parentRunId)
            assertTrue(newRow.metadataJson.orEmpty().contains(oldRunId))
            assertTrue(newRow.metadataJson.orEmpty().contains("\"resumed\":true"))
            assertNotNull(newRow.heartbeatAtMs)

            // Old terminal row remains intact history.
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertEquals(
                setOf(oldRunId, newRunId),
                harness.runRepo.getByDomainId(AgentRunKind.SubAgent, taskId.toString())
                    .map { it.id }
                    .toSet(),
            )

            // Progress-driven heartbeat must update the NEW row, never the terminal old row.
            val newHeartbeatBefore = newRow.heartbeatAtMs!!
            delay(10)
            TaskExecutionRegistry.reportStepProgress(taskId, 2, 10, 5)
            withTimeout(2_000L) {
                harness.taskRepo.observeById(taskId).first { it?.tripCount == 2 }
            }
            val newRowAfterProgress = harness.runRepo.getById(newRunId)!!
            assertTrue(
                "progress must heartbeat the new ledger row",
                newRowAfterProgress.heartbeatAtMs!! > newHeartbeatBefore,
            )
            assertEquals("old terminal row must remain untouched", oldRow, harness.runRepo.getById(oldRunId))
            assertEquals(10L, harness.taskRepo.getById(taskId)!!.tokensIn)
            assertEquals(5L, harness.taskRepo.getById(taskId)!!.tokensOut)

            // Approval pause/resume must switch the NEW row to awaiting_approval and back.
            val pendingApproval = async(Dispatchers.Default) {
                engine.handleCapabilityEscalation(
                    taskConversationId = taskId,
                    requestedPack = CapabilityPack.BROWSER_INTERACT,
                    reason = "need click",
                    targetScope = null,
                )
            }
            withTimeout(2_000L) {
                harness.coordinator.pendingEscalations.first { it[taskId] != null }
            }
            assertEquals(AgentRunStatus.awaiting_approval.name, harness.runRepo.getById(newRunId)!!.status)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            val pendingId = harness.coordinator.getPending(taskId)?.id
            assertTrue(
                harness.coordinator.resolveCapability(
                    taskConversationId = taskId,
                    approved = true,
                    grantGlobally = false,
                    expectedEscalationId = pendingId,
                    expectedPack = CapabilityPack.BROWSER_INTERACT,
                ),
            )
            val decision = withTimeout(2_000L) { pendingApproval.await() }
            assertTrue(decision is EscalationResolution.CapabilityDecision && decision.approved)
            assertEquals(AgentRunStatus.running.name, harness.runRepo.getById(newRunId)!!.status)

            release.complete(Unit)
            withTimeout(3_000L) {
                harness.taskRepo.observeById(taskId).first { it?.status == TaskSessionStatus.SUCCEEDED }
            }
            withTimeout(2_000L) { awaitInactive(engine, taskId) }

            val finalRow = harness.runRepo.getById(newRunId)!!
            assertEquals(AgentRunStatus.succeeded.name, finalRow.status)
            assertNotNull(finalRow.finishedAtMs)
            assertNull(finalRow.lastError)
            assertEquals("resumed done", harness.taskRepo.getById(taskId)!!.summary)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertNull("completed turn releases its active ledger mapping", engine.ledgerIdForTest(taskId))
        } finally {
            release.complete(Unit)
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    @Test
    fun `failed resumed turn marks the new agent run failed and preserves old history`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        HeadlessConversations.markBrowserHeadless(parentId)
        val release = CompletableDeferred<Unit>()
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val started = CompletableDeferred<Unit>()
            val engine = harness.newEngine()
            engine.taskTurnExecutorForTest = {
                started.complete(Unit)
                release.await()
                throw IllegalStateException("resumed boom")
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "retry"))
            withTimeout(2_000L) { started.await() }
            val newRunId = harness.taskRepo.getById(taskId)!!.agentRunId!!
            assertNotEquals(oldRunId, newRunId)
            release.complete(Unit)

            withTimeout(3_000L) {
                harness.taskRepo.observeById(taskId).first { it?.status == TaskSessionStatus.FAILED }
            }
            withTimeout(2_000L) { awaitInactive(engine, taskId) }

            val failedRow = harness.runRepo.getById(newRunId)!!
            assertEquals(AgentRunStatus.failed.name, failedRow.status)
            assertNotNull(failedRow.finishedAtMs)
            assertTrue(failedRow.lastError.orEmpty().contains("resumed boom"))
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertEquals(TaskSessionStatus.FAILED, harness.taskRepo.getById(taskId)!!.status)
        } finally {
            release.complete(Unit)
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    @Test
    fun `cancelled resumed turn cancels the new agent run and preserves old history`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        HeadlessConversations.markBrowserHeadless(parentId)
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val started = CompletableDeferred<Unit>()
            val engine = harness.newEngine()
            engine.taskTurnExecutorForTest = {
                started.complete(Unit)
                awaitCancellation()
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "go"))
            withTimeout(2_000L) { started.await() }
            val newRunId = harness.taskRepo.getById(taskId)!!.agentRunId!!
            assertNotEquals(oldRunId, newRunId)

            assertTrue(engine.cancelTask(taskId))
            withTimeout(3_000L) {
                harness.taskRepo.observeById(taskId).first { it?.status == TaskSessionStatus.CANCELLED }
            }
            withTimeout(2_000L) { awaitInactive(engine, taskId) }

            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(newRunId)!!.status)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
        } finally {
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    @Test
    fun `steer rollback restores old session and ledger mapping and fails the newly opened run`() = runBlocking {
        val harness = Harness()
        try {
            val parentId = Uuid.random()
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val originalSession = harness.taskRepo.getById(taskId)!!
            val engine = harness.newEngine()
            engine.registerExternalSession(originalSession)
            assertEquals(oldRunId, engine.ledgerIdForTest(taskId))
            harness.dao.failUpsertWhen = { entity ->
                entity.status == TaskSessionStatus.RUNNING.wire && entity.agentRunId != oldRunId
            }
            harness.dao.upsertFailure = IllegalStateException("disk full")

            val outcome = engine.steerTaskDetailed(taskId, "resume")
            assertTrue(outcome is SteerTaskOutcome.Rejected)
            assertEquals("resume_failed", (outcome as SteerTaskOutcome.Rejected).error)

            assertEquals("original terminal session must be restored", originalSession, harness.taskRepo.getById(taskId))
            assertEquals("prior ledger mapping must be restored", oldRunId, engine.ledgerIdForTest(taskId))
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            val rows = harness.runRepo.getByDomainId(AgentRunKind.SubAgent, taskId.toString())
            assertEquals(2, rows.size)
            val rolledBack = rows.first { it.id != oldRunId }
            assertEquals(AgentRunStatus.failed.name, rolledBack.status)
            assertEquals("steer_rollback", rolledBack.lastError)
            assertEquals(0, engine.activeTaskCount())
            engine.finishExternalSession(taskId)
            assertNull(engine.ledgerIdForTest(taskId))
        } finally {
            harness.close()
        }
    }

    @Test
    fun `boot recovery discovers and flips a stranded resumed agent run`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        HeadlessConversations.markBrowserHeadless(parentId)
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val started = CompletableDeferred<Unit>()
            val engine = harness.newEngine()
            engine.taskTurnExecutorForTest = {
                started.complete(Unit)
                awaitCancellation()
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "run until killed"))
            withTimeout(2_000L) { started.await() }
            val newRunId = harness.taskRepo.getById(taskId)!!.agentRunId!!
            assertNotEquals(oldRunId, newRunId)
            assertEquals(AgentRunStatus.running.name, harness.runRepo.getById(newRunId)!!.status)

            // Simulate a process restart: every in-flight row older than the boot epoch is
            // stranded. The resumed row must be discoverable while the old terminal row is not.
            var notified: List<me.rerere.rikkahub.data.agentrun.AgentRun>? = null
            val recovery = AgentRunBootRecovery(harness.runRepo) { stranded -> notified = stranded }
            val bootEpoch = Long.MAX_VALUE
            val strandedIds = harness.runRepo.getStranded(bootEpoch).map { it.id }
            assertEquals(listOf(newRunId), strandedIds)
            val flipped = recovery.runRecovery(bootEpoch)
            assertEquals(1, flipped)
            assertEquals(newRunId, notified?.single()?.id)
            assertEquals(AgentRunStatus.process_lost.name, harness.runRepo.getById(newRunId)!!.status)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertFalse(strandedIds.contains(oldRunId))
        } finally {
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    private suspend fun awaitInactive(engine: TaskSessionEngine, taskId: Uuid) {
        while (engine.isTaskActive(taskId)) {
            delay(5)
        }
    }

    private inner class Harness {
        val runDao = FakeAgentRunDao()
        val runRepo = AgentRunRepository(runDao)
        val dao = TestTaskSessionDao()
        val taskRepo = TaskSessionRepository(dao, agentRunRepository = runRepo)
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val settings = MutableStateFlow(Settings(enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE)))

        fun newEngine(): TaskSessionEngine = TaskSessionEngine(
            taskSessionRepo = taskRepo,
            taskArtifactRepo = TaskArtifactRepository(TestTaskArtifactDao()),
            insertConversation = {},
            getConversationById = { id -> Conversation.ofId(id, DEFAULT_ASSISTANT_ID) },
            readSettings = { settings.value },
            updateSettings = { fn -> settings.value = fn(settings.value) },
            agentRunRepo = runRepo,
            escalationCoordinator = coordinator,
            scope = scope,
            permissionModeProvider = { ChatPermissionMode.AUTO_REVIEW },
        )

        suspend fun seedTerminalTask(parentId: Uuid): Triple<Uuid, String, me.rerere.rikkahub.data.agentrun.AgentRun> {
            val taskId = Uuid.random()
            val oldRunId = runRepo.open(AgentRunKind.SubAgent, taskId.toString())
            runRepo.markTerminal(oldRunId, AgentRunStatus.succeeded)
            val oldRow = runRepo.getById(oldRunId)!!
            val now = System.currentTimeMillis()
            val session = TaskSession(
                conversationId = taskId,
                parentConversationId = parentId,
                agentRunId = oldRunId,
                sessionKind = SessionKind.TASK,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = "Resume target",
                modelTier = ModelTier.BALANCED,
                resolvedModelId = null,
                grantedPacks = setOf(CapabilityPack.WORKSPACE),
                presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                status = TaskSessionStatus.SUCCEEDED,
                summary = "old summary",
                createdAtMs = now,
                updatedAtMs = now,
                finishedAtMs = now,
            )
            taskRepo.upsert(session)
            return Triple(taskId, oldRunId, oldRow)
        }

        fun close() {
            scope.cancel()
        }
    }

    private class TestTaskSessionDao : TaskSessionDao {
        val rows = ConcurrentHashMap<String, TaskSessionEntity>()
        private val flow = MutableStateFlow<List<TaskSessionEntity>>(emptyList())
        @Volatile var failUpsertWhen: ((TaskSessionEntity) -> Boolean)? = null
        @Volatile var upsertFailure: Throwable? = null

        private fun publish() {
            flow.value = rows.values.sortedByDescending { it.updatedAtMs }
        }

        override suspend fun upsert(entity: TaskSessionEntity) {
            val shouldFail = failUpsertWhen?.invoke(entity) == true && upsertFailure != null
            if (shouldFail) {
                val failure = upsertFailure!!
                upsertFailure = null
                throw failure
            }
            rows[entity.conversationId] = entity
            publish()
        }

        override suspend fun getById(conversationId: String): TaskSessionEntity? = rows[conversationId]

        override fun observeById(conversationId: String): Flow<TaskSessionEntity?> =
            flow.map { rows[conversationId] }

        override fun observeTasksFlow(limit: Int): Flow<List<TaskSessionEntity>> =
            flow.map { list -> list.filter { it.sessionKind == "task" }.take(limit) }

        override suspend fun listTasksSince(sinceMs: Long) =
            listTasks(Int.MAX_VALUE).filter { (it.finishedAtMs ?: it.updatedAtMs) >= sinceMs }
        override suspend fun listTasks(limit: Int): List<TaskSessionEntity> =
            rows.values.filter { it.sessionKind == "task" }.sortedByDescending { it.updatedAtMs }.take(limit)

        override fun observeActiveTasksFlow(): Flow<List<TaskSessionEntity>> = flow
        override fun observeAwaitingTasksFlow(): Flow<List<TaskSessionEntity>> = flow
        override fun observeScratchpadsFlow(limit: Int): Flow<List<TaskSessionEntity>> = flow
        override suspend fun listScratchpadIds(): List<String> = emptyList()
        override suspend fun markStaleActiveTasksInterrupted(reason: String, nowMs: Long, createdBeforeMs: Long): Int = 0

        override suspend fun updateTitle(conversationId: String, title: String, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(title = title, updatedAtMs = updatedAtMs) }
            publish()
        }

        override suspend fun updateStatus(conversationId: String, status: String, updatedAtMs: Long, finishedAtMs: Long?) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(status = status, updatedAtMs = updatedAtMs, finishedAtMs = finishedAtMs)
            }
            publish()
        }

        override suspend fun updatePendingRequest(
            conversationId: String,
            status: String,
            pendingRequestJson: String?,
            updatedAtMs: Long,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(status = status, pendingRequestJson = pendingRequestJson, updatedAtMs = updatedAtMs)
            }
            publish()
        }

        override suspend fun updateGrantedPacks(conversationId: String, grantedPacksJson: String, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(grantedPacksJson = grantedPacksJson, updatedAtMs = updatedAtMs)
            }
            publish()
        }

        override suspend fun updatePackGrants(
            conversationId: String,
            grantedPacksJson: String,
            oneTimePacksJson: String,
            updatedAtMs: Long,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(
                    grantedPacksJson = grantedPacksJson,
                    oneTimePacksJson = oneTimePacksJson,
                    updatedAtMs = updatedAtMs,
                )
            }
            publish()
        }

        override suspend fun listAwaitingTasks(): List<TaskSessionEntity> =
            rows.values.filter { it.sessionKind == "task" && it.status in setOf("awaiting_user", "awaiting_approval") }

        override suspend fun updateProgress(
            conversationId: String,
            tripCount: Int,
            tokensIn: Long,
            tokensOut: Long,
            updatedAtMs: Long,
            runId: String?,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                if (old.agentRunId != runId) return@computeIfPresent old
                old.copy(tripCount = tripCount, tokensIn = tokensIn, tokensOut = tokensOut, updatedAtMs = updatedAtMs)
            }
            publish()
        }

        override suspend fun markFinished(
            conversationId: String,
            status: String,
            summary: String?,
            updatedAtMs: Long,
            finishedAtMs: Long,
        ) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(
                    status = status,
                    summary = summary,
                    pendingRequestJson = null,
                    updatedAtMs = updatedAtMs,
                    finishedAtMs = finishedAtMs,
                )
            }
            publish()
        }

        override suspend fun deleteById(conversationId: String) {
            rows.remove(conversationId)
            publish()
        }
    }

    private class TestTaskArtifactDao : TaskArtifactDao {
        private val rows = ConcurrentHashMap<String, TaskArtifactEntity>()
        private val flow = MutableStateFlow<List<TaskArtifactEntity>>(emptyList())
        private fun publish() { flow.value = rows.values.sortedByDescending { it.createdAtMs } }
        override suspend fun upsert(artifact: TaskArtifactEntity) { rows[artifact.id] = artifact; publish() }
        override suspend fun upsertAll(artifacts: List<TaskArtifactEntity>) { artifacts.forEach { rows[it.id] = it }; publish() }
        override suspend fun getById(id: String): TaskArtifactEntity? = rows[id]
        override fun observeById(id: String): Flow<TaskArtifactEntity?> = flow.map { rows[id] }
        override suspend fun listForTask(taskConversationId: String): List<TaskArtifactEntity> =
            rows.values.filter { it.taskConversationId == taskConversationId }.sortedBy { it.createdAtMs }
        override fun observeForTask(taskConversationId: String): Flow<List<TaskArtifactEntity>> =
            flow.map { list -> list.filter { it.taskConversationId == taskConversationId }.sortedBy { it.createdAtMs } }
        override fun observeRecentMeta(limit: Int): Flow<List<TaskArtifactMetaRow>> =
            MutableStateFlow<List<TaskArtifactMetaRow>>(emptyList())
        override fun observeCountsByTask(): Flow<List<me.rerere.rikkahub.data.db.dao.TaskArtifactCountRow>> =
            MutableStateFlow(emptyList())
        override suspend fun deleteById(id: String) {
            rows.remove(id)
            publish()
        }
        override suspend fun deleteForTask(taskConversationId: String) {
            rows.entries.removeIf { it.value.taskConversationId == taskConversationId }
            publish()
        }
    }
}
