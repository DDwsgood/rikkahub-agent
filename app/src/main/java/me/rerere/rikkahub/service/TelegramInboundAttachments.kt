package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.telegram.AttachmentKind
import me.rerere.rikkahub.data.telegram.TelegramAttachment
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import java.io.File

/**
 * Helpers for downloading inbound Telegram photos / documents / voice notes to a per-chat
 * shared-storage inbox, plus the structured "notes" appended to the user message so the
 * LLM sees an inventory of what arrived.
 *
 * Path policy: `/sdcard/Download/telegram_inbox/<chatId>/`. Shared storage (NOT app cache)
 * so Termux, file tools, and the user can reach the files.
 *
 * Inbox hygiene: files older than 24 h are pruned, then total size is capped at
 * [INBOUND_ATTACHMENT_INBOX_CAP_BYTES] (oldest first).
 */
private const val TAG = "TelegramInboundAttachments"

/** Maximum file size for auto-downloading inbound non-photo attachments.
 *  Telegram allows up to 2 GB, but the Bot API's getFile only serves files up to ~20 MB;
 *  above that getFile fails outright. We cap here at 20 MB so larger files hit the over-cap
 *  guard (and get a visible SKIPPED note) instead of silently failing in the download path. */
const val INBOUND_ATTACHMENT_SIZE_CAP_BYTES: Long = 20L * 1024 * 1024   // 20 MB

/** Total size cap for the per-chat attachment inbox. Oldest files are pruned when
 *  this is exceeded. */
private const val INBOUND_ATTACHMENT_INBOX_CAP_BYTES: Long = 500L * 1024 * 1024  // 500 MB

/**
 * Result of a single attachment download attempt.
 *
 * [savedPath] is set when the file was successfully downloaded. [skipReason] is set when we
 * intentionally did NOT download (e.g. size cap) — the LLM still gets a note about the file.
 * Both being null means an unexpected error occurred (logged separately; omitted from the note).
 */
internal data class DownloadedAttachment(
    val attachment: TelegramAttachment,
    val savedPath: String?,
    val skipReason: String?,
)

/** The per-chat inbound-attachment inbox on shared storage. Termux / file tools can reach it. */
internal fun inboxDirFor(chatId: Long): File =
    File("/sdcard/Download/telegram_inbox/$chatId").apply { mkdirs() }

/**
 * Prune a per-chat inbox: drop files older than 24h, then cap total size at
 * [INBOUND_ATTACHMENT_INBOX_CAP_BYTES] (oldest first). Shared by the photo and
 * non-photo download paths so both kinds get the same hygiene.
 */
internal fun pruneInbox(inboxDir: File) {
    val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
    inboxDir.listFiles()?.forEach { f -> if (f.isFile && f.lastModified() < cutoff) f.delete() }

    val allFiles = inboxDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }
    if (allFiles != null) {
        var totalSize = allFiles.sumOf { it.length() }
        for (f in allFiles) {
            if (totalSize <= INBOUND_ATTACHMENT_INBOX_CAP_BYTES) break
            totalSize -= f.length()
            f.delete()
        }
    }
}

/**
 * Resolve each Telegram photo file_id to a downloaded file in the per-chat shared-storage
 * inbox (so Termux / file tools can also reach it, not just the in-process vision pipeline),
 * then return both the UIMessagePart.Image entries (file:// URIs, for vision-capable models)
 * AND the saved absolute paths (so [buildPhotoNote] can surface them in the message text for
 * text-only models). Failures on individual photos are logged and skipped so a transient
 * network blip on one image does not drop the whole message.
 */
internal suspend fun downloadInboundPhotos(
    client: TelegramBotClient,
    chatId: Long,
    fileIds: List<String>,
): Pair<List<UIMessagePart.Image>, List<String>> {
    if (fileIds.isEmpty()) return emptyList<UIMessagePart.Image>() to emptyList()
    val inboxDir = inboxDirFor(chatId)
    pruneInbox(inboxDir)

    val images = mutableListOf<UIMessagePart.Image>()
    val paths = mutableListOf<String>()
    for (fileId in fileIds) {
        try {
            val info = client.getFile(fileId)
            val filePath = info["file_path"]?.jsonPrimitive?.contentOrNull
            if (filePath == null) {
                Log.w(TAG, "downloadInboundPhotos: getFile returned no file_path for id=$fileId")
                continue
            }
            val ext = safeTelegramFileExtension(filePath, "jpg")
            // fileId suffix keeps two photos in the same message unique even within one ms.
            val safeFileId = sanitizeFileIdSuffix(fileId.takeLast(6))
            val dest = uniqueFile(inboxDir, "photo_${System.currentTimeMillis()}_$safeFileId.$ext")
            client.downloadFile(filePath, dest)
            images.add(UIMessagePart.Image(url = "file://${dest.absolutePath}"))
            paths.add(dest.absolutePath)
            Log.i(TAG, "downloadInboundPhotos: saved ${dest.name} (${dest.length()} bytes)")
        } catch (e: Throwable) {
            Log.w(TAG, "downloadInboundPhotos: failed for $fileId", e)
        }
    }
    return images to paths
}

