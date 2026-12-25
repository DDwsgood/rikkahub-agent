package me.rerere.rikkahub.data.repository

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class Wave2RepositoryCleanupTest {

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `task artifact delete removes rows and staged files without following symlinks`() = runBlocking {
        val dao = RecordingTaskArtifactDao()
        val root = temporary.newFolder("artifacts")
        val outside = temporary.newFolder("outside")
        val outsideFile = File(outside, "keep.txt").apply { writeText("keep") }
        val taskId = Uuid.random()
        val taskDir = File(root, taskId.toString())
        File(taskDir, "nested").mkdirs()
        File(taskDir, "nested/report.txt").writeText("data")
        Files.createSymbolicLink(File(taskDir, "link").toPath(), outside.toPath())

        val repo = TaskArtifactRepository(dao, managedArtifactsRoot = root)
        repo.deleteForTask(taskId)

        assertEquals(listOf(taskId.toString()), dao.deletedTasks)
        assertFalse("task artifact directory removed", taskDir.exists())
        assertTrue("symlink target outside root must survive", outsideFile.isFile)
        assertEquals("keep", outsideFile.readText())
    }

    @Test
    fun `memory mutations require matching owner and default to global library`() = runBlocking {
        val dao = InMemoryMemoryDao()
        val repo = MemoryRepository(dao)
        val global = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "global note")
        val other = repo.addMemory("other-owner", "other note")

        assertThrows(IllegalStateException::class.java) {
            runBlocking { repo.deleteMemory(other.id) }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { repo.updateContent(other.id, "hacked") }
        }
        assertEquals("other note", dao.getMemoryById(other.id)!!.content)

        val updated = repo.updateContent(global.id, "updated global")
        assertEquals("updated global", updated.content)
        repo.deleteMemory(global.id)
        assertTrue(repo.getGlobalMemories().isEmpty())
        assertEquals(1, repo.getMemoriesOfAssistant("other-owner").size)
    }

    private class RecordingTaskArtifactDao : TaskArtifactDao {
        val deletedTasks = mutableListOf<String>()
        override suspend fun upsert(artifact: TaskArtifactEntity) {}
        override suspend fun upsertAll(artifacts: List<TaskArtifactEntity>) {}
        override suspend fun getById(id: String): TaskArtifactEntity? = null
        override fun observeById(id: String): Flow<TaskArtifactEntity?> = MutableStateFlow(null)
        override suspend fun listForTask(taskConversationId: String): List<TaskArtifactEntity> = emptyList()
        override fun observeForTask(taskConversationId: String): Flow<List<TaskArtifactEntity>> = MutableStateFlow(emptyList())
        override fun observeRecentMeta(limit: Int): Flow<List<TaskArtifactMetaRow>> = MutableStateFlow(emptyList())
        override fun observeCountsByTask(): Flow<List<me.rerere.rikkahub.data.db.dao.TaskArtifactCountRow>> = MutableStateFlow(emptyList())
        override suspend fun deleteById(id: String) {}
        override suspend fun deleteForTask(taskConversationId: String) {
            deletedTasks.add(taskConversationId)
        }
    }

    private class InMemoryMemoryDao : MemoryDAO {
        private val rows = mutableMapOf<Int, MemoryEntity>()
        private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())
        private var nextId = 1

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

        override suspend fun deleteMemoriesOfAssistant(assistantId: String) {
            rows.entries.removeIf { it.value.assistantId == assistantId }
            publish()
        }
    }
}
