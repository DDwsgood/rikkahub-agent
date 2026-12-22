package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryToolUiTest {

    private class InMemoryMemoryDao : MemoryDAO {
        val rows = mutableMapOf<Int, MemoryEntity>()
        private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())
        private var nextId = 1
        var throwCancellationOnDelete = false

        private fun publish() {
            flow.value = rows.values.sortedBy { it.id }
        }

        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> =
            flow.map { list -> list.filter { it.assistantId == assistantId } }

        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> =
            rows.values.filter { it.assistantId == assistantId }.sortedBy { it.id }

        override suspend fun getAllMemories(): List<MemoryEntity> = rows.values.sortedBy { it.id }

        override suspend fun getMemoryById(id: Int): MemoryEntity? = rows[id]

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val id = nextId++
            rows[id] = memory.copy(id = id)
            publish()
            return id.toLong()
        }

        override suspend fun updateMemory(memory: MemoryEntity) {
            rows[memory.id] = memory
            publish()
        }

        override suspend fun deleteMemory(id: Int) {
            rows.remove(id)
            publish()
        }

        override suspend fun deleteOwnedMemory(id: Int, ownerId: String) {
            if (throwCancellationOnDelete) throw CancellationException("cancelled")
            check(rows[id]?.assistantId == ownerId) { "Memory record #$id not found" }
            deleteMemory(id)
        }

        override suspend fun deleteMemoriesOfAssistant(assistantId: String) {
            rows.entries.removeIf { it.value.assistantId == assistantId }
            publish()
        }
    }

    @Test
    fun `preview delete uses matching owner for global and bot-local memory`() = runBlocking {
        val dao = InMemoryMemoryDao()
        val repo = MemoryRepository(dao)
        val global = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "shared fact")
        val local = repo.addMemory(DEFAULT_ASSISTANT_ID.toString(), "local fact")

        assertFalse(
            "bot-local memory must not be deleted with the global owner default",
            deleteMemoryFromToolPreview(repo, local.id, MemoryRepository.GLOBAL_MEMORY_ID),
        )
        assertEquals("local fact", dao.rows[local.id]?.content)
        assertEquals(2, dao.rows.size)

        assertTrue(deleteMemoryFromToolPreview(repo, local.id, DEFAULT_ASSISTANT_ID.toString()))
        assertNull(dao.rows[local.id])
        assertTrue(deleteMemoryFromToolPreview(repo, global.id, MemoryRepository.GLOBAL_MEMORY_ID))
        assertTrue(dao.rows.isEmpty())
    }

    @Test
    fun `preview delete rethrows cancellation instead of reporting failure`() = runBlocking {
        val dao = InMemoryMemoryDao()
        val repo = MemoryRepository(dao)
        val memory = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "fact")
        dao.throwCancellationOnDelete = true

        val outcome = runCatching {
            deleteMemoryFromToolPreview(repo, memory.id, MemoryRepository.GLOBAL_MEMORY_ID)
        }
        assertTrue(outcome.exceptionOrNull() is CancellationException)
    }
}
