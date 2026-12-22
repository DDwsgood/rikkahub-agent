package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Writes text content to an arbitrary path on shared storage. Uses the same direct
 * java.io.File path machinery as the rest of the file-manager surface (and the same
 * [PathSafetyGuard] system-path / traversal blocks), so the `path` argument is the
 * authoritative target.
 *
 * Three explicit modes via two booleans:
 *  - `append=false`, `overwrite=false` (DEFAULT): refuses if the file already exists,
 *    so a model-driven save can't silently clobber a user's work.
 *  - `append=false`, `overwrite=true`: truncate-and-write.
 *  - `append=true`: append (creates the file if missing; `overwrite` is ignored).
 *
 * Replaces the prior MediaStore-only implementation that auto-renamed on collision
 * (`note (1).txt`) and ignored sub-paths inside the filename. That behavior surfaced
 * as a bug during file-manager E2E testing — the model wrote to the right NAME but
 * the wrong PATH, breaking every subsequent read/copy/move.
 */
fun writeTextFileTool(context: Context): Tool = Tool(
    name = "write_text_file",
    description = """
        Save text content to a file at the given absolute path (system/other-app
        sandbox paths are refused). Default refuses if the file exists;
        overwrite=true truncates; append=true appends. Missing parent directories
        are created where allowed. Also accepts a content:// URI (no append there).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path to write. e.g. /sdcard/Download/notes.txt")
                })
                put("content", buildJsonObject {
                    put("type", "string")
                    put("description", "Full text content to write to the file")
                })
                put("append", buildJsonObject {
                    put("type", "boolean")
                    put("description", "When true, append to an existing file rather than truncating. Creates the file if missing. Default false.")
                })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "When true and append=false, allow truncating an existing file. Default false (refuses if file exists). Ignored when append=true.")
                })
            },
            required = listOf("path", "content")
        )
    },
    execute = { input ->
        val params: JsonObject = input.jsonObject

        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull
        if (rawPath.isNullOrBlank()) {
            return@Tool errEnvelope("missing_path", "path is required (absolute path or ~/...)")
        }
        val content = params["content"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool errEnvelope("missing_content", "content is required")

        val append = params["append"]?.jsonPrimitive?.booleanOrNull == true
        val overwrite = params["overwrite"]?.jsonPrimitive?.booleanOrNull == true

        // content:// path — route through the SAF resolver. append is unsupported on
        // content:// (no universal seek-to-end), so append on a content:// URI is an error.
        if (ContentUriSafetyGuard.isContentUri(rawPath)) {
            ContentUriSafetyGuard.check(rawPath)?.let { v ->
                return@Tool errEnvelope(v.code, v.detail)
            }
            if (append) {
                return@Tool errEnvelope("append_unsupported", "append is not supported on content:// URIs")
            }
            return@Tool try {
                val bytes = content.toByteArray(Charsets.UTF_8)
                when (val outcome = writeBytesToContentUri(context, rawPath, bytes, overwrite)) {
                    is CopyWriteOutcome.Success -> listOf(UIMessagePart.Text(buildJsonObject {
                        put("success", true)
                        put("path", rawPath)
                        put("bytes_written", outcome.bytesCopied)
                        put("appended", false)
                    }.toString()))
                    is CopyWriteOutcome.Failure -> contentWriteFailureEnvelope(rawPath, outcome)
                }
            } catch (e: SecurityException) {
                listOf(UIMessagePart.Text(ContentUriResolver.notGrantedEnvelope(rawPath)))
            } catch (e: Throwable) {
                errEnvelope("write_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
            }
        }

        val path = AgentWorkspace.expand(rawPath)

        PathSafetyGuard.check(path)?.let { v ->
            return@Tool errEnvelope(v.code, v.detail)
        }

        val file = File(path)
        // Auto-mkdir parent for app workspace writes and normal shared-storage user data
        // folders. Keep unexpected absolute paths explicit so mistakes surface clearly.
        if (shouldAutoCreateParent(rawPath, path)) file.parentFile?.mkdirs()

        if (file.exists() && !append && !overwrite) {
            return@Tool errEnvelope(
                "file_exists",
                "file '$path' already exists. Pass overwrite=true to truncate, or append=true to append."
            )
        }
        if (file.exists() && file.isDirectory) {
            return@Tool errEnvelope(
                "is_directory",
                "path '$path' is a directory, not a file"
            )
        }

        // Don't auto-create deep dir trees the user didn't ask for. If the immediate
        // parent doesn't exist, return a structured error pointing at sdcard_create_directory.
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            return@Tool errEnvelope(
                "parent_missing",
                "parent directory '${parent.path}' does not exist. Call sdcard_create_directory first."
            )
        }

        val bytes = content.toByteArray(Charsets.UTF_8)
        val priorSize = if (file.exists()) file.length() else 0L

        return@Tool try {
            if (append) {
                java.nio.file.Files.newOutputStream(
                    file.toPath(),
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS,
                ).use { it.write(bytes) }
            } else {
                // Atomic truncate/overwrite: write to a temp file in the SAME directory then
                // atomically replace the target, so an interrupted write can't leave the file
                // half written (or empty) and a failed replace never loses the original file.
                // The temp file must never outlive this block: if writing or replacing fails
                // (disk full, IO error, rename failure) the partial temp would otherwise be
                // orphaned on disk, so delete it on EVERY failure path before propagating.
                val tmp = createSiblingTempFile(file, bytes)
                try {
                    val outcome = replaceFileWithBackup(tmp, file)
                    if (!outcome.success) {
                        return@Tool errEnvelope(
                            "write_failed",
                            outcome.detail ?: "could not place written file at '$path'",
                        )
                    }
                } finally {
                    runCatching {
                        if (Files.exists(tmp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            Files.deleteIfExists(tmp.toPath())
                        }
                    }
                }
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("success", true)
                put("path", file.absolutePath)
                put("bytes_written", bytes.size)
                put("appended", append)
                put("prior_size", priorSize)
                put("new_size", file.length())
            }.toString()))
        } catch (e: Throwable) {
            errEnvelope("write_failed", "${e::class.simpleName}: ${e.message ?: "unknown"}")
        }
    }
)

private fun errEnvelope(code: String, detail: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", code)
        put("detail", detail)
    }.toString()))

internal fun shouldAutoCreateParent(rawPath: String, expandedPath: String): Boolean =
    rawPath.startsWith("~/") ||
        expandedPath.startsWith("/sdcard/Documents/RikkaHub/") ||
        expandedPath.startsWith("/sdcard/Download/RikkaHub/") ||
        expandedPath.startsWith("/sdcard/Pictures/RikkaHub/") ||
        expandedPath.startsWith("/storage/emulated/0/Documents/RikkaHub/") ||
        expandedPath.startsWith("/storage/emulated/0/Download/RikkaHub/") ||
        expandedPath.startsWith("/storage/emulated/0/Pictures/RikkaHub/")

internal data class FileReplaceOutcome(
    val success: Boolean,
    val detail: String? = null,
)

private fun createSiblingTempFile(target: File, bytes: ByteArray): File {
    val parent = target.parentFile ?: throw IOException("Target has no parent directory: ${target.name}")
    val tmp = File(parent, "${target.name}.rkwr-${UUID.randomUUID()}")
    var opened = false
    try {
        val channel = Files.newByteChannel(
            tmp.toPath(),
            setOf(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS,
            ),
        )
        opened = true
        val buffer = ByteBuffer.wrap(bytes)
        channel.use { ch ->
            while (buffer.hasRemaining()) {
                ch.write(buffer)
            }
        }
        return tmp
    } catch (t: Throwable) {
        if (opened) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
        throw t
    }
}

private fun defaultDirectReplace(source: Path, target: Path): Boolean {
    val attempts = listOf(
        arrayOf<StandardCopyOption>(StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE),
        arrayOf<StandardCopyOption>(StandardCopyOption.REPLACE_EXISTING),
    )
    for (options in attempts) {
        try {
            Files.move(source, target, *options)
            return true
        } catch (_: AtomicMoveNotSupportedException) {
            continue
        } catch (_: UnsupportedOperationException) {
            continue
        } catch (_: IOException) {
            continue
        }
    }
    return false
}

private fun defaultMoveNoReplace(source: Path, target: Path): Boolean = try {
    Files.move(source, target)
    true
} catch (_: IOException) {
    false
} catch (_: UnsupportedOperationException) {
    false
}

private fun defaultBackupFile(target: File): File {
    val parent = target.parentFile ?: error("Target has no parent directory: ${target.name}")
    var attempt = 0
    while (true) {
        val candidate = File(parent, "${target.name}.rkbak-${UUID.randomUUID()}")
        if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) return candidate
        check(++attempt < 16) { "Could not allocate backup path for ${target.name}" }
    }
}

/**
 * Replaces [target] with [tmp] without ever leaving the original file deleted/unrecoverable.
 *
 * Order:
 *  1. Direct atomic/replace move (`REPLACE_EXISTING`, preferring `ATOMIC_MOVE`).
 *  2. If that is unsupported/fails: move the original to a backup, place [tmp], then drop the
 *     backup. If placing [tmp] fails, move the backup back. If even restoration fails, the
 *     backup is intentionally left intact and its path is reported in the failure detail.
 *
 * Injected move/cleanup operations make the fallback failure paths testable on the JVM.
 */
internal fun replaceFileWithBackup(
    tmp: File,
    target: File,
    directReplace: (Path, Path) -> Boolean = ::defaultDirectReplace,
    moveNoReplace: (Path, Path) -> Boolean = ::defaultMoveNoReplace,
    deletePath: (Path) -> Boolean = { path ->
        runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
    },
    backupPathProvider: (File) -> File = ::defaultBackupFile,
): FileReplaceOutcome {
    val tmpPath = tmp.toPath()
    val targetPath = target.toPath()
    val directOk = runCatching { directReplace(tmpPath, targetPath) }.getOrDefault(false)
    if (directOk) return FileReplaceOutcome(success = true)

    fun fail(detail: String): FileReplaceOutcome {
        runCatching { deletePath(tmpPath) }
        return FileReplaceOutcome(success = false, detail = detail)
    }

    val targetExisted = runCatching {
        Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)
    var backup: File? = null
    if (targetExisted) {
        val candidate = runCatching { backupPathProvider(target) }.getOrNull()
            ?: return fail("could not allocate a backup for '${target.path}'")
        val backedUp = runCatching { moveNoReplace(targetPath, candidate.toPath()) }.getOrDefault(false)
        if (!backedUp) {
            return fail("could not reserve a backup for existing file at '${target.path}'")
        }
        backup = candidate
    }

    val placed = runCatching { moveNoReplace(tmpPath, targetPath) }.getOrDefault(false)
    if (placed) {
        backup?.let { runCatching { deletePath(it.toPath()) } }
        return FileReplaceOutcome(success = true)
    }

    val preservedBackup = backup
    if (preservedBackup != null) {
        val restored = runCatching {
            moveNoReplace(preservedBackup.toPath(), targetPath)
        }.getOrDefault(false)
        if (!restored) {
            return fail(
                "could not place written file at '${target.path}'; " +
                    "original file preserved at '${preservedBackup.path}'"
            )
        }
    }
    return fail("could not place written file at '${target.path}'")
}
