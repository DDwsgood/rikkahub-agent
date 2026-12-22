package me.rerere.rikkahub.ui.pages.extensions.skills

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillMetadataError
import me.rerere.rikkahub.data.files.SkillMetadataValidation
import me.rerere.rikkahub.data.files.validateSkillMetadataContent
import me.rerere.workspace.WorkspaceSafeFiles
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.skills.CatalogEntry
import me.rerere.rikkahub.skills.SkillCatalog
import me.rerere.rikkahub.skills.SkillUrlImporter
import me.rerere.rikkahub.skills.SkillZipError
import me.rerere.rikkahub.skills.SkillZipImporter
import me.rerere.rikkahub.skills.loadCatalogFromAssets
import java.util.LinkedHashMap
import java.io.File
import kotlin.collections.iterator
import okhttp3.OkHttpClient

class SkillsVM(
    private val context: Context,
    private val skillManager: SkillManager,
    private val urlImporter: SkillUrlImporter,
    httpClient: OkHttpClient,
) : ViewModel() {

    private val githubImporter = GitHubSkillImporter(OkHttpGitHubFetcher(httpClient))

    companion object {
        private const val TAG = "SkillsVM"
        private const val MAX_MD_BYTES = 1L * 1024 * 1024 // 1 MB cap on local .md
    }
    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    /**
     * Phase 19D — flow-derived snapshot of currently-installed skill names. The catalog
     * sheet observes this so the "Install" / "Installed" button state stays in sync as
     * the user (or LLM) installs / deletes skills.
     */
    val installedSkillNames = _skills
        .map { list -> list.mapTo(mutableSetOf()) { it.name } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Phase 19D — bundled catalog. Loaded lazily on first access. */
    val catalog: SkillCatalog by lazy { loadCatalogFromAssets(context) }

    init {
        loadSkills()
    }

    private fun loadSkills() {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    fun saveSkill(name: String, content: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = skillManager.saveSkill(name, content)
            val skillsNow = skillManager.listSkills()
            _skills.value = skillsNow
            val success = result != null && skillsNow.any { it.name == result.name }
            withContext(Dispatchers.Main) {
                onResult(success)
            }
        }
    }

    fun deleteSkill(name: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = skillManager.deleteSkill(name)
            _skills.value = skillManager.listSkills()
            withContext(Dispatchers.Main) {
                onResult(deleted)
            }
        }
    }

    fun getSkillsDir() = skillManager.getSkillsDir()

    fun importSkillFromGitHub(repoUrl: String, onResult: (Boolean, String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val info = parseGitHubRepoUrl(repoUrl) ?: run {
                    withContext(Dispatchers.Main) { onResult(false, context.getString(R.string.skills_import_error_invalid_github_url)) }
                    return@launch
                }
                when (val result = githubImporter.import(info)) {
                    is GitHubSkillImporter.Result.Err -> {
                        val message = githubImportErrorMessage(result.error)
                        withContext(Dispatchers.Main) { onResult(false, message) }
                    }

                    is GitHubSkillImporter.Result.Ok -> {
                        val saved = skillManager.saveSkillFilesAtomically(result.skillName, result.files)
                        val skillsNow = skillManager.listSkills()
                        _skills.value = skillsNow
                        val visible = skillsNow.any { it.name == result.skillName }
                        if (!saved || !visible) {
                            withContext(Dispatchers.Main) { onResult(false, context.getString(R.string.skills_import_error_save_failed)) }
                            return@launch
                        }
                        withContext(Dispatchers.Main) { onResult(true, result.skillName) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onResult(false, e.message ?: context.getString(R.string.skills_import_error_unknown)) }
            }
        }
    }

    private fun githubImportErrorMessage(error: GitHubSkillImportError): String = when (error) {
        is GitHubSkillImportError.InvalidUrl ->
            context.getString(R.string.skills_import_error_invalid_github_url)
        is GitHubSkillImportError.ApiFailure ->
            context.getString(R.string.skills_import_error_list_github_failed)
        is GitHubSkillImportError.DownloadFailed ->
            context.getString(R.string.skills_import_error_download_file, error.path)
        is GitHubSkillImportError.ResponseTooLarge ->
            context.getString(
                R.string.skills_import_error_github_response_too_large,
                (error.limitBytes / (1024 * 1024)).toInt(),
            )
        is GitHubSkillImportError.TooManyFiles ->
            context.getString(R.string.skills_import_error_github_too_many_files, error.limit)
        is GitHubSkillImportError.TooManyDirectories ->
            context.getString(R.string.skills_import_error_github_too_many_directories, error.limit)
        is GitHubSkillImportError.TooDeep ->
            context.getString(R.string.skills_import_error_github_too_deep, error.limit)
        is GitHubSkillImportError.FileTooLarge ->
            context.getString(
                R.string.skills_import_error_github_file_too_large,
                error.path,
                (error.limitBytes / 1024).toInt(),
            )
        is GitHubSkillImportError.TotalTooLarge ->
            context.getString(
                R.string.skills_import_error_github_total_too_large,
                (error.limitBytes / (1024 * 1024)).toInt(),
            )
        is GitHubSkillImportError.BinaryFile ->
            context.getString(R.string.skills_import_error_github_binary_file, error.path)
        is GitHubSkillImportError.InvalidPath ->
            context.getString(R.string.skills_import_error_github_invalid_path, error.path)
        is GitHubSkillImportError.DuplicateFile ->
            context.getString(R.string.skills_import_error_github_duplicate_file, error.path)
        is GitHubSkillImportError.UntrustedDownloadUrl ->
            context.getString(R.string.skills_import_error_github_untrusted_url, error.path)
        GitHubSkillImportError.MissingSkillMd ->
            context.getString(R.string.skills_import_error_missing_skill_md)
        GitHubSkillImportError.MissingName ->
            context.getString(R.string.skills_import_error_missing_name)
        GitHubSkillImportError.MissingDescription ->
            context.getString(R.string.skills_page_save_failed)
        is GitHubSkillImportError.InvalidName ->
            context.getString(R.string.skill_detail_page_file_name_invalid)
        is GitHubSkillImportError.HtmlResponse ->
            context.getString(R.string.skills_import_error_github_html_file)
    }

    /**
     * Phase 19C — install a skill from a local file picked via SAF (`OpenDocument`).
     *
     * Accepts:
     *  - `.md` / `.markdown` (or `text/markdown` MIME): read up to [MAX_MD_BYTES] of UTF-8
     *    text, then run through [SkillUrlImporter.importFromText] (same format detection
     *    + HTML guard + transcoder pipeline as the GitHub URL path).
     *  - `.zip` (or `application/zip` MIME): extract via [SkillZipImporter] to a temp dir
     *    inside the app's cache, locate the SKILL.md, copy every file inside that root
     *    into the SkillManager via [SkillManager.saveSkillFilesAtomically].
     *
     * On failure, [onResult] receives `false` + a localised-string-key (`skill_import_*`)
     * the UI looks up via stringResource. On success, [onResult] receives `true` + the
     * installed skill's name.
     */
    fun importFromLocalFile(uri: Uri, onResult: (success: Boolean, message: String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val type = detectFileType(uri)
            try {
                val outcome: Pair<Boolean, String> = when (type) {
                    LocalFileType.Markdown -> importLocalMarkdown(uri)
                    LocalFileType.Zip -> importLocalZip(uri)
                    LocalFileType.Unsupported -> false to "skill_import_unsupported_file_type"
                }
                val skillsNow = skillManager.listSkills()
                _skills.value = skillsNow
                val verified = outcome.first && skillsNow.any { it.name == outcome.second }
                val result = if (outcome.first && !verified) {
                    false to context.getString(R.string.skills_import_error_save_failed)
                } else {
                    outcome
                }
                withContext(Dispatchers.Main) { onResult(result.first, result.second) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "importFromLocalFile failed for $uri", t)
                withContext(Dispatchers.Main) {
                    onResult(false, t.message ?: "skill_import_unsupported_file_type")
                }
            }
        }
    }

    /**
     * Phase 19D — install a skill from a [CatalogEntry].
     *
     * If the entry is `is_bundled = true`, this restores it via
     * [SkillManager.reinstallBundledSkill] (a no-op when the skill was already seeded and
     * never deleted) and we return success immediately so the UI flips its row to
     * "Installed". Otherwise [CatalogEntry.sourceUrl] is fetched
     * via [SkillUrlImporter.importFromUrl] under a 30-second hard timeout — same surface
     * as the existing GitHub-URL import path, including HTML guard + format detector.
     */
    fun installFromCatalog(entry: CatalogEntry, onResult: (success: Boolean, message: String) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            if (entry.isBundled) {
                // #84: the skill may have been on disk already, or the user deleted it and
                // this tap is a deliberate reinstall — reinstallBundledSkill() clears any
                // deletion record and reseeds, and is a no-op when there was nothing to clear.
                val seedOk = runCatching { skillManager.reinstallBundledSkill(entry.name) }.isSuccess
                val skillsNow = skillManager.listSkills()
                _skills.value = skillsNow
                val installed = seedOk && skillsNow.any { it.name == entry.name }
                withContext(Dispatchers.Main) {
                    if (installed) onResult(true, entry.name)
                    else onResult(false, "skill_catalog_install_failed")
                }
                return@launch
            }
            val url = entry.sourceUrl
            if (url.isNullOrBlank()) {
                withContext(Dispatchers.Main) { onResult(false, "skill_catalog_install_failed") }
                return@launch
            }
            val result = withTimeoutOrNull(30_000) {
                urlImporter.importFromUrl(url)
            }
            val (ok, msg) = when (result) {
                null -> false to "skill_catalog_install_failed"
                is SkillUrlImporter.Result.Ok -> true to result.metadata.name
                is SkillUrlImporter.Result.Err -> false to result.detail
            }
            val skillsNow = skillManager.listSkills()
            _skills.value = skillsNow
            val verified = ok && skillsNow.any { it.name == msg }
            if (verified) {
                withContext(Dispatchers.Main) { onResult(true, msg) }
            } else {
                withContext(Dispatchers.Main) { onResult(false, "skill_catalog_install_failed") }
            }
        }
    }

    private enum class LocalFileType { Markdown, Zip, Unsupported }

    private fun detectFileType(uri: Uri): LocalFileType {
        val mime = context.contentResolver.getType(uri)?.lowercase()
        if (mime != null) {
            if (mime == "text/markdown" || mime == "text/x-markdown" || mime == "text/plain") {
                return LocalFileType.Markdown
            }
            if (mime == "application/zip" || mime == "application/x-zip-compressed") {
                return LocalFileType.Zip
            }
        }
        // Fall back to the displayed filename. Some pickers (e.g. Files by Google) don't
        // attach a MIME type for `.md` and surface it as `application/octet-stream`.
        val name = queryDisplayName(uri)?.lowercase().orEmpty()
        return when {
            name.endsWith(".md") || name.endsWith(".markdown") -> LocalFileType.Markdown
            name.endsWith(".zip") -> LocalFileType.Zip
            else -> LocalFileType.Unsupported
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf("_display_name"), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private suspend fun importLocalMarkdown(uri: Uri): Pair<Boolean, String> {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            // Read up to MAX_MD_BYTES + 1 to detect overflow without materialising the
            // whole stream blindly.
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_MD_BYTES) {
                    // Use the markdown-specific cap error, not the zip cap key.
                    return false to "skill_import_md_too_large"
                }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: return false to "skill_import_unsupported_file_type"
        val text = bytes.toString(Charsets.UTF_8)
        if (text.isBlank()) {
            return false to "skill_import_empty_file"
        }
        val sourceLabel = queryDisplayName(uri) ?: "local_file"
        val result = urlImporter.importFromText(text, sourceLabel = sourceLabel)
        return when (result) {
            is SkillUrlImporter.Result.Ok -> true to result.metadata.name
            is SkillUrlImporter.Result.Err -> false to result.detail
        }
    }

    private suspend fun importLocalZip(uri: Uri): Pair<Boolean, String> {
        // Extract into a uniquely-named temp dir under cache so we never collide with
        // another import-in-flight. We delete it on success or failure.
        currentCoroutineContext().ensureActive()
        val workDir = SkillZipImporter.createSecureExtractDirectory(context.cacheDir)
            ?: return false to "skill_import_unsupported_file_type"
        try {
            val skillRoot = context.contentResolver.openInputStream(uri)?.use { input ->
                SkillZipImporter.extractZipToDir(input, workDir)
            } ?: return false to "skill_import_unsupported_file_type"
            currentCoroutineContext().ensureActive()
            if (skillRoot.isFailure) {
                val err = skillRoot.exceptionOrNull()
                val key = when (err) {
                    is SkillZipError.MissingSkillMd -> "skill_import_missing_skill_md"
                    is SkillZipError.PathTraversal -> "skill_import_path_traversal"
                    is SkillZipError.TooLarge -> "skill_import_zip_too_large"
                    is SkillZipError.InvalidMetadata -> metadataErrorMessage(err.error)
                    else -> "skill_import_unsupported_file_type"
                }
                return false to key
            }
            val rootDir = skillRoot.getOrThrow()
            // Collect every file as raw bytes without following symlinks so binary assets
            // (images/fonts/etc.) are not corrupted by UTF-8 decoding.
            val collectedResult = SkillZipImporter.collectSkillFilesNoFollow(rootDir)
            if (collectedResult.isFailure) {
                val err = collectedResult.exceptionOrNull()
                val key = when (err) {
                    is SkillZipError.MissingSkillMd -> "skill_import_missing_skill_md"
                    is SkillZipError.PathTraversal -> "skill_import_path_traversal"
                    is SkillZipError.TooLarge -> "skill_import_zip_too_large"
                    is SkillZipError.InvalidMetadata -> metadataErrorMessage(err.error)
                    else -> "skill_import_unsupported_file_type"
                }
                return false to key
            }
            val collected = collectedResult.getOrThrow()
            val skillMdKey = when {
                "SKILL.md" in collected -> "SKILL.md"
                else -> collected.keys.firstOrNull {
                    !it.contains('/') && it.equals("SKILL.md", ignoreCase = true)
                }
            } ?: return false to "skill_import_missing_skill_md"
            val content = collected.getValue(skillMdKey).toString(Charsets.UTF_8)
            val validation = validateSkillMetadataContent(content, rootDir)
            val metadata = (validation as? SkillMetadataValidation.Valid)?.metadata
                ?: return false to metadataErrorMessage((validation as SkillMetadataValidation.Invalid).error)
            val files = LinkedHashMap<String, ByteArray>()
            for ((key, bytes) in collected) {
                currentCoroutineContext().ensureActive()
                val normalizedKey = if (key == skillMdKey) "SKILL.md" else key
                if (normalizedKey in files) {
                    return false to context.getString(R.string.skills_import_error_save_failed)
                }
                files[normalizedKey] = bytes
            }
            currentCoroutineContext().ensureActive()
            val saved = skillManager.saveSkillFileBytesAtomically(metadata.name, files)
            return if (saved) {
                true to metadata.name
            } else {
                false to context.getString(R.string.skills_import_error_save_failed)
            }
        } finally {
            runCatching { WorkspaceSafeFiles.deleteRecursivelyNoFollow(workDir) }
        }
    }

    private fun metadataErrorMessage(error: SkillMetadataError): String = when (error) {
        SkillMetadataError.MISSING_NAME -> context.getString(R.string.skills_import_error_missing_name)
        SkillMetadataError.INVALID_NAME -> context.getString(R.string.skill_detail_page_file_name_invalid)
        SkillMetadataError.MISSING_DESCRIPTION -> context.getString(R.string.skills_page_save_failed)
    }

}
