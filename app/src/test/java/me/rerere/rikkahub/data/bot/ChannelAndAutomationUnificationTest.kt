package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.TelegramArtifactDeliveryKind
import me.rerere.rikkahub.service.buildCronTaskSession
import me.rerere.rikkahub.service.formatCronMainBotBriefing
import me.rerere.rikkahub.service.prepareTelegramReplyWithArtifacts
import me.rerere.rikkahub.service.resolveLocalArtifactFile
import me.rerere.rikkahub.service.shouldForwardCompletionToTelegram
import me.rerere.rikkahub.service.shouldPostCronBriefingToMainBot
import me.rerere.rikkahub.service.shouldRouteTelegramToMainBot
import me.rerere.rikkahub.workflow.execution.buildWorkflowTaskSession
import me.rerere.rikkahub.workflow.execution.completeWorkflowTaskSession
import me.rerere.rikkahub.workflow.execution.resolveTaskSessionRepoFromKoinOrNull
import me.rerere.rikkahub.workflow.execution.upsertWorkflowTaskSessionBestEffort
import me.rerere.rikkahub.workflow.execution.workflowStatusToTaskSessionStatus
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

class ChannelAndAutomationUnificationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // 1. Telegram <artifact> degradation & native media extraction
    // -------------------------------------------------------------------------

    @Test
    fun `prepareTelegramReplyWithArtifacts passes plain text through untouched`() = runBlocking {
        var resolverCalls = 0
        val prepared = prepareTelegramReplyWithArtifacts("Hello from Rikka!") {
            resolverCalls++
            null
        }
        assertEquals("Hello from Rikka!", prepared.text)
        assertTrue(prepared.mediaAttachments.isEmpty())
        assertEquals(0, resolverCalls)
    }

    @Test
    fun `prepareTelegramReplyWithArtifacts degrades tags and extracts local image, video, and file media`() = runBlocking {
        val imgFile = tempFolder.newFile("chart.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val pdfFile = tempFolder.newFile("report.pdf").apply { writeText("pdf-data") }
        val videoFile = tempFolder.newFile("clip.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val missingFilePath = File(tempFolder.root, "does-not-exist.png").absolutePath
        val taskId = Uuid.random()

        val artifacts = mapOf(
            "art_img" to TaskArtifact(
                id = "art_img",
                taskConversationId = taskId,
                type = ArtifactType.IMAGE,
                title = "Revenue Chart",
                description = "Q4 growth trend",
                uriOrPath = imgFile.absolutePath,
            ),
            "art_pdf" to TaskArtifact(
                id = "art_pdf",
                taskConversationId = taskId,
                type = ArtifactType.FILE,
                title = "Full Audit PDF",
                description = "Detailed findings",
                uriOrPath = pdfFile.toURI().toString(),
            ),
            "art_vid" to TaskArtifact(
                id = "art_vid",
                taskConversationId = taskId,
                type = ArtifactType.VIDEO,
                title = "Demo Recording",
                description = "Screen capture",
                uriOrPath = videoFile.absolutePath,
            ),
            "art_ui" to TaskArtifact(
                id = "art_ui",
                taskConversationId = taskId,
                type = ArtifactType.RIKKA_UI,
                title = "Interactive Dashboard",
                description = "KPI summary widget",
                content = "<div>widget</div>",
            ),
            "art_remote" to TaskArtifact(
                id = "art_remote",
                taskConversationId = taskId,
                type = ArtifactType.IMAGE,
                title = "Remote Image",
                description = "Hosted online",
                uriOrPath = "https://example.com/pic.png",
            ),
            "art_missing_disk" to TaskArtifact(
                id = "art_missing_disk",
                taskConversationId = taskId,
                type = ArtifactType.IMAGE,
                title = "Deleted Screenshot",
                description = "No longer on disk",
                uriOrPath = missingFilePath,
            ),
        )

        val raw = """
            Here are your deliverables:
            <artifact id="art_img" />
            <artifact id="art_pdf"></artifact>
            <artifact id="art_vid" />
            <artifact id="art_ui" />
            <artifact id="art_remote" />
            <artifact id="art_missing_disk" />
            <artifact id="art_unknown" />
        """.trimIndent()

        val prepared = prepareTelegramReplyWithArtifacts(
            rawText = raw,
            allowedRoots = listOf(tempFolder.root),
        ) { id -> artifacts[id] }

        // No raw <artifact ...> tags may leak to Telegram
        assertFalse(prepared.text.contains("<artifact", ignoreCase = true))
        assertTrue(prepared.text.contains("[Revenue Chart] Q4 growth trend (${imgFile.absolutePath})"))
        assertTrue(prepared.text.contains("[Full Audit PDF] Detailed findings"))
        assertTrue(prepared.text.contains("[Interactive Dashboard] KPI summary widget"))
        assertTrue(prepared.text.contains("[Remote Image] Hosted online (https://example.com/pic.png)"))
        assertTrue(prepared.text.contains("[产物 #art_unknown]"))

        // Only existing local IMAGE/FILE/VIDEO artifacts become native media attachments
        assertEquals(3, prepared.mediaAttachments.size)

        val photo = prepared.mediaAttachments[0]
        assertEquals("art_img", photo.artifactId)
        assertEquals(TelegramArtifactDeliveryKind.PHOTO, photo.kind)
        assertEquals(imgFile.canonicalPath, photo.file.canonicalPath)
        assertEquals("Revenue Chart", photo.caption)

        val pdf = prepared.mediaAttachments[1]
        assertEquals("art_pdf", pdf.artifactId)
        assertEquals(TelegramArtifactDeliveryKind.DOCUMENT, pdf.kind)
        assertEquals(pdfFile.canonicalPath, pdf.file.canonicalPath)
        assertEquals("Full Audit PDF", pdf.caption)

        val video = prepared.mediaAttachments[2]
        assertEquals("art_vid", video.artifactId)
        assertEquals(TelegramArtifactDeliveryKind.DOCUMENT, video.kind)
        assertEquals(videoFile.canonicalPath, video.file.canonicalPath)
        assertEquals("Demo Recording", video.caption)
    }

    @Test
    fun `prepareTelegramReplyWithArtifacts caps captions at 1000 chars, deduplicates media, and survives resolver failures`() = runBlocking {
        val imgFile = tempFolder.newFile("wide.png").apply { writeBytes(byteArrayOf(7, 8)) }
        val longTitle = "T".repeat(1400)
        val art = TaskArtifact(
            id = "art_long",
            taskConversationId = Uuid.random(),
            type = ArtifactType.IMAGE,
            title = longTitle,
            description = "Wide banner",
            uriOrPath = imgFile.absolutePath,
        )

        val raw = """
            First: <artifact id="art_long" />
            Duplicate: <artifact id="art_long" />
            Boom: <artifact id="art_throw" />
        """.trimIndent()

        val prepared = prepareTelegramReplyWithArtifacts(
            rawText = raw,
            allowedRoots = listOf(tempFolder.root),
        ) { id ->
            when (id) {
                "art_long" -> art
                "art_throw" -> error("simulated db error")
                else -> null
            }
        }

        assertEquals(1, prepared.mediaAttachments.size)
        assertEquals(1000, prepared.mediaAttachments.single().caption.length)
        assertTrue(prepared.text.contains("[产物 #art_throw]"))
    }

    @Test
    fun `resolveLocalArtifactFile enforces allowedRoots allowlist and blocks traversal or outside files`() {
        val allowedDir = tempFolder.newFolder("task_artifacts")
        val insideFile = File(allowedDir, "sample.txt").apply { writeText("ok") }
        val outsideSecret = tempFolder.newFile("app.db").apply { writeText("secret-db") }
        val traversalPath = File(allowedDir, "../app.db").absolutePath
        val roots = listOf(allowedDir)

        assertEquals(insideFile.canonicalPath, resolveLocalArtifactFile(insideFile.absolutePath, roots)?.canonicalPath)
        assertEquals(insideFile.canonicalPath, resolveLocalArtifactFile(insideFile.toURI().toString(), roots)?.canonicalPath)

        // P0-06: Outside files, path traversal, and empty allowedRoots must be rejected.
        assertNull(resolveLocalArtifactFile(outsideSecret.absolutePath, roots))
        assertNull(resolveLocalArtifactFile(traversalPath, roots))
        assertNull(resolveLocalArtifactFile(insideFile.absolutePath, emptyList()))
        assertNull(resolveLocalArtifactFile("https://example.com/a.png", roots))
        assertNull(resolveLocalArtifactFile("content://media/external/images/1", roots))
        assertNull(resolveLocalArtifactFile(allowedDir.absolutePath, roots))
        assertNull(resolveLocalArtifactFile("   ", roots))
        assertNull(resolveLocalArtifactFile(null, roots))
    }

    @Test
    fun `shouldForwardCompletionToTelegram blocks APP turns, revoked whitelist, and disabled unified thread`() {
        val convId = MAIN_BOT_CONVERSATION_ID
        val whitelist = setOf(1001L)

        // P0-05: In-app local user chats must NEVER leak into Telegram.
        assertFalse(
            shouldForwardCompletionToTelegram(
                event = ChatService.GenerationCompletionEvent(convId, ChatService.TurnOrigin.APP),
                isMainBotConv = true,
                unifiedMainThread = true,
                chatId = 1001L,
                whitelist = whitelist,
            )
        )
        // Direct Telegram turns are already delivered by handleLlmTurn.
        assertFalse(
            shouldForwardCompletionToTelegram(
                event = ChatService.GenerationCompletionEvent(convId, ChatService.TurnOrigin.TELEGRAM),
                isMainBotConv = true,
                unifiedMainThread = true,
                chatId = 1001L,
                whitelist = whitelist,
            )
        )
        // P0-03: Phone-initiated tasks (telegramChatId == null) MUST NOT broadcast to Telegram chats!
        assertFalse(
            shouldForwardCompletionToTelegram(
                event = ChatService.GenerationCompletionEvent(convId, ChatService.TurnOrigin.TASK, telegramChatId = null),
                isMainBotConv = true,
                unifiedMainThread = true,
                chatId = 1001L,
                whitelist = whitelist,
            )
        )
        // Background task/cron completions on MAIN_BOT forward ONLY to the explicit target chat when whitelisted & unified.
        assertTrue(
            shouldForwardCompletionToTelegram(
                event = ChatService.GenerationCompletionEvent(convId, ChatService.TurnOrigin.TASK, telegramChatId = 1001L),
                isMainBotConv = true,
                unifiedMainThread = true,
                chatId = 1001L,
                whitelist = whitelist,
            )
        )
        assertFalse(
            shouldForwardCompletionToTelegram(
                event = ChatService.GenerationCompletionEvent(convId, ChatService.TurnOrigin.TASK, telegramChatId = 1001L),
                isMainBotConv = true,
                unifiedMainThread = true,
                chatId = 2002L, // different chat must never receive 1001L's task
                whitelist = setOf(1001L, 2002L),
            )
        )
        assertFalse(
            shouldForwardCompletionToTelegram(
                event = ChatService.GenerationCompletionEvent(convId, ChatService.TurnOrigin.TASK, telegramChatId = 1001L),
                isMainBotConv = true,
                unifiedMainThread = false,
                chatId = 1001L,
                whitelist = whitelist,
            )
        )
        assertFalse(
            shouldForwardCompletionToTelegram(
                event = ChatService.GenerationCompletionEvent(convId, ChatService.TurnOrigin.CRON, telegramChatId = 9999L),
                isMainBotConv = true,
                unifiedMainThread = true,
                chatId = 9999L, // revoked / not in whitelist
                whitelist = whitelist,
            )
        )
    }

    // -------------------------------------------------------------------------
    // 2. Telegram unified Main Bot thread routing matrix
    // -------------------------------------------------------------------------

    @Test
    fun `shouldRouteTelegramToMainBot honors unified toggle, explicit scratchpad, and persisted scratchpad`() {
        // Default unified mode routes fresh and Main Bot chats to MAIN_BOT_CONVERSATION_ID
        assertTrue(shouldRouteTelegramToMainBot(unifiedMainThread = true, forcedScratchpad = false, existingSessionKind = null))
        assertTrue(shouldRouteTelegramToMainBot(unifiedMainThread = true, forcedScratchpad = false, existingSessionKind = SessionKind.MAIN_BOT))

        // Explicit /new scratchpad or persisted SCRATCHPAD stays isolated until /main
        assertFalse(shouldRouteTelegramToMainBot(unifiedMainThread = true, forcedScratchpad = true, existingSessionKind = null))
        assertFalse(shouldRouteTelegramToMainBot(unifiedMainThread = true, forcedScratchpad = false, existingSessionKind = SessionKind.SCRATCHPAD))

        // Unified toggle disabled always routes to dedicated Telegram conversation
        assertFalse(shouldRouteTelegramToMainBot(unifiedMainThread = false, forcedScratchpad = false, existingSessionKind = null))
        assertFalse(shouldRouteTelegramToMainBot(unifiedMainThread = false, forcedScratchpad = false, existingSessionKind = SessionKind.MAIN_BOT))
    }

    // -------------------------------------------------------------------------
    // 3. CronJobWorker silent archival vs proactive briefing matrix
    // -------------------------------------------------------------------------

    @Test
    fun `shouldPostCronBriefingToMainBot follows silent archival and proactive escalation rules`() {
        // Default (cronProactiveBriefingOnly = true): ordinary success archives silently
        assertFalse(shouldPostCronBriefingToMainBot(true, "success", "All checks green, nothing urgent."))
        assertFalse(shouldPostCronBriefingToMainBot(true, "SUCCESS", ""))

        // Explicit [BRIEFING] (case-insensitive) or [重要] marker escalates to Main Bot
        assertTrue(shouldPostCronBriefingToMainBot(true, "success", "[BRIEFING] Disk usage at 94%"))
        assertTrue(shouldPostCronBriefingToMainBot(true, "success", "Note: [briefing] Price hit target"))
        assertTrue(shouldPostCronBriefingToMainBot(true, "success", "[重要] 证书将在 48 小时后过期"))

        // Any failure / timeout always notifies Main Bot
        assertTrue(shouldPostCronBriefingToMainBot(true, "failed", "HTTP 500"))
        assertTrue(shouldPostCronBriefingToMainBot(true, "timed_out", ""))

        // When cronProactiveBriefingOnly = false, every run posts a briefing
        assertTrue(shouldPostCronBriefingToMainBot(false, "success", "Routine heartbeat"))
        assertTrue(shouldPostCronBriefingToMainBot(false, "failed", "Error"))
    }

    @Test
    fun `formatCronMainBotBriefing formats headers and strips leading marker tags`() {
        val okBriefing = formatCronMainBotBriefing("Morning Digest", "success", "[BRIEFING] 3 PRs merged overnight.")
        assertTrue(okBriefing.startsWith("[定时任务简报] Morning Digest"))
        assertTrue(okBriefing.contains("3 PRs merged overnight."))
        assertFalse(okBriefing.contains("[BRIEFING]"))

        val cnBriefing = formatCronMainBotBriefing("Cert Check", "success", "[重要] 域名即将到期")
        assertTrue(cnBriefing.contains("域名即将到期"))
        assertFalse(cnBriefing.contains("[重要]"))

        val failBriefing = formatCronMainBotBriefing("Nightly Sync", "failed", "Connection reset")
        assertTrue(failBriefing.startsWith("[定时任务失败] Nightly Sync (failed)"))
        assertTrue(failBriefing.contains("Connection reset"))
    }

    @Test
    fun `buildCronTaskSession links parent Main Bot and CRON trigger source`() {
        val convId = Uuid.random()
        val modelId = Uuid.random()
        val session = buildCronTaskSession(
            conversationId = convId,
            jobName = "Hourly Watch",
            ledgerId = "ledger-cron-1",
            resolvedModelId = modelId,
            grantedPacks = setOf(CapabilityPack.WORKSPACE),
            nowMs = 12_345L,
        )

        assertEquals(convId, session.conversationId)
        assertEquals(MAIN_BOT_CONVERSATION_ID, session.parentConversationId)
        assertEquals("ledger-cron-1", session.agentRunId)
        assertEquals(SessionKind.TASK, session.sessionKind)
        assertEquals(TaskTriggerSource.CRON, session.triggerSource)
        assertEquals("Hourly Watch", session.title)
        assertEquals(TaskSessionStatus.RUNNING, session.status)
        assertEquals(modelId, session.resolvedModelId)
        assertEquals(12_345L, session.createdAtMs)
        assertEquals(12_345L, session.updatedAtMs)
        assertNull(session.finishedAtMs)
    }

    // -------------------------------------------------------------------------
    // 4. WorkflowEngine best-effort TaskSession tracking
    // -------------------------------------------------------------------------

    @Test
    fun `WorkflowEngine task session helpers set WORKFLOW trigger source, agentRunId, and terminal states`() {
        val convId = Uuid.random()
        val running = buildWorkflowTaskSession(
            conversationId = convId,
            workflowName = "Auto Mute At Work",
            ledgerId = "wf-ledger-42",
            startedAtMs = 1_000L,
        )

        assertEquals(convId, running.conversationId)
        assertEquals(MAIN_BOT_CONVERSATION_ID, running.parentConversationId)
        assertEquals("wf-ledger-42", running.agentRunId)
        assertEquals(SessionKind.TASK, running.sessionKind)
        assertEquals(TaskTriggerSource.WORKFLOW, running.triggerSource)
        assertEquals("Auto Mute At Work", running.title)
        assertEquals(TaskSessionStatus.RUNNING, running.status)

        val succeeded = completeWorkflowTaskSession(
            session = running,
            status = WorkflowRunStatus.SUCCESS,
            error = null,
            summary = "[0] set_volume: muted",
            finishedAtMs = 2_000L,
        )
        assertEquals(TaskSessionStatus.SUCCEEDED, succeeded.status)
        assertEquals("[0] set_volume: muted", succeeded.summary)
        assertEquals(2_000L, succeeded.finishedAtMs)
        assertEquals(2_000L, succeeded.updatedAtMs)

        val failed = completeWorkflowTaskSession(
            session = running,
            status = WorkflowRunStatus.FAILED,
            error = "action 0: hardline:blocked",
            summary = "partial output",
            finishedAtMs = 2_500L,
        )
        assertEquals(TaskSessionStatus.FAILED, failed.status)
        assertEquals("action 0: hardline:blocked", failed.summary)
        assertEquals(2_500L, failed.finishedAtMs)

        val skipped = completeWorkflowTaskSession(
            session = running,
            status = WorkflowRunStatus.SKIPPED_COOLDOWN,
            error = null,
            summary = "",
            finishedAtMs = 3_000L,
        )
        assertEquals(TaskSessionStatus.CANCELLED, skipped.status)
        assertEquals("SKIPPED_COOLDOWN", skipped.summary)
        assertEquals(3_000L, skipped.finishedAtMs)

        assertEquals(TaskSessionStatus.CANCELLED, workflowStatusToTaskSessionStatus(WorkflowRunStatus.SKIPPED_CONDITIONS))
        assertEquals(TaskSessionStatus.CANCELLED, workflowStatusToTaskSessionStatus(WorkflowRunStatus.SKIPPED_DAILY_CAP))
        assertEquals(TaskSessionStatus.CANCELLED, workflowStatusToTaskSessionStatus(WorkflowRunStatus.SKIPPED_DISABLED))
    }

    @Test
    fun `WorkflowEngine best-effort TaskSession lookup does not crash when Koin is not started`() = runBlocking {
        // Ensure Koin is stopped for this test
        if (GlobalContext.getOrNull() != null) stopKoin()

        val repo = resolveTaskSessionRepoFromKoinOrNull()
        assertNull(repo)

        val session = buildWorkflowTaskSession(
            conversationId = Uuid.random(),
            workflowName = "No-Koin Workflow",
            ledgerId = "wf-no-koin",
            startedAtMs = 500L,
        )
        val persisted = upsertWorkflowTaskSessionBestEffort(repo, session)
        assertFalse(persisted)
    }

    @Test
    fun `WorkflowEngine best-effort TaskSession tracking persists lifecycle when Koin provides TaskSessionRepository`() = runBlocking {
        if (GlobalContext.getOrNull() != null) stopKoin()
        val fakeDao = FakeTaskSessionDao()
        val expectedRepo = TaskSessionRepository(fakeDao)

        startKoin {
            modules(
                module {
                    single { expectedRepo }
                },
            )
        }
        try {
            val resolvedRepo = resolveTaskSessionRepoFromKoinOrNull()
            assertNotNull(resolvedRepo)

            val convId = Uuid.random()
            val running = buildWorkflowTaskSession(
                conversationId = convId,
                workflowName = "Morning Lights",
                ledgerId = "wf-ledger-99",
                startedAtMs = 10_000L,
            )
            assertTrue(upsertWorkflowTaskSessionBestEffort(resolvedRepo, running))

            val storedRunning = expectedRepo.getById(convId)
            assertNotNull(storedRunning)
            assertEquals(TaskSessionStatus.RUNNING, storedRunning!!.status)
            assertEquals(TaskTriggerSource.WORKFLOW, storedRunning.triggerSource)
            assertEquals("wf-ledger-99", storedRunning.agentRunId)

            val terminal = completeWorkflowTaskSession(
                session = running,
                status = WorkflowRunStatus.SUCCESS,
                error = null,
                summary = "Lights turned on",
                finishedAtMs = 11_000L,
            )
            assertTrue(upsertWorkflowTaskSessionBestEffort(resolvedRepo, terminal))

            val storedDone = expectedRepo.getById(convId)
            assertNotNull(storedDone)
            assertEquals(TaskSessionStatus.SUCCEEDED, storedDone!!.status)
            assertEquals("Lights turned on", storedDone.summary)
            assertEquals(11_000L, storedDone.finishedAtMs)
        } finally {
            stopKoin()
        }
    }

    private class FakeTaskSessionDao : TaskSessionDao {
        private val rows = ConcurrentHashMap<String, TaskSessionEntity>()
        private val flow = MutableStateFlow<List<TaskSessionEntity>>(emptyList())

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
}
