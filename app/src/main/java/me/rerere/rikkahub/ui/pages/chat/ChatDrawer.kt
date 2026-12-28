package me.rerere.rikkahub.ui.pages.chat

import androidx.activity.ComponentActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.rikkaui.PinnedRikkaWidget
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiStateStore
import me.rerere.rikkahub.ui.components.rikkaui.RikkaUiView
import me.rerere.rikkahub.ui.components.ui.BackupReminderCard
import me.rerere.rikkahub.ui.components.ui.PillSegmentItem
import me.rerere.rikkahub.ui.components.ui.PillSegmentedControl
import me.rerere.rikkahub.ui.components.ui.UpdateCard
import me.rerere.rikkahub.ui.components.ui.rememberLiveNowMillis
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.rememberIsPlayStoreVersion
import me.rerere.rikkahub.ui.pages.bot.SteerTaskDialog
import me.rerere.rikkahub.ui.pages.bot.displayLabel
import me.rerere.rikkahub.ui.pages.bot.formatContextUsage
import me.rerere.rikkahub.ui.pages.bot.formatDurationMs
import me.rerere.rikkahub.ui.pages.bot.icon
import me.rerere.rikkahub.ui.pages.bot.rememberTaskContextUsage
import me.rerere.rikkahub.ui.pages.bot.taskStatusColor
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotAssistant
import me.rerere.rikkahub.utils.navigateToChatPage
import me.rerere.rikkahub.utils.navigateToMainBot
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.uuid.Uuid

private enum class DoneTaskFilter { ALL, MY_TASKS, WITH_ARTIFACTS, ISSUES }
private enum class ArtifactHubFilter { ALL, FILES, TEXT, MEDIA, LINKS }
private enum class DrawerTimeBucket { TODAY, YESTERDAY, PAST_WEEK, EARLIER }

private data class DrawerDoneEntry(
    val task: TaskSession,
    val collapsedEarlierRuns: Int = 0,
)

/**
 * Redesigned Bot Command Center Drawer (Scheme A/B Fusion):
 * 1. Conditional compact "Back to Main Bot" strip ONLY when outside Main Bot (removes redundant home card)
 * 2. Local quick filter bar + 1-tap Global Search launcher
 * 3. Compact 3-pill live status strip (Workspace · Memories · Permission Policy)
 * 4. 4-Tab Segmented Bar: 进行中 (Active) | 已完成 (Done) | 产物 (Artifacts) | 例行 (Routines)
 *    - Active: Level-1 live processingStatus, Steer & Stop buttons (no fake ⋮ menus)
 *    - Done: Time-grouped + filter chips (All / My Tasks / Artifacts / Issues) + Cron run collapsing + swipe delete
 *    - Artifacts: Dedicated deliverable hub (Cards / Files / Media) jumping straight to TaskDetail Artifacts tab
 *    - Routines: Scheduled jobs & Event workflows
 * 5. Collapsible Temporary Chat (Scratchpad) section with auto first-message titles + Rename/Delete
 * 6. Accessible 4-item labeled Footer Bar (Skills · Saved · History · Settings, ≥48dp targets)
 */
