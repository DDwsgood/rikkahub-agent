package me.rerere.rikkahub.ui.pages.extensions.skills

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadataValidation
import me.rerere.rikkahub.data.files.SkillPaths
import me.rerere.rikkahub.data.files.isRealDirectoryNoFollow
import me.rerere.rikkahub.data.files.isRegularFileNoFollow
import me.rerere.rikkahub.data.files.readSkillFileBoundedNoFollow
import me.rerere.rikkahub.data.files.validateSkillMetadataContent
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

data class SkillFile(
    val file: File,
    val relativePath: String,
)

sealed class SkillFileNode {
    data class FileNode(val skillFile: SkillFile) : SkillFileNode()
    data class DirNode(
        val name: String,
        val relativePath: String,
        val children: List<SkillFileNode>,
    ) : SkillFileNode()
}

class SkillDetailVM(
    private val context: Context,
    private val skillManager: SkillManager,
) : ViewModel() {

    private val _tree = MutableStateFlow<List<SkillFileNode>>(emptyList())
    val tree = _tree.asStateFlow()

    private val _displayName = MutableStateFlow("")
    val displayName = _displayName.asStateFlow()

    private var skillIdentifier = ""
    private var resolvedSkillDir: File? = null
    private var expectedSkillName: String? = null

    fun init(name: String) {
        if (skillIdentifier == name) return
        skillIdentifier = name
        loadFiles()
    }

    fun loadFiles() {
        val identifier = skillIdentifier
        viewModelScope.launch(Dispatchers.IO) {
            val metadata = skillManager.getSkillMetadata(identifier)
            val dir = metadata?.skillDir ?: skillManager.getSkillDir(identifier)
            if (skillIdentifier != identifier) return@launch
            resolvedSkillDir = dir
            expectedSkillName = metadata?.name
            _displayName.value = metadata?.name ?: ""
            _tree.value = dir?.let { buildSkillFileTree(it) } ?: emptyList()
        }
    }

    fun readFile(skillFile: SkillFile): String = readSkillFileForDetail(skillFile)

    suspend fun readFileSuspend(skillFile: SkillFile): String = withContext(Dispatchers.IO) {
        readSkillFileForDetail(skillFile)
    }

    // Returns null on success, error message on failure
    fun saveFile(relativePath: String, content: String, onResult: (String?) -> Unit) {
        val identifier = skillIdentifier
        viewModelScope.launch(Dispatchers.IO) {
            val skillDir = resolvedSkillDir ?: skillManager.getSkillDir(identifier)
            if (skillDir == null) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_save_failed))
                }
                return@launch
            }
            val canonicalSkillDir = runCatching { skillDir.canonicalFile }.getOrNull()
            if (canonicalSkillDir == null) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_save_failed))
                }
                return@launch
            }
            val resolvedTarget = SkillPaths.resolveSkillFile(skillDir, relativePath)
            if (resolvedTarget == null) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_save_failed))
                }
                return@launch
            }
            val canonicalRelative = resolvedTarget.relativeTo(canonicalSkillDir).invariantSeparatorsPath
            if (canonicalRelative == "SKILL.md") {
                val expectedName = expectedSkillName
                    ?: skillManager.getSkillMetadata(identifier)?.name
                    ?: skillIdentifier
                val parsedName = SkillFrontmatterParser.parse(content)["name"]
                if (parsedName != expectedName) {
                    withContext(Dispatchers.Main) {
                        onResult(context.getString(R.string.skill_detail_name_immutable, expectedName))
                    }
                    return@launch
                }
                val validation = validateSkillMetadataContent(content, skillDir)
                if (validation !is SkillMetadataValidation.Valid) {
                    withContext(Dispatchers.Main) {
                        onResult(context.getString(R.string.skill_detail_save_failed))
                    }
                    return@launch
                }
            }
            if (SkillPaths.parseStrictRelativePath(relativePath) != canonicalRelative) {
                withContext(Dispatchers.Main) {
                    onResult(context.getString(R.string.skill_detail_save_failed))
                }
                return@launch
            }
            val success = skillManager.saveSkillFile(identifier, canonicalRelative, content)
            if (success) loadFiles()
            withContext(Dispatchers.Main) {
                onResult(if (success) null else context.getString(R.string.skill_detail_save_failed))
            }
        }
    }

    fun deleteFile(skillFile: SkillFile, onResult: (Boolean) -> Unit) {
        val identifier = skillIdentifier
        viewModelScope.launch(Dispatchers.IO) {
            val success = skillManager.deleteSkillFile(identifier, skillFile.relativePath)
            if (success) loadFiles()
            withContext(Dispatchers.Main) { onResult(success) }
        }
    }
}

