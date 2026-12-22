package me.rerere.rikkahub.ui.pages.extensions.skills

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillMetadataError
import me.rerere.rikkahub.data.files.SkillMetadataValidation
import me.rerere.rikkahub.data.files.validateSkillMetadataContent
import kotlin.coroutines.resume

/** Hard limits for GitHub skill imports so a repo cannot exhaust memory, disk, or request budget. */
internal object GitHubSkillLimits {
    const val MAX_FILES = 200
    const val MAX_TOTAL_BYTES = 20L * 1024 * 1024
    const val MAX_FILE_BYTES = 1L * 1024 * 1024
    const val MAX_RESPONSE_BYTES = 2L * 1024 * 1024
    const val MAX_DIRECTORY_DEPTH = 16
    const val MAX_DIRECTORIES = 200
}

internal data class GitHubRepoInfo(
    val owner: String,
    val repo: String,
    val branch: String,
    val path: String,
)

/**
 * Parses the three supported GitHub URL shapes:
 * `https://github.com/owner/repo`, `.../tree/branch`, and `.../tree/branch/sub/dir`.
 */
internal fun parseGitHubRepoUrl(url: String): GitHubRepoInfo? {
    val trimmed = url.trim().trimEnd('/')
    val regex = Regex("""https://github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)(?:/tree/([^/]+)(/.*)?)?""")
    val match = regex.matchEntire(trimmed) ?: return null
    val owner = match.groupValues[1]
    val repo = match.groupValues[2]
    if (owner == "." || owner == ".." || repo == "." || repo == "..") return null
    val branch = match.groupValues[3].ifBlank { "HEAD" }
    val subPath = match.groupValues[4].trimStart('/').trimEnd('/')
    if (!isSafeGitHubRelativePath(subPath)) return null
    return GitHubRepoInfo(owner, repo, branch, subPath)
}

internal fun isSafeGitHubRelativePath(path: String): Boolean {
    if (path.isEmpty()) return true
    if (path.startsWith("/") || path.contains('\\') || path.contains('\u0000')) return false
    return path.split('/').all { segment ->
        segment.isNotEmpty() &&
            segment != "." &&
            segment != ".." &&
            segment.none { it.code < 0x20 || it.code == 0x7f }
    }
}

internal fun isTrustedGitHubDownloadUrl(raw: String): Boolean {
    val url = raw.toHttpUrlOrNull() ?: return false
    if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty()) return false
    val host = url.host.lowercase()
    return host == "raw.githubusercontent.com" ||
        host.endsWith(".githubusercontent.com") ||
        host == "github.com" ||
        host == "api.github.com"
}

internal fun isProbablyBinary(bytes: ByteArray): Boolean {
    if (bytes.any { it == 0.toByte() }) return true
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching { decoder.decode(ByteBuffer.wrap(bytes)) }.isFailure
}

internal fun looksLikeHtmlDocument(text: String): Boolean {
    val sniff = text.trimStart().take(256).lowercase()
    return sniff.startsWith("<!doctype") ||
        sniff.startsWith("<html") ||
        sniff.startsWith("<head") ||
        sniff.startsWith("<body") ||
        sniff.startsWith("<?xml")
}

internal sealed interface GitHubFetchResult {
    data class Ok(val bytes: ByteArray) : GitHubFetchResult
    data class TooLarge(val limitBytes: Long) : GitHubFetchResult
    data object NotFound : GitHubFetchResult
    data class Failure(val statusCode: Int? = null, val message: String? = null) : GitHubFetchResult
}

internal interface GitHubFetcher {
    suspend fun fetch(url: String, maxBytes: Long): GitHubFetchResult
}

