package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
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
) {
    suspend fun save(artifact: TaskArtifact) {
        dao.upsert(artifact.toEntity())
        messageFtsManager?.indexTaskArtifacts(artifact.taskConversationId.toString())
    }


    suspend fun saveAll(artifacts: List<TaskArtifact>) {
        if (artifacts.isEmpty()) return
        dao.upsertAll(artifacts.map { it.toEntity() })
        artifacts.map { it.taskConversationId.toString() }.distinct().forEach { taskId ->
            messageFtsManager?.indexTaskArtifacts(taskId)
        }
    }

    suspend fun getById(id: String): TaskArtifact? =
        dao.getById(id)?.toModel()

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
        messageFtsManager?.indexTaskArtifacts(artifact.taskConversationId.toString())
    }

    suspend fun deleteForTask(taskConversationId: Uuid) {
        deleteRowsForTask(taskConversationId)
        deleteStagedFilesForTask(taskConversationId)
        messageFtsManager?.indexTaskArtifacts(taskConversationId.toString())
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
