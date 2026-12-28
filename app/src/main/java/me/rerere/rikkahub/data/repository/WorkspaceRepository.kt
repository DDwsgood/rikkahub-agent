package me.rerere.rikkahub.data.repository

import android.content.Context
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.files.ExportedDownloadResult
import me.rerere.rikkahub.data.files.WorkspacePublicExport
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.network.activeNetworkDnsServers
import me.rerere.rikkahub.data.preferences.WorkspaceSharedDirPreferences
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.BackgroundStatus
import me.rerere.workspace.CoreToolchainSpec
import me.rerere.workspace.ManagedWorkspaceProcess
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceSdcard
import me.rerere.workspace.WorkspaceSdcardMode
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceTreeResult
import me.rerere.workspace.readResult
import me.rerere.workspace.terminateProcessTree
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.uuid.Uuid

class WorkspaceRepository(
    private val dao: WorkspaceDAO,
    private val manager: WorkspaceManager,
    private val rootfsInstaller: RootfsInstaller,
    private val settingsStore: SettingsStore,
    private val context: Context? = null,
    private val sharedDirPreferences: WorkspaceSharedDirPreferences? = null,
) {
    fun listFlow(): Flow<List<WorkspaceEntity>> = dao.listFlow()

    suspend fun checkIntegrity() = withContext(Dispatchers.IO) {
        val workspaces = dao.getAll()
        for (workspace in workspaces) {
            val dir = manager.workspaceDir(workspace.root)
            if (!dir.exists()) {
                // 目录缺失时不删除记录(例如恢复备份后工作区文件未随数据库一起恢复),
                // 仅标记为 BROKEN 以保留记录与助手绑定, 避免误删用户工作区
                Log.w(TAG, "Workspace directory missing, marking as broken: id=${workspace.id}, root=${workspace.root}")
                if (workspace.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                    updateShellState(workspace.id, WorkspaceShellStatus.BROKEN.name)
                }
                continue
            }
            val statusName = workspace.shellStatus
            if ((statusName == WorkspaceShellStatus.READY.name || statusName == WorkspaceShellStatus.INSTALLING.name)
                && !manager.hasRootfs(workspace.root)
            ) {
                Log.w(TAG, "Rootfs missing, resetting shell status: id=${workspace.id}")
                updateShellState(workspace.id, WorkspaceShellStatus.DISABLED.name)
            }
        }
    }

    suspend fun getById(id: String): WorkspaceEntity? = dao.getById(id)

    suspend fun getAll(): List<WorkspaceEntity> = withContext(Dispatchers.IO) { dao.getAll() }

    suspend fun create(name: String): WorkspaceEntity {
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val finalName = name.trim().ifBlank { "Workspace" }
        require(!isNameTaken(finalName, excludeId = null)) {
            "Workspace name already exists: $finalName"
        }
        val initialSdcardMode = if (context != null && PermissionHelper.hasAllFilesAccess(context)) {
            WorkspaceSdcardMode.READ_WRITE.name
        } else {
            WorkspaceSdcardMode.NONE.name
        }
        val workspace = WorkspaceEntity(
            id = id,
            name = finalName,
            root = id,
            createdAt = now,
            updatedAt = now,
            lastAccessAt = null,
            sdcardMode = initialSdcardMode,
        )
        manager.ensureWorkspace(workspace.root)
        dao.upsert(workspace)
        return workspace
    }

    suspend fun rename(id: String, name: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        val finalName = name.trim().ifBlank { workspace.name }
        require(!isNameTaken(finalName, excludeId = id)) {
            "Workspace name already exists: $finalName"
        }
        return dao.updateName(id, finalName, System.currentTimeMillis()) > 0
    }

    /** 名字是否已被其他 workspace 占用（trim 后精确匹配，排除 [excludeId] 自身） */
    suspend fun isNameTaken(name: String, excludeId: String?): Boolean {
        val target = name.trim()
        return dao.getAll().any { it.id != excludeId && it.name.trim() == target }
    }

    /** Upstream 2.5.1: per-workspace "Shell compatibility mode" flag (workspaces.shell_compatibility_mode). */
    suspend fun setShellCompatibilityMode(id: String, enabled: Boolean) {
        dao.setShellCompatibilityMode(id, enabled, System.currentTimeMillis())
    }

    suspend fun setToolApproval(id: String, toolName: String, needsApproval: Boolean): Boolean =
        mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: return@withLock false
            val overrides = workspace.toolApprovalOverrides() + (toolName to needsApproval)
            dao.updateToolApprovals(id, JsonInstant.encodeToString(overrides), System.currentTimeMillis()) > 0
        }

    data class TerminalMountSnapshot(
        val generation: Long,
        val bindMounts: List<WorkspaceBindMount>,
    )

    private val mountLifecycleLocks = ConcurrentHashMap<String, Mutex>()
    private fun mountLockFor(id: String): Mutex = mountLifecycleLocks.computeIfAbsent(id) { Mutex() }

    /**
     * Tracks workspaces that resolved a non-NONE shared-storage mount while All-Files Access
     * was granted in this process. A workspace created without permission and never granted
     * permission never enters this set, so per-resume checks no longer kill its processes.
     * In-memory is sufficient because revocation only matters for currently running PRoot
     * processes (which die with the app process).
     */
    private val sdcardMountPossibleIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Workspaces already torn down for the current missing-permission period. Keeps
     * WorkspaceDetailPage ON_RESUME from repeatedly killing freshly started (now mount-less)
     * shells/background processes while the permission remains revoked.
     */
    private val sharedAccessRevocationHandledIds = ConcurrentHashMap.newKeySet<String>()

    /** Serializes package-manager/toolchain mutations per workspace (independent from mount lock). */
    private val toolchainLocks = ConcurrentHashMap<String, Mutex>()
    private fun toolchainLockFor(id: String): Mutex = toolchainLocks.computeIfAbsent(id) { Mutex() }

    /** 设置工作区的共享存储挂载模式 (NONE / READ_ONLY / READ_WRITE)。 */
    suspend fun setSdcardMode(id: String, mode: WorkspaceSdcardMode): Boolean = mountLockFor(id).withLock {
        val workspace = dao.getById(id) ?: return@withLock false
        val previousEffective = effectiveSdcardMode(workspace)
        val changed = workspace.sdcardModeEnum() != mode || previousEffective != mode
        withContext(NonCancellable) {
            sharedDirPreferences?.markSdcardModeExplicit(id)
            if (workspace.sdcardModeEnum() != mode) {
                dao.updateSdcardMode(id, mode.name, System.currentTimeMillis())
            }
            // A committed restriction and teardown form one operation under the mount lock.
            // Reapplying a restricted mode also reclaims processes left by an earlier failed attempt.
            if (changed || mode != WorkspaceSdcardMode.READ_WRITE) {
                teardownProcessesForWorkspaceLocked(id, workspace.root)
            }
            val hasAccess = context != null && PermissionHelper.hasAllFilesAccess(context)
            if (!hasAccess && context != null) {
                // The setter already tore down all processes while permission is missing;
                // future ON_RESUME checks must not repeat-kill mount-less processes.
                sdcardMountPossibleIds.remove(id)
                sharedAccessRevocationHandledIds.add(id)
            } else if (hasAccess) {
                sharedAccessRevocationHandledIds.remove(id)
                if (mode == WorkspaceSdcardMode.NONE) {
                    sdcardMountPossibleIds.remove(id)
                } else {
                    sdcardMountPossibleIds.add(id)
                }
            }
        }
        true
    }

    /** Start a prepared PTY under the same lock that commits mount policy changes. */
    internal suspend fun startTerminalWithMountPolicy(id: String, start: () -> Boolean): Boolean =
        mountLockFor(id).withLock { start() }

    /**
     * Resolves the effective sdcard mount mode for [workspace]:
     * - When All-Files Access (`MANAGE_EXTERNAL_STORAGE`) is NOT granted, always `NONE`.
     * - If the user explicitly picked a mode via [setSdcardMode], honor it.
     * - Otherwise, default to `READ_WRITE` when All-Files Access is granted.
     */
    suspend fun effectiveSdcardMode(workspace: WorkspaceEntity): WorkspaceSdcardMode {
        val ctx = context ?: return workspace.sdcardModeEnum()
        if (!PermissionHelper.hasAllFilesAccess(ctx)) return WorkspaceSdcardMode.NONE
        sharedAccessRevocationHandledIds.remove(workspace.id)
        val explicit = sharedDirPreferences?.isSdcardModeExplicit(workspace.id) == true
        val mode = if (explicit) workspace.sdcardModeEnum() else WorkspaceSdcardMode.READ_WRITE
        if (mode != WorkspaceSdcardMode.NONE) {
            sdcardMountPossibleIds.add(workspace.id)
        }
        return mode
    }

    /** 当前工作区的有效共享存储挂载模式 (workspace 不存在时按 NONE 处理)。 */
    suspend fun sdcardMode(id: String): WorkspaceSdcardMode {
        val workspace = dao.getById(id) ?: return WorkspaceSdcardMode.NONE
        return effectiveSdcardMode(workspace)
    }

    fun sharedDirEnabledFlow(id: String): Flow<Boolean> =
        sharedDirPreferences?.isEnabledFlow(id) ?: flowOf(false)

    suspend fun isSharedDirEnabled(id: String): Boolean =
        sharedDirPreferences?.isEnabled(id) ?: false

    suspend fun setSharedDirEnabled(id: String, enabled: Boolean) = mountLockFor(id).withLock {
        val workspace = dao.getById(id) ?: return@withLock
        withContext(NonCancellable) {
            sharedDirPreferences?.setEnabled(id, enabled)
            teardownProcessesForWorkspaceLocked(id, workspace.root)
            if (context != null && PermissionHelper.hasAllFilesAccess(context)) {
                sharedAccessRevocationHandledIds.remove(id)
            } else if (context != null) {
                sharedAccessRevocationHandledIds.add(id)
            }
        }
    }

    /**
     * Reclaims active PRoot processes if shared storage permission was revoked externally while
     * `/shared` or `/sdcard` was actually configured/used, preventing old sessions from holding
     * stale mounts. Called on WorkspaceDetailPage ON_RESUME: a workspace that never had the
     * all-files permission (stored mode NONE, default never enabled) must not have its
     * terminals/background/managed processes killed on every resume.
     */
    suspend fun teardownProcessesIfSharedAccessRevoked(id: String) = mountLockFor(id).withLock {
        val ctx = context ?: return@withLock
        val workspace = dao.getById(id) ?: return@withLock
        if (PermissionHelper.hasAllFilesAccess(ctx)) {
            sharedAccessRevocationHandledIds.remove(id)
            return@withLock
        }
        val shouldTeardown = shouldTeardownWorkspaceForRevokedSharedAccess(
            hasAllFilesAccess = false,
            sdcardMode = workspace.sdcardModeEnum(),
            sharedDirEnabled = isSharedDirEnabled(id),
            sdcardMayHaveBeenMounted = sdcardMountPossibleIds.contains(id),
            revocationAlreadyHandled = sharedAccessRevocationHandledIds.contains(id),
        )
        if (shouldTeardown) {
            teardownProcessesForWorkspaceLocked(id, workspace.root)
            sdcardMountPossibleIds.remove(id)
            sharedAccessRevocationHandledIds.add(id)
        }
    }

    /**
     * Global permission-revocation sweep invoked from Application lifecycle resume only when
     * All-Files Access transitions from granted to revoked, so stale PRoot sessions are torn
     * down even when the user never re-opens WorkspaceDetailPage.
     */
    suspend fun reconcileAllSharedAccessRevocations() {
        val ctx = context ?: return
        if (PermissionHelper.hasAllFilesAccess(ctx)) return
        val workspaces = runCatching { dao.getAll() }.getOrDefault(emptyList())
        for (workspace in workspaces) {
            mountLockFor(workspace.id).withLock {
                val shouldTeardown = shouldTeardownWorkspaceForRevokedSharedAccess(
                    hasAllFilesAccess = false,
                    sdcardMode = workspace.sdcardModeEnum(),
                    sharedDirEnabled = isSharedDirEnabled(workspace.id),
                    sdcardMayHaveBeenMounted = sdcardMountPossibleIds.contains(workspace.id),
                    revocationAlreadyHandled = sharedAccessRevocationHandledIds.contains(workspace.id),
                )
                if (shouldTeardown) {
                    teardownProcessesForWorkspaceLocked(workspace.id, workspace.root)
                    sdcardMountPossibleIds.remove(workspace.id)
                    sharedAccessRevocationHandledIds.add(workspace.id)
                }
            }
        }
    }

    private suspend fun teardownProcessesForWorkspaceLocked(id: String, root: String) = withContext(NonCancellable) {
        me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalRegistry.bumpGenerationAndFinishAll(id)
        withContext(Dispatchers.IO) {
            runCatching { manager.killAllForeground(root) }
            runCatching { manager.killAllBackground(root) }
            runCatching { manager.closeAllManagedProcesses(root) }
        }
    }

    /**
     * Returns `true` when the workspace has `/shared` enabled AND the device has shared-storage
     * write access granted so the host directory under `Documents/RikkaHub/ws-<id>/` is usable.
     */
    suspend fun isSharedDirMounted(id: String): Boolean {
        val ctx = context ?: return false
        if (!isSharedDirEnabled(id)) return false
        return PermissionHelper.hasAllFilesAccess(ctx)
    }

    private suspend fun extraBindMountsFor(workspace: WorkspaceEntity): List<WorkspaceBindMount> {
        val ctx = context ?: return emptyList()
        if (!isSharedDirEnabled(workspace.id)) return emptyList()
        if (!PermissionHelper.hasAllFilesAccess(ctx)) return emptyList()
        val hostDir = WorkspaceSharedDirPreferences.hostDir(workspace.name, workspace.id)
        runCatching { hostDir.mkdirs() }
        if (!hostDir.isDirectory) return emptyList()
        @Suppress("DEPRECATION")
        val externalRoot = Environment.getExternalStorageDirectory()
        val extPath = externalRoot.toPath().toAbsolutePath().normalize()
        val hostPath = hostDir.toPath().toAbsolutePath().normalize()
        val (anchorRoot, anchorRel) = if (hostPath.startsWith(extPath)) {
            externalRoot to extPath.relativize(hostPath).toString().replace(java.io.File.separatorChar, '/').trim('/')
        } else {
            null to ""
        }
        return listOf(
            WorkspaceBindMount(
                source = hostDir,
                target = WorkspaceSharedDirPreferences.MOUNT_TARGET,
                trustedAnchorRoot = anchorRoot,
                anchorRelativePath = anchorRel,
            )
        )
    }

    /**
     * Serializes terminal rootfs preparation, bind-mount snapshot, and PTY start with rootfs
     * installs and mount-policy mutations. Callers may invoke the unlocked snapshot helper
     * inside [block] without re-acquiring the non-reentrant mount lock.
     */
    internal suspend fun <T> withTerminalCreationLock(
        id: String,
        block: suspend () -> T,
    ): T = mountLockFor(id).withLock { block() }

    internal suspend fun terminalBindMountsSnapshotLocked(id: String): TerminalMountSnapshot {
        val generation = me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalRegistry.currentGeneration(id)
        val workspace = dao.getById(id) ?: return TerminalMountSnapshot(generation, emptyList())
        val extra = extraBindMountsFor(workspace)
        val terminalSdcardMode = effectiveProotSdcardMode(effectiveSdcardMode(workspace))
        return TerminalMountSnapshot(
            generation = generation,
            bindMounts = manager.effectiveBindMounts(terminalSdcardMode, extra),
        )
    }

    /**
     * Effective bind mounts for interactive terminal sessions.
     *
     * Because PRoot bind mounts are kernel-writable and an interactive bash session bypasses the
     * AI tool-layer read-only guard, `/sdcard` is ONLY mounted into the interactive terminal when
     * `sdcardMode == READ_WRITE` (never mounted in `READ_ONLY` mode).
     */
    suspend fun terminalBindMountsSnapshot(id: String): TerminalMountSnapshot = mountLockFor(id).withLock {
        terminalBindMountsSnapshotLocked(id)
    }

    suspend fun terminalBindMounts(id: String): List<WorkspaceBindMount> =
        terminalBindMountsSnapshot(id).bindMounts

    private fun requireRootfsWritableForPolicy(
        mode: WorkspaceSdcardMode,
        extraBindMounts: List<WorkspaceBindMount>,
        normalizedPath: String,
        displayPath: String,
    ) {
        if (WorkspaceSdcard.isWithin(normalizedPath)) {
            when (mode) {
                WorkspaceSdcardMode.READ_ONLY -> error(
                    "Cannot write to $displayPath: the workspace's shared-storage (/sdcard) mount is " +
                        "read-only. Ask the user to switch the workspace sdcard mode to " +
                        "read-write in workspace settings if this write is intended."
                )
                WorkspaceSdcardMode.NONE -> error(
                    "Cannot write to $displayPath: shared-storage (/sdcard) is not mounted for this workspace."
                )
                WorkspaceSdcardMode.READ_WRITE -> Unit
            }
        }
        val sharedTarget = WorkspaceSharedDirPreferences.MOUNT_TARGET
        if (normalizedPath == sharedTarget || normalizedPath.startsWith("$sharedTarget/")) {
            if (extraBindMounts.none { it.target == sharedTarget }) {
                error("Cannot write to $displayPath: /shared is not mounted for this workspace.")
            }
        }
    }

    /**
     * 文件 API 层的 sdcard 写入门禁: READ_ONLY 模式下, 指向 /sdcard 挂载区的写入
     * 一律拒绝。先做词法规范化折叠 `..` 和 `//`，防止路径穿越绕过。
     */
    suspend fun requireRootfsWritable(id: String, path: String) {
        val workspace = dao.getById(id) ?: return
        val mode = effectiveSdcardMode(workspace)
        if (mode != WorkspaceSdcardMode.READ_ONLY) return
        val normalized = runCatching { WorkspacePublicExport.normalizeRootfsPath(path) }
            .getOrElse { path.trim().trimEnd('/').ifBlank { "/" } }
        if (WorkspaceSdcard.isWithin(normalized)) {
            error(
                "Cannot write to $path: the workspace's shared-storage (/sdcard) mount is " +
                    "read-only. Ask the user to switch the workspace sdcard mode to " +
                    "read-write in workspace settings if this write is intended."
            )
        }
    }

    /**
     * Writes UTF-8 text to a Rootfs absolute path directly under the resolved host volume using
     * FD-relative `O_NOFOLLOW` traversal, serialized under [mountLockFor] against policy changes
     * (`setSdcardMode`, `setSharedDirEnabled`, permission revocation, and `delete`) using ONE
     * authoritative workspace snapshot for policy check, bind-mount resolution, and open/write.
     */
    suspend fun writeRootfsText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean = true,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val normalized = WorkspacePublicExport.normalizeRootfsPath(path)
        mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: error("Workspace not found: $id")
            val mode = effectiveSdcardMode(workspace)
            val extra = extraBindMountsFor(workspace)
            requireRootfsWritableForPolicy(
                mode = mode,
                extraBindMounts = extra,
                normalizedPath = normalized,
                displayPath = path,
            )
            manager.writeRootfsTextNoFollow(
                root = workspace.root,
                path = normalized,
                text = text,
                overwrite = overwrite,
                sdcardMode = mode,
                extraBindMounts = extra,
            )
        }
    }

    suspend fun createFolderInRootfs(id: String, path: String): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val normalized = WorkspacePublicExport.normalizeRootfsPath(path)
        mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: error("Workspace not found: $id")
            val mode = effectiveSdcardMode(workspace)
            val extra = extraBindMountsFor(workspace)
            requireRootfsWritableForPolicy(mode = mode, extraBindMounts = extra, normalizedPath = normalized, displayPath = path)
            manager.createRootfsFolderNoFollow(workspace.root, normalized, mode, extra)
        }
    }

    /**
     * P1-17 / P1-18: Non-destructive probe of core Linux binaries currently installed inside the
     * workspace's PRoot rootfs. Never stops running processes or modifies files.
     */
    data class CoreToolsProbeResult(
        val rootfsReady: Boolean,
        val installedTools: List<String>,
        val missingTools: List<String>,
        val manualOnlyMissingTools: List<String> = emptyList(),
    )

    suspend fun probeCoreTools(id: String): CoreToolsProbeResult = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext CoreToolsProbeResult(
            rootfsReady = false,
            installedTools = emptyList(),
            missingTools = CoreToolchainSpec.PROBE_BINARIES,
            manualOnlyMissingTools = CoreToolchainSpec.MANUAL_ONLY_BINARIES,
        )
        val hasRootfs = manager.hasRootfs(workspace.root)
        if (!hasRootfs) {
            return@withContext CoreToolsProbeResult(
                rootfsReady = false,
                installedTools = emptyList(),
                missingTools = CoreToolchainSpec.PROBE_BINARIES,
                manualOnlyMissingTools = CoreToolchainSpec.MANUAL_ONLY_BINARIES,
            )
        }
        val linuxDir = manager.linuxDir(workspace.root)
        val searchDirs = listOf("bin", "usr/bin", "usr/local/bin", "sbin", "usr/sbin", "root/.local/bin")
        val installed = mutableListOf<String>()
        val autoMissing = mutableListOf<String>()
        val manualMissing = mutableListOf<String>()
        fun hasBinary(binName: String): Boolean = searchDirs.any { rel ->
            val p = java.io.File(linuxDir, "$rel/$binName").toPath()
            java.nio.file.Files.isSymbolicLink(p) ||
                (java.nio.file.Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                    java.nio.file.Files.isExecutable(p))
        }
        for (bin in CoreToolchainSpec.PROBE_BINARIES) {
            val found = hasBinary(bin) || (bin == "fd" && hasBinary("fdfind"))
            if (found) {
                installed += bin
            } else if (bin in CoreToolchainSpec.MANUAL_ONLY_BINARIES) {
                manualMissing += bin
            } else {
                autoMissing += bin
            }
        }
        CoreToolsProbeResult(
            rootfsReady = true,
            installedTools = installed,
            missingTools = autoMissing + manualMissing,
            manualOnlyMissingTools = manualMissing,
        )
    }

    /**
     * Non-destructively installs missing core utilities inside an already-ready PRoot rootfs,
     * auto-detecting Alpine (`apk`) or Debian/Ubuntu (`apt-get`), preserving user packages
     * and `/workspace` files.
     */
    suspend fun installMissingToolchain(id: String): Result<String> = withContext(Dispatchers.IO) {
        toolchainLockFor(id).withLock {
            runCatching {
                val workspace = dao.getById(id) ?: error("Workspace not found: $id")
                val probe = probeCoreTools(id)
                if (!probe.rootfsReady) error("PRoot Linux 基础环境尚未安装")

                val linuxDir = manager.linuxDir(workspace.root)
                fun rootfsHas(rel: String): Boolean {
                    val p = java.io.File(linuxDir, rel).toPath()
                    return java.nio.file.Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                }

                // Re-run patcher with current DNS before package manager network calls
                val dnsServers = context?.let { ctx -> activeNetworkDnsServers(ctx) }.orEmpty()
                runCatching {
                    me.rerere.workspace.RootfsPatcher().patch(
                        linuxDir,
                        me.rerere.workspace.RootfsPatchOptions(nameservers = dnsServers),
                    )
                }

                val isAlpine = rootfsHas("sbin/apk") || rootfsHas("usr/bin/apk") || rootfsHas("etc/alpine-release")
                val isDebianLike = rootfsHas("usr/bin/apt-get") || rootfsHas("bin/apt-get")

                val missingAuto = probe.missingTools.filterNot { it in CoreToolchainSpec.MANUAL_ONLY_BINARIES }
                val needsUv = "uv" in probe.missingTools
                if (missingAuto.isEmpty() && !needsUv) {
                    return@runCatching "常用工具均已就绪"
                }

                if (missingAuto.isNotEmpty()) {
                    val installCmd: String
                    if (isAlpine) {
                        val apkPackages = CoreToolchainSpec.alpinePackagesFor(missingAuto)
                        // Ensure community repo is uncommented before apk update, then install requested packages
                        installCmd = buildString {
                            append("if [ -f /etc/apk/repositories ]; then ")
                            append("sed -i 's|^#\\(https\\?://.*/community\\)|\\1|' /etc/apk/repositories; ")
                            append("fi && apk update && apk add --no-cache ")
                            append(apkPackages.joinToString(" "))
                        }
                    } else if (isDebianLike) {
                        val aptPackages = CoreToolchainSpec.debianPackagesFor(missingAuto)
                        installCmd = buildString {
                            append("DEBIAN_FRONTEND=noninteractive apt-get update && ")
                            append("DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ")
                            append(aptPackages.joinToString(" "))
                            append(" && if command -v fdfind >/dev/null 2>&1 && ! command -v fd >/dev/null 2>&1; then ")
                            append("mkdir -p /usr/local/bin && ln -sf \"\$(command -v fdfind)\" /usr/local/bin/fd; fi")
                            append(" && apt-get clean")
                        }
                    } else {
                        error("未检测到支持的包管理器（仅支持 Alpine apk 或 Debian/Ubuntu apt-get）")
                    }

                    val res = executeCommand(id = id, command = installCmd, cwd = "", timeoutMillis = 600_000L)
                    if (res.exitCode != 0) {
                        error("安装失败 (exit=${res.exitCode}): ${res.stderr.ifBlank { res.stdout }.take(400)}")
                    }
                }

                // Install `uv` even when it is the ONLY missing utility; try official apk first on Alpine,
                // then fall back to Astral's standalone installer when curl is present.
                var uvErrorDetail: String? = null
                if (needsUv) {
                    val uvCmd = if (isAlpine) {
                        "((apk update >/dev/null 2>&1 || true) && apk add --no-cache uv) || " +
                            "(command -v curl >/dev/null 2>&1 && curl -LsSf https://astral.sh/uv/install.sh | sh && " +
                            "[ -x /root/.local/bin/uv ] && mkdir -p /usr/local/bin && ln -sf /root/.local/bin/uv /usr/local/bin/uv)"
                    } else {
                        "command -v curl >/dev/null 2>&1 && curl -LsSf https://astral.sh/uv/install.sh | sh && " +
                            "[ -x /root/.local/bin/uv ] && mkdir -p /usr/local/bin && ln -sf /root/.local/bin/uv /usr/local/bin/uv"
                    }
                    val uvRes = runCatching {
                        executeCommand(id = id, command = uvCmd, cwd = "", timeoutMillis = 180_000L)
                    }.getOrNull()
                    if (uvRes == null || uvRes.exitCode != 0) {
                        uvErrorDetail = uvRes?.stderr?.ifBlank { uvRes.stdout }?.take(200)
                    }
                }

                // Verify actual command availability inside PRoot after installation (`command -v`)
                // combined with filesystem probe, rather than trusting package-manager exit codes alone.
                val verifyCmd = CoreToolchainSpec.PROBE_BINARIES.joinToString("; ") { bin ->
                    if (bin == "fd") {
                        "(command -v fd >/dev/null 2>&1 || command -v fdfind >/dev/null 2>&1) && echo OK:fd"
                    } else {
                        "command -v $bin >/dev/null 2>&1 && echo OK:$bin"
                    }
                }
                val verifiedInShell = runCatching {
                    val vRes = executeCommand(id = id, command = verifyCmd, cwd = "", timeoutMillis = 30_000L)
                    vRes.stdout.lineSequence()
                        .map { it.trim() }
                        .filter { it.startsWith("OK:") }
                        .map { it.removePrefix("OK:") }
                        .toSet()
                }.getOrNull()

                val afterProbe = probeCoreTools(id)
                val effectiveInstalled = if (!verifiedInShell.isNullOrEmpty()) {
                    CoreToolchainSpec.PROBE_BINARIES.filter { it in verifiedInShell }
                } else {
                    afterProbe.installedTools
                }
                val stillMissing = CoreToolchainSpec.PROBE_BINARIES.filterNot { it in effectiveInstalled }
                val newlyInstalled = effectiveInstalled.filterNot { it in probe.installedTools }
                if (newlyInstalled.isEmpty() && stillMissing.isNotEmpty()) {
                    val detail = uvErrorDetail?.let { "：$it" }.orEmpty()
                    error("工具预装未生效，仍缺少：${stillMissing.joinToString(", ")}$detail")
                }
                if (stillMissing.isEmpty()) {
                    "常用工具已全部就绪（新增：${newlyInstalled.joinToString(", ")}）"
                } else {
                    "部分完成：已安装 ${newlyInstalled.joinToString(", ")}；仍缺少：${stillMissing.joinToString(", ")}"
                }
            }
        }
    }

    /**
     * Dual-mode core PRoot rootfs installer for the mandatory Bot workspace base.
     * Unpacks bundled `assets/workspace/rootfs-{arch}.tar.xz` when present, otherwise
     * downloads from the configured core rootfs URL with optional SHA-256 verification.
     */
    suspend fun installCoreRootfs(
        id: String,
        context: android.content.Context,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean {
        val isX8664 = (android.os.Build.SUPPORTED_ABIS ?: emptyArray()).firstOrNull()?.contains("x86_64") == true
        val arch = if (isX8664) "x86_64" else "aarch64"
        val assetPath = "workspace/rootfs-$arch.tar.xz"
        val fallbackUrl = if (isX8664) {
            me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_X86_64_URL
        } else {
            me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_AARCH64_URL
        }
        val expectedSha256 = if (isX8664) {
            me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_X86_64_SHA256
        } else {
            me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_AARCH64_SHA256
        }
        return mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: return@withLock false
            // Invalidate every existing terminal snapshot/session before replacing the rootfs
            // and serialize the whole install with terminal creation and mount-policy changes.
            me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalRegistry
                .bumpGenerationAndFinishAll(id)
            updateShellState(workspace, WorkspaceShellStatus.INSTALLING.name)
            try {
                runInterruptible(Dispatchers.IO) {
                    rootfsInstaller.installFromAssetOrUrl(
                        root = workspace.root,
                        assetName = assetPath,
                        // Let RootfsInstaller treat only FileNotFoundException (missing asset) as
                        // a fallback to the download URL; real resource/open errors must surface.
                        openBundledAsset = { name -> context.assets.open(name) },
                        url = fallbackUrl,
                        expectedSha256 = expectedSha256.takeIf { it.isNotBlank() },
                        onProgress = onProgress,
                    )
                }
                updateShellState(workspace, WorkspaceShellStatus.READY.name)
                true
            } catch (e: CancellationException) {
                withContext(NonCancellable) { restoreShellState(workspace) }
                throw e
            } catch (e: InterruptedException) {
                withContext(NonCancellable) { restoreShellState(workspace) }
                throw CancellationException("Core rootfs install cancelled").also { it.initCause(e) }
            } catch (e: Throwable) {
                runCatching {
                    Log.e(TAG, "installCoreRootfs failed: workspace=${workspace.id}, arch=$arch", e)
                }
                // P1-15: If download/hash/staging failed BEFORE modifying an intact existing rootfs,
                // keep READY instead of falsely marking a working environment BROKEN.
                val fallbackStatus = if (manager.hasRootfs(workspace.root)) {
                    WorkspaceShellStatus.READY.name
                } else {
                    WorkspaceShellStatus.BROKEN.name
                }
                updateShellState(workspace, fallbackStatus)
                throw e
            }
        }
    }

    suspend fun installRootfs(
        id: String,
        url: String,
        expectedSha256: String? = null,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean {
        if (dao.getById(id) == null) return false
        // Enforce the HTTPS/local-loopback policy at this internal boundary too, before
        // changing shell status, so non-UI callers cannot trigger a plaintext remote install.
        RootfsInstaller.requireAllowedDownloadUrl(url)
        // Remote rootfs downloads must be verified. Callers may pass an explicit digest;
        // the built-in core URLs fall back to the compile-time pinned digest so reinstalling
        // the default rootfs from the UI stays verified without an extra field.
        val effectiveSha256 = expectedSha256?.takeIf { it.isNotBlank() } ?: defaultSha256ForUrl(url)
        val installed = mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: return@withLock false
            // Bump the mount generation and finish all live interactive terminals under the lock
            // so no PTY stays attached to the old rootfs and in-flight terminal snapshots are
            // rejected instead of escaping teardown.
            me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalRegistry
                .bumpGenerationAndFinishAll(id)
            updateShellState(workspace, WorkspaceShellStatus.INSTALLING.name)
            // 重装会替换整个 rootfs: RootfsInstaller.install 在 WorkspaceManager 的进程
            // 生命周期锁内先 killAllBackground + closeAllManagedProcesses, 再解压替换,
            // 安装全程与 startBackground / startManagedProcess / deleteWorkspace 互斥,
            // 不会残留持有旧 rootfs fd 的进程或安装到一半的孤儿目录。
            try {
                // runInterruptible 让协程取消转成线程中断, 打断 install 内阻塞的下载/解压循环
                runInterruptible(Dispatchers.IO) {
                    rootfsInstaller.install(workspace.root, url, effectiveSha256, onProgress)
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    restoreShellState(workspace)
                }
                throw e
            } catch (e: InterruptedException) {
                withContext(NonCancellable) {
                    restoreShellState(workspace)
                }
                throw CancellationException("Rootfs install cancelled").also { it.initCause(e) }
            } catch (e: Throwable) {
                runCatching {
                    Log.e(
                        TAG,
                        "installRootfs failed: workspace=${workspace.id}, root=${workspace.root}, " +
                            "url=${redactRootfsUrlForLog(url)}",
                        e,
                    )
                }
                val fallbackStatus = if (manager.hasRootfs(workspace.root)) {
                    WorkspaceShellStatus.READY.name
                } else {
                    WorkspaceShellStatus.BROKEN.name
                }
                updateShellState(workspace, fallbackStatus)
                throw e
            }
            updateShellState(workspace, WorkspaceShellStatus.READY.name)
            true
        }
        if (!installed) return false
        // Mirror the onboarding/Hub flow: a custom rootfs may lack the common tools
        // (bash/rg/fd/jq/git/...); install them best-effort after the rootfs is ready.
        // Deliberately outside the mount lock: installMissingToolchain runs executeCommand,
        // which acquires mountLockFor(id) itself.
        installMissingToolchain(id).onFailure { error ->
            runCatching {
                Log.w(TAG, "installRootfs toolchain setup incomplete: workspace=$id", error)
            }
        }
        return true
    }

    suspend fun listFiles(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        limit: Int? = null,
    ): List<WorkspaceFileEntry> = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext emptyList()
        manager.ensureWorkspace(workspace.root)
        manager.listFiles(workspace.root, path, area, limit)
    }

    suspend fun readText(
        id: String,
        path: String,
    ): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        manager.readText(workspace.root, path)
    }

    suspend fun writeText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        manager.writeText(workspace.root, path, text, overwrite)
    }

    /**
     * 读取文本用于应用内预览/编辑, 支持两个存储区.
     * FILES 区走 [WorkspaceManager.readText] (自带大小保护); LINUX 区通过 exportFile 读入内存,
     * 因此这里对 LINUX 区显式做大小限制, 避免大文件撑爆内存.
     */
    suspend fun readTextForPreview(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): String = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        when (area) {
            WorkspaceStorageArea.FILES -> manager.readText(workspace.root, path)
            WorkspaceStorageArea.LINUX -> {
                val size = manager.fileSize(workspace.root, path, area)
                require(size <= MAX_PREVIEW_BYTES) {
                    "文件过大, 无法预览 (${size} bytes)"
                }
                // Re-check the byte budget while streaming: the file can grow after the
                // stat above (TOCTOU), and special sources may report an unreliable size.
                val out = BoundedByteArrayOutputStream(MAX_PREVIEW_BYTES, path)
                manager.exportFile(workspace.root, path, area, out)
                String(out.toByteArray(), Charsets.UTF_8)
            }
        }
    }

    suspend fun importFile(
        id: String,
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        manager.importFile(workspace.root, destinationPath, area, fileName, inputStream)
    }

    suspend fun fileSize(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): Long = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.fileSize(workspace.root, path, area)
    }

    suspend fun resolveFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        manager.resolveFile(workspace.root, path, area)
    }

    suspend fun exportFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        outputStream: OutputStream,
    ) = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.exportFile(workspace.root, path, area, outputStream)
    }

    /** 按 Rootfs 内绝对路径读取文件大小, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun rootfsFileSize(
        id: String,
        path: String,
    ): Long = withContext(Dispatchers.IO) {
        val normalized = WorkspacePublicExport.normalizeRootfsPath(path)
        mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: error("Workspace not found: $id")
            val extra = extraBindMountsFor(workspace)
            manager.ensureWorkspace(workspace.root)
            manager.rootfsFileSize(workspace.root, normalized, effectiveSdcardMode(workspace), extra)
        }
    }

    /** 按 Rootfs 内绝对路径导出文件内容, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun exportRootfsFile(
        id: String,
        path: String,
        outputStream: OutputStream,
    ) = withContext(Dispatchers.IO) {
        val normalized = WorkspacePublicExport.normalizeRootfsPath(path)
        mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: error("Workspace not found: $id")
            val extra = extraBindMountsFor(workspace)
            manager.ensureWorkspace(workspace.root)
            manager.exportRootfsFile(workspace.root, normalized, outputStream, effectiveSdcardMode(workspace), extra)
        }
    }

    /**
     * 按 Rootfs 内绝对路径读取有大小上限的文件内容: 在挂载锁内一次性完成路径解析与
     * 流式导出, 写入超过 [maxBytes] 立即失败 (不依赖导出前的 stat 检查, 避免 TOCTOU)。
     */
    suspend fun readRootfsBytes(
        id: String,
        path: String,
        maxBytes: Long,
    ): ByteArray = withContext(Dispatchers.IO) {
        val normalized = WorkspacePublicExport.normalizeRootfsPath(path)
        mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: error("Workspace not found: $id")
            val extra = extraBindMountsFor(workspace)
            manager.ensureWorkspace(workspace.root)
            val out = BoundedByteArrayOutputStream(maxBytes, path)
            manager.exportRootfsFile(
                workspace.root,
                normalized,
                out,
                effectiveSdcardMode(workspace),
                extra,
            )
            out.toByteArray()
        }
    }

    /**
     * Exports a file from the workspace's [area] into Android's public Downloads folder
     * (`Download/RikkaHub/<workspace>/`). Uses MediaStore.Downloads on Android 10+ (zero
     * storage permissions required).
     */
    suspend fun exportFileToDownloads(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        customFileName: String? = null,
    ): ExportedDownloadResult = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Android context is required for Downloads export" }
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        val fileName = customFileName?.takeIf { it.isNotBlank() }
            ?: path.substringAfterLast('/').ifBlank { "export.bin" }
        WorkspacePublicExport.exportToDownloads(
            context = ctx,
            workspaceName = workspace.name,
            fileName = fileName,
        ) { out ->
            manager.exportFile(workspace.root, path, area, out)
        }
    }

    /**
     * Exports a `/workspace/...` file to Android's public Downloads folder. Enforces lexical
     * normalization and containment inside `/workspace/` so rootfs or other bind mounts cannot
     * be exported via this path.
     */
    suspend fun exportWorkspacePathToDownloads(
        id: String,
        rootfsPath: String,
        customFileName: String? = null,
    ): ExportedDownloadResult = withContext(Dispatchers.IO) {
        val normalized = WorkspacePublicExport.normalizeRootfsPath(rootfsPath)
        require(normalized.startsWith("${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/")) {
            "Path must be a file inside /workspace/: $rootfsPath"
        }
        val relPath = normalized.removePrefix("${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/")
        require(relPath.isNotBlank()) { "Cannot export the /workspace directory itself" }
        exportFileToDownloads(id, WorkspaceStorageArea.FILES, relPath, customFileName)
    }

    /** 按 Rootfs 内绝对路径递归列出目录树, 支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun readFolderTree(
        id: String,
        path: String,
    ): WorkspaceTreeResult = withContext(Dispatchers.IO) {
        mountLockFor(id).withLock {
            val workspace = dao.getById(id) ?: error("Workspace not found: $id")
            val extra = extraBindMountsFor(workspace)
            manager.ensureWorkspace(workspace.root)
            manager.rootfsTree(
                root = workspace.root,
                path = path,
                sdcardMode = effectiveSdcardMode(workspace),
                extraBindMounts = extra,
            )
        }
    }

    suspend fun deleteFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        recursive: Boolean,
    ): Boolean {
        val deleted = withContext(Dispatchers.IO) {
            val workspace = dao.getById(id) ?: return@withContext false
            manager.deleteFile(workspace.root, path, recursive, area)
        }
        return deleted
    }

    /**
     * 清空该工作区客机 `/tmp` (宿主 `tmp/guest`) 的内容, 不触碰 `/workspace`、
     * proot 自身暂存文件或 rootfs 重装备份。不需要 shell 就绪。
     */
    suspend fun clearGuestTempDir(id: String): Boolean = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext false
        manager.clearGuestTempDir(workspace.root)
    }

    suspend fun moveFile(
        id: String,
        source: String,
        target: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        manager.ensureWorkspace(workspace.root)
        manager.moveFile(workspace.root, source, target, overwrite)
    }

    suspend fun executeCommand(
        id: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
    ): WorkspaceCommandResult {
        // Bail out before entering NonCancellable if caller is already cancelled.
        currentCoroutineContext().ensureActive()

        // Hold mountLockFor(id) across policy read AND process launch+registration, assigning
        // `tracked` inside an outer `try/finally` BEFORE exiting `withContext(NonCancellable + IO)`.
        // If the caller is cancelled while launch is in progress, resumption throws
        // CancellationException into `finally`, which ALWAYS sees `tracked`, unregisters it,
        // and terminates the entire process tree (zero leaked foreground processes).
        var tracked: WorkspaceManager.TrackedForegroundCommand? = null
        return try {
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    mountLockFor(id).withLock {
                        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
                        val effectiveSdcardMode = effectiveProotSdcardMode(effectiveSdcardMode(workspace))
                        val extra = extraBindMountsFor(workspace)
                        manager.ensureWorkspace(workspace.root)
                        tracked = manager.startTrackedForegroundCommand(
                            root = workspace.root,
                            command = command,
                            cwd = cwd,
                            timeoutMillis = timeoutMillis,
                            stdin = stdin,
                            sdcardMode = effectiveSdcardMode,
                            extraBindMounts = extra,
                            shellCompatibilityMode = workspace.shellCompatibilityMode,
                        )
                    }
                }
            } catch (e: IllegalStateException) {
                val msg = e.message.orEmpty()
                if (
                    msg.startsWith("Rootfs is not installed") ||
                    msg.startsWith("proot executable not found") ||
                    msg.startsWith("proot loader not found")
                ) {
                    return WorkspaceCommandResult(exitCode = 127, stdout = "", stderr = msg)
                }
                throw e
            }
            val launched = checkNotNull(tracked) { "Foreground command failed to initialize" }
            // runInterruptible 让协程取消转化为线程中断，从而打断阻塞的 Process.waitFor 并杀掉进程
            runInterruptible(Dispatchers.IO) {
                launched.process.readResult(
                    timeoutMillis = timeoutMillis,
                    stdin = stdin,
                    maxStdoutBytes = me.rerere.rikkahub.data.preferences.TermuxRuntime.maxStdoutBytes,
                    maxStderrBytes = me.rerere.rikkahub.data.preferences.TermuxRuntime.maxStderrBytes,
                )
            }
        } finally {
            val launched = tracked
            if (launched != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    manager.finishTrackedForegroundCommand(launched)
                    if (launched.process.isAlive) {
                        runCatching { terminateProcessTree(launched.process) }
                    }
                }
            }
        }
    }

    /**
     * Returns the bound workspace's installed PRoot rootfs directory when the workspace is
     * READY and its rootfs still contains a usable `/bin/sh`; otherwise null. Used by the
     * task scratch shell to reuse the workspace toolchain rootfs without installing a second
     * raw Alpine image.
     */
    suspend fun scratchWorkspaceRootfsDir(id: String): File? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) return@withContext null
        runCatching {
            val linuxDir = manager.linuxDir(workspace.root)
            linuxDir.takeIf { manager.hasRootfs(workspace.root) }
        }.getOrNull()
    }

    /**
     * Runs a foreground restricted command inside the bound workspace's installed PRoot rootfs
     * WITHOUT mounting `<workspace>/files` (`/workspace`), default workspace bind mounts, or
     * `/sdcard` — only the caller-supplied [bindMounts] (task-private writable dirs + deny
     * targets) and the task-private [guestTempDir] `/tmp` are exposed. Registered through the
     * shared manager lifecycle lock so workspace rootfs reinstall/deletion tears down running
     * restricted commands atomically, and serialized with mount-policy changes under
     * `mountLockFor(id)`.
     */
    suspend fun executeRestrictedCommand(
        id: String,
        command: String,
        guestTempDir: File,
        prootTempDir: File,
        bindMounts: List<WorkspaceBindMount>,
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        shellCompatibilityMode: Boolean = false,
    ): WorkspaceCommandResult {
        currentCoroutineContext().ensureActive()
        var tracked: WorkspaceManager.TrackedForegroundCommand? = null
        return try {
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    mountLockFor(id).withLock {
                        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
                        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
                            error("Workspace rootfs is not READY for workspace: $id")
                        }
                        // Keep the reused rootfs DNS aligned with the active device network
                        // before every restricted/scratch shell launch. RootfsPatcher preserves
                        // user-customized resolv.conf and only replaces app-generated/default DNS.
                        val restrictedDnsServers = context?.let { activeNetworkDnsServers(it) }.orEmpty()
                        if (context != null && restrictedDnsServers.isEmpty()) {
                            Log.w(
                                TAG,
                                "No active network DNS for restricted shell; preserving custom DNS or using defaults",
                            )
                        }
                        runCatching {
                            me.rerere.workspace.RootfsPatcher().patch(
                                manager.linuxDir(workspace.root),
                                me.rerere.workspace.RootfsPatchOptions(nameservers = restrictedDnsServers),
                            )
                        }.onFailure { error ->
                            Log.w(TAG, "Restricted shell rootfs DNS patch failed: ${error.message}")
                        }
                        tracked = manager.startTrackedRestrictedCommand(
                            root = workspace.root,
                            command = command,
                            guestTempDir = guestTempDir,
                            prootTempDir = prootTempDir,
                            bindMounts = bindMounts,
                            timeoutMillis = timeoutMillis,
                            shellCompatibilityMode = shellCompatibilityMode,
                        )
                    }
                }
            } catch (e: IllegalStateException) {
                val msg = e.message.orEmpty()
                if (
                    msg.startsWith("Rootfs is not installed") ||
                    msg.startsWith("Workspace rootfs is not READY") ||
                    msg.startsWith("proot executable not found") ||
                    msg.startsWith("proot loader not found")
                ) {
                    return WorkspaceCommandResult(exitCode = 127, stdout = "", stderr = msg)
                }
                throw e
            }
            val launched = checkNotNull(tracked) { "Restricted command failed to initialize" }
            runInterruptible(Dispatchers.IO) {
                launched.process.readResult(
                    timeoutMillis = timeoutMillis,
                    stdin = null,
                    maxStdoutBytes = me.rerere.rikkahub.data.preferences.TermuxRuntime.maxStdoutBytes,
                    maxStderrBytes = me.rerere.rikkahub.data.preferences.TermuxRuntime.maxStderrBytes,
                )
            }
        } finally {
            val launched = tracked
            if (launched != null) {
                withContext(NonCancellable + Dispatchers.IO) {
                    manager.finishTrackedForegroundCommand(launched)
                    if (launched.process.isAlive) {
                        runCatching { terminateProcessTree(launched.process) }
                    }
                }
            }
        }
    }

    suspend fun startBackground(
        id: String,
        command: String,
        cwd: String = "",
    ): BackgroundStatus {
        // Hold the workspace mount lifecycle lock across snapshot + process launch/registration
        // so a concurrent /shared disable or /sdcard downgrade can never miss a newly launched
        // background daemon, and never mount writable /sdcard into long-lived background daemons
        // when sdcardMode is READ_ONLY (matches interactive terminal isolation).
        return withContext(NonCancellable + Dispatchers.IO) {
            mountLockFor(id).withLock {
                val workspace = dao.getById(id) ?: error("Workspace not found: $id")
                val effectiveSdcardMode = effectiveProotSdcardMode(effectiveSdcardMode(workspace))
                val extra = extraBindMountsFor(workspace)
                manager.ensureWorkspace(workspace.root)
                manager.startBackground(
                    root = workspace.root,
                    command = command,
                    cwd = cwd,
                    sdcardMode = effectiveSdcardMode,
                    extraBindMounts = extra,
                    shellCompatibilityMode = workspace.shellCompatibilityMode,
                )
            }
        }
    }

    /** stdio MCP 依赖的 workspace 是否就绪: 存在且 shellStatus == READY (rootfs 已安装)。 */
    suspend fun isStdioWorkspaceReady(workspaceId: String): Boolean {
        if (workspaceId.isBlank()) return false
        val workspace = dao.getById(workspaceId) ?: return false
        return workspace.shellStatus == WorkspaceShellStatus.READY.name
    }

    /**
     * 在 [workspaceId] 的 rootfs 内启动一个长生命周期双工进程 (stdio MCP server)。
     * 要求 workspace 存在且 shellStatus == READY, 否则抛 [IllegalStateException]。
     * 返回的 [ManagedWorkspaceProcess] 由调用方负责读写与 close。
     */
    suspend fun startManagedMcpProcess(
        workspaceId: String,
        command: String,
        args: List<String>,
        cwd: String,
        env: Map<String, String>,
    ): ManagedWorkspaceProcess {
        val workspace = dao.getById(workspaceId) ?: error("Workspace not found: $workspaceId")
        if (workspace.shellStatus != WorkspaceShellStatus.READY.name) {
            throw IllegalStateException(
                "Workspace ${workspace.name} is not ready (shellStatus=${workspace.shellStatus}); " +
                    "install the rootfs before starting a stdio MCP server"
            )
        }
        // 启动+注册是不可取消的原子交接: runInterruptible 会在进程已启动并注册到
        // WorkspaceManager 之后、结果交还调用方之前, 因外层协程取消抛出 CancellationException,
        // 调用方永远拿不到 ManagedWorkspaceProcess, session.managedProcess 不会被设置, 进程
        // 泄漏。NonCancellable 让启动+注册要么完整发生, 要么未发生; Dispatchers.IO 仍只负责
        // 把阻塞的进程启动挪到后台线程。
        return withContext(NonCancellable + Dispatchers.IO) {
            manager.startManagedProcess(workspace.root, command, args, cwd, env)
        }
    }

    suspend fun backgroundStatus(id: String, taskId: String): BackgroundStatus? {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withContext(Dispatchers.IO) {
            manager.backgroundStatus(workspace.root, taskId)
        }
    }

    suspend fun listBackground(id: String): List<BackgroundStatus> {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withContext(Dispatchers.IO) {
            manager.listBackground(workspace.root)
        }
    }

    suspend fun killBackground(id: String, taskId: String): Boolean {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withContext(Dispatchers.IO) {
            manager.killBackground(workspace.root, taskId)
        }
    }

    suspend fun delete(id: String): Boolean = mountLockFor(id).withLock {
        val workspace = dao.getById(id) ?: return@withLock false
        // Bump mount generation + terminate any active interactive terminal sessions BEFORE removing files.
        me.rerere.rikkahub.ui.pages.extensions.workspace.WorkspaceTerminalRegistry.bumpGenerationAndFinishAll(id)
        // 先杀进程 + 删目录, 成功后再删 DB 行: 顺序反过来时文件删除失败会留下
        // 无法从 UI 重试删除的孤儿目录
        val deleted = withContext(Dispatchers.IO) {
            manager.deleteWorkspace(workspace.root)
        }
        if (!deleted && manager.workspaceDir(workspace.root).exists()) {
            Log.w(TAG, "Workspace directory not fully deleted, keeping DB row for retry: id=$id")
            return@withLock false
        }
        dao.deleteById(id)
        sharedDirPreferences?.removeWorkspace(id)
        cleanupAssistantReferences(id)
        // workspace 已删除: 引用它的 stdio MCP 配置从此不可能连接, 禁用它们, 避免永久
        // 悬空配置 (会话停在 WaitingForWorkspace) 和残留的旧工具表。禁用会触发 McpManager
        // 的 settings reconcile 关闭对应会话。
        disableStdioMcpServersForWorkspace(id)
        true
    }

    private suspend fun cleanupAssistantReferences(workspaceId: String) {
        settingsStore.update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.workspaceId?.toString() == workspaceId) {
                        assistant.copy(workspaceId = null)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    /** 禁用所有引用 [workspaceId] 且当前启用的 stdio MCP 配置。 */
    private suspend fun disableStdioMcpServersForWorkspace(workspaceId: String) {
        settingsStore.update { settings ->
            val updated = settings.mcpServers.map { server ->
                if (server is McpServerConfig.StdioTransportServer &&
                    server.workspaceId == workspaceId &&
                    server.commonOptions.enable
                ) {
                    server.clone(commonOptions = server.commonOptions.copy(enable = false))
                } else {
                    server
                }
            }
            settings.copy(mcpServers = updated)
        }
    }

    private suspend fun restoreShellState(workspace: WorkspaceEntity) {
        updateShellState(workspace.id, workspace.shellStatus)
    }

    private suspend fun updateShellState(
        workspace: WorkspaceEntity,
        shellStatus: String,
    ) = updateShellState(workspace.id, shellStatus)

    private suspend fun updateShellState(
        workspaceId: String,
        shellStatus: String,
    ) {
        dao.updateShellStatus(
            id = workspaceId,
            shellStatus = shellStatus,
            updatedAt = System.currentTimeMillis(),
        )
    }

    companion object {
        private const val TAG = "WorkspaceRepository"
        private const val MAX_PREVIEW_BYTES = 512L * 1024

        /** Redacts URL userinfo and secret query parameters before logging a failed install URL. */
        internal fun redactRootfsUrlForLog(url: String): String =
            me.rerere.rikkahub.data.ai.RequestLogRedaction.redactUrl(url)

        /**
         * PRoot bind mounts are always kernel-writable at the app UID, so ALL PRoot processes
         * (foreground shell, background daemons, interactive terminal) ONLY mount `/sdcard` when
         * the workspace is explicitly configured as [WorkspaceSdcardMode.READ_WRITE].
         * In [WorkspaceSdcardMode.READ_ONLY], `/sdcard` is read directly on host via
         * `workspace_read_file` (`O_NOFOLLOW`) and never mounted into PRoot.
         */
        internal fun effectiveProotSdcardMode(mode: WorkspaceSdcardMode): WorkspaceSdcardMode =
            if (mode == WorkspaceSdcardMode.READ_WRITE) WorkspaceSdcardMode.READ_WRITE
            else WorkspaceSdcardMode.NONE

        internal fun defaultSha256ForUrl(url: String): String? {
            val trimmed = url.trim()
            val candidate = when (trimmed) {
                me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_AARCH64_URL ->
                    me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_AARCH64_SHA256
                me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_X86_64_URL ->
                    me.rerere.rikkahub.BuildConfig.CORE_ROOTFS_X86_64_SHA256
                UBUNTU_BASE_2404_AMD64_URL -> UBUNTU_BASE_2404_AMD64_SHA256
                UBUNTU_BASE_2404_ARM64_URL -> UBUNTU_BASE_2404_ARM64_SHA256
                else -> null
            }
            return candidate?.takeIf { it.isNotBlank() }
        }

        private const val UBUNTU_BASE_2404_AMD64_URL =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-amd64.tar.gz"
        private const val UBUNTU_BASE_2404_ARM64_URL =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"
        private const val UBUNTU_BASE_2404_AMD64_SHA256 =
            "6bc2cde3930ad088b3bb46fa45279e96d25bc3810f209850ecbe4722711874f9"
        private const val UBUNTU_BASE_2404_ARM64_SHA256 =
            "7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048"
    }
}

