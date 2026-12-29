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
    @Test
    fun `widget file reads stay inside staged files of the current task`() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("widget-data").toFile()
        try {
            val sessions = TaskSessionRepository(TestTaskSessionDao())
            val artifacts = TaskArtifactRepository(TestTaskArtifactDao(), managedArtifactsRoot = root)
            val owner = Uuid.random()
            val dir = root.resolve(owner.toString()).apply { mkdirs() }
            val own = dir.resolve("data.csv").apply { writeText("x\n1") }
            val outside = root.resolve("other.csv").apply { writeText("x\n2") }
            val artifact = TaskArtifact("rows", owner, ArtifactType.FILE, "Rows", "", uriOrPath = own.path)
            artifacts.save(artifact)
            assertEquals("x\n1", artifacts.readWidgetText(artifact.id, owner, sessions).first)
            artifacts.save(artifact.copy(uriOrPath = outside.path))
            assertNull(artifacts.readWidgetText(artifact.id, owner, sessions).first)
            artifacts.save(artifact.copy(uriOrPath = "/workspace/data.csv"))
            assertNull(artifacts.readWidgetText(artifact.id, owner, sessions).first)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `widget reads only its own or explicitly exposed direct child text`() = runBlocking {
        val sessions = TaskSessionRepository(TestTaskSessionDao())
        val artifacts = TaskArtifactRepository(TestTaskArtifactDao())
        val child = Uuid.random()
        val other = Uuid.random()
        sessions.upsert(sampleTask(child))
        val artifact = TaskArtifact("widget", child, ArtifactType.FILE, "Data", "",
            uriOrPath = "private.csv", content = "approved text")
        artifacts.save(artifact)
        assertEquals(artifact, artifacts.getForWidget(artifact.id, child, sessions))
        assertNull(artifacts.getForWidget(artifact.id, MAIN_BOT_CONVERSATION_ID, sessions))
        artifacts.save(artifact.copy(exposeToParent = true))
        assertNull(artifacts.getForWidget(artifact.id, other, sessions))
        val exposed = artifacts.getForWidget(artifact.id, MAIN_BOT_CONVERSATION_ID, sessions)
        assertEquals("approved text", exposed?.content)
        assertNull(exposed?.uriOrPath)
        artifacts.save(artifact.copy(exposeToParent = true, content = null))
        assertNull(artifacts.getForWidget(artifact.id, MAIN_BOT_CONVERSATION_ID, sessions))
    }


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
            assertEquals(TaskPresentationMode.INTERNAL_REPORT, dispatched.session.presentationMode)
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
        assertTrue("task_register_artifact" in baseline)
        assertTrue("task_fail" in baseline)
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
    fun `BotPrompts stays concise without tool-list bloat and emits slim execution_env`() {
        val main = BotPrompts.buildMainBotStablePrompt()
        assertTrue(main.contains("Main Bot vs. Worker"))
        assertTrue(main.contains("schedule_job"))
        assertTrue(main.contains("phone_daily"))
        assertTrue(main.contains("privacy_external"))
        assertFalse(main.contains("minimum", ignoreCase = true))
        assertTrue(CapabilityPack.BROWSER_INTERACT in CapabilityPack.HIGH_RISK)
        assertTrue(CapabilityPack.SCREEN_AUTO in CapabilityPack.HIGH_RISK)
        assertTrue(CapabilityPack.PRIVACY_EXTERNAL in CapabilityPack.HIGH_RISK)

        val worker = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Build",
            contextSlice = null,
            grantedPacks = setOf(CapabilityPack.WORKSPACE),
            workspaceCwd = "/workspace",
            sdcardAccessMode = "read_write",
        )
        assertTrue(worker.contains("granted_packs: workspace"))
        assertTrue(worker.contains("workspace_cwd: /workspace"))
        assertTrue(worker.contains("sdcard_access: read_write"))
        assertFalse(worker.contains("granted_pack_tools:"))
        assertFalse(worker.contains("baseline_tool_names:"))
        val emptyWorker = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = "Simple",
            contextSlice = null,
            grantedPacks = emptySet(),
            workspaceCwd = null,
        )
        assertTrue(emptyWorker.contains("granted_packs: none"))
        assertFalse(emptyWorker.contains("workspace_cwd:"))
        assertFalse(emptyWorker.contains("baseline_tool_names:"))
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
            toolReadinessProvider = { _, _ ->
                TaskToolReadiness(
                    availableTools = listOf("search_web", "workspace_shell"),
                    workspaceReady = true,
                    mcpToolCount = 0,
                    scratchShellAvailable = false,
                )
            },
        )
        val out = (inspect.execute(buildJsonObject { put("task_id", taskId.toString()) }).single() as UIMessagePart.Text).text
        assertFalse("max_trips dead field must be removed", out.contains("max_trips"))
        assertTrue(out.contains("\"workspace_ready\":true"))
        assertTrue(out.contains("\"scratch_shell_available\":false"))
        assertTrue(out.contains("workspace_shell"))

        val scratchTaskId = Uuid.random()
        repo.upsert(sampleTask(scratchTaskId, grantedPacks = emptySet()))
        val scratchInspect = taskInspectTool(
            taskSessionRepo = repo,
            taskArtifactRepo = artifactRepo,
            toolReadinessProvider = { _, _ ->
                TaskToolReadiness(
                    availableTools = listOf("search_web", "workspace_scratch_shell"),
                    workspaceReady = false,
                    mcpToolCount = 0,
                    scratchShellAvailable = true,
                )
            },
        )
        val scratchOut = (scratchInspect.execute(buildJsonObject {
            put("task_id", scratchTaskId.toString())
        }).single() as UIMessagePart.Text).text
        assertTrue(scratchOut.contains("\"workspace_ready\":false"))
        assertTrue(scratchOut.contains("\"scratch_shell_available\":true"))
        assertTrue(scratchOut.contains("workspace_scratch_shell"))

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

        // Rejected artifacts return toolError without marking the entire task failed.
        val regRaw = (taskRegisterArtifactTool(engine, artifactRepo, taskId).execute(buildJsonObject {
            put("type", "file")
            put("title", "Secret")
            put("uri_or_path", "/data/local/tmp/secret.txt")
        }).single() as UIMessagePart.Text).text
        val regJson = Json.parseToJsonElement(regRaw).jsonObject
        assertEquals("artifact_rejected", regJson["error"]?.jsonPrimitive?.content)
        assertTrue(regJson["detail"]?.jsonPrimitive?.content?.contains("app_files_dir_unavailable") == true)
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
    fun `task_register_artifact strictly rejects malformed artifacts and supports tmp, sdcard, and binary exposure guards`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val artifactRepo = TaskArtifactRepository(TestTaskArtifactDao())
        val engine = newEngine(repo)
        val taskId = Uuid.random()
        val wsId = Uuid.random()
        val taskSession = sampleTask(taskId, grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY))
        repo.upsert(taskSession)
        val filesDir = java.nio.file.Files.createTempDirectory("art_files").toFile()
        val cacheDir = java.nio.file.Files.createTempDirectory("art_cache").toFile()
        val fakeSdcard = java.nio.file.Files.createTempDirectory("art_sdcard").toFile()
        try {
            val sdcardTxt = java.io.File(fakeSdcard, "notes.txt").apply { writeText("Hello from sdcard!") }
            val sdcardXlsx = java.io.File(fakeSdcard, "sheet.xlsx").apply { writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01)) }
            val rootfsFiles = mapOf(
                "/tmp/report.md" to "# Temp Report\nRows: 42",
                "/workspace/data.csv" to "a,b\n1,2",
            )
            val tool = taskRegisterArtifactTool(
                engine = engine,
                taskArtifactRepo = artifactRepo,
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                appFilesDirOverride = filesDir,
                appCacheDirOverride = cacheDir,
                primaryStorageRootOverride = fakeSdcard,
                rootfsExporter = { _, rootfsPath, out ->
                    val data = rootfsFiles[rootfsPath] ?: error("missing $rootfsPath")
                    out.write(data.toByteArray(Charsets.UTF_8))
                },
                globalPacksProvider = { setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY) },
            )
            engine.registerExternalSession(
                taskSession,
                globalEnabledPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            )

            // Malformed requests fail cleanly with error JSON without failing the whole task.
            val badType = Json.parseToJsonElement(
                (tool.execute(buildJsonObject { put("type", "unknown"); put("title", "X") }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("invalid_artifact", badType["error"]?.jsonPrimitive?.content)

            val noTitle = Json.parseToJsonElement(
                (tool.execute(buildJsonObject { put("type", "text"); put("title", "   ") }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("invalid_artifact", noTitle["error"]?.jsonPrimitive?.content)

            // /tmp report staged & exposed as readable text to Main Bot!
            val tmpRes = Json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("type", "file")
                    put("title", "Temp Report")
                    put("uri_or_path", "/tmp/report.md")
                    put("expose_to_parent", true)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("true", tmpRes["ok"]?.jsonPrimitive?.content)
            assertEquals("true", tmpRes["expose_to_parent"]?.jsonPrimitive?.content)
            val tmpArt = artifactRepo.getById(tmpRes["artifact_id"]!!.jsonPrimitive.content)!!
            assertTrue(tmpArt.content!!.contains("# Temp Report"))
            assertTrue(java.io.File(tmpArt.uriOrPath!!).exists())

            // TEXT artifact with /workspace path is also staged (fixes virtual /workspace click toast!).
            val textWsRes = Json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("type", "text")
                    put("title", "Workspace CSV")
                    put("uri_or_path", "/workspace/data.csv")
                    put("expose_to_parent", true)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("true", textWsRes["ok"]?.jsonPrimitive?.content)
            val textWsArt = artifactRepo.getById(textWsRes["artifact_id"]!!.jsonPrimitive.content)!!
            assertFalse("Virtual /workspace path must be staged to host file", textWsArt.uriOrPath!!.startsWith("/workspace/"))
            assertEquals("a,b\n1,2", textWsArt.content)

            // /sdcard readable text artifact succeeds & exposes text without copying!
            val sdTxtRes = Json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("type", "file")
                    put("title", "SD Notes")
                    put("uri_or_path", "/sdcard/notes.txt")
                    put("expose_to_parent", true)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("true", sdTxtRes["ok"]?.jsonPrimitive?.content)
            assertEquals("true", sdTxtRes["expose_to_parent"]?.jsonPrimitive?.content)
            val sdTxtArt = artifactRepo.getById(sdTxtRes["artifact_id"]!!.jsonPrimitive.content)!!
            assertEquals(sdcardTxt.canonicalPath, java.io.File(sdTxtArt.uriOrPath!!).canonicalPath)
            assertEquals("Hello from sdcard!", sdTxtArt.content)

            // /sdcard binary (.xlsx) with expose_to_parent=true is saved as file artifact, downgraded to false + warning!
            val sdBinRes = Json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("type", "file")
                    put("title", "Sales Sheet")
                    put("uri_or_path", "/sdcard/sheet.xlsx")
                    put("expose_to_parent", true)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("true", sdBinRes["ok"]?.jsonPrimitive?.content)
            assertEquals("false", sdBinRes["expose_to_parent"]?.jsonPrimitive?.content)
            assertTrue(sdBinRes["warnings"]!!.jsonArray.single().jsonPrimitive.content.contains("binary"))
            val sdBinArt = artifactRepo.getById(sdBinRes["artifact_id"]!!.jsonPrimitive.content)!!
            assertEquals(sdcardXlsx.canonicalPath, java.io.File(sdBinArt.uriOrPath!!).canonicalPath)
            assertEquals(null, sdBinArt.content)
            assertFalse(sdBinArt.exposeToParent)
        } finally {
            filesDir.deleteRecursively()
            cacheDir.deleteRecursively()
            fakeSdcard.deleteRecursively()
        }
    }

    @Test
    fun `task_register_artifact routes tmp to active scratch shell after dynamic workspace grant`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val artifactRepo = TaskArtifactRepository(TestTaskArtifactDao())
        val engine = newEngine(repo)
        val taskId = Uuid.random()
        val wsId = Uuid.random()
        val filesDir = java.nio.file.Files.createTempDirectory("dyn_grant_art_files").toFile()
        try {
            val taskSession = sampleTask(taskId, grantedPacks = setOf(CapabilityPack.WORKSPACE))
            repo.upsert(taskSession)
            engine.registerExternalSession(
                taskSession,
                globalEnabledPacks = setOf(CapabilityPack.WORKSPACE),
            )
            val scratchPaths = mutableListOf<String>()
            val workspacePaths = mutableListOf<String>()
            val tool = taskRegisterArtifactTool(
                engine = engine,
                taskArtifactRepo = artifactRepo,
                taskConversationId = taskId,
                taskWorkspaceId = wsId,
                appFilesDirOverride = filesDir,
                rootfsExporter = { _, rootfsPath, out ->
                    workspacePaths += rootfsPath
                    out.write("FROM_WORKSPACE".toByteArray(Charsets.UTF_8))
                },
                scratchTmpExporter = { rootfsPath, out ->
                    scratchPaths += rootfsPath
                    out.write("FROM_SCRATCH".toByteArray(Charsets.UTF_8))
                },
                globalPacksProvider = { setOf(CapabilityPack.WORKSPACE) },
                activeScratchShellProvider = { true },
            )

            val tmpRes = Json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("type", "file")
                    put("title", "Scratch Result")
                    put("uri_or_path", "/tmp/scratch-result.md")
                    put("expose_to_parent", true)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("true", tmpRes["ok"]?.jsonPrimitive?.content)
            val tmpArt = artifactRepo.getById(tmpRes["artifact_id"]!!.jsonPrimitive.content)!!
            assertEquals("FROM_SCRATCH", tmpArt.content)
            assertEquals(listOf("/tmp/scratch-result.md"), scratchPaths)
            assertTrue("workspace exporter must not be used for active scratch /tmp", workspacePaths.isEmpty())

            // Workspace paths remain exported from the bound workspace rootfs when granted.
            val wsRes = Json.parseToJsonElement(
                (tool.execute(buildJsonObject {
                    put("type", "file")
                    put("title", "Workspace Result")
                    put("uri_or_path", "/workspace/result.md")
                    put("expose_to_parent", true)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("true", wsRes["ok"]?.jsonPrimitive?.content)
            val wsArt = artifactRepo.getById(wsRes["artifact_id"]!!.jsonPrimitive.content)!!
            assertEquals("FROM_WORKSPACE", wsArt.content)
            assertEquals(listOf("/workspace/result.md"), workspacePaths)
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun `extractParentVerbatimContext defaults to current turn and expands when turns is specified`() {
        val t0 = kotlinx.datetime.LocalDateTime(2026, 12, 27, 10, 0, 0)
        val t1 = kotlinx.datetime.LocalDateTime(2026, 12, 27, 10, 2, 0)
        val t2 = kotlinx.datetime.LocalDateTime(2026, 12, 27, 10, 4, 0)
        val messages = listOf(
            me.rerere.ai.ui.UIMessage.user("[Task Completed]\ntask_id: 123\nsummary:\nold done").copy(createdAt = t0),
            me.rerere.ai.ui.UIMessage.user("看看 /sdcard/a.xlsx 的第一张表").copy(createdAt = t0),
            me.rerere.ai.ui.UIMessage.assistant("你是只要前 10 行还是全部？").copy(createdAt = t1, finishedAt = t1),
            me.rerere.ai.ui.UIMessage.user("全部转换成 markdown 给我汇总").copy(createdAt = t2),
            me.rerere.ai.ui.UIMessage.assistant("").copy(createdAt = t2),
        )
        val defaultReq = TaskSessionEngine.extractParentVerbatimContext(messages)!!
        assertEquals("全部转换成 markdown 给我汇总", defaultReq.text)
        assertEquals(1, defaultReq.includedTurns)
        assertEquals(2, defaultReq.continuousSessionTurns)
        assertTrue(defaultReq.hasOmittedContinuousHistory)
        val notice = TaskSessionEngine.buildContinuousSessionNotice(defaultReq)
        assertTrue(notice != null && notice.contains("conversation_history(conversation_id=\"parent\""))

        val twoTurnsReq = TaskSessionEngine.extractParentVerbatimContext(messages, turns = 2)!!
        assertFalse(twoTurnsReq.text.contains("[Task Completed]"))
        assertTrue(twoTurnsReq.text.contains("看看 /sdcard/a.xlsx 的第一张表"))
        assertTrue(twoTurnsReq.text.contains("你是只要前 10 行还是全部？"))
        assertTrue(twoTurnsReq.text.contains("全部转换成 markdown 给我汇总"))
        assertEquals(2, twoTurnsReq.includedTurns)
        assertFalse(twoTurnsReq.hasOmittedContinuousHistory)
    }

    @Test
    fun `dispatch preserves attachment-only turns and the tail of long requests`() {
        val old = me.rerere.ai.ui.UIMessage.user("previous request")
        val attachments = listOf(
            UIMessagePart.Image("file:///input.png"),
            UIMessagePart.Document("file:///input.csv", "input.csv"),
            UIMessagePart.Audio("file:///input.wav"),
            UIMessagePart.Video("file:///input.mp4"),
        )
        val latest = old.copy(parts = attachments)
        val request = TaskSessionEngine.extractParentVerbatimContext(
            listOf(old, latest, me.rerere.ai.ui.UIMessage.user("[定时任务] scheduled event")),
        )!!
        assertEquals(attachments, request.attachments)
        assertFalse(request.text.contains("previous request"))
        val text = "中".repeat(5_000) + "IMPORTANT END"
        val long = TaskSessionEngine.extractParentVerbatimContext(
            listOf(latest, old.copy(parts = listOf(UIMessagePart.Text(text)))),
        )!!
        assertTrue(long.attachments.isEmpty())
        assertEquals(text, long.text)
    }

    @Test
    fun `wait shares content limit across tasks and inspect keeps metadata after exhaustion`() = runBlocking {
        val repo = TaskSessionRepository(TestTaskSessionDao())
        val artifacts = TaskArtifactRepository(TestTaskArtifactDao())
        val engine = newEngine(repo, artifactRepo = artifacts)
        val ids = List(2) { Uuid.random() }
        for (id in ids) {
            repo.upsert(sampleTask(id, status = TaskSessionStatus.SUCCEEDED))
            repeat(3) { index ->
                artifacts.save(
                    TaskArtifact(
                        "$id-$index", id, ArtifactType.TEXT, "report $index", "",
                        content = "a".repeat(20_000), exposeToParent = true,
                    )
                )
            }
        }
        val wait = taskWaitTool(engine).execute(buildJsonObject {
            put("task_ids", buildJsonArray {
                ids.forEach { add(kotlinx.serialization.json.JsonPrimitive(it.toString())) }
            })
        }).single() as UIMessagePart.Text
        val returned = Json.parseToJsonElement(wait.text).jsonObject.getValue("tasks").jsonArray.flatMap {
            it.jsonObject.getValue("artifacts").jsonArray
        }
        assertEquals(6, returned.size)
        assertEquals(MAX_TOTAL_EXPOSED_ARTIFACT_CHARS, returned.sumOf {
            it.jsonObject["content"]?.jsonPrimitive?.content.orEmpty().length
        })
        assertTrue(returned.last().jsonObject.containsKey("id"))
        assertFalse(returned.last().jsonObject.containsKey("content"))
        val inspect = taskInspectTool(repo, artifacts).execute(buildJsonObject {
            put("task_id", ids.last().toString())
        }).single() as UIMessagePart.Text
        val entries = Json.parseToJsonElement(inspect.text).jsonObject.getValue("artifacts").jsonArray
        assertEquals(3, entries.size)
        assertEquals(MAX_TOTAL_EXPOSED_ARTIFACT_CHARS, entries.sumOf {
            it.jsonObject.getValue("content").jsonPrimitive.content.length
        })
    }

    @Test
    fun `exposed artifact budget counts markers and is shared across tasks`() {
        val budget = ArtifactContentBudget()
        val artifact = TaskArtifact(
            id = "a", taskConversationId = Uuid.random(), type = ArtifactType.TEXT,
            title = "text", description = "", content = "a".repeat(25_000), exposeToParent = true,
        )
        assertEquals(null, budget.take(artifact.copy(exposeToParent = false)))
        val first = budget.take(artifact)!!
        val second = budget.take(artifact.copy(taskConversationId = Uuid.random()))!!
        assertTrue(first.endsWith("[truncated]"))
        assertEquals(MAX_EXPOSED_ARTIFACT_CHARS, first.length)
        assertEquals(MAX_TOTAL_EXPOSED_ARTIFACT_CHARS, first.length + second.length)
        assertEquals(null, budget.take(artifact))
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
        artifactRepo: TaskArtifactRepository = TaskArtifactRepository(TestTaskArtifactDao()),
    ): TaskSessionEngine = TaskSessionEngine(
        taskSessionRepo = repo,
        taskArtifactRepo = artifactRepo,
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
        override suspend fun updateProgress(conversationId: String, tripCount: Int, tokensIn: Long, tokensOut: Long, updatedAtMs: Long, runId: String?) {
            rows.computeIfPresent(conversationId) { _, old -> if (old.agentRunId != runId) old else old.copy(tripCount = tripCount, tokensIn = tokensIn, tokensOut = tokensOut, updatedAtMs = updatedAtMs) }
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
        override fun observeCountsByTask(): Flow<List<me.rerere.rikkahub.data.db.dao.TaskArtifactCountRow>> = MutableStateFlow(emptyList())
        override suspend fun deleteById(id: String) {
            rows.remove(id)
            publish()
        }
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
