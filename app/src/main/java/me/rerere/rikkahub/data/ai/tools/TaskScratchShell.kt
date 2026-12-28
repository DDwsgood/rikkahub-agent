package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceSafeFiles
import me.rerere.workspace.WorkspaceTempDirs

internal const val SCRATCH_SHELL = "workspace_scratch_shell"

internal const val SCRATCH_SHELL_DESCRIPTION =
    "Run a foreground shell command using the bound workspace's full toolchain (bash, python3, node, git, " +
        "rg, fd, jq, curl, ssh, zip, uv, etc.) in an isolated temporary environment starting in /tmp. " +
        "/workspace, /sdcard, and other user storage are inaccessible; /root, /home, /tmp, /var, /run, and " +
        "/dev/shm are task-private writable dirs. Store scratch files and outputs under /tmp (writable runtime, " +
        "log, cache, and lib dirs are provided). Files under /tmp survive across calls in this task turn and CAN " +
        "be registered as deliverables via task_register_artifact before the turn ends; temporary files and " +
        "task-private HOME/var state are cleaned up after the turn. Request the workspace pack only if files " +
        "must persist in /workspace."

/** User-storage targets inside the reused workspace rootfs that the scratch shell must never expose. */
internal val RESTRICTED_DENY_TARGETS = listOf(
    "/sdcard",
    "/shared",
    "/upload",
    "/tool_outputs",
    "/skills",
)

