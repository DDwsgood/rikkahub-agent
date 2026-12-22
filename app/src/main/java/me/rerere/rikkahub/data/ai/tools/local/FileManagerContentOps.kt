package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64 as JBase64
import java.util.Locale
import java.util.UUID

/**
 * Phase 25 — content:// branches for the file-manager tools. Routed in from
 * [FileManagerTool.kt] when a path argument starts with `content://`. Each function
 * mirrors the file:// behaviour of its tool but operates on SAF-granted DocumentsProvider
 * trees / single-document URIs via [ContentUriResolver].
 *
 * Security: [ContentUriSafetyGuard] does structural validation; the OS-level SAF grant is
 * the access gate. An ungranted URI surfaces a clean `directory_not_granted` envelope.
 */

private const val CONTENT_DEFAULT_READ = 65536
private const val CONTENT_MAX_READ = 1048576
private const val CONTENT_LIST_VISIT_CAP = 10_000
private const val CONTENT_TRAVERSAL_DEPTH = 32

private fun guardOrNull(raw: String): List<UIMessagePart>? {
    ContentUriSafetyGuard.check(raw)?.let { v ->
        return fmTextPart(fmErrEnvelope(v.code, v.detail))
    }
    return null
}

// ---------- list_files ----------

internal fun listFilesContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    // MediaStore URIs aren't tree-listable.
    if (raw.startsWith("content://media/")) {
        return fmTextPart(buildJsonObject {
            put("error", "listing_not_supported")
            put("detail", "MediaStore URIs are read-only via openInputStream; use a granted Pictures/DCIM tree to list")
        }.toString())
    }
    val doc = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    if (!doc.isDirectory) {
        return fmTextPart(fmErrEnvelope("not_a_directory", "content URI is not a directory: $raw"))
    }
    val pattern = obj["pattern"]?.jsonPrimitive?.contentOrNull
    val patternRegex = pattern?.let { globToRegex(it) }
    val recursive = obj["recursive"]?.jsonPrimitive?.booleanOrNull ?: false
    val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(1, 500)
    val collected = mutableListOf<DocumentFile>()
    var truncated = false
    var visited = 0
    val visitedDirs = mutableSetOf<String>()
    fun collect(d: DocumentFile, depth: Int, relativePrefix: String) {
        if (truncated) return
        if (depth > CONTENT_TRAVERSAL_DEPTH) { truncated = true; return }
        if (!visitedDirs.add(d.uri.toString())) return
        for (f in d.listFiles()) {
            if (collected.size >= limit || visited >= CONTENT_LIST_VISIT_CAP) {
                truncated = true
                return
            }
            visited++
            val name = f.name ?: ""
            val rel = if (relativePrefix.isEmpty()) name else "$relativePrefix/$name"
            val matches = patternRegex == null ||
                patternRegex.matches(name) ||
                (rel != name && patternRegex.matches(rel))
            if (matches) collected.add(f)
            if (recursive && f.isDirectory) {
                collect(f, depth + 1, rel)
                if (truncated) return
            }
        }
    }
    collect(doc, 0, "")
    return fmTextPart(buildJsonObject {
        put("files", buildJsonArray { collected.forEach { add(documentEntryJson(it)) } })
        put("truncated", truncated)
    }.toString())
}

// ---------- read_file ----------

internal fun readFileContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val maxBytes = (obj["max_bytes"]?.jsonPrimitive?.intOrNull ?: CONTENT_DEFAULT_READ)
        .coerceIn(1, CONTENT_MAX_READ)
    var overflow = false
    val bytes = try {
        val stream = ContentUriResolver.openInput(context, raw)
            ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
        stream.use { s ->
            val b = readUpTo(s, maxBytes)
            // Probe one byte past the budget so `truncated` is honest even when the
            // provider reports no SIZE column (totalSize falls back to bytes.size).
            if (b.size == maxBytes) overflow = s.read() >= 0
            b
        }
    } catch (_: SecurityException) {
        return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    } catch (e: Throwable) {
        return fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
    }
    // total size for the truncation flag
    val totalSize = ContentUriResolver.resolve(context, raw)?.length() ?: bytes.size.toLong()
    val truncated = totalSize > maxBytes || overflow
    val sample = bytes.take(minOf(512, bytes.size))
    val nonPrintable = countNonPrintable(sample)
    val isBinary = sample.isNotEmpty() && (nonPrintable.toDouble() / sample.size) > 0.15
    return if (isBinary) {
        fmTextPart(buildJsonObject {
            put("content_base64", JBase64.getEncoder().encodeToString(bytes))
            put("binary", true)
            put("bytes_read", bytes.size)
            put("truncated", truncated)
        }.toString())
    } else {
        fmTextPart(buildJsonObject {
            put("content", String(bytes, Charsets.UTF_8))
            put("truncated", truncated)
            put("bytes_read", bytes.size)
            put("encoding", "UTF-8")
        }.toString())
    }
}

