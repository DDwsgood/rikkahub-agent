package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.FakeAgentRunDao
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.buildAssistantMemoryTools
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.dao.ScheduledJobDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.allowsMcpToolsForPolicy
import me.rerere.rikkahub.service.resolveConversationAssistant
import me.rerere.rikkahub.service.resolveEffectivePacksForSession
import me.rerere.rikkahub.service.resolveSessionToolPolicy
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

class TaskEngineAndEscalationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---------------------------------------------------------------------------------------------
    // 1. TaskEscalationCoordinator & Pause-Aware Timeout
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `PauseAwareClock stops advancing while paused and resumes cleanly`() {
        val virtualNow = AtomicLong(1_000L)
        val clock = PauseAwareClock(nowMs = { virtualNow.get() })

        virtualNow.addAndGet(50L)
        assertEquals(50L, clock.elapsedActiveMs())

        clock.pause()
        virtualNow.addAndGet(10_000L) // Long human wait must not count against active time
        assertEquals(50L, clock.elapsedActiveMs())
        assertEquals(150L, clock.remainingMs(200L))

        clock.resume()
        virtualNow.addAndGet(75L)
        assertEquals(125L, clock.elapsedActiveMs())
        assertEquals(75L, clock.remainingMs(200L))
    }

    @Test
    fun `awaitWithPausableTimeout does not expire while suspended awaiting user clarification`() = runBlocking {
        val taskDao = FakeTaskSessionDao()
        val taskRepo = TaskSessionRepository(taskDao)
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val taskId = Uuid.random()
        taskRepo.upsert(sampleTaskSession(taskId))

        val escalation = PendingTaskEscalation(
            id = "esc_clarify_1",
            kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
            question = "Which chart theme should I use?",
            options = listOf("Light", "Dark"),
            blockingReason = "User preference is unspecified",
            canParentAnswer = false,
        )

        // Execution timeout is only 180ms, but we pause waiting for a human for 360ms (2x timeout).
        val worker = async(Dispatchers.Default) {
            awaitWithPausableTimeout(
                timeoutMs = 180L,
                isPausedFlow = coordinator.isPausedFlow(taskId),
            ) {
                delay(30L)
                val resolution = coordinator.awaitClarification(taskId, escalation)
                delay(30L)
                resolution
            }
        }

        // Wait until the escalation is registered and persisted in Room as AWAITING_USER.
        withTimeout(2_000L) {
            coordinator.pendingEscalations.first { taskId in it }
        }
        val awaitingSession = taskRepo.getById(taskId)
        assertNotNull(awaitingSession)
        assertEquals(TaskSessionStatus.AWAITING_USER, awaitingSession?.status)
        assertEquals("esc_clarify_1", awaitingSession?.pendingEscalation?.id)

        // Hold longer than the entire 180ms active execution budget while paused.
        delay(360L)
        assertTrue("Worker must remain alive while paused awaiting user", worker.isActive)

        val resolved = coordinator.resolveAnswer(
            taskConversationId = taskId,
            answer = "Dark",
            answeredByParent = false,
        )
        assertTrue(resolved)

        val result = withTimeout(2_000L) { worker.await() }
        assertNotNull("Task must NOT time out while paused awaiting human input", result)
        val answered = result as EscalationResolution.Answered
        assertEquals("Dark", answered.answer)
        assertFalse(answered.answeredByParent)

        // Coordinator clears in-memory state and restores RUNNING in Room.
        assertNull(coordinator.getPending(taskId))
        val resumedSession = taskRepo.getById(taskId)
        assertEquals(TaskSessionStatus.RUNNING, resumedSession?.status)
        assertNull(resumedSession?.pendingEscalation)
    }

    @Test
    fun `awaitWithPausableTimeout expires when active execution exceeds budget`() = runBlocking {
        val paused = MutableStateFlow(false)
        val result = awaitWithPausableTimeout(
            timeoutMs = 100L,
            isPausedFlow = paused,
        ) {
            delay(500L)
            "should_never_finish"
        }
        assertNull("Unpaused work exceeding timeout must return null", result)
    }

    @Test
    fun `cancelAllForTask unblocks suspended escalation with Cancelled resolution`() = runBlocking {
        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val taskId = Uuid.random()
        taskRepo.upsert(sampleTaskSession(taskId))

        val waiter = async(Dispatchers.Default) {
            coordinator.awaitCapabilityGrant(
                taskConversationId = taskId,
                escalation = PendingTaskEscalation(
                    id = "esc_cap_1",
                    kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                    blockingReason = "Need browser click",
                    requestedPack = CapabilityPack.BROWSER_INTERACT,
                ),
            )
        }

        withTimeout(2_000L) {
            coordinator.pendingEscalations.first { taskId in it }
        }
        coordinator.cancelAllForTask(taskId, reason = "user_cancelled")

        val resolution = withTimeout(2_000L) { waiter.await() }
        assertTrue(resolution is EscalationResolution.Cancelled)
        assertEquals("user_cancelled", (resolution as EscalationResolution.Cancelled).reason)
        assertNull(coordinator.getPending(taskId))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. CapabilityPackCatalog Attenuation, Baseline, Denylist & Legacy Tool Migration
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `CapabilityPackCatalog enforces global intersect task attenuation, baseline allow, and cookie deny`() {
        val globalEnabled = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY)
        val taskRequested = setOf(CapabilityPack.WORKSPACE, CapabilityPack.BROWSER_INTERACT)
        val taskId = Uuid.random()
        val policy = resolveSessionToolPolicy(
            conversationId = taskId,
            row = sampleTaskSession(taskId, grantedPacks = taskRequested),
            botModeMigrated = true,
        )
        val effective = resolveEffectivePacksForSession(policy, globalEnabled)

        assertEquals(setOf(CapabilityPack.WORKSPACE), effective)

        // Always-on baseline web-read + worker lifecycle tools work even with empty packs.
        val baselineSamples = listOf(
            "search_web",
            "web_fetch",
            "web_extract",
            "browser_open",
            "browser_get_text",
            "code_mode",
            "task_register_artifact",
            "task_fail",
            "task_ask_clarification",
            "task_request_capability",
            "memory_recall",
        )
        baselineSamples.forEach { tool ->
            assertTrue("Baseline tool $tool must always be allowed", CapabilityPackCatalog.isToolAllowedForPacks(tool, emptySet()))
        }

        // browser_get_cookies is unconditionally denied even when ALL packs are enabled.
        assertFalse(
            "browser_get_cookies must ALWAYS be denied",
            CapabilityPackCatalog.isToolAllowedForPacks("browser_get_cookies", CapabilityPack.entries.toSet()),
        )

        // Effective attenuation checks:
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("workspace_shell", effective))
        assertFalse(
            "browser_click must be denied when BROWSER_INTERACT is not in globalEnabled",
            CapabilityPackCatalog.isToolAllowedForPacks("browser_click", effective),
        )
        assertFalse(
            "sdcard_read_file must be denied when PHONE_DAILY was not granted to this task",
            CapabilityPackCatalog.isToolAllowedForPacks("sdcard_read_file", effective),
        )
        // Positive control: the same real tool name is allowed once PHONE_DAILY is granted,
        // proving the denial above is pack attenuation rather than an unknown-tool-name false.
        assertTrue(
            CapabilityPackCatalog.isToolAllowedForPacks("sdcard_read_file", setOf(CapabilityPack.PHONE_DAILY)),
        )
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("tap", effective))
        assertFalse(CapabilityPackCatalog.isToolAllowedForPacks("list_contacts", effective))

        // Explicit grants unlock each pack accurately.
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("browser_click", setOf(CapabilityPack.BROWSER_INTERACT)))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("termux_run_command", setOf(CapabilityPack.PHONE_DAILY)))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("read_window_tree", setOf(CapabilityPack.SCREEN_AUTO)))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("mcp__github__list_issues", setOf(CapabilityPack.PRIVACY_EXTERNAL)))
        assertTrue(CapabilityPackCatalog.isToolAllowedForPacks("telegram_send_message", setOf(CapabilityPack.PRIVACY_EXTERNAL)))
    }

    @Test
    fun `CapabilityPackCatalog migrateLegacyLocalTools is conservative and never auto-enables high-risk packs`() {
        val emptyPacks = CapabilityPackCatalog.migrateLegacyLocalTools(emptyList(), hasMcp = false)
        assertEquals(setOf(CapabilityPack.WORKSPACE), emptyPacks)

        val richPacks = CapabilityPackCatalog.migrateLegacyLocalTools(
            options = listOf(
                LocalToolOption.Browser,
                LocalToolOption.Files,
                LocalToolOption.ScreenAutomation,
            ),
            hasMcp = true,
        )
        // P1-16: Migration conservatively carries WORKSPACE, BROWSER_INTERACT, PHONE_DAILY,
        // and NEVER silently auto-grants SCREEN_AUTO or PRIVACY_EXTERNAL.
        assertEquals(
            setOf(
                CapabilityPack.WORKSPACE,
                CapabilityPack.BROWSER_INTERACT,
                CapabilityPack.PHONE_DAILY,
            ),
            richPacks,
        )
    }

    @Test
    fun `P0-03 HeadlessConversations browserHeadless does not auto-approve and toolApprovalWait pauses timeout`() = runBlocking {
        val convId = Uuid.random()
        try {
            HeadlessConversations.markBrowserHeadless(convId)
            assertTrue(HeadlessConversations.isHeadless(convId))
            assertFalse("Background TaskSession must NOT auto-approve tools", HeadlessConversations.shouldAutoApprove(convId))
        } finally {
            HeadlessConversations.unmark(convId)
        }

        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val coordinator = TaskEscalationCoordinator(taskRepo)
        taskRepo.upsert(sampleTaskSession(convId))
        assertFalse(withTimeout(2_000L) { coordinator.isPausedFlow(convId).first() })

        coordinator.registerToolApprovalWait(
            taskConversationId = convId,
            toolCallId = "tc_rm_1",
            toolName = "workspace_shell",
            argsPreview = "rm -rf /workspace/old",
        )
        assertTrue(withTimeout(2_000L) { coordinator.isPausedFlow(convId).first() })
        assertEquals(TaskEscalationCoordinator.KIND_TOOL_APPROVAL, coordinator.getPending(convId)?.kind)
        assertEquals(TaskSessionStatus.AWAITING_APPROVAL, taskRepo.getById(convId)?.status)

        coordinator.clearToolApprovalWait(convId, "tc_rm_1")
        assertFalse(withTimeout(2_000L) { coordinator.isPausedFlow(convId).first() })
        assertNull(coordinator.getPending(convId))
        assertEquals(TaskSessionStatus.RUNNING, taskRepo.getById(convId)?.status)
    }

    @Test
    fun `P1-08 resolveAnswer enforces canParentAnswer false and expectedEscalationId`() = runBlocking {
        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val taskId = Uuid.random()
        taskRepo.upsert(sampleTaskSession(taskId))

        val waiter = async(Dispatchers.Default) {
            coordinator.awaitClarification(
                taskConversationId = taskId,
                escalation = PendingTaskEscalation(
                    id = "esc_user_only",
                    kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
                    question = "Confirm payment of $50?",
                    blockingReason = "Requires explicit user confirmation",
                    canParentAnswer = false,
                ),
            )
        }
        withTimeout(2_000L) {
            coordinator.pendingEscalations.first { taskId in it }
        }

        // Parent LLM must be rejected when canParentAnswer == false.
        assertFalse(coordinator.resolveAnswer(taskId, "Yes go ahead", answeredByParent = true, expectedEscalationId = "esc_user_only"))
        // Wrong escalation ID must also be rejected.
        assertFalse(coordinator.resolveAnswer(taskId, "Yes", answeredByParent = false, expectedEscalationId = "wrong_id"))
        assertTrue(waiter.isActive)

        // Direct user answer with matching ID succeeds.
        assertTrue(coordinator.resolveAnswer(taskId, "Confirmed", answeredByParent = false, expectedEscalationId = "esc_user_only"))
        val res = withTimeout(2_000L) { waiter.await() } as EscalationResolution.Answered
        assertEquals("Confirmed", res.answer)
        assertFalse(res.answeredByParent)
    }

    @Test
    fun `P1-09 web_fetch requires approval for POST, body, or auth headers while plain GET passes`() {
        assertFalse(ToolApprovalDefaults.requiresApproval("web_fetch", buildJsonObject {
            put("url", "https://example.com")
            put("method", "GET")
        }))
        assertTrue(ToolApprovalDefaults.requiresApproval("web_fetch", buildJsonObject {
            put("url", "https://api.example.com/submit")
            put("method", "POST")
        }))
        assertTrue(ToolApprovalDefaults.requiresApproval("web_fetch", buildJsonObject {
            put("url", "https://api.example.com/item")
            put("body", """{"x":1}""")
        }))
        assertTrue(ToolApprovalDefaults.requiresApproval("web_fetch", buildJsonObject {
            put("url", "https://api.example.com/me")
            put("headers", buildJsonObject { put("Authorization", "Bearer secret") })
        }))
    }

    @Test
    fun `P1-15 TaskArtifactRepository deleteForTask cleans managed disk artifacts directory`() = runBlocking {
        val managedRoot = tempFolder.newFolder("managed_artifacts")
        val taskId = Uuid.random()
        val taskDir = File(managedRoot, taskId.toString()).apply { mkdirs() }
        val artifactFile = File(taskDir, "chart.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertTrue(artifactFile.exists())

        val repo = TaskArtifactRepository(FakeTaskArtifactDao(), managedArtifactsRoot = managedRoot)
        repo.save(
            TaskArtifact(
                id = "art_${taskId.toString().take(8)}_chart",
                taskConversationId = taskId,
                type = ArtifactType.IMAGE,
                title = "Chart",
                description = "Quarterly chart",
                uriOrPath = artifactFile.absolutePath,
            )
        )
        repo.deleteForTask(taskId)
        assertTrue(repo.listForTask(taskId).isEmpty())
        assertFalse("Disk directory for deleted task must be removed", taskDir.exists())
    }

    // ---------------------------------------------------------------------------------------------
    // 3. ModelTier Resolution & Fallbacks
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `ModelTier resolves fast, balanced, deep and gracefully falls back to chatModelId`() {
        val fastModel = Model(id = Uuid.random(), modelId = "gemini-flash", displayName = "Fast", type = ModelType.CHAT)
        val mainModel = Model(id = Uuid.random(), modelId = "claude-sonnet", displayName = "Balanced", type = ModelType.CHAT)
        val deepModel = Model(id = Uuid.random(), modelId = "o3-pro", displayName = "Deep", type = ModelType.CHAT)
        val overrideModel = Model(id = Uuid.random(), modelId = "gpt-5", displayName = "Override", type = ModelType.CHAT)
        val disabledModel = Model(id = Uuid.random(), modelId = "disabled", displayName = "Disabled", type = ModelType.CHAT)

        val providers = listOf(
            ProviderSetting.OpenAI(
                name = "Enabled",
                enabled = true,
                models = listOf(fastModel, mainModel, deepModel, overrideModel),
            ),
            ProviderSetting.OpenAI(
                name = "Disabled",
                enabled = false,
                models = listOf(disabledModel),
            ),
        )

        val configuredSettings = Settings(
            providers = providers,
            chatModelId = mainModel.id,
            fastModelId = fastModel.id,
            deepModelId = deepModel.id,
        )
        assertEquals(fastModel.id, CapabilityPackCatalog.resolveModelId(configuredSettings, ModelTier.FAST))
        assertEquals(mainModel.id, CapabilityPackCatalog.resolveModelId(configuredSettings, ModelTier.BALANCED))
        assertEquals(deepModel.id, CapabilityPackCatalog.resolveModelId(configuredSettings, ModelTier.DEEP))
        assertEquals(
            overrideModel.id,
            CapabilityPackCatalog.resolveModelId(configuredSettings, ModelTier.FAST, overrideModelId = overrideModel.id),
        )

        // When fastModelId points to a disabled provider and deepModelId is null, both fall back to chatModelId.
        val fallbackSettings = Settings(
            providers = providers,
            chatModelId = mainModel.id,
            fastModelId = disabledModel.id,
            deepModelId = null,
        )
        assertEquals(mainModel.id, CapabilityPackCatalog.resolveModelId(fallbackSettings, ModelTier.FAST))
        assertEquals(mainModel.id, CapabilityPackCatalog.resolveModelId(fallbackSettings, ModelTier.BALANCED))
        assertEquals(mainModel.id, CapabilityPackCatalog.resolveModelId(fallbackSettings, ModelTier.DEEP))
        assertEquals(
            mainModel.id,
            CapabilityPackCatalog.resolveModelId(fallbackSettings, ModelTier.DEEP, overrideModelId = disabledModel.id),
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 4. task_register_artifact / task_fail, Selective Parent Exposure & Runaway Guard
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `task_register_artifact selectively exposes readable text to Main Bot while blocking rikka_ui and non-exposed content`() = runBlocking {
        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val artifactRepo = TaskArtifactRepository(FakeTaskArtifactDao())
        val agentRunRepo = AgentRunRepository(FakeAgentRunDao())
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val settingsState = MutableStateFlow(
            Settings(enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE))
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val engine = TaskSessionEngine(
                taskSessionRepo = taskRepo,
                taskArtifactRepo = artifactRepo,
                insertConversation = {},
                getConversationById = { null },
                readSettings = { settingsState.value },
                updateSettings = { fn -> settingsState.value = fn(settingsState.value) },
                agentRunRepo = agentRunRepo,
                escalationCoordinator = coordinator,
                scope = scope,
                permissionModeProvider = { ChatPermissionMode.AUTO_REVIEW },
            )

            val taskId = Uuid.random()
            val session = sampleTaskSession(taskId, title = "Build Portfolio Analysis")
            taskRepo.upsert(session)

            val registerTool = taskRegisterArtifactTool(engine, artifactRepo, taskId)

            // Workers are forbidden from registering rikka_ui artifacts without leaking rikka-ui jargon in schema.
            assertFalse(registerTool.description.contains("rikka", ignoreCase = true))
            val uiDenied = (registerTool.execute(
                buildJsonObject {
                    put("type", "rikka_ui")
                    put("title", "Forbidden UI")
                    put("content", "<card><text>hi</text></card>")
                }
            ).single() as UIMessagePart.Text).text
            assertTrue(uiDenied.contains("invalid_artifact_type"))

            // 1) Exposed readable text artifact -> content IS delivered to Main Bot.
            val exposedRes = (registerTool.execute(
                buildJsonObject {
                    put("type", "text")
                    put("title", "Extracted Q3 CSV")
                    put("description", "Converted spreadsheet rows")
                    put("content", "ticker,weight\nVOO,60%\nQQQ,40%")
                    put("expose_to_parent", true)
                }
            ).single() as UIMessagePart.Text).text
            val exposedJson = Json.parseToJsonElement(exposedRes).jsonObject
            assertEquals("true", exposedJson["ok"]?.jsonPrimitive?.content)
            assertEquals("true", exposedJson["expose_to_parent"]?.jsonPrimitive?.content)
            val exposedId = exposedJson["artifact_id"]!!.jsonPrimitive.content
            assertTrue(exposedId.startsWith("art_"))

            // 2) Non-exposed text artifact -> metadata only, content NOT leaked to Main Bot.
            val hiddenSecret = "INTERNAL_BULK_DUMP_NEVER_IN_PARENT_REPORT"
            val hiddenRes = (registerTool.execute(
                buildJsonObject {
                    put("type", "text")
                    put("title", "Full Raw Log")
                    put("description", "Bulk log for user inspection")
                    put("content", hiddenSecret)
                    put("expose_to_parent", false)
                }
            ).single() as UIMessagePart.Text).text
            val hiddenJson = Json.parseToJsonElement(hiddenRes).jsonObject
            assertEquals("true", hiddenJson["ok"]?.jsonPrimitive?.content)
            val hiddenId = hiddenJson["artifact_id"]!!.jsonPrimitive.content

            // 3) Legacy RIKKA_UI row in DB -> NEVER leaks raw HTML even if stored historically.
            val legacyHtml = "<div class=\"secret\"><script>window.__RAW_HTML_LEAK__ = true;</script></div>"
            val legacyArt = TaskArtifact(
                id = "art_legacy_ui",
                taskConversationId = taskId,
                type = ArtifactType.RIKKA_UI,
                title = "Legacy Chart",
                description = "Old HTML widget",
                content = legacyHtml,
                mimeType = "text/html",
                exposeToParent = true,
            )
            artifactRepo.save(legacyArt)

            val allArtifacts = artifactRepo.listForTask(taskId)
            val handoffEvent = TaskSessionEngine.buildParentCompletionEvent(
                session = session,
                finalStatus = TaskSessionStatus.SUCCEEDED,
                summary = "Completed Q3 analysis.",
                artifacts = allArtifacts,
                suggestedMemories = listOf(
                    SuggestedMemory("User tracks tech ETF allocations quarterly", MemoryCategory.PROJECTS, true)
                ),
            )
            assertTrue(handoffEvent.contains(exposedId))
            assertTrue(handoffEvent.contains("VOO,60%"))
            assertTrue(handoffEvent.contains("<artifact_content id=\"$exposedId\""))
            assertTrue(handoffEvent.contains(hiddenId))
            assertFalse("Non-exposed artifact content must NOT be embedded", handoffEvent.contains(hiddenSecret))
            assertFalse("Legacy raw HTML must NEVER leak into parent event", handoffEvent.contains("__RAW_HTML_LEAK__"))
            assertTrue(handoffEvent.contains("User tracks tech ETF allocations quarterly"))

            val inspectTool = taskInspectTool(taskRepo, artifactRepo)
            val inspectOut = (inspectTool.execute(buildJsonObject { put("task_id", taskId.toString()) }).single() as UIMessagePart.Text).text
            assertTrue(inspectOut.contains("VOO,60%"))
            assertFalse(inspectOut.contains(hiddenSecret))
            assertFalse(inspectOut.contains("__RAW_HTML_LEAK__"))

            // task_fail records explicit FAILED status + suggested memories.
            val failTool = taskFailTool(engine, taskId)
            val failRes = (failTool.execute(
                buildJsonObject {
                    put("reason", "Upstream API returned 503")
                    put("suggested_memories", buildJsonArray {
                        addJsonObject {
                            put("content", "User tracks tech ETF allocations quarterly")
                            put("category", "projects")
                            put("pinned", true)
                        }
                    })
                }
            ).single() as UIMessagePart.Text).text
            assertTrue(failRes.contains("\"status\":\"failed\""))
            val recorded = engine.getRecordedReport(taskId)
            assertEquals(TaskSessionStatus.FAILED, recorded?.status)
            assertEquals("Upstream API returned 503", recorded?.summary)
            assertEquals(1, recorded?.suggestedMemories?.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `guardRunawaySummary preserves normal summaries and offloads summaries over 40000 chars`() {
        val taskId = Uuid.random()
        val normalSummary = "A".repeat(15_000)
        assertEquals(
            "Normal 15k summary must stay completely intact",
            normalSummary,
            TaskSessionEngine.guardRunawaySummary(taskId, normalSummary, outputDir = tempFolder.root),
        )

        val runaway = "HEAD_MARKER_" + "X".repeat(45_000) + "_TAIL_MARKER"
        val guarded = TaskSessionEngine.guardRunawaySummary(
            taskConversationId = taskId,
            rawSummary = runaway,
            outputDir = tempFolder.root,
            nowMs = 123456789L,
        )
        assertTrue(guarded.startsWith("HEAD_MARKER_"))
        assertTrue(guarded.endsWith("_TAIL_MARKER"))
        assertTrue(guarded.contains("40000-char guard"))
        assertTrue(guarded.length < runaway.length)

        val expectedFile = File(tempFolder.root, "task-${taskId.toString().take(8)}-123456789.txt")
        assertTrue("Full runaway report must be saved to disk", expectedFile.exists())
        assertEquals(runaway, expectedFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `handleCapabilityEscalation hot-adds approved packs and persists global grant`() = runBlocking {
        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val artifactRepo = TaskArtifactRepository(FakeTaskArtifactDao())
        val agentRunRepo = AgentRunRepository(FakeAgentRunDao())
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val settingsState = MutableStateFlow(
            Settings(enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE))
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val engine = TaskSessionEngine(
                taskSessionRepo = taskRepo,
                taskArtifactRepo = artifactRepo,
                insertConversation = {},
                getConversationById = { null },
                readSettings = { settingsState.value },
                updateSettings = { fn -> settingsState.value = fn(settingsState.value) },
                agentRunRepo = agentRunRepo,
                escalationCoordinator = coordinator,
                scope = scope,
                permissionModeProvider = { ChatPermissionMode.AUTO_REVIEW },
            )

            val taskId = Uuid.random()
            taskRepo.upsert(sampleTaskSession(taskId, grantedPacks = emptySet()))

            // 1. Low-risk pack already enabled globally -> auto-approved and immediately hot-added.
            val autoRes = engine.handleCapabilityEscalation(
                taskConversationId = taskId,
                requestedPack = CapabilityPack.WORKSPACE,
                reason = "Run python analysis script",
                targetScope = "/workspace/report",
            )
            assertTrue(autoRes is EscalationResolution.CapabilityDecision && autoRes.approved)
            assertTrue(CapabilityPack.WORKSPACE in engine.effectivePacksFor(taskId))
            assertTrue(CapabilityPack.WORKSPACE in taskRepo.getById(taskId)!!.grantedPacks)

            // 2. High-risk pack not enabled globally -> suspends awaiting human decision.
            val pendingDecision = async(Dispatchers.Default) {
                engine.handleCapabilityEscalation(
                    taskConversationId = taskId,
                    requestedPack = CapabilityPack.BROWSER_INTERACT,
                    reason = "Click export button on dashboard",
                    targetScope = "https://example.com/dashboard",
                )
            }
            withTimeout(2_000L) {
                coordinator.pendingEscalations.first { taskId in it }
            }
            assertEquals(TaskSessionStatus.AWAITING_APPROVAL, taskRepo.getById(taskId)?.status)

            assertTrue(
                coordinator.resolveCapability(
                    taskConversationId = taskId,
                    approved = true,
                    grantGlobally = true,
                    note = "approved_by_user",
                )
            )
            val decision = withTimeout(2_000L) { pendingDecision.await() } as EscalationResolution.CapabilityDecision
            assertTrue(decision.approved)
            assertTrue(decision.grantGlobally)
            // Hot-reloaded for next step AND persisted globally in settings!
            assertTrue(CapabilityPack.BROWSER_INTERACT in engine.effectivePacksFor(taskId))
            assertTrue(CapabilityPack.BROWSER_INTERACT in settingsState.value.enabledCapabilityPacks)
        } finally {
            scope.cancel()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. BotLegacyMigrator: Assistants -> TaskTemplates, Global Packs, Unified Deduplicated Memories
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `BotLegacyMigrator converts legacy assistants, deduplicates memories, and is idempotent`() = runBlocking {
        val researcherModelId = Uuid.random()
        val mcpId = Uuid.random()
        val researcherId = Uuid.random()
        val duplicateResearcherId = Uuid.random()
        val coderId = Uuid.random()

        val initialSettings = Settings(
            botModeMigrated = false,
            botName = "My Rikka",
            enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE),
            subAgents = listOf(
                SubAgentProfile(name = "Existing Template", systemPrompt = "Keep me"),
            ),
            assistants = listOf(
                Assistant(
                    id = DEFAULT_ASSISTANT_ID,
                    name = "Default",
                    enableMemory = false,
                    useGlobalMemory = false,
                    enableRecentChatsReference = false,
                    localTools = listOf(LocalToolOption.TimeInfo, LocalToolOption.Files, LocalToolOption.Browser),
                ),
                Assistant(
                    id = researcherId,
                    name = "Researcher",
                    systemPrompt = "Deep web researcher.\nCite all sources.",
                    chatModelId = researcherModelId,
                    localTools = listOf(LocalToolOption.Browser),
                    mcpServers = setOf(mcpId),
                ),
                Assistant(
                    id = duplicateResearcherId,
                    name = "researcher", // case-insensitive duplicate name should be deduped
                    systemPrompt = "Duplicate should be skipped",
                ),
                Assistant(
                    id = coderId,
                    name = "Coder",
                    systemPrompt = "Android & Python coder.",
                    localTools = listOf(LocalToolOption.Termux, LocalToolOption.ScreenAutomation),
                ),
            ),
        )

        val settingsState = MutableStateFlow(initialSettings)
        val memoryDao = FakeMemoryDao()
        val memoryRepo = MemoryRepository(memoryDao)
        memoryRepo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "User prefers concise answers")
        memoryRepo.addMemory(researcherId.toString(), "  user prefers concise answers  ") // exact duplicate ignoring case/trim
        memoryRepo.addMemory(researcherId.toString(), "Project uses Kotlin 2")
        memoryRepo.addMemory(coderId.toString(), "Project uses Kotlin 2") // duplicate across assistants
        memoryRepo.addMemory(coderId.toString(), "Primary device is Pixel")

        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val mainBotConversationEnsured = AtomicInteger(0)
        val migrator = BotLegacyMigrator(
            readSettings = { settingsState.value },
            updateSettings = { fn -> settingsState.value = fn(settingsState.value) },
            memoryRepo = memoryRepo,
            ensureMainBotConversationRow = { mainBotConversationEnsured.incrementAndGet() },
            taskSessionRepo = taskRepo,
        )

        // First run performs full one-time migration.
        migrator.migrateIfNeeded()

        val migrated = settingsState.value
        assertTrue(migrated.botModeMigrated)
        assertEquals(DEFAULT_ASSISTANT_ID, migrated.assistantId)

        // UI-P1: Preserve existing user opt-out flags on the default assistant instead of silently flipping them ON.
        val defaultAssistant = migrated.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
        assertFalse(defaultAssistant.enableMemory)
        assertFalse(defaultAssistant.useGlobalMemory)
        assertFalse(defaultAssistant.enableRecentChatsReference)

        // Global enabledCapabilityPacks inferred from default assistant + WORKSPACE.
        assertEquals(
            setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY, CapabilityPack.BROWSER_INTERACT),
            migrated.enabledCapabilityPacks,
        )

        // Non-default assistants converted to deduped TaskTemplates with inferred capability packs.
        assertEquals(3, migrated.subAgents.size)
        val names = migrated.subAgents.map { it.name }
        assertEquals(listOf("Existing Template", "Researcher", "Coder"), names)

        val researcherTpl = migrated.subAgents.first { it.name == "Researcher" }
        assertEquals(researcherModelId, researcherTpl.modelId)
        assertEquals("Deep web researcher.\nCite all sources.", researcherTpl.systemPrompt)
        assertNull("Migrated templates must not keep legacy assistant bindings", researcherTpl.assistantId)
        // P1-16: Legacy migration never silently grants PRIVACY_EXTERNAL.
        assertEquals(
            setOf(CapabilityPack.WORKSPACE, CapabilityPack.BROWSER_INTERACT),
            researcherTpl.capabilityPacks,
        )

        val coderTpl = migrated.subAgents.first { it.name == "Coder" }
        // P1-16: Legacy migration never silently grants SCREEN_AUTO either.
        assertEquals(
            setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            coderTpl.capabilityPacks,
        )
        assertNull("Migrated templates must not keep legacy assistant bindings", coderTpl.assistantId)

        // Memories unified into __global__ with exact-text deduplication.
        val globalMemories = memoryRepo.getGlobalMemories().map { it.content }
        assertEquals(3, globalMemories.size)
        assertTrue("User prefers concise answers" in globalMemories)
        assertTrue("Project uses Kotlin 2" in globalMemories)
        assertTrue("Primary device is Pixel" in globalMemories)
        assertTrue(memoryRepo.getMemoriesOfAssistant(researcherId.toString()).isEmpty())
        assertTrue(memoryRepo.getMemoriesOfAssistant(coderId.toString()).isEmpty())

        // Main Bot conversation & task_sessions row bootstrapped.
        assertEquals(1, mainBotConversationEnsured.get())
        val mainSession = taskRepo.getById(MAIN_BOT_CONVERSATION_ID)
        assertNotNull(mainSession)
        assertEquals(SessionKind.MAIN_BOT, mainSession?.sessionKind)
        assertEquals("My Rikka", mainSession?.title)

        // Second run is strictly idempotent: ensures Main Bot exists, does NOT duplicate templates.
        migrator.migrateIfNeeded()
        assertEquals(3, settingsState.value.subAgents.size)
        assertEquals(3, memoryRepo.getGlobalMemories().size)
        assertEquals(2, mainBotConversationEnsured.get())
    }

    @Test
    fun `BotLegacyMigrator defers without writing when settings are dummy or unavailable`() = runBlocking {
        val dummyState = MutableStateFlow(Settings.dummy())
        val updates = AtomicInteger(0)
        val ensured = AtomicInteger(0)
        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val migrator = BotLegacyMigrator(
            readSettings = { dummyState.value },
            updateSettings = { fn ->
                updates.incrementAndGet()
                dummyState.value = fn(dummyState.value)
            },
            memoryRepo = MemoryRepository(FakeMemoryDao()),
            ensureMainBotConversationRow = { ensured.incrementAndGet() },
            taskSessionRepo = taskRepo,
        )
        migrator.migrateIfNeeded()
        assertTrue("dummy settings must remain untouched", dummyState.value.init)
        assertEquals(0, updates.get())
        assertEquals(0, ensured.get())
        assertNull(taskRepo.getById(MAIN_BOT_CONVERSATION_ID))

        val failingUpdates = AtomicInteger(0)
        val failingEnsured = AtomicInteger(0)
        val failingMigrator = BotLegacyMigrator(
            readSettings = { throw IllegalStateException("settings unavailable") },
            updateSettings = { fn ->
                failingUpdates.incrementAndGet()
                fn(Settings())
                Unit
            },
            memoryRepo = MemoryRepository(FakeMemoryDao()),
            ensureMainBotConversationRow = { failingEnsured.incrementAndGet() },
            taskSessionRepo = taskRepo,
        )
        failingMigrator.migrateIfNeeded()
        assertEquals(0, failingUpdates.get())
        assertEquals(0, failingEnsured.get())
        assertNull(taskRepo.getById(MAIN_BOT_CONVERSATION_ID))
    }

    @Test
    fun `BotLegacyMigrator clears legacy template assistant bindings while preserving template config`() {
        val legacyId = Uuid.random()
        val modelId = Uuid.random()
        val templateId = Uuid.random()
        val existing = SubAgentProfile(
            id = templateId,
            name = "Existing Bound",
            description = "keep description",
            systemPrompt = "keep system prompt",
            modelId = modelId,
            enabled = false,
            assistantId = legacyId,
            capabilityPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            modelTier = ModelTier.DEEP,
            workspaceCwd = "/workspace/existing",
            presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
        )
        val settings = Settings(
            botModeMigrated = false,
            subAgents = listOf(existing),
            assistants = listOf(
                Assistant(id = DEFAULT_ASSISTANT_ID, name = "Default"),
                Assistant(
                    id = legacyId,
                    name = "Legacy",
                    systemPrompt = "legacy prompt",
                    chatModelId = modelId,
                    localTools = listOf(LocalToolOption.Browser),
                ),
            ),
        )

        val migrated = BotLegacyMigrator.buildMigratedSettings(settings)

        val existingAfter = migrated.subAgents.first { it.id == templateId }
        assertNull("Existing template binding must be cleared", existingAfter.assistantId)
        assertEquals(existing.copy(assistantId = null), existingAfter)

        val converted = migrated.subAgents.first { it.name == "Legacy" }
        assertNull("Converted template must not bind the retired assistant", converted.assistantId)
        assertEquals("legacy prompt", converted.systemPrompt)
        assertEquals(modelId, converted.modelId)
        assertEquals(ModelTier.CUSTOM, converted.modelTier)
        assertTrue(CapabilityPack.BROWSER_INTERACT in converted.capabilityPacks.orEmpty())
    }

    @Test
    fun `BotLegacyMigrator bootstrap clears restored template bindings idempotently`() = runBlocking {
        val legacyId = Uuid.random()
        val modelId = Uuid.random()
        val template = SubAgentProfile(
            name = "Restored Bound",
            description = "desc",
            systemPrompt = "prompt",
            modelId = modelId,
            assistantId = legacyId,
            capabilityPacks = setOf(CapabilityPack.WORKSPACE),
            modelTier = ModelTier.DEEP,
            workspaceCwd = "/workspace/restored",
            presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
        )
        val settingsState = MutableStateFlow(
            Settings(
                botModeMigrated = true,
                assistants = listOf(
                    Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot"),
                    Assistant(id = legacyId, name = "Legacy"),
                ),
                subAgents = listOf(template),
            )
        )
        var writes = 0
        val migrator = BotLegacyMigrator(
            readSettings = { settingsState.value },
            updateSettings = { fn ->
                writes++
                settingsState.value = fn(settingsState.value)
            },
            memoryRepo = MemoryRepository(FakeMemoryDao()),
            ensureMainBotConversationRow = {},
            taskSessionRepo = TaskSessionRepository(FakeTaskSessionDao()),
        )

        migrator.migrateIfNeeded()
        assertEquals(1, writes)
        val cleaned = settingsState.value.subAgents.single()
        assertNull(cleaned.assistantId)
        assertEquals("All other template fields must be preserved", template.copy(assistantId = null), cleaned)

        migrator.migrateIfNeeded()
        assertEquals("Cleaned settings must not trigger another write", 1, writes)
    }

    @Test
    fun `BotLegacyMigrator pins legacy scheduled jobs to Main Bot while preserving custom fields`() = runBlocking {
        val legacyAssistantId = Uuid.random()
        val customJob = ScheduledJobEntity(
            id = "legacy-job",
            name = "Custom morning report",
            description = "Keep my description",
            prompt = "Run my custom prompt",
            assistantId = legacyAssistantId.toString(),
            scheduleType = "cron",
            cronExpression = "0 9 * * 1",
            timezone = "Asia/Shanghai",
            maxRuns = 5,
            runsSoFar = 2,
            catchup = "fire_all",
            tags = "work,daily",
            enabled = false,
            createdAtMs = 1_234L,
            lastRunAtMs = 5_678L,
            nextRunAtMs = null,
            mode = "llm",
        )
        val jobRepo = ScheduledJobRepository(FakeScheduledJobDao(listOf(customJob)))
        val settingsState = MutableStateFlow(
            Settings(
                botModeMigrated = true,
                assistantId = legacyAssistantId,
                assistants = listOf(
                    Assistant(id = DEFAULT_ASSISTANT_ID, name = "Rikka Bot"),
                    Assistant(id = legacyAssistantId, name = "Legacy Assistant"),
                ),
            )
        )
        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val migrator = BotLegacyMigrator(
            readSettings = { settingsState.value },
            updateSettings = { fn -> settingsState.value = fn(settingsState.value) },
            memoryRepo = MemoryRepository(FakeMemoryDao()),
            ensureMainBotConversationRow = {},
            taskSessionRepo = taskRepo,
            scheduledJobRepo = jobRepo,
        )

        migrator.migrateIfNeeded()

        assertEquals(
            "Bot-mode bootstrap must repoint a stale restored assistant pointer to the Main Bot",
            DEFAULT_ASSISTANT_ID,
            settingsState.value.assistantId,
        )
        assertEquals(
            "Legacy assistant rows remain available while the active pointer is pinned",
            2,
            settingsState.value.assistants.size,
        )
        val migrated = jobRepo.getById("legacy-job")
        assertNotNull(migrated)
        assertEquals(DEFAULT_ASSISTANT_ID.toString(), migrated!!.assistantId)
        assertEquals(
            "Migration must only rewrite assistantId and preserve all custom job configuration",
            customJob.copy(assistantId = DEFAULT_ASSISTANT_ID.toString()),
            migrated,
        )
    }

    @Test
    fun `BotLegacyMigrator preserves an explicit global WORKSPACE opt-out while keeping legacy defaults`() {
        val legacyAssistant = Assistant(
            id = DEFAULT_ASSISTANT_ID,
            name = "Default",
            localTools = listOf(LocalToolOption.TimeInfo),
        )
        val browserAssistant = Assistant(
            id = Uuid.random(),
            name = "Browser Worker",
            systemPrompt = "Browse the web",
            localTools = listOf(LocalToolOption.Browser),
        )
        val explicitOptOut = Settings(
            botModeMigrated = false,
            assistantId = Uuid.random(),
            enabledCapabilityPacks = emptySet(),
            assistants = listOf(legacyAssistant, browserAssistant),
        )
        val migratedOptOut = BotLegacyMigrator.buildMigratedSettings(explicitOptOut)
        assertTrue(migratedOptOut.botModeMigrated)
        assertEquals(DEFAULT_ASSISTANT_ID, migratedOptOut.assistantId)
        assertFalse(
            "Migration must not re-add WORKSPACE when the user already removed it",
            CapabilityPack.WORKSPACE in migratedOptOut.enabledCapabilityPacks,
        )
        val browserTemplate = migratedOptOut.subAgents.single { it.name == "Browser Worker" }
        assertEquals(
            "Converted templates must not claim a pack the user disabled globally",
            setOf(CapabilityPack.BROWSER_INTERACT),
            browserTemplate.capabilityPacks,
        )

        // A legacy/default settings object decodes enabledCapabilityPacks as WORKSPACE, matching
        // a fresh install; migration keeps that default instead of stripping or changing it.
        val freshDefault = Settings(
            botModeMigrated = false,
            assistants = listOf(legacyAssistant),
        )
        assertEquals(setOf(CapabilityPack.WORKSPACE), freshDefault.enabledCapabilityPacks)
        val migratedDefault = BotLegacyMigrator.buildMigratedSettings(freshDefault)
        assertEquals(setOf(CapabilityPack.WORKSPACE), migratedDefault.enabledCapabilityPacks)
    }

    @Test
    fun `BotLegacyMigrator repoints restored bot-mode settings and is idempotent`() = runBlocking {
        val legacyId = Uuid.random()
        val main = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")
        val legacy = Assistant(id = legacyId, name = "Legacy")
        val settingsState = MutableStateFlow(
            Settings(
                botModeMigrated = true,
                assistantId = legacyId,
                assistants = listOf(main, legacy),
            )
        )
        var writes = 0
        val taskRepo = TaskSessionRepository(FakeTaskSessionDao())
        val migrator = BotLegacyMigrator(
            readSettings = { settingsState.value },
            updateSettings = { fn ->
                writes++
                settingsState.value = fn(settingsState.value)
            },
            memoryRepo = MemoryRepository(FakeMemoryDao()),
            ensureMainBotConversationRow = {},
            taskSessionRepo = taskRepo,
        )

        migrator.migrateIfNeeded()
        assertEquals(DEFAULT_ASSISTANT_ID, settingsState.value.assistantId)
        assertEquals(listOf(main, legacy), settingsState.value.assistants)
        assertEquals(1, writes)

        migrator.migrateIfNeeded()
        assertEquals(DEFAULT_ASSISTANT_ID, settingsState.value.assistantId)
        assertEquals("Already-pinned settings must not trigger another settings write", 1, writes)
    }

    @Test
    fun `BotLegacyMigrator merges legacy MCP bindings into pinned default row and dedupes`() {
        val serverA = Uuid.random()
        val serverB = Uuid.random()
        val serverC = Uuid.random()
        val defaultOnlyServer = Uuid.random()
        val legacyA = Uuid.random()
        val legacyB = Uuid.random()
        val settings = Settings(
            botModeMigrated = false,
            enabledCapabilityPacks = setOf(CapabilityPack.WORKSPACE),
            mcpServers = listOf(
                McpServerConfig.StreamableHTTPServer(
                    id = serverA,
                    commonOptions = McpCommonOptions(name = "A"),
                    url = "https://a.example/mcp",
                ),
                McpServerConfig.StreamableHTTPServer(
                    id = serverB,
                    commonOptions = McpCommonOptions(name = "B"),
                    url = "https://b.example/mcp",
                ),
                McpServerConfig.StreamableHTTPServer(
                    id = serverC,
                    commonOptions = McpCommonOptions(name = "C", enable = false),
                    url = "https://c.example/mcp",
                ),
                McpServerConfig.StreamableHTTPServer(
                    id = defaultOnlyServer,
                    commonOptions = McpCommonOptions(name = "DefaultOnly"),
                    url = "https://default-only.example/mcp",
                ),
            ),
            assistants = listOf(
                Assistant(
                    id = DEFAULT_ASSISTANT_ID,
                    name = "Default",
                    enableMemory = false,
                    mcpServers = setOf(serverA, defaultOnlyServer),
                ),
                Assistant(
                    id = legacyA,
                    name = "Researcher",
                    systemPrompt = "Deep web researcher.",
                    localTools = listOf(LocalToolOption.Browser),
                    mcpServers = setOf(serverA, serverB),
                ),
                Assistant(
                    id = legacyB,
                    name = "Coder",
                    mcpServers = setOf(serverB, serverC),
                ),
            ),
        )

        val migrated = BotLegacyMigrator.buildMigratedSettings(settings)

        assertTrue(migrated.botModeMigrated)
        assertEquals(BotLegacyMigrator.CURRENT_MIGRATION_VERSION, migrated.botMigrationVersion)
        val default = migrated.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
        assertEquals(
            "existing default bindings are preserved and legacy bindings unioned without duplicates",
            setOf(serverA, serverB, serverC, defaultOnlyServer),
            default.mcpServers,
        )
        assertEquals(4, default.mcpServers.size)
        assertFalse("existing default opt-outs must be preserved", default.enableMemory)
        assertEquals("existing MCP configs must be preserved verbatim", settings.mcpServers, migrated.mcpServers)

        // MCP bindings migrate as data, but the high-risk pack stays an explicit user choice.
        assertFalse(CapabilityPack.PRIVACY_EXTERNAL in migrated.enabledCapabilityPacks)
        val researcher = migrated.subAgents.first { it.name == "Researcher" }
        assertEquals(
            setOf(CapabilityPack.WORKSPACE, CapabilityPack.BROWSER_INTERACT),
            researcher.capabilityPacks,
        )
        assertNull(researcher.assistantId)
        assertEquals(setOf(serverB, serverC), migrated.assistants.first { it.id == legacyB }.mcpServers)
    }

    @Test
    fun `BotLegacyMigrator creates default assistant carrying legacy MCP bindings when absent`() {
        val serverId = Uuid.random()
        val legacyId = Uuid.random()
        val settings = Settings(
            botModeMigrated = false,
            assistants = listOf(
                Assistant(id = legacyId, name = "Legacy MCP", mcpServers = setOf(serverId)),
            ),
        )

        val migrated = BotLegacyMigrator.buildMigratedSettings(settings)

        val default = migrated.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
        assertEquals(setOf(serverId), default.mcpServers)
        assertTrue(default.enableMemory)
        assertTrue(default.useGlobalMemory)
        assertTrue(default.enableRecentChatsReference)
        assertEquals(DEFAULT_ASSISTANT_ID, migrated.assistantId)
        assertEquals(BotLegacyMigrator.CURRENT_MIGRATION_VERSION, migrated.botMigrationVersion)
    }

    @Test
    fun `BotLegacyMigrator versioned repair upgrades already migrated settings once and preserves later edits`() =
        runBlocking {
            val serverA = Uuid.random()
            val serverB = Uuid.random()
            val legacyId = Uuid.random()
            val main = Assistant(
                id = DEFAULT_ASSISTANT_ID,
                name = "Main Bot",
                mcpServers = setOf(serverA),
            )
            val legacy = Assistant(
                id = legacyId,
                name = "Legacy",
                mcpServers = setOf(serverA, serverB),
            )
            val settingsState = MutableStateFlow(
                Settings(
                    botModeMigrated = true,
                    // Old migrated install/backup: versioned MCP repair has not run yet.
                    botMigrationVersion = 0,
                    assistants = listOf(main, legacy),
                )
            )
            var writes = 0
            val migrator = BotLegacyMigrator(
                readSettings = { settingsState.value },
                updateSettings = { fn ->
                    writes++
                    settingsState.value = fn(settingsState.value)
                },
                memoryRepo = MemoryRepository(FakeMemoryDao()),
                ensureMainBotConversationRow = {},
                taskSessionRepo = TaskSessionRepository(FakeTaskSessionDao()),
            )

            migrator.migrateIfNeeded()

            assertEquals(1, writes)
            val repaired = settingsState.value
            assertEquals(BotLegacyMigrator.CURRENT_MIGRATION_VERSION, repaired.botMigrationVersion)
            val repairedMain = repaired.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
            assertEquals("pre-upgrade opt-outs must survive repair", setOf(serverA), repairedMain.mcpServers)
            assertEquals(setOf(serverA, serverB), repaired.assistants.first { it.id == legacyId }.mcpServers)

            migrator.migrateIfNeeded()
            assertEquals("repaired version must not rewrite settings", 1, writes)

            // Version marker prevents re-merging legacy rows over a later explicit user removal.
            settingsState.value = settingsState.value.copy(
                assistants = settingsState.value.assistants.map { assistant ->
                    if (assistant.id == DEFAULT_ASSISTANT_ID) {
                        assistant.copy(mcpServers = setOf(serverB))
                    } else {
                        assistant
                    }
                }
            )
            migrator.migrateIfNeeded()
            assertEquals(1, writes)
            assertEquals(
                setOf(serverB),
                settingsState.value.assistants.first { it.id == DEFAULT_ASSISTANT_ID }.mcpServers,
            )
        }

    @Test
    fun `BotLegacyMigrator versioned repair handles old migrated backup missing default row`() =
        runBlocking {
            val serverId = Uuid.random()
            val legacyId = Uuid.random()
            val settingsState = MutableStateFlow(
                Settings(
                    botModeMigrated = true,
                    botMigrationVersion = 0,
                    assistantId = legacyId,
                    assistants = listOf(
                        Assistant(id = legacyId, name = "Legacy", mcpServers = setOf(serverId)),
                    ),
                )
            )
            var writes = 0
            val migrator = BotLegacyMigrator(
                readSettings = { settingsState.value },
                updateSettings = { fn ->
                    writes++
                    settingsState.value = fn(settingsState.value)
                },
                memoryRepo = MemoryRepository(FakeMemoryDao()),
                ensureMainBotConversationRow = {},
                taskSessionRepo = TaskSessionRepository(FakeTaskSessionDao()),
            )

            migrator.migrateIfNeeded()

            assertEquals(1, writes)
            val repaired = settingsState.value
            assertEquals(DEFAULT_ASSISTANT_ID, repaired.assistantId)
            assertEquals(BotLegacyMigrator.CURRENT_MIGRATION_VERSION, repaired.botMigrationVersion)
            val default = repaired.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
            assertEquals(setOf(serverId), default.mcpServers)
            assertEquals(2, repaired.assistants.size)

            migrator.migrateIfNeeded()
            assertEquals(1, writes)
        }

    @Test
    fun `migrated MCP bindings reach Task and scratchpad gates while Main Bot never mounts MCP`() {
        val serverId = Uuid.random()
        val legacyId = Uuid.random()
        val migrated = BotLegacyMigrator.buildMigratedSettings(
            Settings(
                botModeMigrated = false,
                assistants = listOf(
                    Assistant(id = DEFAULT_ASSISTANT_ID, name = "Default"),
                    Assistant(
                        id = legacyId,
                        name = "Legacy MCP",
                        mcpServers = setOf(serverId),
                    ),
                ),
            )
        )

        val taskConversationId = Uuid.random()
        val resolvedForTask = resolveConversationAssistant(migrated, taskConversationId, legacyId)
        assertEquals(DEFAULT_ASSISTANT_ID, resolvedForTask.id)
        assertTrue(serverId in resolvedForTask.mcpServers)

        val taskPolicy = resolveSessionToolPolicy(
            conversationId = taskConversationId,
            row = sampleTaskSession(taskConversationId, grantedPacks = emptySet())
                .copy(sessionKind = SessionKind.TASK),
            botModeMigrated = true,
        )
        assertTrue(allowsMcpToolsForPolicy(taskPolicy, setOf(CapabilityPack.PRIVACY_EXTERNAL)))
        assertFalse(
            "MCP mounting still requires the PRIVACY_EXTERNAL capability pack",
            allowsMcpToolsForPolicy(taskPolicy, setOf(CapabilityPack.WORKSPACE)),
        )

        val scratchpadId = Uuid.random()
        val scratchpadPolicy = resolveSessionToolPolicy(
            conversationId = scratchpadId,
            row = sampleTaskSession(scratchpadId, grantedPacks = emptySet())
                .copy(sessionKind = SessionKind.SCRATCHPAD),
            botModeMigrated = true,
        )
        assertTrue(scratchpadPolicy.isScratchpadSession)
        assertTrue(allowsMcpToolsForPolicy(scratchpadPolicy, setOf(CapabilityPack.PRIVACY_EXTERNAL)))
        assertFalse(allowsMcpToolsForPolicy(scratchpadPolicy, emptySet()))

        val mainPolicy = resolveSessionToolPolicy(
            conversationId = MAIN_BOT_CONVERSATION_ID,
            row = null,
            botModeMigrated = true,
        )
        assertTrue(mainPolicy.isMainBotSession)
        assertFalse(
            "Main Bot policy intentionally never mounts MCP even when the pack is enabled",
            allowsMcpToolsForPolicy(mainPolicy, setOf(CapabilityPack.PRIVACY_EXTERNAL)),
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Test helpers & lightweight in-memory DAOs
    // ---------------------------------------------------------------------------------------------

    private fun sampleTaskSession(
        conversationId: Uuid,
        title: String = "Sample Task",
        grantedPacks: Set<CapabilityPack> = setOf(CapabilityPack.WORKSPACE),
    ): TaskSession {
        val now = System.currentTimeMillis()
        return TaskSession(
            conversationId = conversationId,
            parentConversationId = MAIN_BOT_CONVERSATION_ID,
            agentRunId = null,
            sessionKind = SessionKind.TASK,
            triggerSource = TaskTriggerSource.USER_DISPATCH,
            title = title,
            modelTier = ModelTier.BALANCED,
            resolvedModelId = null,
            grantedPacks = grantedPacks,
            presentationMode = TaskPresentationMode.INTERNAL_REPORT,
            status = TaskSessionStatus.RUNNING,
            createdAtMs = now,
            updatedAtMs = now,
        )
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

    private class FakeTaskArtifactDao : TaskArtifactDao {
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
            flow.map { list ->
                list.take(limit).map {
                    TaskArtifactMetaRow(
                        id = it.id,
                        taskConversationId = it.taskConversationId,
                        type = it.type,
                        title = it.title,
                        description = it.description,
                        uriOrPath = it.uriOrPath,
                        mimeType = it.mimeType,
                        createdAtMs = it.createdAtMs,
                    )
                }
            }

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

    @Test
    fun `memory tools never edit delete or recall another library by ID`() = runBlocking {
        val repo = MemoryRepository(FakeMemoryDao())
        val local = Assistant(useGlobalMemory = false)
        val shared = local.copy(useGlobalMemory = true)
        val own = repo.addMemory(local.id.toString(), "local note", pinned = true)
        val other = repo.addMemory(Uuid.random().toString(), "other note")
        val global = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "shared note")
        val version = repo.currentVersion()
        suspend fun mutate(assistant: Assistant, action: String, id: Int) {
            val tool = buildAssistantMemoryTools(Json, assistant, repo, isTaskWorker = false).single()
            tool.execute(buildJsonObject {
                put("action", action)
                put("id", id)
                put("content", "edited")
            })
        }
        for ((assistant, id) in listOf(local to other.id, local to global.id, shared to own.id)) {
            for (action in listOf("edit", "delete")) {
                val error = runCatching { mutate(assistant, action, id) }.exceptionOrNull()
                assertEquals("Memory record #$id not found", error?.message)
            }
        }
        assertEquals(version, repo.currentVersion())
        assertEquals(listOf(global), repo.getGlobalMemories())
        assertEquals(listOf(own), repo.getMemoriesOfAssistant(local.id.toString()))
        val recall = buildAssistantMemoryTools(Json, local, repo, isTaskWorker = true).single()
        assertEquals("memory_recall", recall.name)
        val text = (recall.execute(buildJsonObject {}).single() as UIMessagePart.Text).text
        assertTrue(text.contains("local note"))
        assertFalse(text.contains("shared note") || text.contains("other note"))
        assertTrue(buildAssistantMemoryTools(Json, local.copy(enableMemory = false), repo, true).isEmpty())

        mutate(local, "edit", own.id)
        val edited = repo.getMemoriesOfAssistant(local.id.toString()).single()
        assertEquals("edited", edited.content)
        assertTrue(edited.pinned)
        mutate(local, "delete", own.id)
        assertTrue(repo.getMemoriesOfAssistant(local.id.toString()).isEmpty())
        assertEquals(listOf(global), repo.getGlobalMemories())
    }

    private class FakeScheduledJobDao(initial: List<ScheduledJobEntity>) : ScheduledJobDao {
        private val rows = ConcurrentHashMap<String, ScheduledJobEntity>().apply {
            initial.forEach { put(it.id, it) }
        }
        private val flow = MutableStateFlow(rows.values.sortedByDescending { it.createdAtMs })
        private fun publish() {
            flow.value = rows.values.sortedByDescending { it.createdAtMs }
        }

        override suspend fun getAll(): List<ScheduledJobEntity> =
            rows.values.sortedByDescending { it.createdAtMs }

        override fun observeAll(): Flow<List<ScheduledJobEntity>> = flow

        override suspend fun getById(id: String): ScheduledJobEntity? = rows[id]

        override suspend fun getEnabled(): List<ScheduledJobEntity> =
            rows.values.filter { it.enabled }.sortedByDescending { it.createdAtMs }

        override suspend fun upsert(job: ScheduledJobEntity) {
            rows[job.id] = job
            publish()
        }

        override suspend fun update(job: ScheduledJobEntity) {
            rows[job.id] = job
            publish()
        }

        override suspend fun deleteById(id: String) {
            rows.remove(id)
            publish()
        }

        override suspend fun listFiltered(tag: String?, mode: String?, enabledOrNull: Boolean?): List<ScheduledJobEntity> =
            getAll().filter { job ->
                (tag == null || job.tags?.split(',')?.contains(tag) == true) &&
                    (mode == null || job.mode == mode) &&
                    (enabledOrNull == null || job.enabled == enabledOrNull)
            }
    }

    private class FakeMemoryDao : MemoryDAO {
        private val idGen = AtomicInteger(0)
        private val rows = ConcurrentHashMap<Int, MemoryEntity>()
        private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())

        private fun publish() {
            flow.value = rows.values.sortedBy { it.id }
        }

        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            flow.map { list -> list.filter { it.assistantId == assistantId } }

        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.values.filter { it.assistantId == assistantId }.sortedBy { it.id }


        override suspend fun getAllMemories(): List<MemoryEntity> =
            rows.values.sortedBy { it.id }

        override suspend fun getMemoryById(id: Int): MemoryEntity? = rows[id]

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val id = if (memory.id > 0) memory.id else idGen.incrementAndGet()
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