/**
 * Pure decision rule for tearing down processes after shared-storage permission is revoked.
 * A workspace only "may have a shared mount" when it has an explicit/non-NONE stored mode,
 * `/shared` is enabled, or it actually resolved a non-NONE mount while permission was granted
 * in this process. A workspace created without permission and never configured must not be
 * torn down on every ON_RESUME, and a revocation already handled must not repeat-kill new
 * (necessarily mount-less) processes until permission is granted again.
 */
internal fun shouldTeardownWorkspaceForRevokedSharedAccess(
    hasAllFilesAccess: Boolean,
    sdcardMode: WorkspaceSdcardMode,
    sharedDirEnabled: Boolean,
    sdcardMayHaveBeenMounted: Boolean,
    revocationAlreadyHandled: Boolean,
): Boolean {
    if (hasAllFilesAccess) return false
    if (revocationAlreadyHandled) return false
    return sharedDirEnabled ||
        sdcardMode != WorkspaceSdcardMode.NONE ||
        sdcardMayHaveBeenMounted
}

/**
 * In-memory sink that enforces [maxBytes] while [WorkspaceSafeFiles.exportFileNoFollow] streams
 * into it. `close()` is intentionally a no-op because the exporter closes the sink via `use`.
 */
private class BoundedByteArrayOutputStream(
    private val maxBytes: Long,
    private val displayPath: String,
) : OutputStream() {
    private val delegate = ByteArrayOutputStream()
    private var total = 0L

    private fun account(delta: Long) {
        total += delta
        if (total > maxBytes) {
            throw IllegalArgumentException(
                "File is too large to read: $displayPath (max $maxBytes bytes)"
            )
        }
    }

    override fun write(b: Int) {
        account(1)
        delegate.write(b)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        account(len.toLong())
        delegate.write(b, off, len)
    }

    override fun close() = Unit

    fun toByteArray(): ByteArray = delegate.toByteArray()
}
