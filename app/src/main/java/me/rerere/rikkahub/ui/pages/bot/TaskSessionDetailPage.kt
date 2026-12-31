package me.rerere.rikkahub.ui.pages.bot

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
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
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.snapshotFlow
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
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.browser.liveSessionFor
import me.rerere.rikkahub.browser.ChatBrowserCornerFab
import me.rerere.rikkahub.browser.ChatBrowserViewerDialog
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskInteraction
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionEngine
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.UsageRecordDao
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.rememberLiveNowMillis
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.RichMarkdownContent
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.chat.MessageJumper
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.openUrl
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Full-screen detail inspector and live controller for an isolated Task Session:
 * - Metadata & live telemetry header
 * - Inline pinned [ActionEscalationCard] when awaiting clarification or capability approval
 * - Segmented tabs: Transcript | Artifacts
 * - Bottom steer / resume bar + floating browser takeover FAB when the task owns live WebView tabs
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TaskSessionDetailPage(
    conversationId: Uuid,
    initialTab: Int = 0,
    targetNodeId: Uuid? = null,
) {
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
    val browserSessionStates by BrowserController.sessionUiStatesFlow().collectAsStateWithLifecycle()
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
    val activeEscalation = if (taskSession?.status?.isTerminal == true) null else {
        pendingEscalations[conversationId]
            ?: taskSession?.pendingEscalation?.takeIf { taskSession?.status?.isAwaiting == true }
    }
    // While a tool approval/clarification/capability escalation is pending, steer must go
    // through the pinned escalation card above — never through a new steer turn.
    val awaitInputDisabled = isActive &&
        (activeEscalation != null || taskSession?.status?.isAwaiting == true)

    var selectedTab by rememberSaveable(conversationId.toString(), initialTab) {
        mutableIntStateOf(initialTab.coerceIn(0, 1))
    }
    var inputText by remember(conversationId.toString()) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var showBrowserViewer by remember { mutableStateOf(false) }
    var previewImageUrl by remember { mutableStateOf<String?>(null) }

    val listState = rememberLazyListState()
    var isRecentScroll by remember { mutableStateOf(false) }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            isRecentScroll = true
            delay(1500)
            isRecentScroll = false
        } else {
            delay(1500)
            isRecentScroll = false
        }
    }
    val showBrowserFab = browserSessionStates.liveSessionFor(conversationId.toString()) != null
    val messageNodes = conversation.messageNodes
    val messages = conversation.currentMessages
    val onClickCitation: (String) -> Unit = remember(messages, context) {
        { citationId ->
            resolveCitationUrl(messages, citationId)?.let { url ->
                runCatching { context.openUrl(url) }
            }
        }
    }
    val lastMessageNodeId = messageNodes.lastOrNull()?.id
    val taskAssistant = remember(settings.assistants, conversation.assistantId) {
        settings.getAssistantById(conversation.assistantId)
    }
    val modelById = remember(settings.providers) {
        settings.providers.flatMap { it.models }.associateBy { it.id }
    }
    val taskChanges by taskSessionEngine.taskChanges.collectAsStateWithLifecycle()
    val interaction = remember(taskSession, messages.isEmpty(), pendingEscalations, taskChanges) {
        taskSession?.let { taskSessionEngine.interactionFor(it, hasMessages = messages.isNotEmpty()) }
    }
    // A pending approval only disables the input; it becomes available again once resolved.
    val isInteractiveSession = interaction !is TaskInteraction.Unavailable || awaitInputDisabled
    val showJumpToBottom by remember(listState, conversationId) {
        derivedStateOf { selectedTab == 0 && listState.canScrollForward }
    }

    var hasInitialScrolled by remember(conversationId) { mutableStateOf(false) }
    var following by remember(conversationId) { mutableStateOf(true) }
    val headerItemsCount = (if (taskSession != null) 1 else 0) +
        (if (activeEscalation != null) 1 else 0) + 1 // segmented_tabs
    val terminal = taskSession?.takeIf { it.status.isTerminal }
    val failureReason = terminal?.takeUnless { it.status == TaskSessionStatus.SUCCEEDED }
        ?.summary?.trim()?.takeIf { it.isNotEmpty() && messages.lastOrNull()?.toText()?.trim() != it }
    val showFooter = terminal != null && (failureReason != null || artifacts.isNotEmpty())
    val bottomScrollIndex = headerItemsCount + messageNodes.size + if (showFooter || messageNodes.isEmpty()) 1 else 0

    // Jump to the matched search message when opened from SearchPage, otherwise jump to latest progress.
    LaunchedEffect(conversationId, selectedTab, messageNodes.size, targetNodeId, showFooter) {
        if (selectedTab == 0 && !hasInitialScrolled && (messageNodes.isNotEmpty() || showFooter && targetNodeId == null)) {
            val matchedIndex = targetNodeId?.let { id ->
                messageNodes.indexOfFirst { it.id == id }.takeIf { it >= 0 }
            }
            if (matchedIndex != null) {
                listState.scrollToItem(headerItemsCount + matchedIndex)
                following = false
            } else {
                listState.scrollToItem(bottomScrollIndex)
            }
            hasInitialScrolled = true
        }
    }

    // Content growth can make the list scrollable without the reader leaving the bottom.
    val autoScroll = settings.displaySetting.enableAutoScroll
    LaunchedEffect(conversationId, selectedTab, hasInitialScrolled, isActive, autoScroll, showFooter) {
        if (selectedTab != 0 || !hasInitialScrolled) return@LaunchedEffect
        snapshotFlow {
            Triple(listState.isScrollInProgress, listState.canScrollForward, listState.layoutInfo.totalItemsCount)
        }.collect { (scrolling, canScroll, count) ->
            if (scrolling || !canScroll) {
                following = !canScroll
            } else if (following && (isActive || showFooter) && autoScroll && count > 0) {
                listState.scrollToItem(count - 1)
            }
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
                            enabled = !awaitInputDisabled,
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
                                if (trimmed.isNotEmpty() && !submitting && !awaitInputDisabled) {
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
                            enabled = inputText.isNotBlank() && !submitting && !awaitInputDisabled,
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
                                            toaster.show(context.getString(R.string.bot_toast_escalation_expired), type = ToastType.Warning)
                                            return@launch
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
                                val livePending = escalationCoordinator.getPending(conversationId)
                                if (toolCallId.isNullOrBlank() || livePending?.id != activeEscalation.id) {
                                    toaster.show(
                                        context.getString(R.string.bot_toast_escalation_expired),
                                        type = ToastType.Warning,
                                    )
                                } else {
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
                        if (messageNodes.isEmpty() && !showFooter) {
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
                        if (showFooter) {
                            item(key = "task_deliverables") {
                                TaskDeliverables(
                                    artifacts, terminal.status != TaskSessionStatus.SUCCEEDED, failureReason,
                                ) {
                                    selectedTab = 1
                                    scope.launch { listState.scrollToItem(headerItemsCount - 1) }
                                }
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
                                TaskArtifactPreviewItem(artifact = artifact, onClickCitation = onClickCitation)
                            }
                        }
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(Modifier.height(64.dp))
                }
            }

            MessageJumper(
                show = selectedTab == 0 &&
                    messageNodes.isNotEmpty() &&
                    isRecentScroll &&
                    !listState.isScrollInProgress &&
                    settings.displaySetting.showMessageJumper,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = listState,
                onJumpTop = {
                    following = false
                    scope.launch { listState.scrollToItem(0) }
                },
                onJumpPrev = {
                    following = false
                    scope.launch {
                        listState.animateScrollToItem((listState.firstVisibleItemIndex - 1).coerceAtLeast(0))
                    }
                },
                onJumpNext = {
                    following = false
                    scope.launch {
                        val lastIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                        listState.animateScrollToItem((listState.firstVisibleItemIndex + 1).coerceAtMost(lastIdx))
                    }
                },
                onJumpBottom = {
                    following = true
                    scope.launch {
                        val lastIdx = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                        listState.scrollToItem(lastIdx)
                    }
                },
            )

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
                                following = true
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
                    tabCount = browserSessionStates.liveSessionFor(conversationId.toString())?.tabs.orEmpty().size,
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
    val nowMs = rememberLiveNowMillis(active = session.status.isActive)
    val durationMs = ((session.finishedAtMs ?: nowMs) - session.createdAtMs).coerceAtLeast(0L)
    val (contextTokens, contextWindow) = rememberTaskContextUsage(session)
    val usageDao = koinInject<UsageRecordDao>()
    val totalTokens by remember(session.conversationId) {
        usageDao.observeTaskTokens(session.conversationId.toString())
    }.collectAsStateWithLifecycle(initialValue = null)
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

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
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
                if (contextTokens > 0L) {
                    Text(
                        text = stringResource(
                            R.string.task_context_usage_label,
                            formatContextUsage(contextTokens, contextWindow),
                        ),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = "Token ↑${formatTokenCount(session.tokensIn)} / ↓${formatTokenCount(session.tokensOut)}",
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                totalTokens?.let {
                    Text(
                        stringResource(R.string.usage_task, formatTokenCount(it)),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Text(
                    text = stringResource(R.string.task_detail_duration_label, formatDurationMs(durationMs)),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun TaskDeliverables(
    artifacts: List<TaskArtifact>,
    partial: Boolean,
    reason: String?,
    onViewAll: () -> Unit,
) {
    val nav = LocalNavController.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        reason?.let {
            Text(it, color = MaterialTheme.colorScheme.error, maxLines = 5, overflow = TextOverflow.Ellipsis)
        }
        if (artifacts.isNotEmpty()) {
            Text(
                stringResource(if (partial) R.string.task_partial else R.string.task_registered, artifacts.size),
                style = MaterialTheme.typography.titleSmall,
            )
            artifacts.takeLast(3).forEach { artifact ->
                Row(
                    modifier = Modifier.fillMaxWidth().clickable {
                        nav.navigate(Screen.ArtifactViewer(artifactId = artifact.id))
                    }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(artifact.type.icon(), artifact.type.displayLabel(), tint = MaterialTheme.colorScheme.primary)
                    Column {
                        Text(artifact.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (artifact.description.isNotBlank()) {
                            Text(
                                artifact.description, style = MaterialTheme.typography.bodySmall,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (artifacts.size > 3) {
                TextButton(onClick = onViewAll) { Text(stringResource(R.string.task_all_artifacts)) }
            }
        }
    }
}

@Composable
private fun TaskArtifactPreviewItem(artifact: TaskArtifact, onClickCitation: (String) -> Unit) {
    val navController = LocalNavController.current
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
                modifier = Modifier.weight(1f),
            )
            androidx.compose.material3.TextButton(
                onClick = { navController.navigate(Screen.ArtifactViewer(artifactId = artifact.id)) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = stringResource(R.string.artifact_viewer_fullscreen_preview),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        RichMarkdownContent(
            content = "<artifact id=\"$safeId\" />",
            loading = false,
            allowMediaQueryNetwork = true,
            onClickCitation = onClickCitation,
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
