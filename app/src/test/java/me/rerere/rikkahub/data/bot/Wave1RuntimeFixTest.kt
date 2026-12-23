package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.agentrun.FakeAgentRunDao
import me.rerere.rikkahub.data.ai.config.AppConfigSession
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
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
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.SendMessageResult
import me.rerere.rikkahub.service.markCronLedgerTerminal
import me.rerere.rikkahub.service.telegramActiveAssistant
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.workflow.condition.ConditionEvaluator
import me.rerere.rikkahub.workflow.condition.SolarTimes
import me.rerere.rikkahub.workflow.model.ConditionSpec
import me.rerere.rikkahub.workflow.model.WorkflowJson
import me.rerere.rikkahub.workflow.model.WorkflowContext
import me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class Wave1RuntimeFixTest {

    // ---------------------------------------------------------------------
    // Setup turn marker + AppConfigSession
    // ---------------------------------------------------------------------

    @Test
    fun `setup turn marker is armed, expires and clears`() {
        val id = Uuid.random()
        AppConfigSession.armSetupTurn(id)
        assertTrue(AppConfigSession.isSetupTurnArmed(id))
        assertFalse(
            AppConfigSession.isSetupTurnArmed(id, nowMs = System.currentTimeMillis() + 31L * 60_000L)
        )
        AppConfigSession.armSetupTurn(id)
        AppConfigSession.clearSetupTurn(id)
        assertFalse(AppConfigSession.isSetupTurnArmed(id))
        assertTrue(AppConfigSession.isSetupConversation(AppConfigSession.SETUP_CONVERSATION_ID))
        assertFalse(AppConfigSession.isSetupConversation(Uuid.random()))
    }

    // ---------------------------------------------------------------------
    // Escalation recovery
    // ---------------------------------------------------------------------

    @Test
    fun `recoverOrphanedEscalations fails stranded awaiting rows but preserves live waiver`() = runBlocking {
        val dao = TestTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val coordinator = TaskEscalationCoordinator(repo)
        val orphan = Uuid.random()
        repo.upsert(sampleTask(orphan).copy(
            status = TaskSessionStatus.AWAITING_USER,
            pendingEscalation = PendingTaskEscalation(
                id = "esc_orphan",
                kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
                question = "q",
                canParentAnswer = false,
            ),
        ))

        val recovered = coordinator.recoverOrphanedEscalations("restarted safely")
        assertEquals(1, recovered)
        val orphanAfter = repo.getById(orphan)!!
        assertEquals(TaskSessionStatus.FAILED, orphanAfter.status)
        assertNull(orphanAfter.pendingEscalation)
        assertTrue(orphanAfter.summary?.contains("restarted safely") == true)

        val live = Uuid.random()
        repo.upsert(sampleTask(live, status = TaskSessionStatus.RUNNING))
        val waiter = async(Dispatchers.Default) {
            coordinator.awaitCapabilityGrant(
                taskConversationId = live,
                escalation = PendingTaskEscalation(
                    id = "esc_live",
                    kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                    requestedPack = CapabilityPack.WORKSPACE,
                ),
            )
        }
        withTimeout(2_000L) {
            coordinator.pendingEscalations.first { live in it }
        }
        assertEquals(0, coordinator.recoverOrphanedEscalations())
        assertEquals(TaskSessionStatus.AWAITING_APPROVAL, repo.getById(live)?.status)
        assertEquals("esc_live", repo.getById(live)?.pendingEscalation?.id)
        assertTrue(coordinator.resolveCapability(live, approved = true))
        val res = withTimeout(2_000L) { waiter.await() } as EscalationResolution.CapabilityDecision
        assertTrue(res.approved)
        assertEquals(TaskSessionStatus.RUNNING, repo.getById(live)?.status)
    }

    // ---------------------------------------------------------------------
    // TaskSessionEngine waiting / one-time persistence / rollback
    // ---------------------------------------------------------------------

    @Test
    fun `concurrent task_wait calls on same parent keep independent registrations`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val engine = newEngine(repo)
        val a = Uuid.random()
        val b = Uuid.random()
        repo.upsert(sampleTask(a))
        repo.upsert(sampleTask(b))

        val waitA = async { engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(a)) }
        val waitB = async { engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(b)) }
        val flow = engine.observeWaitingTasks(MAIN_BOT_CONVERSATION_ID)
        withTimeout(1_000L) {
            flow.first { it != null && it.taskIds.toSet() == setOf(a, b) }
        }

        repo.markFinished(a, TaskSessionStatus.SUCCEEDED, "a done")
        val resA = withTimeout(1_000L) { waitA.await() }
        assertEquals("all_completed", resA.reason)
        assertEquals(listOf(a), resA.tasks.map { it.taskId })
        assertFalse("B wait must not be completed by A finishing", waitB.isCompleted)
        assertEquals(setOf(b), engine.observeWaitingTasks(MAIN_BOT_CONVERSATION_ID).value?.taskIds?.toSet())

        repo.markFinished(b, TaskSessionStatus.SUCCEEDED, "b done")
        val resB = withTimeout(1_000L) { waitB.await() }
        assertEquals("all_completed", resB.reason)
        assertEquals(listOf(b), resB.tasks.map { it.taskId })
        assertNull(engine.observeWaitingTasks(MAIN_BOT_CONVERSATION_ID).value)
    }

    @Test
    fun `task_wait wakes parent for direct-user clarification capability request and tool approval`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val coordinator = TaskEscalationCoordinator(repo)
        val engine = newEngine(repo, coordinator)
        val parent = Uuid.random()

        val directClarify = Uuid.random()
        repo.upsert(sampleTask(directClarify).copy(
            parentConversationId = parent,
            status = TaskSessionStatus.AWAITING_USER,
            pendingEscalation = PendingTaskEscalation(
                id = "esc_direct",
                kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
                question = "Confirm?",
                canParentAnswer = false,
            ),
        ))
        val capTask = Uuid.random()
        repo.upsert(sampleTask(capTask).copy(
            parentConversationId = parent,
            status = TaskSessionStatus.AWAITING_APPROVAL,
            pendingEscalation = PendingTaskEscalation(
                id = "esc_cap",
                kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                requestedPack = CapabilityPack.BROWSER_INTERACT,
            ),
        ))
        val toolTask = Uuid.random()
        repo.upsert(sampleTask(toolTask).copy(parentConversationId = parent))
        coordinator.registerToolApprovalWait(toolTask, "call-1", "workspace_shell", "{}")

        val res = withTimeout(1_000L) {
            engine.awaitTasks(parent, listOf(directClarify, capTask, toolTask))
        }
        assertEquals("task_needs_parent_action", res.reason)
        val snap = res.tasks.associateBy { it.taskId }
        assertNotNull(snap[directClarify]?.pendingEscalation)
        assertFalse(snap[directClarify]!!.pendingEscalation!!.canParentAnswer)
        assertEquals(TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST, snap[capTask]?.pendingEscalation?.kind)
        assertEquals(TaskEscalationCoordinator.KIND_TOOL_APPROVAL, snap[toolTask]?.pendingEscalation?.kind)
        assertNull(engine.observeWaitingTasks(parent).value)
    }

    @Test
    fun `one-time capability grant persists in repository and survives engine re-registration`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val coordinator = TaskEscalationCoordinator(repo)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settings = MutableStateFlow(Settings(enabledCapabilityPacks = emptySet()))
            val engine = newEngine(repo, coordinator, settings = settings, scope = scope)
            val taskId = Uuid.random()
            repo.upsert(sampleTask(taskId, grantedPacks = emptySet()))

            val pending = async(Dispatchers.Default) {
                engine.handleCapabilityEscalation(
                    taskConversationId = taskId,
                    requestedPack = CapabilityPack.BROWSER_INTERACT,
                    reason = "click export",
                    targetScope = null,
                )
            }
            withTimeout(2_000L) {
                coordinator.pendingEscalations.first { taskId in it }
            }
            assertTrue(
                coordinator.resolveCapability(
                    taskConversationId = taskId,
                    approved = true,
                    grantGlobally = false,
                    expectedEscalationId = coordinator.getPending(taskId)?.id,
                    expectedPack = CapabilityPack.BROWSER_INTERACT,
                )
            )
            val decision = withTimeout(2_000L) { pending.await() } as EscalationResolution.CapabilityDecision
            assertTrue(decision.approved)
            assertFalse(decision.grantGlobally)

            val persisted = repo.getById(taskId)!!
            assertTrue(CapabilityPack.BROWSER_INTERACT in persisted.oneTimeExceptionPacks)
            assertTrue(CapabilityPack.BROWSER_INTERACT in persisted.grantedPacks)

            // New engine instance + empty global packs: persisted one-time grant survives.
            val restarted = newEngine(repo, TaskEscalationCoordinator(repo), settings = settings, scope = scope)
            restarted.registerExternalSession(persisted)
            assertTrue(
                CapabilityPack.BROWSER_INTERACT in restarted.resolveLiveAuthorizedPacks(taskId, emptySet())
            )
            // Global ON -> OFF still revokes immediately (precedence over one-time).
            restarted.resolveLiveAuthorizedPacks(taskId, setOf(CapabilityPack.BROWSER_INTERACT))
            assertFalse(
                CapabilityPack.BROWSER_INTERACT in restarted.resolveLiveAuthorizedPacks(taskId, emptySet())
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `dispatch rolls back maps and ledger when conversation insert fails`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val agentRunDao = FakeAgentRunDao()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val settings = taskSettings()
            val engine = newEngine(
                repo,
                TaskEscalationCoordinator(repo),
                settings = MutableStateFlow(settings),
                scope = scope,
                agentRunDao = agentRunDao,
                insertConversation = { throw IOException("disk full") },
            )
            val outcome = engine.dispatch(
                MAIN_BOT_CONVERSATION_ID,
                TaskDispatchRequest(title = "Rollback", task = "do work"),
            )
            assertTrue(outcome is DispatchOutcome.Rejected)
            assertEquals("dispatch_failed", (outcome as DispatchOutcome.Rejected).error)
            assertTrue(repo.listTasks().isEmpty())
            assertEquals(0, engine.activeTaskCount())
            val rows = agentRunDao.snapshot()
            assertEquals(1, rows.size)
            assertEquals(AgentRunStatus.failed.name, rows.single().status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `dispatch parentRunId is ledger id not parent conversation uuid`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val agentRunDao = FakeAgentRunDao()
        withTimeout(5_000L) {
            val engine = newEngine(
                repo,
                TaskEscalationCoordinator(repo),
                settings = MutableStateFlow(taskSettings()),
                scope = this,
                agentRunDao = agentRunDao,
                insertConversation = {},
            )
            engine.useSuccessfulTaskTurn()
            val outcome = engine.dispatch(
                MAIN_BOT_CONVERSATION_ID,
                TaskDispatchRequest(title = "Parent Run", task = "do work", notifyParentOnFinish = false),
            )
            assertTrue(outcome is DispatchOutcome.Dispatched)
            val mainTask = (outcome as DispatchOutcome.Dispatched).session
            val ledger = agentRunDao.snapshot().single()
            assertNull(ledger.parentRunId)
            assertFalse(ledger.parentRunId == MAIN_BOT_CONVERSATION_ID.toString())

            // A child dispatched with a parent task row must reference the parent's ledger id.
            val parentId = Uuid.random()
            repo.upsert(sampleTask(parentId).copy(agentRunId = "run-parent-ledger"))
            val childOutcome = engine.dispatch(
                parentId,
                TaskDispatchRequest(title = "Child Run", task = "do nested work", notifyParentOnFinish = false),
            )
            assertTrue(childOutcome is DispatchOutcome.Dispatched)
            val childTask = (childOutcome as DispatchOutcome.Dispatched).session
            val childLedger = agentRunDao.snapshot().first { it.id == childTask.agentRunId }
            assertEquals("run-parent-ledger", childLedger.parentRunId)
            assertEquals("all_completed", engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(mainTask.conversationId)).reason)
            assertEquals("all_completed", engine.awaitTasks(parentId, listOf(childTask.conversationId)).reason)
            assertEquals(0, engine.activeTaskCount())
            assertEquals(listOf(AgentRunStatus.succeeded.name, AgentRunStatus.succeeded.name),
                agentRunDao.snapshot().map { it.status })
        }
    }

    private fun TaskSessionEngine.useSuccessfulTaskTurn() {
        hasPendingSteerProvider = { false }
        taskTurnExecutorForTest = { session ->
            recordTaskReport(session.conversationId, TaskReportPayload(TaskSessionStatus.SUCCEEDED, "completed"))
            SendMessageResult(success = true)
        }
    }

    @Test
    fun `dispatch pins task conversation to Main Bot despite legacy template assistant binding`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        withTimeout(5_000L) {
            val legacyId = Uuid.random()
            val legacyAssistant = Assistant(
                id = legacyId,
                name = "Legacy",
                workspaceId = Uuid.random(),
                enabledSkills = setOf("legacy-skill"),
                mcpServers = setOf(Uuid.random()),
                enableMemory = false,
            )
            val mainAssistant = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")
            val template = SubAgentProfile(
                name = "LegacyBound",
                systemPrompt = "template prompt",
                assistantId = legacyId,
                capabilityPacks = setOf(CapabilityPack.WORKSPACE),
                modelTier = ModelTier.BALANCED,
                workspaceCwd = "/workspace/legacy-template",
                presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
            )
            val settings = taskSettings().copy(
                botModeMigrated = true,
                assistants = listOf(legacyAssistant, mainAssistant),
                subAgents = listOf(template),
            )
            val inserted = mutableListOf<Conversation>()
            val engine = newEngine(
                repo,
                settings = MutableStateFlow(settings),
                scope = this,
                insertConversation = { inserted += it },
                getConversation = { id -> inserted.firstOrNull { it.id == id } },
            )
            engine.useSuccessfulTaskTurn()

            val outcome = engine.dispatch(
                MAIN_BOT_CONVERSATION_ID,
                TaskDispatchRequest(title = "Pinned", task = "do work", templateName = "LegacyBound", notifyParentOnFinish = false),
            )
            assertTrue(outcome is DispatchOutcome.Dispatched)
            val dispatched = outcome as DispatchOutcome.Dispatched
            val conversation = inserted.single()
            assertEquals(
                "Task conversation must pin the Main Bot assistant, not template.assistantId",
                DEFAULT_ASSISTANT_ID,
                conversation.assistantId,
            )
            assertEquals("/workspace/legacy-template", conversation.workspaceCwd)
            assertEquals("template prompt", conversation.customSystemPrompt)
            assertEquals(TaskPresentationMode.DIRECT_DELIVERABLE, dispatched.session.presentationMode)
            assertTrue(dispatched.session.grantedPacks.contains(CapabilityPack.WORKSPACE))
            assertEquals("all_completed", engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(conversation.id)).reason)
            assertEquals(0, engine.activeTaskCount())
            assertEquals(TaskSessionStatus.SUCCEEDED, repo.getById(conversation.id)?.status)
        }
    }

    @Test
    fun `steerTaskDetailed returns precise rejection reasons`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val engine = newEngine(repo)
        val unknown = Uuid.random()
        assertEquals(
            "unknown_task_id",
            (engine.steerTaskDetailed(unknown, "hi") as SteerTaskOutcome.Rejected).error,
        )
        val nonTask = Uuid.random()
        repo.upsert(sampleTask(nonTask).copy(sessionKind = SessionKind.SCRATCHPAD))
        assertEquals(
            "not_a_task_session",
            (engine.steerTaskDetailed(nonTask, "hi") as SteerTaskOutcome.Rejected).error,
        )
        val running = Uuid.random()
        repo.upsert(sampleTask(running, status = TaskSessionStatus.RUNNING))
        assertEquals(
            "task_not_terminal",
            (engine.steerTaskDetailed(running, "hi") as SteerTaskOutcome.Rejected).error,
        )
        val workflow = Uuid.random()
        repo.upsert(sampleTask(workflow).copy(triggerSource = TaskTriggerSource.WORKFLOW))
        assertEquals(
            "workflow_session_not_steerable",
            (engine.steerTaskDetailed(workflow, "hi") as SteerTaskOutcome.Rejected).error,
        )
        assertEquals(
            "invalid_message",
            (engine.steerTaskDetailed(running, "   ") as SteerTaskOutcome.Rejected).error,
        )
    }

    @Test
    fun `HeadlessConversations token refcount isolates shared conversation marks`() {
        val conv = Uuid.random()
        try {
            HeadlessConversations.acquireBrowserHeadless(conv, "telegram:1")
            HeadlessConversations.acquireBrowserHeadless(conv, "telegram:2")
            assertTrue(HeadlessConversations.isHeadless(conv))
            assertFalse(HeadlessConversations.shouldAutoApprove(conv))
            HeadlessConversations.releaseBrowserHeadless(conv, "telegram:1")
            assertTrue("second turn still owns mark", HeadlessConversations.isHeadless(conv))
            HeadlessConversations.releaseBrowserHeadless(conv, "telegram:2")
            assertFalse(HeadlessConversations.isHeadless(conv))

            HeadlessConversations.markBrowserHeadless(conv)
            assertTrue(HeadlessConversations.isHeadless(conv))
            HeadlessConversations.unmark(conv)
            assertFalse(HeadlessConversations.isHeadless(conv))
        } finally {
            HeadlessConversations.unmark(conv)
        }
    }

    // ---------------------------------------------------------------------
    // Catalog / readiness / model compatibility
    // ---------------------------------------------------------------------

    @Test
    fun `CapabilityPackCatalog exposes baseline packs readiness and local model compatibility`() {
        val baseline = CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS
        assertTrue("search_web" in baseline)
        assertTrue("task_report" in baseline)
        assertTrue("browser_open" in baseline)
        assertFalse("ask_user" in baseline)
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("ask_user", CapabilityPack.entries.toSet()))
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("workspace_shell", emptySet()))
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("browser_get_cookies", CapabilityPack.entries.toSet()))
        assertTrue("post_notification" in CapabilityPackCatalog.workerToolsForPack(CapabilityPack.PHONE_DAILY))
        assertTrue("get_location" in CapabilityPackCatalog.workerToolsForPack(CapabilityPack.PRIVACY_EXTERNAL))
        assertFalse(LocalToolOption.Notification in CapabilityPackCatalog.mainToolOptions(emptySet()))
        assertTrue(LocalToolOption.Notification in CapabilityPackCatalog.mainToolOptions(setOf(CapabilityPack.PHONE_DAILY)))
        val catalog = CapabilityPackCatalog.describeWorkerTools(emptySet())
        assertTrue(catalog.contains("baseline (always mounted, no pack)"))
        assertTrue(catalog.contains("workspace: disabled"))
        assertTrue(catalog.contains("browser_get_cookies"))

        val cloudModel = Model(id = Uuid.random(), modelId = "cloud", displayName = "Cloud", type = ModelType.CHAT)
        val localNoTools = Model(id = Uuid.random(), modelId = "local-no-tool", type = ModelType.CHAT)
        val localSmall = Model(
            id = Uuid.random(),
            modelId = "local-small",
            type = ModelType.CHAT,
            abilities = listOf(ModelAbility.TOOL),
            contextLength = 2048,
        )
        val localGood = Model(
            id = Uuid.random(),
            modelId = "local-good",
            type = ModelType.CHAT,
            abilities = listOf(ModelAbility.TOOL),
            contextLength = 4096,
        )
        val settings = Settings(
            providers = listOf(
                ProviderSetting.OpenAI(
                    name = "Cloud",
                    enabled = true,
                    models = listOf(cloudModel),
                ),
                ProviderSetting.LiteRtLocal(
                    enabled = true,
                    models = listOf(localNoTools, localSmall, localGood),
                ),
            ),
            chatModelId = cloudModel.id,
        )
        assertEquals(cloudModel.id, CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED))
        // Incompatible local overrides fall back to the compatible cloud model.
        assertEquals(
            cloudModel.id,
            CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED, overrideModelId = localNoTools.id),
        )
        assertEquals(
            cloudModel.id,
            CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED, overrideModelId = localSmall.id),
        )
        assertEquals(
            localGood.id,
            CapabilityPackCatalog.resolveModelId(settings, ModelTier.BALANCED, overrideModelId = localGood.id),
        )
    }

    @Test
    fun `BotPrompts documents authoritative tool catalog and dynamic granted pack tools`() {
        val main = BotPrompts.buildMainBotStablePrompt()
        assertTrue(main.contains("search_web"))
        assertTrue(main.contains("task_report"))
        assertTrue(main.contains("browser_get_cookies"))
        assertTrue(main.contains("schedule_job"))
        assertTrue(main.contains("phone_daily"))
        assertTrue(main.contains("privacy_external"))
        assertTrue(main.contains("PRoot"))

        val worker = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Build",
            contextSlice = null,
            grantedPacks = setOf(CapabilityPack.WORKSPACE),
            workspaceCwd = "/workspace",
        )
        assertTrue(worker.contains("granted_pack_tools:"))
        assertTrue(worker.contains("workspace_shell"))
        val emptyWorker = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Simple",
            contextSlice = null,
            grantedPacks = emptySet(),
            workspaceCwd = null,
        )
        assertTrue(emptyWorker.contains("none (baseline tools only)"))
        assertTrue(emptyWorker.contains("baseline_tool_names:"))
    }

    @Test
    fun `TaskTools exposes readiness and removes dead max_trips`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val artifactRepo = TaskArtifactRepository(TestTaskArtifactDao())
        val taskId = Uuid.random()
        repo.upsert(sampleTask(taskId, grantedPacks = setOf(CapabilityPack.WORKSPACE)))
        val inspect = taskInspectTool(
            taskSessionRepo = repo,
            taskArtifactRepo = artifactRepo,
            toolReadinessProvider = {
                TaskToolReadiness(
                    availableTools = listOf("search_web", "workspace_shell"),
                    workspaceReady = true,
                    mcpToolCount = 0,
                )
            },
        )
        val out = (inspect.execute(buildJsonObject { put("task_id", taskId.toString()) }).single() as UIMessagePart.Text).text
        assertFalse("max_trips dead field must be removed", out.contains("max_trips"))
        assertTrue(out.contains("\"workspace_ready\":true"))
        assertTrue(out.contains("workspace_shell"))

        val artifact = TaskArtifact(
            id = "art_x",
            taskConversationId = taskId,
            type = ArtifactType.FILE,
            title = "Local",
            description = "",
            uriOrPath = "/data/local/tmp/secret.txt",
        )
        val denial = stageAndSanitizeArtifactsStrict(
            artifacts = listOf(artifact),
            taskConversationId = taskId,
            taskWorkspaceId = null,
            hasWorkspaceAccess = false,
        )
        assertTrue(denial.staged.isEmpty())
        assertTrue(denial.rejectedReasons.single().contains("app_files_dir_unavailable"))

        val engine = newEngine(repo)
        repo.upsert(sampleTask(Uuid.random(), status = TaskSessionStatus.RUNNING))
        val runningId = repo.listTasks().first().conversationId
        val steerOut = (taskSteerTool(engine).execute(buildJsonObject {
            put("task_id", runningId.toString())
            put("message", "do x")
        }).single() as UIMessagePart.Text).text
        val steerJson = Json.parseToJsonElement(steerOut).jsonObject
        assertEquals("task_not_terminal", steerJson["error"]?.jsonPrimitive?.content)

        // Rejected artifacts fail closed: ok=false, status=failed, and no raw path accepted.
        val reportRaw = (taskReportTool(engine, artifactRepo, taskId).execute(buildJsonObject {
            put("status", "succeeded")
            put("summary", "done")
            put("artifacts", buildJsonArray {
                add(buildJsonObject {
                    put("type", "file")
                    put("title", "Secret")
                    put("uri_or_path", "/data/local/tmp/secret.txt")
                })
            })
        }).single() as UIMessagePart.Text).text
        val reportJson = Json.parseToJsonElement(reportRaw).jsonObject
        assertEquals("false", reportJson["ok"]?.jsonPrimitive?.content)
        assertEquals("failed", reportJson["status"]?.jsonPrimitive?.content)
        assertTrue(
            reportJson["rejected_artifacts"]?.jsonArray?.single()?.jsonPrimitive?.content
                ?.contains("app_files_dir_unavailable") == true
        )
        assertEquals(
            TaskSessionStatus.FAILED,
            engine.getRecordedReport(taskId)?.status,
        )
    }

    @Test
    fun `task_inspect and task_cancel reject non-task sessions and still work for tasks`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val artifactRepo = TaskArtifactRepository(TestTaskArtifactDao())
        val engine = newEngine(repo)
        val mainId = Uuid.random()
        val scratchId = Uuid.random()
        val queuedTaskId = Uuid.random()
        repo.upsert(sampleTask(mainId).copy(sessionKind = SessionKind.MAIN_BOT))
        repo.upsert(sampleTask(scratchId).copy(sessionKind = SessionKind.SCRATCHPAD))
        repo.upsert(sampleTask(queuedTaskId, status = TaskSessionStatus.QUEUED))

        val inspect = taskInspectTool(repo, artifactRepo)
        val cancel = taskCancelTool(engine, repo)

        for ((tool, name) in listOf(inspect to "task_inspect", cancel to "task_cancel")) {
            for (nonTaskId in listOf(mainId, scratchId)) {
                val text = (tool.execute(buildJsonObject {
                    put("task_id", nonTaskId.toString())
                }).single() as UIMessagePart.Text).text
                val error = Json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content
                assertEquals("$name must reject non-task sessions", "not_a_task_session", error)
            }
        }

        val taskInspectText = (inspect.execute(buildJsonObject {
            put("task_id", queuedTaskId.toString())
        }).single() as UIMessagePart.Text).text
        assertTrue(taskInspectText.contains("\"task_id\":\"$queuedTaskId\""))

        val cancelText = (cancel.execute(buildJsonObject {
            put("task_id", queuedTaskId.toString())
        }).single() as UIMessagePart.Text).text
        val cancelJson = Json.parseToJsonElement(cancelText).jsonObject
        assertEquals("true", cancelJson["ok"]?.jsonPrimitive?.content)
        assertEquals(TaskSessionStatus.CANCELLED, repo.getById(queuedTaskId)?.status)
    }

    // ---------------------------------------------------------------------
    // Core memory rollback + stats cleanup
    // ---------------------------------------------------------------------

    @Test
    fun `manage_rag batch compensates on failure and unregister clears stats`() = runBlocking {
        val dao = FailingInsertMemoryDao(failOnInsert = 3)
        val repo = MemoryRepository(dao)
        repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "existing")
        val ops = buildJsonArray {
            add(buildJsonObject {
                put("action", "create")
                put("content", "new one")
            })
            add(buildJsonObject {
                put("action", "create")
                put("content", "new two")
            })
        }
        val failed = runCatching { applyRagCurationOperations(repo, MemoryRepository.GLOBAL_MEMORY_ID, ops) }
        assertTrue(failed.isFailure)
        assertEquals(listOf("existing"), repo.getGlobalMemories().map { it.content })

        val sessionId = Uuid.random()
        MemoryCurationSessionRegistry.register(sessionId)
        MemoryCurationSessionRegistry.recordReadMemoriesSucceeded(sessionId)
        MemoryCurationSessionRegistry.recordRagOperations(sessionId, 2)
        MemoryCurationSessionRegistry.unregister(sessionId)
        val stats = MemoryCurationSessionRegistry.consumeStats(sessionId)
        assertFalse(stats.readMemoriesSucceeded)
        assertEquals(0, stats.ragOperations)
        assertEquals(CoreMemoryWriteAttemptStatus.NONE, stats.lastWriteOutcome)
    }

    // ---------------------------------------------------------------------
    // Workflow / solar / condition / approval redaction
    // ---------------------------------------------------------------------

    @Test
    fun `WorkflowApprovalRenderer redacts nested secrets urls and headers`() {
        val args = buildJsonObject {
            put("definition", buildJsonObject {
                put("name", "Leaky")
                put("trigger", buildJsonObject { put("type", "manual") })
                put("actions", buildJsonArray {
                    add(buildJsonObject {
                        put("tool", "web_fetch")
                        put("args", buildJsonObject {
                            put("url", "https://alice:passw0rd@example.com/api?token=querysecret")
                            put("headers", buildJsonObject {
                                put("Authorization", "Bearer bearer-secret-token")
                                put("X-Api-Key", "api-secret-value")
                            })
                            put("env", buildJsonObject {
                                put("API_TOKEN", "env-secret-value")
                            })
                        })
                    })
                })
            })
        }.toString()
        val plain = WorkflowApprovalRenderer.renderPlain("workflow_create", args)
        val html = WorkflowApprovalRenderer.renderTelegramHtml("workflow_create", args)
        listOf(
            "passw0rd", "querysecret", "bearer-secret-token", "api-secret-value", "env-secret-value"
        ).forEach { secret ->
            assertFalse("plain leaked $secret: $plain", plain.contains(secret))
            assertFalse("html leaked $secret: $html", html.contains(secret))
        }
        assertTrue(plain.contains("***"))
    }

    @Test
    fun `WorkflowJson validates timezone MAC and battery_above upper bound`() {
        val tools = setOf("post_notification")
        fun parse(json: String) = WorkflowJson.parse(json, tools)

        val badTz = parse("""{"name":"TZ","trigger":{"type":"time_cron","params":{"time_of_day":"09:00","timezone":"Not/AZone"}},"actions":[{"tool":"post_notification","args":{}}]}""")
        assertTrue(badTz is WorkflowJson.ParseResult.Err)
        assertEquals("invalid_trigger", (badTz as WorkflowJson.ParseResult.Err).error)

        val goodTz = parse("""{"name":"TZ","trigger":{"type":"time_cron","params":{"time_of_day":"09:00","timezone":"America/New_York"}},"actions":[{"tool":"post_notification","args":{}}]}""")
        assertTrue(goodTz is WorkflowJson.ParseResult.Ok)

        val badMac = parse("""{"name":"BT","trigger":{"type":"bluetooth_device_connected","params":{"device_address":"not-a-mac"}},"actions":[{"tool":"post_notification","args":{}}]}""")
        assertTrue(badMac is WorkflowJson.ParseResult.Err)
        assertEquals("invalid_trigger", (badMac as WorkflowJson.ParseResult.Err).error)

        val goodMac = parse("""{"name":"BT","trigger":{"type":"bluetooth_device_connected","params":{"device_address":"12:34:56:78:9A:BC"}},"actions":[{"tool":"post_notification","args":{}}]}""")
        assertTrue(goodMac is WorkflowJson.ParseResult.Ok)

        val badBattery = parse("""{"name":"Bat","trigger":{"type":"manual"},"conditions":[{"type":"battery_above","params":{"percent":100}}],"actions":[{"tool":"post_notification","args":{}}]}""")
        assertTrue(badBattery is WorkflowJson.ParseResult.Err)
        assertEquals("invalid_condition", (badBattery as WorkflowJson.ParseResult.Err).error)
    }

    @Test
    fun `SolarTimes distinguishes polar day and polar night`() {
        val zone = ZoneId.of("Europe/Oslo")
        val summer = ZonedDateTime.of(2026, 6, 21, 12, 0, 0, 0, zone)
        assertFalse(
            "polar day has no sunset",
            SolarTimes.isAfterSunset(summer, 69.6492, 18.9553, 0),
        )
        assertFalse(
            "polar day has no sunrise",
            SolarTimes.isBeforeSunrise(summer, 69.6492, 18.9553, 0),
        )
        val winter = ZonedDateTime.of(2026, 12, 21, 12, 0, 0, 0, zone)
        assertTrue(
            "polar night is after sunset all day",
            SolarTimes.isAfterSunset(winter, 69.6492, 18.9553, 0),
        )
        assertTrue(
            "polar night is before sunrise all day",
            SolarTimes.isBeforeSunrise(winter, 69.6492, 18.9553, 0),
        )
    }

    @Test
    fun `ConditionEvaluator WiFi matching is case-insensitive`() {
        val ctx = WorkflowContext(
            nowMs = ZonedDateTime.of(
                LocalDate.of(2026, 5, 7),
                LocalTime.NOON,
                ZoneId.of("UTC"),
            ).toInstant().toEpochMilli(),
            batteryLevel = 100,
            isCharging = false,
            wifiSsid = "homewifi",
            foregroundPackage = null,
            screenOn = true,
            latitude = null,
            longitude = null,
        )
        assertTrue(ConditionEvaluator.evaluate(ConditionSpec.WifiSsidIs("HomeWiFi"), ctx))
        assertTrue(ConditionEvaluator.evaluate(ConditionSpec.WifiSsidIn(listOf("HOMEWIFI", "Office")), ctx))
        assertTrue(ConditionEvaluator.evaluate(ConditionSpec.BatteryAbove(99), ctx))
    }

    @Test
    fun `Telegram helper picks pinned Main Bot assistant in Bot mode`() {
        val other = Assistant(name = "Other", chatModelId = null)
        val default = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Bot", chatModelId = null)
        val settings = Settings(
            botModeMigrated = true,
            assistantId = other.id,
            assistants = listOf(other, default),
        )
        assertEquals(DEFAULT_ASSISTANT_ID, settings.telegramActiveAssistant().id)
        val legacy = Settings(
            botModeMigrated = false,
            assistantId = other.id,
            assistants = listOf(other, default),
        )
        assertEquals(other.id, legacy.telegramActiveAssistant().id)
    }

    // ---------------------------------------------------------------------
    // Wave 8 runtime-core regressions (R2, R5, R6)
    // ---------------------------------------------------------------------

    @Test
    fun `external Cron session registers ledger and global packs for escalation and cancel sync`() = runBlocking {
        val dao = TestTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val runDao = FakeAgentRunDao()
        val runRepo = AgentRunRepository(runDao)
        val coordinator = TaskEscalationCoordinator(repo)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val engine = newEngine(repo, coordinator, scope = scope, agentRunDao = runDao)
            val taskId = Uuid.random()
            val runId = runRepo.open(kind = AgentRunKind.Cron, domainId = "job-1:1000")
            val session = sampleTask(
                taskId,
                grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            ).copy(
                triggerSource = TaskTriggerSource.CRON,
                agentRunId = runId,
            )
            repo.upsert(session)
            engine.registerExternalSession(
                session,
                globalEnabledPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            )

            // Global ON->OFF before the first tool step must revoke the pack immediately.
            assertEquals(
                setOf(CapabilityPack.WORKSPACE),
                engine.resolveLiveAuthorizedPacks(taskId, setOf(CapabilityPack.WORKSPACE)),
            )
            assertEquals(setOf(CapabilityPack.WORKSPACE), engine.effectivePacksFor(taskId))
            withTimeout(2_000L) { engine.awaitPackPersistenceForTest() }
            assertEquals(setOf(CapabilityPack.WORKSPACE), repo.getById(taskId)?.grantedPacks)

            // Suspending on capability escalation must move the Cron agent_runs ledger to
            // awaiting_approval, and cancelTask must terminate it as cancelled.
            val pending = async(Dispatchers.Default) {
                engine.handleCapabilityEscalation(
                    taskConversationId = taskId,
                    requestedPack = CapabilityPack.BROWSER_INTERACT,
                    reason = "need browser",
                    targetScope = null,
                )
            }
            withTimeout(2_000L) { coordinator.pendingEscalations.first { it[taskId] != null } }
            assertEquals(AgentRunStatus.awaiting_approval.name, runRepo.getById(runId)?.status)

            assertTrue(engine.cancelTask(taskId))
            val resolution = withTimeout(2_000L) { pending.await() }
            assertTrue(resolution is EscalationResolution.Cancelled)
            assertEquals(AgentRunStatus.cancelled.name, runRepo.getById(runId)?.status)
            assertEquals(TaskSessionStatus.CANCELLED, repo.getById(taskId)?.status)

            engine.finishExternalSession(taskId)
            assertFalse(engine.tracksAuthorization(taskId))
            assertTrue(engine.effectivePacksFor(taskId).isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `markCronLedgerTerminal closes a running Cron ledger and never overwrites terminal rows`() = runBlocking {
        val runDao = FakeAgentRunDao()
        val runRepo = AgentRunRepository(runDao)
        val runId = runRepo.open(kind = AgentRunKind.Cron, domainId = "job-cancel:42")

        markCronLedgerTerminal(runRepo, runId, AgentRunStatus.cancelled, "worker_cancelled")
        assertEquals(AgentRunStatus.cancelled.name, runRepo.getById(runId)?.status)
        assertEquals("worker_cancelled", runRepo.getById(runId)?.lastError)

        // Idempotent: a later failure classification cannot rewrite a terminal row.
        markCronLedgerTerminal(runRepo, runId, AgentRunStatus.failed, "late")
        assertEquals(AgentRunStatus.cancelled.name, runRepo.getById(runId)?.status)
        // Null ledger id is a harmless no-op.
        markCronLedgerTerminal(runRepo, null, AgentRunStatus.cancelled)
    }

    @Test
    fun `task_report strictly rejects malformed artifacts instead of reporting success`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val artifactRepo = TaskArtifactRepository(TestTaskArtifactDao())
        val engine = newEngine(repo)
        val taskId = Uuid.random()
        repo.upsert(sampleTask(taskId))
        val tool = taskReportTool(engine, artifactRepo, taskId)

        val malformedCases = listOf(
            "\"not-an-array\"" to "artifacts: expected array",
            "[\"bad-element\"]" to "expected object",
            """[{"type":"text"}]""" to "missing_title",
            """[{"type":"text","title":"   "}]""" to "missing_title",
            """[{"type":"unknown","title":"X"}]""" to "invalid_type",
            """[{"title":"No Type"}]""" to "missing_type",
            "null" to "expected array",
        )
        for ((rawArtifacts, expectedReason) in malformedCases) {
            val response = (tool.execute(
                buildJsonObject {
                    put("status", "succeeded")
                    put("summary", "done")
                    put("artifacts", Json.parseToJsonElement(rawArtifacts))
                }
            ).single() as UIMessagePart.Text).text
            val json = Json.parseToJsonElement(response).jsonObject
            assertEquals("ok must be false for $rawArtifacts", "false", json["ok"]?.jsonPrimitive?.content)
            assertEquals("status must fail for $rawArtifacts", "failed", json["status"]?.jsonPrimitive?.content)
            val rejected = json["rejected_artifacts"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            assertTrue(
                "expected rejection containing '$expectedReason' for $rawArtifacts, got $rejected",
                rejected.any { it.contains(expectedReason) },
            )
            assertEquals(TaskSessionStatus.FAILED, engine.getRecordedReport(taskId)?.status)
        }

        // A mixed submission keeps the valid artifact but still fails closed on the malformed one.
        val mixed = (tool.execute(
            buildJsonObject {
                put("status", "succeeded")
                put("summary", "mixed")
                put("artifacts", Json.parseToJsonElement(
                    """[{"type":"text","title":"Valid","content":"ok"},{"type":"text"}]"""
                ))
            }
        ).single() as UIMessagePart.Text).text
        val mixedJson = Json.parseToJsonElement(mixed).jsonObject
        assertEquals("false", mixedJson["ok"]?.jsonPrimitive?.content)
        assertEquals("failed", mixedJson["status"]?.jsonPrimitive?.content)
        assertEquals(1, mixedJson["artifact_ids"]!!.jsonArray.size)
        assertEquals("1", mixedJson["artifacts_saved"]?.jsonPrimitive?.content)
        assertTrue(
            mixedJson["rejected_artifacts"]!!.jsonArray.single().jsonPrimitive.content.contains("missing_title"),
        )
        assertEquals(
            TaskSessionStatus.FAILED,
            engine.getRecordedReport(taskId)?.status,
        )
        assertEquals(1, artifactRepo.listForTask(taskId).size)
    }

    @Test
    fun `awaitTaskSendResult rethrows cancellation and maps non-cancellation failures to null`() = runBlocking {
        val ok = CompletableDeferred<SendMessageResult>()
        val result = SendMessageResult(success = true)
        ok.complete(result)
        assertEquals(result, awaitTaskSendResult(ok))

        val failed = CompletableDeferred<SendMessageResult>()
        failed.completeExceptionally(IOException("transport exploded"))
        assertNull(awaitTaskSendResult(failed))

        val failedCancellation = CompletableDeferred<SendMessageResult>()
        failedCancellation.completeExceptionally(CancellationException("cancelled"))
        val thrown = runCatching { awaitTaskSendResult(failedCancellation) }.exceptionOrNull()
        assertTrue("CancellationException must propagate, got $thrown", thrown is CancellationException)

        val cancelledJob = CompletableDeferred<SendMessageResult>()
        cancelledJob.cancel(CancellationException("job cancelled"))
        val thrownCancelled = runCatching { awaitTaskSendResult(cancelledJob) }.exceptionOrNull()
        assertTrue(
            "cancelled deferred must propagate CancellationException, got $thrownCancelled",
            thrownCancelled is CancellationException,
        )
    }

    // ---------------------------------------------------------------------
    // Helpers / fakes
    // ---------------------------------------------------------------------

    private fun newEngine(
        repo: TaskSessionRepository,
        coordinator: TaskEscalationCoordinator = TaskEscalationCoordinator(repo),
        settings: MutableStateFlow<Settings> = MutableStateFlow(Settings()),
        scope: CoroutineScope? = null,
        agentRunDao: FakeAgentRunDao = FakeAgentRunDao(),
        insertConversation: suspend (me.rerere.rikkahub.data.model.Conversation) -> Unit = {},
        deleteConversation: suspend (Uuid) -> Unit = {},
        getConversation: suspend (Uuid) -> me.rerere.rikkahub.data.model.Conversation? = { null },
    ): TaskSessionEngine = TaskSessionEngine(
        taskSessionRepo = repo,
        taskArtifactRepo = TaskArtifactRepository(TestTaskArtifactDao()),
        insertConversation = insertConversation,
        getConversationById = getConversation,
        readSettings = { settings.value },
        updateSettings = { fn -> settings.value = fn(settings.value) },
        agentRunRepo = AgentRunRepository(agentRunDao),
        escalationCoordinator = coordinator,
        scope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default),
        permissionModeProvider = { ChatPermissionMode.AUTO_REVIEW },
        deleteConversation = deleteConversation,
    )

    private fun taskSettings(): Settings {
        val model = Model(
            id = Uuid.random(),
            modelId = "test-chat",
            displayName = "Test Chat",
            type = ModelType.CHAT,
            abilities = listOf(ModelAbility.TOOL),
        )
        return Settings(
            providers = listOf(
                ProviderSetting.OpenAI(
                    name = "Test",
                    enabled = true,
                    models = listOf(model),
                )
            ),
            chatModelId = model.id,
            enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE),
        )
    }

    @Test
    fun `archive task window includes an active task below the newest 200 rows`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val active = Uuid.random()
        repo.upsert(sampleTask(active).copy(updatedAtMs = 100L))
        repeat(201) { i ->
            val time = 101L + i
            repo.upsert(sampleTask(Uuid.random(), TaskSessionStatus.SUCCEEDED).copy(updatedAtMs = time, finishedAtMs = time))
        }
        assertFalse(repo.listTasks().any { it.conversationId == active })
        assertTrue(repo.listTasksSince(100L).any { it.conversationId == active && it.status.isActive })
        assertFalse(repo.listTasksSince(101L).any { it.conversationId == active })
    }

    private fun sampleTask(
        conversationId: Uuid,
        status: TaskSessionStatus = TaskSessionStatus.RUNNING,
        grantedPacks: Set<CapabilityPack> = setOf(CapabilityPack.WORKSPACE),
    ): TaskSession = TaskSession(
        conversationId = conversationId,
        parentConversationId = MAIN_BOT_CONVERSATION_ID,
        agentRunId = null,
        sessionKind = SessionKind.TASK,
        triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = "Task ${conversationId.toString().take(6)}",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = grantedPacks,
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = status,
        createdAtMs = System.currentTimeMillis(),
        updatedAtMs = System.currentTimeMillis(),
    )

    private class TestTaskSessionDao : TaskSessionDao {
        val rows = ConcurrentHashMap<String, TaskSessionEntity>()
        private val flow = MutableStateFlow<List<TaskSessionEntity>>(emptyList())
        private fun publish() { flow.value = rows.values.sortedByDescending { it.updatedAtMs } }

        override suspend fun upsert(entity: TaskSessionEntity) { rows[entity.conversationId] = entity; publish() }
        override suspend fun getById(conversationId: String): TaskSessionEntity? = rows[conversationId]
        override fun observeById(conversationId: String): Flow<TaskSessionEntity?> = flow.map { rows[conversationId] }
        override fun observeTasksFlow(limit: Int): Flow<List<TaskSessionEntity>> =
            flow.map { list -> list.filter { it.sessionKind == "task" }.take(limit) }
        override suspend fun listTasksSince(sinceMs: Long) =
            listTasks(Int.MAX_VALUE).filter { (it.finishedAtMs ?: it.updatedAtMs) >= sinceMs }
        override suspend fun listTasks(limit: Int): List<TaskSessionEntity> =
            rows.values.filter { it.sessionKind == "task" }.sortedByDescending { it.updatedAtMs }.take(limit)
        override fun observeActiveTasksFlow(): Flow<List<TaskSessionEntity>> = flow
        override fun observeAwaitingTasksFlow(): Flow<List<TaskSessionEntity>> = flow
        override fun observeScratchpadsFlow(limit: Int): Flow<List<TaskSessionEntity>> = flow
        override suspend fun listScratchpadIds(): List<String> =
            rows.values.filter { it.sessionKind == "scratchpad" }.map { it.conversationId }
        override suspend fun markStaleActiveTasksInterrupted(reason: String, nowMs: Long, createdBeforeMs: Long): Int = 0
        override suspend fun updateTitle(conversationId: String, title: String, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(title = title, updatedAtMs = updatedAtMs) }
            publish()
        }
        override suspend fun updateStatus(conversationId: String, status: String, updatedAtMs: Long, finishedAtMs: Long?) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(status = status, updatedAtMs = updatedAtMs, finishedAtMs = finishedAtMs) }
            publish()
        }
        override suspend fun updatePendingRequest(conversationId: String, status: String, pendingRequestJson: String?, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(status = status, pendingRequestJson = pendingRequestJson, updatedAtMs = updatedAtMs) }
            publish()
        }
        override suspend fun updateGrantedPacks(conversationId: String, grantedPacksJson: String, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(grantedPacksJson = grantedPacksJson, updatedAtMs = updatedAtMs) }
            publish()
        }
        override suspend fun updatePackGrants(conversationId: String, grantedPacksJson: String, oneTimePacksJson: String, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(grantedPacksJson = grantedPacksJson, oneTimePacksJson = oneTimePacksJson, updatedAtMs = updatedAtMs)
            }
            publish()
        }
        override suspend fun listAwaitingTasks(): List<TaskSessionEntity> =
            rows.values.filter { it.sessionKind == "task" && it.status in setOf("awaiting_user", "awaiting_approval") }
        override suspend fun updateProgress(conversationId: String, tripCount: Int, tokensIn: Long, tokensOut: Long, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(tripCount = tripCount, tokensIn = tokensIn, tokensOut = tokensOut, updatedAtMs = updatedAtMs) }
            publish()
        }
        override suspend fun markFinished(conversationId: String, status: String, summary: String?, updatedAtMs: Long, finishedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(status = status, summary = summary, pendingRequestJson = null, updatedAtMs = updatedAtMs, finishedAtMs = finishedAtMs)
            }
            publish()
        }
        override suspend fun deleteById(conversationId: String) { rows.remove(conversationId); publish() }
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
        override fun observeRecentMeta(limit: Int): Flow<List<TaskArtifactMetaRow>> = MutableStateFlow<List<TaskArtifactMetaRow>>(emptyList())
        override suspend fun deleteForTask(taskConversationId: String) {
            rows.entries.removeIf { it.value.taskConversationId == taskConversationId }
            publish()
        }
    }

    private class FailingInsertMemoryDao(private val failOnInsert: Int) : MemoryDAO {
        private val rows = ConcurrentHashMap<Int, MemoryEntity>()
        private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())
        private var insertCount = 0
        private val nextId = AtomicInteger(0)
        private fun publish() { flow.value = rows.values.sortedBy { it.id } }
        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            flow.map { list -> list.filter { it.assistantId == assistantId } }
        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.values.filter { it.assistantId == assistantId }.sortedBy { it.id }
        override suspend fun getAllMemories(): List<MemoryEntity> = rows.values.sortedBy { it.id }
        override suspend fun getMemoryById(id: Int): MemoryEntity? = rows[id]
        override suspend fun insertMemory(memory: MemoryEntity): Long {
            insertCount++
            if (insertCount == failOnInsert) throw IOException("simulated DB failure")
            val id = if (memory.id > 0) memory.id else nextId.incrementAndGet()
            rows[id] = memory.copy(id = id)
            publish()
            return id.toLong()
        }
        override suspend fun updateMemory(memory: MemoryEntity) { rows[memory.id] = memory; publish() }
        override suspend fun deleteMemory(id: Int) { rows.remove(id); publish() }
        override suspend fun deleteMemoriesOfAssistant(assistantId: String) {
            rows.entries.removeIf { it.value.assistantId == assistantId }
            publish()
        }
    }
}