// ---------- write_binary_file ----------

internal fun contentWriteFailureEnvelope(
    raw: String,
    failure: CopyWriteOutcome.Failure,
): List<UIMessagePart> = when (failure.code) {
    "directory_not_granted" -> fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    "destination_exists" -> fmTextPart(
        fmErrEnvelope("file_exists", "File already exists. Pass overwrite=true to replace it."),
    )
    else -> fmTextPart(fmErrEnvelope(failure.code, failure.detail))
}

internal fun writeBinaryFileContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val overwrite = obj["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
    val b64 = obj["base64_content"]?.jsonPrimitive?.contentOrNull
        ?: return fmTextPart(fmErrEnvelope("missing_content", "base64_content is required"))
    val bytes = when (val decoded = decodeBase64Bounded(b64)) {
        is Base64DecodeOutcome.Success -> decoded.bytes
        is Base64DecodeOutcome.Failure -> return fmTextPart(fmErrEnvelope(decoded.code, decoded.detail))
    }
    return try {
        when (val outcome = writeBytesToContentUri(context, raw, bytes, overwrite)) {
            is CopyWriteOutcome.Success -> fmTextPart(buildJsonObject {
                put("success", true)
                put("path", raw)
                put("bytes_written", outcome.bytesCopied)
            }.toString())
            is CopyWriteOutcome.Failure -> contentWriteFailureEnvelope(raw, outcome)
        }
    } catch (_: SecurityException) {
        fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    } catch (e: Throwable) {
        fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error writing content URI"))
    }
}

// ---------- delete_file ----------

internal fun deleteFileContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val doc = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    val recursive = obj["recursive"]?.jsonPrimitive?.booleanOrNull ?: false
    if (doc.isDirectory && doc.listFiles().isNotEmpty() && !recursive) {
        return fmTextPart(fmErrEnvelope("not_empty", "Directory is not empty. Pass recursive=true."))
    }
    var deletedCount = 0
    var failure: Throwable? = null
    fun deleteRecursive(node: DocumentFile): Boolean {
        if (node.isDirectory) {
            for (child in node.listFiles()) {
                if (!deleteRecursive(child)) return false
            }
        }
        val deleted = try {
            node.delete()
        } catch (e: Throwable) {
            failure = e
            false
        }
        if (!deleted) return false
        deletedCount++
        return true
    }
    if (!deleteRecursive(doc)) {
        val code = if (deletedCount > 0) "partial_delete" else "delete_failed"
        val detail = failure?.message ?: "DocumentsProvider refused the delete"
        return fmTextPart(buildJsonObject {
            put("error", code)
            put("detail", detail)
            if (deletedCount > 0) put("deleted_count", deletedCount)
        }.toString())
    }
    return fmTextPart(buildJsonObject {
        put("success", true)
        put("path", raw)
        put("deleted_count", deletedCount)
    }.toString())
}

// ---------- create_directory ----------

internal fun createDirectoryContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val name = obj["name"]?.jsonPrimitive?.contentOrNull
        ?: return fmTextPart(fmErrEnvelope(
            "missing_name",
            "For a content:// parent tree, pass the new directory name in the 'name' argument.",
        ))
    val parent = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    if (!parent.isDirectory) {
        return fmTextPart(fmErrEnvelope("not_a_directory", "content URI parent is not a directory."))
    }
    val existing = parent.findFile(name)
    if (existing != null && existing.isDirectory) {
        return fmTextPart(buildJsonObject {
            put("success", true)
            put("path", existing.uri.toString())
            put("created", false)
        }.toString())
    }
    val created = parent.createDirectory(name)
        ?: return fmTextPart(fmErrEnvelope("create_failed", "DocumentsProvider refused createDirectory"))
    return fmTextPart(buildJsonObject {
        put("success", true)
        put("path", created.uri.toString())
        put("created", true)
    }.toString())
}

