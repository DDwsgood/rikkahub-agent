package me.rerere.rikkahub.ui.pages.bot

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.browser.ChatBrowserCornerFab
import me.rerere.rikkahub.browser.ChatBrowserViewerDialog
import me.rerere.rikkahub.data.ai.MicroCompact
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionEngine
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.message.tools.toolDisplayName
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.RichMarkdownContent
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject
import java.util.Locale
import kotlin.uuid.Uuid

/**
 * Full-screen detail inspector and live controller for an isolated Task Session:
 * - Metadata & live telemetry header
 * - Inline pinned [ActionEscalationCard] when awaiting clarification or capability approval
 * - 3-way segmented tabs: Timeline | Full Transcript | Artifacts
 * - Bottom steer / resume bar + floating browser takeover FAB when the task owns live WebView tabs
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskSessionDetailPage(conversationId: Uuid) {
    val taskSessionRepo = koinInject<TaskSessionRepository>()
    val taskArtifactRepo = koinInject<TaskArtifactRepository>()
    val escalationCoordinator = koinInject<TaskEscalationCoordinator>()
    val taskSessionEngine = koinInject<TaskSessionEngine>()
    val chatService = koinInject<ChatService>()
    val conversationRepo = koinInject<ConversationRepository>()
    val settingsStore = koinInject<SettingsStore>()

    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()

    DisposableEffect(conversationId) {
        chatService.addConversationReference(conversationId)
        onDispose {
            chatService.removeConversationReference(conversationId)
        }
    }
    LaunchedEffect(conversationId) {
        chatService.initializeConversation(conversationId, updateGlobalAssistant = false)
    }

    val taskSession by taskSessionRepo.observeById(conversationId)
        .collectAsStateWithLifecycle(initialValue = null)
    val conversation by chatService.getConversationFlow(conversationId).collectAsStateWithLifecycle()
    val processingStatus by chatService.getProcessingStatusFlow(conversationId).collectAsStateWithLifecycle()
    val artifacts by taskArtifactRepo.observeForTask(conversationId)
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val pendingEscalations by escalationCoordinator.pendingEscalations.collectAsStateWithLifecycle()
    val browserSessionState by BrowserController.sessionUiStateFlow().collectAsStateWithLifecycle()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()

    // Ensure metadata title fallback if Room conversation exists before TaskSession row.
    var fallbackTitle by remember(conversationId) { mutableStateOf("") }
    LaunchedEffect(conversationId) {
        if (taskSession == null && conversation.title.isBlank()) {
            fallbackTitle = runCatching {
                conversationRepo.getConversationById(conversationId)?.title.orEmpty()
            }.getOrDefault("")
        }
    }

    val effectiveTitle = taskSession?.title?.ifBlank { null }
        ?: conversation.title.ifBlank { null }
        ?: fallbackTitle.ifBlank { null }
        ?: "任务 #${conversationId.toString().take(8)}"

    val isActive = taskSession?.status?.isActive == true
    val activeEscalation = pendingEscalations[conversationId]
        ?: taskSession?.pendingEscalation?.takeIf { taskSession?.status?.isAwaiting == true }

    var selectedTab by rememberSaveable(conversationId.toString()) { mutableIntStateOf(0) }
    var inputText by rememberSaveable(conversationId.toString()) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var showBrowserViewer by remember { mutableStateOf(false) }
    var previewImageUrl by remember { mutableStateOf<String?>(null) }

    val listState = rememberLazyListState()
    val showBrowserFab = browserSessionState.isVisibleForConversation(conversationId.toString())
    val messages = conversation.currentMessages
    val isInteractiveSession = remember(taskSession?.triggerSource, messages.size) {
        when (taskSession?.triggerSource) {
            TaskTriggerSource.WORKFLOW -> false
            TaskTriggerSource.CRON -> messages.isNotEmpty()
            else -> true
        }
    }
    val showJumpToBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 4 && lastVisible < total - 2
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { BackButton() },
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = effectiveTitle,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        taskSession?.let { session ->
                            val statusColor = taskStatusColor(session.status)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (session.status == TaskSessionStatus.RUNNING ||
                                    session.status == TaskSessionStatus.QUEUED
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(11.dp),
                                        strokeWidth = 1.8.dp,
                                        color = statusColor,
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(statusColor),
                                    )
                                }
                                Text(
                                    text = buildString {
                                        append(session.status.displayLabel())
                                        if (!processingStatus.isNullOrBlank() && session.status.isActive) {
                                            append(" · ")
                                            append(processingStatus)
                                        }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                },
                actions = {
                    if (isActive) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    taskSessionEngine.cancelTask(conversationId)
                                    toaster.show("已停止任务", type = ToastType.Warning)
                                }
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.StopCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("停止", color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
                colors = CustomColors.topBarColors,
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                shadowElevation = 4.dp,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                if (!isInteractiveSession) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "此记录由自动化规则直接执行，不支持在此页直接对话追问。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = inputText,
                            onValueChange = { inputText = it },
                            modifier = Modifier.weight(1f),
                            maxLines = 4,
                            shape = RoundedCornerShape(18.dp),
                            placeholder = {
                                Text(
                                    text = if (isActive) {
                                        "向运行中的任务发送纠偏指令..."
                                    } else {
                                        "继续追问或补充指示..."
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                        FilledIconButton(
                            onClick = {
                                val trimmed = inputText.trim()
                                if (trimmed.isNotEmpty() && !submitting) {
                                    submitting = true
                                    scope.launch {
                                        try {
                                            val ok = if (isActive) {
                                                taskSessionEngine.steerTask(conversationId, trimmed)
                                            } else {
                                                taskSessionEngine.resumeTask(conversationId, trimmed)
                                            }
                                            if (ok) {
                                                inputText = ""
                                                toaster.show(
                                                    if (isActive) "已注入纠偏指令" else "已继续该任务",
                                                    type = ToastType.Success,
                                                )
                                            } else {
                                                toaster.show("当前任务无法接收指令，输入内容已保留", type = ToastType.Warning)
                                            }
                                        } catch (e: Throwable) {
                                            toaster.show(e.message ?: "发送失败，输入内容已保留", type = ToastType.Error)
                                        } finally {
                                            submitting = false
                                        }
                                    }
                                }
                            },
                            enabled = inputText.isNotBlank() && !submitting,
                        ) {
                            Icon(
                                imageVector = HugeIcons.ArrowUp02,
                                contentDescription = "发送",
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                taskSession?.let { session ->
                    item(key = "metadata_header") {
                        TaskMetadataHeaderCard(
                            session = session,
                            settings = settings,
                        )
                    }
                }

                if (activeEscalation != null) {
                    item(key = "pinned_escalation") {
                        ActionEscalationCard(
                            taskId = conversationId,
                            taskTitle = effectiveTitle,
                            escalation = activeEscalation,
                            onResolveClarification = { answer ->
                                val cleaned = answer.trim()
                                if (cleaned.isNotEmpty()) {
                                    scope.launch {
                                        val resolved = escalationCoordinator.resolveAnswer(
                                            taskConversationId = conversationId,
                                            answer = cleaned,
                                            answeredByParent = false,
                                            expectedEscalationId = activeEscalation.id,
                                        )
                                        if (!resolved) {
                                            runCatching {
                                                taskSessionRepo.setPendingEscalation(
                                                    conversationId = conversationId,
                                                    status = TaskSessionStatus.RUNNING,
                                                    escalation = null,
                                                )
                                                taskSessionEngine.steerTask(conversationId, cleaned)
                                            }
                                        }
                                        toaster.show("已发送回复", type = ToastType.Success)
                                    }
                                }
                            },
                            onResolveCapability = { approved, grantGlobally ->
                                scope.launch {
                                    val resolved = escalationCoordinator.resolveCapability(
                                        taskConversationId = conversationId,
                                        approved = approved,
                                        grantGlobally = grantGlobally,
                                    )
                                    if (!resolved) {
                                        val pack = activeEscalation.requestedPack
                                        runCatching {
                                            if (approved && pack != null) {
                                                if (grantGlobally) {
                                                    settingsStore.update { cur ->
                                                        cur.copy(
                                                            enabledCapabilityPacks = cur.enabledCapabilityPacks + pack,
                                                        )
                                                    }
                                                }
                                                val updated = (taskSession?.grantedPacks.orEmpty()) + pack
                                                taskSessionRepo.updateGrantedPacks(conversationId, updated)
                                                taskSessionRepo.setPendingEscalation(
                                                    conversationId = conversationId,
                                                    status = TaskSessionStatus.RUNNING,
                                                    escalation = null,
                                                )
                                                taskSessionEngine.steerTask(
                                                    conversationId,
                                                    "Capability pack '${pack.wire}' has been granted. Continue.",
                                                )
                                            } else {
                                                taskSessionRepo.setPendingEscalation(
                                                    conversationId = conversationId,
                                                    status = TaskSessionStatus.CANCELLED,
                                                    escalation = null,
                                                )
                                            }
                                        }
                                    }
                                    toaster.show(
                                        when {
                                            !approved -> "已拒绝能力授权"
                                            grantGlobally -> "已全局开启能力包"
                                            else -> "已仅本次授权"
                                        },
                                        type = if (approved) ToastType.Success else ToastType.Warning,
                                    )
                                }
                            },
                            onResolveToolApproval = { approved, approvalScope ->
                                val toolCallId = activeEscalation.toolCallId
                                if (!toolCallId.isNullOrBlank()) {
                                    chatService.handleToolApproval(
                                        conversationId = conversationId,
                                        toolCallId = toolCallId,
                                        approved = approved,
                                        reason = if (approved) "" else "用户拒绝执行工具",
                                        scope = approvalScope,
                                        toolName = activeEscalation.toolName,
                                    )
                                    toaster.show(
                                        if (approved) "已允许执行 ${activeEscalation.toolName.orEmpty()}" else "已拒绝执行工具",
                                        type = if (approved) ToastType.Success else ToastType.Warning,
                                    )
                                }
                            },
                            onTakeoverBrowser = if (activeEscalation.requestedPack == CapabilityPack.BROWSER_INTERACT) {
                                {
                                    if (showBrowserFab) {
                                        showBrowserViewer = true
                                    } else {
                                        toaster.show("当前任务尚未打开浏览器会话", type = ToastType.Warning)
                                    }
                                }
                            } else {
                                null
                            },
                            onOpenCapabilitiesSettings = {
                                navController.navigate(Screen.SettingCapabilities)
                            },
                        )
                    }
                }

                item(key = "segmented_tabs") {
                    val tabTitles = listOf("流程时间线", "完整对话", "产物 (${artifacts.size})")
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        tabTitles.forEachIndexed { index, label ->
                            SegmentedButton(
                                selected = selectedTab == index,
                                onClick = { selectedTab = index },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = tabTitles.size,
                                ),
                            ) {
                                Text(
                                    text = label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                when (selectedTab) {
                    0 -> {
                        if (messages.isEmpty()) {
                            item(key = "empty_timeline") {
                                EmptyTaskTabHint("任务刚刚启动，尚无执行步骤记录")
                            }
                        } else {
                            itemsIndexed(
                                items = messages,
                                key = { idx, msg -> "tl_${msg.id}_$idx" },
                            ) { idx, msg ->
                                TimelineStepCard(stepNumber = idx + 1, message = msg)
                            }
                        }
                        val finalSummary = taskSession?.summary?.takeIf {
                            it.isNotBlank() && taskSession?.status?.isTerminal == true
                        }
                        if (finalSummary != null) {
                            item(key = "final_summary_card") {
                                TaskFinalSummaryCard(summary = finalSummary)
                            }
                        }
                    }

                    1 -> {
                        if (messages.isEmpty()) {
                            item(key = "empty_transcript") {
                                EmptyTaskTabHint("暂无对话内容")
                            }
                        } else {
                            itemsIndexed(
                                items = messages,
                                key = { _, msg -> "tr_${msg.id}" },
                            ) { idx, msg ->
                                TranscriptMessageBubble(
                                    message = msg,
                                    isInitialDispatchBrief = idx == 0 && msg.role == MessageRole.USER,
                                    onToolApproval = { toolCallId, approved, approvalScope, toolName ->
                                        chatService.handleToolApproval(
                                            conversationId = conversationId,
                                            toolCallId = toolCallId,
                                            approved = approved,
                                            reason = if (approved) "" else "用户拒绝执行工具",
                                            scope = approvalScope,
                                            toolName = toolName,
                                        )
                                    },
                                    onPreviewImage = { url -> previewImageUrl = url },
                                )
                            }
                        }
                    }

                    2 -> {
                        if (artifacts.isEmpty()) {
                            item(key = "empty_artifacts") {
                                EmptyTaskTabHint("此任务尚未产生可预览的产物文件或卡片")
                            }
                        } else {
                            items(
                                items = artifacts,
                                key = { artifact -> "art_${artifact.id}" },
                            ) { artifact ->
                                TaskArtifactPreviewItem(artifact = artifact)
                            }
                        }
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(Modifier.height(64.dp))
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.End,
            ) {
                if (showJumpToBottom) {
                    SmallFloatingActionButton(
                        onClick = {
                            scope.launch {
                                val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                listState.animateScrollToItem(target)
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowDown01,
                            contentDescription = "跳到最新",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                ChatBrowserCornerFab(
                    visible = showBrowserFab,
                    tabCount = browserSessionState.tabs.size,
                    onClick = { showBrowserViewer = true },
                )
            }
        }
    }

    if (showBrowserViewer) {
        ChatBrowserViewerDialog(
            conversationId = conversationId.toString(),
            onDismiss = { showBrowserViewer = false },
        )
    }

    previewImageUrl?.let { imgUrl ->
        ImagePreviewDialog(
            images = listOf(imgUrl),
            onDismissRequest = { previewImageUrl = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskMetadataHeaderCard(
    session: TaskSession,
    settings: Settings,
) {
    var nowMs by remember(session.conversationId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(session.conversationId, session.status) {
        if (session.status.isActive) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }
    val durationMs = ((session.finishedAtMs ?: nowMs) - session.createdAtMs).coerceAtLeast(0L)
    val resolvedModelName = remember(settings, session.resolvedModelId) {
        settings.findModelById(session.resolvedModelId)
            ?.let { it.displayName.ifBlank { it.modelId } }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = session.triggerSource.displayLabel(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                ModelTierBadge(tier = session.modelTier)
                if (!resolvedModelName.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    ) {
                        Text(
                            text = resolvedModelName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            if (session.grantedPacks.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    session.grantedPacks.forEach { pack ->
                        CapabilityPackPill(pack = pack)
                    }
                }
            } else {
                Text(
                    text = "能力边界：仅基础网页只读",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!session.workspaceCwd.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Folder01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = session.workspaceCwd,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "步数 ${session.tripCount}/${session.maxTrips}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Token ↑${formatTokenCount(session.tokensIn)} / ↓${formatTokenCount(session.tokensOut)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "耗时 ${formatDurationMs(durationMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TimelineStepCard(
    stepNumber: Int,
    message: UIMessage,
) {
    val isUser = message.role == MessageRole.USER
    val textContent = remember(message.parts) {
        message.parts.filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
            .trim()
    }
    val reasonings = remember(message.parts) {
        message.parts.filterIsInstance<UIMessagePart.Reasoning>()
            .filter { it.reasoning.isNotBlank() }
    }
    val tools = remember(message.parts) {
        message.parts.filterIsInstance<UIMessagePart.Tool>()
    }
    val serverTools = remember(message.parts) {
        message.parts.filterIsInstance<UIMessagePart.ServerTool>()
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = if (isUser) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                    ) {
                        Text(
                            text = stepNumber.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (isUser) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = when {
                            isUser && stepNumber == 1 -> "任务指令"
                            isUser -> "用户追问 / 纠偏"
                            tools.isNotEmpty() || serverTools.isNotEmpty() -> "工具执行步骤"
                            else -> "助手推理与回复"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = formatMessageTime(message),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            reasonings.forEach { reasoning ->
                ExpandableReasoningPill(reasoningText = reasoning.reasoning)
            }

            tools.forEach { tool ->
                ExpandableToolCallPill(tool = tool)
            }

            serverTools.forEach { serverTool ->
                ExpandableServerToolPill(tool = serverTool)
            }

            if (textContent.isNotBlank()) {
                if (isUser) {
                    Text(
                        text = textContent,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                } else {
                    RichMarkdownContent(
                        content = textContent,
                        loading = false,
                        allowMediaQueryNetwork = true,
                        onClickCitation = {},
                        renderMarkdown = { md ->
                            MarkdownBlock(
                                content = md,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TranscriptMessageBubble(
    message: UIMessage,
    isInitialDispatchBrief: Boolean = false,
    onToolApproval: ((toolCallId: String, approved: Boolean, scope: ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onPreviewImage: ((String) -> Unit)? = null,
) {
    val isUser = message.role == MessageRole.USER
    var briefExpanded by remember(message.id) { mutableStateOf(false) }

    val containerColor = if (isUser) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
    } else {
        MaterialTheme.colorScheme.surfaceBright
    }
    val contentColor = if (isUser) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(if (isUser) 0.92f else 1f),
            shape = RoundedCornerShape(16.dp),
            color = containerColor,
            border = if (!isUser) {
                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            } else {
                null
            },
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = when {
                            isInitialDispatchBrief -> "任务派发指令"
                            message.role == MessageRole.USER -> "用户"
                            message.role == MessageRole.ASSISTANT -> "任务助手"
                            message.role == MessageRole.SYSTEM -> "系统"
                            else -> "工具"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor.copy(alpha = 0.8f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        message.usage?.takeIf { it.totalTokens > 0 }?.let { usage ->
                            Text(
                                text = "${formatTokenCount(usage.totalTokens.toLong())} tok",
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor.copy(alpha = 0.65f),
                            )
                        }
                        Text(
                            text = formatMessageTime(message),
                            style = MaterialTheme.typography.labelSmall,
                            color = contentColor.copy(alpha = 0.65f),
                        )
                    }
                }

                // Render all message parts strictly in their original sequence without dropping media.
                message.parts.forEach { part ->
                    when (part) {
                        is UIMessagePart.Reasoning -> {
                            if (part.reasoning.isNotBlank()) {
                                ExpandableReasoningPill(reasoningText = part.reasoning)
                            }
                        }

                        is UIMessagePart.Tool -> {
                            ExpandableToolCallPill(
                                tool = part,
                                onToolApproval = onToolApproval,
                            )
                        }

                        is UIMessagePart.ServerTool -> {
                            ExpandableServerToolPill(tool = part)
                        }

                        is UIMessagePart.Text -> {
                            val trimmed = part.text.trim()
                            if (trimmed.isNotEmpty()) {
                                if (isInitialDispatchBrief && trimmed.length > 260) {
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { briefExpanded = !briefExpanded },
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = if (briefExpanded) trimmed else trimmed.take(200) + "…",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = contentColor,
                                            )
                                            Text(
                                                text = if (briefExpanded) "收起派发说明" else "展开完整派发说明 (${trimmed.length} 字)",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Medium,
                                            )
                                        }
                                    }
                                } else if (isUser) {
                                    Text(
                                        text = trimmed,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = contentColor,
                                    )
                                } else {
                                    RichMarkdownContent(
                                        content = trimmed,
                                        loading = false,
                                        allowMediaQueryNetwork = true,
                                        onClickCitation = {},
                                        renderMarkdown = { md ->
                                            MarkdownBlock(
                                                content = md,
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        is UIMessagePart.Image -> {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPreviewImage?.invoke(part.url) },
                            ) {
                                Text(
                                    text = "图片附件：${part.url.substringAfterLast('/')}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }

                        is UIMessagePart.Video -> {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "视频附件：${part.url.substringAfterLast('/')}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }

                        is UIMessagePart.Audio -> {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "音频附件：${part.url.substringAfterLast('/')}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }

                        is UIMessagePart.Document -> {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "文档附件：${part.fileName.ifBlank { part.url.substringAfterLast('/') }}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }

                        else -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpandableReasoningPill(reasoningText: String) {
    var expanded by remember { mutableStateOf(false) }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Idea01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "思考过程 (${reasoningText.length} 字)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                Text(
                    text = reasoningText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpandableToolCallPill(
    tool: UIMessagePart.Tool,
    onToolApproval: ((toolCallId: String, approved: Boolean, scope: ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    var expanded by remember(tool.toolCallId) { mutableStateOf(tool.isPending) }
    var showFullInput by remember(tool.toolCallId) { mutableStateOf(false) }
    var showFullOutput by remember(tool.toolCallId) { mutableStateOf(false) }
    val friendlyName = remember(tool.toolName) { toolDisplayName(context, tool.toolName) }
    val argsPreview = remember(tool.input) { MicroCompact.extractCompactArgsPreview(tool.input, 80) }
    val outputPreview = remember(tool.output) {
        tool.output.joinToString("\n") { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                is UIMessagePart.Image -> "[图片: ${part.url}]"
                is UIMessagePart.Video -> "[视频: ${part.url}]"
                is UIMessagePart.Audio -> "[音频: ${part.url}]"
                is UIMessagePart.Document -> "[文档: ${part.fileName}]"
                else -> ""
            }
        }.trim()
    }
    val statusText = when {
        tool.approvalState is ToolApprovalState.Denied -> "已拒绝"
        tool.isPending -> "待确认"
        tool.isExecuted -> "已完成"
        else -> "执行中"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Tools,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = friendlyName,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (argsPreview.isNotBlank()) {
                        Text(
                            text = argsPreview,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = when {
                        tool.approvalState is ToolApprovalState.Denied -> MaterialTheme.colorScheme.error
                        tool.isExecuted -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
                Icon(
                    imageVector = if (expanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(14.dp),
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    if (tool.input.isNotBlank()) {
                        Text(
                            text = "参数 (${tool.toolName})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val inputDisplay = if (showFullInput || tool.input.length <= 2_000) {
                            tool.input
                        } else {
                            tool.input.take(2_000) + "\n…（已折叠，共 ${tool.input.length} 字）"
                        }
                        Text(
                            text = inputDisplay,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (tool.input.length > 2_000) {
                            TextButton(
                                onClick = { showFullInput = !showFullInput },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            ) {
                                Text(if (showFullInput) "收起参数" else "展开全部参数")
                            }
                        }
                    }
                    if (outputPreview.isNotBlank()) {
                        Text(
                            text = "输出",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val outputDisplay = if (showFullOutput || outputPreview.length <= 3_000) {
                            outputPreview
                        } else {
                            outputPreview.take(3_000) + "\n…（已折叠，共 ${outputPreview.length} 字）"
                        }
                        Text(
                            text = outputDisplay,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (outputPreview.length > 3_000) {
                            TextButton(
                                onClick = { showFullOutput = !showFullOutput },
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                            ) {
                                Text(if (showFullOutput) "收起输出" else "展开全部输出")
                            }
                        }
                    }
                    if (tool.isPending && onToolApproval != null) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Button(
                                onClick = {
                                    onToolApproval(tool.toolCallId, true, ChatService.ApprovalScope.Once, tool.toolName)
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("仅本次允许", style = MaterialTheme.typography.labelMedium)
                            }
                            FilledTonalButton(
                                onClick = {
                                    onToolApproval(tool.toolCallId, true, ChatService.ApprovalScope.ChatScope, tool.toolName)
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text("本任务内允许", style = MaterialTheme.typography.labelMedium)
                            }
                            OutlinedButton(
                                onClick = {
                                    onToolApproval(tool.toolCallId, false, ChatService.ApprovalScope.Once, tool.toolName)
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                            ) {
                                Text("拒绝", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExpandableServerToolPill(tool: UIMessagePart.ServerTool) {
    var expanded by remember(tool.toolCallId) { mutableStateOf(false) }
    val statusText = when (tool.status) {
        ServerToolStatus.IN_PROGRESS -> "执行中"
        ServerToolStatus.COMPLETED -> "已完成"
        ServerToolStatus.FAILED -> "失败"
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Sparkles,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = tool.toolName,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    tool.input?.let {
                        Text(
                            text = it.toString().take(1_500),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    tool.output?.let {
                        Text(
                            text = it.toString().take(2_000),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskFinalSummaryCard(summary: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CustomColors.cardColorsOnSurfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.CheckmarkCircle02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "任务结案报告",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            RichMarkdownContent(
                content = summary,
                loading = false,
                allowMediaQueryNetwork = true,
                onClickCitation = {},
                renderMarkdown = { md ->
                    MarkdownBlock(content = md, style = MaterialTheme.typography.bodyMedium)
                },
            )
        }
    }
}

@Composable
private fun TaskArtifactPreviewItem(artifact: TaskArtifact) {
    val safeId = remember(artifact.id) { artifact.id.replace("\"", "") }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = artifact.type.icon(),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = artifact.type.displayLabel(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            Text(
                text = "#${artifact.id.take(10)}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        RichMarkdownContent(
            content = "<artifact id=\"$safeId\" />",
            loading = false,
            allowMediaQueryNetwork = true,
            onClickCitation = {},
            renderMarkdown = { md ->
                MarkdownBlock(content = md, style = MaterialTheme.typography.bodySmall)
            },
        )
    }
}

@Composable
private fun EmptyTaskTabHint(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 36.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun formatMessageTime(message: UIMessage): String = String.format(
    Locale.US,
    "%02d:%02d:%02d",
    message.createdAt.hour,
    message.createdAt.minute,
    message.createdAt.second,
)
