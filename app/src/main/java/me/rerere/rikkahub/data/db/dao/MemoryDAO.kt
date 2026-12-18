package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.MemoryEntity

@Dao
interface MemoryDAO {
    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId")
    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity")
    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memoryentity")
    suspend fun getAllMemories(): List<MemoryEntity>

    @Query("SELECT * FROM memoryentity WHERE id = :id")
    suspend fun getMemoryById(id: Int): MemoryEntity?

    @Insert
    suspend fun insertMemory(memory: MemoryEntity): Long

    @Update
    suspend fun updateMemory(memory: MemoryEntity)

    @Query("DELETE FROM memoryentity WHERE id = :id")
    suspend fun deleteMemory(id: Int)

    // Keep owner validation and mutation atomic, including during a migration to global memory.
    @Transaction
    suspend fun updateContent(
        id: Int,
        expectedOwnerId: String?,
        content: String,
        category: String?,
        pinned: Boolean?,
    ): MemoryEntity {
        val old = getMemoryById(id)?.takeIf { expectedOwnerId == null || it.assistantId == expectedOwnerId }
            ?: error("Memory record #$id not found")
        val updated = old.copy(
            content = content,
            category = category?.takeIf { it.isNotBlank() } ?: old.category,
            pinned = pinned ?: old.pinned,
            updatedAtMs = System.currentTimeMillis(),
        )
        updateMemory(updated)
        return updated
    }

    @Transaction
    suspend fun deleteOwnedMemory(id: Int, ownerId: String) {
        check(getMemoryById(id)?.assistantId == ownerId) { "Memory record #$id not found" }
        deleteMemory(id)
    }

    @Query("DELETE FROM memoryentity WHERE assistant_id = :assistantId")
    suspend fun deleteMemoriesOfAssistant(assistantId: String)
}