// ---------- file_info ----------

internal fun fileInfoContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val doc = ContentUriResolver.resolve(context, raw)
    if (doc == null || !doc.exists()) {
        return fmTextPart(buildJsonObject {
            put("path", raw)
            put("exists", false)
        }.toString())
    }
    val includeHash = obj["include_hash"]?.jsonPrimitive?.booleanOrNull ?: false
    return fmTextPart(buildJsonObject {
        put("path", doc.uri.toString())
        put("exists", true)
        put("size_bytes", if (doc.isDirectory) 0L else doc.length())
        put("modified_at_ms", doc.lastModified())
        put("is_directory", doc.isDirectory)
        doc.type?.let { put("mime", it) }
        put("is_content_uri", true)
        if (includeHash && !doc.isDirectory) {
            try {
                put("sha256", sha256ContentUriLimited(context, raw))
            } catch (e: Exception) {
                put("sha256_error", (e.message ?: e.javaClass.simpleName).take(300))
            }
        }
    }.toString())
}

private fun sha256ContentUriLimited(context: Context, raw: String): String {
    val stream = ContentUriResolver.openInput(context, raw)
        ?: throw IOException("Unable to open content URI")
    stream.use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= MAX_HASH_BYTES) {
                "File is too large to hash: more than $MAX_HASH_BYTES bytes"
            }
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

// ---------- find_files ----------

private const val CONTENT_FIND_VISIT_CAP = 10_000

internal fun findFilesContent(context: Context, raw: String, obj: JsonObject): List<UIMessagePart> {
    guardOrNull(raw)?.let { return it }
    val root = ContentUriResolver.resolve(context, raw)
        ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(raw))
    if (!root.isDirectory) {
        return fmTextPart(fmErrEnvelope("not_a_directory", "content URI root is not a directory."))
    }
    val query = obj["query"]?.jsonPrimitive?.contentOrNull
        ?: return fmTextPart(fmErrEnvelope("missing_query", "query is required"))
    val recursive = obj["recursive"]?.jsonPrimitive?.booleanOrNull ?: true
    val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(1, 500)
    val isGlob = query.contains('*') || query.contains('?')
    val patternRegex = if (isGlob) globToRegex(query) else null
    val collected = mutableListOf<DocumentFile>()
    var visited = 0
    var truncated = false
    val visitedDirs = mutableSetOf<String>()
    fun walk(d: DocumentFile, depth: Int) {
        if (truncated) return
        if (depth > CONTENT_TRAVERSAL_DEPTH) { truncated = true; return }
        if (!visitedDirs.add(d.uri.toString())) return
        for (f in d.listFiles()) {
            if (visited >= CONTENT_FIND_VISIT_CAP || collected.size >= limit) {
                truncated = true; return
            }
            visited++
            val name = f.name ?: ""
            val matches = if (patternRegex != null) patternRegex.matches(name)
                          else name.contains(query, ignoreCase = true)
            if (matches) collected.add(f)
            if (recursive && f.isDirectory) {
                walk(f, depth + 1)
                if (truncated) return
            }
        }
    }
    walk(root, 0)
    return fmTextPart(buildJsonObject {
        put("files", buildJsonArray { collected.forEach { add(documentEntryJson(it)) } })
        put("truncated", truncated)
    }.toString())
}

// ---------- move / copy (mixed file:// + content://) ----------

internal sealed interface CopyWriteOutcome {
    data class Success(val bytesCopied: Long) : CopyWriteOutcome
    data class Failure(val code: String, val detail: String) : CopyWriteOutcome
}

internal interface ContentWriteTarget {
    val existedBefore: Boolean
    val isDirectory: Boolean
    fun openInput(): InputStream?
    fun openOutput(): OutputStream?
    fun delete(): Boolean
}

private fun copyStream(input: InputStream, output: OutputStream): Long {
    val buf = ByteArray(8192)
    var total = 0L
    while (true) {
        val read = input.read(buf)
        if (read < 0) break
        if (read == 0) continue
        output.write(buf, 0, read)
        total += read
    }
    output.flush()
    return total
}

