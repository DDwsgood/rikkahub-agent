package me.rerere.locallm

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

private const val TAG = "ModelInstall"
private const val MAX_FILE_NAME_LENGTH = 200

/**
 * Downloads a local-LLM model file from a URL into app-private storage.
 *
 * Resume-aware: a leftover `.partial` from a prior interrupted attempt triggers a
 * `Range: bytes=<existing-size>-` request (with `If-Range` when a strong validator was
 * saved alongside the partial), the server's 206 Partial Content response is appended in
 * place after its `Content-Range` start offset is verified, and progress emits start at
 * the resumed offset. Server-side fallbacks: 200 OK → silently overwrite from 0; 416 →
 * delete + signal restart-needed.
 *
 * Cancel-safe: a cancelled coroutine leaves no partial file or metadata (they are deleted
 * on cancellation). Atomic replacement preserves an existing installed model if moving
 * the new file fails.
 */
object ModelInstall {

    private const val LOCAL_MODELS_DIRNAME = "local-models"

    /**
     * Progress events emitted by [download]. Terminal events are [Done] and [Failed].
     */
    sealed class Progress {
        data class Started(val totalBytes: Long?) : Progress()
        data class Tick(val bytesRead: Long, val totalBytes: Long?) : Progress()
        data class Done(val file: File) : Progress()
        data class Failed(val cause: Throwable) : Progress()
    }

    private data class PartialMeta(
        val url: String,
        val etag: String?,
        val lastModified: String?,
    ) {
        val strongEtag: String? get() = etag?.takeIf { it.isNotBlank() && !it.startsWith("W/", ignoreCase = true) }
        fun ifRangeValue(): String? = strongEtag ?: lastModified?.takeIf { it.isNotBlank() }
    }

    internal data class ContentRange(
        val start: Long,
        val end: Long,
        val total: Long?,
    )

    /**
     * Normalise a HuggingFace URL so that both the viewer (blob) form and the direct
     * download (resolve) form work.
     */
    fun normalizeHuggingFaceUrl(url: String): String {
        if (!url.contains("huggingface.co")) return url
        return url.replace(Regex("/blob/([^/]+)/")) { m -> "/resolve/${m.groupValues[1]}/" }
    }

    fun isValidDownloadUrl(url: String): Boolean {
        if (url.isBlank()) return false
        return runCatching {
            val parsed = java.net.URI(url)
            parsed.scheme == "https" && parsed.host?.isNotBlank() == true
        }.getOrDefault(false)
    }

    fun runtimeForExtension(extension: String): LocalRuntime? = when (extension.lowercase()) {
        "litertlm" -> LocalRuntime.LiteRT
        "gguf" -> LocalRuntime.LlamaCpp
        else -> null
    }

