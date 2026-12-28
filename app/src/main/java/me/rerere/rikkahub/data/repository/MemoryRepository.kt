package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.SearchIndexMaintenance
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import java.util.concurrent.atomic.AtomicLong

private const val MEMORY_TAG = "MemoryRepository"

fun Settings.mainMemoryOwner(): String {
    val bot = assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
        ?: assistants.firstOrNull()
    return if (bot == null || bot.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else bot.id.toString()
}

class MemoryRepository(
    private val memoryDAO: MemoryDAO,
    private val messageFtsManager: MessageFtsManager? = null,
    private val database: RoomDatabase? = null,
    private val searchIndexMaintenance: SearchIndexMaintenance? = null,
) {
    private val batchMutex = Mutex()

    private suspend fun indexMemorySearch(memoryId: Int) {
        val fts = messageFtsManager ?: return
        val maintenance = searchIndexMaintenance
        if (maintenance != null) {
            maintenance.withIndexRecovery(Unit) { fts.indexMemory(memoryId) }
        } else {
            fts.indexMemory(memoryId)
        }
    }

    private suspend fun syncAllMemoriesSearch() {
        val fts = messageFtsManager ?: return
        val maintenance = searchIndexMaintenance
        if (maintenance != null) {
            maintenance.withIndexRecovery(Unit) { fts.syncAllMemories() }
        } else {
            fts.syncAllMemories()
        }
    }

    /**
     * Runs a multi-step memory mutation atomically. With a real Room database the block runs in
     * a single DB transaction; without one (JVM unit tests / fakes) the caller-supplied
     * compensation closure restores the pre-batch state on failure. Serialised so two concurrent
     * batches cannot interleave their reads/edits/deletes.
     */
    internal suspend fun <T> runAtomicBatch(
        compensate: suspend () -> Unit,
        block: suspend () -> T,
    ): T = batchMutex.withLock {
        val db = database
        if (db != null) {
            db.withTransaction { block() }
        } else {
            try {
                block()
            } catch (t: Throwable) {
                withContext(NonCancellable) {
                    runCatching { compensate() }
                }
                throw t
            }
        }
    }

    /** Re-indexes the supplied memory ids after a batch commit (never inside a DB transaction). */
    internal suspend fun reindexMemories(ids: Set<Int>) {
        val fts = messageFtsManager ?: return
        if (ids.isEmpty()) return
        val maintenance = searchIndexMaintenance
        if (maintenance == null) {
            ids.forEach { id -> runCatching { fts.indexMemory(id) } }
            return
        }
        maintenance.withIndexRecovery(Unit) {
            ids.forEach { id ->
                try {
                    fts.indexMemory(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SQLiteDatabaseCorruptException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(MEMORY_TAG, "reindexMemories: failed to index memory #$id", e)
                }
            }
        }
    }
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
        syncAllMemoriesSearch()
    }

    suspend fun updateContent(
        id: Int,
        content: String,
        category: String? = null,
        pinned: Boolean? = null,
        expectedOwnerId: String = GLOBAL_MEMORY_ID,
        indexSearch: Boolean = true,
    ): AssistantMemory {
        val newMemory = memoryDAO.updateContent(id, expectedOwnerId, content, category, pinned)
        versionCounter.incrementAndGet()
        if (indexSearch) indexMemorySearch(id)
        return newMemory.toModel()
    }

    suspend fun addMemory(
        assistantId: String,
        content: String,
        category: String = "preferences",
        pinned: Boolean = false,
        sourceTaskId: String? = null,
        indexSearch: Boolean = true,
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
        if (indexSearch) indexMemorySearch(newId)
        return entity.copy(id = newId).toModel()
    }

    suspend fun deleteMemory(
        id: Int,
        expectedOwnerId: String = GLOBAL_MEMORY_ID,
        indexSearch: Boolean = true,
    ) {
        memoryDAO.deleteOwnedMemory(id, expectedOwnerId)
        versionCounter.incrementAndGet()
        if (indexSearch) indexMemorySearch(id)
    }

    /**
     * Re-inserts (or updates) a memory with its ORIGINAL id so rollback of a delete+edit batch
     * preserves ids referenced elsewhere (favorites, task links, later operations).
     */
    internal suspend fun restoreMemory(
        id: Int,
        assistantId: String,
        content: String,
        category: String,
        pinned: Boolean,
        sourceTaskId: String?,
        updatedAtMs: Long,
        indexSearch: Boolean = true,
    ): AssistantMemory {
        val entity = MemoryEntity(
            id = id,
            assistantId = assistantId,
            content = content,
            category = category.ifBlank { "preferences" },
            pinned = pinned,
            updatedAtMs = updatedAtMs,
            sourceTaskId = sourceTaskId,
        )
        val existing = memoryDAO.getMemoryById(id)
        if (existing != null) {
            memoryDAO.updateMemory(entity)
        } else {
            memoryDAO.insertMemory(entity)
        }
        versionCounter.incrementAndGet()
        if (indexSearch) indexMemorySearch(id)
        return entity.toModel()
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
        syncAllMemoriesSearch()
        return migrated
    }
}
