package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.FakeAgentRunDao
import me.rerere.rikkahub.data.agentrun.HeartbeatThrottle
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class RuntimeConcurrencyFixTest {

    // ---------------------------------------------------------------------
    // Escalation supersede race
    // ---------------------------------------------------------------------

    @Test
    fun `superseded escalation finally cleanup does not clobber the replacement pending row`() = runBlocking {
        val dao = HookTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val coordinator = TaskEscalationCoordinator(repo)
        val taskId = Uuid.random()
        repo.upsert(sampleTask(taskId, status = TaskSessionStatus.RUNNING))

        val first = async(Dispatchers.Default) {
            coordinator.awaitClarification(
                taskConversationId = taskId,
                escalation = PendingTaskEscalation(
                    id = "esc_old",
                    kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
                    question = "old?",
                    canParentAnswer = false,
                ),
            )
        }
        withTimeout(2_000L) {
            coordinator.pendingEscalations.first { it[taskId]?.id == "esc_old" }
        }
        assertEquals("esc_old", repo.getById(taskId)?.pendingEscalation?.id)

        val replacement = async(Dispatchers.Default) {
            coordinator.awaitCapabilityGrant(
                taskConversationId = taskId,
                escalation = PendingTaskEscalation(
                    id = "esc_new",
                    kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                    requestedPack = CapabilityPack.WORKSPACE,
                ),
            )
        }
        withTimeout(2_000L) {
            coordinator.pendingEscalations.first { it[taskId]?.id == "esc_new" }
        }
        val oldResolution = withTimeout(2_000L) { first.await() }
        assertTrue(oldResolution is EscalationResolution.Cancelled)
        assertEquals("superseded", (oldResolution as EscalationResolution.Cancelled).reason)

        // Old finally must leave the newer escalation's DB row and awaiting status untouched.
        assertEquals("esc_new", coordinator.getPending(taskId)?.id)
        val dbRow = repo.getById(taskId)!!
        assertEquals(TaskSessionStatus.AWAITING_APPROVAL, dbRow.status)
        assertEquals("esc_new", dbRow.pendingEscalation?.id)

        assertTrue(
            coordinator.resolveCapability(
                taskConversationId = taskId,
                approved = true,
                expectedEscalationId = "esc_new",
            ),
        )
        val replacementResolution = withTimeout(2_000L) { replacement.await() } as EscalationResolution.CapabilityDecision
        assertTrue(replacementResolution.approved)
        assertEquals(TaskSessionStatus.RUNNING, repo.getById(taskId)?.status)
        assertEquals(null, repo.getById(taskId)?.pendingEscalation)
    }

    // ---------------------------------------------------------------------
    // awaitTasks cleanup atomicity
    // ---------------------------------------------------------------------

    @Test
    fun `task_wait cleanup overlapping a concurrent new wait retains the new registration and state`() = runBlocking {
        val repo = TaskSessionRepository(HookTaskSessionDao())
        val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val engine = newEngine(repo, scope)
            val parent = MAIN_BOT_CONVERSATION_ID
            val flow = engine.observeWaitingTasks(parent)

            repeat(40) {
                val taskA = Uuid.random()
                val taskB = Uuid.random()
                repo.upsert(sampleTask(taskA, status = TaskSessionStatus.RUNNING))
                repo.upsert(sampleTask(taskB, status = TaskSessionStatus.RUNNING))
                val waitA = async { engine.awaitTasks(parent, listOf(taskA)) }
                withTimeout(2_000L) {
                    flow.first { it != null && it.taskIds == listOf(taskA) }
                }
                val waitB = async { engine.awaitTasks(parent, listOf(taskB)) }
                repo.markFinished(taskA, TaskSessionStatus.SUCCEEDED, "a done")
                val resA = withTimeout(2_000L) { waitA.await() }
                assertEquals("all_completed", resA.reason)
                assertTrue("wait B must remain registered while wait A cleans up", waitB.isActive)
                withTimeout(2_000L) {
                    flow.first { it != null && it.taskIds == listOf(taskB) }
                }
                assertTrue(engine.isWaitingForTasks(parent))
                repo.markFinished(taskB, TaskSessionStatus.SUCCEEDED, "b done")
                val resB = withTimeout(2_000L) { waitB.await() }
                assertEquals("all_completed", resB.reason)
                assertEquals(null, flow.value)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `many concurrent task_wait calls complete and clean up waiting state`() = runBlocking {
        val repo = TaskSessionRepository(HookTaskSessionDao())
        val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val engine = newEngine(repo, scope)
            val parent = MAIN_BOT_CONVERSATION_ID
            val flow = engine.observeWaitingTasks(parent)
            val tasks = List(24) { Uuid.random() }
            tasks.forEach { repo.upsert(sampleTask(it, status = TaskSessionStatus.RUNNING)) }
            val waits = tasks.map { id -> async { engine.awaitTasks(parent, listOf(id)) } }
            withTimeout(2_000L) {
                flow.first { it?.taskIds?.toSet() == tasks.toSet() }
            }
            tasks.forEach { repo.markFinished(it, TaskSessionStatus.SUCCEEDED, "done") }
            val results = withTimeout(5_000L) { waits.awaitAll() }
            assertTrue(results.all { it.reason == "all_completed" })
            assertFalse(engine.isWaitingForTasks(parent))
            assertEquals(null, flow.value)
        } finally {
            scope.cancel()
        }
    }

    // ---------------------------------------------------------------------
    // Pack grant persistence ordering
    // ---------------------------------------------------------------------

    @Test
    fun `rapid pack revocations persist latest state and never let delayed write re-grant revoked pack`() = runBlocking {
        val dao = HookTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val releaseFirstWrite = CompletableDeferred<Unit>()
        try {
            val taskId = Uuid.random()
            val engine = newEngine(repo, scope)
            val grantedSession = sampleTask(
                taskId,
                status = TaskSessionStatus.RUNNING,
                grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            )
            repo.upsert(grantedSession)
            engine.registerExternalSession(grantedSession)
            engine.resolveLiveAuthorizedPacks(
                taskId,
                setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            )

            val firstWriteStarted = CompletableDeferred<Unit>()
            val writes = AtomicInteger(0)
            dao.onUpdatePackGrants = { _, _, _, _ ->
                if (writes.incrementAndGet() == 1) {
                    firstWriteStarted.complete(Unit)
                    releaseFirstWrite.await()
                }
            }

            engine.revokePackForAllActiveTasks(CapabilityPack.WORKSPACE)
            withTimeout(2_000L) { firstWriteStarted.await() }
            // Second revocation happens while the first DB write is still in flight. Without
            // serialization, it could complete first and then be overwritten by the stale write.
            engine.revokePackForAllActiveTasks(CapabilityPack.PHONE_DAILY)
            delay(50)
            releaseFirstWrite.complete(Unit)
            withTimeout(5_000L) { engine.awaitPackPersistenceForTest() }

            val persisted = repo.getById(taskId)!!
            assertTrue("all revoked packs must stay revoked after persistence", persisted.grantedPacks.isEmpty())
            assertTrue("one-time packs must stay empty", persisted.oneTimeExceptionPacks.isEmpty())
            assertTrue(engine.effectivePacksFor(taskId).isEmpty())
        } finally {
            releaseFirstWrite.complete(Unit)
            scope.cancel()
        }
    }

    // ---------------------------------------------------------------------
    // Progress write ordering / heartbeat
    // ---------------------------------------------------------------------

    @Test
    fun `flushTaskProgressOnTurnEnd waits for collector even when caller was cancelled`() = runBlocking {
        val persisted = Collections.synchronizedList(mutableListOf<Triple<Int, Long, Long>>())
        val pending = MutableStateFlow<Triple<Int, Long, Long>?>(null)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.Default) {
            pending.filterNotNull().conflate().collect { value ->
                if (value.first == 1) {
                    // Simulate a DB write that has already started and is non-cooperative to cancellation.
                    withContext(NonCancellable) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                }
                persisted += value
                pending.compareAndSet(value, null)
            }
        }
        try {
            pending.value = Triple(1, 1L, 1L)
            withTimeout(2_000L) { firstStarted.await() }
            pending.value = Triple(2, 2L, 2L)
            val callerStarted = CompletableDeferred<Unit>()
            val caller = launch(Dispatchers.Default) {
                callerStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    flushTaskProgressOnTurnEnd(collector, pending) { finalProgress ->
                        persisted += finalProgress
                    }
                }
            }
            withTimeout(2_000L) { callerStarted.await() }
            delay(30)
            caller.cancel()
            delay(100)
            assertFalse(
                "final snapshot must wait until the progress collector stops",
                persisted.any { it.first == 2 },
            )
            releaseFirst.complete(Unit)
            withTimeout(3_000L) { runCatching { caller.join() } }
            assertEquals(listOf(Triple(1, 1L, 1L), Triple(2, 2L, 2L)), persisted.toList())
        } finally {
            // Never leave the NonCancellable collector blocked if an assertion/timeout above failed.
            releaseFirst.complete(Unit)
            collector.cancel()
        }
    }

    @Test
    fun `persistTaskProgressUpdate refreshes agent run heartbeat at a throttled rate`() = runBlocking {
        val dao = HookTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val runDao = FakeAgentRunDao()
        val runRepo = AgentRunRepository(runDao)
        val taskId = Uuid.random()
        val runId = "run-heartbeat"
        repo.upsert(sampleTask(taskId, status = TaskSessionStatus.RUNNING).copy(agentRunId = runId))
        runDao.insert(
            AgentRun(
                id = runId,
                kind = AgentRunKind.SubAgent.wire,
                domainId = taskId.toString(),
                status = "running",
                createdAtMs = 1L,
                updatedAtMs = 1L,
                heartbeatAtMs = 1L,
            )
        )
        var now = 1_000L
        val throttle = HeartbeatThrottle(minIntervalMs = 500L, clockMs = { now })
        persistTaskProgressUpdate(
            taskSessionRepo = repo,
            agentRunRepo = runRepo,
            conversationId = taskId,
            ledgerId = runId,
            heartbeatThrottle = throttle,
            steps = 3,
            tokensIn = 120L,
            tokensOut = 45L,
        )
        val firstBeat = runDao.getById(runId)!!.heartbeatAtMs!!
        assertTrue("first progress update must heartbeat the ledger", firstBeat > 1L)
        assertEquals(3, repo.getById(taskId)!!.tripCount)
        assertEquals(120L, repo.getById(taskId)!!.tokensIn)
        assertEquals(45L, repo.getById(taskId)!!.tokensOut)

        now = 1_200L // within throttle window
        persistTaskProgressUpdate(
            taskSessionRepo = repo,
            agentRunRepo = runRepo,
            conversationId = taskId,
            ledgerId = runId,
            heartbeatThrottle = throttle,
            steps = 4,
            tokensIn = 130L,
            tokensOut = 50L,
        )
        assertEquals(
            "throttled progress update must not redundantly rewrite heartbeat",
            firstBeat,
            runDao.getById(runId)!!.heartbeatAtMs,
        )
        assertEquals(4, repo.getById(taskId)!!.tripCount)
    }

    @Test
    fun `TaskSessionRepository updateProgress heartbeats linked agent run through repository`() = runBlocking {
        val dao = HookTaskSessionDao()
        val runDao = FakeAgentRunDao()
        val runRepo = AgentRunRepository(runDao)
        val repo = TaskSessionRepository(dao, agentRunRepository = runRepo)
        val taskId = Uuid.random()
        val runId = "run-progress"
        repo.upsert(sampleTask(taskId, status = TaskSessionStatus.RUNNING).copy(agentRunId = runId))
        runDao.insert(
            AgentRun(
                id = runId,
                kind = AgentRunKind.SubAgent.wire,
                domainId = taskId.toString(),
                status = "running",
                createdAtMs = 1L,
                updatedAtMs = 1L,
                heartbeatAtMs = 1L,
            )
        )
        repo.updateProgress(taskId, tripCount = 2, tokensIn = 77L, tokensOut = 33L, runId = runId)
        repo.updateProgress(taskId, tripCount = 99, tokensIn = 88L, tokensOut = 44L, runId = "previous")
        val row = runDao.getById(runId)!!
        assertTrue("updateProgress must refresh the linked agent_runs heartbeat", (row.heartbeatAtMs ?: 0L) > 1L)
        assertEquals(2, repo.getById(taskId)!!.tripCount)
    }

    // ---------------------------------------------------------------------
    // resolveModelId pins single-bot sources
    // ---------------------------------------------------------------------

    @Test
    fun `resolveModelId ignores drifting legacy assistant pointer`() = runBlocking {
        val mainModel = Model(id = Uuid.random(), modelId = "main", type = ModelType.CHAT, abilities = listOf(ModelAbility.TOOL))
        val legacyModel = Model(id = Uuid.random(), modelId = "legacy", type = ModelType.CHAT, abilities = listOf(ModelAbility.TOOL))
        val defaultRowModel = Model(id = Uuid.random(), modelId = "default-row", type = ModelType.CHAT, abilities = listOf(ModelAbility.TOOL))
        val provider = ProviderSetting.OpenAI(
            name = "Test",
            enabled = true,
            models = listOf(mainModel, legacyModel, defaultRowModel),
        )
        val legacyAssistant = Assistant(id = Uuid.random(), chatModelId = legacyModel.id)
        val defaultAssistant = Assistant(id = DEFAULT_ASSISTANT_ID, chatModelId = null)
        val settings = Settings(
            providers = listOf(provider),
            chatModelId = mainModel.id,
            assistantId = legacyAssistant.id,
            assistants = listOf(legacyAssistant, defaultAssistant),
        )
        assertEquals(
            mainModel.id,
            CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED),
        )
        assertEquals(
            mainModel.id,
            CapabilityPackCatalog.resolveModelId(settings, ModelTier.FAST),
        )

        // Pinned DEFAULT row model still takes precedence when explicitly configured.
        val withDefaultRowModel = settings.copy(
            assistants = listOf(legacyAssistant, defaultAssistant.copy(chatModelId = defaultRowModel.id)),
        )
        assertEquals(
            defaultRowModel.id,
            CapabilityPackCatalog.resolveModelId(withDefaultRowModel, ModelTier.BALANCED),
        )
    }

    // ---------------------------------------------------------------------
    // CoreMemory RAG batch rollback preserves original ids
    // ---------------------------------------------------------------------

    @Test
    fun `manage_rag edit plus delete rollback restores original content and id`() = runBlocking {
        val dao = RollingBackMemoryDao(failOnInsert = 2)
        val repo = MemoryRepository(dao)
        val original = repo.addMemory(
            assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
            content = "original",
            category = "projects",
            pinned = true,
            sourceTaskId = "src-1",
        )
        val ops = buildJsonArray {
            add(buildJsonObject {
                put("action", "edit")
                put("id", original.id)
                put("content", "edited")
            })
            add(buildJsonObject {
                put("action", "delete")
                put("id", original.id)
            })
            add(buildJsonObject {
                put("action", "create")
                put("content", "boom")
            })
        }
        val failure = runCatching {
            applyRagCurationOperations(repo, MemoryRepository.GLOBAL_MEMORY_ID, ops)
        }
        assertTrue(failure.isFailure)

        val after = repo.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID)
        assertEquals("rollback must leave exactly the original row", 1, after.size)
        val restored = after.single()
        assertEquals("original id must be preserved", original.id, restored.id)
        assertEquals("original", restored.content)
        assertEquals("projects", restored.category)
        assertTrue(restored.pinned)
        assertEquals("src-1", restored.sourceTaskId)
    }

    @Test
    fun `manage_rag rejects edit after delete and successful edit plus delete batch works`() = runBlocking {
        val dao = RollingBackMemoryDao(failOnInsert = 99)
        val repo = MemoryRepository(dao)
        val original = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "original")

        val invalid = buildJsonArray {
            add(buildJsonObject {
                put("action", "delete")
                put("id", original.id)
            })
            add(buildJsonObject {
                put("action", "edit")
                put("id", original.id)
                put("content", "nope")
            })
        }
        val rejected = runCatching {
            applyRagCurationOperations(repo, MemoryRepository.GLOBAL_MEMORY_ID, invalid)
        }
        assertTrue(rejected.isFailure)
        assertEquals("original", repo.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID).single().content)

        val valid = buildJsonArray {
            add(buildJsonObject {
                put("action", "edit")
                put("id", original.id)
                put("content", "edited")
            })
            add(buildJsonObject {
                put("action", "delete")
                put("id", original.id)
            })
        }
        applyRagCurationOperations(repo, MemoryRepository.GLOBAL_MEMORY_ID, valid)
        assertTrue(repo.getMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID).isEmpty())
    }

    // ---------------------------------------------------------------------
    // Helpers / fakes
    // ---------------------------------------------------------------------

    private fun sampleTask(
        taskId: Uuid,
        status: TaskSessionStatus = TaskSessionStatus.RUNNING,
        grantedPacks: Set<CapabilityPack> = setOf(CapabilityPack.WORKSPACE),
    ): TaskSession = TaskSession(
        conversationId = taskId,
        parentConversationId = MAIN_BOT_CONVERSATION_ID,
        agentRunId = null,
        sessionKind = SessionKind.TASK,
        triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = "Task ${taskId.toString().take(6)}",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = grantedPacks,
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = status,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    private fun newEngine(
        repo: TaskSessionRepository,
        scope: kotlinx.coroutines.CoroutineScope,
    ): TaskSessionEngine = TaskSessionEngine(
        taskSessionRepo = repo,
        taskArtifactRepo = TaskArtifactRepository(TestArtifactDao()),
        insertConversation = {},
        getConversationById = { null },
        readSettings = { Settings() },
        updateSettings = {},
        agentRunRepo = AgentRunRepository(FakeAgentRunDao()),
        escalationCoordinator = TaskEscalationCoordinator(repo),
        scope = scope,
        permissionModeProvider = { ChatPermissionMode.AUTO_REVIEW },
    )

    private class HookTaskSessionDao : TaskSessionDao {
        val rows = ConcurrentHashMap<String, TaskSessionEntity>()
        private val flow = MutableStateFlow<List<TaskSessionEntity>>(emptyList())
        var onUpdatePackGrants: (suspend (String, String, String, Long) -> Unit)? = null

        private fun publish() {
            flow.value = rows.values.sortedByDescending { it.updatedAtMs }
        }

        override suspend fun upsert(entity: TaskSessionEntity) {
            rows[entity.conversationId] = entity
            publish()
        }

        override suspend fun getById(conversationId: String): TaskSessionEntity? = rows[conversationId]

        override fun observeById(conversationId: String): Flow<TaskSessionEntity?> =
            flow.map { rows[conversationId] }

        override fun observeTasksFlow(limit: Int): Flow<List<TaskSessionEntity>> = flow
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
            onUpdatePackGrants?.invoke(conversationId, grantedPacksJson, oneTimePacksJson, updatedAtMs)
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

    private class TestArtifactDao : TaskArtifactDao {
        private val rows = ConcurrentHashMap<String, TaskArtifactEntity>()
        private val flow = MutableStateFlow<List<TaskArtifactEntity>>(emptyList())

        private fun publish() {
            flow.value = rows.values.sortedByDescending { it.createdAtMs }
        }

        override suspend fun upsert(artifact: TaskArtifactEntity) {
            rows[artifact.id] = artifact
            publish()
        }

        override suspend fun upsertAll(artifacts: List<TaskArtifactEntity>) {
            artifacts.forEach { rows[it.id] = it }
            publish()
        }

        override suspend fun getById(id: String): TaskArtifactEntity? = rows[id]
        override fun observeById(id: String): Flow<TaskArtifactEntity?> = flow.map { rows[id] }
        override suspend fun listForTask(taskConversationId: String): List<TaskArtifactEntity> =
            rows.values.filter { it.taskConversationId == taskConversationId }.sortedBy { it.createdAtMs }
        override fun observeForTask(taskConversationId: String): Flow<List<TaskArtifactEntity>> =
            flow.map { list -> list.filter { it.taskConversationId == taskConversationId }.sortedBy { it.createdAtMs } }
        override fun observeRecentMeta(limit: Int): Flow<List<TaskArtifactMetaRow>> = flow.map { emptyList() }
        override fun observeCountsByTask(): Flow<List<me.rerere.rikkahub.data.db.dao.TaskArtifactCountRow>> =
            flow.map { list ->
                list.groupingBy { it.taskConversationId }.eachCount().map { (id, cnt) ->
                    me.rerere.rikkahub.data.db.dao.TaskArtifactCountRow(id, cnt)
                }
            }
        override suspend fun deleteById(id: String) {
            rows.remove(id)
            publish()
        }
        override suspend fun deleteForTask(taskConversationId: String) {
            rows.entries.removeIf { it.value.taskConversationId == taskConversationId }
            publish()
        }
    }

    private class RollingBackMemoryDao(private val failOnInsert: Int) : MemoryDAO {
        private val rows = ConcurrentHashMap<Int, MemoryEntity>()
        private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())
        private var insertCount = 0
        private val nextId = AtomicInteger(0)

        private fun publish() {
            flow.value = rows.values.sortedBy { it.id }
        }

        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            flow.map { list -> list.filter { it.assistantId == assistantId } }

        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.values.filter { it.assistantId == assistantId }.sortedBy { it.id }

        override suspend fun getAllMemories(): List<MemoryEntity> = rows.values.sortedBy { it.id }
        override suspend fun getMemoryById(id: Int): MemoryEntity? = rows[id]

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            insertCount++
            if (insertCount == failOnInsert) throw IOException("simulated insert failure")
            val id = if (memory.id > 0) memory.id else nextId.incrementAndGet()
            rows[id] = memory.copy(id = id)
            publish()
            return id.toLong()
        }

        override suspend fun updateMemory(memory: MemoryEntity) {
            rows[memory.id] = memory
            publish()
        }

        override suspend fun deleteMemory(id: Int) {
            rows.remove(id)
            publish()
        }

        override suspend fun deleteMemoriesOfAssistant(assistantId: String) {
            rows.entries.removeIf { it.value.assistantId == assistantId }
            publish()
        }
    }
}
