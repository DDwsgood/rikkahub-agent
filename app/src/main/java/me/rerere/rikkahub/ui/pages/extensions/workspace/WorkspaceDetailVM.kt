package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.WorkspacePublicExport
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceSdcardMode
import me.rerere.workspace.WorkspaceStorageArea

class WorkspaceDetailVM(
    private val id: String,
    private val repository: WorkspaceRepository,
    private val terminalSessionManager: WorkspaceTerminalSessionManager,
) : ViewModel() {
    private val _state = MutableStateFlow(WorkspaceDetailState())
    val state = _state.asStateFlow()

    private val _terminalState = MutableStateFlow(WorkspaceTerminalState())
    val terminalState = _terminalState.asStateFlow()

    private val _installProgress = MutableStateFlow<RootfsInstallProgress?>(null)
    val installProgress = _installProgress.asStateFlow()

    private val _installError = MutableStateFlow<String?>(null)
    val installError = _installError.asStateFlow()

    val sharedDirEnabled: Flow<Boolean> = repository.sharedDirEnabledFlow(id)

    private var refreshJob: Job? = null
    private val _folderExportResult = MutableStateFlow<WorkspaceFolderExportResult?>(null)
    val folderExportResult = _folderExportResult.asStateFlow()

    private val _folderExportProgress = MutableStateFlow<WorkspaceFolderExportProgress?>(null)
    val folderExportProgress = _folderExportProgress.asStateFlow()

    private val _settingsError = MutableStateFlow<String?>(null)
    val settingsError = _settingsError.asStateFlow()

    fun dismissSettingsError() {
        _settingsError.value = null
    }

    init {
        loadWorkspace()
        refresh()
    }

    fun selectArea(area: WorkspaceStorageArea) {
        _state.update {
            it.copy(
                area = area,
                path = "",
                entries = emptyList(),
                error = null,
            )
        }
        refresh()
    }

    fun open(entry: WorkspaceFileEntry) {
        if (!entry.isDirectory) return
        _state.update { it.copy(path = entry.path, entries = emptyList(), error = null) }
        refresh()
    }

    fun goUp() {
        val path = state.value.path
        if (path.isBlank()) return
        _state.update {
            it.copy(
                path = path.substringBeforeLast('/', missingDelimiterValue = ""),
                entries = emptyList(),
                error = null,
            )
        }
        refresh()
    }

    fun refresh() {
        refreshJob?.cancel()
        val areaSnapshot = state.value.area
        val pathSnapshot = state.value.path
        refreshJob = viewModelScope.launch {
            // Upstream: a reloaded directory may no longer match the expanded subtree cache
            // (files added or removed since), so drop the expanded state and subtree cache.
            _state.update { it.copy(loading = true, error = null, expandedPaths = emptySet(), childrenCache = emptyMap()) }
            runCatching {
                repository.listFiles(
                    id = id,
                    area = areaSnapshot,
                    path = pathSnapshot,
                )
            }.onSuccess { entries ->
                _state.update { it.copy(entries = entries, loading = false) }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _state.update {
                    it.copy(
                        entries = emptyList(),
                        loading = false,
                        error = error.message ?: "加载工作区文件失败",
                    )
                }
            }
        }
    }

    /** 展开/折叠一个目录条目的树形子节点; 展开时若尚未缓存过子项则加载一次并缓存 */
    fun toggleExpand(entry: WorkspaceFileEntry) {
        if (!entry.isDirectory) return
        val path = entry.path
        if (path in state.value.expandedPaths) {
            _state.update { it.copy(expandedPaths = it.expandedPaths - path) }
            return
        }
        _state.update { it.copy(expandedPaths = it.expandedPaths + path) }
        if (path in state.value.childrenCache) return
        viewModelScope.launch {
            runCatching {
                repository.listFiles(id = id, area = state.value.area, path = path)
            }.onSuccess { children ->
                _state.update { it.copy(childrenCache = it.childrenCache + (path to children)) }
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        expandedPaths = it.expandedPaths - path,
                        error = error.message ?: "加载工作区文件失败",
                    )
                }
            }
        }
    }

    fun delete(entry: WorkspaceFileEntry) {
        viewModelScope.launch {
            runCatching {
                repository.deleteFile(
                    id = id,
                    area = state.value.area,
                    path = entry.path,
                    recursive = entry.isDirectory,
                )
            }.onSuccess {
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "删除失败") }
            }
        }
    }

    fun importFile(inputStream: InputStream, fileName: String) {
        viewModelScope.launch {
            runCatching {
                repository.importFile(
                    id = id,
                    area = state.value.area,
                    destinationPath = state.value.path,
                    fileName = fileName,
                    inputStream = inputStream,
                )
            }.onSuccess {
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "导入文件失败") }
            }
        }
    }

    fun exportFile(entry: WorkspaceFileEntry, outputStream: OutputStream) {
        viewModelScope.launch {
            runCatching {
                repository.exportFile(
                    id = id,
                    area = state.value.area,
                    path = entry.path,
                    outputStream = outputStream,
                )
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: "导出文件失败") }
            }
        }
    }

    suspend fun resolveImageFile(
        entry: WorkspaceFileEntry,
        area: WorkspaceStorageArea,
    ): File = repository.resolveFile(id, area, entry.path)

    /**
     * 把当前区域下的文件导出到 cacheDir 下隔离的临时目录, 完成后回调 [onReady].
     * 使用随机子目录避免同名覆盖和 Coil 旧图缓存, 并自动清理过期缓存。
     */
    fun exportToCacheFile(entry: WorkspaceFileEntry, context: android.content.Context, onReady: (File) -> Unit) {
        val areaSnapshot = state.value.area
        viewModelScope.launch {
            runCatching {
                WorkspacePublicExport.stageToRestrictedShareCacheSuspend(
                    context = context,
                    fileName = entry.name,
                ) { output ->
                    repository.exportFile(
                        id = id,
                        area = areaSnapshot,
                        path = entry.path,
                        outputStream = output,
                    )
                }
            }.onSuccess(onReady).onFailure { error ->
                _state.update { it.copy(error = error.message) }
            }
        }
    }

    fun saveToDownloads(
        entry: WorkspaceFileEntry,
        onSuccess: (String) -> Unit,
        onPermissionRequired: () -> Unit,
        onFailure: (String?) -> Unit,
    ) {
        val areaSnapshot = state.value.area
        viewModelScope.launch {
            runCatching {
                repository.exportFileToDownloads(
                    id = id,
                    area = areaSnapshot,
                    path = entry.path,
                )
            }.onSuccess { result ->
                onSuccess(result.displayPath)
            }.onFailure { error ->
                if (error is me.rerere.rikkahub.data.files.DownloadExportException &&
                    error.code == me.rerere.rikkahub.data.files.ExportErrorCode.PERMISSION_REQUIRED
                ) {
                    onPermissionRequired()
                } else {
                    onFailure(error.message)
                }
            }
        }
    }

    /**
     * 通过 SAF 把一个目录递归导出到用户选择的目标树 [destinationTree] 下, 保留原有目录结构。
     * 单个文件导出失败时计入失败数并继续, 不中断整体导出; [openOutputStream] 由调用方提供
     * (通常是 ContentResolver.openOutputStream), 使 VM 无需持有 Context.
     */
    fun exportFolder(
        entry: WorkspaceFileEntry,
        destinationTree: DocumentFile,
        openOutputStream: (Uri) -> OutputStream?,
    ) {
        viewModelScope.launch {
            val area = state.value.area
            runCatching {
                withContext(Dispatchers.IO) {
                    val listing = mutableMapOf<String, List<WorkspaceFileEntry>>()
                    suspend fun collect(path: String) {
                        val children = repository.listFiles(id = id, area = area, path = path, limit = Int.MAX_VALUE)
                        listing[path] = children
                        children.filter { it.isDirectory }.forEach { collect(it.path) }
                    }
                    collect(entry.path)
                    val plan = planWorkspaceFolderExport(entry.path, listing)
                    val showProgress = plan.size > FOLDER_EXPORT_PROGRESS_THRESHOLD

                    try {
                        val dirDocs = mutableMapOf<String, DocumentFile>()
                        dirDocs[entry.path] = destinationTree.createDirectory(entry.name)
                            ?: error("Failed to create destination folder: ${entry.name}")

                        if (showProgress) {
                            _folderExportProgress.value = WorkspaceFolderExportProgress(
                                folderName = entry.name,
                                done = 0,
                                total = plan.size,
                            )
                        }

                        var failures = 0
                        for ((done, item) in plan.withIndex()) {
                            val parentDoc = dirDocs[item.parentPath]
                            if (parentDoc == null) {
                                failures++
                                Log.w(TAG, "Folder export: parent not created, skipping ${item.sourcePath}")
                            } else if (item.isDirectory) {
                                val dirDoc = parentDoc.createDirectory(item.name)
                                if (dirDoc == null) {
                                    failures++
                                    Log.w(TAG, "Folder export: failed to create directory ${item.sourcePath}")
                                } else {
                                    dirDocs[item.sourcePath] = dirDoc
                                }
                            } else {
                                val fileDoc = parentDoc.createFile("application/octet-stream", item.name)
                                if (fileDoc == null) {
                                    failures++
                                    Log.w(TAG, "Folder export: failed to create file ${item.sourcePath}")
                                } else {
                                    runCatching {
                                        val output = openOutputStream(fileDoc.uri) ?: error("Failed to open output stream")
                                        output.use { out ->
                                            repository.exportFile(id = id, area = area, path = item.sourcePath, outputStream = out)
                                        }
                                    }.onFailure { error ->
                                        fileDoc.delete()
                                        if (error is CancellationException) throw error
                                        failures++
                                        Log.w(TAG, "Folder export: failed to export ${item.sourcePath}", error)
                                    }
                                }
                            }
                            if (showProgress) {
                                _folderExportProgress.value = WorkspaceFolderExportProgress(
                                    folderName = entry.name,
                                    done = done + 1,
                                    total = plan.size,
                                )
                            }
                        }
                        failures
                    } finally {
                        _folderExportProgress.value = null
                    }
                }
            }.onSuccess { failures ->
                _folderExportResult.value = WorkspaceFolderExportResult(folderName = entry.name, failures = failures)
            }.onFailure { error ->
                if (error is CancellationException) throw error
                _state.update { it.copy(error = error.message ?: "导出文件夹失败") }
            }
        }
    }

    fun onResumeCheckSharedAccess() {
        viewModelScope.launch {
            repository.teardownProcessesIfSharedAccessRevoked(id)
            loadWorkspace()
        }
    }

    fun setSharedDirEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.setSharedDirEnabled(id, enabled)
        }
    }

    fun dismissFolderExportResult() {
        _folderExportResult.value = null
    }

    fun setShellCompatibilityMode(enabled: Boolean) {
        viewModelScope.launch {
            try {
                repository.setShellCompatibilityMode(id, enabled)
                val workspace = repository.getById(id)
                _state.update { it.copy(workspace = workspace) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _settingsError.value = error.message.orEmpty()
            }
        }
    }

    fun setToolApproval(toolName: String, needsApproval: Boolean) {
        viewModelScope.launch {
            val workspace = state.value.workspace ?: return@launch
            repository.setToolApproval(workspace.id, toolName, needsApproval)
            loadWorkspace()
        }
    }

    /** 切换共享存储挂载模式; 持久化到 per-workspace 配置并立即生效于下一次 shell/文件操作 */
    fun setSdcardMode(mode: WorkspaceSdcardMode) {
        viewModelScope.launch {
            val workspace = state.value.workspace ?: return@launch
            repository.setSdcardMode(workspace.id, mode)
            loadWorkspace()
        }
    }

    fun installRootfs(url: String) {
        viewModelScope.launch {
            _installError.value = null
            val workspace = state.value.workspace ?: return@launch
            _installProgress.value = RootfsInstallProgress(stage = RootfsInstallStage.DOWNLOADING)
            try {
                terminalSessionManager.closeWorkspace(workspace.root)
                repository.installRootfs(workspace.id, url) { progress ->
                    _installProgress.value = progress
                }
                loadWorkspace()
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (error: Throwable) {
                _installError.value = error.message ?: "Rootfs 安装失败"
            } finally {
                _installProgress.value = null
            }
        }
    }

    fun dismissInstallError() {
        _installError.value = null
    }

    fun executeTerminalCommand(command: String) {
        val trimmed = command.trim()
        if (trimmed.isBlank()) return
        // 原子地完成「检查 running」与「置 running=true」, 避免两次快速提交并发启动两条命令
        val previous = _terminalState.getAndUpdate { state ->
            if (state.running) {
                state
            } else {
                state.copy(
                    running = true,
                    input = "",
                    history = state.history + WorkspaceTerminalEntry.Command(trimmed),
                )
            }
        }
        if (previous.running) return
        viewModelScope.launch {
            runCatching {
                repository.executeCommand(id, trimmed)
            }.onSuccess { result ->
                _terminalState.update {
                    it.copy(
                        running = false,
                        history = it.history + WorkspaceTerminalEntry.Result(result),
                    )
                }
            }.onFailure { error ->
                _terminalState.update {
                    it.copy(
                        running = false,
                        history = it.history + WorkspaceTerminalEntry.Error(error.message ?: "命令执行失败"),
                    )
                }
            }
        }
    }

    fun updateTerminalInput(input: String) {
        _terminalState.update { it.copy(input = input) }
    }

    fun clearTerminal() {
        _terminalState.update { it.copy(history = emptyList()) }
    }

    private fun loadWorkspace() {
        viewModelScope.launch {
            val workspace = repository.getById(id)
            val mode = workspace?.let { repository.effectiveSdcardMode(it) } ?: WorkspaceSdcardMode.NONE
            _state.update { it.copy(workspace = workspace, effectiveSdcardMode = mode) }
        }
    }

    companion object {
        private const val TAG = "WorkspaceDetailVM"
        private const val FOLDER_EXPORT_PROGRESS_THRESHOLD = 50
    }
}

data class WorkspaceDetailState(
    val workspace: WorkspaceEntity? = null,
    val effectiveSdcardMode: WorkspaceSdcardMode = WorkspaceSdcardMode.NONE,
    val area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    val path: String = "",
    val entries: List<WorkspaceFileEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    // 树形视图: 已展开的目录路径集合 + 已加载子项缓存 (path -> 子项列表), 两者都以
    // area-relative 路径为 key, 折叠不清缓存, 只有 refresh() 会一并清空 (见 refresh())
    val expandedPaths: Set<String> = emptySet(),
    val childrenCache: Map<String, List<WorkspaceFileEntry>> = emptyMap(),
)

data class WorkspaceTerminalState(
    val input: String = "",
    val running: Boolean = false,
    val history: List<WorkspaceTerminalEntry> = emptyList(),
)

sealed interface WorkspaceTerminalEntry {
    data class Command(val command: String) : WorkspaceTerminalEntry
    data class Result(val result: WorkspaceCommandResult) : WorkspaceTerminalEntry
    data class Error(val message: String) : WorkspaceTerminalEntry
}

data class WorkspaceFolderExportResult(
    val folderName: String,
    val failures: Int,
)

data class WorkspaceFolderExportProgress(
    val folderName: String,
    val done: Int,
    val total: Int,
)

/** 树形视图里的一行: 条目本身 + 相对于当前根列表的缩进深度 (根条目为 0) */
data class WorkspaceTreeRow(
    val entry: WorkspaceFileEntry,
    val depth: Int,
)

/**
 * 纯函数: 把「根条目列表 + 展开集合 + 子项缓存」压平为树形视图要渲染的行序列。
 * 未展开或尚未加载出子项的目录不会展开更深一层。
 */
internal fun flattenWorkspaceTree(
    entries: List<WorkspaceFileEntry>,
    expandedPaths: Set<String>,
    childrenCache: Map<String, List<WorkspaceFileEntry>>,
    depth: Int = 0,
): List<WorkspaceTreeRow> = entries.flatMap { entry ->
    val row = WorkspaceTreeRow(entry, depth)
    if (entry.isDirectory && entry.path in expandedPaths) {
        val children = childrenCache[entry.path].orEmpty()
        listOf(row) + flattenWorkspaceTree(children, expandedPaths, childrenCache, depth + 1)
    } else {
        listOf(row)
    }
}

/** 文件夹导出计划里的一项: 相对于导出根目录的来源信息, 用于驱动 SAF DocumentFile 创建 */
internal data class WorkspaceExportPlanEntry(
    val sourcePath: String,
    val parentPath: String,
    val name: String,
    val isDirectory: Boolean,
)

/**
 * 纯函数: 根据一份「目录路径 -> 直接子项」的递归清单快照, 枚举出文件夹导出所需的相对路径计划,
 * 父目录总是排在其子项之前, 便于按序在 SAF 目标树里逐一创建目录/文件。
 */
internal fun planWorkspaceFolderExport(
    rootPath: String,
    listing: Map<String, List<WorkspaceFileEntry>>,
): List<WorkspaceExportPlanEntry> {
    val plan = mutableListOf<WorkspaceExportPlanEntry>()
    fun walk(path: String) {
        val children = listing[path].orEmpty()
        for (child in children) {
            plan += WorkspaceExportPlanEntry(
                sourcePath = child.path,
                parentPath = path,
                name = child.name,
                isDirectory = child.isDirectory,
            )
            if (child.isDirectory) walk(child.path)
        }
    }
    walk(rootPath)
    return plan
}