    private fun percentDecodePathSegment(raw: String): String? {
        if (raw.isEmpty()) return raw
        return runCatching {
            // URLDecoder treats '+' as space (form encoding); in a URL path '+' is literal.
            URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrNull()
    }

    fun isValidSafeFileName(name: String): Boolean {
        if (name.isBlank() || name.length > MAX_FILE_NAME_LENGTH) return false
        if (name == "." || name == "..") return false
        for (ch in name) {
            if (ch == '/' || ch == '\\' || ch == '\u0000') return false
            if (ch.code < 0x20 || ch.code == 0x7f) return false
        }
        return true
    }

    /**
     * True when [first] and [second] refer to the same model file. Registry paths are
     * absolute, but symlinked app storage or benign `./` segments can produce equivalent
     * spellings; comparing canonical paths keeps delete/unload checks from missing the
     * currently loaded model.
     */
    fun isSameModelPath(first: String, second: String): Boolean {
        if (first == second) return true
        val a = runCatching { File(first).canonicalPath }.getOrElse { File(first).absolutePath }
        val b = runCatching { File(second).canonicalPath }.getOrElse { File(second).absolutePath }
        return a == b
    }

    fun extractFileNameFromUrl(url: String): String {
        val withoutFragment = url.substringBefore('#')
        val withoutQuery = withoutFragment.substringBefore('?')
        val raw = withoutQuery.substringAfterLast('/')
        val decoded = percentDecodePathSegment(raw) ?: return ""
        return if (isValidSafeFileName(decoded)) decoded else ""
    }

    fun targetFile(baseDir: File, runtime: LocalRuntime, fileName: String): File {
        require(isValidSafeFileName(fileName)) { "Invalid model file name" }
        val sub = when (runtime) {
            LocalRuntime.LiteRT -> "litert"
            LocalRuntime.LlamaCpp -> "llamacpp"
        }
        val runtimeDir = File(baseDir, sub)
        val target = File(runtimeDir, fileName)
        val baseCanonical = runCatching { runtimeDir.canonicalPath }.getOrElse { runtimeDir.absolutePath }
        val targetCanonical = runCatching { target.canonicalPath }.getOrElse { target.absolutePath }
        require(targetCanonical.startsWith(baseCanonical + File.separator)) {
            "Invalid model file path"
        }
        return target
    }

    fun localModelsDir(context: Context): File =
        File(context.filesDir, LOCAL_MODELS_DIRNAME).apply { mkdirs() }

    /**
     * Returns true if the first [count] bytes of [buf] look like an HTML document.
     * Used to abort downloads that succeeded HTTP-wise but returned an error page.
     */
    fun looksLikeHtml(buf: ByteArray, count: Int): Boolean {
        val sample = String(buf, 0, count.coerceAtMost(256), Charsets.UTF_8)
            .trimStart()
            .lowercase()
        return sample.startsWith("<!doctype") ||
            sample.startsWith("<html") ||
            sample.startsWith("<head") ||
            sample.startsWith("<body") ||
            sample.startsWith("<?xml")
    }

    /**
     * Returns true if [firstBytes] looks like a valid file of the type implied by
     * [extension]. Used as a post-download integrity check to refuse files that
     * downloaded successfully but whose contents are wrong.
     */
    fun isValidMagicForExtension(extension: String, firstBytes: ByteArray): Boolean {
        if (firstBytes.size < 4) return false
        return when (extension.lowercase()) {
            "litertlm", "tflite", "task" -> {
                val isLitertlm = firstBytes.size >= 8 &&
                    firstBytes[0] == 0x4c.toByte() && firstBytes[1] == 0x49.toByte() &&
                    firstBytes[2] == 0x54.toByte() && firstBytes[3] == 0x45.toByte() &&
                    firstBytes[4] == 0x52.toByte() && firstBytes[5] == 0x54.toByte() &&
                    firstBytes[6] == 0x4c.toByte() && firstBytes[7] == 0x4d.toByte()
                val isTflite = firstBytes.size >= 8 &&
                    firstBytes[4] == 0x54.toByte() && firstBytes[5] == 0x46.toByte() &&
                    firstBytes[6] == 0x4c.toByte() && firstBytes[7] == 0x33.toByte()
                isLitertlm || isTflite
            }
            "gguf" -> {
                firstBytes[0] == 0x47.toByte() && firstBytes[1] == 0x47.toByte() &&
                    firstBytes[2] == 0x55.toByte() && firstBytes[3] == 0x46.toByte()
            }
            else -> {
                !looksLikeHtml(firstBytes, firstBytes.size) && firstBytes.any { it != 0x00.toByte() }
            }
        }
    }

    private fun metaFileFor(partial: File): File = File(partial.absolutePath + ".meta")

    private fun readMeta(file: File): PartialMeta? {
        if (!file.exists()) return null
        val map = runCatching {
            file.readLines().mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1)
            }.toMap()
        }.getOrDefault(emptyMap())
        val url = map["url"] ?: return null
        return PartialMeta(
            url = url,
            etag = map["etag"]?.takeIf { it.isNotBlank() },
            lastModified = map["lastModified"]?.takeIf { it.isNotBlank() },
        )
    }

    private fun writeMeta(file: File, meta: PartialMeta) {
        runCatching {
            file.writeText(buildString {
                append("url=").append(meta.url.replace("\n", "")).append('\n')
                meta.etag?.let { append("etag=").append(it.replace("\n", "")).append('\n') }
                meta.lastModified?.let { append("lastModified=").append(it.replace("\n", "")).append('\n') }
            })
        }.onFailure { Log.w(TAG, "Failed to persist partial metadata", it) }
    }

    private fun deletePartialFiles(partial: File) {
        runCatching { partial.delete() }
        runCatching { metaFileFor(partial).delete() }
    }

    /**
     * Removes leftover `.partial` and `.partial.meta` download artifacts for [target]
     * without touching the installed model itself (if any). Used by model deletion so a
     * previously interrupted download cannot leave orphaned sidecar files behind.
     */
    fun deletePartialDownloadFiles(target: File) {
        deletePartialFiles(File(target.absolutePath + ".partial"))
    }

    internal fun parseContentRange(header: String?): ContentRange? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
            .matchEntire(header.trim()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalRaw = match.groupValues[3]
        val total = if (totalRaw == "*") null else totalRaw.toLongOrNull() ?: return null
        if (end < start || end == Long.MAX_VALUE) return null
        if (total != null && end >= total) return null
        return ContentRange(start, end, total)
    }

    /**
     * Download [url] into [target], emitting progress as it goes. Atomic rename to
     * [target] only on success after a magic-byte integrity check.
     */
    fun download(
        client: OkHttpClient,
        url: String,
        target: File,
    ): Flow<Progress> = flow {
        target.parentFile?.mkdirs()
        val partial = File(target.absolutePath + ".partial")
        val metaFile = metaFileFor(partial)
        val normalized = normalizeHuggingFaceUrl(url)

        var resumeFrom = if (partial.exists() && partial.length() > 0) partial.length() else 0L
        var partialMeta = if (resumeFrom > 0) readMeta(metaFile) else null
        if (resumeFrom > 0 && partialMeta == null) {
            // Legacy partial with no validator: resume is still guarded by the
            // Content-Range start offset check below.
            partialMeta = PartialMeta(normalized, null, null)
        }
        if (resumeFrom > 0 && partialMeta?.url != normalized) {
            Log.w(TAG, "Stale partial belongs to a different URL; restarting download")
            deletePartialFiles(partial)
            resumeFrom = 0L
            partialMeta = null
        }

        val requestBuilder = Request.Builder().url(normalized)
        if (resumeFrom > 0) {
            requestBuilder.header("Range", "bytes=$resumeFrom-")
            partialMeta?.ifRangeValue()?.let { requestBuilder.header("If-Range", it) }
        }
        val request = requestBuilder.build()
        val targetExistedBefore = target.exists()
        var publishedTarget = false

        try {
            client.newCall(request).execute().use { response ->
                if (response.code == 416 && resumeFrom > 0) {
                    Log.w(TAG, "Server returned 416 (Range Not Satisfiable) — partial=$resumeFrom; restarting from 0")
                    deletePartialFiles(partial)
                    emit(Progress.Failed(IllegalStateException(
                        "Existing partial file no longer matches server. Tap Install again to restart."
                    )))
                    return@flow
                }
                if (!response.isSuccessful) {
                    Log.w(TAG, "Download failed: HTTP ${response.code} for $normalized")
                    emit(Progress.Failed(IllegalStateException("HTTP ${response.code}")))
                    return@flow
                }

                val contentType = response.header("Content-Type").orEmpty()
                if (contentType.startsWith("text/html") || contentType.startsWith("application/xhtml")) {
                    Log.w(TAG, "Download rejected: HTML content-type '$contentType' for $normalized")
                    deletePartialFiles(partial)
                    emit(Progress.Failed(IllegalStateException(
                        "Server returned an HTML page, not a model file. " +
                            "Use a /resolve/ URL — for HuggingFace, /blob/ paths auto-rewrite to /resolve/."
                    )))
                    return@flow
                }

                val responseEtag = response.header("ETag")
                val responseLastModified = response.header("Last-Modified")
                val isResume = response.code == 206 && resumeFrom > 0
                val total: Long?
                val rangeEndExclusive: Long?
                if (isResume) {
                    val contentRange = parseContentRange(response.header("Content-Range"))
                    if (contentRange == null || contentRange.start != resumeFrom) {
                        Log.w(
                            TAG,
                            "206 Content-Range mismatch for $normalized: expected start=$resumeFrom " +
                                "got=${response.header("Content-Range")}",
                        )
                        deletePartialFiles(partial)
                        emit(Progress.Failed(IllegalStateException(
                            "Server returned an unexpected partial range. Tap Install again to restart."
                        )))
                        return@flow
                    }
                    // A server may return 206 despite an If-Range mismatch. Do not splice
                    // a new representation onto bytes from the previous model.
                    val strongEtag = partialMeta?.strongEtag
                    if (strongEtag != null && responseEtag != null && strongEtag != responseEtag) {
                        deletePartialFiles(partial)
                        emit(Progress.Failed(IllegalStateException(
                            "The model changed during download. Tap Install again to restart."
                        )))
                        return@flow
                    }
                    rangeEndExclusive = contentRange.end + 1
                    total = contentRange.total
                } else {
                    if (response.code == 206) {
                        // 206 without a matching resume request cannot be appended safely.
                        deletePartialFiles(partial)
                        emit(Progress.Failed(IllegalStateException(
                            "Server returned partial content for a fresh download. Tap Install again."
                        )))
                        return@flow
                    }
                    rangeEndExclusive = null
                    total = response.header("Content-Length")?.toLongOrNull()
                }
                emit(Progress.Started(total))

                val effectiveResumeFrom = if (isResume) resumeFrom else 0L
                if (effectiveResumeFrom > 0) {
                    emit(Progress.Tick(effectiveResumeFrom, total))
                    // Keep/update the validator sidecar for the next resume attempt.
                    val updatedMeta = PartialMeta(
                        url = normalized,
                        etag = responseEtag ?: partialMeta?.etag,
                        lastModified = responseLastModified ?: partialMeta?.lastModified,
                    )
                    writeMeta(metaFile, updatedMeta)
                } else {
                    if (resumeFrom > 0) {
                        Log.w(TAG, "Server returned 200 (Range not honoured); restarting partial from 0")
                    }
                    // Fresh/replaced representation: clear stale partial + metadata.
                    deletePartialFiles(partial)
                    writeMeta(metaFile, PartialMeta(normalized, responseEtag, responseLastModified))
                }

                val body = response.body
                var sniffed = isResume
                var bailed = false
                var rangeExceeded = false
                val out = if (isResume) {
                    java.io.FileOutputStream(partial, /* append = */ true)
                } else {
                    partial.outputStream()
                }
                var totalRead = effectiveResumeFrom
                val ioFailure: Throwable? = try {
                    out.use { sink ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                if (rangeEndExclusive != null && n > rangeEndExclusive - totalRead) {
                                    rangeExceeded = true
                                    break
                                }
                                if (!sniffed) {
                                    sniffed = true
                                    if (looksLikeHtml(buf, n)) {
                                        bailed = true
                                        break
                                    }
                                }
                                sink.write(buf, 0, n)
                                totalRead += n
                                emit(Progress.Tick(totalRead, total))
                                currentCoroutineContext().ensureActive()
                            }
                        }
                    }
                    null
                } catch (e: java.io.IOException) {
                    e
                }
                if (rangeExceeded) {
                    deletePartialFiles(partial)
                    emit(Progress.Failed(java.io.IOException(
                        "Server sent more bytes than its Content-Range permits. Tap Install again to restart."
                    )))
                    return@flow
                }
                if (ioFailure != null) {
                    Log.w(TAG, "Download read interrupted: ${ioFailure::class.simpleName}: ${ioFailure.message}")
                    emit(Progress.Failed(java.io.IOException(
                        "Download interrupted (${ioFailure::class.simpleName}: ${ioFailure.message}). " +
                            "Tap Install again to resume from where it stopped.",
                        ioFailure,
                    )))
                    return@flow
                }

                if (bailed) {
                    deletePartialFiles(partial)
                    Log.w(TAG, "Download aborted: HTML magic bytes detected in response body for $normalized")
                    emit(Progress.Failed(IllegalStateException(
                        "Server returned an HTML page (magic-byte check failed). Check the URL."
                    )))
                    return@flow
                }

                val expectedBytes = total ?: rangeEndExclusive
                if (expectedBytes != null && totalRead != expectedBytes) {
                    Log.w(TAG, "Download size mismatch: got $totalRead of $expectedBytes bytes for $normalized")
                    emit(Progress.Failed(java.io.IOException(
                        "Download incomplete: received $totalRead of $expectedBytes bytes. " +
                            "Tap Install again to resume from where it stopped."
                    )))
                    return@flow
                }
                if (!partial.exists() || partial.length() <= 0L) {
                    deletePartialFiles(partial)
                    emit(Progress.Failed(IllegalStateException("Downloaded file is empty.")))
                    return@flow
                }

                // Post-download magic-byte validation (0-byte files are rejected here too).
                val ext = target.name.substringAfterLast('.', "").lowercase()
                val firstBytes = ByteArray(16)
                val bytesRead = partial.inputStream().use { it.read(firstBytes) }
                if (bytesRead <= 0 || !isValidMagicForExtension(ext, firstBytes.copyOf(bytesRead))) {
                    val hexDump = firstBytes.take(8).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
                    Log.w(TAG, "Magic-byte check failed for .$ext — first bytes: $hexDump ($normalized)")
                    deletePartialFiles(partial)
                    emit(Progress.Failed(IllegalStateException(
                        "Downloaded file does not have the expected magic bytes for .$ext " +
                            "(starts with: $hexDump). " +
                            "The server may have served the wrong content, or the download was corrupted."
                    )))
                    return@flow
                }

                currentCoroutineContext().ensureActive()
                if (!movePartialIntoPlace(partial, target)) {
                    Log.e(TAG, "Rename failed: ${partial.absolutePath} -> ${target.absolutePath}")
                    deletePartialFiles(partial)
                    emit(Progress.Failed(IllegalStateException(
                        "Failed to move downloaded file to its final location: ${target.absolutePath}. " +
                            "Check available storage and permissions."
                    )))
                    return@flow
                }
                publishedTarget = true
                runCatching { metaFile.delete() }
                Log.i(TAG, "Download complete: ${target.absolutePath}")
                emit(Progress.Done(target))
            }
        } catch (c: CancellationException) {
            deletePartialFiles(partial)
            if (publishedTarget && !targetExistedBefore && target.exists()) {
                runCatching { target.delete() }
            }
            throw c
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Download request failed: ${e::class.simpleName}: ${e.message}")
            emit(Progress.Failed(java.io.IOException(
                "Download failed (${e::class.simpleName}: ${e.message}). Tap Install again to retry.",
                e,
            )))
        } catch (e: Exception) {
            // Keep the Flow contract: only cancellation escapes; every other request or
            // local I/O failure becomes a terminal Failed event for the caller's UI.
            Log.w(TAG, "Download request failed: ${e::class.simpleName}: ${e.message}")
            emit(Progress.Failed(e))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Copies [input] into [target], emitting the same [Progress] events as [download].
     */
    fun copyFromStream(
        input: InputStream,
        target: File,
        totalBytes: Long?,
        expectedExtension: String,
    ): Flow<Progress> = flow {
        target.parentFile?.mkdirs()
        val partial = File(target.absolutePath + ".partial")
        emit(Progress.Started(totalBytes))

        var invalidMagic = false
        val ioFailure: Throwable? = try {
            input.use { source ->
                partial.outputStream().use { sink ->
                    val buf = ByteArray(64 * 1024)
                    val sniffBuf = ByteArray(8)
                    var sniffLen = 0
                    var sniffed = false
                    var totalRead = 0L
                    while (true) {
                        val n = source.read(buf)
                        if (n <= 0) {
                            if (!sniffed) {
                                sniffed = true
                                if (!isValidMagicForExtension(expectedExtension, sniffBuf.copyOf(sniffLen))) {
                                    invalidMagic = true
                                }
                            }
                            break
                        }
                        sink.write(buf, 0, n)
                        totalRead += n
                        emit(Progress.Tick(totalRead, totalBytes))
                        if (!sniffed) {
                            val need = (sniffBuf.size - sniffLen).coerceAtMost(n)
                            System.arraycopy(buf, 0, sniffBuf, sniffLen, need)
                            sniffLen += need
                            if (sniffLen >= sniffBuf.size) {
                                sniffed = true
                                if (!isValidMagicForExtension(expectedExtension, sniffBuf)) {
                                    invalidMagic = true
                                    break
                                }
                            }
                        }
                    }
                    if (!invalidMagic && totalBytes != null && totalBytes >= 0 && totalRead != totalBytes) {
                        throw java.io.IOException("Import incomplete: received $totalRead of $totalBytes bytes")
                    }
                }
            }
            null
        } catch (e: java.io.IOException) {
            e
        } catch (c: CancellationException) {
            deletePartialFiles(partial)
            throw c
        }

        if (invalidMagic) {
            Log.w(TAG, "Import rejected: first bytes are not a valid .$expectedExtension file")
            deletePartialFiles(partial)
            emit(Progress.Failed(IllegalArgumentException(
                "Selected file does not look like a valid .$expectedExtension model " +
                    "(unexpected magic bytes)."
            )))
            return@flow
        }
        if (ioFailure != null) {
            Log.w(TAG, "Import read interrupted: ${ioFailure::class.simpleName}: ${ioFailure.message}")
            deletePartialFiles(partial)
            emit(Progress.Failed(java.io.IOException(
                "Import interrupted (${ioFailure::class.simpleName}: ${ioFailure.message}).",
                ioFailure,
            )))
            return@flow
        }

        currentCoroutineContext().ensureActive()
        if (!movePartialIntoPlace(partial, target)) {
            Log.e(TAG, "Rename failed: ${partial.absolutePath} -> ${target.absolutePath}")
            deletePartialFiles(partial)
            emit(Progress.Failed(IllegalStateException(
                "Failed to move the imported file to its final location: ${target.absolutePath}."
            )))
            return@flow
        }
        Log.i(TAG, "Import complete: ${target.absolutePath}")
        emit(Progress.Done(target))
    }.flowOn(Dispatchers.IO)

    /**
     * Moves [partial] to [target], keeping any previous installed model intact if the move
     * fails. Prefers an atomic same-directory replace; falls back to a backup-and-rename
     * dance on filesystems that reject ATOMIC_MOVE.
     */
    private fun movePartialIntoPlace(partial: File, target: File): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        return try {
            Files.move(
                partial.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            replaceWithBackup(partial, target)
        } catch (_: Exception) {
            replaceWithBackup(partial, target)
        }
    }

    private fun replaceWithBackup(partial: File, target: File): Boolean {
        val parent = target.parentFile ?: return false
        val hadTarget = target.exists()
        val backup = File(parent, ".${target.name}.old-${UUID.randomUUID()}")
        if (hadTarget) {
            val backedUp = runCatching {
                Files.move(
                    target.toPath(),
                    backup.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                )
                true
            }.recoverCatching {
                target.renameTo(backup)
            }.getOrDefault(false)
            if (!backedUp) return false
        }
        val moved = runCatching {
            Files.move(partial.toPath(), target.toPath())
            true
        }.recoverCatching {
            partial.renameTo(target)
        }.getOrDefault(false)
        if (!moved) {
            if (hadTarget && !target.exists()) {
                runCatching {
                    Files.move(backup.toPath(), target.toPath())
                }.recoverCatching { backup.renameTo(target) }
            }
            return false
        }
        if (hadTarget) runCatching { backup.delete() }
        return true
    }
}
