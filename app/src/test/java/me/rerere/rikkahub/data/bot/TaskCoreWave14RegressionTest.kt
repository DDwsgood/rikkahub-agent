package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.agentrun.FakeAgentRunDao
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.SendMessageResult
import me.rerere.rikkahub.service.resolveEffectivePacksForSession
import me.rerere.rikkahub.service.resolveSessionToolPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Wave 14 regression coverage for TaskSessionEngine core races:
 * - steer rejected while a pending escalation awaits resolution (no pending-tool cancellation);
 * - NonCancellable dispatch/steer cancellation rollbacks;
 * - async pack-grant persistence serialized against task completion cleanup;
 * - global-ON one-time grant cannot resurrect after global ON -> OFF via resume/restart;
 * - parent events not suppressed by browser-headless tokens, only true mark() headless;
 * - cancelTask vs approval-wait worker race produces a single CANCELLED outcome.
 */
class TaskCoreWave14RegressionTest {
    @Test
    fun `telegram browser token keeps the main user turns through task_dispatch`() = runBlocking {
        val harness = Harness()
        val parent = MAIN_BOT_CONVERSATION_ID
        val token = "telegram-test"
        HeadlessConversations.acquireBrowserHeadless(parent, token)
        try {
            harness.settings.value = dispatchSettings()
            harness.conversations[parent] = Conversation.ofId(parent, DEFAULT_ASSISTANT_ID).copy(
                messageNodes = listOf(
                    UIMessage.user("first instruction").toMessageNode(),
                    UIMessage.assistant("x".repeat(30_000)).toMessageNode(),
                    UIMessage.user("now do it").toMessageNode(),
                ),
            )
            val engine = harness.newEngine(insertConversation = { harness.conversations[it.id] = it })
            engine.parentEventEnqueuerForTest = {}
            engine.taskTurnExecutorForTest = { SendMessageResult(success = true) }
            val store = SettingsStore(null, harness.scope, harness.settings)
            val tool = taskDispatchTool(engine, store, parent, turnRoutingProvider = { 42L to 1L })
            val result = tool.execute(buildJsonObject {
                put("title", "user turns")
                put("context_turns", 2)
            }).single() as UIMessagePart.Text
            val payload = Json.parseToJsonElement(result.text).jsonObject
            assertEquals(result.text, "2", payload["forwarded_context_turns"]?.jsonPrimitive?.content)
            withTimeout(3_000L) { awaitInactive(engine, Uuid.parse(payload.getValue("task_id").jsonPrimitive.content)) }
        } finally {
            HeadlessConversations.releaseBrowserHeadless(parent, token)
            harness.close()
        }
    }

    @Test
    fun `resumed turn cannot succeed or notify with artifacts from an earlier turn`() = runBlocking {
        val harness = Harness()
        try {
            val parentId = Uuid.random()
            val (id, _, _) = harness.seedTerminalTask(parentId)
            val old = TaskArtifact("old", id, ArtifactType.TEXT, "past output", "", content = "old text", createdAtMs = 1L)
            harness.artifacts.save(old)
            val engine = harness.newEngine()
            val events = Collections.synchronizedList(mutableListOf<TaskParentEventEnqueueRequest>())
            engine.parentEventEnqueuerForTest = { events += it }
            engine.taskTurnExecutorForTest = { SendMessageResult(success = true) }
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(id, "first"))
            withTimeout(2_000L) { awaitInactive(engine, id) }
            assertEquals(TaskSessionStatus.FAILED, harness.taskRepo.getById(id)?.status)
            assertFalse(events.single().text.contains("past output"))
            assertEquals(old, harness.artifacts.getById(old.id))
            assertTrue(engine.awaitTasks(parentId, listOf(id)).tasks.single().artifacts.isEmpty())

            engine.taskTurnExecutorForTest = {
                harness.artifacts.save(old.copy(id = "new", title = "fresh output", createdAtMs = System.currentTimeMillis()))
                SendMessageResult(success = true)
            }
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(id, "second"))
            withTimeout(2_000L) { awaitInactive(engine, id) }
            assertEquals(TaskSessionStatus.SUCCEEDED, harness.taskRepo.getById(id)?.status)
            assertTrue(events.last().text.contains("fresh output"))
            assertFalse(events.last().text.contains("past output"))
            assertEquals("new", engine.awaitTasks(parentId, listOf(id)).tasks.single().artifacts.single().id)

