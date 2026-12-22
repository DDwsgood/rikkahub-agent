package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal object SkillPaths {
    private const val MAX_RELATIVE_PATH_SEGMENTS = 16
    internal const val MAX_SKILL_NAME_BYTES = 200

    private val reservedDirPrefixes = listOf(
        ".rk_skill_tmp_",
        ".rk_mkdir_",
        ".rk_move_old_",
    )

    /**
     * Shared skill-name rule. Used both for frontmatter display names and for the on-disk
     * directory segment a newly imported skill will be stored under. Allows human-readable
     * names such as "Display Name" while rejecting names that cannot be safely used as a
     * single directory component (path separators, NUL/control characters, dot entries, or
     * excessively long names).
     */
    fun isValidSkillName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name == "." || name == "..") return false
        if (isReservedDirName(name)) return false
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return false
        if (name.toByteArray(Charsets.UTF_8).size > MAX_SKILL_NAME_BYTES) return false
        return true
    }

    internal fun isReservedDirName(name: String): Boolean =
        reservedDirPrefixes.any { name.startsWith(it) }

    fun resolveSkillDir(skillsRoot: File, skillName: String): File? {
        if (!isValidSkillName(skillName)) return null
        if (runCatching { Files.isSymbolicLink(skillsRoot.toPath()) }.getOrDefault(true)) return null

        val canonicalRoot = skillsRoot.canonicalFile
        val candidate = File(canonicalRoot, skillName)
        val candidatePath = candidate.toPath()
        if (Files.exists(candidatePath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(candidatePath)) return null
            if (!Files.isDirectory(candidatePath, LinkOption.NOFOLLOW_LINKS)) return null
        }
        val canonicalDir = candidate.canonicalFile
        val parent = canonicalDir.parentFile ?: return null

        if (parent != canonicalRoot) return null
        if (!canonicalDir.isSameOrInside(canonicalRoot)) return null

        return canonicalDir
    }

    /**
     * Normalizes a skill-relative path for read callers/backups: collapses duplicate `/`
     * and drops `.` segments, while rejecting absolute paths, NUL bytes, `..` traversal and
     * over-long paths. Returns the normalized slash-separated path or null.
     */
    fun normalizeRelativePath(relativePath: String): String? {
        if (relativePath.isBlank()) return null
        if (relativePath.contains('\u0000')) return null
        val normalized = relativePath.replace('\\', '/')
        if (normalized.startsWith("/")) return null
        val rawSegments = normalized.split('/')
        if (rawSegments.any { it == ".." }) return null
        val segments = rawSegments.filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.size > MAX_RELATIVE_PATH_SEGMENTS) return null
        return segments.joinToString("/")
    }

    /**
     * Strict path parser for creating/editing/deleting files from UI or importers. Rejects
     * alias forms (`./`, `..`, `dir//file`, absolute paths, backslashes, NUL/control chars)
     * instead of normalizing them. Returns the slash-separated path or null.
     */
    fun parseStrictRelativePath(relativePath: String): String? {
        if (relativePath.isBlank()) return null
        if (relativePath.contains('\u0000')) return null
        if (relativePath.contains('\\')) return null
        if (relativePath.startsWith("/")) return null
        val segments = relativePath.split('/')
        if (segments.size > MAX_RELATIVE_PATH_SEGMENTS) return null
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (segments.any { segment -> segment.any { it.isISOControl() } }) return null
        return segments.joinToString("/")
    }

    fun resolveSkillFile(skillDir: File, relativePath: String): File? {
        if (Files.isSymbolicLink(skillDir.toPath())) return null
        val normalizedPath = normalizeRelativePath(relativePath) ?: return null
        val segments = normalizedPath.split('/')

        val canonicalSkillDir = skillDir.canonicalFile
        var current = canonicalSkillDir
        for (segment in segments) {
            current = File(current, segment)
            val path = current.toPath()
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(path)) {
                return null
            }
        }
        val canonicalTarget = current.canonicalFile

        return canonicalTarget.takeIf { it.isSameOrInside(canonicalSkillDir) }
    }

    private fun File.isSameOrInside(root: File): Boolean {
        val rootPath = root.canonicalFile.path
        val currentPath = canonicalFile.path
        return currentPath == rootPath || currentPath.startsWith(rootPath + File.separator)
    }
}