/**
 * Normalizes a `content://` URI for same-target comparisons: scheme/authority are
 * case-insensitive and percent-encoded path/query characters are decoded. Pure JVM-safe.
 */
internal fun normalizeContentUriForComparison(raw: String): String? {
    if (!raw.startsWith("content://", ignoreCase = true)) return null
    val afterScheme = raw.substring("content://".length)
    val slash = afterScheme.indexOf('/')
    if (slash <= 0) return null
    val authority = afterScheme.substring(0, slash).lowercase(Locale.US)
    val pathAndMore = afterScheme.substring(slash).substringBefore('#')
    val decoded = runCatching {
        URLDecoder.decode(pathAndMore.replace("+", "%2B"), Charsets.UTF_8.name())
    }.getOrDefault(pathAndMore)
    return "content://$authority$decoded"
}

internal fun isSameContentTarget(rawSrc: String, rawDst: String): Boolean {
    val a = normalizeContentUriForComparison(rawSrc) ?: return false
    val b = normalizeContentUriForComparison(rawDst) ?: return false
    return a == b
}

/**
 * Streams [input] into a temp sibling of [target], then swaps it into place with a backup
 * of any previous target. Any failure deletes the staged temp and restores the old target.
 */
internal fun copyStreamToFileReplacing(
    input: InputStream,
    target: File,
    overwrite: Boolean,
): CopyWriteOutcome {
    val parent = target.parentFile
        ?: return CopyWriteOutcome.Failure("io_error", "Destination has no parent directory")
    if (!parent.mkdirs() && !parent.isDirectory) {
        return CopyWriteOutcome.Failure("io_error", "Failed to create destination directory")
    }
    val targetPath = target.toPath()
    fun targetFailure(): CopyWriteOutcome.Failure? {
        if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(targetPath)) {
            return CopyWriteOutcome.Failure("path_blocked", "Refusing to write through symbolic link: $target")
        }
        if (Files.isDirectory(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            return CopyWriteOutcome.Failure("is_directory", "Destination is a directory: $target")
        }
        if (!overwrite) {
            return CopyWriteOutcome.Failure("destination_exists", "Destination exists. Pass overwrite=true.")
        }
        return null
    }
    targetFailure()?.let { return it }

    var staging: File? = null
    var backup: File? = null
    var backupMoved = false
    try {
        staging = File.createTempFile(".${target.name}.rkcp-", ".tmp", parent)
        val bytesCopied = try {
            staging.outputStream().use { out -> copyStream(input, out) }
        } catch (e: Exception) {
            return CopyWriteOutcome.Failure("io_error", e.message ?: "stream copy failed")
        }
        if (Files.size(staging.toPath()) != bytesCopied) {
            return CopyWriteOutcome.Failure("io_error", "Staged copy size verification failed")
        }
        // Re-check after staging; the destination must still be safe to replace.
        targetFailure()?.let { return it }
        if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            backup = File(parent, ".${target.name}.rkcp-old-${UUID.randomUUID()}")
            Files.move(targetPath, backup.toPath())
            backupMoved = true
        }
        try {
            try {
                Files.move(staging.toPath(), targetPath, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging.toPath(), targetPath)
            }
        } catch (e: Exception) {
            restoreFileBackupIfNeeded(backupMoved, backup, targetPath)
            return CopyWriteOutcome.Failure("io_error", e.message ?: "io_error")
        }
        val targetSize = runCatching { Files.size(targetPath) }.getOrNull()
        if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) || targetSize != bytesCopied) {
            runCatching { Files.deleteIfExists(targetPath) }
            restoreFileBackupIfNeeded(backupMoved, backup, targetPath)
            return CopyWriteOutcome.Failure("io_error", "Destination size verification failed")
        }
        if (backupMoved && backup != null) {
            val backupToDelete = backup
            runCatching { Files.deleteIfExists(backupToDelete.toPath()) }
        }
        return CopyWriteOutcome.Success(bytesCopied)
    } catch (e: SecurityException) {
        restoreFileBackupIfNeeded(backupMoved, backup, targetPath)
        return CopyWriteOutcome.Failure("permission_denied", e.message ?: "Permission denied")
    } catch (e: IOException) {
        restoreFileBackupIfNeeded(backupMoved, backup, targetPath)
        return CopyWriteOutcome.Failure("io_error", e.message ?: "io_error")
    } finally {
        staging?.let { runCatching { Files.deleteIfExists(it.toPath()) } }
    }
}