/**
 * Download non-photo inbound attachments to /sdcard/Download/telegram_inbox/<chatId>/.
 *
 * Differences vs downloadInboundPhotos:
 * - Saves to shared storage (not app cache) so the LLM can point file-manager / Termux at the paths.
 * - Preserves original filenames (sanitized); falls back to tg-<ts>-<suffix>.<ext>.
 * - Skips files > INBOUND_ATTACHMENT_SIZE_CAP_BYTES and surfaces a note instead.
 * - Prunes files older than 24 h and caps total inbox size at 500 MB.
 * - Handles filename collisions by appending a timestamp suffix before the extension.
 */
internal suspend fun downloadInboundAttachments(
    client: TelegramBotClient,
    chatId: Long,
    attachments: List<TelegramAttachment>,
): List<DownloadedAttachment> {
    if (attachments.isEmpty()) return emptyList()

    val inboxDir = inboxDirFor(chatId)
    pruneInbox(inboxDir)

    val out = mutableListOf<DownloadedAttachment>()
    for (att in attachments) {
        // Skip over-sized attachments without downloading.
        if (att.sizeBytes != null && att.sizeBytes > INBOUND_ATTACHMENT_SIZE_CAP_BYTES) {
            val sizeMb = att.sizeBytes / (1024.0 * 1024.0)
            out.add(DownloadedAttachment(att, savedPath = null, skipReason = "exceeds 20 MB cap (${String.format("%.1f", sizeMb)} MB)"))
            continue
        }

        try {
            val info = client.getFile(att.fileId)
            val filePath = info["file_path"]?.jsonPrimitive?.contentOrNull
            if (filePath == null) {
                Log.w(TAG, "downloadInboundAttachments: no file_path for ${att.fileId}")
                continue
            }
            val ext = safeTelegramFileExtension(filePath, "bin")
            val safeName = sanitizeAttachmentFilename(att.originalFileName, att.fileId, ext)
            val dest = uniqueFile(inboxDir, safeName)
            client.downloadFile(filePath, dest)
            out.add(DownloadedAttachment(att, savedPath = dest.absolutePath, skipReason = null))
            Log.i(TAG, "downloadInboundAttachments: saved ${dest.name} (${dest.length()} bytes)")
        } catch (c: kotlinx.coroutines.CancellationException) {
            // Cancellation is not a download failure — rethrow so structured concurrency
            // unwinds cleanly instead of emitting a misleading "download failed" note and
            // silently swallowing the cancel.
            throw c
        } catch (e: Throwable) {
            Log.w(TAG, "downloadInboundAttachments: failed for ${att.fileId}", e)
            // Surface the failure as a SKIPPED note instead of dropping the file: the LLM/user
            // still learns the attachment arrived (e.g. getFile rejects files near the 20 MB edge).
            out.add(DownloadedAttachment(att, savedPath = null, skipReason = "download failed: ${e.message ?: e.javaClass.simpleName}"))
        }
    }
    return out
}

/**
 * Build the structured attachment note that is appended to the user message text so the LLM
 * sees a clear inventory of every file that arrived with this message.
 *
 * Format:
 * ```
 * [User attached N file(s) with this message:
 * - documents/Invoice.pdf  (application/pdf, 1.2 MB) → saved to /sdcard/Download/telegram_inbox/123/Invoice.pdf
 * - voice/voice.ogg  (audio/ogg, 30s, 0.3 MB) → saved to /sdcard/Download/telegram_inbox/123/voice.ogg
 * - documents/huge.zip  (application/zip, 200 MB) → SKIPPED: exceeds 20 MB cap
 * ]
 * ```
 */
