package me.rerere.workspace

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * 工作区临时目录布局:
 *
 * ```
 * <workspace>/
 *   files/              -> 客机 /workspace
 *   linux/              -> rootfs
 *   tmp/
 *     guest/            -> 客机 /tmp (proot -b), 也是 clean_tmp 的清理目标
 *       .cache/         -> XDG_CACHE_HOME
 *       .runtime/       -> XDG_RUNTIME_DIR (0700)
 * ```
 *
 * `tmp/` 本身仍是 proot 二进制自己的 PROOT_TMP_DIR 以及 rootfs 下载/解包的暂存区。
 * 客机只能看到 `tmp/guest/`, 因此客机内的进程既不能删除 proot 正在使用的临时文件,
 * 也不能通过写入 /tmp 影响安装流程。
 */
object WorkspaceTempDirs {
    /** 宿主侧 proot 暂存 + 安装暂存目录名 (工作区根下)。 */
    const val TEMP_DIR = "tmp"

    /** 绑定到客机 `/tmp` 的子目录名 (位于 [TEMP_DIR] 内)。 */
    const val GUEST_DIR = "guest"

    const val GUEST_CACHE_DIR = ".cache"
    const val GUEST_RUNTIME_DIR = ".runtime"

    /** 客机内的临时目录路径, 即 bind mount 目标。 */
    const val GUEST_MOUNT_PATH = "/tmp"

    /** 客机临时目录的宿主路径 (`<workspace>/tmp/guest`), 不创建任何目录。 */
    fun guestTempDir(workspaceDir: File): File = File(File(workspaceDir, TEMP_DIR), GUEST_DIR)

    /**
     * 以 FD 相对的 NOFOLLOW 路径逐级创建 `<workspace>/tmp/guest` 及 XDG 子目录, 并返回客机临时目录。
     *
     * 客机可以在 `tmp/` 内放置符号链接, 所以这里绝不能退化成普通 `mkdirs()`: 每一级目录都由
     * [WorkspaceSafeFiles.withPinnedDir] 校验不是符号链接后才创建/进入。
     *
     * @throws IllegalArgumentException 任一祖先目录是符号链接或不是目录时。
     */
    fun ensureGuestTempDir(workspaceDir: File): File {
        createDirsInside(workspaceDir, listOf(TEMP_DIR, GUEST_DIR, GUEST_CACHE_DIR))
        createDirsInside(workspaceDir, listOf(TEMP_DIR, GUEST_DIR, GUEST_RUNTIME_DIR), ownerOnly = true)
        return guestTempDir(workspaceDir)
    }

    /**
     * 为独立指定的客机 `/tmp` 目录（例如每任务隔离的 scratch 临时目录）安全创建 `.cache` / `.runtime`。
     */
    fun ensureGuestTempSubdirs(guestDir: File): File {
        val guestPath = guestDir.toPath()
        if (!Files.exists(guestPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            guestDir.mkdirs()
        }
        // Reject a symlinked/replaced task /tmp root before creating any children.
        WorkspaceSafeFiles.requireRealDirNoSymlink(guestDir)
        createDirsInside(guestDir, listOf(GUEST_CACHE_DIR))
        createDirsInside(guestDir, listOf(GUEST_RUNTIME_DIR), ownerOnly = true)
        return guestDir

    }

    private fun createDirsInside(
        workspaceDir: File,
        segments: List<String>,
        ownerOnly: Boolean = false,
    ) {
        WorkspaceSafeFiles.withPinnedDir(workspaceDir, segments, createMissing = true) { _, currentDir ->
            if (ownerOnly) {
                // XDG_RUNTIME_DIR 规范要求 0700。目录本身已在应用私有存储内, 设置失败不影响启动。
                runCatching {
                    Files.setPosixFilePermissions(
                        currentDir,
                        PosixFilePermissions.fromString("rwx------"),
                    )
                }
            }
        }
    }
}
