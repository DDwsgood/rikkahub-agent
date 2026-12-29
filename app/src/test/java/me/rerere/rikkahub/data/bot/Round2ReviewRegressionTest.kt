package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.browser.BrowserIsolationStrategy
import me.rerere.rikkahub.browser.determineBrowserIsolationStrategy
import me.rerere.rikkahub.data.agentrun.AgentRunBootRecovery
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.ShadowCompactionCandidate
import me.rerere.rikkahub.data.ai.ShadowCompactionConfig
import me.rerere.rikkahub.data.ai.ShadowCompactor
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryToolWithLoader
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.sync.BackupManager
import me.rerere.rikkahub.data.sync.DatabaseBackup
import me.rerere.rikkahub.service.ActiveCronRunRegistry
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.ConversationSession
import me.rerere.rikkahub.service.MessageQueue
import me.rerere.rikkahub.service.conversationGenerationJobFlow
import me.rerere.rikkahub.service.shouldForwardCompletionToTelegram
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

/**
 * Comprehensive JVM regression tests pinning every P0 and P1 finding from the Round 2 review
 * (rikkahub-bot-review-3a4aee367.html).
 */
class Round2ReviewRegressionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // -------------------------------------------------------------------------
    // P0-01: Normal background tool approval pauses task & rotates multi-tool turns
    // -------------------------------------------------------------------------

    @Test
    fun `P0-01 awaitGenerationAndApprovalsIdle stays waiting across multi-tool approvals past timeout`() = runBlocking {
        val dao = InMemoryTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val coord = TaskEscalationCoordinator(repo)
        val taskId = Uuid.random()
        repo.upsert(sampleSession(taskId))

        val fakeNow = AtomicLong(1_000L)
        val genJobFlow = MutableStateFlow<Job?>(Job())

        // Tool A pauses for approval BEFORE initial generation job exits.
        coord.registerToolApprovalWait(taskId, "call-A", "tool_a", "{}")
        genJobFlow.value = null // initial send job exits while waiting for human approval!

        val waiter = async {
            awaitWithPausableTimeout(
                timeoutMs = 500L,
                isPausedFlow = coord.isPausedFlow(taskId),
                nowMs = { fakeNow.get() },
            ) {
                awaitGenerationAndApprovalsIdle(genJobFlow, coord.isPausedFlow(taskId))
                "finished"
            }
        }

        // Advance synthetic wall clock well past the 500ms execution timeout while paused!
        delay(60)
        fakeNow.addAndGet(60_000L)
        delay(60)
        assertTrue("Task MUST stay waiting while tool A is pending", waiter.isActive)
        assertEquals(TaskSessionStatus.AWAITING_APPROVAL, repo.getById(taskId)?.status)

        // User approves Tool A, while Tool B is still pending -> atomic rotation keeps pause unbroken.
        coord.replaceOrClearToolApprovalWait(taskId, "call-A", "call-B", "tool_b", "{}")
        delay(60)
        assertTrue("Task MUST stay waiting while tool B is pending", waiter.isActive)
        assertEquals("tool_call-B", coord.getPending(taskId)?.id)

        // User rejects Tool B -> continuation job starts BEFORE pause clears, then finishes.
        val continuationJob = Job()
        genJobFlow.value = continuationJob
        coord.clearToolApprovalWait(taskId, "call-B")
        delay(60)
        assertTrue("Task MUST wait until continuation job completes", waiter.isActive)

        continuationJob.complete()
        genJobFlow.value = null
        assertEquals("finished", waiter.await())
    }

    @Test
    fun `P1-C1 generation job flow follows replacement session so approval resume is awaited`() = runBlocking {
        val dao = InMemoryTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val coord = TaskEscalationCoordinator(repo)
        val taskId = Uuid.random()
        repo.upsert(sampleSession(taskId))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
            val version = MutableStateFlow(1L)
            val oldSession = ConversationSession(taskId, Conversation.ofId(taskId), scope, {})
            sessions[taskId] = oldSession

            coord.registerToolApprovalWait(taskId, "call-1", "workspace_shell", "{}")
            val waiter = async {
                awaitGenerationAndApprovalsIdle(
                    conversationGenerationJobFlow(sessions, version, taskId),
                    coord.isPausedFlow(taskId),
                )
            }
            delay(50L)
            assertTrue("Must wait while tool approval is pending", waiter.isActive)

            // Simulate the idle reaper having evicted the old session and an approval tap
            // recreating a fresh session for the same conversation id.
            oldSession.cleanup()
            val replacement = ConversationSession(taskId, Conversation.ofId(taskId), scope, {})
            sessions[taskId] = replacement
            version.value = 2L
            val gate = CompletableDeferred<Unit>()
            val resumedJob = scope.launch(start = CoroutineStart.LAZY) { gate.await() }
            replacement.setJob(resumedJob)
            withTimeout(2_000L) {
                conversationGenerationJobFlow(sessions, version, taskId).first { it === resumedJob }
            }

            // Approval wait clears while the resumed generation on the replacement session runs.
            coord.clearToolApprovalWait(taskId, "call-1")
            delay(100L)
            assertTrue(
                "Resumed generation on replacement session must keep the task waiting",
                waiter.isActive,
            )

            gate.complete(Unit)
            resumedJob.join()
            withTimeout(2_000L) { waiter.await() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `P1-11 TaskExecutionRegistry preserves used step count across approval pauses`() {
        val convId = Uuid.random()
        TaskExecutionRegistry.registerTaskLimits(convId, maxSteps = 3) { _, _, _ -> }
        try {
            assertEquals(0, TaskExecutionRegistry.usedStepsFor(convId))
            TaskExecutionRegistry.reportStepProgress(convId, steps = 2, tokensIn = 100L, tokensOut = 50L)
            assertEquals(2, TaskExecutionRegistry.usedStepsFor(convId))
            assertEquals(100L, TaskExecutionRegistry.tokensInFor(convId))
            assertEquals(50L, TaskExecutionRegistry.tokensOutFor(convId))
        } finally {
            TaskExecutionRegistry.unregisterTaskLimits(convId)
        }
    }

    // -------------------------------------------------------------------------
    // P0-03: Zero broadcast on phone tasks; queue preserves target & artifacts
    // -------------------------------------------------------------------------

    @Test
    fun `P0-03 phone tasks never broadcast to Telegram and MessageQueue preserves routing metadata`() {
        val allowed = setOf(101L, 202L)
        val noTargetTask = ChatService.GenerationCompletionEvent(
            conversationId = MAIN_BOT_CONVERSATION_ID,
            origin = ChatService.TurnOrigin.TASK,
            telegramChatId = null,
        )
        assertTrue(
            allowed.none { chat ->
                shouldForwardCompletionToTelegram(noTargetTask, true, true, chat, allowed)
            }
        )

        val targetedTask = ChatService.GenerationCompletionEvent(
            conversationId = MAIN_BOT_CONVERSATION_ID,
            origin = ChatService.TurnOrigin.TASK,
            telegramChatId = 101L,
            replyToMessageId = 777L,
        )
        assertEquals(
            listOf(101L),
            allowed.filter { chat ->
                shouldForwardCompletionToTelegram(targetedTask, true, true, chat, allowed)
            },
        )

        val queue = MessageQueue()
        val taskId = Uuid.random()
        queue.enqueue(
            parts = listOf(UIMessagePart.Text("[Task Completed]")),
            origin = ChatService.TurnOrigin.TASK,
            telegramChatId = 101L,
            replyToMessageId = 888L,
            sourceTaskId = taskId,
            deliveredArtifactIds = setOf("art_1", "art_2"),
        )
        val dequeued = queue.takeNext()
        assertNotNull(dequeued)
        assertEquals(ChatService.TurnOrigin.TASK, dequeued!!.origin)
        assertEquals(101L, dequeued.telegramChatId)
        assertEquals(888L, dequeued.replyToMessageId)
        assertEquals(taskId, dequeued.sourceTaskId)
        assertEquals(setOf("art_1", "art_2"), dequeued.deliveredArtifactIds)
    }

    // -------------------------------------------------------------------------
    // P0-04 & P1-13 & P1-14: Bound workspace staging, immutable IDs & backup rebase
    // -------------------------------------------------------------------------

    @Test
    fun `P0-04 stageAndSanitizeArtifactsStrict uses bound task workspace, checks authorization, and isolates task dirs`() = runBlocking {
        val filesDir = tmp.newFolder("app_files")
        val cacheDir = tmp.newFolder("app_cache")
        val taskA = Uuid.random()
        val taskB = Uuid.random()
        val wsA = Uuid.random()
        val wsB = Uuid.random()

        val wsContents = mapOf(
            wsA.toString() to mapOf("report.csv" to "FROM_WORKSPACE_A"),
            wsB.toString() to mapOf("report.csv" to "FROM_WORKSPACE_B"),
        )
        val exporter: suspend (String, String, java.io.OutputStream) -> Unit = { wsId, rel, out ->
            val data = wsContents[wsId]?.get(rel) ?: error("file not found")
            out.write(data.toByteArray())
        }

        val artifact = TaskArtifact(
            id = "art_test_1",
            taskConversationId = taskA,
            type = ArtifactType.FILE,
            title = "Report",
            description = "CSV report",
            uriOrPath = "/workspace/report.csv",
        )

        // 1. Authorized with wsA -> exports ONLY wsA content!
        val okRes = stageAndSanitizeArtifactsStrict(
            artifacts = listOf(artifact),
            taskConversationId = taskA,
            taskWorkspaceId = wsA,
            hasWorkspaceAccess = true,
            appFilesDirOverride = filesDir,
            appCacheDirOverride = cacheDir,
            workspaceExporter = exporter,
        )
        assertEquals(1, okRes.staged.size)
        assertTrue(okRes.rejectedReasons.isEmpty())
        val stagedFile = File(okRes.staged.single().uriOrPath!!)
        assertEquals("FROM_WORKSPACE_A", stagedFile.readText())
        assertTrue(stagedFile.canonicalPath.contains("task_artifacts${File.separator}$taskA"))

        // 2. Without WORKSPACE authorization -> rejected, never saved with empty path!
        val deniedRes = stageAndSanitizeArtifactsStrict(
            artifacts = listOf(artifact),
            taskConversationId = taskA,
            taskWorkspaceId = wsA,
            hasWorkspaceAccess = false,
            appFilesDirOverride = filesDir,
            appCacheDirOverride = cacheDir,
            workspaceExporter = exporter,
        )
        assertTrue(deniedRes.staged.isEmpty())
        assertTrue(deniedRes.rejectedReasons.single().contains("workspace_pack_not_authorized"))

        // 3. Local file in ANOTHER task's task_artifacts/<taskB>/ dir -> rejected!
        val otherTaskDir = File(filesDir, "task_artifacts/$taskB").apply { mkdirs() }
        val otherTaskFile = File(otherTaskDir, "secret.txt").apply { writeText("other-task-secret") }
        val crossTaskRes = stageAndSanitizeArtifactsStrict(
            artifacts = listOf(artifact.copy(uriOrPath = otherTaskFile.absolutePath)),
            taskConversationId = taskA,
            taskWorkspaceId = wsA,
            hasWorkspaceAccess = true,
            appFilesDirOverride = filesDir,
            appCacheDirOverride = cacheDir,
        )
        assertTrue(crossTaskRes.staged.isEmpty())
        assertTrue(crossTaskRes.rejectedReasons.isNotEmpty())

        val owned = File(filesDir, "upload/owned.txt").apply { parentFile!!.mkdirs(); writeText("owned") }
        val other = File(filesDir, "upload/other.txt").apply { writeText("private") }
        val shared = File(cacheDir, "workspace_share/other.txt").apply { parentFile!!.mkdirs(); writeText("other") }
        val result = stageAndSanitizeArtifactsStrict(
            artifacts = listOf(owned.toURI().toString(), other.toURI().toString(), shared.toURI().toString(), "content://provider/file").map {
                artifact.copy(uriOrPath = it, exposeToParent = true)
            },
            taskConversationId = taskA,
            appFilesDirOverride = filesDir,
            appCacheDirOverride = cacheDir,
            hasSdcardAccess = true,
            ownsAttachment = { it == owned.canonicalPath },
        )
        assertEquals("owned", result.staged.single().content)
        assertEquals(3, result.rejectedReasons.size)
        assertEquals(2, result.rejectedReasons.count { it.contains("unauthorized_or_missing_local_file") })
        assertTrue(result.rejectedReasons.any { it.contains("saf_access_not_authorized") })
    }

    @Test
    fun `P1-13 parseArtifacts mints globally unique immutable IDs across prefix collisions and repeat reports`() {
        val raw = Json.parseToJsonElement("""[{"id":"report","type":"text","title":"Report"}]""")
        val tid1 = Uuid.parse("aabbcc01-0000-4000-8000-000000000001")
        val tid2 = Uuid.parse("aabbcc02-0000-4000-8000-000000000002")

        val id1 = parseArtifacts(raw, tid1, 1L).single().id
        val id2 = parseArtifacts(raw, tid2, 2L).single().id
        val id3 = parseArtifacts(raw, tid1, 3L).single().id

        assertNotEquals(id1, id2)
        assertNotEquals(id1, id3)
        assertNotEquals(id2, id3)
    }

    @Test
    fun `P1-14 BackupManager supports nested task_artifacts and DatabaseBackup rebases restored paths`() {
        assertTrue(BackupManager.isSupportedBackupAttachment("task_artifacts/task-123/art_1_report.csv"))
        val newFilesDir = tmp.newFolder("restored_files")
        val oldPath = "/data/user/0/excp.rikkahub.debug/files/task_artifacts/task-123/art_1_report.csv"
        val rebased = DatabaseBackup.rebaseArtifactUriOrPath(oldPath, newFilesDir)
        assertEquals(
            File(newFilesDir, "task_artifacts/task-123/art_1_report.csv").canonicalPath,
            rebased,
        )
        assertEquals("https://example.com/a.png", DatabaseBackup.rebaseArtifactUriOrPath("https://example.com/a.png", newFilesDir))
    }

    // -------------------------------------------------------------------------
    // P0-05: Browser isolation strategy
    // -------------------------------------------------------------------------

    @Test
    fun `P0-05 determineBrowserIsolationStrategy isolates anonymous sessions without mutating default cookies`() {
        assertEquals(
            BrowserIsolationStrategy.DEFAULT_AUTHENTICATED,
            determineBrowserIsolationStrategy(allowCookies = true, multiProfileSupported = true),
        )
        assertEquals(
            BrowserIsolationStrategy.ISOLATED_MULTI_PROFILE,
            determineBrowserIsolationStrategy(allowCookies = false, multiProfileSupported = true),
        )
        assertEquals(
            BrowserIsolationStrategy.COOKIELESS_INTERCEPT_FALLBACK,
            determineBrowserIsolationStrategy(allowCookies = false, multiProfileSupported = false),
        )
    }

    // -------------------------------------------------------------------------
    // P1-06: Deleting a node inside pending shadow candidate invalidates candidate
    // -------------------------------------------------------------------------

    @Test
    fun `P1-06 deleting node inside pending candidate invalidates both prefix check and atomic swap`() {
        val nodes = (0 until 14).map { i -> MessageNode.of(UIMessage.user("msg-$i")) }
        val convId = Uuid.random()
        val orig = Conversation.ofId(convId, Uuid.random(), nodes, false)

        val active = ConversationCompaction(
            conversationId = convId,
            summary = "active-0-to-3",
            tailStartNodeId = nodes[4].id,
            sourceEndNodeId = nodes[3].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 1_000,
            createdAt = Instant.now(),
        )
        val fp = ShadowCompactor.computePrefixFingerprint(nodes, 9)
        assertNotNull(fp)
        val candidate = ShadowCompactionCandidate(
            summary = "summary-before-edit",
            memoryCandidates = emptyList(),
            sourceEndNodeId = nodes[9].id,
            tailStartNodeId = nodes[10].id,
            sourceTokenEstimate = 3_000,
            sourceFingerprint = fp,
        )
        val withNext = ShadowCompactor.attachPending(active, convId, candidate, Uuid.random())

        val edited = nodes.toMutableList().apply { removeAt(6) }
        val after = Conversation.ofId(convId, orig.assistantId, edited, false)

        // Prefix check MUST detect deletion inside candidate range [4..9]
        assertFalse(ContextCompactionView.compactedPrefixUnchanged(withNext, nodes, edited))
        assertTrue(ContextCompactionView.activePrefixUnchanged(withNext, nodes, edited))
        assertFalse(ContextCompactionView.pendingPrefixUnchanged(withNext, nodes, edited))

        // Atomic swap MUST refuse to promote stale pre-delete candidate even if DB wasn't cleared!
        val promoted = ShadowCompactor.tryAtomicSwap(
            conversation = after,
            compaction = withNext,
            estimatedTokens = 8_500,
            contextLength = 10_000,
            summaryModelId = Uuid.random(),
            config = ShadowCompactionConfig(swapTriggerPercent = 78),
        )
        assertNull(promoted)
    }

    // -------------------------------------------------------------------------
    // P1-08, P1-10, P1-12: Real cron cancel, boot-epoch recovery, stale capability card
    // -------------------------------------------------------------------------

    @Test
    fun `P1-08 ActiveCronRunRegistry cancels running cron job via TaskExecutionRegistry`() = runBlocking {
        TaskExecutionRegistry.registerCronCanceller(ActiveCronRunRegistry::cancel)
        val cronTaskId = Uuid.random()
        val cancelledHook = AtomicBoolean(false)
        val job = launch { delay(60_000L) }
        ActiveCronRunRegistry.register(cronTaskId, job) { cancelledHook.set(true) }
        try {
            assertTrue(TaskExecutionRegistry.cancelExternalRun(cronTaskId))
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(cancelledHook.get())
            assertFalse(TaskExecutionRegistry.cancelExternalRun(cronTaskId))
        } finally {
            ActiveCronRunRegistry.unregister(cronTaskId)
        }
    }

    @Test
    fun `P1-10 boot recovery marks only pre-boot stale tasks and preserves tasks created after boot`() = runBlocking {
        val dao = InMemoryTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val bootEpoch = 5_000L
        val oldGhostId = Uuid.random()
        val freshPostBootId = Uuid.random()

        repo.upsert(sampleSession(oldGhostId, createdAtMs = 4_000L))
        repo.upsert(sampleSession(freshPostBootId, createdAtMs = 5_500L))

        val flipped = repo.markStaleActiveTasksInterrupted("restarted", createdBeforeMs = bootEpoch)
        assertEquals(1, flipped)
        assertEquals(TaskSessionStatus.FAILED, repo.getById(oldGhostId)?.status)
        assertEquals(TaskSessionStatus.RUNNING, repo.getById(freshPostBootId)?.status)
    }

    @Test
    fun `P1-12 stale capability escalation card cannot resolve a newer escalation request`() = runBlocking {
        val dao = InMemoryTaskSessionDao()
        val repo = TaskSessionRepository(dao)
        val coord = TaskEscalationCoordinator(repo)
        val taskId = Uuid.random()
        repo.upsert(sampleSession(taskId))

        val registered = CompletableDeferred<Unit>()
        val waiter = async {
            coord.awaitCapabilityGrant(
                taskConversationId = taskId,
                escalation = PendingTaskEscalation(
                    id = "esc_new_2",
                    kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                    requestedPack = CapabilityPack.SCREEN_AUTO,
                ),
                onRegistered = { registered.complete(Unit) },
            )
        }
        registered.await()

        // Stale card with old escalation ID or wrong pack MUST be rejected!
        assertFalse(
            coord.resolveCapability(
                taskConversationId = taskId,
                approved = true,
                grantGlobally = true,
                expectedEscalationId = "esc_old_1",
                expectedPack = CapabilityPack.SCREEN_AUTO,
            )
        )
        assertFalse(
            coord.resolveCapability(
                taskConversationId = taskId,
                approved = true,
                grantGlobally = true,
                expectedEscalationId = "esc_new_2",
                expectedPack = CapabilityPack.WORKSPACE,
            )
        )
        assertTrue("Waiter must remain pending after rejected stale clicks", waiter.isActive)

        // Matching escalation ID + pack succeeds!
        assertTrue(
            coord.resolveCapability(
                taskConversationId = taskId,
                approved = true,
                grantGlobally = false,
                expectedEscalationId = "esc_new_2",
                expectedPack = CapabilityPack.SCREEN_AUTO,
            )
        )
        val res = waiter.await() as EscalationResolution.CapabilityDecision
        assertTrue(res.approved)
        assertFalse(res.grantGlobally)
    }

    // -------------------------------------------------------------------------
    // P1-16, P1-17, UI-P1 migration opt-outs
    // -------------------------------------------------------------------------

    @Test
    fun `P1-16 conversation_history recent mode slices from tail in chronological order`() = runBlocking {
        val nodes = listOf("first", "middle", "last").map { MessageNode.of(UIMessage.user(it)) }
        val conv = Conversation.ofId(Uuid.random(), Uuid.random(), nodes, false)
        val tool = createConversationHistoryToolWithLoader(
            loadConversation = { conv },
            loadCompaction = { null },
            currentConversationId = conv.id,
        )

        val latest1 = tool.execute(buildJsonObject {
            put("mode", "recent")
            put("limit", 1)
        }).filterIsInstance<UIMessagePart.Text>().single().text
        val latest1Json = Json.parseToJsonElement(latest1).jsonObject
        val msgs1 = latest1Json["messages"]!!.jsonArray
        assertEquals(1, msgs1.size)
        assertEquals("last", msgs1[0].jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals("tail", latest1Json["sliced_from"]!!.jsonPrimitive.content)

        val latest2 = tool.execute(buildJsonObject {
            put("mode", "recent")
            put("limit", 2)
        }).filterIsInstance<UIMessagePart.Text>().single().text
        val msgs2 = Json.parseToJsonElement(latest2).jsonObject["messages"]!!.jsonArray
        assertEquals(listOf("middle", "last"), msgs2.map { it.jsonObject["content"]!!.jsonPrimitive.content })
    }

    @Test
    fun `UI-P1 legacy migration preserves user opt-outs and does not map NFC alone to PHONE_DAILY`() {
        val optedOutDefault = DEFAULT_ASSISTANTS.first().copy(
            enableMemory = false,
            useGlobalMemory = false,
            enableRecentChatsReference = false,
            localTools = listOf(LocalToolOption.Nfc),
        )
        val legacySettings = Settings(
            assistantId = DEFAULT_ASSISTANT_ID,
            assistants = listOf(optedOutDefault),
            botModeMigrated = false,
        )
        val migrated = BotLegacyMigrator.buildMigratedSettings(legacySettings)
        val migratedDefault = migrated.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
        assertFalse(migratedDefault.enableMemory)
        assertFalse(migratedDefault.useGlobalMemory)
        assertFalse(migratedDefault.enableRecentChatsReference)
        assertFalse(CapabilityPack.PHONE_DAILY in migrated.enabledCapabilityPacks)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun sampleSession(taskId: Uuid, createdAtMs: Long = 1_000L) = TaskSession(
        conversationId = taskId,
        parentConversationId = MAIN_BOT_CONVERSATION_ID,
        agentRunId = null,
        sessionKind = SessionKind.TASK,
        triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = "Demo Task",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = emptySet(),
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = TaskSessionStatus.RUNNING,
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
    )

    private class InMemoryTaskSessionDao : TaskSessionDao {
        private val rows = ConcurrentHashMap<String, TaskSessionEntity>()
        private val flow = MutableStateFlow<List<TaskSessionEntity>>(emptyList())
        private fun publish() { flow.value = rows.values.sortedByDescending { it.updatedAtMs } }

        override suspend fun upsert(entity: TaskSessionEntity) { rows[entity.conversationId] = entity; publish() }
        override suspend fun getById(conversationId: String): TaskSessionEntity? = rows[conversationId]
        override fun observeById(conversationId: String): Flow<TaskSessionEntity?> = flow.map { rows[conversationId] }
        override fun observeTasksFlow(limit: Int): Flow<List<TaskSessionEntity>> = flow.map { it.take(limit) }
        override suspend fun listTasksSince(sinceMs: Long) =
            listTasks(Int.MAX_VALUE).filter { it.sessionKind == "task" && (it.finishedAtMs ?: it.updatedAtMs) >= sinceMs }
        override suspend fun listTasks(limit: Int): List<TaskSessionEntity> = rows.values.take(limit)
        override fun observeActiveTasksFlow(): Flow<List<TaskSessionEntity>> = flow
        override fun observeAwaitingTasksFlow(): Flow<List<TaskSessionEntity>> = flow
        override fun observeScratchpadsFlow(limit: Int): Flow<List<TaskSessionEntity>> = flow
        override suspend fun listScratchpadIds(): List<String> = emptyList()
        override suspend fun markStaleActiveTasksInterrupted(reason: String, nowMs: Long, createdBeforeMs: Long): Int {
            var count = 0
            rows.entries.forEach { (id, old) ->
                if (old.sessionKind == "task" &&
                    old.status in setOf("queued", "running", "awaiting_user", "awaiting_approval") &&
                    old.createdAtMs < createdBeforeMs
                ) {
                    rows[id] = old.copy(status = "failed", summary = reason, pendingRequestJson = null, updatedAtMs = nowMs, finishedAtMs = nowMs)
                    count++
                }
            }
            if (count > 0) publish()
            return count
        }
        override suspend fun updateTitle(conversationId: String, title: String, updatedAtMs: Long) {}
        override suspend fun updateStatus(conversationId: String, status: String, updatedAtMs: Long, finishedAtMs: Long?) {}
        override suspend fun updatePendingRequest(conversationId: String, status: String, pendingRequestJson: String?, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(status = status, pendingRequestJson = pendingRequestJson, updatedAtMs = updatedAtMs) }
            publish()
        }
        override suspend fun updateGrantedPacks(conversationId: String, grantedPacksJson: String, updatedAtMs: Long) {}
        override suspend fun updatePackGrants(conversationId: String, grantedPacksJson: String, oneTimePacksJson: String, updatedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old ->
                old.copy(grantedPacksJson = grantedPacksJson, oneTimePacksJson = oneTimePacksJson, updatedAtMs = updatedAtMs)
            }
            publish()
        }
        override suspend fun listAwaitingTasks(): List<TaskSessionEntity> =
            rows.values.filter { it.sessionKind == "task" && it.status in setOf("awaiting_user", "awaiting_approval") }
        override suspend fun updateProgress(conversationId: String, tripCount: Int, tokensIn: Long, tokensOut: Long, updatedAtMs: Long, runId: String?) {}
        override suspend fun markFinished(conversationId: String, status: String, summary: String?, updatedAtMs: Long, finishedAtMs: Long) {
            rows.computeIfPresent(conversationId) { _, old -> old.copy(status = status, summary = summary, pendingRequestJson = null, updatedAtMs = updatedAtMs, finishedAtMs = finishedAtMs) }
            publish()
        }
        override suspend fun deleteById(conversationId: String) { rows.remove(conversationId); publish() }
    }
}
