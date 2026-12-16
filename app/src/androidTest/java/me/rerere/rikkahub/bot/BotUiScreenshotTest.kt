package me.rerere.rikkahub.bot

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * Real Android 34 Emulator E2E screenshot verification for RikkaHub Bot Architecture.
 *
 * Launches the REAL [RouteActivity] backed by real Room + DataStore + Koin DI seeded with
 * realistic Bot state, drives navigation through genuine Compose UI interactions, and exports
 * 10 real device PNG screenshots via MediaStore into `/sdcard/Pictures/RikkaHubBotEmu/` so
 * GitHub Actions can upload them for human and visual inspection.
 */
@RunWith(AndroidJUnit4::class)
class BotUiScreenshotTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var screenshotDir: File
    private var scenario: ActivityScenario<RouteActivity>? = null

    private val completedTaskId = Uuid.parse("11111111-2222-3333-4444-555555555501")
    private val awaitingTaskId = Uuid.parse("11111111-2222-3333-4444-555555555502")
    private val runningTaskId = Uuid.parse("11111111-2222-3333-4444-555555555503")
    private val scratchpadId = Uuid.parse("11111111-2222-3333-4444-555555555504")

    @Before
    fun setUp() {
        val targetCtx = InstrumentationRegistry.getInstrumentation().targetContext
        screenshotDir = File(targetCtx.getExternalFilesDir(null), "bot_screenshots").apply {
            mkdirs()
            listFiles()?.forEach { it.delete() }
        }
        seedRealisticBotData()
    }

    @After
    fun tearDown() {
        runCatching { scenario?.close() }
        scenario = null
    }

    private fun seedRealisticBotData() = runBlocking {
        val koin = GlobalContext.get()
        val settingsStore = koin.get<SettingsStore>()
        val conversationRepo = koin.get<ConversationRepository>()
        val taskSessionRepo = koin.get<TaskSessionRepository>()
        val taskArtifactRepo = koin.get<TaskArtifactRepository>()
        val memoryRepo = koin.get<MemoryRepository>()
        val workspaceRepo = koin.get<WorkspaceRepository>()

        val mainModel = Model(
            id = Uuid.parse("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeee01"),
            modelId = "claude-sonnet-4",
            displayName = "Claude Sonnet 4",
            type = ModelType.CHAT,
        )
        val fastModel = Model(
            id = Uuid.parse("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeee02"),
            modelId = "gemini-2.5-flash",
            displayName = "Gemini 2.5 Flash",
            type = ModelType.CHAT,
        )
        val deepModel = Model(
            id = Uuid.parse("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeee03"),
            modelId = "o3-pro",
            displayName = "OpenAI o3-pro",
            type = ModelType.CHAT,
        )
        val provider = ProviderSetting.OpenAI(
            name = "Demo Gateway",
            enabled = true,
            apiKey = "sk-emu-demo",
            baseUrl = "https://api.openai.com/v1",
            models = listOf(mainModel, fastModel, deepModel),
        )

        val ws = workspaceRepo.listFlow().first().firstOrNull() ?: workspaceRepo.create("Bot Workspace")
        val wsUuid = runCatching { Uuid.parse(ws.id) }.getOrNull()

        settingsStore.update { cur ->
            val updatedAssistants = cur.assistants.map { asst ->
                if (asst.id == DEFAULT_ASSISTANT_ID) {
                    asst.copy(
                        chatModelId = mainModel.id,
                        workspaceId = wsUuid ?: asst.workspaceId,
                        enableMemory = true,
                        useGlobalMemory = true,
                        enableRecentChatsReference = true,
                    )
                } else {
                    asst
                }
            }
            cur.copy(
                botModeMigrated = true,
                prootSetupCompleted = true,
                botName = "Rikka",
                botSoulPrompt = "回复先给结论，再用简短要点补充步骤与依据；复杂任务优先交给隔离的后台任务执行。",
                assistantId = DEFAULT_ASSISTANT_ID,
                providers = listOf(provider),
                chatModelId = mainModel.id,
                fastModelId = fastModel.id,
                deepModelId = deepModel.id,
                enabledCapabilityPacks = setOf(
                    CapabilityPack.WORKSPACE,
                    CapabilityPack.BROWSER_INTERACT,
                    CapabilityPack.PHONE_DAILY,
                ),
                assistants = updatedAssistants,
                displaySetting = cur.displaySetting.copy(userNickname = "DDwsgood"),
            )
        }

        // Seed 4-category long-term memories
        memoryRepo.deleteMemoriesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID)
        memoryRepo.addMemory(
            assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
            content = "回复保持简洁中文，结论前置；涉及权限提升时默认选择仅本次授权。",
            category = MemoryCategory.PREFERENCES.wire,
            pinned = true,
        )
        memoryRepo.addMemory(
            assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
            content = "当前主攻项目：rikkahub-bot 单主脑 + 隔离任务会话重构。",
            category = MemoryCategory.PROJECTS.wire,
            pinned = true,
        )
        memoryRepo.addMemory(
            assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
            content = "每天 08:30 静默巡检仓库依赖更新，仅发现高危漏洞时发送简报。",
            category = MemoryCategory.ROUTINES.wire,
            pinned = false,
        )
        memoryRepo.addMemory(
            assistantId = MemoryRepository.GLOBAL_MEMORY_ID,
            content = "微压缩保留原始工具结果在本地 Room，通过 conversation_history 按记录 ID 回查。",
            category = MemoryCategory.DECISIONS.wire,
            pinned = false,
        )

        val now = System.currentTimeMillis()

        // Seed rich TaskArtifact referenced by Main Bot & Task Detail
        val kpiHtml = """
            <div style="font-family:sans-serif;padding:12px;border-radius:12px;background:#f4f7ff;color:#1b2430;">
              <div style="font-weight:700;font-size:15px;margin-bottom:8px;">Q4 业务核心指标概览</div>
              <div style="display:flex;gap:8px;">
                <div style="flex:1;background:#fff;padding:8px;border-radius:8px;">
                  <div style="font-size:11px;color:#64748b;">活跃用户</div>
                  <div style="font-size:18px;font-weight:700;color:#2563eb;">48.2K</div>
                </div>
                <div style="flex:1;background:#fff;padding:8px;border-radius:8px;">
                  <div style="font-size:11px;color:#64748b;">转化率</div>
                  <div style="font-size:18px;font-weight:700;color:#16a34a;">+14.6%</div>
                </div>
              </div>
            </div>
        """.trimIndent()
        taskArtifactRepo.saveAll(
            listOf(
                TaskArtifact(
                    id = "art_q4_kpi",
                    taskConversationId = completedTaskId,
                    type = ArtifactType.RIKKA_UI,
                    title = "Q4 核心营收指标卡",
                    description = "来自后台数据分析任务的结构化交互指标卡片",
                    content = kpiHtml,
                    mimeType = "text/html",
                    createdAtMs = now - 180_000L,
                ),
                TaskArtifact(
                    id = "art_audit_md",
                    taskConversationId = completedTaskId,
                    type = ArtifactType.TEXT,
                    title = "季度巡检结论摘要",
                    description = "已验证 14 项核心指标，无 P0 告警",
                    content = "1. 营收同比增长 18.4%\n2. 留存稳定在 72.1%\n3. 建议优先推进自动化报表导出",
                    mimeType = "text/markdown",
                    createdAtMs = now - 160_000L,
                ),
            ),
        )

        // Seed Main Bot Conversation + Compaction
        val mainNodes = listOf(
            MessageNode.of(UIMessage.user("帮我分析 Q4 营收与用户留存数据，顺便把后台报表导出一下。")),
            MessageNode.of(
                UIMessage.assistant(
                    "已为你拆分为两项后台任务并行处理：\n" +
                        "1. **分析 Q4 营收与增长趋势** 已完成，关键指标如下：\n\n" +
                        "<artifact id=\"art_q4_kpi\" />\n\n" +
                        "2. **导出季度运营报表** 正在等待你确认浏览器交互授权，点击顶部任务条即可一键处理。"
                )
            ),
        )
        upsertConversation(
            repo = conversationRepo,
            conv = Conversation(
                id = MAIN_BOT_CONVERSATION_ID,
                assistantId = DEFAULT_ASSISTANT_ID,
                title = "Rikka",
                messageNodes = mainNodes,
                isPinned = true,
                createAt = Instant.ofEpochMilli(now - 300_000L),
                updateAt = Instant.ofEpochMilli(now - 10_000L),
            ),
        )
        conversationRepo.upsertCompaction(
            ConversationCompaction(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                summary = "## 当前协作摘要\n- 已完成 Q4 营收数据汇总与指标卡片生成\n- 正在推进季度报表导出与依赖安全巡检",
                tailStartNodeId = mainNodes[1].id,
                sourceEndNodeId = mainNodes[0].id,
                summaryModelId = fastModel.id,
                isAuto = true,
                sourceTokenEstimate = 6_400,
                createdAt = Instant.ofEpochMilli(now - 120_000L),
            ),
        )

        // Seed Completed Task Conversation (with reasoning + tool + answer)
        val taskNodes = listOf(
            MessageNode.of(UIMessage.user("请分析 /workspace/q4_metrics.csv，生成关键指标卡片与文字结论，并调用 task_report 汇报。")),
            MessageNode.of(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning("先检查工作区中的 CSV 字段结构，再计算环比增速并输出精炼的 Rikka UI 指标卡。"),
                        UIMessagePart.Tool(
                            toolCallId = "tc_emu_1",
                            toolName = "workspace_shell",
                            input = """{"command":"python3 analyze_q4.py --input /workspace/q4_metrics.csv"}""",
                            output = listOf(UIMessagePart.Text("rows=1240, active_users=48200, conv_delta=+14.6%, status=ok")),
                        ),
                        UIMessagePart.Text("已完成 Q4 数据聚合：活跃用户 48.2K，转化率提升 14.6%，指标卡片 `art_q4_kpi` 已通过 task_report 回传主会话。"),
                    ),
                ),
            ),
        )
        upsertConversation(
            repo = conversationRepo,
            conv = Conversation(
                id = completedTaskId,
                assistantId = DEFAULT_ASSISTANT_ID,
                title = "分析 Q4 营收与增长趋势",
                messageNodes = taskNodes,
                createAt = Instant.ofEpochMilli(now - 240_000L),
                updateAt = Instant.ofEpochMilli(now - 160_000L),
            ),
        )
        upsertConversation(
            repo = conversationRepo,
            conv = Conversation(
                id = awaitingTaskId,
                assistantId = DEFAULT_ASSISTANT_ID,
                title = "导出季度运营报表",
                messageNodes = listOf(
                    MessageNode.of(UIMessage.user("打开运营后台并点击导出 CSV 报表")),
                ),
                createAt = Instant.ofEpochMilli(now - 90_000L),
                updateAt = Instant.ofEpochMilli(now - 20_000L),
            ),
        )
        upsertConversation(
            repo = conversationRepo,
            conv = Conversation(
                id = runningTaskId,
                assistantId = DEFAULT_ASSISTANT_ID,
                title = "自动巡检仓库依赖安全",
                messageNodes = listOf(
                    MessageNode.of(UIMessage.user("检查 Gradle 与 pnpm 依赖是否存在已知安全公告")),
                ),
                createAt = Instant.ofEpochMilli(now - 60_000L),
                updateAt = Instant.ofEpochMilli(now - 5_000L),
            ),
        )
        upsertConversation(
            repo = conversationRepo,
            conv = Conversation(
                id = scratchpadId,
                assistantId = DEFAULT_ASSISTANT_ID,
                title = "临时翻译校对草稿",
                messageNodes = listOf(MessageNode.of(UIMessage.user("帮我润色这段英文邮件"))),
                createAt = Instant.ofEpochMilli(now - 400_000L),
                updateAt = Instant.ofEpochMilli(now - 390_000L),
            ),
        )

        // Seed TaskSessions
        taskSessionRepo.upsert(
            TaskSession(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                parentConversationId = null,
                agentRunId = null,
                sessionKind = SessionKind.MAIN_BOT,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = "Rikka",
                modelTier = ModelTier.BALANCED,
                resolvedModelId = mainModel.id,
                grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.BROWSER_INTERACT, CapabilityPack.PHONE_DAILY),
                presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                status = TaskSessionStatus.RUNNING,
                createdAtMs = now - 300_000L,
                updatedAtMs = now - 10_000L,
            ),
        )
        taskSessionRepo.upsert(
            TaskSession(
                conversationId = awaitingTaskId,
                parentConversationId = MAIN_BOT_CONVERSATION_ID,
                agentRunId = "run_emu_await",
                sessionKind = SessionKind.TASK,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = "导出季度运营报表",
                modelTier = ModelTier.BALANCED,
                resolvedModelId = mainModel.id,
                grantedPacks = setOf(CapabilityPack.WORKSPACE),
                presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                status = TaskSessionStatus.AWAITING_APPROVAL,
                pendingEscalation = PendingTaskEscalation(
                    id = "esc_emu_cap_1",
                    kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
                    question = "任务需要点击后台“导出 CSV”按钮，请求临时启用「浏览器深度交互」能力。",
                    blockingReason = "仅限当前运营后台页面执行导出点击，不读取 Cookie。",
                    requestedPack = CapabilityPack.BROWSER_INTERACT,
                    targetScope = "https://ops.example.internal/reports",
                    canParentAnswer = false,
                    createdAtMs = now - 20_000L,
                ),
                summary = "等待能力授权：浏览器深度交互",
                tripCount = 3,
                maxTrips = 15,
                tokensIn = 4_200,
                tokensOut = 890,
                createdAtMs = now - 90_000L,
                updatedAtMs = now - 20_000L,
            ),
        )
        taskSessionRepo.upsert(
            TaskSession(
                conversationId = runningTaskId,
                parentConversationId = MAIN_BOT_CONVERSATION_ID,
                agentRunId = "run_emu_running",
                sessionKind = SessionKind.TASK,
                triggerSource = TaskTriggerSource.CRON,
                title = "自动巡检仓库依赖安全",
                modelTier = ModelTier.FAST,
                resolvedModelId = fastModel.id,
                grantedPacks = setOf(CapabilityPack.WORKSPACE),
                presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                status = TaskSessionStatus.RUNNING,
                summary = "正在扫描 gradle/libs.versions.toml 与 web-ui/package.json...",
                tripCount = 4,
                maxTrips = 12,
                tokensIn = 3_150,
                tokensOut = 640,
                createdAtMs = now - 60_000L,
                updatedAtMs = now - 5_000L,
            ),
        )
        taskSessionRepo.upsert(
            TaskSession(
                conversationId = completedTaskId,
                parentConversationId = MAIN_BOT_CONVERSATION_ID,
                agentRunId = "run_emu_done",
                sessionKind = SessionKind.TASK,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = "分析 Q4 营收与增长趋势",
                modelTier = ModelTier.DEEP,
                resolvedModelId = deepModel.id,
                grantedPacks = setOf(CapabilityPack.WORKSPACE),
                presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                status = TaskSessionStatus.SUCCEEDED,
                summary = "已完成 Q4 营收与留存分析（活跃用户 48.2K，转化率 +14.6%），输出 2 项产物。",
                tripCount = 6,
                maxTrips = 15,
                tokensIn = 9_840,
                tokensOut = 2_110,
                createdAtMs = now - 240_000L,
                updatedAtMs = now - 160_000L,
                finishedAtMs = now - 160_000L,
            ),
        )
        taskSessionRepo.upsert(
            TaskSession(
                conversationId = scratchpadId,
                parentConversationId = MAIN_BOT_CONVERSATION_ID,
                agentRunId = null,
                sessionKind = SessionKind.SCRATCHPAD,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = "临时翻译校对草稿",
                modelTier = ModelTier.BALANCED,
                resolvedModelId = mainModel.id,
                grantedPacks = emptySet(),
                presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                status = TaskSessionStatus.RUNNING,
                createdAtMs = now - 400_000L,
                updatedAtMs = now - 390_000L,
            ),
        )
    }

    private suspend fun upsertConversation(repo: ConversationRepository, conv: Conversation) {
        if (repo.existsConversationById(conv.id)) {
            repo.updateConversation(conv)
        } else {
            repo.insertConversation(conv)
        }
    }

    @Test
    fun captureAllRealBotScreensOnAndroidEmulator() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        scenario = ActivityScenario.launch(RouteActivity::class.java)

        // Wait for Main Bot ChatPage + non-overlapping compact task strip to render
        waitForText("去处理", timeoutMs = 15_000L)
        SystemClock.sleep(1_200L)
        captureDeviceScreenshot("01_main_bot_home.png")

        // 2. Tap compact task strip ("去处理") -> expandable bottom sheet with escalation card
        composeRule.onNodeWithText("去处理", substring = true).performClick()
        waitForText("仅本次授权", timeoutMs = 8_000L)
        SystemClock.sleep(800L)
        captureDeviceScreenshot("02_task_escalation_sheet.png")

        // Dismiss escalation sheet
        injectBackKey()
        SystemClock.sleep(700L)

        // 3. Open Right-Swipe Bot Command Center Drawer
        composeRule.onNodeWithContentDescription(ctx.getString(R.string.menu)).performClick()
        waitForText("进行中", timeoutMs = 8_000L)
        SystemClock.sleep(800L)
        captureDeviceScreenshot("03_bot_command_drawer.png")

        // 4. Inside drawer, switch to "全部任务" and open completed TaskSessionDetailPage
        composeRule.onNodeWithText("全部任务").performClick()
        waitForText("分析 Q4 营收与增长趋势", timeoutMs = 8_000L)
        composeRule.onAllNodesWithText("分析 Q4 营收与增长趋势").onFirst().performClick()
        waitForText("流程时间线", timeoutMs = 10_000L)
        SystemClock.sleep(800L)
        captureDeviceScreenshot("04_task_detail_timeline.png")

        // 5. Switch to "完整对话" tab inside TaskSessionDetailPage
        composeRule.onNodeWithText("完整对话").performClick()
        waitForText("任务派发指令", timeoutMs = 8_000L)
        SystemClock.sleep(700L)
        captureDeviceScreenshot("05_task_detail_transcript.png")

        // Navigate back to Main Bot
        injectBackKey()
        waitForText("去处理", timeoutMs = 10_000L)
        SystemClock.sleep(600L)

        // 6. Open Main Session Inspector via overflow menu -> "对话上下文与笔记"
        composeRule.onNodeWithContentDescription(ctx.getString(R.string.accessibility_chat_options)).performClick()
        waitForText("对话上下文与笔记", timeoutMs = 8_000L)
        composeRule.onNodeWithText("对话上下文与笔记").performClick()
        waitForText("上下文容量与自动整理", timeoutMs = 8_000L)
        SystemClock.sleep(800L)
        captureDeviceScreenshot("06_main_session_inspector.png")

        // Dismiss inspector
        injectBackKey()
        SystemClock.sleep(700L)

        // 7. Open Workspace Hub Sheet via TopBar Folder icon
        composeRule.onNodeWithContentDescription(ctx.getString(R.string.chat_workspace_files_title)).performClick()
        waitForText("工作区中心", timeoutMs = 8_000L)
        SystemClock.sleep(900L)
        captureDeviceScreenshot("07_workspace_hub.png")

        // Dismiss workspace hub
        injectBackKey()
        SystemClock.sleep(700L)

        // 8. Navigate to 4-Group Bot Settings page via overflow menu
        composeRule.onNodeWithContentDescription(ctx.getString(R.string.accessibility_chat_options)).performClick()
        val settingsLabel = ctx.getString(R.string.settings)
        waitForText(settingsLabel, timeoutMs = 8_000L)
        composeRule.onNodeWithText(settingsLabel).performClick()
        waitForText("我的 Bot", timeoutMs = 10_000L)
        SystemClock.sleep(800L)
        captureDeviceScreenshot("08_settings_4group.png")

        // 9. Open "Bot 档案与我的资料" (verifies restored "我的资料" user avatar & nickname!)
        composeRule.onNodeWithText("Bot 档案与我的资料").performClick()
        waitForText("我的资料", timeoutMs = 10_000L)
        SystemClock.sleep(800L)
        captureDeviceScreenshot("09_settings_bot_profile.png")

        // Back to Settings -> open "能力包与系统权限"
        injectBackKey()
        waitForText("我的 Bot", timeoutMs = 8_000L)
        SystemClock.sleep(500L)
        runCatching {
            composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("能力包与系统权限"))
        }
        composeRule.onNodeWithText("能力包与系统权限").performClick()
        waitForText("公开网页只读基线", timeoutMs = 10_000L)
        SystemClock.sleep(800L)
        captureDeviceScreenshot("10_settings_capabilities.png")
    }

    private fun waitForText(text: String, timeoutMs: Long = 10_000L) {
        composeRule.waitUntil(timeoutMillis = timeoutMs) {
            runCatching {
                composeRule.onAllNodesWithText(text, substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
        }
        composeRule.onAllNodesWithText(text, substring = true).onFirst().assertIsDisplayed()
    }

    private fun injectBackKey() {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val now = SystemClock.uptimeMillis()
        uiAuto.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true)
        uiAuto.injectInputEvent(KeyEvent(now, now + 40, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true)
    }

    private fun captureDeviceScreenshot(fileName: String) {
        val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        assertNotNull("UiAutomation.takeScreenshot() returned null for $fileName", bmp)
        val out = File(screenshotDir, fileName)
        FileOutputStream(out).use { fos ->
            bmp!!.compress(Bitmap.CompressFormat.PNG, 95, fos)
        }
        bmp!!.recycle()
        assertTrue("Screenshot $fileName was empty", out.exists() && out.length() > 4_000L)
        exportToPublicPictures(fileName, out.readBytes())
    }

    private fun exportToPublicPictures(fileName: String, pngBytes: ByteArray) {
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_PICTURES}/RikkaHubBotEmu",
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        assertNotNull("MediaStore.insert returned null for $fileName", uri)
        resolver.openOutputStream(uri!!)?.use { os ->
            os.write(pngBytes)
            os.flush()
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }
}
