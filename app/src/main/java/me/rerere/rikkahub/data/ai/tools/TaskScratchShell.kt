package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.network.activeNetworkDnsServers
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import me.rerere.rikkahub.data.preferences.TermuxRuntime
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceSafeFiles
import me.rerere.workspace.WorkspaceTempDirs

internal const val SCRATCH_SHELL = "workspace_scratch_shell"

internal const val SCRATCH_SHELL_DESCRIPTION =
    "Run a foreground shell command using the bound workspace's full toolchain (bash, python3, node, git, " +
        "rg, fd, jq, curl, ssh, zip, uv, etc.) in a temporary environment starting in /tmp. " +
        "/workspace, /sdcard, and other user storage are inaccessible; host /proc and /sys are hidden with " +
        "empty task-private directories and /dev exposes only safe basic devices (/dev/null, /dev/zero, " +
        "/dev/random, /dev/urandom, plus /dev/full and /dev/tty when available) — /dev/fd, /dev/stdin, " +
        "/dev/stdout, /dev/stderr, /dev/core, and process-root/cwd links are unavailable. " +
        "/etc, /opt, /usr/local, /root, /home, /tmp, /var, /run, /srv, /mnt, /media, and /dev/shm are " +
        "task-private and cleaned up after the turn. The system toolchain directories (/usr, /bin, /sbin, " +
        "/lib, /lib64) are reused read/write from the bound workspace rootfs so those tools are available; " +
        "do not modify them. Task-private /var keeps log/cache/tmp/lib writable; Alpine apk public keys/db or " +
        "Debian dpkg status are seeded per task (apt lists stay empty), but package installs into shared system " +
        "dirs are not isolated, and apt or global npm/pip/cargo installs into /usr/local, /opt, or /root are " +
        "task-private/ephemeral and not guaranteed to match workspace tooling — avoid package-manager changes. " +
        "Store scratch files and outputs under /tmp. Files under /tmp survive across calls in this task turn " +
        "and CAN be registered as deliverables via task_register_artifact before the turn ends. Request the " +
        "workspace pack only if files must persist in /workspace."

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
    /** Root containing the task-private `etc/` directory; RootfsPatcher patches this root only. */
    val etcRootDir: File,
    /** Task-private guest `/etc` (synthesized minimal safe copy; never workspace `/etc`). */
    val etcDir: File,
    /** Task-private empty guest `/opt` (hides user `/opt` data). */
    val optDir: File,
    /** Task-private guest `/usr/local` (hides user `/usr/local`; seeded with fd/uv shims). */
    val usrLocalDir: File,
    val srvDir: File,
    val mntDir: File,
    val mediaDir: File,
    /** Task-private copy of Alpine `/lib/apk/db` data when present. */
    val apkDbDir: File,
    /** Task-private guest `/root` (never the workspace rootfs `/root`). */
    val homeDir: File,
    /** Task-private guest `/home` (never the workspace rootfs `/home`). */
    val usersHomeDir: File,
    val runDir: File,
    val shmDir: File,
    /** Task-private empty guest `/proc` shadow: hides host procfs magic links completely. */
    val procDir: File,
    /** Task-private empty guest `/sys` shadow: hides host sysfs. */
    val sysDir: File,
    /** Task-private guest `/dev` shadow: only safe host device nodes are bound over it. */
    val devDir: File,
    val denyDir: File,
) {
    fun ensurePrepared() {
        baseDir.mkdirs()
        prootTempDir.mkdirs()
        WorkspaceTempDirs.ensureGuestTempSubdirs(guestTempDir)
        varDir.mkdirs()
        listOf(varTmpDir, varLogDir, varCacheDir, varLibDir, File(varDir, "run")).forEach { it.mkdirs() }
        etcRootDir.mkdirs()
        etcDir.mkdirs()
        optDir.mkdirs()
        usrLocalDir.mkdirs()
        File(usrLocalDir, "bin").mkdirs()
        srvDir.mkdirs()
        mntDir.mkdirs()
        mediaDir.mkdirs()
        apkDbDir.mkdirs()
        homeDir.mkdirs()
        usersHomeDir.mkdirs()
        runCatching { Files.setPosixFilePermissions(homeDir.toPath(), PosixFilePermissions.fromString("rwx------")) }
        runCatching {
            Files.setPosixFilePermissions(usersHomeDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        // Make the task-private runtime/var/overlay directories writable by the app UID (the
        // PRoot guest root maps to that UID) so tools writing logs/caches/lib state do not
        // fail with EACCES.
        listOf(
            varDir, varTmpDir, varLogDir, varCacheDir, varLibDir, File(varDir, "run"),
            etcDir, optDir, usrLocalDir, srvDir, mntDir, mediaDir, apkDbDir,
        ).forEach { dir ->
            runCatching { Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x")) }
        }
        runDir.mkdirs()
        File(runDir, "lock").mkdirs()
        shmDir.mkdirs()
        procDir.mkdirs()
        sysDir.mkdirs()
        devDir.mkdirs()
        File(devDir, "shm").mkdirs()
        for (name in SCRATCH_SAFE_DEVICE_NAMES) {
            val placeholder = File(devDir, name)
            if (!Files.exists(placeholder.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                runCatching { placeholder.createNewFile() }
            }
        }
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
            val etcRootDir = File(rootDir, "etc-root")
            return ScratchDirLayout(
                baseDir = rootDir,
                prootTempDir = File(rootDir, "proot-tmp"),
                guestTempDir = File(rootDir, "guest-tmp"),
                varDir = varDir,
                varTmpDir = File(varDir, "tmp"),
                varLogDir = File(varDir, "log"),
                varCacheDir = File(varDir, "cache"),
                varLibDir = File(varDir, "lib"),
                etcRootDir = etcRootDir,
                etcDir = File(etcRootDir, "etc"),
                optDir = File(rootDir, "opt"),
                usrLocalDir = File(rootDir, "usr-local"),
                srvDir = File(rootDir, "srv"),
                mntDir = File(rootDir, "mnt"),
                mediaDir = File(rootDir, "media"),
                apkDbDir = File(rootDir, "apk-db"),
                homeDir = File(rootDir, "home"),
                usersHomeDir = File(rootDir, "users-home"),
                runDir = File(rootDir, "run"),
                shmDir = File(rootDir, "shm"),
                procDir = File(rootDir, "proc"),
                sysDir = File(rootDir, "sys"),
                devDir = File(rootDir, "dev"),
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
 *   `/upload`, `/tool_outputs`, `/skills`) with `denyDir`.
 * - Overlays task-private `/etc` (minimal synthesized safe copy), `/opt`, `/usr/local`, `/srv`,
 *   `/mnt`, `/media`, `/root`, `/home`, `/var`, `/run`, `/dev/shm`, and `/tmp`.
 * - Binds task-private `/lib/apk/db` when the workspace rootfs has an Alpine apk database.
 * - All overlay targets use PRoot `!` no-dereference so symlinks planted in the workspace rootfs
 *   cannot redirect a private/deny mount.
 *
 * System toolchain directories (`/usr`, `/bin`, `/sbin`, `/lib`, `/lib64`) remain shared with the
 * workspace rootfs because PRoot has no native read-only bind; `/usr/local` and `/opt` are hidden.
 */
internal val SCRATCH_SAFE_DEVICE_NAMES = listOf("null", "zero", "full", "random", "urandom", "tty")
private val SCRATCH_REQUIRED_HOST_DEVICES = listOf("null", "zero", "random", "urandom")
private val SCRATCH_OPTIONAL_HOST_DEVICES = listOf("full", "tty")

internal fun buildRestrictedScratchBindMounts(
    layout: ScratchDirLayout,
    linuxDir: File,
): List<WorkspaceBindMount> {
    fun privateMount(source: File, target: String): WorkspaceBindMount =
        WorkspaceBindMount(
            source = source,
            target = target,
            noDerefGuestTarget = true,
            required = true,
        )

    return buildList {
        add(privateMount(layout.denyDir, "/workspace"))
        add(privateMount(layout.etcDir, "/etc"))
        add(privateMount(layout.homeDir, "/root"))
        add(privateMount(layout.usersHomeDir, "/home"))
        add(privateMount(layout.varDir, "/var"))
        add(privateMount(layout.runDir, "/run"))
        // Host /proc, /sys, and /dev are never bound in restricted shells. Shadow them with
        // empty task-private directories and bind only explicitly safe host device nodes.
        add(privateMount(layout.procDir, "/proc"))
        add(privateMount(layout.sysDir, "/sys"))
        add(privateMount(layout.devDir, "/dev"))
        add(privateMount(layout.shmDir, "/dev/shm"))
        for (name in SCRATCH_REQUIRED_HOST_DEVICES) {
            add(WorkspaceBindMount(
                source = File("/dev", name),
                target = "/dev/$name",
                noDerefGuestTarget = true,
                required = true,
                sourceMustBeDirectory = false,
            ))
        }
        for (name in SCRATCH_OPTIONAL_HOST_DEVICES) {
            val source = File("/dev", name)
            val attrs = runCatching {
                Files.readAttributes(
                    source.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            }.getOrNull()
            if (attrs != null && !attrs.isSymbolicLink && !attrs.isDirectory) {
                add(WorkspaceBindMount(
                    source = source,
                    target = "/dev/$name",
                    noDerefGuestTarget = true,
                    required = true,
                    sourceMustBeDirectory = false,
                ))
            }
        }
        add(privateMount(layout.optDir, "/opt"))
        add(privateMount(layout.usrLocalDir, "/usr/local"))
        add(privateMount(layout.srvDir, "/srv"))
        add(privateMount(layout.mntDir, "/mnt"))
        add(privateMount(layout.mediaDir, "/media"))
        // ProotShellRunner binds the same guestTempDir to /tmp explicitly (also with `!`) and
        // skips duplicate explicit targets; keeping it here documents the private /tmp overlay.
        add(privateMount(layout.guestTempDir, "/tmp"))

        val apkDbPresent = runCatching {
            WorkspaceSafeFiles.statEntryNoFollow(linuxDir, "lib/apk/db").isDirectory
        }.getOrDefault(false)
        if (apkDbPresent) {
            add(privateMount(layout.apkDbDir, "/lib/apk/db"))
        }

        for (target in RESTRICTED_DENY_TARGETS) {
            val rel = target.trimStart('/')
            val entryPath = File(linuxDir, rel).toPath()
            if (Files.exists(entryPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                add(privateMount(layout.denyDir, target))
            }
        }
    }
}

/** Fail-closed run plan for a scratch command; null when the bound workspace rootfs is unusable. */
internal fun buildScratchRunPlan(
    layout: ScratchDirLayout,
    linuxDir: File?,
): ScratchRunPlan? {
    if (linuxDir == null) return null
    return ScratchRunPlan(
        linuxDir = linuxDir,
        bindMounts = buildRestrictedScratchBindMounts(layout, linuxDir),
    )
}

internal data class ScratchRunPlan(
    val linuxDir: File,
    val bindMounts: List<WorkspaceBindMount>,
)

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
 * dirs over `/etc` (minimal safe synthesized copy), `/opt`, `/usr/local`, `/srv`, `/mnt`,
 * `/media`, `/root`, `/home`, `/tmp`, `/var`, `/run`, `/dev/shm` and denying `/workspace`
 * plus user-storage targets (`/sdcard`, `/shared`, `/upload`, `/tool_outputs`, `/skills`).
 * `/lib/apk/db` and Debian dpkg status are copied task-private when present.
 *
 * PRoot has no native read-only bind, so the shared system toolchain directories (`/usr`,
 * `/bin`, `/sbin`, `/lib`, `/lib64`) are still reused from the workspace rootfs and are
 * writable; `/usr/local` and `/opt` are hidden. Only the task's isolated cache folder is
 * deleted on close; the user's workspace `/workspace` files are never mounted and the shared
 * toolchain rootfs is never deleted.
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
    private var overlaySeeded = false
    private var overlayWarnings: List<String> = emptyList()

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
            overlaySeeded = false
            overlayWarnings = emptyList()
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
            WorkspacePathGuard.checkRestrictedShellCommand(command)?.let { error(it) }
            check(authorized()) { "Temporary shell unavailable" }
            closeGate.beginOperation()
            try {
                val linuxDir = runCatching {
                    workspaceRepository.scratchWorkspaceRootfsDir(workspaceId)
                }.getOrNull()
                if (linuxDir == null) {
                    return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                        put("error", "scratch_rootfs_unavailable")
                        put(
                            "detail",
                            "Bound workspace rootfs is missing, not READY, or has no usable /bin/sh; " +
                                "scratch shell refused to start.",
                        )
                    }.toString()))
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
                try {
                    runInterruptible(Dispatchers.IO) {
                        synchronized(prepLock) {
                            ensurePrepared()
                            if (!overlaySeeded) {
                                val warnings = prepareScratchStaticOverlay(linuxDir, layout)
                                overlayWarnings = warnings
                                overlaySeeded = true
                                warnings.forEach { warning -> Log.w(TAG, warning) }
                            }
                            val dnsServers = activeNetworkDnsServers(context)
                            if (dnsServers.isEmpty()) {
                                Log.w(
                                    TAG,
                                    "No active network DNS for scratch shell; preserving custom DNS or using defaults",
                                )
                            }
                            applyScratchDnsPatch(layout, dnsServers)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Throwable) {
                    Log.w(TAG, "Scratch overlay preparation failed", error)
                    return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                        put("error", "scratch_overlay_failed")
                        put("detail", "Failed to prepare task-private scratch overlay: ${error.message}")
                    }.toString()))
                }
                val plan = buildScratchRunPlan(layout, linuxDir)
                    ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                        put("error", "scratch_rootfs_unavailable")
                        put("detail", "Bound workspace rootfs disappeared before scratch launch.")
                    }.toString()))
                val result = workspaceRepository.executeRestrictedCommand(
                    id = workspaceId,
                    command = command,
                    guestTempDir = layout.guestTempDir,
                    prootTempDir = layout.prootTempDir,
                    bindMounts = plan.bindMounts,
                    timeoutMillis = timeoutMillis,
                    shellCompatibilityMode = compatibilityMode,
                )
                val warnings = overlayWarnings
                listOf(UIMessagePart.Text(buildJsonObject {
                    put("exitCode", result.exitCode)
                    put("stdout", result.stdout)
                    put("stderr", result.stderr)
                    put("timedOut", result.timedOut)
                    if (result.truncated) put("truncated", true)
                    if (warnings.isNotEmpty()) {
                        put("warnings", buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })
                    }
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
