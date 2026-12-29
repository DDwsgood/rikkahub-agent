package me.rerere.workspace

import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Thrown when a restricted shell cannot prove its safety invariants and must not start. */
class WorkspaceShellSecurityException(message: String) : IllegalStateException(message)

data class WorkspaceBindMount(
    val source: File,
    val target: String,
    /**
     * Optional trusted volume root (e.g. `context.filesDir` or external storage root) from which
     * [WorkspaceManager] walks via FD-relative `O_NOFOLLOW` instead of trusting [source] directly.
     */
    val trustedAnchorRoot: File? = null,
    /** Relative path from [trustedAnchorRoot] to [source]. */
    val anchorRelativePath: String = "",
    /**
     * When true, PRoot binds the exact guest target path (appends `!`) instead of dereferencing
     * a symbolic link already present in the guest rootfs. Used by task overlays to ensure a
     * malicious/symlinked rootfs entry cannot redirect a private `/etc`/`/opt`/deny mount.
     */
    val noDerefGuestTarget: Boolean = false,
    /**
     * When true, a missing, symlink, or wrong-type source aborts launch instead of logging and
     * skipping the bind (which would silently fall back to the shared workspace rootfs).
     * Defaults to false to preserve optional workspace mounts (`/skills`, `/upload`, ...).
     */
    val required: Boolean = false,
    /** Required mounts default to directory sources; safe device file binds set this to false. */
    val sourceMustBeDirectory: Boolean = true,
) {
    init {
        require(target.startsWith("/")) { "Bind mount target must be absolute: $target" }
        require(!target.contains('\u0000')) { "Bind mount target contains invalid character" }
        // `/` would be trimmed to an empty bind target by prootPrefix and shadow the guest root.
        require(target.trimEnd('/').isNotEmpty()) { "Bind mount target must not be root: $target" }
    }
}