/** OkHttp-backed fetcher using the app's shared client (proxy selector, authenticator, timeouts, UA). */
internal class OkHttpGitHubFetcher(
    private val client: OkHttpClient,
) : GitHubFetcher {
    override suspend fun fetch(url: String, maxBytes: Long): GitHubFetchResult {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "rikkahub-agent/skill-importer")
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            if (!continuation.isActive) {
                call.cancel()
                return@suspendCancellableCoroutine
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(GitHubFetchResult.Failure(null, e.message ?: "network error"))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                if (resp.code == 404) {
                                    GitHubFetchResult.NotFound
                                } else {
                                    GitHubFetchResult.Failure(resp.code, "HTTP ${resp.code}")
                                }
                            } else {
                                val body = resp.body
                                if (body.contentLength() > maxBytes) {
                                    GitHubFetchResult.TooLarge(maxBytes)
                                } else {
                                    val source = body.source()
                                    if (source.request(maxBytes + 1L)) {
                                        GitHubFetchResult.TooLarge(maxBytes)
                                    } else {
                                        GitHubFetchResult.Ok(source.readByteArray())
                                    }
                                }
                            }
                        }
                    } catch (e: IOException) {
                        GitHubFetchResult.Failure(null, e.message ?: "network error")
                    } catch (e: Exception) {
                        GitHubFetchResult.Failure(null, e.message ?: "network error")
                    }
                    if (continuation.isActive) continuation.resume(result)
                }
            })
        }
    }
}

internal sealed interface GitHubSkillImportError {
    data class InvalidUrl(val detail: String) : GitHubSkillImportError
    data class ApiFailure(val statusCode: Int?, val message: String?) : GitHubSkillImportError
    data class DownloadFailed(val path: String, val message: String?) : GitHubSkillImportError
    data class ResponseTooLarge(val limitBytes: Long) : GitHubSkillImportError
    data class TooManyFiles(val limit: Int) : GitHubSkillImportError
    data class TooManyDirectories(val limit: Int) : GitHubSkillImportError
    data class TooDeep(val limit: Int) : GitHubSkillImportError
    data class FileTooLarge(val path: String, val limitBytes: Long) : GitHubSkillImportError
    data class TotalTooLarge(val limitBytes: Long) : GitHubSkillImportError
    data class BinaryFile(val path: String) : GitHubSkillImportError
    data class InvalidPath(val path: String) : GitHubSkillImportError
    data class DuplicateFile(val path: String) : GitHubSkillImportError
    data class UntrustedDownloadUrl(val path: String) : GitHubSkillImportError
    data object MissingSkillMd : GitHubSkillImportError
    data object MissingName : GitHubSkillImportError
    data object MissingDescription : GitHubSkillImportError
    data class InvalidName(val name: String) : GitHubSkillImportError
    data class HtmlResponse(val path: String) : GitHubSkillImportError
}