internal fun buildAttachmentNote(downloads: List<DownloadedAttachment>): String {
    if (downloads.isEmpty()) return ""
    val sb = StringBuilder()
    sb.append("[User attached ${downloads.size} file(s) with this message:\n")
    for (dl in downloads) {
        val att = dl.attachment
        val kindSlug = att.kind.name.lowercase()
        val nameForDisplay = att.originalFileName ?: when (att.kind) {
            AttachmentKind.VOICE -> "voice.ogg"
            AttachmentKind.VIDEO_NOTE -> "video_note.mp4"
            else -> "attachment"
        }
        val sizePart = att.sizeBytes?.let { bytes ->
            val mb = bytes / (1024.0 * 1024.0)
            if (mb >= 0.1) String.format("%.1f MB", mb) else String.format("%d KB", bytes / 1024)
        }
        val durPart = att.durationSec?.let { "${it}s" }
        val mimePart = att.mimeType
        val metaParts = listOfNotNull(mimePart, durPart, sizePart).joinToString(", ")
        val destination = when {
            dl.savedPath != null -> "saved to ${dl.savedPath}"
            dl.skipReason != null -> "SKIPPED: ${dl.skipReason}"
            else -> "download failed"
        }
        val metaSuffix = if (metaParts.isNotEmpty()) "  ($metaParts)" else ""
        sb.append("- $kindSlug/$nameForDisplay$metaSuffix → $destination\n")
    }
    sb.append("]")
    return sb.toString()
}

/**
 * Build the structured note appended to the user message when inbound photos arrive, so the
 * LLM learns the saved file path(s). Mirrors [buildAttachmentNote] — it lets the model OCR /
 * process the image via file tools or Termux even when the configured model has no vision
 * pipeline. Returns "" when no photo was saved.
 */
internal fun buildPhotoNote(paths: List<String>): String {
    if (paths.isEmpty()) return ""
    val noun = if (paths.size == 1) "photo" else "photos"
    val sb = StringBuilder()
    sb.append("[User attached ${paths.size} $noun with this message:\n")
    for (p in paths) {
        sb.append("- photo → saved to $p\n")
    }
    sb.append("View it directly if you have vision, or process the file at that path (e.g. OCR with `tesseract` via Termux).]")
    return sb.toString()
}

private const val TELEGRAM_FILENAME_MAX_BYTES = 200

private fun utf8ByteLength(s: String): Int = s.toByteArray(Charsets.UTF_8).size

/**
 * Sanitize a Telegram-provided filename before using it as the on-disk filename in the
 * per-chat inbox. Cleans:
 * 1. Strip directory separators (use last path component only).
 * 2. Remove ASCII control characters (0x00–0x1F) and DEL (0x7F).
 * 3. Repeatedly trim whitespace and strip leading dots to avoid hidden-file names.
 * 4. Truncate to at most 200 UTF-8 bytes (leaving room for uniqueFile's `-<timestamp>`
 *    suffix under the 255-byte filesystem limit), preserving the file extension when it
 *    fits and never splitting a UTF-16 surrogate pair / UTF-8 code point.
 * 5. If the result is empty after sanitization, fall back to
 *    `tg-<timestamp>-<sanitizedFileIdSuffix>.<sanitizedExt>` (ext alphanumeric, <=16 chars).
 */
internal fun sanitizeAttachmentFilename(
    raw: String?,
    fileId: String,
    fallbackExt: String,
): String {
    if (!raw.isNullOrBlank()) {
        // 1. Take the last path component only (strip directory separators).
        var name = raw.replace('\\', '/').substringAfterLast('/')
        // 2. Remove control characters (including DEL) before trimming/dot stripping so a
        //    leading control char or space cannot hide a dot and yield a hidden filename.
        name = name.filter { it.code > 0x1F && it.code != 0x7F }
        // 3. Repeatedly trim whitespace and leading dots until stable (handles ".. .x").
        while (true) {
            val next = name.trim().trimStart('.')
            if (next == name) break
            name = next
        }
        // 4. Truncate to the UTF-8 byte budget, preserving extension when it fits.
        if (name.isNotEmpty() && utf8ByteLength(name) > TELEGRAM_FILENAME_MAX_BYTES) {
            val lastDot = name.lastIndexOf('.')
            val canPreserveExt = lastDot > 0 && lastDot < name.length - 1 &&
                utf8ByteLength(name.substring(lastDot)) < TELEGRAM_FILENAME_MAX_BYTES
            if (canPreserveExt) {
                val ext = name.substring(lastDot)
                val extBytes = utf8ByteLength(ext)
                val baseBudget = TELEGRAM_FILENAME_MAX_BYTES - extBytes
                val base = truncateFilenameToUtf8Bytes(name.substring(0, lastDot), baseBudget)
                name = if (base.isNotEmpty()) {
                    base + ext
                } else {
                    // e.g. base starts with a 4-byte emoji that does not fit in the remaining
                    // budget: fall back to truncating the whole name rather than ".ext".
                    truncateFilenameToUtf8Bytes(name, TELEGRAM_FILENAME_MAX_BYTES)
                }
            } else {
                // Extension itself is >= 200 bytes (or absent): truncate the whole name.
                name = truncateFilenameToUtf8Bytes(name, TELEGRAM_FILENAME_MAX_BYTES)
            }
        }
        if (name.isNotEmpty()) return name
    }
    // 5. Fallback with a sanitized, bounded extension and file-id suffix.
    val safeExt = sanitizeFallbackExtension(fallbackExt)
    val safeFileId = sanitizeFileIdSuffix(fileId.takeLast(8))
    return "tg-${System.currentTimeMillis()}-$safeFileId.$safeExt"
}