private fun restoreFileBackupIfNeeded(
    backupMoved: Boolean,
    backup: File?,
    targetPath: java.nio.file.Path,
) {
    if (!backupMoved || backup == null) return
    val backupPath = backup.toPath()
    if (Files.exists(backupPath, LinkOption.NOFOLLOW_LINKS) &&
        !Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
    ) {
        runCatching { Files.move(backupPath, targetPath) }
    }
}

/**
 * Writes [bytes] to a content target through [writeStreamToContentTarget] so overwrite
 * semantics, staging, backup/restore, and partial-target cleanup are identical to the
 * move/copy content path.
 */
internal fun writeBytesToContentTarget(
    target: ContentWriteTarget,
    bytes: ByteArray,
    overwrite: Boolean,
    tempDir: File,
): CopyWriteOutcome = writeStreamToContentTarget(
    input = ByteArrayInputStream(bytes),
    target = target,
    overwrite = overwrite,
    tempDir = tempDir,
)

/** Android entry point shared by `write_text_file` and `sdcard_write_binary_file`. */
internal fun writeBytesToContentUri(
    context: Context,
    raw: String,
    bytes: ByteArray,
    overwrite: Boolean,
): CopyWriteOutcome = writeBytesToContentTarget(
    target = AndroidContentWriteTarget(context, raw),
    bytes = bytes,
    overwrite = overwrite,
    tempDir = context.cacheDir,
)

/**
 * Writes [input] to a content target with a local backup of any existing destination.
 * On any failure the original destination is restored (or a newly created partial target
 * is deleted), and the source is only deleted by the caller after this returns Success.
 */
internal fun writeStreamToContentTarget(
    input: InputStream,
    target: ContentWriteTarget,
    overwrite: Boolean,
    tempDir: File,
): CopyWriteOutcome {
    if (target.isDirectory) {
        return CopyWriteOutcome.Failure("is_directory", "Destination is a directory.")
    }
    if (target.existedBefore && !overwrite) {
        return CopyWriteOutcome.Failure("destination_exists", "Destination exists. Pass overwrite=true.")
    }
    if (!tempDir.mkdirs() && !tempDir.isDirectory) {
        return CopyWriteOutcome.Failure("io_error", "Unable to create temporary directory")
    }
    var staging: File? = null
    var backup: File? = null
    try {
        staging = File.createTempFile("rk-content-stage-", ".tmp", tempDir)
        val bytesCopied = try {
            staging.outputStream().use { out -> copyStream(input, out) }
        } catch (e: Exception) {
            return CopyWriteOutcome.Failure("io_error", e.message ?: "stream copy failed")
        }
        if (staging.length() != bytesCopied) {
            return CopyWriteOutcome.Failure("io_error", "Staged copy size verification failed")
        }

        if (target.existedBefore) {
            backup = File.createTempFile("rk-content-backup-", ".tmp", tempDir)
            try {
                val oldInput = target.openInput()
                    ?: return CopyWriteOutcome.Failure("directory_not_granted", "Cannot read existing destination for backup")
                oldInput.use { inp ->
                    backup.outputStream().use { out -> copyStream(inp, out) }
                }
            } catch (e: SecurityException) {
                return CopyWriteOutcome.Failure("directory_not_granted", e.message ?: "Permission denied")
            } catch (e: Exception) {
                return CopyWriteOutcome.Failure("io_error", "Failed to back up existing destination: ${e.message ?: "IO error"}")
            }
        }

        val output = try {
            target.openOutput()
        } catch (e: SecurityException) {
            return CopyWriteOutcome.Failure("directory_not_granted", e.message ?: "Permission denied")
        } catch (e: Exception) {
            return CopyWriteOutcome.Failure("io_error", e.message ?: "Unable to open destination")
        }
        if (output == null) {
            return CopyWriteOutcome.Failure("directory_not_granted", "Unable to open destination output stream")
        }

        var writeFailure: Exception? = null
        try {
            output.use { out ->
                staging.inputStream().use { inp -> copyStream(inp, out) }
                out.flush()
            }
        } catch (e: SecurityException) {
            return CopyWriteOutcome.Failure("directory_not_granted", e.message ?: "Permission denied")
        } catch (e: Exception) {
            writeFailure = e
        }
        if (writeFailure != null) {
            val detail = writeFailure.message ?: "stream copy failed"
            if (target.existedBefore) {
                val restoreBackup = backup
                val restoreError = if (restoreBackup == null) {
                    "missing backup"
                } else {
                    try {
                        val restoreOut = target.openOutput()
                            ?: error("Unable to open destination output stream")
                        restoreOut.use { out ->
                            restoreBackup.inputStream().use { inp -> copyStream(inp, out) }
                        }
                        null
                    } catch (e: Exception) {
                        e.message ?: e.javaClass.simpleName
                    }
                }
                val message = if (restoreError == null) {
                    "$detail (previous destination restored)"
                } else {
                    "$detail (failed to restore previous destination: $restoreError)"
                }
                return CopyWriteOutcome.Failure("io_error", message)
            } else {
                runCatching { target.delete() }
                return CopyWriteOutcome.Failure("io_error", detail)
            }
        }
        return CopyWriteOutcome.Success(bytesCopied)
    } finally {
        staging?.let { runCatching { it.delete() } }
        backup?.let { runCatching { it.delete() } }
    }
}

