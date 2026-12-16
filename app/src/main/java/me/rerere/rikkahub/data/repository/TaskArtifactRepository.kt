package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import java.io.File
import kotlin.uuid.Uuid

class TaskArtifactRepository(
    private val dao: TaskArtifactDao,
    private val managedArtifactsRoot: File? = null,
) {
    suspend fun save(artifact: TaskArtifact) {
        dao.upsert(artifact.toEntity())
    }

    suspend fun saveAll(artifacts: List<TaskArtifact>) {
        if (artifacts.isEmpty()) return
        dao.upsertAll(artifacts.map { it.toEntity() })
    }

    suspend fun getById(id: String): TaskArtifact? =
        dao.getById(id)?.toModel()

    fun observeById(id: String): Flow<TaskArtifact?> =
        dao.observeById(id).map { it?.toModel() }

    suspend fun listForTask(taskConversationId: Uuid): List<TaskArtifact> =
        dao.listForTask(taskConversationId.toString()).map { it.toModel() }

    fun observeForTask(taskConversationId: Uuid): Flow<List<TaskArtifact>> =
        dao.observeForTask(taskConversationId.toString()).map { list -> list.map { it.toModel() } }

    fun observeRecent(limit: Int = 40): Flow<List<TaskArtifact>> =
        dao.observeRecent(limit).map { list -> list.map { it.toModel() } }

    /** Lightweight recent list omitting large HTML/text `content` blobs. */
    fun observeRecentMeta(limit: Int = 40): Flow<List<TaskArtifact>> =
        dao.observeRecentMeta(limit).map { list -> list.map { it.toModel() } }

    suspend fun deleteForTask(taskConversationId: Uuid) {
        dao.deleteForTask(taskConversationId.toString())
        managedArtifactsRoot?.let { root ->
            runCatching { File(root, taskConversationId.toString()).deleteRecursively() }
        }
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
    )
}
