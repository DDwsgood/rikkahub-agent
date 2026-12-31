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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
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
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.McpServer
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.Tools
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.Zap
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.browser.liveSessionFor
import me.rerere.rikkahub.browser.ChatBrowserViewerDialog
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.bot.TaskExecutionRegistry
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCompactionContextLength
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotChatModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskInteraction
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionEngine
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.ui.rememberLiveNowMillis
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject
import java.util.Locale
import kotlin.uuid.Uuid

/**
 * Single-line non-overlapping status strip placed in layout flow ABOVE [ChatList] in the Main Bot
 * conversation. Replaces the floating overlay stack so chat messages are never obscured; tapping
 * opens a scrollable bottom sheet with all active tasks and pending approvals / clarifications.
 */
@Composable
fun BotCompactTaskStrip(
    onOpenTaskDetail: (Uuid) -> Unit,
    externalExpandRequest: Boolean = false,
    onConsumeExpandRequest: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val taskSessionRepo = koinInject<TaskSessionRepository>()
    val escalationCoordinator = koinInject<TaskEscalationCoordinator>()
    val chatService = koinInject<ChatService>()

    val activeTasks by taskSessionRepo.observeActiveTasks()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val liveEscalations by escalationCoordinator.pendingEscalations.collectAsStateWithLifecycle()

    val awaitingCount = remember(activeTasks, liveEscalations) {
        val ids = linkedSetOf<Uuid>()
        liveEscalations.keys.forEach { ids += it }
        activeTasks.forEach { task ->
            if (task.status.isAwaiting && task.pendingEscalation != null) ids += task.conversationId
        }
        ids.size
    }
    var showSheet by remember { mutableStateOf(false) }

    // Keep a brief settled banner for 3.5s when the last active task transitions to terminal
    // so the strip doesn't abruptly vanish while the user is reading.
    var lastActiveTaskId by remember { mutableStateOf<Uuid?>(null) }
    var recentlySettled by remember { mutableStateOf<TaskSession?>(null) }
    LaunchedEffect(activeTasks, awaitingCount) {
        if (activeTasks.isNotEmpty()) {
            lastActiveTaskId = activeTasks.first().conversationId
            recentlySettled = null
        } else if (awaitingCount == 0 && lastActiveTaskId != null) {
            val finished = runCatching { taskSessionRepo.getById(lastActiveTaskId!!) }.getOrNull()
            lastActiveTaskId = null
            if (finished != null && finished.status.isTerminal) {
                recentlySettled = finished
                delay(3_500L)
                recentlySettled = null
            }
        }
    }

    LaunchedEffect(externalExpandRequest) {
        if (externalExpandRequest) {
            if (activeTasks.isNotEmpty() || awaitingCount > 0) {
                showSheet = true
            }
            onConsumeExpandRequest()
        }
    }

    if (activeTasks.isEmpty() && awaitingCount == 0) {
        LaunchedEffect(Unit) { showSheet = false }
        val settled = recentlySettled ?: return
        val isFailed = settled.status == TaskSessionStatus.FAILED
        val settledBg = if (isFailed) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f)
        }
        val settledFg = if (isFailed) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        }
        val settledTitle = settled.title.ifBlank { stringResource(R.string.bot_background_task) }
        val settledText = when (settled.status) {
            TaskSessionStatus.FAILED -> stringResource(R.string.bot_strip_recently_failed, settledTitle)
            TaskSessionStatus.CANCELLED -> stringResource(R.string.bot_strip_recently_cancelled, settledTitle)
            else -> stringResource(R.string.bot_strip_recently_succeeded, settledTitle)
        }
        Surface(
            onClick = {
                recentlySettled = null
                onOpenTaskDetail(settled.conversationId)
            },
            shape = RoundedCornerShape(14.dp),
            color = settledBg,
            contentColor = settledFg,
            tonalElevation = 1.dp,
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (isFailed) HugeIcons.Alert01 else HugeIcons.CheckmarkCircle02,
                    contentDescription = null,
                    tint = settledFg,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = settledText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.bot_strip_action_view),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = settledFg,
                )
                Icon(
                    imageVector = HugeIcons.ArrowRight01,
                    contentDescription = null,
                    tint = settledFg,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        return
    }

    val singleRunningId = if (activeTasks.size == 1 && awaitingCount == 0) activeTasks.first().conversationId else null
    val singleLiveStatus by remember(singleRunningId) {
        if (singleRunningId != null) {
            chatService.getProcessingStatusFlow(singleRunningId)
        } else {
            kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        }
    }.collectAsStateWithLifecycle()

    val hasAwaiting = awaitingCount > 0
    val containerColor = if (hasAwaiting) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (hasAwaiting) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    val singleAwaitingPrompt = remember(awaitingCount, liveEscalations, activeTasks) {
        if (awaitingCount != 1) return@remember null
        val esc = liveEscalations.values.firstOrNull()
            ?: activeTasks.firstOrNull { it.status.isAwaiting }?.pendingEscalation
        esc?.question?.takeIf { it.isNotBlank() }
            ?: esc?.blockingReason?.takeIf { it.isNotBlank() }
    }

    val summaryText = when {
        hasAwaiting && activeTasks.size > awaitingCount ->
            stringResource(R.string.bot_strip_awaiting_and_running, awaitingCount, activeTasks.size)
        hasAwaiting && !singleAwaitingPrompt.isNullOrBlank() ->
            singleAwaitingPrompt
        hasAwaiting ->
            stringResource(R.string.bot_strip_awaiting_only, awaitingCount)
        activeTasks.size == 1 -> {
            val baseTitle = activeTasks.first().title.ifBlank { stringResource(R.string.bot_background_task) }
            val live = singleLiveStatus?.takeIf { it.isNotBlank() }
            if (live != null) "$baseTitle · $live"
            else stringResource(R.string.bot_strip_single_running, baseTitle)
        }
        else ->
            stringResource(R.string.bot_strip_multi_running, activeTasks.size)
    }

    Surface(
        onClick = { showSheet = true },
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        contentColor = contentColor,
        tonalElevation = 1.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (hasAwaiting) {
                Icon(
                    imageVector = HugeIcons.Alert01,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(16.dp),
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 2.dp,
                    color = contentColor,
                )
            }
            Text(
                text = summaryText,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stringResource(
                    if (hasAwaiting) R.string.bot_strip_action_handle else R.string.bot_strip_action_view,
                ),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
            )
            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(15.dp),
            )
        }
    }

    if (showSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 24.dp),
            ) {
                Text(
                    text = stringResource(
                        if (hasAwaiting) R.string.bot_sheet_title_awaiting else R.string.bot_sheet_title_running,
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                BotLiveTaskBanner(
                    onOpenTaskDetail = { taskId ->
                        showSheet = false
                        onOpenTaskDetail(taskId)
                    },
                    onNavigate = { showSheet = false },
                )
            }
        }
    }
}