internal data class ScratchDirLayout(
    val baseDir: File,
    val prootTempDir: File,
    val guestTempDir: File,
    val varDir: File,
    val varTmpDir: File,
    val varLogDir: File,
    val varCacheDir: File,
    val varLibDir: File,
    /** Task-private guest `/root` (never the workspace rootfs `/root`). */
    val homeDir: File,
    /** Task-private guest `/home` (never the workspace rootfs `/home`). */
    val usersHomeDir: File,
    val runDir: File,
    val shmDir: File,
    val denyDir: File,
) {
    fun ensurePrepared() {
        baseDir.mkdirs()
        prootTempDir.mkdirs()
        WorkspaceTempDirs.ensureGuestTempSubdirs(guestTempDir)
        varDir.mkdirs()
        listOf(varTmpDir, varLogDir, varCacheDir, varLibDir, File(varDir, "run")).forEach { it.mkdirs() }
        homeDir.mkdirs()
        usersHomeDir.mkdirs()
        runCatching { Files.setPosixFilePermissions(homeDir.toPath(), PosixFilePermissions.fromString("rwx------")) }
        runCatching {
            Files.setPosixFilePermissions(usersHomeDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        // Make the task-private runtime/var directories writable by the app UID (the
        // PRoot guest root maps to that UID) so tools writing logs/caches/lib state do not
        // fail with EACCES.
        listOf(varDir, varTmpDir, varLogDir, varCacheDir, varLibDir, File(varDir, "run")).forEach { dir ->
            runCatching { Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x")) }
        }
        runDir.mkdirs()
        File(runDir, "lock").mkdirs()
        shmDir.mkdirs()
        if (!denyDir.exists()) {
            denyDir.mkdirs()
        }
        // Empty 0000 directory used to shadow /workspace and other restricted directories so any
        // access returns EACCES without exposing host/user data or breaking legitimate runtime dirs.
        runCatching { Files.setPosixFilePermissions(denyDir.toPath(), PosixFilePermissions.fromString("---------")) }
    }

    fun cleanup() {
        runCatching {
            if (denyDir.exists()) {
                Files.setPosixFilePermissions(denyDir.toPath(), PosixFilePermissions.fromString("rwx------"))
            }
        }
        WorkspaceSafeFiles.deleteRecursivelyNoFollow(baseDir)
    }

    companion object {
        fun under(rootDir: File): ScratchDirLayout {
            val varDir = File(rootDir, "var")
            return ScratchDirLayout(
                baseDir = rootDir,
                prootTempDir = File(rootDir, "proot-tmp"),
                guestTempDir = File(rootDir, "guest-tmp"),
                varDir = varDir,
                varTmpDir = File(varDir, "tmp"),
                varLogDir = File(varDir, "log"),
                varCacheDir = File(varDir, "cache"),
                varLibDir = File(varDir, "lib"),
                homeDir = File(rootDir, "home"),
                usersHomeDir = File(rootDir, "users-home"),
                runDir = File(rootDir, "run"),
                shmDir = File(rootDir, "shm"),
                denyDir = File(rootDir, "deny"),
            )
        }
    }
}

/**
 * Builds the bind-mount overlay table for a task scratch shell that reuses the bound
 * workspace's installed toolchain rootfs:
 * - Always shadows `/workspace` with an inaccessible empty directory (`denyDir`, `0000`).
 * - Shadows any pre-existing restricted mountpoint stubs inside [linuxDir] (`/sdcard`, `/shared`,
 *   `/upload`, `/tool_outputs`, `/skills`) with `denyDir`; `/home` is overlaid privately instead.
 * - Overlays task-private writable dirs for `/root` (`HOME`), `/home`, `/var` (so `/var/log`,
 *   `/var/cache`, `/var/tmp`, `/var/lib`, `/var/run` are writable), `/run`, and `/dev/shm`.
 *   `/tmp` is bound by `ProotShellRunner` to the task-private guest temp directory.
 * - Never exposes the workspace rootfs `/root`, `/home`, `/var`, `/run`, or `/dev/shm` state.
 */
internal fun buildRestrictedScratchBindMounts(
    layout: ScratchDirLayout,
    linuxDir: File?,
): List<WorkspaceBindMount> = buildList {
    add(WorkspaceBindMount(source = layout.denyDir, target = "/workspace"))
    add(WorkspaceBindMount(source = layout.homeDir, target = "/root"))
    add(WorkspaceBindMount(source = layout.usersHomeDir, target = "/home"))
    add(WorkspaceBindMount(source = layout.varDir, target = "/var"))
    add(WorkspaceBindMount(source = layout.runDir, target = "/run"))
    add(WorkspaceBindMount(source = layout.shmDir, target = "/dev/shm"))
    // ProotShellRunner binds the same guestTempDir to /tmp explicitly and skips duplicate
    // explicit targets; including it here keeps the table self-documenting and testable.
    add(WorkspaceBindMount(source = layout.guestTempDir, target = "/tmp"))

    if (linuxDir != null) {
        for (target in RESTRICTED_DENY_TARGETS) {
            val rel = target.trimStart('/')
            val entryPath = File(linuxDir, rel).toPath()
            if (Files.exists(entryPath, LinkOption.NOFOLLOW_LINKS)) {
                add(WorkspaceBindMount(source = layout.denyDir, target = target))
            }
        }
    }
}

/**
 * Tracks in-flight scratch-shell operations so [TaskScratchShell.close] never deletes the
 * task's temporary overlay/layout while a command or artifact export is still using it. When
 * close is requested during an active operation the deletion is deferred until the last
 * operation finishes; new operations are rejected immediately once closing starts.
 */
internal class ScratchShellCloseGate {
    enum class CloseResult { ALREADY_CLOSED, CLOSED_NOW, DEFERRED }

    private val lock = Any()
    private var closing = false
    private var closed = false
    private var activeOperations = 0

    val isClosed: Boolean get() = synchronized(lock) { closed }

    fun beginOperation() {
        synchronized(lock) {
            check(!closed && !closing) { "Temporary shell closed" }
            activeOperations++
        }
    }

    /** @return true when this was the last active operation and a deferred close must run now. */
    fun endOperation(): Boolean {
        synchronized(lock) {
            check(activeOperations > 0) { "No active scratch shell operation" }
            activeOperations--
            if (activeOperations == 0 && closing && !closed) {
                closed = true
                return true
            }
            return false
        }
    }

    fun requestClose(): CloseResult {
        synchronized(lock) {
            if (closed) return CloseResult.ALREADY_CLOSED
            closing = true
            if (activeOperations > 0) return CloseResult.DEFERRED
            closed = true
            return CloseResult.CLOSED_NOW
        }
    }
}

/**
 * Task-only temporary scratch shell. It reuses the bound READY workspace's installed PRoot
 * rootfs/toolchain (so `bash`, `python3`, `node`, `git`, `rg`, `fd`, `jq`, `curl`, `ssh`,
 * `zip`, `uv`, etc. are available exactly like workspace_shell), while mounting task-private
 * writable dirs over `/root`, `/home`, `/tmp`, `/var`, `/run`, `/dev/shm` and denying
 * `/workspace` plus user-storage targets (`/sdcard`, `/shared`, `/upload`, `/tool_outputs`,
 * `/skills`). Only the task's isolated cache folder is deleted on close; the user's workspace
 * `/workspace` files are never mounted and the shared toolchain rootfs is never deleted.
 * Note: reusing the workspace rootfs shares its system dirs (`/usr`, `/bin`, `/lib`, `/etc`)
 * with the workspace toolchain; user config/state under `/root`, `/home`, `/var`, `/run`, and
 * `/dev/shm` is isolated by the task-private overlays below.
 */
internal class TaskScratchShell(
    private val context: Context,
    private val workspaceId: String,
    private val compatibilityMode: Boolean,
    private val workspaceRepository: WorkspaceRepository,
) {
    private val layout = ScratchDirLayout.under(
        File(File(context.cacheDir, "task-shells"), Uuid.random().toString()),
    )
    private val prepLock = Any()
    private val closeGate = ScratchShellCloseGate()
    private var prepared = false

    private fun ensurePrepared() {
        synchronized(prepLock) {
            check(!closeGate.isClosed) { "Temporary shell closed" }
            if (prepared) return
            layout.ensurePrepared()
            prepared = true
        }
    }

    private fun cleanupResources() {
        synchronized(prepLock) {
            prepared = false
            runCatching { layout.cleanup() }
        }
    }

    /**
     * Copies the standalone `uv` executable out of the workspace rootfs `/root/.local/bin/uv`
     * (when uv was installed there with a `/usr/local/bin/uv` symlink) into the task-private
     * HOME. Because `/root` is shadowed by a private dir, the symlink would otherwise dangle;
     * copying only this executable preserves the workspace toolchain contract without
     * exposing the workspace `/root` config/cache/secrets. NOFOLLOW prevents symlink games.
     */
    private fun seedUserToolchain(linuxDir: File) {
        val destination = File(File(layout.homeDir, ".local"), "bin/uv")
        if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val sourceExists = runCatching {
            WorkspaceSafeFiles.withPinnedDir(
                linuxDir,
                listOf("root", ".local", "bin"),
                createMissing = false,
            ) { sds, dirPath ->
                val leaf = dirPath.fileSystem.getPath("uv")
                val attrs = runCatching {
                    sds.getFileAttributeView(
                        leaf,
                        java.nio.file.attribute.BasicFileAttributeView::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    ).readAttributes()
                }.getOrNull()
                attrs != null && !attrs.isSymbolicLink && attrs.isRegularFile
            }
        }.getOrDefault(false)
        if (!sourceExists) return
        runCatching {
            WorkspaceSafeFiles.withPinnedDir(
                layout.homeDir,
                listOf(".local", "bin"),
                createMissing = true,
            ) { _, _ -> }
            WorkspaceSafeFiles.copyInRootNoFollow(
                srcRoot = linuxDir,
                srcRelPath = "root/.local/bin/uv",
                dstRoot = layout.homeDir,
                dstParentRelPath = ".local/bin",
                requestedName = "uv",
                allocateUniqueName = false,
            )
            runCatching {
                Files.setPosixFilePermissions(destination.toPath(), PosixFilePermissions.fromString("rwx------"))
            }
        }.onFailure { error ->
            Log.d(TAG, "Scratch uv seed skipped: ${error.message}")
        }
    }

    /**
     * Symlink-safe export of a file inside this task's isolated `/tmp` directory so
     * `task_register_artifact` can stage `/tmp/...` deliverables without the `workspace` pack.
     */
    fun exportGuestTmpFile(rootfsPath: String, outputStream: OutputStream) {
        val normalized = me.rerere.rikkahub.data.files.WorkspacePublicExport.normalizeRootfsPath(rootfsPath)
        require(normalized.startsWith("/tmp/")) {
            "Scratch shell artifact export only allows /tmp/... paths: $rootfsPath"
        }
        val relPath = normalized.removePrefix("/tmp/")
        require(relPath.isNotEmpty()) { "Empty /tmp artifact path: $rootfsPath" }
        closeGate.beginOperation()
        try {
            synchronized(prepLock) {
                ensurePrepared()
                WorkspaceSafeFiles.exportFileNoFollow(
                    root = layout.guestTempDir,
                    relPath = relPath,
                    outputStream = outputStream,
                    displayPath = rootfsPath,
                )
            }
        } finally {
            if (closeGate.endOperation()) cleanupResources()
        }
    }

    fun tool(authorized: suspend () -> Boolean) = Tool(
        name = SCRATCH_SHELL,
        description = SCRATCH_SHELL_DESCRIPTION,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("command", buildJsonObject { put("type", "string") })
                    put("description", buildJsonObject { put("type", "string") })
                    put("timeout", buildJsonObject {
                        put("type", "integer")
                        put("description", "Optional foreground command timeout in seconds.")
                    })
                },
                required = listOf("command"),
            )
        },
        // Fixed true: the scratch shell must never inherit a workspace tool-approval override.
        needsApproval = { true },
        execute = { input ->
            val obj = input.jsonObject
            val command = obj["command"]?.jsonPrimitive?.contentOrNull ?: error("command is required")
            WorkspacePathGuard.checkShellCommand(command)?.let { error(it) }
            check(authorized()) { "Temporary shell unavailable" }
            closeGate.beginOperation()
            try {
                runInterruptible(Dispatchers.IO) {
                    synchronized(prepLock) {
                        ensurePrepared()
                    }
                }
                val configuredDefaultMs = TermuxRuntime.commandTimeoutMs.coerceAtLeast(1_000L)
                val timeoutMillis = obj["timeout"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    ?.takeIf { it > 0L }
                    ?.let { sec ->
                        val clamped = sec.coerceIn(1L, TermuxDefaults.MAX_COMMAND_TIMEOUT_SECONDS.toLong())
                        TermuxDefaults.clampCommandTimeoutMs(clamped * 1_000L)
                    }
                    ?: configuredDefaultMs
                check(authorized()) { "Temporary shell authorization changed" }
                val linuxDir: File? = runCatching {
                    workspaceRepository.scratchWorkspaceRootfsDir(workspaceId)
                }.getOrNull()
                runInterruptible(Dispatchers.IO) {
                    synchronized(prepLock) {
                        ensurePrepared()
                        if (linuxDir != null) {
                            runCatching { seedUserToolchain(linuxDir) }
                        }
                    }
                }
                val result = workspaceRepository.executeRestrictedCommand(
                    id = workspaceId,
                    command = command,
                    guestTempDir = layout.guestTempDir,
                    prootTempDir = layout.prootTempDir,
                    bindMounts = buildRestrictedScratchBindMounts(layout, linuxDir),
                    timeoutMillis = timeoutMillis,
                    shellCompatibilityMode = compatibilityMode,
                )
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("exitCode", result.exitCode)
                    put("stdout", result.stdout)
                    put("stderr", result.stderr)
                    put("timedOut", result.timedOut)
                    if (result.truncated) put("truncated", true)
                }.toString()))
            } finally {
                if (closeGate.endOperation()) cleanupResources()
            }
        },
    )

    /** @return true when resources are closed now; false when close is deferred until active commands finish. */
    fun close(): Boolean = when (closeGate.requestClose()) {
        ScratchShellCloseGate.CloseResult.ALREADY_CLOSED -> true
        ScratchShellCloseGate.CloseResult.CLOSED_NOW -> {
            cleanupResources()
            true
        }
        ScratchShellCloseGate.CloseResult.DEFERRED -> false
    }

    private companion object {
        const val TAG = "TaskScratchShell"
    }
}