class ProotShellRunner(
    private val nativeLibraryDir: File,
    private val patcher: RootfsPatcher = RootfsPatcher(),
    /** When false, the guest has no `/workspace` mount and [WorkspaceShellContext.cwd] resolves under `/tmp`. */
    private val mountWorkspace: Boolean = true,
    /**
     * Per-launch rootfs patch options. Callers can inject device DNS nameservers here; the
     * default keeps legacy empty nameservers (RootfsPatcher then preserves custom resolv.conf
     * or falls back to its default DNS on first patch).
     */
    private val rootfsPatchOptionsProvider: () -> RootfsPatchOptions = { RootfsPatchOptions() },
) : WorkspaceShellRunner {
    private fun effectiveMountWorkspace(context: WorkspaceShellContext): Boolean =
        mountWorkspace && context.mountWorkspace

    /**
     * Explicitly isolated launches (distinct from trusted workers sharing the installed system)
     * hide host `/proc`, `/sys`, and `/dev` completely and require task-private shadow mounts
     * supplied by the caller. PRoot is not a chroot, so exposing host procfs would allow
     * `/proc/self/root`, `/proc/self/cwd`, `/proc/<pid>/fd`, and `/dev/fd` magic links to reach the
     * host filesystem and bypass every deny/private bind.
     */
    private fun isRestricted(context: WorkspaceShellContext): Boolean =
        !mountWorkspace || (!context.mountWorkspace && !context.sharedWorker) || context.skipRootfsPatch

    private fun guestBaseDir(context: WorkspaceShellContext): String =
        if (effectiveMountWorkspace(context)) WORKSPACE_DIR else WorkspaceTempDirs.GUEST_MOUNT_PATH

    private fun resolvedGuestTempDir(context: WorkspaceShellContext): File =
        context.guestTempDirOverride ?: WorkspaceTempDirs.guestTempDir(context.workspaceDir())

    private fun ensureGuestTempDir(context: WorkspaceShellContext) {
        try {
            val override = context.guestTempDirOverride
            if (override != null) {
                WorkspaceTempDirs.ensureGuestTempSubdirs(override)
            } else {
                WorkspaceTempDirs.ensureGuestTempDir(context.workspaceDir())
            }
        } catch (e: Throwable) {
            if (isRestricted(context)) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: guest temp directory is invalid or tampered",
                )
            }
            throw e
        }
    }

    private fun validateRequiredBindSource(mount: WorkspaceBindMount) {
        val sourcePath = mount.source.toPath()
        val attrs = try {
            Files.readAttributes(
                sourcePath,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        } catch (e: Throwable) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: bind source missing or unreadable for ${mount.target}",
            )
        }
        if (attrs.isSymbolicLink) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: bind source is a symlink for ${mount.target}",
            )
        }
        if (mount.sourceMustBeDirectory && !attrs.isDirectory) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: bind source is not a directory for ${mount.target}",
            )
        }
        if (!mount.sourceMustBeDirectory && attrs.isDirectory) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: file/device bind source is a directory for ${mount.target}",
            )
        }
    }

    private fun normalizeRestrictedBindTarget(rawTarget: String): String {
        if (!rawTarget.startsWith("/") || rawTarget.contains('\u0000')) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: invalid bind target $rawTarget",
            )
        }
        if (rawTarget == "/") {
            throw WorkspaceShellSecurityException("Restricted shell refused: forbidden bind target /")
        }
        val parts = rawTarget.substring(1).split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: invalid bind target $rawTarget",
            )
        }
        return "/" + parts.joinToString("/")
    }

    private fun validateRestrictedBindPolicy(mount: WorkspaceBindMount, target: String) {
        val source = mount.source.toPath().toAbsolutePath().normalize().toString()
        if (source == "/proc" || source.startsWith("/proc/") ||
            source == "/sys" || source.startsWith("/sys/")
        ) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: host kernel filesystem source is forbidden for $target",
            )
        }
        if (source == "/dev" || source.startsWith("/dev/")) {
            if (source !in SAFE_RESTRICTED_DEVICE_SOURCES || mount.sourceMustBeDirectory) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: host /dev source is not an allowed safe device for $target",
                )
            }
        }
        if (RESTRICTED_FORBIDDEN_BIND_TARGETS.any { target == it || target.startsWith("$it/") } ||
            target.startsWith("/proc/") ||
            target.startsWith("/sys/")
        ) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: forbidden bind target $target",
            )
        }
    }

    private fun resolveRestrictedAllowedSourceRoot(
        context: WorkspaceShellContext,
        guestTempDir: File,
    ): File {
        val root = context.allowedSourceRoot ?: guestTempDir.absoluteFile.parentFile
            ?: throw WorkspaceShellSecurityException(
                "Restricted shell refused: missing task-private bind source root",
            )
        val rootPath = root.toPath().toAbsolutePath().normalize()
        if (rootPath.nameCount == 0) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: invalid task-private bind source root",
            )
        }
        try {
            WorkspaceSafeFiles.requireRealDirNoSymlink(rootPath.toFile())
        } catch (e: Throwable) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: task-private bind source root is invalid",
            )
        }
        return rootPath.toFile()
    }

    private fun validateRestrictedBindSource(
        mount: WorkspaceBindMount,
        target: String,
        allowedSourceRoot: File,
    ) {
        val sourceNormalized = mount.source.toPath().toAbsolutePath().normalize()
        val sourceStr = sourceNormalized.toString()
        val isSafeDevice = !mount.sourceMustBeDirectory && sourceStr in SAFE_RESTRICTED_DEVICE_SOURCES
        val allowedRootPath = allowedSourceRoot.toPath().toAbsolutePath().normalize()
        val deviceRootPath = File("/dev").toPath().toAbsolutePath().normalize()
        val validationRoot: File
        val validationRelPath: String
        val explicitAnchor = mount.trustedAnchorRoot
        if (explicitAnchor != null) {
            val anchorPath = explicitAnchor.toPath().toAbsolutePath().normalize()
            val relSegments = try {
                WorkspaceSafeFiles.parseRelativeSegments(mount.anchorRelativePath)
            } catch (e: Throwable) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: invalid bind source anchor for $target",
                )
            }
            if (relSegments.isEmpty()) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: bind source anchor must name a non-empty relative path for $target",
                )
            }
            val resolved = relSegments.fold(anchorPath) { acc, seg -> acc.resolve(seg) }
            if (resolved != sourceNormalized) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: bind source does not match trusted anchor for $target",
                )
            }
            if (isSafeDevice) {
                // Production device binds use the fixed host /dev anchor and a single device name.
                if (anchorPath != deviceRootPath) {
                    throw WorkspaceShellSecurityException(
                        "Restricted shell refused: device bind source anchor must be /dev for $target",
                    )
                }
                validateTrustedHostDeviceSourceNoFollow(deviceRootPath, sourceNormalized, target)
                return
            } else {
                if (!anchorPath.startsWith(allowedRootPath) ||
                    !sourceNormalized.startsWith(allowedRootPath) ||
                    sourceNormalized == allowedRootPath ||
                    sourceNormalized == anchorPath
                ) {
                    throw WorkspaceShellSecurityException(
                        "Restricted shell refused: bind source is outside the task-private root for $target",
                    )
                }
                val anchorRelativeSegments = if (anchorPath == allowedRootPath) {
                    emptyList()
                } else {
                    val relative = allowedRootPath.relativize(anchorPath)
                    val segments = (0 until relative.nameCount).map { relative.getName(it).toString() }
                    if (segments.isEmpty() || segments.any { it.isEmpty() || it == "." || it == ".." }) {
                        throw WorkspaceShellSecurityException(
                            "Restricted shell refused: invalid bind source anchor for $target",
                        )
                    }
                    segments
                }
                if (anchorRelativeSegments.isNotEmpty()) {
                    // Validate the explicit anchor itself strictly relative to the task-private
                    // root with FD-relative NOFOLLOW traversal before using it to reach source.
                    val anchorAttrs = try {
                        WorkspaceSafeFiles.statEntryNoFollow(
                            allowedSourceRoot,
                            anchorRelativeSegments.joinToString("/"),
                            target,
                        )
                    } catch (e: Throwable) {
                        throw WorkspaceShellSecurityException(
                            "Restricted shell refused: bind source anchor missing, symlinked, or unreadable for $target",
                        )
                    }
                    if (anchorAttrs.isSymbolicLink || !anchorAttrs.isDirectory) {
                        throw WorkspaceShellSecurityException(
                            "Restricted shell refused: bind source anchor is not a real directory for $target",
                        )
                    }
                }
                validationRoot = allowedSourceRoot
                validationRelPath = (anchorRelativeSegments + relSegments).joinToString("/")
            }
        } else if (isSafeDevice) {
            // Fixed trusted host /dev anchor: never open /dev as a directory FD (Android SELinux
            // denies read/open on /dev for untrusted_app); validate via NOFOLLOW lstat instead.
            validateTrustedHostDeviceSourceNoFollow(deviceRootPath, sourceNormalized, target)
            return
        } else {
            if (!sourceNormalized.startsWith(allowedRootPath) || sourceNormalized == allowedRootPath) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: bind source is outside the task-private root for $target",
                )
            }
            val relative = allowedRootPath.relativize(sourceNormalized)
            val relSegments = (0 until relative.nameCount).map { relative.getName(it).toString() }
            if (relSegments.isEmpty() || relSegments.any { it.isEmpty() || it == "." || it == ".." }) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: invalid bind source path for $target",
                )
            }
            validationRoot = allowedRootPath.toFile()
            validationRelPath = relSegments.joinToString("/")
        }
        validatePinnedBindSourceNoFollow(validationRoot, validationRelPath, mount, target)
    }

    private fun validatePinnedBindSourceNoFollow(
        validationRoot: File,
        validationRelPath: String,
        mount: WorkspaceBindMount,
        target: String,
    ) {
        val attrs = try {
            WorkspaceSafeFiles.statEntryNoFollow(validationRoot, validationRelPath, target)
        } catch (e: Throwable) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: bind source missing, symlinked, or unreadable for $target",
            )
        }
        if (attrs.isSymbolicLink) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: bind source is a symlink for $target",
            )
        }
        if (mount.sourceMustBeDirectory && !attrs.isDirectory) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: bind source is not a directory for $target",
            )
        }
        if (!mount.sourceMustBeDirectory && attrs.isDirectory) {
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: file/device bind source is a directory for $target",
            )
        }
    }

    override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
        if (!context.linuxDir.hasUsableRootfs()) {
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = "Rootfs is not installed",
            )
        }

        val proot = File(nativeLibraryDir, PROOT_EXEC)
        val loader = File(nativeLibraryDir, PROOT_LOADER)
        if (!proot.isFile) {
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = "proot executable not found: ${proot.absolutePath}",
            )
        }
        if (!loader.isFile) {
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = "proot loader not found: ${loader.absolutePath}",
            )
        }

        try {
            ensureGuestTempDir(context)
            if (!context.skipRootfsPatch) patcher.patch(context.linuxDir, rootfsPatchOptionsProvider())
            val process = newProcessBuilder(context, proot, loader).start()
            return process.readResult(context.timeoutMillis, context.stdin)
        } catch (e: WorkspaceShellSecurityException) {
            return WorkspaceCommandResult(
                exitCode = 126,
                stdout = "",
                stderr = e.message ?: "Restricted shell refused to start",
            )
        }
    }

    override fun start(context: WorkspaceShellContext): Process {
        if (!context.linuxDir.hasUsableRootfs()) {
            throw IllegalStateException("Rootfs is not installed")
        }

        val proot = File(nativeLibraryDir, PROOT_EXEC)
        val loader = File(nativeLibraryDir, PROOT_LOADER)
        if (!proot.isFile) {
            throw IllegalStateException("proot executable not found: ${proot.absolutePath}")
        }
        if (!loader.isFile) {
            throw IllegalStateException("proot loader not found: ${loader.absolutePath}")
        }

        ensureGuestTempDir(context)
        if (!context.skipRootfsPatch) patcher.patch(context.linuxDir, rootfsPatchOptionsProvider())
        return newProcessBuilder(context, proot, loader).start()
    }

    override fun startStructured(
        context: WorkspaceShellContext,
        args: List<String>,
        extraEnv: Map<String, String>,
    ): Process {
        if (!context.linuxDir.hasUsableRootfs()) {
            throw IllegalStateException("Rootfs is not installed")
        }

        val proot = File(nativeLibraryDir, PROOT_EXEC)
        val loader = File(nativeLibraryDir, PROOT_LOADER)
        if (!proot.isFile) {
            throw IllegalStateException("proot executable not found: ${proot.absolutePath}")
        }
        if (!loader.isFile) {
            throw IllegalStateException("proot loader not found: ${loader.absolutePath}")
        }

        ensureGuestTempDir(context)
        if (!context.skipRootfsPatch) patcher.patch(context.linuxDir, rootfsPatchOptionsProvider())
        return newStructuredProcessBuilder(context, proot, loader, args, extraEnv).start()
    }

    private fun newProcessBuilder(
        context: WorkspaceShellContext,
        proot: File,
        loader: File,
    ): ProcessBuilder =
        ProcessBuilder(buildCommand(context, proot))
            .directory(if (effectiveMountWorkspace(context)) context.filesDir else resolvedGuestTempDir(context))
            .redirectErrorStream(false)
            .applyProotEnv(context, loader)

    /** Structured argv launch (no shell eval): proot + env -i <extraEnv> command args... */
    private fun newStructuredProcessBuilder(
        context: WorkspaceShellContext,
        proot: File,
        loader: File,
        args: List<String>,
        extraEnv: Map<String, String>,
    ): ProcessBuilder =
        ProcessBuilder(buildStructuredCommand(context, proot, args, extraEnv))
            .directory(if (effectiveMountWorkspace(context)) context.filesDir else resolvedGuestTempDir(context))
            .redirectErrorStream(false)
            .applyProotEnv(context, loader)

    private fun ProcessBuilder.applyProotEnv(
        context: WorkspaceShellContext,
        loader: File,
    ): ProcessBuilder = apply {
        // Upstream 2.5.1 "Shell compatibility mode": disables proot's seccomp filter, which
        // breaks basic commands on some newer ROMs/kernels at the cost of a weaker sandbox.
        if (context.shellCompatibilityMode) {
            environment()["PROOT_NO_SECCOMP"] = "1"
        } else {
            environment().remove("PROOT_NO_SECCOMP")
        }
        environment()["PROOT_LOADER"] = loader.absolutePath
        // 这是 proot 二进制自身 (宿主侧) 的暂存目录; 客机内的临时目录由 env -i 重新声明为 /tmp
        environment()["PROOT_TMP_DIR"] = context.tempDir.absolutePath
        environment()["TMPDIR"] = context.tempDir.absolutePath
    }

    internal fun buildCommand(
        context: WorkspaceShellContext,
        proot: File,
    ): List<String> {
        val command = prootPrefix(context, proot)
        val envBin = resolveEnvBinary(context.linuxDir)
        val shellSpec = resolveShellSpec(context.linuxDir)
        command += listOf(
            envBin,
            "-i",
            "HOME=/root",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM=xterm-256color",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
        )
        // env -i 会清空宿主环境, 必须在客机内重新声明临时目录约定 (客机 /tmp 已由 prootPrefix 绑定)
        command += GUEST_TMP_ENV
        command += listOf(
            // 非交互执行约定, 抑制各类 CLI 的交互行为 (确认提示/分页器/颜色转义)
            "CI=true",
            "NO_COLOR=1",
            "PAGER=cat",
        )
        command += shellSpec
        command += listOf(
            // 命令通过位置参数传入, 避免任何转义; eval "$2" 对命令文本只求值一次, 等价于 sh/bash -c "$cmd"
            // Login shells can replace the PATH passed to env. Keep user-installed pip
            // entry points reachable in both environments without overriding system tools.
            "case :\"\$PATH\": in *:/root/.local/bin:*) ;; *) export PATH=\"\$PATH:/root/.local/bin\" ;; esac\n" +
                "cd -- \"\$1\" && eval \"\$2\"",
            "rikkahub",
            context.prootCwd(),
            context.command,
        )
        return command
    }

    /** Structured argv: proot flags + `env -i` base vars + user env, then the command itself. */
    internal fun buildStructuredCommand(
        context: WorkspaceShellContext,
        proot: File,
        args: List<String>,
        extraEnv: Map<String, String>,
    ): List<String> {
        val command = prootPrefix(context, proot)
        command += resolveEnvBinary(context.linuxDir)
        command += "-i"
        command += "HOME=/root"
        command += "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        command += "TERM=xterm-256color"
        command += "LANG=C.UTF-8"
        command += "LC_ALL=C.UTF-8"
        command += GUEST_TMP_ENV
        // 用户 env 追加在基础变量之后, env -i 按顺序赋值, 后者覆盖前者
        extraEnv.forEach { (k, v) -> command += "$k=$v" }
        command += context.command
        command += args
        return command
    }

    /** Shared proot prefix used by both the shell-eval path and the structured argv path. */
    private fun prootPrefix(
        context: WorkspaceShellContext,
        proot: File,
    ): MutableList<String> {
        val restricted = isRestricted(context)
        if (restricted && effectiveMountWorkspace(context)) {
            // Reject this combination before appending the host filesDir bind below: otherwise
            // the unrestricted `/workspace` bind is added without validation and pre-fills
            // explicitTargets, masking a missing required task-private `/workspace` shadow.
            throw WorkspaceShellSecurityException(
                "Restricted shell refused: skipRootfsPatch cannot be combined with mounting /workspace",
            )
        }
        val guestTempDir = resolvedGuestTempDir(context)
        if (restricted) {
            // The host working directory of the proot tracee is a task-private directory, never
            // the app files dir; combined with hidden /proc this prevents /proc/self/cwd escapes.
            val tempAttrs = try {
                Files.readAttributes(
                    guestTempDir.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            } catch (e: Throwable) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: guest temp directory missing or unreadable",
                )
            }
            if (tempAttrs.isSymbolicLink || !tempAttrs.isDirectory) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: guest temp directory is not a real directory",
                )
            }
        }
        val noDerefGuestTemp = context.noDerefGuestTempBind || restricted
        val guestTempTarget = if (noDerefGuestTemp) {
            "${WorkspaceTempDirs.GUEST_MOUNT_PATH}!"
        } else {
            WorkspaceTempDirs.GUEST_MOUNT_PATH
        }
        val command = mutableListOf(
            proot.absolutePath,
            "--root-id",
            // 5.1.107.105 修复了 link2symlink 在共享存储建链失败时丢失原文件的问题, 参数保持不变
            "--link2symlink",
            "--kill-on-exit",
            "-r",
            context.linuxDir.absolutePath,
            "-w",
            context.prootCwd(),
            // 客机 /tmp -> <workspace>/tmp/guest 或独立隔离临时目录 (与 proot 自身的 PROOT_TMP_DIR 隔离)
            "-b",
            "${guestTempDir.absolutePath}:$guestTempTarget",
        )
        if (effectiveMountWorkspace(context)) {
            command += "-b"
            command += "${context.filesDir.absolutePath}:$WORKSPACE_DIR"
        }

        val explicitTargets = hashSetOf(WorkspaceTempDirs.GUEST_MOUNT_PATH)
        if (effectiveMountWorkspace(context)) explicitTargets += WORKSPACE_DIR
        val allowedSourceRoot = if (restricted) {
            resolveRestrictedAllowedSourceRoot(context, guestTempDir)
        } else {
            null
        }

        context.bindMounts.forEach { mount ->
            val target = if (restricted) {
                normalizeRestrictedBindTarget(mount.target)
            } else {
                mount.target.trimEnd('/')
            }
            if (restricted) {
                validateRestrictedBindPolicy(mount, target)
                validateRestrictedBindSource(mount, target, allowedSourceRoot!!)
            } else if (mount.required) {
                validateRequiredBindSource(mount)
            }
            if (target in explicitTargets) return@forEach
            if (mount.required || restricted || mount.source.exists()) {
                // PRoot accepts only path strings for -b, so the validated FD-relative source path
                // is re-resolved by PRoot at exec time. The residual validation-to-exec window is
                // constrained by callers serializing isolated commands and
                // by --kill-on-exit above preventing prior guest processes from swapping sources.
                val sourceForBind = if (restricted) {
                    mount.source.toPath().toAbsolutePath().normalize().toString()
                } else {
                    mount.source.absolutePath
                }
                val guestTarget = if (mount.noDerefGuestTarget || restricted) "$target!" else target
                command += "-b"
                command += "$sourceForBind:$guestTarget"
                explicitTargets += target
            } else {
                // Optional workspace bind source missing: keep legacy skip behavior with a log.
                Log.w(TAG, "Bind mount source missing, skipped: ${mount.source.absolutePath} -> ${mount.target}")
            }
        }

        if (restricted) {
            val missingShadows = RESTRICTED_REQUIRED_SHADOW_TARGETS.filterNot { it in explicitTargets }
            if (missingShadows.isNotEmpty()) {
                throw WorkspaceShellSecurityException(
                    "Restricted shell refused: missing task-private shadow mounts for " +
                        missingShadows.joinToString(","),
                )
            }
            // Never bind host /dev, /proc, or /sys in restricted mode.
        } else {
            WorkspaceManager.KERNEL_FS_MOUNTS.forEach { path ->
                if (path !in explicitTargets && File(path).exists()) {
                    command += "-b"
                    // Never dereference a rootfs symlink planted at /dev, /proc, or /sys.
                    command += "$path:$path!"
                }
            }
        }
        return command
    }

    private fun WorkspaceShellContext.prootCwd(): String {
        // Reuse the same lexical normalization as WorkspacePathGuard / WorkspaceFileSystem:
        // resolve `.`/`..` and reject paths escaping the workspace root instead of passing
        // raw `..` segments to proot `-w` / `cd`.
        val base = guestBaseDir(this)
        val segments = WorkspaceSafeFiles.parseRelativeSegments(cwd)
        return if (segments.isEmpty()) {
            base
        } else {
            "$base/${segments.joinToString("/")}"
        }
    }

    /** `<workspace>`: [WorkspaceShellContext.tempDir] 的父目录 (`<workspace>/tmp`)。 */
    private fun WorkspaceShellContext.workspaceDir(): File =
        tempDir.parentFile
            ?: error("Workspace temp dir has no parent directory: ${tempDir.absolutePath}")

    private fun File.hasUsableRootfs(): Boolean =
        isDirectory && hasUsableRootfsDir(this)

    private fun resolveEnvBinary(linuxDir: File): String = when {
        hasRootfsEntry(linuxDir, "usr/bin/env") -> "/usr/bin/env"
        hasRootfsEntry(linuxDir, "bin/env") -> "/bin/env"
        else -> "/usr/bin/env"
    }

    /**
     * Prefer `/bin/bash -l -c` when bash is installed, falling back to `/bin/sh -c` for minimal
     * rootfs images (such as Alpine minirootfs before `bash` is installed).
     */
    internal fun resolveShellSpec(linuxDir: File): List<String> = when {
        hasRootfsEntry(linuxDir, "bin/bash") -> listOf("/bin/bash", "-l", "-c")
        hasRootfsEntry(linuxDir, "usr/bin/bash") -> listOf("/usr/bin/bash", "-l", "-c")
        else -> listOf("/bin/sh", "-c")
    }

    private fun hasRootfsEntry(linuxDir: File, relativePath: String): Boolean {
        val p = File(linuxDir, relativePath).toPath()
        return Files.exists(p, LinkOption.NOFOLLOW_LINKS)
    }

    private companion object {
        private const val TAG = "ProotShellRunner"
        private const val PROOT_EXEC = "libproot_exec.so"
        private const val PROOT_LOADER = "libproot_loader.so"
        private val WORKSPACE_DIR = WorkspaceManager.ROOTFS_WORKSPACE_DIR
        private val RESTRICTED_REQUIRED_SHADOW_TARGETS = listOf(
            "/proc",
            "/sys",
            "/dev",
            "/etc",
            "/root",
            "/home",
            "/var",
            "/workspace",
            "/tmp",
        )
        private val RESTRICTED_FORBIDDEN_BIND_TARGETS = setOf(
            "/dev/fd",
            "/dev/stdin",
            "/dev/stdout",
            "/dev/stderr",
            "/dev/core",
            "/dev/ptmx",
            "/dev/pts",
        )
        private val SAFE_RESTRICTED_DEVICE_SOURCES = setOf(
            "/dev/null",
            "/dev/zero",
            "/dev/full",
            "/dev/random",
            "/dev/urandom",
            "/dev/tty",
        )

        /** `env -i` 之后声明的客机临时目录变量, 让 TMPDIR/TEMP/TMP 与 XDG 缓存都落在客机 /tmp。 */
        private val GUEST_TMP_ENV = listOf(
            "TMPDIR=${WorkspaceTempDirs.GUEST_MOUNT_PATH}",
            "TEMP=${WorkspaceTempDirs.GUEST_MOUNT_PATH}",
            "TMP=${WorkspaceTempDirs.GUEST_MOUNT_PATH}",
            "XDG_CACHE_HOME=${WorkspaceTempDirs.GUEST_MOUNT_PATH}/${WorkspaceTempDirs.GUEST_CACHE_DIR}",
            "XDG_RUNTIME_DIR=${WorkspaceTempDirs.GUEST_MOUNT_PATH}/${WorkspaceTempDirs.GUEST_RUNTIME_DIR}",
        )
    }
}