/** Validates a file name typed into the detail page's "New File" dialog. */
internal fun isValidNewSkillFilePath(path: String): Boolean {
    val normalized = SkillPaths.parseStrictRelativePath(path) ?: return false
    return normalized != "SKILL.md"
}

private val EDITABLE_TEXT_EXTENSIONS = setOf(
    "md", "markdown", "txt", "json", "json5", "yaml", "yml", "xml", "html", "htm",
    "css", "js", "mjs", "cjs", "ts", "tsx", "jsx", "csv", "ini", "toml", "sh", "bash",
    "py", "kt", "java", "properties", "conf", "cfg", "svg",
)

internal fun isEditableSkillTextFile(fileName: String): Boolean {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext in EDITABLE_TEXT_EXTENSIONS
}

/**
 * Builds the skill detail file tree without following links and with depth/entry caps.
 * `/skills` is writable from PRoot, so a planted symlink loop, symlink escape, FIFO or
 * other non-regular entry must never be traversed or exposed in the tree.
 */
internal fun buildSkillFileTree(
    root: File,
    maxDepth: Int = SkillManager.MAX_SKILL_TREE_DEPTH,
    maxEntries: Int = SkillManager.MAX_SKILL_TREE_FILES,
): List<SkillFileNode> {
    if (!isRealDirectoryNoFollow(root)) return emptyList()
    val budget = intArrayOf(maxEntries)
    return walkSkillFileTree(root, root, depth = 0, maxDepth = maxDepth, budget = budget)
}

private fun walkSkillFileTree(
    root: File,
    dir: File,
    depth: Int,
    maxDepth: Int,
    budget: IntArray,
): List<SkillFileNode> {
    if (depth > maxDepth || budget[0] <= 0) return emptyList()
    if (!isRealDirectoryNoFollow(dir)) return emptyList()
    val entries = try {
        Files.newDirectoryStream(dir.toPath()).use { stream ->
            val list = ArrayList<java.nio.file.Path>()
            for (entry in stream) {
                if (list.size >= budget[0]) break
                list.add(entry)
            }
            list.sortedBy { it.fileName.toString() }
        }
    } catch (_: Exception) {
        return emptyList()
    }
    val files = ArrayList<SkillFile>()
    val dirs = ArrayList<SkillFileNode.DirNode>()
    for (entryPath in entries) {
        if (budget[0] <= 0) break
        // Count every inspected entry (including skipped links/specials) against the budget.
        budget[0]--
        val entry = entryPath.toFile()
        when {
            isRealDirectoryNoFollow(entry) -> {
                val children = if (depth < maxDepth) {
                    walkSkillFileTree(root, entry, depth + 1, maxDepth, budget)
                } else {
                    emptyList()
                }
                dirs += SkillFileNode.DirNode(
                    name = entry.name,
                    relativePath = entry.relativeTo(root).path,
                    children = children,
                )
            }
            isRegularFileNoFollow(entry) -> {
                files += SkillFile(entry, entry.relativeTo(root).path)
            }
            // Symlinks, FIFOs, sockets and devices are deliberately skipped.
            else -> Unit
        }
    }
    return dirs.sortedBy { it.name } + files
        .sortedWith(compareBy({ it.file.name != "SKILL.md" }, { it.file.name }))
        .map { SkillFileNode.FileNode(it) }
}

/** Bounded, NOFOLLOW read used by the detail editor. */
internal fun readSkillFileForDetail(skillFile: SkillFile): String =
    readSkillFileBoundedNoFollow(skillFile.file)

/** True only for an editable text file that is regular, non-symlink and within the size cap. */
internal fun isEditableSkillFile(skillFile: SkillFile): Boolean {
    if (!isEditableSkillTextFile(skillFile.file.name)) return false
    val attrs = runCatching {
        Files.readAttributes(
            skillFile.file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
    }.getOrNull() ?: return false
    return !attrs.isSymbolicLink &&
        attrs.isRegularFile &&
        attrs.size() <= SkillManager.MAX_SKILL_FILE_BYTES
}
