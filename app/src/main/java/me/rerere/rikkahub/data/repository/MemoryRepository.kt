package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import java.util.concurrent.atomic.AtomicLong

fun Settings.mainMemoryOwner(): String {
    val bot = assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID } ?: getCurrentAssistant()
    return if (bot.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else bot.id.toString()
}

class MemoryRepository(private val memoryDAO: MemoryDAO) {
    private val versionCounter = AtomicLong(0L)

    /** Monotonic counter bumped on every mutation so prefix caches invalidate immediately. */
    fun currentVersion(): Long = versionCounter.get()

    companion object {
        const val GLOBAL_MEMORY_ID = "__global__"
    }

    private fun MemoryEntity.toModel(): AssistantMemory = AssistantMemory(
        id = id,
        content = content,
        category = category.ifBlank { "preferences" },
        pinned = pinned,
        updatedAtMs = updatedAtMs,
        sourceTaskId = sourceTaskId,
    )

    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<AssistantMemory>> =
        memoryDAO.getMemoriesOfAssistantFlow(assistantId)
            .map { entities -> entities.map { it.toModel() } }

    suspend fun getMemoriesOfAssistant(assistantId: String): List<AssistantMemory> =
        memoryDAO.getMemoriesOfAssistant(assistantId).map { it.toModel() }

    fun getGlobalMemoriesFlow(): Flow<List<AssistantMemory>> =
        memoryDAO.getMemoriesOfAssistantFlow(GLOBAL_MEMORY_ID)
            .map { entities -> entities.map { it.toModel() } }

    suspend fun getGlobalMemories(): List<AssistantMemory> =
        memoryDAO.getMemoriesOfAssistant(GLOBAL_MEMORY_ID).map { it.toModel() }

    suspend fun deleteMemoriesOfAssistant(assistantId: String) {
        memoryDAO.deleteMemoriesOfAssistant(assistantId)
        versionCounter.incrementAndGet()
    }

    suspend fun updateContent(
        id: Int,
        content: String,
        category: String? = null,
        pinned: Boolean? = null,
    ): AssistantMemory {
        val old = memoryDAO.getMemoryById(id) ?: error("Memory record #$id not found")
        val newMemory = old.copy(
            content = content,
            category = category?.takeIf { it.isNotBlank() } ?: old.category,
            pinned = pinned ?: old.pinned,
            updatedAtMs = System.currentTimeMillis(),
        )
        memoryDAO.updateMemory(newMemory)
        versionCounter.incrementAndGet()
        return newMemory.toModel()
    }

    suspend fun addMemory(
        assistantId: String,
        content: String,
        category: String = "preferences",
        pinned: Boolean = false,
        sourceTaskId: String? = null,
    ): AssistantMemory {
        val now = System.currentTimeMillis()
        val entity = MemoryEntity(
            assistantId = assistantId,
            content = content,
            category = category.ifBlank { "preferences" },
            pinned = pinned,
            updatedAtMs = now,
            sourceTaskId = sourceTaskId,
        )
        val newId = memoryDAO.insertMemory(entity).toInt()
        versionCounter.incrementAndGet()
        return entity.copy(id = newId).toModel()
    }

    suspend fun deleteMemory(id: Int) {
        memoryDAO.deleteMemory(id)
        versionCounter.incrementAndGet()
    }

    /**
     * One-time Bot migration: merges all per-assistant memories into [GLOBAL_MEMORY_ID]
     * with exact-text deduplication while preserving existing global entries.
     */
    suspend fun unifyAllMemoriesToGlobal(): Int {
        val all = memoryDAO.getAllMemories()
        val globalNormalized = all
            .filter { it.assistantId == GLOBAL_MEMORY_ID }
            .map { it.content.trim().lowercase() }
            .toMutableSet()
        var migrated = 0
        all.filter { it.assistantId != GLOBAL_MEMORY_ID }.forEach { legacy ->
            val key = legacy.content.trim().lowercase()
            if (key.isNotEmpty() && globalNormalized.add(key)) {
                memoryDAO.updateMemory(
                    legacy.copy(
                        assistantId = GLOBAL_MEMORY_ID,
                        updatedAtMs = legacy.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    )
                )
                migrated++
            } else {
                memoryDAO.deleteMemory(legacy.id)
            }
        }
        versionCounter.incrementAndGet()
        return migrated
    }
}