/** Extracts a bounded alphanumeric extension from a Telegram getFile path. */
internal fun safeTelegramFileExtension(filePath: String, defaultExt: String): String {
    val fileName = filePath.substringAfterLast('/')
    val rawExt = if ('.' in fileName) fileName.substringAfterLast('.') else defaultExt
    return sanitizeFallbackExtension(rawExt.ifBlank { defaultExt })
}

internal fun sanitizeFallbackExtension(raw: String): String {
    val cleaned = raw.filter { ch ->
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
    }.take(16)
    return cleaned.ifEmpty { "bin" }
}

private fun sanitizeFileIdSuffix(raw: String): String {
    val cleaned = raw.filter { ch ->
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-'
    }
    return cleaned.ifEmpty { "file" }
}

private fun truncateFilenameToUtf8Bytes(s: String, maxBytes: Int): String {
    if (maxBytes <= 0 || s.isEmpty()) return ""
    if (utf8ByteLength(s) <= maxBytes) return s
    var bytes = 0
    var index = 0
    val out = StringBuilder()
    while (index < s.length) {
        val codePoint = s.codePointAt(index)
        if (codePoint in 0xD800..0xDFFF) break // lone surrogate; never emit invalid UTF-8
        val byteCount = when {
            codePoint <= 0x7F -> 1
            codePoint <= 0x7FF -> 2
            codePoint <= 0xFFFF -> 3
            else -> 4
        }
        if (bytes + byteCount > maxBytes) break
        out.append(String(Character.toChars(codePoint)))
        bytes += byteCount
        index += Character.charCount(codePoint)
    }
    return out.toString()
}

private const val UNIQUE_FILENAME_MAX_BYTES = 255
private const val UNIQUE_EXTENSION_MAX_BYTES = 32

/** Split [name] into a bounded (base, extension) pair whose combined UTF-8 length fits the cap. */
private fun boundUniqueFilenameParts(name: String): Pair<String, String> {
    val hasDot = '.' in name
    val rawExt = if (hasDot) name.substringAfterLast('.') else ""
    val ext = when {
        !hasDot -> ""
        rawExt.isEmpty() -> "."
        else -> "." + truncateFilenameToUtf8Bytes(rawExt, UNIQUE_EXTENSION_MAX_BYTES)
    }
    val rawBase = if (hasDot) name.substringBeforeLast('.') else name
    val baseBudget = (UNIQUE_FILENAME_MAX_BYTES - utf8ByteLength(ext)).coerceAtLeast(0)
    val base = truncateFilenameToUtf8Bytes(rawBase, baseBudget)
    return base to ext
}

/**
 * Return a [File] in [dir] with [preferredName] that does not already exist.
 * If a file with that name already exists, appends `-<timestamp>` before the extension.
 * Long extensions are capped and the final name stays within the 255-byte filesystem NAME_MAX
 * even for direct callers that bypass [sanitizeAttachmentFilename].
 */
internal fun uniqueFile(dir: File, preferredName: String): File {
    val (boundedBase, ext) = boundUniqueFilenameParts(preferredName)
    val boundedName = "$boundedBase$ext"
    val candidate = File(dir, boundedName)
    if (!candidate.exists()) return candidate
    val ts = System.currentTimeMillis()
    val suffix = "-$ts"
    // ext4/shared-storage NAME_MAX is 255 bytes; keep the timestamped name within that cap.
    val maxBaseBytes = (UNIQUE_FILENAME_MAX_BYTES - utf8ByteLength(suffix) - utf8ByteLength(ext))
        .coerceAtLeast(0)
    val safeBase = truncateFilenameToUtf8Bytes(boundedBase, maxBaseBytes)
    return File(dir, "$safeBase$suffix$ext")
}
