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
            filesError = err.message ?: "无法读取目录"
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
                    ?: error("无法打开目标文件流")
                workspaceRepo.exportFile(ws.id, WorkspaceStorageArea.FILES, entry.path, out)
            }.onSuccess {
                toaster.show("已导出 ${entry.name}", type = ToastType.Success)
            }.onFailure { err ->
                toaster.show(err.message ?: "导出失败", type = ToastType.Error)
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
                toaster.show(err.message ?: "无法打开文件", type = ToastType.Error)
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
                    toolProbe?.rootfsReady != true -> "Linux 基础环境尚未就绪"
                    missing.isEmpty() -> "环境检查通过，核心工具均已安装"
                    else -> "检测到缺失 ${missing.size} 项常用工具：${missing.joinToString(", ")}"
                },
                type = if (toolProbe?.rootfsReady == true && missing.isEmpty()) ToastType.Success else ToastType.Normal,
            )
        }
    }

    fun triggerInstallMissingToolchain() {
        val ws = activeWorkspace ?: return
        if (isInstallingToolchain || isInstallingCore) return
        scope.launch {
            isInstallingToolchain = true
            installError = null
            val res = workspaceRepo.installMissingToolchain(ws.id)
            res.onSuccess { msg ->
                toaster.show(msg, type = ToastType.Success)
                refreshTick++
            }.onFailure { err ->
                installError = err.message ?: "补齐工具失败，请检查网络连接"
                toaster.show("补齐常用工具失败", type = ToastType.Error)
            }
            isInstallingToolchain = false
        }
    }

    fun triggerCoreInstallOrRepair() {
        if (isInstallingCore) return
        scope.launch {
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
                    toaster.show("PRoot 核心环境已就绪", type = ToastType.Success)
                    refreshTick++
                } else {
                    installError = "找不到目标工作区"
                }
            } catch (e: Throwable) {
                installError = e.message ?: "安装失败，请检查网络连接后重试"
                toaster.show("核心环境安装失败", type = ToastType.Error)
            } finally {
                isInstallingCore = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Expanded,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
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
                        text = "工作区中心",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = activeWorkspace?.let { "${it.name} · /workspace" } ?: "尚未创建默认工作区",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = { refreshTick++ }) {
                    Icon(HugeIcons.Refresh01, contentDescription = "刷新")
                }
            }

            // 3-Tab Segmented Switcher
            val tabs = listOf("状态", "文件与产物", "进程与终端")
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
                        onDismissRequest()
                        navController.navigate(Screen.Workspaces)
                    },
                    onOpenWorkspaceDetail = activeWorkspace?.let { ws ->
                        {
                            onDismissRequest()
                            navController.navigate(Screen.WorkspaceDetail(ws.id))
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
                        onDismissRequest()
                        navController.navigate(Screen.TaskDetail(artifact.taskConversationId.toString()))
                    },
                    onOpenEntry = { entry ->
                        val ws = activeWorkspace
                        if (ws != null) {
                            if (entry.isDirectory) {
                                currentPath = entry.path
                            } else {
                                when (entry.detectFileType()) {
                                    WorkspaceFileType.TEXT -> {
                                        onDismissRequest()
                                        navController.navigate(
                                            Screen.WorkspaceFileEditor(
                                                ws.id,
                                                WorkspaceStorageArea.FILES.name,
                                                entry.path,
                                            )
                                        )
                                    }

                                    WorkspaceFileType.IMAGE -> stageAndRun(entry) { file ->
                                        previewImageUri = file.absolutePath
                                    }

                                    WorkspaceFileType.OTHER -> stageAndRun(entry) { file ->
                                        if (!WorkspacePublicExport.openCachedFileExternally(context, file)) {
                                            toaster.show("没有可打开此文件的外部应用", type = ToastType.Warning)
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
                                toaster.show("没有可打开此文件的外部应用", type = ToastType.Warning)
                            }
                        }
                    },
                    onShareEntry = { entry ->
                        stageAndRun(entry) { file ->
                            if (!WorkspacePublicExport.shareCachedFile(context, file)) {
                                toaster.show("分享失败", type = ToastType.Warning)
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
                                    if (killed) "已终止进程 $taskId" else "进程已退出",
                                    type = if (killed) ToastType.Success else ToastType.Warning,
                                )
                                refreshTick++
                            }
                        }
                    },
                    onLaunchTerminal = activeWorkspace?.let { ws ->
                        {
                            onDismissRequest()
                            navController.navigate(Screen.WorkspaceTerminal(ws.id))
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
            title = { Text("确认重建 Linux 根目录？") },
            text = {
                Text("此操作会停止当前工作区内正在运行的终端和后台进程，并重新解压替换 Linux 系统目录；你的 /workspace 项目文件会保留，但自行通过 apk/pip 安装的系统软件包需要重新安装。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmRebuildDialog = false
                        triggerCoreInstallOrRepair()
                    },
                ) {
                    Text("确认重建")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmRebuildDialog = false }) {
                    Text("取消")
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
            "安装中",
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )

        shellStatus == WorkspaceShellStatus.READY -> Triple(
            "已就绪",
            if (isDark) Color(0xFF143824) else Color(0xFFDCFCE7),
            if (isDark) Color(0xFF4ADE80) else Color(0xFF15803D),
        )

        shellStatus == WorkspaceShellStatus.BROKEN -> Triple(
            "需修复",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )

        else -> Triple(
            "未安装",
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
                            text = workspace?.name ?: "未初始化工作区",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = workspace?.let { "根目录：${it.root}" } ?: "点击下方按钮自动创建并初始化",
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
                    label = "SDCard 挂载策略",
                    value = when (sdcardMode) {
                        WorkspaceSdcardMode.NONE -> "未挂载（严格沙箱隔离）"
                        WorkspaceSdcardMode.READ_ONLY -> "只读挂载 (/sdcard RO)"
                        WorkspaceSdcardMode.READ_WRITE -> "读写挂载 (/sdcard RW)"
                    },
                )
                StatusKeyValueRow(
                    label = "共享目录 (/shared)",
                    value = if (sharedDirEnabled) "已启用" else "未启用",
                )

                if (toolProbe != null && workspace != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    Text(
                        text = if (toolProbe.rootfsReady) {
                            "已检测工具 (${toolProbe.installedTools.size} / ${toolProbe.installedTools.size + toolProbe.missingTools.size})"
                        } else {
                            "Linux 根目录尚未安装"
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
                                    text = "$bin · 已装",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                        toolProbe.missingTools.forEach { bin ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            ) {
                                Text(
                                    text = "$bin · 未装",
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
                            Text("检查环境", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (toolProbe?.missingTools?.isNotEmpty() == true) {
                            Button(
                                onClick = onInstallMissingToolchain,
                                enabled = !isInstalling && !isInstallingToolchain && !isProbing,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    text = if (isInstallingToolchain) "补齐中..." else "补齐常用工具",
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
                        Text(if (isInstalling) "正在重建 Linux 根目录..." else "重建 Linux 根目录（保留 /workspace）")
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
                            text = when {
                                isInstalling -> "正在安装 Linux 基础环境..."
                                workspace == null -> "创建并初始化默认工作区"
                                else -> "一键安装 Linux 基础环境"
                            },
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
                Text("全部工作区", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (onOpenWorkspaceDetail != null) {
                FilledTonalButton(
                    onClick = onOpenWorkspaceDetail,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("挂载与详情", maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    text = "近期任务产物 (${recentArtifacts.size})",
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
                                    text = artifact.title.ifBlank { "产物 #${artifact.id.take(8)}" },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = artifact.description.ifBlank {
                                        artifact.uriOrPath.orEmpty().ifBlank { "点击查看来源任务" }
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
                        contentDescription = "上级目录",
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
                    text = "请先在「状态」标签页初始化工作区",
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
                    text = "此目录为空",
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
                                        Icon(HugeIcons.MoreVertical, contentDescription = "更多操作")
                                    }
                                    DropdownMenu(
                                        expanded = menuExpanded,
                                        onDismissRequest = { menuExpanded = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("导出保存 (SAF)") },
                                            leadingIcon = { Icon(HugeIcons.Download01, null) },
                                            onClick = {
                                                menuExpanded = false
                                                onExportSaf(entry)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("外部应用打开") },
                                            leadingIcon = { Icon(HugeIcons.Link01, null) },
                                            onClick = {
                                                menuExpanded = false
                                                onOpenExternal(entry)
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("分享文件") },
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
                Text("打开交互式终端")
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
                    text = "请先初始化工作区后再使用终端与进程管理",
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
                        text = "交互式终端会话 (${terminalTabsState.tabs.size})",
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
                                text = "暂无活跃的交互式终端标签页",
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
                                        text = tab.title ?: "终端 #${tab.number}",
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (tab.finished) "已结束" else "运行中",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = { onCloseTerminalTab(tab.id) }) {
                                    Icon(
                                        imageVector = HugeIcons.Cancel01,
                                        contentDescription = "关闭终端",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "bg_header") {
                    Text(
                        text = "后台命令进程 (${backgroundProcesses.size})",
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
                                text = "暂无由任务启动的后台 shell 进程",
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
                                    Text(
                                        text = buildString {
                                            append(proc.id)
                                            append(" · ")
                                            append(proc.cwd)
                                            append(" · ")
                                            if (proc.running) {
                                                append("运行中")
                                            } else {
                                                append("已退出 (code=${proc.exitCode ?: "?"})")
                                            }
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
                                            contentDescription = "终止进程",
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
                    "正在下载核心包：${progress.bytesRead.fileSizeToString()}$total"
                }

                RootfsInstallStage.EXTRACTING -> {
                    val entry = progress.currentEntry?.let { " · $it" }.orEmpty()
                    "正在解压环境：已解压 ${progress.entriesExtracted} 项$entry"
                }

                RootfsInstallStage.INSTALLED -> "核心环境安装完成"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