/**
 * Live task & escalation list rendered inside [BotCompactTaskStrip]'s expandable sheet
 * (and reusable anywhere a full live task & approval panel is needed).
 */
@Composable
fun BotLiveTaskBanner(
    modifier: Modifier = Modifier,
    onOpenTaskDetail: (Uuid) -> Unit,
    onNavigate: () -> Unit = {},
) {
    val taskSessionRepo = koinInject<TaskSessionRepository>()
    val escalationCoordinator = koinInject<TaskEscalationCoordinator>()
    val taskSessionEngine = koinInject<TaskSessionEngine>()
    val chatService = koinInject<ChatService>()
    val settingsStore = koinInject<SettingsStore>()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val activeTasks by taskSessionRepo.observeActiveTasks()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val liveEscalations by escalationCoordinator.pendingEscalations.collectAsStateWithLifecycle()
    val browserStates by BrowserController.sessionUiStatesFlow().collectAsStateWithLifecycle()

    val taskChanges by taskSessionEngine.taskChanges.collectAsStateWithLifecycle()
    val steerableTaskIds = remember(activeTasks, liveEscalations, taskChanges) {
        activeTasks
            .filter { taskSessionEngine.interactionFor(it, hasMessages = true) == TaskInteraction.Steer }
            .mapTo(mutableSetOf()) { it.conversationId }
    }

    val tasksById = remember(activeTasks) { activeTasks.associateBy { it.conversationId } }
    val escalationEntries = remember(liveEscalations, activeTasks) {
        val merged = LinkedHashMap<Uuid, PendingTaskEscalation>()
        liveEscalations.forEach { (id, esc) -> merged[id] = esc }
        activeTasks.forEach { task ->
            val pending = task.pendingEscalation
            if (pending != null && task.status.isAwaiting && task.conversationId !in merged) {
                merged[task.conversationId] = pending
            }
        }
        merged.entries.toList()
    }

    if (activeTasks.isEmpty() && escalationEntries.isEmpty()) return

    var steerTarget by remember { mutableStateOf<TaskSession?>(null) }
    var browserTakeoverConversationId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        escalationEntries.forEach { (taskId, escalation) ->
            val taskTitle = tasksById[taskId]?.title?.ifBlank { null }
                ?: stringResource(R.string.bot_task_id_fallback, taskId.toString().take(8))

            ActionEscalationCard(
                taskId = taskId,
                taskTitle = taskTitle,
                escalation = escalation,
                onResolveClarification = { answer ->
                    val cleaned = answer.trim()
                    if (cleaned.isNotEmpty()) {
                        scope.launch {
                            val resolvedLive = escalationCoordinator.resolveAnswer(
                                taskConversationId = taskId,
                                answer = cleaned,
                                answeredByParent = false,
                                expectedEscalationId = escalation.id,
                            )
                            if (!resolvedLive) {
                                toaster.show(context.getString(R.string.bot_toast_escalation_expired), type = ToastType.Warning)
                                return@launch
                            }
                            toaster.show(
                                context.getString(R.string.bot_toast_replied_task, taskTitle),
                                type = ToastType.Success,
                            )
                        }
                    }
                },
                onResolveCapability = { approved, grantGlobally ->
                    scope.launch {
                        val resolvedLive = escalationCoordinator.resolveCapability(
                            taskConversationId = taskId,
                            approved = approved,
                            grantGlobally = grantGlobally,
                            note = when {
                                !approved -> "denied_by_user"
                                grantGlobally -> "granted_globally_by_user"
                                else -> "granted_once_by_user"
                            },
                            expectedEscalationId = escalation.id,
                            expectedPack = escalation.requestedPack,
                        )
                        if (!resolvedLive) {
                            // P1-12: Never fall back to mutating global packs or task status on a
                            // stale/expired card — refresh state and inform the user honestly.
                            toaster.show(
                                context.getString(R.string.bot_toast_escalation_expired),
                                type = ToastType.Warning,
                            )
                            return@launch
                        }
                        val toastText = when {
                            !approved -> context.getString(R.string.bot_toast_capability_denied)
                            grantGlobally -> context.getString(R.string.bot_toast_capability_global_continue)
                            else -> context.getString(R.string.bot_toast_capability_once_continue)
                        }
                        toaster.show(
                            toastText,
                            type = if (approved) ToastType.Success else ToastType.Warning,
                        )
                    }
                },
                onResolveToolApproval = { approved, approvalScope ->
                    val toolCallId = escalation.toolCallId
                    val livePending = escalationCoordinator.getPending(taskId)
                    if (toolCallId.isNullOrBlank() || livePending?.id != escalation.id) {
                        toaster.show(
                            context.getString(R.string.bot_toast_escalation_expired),
                            type = ToastType.Warning,
                        )
                    } else {
                        chatService.handleToolApproval(
                            conversationId = taskId,
                            toolCallId = toolCallId,
                            approved = approved,
                            reason = if (approved) "" else context.getString(R.string.bot_toast_tool_denied_reason),
                            scope = approvalScope,
                            toolName = escalation.toolName,
                        )
                        toaster.show(
                            if (approved) {
                                context.getString(R.string.bot_toast_tool_allowed, escalation.toolName.orEmpty())
                            } else {
                                context.getString(R.string.bot_toast_tool_denied)
                            },
                            type = if (approved) ToastType.Success else ToastType.Warning,
                        )
                    }
                },
                onOpenTaskDetail = {
                    onNavigate()
                    onOpenTaskDetail(taskId)
                },
                onTakeoverBrowser = if (escalation.requestedPack == CapabilityPack.BROWSER_INTERACT) {
                    {
                        // P1-08: Strict conversation binding — never attach to another session's tab.
                        val targetId = taskId.toString()
                        if (browserStates.liveSessionFor(targetId) != null) {
                            browserTakeoverConversationId = targetId
                        } else {
                            toaster.show(
                                context.getString(R.string.bot_toast_no_browser_tab),
                                type = ToastType.Warning,
                            )
                        }
                    }
                } else {
                    null
                },
                onOpenCapabilitiesSettings = {
                    onNavigate()
                    navController.navigate(Screen.SettingCapabilities)
                },
            )
        }

        // Vertical stack inside the modal sheet so parallel tasks are never hidden off-screen.
        AnimatedVisibility(visible = activeTasks.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                activeTasks.forEach { task ->
                    InlineTaskCard(
                        task = task,
                        onClick = {
                            onNavigate()
                            onOpenTaskDetail(task.conversationId)
                        },
                        onSteerClick = if (task.conversationId in steerableTaskIds) {
                            { steerTarget = task }
                        } else {
                            null
                        },
                        onCancelClick = {
                            scope.launch {
                                val stopped = taskSessionEngine.cancelTask(task.conversationId)
                                if (stopped) {
                                    toaster.show(
                                        context.getString(R.string.bot_toast_task_stopped_named, task.title),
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
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    steerTarget?.let { target ->
        SteerTaskDialog(
            taskTitle = target.title.ifBlank { stringResource(R.string.bot_background_task) },
            onDismiss = { steerTarget = null },
            onSubmit = { text ->
                steerTarget = null
                scope.launch {
                    val sent = taskSessionEngine.steerTask(target.conversationId, text)
                    if (sent) {
                        toaster.show(
                            context.getString(R.string.bot_toast_steer_sent),
                            type = ToastType.Success,
                        )
                    } else {
                        toaster.show(
                            context.getString(R.string.bot_toast_steer_unavailable),
                            type = ToastType.Warning,
                        )
                    }
                }
            },
        )
    }

    browserTakeoverConversationId?.let { convId ->
        ChatBrowserViewerDialog(
            conversationId = convId,
            onDismiss = { browserTakeoverConversationId = null },
        )
    }
}

/**
 * Highlighted amber escalation card used both in [BotLiveTaskBanner] and [TaskSessionDetailPage]
 * to resolve worker clarifications or capability expansion requests inline.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActionEscalationCard(
    taskId: Uuid,
    taskTitle: String,
    escalation: PendingTaskEscalation,
    onResolveClarification: (String) -> Unit,
    onResolveCapability: (approved: Boolean, grantGlobally: Boolean) -> Unit,
    onResolveToolApproval: ((approved: Boolean, scope: ChatService.ApprovalScope) -> Unit)? = null,
    onOpenTaskDetail: (() -> Unit)? = null,
    onTakeoverBrowser: (() -> Unit)? = null,
    onOpenCapabilitiesSettings: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f)
    val accentColor = MaterialTheme.colorScheme.onTertiaryContainer
    val borderColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f)
    val badgeBg = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f)

    val isCapability = escalation.kind == TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST
    val isToolApproval = escalation.kind == TaskEscalationCoordinator.KIND_TOOL_APPROVAL
    var customReply by remember(escalation.id, taskId) { mutableStateOf("") }
    var confirmGlobalGrant by remember(escalation.id, taskId) { mutableStateOf(false) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (onOpenTaskDetail != null) {
                            Modifier.clickable(onClick = onOpenTaskDetail)
                        } else {
                            Modifier
                        }
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(badgeBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = when {
                            isCapability || isToolApproval -> HugeIcons.Alert01
                            else -> HugeIcons.BubbleChatQuestion
                        },
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(
                                when {
                                    isToolApproval -> R.string.bot_escalation_title_tool
                                    isCapability -> R.string.bot_escalation_title_capability
                                    else -> R.string.bot_escalation_title_question
                                },
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = accentColor,
                        )
                        Text(
                            text = "·",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = taskTitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
                if (onOpenTaskDetail != null) {
                    Icon(
                        imageVector = HugeIcons.ArrowRight01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            if (escalation.question.isNotBlank()) {
                Text(
                    text = escalation.question,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            if (escalation.blockingReason.isNotBlank() &&
                escalation.blockingReason.trim() != escalation.question.trim()
            ) {
                Text(
                    text = escalation.blockingReason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!escalation.toolArgsPreview.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.8f),
                ) {
                    Text(
                        text = escalation.toolArgsPreview,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }

            if (!escalation.targetScope.isNullOrBlank()) {
                Text(
                    text = stringResource(R.string.bot_escalation_target_scope, escalation.targetScope),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!escalation.missingSystemPermission.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                ) {
                    Text(
                        text = stringResource(
                            R.string.bot_escalation_missing_permission,
                            escalation.missingSystemPermission,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            if (isToolApproval) {
                // High-risk mis-tap guard: keep "Allow once" + "Deny" on the primary >=44dp row,
                // and demote broader session-scoped approval onto a separate secondary row.
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                onResolveToolApproval?.invoke(true, ChatService.ApprovalScope.Once)
                            },
                            enabled = onResolveToolApproval != null,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.bot_approval_allow_once),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                onResolveToolApproval?.invoke(false, ChatService.ApprovalScope.Once)
                            },
                            enabled = onResolveToolApproval != null,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Text(
                                text = stringResource(R.string.bot_approval_deny),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = {
                                onResolveToolApproval?.invoke(true, ChatService.ApprovalScope.ChatScope)
                            },
                            enabled = onResolveToolApproval != null,
                            modifier = Modifier.heightIn(min = 40.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.bot_approval_allow_task),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else if (isCapability) {
                val requestedPack = escalation.requestedPack
                if (requestedPack != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CapabilityPackPill(pack = requestedPack, highlightHighRisk = true)
                        if (requestedPack in CapabilityPack.HIGH_RISK) {
                            Text(
                                text = stringResource(R.string.bot_escalation_high_risk_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                // Least-privilege hierarchy: one-time grant & deny on primary >=44dp row; global enable demoted below.
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = { onResolveCapability(true, false) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.bot_approval_grant_once),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(
                            onClick = { onResolveCapability(false, false) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Text(
                                text = stringResource(R.string.bot_approval_deny),
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (requestedPack == CapabilityPack.BROWSER_INTERACT && onTakeoverBrowser != null) {
                            OutlinedButton(
                                onClick = onTakeoverBrowser,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Earth,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.bot_escalation_takeover_browser), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (onOpenCapabilitiesSettings != null) {
                            TextButton(
                                onClick = onOpenCapabilitiesSettings,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Settings03,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.bot_escalation_permission_settings), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        TextButton(
                            onClick = { confirmGlobalGrant = true },
                            modifier = Modifier.heightIn(min = 40.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.bot_approval_enable_globally),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else {
                if (escalation.options.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        escalation.options.forEach { option ->
                            SuggestionChip(
                                onClick = { onResolveClarification(option) },
                                label = {
                                    Text(
                                        text = option,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = customReply,
                        onValueChange = { customReply = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = {
                            val suggested = escalation.suggestedDefault?.takeIf { it.isNotBlank() }
                            Text(
                                text = if (suggested != null) {
                                    stringResource(R.string.bot_escalation_custom_reply_suggested, suggested)
                                } else {
                                    stringResource(R.string.bot_escalation_custom_reply_placeholder)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        textStyle = MaterialTheme.typography.bodySmall,
                        shape = RoundedCornerShape(12.dp),
                    )
                    FilledIconButton(
                        onClick = {
                            val trimmed = customReply.trim()
                            if (trimmed.isNotEmpty()) {
                                customReply = ""
                                onResolveClarification(trimmed)
                            }
                        },
                        enabled = customReply.isNotBlank(),
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowUp02,
                            contentDescription = stringResource(R.string.bot_escalation_send_reply),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }

    if (confirmGlobalGrant) {
        val packLabel = escalation.requestedPack?.displayLabel()
            ?: stringResource(R.string.bot_escalation_capability_fallback)
        AlertDialog(
            onDismissRequest = { confirmGlobalGrant = false },
            title = { Text(stringResource(R.string.bot_escalation_confirm_global_title, packLabel)) },
            text = {
                Text(stringResource(R.string.bot_escalation_confirm_global_body))
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmGlobalGrant = false
                        onResolveCapability(true, true)
                    },
                ) {
                    Text(stringResource(R.string.bot_escalation_confirm_global_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmGlobalGrant = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/**
 * Compact active/recent task card used in [BotLiveTaskBanner] and reusable inside ChatDrawer.
 */
@Composable
fun InlineTaskCard(
    task: TaskSession,
    onClick: () -> Unit,
    onSteerClick: (() -> Unit)? = null,
    onCancelClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val chatService = koinInject<ChatService>()
    val liveStatus by remember(task.conversationId, task.status) {
        if (task.status.isActive) {
            chatService.getProcessingStatusFlow(task.conversationId)
        } else {
            kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        }
    }.collectAsStateWithLifecycle()

    val nowMs = rememberLiveNowMillis(active = task.status.isActive)

    val durationMs = ((task.finishedAtMs ?: nowMs) - task.createdAtMs).coerceAtLeast(0L)
    val (contextTokens, contextWindow) = rememberTaskContextUsage(task)
    val statusColor = taskStatusColor(task.status)

    Card(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CustomColors.cardColorsOnSurfaceContainer,
        border = BorderStroke(
            width = 1.dp,
            color = if (task.status.isAwaiting) {
                statusColor.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (task.status == TaskSessionStatus.RUNNING || task.status == TaskSessionStatus.QUEUED) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = statusColor,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                }
                Text(
                    text = task.title.ifBlank {
                        stringResource(R.string.bot_bg_task_id_fallback, task.conversationId.toString().take(6))
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            if (!liveStatus.isNullOrBlank() && task.status.isActive) {
                Text(
                    text = liveStatus.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val statusLabel = task.status.displayLabel()
                val stepsText = if (task.maxTrips > 0) {
                    stringResource(R.string.bot_task_steps_ratio, task.tripCount, task.maxTrips)
                } else {
                    stringResource(R.string.task_detail_steps_count, task.tripCount)
                }
                Text(
                    text = buildString {
                        append(statusLabel)
                        append(" · ")
                        append(stepsText)
                        if (contextTokens > 0L) {
                            append(" · ")
                            append(formatContextUsage(contextTokens, contextWindow))
                        }
                        append(" · ")
                        append(formatDurationMs(durationMs))
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (onSteerClick != null) {
                    Surface(
                        onClick = onSteerClick,
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.PencilEdit01,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Text(
                                text = stringResource(R.string.bot_task_steer_button),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                if (task.status.isActive && onCancelClick != null) {
                    IconButton(
                        onClick = onCancelClick,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.StopCircle,
                            contentDescription = stringResource(R.string.drawer_stop_task),
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SteerTaskDialog(
    taskTitle: String,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.bot_steer_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.bot_steer_dialog_target, taskTitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 5,
                    placeholder = { Text(stringResource(R.string.bot_steer_dialog_placeholder)) },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleaned = input.trim()
                    if (cleaned.isNotEmpty()) onSubmit(cleaned)
                },
                enabled = input.isNotBlank(),
            ) {
                Text(stringResource(R.string.bot_steer_dialog_submit))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
internal fun ModelTierBadge(
    tier: ModelTier,
    modifier: Modifier = Modifier,
) {
    val (bg, fg) = when (tier) {
        ModelTier.FAST -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        ModelTier.BALANCED -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        ModelTier.DEEP -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        ModelTier.CUSTOM -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = bg,
    ) {
        Text(
            text = tier.shortLabel(),
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun CapabilityPackPill(
    pack: CapabilityPack,
    highlightHighRisk: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val isHighRisk = highlightHighRisk && pack in CapabilityPack.HIGH_RISK
    val container = if (isHighRisk) {
        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val content = if (isHighRisk) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = container,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = pack.icon(),
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = pack.displayLabel(),
                style = MaterialTheme.typography.labelSmall,
                color = content,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
internal fun taskStatusColor(status: TaskSessionStatus): Color {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return when (status) {
        TaskSessionStatus.QUEUED,
        TaskSessionStatus.RUNNING,
        -> MaterialTheme.colorScheme.primary

        TaskSessionStatus.AWAITING_USER,
        TaskSessionStatus.AWAITING_APPROVAL,
        -> if (isDark) Color(0xFFF59E0B) else Color(0xFFD97706)

        TaskSessionStatus.SUCCEEDED -> if (isDark) Color(0xFF4ADE80) else Color(0xFF16A34A)
        TaskSessionStatus.FAILED -> MaterialTheme.colorScheme.error
        TaskSessionStatus.CANCELLED -> MaterialTheme.colorScheme.outline
    }
}

@Composable
internal fun ModelTier.shortLabel(): String = when (this) {
    ModelTier.FAST -> stringResource(R.string.setting_sub_agents_tier_fast_short)
    ModelTier.BALANCED -> stringResource(R.string.setting_sub_agents_tier_balanced_short)
    ModelTier.DEEP -> stringResource(R.string.setting_sub_agents_tier_deep_short)
    ModelTier.CUSTOM -> stringResource(R.string.setting_sub_agents_tier_custom_short)
}

@Composable
internal fun TaskSessionStatus.displayLabel(): String = when (this) {
    TaskSessionStatus.QUEUED -> stringResource(R.string.bot_task_status_queued)
    TaskSessionStatus.RUNNING -> stringResource(R.string.bot_task_status_running)
    TaskSessionStatus.AWAITING_USER -> stringResource(R.string.bot_task_status_awaiting_user)
    TaskSessionStatus.AWAITING_APPROVAL -> stringResource(R.string.bot_task_status_awaiting_approval)
    TaskSessionStatus.SUCCEEDED -> stringResource(R.string.bot_task_status_succeeded)
    TaskSessionStatus.FAILED -> stringResource(R.string.bot_task_status_failed)
    TaskSessionStatus.CANCELLED -> stringResource(R.string.bot_task_status_cancelled)
}

@Composable
internal fun TaskTriggerSource.displayLabel(): String = when (this) {
    TaskTriggerSource.USER_DISPATCH -> stringResource(R.string.bot_trigger_user_dispatch)
    TaskTriggerSource.CRON -> stringResource(R.string.bot_trigger_cron)
    TaskTriggerSource.WORKFLOW -> stringResource(R.string.bot_trigger_workflow)
    TaskTriggerSource.TELEGRAM -> "Telegram"
    TaskTriggerSource.EXTERNAL -> stringResource(R.string.bot_trigger_external)
}

@Composable
internal fun CapabilityPack.displayLabel(): String = when (this) {
    CapabilityPack.WORKSPACE -> stringResource(R.string.bot_pack_workspace_label)
    CapabilityPack.BROWSER_INTERACT -> stringResource(R.string.bot_pack_browser_label)
    CapabilityPack.PHONE_DAILY -> stringResource(R.string.bot_pack_phone_label)
    CapabilityPack.SCREEN_AUTO -> stringResource(R.string.bot_pack_screen_label)
    CapabilityPack.PRIVACY_EXTERNAL -> stringResource(R.string.bot_pack_privacy_label)
}

@Composable
internal fun CapabilityPack.descriptionText(): String = when (this) {
    CapabilityPack.WORKSPACE -> stringResource(R.string.bot_pack_workspace_desc)
    CapabilityPack.BROWSER_INTERACT -> stringResource(R.string.bot_pack_browser_desc)
    CapabilityPack.PHONE_DAILY -> stringResource(R.string.bot_pack_phone_desc)
    CapabilityPack.SCREEN_AUTO -> stringResource(R.string.bot_pack_screen_desc)
    CapabilityPack.PRIVACY_EXTERNAL -> stringResource(R.string.bot_pack_privacy_desc)
}

internal fun CapabilityPack.icon(): ImageVector = when (this) {
    CapabilityPack.WORKSPACE -> HugeIcons.ComputerTerminal01
    CapabilityPack.BROWSER_INTERACT -> HugeIcons.Earth
    CapabilityPack.PHONE_DAILY -> HugeIcons.Tools
    CapabilityPack.SCREEN_AUTO -> HugeIcons.Zap
    CapabilityPack.PRIVACY_EXTERNAL -> HugeIcons.McpServer
}

@Composable
internal fun MemoryCategory.displayLabel(): String = when (this) {
    MemoryCategory.PREFERENCES -> stringResource(R.string.bot_memory_cat_preferences)
    MemoryCategory.PROJECTS -> stringResource(R.string.bot_memory_cat_projects)
    MemoryCategory.ROUTINES -> stringResource(R.string.bot_memory_cat_routines)
    MemoryCategory.DECISIONS -> stringResource(R.string.bot_memory_cat_decisions)
}

@Composable
internal fun ArtifactType.displayLabel(): String = when (this) {
    ArtifactType.IMAGE -> stringResource(R.string.bot_artifact_type_image)
    ArtifactType.VIDEO -> stringResource(R.string.bot_artifact_type_video)
    ArtifactType.URL -> stringResource(R.string.bot_artifact_type_url)
    ArtifactType.TEXT -> stringResource(R.string.bot_artifact_type_text)
    ArtifactType.FILE -> stringResource(R.string.bot_artifact_type_file)
    ArtifactType.RIKKA_UI -> stringResource(R.string.bot_artifact_type_rikka_ui)
}

internal fun ArtifactType.icon(): ImageVector = when (this) {
    ArtifactType.IMAGE -> HugeIcons.Image02
    ArtifactType.VIDEO -> HugeIcons.Video01
    ArtifactType.URL -> HugeIcons.Link01
    ArtifactType.TEXT -> HugeIcons.File02
    ArtifactType.FILE -> HugeIcons.Folder01
    ArtifactType.RIKKA_UI -> HugeIcons.Sparkles
}

internal fun formatTokenCount(tokens: Long): String = when {
    tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0)
    tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1_000.0)
    else -> tokens.toString()
}

internal fun formatContextUsage(contextTokens: Long, contextWindow: Int): String {
    val safeTokens = contextTokens.coerceAtLeast(0L)
    val safeWindow = contextWindow.coerceAtLeast(1)
    val compact = when {
        safeTokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", safeTokens / 1_000_000.0)
        safeTokens >= 1_000L -> String.format(Locale.US, "%.1fK", safeTokens / 1_000.0)
        else -> safeTokens.toString()
    }
    val percent = ((safeTokens.toDouble() / safeWindow.toDouble()) * 100.0)
        .roundToInt()
        .coerceIn(0, 999)
    return "$compact ($percent%)"
}

internal fun resolveTaskContextWindow(settings: Settings, resolvedModelId: Uuid?): Int {
    val model = settings.findModelById(resolvedModelId) ?: settings.mainBotChatModel()
    return (model?.contextLength ?: settings.getCompactionContextLength(model) ?: 128_000).coerceAtLeast(1)
}

@Composable
internal fun rememberTaskContextUsage(task: TaskSession): Pair<Long, Int> {
    val settings = LocalSettings.current
    val conversationRepo = koinInject<ConversationRepository>()
    val liveMap by TaskExecutionRegistry.liveContextTokens.collectAsStateWithLifecycle()
    val liveTokens = liveMap[task.conversationId] ?: 0L
    val contextWindow = remember(settings, task.resolvedModelId) {
        resolveTaskContextWindow(settings, task.resolvedModelId)
    }
    var persistedTokens by remember(task.conversationId) { mutableLongStateOf(0L) }
    LaunchedEffect(task.conversationId, task.updatedAtMs, task.tripCount, liveTokens) {
        if (liveTokens > 0L) {
            persistedTokens = liveTokens
            return@LaunchedEffect
        }
        persistedTokens = withContext(Dispatchers.IO) {
            runCatching {
                val conv = conversationRepo.getConversationById(task.conversationId)
                if (conv != null && conv.messageNodes.isNotEmpty()) {
                    val compaction = conversationRepo.getCompaction(task.conversationId)
                    val view = ContextCompactionView.build(conv, compaction)
                    ContextBudgetPlanner.estimateContextTokens(view.messages).toLong()
                } else if (task.tripCount <= 1 && task.tokensIn > 0L) {
                    task.tokensIn
                } else {
                    0L
                }
            }.getOrDefault(0L)
        }
    }
    val effectiveTokens = if (liveTokens > 0L) liveTokens else persistedTokens
    return effectiveTokens to contextWindow
}

internal fun formatDurationMs(durationMs: Long): String {
    val totalSeconds = (durationMs / 1_000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return when {
        hours > 0L -> "${hours}h ${minutes}m"
        minutes > 0L -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}
