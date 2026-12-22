package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.workspace.WorkspaceSafeFiles
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributeView

/**
 * 宿主侧临时目录的启动清理工具。
 *
 * 两个操作都只处理目录**内容**, 并且拒绝跟随符号链接: 目标是 `~/tmp`、`$PREFIX/tmp` 这类
 * 应用私有目录, 但仍可能被沙箱内的进程写入符号链接或并发替换根目录, 因此统一通过
 * [WorkspaceSafeFiles] 的 pinned-FD (`SecureDirectoryStream`) 操作删除 (链接本身被 unlink,
 * 目标不受影响)。
 */
object HostTempCleaner {

    /**
     * 删除 [dir] 的所有子项, 保留 [dir] 本身。目录不存在、是符号链接或不是目录时什么都不做。
     *
     * @return 实际删除的子项数量。
     */
    fun clearContents(dir: File): Int {
        val path = dir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return 0
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return 0
        val before = runCatching { WorkspaceSafeFiles.listDirNoFollow(dir, "") }.getOrNull() ?: return 0
        // Clear via a single pinned SecureDirectoryStream so replacing the root path with a
        // symlink between the checks above and traversal cannot redirect deletion outside it.
        if (WorkspaceSafeFiles.clearDirectoryContentsNoFollow(dir)) return before.size
        val remaining = runCatching { WorkspaceSafeFiles.listDirNoFollow(dir, "") }.getOrNull() ?: return 0
        return (before.size - remaining.size).coerceAtLeast(0)
    }

    /**
     * 删除 [dir] 下最后修改时间早于 `nowMs - maxAgeMs` 的普通文件。符号链接、子目录和修改时间
     * 在未来时间戳的文件都保留。
     *
     * @return 实际删除的文件数量。
     */
    fun pruneFilesOlderThan(
        dir: File,
        maxAgeMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val path = dir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return 0
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return 0
        return runCatching {
            WorkspaceSafeFiles.withPinnedDir(dir, emptyList(), createMissing = false) { sds, _ ->
                var removed = 0
                val children = sds.map { it.fileName }
                for (name in children) {
                    val attrs = runCatching {
                        sds.getFileAttributeView(name, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
                            .readAttributes()
                    }.getOrNull() ?: continue
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) continue
                    if (nowMs - attrs.lastModifiedTime().toMillis() <= maxAgeMs) continue
                    if (runCatching { sds.deleteFile(name); true }.getOrDefault(false)) removed++
                }
                removed
            }
        }.getOrDefault(0)
    }
}
