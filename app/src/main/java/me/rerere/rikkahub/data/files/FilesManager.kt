package me.rerere.rikkahub.data.files

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.net.GuardedImageNetwork
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.detectImageFileFormat
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.readFileHeader
import me.rerere.rikkahub.utils.getActivity
import me.rerere.workspace.WorkspaceSafeFiles
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
    private val webFileOwnershipStore: WebFileOwnershipStore? = null,
) {
    companion object {
        private const val TAG = "FilesManager"
    }

    /** App-private files root, used by Web file reference matching. */
    internal fun filesDir(): File = context.filesDir

    /** True when delete() already releases Web upload ownership itself. */
    internal fun managesUploadOwnership(): Boolean = webFileOwnershipStore != null

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val leafName = buildUuidFileName(resolvedName, resolvedMime)
        val input = context.contentResolver.openInputStream(uri) ?: ByteArrayInputStream(ByteArray(0))
        val written = input.use { stream ->
            WorkspaceSafeFiles.importStreamNoFollowWithMeta(
                root = context.filesDir,
                relPath = "$folder/$leafName",
                inputStream = stream,
                maxBytes = Long.MAX_VALUE,
            )
        }
        saveWrittenManagedFile(
            folder = folder,
            written = written,
            displayName = resolvedName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val leafName = buildUuidFileName(displayName, mimeType)
        val written = WorkspaceSafeFiles.importStreamNoFollowWithMeta(
            root = context.filesDir,
            relPath = "$folder/$leafName",
            inputStream = ByteArrayInputStream(bytes),
            maxBytes = bytes.size.toLong(),
        )
        saveWrittenManagedFile(
            folder = folder,
            written = written,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val leafName = buildUuidFileName(displayName, mimeType)
        val written = WorkspaceSafeFiles.importStreamNoFollowWithMeta(
            root = context.filesDir,
            relPath = "$folder/$leafName",
            inputStream = ByteArrayInputStream(bytes),
            maxBytes = bytes.size.toLong(),
        )
        saveWrittenManagedFile(
            folder = folder,
            written = written,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    private suspend fun saveWrittenManagedFile(
        folder: String,
        written: WorkspaceSafeFiles.WriteResult,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        return try {
            createManagedFileEntity(
                folder = folder,
                file = written.file,
                displayName = displayName,
                mimeType = mimeType,
            )
        } catch (e: Throwable) {
            deleteWrittenNoFollow(folder, written.leafName)
            throw e
        }
    }

    private fun deleteWrittenNoFollow(folder: String, leafName: String) {
        runCatching {
            WorkspaceSafeFiles.deleteChildInRootNoFollow(
                root = context.filesDir,
                relPath = "$folder/$leafName",
                recursive = false,
            )
        }
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

    fun createChatFilesByContents(uris: List<Uri>): List<Uri> {
        val newUris = mutableListOf<Uri>()
        uris.forEach { uri ->
            runCatching {
                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)
                val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Failed to open input stream for $uri")
                val written = inputStream.use { stream ->
                    WorkspaceSafeFiles.importStreamNoFollowWithMeta(
                        root = context.filesDir,
                        relPath = "${FileFolders.UPLOAD}/$fileName",
                        inputStream = stream,
                        maxBytes = Long.MAX_VALUE,
                    )
                }
                val file = written.file
                val guessedMime = sourceMime ?: guessMimeType(file, sourceName)
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = sourceName,
                    mimeType = guessedMime
                )
                newUris.add(file.toUri())
            }.onFailure {
                it.printStackTrace()
                Log.e(TAG, "createChatFilesByContents: Failed to save file from $uri", it)
                Logging.log(
                    TAG,
                    "createChatFilesByContents: Failed to save file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
        return newUris
    }

    fun createChatFilesByByteArrays(byteArrays: List<ByteArray>): List<Uri> {
        val newUris = mutableListOf<Uri>()
        byteArrays.forEach { byteArray ->
            val fileName = buildUuidFileName(displayName = "image.png", mimeType = "image/png")
            val written = WorkspaceSafeFiles.importStreamNoFollowWithMeta(
                root = context.filesDir,
                relPath = "${FileFolders.UPLOAD}/$fileName",
                inputStream = ByteArrayInputStream(byteArray),
                maxBytes = byteArray.size.toLong(),
            )
            val file = written.file
            trackManagedFile(
                folder = FileFolders.UPLOAD,
                file = file,
                displayName = "image.png",
                mimeType = "image/png"
            )
            newUris.add(file.toUri())
        }
        return newUris
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        withContext(Dispatchers.IO) {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Image -> {
                            if (part.url.startsWith("data:image")) {
                                val sourceByteArray = Base64.decode(part.url.substringAfter("base64,").toByteArray())
                                val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size)
                                val byteArray = FileUtils.compressBitmapToPng(bitmap)
                                val urls = createChatFilesByByteArrays(listOf(byteArray))
                                Log.i(
                                    TAG,
                                    "convertBase64ImagePartToLocalFile: convert base64 img to ${urls.joinToString(", ")}"
                                )
                                part.copy(
                                    url = urls.first().toString(),
                                )
                            } else {
                                part
                            }
                        }

                        else -> part
                    }
                }
            )
        }

    fun deleteChatFiles(uris: List<Uri>) {
        val filePaths = uris.mapNotNull { uri ->
            if (!uri.toString().startsWith("file:")) return@mapNotNull null
            runCatching { uri.toFile().absolutePath }.getOrNull()
        }
        val relativePaths = deleteChatFilePaths(context.filesDir, filePaths)
        if (relativePaths.isNotEmpty()) {
            appScope.launch(Dispatchers.IO) {
                val failures = mutableListOf<Throwable>()
                relativePaths.forEach { path ->
                    try {
                        repository.deleteByPath(path)
                    } catch (t: Throwable) {
                        failures += t
                    }
                    if (path.startsWith("${FileFolders.UPLOAD}/")) {
                        try {
                            webFileOwnershipStore?.release(path)
                        } catch (t: Throwable) {
                            failures += t
                        }
                    }
                }
                if (failures.isNotEmpty()) {
                    Logging.log(
                        TAG,
                        "deleteChatFiles: cleanup failures=${failures.joinToString { it.shortDiagnostic() }}",
                    )
                }
            }
        }
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            return@withContext Pair(0, 0)
        }
        val files = dir.listFiles() ?: return@withContext Pair(0, 0)
        val count = files.size
        val size = files.sumOf { it.length() }
        Pair(count, size)
    }

    fun createChatTextFile(text: String): UIMessagePart.Document {
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val bytes = text.toByteArray(Charsets.UTF_8)
        val written = WorkspaceSafeFiles.importStreamNoFollowWithMeta(
            root = context.filesDir,
            relPath = "${FileFolders.UPLOAD}/$fileName",
            inputStream = ByteArrayInputStream(bytes),
            maxBytes = bytes.size.toLong(),
        )
        val file = written.file
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        return UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun getImagesDir(): File {
        val dir = context.filesDir.resolve(FileFolders.IMAGES)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun createImageFileFromBase64(base64Data: String, filePath: String): File {
        val data = if (base64Data.startsWith("data:image")) {
            base64Data.substringAfter("base64,")
        } else {
            base64Data
        }

        val byteArray = Base64.decode(data.toByteArray())
        val file = File(filePath)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArray)
        return file
    }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        val activity = requireNotNull(activityContext.getActivity()) { "Activity not found" }
        val source = image.trim()
        suspend fun saveTempFile(write: suspend (File) -> Unit) {
            val temp = File.createTempFile("rikka_save_", ".img", activityContext.cacheDir)
            try {
                write(temp)
                activityContext.exportImageFile(activity, temp)
            } finally {
                runCatching { temp.delete() }
            }
        }
        when {
            source.startsWith("data:image", ignoreCase = true) -> {
                val header = source.substringBefore(',').lowercase()
                require(header.contains(";base64")) { "Unsupported data URI" }
                val payload = source.substringAfter(",", "")
                require(payload.length.toLong() <= (GuardedImageNetwork.MAX_SAVE_BYTES * 4 / 3 + 4)) {
                    "Image too large"
                }
                val bytes = Base64.decode(payload)
                require(bytes.isNotEmpty() && bytes.size.toLong() <= GuardedImageNetwork.MAX_SAVE_BYTES) {
                    "Image too large"
                }
                saveTempFile { temp ->
                    temp.writeBytes(bytes)
                    if (detectImageFileFormat(readFileHeader(temp, 1024)) == null) {
                        error("Unsupported image data")
                    }
                }
            }

            source.startsWith("file:") -> {
                val file = source.toUri().toFile()
                activityContext.exportImageFile(activity, file)
            }

            source.startsWith("/") -> {
                activityContext.exportImageFile(activity, File(source))
            }

            source.startsWith("http://", ignoreCase = true) ||
                source.startsWith("https://", ignoreCase = true) -> {
                saveTempFile { temp ->
                    withTimeout(60_000) {
                        GuardedImageNetwork.downloadToFile(source, temp)
                    }
                }
            }

            else -> error("Invalid image format")
        }
    }

    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): SyncResult = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val diskFiles = if (dir.exists()) {
            dir.listFiles()?.filter { it.isFile }
                ?: return@withContext SyncResult(inserted = 0, removed = 0)
        } else {
            emptyList()
        }

        // 磁盘 -> 数据库：补录尚未登记的文件
        var inserted = 0
        val diskRelativePaths = HashSet<String>()
        diskFiles.forEach { file ->
            val relativePath = "${folder}/${file.name}"
            diskRelativePaths.add(relativePath)
            val existing = repository.getByPath(relativePath)
            if (existing == null) {
                val now = System.currentTimeMillis()
                val displayName = file.name
                val mimeType = guessMimeType(file, displayName)
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                        updatedAt = now,
                    )
                )
                inserted += 1
            }
        }

        // 数据库 -> 磁盘：清理文件已不存在的孤儿记录
        var removed = 0
        repository.listByFolder(folder).first().forEach { entity ->
            if (entity.relativePath !in diskRelativePaths && !getFile(entity).isFile) {
                if (repository.deleteByPath(entity.relativePath) > 0) {
                    removed += 1
                }
                releaseUploadOwnership(entity.relativePath)
            }
        }
        if (folder == FileFolders.UPLOAD) {
            pruneUploadOwnership()
        }

        SyncResult(inserted = inserted, removed = removed)
    }

    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        // Keep the row when the file is still there: dropping it would report a deletion that
        // did not happen, and the next syncFolder would list the file again.
        if (deleteFromDisk && !deleteManagedFileNoFollow(File(context.filesDir, entity.folder), getFile(entity))) {
            return@withContext false
        }
        val rowDeleted = repository.deleteById(id) > 0
        if (rowDeleted || deleteFromDisk) {
            releaseUploadOwnership(entity.relativePath)
        }
        rowDeleted
    }

    suspend fun deleteAll(folder: String = FileFolders.UPLOAD): Boolean = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        // /upload and /tool_outputs are writable proot bind mounts; never traverse a symlinked root.
        if (Files.isSymbolicLink(dir.toPath())) {
            return@withContext false
        }
        val allDeletedFromDisk = deleteManagedFolderContentsNoFollow(dir)

        if (allDeletedFromDisk) {
            val entities = repository.listByFolder(folder).first()
            repository.deleteByFolder(folder)
            if (folder == FileFolders.UPLOAD) {
                entities.forEach { releaseUploadOwnership(it.relativePath) }
                pruneUploadOwnership()
            }
            return@withContext true
        }

        repository.listByFolder(folder).first().forEach { entity ->
            if (!getFile(entity).exists()) {
                repository.deleteById(entity.id)
                releaseUploadOwnership(entity.relativePath)
            }
        }
        if (folder == FileFolders.UPLOAD) {
            pruneUploadOwnership()
        }
        false
    }

    suspend fun deleteOlderThan(
        folder: String = FileFolders.UPLOAD,
        cutoffMillis: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        if (Files.isSymbolicLink(dir.toPath())) {
            return@withContext false
        }
        var allDeleted = true
        repository.listByFolder(folder).first()
            .filter { it.createdAt < cutoffMillis }
            .forEach { entity ->
                val file = getFile(entity)
                val deletedFromDisk = deleteManagedFileNoFollow(dir, file)

                if (deletedFromDisk) {
                    if (repository.deleteById(entity.id) == 0) {
                        allDeleted = false
                    }
                    releaseUploadOwnership(entity.relativePath)
                } else {
                    allDeleted = false
                }
            }
        if (folder == FileFolders.UPLOAD) {
            pruneUploadOwnership()
        }
        allDeleted
    }

    private suspend fun releaseUploadOwnership(relativePath: String) {
        val store = webFileOwnershipStore ?: return
        if (!relativePath.startsWith("${FileFolders.UPLOAD}/")) return
        runCatching { store.release(relativePath) }.onFailure { error ->
            Logging.log(
                TAG,
                "releaseUploadOwnership: failed for $relativePath: ${error.shortDiagnostic()}",
            )
        }
    }

    private suspend fun pruneUploadOwnership() {
        val store = webFileOwnershipStore ?: return
        runCatching { store.pruneMissing(context.filesDir) }.onFailure { error ->
            Logging.log(
                TAG,
                "pruneUploadOwnership: failed: ${error.shortDiagnostic()}",
            )
        }
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }.onFailure {
                Log.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    private fun getRelativePathInFilesDir(file: File): String? =
        FileUtils.getRelativePathInFilesDir(context.filesDir, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

data class SyncResult(
    val inserted: Int,
    val removed: Int,
)

private fun Throwable.shortDiagnostic(): String =
    message?.takeIf { it.isNotBlank() } ?: this::class.simpleName.orEmpty().ifBlank { "unknown" }

object FileFolders {
    const val UPLOAD = "upload"
    const val SKILLS = "skills"
    const val FONTS = "fonts"
    const val TOOL_OUTPUTS = "tool_outputs"
    const val IMAGES = "images"
    const val CHAT_DRAFTS = "chat_drafts"
    const val TASK_ARTIFACTS = "task_artifacts"
}

/**
 * Deletes a host-side file or directory tree without following symbolic links.
 * Returns false if the entry could not be fully removed; a missing entry counts as success.
 */
internal fun deleteHostEntryNoFollow(file: File): Boolean =
    runCatching { WorkspaceSafeFiles.deleteRecursivelyNoFollow(file) }.getOrDefault(false)

/** Deletes every supplied entry no-follow; returns false if any entry could not be removed. */
internal fun deleteHostEntriesNoFollow(entries: List<File>): Boolean {
    var allDeleted = true
    entries.forEach { entry ->
        if (!deleteHostEntryNoFollow(entry)) {
            allDeleted = false
        }
    }
    return allDeleted
}

/** Disk-deletion half of FilesManager.deleteAll: refuses a symlinked folder root. */
internal fun deleteManagedFolderContentsNoFollow(dir: File): Boolean {
    if (Files.isSymbolicLink(dir.toPath())) return false
    // Clear through a pinned SecureDirectoryStream instead of listFiles()+path deletes so a
    // concurrent swap of the writable bind-mount root cannot redirect traversal outside it.
    return runCatching { WorkspaceSafeFiles.clearDirectoryContentsNoFollow(dir) }.getOrDefault(false)
}

/** Disk-deletion half of FilesManager.deleteOlderThan: refuses a symlinked folder root. */
internal fun deleteManagedFileNoFollow(folderDir: File, file: File): Boolean {
    if (Files.isSymbolicLink(folderDir.toPath())) return false
    if (!Files.exists(folderDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        return !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
    val relativePath = relativePathInsideNoFollowLeaf(folderDir, file) ?: return false
    val deleted = runCatching {
        WorkspaceSafeFiles.deleteChildInRootNoFollow(
            root = folderDir,
            relPath = relativePath,
            recursive = true,
        )
    }.getOrDefault(false)
    if (deleted) return true
    // deleteOlderThan treats an already-missing file as deleted so its stale DB row is removed.
    return runCatching {
        WorkspaceSafeFiles.statEntryNoFollow(folderDir, relativePath)
        false
    }.getOrElse { error -> error is NoSuchFileException }
}

/**
 * Folders under `filesDir` that hold app-owned chat attachments and may therefore be removed
 * when a conversation/message stops referencing them. Everything else (workspace, shared
 * storage, other app data) is reference-only: never delete the underlying file.
 */
internal val MANAGED_CHAT_FILE_FOLDERS = setOf(FileFolders.UPLOAD, FileFolders.IMAGES)

/**
 * Returns [file]'s path relative to [rootDir] without following or resolving any symlinks
 * inside the path. `..` traversal is normalized before containment, and a canonical-root
 * fallback only handles platform root aliases (`/data/data` vs `/data/user/0`) when the
 * lexical path does not share the same root form.
 */
internal fun relativePathInsideNoFollowLeaf(rootDir: File, file: File): String? {
    val rawRoot = rootDir.toPath().toAbsolutePath().normalize()
    val rawFile = file.toPath().toAbsolutePath().normalize()
    if (rawFile.startsWith(rawRoot) && rawFile != rawRoot) {
        return rawRoot.relativize(rawFile).joinToString("/") { it.toString() }
    }
    val root = runCatching { rootDir.canonicalFile }.getOrNull()?.toPath()?.normalize() ?: return null
    val parent = file.parentFile ?: return null
    val canonicalParent = runCatching { parent.canonicalFile }.getOrNull()?.toPath() ?: return null
    val candidate = canonicalParent.resolve(file.name).normalize()
    if (!candidate.startsWith(root) || candidate == root) return null
    return root.relativize(candidate).joinToString("/") { it.toString() }
}

internal fun isManagedChatAttachmentPath(relativePath: String): Boolean {
    val top = relativePath.substringBefore('/', missingDelimiterValue = "")
    return top in MANAGED_CHAT_FILE_FOLDERS && relativePath.length > top.length + 1
}

internal fun deleteManagedChatAttachmentNoFollow(filesDir: File, relativePath: String): Boolean {
    if (!isManagedChatAttachmentPath(relativePath)) return false
    val folder = relativePath.substringBefore('/')
    val inner = relativePath.substringAfter('/')
    return runCatching {
        WorkspaceSafeFiles.deleteChildInRootNoFollow(
            root = File(filesDir, folder),
            relPath = inner,
            recursive = false,
        )
    }.getOrDefault(false)
}

/**
 * Disk + DB-reference half of [FilesManager.deleteChatFiles], separated from Android `Uri`
 * so JVM tests exercise the same ownership/whitelist rules. Only files inside
 * [MANAGED_CHAT_FILE_FOLDERS] are unlinked (no-follow, pinned); other files under `filesDir`
 * only contribute their relative path for ManagedFile row cleanup.
 */
internal fun deleteChatFilePaths(filesDir: File, filePaths: List<String>): Set<String> {
    val relativePaths = mutableSetOf<String>()
    filePaths.forEach { path ->
        val file = File(path)
        val relativePath = relativePathInsideNoFollowLeaf(filesDir, file) ?: return@forEach
        relativePaths.add(relativePath)
        if (isManagedChatAttachmentPath(relativePath)) {
            deleteManagedChatAttachmentNoFollow(filesDir, relativePath)
        }
    }
    return relativePaths
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)