private class AndroidContentWriteTarget(
    private val context: Context,
    private val raw: String,
) : ContentWriteTarget {
    private val doc = ContentUriResolver.resolve(context, raw)
    override val existedBefore: Boolean = doc?.exists() == true
    override val isDirectory: Boolean = doc?.isDirectory == true

    override fun openInput(): InputStream? = ContentUriResolver.openInput(context, raw)

    override fun openOutput(): OutputStream? = ContentUriResolver.openOutput(context, raw)

    override fun delete(): Boolean =
        runCatching { ContentUriResolver.resolve(context, raw)?.delete() == true }.getOrDefault(false)
}

internal fun moveOrCopyContent(
    context: Context,
    rawSrc: String?,
    rawDst: String?,
    obj: JsonObject,
    deleteSrc: Boolean,
): List<UIMessagePart> {
    if (rawSrc.isNullOrBlank()) return fmTextPart(fmErrEnvelope("missing_src", "src is required"))
    if (rawDst.isNullOrBlank()) return fmTextPart(fmErrEnvelope("missing_dst", "dst is required"))
    val overwrite = obj["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
    val srcIsContent = ContentUriSafetyGuard.isContentUri(rawSrc)
    val dstIsContent = ContentUriSafetyGuard.isContentUri(rawDst)

    // Validate both paths/URIs before opening or truncating anything.
    val srcFile: File?
    if (srcIsContent) {
        ContentUriSafetyGuard.check(rawSrc)?.let { return fmTextPart(fmErrEnvelope(it.code, it.detail)) }
        srcFile = null
    } else {
        val expanded = AgentWorkspace.expand(rawSrc)
        PathSafetyGuard.check(expanded)?.let { return fmTextPart(fmErrEnvelope(it.code, it.detail)) }
        allFilesAccessGuard(expanded)?.let { return fmTextPart(it) }
        val f = File(expanded)
        if (Files.isSymbolicLink(f.toPath())) {
            return fmTextPart(fmErrEnvelope("path_blocked", "Refusing to copy symbolic link: $rawSrc"))
        }
        if (!Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            !Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            return fmTextPart(fmErrEnvelope("not_found", "Source does not exist or is not a file: $rawSrc"))
        }
        srcFile = f
    }
    val dstFile: File?
    if (dstIsContent) {
        ContentUriSafetyGuard.check(rawDst)?.let { return fmTextPart(fmErrEnvelope(it.code, it.detail)) }
        dstFile = null
    } else {
        val expanded = AgentWorkspace.expand(rawDst)
        PathSafetyGuard.check(expanded)?.let { return fmTextPart(fmErrEnvelope(it.code, it.detail)) }
        allFilesAccessGuard(expanded)?.let { return fmTextPart(it) }
        val f = File(expanded)
        val dstPath = f.toPath()
        if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(dstPath)) {
            return fmTextPart(fmErrEnvelope("path_blocked", "Refusing to write through symbolic link: $rawDst"))
        }
        if (Files.isDirectory(dstPath, LinkOption.NOFOLLOW_LINKS)) {
            return fmTextPart(fmErrEnvelope("is_directory", "Destination is a directory: $rawDst"))
        }
        if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS) && !overwrite) {
            return fmTextPart(fmErrEnvelope("destination_exists", "Destination exists. Pass overwrite=true."))
        }
        f.parentFile?.mkdirs()
        // Re-run safety guards after parent creation to catch a symlinked ancestor swapped in.
        PathSafetyGuard.check(f.absolutePath)?.let { return fmTextPart(fmErrEnvelope(it.code, it.detail)) }
        allFilesAccessGuard(f.absolutePath)?.let { return fmTextPart(it) }
        if (Files.isSymbolicLink(dstPath)) {
            return fmTextPart(fmErrEnvelope("path_blocked", "Refusing to write through symbolic link: $rawDst"))
        }
        if (Files.isDirectory(dstPath, LinkOption.NOFOLLOW_LINKS)) {
            return fmTextPart(fmErrEnvelope("is_directory", "Destination is a directory: $rawDst"))
        }
        dstFile = f
    }

    // Same source/target would truncate the source before deleting it (move) or destroy it.
    if (srcIsContent && dstIsContent && isSameContentTarget(rawSrc, rawDst)) {
        return fmTextPart(fmErrEnvelope("source_equals_destination", "Source and destination are the same content URI."))
    }
    if (!srcIsContent && !dstIsContent && srcFile != null && dstFile != null) {
        val samePath = runCatching { srcFile.canonicalFile == dstFile.canonicalFile }.getOrDefault(false)
        if (samePath) {
            return fmTextPart(fmErrEnvelope("source_equals_destination", "Source and destination are the same path."))
        }
    }

    val contentTarget: ContentWriteTarget? = if (dstIsContent) {
        val target = AndroidContentWriteTarget(context, rawDst)
        if (target.isDirectory) {
            return fmTextPart(fmErrEnvelope("is_directory", "Destination is a directory: $rawDst"))
        }
        if (target.existedBefore && !overwrite) {
            return fmTextPart(fmErrEnvelope("destination_exists", "Destination exists. Pass overwrite=true."))
        }
        target
    } else null

    val srcStream = if (srcIsContent) {
        try {
            ContentUriResolver.openInput(context, rawSrc)
                ?: return fmTextPart(ContentUriResolver.notGrantedEnvelope(rawSrc))
        } catch (_: SecurityException) {
            return fmTextPart(ContentUriResolver.notGrantedEnvelope(rawSrc))
        }
    } else {
        try {
            Files.newInputStream(srcFile!!.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        } catch (_: SecurityException) {
            return fmTextPart(fmErrEnvelope("permission_denied", "Permission denied reading source: $rawSrc"))
        } catch (e: IOException) {
            return fmTextPart(fmErrEnvelope("io_error", e.message ?: "Failed to open source"))
        }
    }

    return srcStream.use { ins ->
        val outcome = if (contentTarget != null) {
            writeStreamToContentTarget(ins, contentTarget, overwrite, context.cacheDir)
        } else {
            copyStreamToFileReplacing(ins, dstFile!!, overwrite)
        }
        val bytesCopied = when (outcome) {
            is CopyWriteOutcome.Success -> outcome.bytesCopied
            is CopyWriteOutcome.Failure -> {
                return@use if (outcome.code == "directory_not_granted") {
                    fmTextPart(ContentUriResolver.notGrantedEnvelope(rawDst))
                } else {
                    fmTextPart(fmErrEnvelope(outcome.code, outcome.detail))
                }
            }
        }

        if (deleteSrc) {
            val deleted = if (srcIsContent) {
                runCatching { ContentUriResolver.resolve(context, rawSrc)?.delete() == true }.getOrDefault(false)
            } else {
                val file = srcFile!!
                runCatching {
                    if (Files.isSymbolicLink(file.toPath())) false
                    else Files.deleteIfExists(file.toPath())
                }.getOrDefault(false)
            }
            if (!deleted) {
                return@use fmTextPart(fmErrEnvelope(
                    "source_delete_failed",
                    "Copied the file to the destination but could not delete the source: $rawSrc",
                ))
            }
        }

        fmTextPart(buildJsonObject {
            put("success", true)
            put("from", rawSrc)
            put("to", rawDst)
            put("bytes_copied", bytesCopied)
        }.toString())
    }
}
