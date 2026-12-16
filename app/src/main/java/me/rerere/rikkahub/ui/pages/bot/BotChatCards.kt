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
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.browser.BrowserController
import me.rerere.rikkahub.browser.ChatBrowserViewerDialog
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionEngine
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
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

    LaunchedEffect(externalExpandRequest) {
        if (externalExpandRequest) {
            if (activeTasks.isNotEmpty() || awaitingCount > 0) {
                showSheet = true
            }
            onConsumeExpandRequest()
        }
    }

    if (activeTasks.isEmpty() && awaitingCount == 0) {
        if (showSheet) showSheet = false
        return
    }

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

    val summaryText = when {
        hasAwaiting && activeTasks.size > awaitingCount ->
            "${awaitingCount} 项待确认 · ${activeTasks.size} 个后台任务运行中"
        hasAwaiting ->
            "${awaitingCount} 项后台任务等待你的确认或授权"
        activeTasks.size == 1 ->
            "任务执行中：${activeTasks.first().title.ifBlank { "后台任务" }}"
        else ->
            "${activeTasks.size} 个后台任务正在执行"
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
                text = if (hasAwaiting) "去处理" else "查看",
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
                    text = if (hasAwaiting) "待处理与运行中的任务" else "运行中的后台任务",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
                BotLiveTaskBanner(
                    onOpenTaskDetail = { taskId ->
                        showSheet = false
                        onOpenTaskDetail(taskId)
                    },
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
) {
    val taskSessionRepo = koinInject<TaskSessionRepository>()
    val escalationCoordinator = koinInject<TaskEscalationCoordinator>()
    val taskSessionEngine = koinInject<TaskSessionEngine>()
    val chatService = koinInject<ChatService>()
    val settingsStore = koinInject<SettingsStore>()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()

    val activeTasks by taskSessionRepo.observeActiveTasks()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val liveEscalations by escalationCoordinator.pendingEscalations.collectAsStateWithLifecycle()
    val browserState by BrowserController.sessionUiStateFlow().collectAsStateWithLifecycle()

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
                ?: "任务 #${taskId.toString().take(8)}"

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
                                runCatching {
                                    taskSessionRepo.setPendingEscalation(
                                        conversationId = taskId,
                                        status = TaskSessionStatus.RUNNING,
                                        escalation = null,
                                    )
                                    taskSessionEngine.steerTask(taskId, cleaned)
                                }
                            }
                            toaster.show("已回复任务：$taskTitle", type = ToastType.Success)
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
                        )
                        if (!resolvedLive) {
                            // Fallback for persisted escalations after process restart.
                            val requestedPack = escalation.requestedPack
                            runCatching {
                                if (approved && requestedPack != null) {
                                    if (grantGlobally) {
                                        settingsStore.update { current ->
                                            current.copy(
                                                enabledCapabilityPacks = current.enabledCapabilityPacks + requestedPack,
                                            )
                                        }
                                    }
                                    val existing = taskSessionRepo.getById(taskId)
                                    val updatedPacks = (existing?.grantedPacks.orEmpty()) + requestedPack
                                    taskSessionRepo.updateGrantedPacks(taskId, updatedPacks)
                                    taskSessionRepo.setPendingEscalation(
                                        conversationId = taskId,
                                        status = TaskSessionStatus.RUNNING,
                                        escalation = null,
                                    )
                                    taskSessionEngine.steerTask(
                                        taskId,
                                        "Capability pack '${requestedPack.wire}' has been granted. Please continue.",
                                    )
                                } else {
                                    taskSessionRepo.setPendingEscalation(
                                        conversationId = taskId,
                                        status = TaskSessionStatus.CANCELLED,
                                        escalation = null,
                                    )
                                }
                            }
                        }
                        val toastText = when {
                            !approved -> "已拒绝能力授权"
                            grantGlobally -> "已全局开启并继续任务"
                            else -> "已仅本次授权并继续任务"
                        }
                        toaster.show(
                            toastText,
                            type = if (approved) ToastType.Success else ToastType.Warning,
                        )
                    }
                },
                onResolveToolApproval = { approved, approvalScope ->
                    val toolCallId = escalation.toolCallId
                    if (!toolCallId.isNullOrBlank()) {
                        chatService.handleToolApproval(
                            conversationId = taskId,
                            toolCallId = toolCallId,
                            approved = approved,
                            reason = if (approved) "" else "用户拒绝执行工具",
                            scope = approvalScope,
                            toolName = escalation.toolName,
                        )
                        toaster.show(
                            if (approved) "已允许执行 ${escalation.toolName.orEmpty()}" else "已拒绝执行工具",
                            type = if (approved) ToastType.Success else ToastType.Warning,
                        )
                    }
                },
                onOpenTaskDetail = { onOpenTaskDetail(taskId) },
                onTakeoverBrowser = if (escalation.requestedPack == CapabilityPack.BROWSER_INTERACT) {
                    {
                        // P1-08: Strict conversation binding — never attach to another session's tab.
                        val targetId = taskId.toString()
                        if (browserState.isVisibleForConversation(targetId)) {
                            browserTakeoverConversationId = targetId
                        } else {
                            toaster.show("当前任务尚未打开浏览器标签页", type = ToastType.Warning)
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

        AnimatedVisibility(visible = activeTasks.isNotEmpty()) {
            if (activeTasks.size == 1) {
                val task = activeTasks.first()
                InlineTaskCard(
                    task = task,
                    onClick = { onOpenTaskDetail(task.conversationId) },
                    onSteerClick = { steerTarget = task },
                    onCancelClick = {
                        scope.launch {
                            taskSessionEngine.cancelTask(task.conversationId)
                            toaster.show("已停止任务：${task.title}", type = ToastType.Warning)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(end = 4.dp),
                ) {
                    items(activeTasks, key = { it.conversationId.toString() }) { task ->
                        InlineTaskCard(
                            task = task,
                            onClick = { onOpenTaskDetail(task.conversationId) },
                            onSteerClick = { steerTarget = task },
                            onCancelClick = {
                                scope.launch {
                                    taskSessionEngine.cancelTask(task.conversationId)
                                    toaster.show("已停止任务：${task.title}", type = ToastType.Warning)
                                }
                            },
                            modifier = Modifier.width(304.dp),
                        )
                    }
                }
            }
        }
    }

    steerTarget?.let { target ->
        SteerTaskDialog(
            taskTitle = target.title.ifBlank { "后台任务" },
            onDismiss = { steerTarget = null },
            onSubmit = { text ->
                steerTarget = null
                scope.launch {
                    val sent = taskSessionEngine.steerTask(target.conversationId, text)
                    if (sent) {
                        toaster.show("已发送纠偏指令", type = ToastType.Success)
                    } else {
                        toaster.show("任务当前不可接收指令", type = ToastType.Warning)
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
                            text = when {
                                isToolApproval -> "需要确认执行操作"
                                isCapability -> "需要能力授权"
                                else -> "任务等待你的确认"
                            },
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
                    text = "作用范围：${escalation.targetScope}",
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
                        text = "缺少系统权限：${escalation.missingSystemPermission}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            if (isToolApproval) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = {
                            onResolveToolApproval?.invoke(true, ChatService.ApprovalScope.Once)
                        },
                        enabled = onResolveToolApproval != null,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("仅本次允许", style = MaterialTheme.typography.labelMedium)
                    }
                    FilledTonalButton(
                        onClick = {
                            onResolveToolApproval?.invoke(true, ChatService.ApprovalScope.ChatScope)
                        },
                        enabled = onResolveToolApproval != null,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("本任务内允许", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = {
                            onResolveToolApproval?.invoke(false, ChatService.ApprovalScope.Once)
                        },
                        enabled = onResolveToolApproval != null,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text("拒绝", style = MaterialTheme.typography.labelMedium)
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
                                text = "高权限能力",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Principle of least privilege: one-time grant is the primary filled action.
                    Button(
                        onClick = { onResolveCapability(true, false) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("仅本次授权", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { confirmGlobalGrant = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("全局开启", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = { onResolveCapability(false, false) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text("拒绝", style = MaterialTheme.typography.labelMedium)
                    }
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
                            Text("接管浏览器", style = MaterialTheme.typography.labelMedium)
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
                            Text("权限设置", style = MaterialTheme.typography.labelMedium)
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
                            Text(
                                text = escalation.suggestedDefault?.takeIf { it.isNotBlank() }
                                    ?.let { "自定义回复（建议：$it）" }
                                    ?: "输入自定义回复...",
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
                            contentDescription = "发送回复",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }

    if (confirmGlobalGrant) {
        val packLabel = escalation.requestedPack?.displayLabel() ?: "该能力"
        AlertDialog(
            onDismissRequest = { confirmGlobalGrant = false },
            title = { Text("确认全局开启「$packLabel」？") },
            text = {
                Text("全局开启后，后续派发的后台任务均可直接申请并使用该能力，无需每次授权。若仅希望放行当前任务，建议点击“仅本次授权”。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmGlobalGrant = false
                        onResolveCapability(true, true)
                    },
                ) {
                    Text("确认全局开启")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmGlobalGrant = false }) {
                    Text("取消")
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
    var nowMs by remember(task.conversationId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(task.conversationId, task.status) {
        if (task.status.isActive) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(1_000L)
            }
        }
    }

    val durationMs = ((task.finishedAtMs ?: nowMs) - task.createdAtMs).coerceAtLeast(0L)
    val totalTokens = (task.tokensIn + task.tokensOut).coerceAtLeast(0L)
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
            verticalArrangement = Arrangement.spacedBy(6.dp),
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
                    text = task.title.ifBlank { "后台任务 #${task.conversationId.toString().take(6)}" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                ModelTierBadge(tier = task.modelTier)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = buildString {
                        append(task.status.displayLabel())
                        append(" · ")
                        append("${task.tripCount}/${task.maxTrips} 步")
                        if (totalTokens > 0L) {
                            append(" · ")
                            append(formatTokenCount(totalTokens))
                        }
                        append(" · ")
                        append(formatDurationMs(durationMs))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (task.status.isActive && onSteerClick != null) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.clickable(onClick = onSteerClick),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.PencilEdit01,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Text(
                                text = "纠偏",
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
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.StopCircle,
                            contentDescription = "停止任务",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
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
        title = { Text("向任务发送纠偏指令") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "目标任务：$taskTitle",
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
                    placeholder = { Text("例如：改用更简洁的格式，或跳过某一步骤...") },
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
                Text("注入指令")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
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

internal fun ModelTier.shortLabel(): String = when (this) {
    ModelTier.FAST -> "Fast"
    ModelTier.BALANCED -> "Bal"
    ModelTier.DEEP -> "Deep"
    ModelTier.CUSTOM -> "Custom"
}

internal fun TaskSessionStatus.displayLabel(): String = when (this) {
    TaskSessionStatus.QUEUED -> "排队中"
    TaskSessionStatus.RUNNING -> "执行中"
    TaskSessionStatus.AWAITING_USER -> "待回复"
    TaskSessionStatus.AWAITING_APPROVAL -> "待授权"
    TaskSessionStatus.SUCCEEDED -> "已完成"
    TaskSessionStatus.FAILED -> "已失败"
    TaskSessionStatus.CANCELLED -> "已停止"
}

internal fun TaskTriggerSource.displayLabel(): String = when (this) {
    TaskTriggerSource.USER_DISPATCH -> "主脑派发"
    TaskTriggerSource.CRON -> "定时任务"
    TaskTriggerSource.WORKFLOW -> "工作流"
    TaskTriggerSource.TELEGRAM -> "Telegram"
    TaskTriggerSource.EXTERNAL -> "外部触发"
}

internal fun CapabilityPack.displayLabel(): String = when (this) {
    CapabilityPack.WORKSPACE -> "沙箱工作区"
    CapabilityPack.BROWSER_INTERACT -> "浏览器交互"
    CapabilityPack.PHONE_DAILY -> "日常手机工具"
    CapabilityPack.SCREEN_AUTO -> "屏幕与键盘控制"
    CapabilityPack.PRIVACY_EXTERNAL -> "隐私与外部通道"
}

internal fun CapabilityPack.descriptionText(): String = when (this) {
    CapabilityPack.WORKSPACE -> "独立 PRoot Linux 沙箱（/workspace），支持脚本、代码、文件构建与数据处理"
    CapabilityPack.BROWSER_INTERACT -> "共享登录态的浏览器点击、输入、表单提交与 JS 执行（支持随时人工接管）"
    CapabilityPack.PHONE_DAILY -> "SDCard/SAF 文件、内嵌 Termux、通知管理、应用启动、剪贴板与系统控制"
    CapabilityPack.SCREEN_AUTO -> "无障碍屏幕节点读取、点击滑动操作与代理输入法键盘控制"
    CapabilityPack.PRIVACY_EXTERNAL -> "通讯录、短信、通话记录、位置、相机录音以及 Telegram / MCP 外部通道"
}

internal fun CapabilityPack.icon(): ImageVector = when (this) {
    CapabilityPack.WORKSPACE -> HugeIcons.ComputerTerminal01
    CapabilityPack.BROWSER_INTERACT -> HugeIcons.Earth
    CapabilityPack.PHONE_DAILY -> HugeIcons.Tools
    CapabilityPack.SCREEN_AUTO -> HugeIcons.Zap
    CapabilityPack.PRIVACY_EXTERNAL -> HugeIcons.McpServer
}

internal fun MemoryCategory.displayLabel(): String = when (this) {
    MemoryCategory.PREFERENCES -> "偏好"
    MemoryCategory.PROJECTS -> "项目"
    MemoryCategory.ROUTINES -> "习惯"
    MemoryCategory.DECISIONS -> "决策"
}

internal fun ArtifactType.displayLabel(): String = when (this) {
    ArtifactType.IMAGE -> "图片"
    ArtifactType.VIDEO -> "视频"
    ArtifactType.URL -> "链接"
    ArtifactType.TEXT -> "文本"
    ArtifactType.FILE -> "文件"
    ArtifactType.RIKKA_UI -> "交互卡片"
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
