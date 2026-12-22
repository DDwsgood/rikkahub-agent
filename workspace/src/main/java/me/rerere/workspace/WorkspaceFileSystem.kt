package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.name

class WorkspaceFileSystem(
    private val config: WorkspaceConfig = WorkspaceConfig(),
) {
    fun list(root: File, path: String = "", limit: Int = config.maxListEntries): List<WorkspaceFileEntry> {
        val dir = resolvePath(root, path)
        require(Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Path does not exist: $path" }
        require(Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Path is not a directory: $path" }
        return dir.listFiles()
            .orEmpty()
            .filter { !it.name.startsWith(".l2s.") }
            .filter { !Files.isSymbolicLink(it.toPath()) }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .take(limit)
            .map { it.toEntry(root) }
    }

    fun readText(root: File, path: String, charset: Charset = StandardCharsets.UTF_8): String {
        ensureRootReady(root)
        val attrs = WorkspaceSafeFiles.statRegularFileNoFollow(root, path)
        require(attrs.size() <= config.maxReadBytes) {
            "File is too large to read: ${attrs.size()} bytes"
        }
        return WorkspaceSafeFiles.openInputStreamNoFollow(root, path).use { inp ->
            val bytes = readBounded(inp, config.maxReadBytes, path)
            String(bytes, charset)
        }
    }

    private fun readBounded(inp: InputStream, maxBytes: Long, path: String): ByteArray {
        val limit = maxBytes.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val out = java.io.ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = inp.read(buffer)
            if (read < 0) break
            total += read
            require(total <= limit) { "File is too large to read: $path" }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    fun writeText(
        root: File,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry {
        ensureRootReady(root)
        val bytes = text.toByteArray(charset)
        require(bytes.size <= config.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes"
        }
        val written = WorkspaceSafeFiles.writeBytesNoFollow(root, path, bytes, overwrite)
        return written.toEntry(root)
    }

    fun importBytes(root: File, path: String, inputStream: InputStream): WorkspaceFileEntry {
        ensureRootReady(root)
        val imported = WorkspaceSafeFiles.importStreamNoFollow(
            root = root,
            relPath = path,
            inputStream = inputStream,
            maxBytes = config.maxImportBytes,
        )
        return imported.toEntry(root)
    }

    fun delete(root: File, path: String, recursive: Boolean = false): Boolean {
        require(path.isNotBlank()) { "Refusing to delete workspace root" }
        ensureRootReady(root)
        return WorkspaceSafeFiles.deleteChildInRootNoFollow(root, path, recursive)
    }

    fun move(root: File, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry {
        require(source.isNotBlank()) { "Refusing to move workspace root" }
        ensureRootReady(root)
        val moved = WorkspaceSafeFiles.moveNoFollow(root, source, target, overwrite)
        return moved.toEntry(root)
    }

    /**
     * 递归列出目录内容为一棵树 (目录优先, 同级按名称排序, 与 [list] 一致)。
     * 条目数达到 [WorkspaceConfig.maxListEntries] 或深度超过 [maxDepth] 时截断,
     * 通过 [WorkspaceTreeResult.truncated] 显式告知调用方。
     */
    fun tree(root: File, path: String = "", maxDepth: Int = 10): WorkspaceTreeResult {
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        require(start.isDirectory) { "Path is not a directory: $path" }

        val entries = mutableListOf<WorkspaceTreeEntry>()
        var truncated = false

        fun walkDir(dir: File, depth: Int) {
            if (depth > maxDepth) {
                truncated = true
                return
            }
            val children = dir.listFiles()
                .orEmpty()
                .filter { !it.name.startsWith(".l2s.") }
                .filter { !Files.isSymbolicLink(it.toPath()) }
                .sortedWith(compareBy<File> {
                    !Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)
                }.thenBy { it.name.lowercase() })
            for (child in children) {
                if (entries.size >= config.maxListEntries) {
                    truncated = true
                    return
                }
                val childPath = child.toPath()
                val isDir = Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS)
                val isRegular = Files.isRegularFile(childPath, LinkOption.NOFOLLOW_LINKS)
                entries += WorkspaceTreeEntry(
                    path = child.relativePath(root),
                    name = child.name,
                    isDirectory = isDir,
                    sizeBytes = if (isRegular) Files.size(childPath) else 0L,
                    depth = depth,
                )
                if (isDir) walkDir(child, depth + 1)
                if (truncated) return
            }
        }
        walkDir(start, 1)

        return WorkspaceTreeResult(entries = entries, truncated = truncated)
    }

    fun glob(root: File, pattern: String, path: String = ""): List<WorkspaceFileEntry> {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val start = resolvePath(root, path)
        require(Files.exists(start.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Path does not exist: $path" }
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        return walk(start) { paths ->
            paths
                .filter {
                    Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) ||
                        Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS)
                }
                .filter { !it.toFile().name.startsWith(".l2s.") }
                .filter { matcher.matches(root.toPath().relativize(it).normalizeForMatch()) }
                .take(config.maxListEntries)
                .map { it.toFile().toEntry(root) }
                .toList()
        }
    }

    fun grep(
        root: File,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> {
        require(query.isNotBlank()) { "Search query is required" }
        val start = resolvePath(root, path)
        require(Files.exists(start.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Path does not exist: $path" }
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val matcher = if (regex) Regex(query, options) else Regex(Regex.escape(query), options)
        val includeMatcher = includeGlob
            ?.takeIf { it.isNotBlank() }
            ?.let { FileSystems.getDefault().getPathMatcher("glob:$it") }

        val results = mutableListOf<WorkspaceSearchMatch>()
        walk(start) { paths ->
            paths
                .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .filter { !it.toFile().name.startsWith(".l2s.") }
                .forEach { filePath ->
                    if (results.size >= config.maxSearchResults) return@forEach
                    val relStr = root.toPath().relativize(filePath).relativeToString()
                    if (includeMatcher != null &&
                        !includeMatcher.matches(root.toPath().relativize(filePath).normalizeForMatch())
                    ) {
                        return@forEach
                    }
                    runCatching {
                        val attrs = WorkspaceSafeFiles.statRegularFileNoFollow(root, relStr)
                        if (attrs.size() > config.maxReadBytes) return@forEach
                        WorkspaceSafeFiles.openInputStreamNoFollow(root, relStr).bufferedReader(StandardCharsets.UTF_8).use { reader ->
                            var index = 0
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (results.size >= config.maxSearchResults) break
                                if (matcher.containsMatchIn(line)) {
                                    results += WorkspaceSearchMatch(
                                        path = relStr,
                                        line = index + 1,
                                        text = line,
                                    )
                                }
                                index++
                            }
                        }
                    }
                }
        }
        return results
    }

    private fun ensureRootReady(root: File) {
        val rootPath = root.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            root.mkdirs()
        }
        WorkspaceSafeFiles.requireRealDirNoSymlink(root)
    }

    private fun <T> walk(start: File, block: (Sequence<Path>) -> T): T =
        Files.walk(start.toPath()).use { stream ->
            block(stream.iterator().asSequence())
        }

    private fun resolvePath(root: File, path: String): File {
        ensureRootReady(root)
        return WorkspaceSafeFiles.resolveNoSymlinkPath(root, path, allowFinalSymlink = false)
    }

    fun resolve(root: File, path: String): File = resolvePath(root, path)

    private fun File.toEntry(root: File): WorkspaceFileEntry {
        val p = toPath()
        val isDir = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
        val isRegular = Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
        return WorkspaceFileEntry(
            path = relativePath(root),
            name = name,
            isDirectory = isDir,
            sizeBytes = if (isRegular) Files.size(p) else 0L,
            updatedAt = lastModified(),
        )
    }

    private fun File.relativePath(root: File): String {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val selfPath = toPath().toAbsolutePath().normalize()
        return rootPath.relativize(selfPath).toString().replace(File.separatorChar, '/')
    }

    private fun Path.normalizeForMatch(): Path =
        FileSystems.getDefault().getPath(relativeToString())

    private fun Path.relativeToString(): String =
        joinToString("/") { it.name }
}
