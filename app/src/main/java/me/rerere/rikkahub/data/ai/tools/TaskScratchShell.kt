package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.os.Build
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
import me.rerere.rikkahub.BuildConfig
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.terminateProcessTree
import me.rerere.workspace.readResult
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceSafeFiles
import me.rerere.workspace.WorkspaceTempDirs

internal const val SCRATCH_SHELL = "workspace_scratch_shell"

internal data class ScratchDirLayout(
    val baseDir: File,
    val prootTempDir: File,
    val guestTempDir: File,
    val varTmpDir: File,
    val homeDir: File,
    val varLogDir: File,
    val varCacheDir: File,
    val runDir: File,
    val shmDir: File,
    val denyDir: File,
) {
    fun ensurePrepared() {
        baseDir.mkdirs()
        prootTempDir.mkdirs()
        WorkspaceTempDirs.ensureGuestTempSubdirs(guestTempDir)
        varTmpDir.mkdirs()
        homeDir.mkdirs()
        runCatching { Files.setPosixFilePermissions(homeDir.toPath(), PosixFilePermissions.fromString("rwx------")) }
        varLogDir.mkdirs()
        varCacheDir.mkdirs()
        runCatching { Files.setPosixFilePermissions(varLogDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x")) }
        runCatching { Files.setPosixFilePermissions(varCacheDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x")) }
        runDir.mkdirs()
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
        fun under(rootDir: File): ScratchDirLayout = ScratchDirLayout(
            baseDir = rootDir,
            prootTempDir = File(rootDir, "proot-tmp"),
            guestTempDir = File(rootDir, "guest-tmp"),
            varTmpDir = File(rootDir, "var-tmp"),
            homeDir = File(rootDir, "home"),
            varLogDir = File(rootDir, "var-log"),
            varCacheDir = File(rootDir, "var-cache"),
            runDir = File(rootDir, "run"),
            shmDir = File(rootDir, "shm"),
            denyDir = File(rootDir, "deny"),
        )
    }
}

private val RESTRICTED_SHADOW_TARGETS = listOf(
    "/sdcard",
    "/shared",
    "/upload",
    "/tool_outputs",
    "/skills",
    "/home",
)

/**
 * Builds the bind-mount overlay table for a disposable task root:
 * - Always shadows `/workspace` with an inaccessible empty directory (`denyDir`, `0000`).
 * - Shadows any pre-existing restricted mountpoint stubs inside [linuxDir] (`/sdcard`, `/shared`,
 *   `/upload`, `/tool_outputs`, `/skills`, `/home`) with `denyDir`.
 * - Redirects `/root` (`$HOME`), `/var/tmp`, `/var/log`, `/var/cache`, `/run` (and `/var/run`
 *   when not a symlink), and `/dev/shm` to per-task writable directories to prevent `EACCES`
 *   for `python3`, `uv`, `node`, `git`, `matplotlib`, package/log tools, etc.
 */
internal fun buildRestrictedScratchBindMounts(
    layout: ScratchDirLayout,
    linuxDir: File?,
): List<WorkspaceBindMount> = buildList {
    add(WorkspaceBindMount(source = layout.denyDir, target = "/workspace"))
    add(WorkspaceBindMount(source = layout.homeDir, target = "/root"))
    add(WorkspaceBindMount(source = layout.varTmpDir, target = "/var/tmp"))
    add(WorkspaceBindMount(source = layout.varLogDir, target = "/var/log"))
    add(WorkspaceBindMount(source = layout.varCacheDir, target = "/var/cache"))
    add(WorkspaceBindMount(source = layout.runDir, target = "/run"))
    add(WorkspaceBindMount(source = layout.shmDir, target = "/dev/shm"))

    if (linuxDir != null) {
        val varRunPath = File(linuxDir, "var/run").toPath()
        if (Files.exists(varRunPath, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(varRunPath)) {
            add(WorkspaceBindMount(source = layout.runDir, target = "/var/run"))
        }

        for (target in RESTRICTED_SHADOW_TARGETS) {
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
 * workspace/rootfs while a command or artifact export is still using it. When close is
 * requested during an active operation the deletion is deferred until the last operation
 * finishes; new operations are rejected immediately once closing starts.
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
 * Extract the verified base image into a disposable root. No directory from a user's
 * workspace is used, even when a task modifies system files outside the temporary mounts.
 * All mutable temp/home/log/cache/runtime directories live inside this task's cache folder and
 * are cleaned up when the turn finishes; files written under `/tmp` can be staged via
 * `task_register_artifact` before turn completion.
 */
internal class TaskScratchShell(
    private val context: Context,
    private val compatibilityMode: Boolean,
) {
    private val layout = ScratchDirLayout.under(
        File(File(context.cacheDir, "task-shells"), Uuid.random().toString()),
    )
    private val prepLock = Any()
    private val manager = WorkspaceManager(
        baseDir = File(layout.baseDir, "roots"),
        shellRunner = ProotShellRunner(File(context.applicationInfo.nativeLibraryDir), mountWorkspace = false),
    )
    private val root = Uuid.random().toString()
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
            runCatching { manager.deleteWorkspace(root) }
            prepared = false
            runCatching { layout.cleanup() }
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
        description = "Run a foreground shell command using a fresh Alpine image (check tool availability first) " +
            "in an isolated temporary environment starting in /tmp. /workspace and user storage are isolated and inaccessible; " +
            "store scratch files and outputs under /tmp (writable runtime/log/cache dirs are provided). " +
            "Files under /tmp survive across calls in this task turn and CAN be registered as deliverables via task_register_artifact " +
            "before the turn ends; temporary files are cleaned up after the turn. Request the workspace pack only if files must persist in /workspace.",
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
                        if (!manager.hasRootfs(root)) {
                            val x86 = Build.SUPPORTED_ABIS.firstOrNull() == "x86_64"
                            val arch = if (x86) "x86_64" else "aarch64"
                            RootfsInstaller(manager).installFromAssetOrUrl(
                                root = root,
                                assetName = "task-shell/$arch.tar.gz",
                                openBundledAsset = { context.assets.open("task-shell/$arch.bin") },
                                url = if (x86) BuildConfig.CORE_ROOTFS_X86_64_URL else BuildConfig.CORE_ROOTFS_AARCH64_URL,
                                expectedSha256 = if (x86) BuildConfig.CORE_ROOTFS_X86_64_SHA256 else BuildConfig.CORE_ROOTFS_AARCH64_SHA256,
                            )
                        }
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
                val result = runInterruptible(Dispatchers.IO) {
                    val tracked = manager.startTrackedRestrictedCommand(
                        root = root,
                        command = command,
                        guestTempDir = layout.guestTempDir,
                        prootTempDir = layout.prootTempDir,
                        bindMounts = buildRestrictedScratchBindMounts(layout, manager.linuxDir(root)),
                        timeoutMillis = timeoutMillis,
                        shellCompatibilityMode = compatibilityMode,
                    )
                    try {
                        tracked.process.readResult(
                            timeoutMillis = timeoutMillis,
                            stdin = null,
                            maxStdoutBytes = TermuxRuntime.maxStdoutBytes,
                            maxStderrBytes = TermuxRuntime.maxStderrBytes,
                        )
                    } finally {
                        if (tracked.process.isAlive) runCatching { terminateProcessTree(tracked.process) }
                        manager.finishTrackedForegroundCommand(tracked)
                    }
                }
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
}
