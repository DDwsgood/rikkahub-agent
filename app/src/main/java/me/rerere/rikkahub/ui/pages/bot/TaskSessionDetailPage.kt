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
import androidx.compose.ui.res.stringResource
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
import me.rerere.rikkahub.R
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
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.message.tools.toolDisplayName
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.RichMarkdownContent
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.ChatFontProvider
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
    val context = LocalContext.current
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
        ?: stringResource(R.string.bot_task_id_fallback, conversationId.toString().take(8))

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
    val messageNodes = conversation.messageNodes
    val messages = conversation.currentMessages
    val lastMessageNodeId = messageNodes.lastOrNull()?.id
    val taskAssistant = remember(settings.assistants, conversation.assistantId) {
        settings.getAssistantById(conversation.assistantId)
    }
    val modelById = remember(settings.providers) {
        settings.providers.flatMap { it.models }.associateBy { it.id }
    }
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
                                val statusLabel = session.status.displayLabel()
                                Text(
                                    text = buildString {
                                        append(statusLabel)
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
                                    val stopped = taskSessionEngine.cancelTask(conversationId)
                                    if (stopped) {
                                        toaster.show(
                                            context.getString(R.string.task_detail_toast_stopped),
                                            type = ToastType.Warning,
                                        )
                                    } else {
                                        toaster.show(
                                            context.getString(R.string.bot_toast_task_cannot_stop),
                                            type = ToastType.Warning,
                                        )
                                    }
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
                            Text(
                                stringResource(R.string.task_detail_stop),
                                color = MaterialTheme.colorScheme.error,
                            )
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
                            text = stringResource(R.string.task_detail_non_interactive_hint),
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
                                    text = stringResource(
                                        if (isActive) {
                                            R.string.task_detail_placeholder_steer
                                        } else {
                                            R.string.task_detail_placeholder_resume
                                        },
                                    ),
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
                                                    context.getString(
                                                        if (isActive) {
                                                            R.string.bot_toast_steer_sent
                                                        } else {
                                                            R.string.task_detail_toast_resumed
                                                        },
                                                    ),
                                                    type = ToastType.Success,
                                                )
                                            } else {
                                                toaster.show(
                                                    context.getString(R.string.task_detail_toast_cannot_accept),
                                                    type = ToastType.Warning,
                                                )
                                            }
                                        } catch (e: Throwable) {
                                            toaster.show(
                                                e.message ?: context.getString(R.string.task_detail_toast_send_failed),
                                                type = ToastType.Error,
                                            )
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
                                contentDescription = stringResource(R.string.task_detail_send_cd),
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
                                        toaster.show(
                                            context.getString(R.string.task_detail_toast_reply_sent),
                                            type = ToastType.Success,
                                        )
                                    }
                                }
                            },
                            onResolveCapability = { approved, grantGlobally ->
                                scope.launch {
                                    val resolved = escalationCoordinator.resolveCapability(
                                        taskConversationId = conversationId,
                                        approved = approved,
                                        grantGlobally = grantGlobally,
                                        expectedEscalationId = activeEscalation.id,
                                        expectedPack = activeEscalation.requestedPack,
                                    )
                                    if (!resolved) {
                                        // P1-12: Expired/stale card must never directly mutate global packs or task status.
                                        toaster.show(
                                            context.getString(R.string.bot_toast_escalation_expired),
                                            type = ToastType.Warning,
                                        )
                                        return@launch
                                    }
                                    toaster.show(
                                        context.getString(
                                            when {
                                                !approved -> R.string.bot_toast_capability_denied
                                                grantGlobally -> R.string.task_detail_toast_pack_enabled_globally
                                                else -> R.string.task_detail_toast_pack_granted_once
                                            },
                                        ),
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
                                        reason = if (approved) {
                                            ""
                                        } else {
                                            context.getString(R.string.bot_toast_tool_denied_reason)
                                        },
                                        scope = approvalScope,
                                        toolName = activeEscalation.toolName,
                                    )
                                    toaster.show(
                                        if (approved) {
                                            context.getString(
                                                R.string.bot_toast_tool_allowed,
                                                activeEscalation.toolName.orEmpty(),
                                            )
                                        } else {
                                            context.getString(R.string.bot_toast_tool_denied)
                                        },
                                        type = if (approved) ToastType.Success else ToastType.Warning,
                                    )
                                }
                            },
                            onTakeoverBrowser = if (activeEscalation.requestedPack == CapabilityPack.BROWSER_INTERACT) {
                                {
                                    if (showBrowserFab) {
                                        showBrowserViewer = true
                                    } else {
                                        toaster.show(
                                            context.getString(R.string.task_detail_toast_no_browser_session),
                                            type = ToastType.Warning,
                                        )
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
                    val tabTitles = listOf(
                        stringResource(R.string.task_detail_tab_transcript),
                        stringResource(R.string.task_detail_tab_artifacts, artifacts.size),
                    )
                    val safeSelected = selectedTab.coerceIn(0, tabTitles.lastIndex)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        tabTitles.forEachIndexed { index, label ->
                            SegmentedButton(
                                selected = safeSelected == index,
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

                when (selectedTab.coerceIn(0, 1)) {
                    0 -> {
                        if (messageNodes.isEmpty()) {
                            item(key = "empty_transcript") {
                                EmptyTaskTabHint(stringResource(R.string.task_detail_empty_transcript))
                            }
                        } else {
                            itemsIndexed(
                                items = messageNodes,
                                key = { _, node -> "msg_${node.id}" },
                            ) { idx, node ->
                                val msg = node.currentMessage
                                ChatFontProvider(displaySetting = settings.displaySetting) {
                                    ChatMessage(
                                        node = node,
                                        nodeIndex = idx,
                                        displayMessage = msg,
                                        model = msg.modelId?.let(modelById::get),
                                        assistant = taskAssistant,
                                        loading = isActive && node.id == lastMessageNodeId,
                                        generationActive = isActive,
                                        lastMessage = node.id == lastMessageNodeId,
                                        onFork = {},
                                        onRegenerate = {},
                                        onEdit = {},
                                        onShare = {},
                                        onDelete = {},
                                        onUpdate = {},
                                        onToolApproval = { toolCallId, approved, reason, approvalScope, toolName ->
                                            chatService.handleToolApproval(
                                                conversationId = conversationId,
                                                toolCallId = toolCallId,
                                                approved = approved,
                                                reason = reason.ifBlank {
                                                    if (approved) "" else context.getString(R.string.bot_toast_tool_denied_reason)
                                                },
                                                scope = approvalScope,
                                                toolName = toolName,
                                            )
                                        },
                                        onToolAnswer = { toolCallId, answer ->
                                            chatService.handleToolApproval(
                                                conversationId = conversationId,
                                                toolCallId = toolCallId,
                                                approved = true,
                                                answer = answer,
                                            )
                                        },
                                        collapseAssistantProcess = false,
                                        collapseChainOfThoughtSteps = false,
                                        showActionButtons = false,
                                    )
                                }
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
                        if (artifacts.isEmpty()) {
                            item(key = "empty_artifacts") {
                                EmptyTaskTabHint(stringResource(R.string.task_detail_empty_artifacts))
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
                            contentDescription = stringResource(R.string.task_detail_jump_latest),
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
                    text = stringResource(R.string.task_detail_boundary_readonly),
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
                    text = if (session.maxTrips > 0) {
                        stringResource(R.string.task_detail_steps_label, session.tripCount, session.maxTrips)
                    } else {
                        stringResource(R.string.task_detail_steps_count, session.tripCount)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Token ↑${formatTokenCount(session.tokensIn)} / ↓${formatTokenCount(session.tokensOut)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(R.string.task_detail_duration_label, formatDurationMs(durationMs)),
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
                        text = stringResource(
                            when {
                                isUser && stepNumber == 1 -> R.string.task_detail_step_instruction
                                isUser -> R.string.task_detail_step_followup
                                tools.isNotEmpty() || serverTools.isNotEmpty() -> R.string.task_detail_step_tool_call
                                else -> R.string.task_detail_step_assistant
                            },
                        ),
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
                        text = stringResource(
                            when {
                                isInitialDispatchBrief -> R.string.task_detail_role_dispatch
                                message.role == MessageRole.USER -> R.string.task_detail_role_user
                                message.role == MessageRole.ASSISTANT -> R.string.task_detail_role_assistant
                                message.role == MessageRole.SYSTEM -> R.string.task_detail_role_system
                                else -> R.string.task_detail_role_tool
                            },
                        ),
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
                                                text = if (briefExpanded) {
                                                    stringResource(R.string.task_detail_collapse_brief)
                                                } else {
                                                    stringResource(R.string.task_detail_expand_brief, trimmed.length)
                                                },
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
                                    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                                    RichMarkdownContent(
                                        content = trimmed,
                                        loading = false,
                                        allowMediaQueryNetwork = true,
                                        onClickCitation = { citation ->
                                            val url = citation.trim()
                                            if (url.startsWith("http://", ignoreCase = true) ||
                                                url.startsWith("https://", ignoreCase = true)
                                            ) {
                                                runCatching { uriHandler.openUri(url) }
                                            }
                                        },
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
                                    text = stringResource(
                                        R.string.task_detail_attachment_image,
                                        part.url.substringAfterLast('/'),
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }

                        is UIMessagePart.Video -> {
                            val attachContext = LocalContext.current
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { openTranscriptAttachment(attachContext, part.url, "video/*") },
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.task_detail_attachment_video,
                                        part.url.substringAfterLast('/'),
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }

                        is UIMessagePart.Audio -> {
                            val attachContext = LocalContext.current
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { openTranscriptAttachment(attachContext, part.url, "audio/*") },
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.task_detail_attachment_audio,
                                        part.url.substringAfterLast('/'),
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                )
                            }
                        }

                        is UIMessagePart.Document -> {
                            val attachContext = LocalContext.current
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        openTranscriptAttachment(
                                            attachContext,
                                            part.url,
                                            part.mime.ifBlank { "*/*" },
                                        )
                                    },
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.task_detail_attachment_document,
                                        part.fileName.ifBlank { part.url.substringAfterLast('/') },
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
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
                    text = stringResource(R.string.task_detail_reasoning_pill, reasoningText.length),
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
    val outputPreview = remember(tool.output, context) {
        tool.output.joinToString("\n") { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                is UIMessagePart.Image -> context.getString(R.string.task_detail_output_image_ref, part.url)
                is UIMessagePart.Video -> context.getString(R.string.task_detail_output_video_ref, part.url)
                is UIMessagePart.Audio -> context.getString(R.string.task_detail_output_audio_ref, part.url)
                is UIMessagePart.Document -> context.getString(R.string.task_detail_output_doc_ref, part.fileName)
                else -> ""
            }
        }.trim()
    }
    val statusText = stringResource(
        when {
            tool.approvalState is ToolApprovalState.Denied -> R.string.bot_task_status_denied
            tool.isPending -> R.string.bot_task_status_pending
            tool.isExecuted -> R.string.bot_task_status_succeeded
            else -> R.string.bot_task_status_running
        },
    )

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
                            text = stringResource(R.string.task_detail_tool_args_label, tool.toolName),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val inputDisplay = if (showFullInput || tool.input.length <= 2_000) {
                            tool.input
                        } else {
                            tool.input.take(2_000) + stringResource(R.string.task_detail_folded_suffix, tool.input.length)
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
                                Text(
                                    stringResource(
                                        if (showFullInput) {
                                            R.string.task_detail_collapse_args
                                        } else {
                                            R.string.task_detail_expand_args
                                        },
                                    ),
                                )
                            }
                        }
                    }
                    if (outputPreview.isNotBlank()) {
                        Text(
                            text = stringResource(R.string.task_detail_tool_output_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val outputDisplay = if (showFullOutput || outputPreview.length <= 3_000) {
                            outputPreview
                        } else {
                            outputPreview.take(3_000) + stringResource(
                                R.string.task_detail_folded_suffix,
                                outputPreview.length,
                            )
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
                                Text(
                                    stringResource(
                                        if (showFullOutput) {
                                            R.string.task_detail_collapse_output
                                        } else {
                                            R.string.task_detail_expand_output
                                        },
                                    ),
                                )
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
                                Text(stringResource(R.string.bot_approval_allow_once), style = MaterialTheme.typography.labelMedium)
                            }
                            FilledTonalButton(
                                onClick = {
                                    onToolApproval(tool.toolCallId, true, ChatService.ApprovalScope.ChatScope, tool.toolName)
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(stringResource(R.string.bot_approval_allow_task), style = MaterialTheme.typography.labelMedium)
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
                                Text(stringResource(R.string.bot_approval_deny), style = MaterialTheme.typography.labelMedium)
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
    val statusText = stringResource(
        when (tool.status) {
            ServerToolStatus.IN_PROGRESS -> R.string.bot_task_status_running
            ServerToolStatus.COMPLETED -> R.string.bot_task_status_succeeded
            ServerToolStatus.FAILED -> R.string.bot_task_status_failed_short
        },
    )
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
                var showFullInput by remember { mutableStateOf(false) }
                var showFullOutput by remember { mutableStateOf(false) }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    tool.input?.toString()?.takeIf { it.isNotBlank() }?.let { rawIn ->
                        val clippedIn = !showFullInput && rawIn.length > 1_500
                        Text(
                            text = if (clippedIn) rawIn.take(1_500) + "…" else rawIn,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (rawIn.length > 1_500) {
                            TextButton(onClick = { showFullInput = !showFullInput }) {
                                Text(
                                    if (showFullInput) {
                                        stringResource(R.string.task_detail_collapse_full_args)
                                    } else {
                                        stringResource(R.string.task_detail_expand_full_args, rawIn.length)
                                    },
                                )
                            }
                        }
                    }
                    tool.output?.toString()?.takeIf { it.isNotBlank() }?.let { rawOut ->
                        val clippedOut = !showFullOutput && rawOut.length > 2_000
                        Text(
                            text = if (clippedOut) rawOut.take(2_000) + "…" else rawOut,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (rawOut.length > 2_000) {
                            TextButton(onClick = { showFullOutput = !showFullOutput }) {
                                Text(
                                    if (showFullOutput) {
                                        stringResource(R.string.task_detail_collapse_full_result)
                                    } else {
                                        stringResource(R.string.task_detail_expand_full_result, rawOut.length)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun openTranscriptAttachment(context: android.content.Context, rawUrl: String, mimeType: String) {
    runCatching {
        val uri = when {
            rawUrl.startsWith("http://", ignoreCase = true) ||
                rawUrl.startsWith("https://", ignoreCase = true) ||
                rawUrl.startsWith("content://", ignoreCase = true) -> android.net.Uri.parse(rawUrl)
            else -> {
                val file = if (rawUrl.startsWith("file:", ignoreCase = true)) {
                    java.io.File(java.net.URI(rawUrl))
                } else {
                    java.io.File(rawUrl)
                }
                androidx.core.content.FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                )
            }
        }
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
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
                    text = stringResource(R.string.task_detail_final_summary_title),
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