private fun readHostPathAttributesNoFollow(path: Path): BasicFileAttributes =
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

/**
 * Validates a lexically whitelisted fixed host device bind source (`/dev/null`, `/dev/zero`,
 * `/dev/full`, `/dev/random`, `/dev/urandom`, `/dev/tty`) without opening `/dev` as a directory
 * FD. Android SELinux denies `untrusted_app` read/open on the host `/dev` directory, which made
 * `SecureDirectoryStream` traversal of `/dev` fail with EACCES/exit 126. The fixed host `/dev`
 * anchor and the exact whitelisted device path are instead verified with NOFOLLOW attribute
 * reads:
 * - `/dev` itself must be a real directory (not a symlink)
 * - the source must not be a symlink or directory, and must be a non-regular device node
 *   (`BasicFileAttributes.isOther` on Linux/Android represents character/block devices)
 *
 * Callers must enforce the exact device-path lexical whitelist before invoking this helper;
 * task-private/non-device bind sources still use FD-relative SecureDirectoryStream traversal.
 */
internal fun validateTrustedHostDeviceSourceNoFollow(
    anchorPath: Path,
    sourcePath: Path,
    target: String,
    readAttributes: (Path) -> BasicFileAttributes = ::readHostPathAttributesNoFollow,
) {
    if (sourcePath.parent != anchorPath) {
        throw WorkspaceShellSecurityException(
            "Restricted shell refused: device bind source is outside the fixed /dev anchor for $target",
        )
    }
    val anchorAttrs = try {
        readAttributes(anchorPath)
    } catch (e: Throwable) {
        throw WorkspaceShellSecurityException(
            "Restricted shell refused: device anchor missing, symlinked, or unreadable for $target",
        )
    }
    if (anchorAttrs.isSymbolicLink || !anchorAttrs.isDirectory) {
        throw WorkspaceShellSecurityException(
            "Restricted shell refused: device anchor is not a real directory for $target",
        )
    }
    val attrs = try {
        readAttributes(sourcePath)
    } catch (e: Throwable) {
        throw WorkspaceShellSecurityException(
            "Restricted shell refused: bind source missing, symlinked, or unreadable for $target",
        )
    }
    if (attrs.isSymbolicLink) {
        throw WorkspaceShellSecurityException(
            "Restricted shell refused: bind source is a symlink for $target",
        )
    }
    if (attrs.isDirectory) {
        throw WorkspaceShellSecurityException(
            "Restricted shell refused: file/device bind source is a directory for $target",
        )
    }
    if (attrs.isRegularFile || !attrs.isOther) {
        throw WorkspaceShellSecurityException(
            "Restricted shell refused: bind source is not a device for $target",
        )
    }
}
