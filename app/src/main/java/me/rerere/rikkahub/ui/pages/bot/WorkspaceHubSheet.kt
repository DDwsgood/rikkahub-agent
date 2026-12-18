package me.rerere.rikkahub.ui.pages.bot

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Bash
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Share08
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.WorkspacePublicExport
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceFileType
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalSessionManager
import me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalTabsState
import me.rerere.rikkahub.ui.pages.extensions.workspace.detectFileType
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.workspace.BackgroundStatus
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceSdcardMode
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/**
 * Unified Bot Workspace Hub bottom sheet with 3 tabs:
 * 1) Status: PRoot readiness, SDCard mount mode, 1-click core rootfs install/repair
 * 2) Files & Artifacts: Recent TaskArtifacts strip + `/workspace` file browser with SAF export & editor
 * 3) Processes & Terminal: Live interactive terminal tabs + background shell processes + quick terminal launch
 */
@Composable
fun WorkspaceHubSheet(
    workspaceId: String?,
    onDismissRequest: () -> Unit,
) {
    val workspaceRepo = koinInject<WorkspaceRepository>()
    val taskArtifactRepo = koinInject<TaskArtifactRepository>()
    val terminalManager = koinInject<WorkspaceTerminalSessionManager>()
    val settingsStore = koinInject<SettingsStore>()
    val appScope = koinInject<me.rerere.rikkahub.AppScope>()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val workspaces by workspaceRepo.listFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    // Perf #4: Lightweight metadata-only recent artifact query (never pulls HTML/text blobs).
    val recentArtifacts by taskArtifactRepo.observeRecentMeta(16)
        .collectAsStateWithLifecycle(initialValue = emptyList())

    val defaultBoundId = remember(settings) {
        settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }?.workspaceId?.toString()
    }
    // Never silently borrow an unrelated workspace when the assistant is explicitly unbound.
    val activeWorkspace = remember(workspaceId, defaultBoundId, workspaces) {
        val targetId = workspaceId ?: defaultBoundId
        if (targetId == null) null else workspaces.firstOrNull { it.id == targetId }
    }

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var refreshTick by remember { mutableIntStateOf(0) }

    // Tab 1 state: mount mode, truthful tool probe, non-destructive install & confirmed rebuild
    var sdcardMode by remember(activeWorkspace?.id) { mutableStateOf(WorkspaceSdcardMode.NONE) }
    var sharedDirEnabled by remember(activeWorkspace?.id) { mutableStateOf(false) }
    var toolProbe by remember(activeWorkspace?.id) { mutableStateOf<WorkspaceRepository.CoreToolsProbeResult?>(null) }
    var isProbing by remember { mutableStateOf(false) }
    var isInstallingToolchain by remember { mutableStateOf(false) }
    var isInstallingCore by remember { mutableStateOf(false) }
    var installProgress by remember { mutableStateOf<RootfsInstallProgress?>(null) }
    var installError by remember { mutableStateOf<String?>(null) }
    var showConfirmRebuildDialog by remember { mutableStateOf(false) }

    LaunchedEffect(activeWorkspace?.id, activeWorkspace?.sdcardMode, activeWorkspace?.shellStatus, refreshTick) {
        val ws = activeWorkspace ?: return@LaunchedEffect
        sdcardMode = runCatching { workspaceRepo.effectiveSdcardMode(ws) }.getOrDefault(ws.sdcardModeEnum())
        sharedDirEnabled = runCatching { workspaceRepo.isSharedDirEnabled(ws.id) }.getOrDefault(false)
        isProbing = true
        toolProbe = runCatching { workspaceRepo.probeCoreTools(ws.id) }.getOrNull()
        isProbing = false
    }

    // Tab 2 state: `/workspace` directory browser
    var currentPath by remember(activeWorkspace?.id) { mutableStateOf("") }
    var fileEntries by remember(activeWorkspace?.id) { mutableStateOf<List<WorkspaceFileEntry>>(emptyList()) }
    var filesLoading by remember(activeWorkspace?.id) { mutableStateOf(false) }
    var filesError by remember(activeWorkspace?.id) { mutableStateOf<String?>(null) }
    var previewImageUri by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedTab, activeWorkspace?.id, currentPath, refreshTick) {
        val ws = activeWorkspace
        if (selectedTab != 1 || ws == null) return@LaunchedEffect
        filesLoading = true
        filesError = null
        runCatching {
            workspaceRepo.listFiles(ws.id, WorkspaceStorageArea.FILES, currentPath)
        }.onSuccess { list ->
            fileEntries = list
            filesLoading = false
        }.onFailure { err ->
            filesError = err.message ?: context.getString(R.string.workspace_hub_err_read_dir)
            filesLoading = false
        }
    }

    var safExportEntry by remember { mutableStateOf<WorkspaceFileEntry?>(null) }
    val safExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val entry = safExportEntry.also { safExportEntry = null } ?: return@rememberLauncherForActivityResult
        val ws = activeWorkspace ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val out = context.contentResolver.openOutputStream(uri)
                    ?: error(context.getString(R.string.workspace_hub_err_open_stream))
                workspaceRepo.exportFile(ws.id, WorkspaceStorageArea.FILES, entry.path, out)
            }.onSuccess {
                toaster.show(
                    context.getString(R.string.workspace_hub_toast_exported, entry.name),
                    type = ToastType.Success,
                )
            }.onFailure { err ->
                toaster.show(
                    err.message ?: context.getString(R.string.workspace_hub_toast_export_failed),
                    type = ToastType.Error,
                )
            }
        }
    }

    fun stageAndRun(entry: WorkspaceFileEntry, onReady: (java.io.File) -> Unit) {
        val ws = activeWorkspace ?: return
        scope.launch {
            runCatching {
                WorkspacePublicExport.stageToRestrictedShareCacheSuspend(
                    context = context,
                    fileName = entry.name,
                ) { out ->
                    workspaceRepo.exportFile(ws.id, WorkspaceStorageArea.FILES, entry.path, out)
                }
            }.onSuccess(onReady).onFailure { err ->
                toaster.show(
                    err.message ?: context.getString(R.string.workspace_hub_toast_open_failed),
                    type = ToastType.Error,
                )
            }
        }
    }

    // Tab 3 state: live terminal tabs + background shell processes
    val terminalTabsFlow = remember(activeWorkspace?.root) {
        val root = activeWorkspace?.root
        if (root != null) terminalManager.observeWorkspace(root) else flowOf(WorkspaceTerminalTabsState())
    }
    val terminalTabsState by terminalTabsFlow.collectAsStateWithLifecycle(
        initialValue = WorkspaceTerminalTabsState(),
    )
    var backgroundProcesses by remember(activeWorkspace?.id) {
        mutableStateOf<List<BackgroundStatus>>(emptyList())
    }
    var processesLoading by remember { mutableStateOf(false) }

    LaunchedEffect(selectedTab, activeWorkspace?.id, refreshTick) {
        val ws = activeWorkspace
        if (selectedTab != 2 || ws == null) return@LaunchedEffect
        processesLoading = true
        backgroundProcesses = runCatching { workspaceRepo.listBackground(ws.id) }.getOrDefault(emptyList())
        processesLoading = false
    }

    fun triggerProbeCheck() {
        val ws = activeWorkspace ?: return
        if (isProbing || isInstallingCore || isInstallingToolchain) return
        scope.launch {
            isProbing = true
            installError = null
            toolProbe = runCatching { workspaceRepo.probeCoreTools(ws.id) }.getOrNull()
            isProbing = false
            val missing = toolProbe?.missingTools.orEmpty()
            toaster.show(
                when {
                    toolProbe?.rootfsReady != true -> context.getString(R.string.workspace_hub_probe_not_ready)
                    missing.isEmpty() -> context.getString(R.string.workspace_hub_probe_all_ok)
                    else -> context.getString(
                        R.string.workspace_hub_probe_missing,
                        missing.size,
                        missing.joinToString(", "),
                    )
                },
                type = if (toolProbe?.rootfsReady == true && missing.isEmpty()) ToastType.Success else ToastType.Normal,
            )
        }
    }

    fun triggerInstallMissingToolchain() {
        val ws = activeWorkspace ?: return
        if (isInstallingToolchain || isInstallingCore) return
        appScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
            isInstallingToolchain = true
            installError = null
            val res = workspaceRepo.installMissingToolchain(ws.id)
            res.onSuccess { msg ->
                toaster.show(msg, type = ToastType.Success)
                refreshTick++
            }.onFailure { err ->
                installError = err.message ?: context.getString(R.string.workspace_hub_toolchain_err_net)
                toaster.show(
                    context.getString(R.string.workspace_hub_toolchain_toast_failed),
                    type = ToastType.Error,
                )
            }
            isInstallingToolchain = false
        }
    }

    fun triggerCoreInstallOrRepair() {
        if (isInstallingCore) return
        appScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
            isInstallingCore = true
            installError = null
            installProgress = null
            try {
                val target = activeWorkspace ?: workspaceRepo.create("Bot Workspace")
                val parsedId = runCatching { Uuid.parse(target.id) }.getOrNull()
                if (parsedId != null) {
                    settingsStore.update { cur ->
                        cur.copy(
                            assistants = cur.assistants.map { assistant ->
                                if (assistant.id == DEFAULT_ASSISTANT_ID && assistant.workspaceId == null) {
                                    assistant.copy(workspaceId = parsedId)
                                } else {
                                    assistant
                                }
                            },
                        )
                    }
                }
                val ok = workspaceRepo.installCoreRootfs(
                    id = target.id,
                    context = context,
                    onProgress = { installProgress = it },
                )
                if (ok) {
                    settingsStore.update { it.copy(prootSetupCompleted = true) }
                    installProgress = null
                    val toolchainRes = workspaceRepo.installMissingToolchain(target.id)
                    toolchainRes.onSuccess { summary ->
                        if (summary.startsWith("部分完成")) {
                            installError = summary
                            toaster.show(summary, type = ToastType.Warning)
                        } else {
                            toaster.show(
                                context.getString(R.string.workspace_hub_core_ready),
                                type = ToastType.Success,
                            )
                        }
                    }.onFailure { err ->
                        val msg = "PRoot 基础环境已就绪，但实用包预装未完成：${err.message.orEmpty()}"
                        installError = msg
                        toaster.show(msg, type = ToastType.Warning)
                    }
                    refreshTick++
                } else {
                    installError = context.getString(R.string.workspace_hub_err_no_target)
                }
            } catch (e: Throwable) {
                installError = e.message ?: context.getString(R.string.workspace_hub_install_err_net)
                toaster.show(
                    context.getString(R.string.workspace_hub_core_install_failed),
                    type = ToastType.Error,
                )
            } finally {
                isInstallingCore = false
            }
        }
    }

    val isBusyInstalling = isInstallingCore || isInstallingToolchain
    ModalBottomSheet(
        onDismissRequest = {
            if (!isBusyInstalling) onDismissRequest()
        },
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Expanded,
            enabledValues = if (isBusyInstalling) setOf(SheetValue.Expanded) else setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Sheet Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.ComputerTerminal01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.workspace_hub_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = activeWorkspace?.let { "${it.name} · /workspace" }
                            ?: stringResource(R.string.workspace_hub_no_default),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { refreshTick++ }) {
                    Icon(
                        HugeIcons.Refresh01,
                        contentDescription = stringResource(R.string.workspace_hub_refresh),
                    )
                }
            }

            // 3-Tab Segmented Switcher
            val tabs = listOf(
                stringResource(R.string.workspace_hub_tab_status),
                stringResource(R.string.workspace_hub_tab_files),
                stringResource(R.string.workspace_hub_tab_processes),
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                tabs.forEachIndexed { index, label ->
                    SegmentedButton(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = tabs.size),
                    ) {
                        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            when (selectedTab) {
                0 -> WorkspaceHubStatusTab(
                    workspace = activeWorkspace,
                    sdcardMode = sdcardMode,
                    sharedDirEnabled = sharedDirEnabled,
                    toolProbe = toolProbe,
                    isProbing = isProbing,
                    isInstallingToolchain = isInstallingToolchain,
                    isInstalling = isInstallingCore,
                    installProgress = installProgress,
                    installError = installError,
                    onProbeCheck = ::triggerProbeCheck,
                    onInstallMissingToolchain = ::triggerInstallMissingToolchain,
                    onInstallFresh = ::triggerCoreInstallOrRepair,
                    onRequestRebuild = { showConfirmRebuildDialog = true },
                    onOpenAllWorkspaces = {
                        if (!isBusyInstalling) {
                            onDismissRequest()
                            navController.navigate(Screen.Workspaces)
                        }
                    },
                    onOpenWorkspaceDetail = activeWorkspace?.let { ws ->
                        {
                            if (!isBusyInstalling) {
                                onDismissRequest()
                                navController.navigate(Screen.WorkspaceDetail(ws.id))
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )

                1 -> WorkspaceHubFilesTab(
                    workspace = activeWorkspace,
                    recentArtifacts = recentArtifacts,
                    currentPath = currentPath,
                    entries = fileEntries,
                    loading = filesLoading,
                    error = filesError,
                    onNavigateUp = {
                        currentPath = currentPath.substringBeforeLast('/', missingDelimiterValue = "")
                    },
                    onClickArtifact = { artifact ->
                        if (!isBusyInstalling) {
                            onDismissRequest()
                            navController.navigate(Screen.TaskDetail(artifact.taskConversationId.toString()))
                        }
                    },
                    onOpenEntry = { entry ->
                        val ws = activeWorkspace
                        if (ws != null) {
                            if (entry.isDirectory) {
                                currentPath = entry.path
                            } else {
                                when (entry.detectFileType()) {
                                    WorkspaceFileType.TEXT -> {
                                        if (!isBusyInstalling) {
                                            onDismissRequest()
                                            navController.navigate(
                                                Screen.WorkspaceFileEditor(
                                                    ws.id,
                                                    WorkspaceStorageArea.FILES.name,
                                                    entry.path,
                                                )
                                            )
                                        }
                                    }

                                    WorkspaceFileType.IMAGE -> stageAndRun(entry) { file ->
                                        previewImageUri = file.absolutePath
                                    }

                                    WorkspaceFileType.OTHER -> stageAndRun(entry) { file ->
                                        if (!WorkspacePublicExport.openCachedFileExternally(context, file)) {
                                            toaster.show(
                                                context.getString(R.string.workspace_hub_no_external_app),
                                                type = ToastType.Warning,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onExportSaf = { entry ->
                        safExportEntry = entry
                        safExportLauncher.launch(entry.name)
                    },
                    onOpenExternal = { entry ->
                        stageAndRun(entry) { file ->
                            if (!WorkspacePublicExport.openCachedFileExternally(context, file)) {
                                toaster.show(
                                    context.getString(R.string.workspace_hub_no_external_app),
                                    type = ToastType.Warning,
                                )
                            }
                        }
                    },
                    onShareEntry = { entry ->
                        stageAndRun(entry) { file ->
                            if (!WorkspacePublicExport.shareCachedFile(context, file)) {
                                toaster.show(
                                    context.getString(R.string.workspace_hub_share_failed),
                                    type = ToastType.Warning,
                                )
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )

                2 -> WorkspaceHubProcessesTab(
                    workspace = activeWorkspace,
                    terminalTabsState = terminalTabsState,
                    backgroundProcesses = backgroundProcesses,
                    loading = processesLoading,
                    onCloseTerminalTab = { tabId ->
                        activeWorkspace?.root?.let { root ->
                            terminalManager.closeTab(root, tabId)
                        }
                    },
                    onKillBackgroundProcess = { taskId ->
                        val ws = activeWorkspace
                        if (ws != null) {
                            scope.launch {
                                val killed = runCatching { workspaceRepo.killBackground(ws.id, taskId) }
                                    .getOrDefault(false)
                                toaster.show(
                                    if (killed) {
                                        context.getString(R.string.workspace_hub_proc_killed, taskId)
                                    } else {
                                        context.getString(R.string.workspace_hub_proc_exited)
                                    },
                                    type = if (killed) ToastType.Success else ToastType.Warning,
                                )
                                refreshTick++
                            }
                        }
                    },
                    onLaunchTerminal = activeWorkspace?.let { ws ->
                        {
                            if (!isBusyInstalling) {
                                onDismissRequest()
                                navController.navigate(Screen.WorkspaceTerminal(ws.id))
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    previewImageUri?.let { uri ->
        ImagePreviewDialog(
            images = listOf(uri),
            onDismissRequest = { previewImageUri = null },
        )
    }

    if (showConfirmRebuildDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmRebuildDialog = false },
            title = { Text(stringResource(R.string.proot_rebuild_confirm_title)) },
            text = {
                Text(stringResource(R.string.proot_rebuild_confirm_body_hub))
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmRebuildDialog = false
                        triggerCoreInstallOrRepair()
                    },
                ) {
                    Text(stringResource(R.string.proot_rebuild_confirm_button))
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmRebuildDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkspaceHubStatusTab(
    workspace: WorkspaceEntity?,
    sdcardMode: WorkspaceSdcardMode,
    sharedDirEnabled: Boolean,
    toolProbe: WorkspaceRepository.CoreToolsProbeResult?,
    isProbing: Boolean,
    isInstallingToolchain: Boolean,
    isInstalling: Boolean,
    installProgress: RootfsInstallProgress?,
    installError: String?,
    onProbeCheck: () -> Unit,
    onInstallMissingToolchain: () -> Unit,
    onInstallFresh: () -> Unit,
    onRequestRebuild: () -> Unit,
    onOpenAllWorkspaces: () -> Unit,
    onOpenWorkspaceDetail: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val shellStatus = remember(workspace?.shellStatus) {
        workspace?.shellStatus?.let {
            runCatching { WorkspaceShellStatus.valueOf(it) }.getOrNull()
        } ?: WorkspaceShellStatus.DISABLED
    }
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val (statusLabel, statusBg, statusFg) = when {
        isInstalling || shellStatus == WorkspaceShellStatus.INSTALLING -> Triple(
            stringResource(R.string.workspace_hub_status_installing),
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )

        shellStatus == WorkspaceShellStatus.READY -> Triple(
            stringResource(R.string.proot_onboarding_ready),
            if (isDark) Color(0xFF143824) else Color(0xFFDCFCE7),
            if (isDark) Color(0xFF4ADE80) else Color(0xFF15803D),
        )

        shellStatus == WorkspaceShellStatus.BROKEN -> Triple(
            stringResource(R.string.workspace_hub_status_broken),
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )

        else -> Triple(
            stringResource(R.string.workspace_hub_status_not_installed),
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = workspace?.name ?: stringResource(R.string.setting_cap_ws_uninit),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = workspace?.let { stringResource(R.string.workspace_hub_root_dir, it.root) }
                                ?: stringResource(R.string.workspace_hub_tap_to_init),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = statusBg,
                    ) {
                        Text(
                            text = "PRoot · $statusLabel",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = statusFg,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                StatusKeyValueRow(
                    label = stringResource(R.string.workspace_hub_sdcard_policy),
                    value = stringResource(
                        when (sdcardMode) {
                            WorkspaceSdcardMode.NONE -> R.string.workspace_hub_sdcard_none
                            WorkspaceSdcardMode.READ_ONLY -> R.string.workspace_hub_sdcard_ro
                            WorkspaceSdcardMode.READ_WRITE -> R.string.workspace_hub_sdcard_rw
                        },
                    ),
                )
                StatusKeyValueRow(
                    label = stringResource(R.string.workspace_hub_shared_dir),
                    value = stringResource(
                        if (sharedDirEnabled) R.string.workspace_hub_enabled else R.string.workspace_hub_disabled,
                    ),
                )

                if (toolProbe != null && workspace != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    Text(
                        text = if (toolProbe.rootfsReady) {
                            stringResource(
                                R.string.workspace_hub_tools_detected,
                                toolProbe.installedTools.size,
                                toolProbe.installedTools.size + toolProbe.missingTools.size,
                            )
                        } else {
                            stringResource(R.string.workspace_hub_rootfs_not_installed)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        toolProbe.installedTools.forEach { bin ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
                            ) {
                                Text(
                                    text = stringResource(R.string.workspace_hub_tool_installed_tag, bin),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                        toolProbe.missingTools.forEach { bin ->
                            val manualOnly = bin in toolProbe.manualOnlyMissingTools
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            ) {
                                Text(
                                    text = stringResource(
                                        if (manualOnly) {
                                            R.string.workspace_hub_tool_manual_tag
                                        } else {
                                            R.string.workspace_hub_tool_installable_tag
                                        },
                                        bin,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }

                if (isInstalling && installProgress != null) {
                    CoreRootfsProgressBar(progress = installProgress)
                } else if (isInstalling || isInstallingToolchain || isProbing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                if (!installError.isNullOrBlank()) {
                    Text(
                        text = installError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (shellStatus == WorkspaceShellStatus.READY && workspace != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onProbeCheck,
                            enabled = !isInstalling && !isInstallingToolchain && !isProbing,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                stringResource(R.string.workspace_hub_btn_check_env),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (toolProbe?.missingTools?.isNotEmpty() == true) {
                            Button(
                                onClick = onInstallMissingToolchain,
                                enabled = !isInstalling && !isInstallingToolchain && !isProbing,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (isInstallingToolchain) {
                                            R.string.workspace_hub_btn_installing_tools
                                        } else {
                                            R.string.workspace_hub_btn_install_tools
                                        },
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = onRequestRebuild,
                        enabled = !isInstalling && !isInstallingToolchain,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Bash,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(
                                if (isInstalling) {
                                    R.string.workspace_hub_btn_rebuilding
                                } else {
                                    R.string.workspace_hub_btn_rebuild
                                },
                            ),
                        )
                    }
                } else {
                    Button(
                        onClick = onInstallFresh,
                        enabled = !isInstalling && !isInstallingToolchain,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Bash,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(
                                when {
                                    isInstalling -> R.string.workspace_hub_btn_installing_base
                                    workspace == null -> R.string.workspace_hub_btn_create_default
                                    else -> R.string.workspace_hub_btn_install_base
                                },
                            ),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onOpenAllWorkspaces,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    stringResource(R.string.workspace_hub_btn_all_workspaces),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onOpenWorkspaceDetail != null) {
                FilledTonalButton(
                    onClick = onOpenWorkspaceDetail,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        stringResource(R.string.workspace_hub_btn_mounts_details),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun WorkspaceHubFilesTab(
    workspace: WorkspaceEntity?,
    recentArtifacts: List<TaskArtifact>,
    currentPath: String,
    entries: List<WorkspaceFileEntry>,
    loading: Boolean,
    error: String?,
    onNavigateUp: () -> Unit,
    onClickArtifact: (TaskArtifact) -> Unit,
    onOpenEntry: (WorkspaceFileEntry) -> Unit,
    onExportSaf: (WorkspaceFileEntry) -> Unit,
    onOpenExternal: (WorkspaceFileEntry) -> Unit,
    onShareEntry: (WorkspaceFileEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Recent TaskArtifacts horizontal strip
        if (recentArtifacts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.workspace_hub_recent_artifacts, recentArtifacts.size),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(end = 4.dp),
                ) {
                    items(recentArtifacts, key = { it.id }) { artifact ->
                        Surface(
                            modifier = Modifier
                                .width(184.dp)
                                .clickable { onClickArtifact(artifact) },
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = artifact.type.icon(),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = artifact.type.displayLabel(),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                                Text(
                                    text = artifact.title.ifBlank {
                                        stringResource(R.string.rich_block_artifact_id, artifact.id.take(8))
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = artifact.description.ifBlank {
                                        artifact.uriOrPath.orEmpty().ifBlank {
                                            stringResource(R.string.workspace_hub_tap_source_task)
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
                }
            }
        }

        // Workspace directory breadcrumb bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (currentPath.isNotBlank()) {
                OutlinedButton(
                    onClick = onNavigateUp,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.ArrowTurnBackward,
                        contentDescription = stringResource(R.string.workspace_hub_parent_dir),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            Surface(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Text(
                    text = "/workspace/$currentPath".trimEnd('/'),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }

        when {
            workspace == null -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.workspace_hub_init_in_status_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            loading -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            error != null -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(12.dp),
            ) {
                Text(text = error, color = MaterialTheme.colorScheme.error)
            }

            entries.isEmpty() -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.workspace_hub_dir_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            else -> LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(entries, key = { it.path }) { entry ->
                    var menuExpanded by remember { mutableStateOf(false) }
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenEntry(entry) },
                        shape = RoundedCornerShape(12.dp),
                        colors = CustomColors.cardColorsOnSurfaceContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = if (entry.isDirectory) HugeIcons.Folder01 else HugeIcons.File02,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = if (entry.isDirectory) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (entry.isDirectory) {
                                        entry.path
                                    } else {
                                        "${entry.path} · ${entry.sizeBytes.fileSizeToString()}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (!entry.isDirectory) {
                                Box {
                                    IconButton(onClick = { menuExpanded = true }) {
                                        Icon(
                                            HugeIcons.MoreVertical,
                                            contentDescription = stringResource(R.string.drawer_more_actions),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = menuExpanded,
                                        onDismissRequest = { menuExpanded = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.workspace_hub_export_saf)) },
                                            leadingIcon = { Icon(HugeIcons.Download01, null) },
                                            onClick = {
                                                menuExpanded = false
                                                onExportSaf(entry)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.workspace_hub_open_external)) },
                                            leadingIcon = { Icon(HugeIcons.Link01, null) },
                                            onClick = {
                                                menuExpanded = false
                                                onOpenExternal(entry)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.workspace_hub_share_file)) },
                                            leadingIcon = { Icon(HugeIcons.Share08, null) },
                                            onClick = {
                                                menuExpanded = false
                                                onShareEntry(entry)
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
    }
}

@Composable
private fun WorkspaceHubProcessesTab(
    workspace: WorkspaceEntity?,
    terminalTabsState: WorkspaceTerminalTabsState,
    backgroundProcesses: List<BackgroundStatus>,
    loading: Boolean,
    onCloseTerminalTab: (Long) -> Unit,
    onKillBackgroundProcess: (String) -> Unit,
    onLaunchTerminal: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onLaunchTerminal != null) {
            Button(
                onClick = onLaunchTerminal,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = HugeIcons.ComputerTerminal01,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.workspace_hub_open_terminal))
            }
        }

        if (workspace == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.workspace_hub_init_before_terminal),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "term_header") {
                    Text(
                        text = stringResource(
                            R.string.workspace_hub_terminal_sessions_header,
                            terminalTabsState.tabs.size,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (terminalTabsState.tabs.isEmpty()) {
                    item(key = "term_empty") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Text(
                                text = stringResource(R.string.workspace_hub_terminal_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                } else {
                    items(terminalTabsState.tabs, key = { "tab_${it.id}" }) { tab ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CustomColors.cardColorsOnSurfaceContainer,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Bash,
                                    contentDescription = null,
                                    tint = if (tab.finished) {
                                        MaterialTheme.colorScheme.outline
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    modifier = Modifier.size(18.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = tab.title
                                            ?: stringResource(R.string.workspace_hub_terminal_number, tab.number),
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = stringResource(
                                            if (tab.finished) {
                                                R.string.workspace_hub_status_finished
                                            } else {
                                                R.string.workspace_hub_status_running
                                            },
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { onCloseTerminalTab(tab.id) }) {
                                    Icon(
                                        imageVector = HugeIcons.Cancel01,
                                        contentDescription = stringResource(R.string.workspace_hub_close_terminal),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "bg_header") {
                    Text(
                        text = stringResource(R.string.workspace_hub_bg_procs_header, backgroundProcesses.size),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }

                if (loading) {
                    item(key = "bg_loading") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                        }
                    }
                } else if (backgroundProcesses.isEmpty()) {
                    item(key = "bg_empty") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                        ) {
                            Text(
                                text = stringResource(R.string.workspace_hub_bg_procs_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                } else {
                    items(backgroundProcesses, key = { "bg_${it.id}" }) { proc ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = CustomColors.cardColorsOnSurfaceContainer,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = proc.command,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val procStatusText = if (proc.running) {
                                        stringResource(R.string.workspace_hub_status_running)
                                    } else {
                                        stringResource(
                                            R.string.workspace_hub_proc_exited_code,
                                            proc.exitCode?.toString() ?: "?",
                                        )
                                    }
                                    Text(
                                        text = buildString {
                                            append(proc.id)
                                            append(" · ")
                                            append(proc.cwd)
                                            append(" · ")
                                            append(procStatusText)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (proc.running) {
                                    IconButton(onClick = { onKillBackgroundProcess(proc.id) }) {
                                        Icon(
                                            imageVector = HugeIcons.StopCircle,
                                            contentDescription = stringResource(R.string.workspace_hub_kill_proc),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusKeyValueRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
internal fun CoreRootfsProgressBar(progress: RootfsInstallProgress) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val fraction = progress.totalBytes?.takeIf { it > 0L }?.let {
            (progress.bytesRead.toFloat() / it.toFloat()).coerceIn(0f, 1f)
        }
        if (fraction != null && progress.stage == RootfsInstallStage.DOWNLOADING) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            text = when (progress.stage) {
                RootfsInstallStage.DOWNLOADING -> {
                    val total = progress.totalBytes?.let { " / ${it.fileSizeToString()}" }.orEmpty()
                    stringResource(
                        R.string.workspace_hub_progress_downloading,
                        progress.bytesRead.fileSizeToString(),
                        total,
                    )
                }

                RootfsInstallStage.EXTRACTING -> {
                    val entry = progress.currentEntry?.let { " · $it" }.orEmpty()
                    stringResource(
                        R.string.workspace_hub_progress_extracting,
                        progress.entriesExtracted,
                        entry,
                    )
                }

                RootfsInstallStage.INSTALLED -> stringResource(R.string.workspace_hub_progress_installed)
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