            engine.taskTurnExecutorForTest = {
                taskFailTool(engine, id).execute(kotlinx.serialization.json.Json.parseToJsonElement("""{"reason":"blocked"}"""))
                SendMessageResult(success = true)
            }
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(id, "third"))
            withTimeout(2_000L) { awaitInactive(engine, id) }
            assertEquals(TaskSessionStatus.FAILED, harness.taskRepo.getById(id)?.status)
            assertTrue(events.last().deliveredArtifactIds.isEmpty())
        } finally {
            harness.close()
        }
    }

    // ---------------------------------------------------------------------
    // 1. Steer while waiting for approval/escalation
    // ---------------------------------------------------------------------

    @Test
    fun `steerTaskDetailed rejects pending escalation without side effects and task completes after resolution`() = runBlocking {
        val harness = Harness()
        try {
            val parentId = Uuid.random()
            val (taskId, _, _) = harness.seedTerminalTask(parentId)
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val steeredMessages = Collections.synchronizedList(mutableListOf<String>())
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = {}
            engine.activeTaskSteerForTest = { _, message ->
                steeredMessages += message
                SendMessageResult(success = true)
            }
            engine.taskTurnExecutorForTest = { session ->
                started.complete(Unit)
                release.await()
                engine.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(status = TaskSessionStatus.SUCCEEDED, summary = "done"),
                )
                SendMessageResult(success = true)
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "start"))
            withTimeout(2_000L) { started.await() }
            assertTrue(engine.isTaskActive(taskId))

            harness.coordinator.registerToolApprovalWait(
                taskConversationId = taskId,
                toolCallId = "call-1",
                toolName = "workspace_shell",
                argsPreview = "{}",
            )
            assertEquals(
                TaskEscalationCoordinator.KIND_TOOL_APPROVAL,
                harness.coordinator.getPending(taskId)?.kind,
            )

            val rejected = engine.steerTaskDetailed(taskId, "change plan")
            assertTrue(rejected is SteerTaskOutcome.Rejected)
            assertEquals("pending_escalation", (rejected as SteerTaskOutcome.Rejected).error)
            assertTrue("steer must not reach ChatService while pending", steeredMessages.isEmpty())
            assertEquals(
                "pending escalation must remain resolvable after rejected steer",
                "tool_call-1",
                harness.coordinator.getPending(taskId)?.id,
            )
            assertEquals(
                TaskSessionStatus.AWAITING_APPROVAL,
                harness.taskRepo.getById(taskId)?.status,
            )

            // Resolve the original pending approval: task must stay alive and accept steer again.
            harness.coordinator.clearToolApprovalWait(taskId, "call-1")
            assertNull(harness.coordinator.getPending(taskId))
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "new guidance"))
            assertEquals(listOf("new guidance"), steeredMessages.toList())

            release.complete(Unit)
            withTimeout(3_000L) {
                harness.taskRepo.observeById(taskId).first { it?.status == TaskSessionStatus.SUCCEEDED }
            }
            withTimeout(2_000L) { awaitInactive(engine, taskId) }
            assertEquals("done", harness.taskRepo.getById(taskId)?.summary)
        } finally {
            harness.close()
        }
    }

    // ---------------------------------------------------------------------
    // 2. Cancellation rollbacks are NonCancellable
    // ---------------------------------------------------------------------

    @Test
    fun `dispatch cancelled after partial upsert removes task conversation and closes ledger`() = runBlocking {
        val harness = Harness()
        try {
            harness.settings.value = dispatchSettings()
            val insertedConversations = Collections.synchronizedList(mutableListOf<Uuid>())
            val engine = harness.newEngine(
                insertConversation = { conv ->
                    harness.conversations[conv.id] = conv
                    insertedConversations += conv.id
                },
                deleteConversation = { id -> harness.conversations.remove(id) },
                getConversation = { id -> harness.conversations[id] },
            )
            var cancelledOnce = false
            harness.dao.onUpsert = { entity ->
                if (!cancelledOnce && entity.sessionKind == "task" && entity.status == "queued") {
                    cancelledOnce = true
                    currentCoroutineContext()[Job]?.cancel(CancellationException("dispatch cancelled at upsert"))
                    currentCoroutineContext().ensureActive()
                }
            }

            val failure = runCatching {
                withTimeout(3_000L) {
                    engine.dispatch(
                        MAIN_BOT_CONVERSATION_ID,
                        TaskDispatchRequest(title = "Cancel me", task = "do work"),
                    )
                }
            }.exceptionOrNull()
            assertTrue("dispatch must propagate cancellation, got $failure", failure is CancellationException)

            val insertedId = insertedConversations.single()
            assertNull("cancelled dispatch must not leave a TaskSession row", harness.taskRepo.getById(insertedId))
            assertNull("cancelled dispatch must not leave a Conversation row", harness.conversations[insertedId])
            assertEquals(0, engine.activeTaskCount())
            assertFalse(engine.tracksAuthorization(insertedId))
            val ledger = harness.runDao.snapshot().single()
            assertEquals(AgentRunStatus.failed.name, ledger.status)
            assertEquals("dispatch_rollback", ledger.lastError)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `steer resume cancelled after partial upsert restores terminal row and ledger and fails new run`() = runBlocking {
        val harness = Harness()
        try {
            val parentId = Uuid.random()
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val originalSession = harness.taskRepo.getById(taskId)!!
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = {}
            engine.registerExternalSession(originalSession)
            assertEquals(oldRunId, engine.ledgerIdForTest(taskId))

            var cancelledOnce = false
            harness.dao.onUpsert = { entity ->
                if (!cancelledOnce && entity.status == "running" && entity.agentRunId != oldRunId) {
                    cancelledOnce = true
                    currentCoroutineContext()[Job]?.cancel(CancellationException("steer cancelled at upsert"))
                    currentCoroutineContext().ensureActive()
                }
            }

            val failure = runCatching {
                withTimeout(3_000L) { engine.steerTaskDetailed(taskId, "resume") }
            }.exceptionOrNull()
            assertTrue("steer must propagate cancellation, got $failure", failure is CancellationException)

            assertEquals(
                "original terminal session must be restored",
                originalSession,
                harness.taskRepo.getById(taskId),
            )
            assertEquals("prior ledger mapping must be restored", oldRunId, engine.ledgerIdForTest(taskId))
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            val rows = harness.runRepo.getByDomainId(AgentRunKind.SubAgent, taskId.toString())
            assertEquals(2, rows.size)
            val rolledBack = rows.first { it.id != oldRunId }
            assertEquals(AgentRunStatus.failed.name, rolledBack.status)
            assertEquals("steer_rollback", rolledBack.lastError)
            assertEquals(0, engine.activeTaskCount())
        } finally {
            harness.close()
        }
    }

    // ---------------------------------------------------------------------
    // 3. Pack persistence serialized with cleanup
    // ---------------------------------------------------------------------

    @Test
    fun `revoke immediately followed by finishExternalSession persists non-empty revoked grants and oneTime`() = runBlocking {
        val harness = Harness()
        val releaseFirstRead = CompletableDeferred<Unit>()
        try {
            val taskId = Uuid.random()
            val task = sampleTask(
                taskId,
                status = TaskSessionStatus.RUNNING,
                grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
                oneTimePacks = setOf(CapabilityPack.BROWSER_INTERACT),
            )
            harness.taskRepo.upsert(task)
            val engine = harness.newEngine()
            engine.registerExternalSession(task, globalEnabledPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY))

            val firstReadEntered = CompletableDeferred<Unit>()
            var gated = false
            harness.dao.onGetById = {
                if (!gated) {
                    gated = true
                    firstReadEntered.complete(Unit)
                    releaseFirstRead.await()
                }
            }

            engine.revokePackForAllActiveTasks(CapabilityPack.WORKSPACE)
            withTimeout(2_000L) { firstReadEntered.await() }
            // Task finishes while the queued persistence job is still paused before reading grants.
            engine.finishExternalSession(taskId)
            assertFalse(engine.tracksAuthorization(taskId))
            assertTrue(engine.effectivePacksFor(taskId).isEmpty())
            releaseFirstRead.complete(Unit)
            withTimeout(5_000L) { engine.awaitPackPersistenceForTest() }

            val persisted = harness.taskRepo.getById(taskId)!!
            assertEquals(
                "cleanup must not overwrite remaining granted packs with empty",
                setOf(CapabilityPack.PHONE_DAILY),
                persisted.grantedPacks,
            )
            assertEquals(
                "cleanup must preserve one-time exceptions and revocation result",
                setOf(CapabilityPack.BROWSER_INTERACT),
                persisted.oneTimeExceptionPacks,
            )
        } finally {
            releaseFirstRead.complete(Unit)
            harness.close()
        }
    }

    @Test
    fun `revoke before background task completion persists revoked non-empty grants after invokeOnCompletion cleanup`() = runBlocking {
        val harness = Harness()
        val releaseFirstRead = CompletableDeferred<Unit>()
        try {
            harness.settings.value = Settings(
                enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            )
            val parentId = Uuid.random()
            val (taskId, _, _) = harness.seedTerminalTask(parentId)
            val source = harness.taskRepo.getById(taskId)!!
            harness.taskRepo.upsert(
                source.copy(
                    grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
                    oneTimeExceptionPacks = setOf(CapabilityPack.BROWSER_INTERACT),
                )
            )
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = {}
            val started = CompletableDeferred<Unit>()
            val releaseTask = CompletableDeferred<Unit>()
            engine.taskTurnExecutorForTest = { session ->
                started.complete(Unit)
                releaseTask.await()
                engine.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(status = TaskSessionStatus.SUCCEEDED, summary = "done"),
                )
                SendMessageResult(success = true)
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "run"))
            withTimeout(2_000L) { started.await() }

            val firstReadEntered = CompletableDeferred<Unit>()
            var gated = false
            harness.dao.onGetById = {
                if (!gated) {
                    gated = true
                    firstReadEntered.complete(Unit)
                    releaseFirstRead.await()
                }
            }
            engine.revokePackForAllActiveTasks(CapabilityPack.WORKSPACE)
            withTimeout(2_000L) { firstReadEntered.await() }

            releaseTask.complete(Unit)
            withTimeout(3_000L) {
                harness.taskRepo.observeById(taskId).first { it?.status == TaskSessionStatus.SUCCEEDED }
            }
            withTimeout(2_000L) { awaitInactive(engine, taskId) }
            releaseFirstRead.complete(Unit)
            withTimeout(5_000L) { engine.awaitPackPersistenceForTest() }

            val persisted = harness.taskRepo.getById(taskId)!!
            assertEquals(TaskSessionStatus.SUCCEEDED, persisted.status)
            assertEquals(
                "revoked WORKSPACE must stay removed while remaining live grants survive",
                setOf(CapabilityPack.PHONE_DAILY, CapabilityPack.BROWSER_INTERACT),
                persisted.grantedPacks,
            )
            assertEquals(setOf(CapabilityPack.BROWSER_INTERACT), persisted.oneTimeExceptionPacks)
        } finally {
            releaseFirstRead.complete(Unit)
            harness.close()
        }
    }

    // ---------------------------------------------------------------------
    // 4. Global ON one-time grant must not resurrect after global OFF
    // ---------------------------------------------------------------------

    @Test
    fun `one-time grant while pack globally enabled does not survive global ON to OFF via resume or restart`() = runBlocking {
        val harness = Harness()
        try {
            val taskId = Uuid.random()
            val parentId = Uuid.random()
            val settings = MutableStateFlow(
                Settings(enabledCapabilityPacks = setOf(CapabilityPack.BROWSER_INTERACT))
            )
            harness.settings = settings
            harness.taskRepo.upsert(
                sampleTask(taskId, status = TaskSessionStatus.RUNNING, grantedPacks = emptySet())
                    .copy(parentConversationId = parentId)
            )
            val engine = harness.newEngine(permissionMode = ChatPermissionMode.MANUAL)
            engine.parentEventEnqueuerForTest = {}

            val pending = async(Dispatchers.Default) {
                engine.handleCapabilityEscalation(
                    taskConversationId = taskId,
                    requestedPack = CapabilityPack.BROWSER_INTERACT,
                    reason = "click export",
                    targetScope = null,
                )
            }
            withTimeout(2_000L) {
                harness.coordinator.pendingEscalations.first { it[taskId] != null }
            }
            assertTrue(
                harness.coordinator.resolveCapability(
                    taskConversationId = taskId,
                    approved = true,
                    grantGlobally = false,
                    expectedEscalationId = harness.coordinator.getPending(taskId)?.id,
                    expectedPack = CapabilityPack.BROWSER_INTERACT,
                )
            )
            val decision = withTimeout(2_000L) { pending.await() }
            assertTrue(decision is EscalationResolution.CapabilityDecision && decision.approved)
            assertFalse((decision as EscalationResolution.CapabilityDecision).grantGlobally)

            val persistedWhileOn = harness.taskRepo.getById(taskId)!!
            assertTrue(CapabilityPack.BROWSER_INTERACT in persistedWhileOn.grantedPacks)
            assertTrue(
                "pack granted while already globally ON must not be recorded as a persisted one-time exception",
                persistedWhileOn.oneTimeExceptionPacks.isEmpty(),
            )
            engine.finishExternalSession(taskId)
            withTimeout(2_000L) { engine.awaitPackPersistenceForTest() }
            harness.taskRepo.markFinished(taskId, TaskSessionStatus.SUCCEEDED, "done")

            // Global toggle is turned OFF after the grant.
            settings.value = Settings(enabledCapabilityPacks = emptySet())
            val finishedRow = harness.taskRepo.getById(taskId)!!
            val policy = resolveSessionToolPolicy(taskId, finishedRow, botModeMigrated = true)
            assertFalse(
                "restart/untracked resolution must not resurrect a globally-ON grant after global OFF",
                CapabilityPack.BROWSER_INTERACT in resolveEffectivePacksForSession(policy, emptySet()),
            )

            // Restart: new engine/coordinator must not restore the pack.
            val restarted = harness.newEngine(permissionMode = ChatPermissionMode.MANUAL)
            restarted.parentEventEnqueuerForTest = {}
            restarted.registerExternalSession(finishedRow)
            assertFalse(
                CapabilityPack.BROWSER_INTERACT in restarted.resolveLiveAuthorizedPacks(taskId, emptySet()),
            )

            // Resume: the resumed turn and its persisted row must not resurrect the pack.
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            restarted.taskTurnExecutorForTest = { session ->
                started.complete(Unit)
                release.await()
                restarted.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(status = TaskSessionStatus.SUCCEEDED, summary = "resumed done"),
                )
                SendMessageResult(success = true)
            }
            assertEquals(SteerTaskOutcome.Steered, restarted.steerTaskDetailed(taskId, "continue"))
            withTimeout(2_000L) { started.await() }
            assertFalse(CapabilityPack.BROWSER_INTERACT in restarted.effectivePacksFor(taskId))
            val resumedRow = harness.taskRepo.getById(taskId)!!
            assertTrue(resumedRow.oneTimeExceptionPacks.isEmpty())
            assertFalse(CapabilityPack.BROWSER_INTERACT in resumedRow.grantedPacks)
            release.complete(Unit)
            withTimeout(3_000L) {
                harness.taskRepo.observeById(taskId).first { it?.status == TaskSessionStatus.SUCCEEDED }
            }
            withTimeout(2_000L) { awaitInactive(restarted, taskId) }
        } finally {
            harness.close()
        }
    }

    // ---------------------------------------------------------------------
    // 5. Parent event suppression uses true auto-approve headless only
    // ---------------------------------------------------------------------

    @Test
    fun `browser-headless parent still receives task events while mark auto-approve parent suppresses them`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        try {
            val events = Collections.synchronizedList(mutableListOf<TaskParentEventEnqueueRequest>())
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = { events += it }
            engine.taskTurnExecutorForTest = { session ->
                engine.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(status = TaskSessionStatus.SUCCEEDED, summary = "parent event"),
                )
                SendMessageResult(success = true)
            }

            HeadlessConversations.acquireBrowserHeadless(parentId, "telegram:101")
            assertTrue(HeadlessConversations.isHeadless(parentId))
            assertFalse(HeadlessConversations.shouldAutoApprove(parentId))
            assertFalse(shouldSuppressTaskParentEvent(parentId))

            val (firstTask, _, _) = harness.seedTerminalTask(parentId)
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(firstTask, "go"))
            withTimeout(3_000L) {
                harness.taskRepo.observeById(firstTask).first { it?.status == TaskSessionStatus.SUCCEEDED }
            }
            withTimeout(2_000L) { awaitInactive(engine, firstTask) }
            withTimeout(2_000L) {
                while (events.isEmpty()) delay(5)
            }
            val event = events.single()
            assertEquals(parentId, event.conversationId)
            assertEquals(firstTask, event.sourceTaskId)
            assertTrue(event.text.contains("[Task Completed]"))
            HeadlessConversations.releaseBrowserHeadless(parentId, "telegram:101")

            HeadlessConversations.mark(parentId)
            assertTrue(HeadlessConversations.shouldAutoApprove(parentId))
            assertTrue(shouldSuppressTaskParentEvent(parentId))

            val (secondTask, _, _) = harness.seedTerminalTask(parentId)
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(secondTask, "go"))
            withTimeout(3_000L) {
                harness.taskRepo.observeById(secondTask).first { it?.status == TaskSessionStatus.SUCCEEDED }
            }
            withTimeout(2_000L) { awaitInactive(engine, secondTask) }
            delay(50)
            assertEquals(
                "auto-approve headless parent must stay suppressed",
                1,
                events.size,
            )
        } finally {
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    // ---------------------------------------------------------------------
    // 6. cancelTask vs approval-wait worker race
    // ---------------------------------------------------------------------

    @Test
    fun `cancelTask while worker waits for tool approval yields only CANCELLED with no success event or ledger`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        val releaseStop = CompletableDeferred<Unit>()
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val engine = harness.newEngine()
            val events = Collections.synchronizedList(mutableListOf<TaskParentEventEnqueueRequest>())
            engine.parentEventEnqueuerForTest = { events += it }

            val started = CompletableDeferred<Unit>()
            val armed = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            val idleJobFlow = MutableStateFlow<Job?>(null)
            engine.taskTurnExecutorForTest = { session ->
                started.complete(Unit)
                armed.await()
                waiting.complete(Unit)
                // Mirrors production: blocks until generation idle AND no pending escalation.
                awaitGenerationAndApprovalsIdle(
                    generationJobFlow = idleJobFlow,
                    isPausedFlow = harness.coordinator.isPausedFlow(session.conversationId),
                )
                engine.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(status = TaskSessionStatus.SUCCEEDED, summary = "raced success"),
                )
                SendMessageResult(success = true)
            }

            val stopEntered = CompletableDeferred<Unit>()
            engine.stopGenerationForTest = {
                stopEntered.complete(Unit)
                releaseStop.await()
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "run"))
            withTimeout(2_000L) { started.await() }
            val newRunId = harness.taskRepo.getById(taskId)!!.agentRunId!!
            assertNotEquals(oldRunId, newRunId)

            harness.coordinator.registerToolApprovalWait(
                taskConversationId = taskId,
                toolCallId = "call-race",
                toolName = "workspace_shell",
                argsPreview = "{}",
            )
            armed.complete(Unit)
            withTimeout(2_000L) { waiting.await() }
            assertEquals(TaskSessionStatus.AWAITING_APPROVAL, harness.taskRepo.getById(taskId)?.status)

            val cancelResult = async(Dispatchers.Default) { engine.cancelTask(taskId) }
            withTimeout(2_000L) { stopEntered.await() }

            // Unified cancellation order: generation is stopped and awaited BEFORE the worker
            // is cancelled/finalized. While the stop hook is
            // still blocked, the row must not yet be marked terminal and no SUCCEEDED outcome
            // may have been emitted.
            assertEquals(TaskSessionStatus.AWAITING_APPROVAL, harness.taskRepo.getById(taskId)?.status)
            assertEquals(AgentRunStatus.running.name, harness.runRepo.getById(newRunId)?.status)
            assertTrue("no success parent event may be emitted", events.isEmpty())
            assertFalse(
                "worker must never finalize SUCCEEDED while cancelling",
                harness.dao.markFinishedHistory.any { it == TaskSessionStatus.SUCCEEDED.wire },
            )

            releaseStop.complete(Unit)
            assertTrue(withTimeout(3_000L) { cancelResult.await() })
            withTimeout(2_000L) { awaitInactive(engine, taskId) }

            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(newRunId)?.status)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertTrue(events.isEmpty())
            assertEquals(
                listOf(TaskSessionStatus.CANCELLED.wire).distinct(),
                harness.dao.markFinishedHistory.distinct(),
            )
        } finally {
            releaseStop.complete(Unit)
            harness.close()
        }
    }

    @Test
    fun `cancelTask stops generation before worker cancellation and preserves submitted artifacts`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        HeadlessConversations.markBrowserHeadless(parentId)
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = {}
            val stopEntered = CompletableDeferred<Unit>()
            val releaseStop = CompletableDeferred<Unit>()
            val order = Collections.synchronizedList(mutableListOf<String>())
            engine.stopGenerationForTest = {
                order += "stop_begin"
                stopEntered.complete(Unit)
                releaseStop.await()
                order += "stop_end"
            }
            val started = CompletableDeferred<Unit>()
            val artifact = TaskArtifact(
                id = "cancel-artifact",
                taskConversationId = taskId,
                type = ArtifactType.TEXT,
                title = "saved before cancel",
                description = "",
                content = "keep me",
                createdAtMs = 10L,
            )
            engine.taskTurnExecutorForTest = { session ->
                started.complete(Unit)
                engine.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(
                        status = TaskSessionStatus.SUCCEEDED,
                        summary = "partial",
                        artifacts = listOf(artifact),
                    ),
                )
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    order += "worker_finally"
                }
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "work"))
            withTimeout(2_000L) { started.await() }
            val newRunId = harness.taskRepo.getById(taskId)!!.agentRunId!!

            val cancelResult = async(Dispatchers.Default) { engine.cancelTask(taskId) }
            withTimeout(2_000L) { stopEntered.await() }

            assertEquals("stop must run before worker cancellation", listOf("stop_begin"), order.toList())
            assertEquals(TaskSessionStatus.RUNNING, harness.taskRepo.getById(taskId)?.status)
            assertTrue(engine.isTaskActive(taskId))

            releaseStop.complete(Unit)
            assertTrue(withTimeout(3_000L) { cancelResult.await() })
            withTimeout(2_000L) { awaitInactive(engine, taskId) }

            assertEquals(listOf("stop_begin", "stop_end", "worker_finally"), order.toList())
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(newRunId)?.status)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertEquals(
                "submitted report artifacts must be persisted even on cancellation",
                artifact,
                harness.artifacts.getById(artifact.id),
            )
        } finally {
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    @Test
    fun `resume immediately after cancel starts a fresh turn and is not stopped by the old cancel`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        HeadlessConversations.markBrowserHeadless(parentId)
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = {}
            val firstStarted = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val stopCalls = Collections.synchronizedList(mutableListOf<Uuid>())
            engine.stopGenerationForTest = { stopCalls += it }
            val runs = java.util.concurrent.atomic.AtomicInteger(0)
            engine.taskTurnExecutorForTest = {
                when (runs.incrementAndGet()) {
                    1 -> {
                        firstStarted.complete(Unit)
                        kotlinx.coroutines.awaitCancellation()
                    }
                    else -> {
                        secondStarted.complete(Unit)
                        engine.recordTaskReport(
                            it.conversationId,
                            TaskReportPayload(status = TaskSessionStatus.SUCCEEDED, summary = "resumed ok"),
                        )
                        SendMessageResult(success = true)
                    }
                }
            }

            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "first"))
            withTimeout(2_000L) { firstStarted.await() }
            assertTrue(engine.cancelTask(taskId))
            withTimeout(2_000L) { awaitInactive(engine, taskId) }
            assertEquals(1, stopCalls.size)

            // Immediate resume after cancellation must launch a fresh turn. The old cancel has
            // already finished its owner-scoped stop and must not cancel this turn.
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "second"))
            withTimeout(2_000L) { secondStarted.await() }
            withTimeout(2_000L) { awaitInactive(engine, taskId) }
            assertEquals(TaskSessionStatus.SUCCEEDED, harness.taskRepo.getById(taskId)?.status)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertTrue("old cancel must not issue a second stop for the resumed turn", stopCalls.size == 1)
        } finally {
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    @Test
    fun `cancelTask bounds worker join timeout and forces runtime cleanup`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        HeadlessConversations.markBrowserHeadless(parentId)
        val releaseStuckWorker = CompletableDeferred<Unit>()
        val oldExit = CompletableDeferred<Unit>()
        try {
            val (taskId, oldRunId, oldRow) = harness.seedTerminalTask(parentId)
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = {}
            engine.stopGenerationForTest = {}
            val started = CompletableDeferred<Unit>()
            engine.taskTurnExecutorForTest = {
                currentCoroutineContext()[Job]!!.invokeOnCompletion { oldExit.complete(Unit) }
                started.complete(Unit)
                // Non-cooperative worker: ignores cancellation so join must time out.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    releaseStuckWorker.await()
                }
                throw CancellationException("old worker finally stopped")
            }
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "stuck"))
            withTimeout(2_000L) { started.await() }
            val newRunId = harness.taskRepo.getById(taskId)!!.agentRunId!!

            val cancelResult = withTimeout(6_000L) { engine.cancelTask(taskId) }
            assertTrue(cancelResult)
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(newRunId)?.status)
            assertEquals(oldRow, harness.runRepo.getById(oldRunId))
            assertFalse("timed-out worker must be detached so it cannot block resume", engine.isTaskActive(taskId))

            val resumed = CompletableDeferred<Unit>()
            engine.taskTurnExecutorForTest = {
                resumed.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "second"))
            withTimeout(2_000L) { resumed.await() }
            harness.coordinator.registerToolApprovalWait(taskId, "second", "probe", "{}")
            val resumedRow = harness.taskRepo.getById(taskId)
            harness.taskRepo.updateProgress(taskId, 100, 200L, 300L, newRunId)
            releaseStuckWorker.complete(Unit)
            withTimeout(2_000L) { oldExit.await() }
            assertEquals("tool_second", harness.coordinator.getPending(taskId)?.id)
            assertEquals(resumedRow, harness.taskRepo.getById(taskId))
            assertTrue(engine.isTaskActive(taskId))
            assertTrue(engine.cancelTask(taskId))
        } finally {
            releaseStuckWorker.complete(Unit)
            HeadlessConversations.unmark(parentId)
            harness.close()
        }
    }

    @Test
    fun `cancelTask stops generation for restarted awaiting-approval session without live engine job`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        try {
            val engine = harness.newEngine()
            // Let the constructor-launched orphan-escalation startup safety net finish before
            // seeding this restarted row; otherwise it legitimately marks the old awaiting row
            // FAILED and races the cancellation path under test.
            withTimeout(2_000L) { engine.awaitStartupRecoveryForTest() }

            val taskId = Uuid.random()
            val runId = harness.runRepo.open(AgentRunKind.SubAgent, taskId.toString())
            harness.runRepo.setStatus(runId, AgentRunStatus.running)
            harness.taskRepo.upsert(
                sampleTask(taskId, status = TaskSessionStatus.AWAITING_APPROVAL).copy(
                    parentConversationId = parentId,
                    agentRunId = runId,
                )
            )
            val stopCalls = Collections.synchronizedList(mutableListOf<Uuid>())
            engine.stopGenerationForTest = { stopCalls += it }

            assertTrue(withTimeout(3_000L) { engine.cancelTask(taskId) })
            assertEquals(
                "restart cancellation must still ask ChatService to clear pending tools",
                listOf(taskId),
                stopCalls,
            )
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(runId)?.status)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `startup orphan recovery fails old awaiting rows and clears their persisted pending tools`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        try {
            val taskId = Uuid.random()
            val runId = harness.runRepo.open(AgentRunKind.SubAgent, taskId.toString())
            harness.runRepo.setStatus(runId, AgentRunStatus.running)
            harness.taskRepo.upsert(
                sampleTask(taskId, status = TaskSessionStatus.AWAITING_APPROVAL).copy(
                    parentConversationId = parentId,
                    agentRunId = runId,
                    pendingEscalation = PendingTaskEscalation(
                        id = "esc_restart_tool",
                        kind = TaskEscalationCoordinator.KIND_TOOL_APPROVAL,
                        question = "Allow workspace_shell?",
                    ),
                )
            )
            val pendingConversation = Conversation.ofId(
                id = taskId,
                messages = listOf(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call-restart-pending",
                                toolName = "workspace_shell",
                                input = "{}",
                                approvalState = ToolApprovalState.Pending,
                            )
                        ),
                    ).toMessageNode()
                ),
            )
            val savedConversations = Collections.synchronizedList(mutableListOf<Conversation>())
            val engine = harness.newEngine(
                insertConversation = { updated -> savedConversations += updated },
                getConversation = { id -> pendingConversation.takeIf { id == taskId } },
            )
            withTimeout(2_000L) { engine.awaitStartupRecoveryForTest() }

            val recovered = harness.taskRepo.getById(taskId)!!
            assertEquals(TaskSessionStatus.FAILED, recovered.status)
            assertNull(recovered.pendingEscalation)
            val updatedConversation = savedConversations.single()
            val tool = updatedConversation.currentMessages.single().parts
                .filterIsInstance<UIMessagePart.Tool>()
                .single()
            assertFalse("pending tool must be resolved by orphan recovery", tool.isPending)
            assertTrue("cancelled tool must carry a terminal output", tool.output.isNotEmpty())

            val stopCalls = Collections.synchronizedList(mutableListOf<Uuid>())
            engine.stopGenerationForTest = { stopCalls += it }
            assertFalse(
                "a row already closed by startup recovery must not be overwritten as CANCELLED",
                engine.cancelTask(taskId),
            )
            assertTrue("terminal recovered row must not issue another generation stop", stopCalls.isEmpty())
            assertEquals(TaskSessionStatus.FAILED, harness.taskRepo.getById(taskId)?.status)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `cancelTask clears restarted queued and awaiting-user rows without live engine jobs`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        try {
            val engine = harness.newEngine()
            withTimeout(2_000L) { engine.awaitStartupRecoveryForTest() }

            val queuedId = Uuid.random()
            val queuedRunId = harness.runRepo.open(AgentRunKind.SubAgent, queuedId.toString())
            harness.runRepo.setStatus(queuedRunId, AgentRunStatus.running)
            harness.taskRepo.upsert(
                sampleTask(queuedId, status = TaskSessionStatus.QUEUED).copy(
                    parentConversationId = parentId,
                    agentRunId = queuedRunId,
                )
            )
            val awaitingUserId = Uuid.random()
            val awaitingUserRunId = harness.runRepo.open(AgentRunKind.SubAgent, awaitingUserId.toString())
            harness.runRepo.setStatus(awaitingUserRunId, AgentRunStatus.running)
            harness.taskRepo.upsert(
                sampleTask(awaitingUserId, status = TaskSessionStatus.AWAITING_USER).copy(
                    parentConversationId = parentId,
                    agentRunId = awaitingUserRunId,
                )
            )
            val stopCalls = Collections.synchronizedList(mutableListOf<Uuid>())
            engine.stopGenerationForTest = { stopCalls += it }

            assertTrue(withTimeout(3_000L) { engine.cancelTask(queuedId) })
            assertTrue(withTimeout(3_000L) { engine.cancelTask(awaitingUserId) })
            assertEquals(setOf(queuedId, awaitingUserId), stopCalls.toSet())
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(queuedId)?.status)
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(awaitingUserId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(queuedRunId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(awaitingUserRunId)?.status)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `cancelTask stops generation for externally cancelled workflow run without live engine job`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        val taskId = Uuid.random()
        try {
            val runId = harness.runRepo.open(AgentRunKind.Workflow, taskId.toString())
            harness.runRepo.setStatus(runId, AgentRunStatus.running)
            val engine = harness.newEngine()
            withTimeout(2_000L) { engine.awaitStartupRecoveryForTest() }
            harness.taskRepo.upsert(
                sampleTask(taskId, status = TaskSessionStatus.RUNNING).copy(
                    parentConversationId = parentId,
                    triggerSource = TaskTriggerSource.WORKFLOW,
                    agentRunId = runId,
                )
            )
            val stopCalls = Collections.synchronizedList(mutableListOf<Uuid>())
            engine.stopGenerationForTest = { stopCalls += it }
            TaskExecutionRegistry.registerWorkflowCanceller { it == taskId }
            try {
                assertTrue(withTimeout(3_000L) { engine.cancelTask(taskId) })
            } finally {
                TaskExecutionRegistry.registerWorkflowCanceller { false }
            }
            assertEquals(listOf(taskId), stopCalls)
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(runId)?.status)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `restarted awaiting task cancelled without live job can resume as a fresh turn`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        try {
            val engine = harness.newEngine()
            withTimeout(2_000L) { engine.awaitStartupRecoveryForTest() }
            val taskId = Uuid.random()
            val oldRunId = harness.runRepo.open(AgentRunKind.SubAgent, taskId.toString())
            harness.runRepo.setStatus(oldRunId, AgentRunStatus.running)
            harness.taskRepo.upsert(
                sampleTask(taskId, status = TaskSessionStatus.AWAITING_APPROVAL).copy(
                    parentConversationId = parentId,
                    agentRunId = oldRunId,
                )
            )
            engine.stopGenerationForTest = {}
            engine.parentEventEnqueuerForTest = {}
            assertTrue(withTimeout(3_000L) { engine.cancelTask(taskId) })
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)

            engine.taskTurnExecutorForTest = { session ->
                engine.recordTaskReport(
                    session.conversationId,
                    TaskReportPayload(status = TaskSessionStatus.SUCCEEDED, summary = "resumed after restart cancel"),
                )
                SendMessageResult(success = true)
            }
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "continue"))
            withTimeout(3_000L) { awaitInactive(engine, taskId) }

            val resumed = harness.taskRepo.getById(taskId)!!
            assertEquals(TaskSessionStatus.SUCCEEDED, resumed.status)
            assertNotNull(resumed.agentRunId)
            assertNotEquals(oldRunId, resumed.agentRunId)
            assertEquals(AgentRunStatus.succeeded.name, harness.runRepo.getById(resumed.agentRunId!!)?.status)
            assertEquals(
                "cancelled historical run must stay immutable across resume",
                AgentRunStatus.cancelled.name,
                harness.runRepo.getById(oldRunId)?.status,
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun `cancelTask stops generation for externally cancelled cron run without live engine job`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        val taskId = Uuid.random()
        try {
            val runId = harness.runRepo.open(AgentRunKind.Cron, taskId.toString())
            harness.runRepo.setStatus(runId, AgentRunStatus.running)
            harness.taskRepo.upsert(
                sampleTask(taskId, status = TaskSessionStatus.RUNNING).copy(
                    parentConversationId = parentId,
                    triggerSource = TaskTriggerSource.CRON,
                    agentRunId = runId,
                )
            )
            val engine = harness.newEngine()
            val stopCalls = Collections.synchronizedList(mutableListOf<Uuid>())
            engine.stopGenerationForTest = { stopCalls += it }
            engine.registerExternalSession(harness.taskRepo.getById(taskId)!!)
            TaskExecutionRegistry.registerCronCanceller { it == taskId }
            try {
                assertTrue(withTimeout(3_000L) { engine.cancelTask(taskId) })
            } finally {
                TaskExecutionRegistry.registerCronCanceller { false }
            }
            assertEquals(
                "externally-driven cancellation must also stop any live ChatService generation",
                listOf(taskId),
                stopCalls,
            )
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)
            assertEquals(AgentRunStatus.cancelled.name, harness.runRepo.getById(runId)?.status)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `cancelTask finalizes even when a worker exceeds the join timeout`() = runBlocking {
        val harness = Harness()
        val parentId = Uuid.random()
        val releaseStuckWorker = CompletableDeferred<Unit>()
        try {
            val (taskId, _, _) = harness.seedTerminalTask(parentId)
            val engine = harness.newEngine()
            engine.parentEventEnqueuerForTest = {}
            engine.stopGenerationForTest = {}
            val started = CompletableDeferred<Unit>()
            engine.taskTurnExecutorForTest = {
                started.complete(Unit)
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    releaseStuckWorker.await()
                }
                null
            }
            assertEquals(SteerTaskOutcome.Steered, engine.steerTaskDetailed(taskId, "stuck"))
            withTimeout(2_000L) { started.await() }

            val cancelResult = withTimeout(6_000L) { engine.cancelTask(taskId) }
            assertTrue(cancelResult)
            assertEquals(TaskSessionStatus.CANCELLED, harness.taskRepo.getById(taskId)?.status)
            assertFalse(engine.isTaskActive(taskId))
        } finally {
            releaseStuckWorker.complete(Unit)
            harness.close()
        }
    }

    // ---------------------------------------------------------------------
    // Harness / fakes
    // ---------------------------------------------------------------------

    private suspend fun awaitInactive(engine: TaskSessionEngine, taskId: Uuid) {
        while (engine.isTaskActive(taskId)) {
            delay(5)
        }
    }

    private fun dispatchSettings(): Settings {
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

    private fun sampleTask(
        taskId: Uuid,
        status: TaskSessionStatus = TaskSessionStatus.RUNNING,
        grantedPacks: Set<CapabilityPack> = setOf(CapabilityPack.WORKSPACE),
        oneTimePacks: Set<CapabilityPack> = emptySet(),
    ): TaskSession = TaskSession(
        conversationId = taskId,
        parentConversationId = Uuid.random(),
        agentRunId = null,
        sessionKind = SessionKind.TASK,
        triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = "Task ${taskId.toString().take(6)}",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = grantedPacks,
        oneTimeExceptionPacks = oneTimePacks,
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = status,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    private inner class Harness {
        val runDao = FakeAgentRunDao()
        val runRepo = AgentRunRepository(runDao)
        val dao = HooksTaskSessionDao()
        val taskRepo = TaskSessionRepository(dao, agentRunRepository = runRepo)
        val artifacts = TaskArtifactRepository(TestArtifactDao())
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var settings = MutableStateFlow(Settings(enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE)))
        val conversations = ConcurrentHashMap<Uuid, Conversation>()

        fun newEngine(
            permissionMode: ChatPermissionMode = ChatPermissionMode.AUTO_REVIEW,
            insertConversation: suspend (Conversation) -> Unit = {},
            deleteConversation: suspend (Uuid) -> Unit = {},
            getConversation: suspend (Uuid) -> Conversation? = { id ->
                conversations[id] ?: Conversation.ofId(id = id, assistantId = DEFAULT_ASSISTANT_ID)
            },
        ): TaskSessionEngine = TaskSessionEngine(
            taskSessionRepo = taskRepo,
            taskArtifactRepo = artifacts,
            insertConversation = { conv ->
                insertConversation(conv)
            },
            getConversationById = getConversation,
            readSettings = { settings.value },
            updateSettings = { fn -> settings.value = fn(settings.value) },
            agentRunRepo = runRepo,
            escalationCoordinator = coordinator,
            scope = scope,
            permissionModeProvider = { permissionMode },
            deleteConversation = deleteConversation,
        )

        suspend fun seedTerminalTask(
            parentId: Uuid,
        ): Triple<Uuid, String, me.rerere.rikkahub.data.agentrun.AgentRun> {
            val taskId = Uuid.random()
            val oldRunId = runRepo.open(AgentRunKind.SubAgent, taskId.toString())
            runRepo.markTerminal(oldRunId, AgentRunStatus.succeeded)
            val oldRow = runRepo.getById(oldRunId)!!
            val now = System.currentTimeMillis()
            val session = sampleTask(
                taskId,
                status = TaskSessionStatus.SUCCEEDED,
                grantedPacks = setOf(CapabilityPack.WORKSPACE),
            ).copy(
                parentConversationId = parentId,
                agentRunId = oldRunId,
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

    private class HooksTaskSessionDao : TaskSessionDao {
        val rows = ConcurrentHashMap<String, TaskSessionEntity>()
        private val flow = MutableStateFlow<List<TaskSessionEntity>>(emptyList())
        val markFinishedHistory = Collections.synchronizedList(mutableListOf<String>())
        @Volatile var onUpsert: (suspend (TaskSessionEntity) -> Unit)? = null
        @Volatile var onGetById: (suspend () -> Unit)? = null

        private fun publish() {
            flow.value = rows.values.sortedByDescending { it.updatedAtMs }
        }

        override suspend fun upsert(entity: TaskSessionEntity) {
            rows[entity.conversationId] = entity
            publish()
            onUpsert?.invoke(entity)
        }

        override suspend fun getById(conversationId: String): TaskSessionEntity? {
            onGetById?.invoke()
            return rows[conversationId]
        }

        override fun observeById(conversationId: String): Flow<TaskSessionEntity?> =
            flow.map { rows[conversationId] }

        override fun observeTasksFlow(limit: Int): Flow<List<TaskSessionEntity>> =
            flow.map { list -> list.filter { it.sessionKind == "task" }.take(limit) }

        override suspend fun listTasksSince(sinceMs: Long) =
            listTasks(Int.MAX_VALUE).filter { (it.finishedAtMs ?: it.updatedAtMs) >= sinceMs }
        override suspend fun listTasks(limit: Int): List<TaskSessionEntity> =
            rows.values.filter { it.sessionKind == "task" }.sortedByDescending { it.updatedAtMs }.take(limit)

        override fun observeActiveTasksFlow(): Flow<List<TaskSessionEntity>> =
            flow.map { list ->
                list.filter {
                    it.sessionKind == "task" && it.status in setOf("queued", "running", "awaiting_user", "awaiting_approval")
                }
            }

        override fun observeAwaitingTasksFlow(): Flow<List<TaskSessionEntity>> =
            flow.map { list ->
                list.filter { it.sessionKind == "task" && it.status in setOf("awaiting_user", "awaiting_approval") }
            }

        override fun observeScratchpadsFlow(limit: Int): Flow<List<TaskSessionEntity>> =
            flow.map { list -> list.filter { it.sessionKind == "scratchpad" }.take(limit) }

        override suspend fun listScratchpadIds(): List<String> =
            rows.values.filter { it.sessionKind == "scratchpad" }.map { it.conversationId }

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
            markFinishedHistory += status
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