internal class GitHubSkillImporter(
    private val fetcher: GitHubFetcher,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    private val maxFiles: Int = GitHubSkillLimits.MAX_FILES,
    private val maxTotalBytes: Long = GitHubSkillLimits.MAX_TOTAL_BYTES,
    private val maxFileBytes: Long = GitHubSkillLimits.MAX_FILE_BYTES,
    private val maxResponseBytes: Long = GitHubSkillLimits.MAX_RESPONSE_BYTES,
    private val maxDepth: Int = GitHubSkillLimits.MAX_DIRECTORY_DEPTH,
    private val maxDirectories: Int = GitHubSkillLimits.MAX_DIRECTORIES,
) {
    sealed interface Result {
        data class Ok(
            val skillName: String,
            val files: LinkedHashMap<String, String>,
        ) : Result

        data class Err(val error: GitHubSkillImportError) : Result
    }

    private data class RemoteFile(val relativePath: String, val downloadUrl: String)

    suspend fun import(info: GitHubRepoInfo): Result {
        currentCoroutineContext().ensureActive()
        if (!isSafeGitHubRelativePath(info.path)) {
            return Result.Err(GitHubSkillImportError.InvalidPath(info.path))
        }
        val remoteFiles = mutableListOf<RemoteFile>()
        val seenPaths = HashSet<String>()
        val visitedDirs = HashSet<String>()
        listDirectory(
            info = info,
            dirPath = info.path,
            depth = 0,
            basePath = info.path,
            files = remoteFiles,
            seenPaths = seenPaths,
            visitedDirs = visitedDirs,
        )?.let { return Result.Err(it) }

        val skillEntry = remoteFiles.firstOrNull { it.relativePath == "SKILL.md" }
            ?: return Result.Err(GitHubSkillImportError.MissingSkillMd)

        val fileContents = LinkedHashMap<String, String>()
        var totalBytes = 0L

        suspend fun download(file: RemoteFile): GitHubSkillImportError? {
            currentCoroutineContext().ensureActive()
            val fetch = fetcher.fetch(file.downloadUrl, maxFileBytes)
            val bytes = when (fetch) {
                is GitHubFetchResult.Ok -> fetch.bytes
                is GitHubFetchResult.TooLarge ->
                    return GitHubSkillImportError.FileTooLarge(file.relativePath, maxFileBytes)
                GitHubFetchResult.NotFound ->
                    return GitHubSkillImportError.DownloadFailed(file.relativePath, "HTTP 404")
                is GitHubFetchResult.Failure ->
                    return GitHubSkillImportError.DownloadFailed(
                        file.relativePath,
                        fetch.message ?: fetch.statusCode?.let { "HTTP $it" } ?: "network error",
                    )
            }
            if (bytes.size > maxFileBytes) {
                return GitHubSkillImportError.FileTooLarge(file.relativePath, maxFileBytes)
            }
            totalBytes += bytes.size
            if (totalBytes > maxTotalBytes) {
                return GitHubSkillImportError.TotalTooLarge(maxTotalBytes)
            }
            if (isProbablyBinary(bytes)) {
                return GitHubSkillImportError.BinaryFile(file.relativePath)
            }
            val text = bytes.toString(Charsets.UTF_8)
            if (file.relativePath == "SKILL.md" && looksLikeHtmlDocument(text)) {
                return GitHubSkillImportError.HtmlResponse(file.relativePath)
            }
            fileContents[file.relativePath] = text
            return null
        }

        // Fetch SKILL.md first so malformed/HTML content fails before downloading every asset.
        download(skillEntry)?.let { return Result.Err(it) }
        val skillMd = fileContents.getValue("SKILL.md")
        val skillMdName = SkillFrontmatterParser.parse(skillMd)["name"]?.takeIf { it.isNotBlank() }
        val validation = validateSkillMetadataContent(skillMd, File("."))
        if (validation is SkillMetadataValidation.Invalid) {
            return Result.Err(
                when (validation.error) {
                    SkillMetadataError.MISSING_NAME -> GitHubSkillImportError.MissingName
                    SkillMetadataError.INVALID_NAME ->
                        GitHubSkillImportError.InvalidName(skillMdName ?: "")
                    SkillMetadataError.MISSING_DESCRIPTION -> GitHubSkillImportError.MissingDescription
                }
            )
        }
        val name = (validation as SkillMetadataValidation.Valid).metadata.name

        for (file in remoteFiles) {
            if (file.relativePath == "SKILL.md") continue
            currentCoroutineContext().ensureActive()
            download(file)?.let { return Result.Err(it) }
        }
        return Result.Ok(name, fileContents)
    }

    private suspend fun listDirectory(
        info: GitHubRepoInfo,
        dirPath: String,
        depth: Int,
        basePath: String,
        files: MutableList<RemoteFile>,
        seenPaths: MutableSet<String>,
        visitedDirs: MutableSet<String>,
    ): GitHubSkillImportError? {
        currentCoroutineContext().ensureActive()
        if (depth > maxDepth) return GitHubSkillImportError.TooDeep(maxDepth)
        if (!visitedDirs.add(dirPath)) return GitHubSkillImportError.InvalidPath(dirPath)
        if (visitedDirs.size > maxDirectories) {
            return GitHubSkillImportError.TooManyDirectories(maxDirectories)
        }
        val apiUrl = buildContentsUrl(info, dirPath)
        val response = fetcher.fetch(apiUrl, maxResponseBytes)
        val bytes = when (response) {
            is GitHubFetchResult.Ok -> response.bytes
            is GitHubFetchResult.TooLarge -> return GitHubSkillImportError.ResponseTooLarge(maxResponseBytes)
            GitHubFetchResult.NotFound -> return GitHubSkillImportError.ApiFailure(404, "HTTP 404")
            is GitHubFetchResult.Failure -> return GitHubSkillImportError.ApiFailure(
                response.statusCode,
                response.message,
            )
        }
        if (bytes.size > maxResponseBytes) {
            return GitHubSkillImportError.ResponseTooLarge(maxResponseBytes)
        }
        if (isProbablyBinary(bytes)) {
            return GitHubSkillImportError.ApiFailure(null, "non-text contents response")
        }
        val array = runCatching {
            json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonArray
        }.getOrNull() ?: return GitHubSkillImportError.ApiFailure(null, "invalid GitHub contents response")

        for (element in array) {
            val item = element as? JsonObject ?: continue
            val type = item.stringValue("type") ?: continue
            val itemPath = item.stringValue("path")
                ?: return GitHubSkillImportError.ApiFailure(null, "missing path in GitHub contents response")
            if (!isSafeGitHubRelativePath(itemPath)) {
                return GitHubSkillImportError.InvalidPath(itemPath)
            }
            val relativePath = relativeGitHubPath(basePath, itemPath)
                ?: return GitHubSkillImportError.InvalidPath(itemPath)
            when (type) {
                "dir" -> {
                    if (depth + 1 > maxDepth) return GitHubSkillImportError.TooDeep(maxDepth)
                    listDirectory(
                        info = info,
                        dirPath = itemPath,
                        depth = depth + 1,
                        basePath = basePath,
                        files = files,
                        seenPaths = seenPaths,
                        visitedDirs = visitedDirs,
                    )?.let { return it }
                }

                "file" -> {
                    if (relativePath.isEmpty() || !isSafeGitHubRelativePath(relativePath)) {
                        return GitHubSkillImportError.InvalidPath(itemPath)
                    }
                    if (!seenPaths.add(relativePath)) {
                        return GitHubSkillImportError.DuplicateFile(relativePath)
                    }
                    if (files.size >= maxFiles) {
                        return GitHubSkillImportError.TooManyFiles(maxFiles)
                    }
                    val downloadUrl = item.stringValue("download_url")
                        ?.takeIf { it.isNotBlank() }
                        ?: return GitHubSkillImportError.ApiFailure(null, "missing download_url for $itemPath")
                    if (!isTrustedGitHubDownloadUrl(downloadUrl)) {
                        return GitHubSkillImportError.UntrustedDownloadUrl(relativePath)
                    }
                    files += RemoteFile(relativePath, downloadUrl)
                }
            }
        }
        return null
    }

    private fun buildContentsUrl(info: GitHubRepoInfo, dirPath: String): String {
        val base = "https://api.github.com/repos/${info.owner}/${info.repo}/contents/".toHttpUrlOrNull()
            ?: return "https://api.github.com/repos/${info.owner}/${info.repo}/contents/"
        val builder = base.newBuilder()
        dirPath.split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        return builder.addQueryParameter("ref", info.branch).build().toString()
    }
}

private fun relativeGitHubPath(basePath: String, itemPath: String): String? {
    if (basePath.isEmpty()) return itemPath.takeIf { it.isNotEmpty() }
    if (itemPath == basePath) return ""
    val prefix = "$basePath/"
    if (!itemPath.startsWith(prefix)) return null
    return itemPath.removePrefix(prefix).takeIf { it.isNotEmpty() }
}

private fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull
