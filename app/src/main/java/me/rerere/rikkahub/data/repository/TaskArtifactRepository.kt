package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.isExposedReadableArtifact
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.files.decodeBoundedUtf8
import me.rerere.rikkahub.data.files.readBoundedBytes
import me.rerere.workspace.WorkspaceSafeFiles
import java.io.File
import kotlin.uuid.Uuid

data class RecentArtifactMeta(
    val artifact: TaskArtifact,
    val hasInlineContent: Boolean,
)

class TaskArtifactRepository(
    private val dao: TaskArtifactDao,
    private val managedArtifactsRoot: File? = null,
    private val messageFtsManager: MessageFtsManager? = null,
    private val searchIndexMaintenance: SearchIndexMaintenance? = null,
) {
    private suspend fun indexTaskArtifactsSearch(taskConversationId: String) {
        val fts = messageFtsManager ?: return
        val maintenance = searchIndexMaintenance
        if (maintenance != null) {
            maintenance.withIndexRecovery(Unit) { fts.indexTaskArtifacts(taskConversationId) }
        } else {
            fts.indexTaskArtifacts(taskConversationId)
        }
    }

    suspend fun save(artifact: TaskArtifact) {
        dao.upsert(artifact.toEntity())
        indexTaskArtifactsSearch(artifact.taskConversationId.toString())
    }


    suspend fun saveAll(artifacts: List<TaskArtifact>) {
        if (artifacts.isEmpty()) return
        dao.upsertAll(artifacts.map { it.toEntity() })
        val taskIds = artifacts.map { it.taskConversationId.toString() }.distinct()
        val fts = messageFtsManager ?: return
        val maintenance = searchIndexMaintenance
        if (maintenance != null) {
            maintenance.withIndexRecovery(Unit) {
                taskIds.forEach { taskId -> fts.indexTaskArtifacts(taskId) }
            }
        } else {
            taskIds.forEach { taskId -> fts.indexTaskArtifacts(taskId) }
        }
    }

    suspend fun getById(id: String): TaskArtifact? =
        dao.getById(id)?.toModel()

    /** A parent receives only the text explicitly staged for it, never the original file. */
    suspend fun getForWidget(id: String, viewer: Uuid, sessions: TaskSessionRepository): TaskArtifact? {
        val artifact = getById(id) ?: return null
        if (artifact.taskConversationId == viewer) return artifact
        if (!isExposedReadableArtifact(artifact)) return null
        if (sessions.getById(artifact.taskConversationId)?.parentConversationId != viewer) return null
        return artifact.copy(uriOrPath = null)
    }

    /** Never resolve a widget's path against a default workspace or an arbitrary content URI. */
    internal suspend fun readWidgetText(id: String, viewer: Uuid, sessions: TaskSessionRepository): Pair<String?, String?> {
        val artifact = getForWidget(id, viewer, sessions) ?: return null to null
        val hint = artifact.mimeType ?: artifact.uriOrPath
        artifact.content?.takeIf { it.isNotBlank() }?.let { return it to hint }
        val root = managedArtifactsRoot ?: return null to hint
        val path = artifact.uriOrPath?.let { File(it).toPath().normalize() } ?: return null to hint
        val taskDir = root.toPath().resolve(viewer.toString()).normalize()
        if (!path.startsWith(taskDir) || path == taskDir) return null to hint
        return withContext(Dispatchers.IO) {
            val relative = root.toPath().relativize(path).toString()
            val (bytes, truncated) = WorkspaceSafeFiles.openInputStreamNoFollow(root, relative).use {
                readBoundedBytes(it, 512 * 1024)
            }
            if (truncated || bytes.any { it == 0.toByte() }) null to hint
            else decodeBoundedUtf8(bytes, false) to hint
        }
    }

    fun observeById(id: String): Flow<TaskArtifact?> =
        dao.observeById(id).map { it?.toModel() }

    suspend fun listForTask(taskConversationId: Uuid): List<TaskArtifact> =
        dao.listForTask(taskConversationId.toString()).map { it.toModel() }

    fun observeForTask(taskConversationId: Uuid): Flow<List<TaskArtifact>> =
        dao.observeForTask(taskConversationId.toString()).map { list -> list.map { it.toModel() } }

    /** Lightweight recent list omitting large HTML/text `content` blobs. */
    fun observeRecentMeta(limit: Int = 40): Flow<List<TaskArtifact>> =
        dao.observeRecentMeta(limit).map { list -> list.map { it.toModel() } }

    /** Lightweight recent list paired with a boolean indicating whether inline `content` is present. */
    fun observeRecentMetaWithContentFlag(limit: Int = 40): Flow<List<RecentArtifactMeta>> =
        dao.observeRecentMeta(limit).map { list ->
            list.map { row -> RecentArtifactMeta(artifact = row.toModel(), hasInlineContent = row.hasContent) }
        }

    /** Reactive map of artifact counts keyed by task conversation ID. */
    fun observeCountsByTask(): Flow<Map<Uuid, Int>> =
        dao.observeCountsByTask().map { rows ->
            buildMap(rows.size) {
                rows.forEach { row ->
                    runCatching { Uuid.parse(row.taskConversationId) }.getOrNull()?.let { id ->
                        put(id, row.count)
                    }
                }
            }
        }

    /** Deletes only the artifact rows (safe inside an enclosing Room transaction). */
    suspend fun deleteRowsForTask(taskConversationId: Uuid) {
        dao.deleteForTask(taskConversationId.toString())
    }

    /**
     * Deletes staged artifact files for a task without following symlinks. Kept separate from
     * [deleteRowsForTask] so callers can commit the DB delete before touching the filesystem.
     */
    suspend fun deleteStagedFilesForTask(taskConversationId: Uuid) = withContext(Dispatchers.IO) {
        val root = managedArtifactsRoot ?: return@withContext
        val rootPath = root.toPath()
        val target = File(root, taskConversationId.toString())
        val targetPath = target.toPath()
        // Guard against a malformed caller id escaping the managed artifacts directory.
        if (targetPath.normalize().parent?.normalize() != rootPath.normalize()) {
            Logging.log(TAG, "Refusing to delete artifact directory outside root: $target")
            return@withContext
        }
        if (!WorkspaceSafeFiles.deleteRecursivelyNoFollow(target)) {
            Logging.log(TAG, "Failed to delete staged artifact directory: $target")
        }
    }

    suspend fun deleteById(artifact: TaskArtifact) {
        dao.deleteById(artifact.id)
        val rawPath = artifact.uriOrPath?.trim().orEmpty()
        val root = managedArtifactsRoot
        if (root != null && rawPath.startsWith("/")) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val rootPath = root.toPath().normalize()
                    val candidate = File(rawPath).toPath().normalize()
                    if (candidate.startsWith(rootPath) && candidate != rootPath) {
                        WorkspaceSafeFiles.deleteRecursivelyNoFollow(candidate.toFile())
                    }
                }
            }
        }
        indexTaskArtifactsSearch(artifact.taskConversationId.toString())
    }

    suspend fun deleteForTask(taskConversationId: Uuid) {
        deleteRowsForTask(taskConversationId)
        deleteStagedFilesForTask(taskConversationId)
        indexTaskArtifactsSearch(taskConversationId.toString())
    }

    private fun TaskArtifact.toEntity(): TaskArtifactEntity = TaskArtifactEntity(
        id = id,
        taskConversationId = taskConversationId.toString(),
        type = type.wire,
        title = title,
        description = description,
        uriOrPath = uriOrPath,
        content = content,
        mimeType = mimeType,
        createdAtMs = createdAtMs,
        exposeToParent = exposeToParent,
    )

    private fun TaskArtifactEntity.toModel(): TaskArtifact = TaskArtifact(
        id = id,
        taskConversationId = Uuid.parse(taskConversationId),
        type = ArtifactType.fromWire(type),
        title = title,
        description = description,
        uriOrPath = uriOrPath,
        content = content,
        mimeType = mimeType,
        createdAtMs = createdAtMs,
        exposeToParent = exposeToParent,
    )

    private fun TaskArtifactMetaRow.toModel(): TaskArtifact = TaskArtifact(
        id = id,
        taskConversationId = Uuid.parse(taskConversationId),
        type = ArtifactType.fromWire(type),
        title = title,
        description = description,
        uriOrPath = uriOrPath,
        content = null,
        mimeType = mimeType,
        createdAtMs = createdAtMs,
        exposeToParent = exposeToParent,
    )

    companion object {
        private const val TAG = "TaskArtifactRepository"
    }
}
