package me.rerere.rikkahub.ui.pages.chat

import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.ui.components.ui.BackupReminderCard
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.components.ui.UpdateCard
import me.rerere.rikkahub.ui.components.ui.Tooltip
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.ui.hooks.rememberIsPlayStoreVersion
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.navigateToMainBot
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.androidx.compose.koinViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Right-Swipe Bot Command Center Drawer.
 *
 * Replaces the legacy multi-assistant / flat conversation drawer with:
 * 1. Pinned Main Bot Home Card + Global FTS Search button
 * 2. Three live Status Capsules (Workspace, L1 Memory count, Capabilities / Trust Mode)
 * 3. Pinned Amber Escalation Alert when any task is awaiting clarification or approval
 * 4. 3-Tab Segmented Task Feed: 进行中 (Active) | 全部任务 (All Tasks) | 例行/定时 (Routines)
 * 5. Collapsible 临时独立对话 (Scratchpad) fallback section + '+ 新建'
 * 6. Slimmed Footer Bar: Skills, Favorites, Stats, History, Settings
 */
@Composable
fun ChatDrawerContent(
    navController: Navigator,
    vm: ChatVM,
    settings: Settings,
    current: Conversation,
    onCloseDrawer: () -> Unit = {},
    onOpenWorkspaceHub: () -> Unit = {},
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val isPlayStore = rememberIsPlayStoreVersion()
    val activity = context as ComponentActivity
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = activity)

    val activeTasks by drawerVm.activeTasks.collectAsStateWithLifecycle()
    val allTasks by drawerVm.allTasks.collectAsStateWithLifecycle()
    val scratchpads by drawerVm.scratchpads.collectAsStateWithLifecycle()
    val pendingEscalations by drawerVm.pendingEscalations.collectAsStateWithLifecycle()
    val scheduledJobs by drawerVm.scheduledJobs.collectAsStateWithLifecycle()
    val workflows by drawerVm.workflows.collectAsStateWithLifecycle()
    val memoryCount by drawerVm.globalMemoryCount.collectAsStateWithLifecycle()
    val workspaces by drawerVm.workspaces.collectAsStateWithLifecycle()
    val permissionMode by drawerVm.permissionMode.collectAsStateWithLifecycle()
    val conversationToRename by drawerVm.conversationToRename.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) } // 0=进行中, 1=全部任务, 2=例行/定时
    var scratchpadExpanded by rememberSaveable { mutableStateOf(false) }
    var deleteConfirmTarget by remember { mutableStateOf<TaskSession?>(null) }

    val updateCheckDisabledUntil = settings.displaySetting.updateCheckDisabledUntilEpochMillis
    var updateChecksEnabled by remember(updateCheckDisabledUntil) {
        mutableStateOf(updateCheckDisabledUntil <= System.currentTimeMillis())
    }
    LaunchedEffect(updateCheckDisabledUntil) {
        while (true) {
            val remaining = updateCheckDisabledUntil - System.currentTimeMillis()
            if (remaining <= 0) {
                updateChecksEnabled = true
                break
            }
            updateChecksEnabled = false
            delay(minOf(remaining, 60 * 60 * 1_000L))
        }
    }

    val boundWorkspace = remember(workspaces, settings.assistantId) {
        val id = settings.getCurrentAssistant().workspaceId?.toString()
        if (id == null) null else workspaces.firstOrNull { it.id == id }
    }
    val workspaceReady = boundWorkspace?.shellStatus == WorkspaceShellStatus.READY.name
    val awaitingTasks = remember(activeTasks, pendingEscalations) {
        activeTasks.filter { it.status.isAwaiting || it.conversationId in pendingEscalations }
    }
    val isInMainBot = current.id == MAIN_BOT_CONVERSATION_ID
    val botDisplayName = settings.botName.ifBlank { "Rikka" }
    val currentModelName = settings.getCurrentChatModel()?.displayName

    ModalDrawerSheet(
        modifier = Modifier.width(320.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (updateChecksEnabled && !isPlayStore) {
                UpdateCard(vm)
            }

            BackupReminderCard(
                settings = settings,
                onClick = {
                    onCloseDrawer()
                    navController.navigate(Screen.Backup)
                },
            )

            // 1. Pinned Main Bot Home Card + Global Search
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    onClick = {
                        onCloseDrawer()
                        if (!isInMainBot) {
                            navigateToMainBot(navController)
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    color = if (isInMainBot) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier
                        .weight(1f)
                        .border(
                            width = if (isInMainBot) 1.5.dp else 1.dp,
                            color = if (isInMainBot) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            } else {
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            },
                            shape = RoundedCornerShape(16.dp),
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        UIAvatar(
                            name = botDisplayName,
                            value = settings.getCurrentAssistant().avatar,
                            modifier = Modifier.size(38.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = botDisplayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                ) {
                                    Text(
                                        text = stringResource(R.string.bot_main_session_badge),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            Text(
                                text = when {
                                    activeTasks.isNotEmpty() -> stringResource(R.string.drawer_active_tasks_running, activeTasks.size)
                                    !currentModelName.isNullOrBlank() -> currentModelName
                                    else -> stringResource(R.string.drawer_no_running_tasks)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                Surface(
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.MessageSearch)
                    },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.size(48.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = HugeIcons.Search01,
                            contentDescription = stringResource(R.string.chat_page_search_chats),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            // 2. Three Live Status Capsules
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DrawerStatusCapsule(
                    modifier = Modifier.weight(1f),
                    title = stringResource(R.string.drawer_capsule_workspace),
                    subtitle = when {
                        boundWorkspace == null -> stringResource(R.string.drawer_capsule_unbound)
                        workspaceReady -> stringResource(R.string.drawer_capsule_ready)
                        else -> stringResource(R.string.drawer_capsule_setup_needed)
                    },
                    dotColor = if (workspaceReady) Color(0xFF22C55E) else Color(0xFFF59E0B),
                    onClick = {
                        onCloseDrawer()
                        onOpenWorkspaceHub()
                    },
                )
                DrawerStatusCapsule(
                    modifier = Modifier.weight(1f),
                    title = stringResource(R.string.drawer_capsule_memory),
                    subtitle = stringResource(R.string.bot_count_items, memoryCount),
                    dotColor = MaterialTheme.colorScheme.primary,
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.AssistantMemory(settings.assistantId.toString()))
                    },
                )
                DrawerStatusCapsule(
                    modifier = Modifier.weight(1f),
                    title = stringResource(R.string.drawer_capsule_capabilities),
                    subtitle = when (permissionMode) {
                        ChatPermissionMode.AUTO_REVIEW -> stringResource(R.string.bot_trust_mode_auto_review)
                        ChatPermissionMode.MANUAL -> stringResource(R.string.bot_trust_mode_manual)
                        ChatPermissionMode.FULL_ACCESS -> stringResource(R.string.bot_trust_mode_full_access)
                    },
                    dotColor = when (permissionMode) {
                        ChatPermissionMode.AUTO_REVIEW -> Color(0xFF3B82F6)
                        ChatPermissionMode.MANUAL -> Color(0xFF64748B)
                        ChatPermissionMode.FULL_ACCESS -> Color(0xFFEF4444)
                    },
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.SettingCapabilities)
                    },
                )
            }

            // 3. Pinned Pending Escalation Alert (M3 tertiaryContainer for light/dark readability)
            if (awaitingTasks.isNotEmpty()) {
                val topTask = awaitingTasks.first()
                Surface(
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.TaskDetail(topTask.conversationId.toString()))
                    },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            1.dp,
                            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f),
                            RoundedCornerShape(14.dp),
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Alert01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.drawer_awaiting_you, awaitingTasks.size),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Text(
                                text = topTask.pendingEscalation?.question?.takeIf { it.isNotBlank() }
                                    ?: topTask.pendingEscalation?.blockingReason?.takeIf { it.isNotBlank() }
                                    ?: topTask.title.ifBlank { stringResource(R.string.drawer_awaiting_fallback) },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.9f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = HugeIcons.ArrowRight01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            // 4. Segmented 3-Tab Task Feed Selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val tabs = listOf(
                    stringResource(R.string.drawer_tab_active) to activeTasks.size,
                    stringResource(R.string.drawer_tab_recent) to allTasks.size,
                    stringResource(R.string.drawer_tab_routines) to (scheduledJobs.size + workflows.size),
                )
                tabs.forEachIndexed { idx, (label, count) ->
                    val selected = selectedTab == idx
                    Surface(
                        onClick = { selectedTab = idx },
                        shape = RoundedCornerShape(9.dp),
                        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
                        tonalElevation = if (selected) 2.dp else 0.dp,
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 7.dp, horizontal = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (count > 0 && idx == 0) "$label ($count)" else label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            val scheduleToggleErrorMsg = stringResource(R.string.drawer_toggle_schedule_failed)
            // Task Feed Content Area
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (selectedTab) {
                    0 -> {
                        if (activeTasks.isEmpty()) {
                            item("empty_active") {
                                DrawerEmptyState(
                                    title = stringResource(R.string.drawer_no_running_tasks),
                                    subtitle = stringResource(R.string.drawer_empty_active_subtitle),
                                )
                            }
                        } else {
                            items(activeTasks, key = { it.conversationId.toString() }) { task ->
                                DrawerTaskRow(
                                    task = task,
                                    isCurrent = current.id == task.conversationId,
                                    onClick = {
                                        onCloseDrawer()
                                        navController.navigate(Screen.TaskDetail(task.conversationId.toString()))
                                    },
                                    onCancelOrDelete = { drawerVm.cancelTask(task.conversationId) },
                                )
                            }
                        }
                    }

                    1 -> {
                        if (allTasks.isEmpty()) {
                            item("empty_all") {
                                DrawerEmptyState(
                                    title = stringResource(R.string.drawer_empty_all_title),
                                    subtitle = stringResource(R.string.drawer_empty_all_subtitle),
                                )
                            }
                        } else {
                            items(allTasks, key = { it.conversationId.toString() }) { task ->
                                DrawerTaskRow(
                                    task = task,
                                    isCurrent = current.id == task.conversationId,
                                    onClick = {
                                        onCloseDrawer()
                                        navController.navigate(Screen.TaskDetail(task.conversationId.toString()))
                                    },
                                    onCancelOrDelete = {
                                        if (task.status.isTerminal) {
                                            deleteConfirmTarget = task
                                        } else {
                                            drawerVm.cancelTask(task.conversationId)
                                        }
                                    },
                                )
                            }
                        }
                    }

                    else -> {
                        if (scheduledJobs.isEmpty() && workflows.isEmpty()) {
                            item("empty_routines") {
                                DrawerEmptyState(
                                    title = stringResource(R.string.drawer_empty_routines_title),
                                    subtitle = stringResource(R.string.drawer_empty_routines_subtitle),
                                )
                            }
                        } else {
                            if (scheduledJobs.isNotEmpty()) {
                                item("hdr_jobs") {
                                    Text(
                                        text = stringResource(R.string.setting_routines_scheduled_jobs_header, scheduledJobs.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                                items(scheduledJobs, key = { "job_${it.id}" }) { job ->
                                    DrawerScheduledJobRow(
                                        job = job,
                                        onToggle = { enabled ->
                                            drawerVm.toggleScheduledJob(job, enabled) {
                                                toaster.show(scheduleToggleErrorMsg, type = ToastType.Error)
                                            }
                                        },
                                        onClick = {
                                            onCloseDrawer()
                                            navController.navigate(Screen.ScheduledJobDetail(job.id))
                                        },
                                    )
                                }
                            }
                            if (workflows.isNotEmpty()) {
                                item("hdr_wf") {
                                    Text(
                                        text = stringResource(R.string.setting_routines_workflows_header, workflows.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                    )
                                }
                                items(workflows, key = { "wf_${it.entity.id}" }) { wf ->
                                    DrawerWorkflowRow(
                                        loaded = wf,
                                        onToggle = { drawerVm.toggleWorkflow(wf, it) },
                                        onClick = {
                                            onCloseDrawer()
                                            navController.navigate(Screen.WorkflowDetail(wf.entity.id))
                                        },
                                    )
                                }
                            }
                        }
                        item("manage_routines_btn") {
                            TextButton(
                                onClick = {
                                    onCloseDrawer()
                                    navController.navigate(Screen.SettingRoutines)
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.drawer_manage_all_routines))
                            }
                        }
                    }
                }
            }

            val scratchpadDefaultTitle = stringResource(R.string.bot_scratchpad_title)
            // 5. Collapsible Scratchpad Fallback Section
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { scratchpadExpanded = !scratchpadExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = if (scratchpadExpanded) HugeIcons.ArrowDown01 else HugeIcons.ArrowRight01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.drawer_scratchpads_header, scratchpads.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Surface(
                            onClick = {
                                drawerVm.createScratchpad(defaultTitle = scratchpadDefaultTitle) { newId ->
                                    onCloseDrawer()
                                    navigateToChatPage(navController, newId)
                                }
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Add01,
                                    contentDescription = null,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = stringResource(R.string.drawer_scratchpad_new),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                    AnimatedVisibility(visible = scratchpadExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (scratchpads.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.drawer_scratchpad_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                )
                            } else {
                                scratchpads.take(5).forEach { pad ->
                                    var padMenuExpanded by remember(pad.conversationId) { mutableStateOf(false) }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(
                                                if (current.id == pad.conversationId) {
                                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                                } else {
                                                    Color.Transparent
                                                },
                                            )
                                            .clickable {
                                                onCloseDrawer()
                                                navigateToChatPage(navController, pad.conversationId)
                                            }
                                            .padding(start = 8.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = pad.title.ifBlank { scratchpadDefaultTitle },
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Box {
                                            IconButton(
                                                onClick = { padMenuExpanded = true },
                                                modifier = Modifier.size(32.dp),
                                            ) {
                                                Icon(
                                                    imageVector = HugeIcons.MoreVertical,
                                                    contentDescription = stringResource(R.string.drawer_more_actions),
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                            DropdownMenu(
                                                expanded = padMenuExpanded,
                                                onDismissRequest = { padMenuExpanded = false },
                                            ) {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(R.string.drawer_open_chat)) },
                                                    onClick = {
                                                        padMenuExpanded = false
                                                        onCloseDrawer()
                                                        navigateToChatPage(navController, pad.conversationId)
                                                    },
                                                )
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            stringResource(R.string.delete),
                                                            color = MaterialTheme.colorScheme.error,
                                                        )
                                                    },
                                                    leadingIcon = {
                                                        Icon(
                                                            HugeIcons.Delete01,
                                                            null,
                                                            tint = MaterialTheme.colorScheme.error,
                                                            modifier = Modifier.size(16.dp),
                                                        )
                                                    },
                                                    onClick = {
                                                        padMenuExpanded = false
                                                        deleteConfirmTarget = pad
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                                if (scratchpads.size > 5) {
                                    TextButton(
                                        onClick = {
                                            onCloseDrawer()
                                            navController.navigate(Screen.History(initialFilter = "scratchpad"))
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.drawer_view_all_scratchpads, scratchpads.size))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            // 6. Slimmed Footer Bar (No AssistantPicker!)
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
            ) {
                DrawerAction(
                    icon = { Icon(HugeIcons.Package, null) },
                    label = { Text(stringResource(R.string.assistant_extensions_page_tab_skills)) },
                    contentDescription = stringResource(R.string.assistant_extensions_page_tab_skills),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.Skills)
                    },
                )
                DrawerAction(
                    icon = { Icon(HugeIcons.InLove, null) },
                    label = { Text(stringResource(R.string.favorite_page_title)) },
                    contentDescription = stringResource(R.string.favorite_page_title),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.Favorite)
                    },
                )
                DrawerAction(
                    icon = { Icon(HugeIcons.ChartColumn, null) },
                    label = { Text(stringResource(R.string.chat_drawer_statistics)) },
                    contentDescription = stringResource(R.string.chat_drawer_statistics),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.Stats)
                    },
                )
                DrawerAction(
                    icon = { Icon(HugeIcons.TransactionHistory, null) },
                    label = { Text(stringResource(R.string.chat_page_history)) },
                    contentDescription = stringResource(R.string.chat_page_history),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.History())
                    },
                )
                DrawerAction(
                    icon = { Icon(HugeIcons.Settings03, null) },
                    label = { Text(stringResource(R.string.settings)) },
                    contentDescription = stringResource(R.string.settings),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.Setting)
                    },
                )
            }
        }
    }

    // Rename conversation dialog (kept for TopBar / scratchpad compatibility)
    conversationToRename?.let { target ->
        var text by remember(target.id) { mutableStateOf(target.title) }
        AlertDialog(
            onDismissRequest = { drawerVm.dismissRenameConversation() },
            title = { Text(stringResource(R.string.drawer_rename_chat_title)) },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = { drawerVm.renameConversation(target.id, text) }) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { drawerVm.dismissRenameConversation() }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    deleteConfirmTarget?.let { target ->
        val isScratchpad = target.sessionKind == me.rerere.rikkahub.data.bot.SessionKind.SCRATCHPAD
        AlertDialog(
            onDismissRequest = { deleteConfirmTarget = null },
            title = {
                Text(
                    stringResource(
                        if (isScratchpad) R.string.drawer_delete_scratchpad_title
                        else R.string.drawer_delete_task_title
                    )
                )
            },
            text = {
                Text(
                    if (isScratchpad) {
                        stringResource(
                            R.string.drawer_delete_scratchpad_body,
                            target.title.ifBlank { stringResource(R.string.bot_scratchpad_title) },
                        )
                    } else {
                        stringResource(
                            R.string.drawer_delete_task_body,
                            target.title.ifBlank { stringResource(R.string.bot_unnamed_task) },
                        )
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteConfirmTarget = null
                        drawerVm.deleteTaskSession(target.conversationId)
                    },
                ) {
                    Text(stringResource(R.string.drawer_confirm_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun DrawerStatusCapsule(
    title: String,
    subtitle: String,
    dotColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.border(
            0.75.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            RoundedCornerShape(12.dp),
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DrawerTaskRow(
    task: TaskSession,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onCancelOrDelete: () -> Unit,
) {
    val statusColor = when (task.status) {
        TaskSessionStatus.RUNNING, TaskSessionStatus.QUEUED -> Color(0xFF3B82F6)
        TaskSessionStatus.AWAITING_USER, TaskSessionStatus.AWAITING_APPROVAL -> Color(0xFFF59E0B)
        TaskSessionStatus.SUCCEEDED -> Color(0xFF22C55E)
        TaskSessionStatus.FAILED -> Color(0xFFEF4444)
        TaskSessionStatus.CANCELLED -> Color(0xFF94A3B8)
    }
    val statusLabel = when (task.status) {
        TaskSessionStatus.QUEUED -> stringResource(R.string.bot_task_status_queued_short)
        TaskSessionStatus.RUNNING -> stringResource(R.string.bot_task_status_running)
        TaskSessionStatus.AWAITING_USER -> stringResource(R.string.bot_task_status_awaiting_user)
        TaskSessionStatus.AWAITING_APPROVAL -> stringResource(R.string.bot_task_status_awaiting_approval_short)
        TaskSessionStatus.SUCCEEDED -> stringResource(R.string.bot_task_status_succeeded)
        TaskSessionStatus.FAILED -> stringResource(R.string.bot_task_status_failed_short)
        TaskSessionStatus.CANCELLED -> stringResource(R.string.bot_task_status_cancelled_alt)
    }
    val tierLabel = when (task.modelTier) {
        ModelTier.FAST -> stringResource(R.string.setting_sub_agents_tier_fast_short)
        ModelTier.BALANCED -> stringResource(R.string.setting_model_tier_main_badge)
        ModelTier.DEEP -> stringResource(R.string.setting_sub_agents_tier_deep_short)
        ModelTier.CUSTOM -> stringResource(R.string.setting_sub_agents_tier_custom_short)
    }
    val triggerLabel = when (task.triggerSource) {
        TaskTriggerSource.USER_DISPATCH -> stringResource(R.string.bot_trigger_user_dispatch_short)
        TaskTriggerSource.CRON -> stringResource(R.string.bot_trigger_cron_short)
        TaskTriggerSource.WORKFLOW -> stringResource(R.string.bot_trigger_workflow)
        TaskTriggerSource.TELEGRAM -> "TG"
        TaskTriggerSource.EXTERNAL -> stringResource(R.string.bot_trigger_external_short)
    }
    val timeStr = remember(task.updatedAtMs) {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(task.updatedAtMs))
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (isCurrent) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Text(
                    text = task.title.ifBlank { stringResource(R.string.bot_unnamed_task) },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = tierLabel,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
                var menuExpanded by remember(task.conversationId) { mutableStateOf(false) }
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.MoreVertical,
                            contentDescription = stringResource(R.string.drawer_task_actions),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.drawer_view_details)) },
                            onClick = {
                                menuExpanded = false
                                onClick()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(
                                        if (task.status.isTerminal) R.string.drawer_delete_record
                                        else R.string.drawer_stop_task
                                    ),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (task.status.isTerminal) HugeIcons.Delete01 else HugeIcons.Cancel01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onCancelOrDelete()
                            },
                        )
                    }
                }
            }
            if (!task.summary.isNullOrBlank()) {
                Text(
                    text = task.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (task.maxTrips > 0) {
                        stringResource(
                            R.string.drawer_task_meta_line,
                            statusLabel,
                            triggerLabel,
                            task.tripCount,
                            task.maxTrips,
                        )
                    } else {
                        "$statusLabel · $triggerLabel · ${stringResource(R.string.task_detail_steps_count, task.tripCount)}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
                Text(
                    text = timeStr,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DrawerScheduledJobRow(
    job: ScheduledJobEntity,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Clock02,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = job.name,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = job.cronExpression ?: job.scheduleType,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(
                checked = job.enabled,
                onCheckedChange = onToggle,
            )
        }
    }
}

@Composable
private fun DrawerWorkflowRow(
    loaded: WorkflowRepository.Loaded,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Connect,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = loaded.entity.name,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = loaded.entity.description?.takeIf { it.isNotBlank() }
                        ?: loaded.entity.lastRunStatus?.let { stringResource(R.string.drawer_workflow_last_status, it) }
                        ?: stringResource(R.string.drawer_workflow_default_desc),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(
                checked = loaded.entity.enabled,
                onCheckedChange = onToggle,
            )
        }
    }
}

@Composable
private fun DrawerEmptyState(
    title: String,
    subtitle: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
        )
    }
}

@Composable
private fun DrawerAction(
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
    label: @Composable () -> Unit,
    contentDescription: String? = null,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.semantics(mergeDescendants = true) {
            if (contentDescription != null) {
                this.contentDescription = contentDescription
            }
        },
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = CircleShape,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Tooltip(tooltip = { label() }) {
            Box(
                modifier = Modifier
                    .padding(10.dp)
                    .size(20.dp),
            ) {
                icon()
            }
        }
    }
}
