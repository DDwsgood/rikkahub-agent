package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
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
    /**
     * Strict initial preparation: creates missing layout directories through FD-relative
     * `O_NOFOLLOW` traversal and refuses existing symlink/non-directory sources instead of
     * following them. Used by fresh layouts and tests.
     */
    fun ensurePrepared() {
        ensureBaseDirStrict()
        for ((top, rels) in TOP_LEVEL_DIR_SPECS) {
            for (rel in rels) {
                val result = runCatching { WorkspaceSafeFiles.statEntryNoFollow(baseDir, rel) }
                if (result.isSuccess) {
                    val attrs = result.getOrThrow()
                    require(!attrs.isSymbolicLink && attrs.isDirectory) {
                        "Scratch overlay source is not a real directory: $rel"
                    }
                } else {
                    val error = result.exceptionOrNull() ?: IllegalStateException("unknown error")
                    if (error !is NoSuchFileException) {
                        throw IllegalArgumentException("Scratch overlay source invalid: $rel", error)
                    }
                }
            }
            if (top == "dev") validateDevPlaceholdersForPrepare()
            rels.forEach { rel ->
                WorkspaceSafeFiles.withPinnedDir(
                    baseDir,
                    rel.split('/'),
                    createMissing = true,
                ) { _, _ -> }
            }
            if (top == "dev") createDevPlaceholders()
            applyTopModes(rels)
        }
    }

    /**
     * Validates every bind-source tree before each restricted launch, inside the caller's lock.
     * Missing/symlink/wrong-type top-level trees are deleted without following links and rebuilt
     * from scratch. Type-valid trees with permission drift are first restored in place (parent
     * before child) so contents such as guest `/tmp` artifacts survive `chmod 555/000`; only if
     * in-place restoration fails is the tree deleted and rebuilt. Returns repaired top-level
     * names so the caller reseeds the static overlay (never silently falling back to rootfs).
     */
    fun ensurePreparedForLaunch(): List<String> {
        ensureBaseDirStrict()
        val repaired = mutableListOf<String>()
        for ((top, rels) in TOP_LEVEL_DIR_SPECS) {
            val topAttrs = runCatching { WorkspaceSafeFiles.statEntryNoFollow(baseDir, top) }.getOrNull()
            val topTypeValid = topAttrs != null && !topAttrs.isSymbolicLink && topAttrs.isDirectory
            if (!topTypeValid) {
                repairTopTreeNoFollow(top, rels)
                repaired += top
                continue
            }
            // The top-level directory is a real directory. Restore modes in place (parent before
            // child) BEFORE validating nested entries: a 000 parent cannot be opened to stat its
            // children, and that must be treated as permission drift, not as a missing/symlink tree
            // that would delete guest contents such as /tmp artifacts.
            val ownerAccessMissing = !hasRequiredOwnerAccessForTop(rels)
            val modesApplied = runCatching { applyTopModes(rels) }.isSuccess
            val treeValidAfterModes = modesApplied && isTopTreeValid(top, rels)
            if (!treeValidAfterModes) {
                repairTopTreeNoFollow(top, rels)
                repaired += top
            } else if (ownerAccessMissing) {
                repaired += top
            }
        }
        return repaired
    }

    private fun repairTopTreeNoFollow(top: String, rels: List<String>) {
        val topPath = baseDir.toPath().resolve(top)
        val existed = Files.exists(topPath, LinkOption.NOFOLLOW_LINKS)
        // Guest root may have chmodded the bind root (or nested dirs) to 000; make
        // verified real directories writable via pinned FD traversal first, never symlinks.
        makeTreeRemovableNoFollow(top)
        val deleted = WorkspaceSafeFiles.deleteChildInRootNoFollow(
            root = baseDir,
            relPath = top,
            recursive = true,
        )
        if (existed && !deleted) {
            throw IllegalStateException("Scratch overlay repair failed for $top")
        }
        rebuildTopTree(top, rels)
    }

    /**
     * Deletes the task layout strictly without following symlinks. Only chmods `deny` when it
     * is a verified real directory under a verified real base dir, so a symlink planted at
     * `deny` can never chmod an external target.
     */
    fun cleanup() {
        val baseAttrs = runCatching {
            Files.readAttributes(
                baseDir.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
        }.getOrNull()
        if (baseAttrs != null && baseAttrs.isDirectory && !baseAttrs.isSymbolicLink) {
            // Only chmod verified real directories via pinned FD-relative traversal; symlinks
            // (e.g. denyDir replaced by guest) are skipped and unlinked without following.
            for ((top, _) in TOP_LEVEL_DIR_SPECS) {
                makeTreeRemovableNoFollow(top)
            }
        }
        WorkspaceSafeFiles.deleteRecursivelyNoFollow(baseDir)
    }

    private fun makeTreeRemovableNoFollow(relPath: String) {
        val segments = relPath.split('/')
        if (segments.isEmpty()) return
        val parentSegments = segments.dropLast(1)
        val leaf = segments.last()
        try {
            WorkspaceSafeFiles.withPinnedDir(baseDir, parentSegments, createMissing = false) { sds, dirPath ->
                val parentPath = dirPath.toAbsolutePath()
                val leafName = parentPath.fileSystem.getPath(leaf)
                if (!restoreDirectoryPermissionsNoFollow(sds, parentPath, leafName)) {
                    return@withPinnedDir
                }
                runCatching {
                    sds.newDirectoryStream(leafName, LinkOption.NOFOLLOW_LINKS).use { child ->
                        makeEntriesRemovableNoFollow(child, parentPath.resolve(leafName))
                    }
                }
                Unit
            }
        } catch (_: Throwable) {
            // Missing/unopenable entries are handled by the subsequent no-follow deletion or fail closed.
        }
    }

    private fun makeEntriesRemovableNoFollow(sds: SecureDirectoryStream<Path>, dirPath: Path) {
        val names = mutableListOf<Path>()
        runCatching { for (entry in sds) names.add(entry.fileName) }
        val parentPath = dirPath.toAbsolutePath()
        for (name in names) {
            if (!restoreDirectoryPermissionsNoFollow(sds, parentPath, name)) continue
            runCatching {
                sds.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use { child ->
                    makeEntriesRemovableNoFollow(child, parentPath.resolve(name))
                }
            }
        }
    }

    /**
     * Restores owner rwx on a verified real directory before repair/deletion, without ever
     * chmodding through a symlink. Prefers the FD-relative SecureDirectoryStream view, but older
     * OpenJDK/Android implementations implement setPermissions via openat(O_RDONLY)+fchmod
     * (JDK-8357425), which fails EACCES on 000 directories. In that case, after re-verifying the
     * leaf via pinned NOFOLLOW attributes, leaf inode identity, and parent directory inode
     * identity, fall back to path-based chmod on the verified real directory.
     */
    private fun restoreDirectoryPermissionsNoFollow(
        sds: SecureDirectoryStream<Path>,
        dirPath: Path,
        leafName: Path,
        mode: String = "rwx------",
    ): Boolean {
        val expected = runCatching { PosixFilePermissions.fromString(mode) }.getOrNull() ?: return false
        val before = runCatching {
            sds.getFileAttributeView(leafName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                .readAttributes()
        }.getOrNull() ?: return false
        if (before.isSymbolicLink || !before.isDirectory) return false
        val beforeKey = before.fileKey()
        val dirAbs = dirPath.toAbsolutePath()
        val fallbackPath = dirAbs.resolve(leafName)
        if (readPosixPermissionsNoFollow(sds, leafName, fallbackPath) == expected) return true

        val secureUpdated = runCatching {
            sds.getFileAttributeView(leafName, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                .setPermissions(expected)
            true
        }.getOrDefault(false)
        if (secureUpdated) {
            val afterSecure = runCatching {
                sds.getFileAttributeView(leafName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                    .readAttributes()
            }.getOrNull()
            val secureKey = afterSecure?.fileKey()
            if (afterSecure != null &&
                !afterSecure.isSymbolicLink &&
                afterSecure.isDirectory &&
                (beforeKey == null || secureKey == null || secureKey == beforeKey) &&
                readPosixPermissionsNoFollow(sds, leafName, fallbackPath) == expected
            ) {
                return true
            }
        }

        val recheck = runCatching {
            sds.getFileAttributeView(leafName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                .readAttributes()
        }.getOrNull() ?: return false
        if (recheck.isSymbolicLink || !recheck.isDirectory) return false
        val recheckKey = recheck.fileKey()
        if (beforeKey != null && recheckKey != null && beforeKey != recheckKey) return false

        val parentStreamKey = runCatching {
            sds.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey()
        }.getOrNull()
        val parentPathKey = runCatching {
            Files.readAttributes(
                dirAbs,
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ).fileKey()
        }.getOrNull()
        if (parentStreamKey != null && parentPathKey != null && parentStreamKey != parentPathKey) {
            return false
        }

        runCatching {
            Files.setPosixFilePermissions(fallbackPath, expected)
        }
        val after = runCatching {
            sds.getFileAttributeView(leafName, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                .readAttributes()
        }.getOrNull() ?: return false
        if (after.isSymbolicLink || !after.isDirectory) return false
        val afterKey = after.fileKey()
        if (beforeKey != null && afterKey != null && afterKey != beforeKey) return false
        return readPosixPermissionsNoFollow(sds, leafName, fallbackPath) == expected
    }

    private fun readPosixPermissionsNoFollow(
        sds: SecureDirectoryStream<Path>,
        leafName: Path,
        fallbackPath: Path,
    ): Set<PosixFilePermission>? {
        runCatching {
            sds.getFileAttributeView(leafName, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                .readAttributes()
                .permissions()
        }.getOrNull()?.let { return it }
        return runCatching {
            Files.getPosixFilePermissions(fallbackPath, LinkOption.NOFOLLOW_LINKS)
        }.getOrNull()
    }

    private fun ensureBaseDirStrict() {
        val path = baseDir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(path)
        }
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(!attrs.isSymbolicLink) { "Scratch layout base cannot be a symlink" }
        require(attrs.isDirectory) { "Scratch layout base is not a directory" }
    }

    private fun isTopTreeValid(top: String, rels: List<String>): Boolean {
        for (rel in rels) {
            val attrs = runCatching { WorkspaceSafeFiles.statEntryNoFollow(baseDir, rel) }.getOrNull()
                ?: return false
            if (attrs.isSymbolicLink || !attrs.isDirectory) return false
        }
        if (top == "dev") {
            for (name in SCRATCH_SAFE_DEVICE_NAMES) {
                val attrs = runCatching {
                    WorkspaceSafeFiles.statEntryNoFollow(baseDir, "dev/$name")
                }.getOrNull() ?: return false
                if (attrs.isSymbolicLink || !attrs.isRegularFile) return false
            }
        }
        return true
    }

    /**
     * Reports whether every writable tree directory still has the owner access required by its
     * expected mode (deny dirs are intentionally 000 and skipped). A false result after in-place
     * mode restoration marks the tree as repaired so the overlay is reseeded, matching the
     * previous access-failure semantics without deleting contents.
     */
    private fun hasRequiredOwnerAccessForTop(rels: List<String>): Boolean {
        for (rel in rels) {
            if (rel == "deny") continue
            if (!hasRequiredOwnerAccess(rel, DIR_MODES[rel] ?: DEFAULT_DIR_MODE)) {
                return false
            }
        }
        return true
    }

    private fun hasRequiredOwnerAccess(relPath: String, expectedMode: String): Boolean {
        val segments = relPath.split('/')
        if (segments.isEmpty()) return false
        val parentSegments = segments.dropLast(1)
        val leaf = segments.last()
        val expected = runCatching { PosixFilePermissions.fromString(expectedMode) }.getOrNull()
            ?: return false
        val permissions = runCatching {
            WorkspaceSafeFiles.withPinnedDir(baseDir, parentSegments, createMissing = false) { sds, dirPath ->
                val leafName = dirPath.fileSystem.getPath(leaf)
                sds.getFileAttributeView(
                    leafName,
                    PosixFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                ).readAttributes().permissions()
            }
        }.getOrNull() ?: return false
        if (PosixFilePermission.OWNER_READ !in permissions ||
            PosixFilePermission.OWNER_EXECUTE !in permissions
        ) {
            return false
        }
        if (PosixFilePermission.OWNER_WRITE in expected &&
            PosixFilePermission.OWNER_WRITE !in permissions
        ) {
            return false
        }
        return true
    }

    private fun rebuildTopTree(top: String, rels: List<String>) {
        for (rel in rels) {
            WorkspaceSafeFiles.withPinnedDir(
                baseDir,
                rel.split('/'),
                createMissing = true,
            ) { _, _ -> }
        }
        if (top == "dev") createDevPlaceholders()
        applyTopModes(rels)
    }

    private fun validateDevPlaceholdersForPrepare() {
        for (name in SCRATCH_SAFE_DEVICE_NAMES) {
            val result = runCatching { WorkspaceSafeFiles.statEntryNoFollow(baseDir, "dev/$name") }
            if (result.isSuccess) {
                val attrs = result.getOrThrow()
                require(!attrs.isSymbolicLink && attrs.isRegularFile) {
                    "Scratch /dev placeholder is invalid: $name"
                }
            } else {
                val error = result.exceptionOrNull() ?: IllegalStateException("unknown error")
                if (error !is NoSuchFileException) {
                    throw IllegalArgumentException("Scratch /dev placeholder invalid: $name", error)
                }
            }
        }
    }

    private fun createDevPlaceholders() {
        for (name in SCRATCH_SAFE_DEVICE_NAMES) {
            val attrs = runCatching {
                WorkspaceSafeFiles.statEntryNoFollow(baseDir, "dev/$name")
            }.getOrNull()
            if (attrs != null) {
                require(!attrs.isSymbolicLink && attrs.isRegularFile) {
                    "Scratch /dev placeholder is invalid: $name"
                }
                continue
            }
            WorkspaceSafeFiles.writeBytesNoFollowWithMeta(
                root = baseDir,
                relPath = "dev/$name",
                bytes = ByteArray(0),
                overwrite = true,
                displayPath = "/dev/$name",
            )
        }
    }

    private fun applyTopModes(rels: List<String>) {
        for (rel in rels) {
            val mode = DIR_MODES[rel] ?: DEFAULT_DIR_MODE
            val applied = try {
                setDirectoryModeNoFollow(rel, mode)
            } catch (_: Throwable) {
                false
            }
            check(applied) { "Failed to enforce scratch overlay directory mode for $rel" }
        }
    }

    private fun setDirectoryModeNoFollow(relPath: String, mode: String): Boolean {
        val segments = relPath.split('/')
        if (segments.isEmpty()) return false
        val parentSegments = segments.dropLast(1)
        val leaf = segments.last()
        return WorkspaceSafeFiles.withPinnedDir(baseDir, parentSegments, createMissing = false) { sds, dirPath ->
            val parentPath = dirPath.toAbsolutePath()
            val leafName = parentPath.fileSystem.getPath(leaf)
            restoreDirectoryPermissionsNoFollow(sds, parentPath, leafName, mode)
        }
    }

    companion object {
        private const val DEFAULT_DIR_MODE = "rwxr-xr-x"

        private val TOP_LEVEL_DIR_SPECS: List<Pair<String, List<String>>> = listOf(
            "proot-tmp" to listOf("proot-tmp"),
            "guest-tmp" to listOf("guest-tmp", "guest-tmp/.cache", "guest-tmp/.runtime"),
            "etc-root" to listOf(
                "etc-root",
                "etc-root/etc",
                "etc-root/etc/default",
                "etc-root/etc/ssl",
                "etc-root/etc/ssl/certs",
                "etc-root/etc/apk",
                "etc-root/etc/apk/keys",
            ),
            "opt" to listOf("opt"),
            "usr-local" to listOf("usr-local", "usr-local/bin"),
            "srv" to listOf("srv"),
            "mnt" to listOf("mnt"),
            "media" to listOf("media"),
            "apk-db" to listOf("apk-db"),
            "home" to listOf("home", "home/.local", "home/.local/bin"),
            "users-home" to listOf("users-home"),
            "run" to listOf("run", "run/lock"),
            "shm" to listOf("shm"),
            "proc" to listOf("proc"),
            "sys" to listOf("sys"),
            "dev" to listOf("dev", "dev/shm"),
            "var" to listOf(
                "var",
                "var/tmp",
                "var/log",
                "var/cache",
                "var/lib",
                "var/lib/dpkg",
                "var/run",
            ),
            "deny" to listOf("deny"),
        )

        private val DIR_MODES: Map<String, String> = mapOf(
            "home" to "rwx------",
            "home/.local" to "rwx------",
            "home/.local/bin" to "rwx------",
            "guest-tmp/.runtime" to "rwx------",
            "deny" to "---------",
            "proc" to "r-xr-xr-x",
            "sys" to "r-xr-xr-x",
            "dev" to "r-xr-xr-x",
        )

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
    fun layoutRelativePath(source: File): String {
        val base = layout.baseDir.toPath().toAbsolutePath().normalize()
        val src = source.toPath().toAbsolutePath().normalize()
        require(src != base && src.startsWith(base)) {
            "Scratch bind source must live inside the task layout: $source"
        }
        return base.relativize(src).joinToString("/") { it.toString() }
    }

    fun privateMount(source: File, target: String): WorkspaceBindMount =
        WorkspaceBindMount(
            source = source,
            target = target,
            trustedAnchorRoot = layout.baseDir,
            anchorRelativePath = layoutRelativePath(source),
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
                trustedAnchorRoot = File("/dev"),
                anchorRelativePath = name,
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
                    trustedAnchorRoot = File("/dev"),
                    anchorRelativePath = name,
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
 * Serializes scratch operations with a consistent lock order so preparation/export can never
 * race a running guest command's destructive repair. All callers acquire [withCommand] before
 * [withPrep]; cleanup only takes [withPrep] and never waits for [withCommand], so there is no
 * lock-order cycle.
 */
internal class ScratchShellLocks {
    private val prepLock = Any()
    private val commandMutex = Mutex()

    suspend fun <T> withCommand(block: suspend () -> T): T {
        commandMutex.lock()
        try {
            return block()
        } finally {
            commandMutex.unlock()
        }
    }

    fun <T> withPrep(block: () -> T): T = synchronized(prepLock) { block() }
}

/**
 * Task-only temporary scratch shell. It reuses the bound READY workspace's installed PRoot
 * rootfs/toolchain (so `bash`, `python3`, `node`, `git`, `rg`, `fd`, `jq`, `curl`, `ssh`,
 * `zip`, `uv`, etc. are available exactly like workspace_shell), while mounting task-private
 * dirs over `/etc` (minimal safe synthesized copy), `/opt`, `/usr/local`, `/srv`, `/mnt`,
 * `/media`, `/root`, `/home`, `/tmp`, `/var`, `/run`, `/dev/shm`, `/proc` (empty shadow),
 * `/sys` (empty shadow), `/dev` (safe device binds only) and denying `/workspace` plus
 * user-storage targets (`/sdcard`, `/shared`, `/upload`, `/tool_outputs`, `/skills`).
 * `/lib/apk/db` and Debian dpkg status are copied task-private when present.
 *
 * PRoot has no native read-only bind, so the shared system toolchain directories (`/usr`,
 * `/bin`, `/sbin`, `/lib`, `/lib64`) are still reused from the workspace rootfs and are
 * writable; `/usr/local` and `/opt` are hidden. Every command validates and repairs its
 * task-private bind sources with NOFOLLOW checks before launch; only the task's isolated cache
 * folder is deleted on close; the user's workspace `/workspace` files are never mounted and the
 * shared toolchain rootfs is never deleted.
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
    /** Serializes scratch commands/export so one guest process cannot mutate bind sources during another launch. */
    private val locks = ScratchShellLocks()
    private val closeGate = ScratchShellCloseGate()
    private var overlayWarnings: List<String> = emptyList()

    private fun ensurePrepared() {
        locks.withPrep {
            check(!closeGate.isClosed) { "Temporary shell closed" }
            layout.ensurePreparedForLaunch()
        }
    }

    private fun cleanupResources() {
        locks.withPrep {
            overlayWarnings = emptyList()
            runCatching { layout.cleanup() }
        }
    }

    /**
     * Symlink-safe export of a file inside this task's isolated `/tmp` directory so
     * `task_register_artifact` can stage `/tmp/...` deliverables without the `workspace` pack.
     * Serialized with command execution via [ScratchShellLocks.withCommand] so preparation
     * cannot destructively repair/rebuild `/tmp` while a guest command is still running.
     */
    suspend fun exportGuestTmpFile(rootfsPath: String, outputStream: OutputStream) {
        val normalized = me.rerere.rikkahub.data.files.WorkspacePublicExport.normalizeRootfsPath(rootfsPath)
        require(normalized.startsWith("/tmp/")) {
            "Scratch shell artifact export only allows /tmp/... paths: $rootfsPath"
        }
        val relPath = normalized.removePrefix("/tmp/")
        require(relPath.isNotEmpty()) { "Empty /tmp artifact path: $rootfsPath" }
        closeGate.beginOperation()
        try {
            locks.withCommand {
                locks.withPrep {
                    ensurePrepared()
                    WorkspaceSafeFiles.exportFileNoFollow(
                        root = layout.guestTempDir,
                        relPath = relPath,
                        outputStream = outputStream,
                        displayPath = rootfsPath,
                    )
                }
            }
        } finally {
            if (closeGate.endOperation()) cleanupResources()
        }
    }

    private suspend fun executeCommandLocked(
        command: String,
        timeoutMillis: Long,
    ): List<UIMessagePart> {
        val linuxDir = runCatching {
            workspaceRepository.scratchWorkspaceRootfsDir(workspaceId)
        }.getOrNull()
        if (linuxDir == null) {
            return listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "scratch_rootfs_unavailable")
                put(
                    "detail",
                    "Bound workspace rootfs is missing, not READY, or has no usable /bin/sh; " +
                        "scratch shell refused to start.",
                )
            }.toString()))
        }
        try {
            runInterruptible(Dispatchers.IO) {
                locks.withPrep {
                    check(!closeGate.isClosed) { "Temporary shell closed" }
                    val dnsServers = activeNetworkDnsServers(context)
                    if (dnsServers.isEmpty()) {
                        Log.w(
                            TAG,
                            "No active network DNS for scratch shell; preserving custom DNS or using defaults",
                        )
                    }
                    val prep = prepareScratchOverlayForCommand(linuxDir, layout, dnsServers)
                    prep.repaired.forEach { top ->
                        Log.w(TAG, "Scratch overlay source validated/rebuilt before launch: $top")
                    }
                    if (prep.reseeded) {
                        overlayWarnings = prep.warnings.orEmpty()
                        overlayWarnings.forEach { warning -> Log.w(TAG, warning) }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (error: Throwable) {
            Log.w(TAG, "Scratch overlay preparation failed", error)
            return listOf(UIMessagePart.Text(buildJsonObject {
                put("error", "scratch_overlay_failed")
                put("detail", "Failed to prepare task-private scratch overlay: ${error.message}")
            }.toString()))
        }
        val plan = buildScratchRunPlan(layout, linuxDir)
            ?: return listOf(UIMessagePart.Text(buildJsonObject {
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
            allowedSourceRoot = layout.baseDir,
        )
        val warnings = overlayWarnings
        return listOf(UIMessagePart.Text(buildJsonObject {
            put("exitCode", result.exitCode)
            put("stdout", result.stdout)
            put("stderr", result.stderr)
            put("timedOut", result.timedOut)
            if (result.truncated) put("truncated", true)
            if (warnings.isNotEmpty()) {
                put("warnings", buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })
            }
        }.toString()))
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
            val configuredDefaultMs = TermuxRuntime.commandTimeoutMs.coerceAtLeast(1_000L)
            val timeoutMillis = obj["timeout"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?.takeIf { it > 0L }
                ?.let { sec ->
                    val clamped = sec.coerceIn(1L, TermuxDefaults.MAX_COMMAND_TIMEOUT_SECONDS.toLong())
                    TermuxDefaults.clampCommandTimeoutMs(clamped * 1_000L)
                }
                ?: configuredDefaultMs
            closeGate.beginOperation()
            try {
                locks.withCommand {
                    check(authorized()) { "Temporary shell authorization changed" }
                    executeCommandLocked(command, timeoutMillis)
                }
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
