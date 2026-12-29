package me.rerere.rikkahub.web.routes

import android.content.Context
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.fileUriString
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.UploadFilesResponseDto
import me.rerere.rikkahub.web.dto.UploadedFileDto
import me.rerere.workspace.WorkspaceSafeFiles
import java.io.ByteArrayOutputStream
import java.io.File

private const val FILES_ROUTES_TAG = "FilesRoutes"

fun Route.filesRoutes(
    filesManager: FilesManager,
    context: Context,
    conversationRepo: ConversationRepository,
    settingsStore: SettingsStore,
) {
    filesRoutes(
        filesManager = filesManager,
        context = context,
        ownershipStore = SharedPrefsWebFileOwnershipStore(context),
        referenceStore = conversationRepo.asWebFileReferenceStore(
            settingsProvider = { settingsStore.awaitLoadedSettings() },
            filesDir = context.filesDir,
        ),
    )
}

internal fun Route.filesRoutes(
    filesManager: FilesManager,
    context: Context,
    ownershipStore: WebFileOwnershipStore,
    referenceStore: WebFileReferenceStore,
) {
    val webFilesAccess = WebFilesAccess(
        ownershipStore = ownershipStore,
        referenceStore = referenceStore,
    )
    // Serializes quota check + writes within this Web server process. Reading multipart bodies
    // happens under a bounded permit so concurrent requests cannot multiply the 20 MiB buffer,
    // while writing the response stays outside the quota lock so a slow client cannot stall all uploads.
    val uploadMutex = Mutex()
    val uploadSemaphore = Semaphore(WebUploadLimits.MAX_CONCURRENT_UPLOAD_REQUESTS)

    route("/files") {
        // POST /api/files/upload - Upload files owned by the pinned Main Bot principal
        post("/upload") {
            handleUploadRequest(
                uploadPermits = uploadSemaphore,
                uploadMutex = uploadMutex,
                readParts = { readUploadParts(call) },
                filesManager = filesManager,
                context = context,
                webFilesAccess = webFilesAccess,
                respond = { uploadedFiles ->
                    call.respond(
                        status = HttpStatusCode.Created,
                        message = UploadFilesResponseDto(files = uploadedFiles),
                    )
                },
            )
        }

        // DELETE /api/files/{id} - Delete a visible upload owned/referenced by the Main Bot
        delete("/{id}") {
            val id = parseFileId(call.pathParameters["id"])
            val entity = filesManager.get(id) ?: throw NotFoundException(WEB_FILE_NOT_FOUND)
            val relativePath = webFilesAccess.requireDeletableEntity(entity)

            val deleted = filesManager.delete(id, deleteFromDisk = true)
            if (!deleted) {
                throw NotFoundException(WEB_FILE_NOT_FOUND)
            }
            if (!filesManager.managesUploadOwnership()) {
                try {
                    webFilesAccess.releaseUpload(relativePath)
                } catch (error: Exception) {
                    // The file and DB row are already gone; a stale ownership entry cannot serve
                    // the missing file, but record the failed cleanup instead of hiding it.
                    Logging.log(
                        FILES_ROUTES_TAG,
                        "delete released file but ownership cleanup failed for $relativePath: ${error.message}",
                    )
                }
            }

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // GET /api/files/id/{id} - Get upload file by ID
        get("/id/{id}") {
            val id = parseFileId(call.pathParameters["id"])
            val entity = filesManager.get(id) ?: throw NotFoundException(WEB_FILE_NOT_FOUND)
            val relativePath = webFilesAccess.requireVisibleEntity(entity)

            call.sendUpload(context.filesDir, relativePath, entity.mimeType)
        }

        // GET /api/files/path/{...} - Get upload file by canonical relative path
        get("/path/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?.takeIf { it.isNotEmpty() }
                ?: throw BadRequestException("Missing file path")
            val canonicalPath = webFilesAccess.requireVisiblePath(relativePath)
            val mime = filesManager.getByRelativePath(canonicalPath)?.mimeType

            call.sendUpload(context.filesDir, canonicalPath, mime)
        }
    }
}

internal data class StagedUploadPart(
    val displayName: String,
    val mimeType: String,
    val bytes: ByteArray,
)

/**
 * Bounded-concurrency upload pipeline shared by the HTTP route and JVM tests: read multipart
 * bodies under [uploadPermits] to cap transient memory, then save/claim under [uploadMutex] so
 * the quota check and writes stay serialized. Any failure (including cancellation or response
 * failure) rolls back saved files, DB rows and ownership under [NonCancellable].
 */
internal suspend fun handleUploadRequest(
    uploadPermits: Semaphore,
    uploadMutex: Mutex,
    readParts: suspend () -> List<StagedUploadPart>,
    filesManager: FilesManager,
    context: Context,
    webFilesAccess: WebFilesAccess,
    respond: suspend (List<UploadedFileDto>) -> Unit,
) {
    val uploadedFiles = mutableListOf<UploadedFileDto>()
    val savedEntities = mutableListOf<ManagedFileEntity>()
    try {
        uploadPermits.withPermit {
            val parts = readParts()
            uploadMutex.withLock {
                var reservedBytes = filesManager.countChatFiles().second
                for (part in parts) {
                    WebUploadLimits.requireStorageCapacity(
                        existingBytes = reservedBytes,
                        incomingBytes = part.bytes.size.toLong(),
                        usableBytes = context.filesDir.usableSpace,
                    )
                    currentCoroutineContext().ensureActive()
                    val entity = withContext(NonCancellable) {
                        filesManager.saveUploadFromBytes(
                            bytes = part.bytes,
                            displayName = part.displayName,
                            mimeType = part.mimeType,
                        ).also { savedEntities += it }
                    }
                    currentCoroutineContext().ensureActive()
                    webFilesAccess.claimUpload(entity.relativePath)
                    reservedBytes += part.bytes.size.toLong()
                    uploadedFiles.add(entity.toUploadedFileDto(filesManager))
                }
            }
        }
        respond(uploadedFiles)
    } catch (error: Throwable) {
        val cleanupFailures = rollbackUploadedFiles(savedEntities, filesManager, webFilesAccess)
        cleanupFailures.forEach(error::addSuppressed)
        if (cleanupFailures.isNotEmpty()) {
            Logging.log(
                FILES_ROUTES_TAG,
                "upload rollback left ${cleanupFailures.size} cleanup failure(s): " +
                    cleanupFailures.joinToString { failure ->
                        failure.message ?: failure::class.simpleName.orEmpty().ifBlank { "unknown" }
                    },
            )
        }
        throw error
    }
}

private suspend fun readUploadParts(call: ApplicationCall): List<StagedUploadPart> {
    val multipart = call.receiveMultipart()
    val parts = mutableListOf<StagedUploadPart>()
    var fileCount = 0
    var remaining = WebUploadLimits.MAX_BYTES_PER_REQUEST
    while (true) {
        val part = multipart.readPart() ?: break
        try {
            when (part) {
                is PartData.FileItem -> {
                    fileCount += 1
                    WebUploadLimits.requireFileCount(fileCount)
                    val originalFileName = part.originalFileName
                        ?.takeIf { it.isNotBlank() }
                        ?: "file"
                    val displayName = sanitizeDisplayName(originalFileName)
                    val mimeType = part.contentType?.toString() ?: "application/octet-stream"
                    val bytes = readPartBytes(part, remaining)
                    if (bytes.isEmpty()) {
                        throw BadRequestException("Uploaded file is empty")
                    }
                    remaining -= bytes.size
                    parts += StagedUploadPart(displayName, mimeType, bytes)
                }

                else -> {
                    // Ignore non-file fields.
                }
            }
        } finally {
            part.dispose()
        }
    }
    if (parts.isEmpty()) {
        throw BadRequestException("No files uploaded")
    }
    return parts
}

private suspend fun rollbackUploadedFiles(
    savedEntities: List<ManagedFileEntity>,
    filesManager: FilesManager,
    webFilesAccess: WebFilesAccess,
): List<Throwable> = withContext(NonCancellable) {
    val failures = mutableListOf<Throwable>()
    val managerReleasesOwnership = filesManager.managesUploadOwnership()
    for (entity in savedEntities.asReversed()) {
        var deleted = false
        try {
            deleted = filesManager.delete(entity.id, deleteFromDisk = true)
            if (!deleted) {
                failures += IllegalStateException("Failed to roll back uploaded file ${entity.relativePath}")
            }
        } catch (t: Throwable) {
            failures += t
        }
        // FilesManager.delete already releases ownership when configured; still release from
        // the route when it is not, or when delete failed before reaching its release step.
        if (!managerReleasesOwnership || !deleted) {
            try {
                webFilesAccess.releaseUpload(entity.relativePath)
            } catch (t: Throwable) {
                failures += t
            }
        }
    }
    failures
}

internal fun parseFileId(rawId: String?): Long {
    val idParam = rawId ?: throw BadRequestException("Missing file id")
    return idParam.toLongOrNull()
        ?: throw BadRequestException("Invalid file id")
}

private suspend fun ApplicationCall.sendUpload(root: File, path: String, mime: String?) {
    val canonicalPath = normalizeUploadPath(path)
    val input = try {
        WorkspaceSafeFiles.openInputStreamNoFollow(root, canonicalPath)
    } catch (_: java.io.IOException) {
        throw NotFoundException(WEB_FILE_NOT_FOUND)
    } catch (_: IllegalArgumentException) {
        throw NotFoundException(WEB_FILE_NOT_FOUND)
    } catch (_: SecurityException) {
        throw NotFoundException(WEB_FILE_NOT_FOUND)
    }
    input.use { stream ->
        response.header("X-Content-Type-Options", "nosniff")
        response.header("Content-Security-Policy", "default-src 'none'; sandbox")
        val type = mime?.substringBefore(';')?.lowercase()
        if (type !in setOf("image/png", "image/jpeg", "image/gif", "image/webp", "audio/mpeg", "audio/wav", "audio/ogg", "video/mp4", "video/webm")) {
            response.header("Content-Disposition", "attachment")
            response.header("Content-Type", "application/octet-stream")
        } else {
            response.header("Content-Type", type!!)
        }
        respondOutputStream { stream.copyTo(this) }
    }
}

// GET /api/assets/{...} - Get file from app assets (static assets only, never filesDir)
fun Route.assetsRoutes(context: Context) {
    route("/assets") {
        get("/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?.takeIf { it.isNotEmpty() }
                ?: throw BadRequestException("Missing asset path")
            val canonicalPath = normalizeAssetPath(relativePath)

            val contentType = when (canonicalPath.substringAfterLast('.').lowercase()) {
                "jpg", "jpeg" -> ContentType.Image.JPEG
                "png" -> ContentType.Image.PNG
                "gif" -> ContentType.Image.GIF
                "webp" -> ContentType("image", "webp")
                "svg" -> ContentType.Image.SVG
                "json" -> ContentType.Application.Json
                "html" -> ContentType.Text.Html
                "txt" -> ContentType.Text.Plain
                else -> ContentType.Application.OctetStream
            }

            try {
                val inputStream = context.assets.open(canonicalPath)
                call.response.header("Content-Type", contentType.toString())
                call.respondOutputStream {
                    inputStream.use { it.copyTo(this) }
                }
            } catch (_: Exception) {
                throw NotFoundException("Asset not found")
            }
        }
    }
}

private suspend fun readPartBytes(part: PartData.FileItem, maxBytes: Int): ByteArray {
    val input = part.provider()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var totalBytes = 0

    while (true) {
        val read = input.readAvailable(buffer, 0, buffer.size)
        if (read <= 0) break

        totalBytes += read
        if (totalBytes > maxBytes) {
            throw BadRequestException("File too large: max ${maxBytes / (1024 * 1024)} MB")
        }

        output.write(buffer, 0, read)
    }

    return output.toByteArray()
}

private fun sanitizeDisplayName(fileName: String): String {
    val normalized = fileName.substringAfterLast('/').substringAfterLast('\\')
    return normalized
        .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
        .ifBlank { "file" }
}

private fun ManagedFileEntity.toUploadedFileDto(filesManager: FilesManager) = UploadedFileDto(
    id = id,
    url = fileUriString(filesManager.getFile(this)),
    fileName = displayName,
    mime = mimeType,
    size = sizeBytes,
)