@Composable
fun ChatDrawerContent(
    navController: Navigator,
    vm: ChatVM,
    settings: Settings,
    current: Conversation,
    isDrawerOpen: Boolean = true,
    onCloseDrawer: () -> Unit = {},
    onOpenWorkspaceHub: () -> Unit = {},
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val isPlayStore = rememberIsPlayStoreVersion()
    val activity = context as ComponentActivity
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = activity)

    val activeTasks by drawerVm.activeTasks.collectAsStateWithLifecycle()
    val allTasks by drawerVm.allTasks.collectAsStateWithLifecycle()
    val scratchpads by drawerVm.scratchpads.collectAsStateWithLifecycle()
    val recentArtifacts by drawerVm.recentArtifacts.collectAsStateWithLifecycle()
    val artifactCountByTask by drawerVm.artifactCountByTask.collectAsStateWithLifecycle()
    val taskChanges by drawerVm.taskChanges.collectAsStateWithLifecycle()
    val pendingEscalations by drawerVm.pendingEscalations.collectAsStateWithLifecycle()
    val scheduledJobs by drawerVm.scheduledJobs.collectAsStateWithLifecycle()
    val workflows by drawerVm.workflows.collectAsStateWithLifecycle()
    val conversationToRename by drawerVm.conversationToRename.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) } // 0=进行中, 1=已完成, 2=产物, 3=例行
    var drawerQuery by rememberSaveable { mutableStateOf("") }
    var searchInputActive by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }
    var doneFilter by rememberSaveable { mutableStateOf(DoneTaskFilter.ALL) }
    var artifactFilter by rememberSaveable { mutableStateOf(ArtifactHubFilter.ALL) }
    var scratchpadExpanded by rememberSaveable { mutableStateOf(false) }
    var deleteConfirmTarget by remember { mutableStateOf<TaskSession?>(null) }
    var deleteArtifactConfirmTarget by remember { mutableStateOf<TaskArtifact?>(null) }
    var steerTarget by remember { mutableStateOf<TaskSession?>(null) }

    // Prevent the drawer search field from auto-focusing & popping up the IME on swipe-open,
    // and refresh artifact file availability whenever the drawer opens.
    LaunchedEffect(isDrawerOpen) {
        searchInputActive = false
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
        if (isDrawerOpen) {
            drawerVm.refreshArtifactAvailability()
        }
    }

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

    val awaitingCount = remember(activeTasks, pendingEscalations) {
        val ids = linkedSetOf<Uuid>()
        pendingEscalations.keys.forEach { ids += it }
        activeTasks.forEach { if (it.status.isAwaiting) ids += it.conversationId }
        ids.size
    }
    val isInMainBot = current.id == MAIN_BOT_CONVERSATION_ID
    val normalizedQuery = drawerQuery.trim()

    val taskTitleById = remember(allTasks) {
        allTasks.associate { it.conversationId to it.title }
    }
    val steerableTaskIds = remember(activeTasks, pendingEscalations, taskChanges) {
        activeTasks
            .filter { drawerVm.isTaskSteerable(it) }
            .mapTo(mutableSetOf()) { it.conversationId }
    }

    val filteredActiveTasks = remember(activeTasks, normalizedQuery) {
        if (normalizedQuery.isEmpty()) activeTasks
        else activeTasks.filter {
            it.title.contains(normalizedQuery, ignoreCase = true) ||
                it.summary.orEmpty().contains(normalizedQuery, ignoreCase = true)
        }
    }

    val terminalTasks = remember(allTasks) { allTasks.filter { it.status.isTerminal } }
    val cancelledCount = remember(terminalTasks) {
        terminalTasks.count { it.status == TaskSessionStatus.CANCELLED }
    }

    val groupedDoneTasks = remember(terminalTasks, doneFilter, artifactCountByTask, normalizedQuery) {
        val filtered = terminalTasks.filter { task ->
            val matchesQuery = normalizedQuery.isEmpty() ||
                task.title.contains(normalizedQuery, ignoreCase = true) ||
                task.summary.orEmpty().contains(normalizedQuery, ignoreCase = true)
            if (!matchesQuery) return@filter false
            when (doneFilter) {
                DoneTaskFilter.ALL -> true
                DoneTaskFilter.MY_TASKS -> task.triggerSource == TaskTriggerSource.USER_DISPATCH
                DoneTaskFilter.WITH_ARTIFACTS -> (artifactCountByTask[task.conversationId] ?: 0) > 0
                DoneTaskFilter.ISSUES -> task.status == TaskSessionStatus.FAILED || task.status == TaskSessionStatus.CANCELLED
            }
        }
        // Collapse repeated scheduled CRON runs of the same job title (unless inspecting issues or searching)
        val entries: List<DrawerDoneEntry> = if (doneFilter == DoneTaskFilter.ISSUES || normalizedQuery.isNotEmpty()) {
            filtered.map { DrawerDoneEntry(it) }
        } else {
            val seenCronTitleIndex = HashMap<String, Int>()
            val result = ArrayList<DrawerDoneEntry>(filtered.size)
            filtered.forEach { task ->
                val cronKey = if (task.triggerSource == TaskTriggerSource.CRON && task.title.isNotBlank()) {
                    task.title.trim().lowercase()
                } else null
                if (cronKey != null && cronKey in seenCronTitleIndex) {
                    val idx = seenCronTitleIndex[cronKey]!!
                    val existing = result[idx]
                    result[idx] = existing.copy(collapsedEarlierRuns = existing.collapsedEarlierRuns + 1)
                } else {
                    if (cronKey != null) seenCronTitleIndex[cronKey] = result.size
                    result += DrawerDoneEntry(task)
                }
            }
            result
        }
        val nowMs = System.currentTimeMillis()
        entries.groupBy { classifyDrawerTimeBucket(it.task.finishedAtMs ?: it.task.updatedAtMs, nowMs) }
    }

    val filteredArtifacts = remember(recentArtifacts, artifactFilter, normalizedQuery, taskTitleById) {
        recentArtifacts.filter { art ->
            val matchesType = when (artifactFilter) {
                ArtifactHubFilter.ALL -> true
                ArtifactHubFilter.FILES -> art.type == ArtifactType.FILE
                ArtifactHubFilter.TEXT -> art.type == ArtifactType.TEXT || art.type == ArtifactType.RIKKA_UI
                ArtifactHubFilter.MEDIA -> art.type == ArtifactType.IMAGE || art.type == ArtifactType.VIDEO
                ArtifactHubFilter.LINKS -> art.type == ArtifactType.URL
            }
            if (!matchesType) return@filter false
            if (normalizedQuery.isEmpty()) return@filter true
            art.title.contains(normalizedQuery, ignoreCase = true) ||
                art.description.contains(normalizedQuery, ignoreCase = true) ||
                taskTitleById[art.taskConversationId].orEmpty().contains(normalizedQuery, ignoreCase = true)
        }
    }

    val rikkaUiStateStore = remember(context) { RikkaUiStateStore.getInstance(context) }
    val pinnedWidgets by rikkaUiStateStore.pinnedWidgets.collectAsStateWithLifecycle()
    var activePinnedWidget by remember { mutableStateOf<PinnedRikkaWidget?>(null) }
    var pinsExpanded by rememberSaveable { mutableStateOf(false) }
    val compactHeight = LocalConfiguration.current.screenHeightDp < 560 * LocalDensity.current.fontScale ||
        scratchpadExpanded || pinsExpanded

    ModalDrawerSheet(
        modifier = Modifier
            .widthIn(min = 280.dp, max = 360.dp)
            .fillMaxWidth(0.92f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .then(if (compactHeight) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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

            // 1. Conditional compact "Back to Main Bot" strip ONLY when viewing a Scratchpad or non-main chat
            if (!isInMainBot) {
                Surface(
                    onClick = {
                        onCloseDrawer()
                        navigateToMainBot(navController)
                    },
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 44.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Robot01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.drawer_back_to_main_pill),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = HugeIcons.ArrowRight01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            // 2. Local Quick Filter + 1-Tap Global Search Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    onClick = { if (!searchInputActive) searchInputActive = true },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Search01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (searchInputActive) {
                                LaunchedEffect(Unit) {
                                    searchFocusRequester.requestFocus()
                                    keyboardController?.show()
                                }
                                if (drawerQuery.isEmpty()) {
                                    Text(
                                        text = stringResource(R.string.drawer_search_placeholder),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                BasicTextField(
                                    value = drawerQuery,
                                    onValueChange = { drawerQuery = it },
                                    singleLine = true,
                                    textStyle = MaterialTheme.typography.bodySmall.copy(
                                        color = MaterialTheme.colorScheme.onSurface,
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(
                                        onSearch = {
                                            searchInputActive = false
                                            focusManager.clearFocus(force = true)
                                            keyboardController?.hide()
                                        },
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(searchFocusRequester),
                                )
                            } else {
                                Text(
                                    text = drawerQuery.ifEmpty { stringResource(R.string.drawer_search_placeholder) },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (drawerQuery.isEmpty()) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (drawerQuery.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    drawerQuery = ""
                                    searchInputActive = false
                                    focusManager.clearFocus(force = true)
                                    keyboardController?.hide()
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Cancel01,
                                    contentDescription = stringResource(R.string.accessibility_clear_text),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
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
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = HugeIcons.GlobalSearch,
                            contentDescription = stringResource(R.string.chat_bot_menu_global_search),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
            }

            // 2.5. Pinned `rikka-ui` Micro-App Widgets Strip
            if (pinnedWidgets.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable { pinsExpanded = !pinsExpanded }.padding(horizontal = 4.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Pin,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = stringResource(R.string.drawer_pinned_widgets_label) + " · ${pinnedWidgets.size}",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.weight(1f),
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Icon(
                            imageVector = if (pinsExpanded) HugeIcons.ArrowDown01 else HugeIcons.ArrowRight01,
                            contentDescription = stringResource(if (pinsExpanded) R.string.code_block_collapse else R.string.code_block_expand),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    if (pinsExpanded) Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        pinnedWidgets.forEach { widget ->
                            Surface(
                                onClick = { activePinnedWidget = widget },
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
                                modifier = Modifier.widthIn(max = 206.dp).heightIn(min = 48.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Sparkles,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = widget.title,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. Unified Rounded-Capsule 4-Tab Segmented Selector: 进行中 | 已完成 | 产物 | 例行
            val activeLabel = stringResource(R.string.drawer_tab_active)
            val segItems = listOf(
                PillSegmentItem(
                    label = if (activeTasks.isNotEmpty()) "$activeLabel·${activeTasks.size}" else activeLabel,
                    badgeDotColor = if (awaitingCount > 0) MaterialTheme.colorScheme.tertiary else null,
                    status = if (awaitingCount > 0) stringResource(R.string.drawer_pending_count, awaitingCount) else null,
                    accentUnselectedColor = if (awaitingCount > 0) MaterialTheme.colorScheme.tertiary else null,
                ),
                PillSegmentItem(label = stringResource(R.string.drawer_tab_done)),
                PillSegmentItem(label = stringResource(R.string.drawer_tab_artifacts)),
                PillSegmentItem(label = stringResource(R.string.drawer_tab_routines_short)),
            )
            PillSegmentedControl(
                items = segItems,
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it },
            )

            val scheduleToggleErrorMsg = stringResource(R.string.drawer_toggle_schedule_failed)
            // Main Scrollable Feed Area
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (compactHeight) Modifier.heightIn(min = 220.dp, max = 420.dp) else Modifier.weight(1f)),
                contentPadding = PaddingValues(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (selectedTab) {
                    // Tab 0: 进行中 (Active + Awaiting pinned at top)
                    0 -> {
                        if (filteredActiveTasks.isEmpty()) {
                            item("empty_active") {
                                DrawerEmptyState(
                                    title = stringResource(R.string.drawer_no_running_tasks),
                                    subtitle = stringResource(R.string.drawer_empty_active_subtitle),
                                )
                            }
                        } else {
                            items(filteredActiveTasks, key = { it.conversationId.toString() }) { task ->
                                DrawerActiveTaskCard(
                                    task = task,
                                    isCurrent = current.id == task.conversationId,
                                    artifactCount = artifactCountByTask[task.conversationId] ?: 0,
                                    onClick = {
                                        onCloseDrawer()
                                        navController.navigate(Screen.TaskDetail(task.conversationId.toString()))
                                    },
                                    onSteerClick = if (task.conversationId in steerableTaskIds) {
                                        { steerTarget = task }
                                    } else null,
                                    onCancelClick = { drawerVm.cancelTask(task.conversationId) },
                                )
                            }
                        }
                    }

                    // Tab 1: 已完成 (Time-grouped + Filter Chips + Cron Collapsing + Swipe Delete)
                    1 -> {
                        item("done_filters") {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    DoneTaskFilter.entries.forEach { f ->
                                        val label = when (f) {
                                            DoneTaskFilter.ALL -> stringResource(R.string.drawer_done_filter_all)
                                            DoneTaskFilter.MY_TASKS -> stringResource(R.string.drawer_done_filter_user)
                                            DoneTaskFilter.WITH_ARTIFACTS -> stringResource(R.string.drawer_done_filter_artifacts)
                                            DoneTaskFilter.ISSUES -> stringResource(R.string.drawer_done_filter_issues)
                                        }
                                        FilterChip(
                                            selected = doneFilter == f,
                                            onClick = { doneFilter = f },
                                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                        )
                                    }
                                }
                                if (cancelledCount > 0 && (doneFilter == DoneTaskFilter.ALL || doneFilter == DoneTaskFilter.ISSUES)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        TextButton(
                                            onClick = { drawerVm.clearCancelledTasks(terminalTasks) },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.drawer_done_clear_cancelled, cancelledCount),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (groupedDoneTasks.isEmpty()) {
                            item("empty_done") {
                                DrawerEmptyState(
                                    title = if (terminalTasks.isEmpty()) {
                                        stringResource(R.string.drawer_empty_done_title)
                                    } else {
                                        stringResource(R.string.drawer_empty_done_filtered)
                                    },
                                    subtitle = stringResource(R.string.drawer_empty_done_subtitle),
                                )
                            }
                        } else {
                            DrawerTimeBucket.entries.forEach { bucket ->
                                val bucketItems = groupedDoneTasks[bucket].orEmpty()
                                if (bucketItems.isNotEmpty()) {
                                    item(key = "bucket_${bucket.name}") {
                                        Text(
                                            text = bucket.displayLabel(),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp),
                                        )
                                    }
                                    items(
                                        items = bucketItems,
                                        key = { "done_${it.task.conversationId}" },
                                    ) { entry ->
                                        SwipeToDeleteWrapper(
                                            onRequestDelete = { deleteConfirmTarget = entry.task },
                                        ) {
                                            DrawerCompletedTaskCard(
                                                task = entry.task,
                                                collapsedEarlierRuns = entry.collapsedEarlierRuns,
                                                artifactCount = artifactCountByTask[entry.task.conversationId] ?: 0,
                                                isCurrent = current.id == entry.task.conversationId,
                                                onClick = {
                                                    onCloseDrawer()
                                                    navController.navigate(
                                                        Screen.TaskDetail(entry.task.conversationId.toString())
                                                    )
                                                },
                                                onOpenArtifacts = {
                                                    onCloseDrawer()
                                                    navController.navigate(
                                                        Screen.TaskDetail(
                                                            conversationId = entry.task.conversationId.toString(),
                                                            initialTab = 1,
                                                        )
                                                    )
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Tab 2: 产物 (Artifacts Hub — Claude Duet "Make" Paradigm)
                    2 -> {
                        item("artifact_filters") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ArtifactHubFilter.entries.forEach { f ->
                                    val label = when (f) {
                                        ArtifactHubFilter.ALL -> stringResource(R.string.drawer_artifact_filter_all)
                                        ArtifactHubFilter.FILES -> stringResource(R.string.drawer_artifact_filter_files)
                                        ArtifactHubFilter.TEXT -> stringResource(R.string.drawer_artifact_filter_text)
                                        ArtifactHubFilter.MEDIA -> stringResource(R.string.drawer_artifact_filter_media)
                                        ArtifactHubFilter.LINKS -> stringResource(R.string.drawer_artifact_filter_links)
                                    }
                                    FilterChip(
                                        selected = artifactFilter == f,
                                        onClick = { artifactFilter = f },
                                        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                    )
                                }
                            }
                        }

                        if (filteredArtifacts.isEmpty()) {
                            item("empty_artifacts") {
                                DrawerEmptyState(
                                    title = stringResource(R.string.drawer_empty_artifacts_title),
                                    subtitle = stringResource(R.string.drawer_empty_artifacts_subtitle),
                                )
                            }
                        } else {
                            items(
                                items = filteredArtifacts,
                                key = { "hub_art_${it.id}" },
                            ) { artifact ->
                                SwipeToDeleteWrapper(
                                    onRequestDelete = { deleteArtifactConfirmTarget = artifact },
                                ) {
                                    DrawerArtifactCard(
                                        artifact = artifact,
                                        taskTitle = taskTitleById[artifact.taskConversationId],
                                        onClick = {
                                            onCloseDrawer()
                                            navController.navigate(Screen.ArtifactViewer(artifactId = artifact.id))
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // Tab 3: 例行 (Scheduled Jobs & Event Workflows)
                    else -> {
                        val filteredJobs = if (normalizedQuery.isEmpty()) scheduledJobs else scheduledJobs.filter {
                            it.name.contains(normalizedQuery, ignoreCase = true)
                        }
                        val filteredWorkflows = if (normalizedQuery.isEmpty()) workflows else workflows.filter {
                            it.entity.name.contains(normalizedQuery, ignoreCase = true) ||
                                it.entity.description.orEmpty().contains(normalizedQuery, ignoreCase = true)
                        }
                        if (filteredJobs.isEmpty() && filteredWorkflows.isEmpty()) {
                            item("empty_routines") {
                                DrawerEmptyState(
                                    title = stringResource(R.string.drawer_empty_routines_title),
                                    subtitle = stringResource(R.string.drawer_empty_routines_subtitle),
                                )
                            }
                        } else {
                            if (filteredJobs.isNotEmpty()) {
                                item("hdr_jobs") {
                                    Text(
                                        text = stringResource(R.string.setting_routines_scheduled_jobs_header, filteredJobs.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                                items(filteredJobs, key = { "job_${it.id}" }) { job ->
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
                            if (filteredWorkflows.isNotEmpty()) {
                                item("hdr_wf") {
                                    Text(
                                        text = stringResource(R.string.setting_routines_workflows_header, filteredWorkflows.size),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                    )
                                }
                                items(filteredWorkflows, key = { "wf_${it.entity.id}" }) { wf ->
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
            // 5. Collapsible Temporary Chat (Scratchpad) Section — zero-LLM first-message titles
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
                                drawerVm.createScratchpad { newId ->
                                    onCloseDrawer()
                                    navigateToChatPage(navController, newId)
                                }
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Add01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    text = stringResource(R.string.drawer_scratchpad_new),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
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
                                            .padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = pad.title.ifBlank { scratchpadDefaultTitle },
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconButton(
                                            onClick = { drawerVm.requestRenameTaskSession(pad) },
                                            modifier = Modifier.size(36.dp),
                                        ) {
                                            Icon(
                                                imageVector = HugeIcons.PencilEdit01,
                                                contentDescription = stringResource(R.string.drawer_scratchpad_rename),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(15.dp),
                                            )
                                        }
                                        IconButton(
                                            onClick = { deleteConfirmTarget = pad },
                                            modifier = Modifier.size(36.dp),
                                        ) {
                                            Icon(
                                                imageVector = HugeIcons.Delete01,
                                                contentDescription = stringResource(R.string.delete),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(15.dp),
                                            )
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

            // 6. Accessible 4-Item Labeled Footer Bar (≥48dp touch height, zero icon-only ambiguity)
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                DrawerFooterButton(
                    icon = HugeIcons.Package,
                    label = stringResource(R.string.drawer_footer_skills),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.Skills)
                    },
                )
                DrawerFooterButton(
                    icon = HugeIcons.InLove,
                    label = stringResource(R.string.drawer_footer_favorites),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.Favorite)
                    },
                )
                DrawerFooterButton(
                    icon = HugeIcons.TransactionHistory,
                    label = stringResource(R.string.drawer_footer_history),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.History())
                    },
                )
                DrawerFooterButton(
                    icon = HugeIcons.Settings03,
                    label = stringResource(R.string.drawer_footer_settings),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onCloseDrawer()
                        navController.navigate(Screen.Setting)
                    },
                )
            }
        }
    }

    // Live interactive sheet for a pinned `rikka-ui` micro-app widget
    activePinnedWidget?.let { widget ->
        ModalBottomSheet(
            onDismissRequest = { activePinnedWidget = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Sparkles,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = widget.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(
                        onClick = {
                            rikkaUiStateStore.unpinWidget(widget.id)
                            activePinnedWidget = null
                            toaster.show(context.getString(R.string.rikka_ui_unpinned_toast), type = ToastType.Normal)
                        },
                    ) {
                        Icon(
                            imageVector = HugeIcons.PinOff,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.rikka_ui_unpin_widget))
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    RikkaUiView(
                        source = widget.source,
                        streaming = false,
                        allowMediaQueryNetwork = false,
                        onClickCitation = {},
                        renderMarkdown = { md -> MarkdownBlock(content = md) },
                        surfaceKey = widget.surfaceKey ?: widget.id,
                        pinnedId = widget.id,
                        media = widget.media,
                        viewerId = widget.conversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    // Steer running task directly from Drawer
    steerTarget?.let { target ->
        SteerTaskDialog(
            taskTitle = target.title.ifBlank { stringResource(R.string.bot_background_task) },
            onDismiss = { steerTarget = null },
            onSubmit = { text ->
                steerTarget = null
                drawerVm.steerTask(target.conversationId, text) { sent ->
                    toaster.show(
                        context.getString(
                            if (sent) R.string.bot_toast_steer_sent else R.string.bot_toast_steer_unavailable
                        ),
                        type = if (sent) ToastType.Success else ToastType.Warning,
                    )
                }
            },
        )
    }

    // Confirm single artifact deletion from Artifacts Hub
    deleteArtifactConfirmTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteArtifactConfirmTarget = null },
            title = { Text(stringResource(R.string.drawer_delete_artifact_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.drawer_delete_artifact_message,
                        target.title.ifBlank { target.id },
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteArtifactConfirmTarget = null
                        drawerVm.deleteArtifact(target)
                        toaster.show(context.getString(R.string.artifact_viewer_deleted), type = ToastType.Success)
                    },
                ) {
                    Text(
                        text = stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteArtifactConfirmTarget = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    // Rename conversation / scratchpad dialog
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
        val isScratchpad = target.sessionKind == SessionKind.SCRATCHPAD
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
private fun DrawerTimeBucket.displayLabel(): String = when (this) {
    DrawerTimeBucket.TODAY -> stringResource(R.string.drawer_done_group_today)
    DrawerTimeBucket.YESTERDAY -> stringResource(R.string.drawer_done_group_yesterday)
    DrawerTimeBucket.PAST_WEEK -> stringResource(R.string.drawer_done_group_week)
    DrawerTimeBucket.EARLIER -> stringResource(R.string.drawer_done_group_older)
}

private fun classifyDrawerTimeBucket(timestampMs: Long, nowMs: Long): DrawerTimeBucket {
    val cal = Calendar.getInstance().apply {
        timeInMillis = nowMs
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }
    val todayStart = cal.timeInMillis
    val yesterdayStart = todayStart - 24L * 60 * 60 * 1000
    val weekStart = todayStart - 7L * 24 * 60 * 60 * 1000
    return when {
        timestampMs >= todayStart -> DrawerTimeBucket.TODAY
        timestampMs >= yesterdayStart -> DrawerTimeBucket.YESTERDAY
        timestampMs >= weekStart -> DrawerTimeBucket.PAST_WEEK
        else -> DrawerTimeBucket.EARLIER
    }
}

@Composable
private fun formatDrawerRelativeTime(timestampMs: Long): String {
    val nowMs = System.currentTimeMillis()
    val diffMs = (nowMs - timestampMs).coerceAtLeast(0L)
    val diffMinutes = diffMs / 60_000L
    val diffHours = diffMs / 3_600_000L
    return when {
        diffMinutes < 1L -> stringResource(R.string.drawer_time_just_now)
        diffMinutes < 60L -> stringResource(R.string.drawer_time_minutes_ago, diffMinutes.toInt())
        diffHours < 24L -> stringResource(R.string.drawer_time_hours_ago, diffHours.toInt())
        else -> remember(timestampMs) {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(timestampMs))
        }
    }
}

@Composable
private fun DrawerActiveTaskCard(
    task: TaskSession,
    isCurrent: Boolean,
    artifactCount: Int,
    onClick: () -> Unit,
    onSteerClick: (() -> Unit)?,
    onCancelClick: () -> Unit,
) {
    val chatService = koinInject<ChatService>()
    val liveStatus by remember(task.conversationId) {
        chatService.getProcessingStatusFlow(task.conversationId)
    }.collectAsStateWithLifecycle()

    val nowMs = rememberLiveNowMillis(active = true)
    val durationMs = (nowMs - task.createdAtMs).coerceAtLeast(0L)
    val (contextTokens, contextWindow) = rememberTaskContextUsage(task)
    val statusColor = taskStatusColor(task.status)
    val isAwaiting = task.status.isAwaiting

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = when {
            isAwaiting -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
            isCurrent -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = if (isAwaiting) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f))
        } else null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (isAwaiting) {
                    Icon(
                        imageVector = HugeIcons.Alert01,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(15.dp),
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(13.dp),
                        strokeWidth = 2.dp,
                        color = statusColor,
                    )
                }
                Text(
                    text = task.title.ifBlank { stringResource(R.string.bot_unnamed_task) },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (artifactCount > 0) {
                    DrawerArtifactCountBadge(count = artifactCount)
                }
            }

            val detailLine = when {
                isAwaiting -> task.pendingEscalation?.question?.takeIf { it.isNotBlank() }
                    ?: task.pendingEscalation?.blockingReason?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.drawer_awaiting_fallback)
                !liveStatus.isNullOrBlank() -> liveStatus
                else -> null
            }
            if (!detailLine.isNullOrBlank()) {
                Text(
                    text = detailLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isAwaiting) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = buildString {
                        append(task.status.displayLabel())
                        if (contextTokens > 0L) {
                            append(" · ")
                            append(formatContextUsage(contextTokens, contextWindow))
                        }
                        append(" · ")
                        append(formatDurationMs(durationMs))
                    },
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = statusColor,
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
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.PencilEdit01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = stringResource(R.string.bot_task_steer_button),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onCancelClick,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.StopCircle,
                        contentDescription = stringResource(R.string.drawer_stop_task),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SwipeToDeleteWrapper(
    onRequestDelete: () -> Unit,
    content: @Composable () -> Unit,
) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                onRequestDelete()
            }
            false // Keep row settled until user confirms deletion
        }
    )
    SwipeToDismissBox(
        state = dismissState,
        enableDismissFromStartToEnd = false,
        enableDismissFromEndToStart = true,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    imageVector = HugeIcons.Delete01,
                    contentDescription = stringResource(R.string.drawer_delete_record),
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
        content = { content() },
    )
}

@Composable
private fun DrawerCompletedTaskCard(
    task: TaskSession,
    collapsedEarlierRuns: Int,
    artifactCount: Int,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onOpenArtifacts: () -> Unit,
) {
    val statusColor = taskStatusColor(task.status)
    val triggerLabel = when (task.triggerSource) {
        TaskTriggerSource.USER_DISPATCH -> stringResource(R.string.bot_trigger_user_dispatch_short)
        TaskTriggerSource.CRON -> stringResource(R.string.bot_trigger_cron_short)
        TaskTriggerSource.WORKFLOW -> stringResource(R.string.bot_trigger_workflow)
        TaskTriggerSource.TELEGRAM -> "TG"
        TaskTriggerSource.EXTERNAL -> stringResource(R.string.bot_trigger_external_short)
    }
    val timeStr = formatDrawerRelativeTime(task.finishedAtMs ?: task.updatedAtMs)
    val (contextTokens, contextWindow) = rememberTaskContextUsage(task)
    val isFailed = task.status == TaskSessionStatus.FAILED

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
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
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
                if (artifactCount > 0) {
                    DrawerArtifactCountBadge(
                        count = artifactCount,
                        onClick = onOpenArtifacts,
                    )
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = buildString {
                            append(triggerLabel)
                            if (contextTokens > 0L) {
                                append(" · ")
                                append(formatContextUsage(contextTokens, contextWindow))
                            }
                            append(" · ")
                            append(timeStr)
                            if (collapsedEarlierRuns > 0) {
                                append(" · ")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = if (isFailed) statusColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (collapsedEarlierRuns > 0) {
                        Text(
                            text = stringResource(R.string.drawer_cron_collapsed_runs, collapsedEarlierRuns),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                        )
                    }
                }
                if (isFailed) {
                    Surface(
                        onClick = onClick,
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Refresh03,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(11.dp),
                            )
                            Text(
                                text = stringResource(R.string.drawer_task_retry),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerArtifactCountBadge(
    count: Int,
    onClick: (() -> Unit)? = null,
) {
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Sparkles,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(11.dp),
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            content = content,
        )
    } else {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            content = content,
        )
    }
}

@Composable
private fun DrawerArtifactCard(
    artifact: TaskArtifact,
    taskTitle: String?,
    onClick: () -> Unit,
) {
    val timeStr = formatDrawerRelativeTime(artifact.createdAtMs)
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                ) {
                    Box(
                        modifier = Modifier.padding(5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = artifact.type.icon(),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                Text(
                    text = artifact.title.ifBlank { artifact.type.displayLabel() },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = artifact.type.displayLabel(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            if (artifact.description.isNotBlank()) {
                Text(
                    text = artifact.description,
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
                    text = taskTitle?.takeIf { it.isNotBlank() } ?: stringResource(R.string.bot_background_task),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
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
private fun DrawerFooterButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp),
        color = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(19.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
