package me.rerere.rikkahub.workflow.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity
import me.rerere.rikkahub.workflow.model.WorkflowJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression test for review R7: toggling a workflow must keep the row column and the
 * canonical `definitionJson` in sync so [WorkflowRepository.Loaded.definition].enabled
 * always matches the real persisted state.
 */
class WorkflowRepositorySetEnabledTest {

    private class InMemoryWorkflowDao : WorkflowDao {
        private val rows = MutableStateFlow<Map<String, WorkflowEntity>>(emptyMap())

        override fun observeAll(): Flow<List<WorkflowEntity>> =
            rows.map { it.values.sortedBy { row -> row.name.lowercase() } }

        override suspend fun listAll(): List<WorkflowEntity> =
            rows.value.values.sortedBy { it.name.lowercase() }

        override suspend fun listEnabled(): List<WorkflowEntity> =
            rows.value.values.filter { it.enabled }.sortedBy { it.name.lowercase() }

        override suspend fun getById(id: String): WorkflowEntity? = rows.value[id]

        override fun observeById(id: String): Flow<WorkflowEntity?> = rows.map { it[id] }

        override suspend fun upsert(entity: WorkflowEntity) {
            rows.value = rows.value + (entity.id to entity)
        }

        override suspend fun deleteById(id: String): Int {
            if (id !in rows.value) return 0
            rows.value = rows.value - id
            return 1
        }

        override suspend fun setEnabled(
            id: String,
            enabled: Boolean,
            definitionJson: String,
            updatedAtMs: Long,
        ): Int {
            val current = rows.value[id] ?: return 0
            rows.value = rows.value + (id to current.copy(
                enabled = enabled,
                definitionJson = definitionJson,
                updatedAtMs = updatedAtMs,
            ))
            return 1
        }

        override suspend fun recordFire(
            id: String,
            firedAtMs: Long,
            status: String,
            errorMessage: String?,
            runsTodayCount: Int,
            runsTodayDate: String,
        ): Int = 0
    }

    private class InMemoryRunDao : WorkflowRunDao {
        private val runs = MutableStateFlow<List<WorkflowRunEntity>>(emptyList())
        private var nextId = 1L

        override suspend fun insert(entity: WorkflowRunEntity): Long {
            val id = nextId++
            runs.value = runs.value + entity.copy(rowId = id)
            return id
        }

        override suspend fun lastN(workflowId: String, limit: Int): List<WorkflowRunEntity> =
            runs.value.filter { it.workflowId == workflowId }.sortedByDescending { it.firedAtMs }.take(limit)

        override suspend fun trim(workflowId: String, keepFires: Int, keepSkips: Int) = Unit

        override suspend fun deleteAllFor(workflowId: String): Int {
            val before = runs.value.size
            runs.value = runs.value.filterNot { it.workflowId == workflowId }
            return before - runs.value.size
        }

        override suspend fun countCountedFiresSince(workflowId: String, sinceMs: Long): Int =
            runs.value.count { it.workflowId == workflowId && it.firedAtMs >= sinceMs }

        override suspend fun lastActualFireAtMs(workflowId: String): Long? =
            runs.value.filter { it.workflowId == workflowId }.maxOfOrNull { it.firedAtMs }
    }

    @Test
    fun `setEnabled updates both entity column and definitionJson and keeps loaded state consistent`() = runBlocking {
        val dao = InMemoryWorkflowDao()
        val runDao = InMemoryRunDao()
        val repository = WorkflowRepository(dao, runDao)
        val id = "wf-toggle-1"
        val parsed = WorkflowJson.parse(
            """{"id":"$id","name":"Toggle","enabled":false,"trigger":{"type":"manual"},"actions":[{"tool":"post_notification","args":{}}]}""",
            emptySet(),
        )
        val definition = (parsed as WorkflowJson.ParseResult.Ok).definition
        repository.upsert(definition)
        runDao.insert(
            WorkflowRunEntity(
                workflowId = id,
                firedAtMs = 100L,
                status = "SUCCESS",
                durationMs = 1L,
            ),
        )

        val initiallyDisabled = repository.getById(id)
        assertNotNull(initiallyDisabled)
        assertFalse(initiallyDisabled!!.entity.enabled)
        assertFalse(initiallyDisabled.definition.enabled)
        assertTrue(repository.listEnabled().isEmpty())

        repository.setEnabled(id, true)
        val enabled = repository.getById(id)!!
        assertTrue("entity column must be enabled", enabled.entity.enabled)
        assertTrue("loaded definition.enabled must match the real state", enabled.definition.enabled)
        assertTrue(
            "definitionJson must carry enabled=true",
            WorkflowJson.parseStored(enabled.entity.definitionJson)?.enabled == true,
        )
        assertEquals(1, repository.listEnabled().size)
        assertTrue(repository.listEnabled().single().definition.enabled)

        repository.setEnabled(id, false)
        val disabledAgain = repository.getById(id)!!
        assertFalse(disabledAgain.entity.enabled)
        assertFalse(disabledAgain.definition.enabled)
        assertFalse(
            "definitionJson must carry enabled=false",
            WorkflowJson.parseStored(disabledAgain.entity.definitionJson)?.enabled ?: true,
        )
        assertTrue(repository.listEnabled().isEmpty())

        assertEquals(
            "Toggling must not touch workflow run history",
            1,
            repository.lastRuns(id, limit = 10).size,
        )
    }

    @Test
    fun `setEnabled preserves forward-compatible unknown definition fields while patching enabled`() = runBlocking {
        val dao = InMemoryWorkflowDao()
        val repository = WorkflowRepository(dao, InMemoryRunDao())
        val id = "wf-future-1"
        val raw = """{"id":"$id","name":"Future","enabled":false,"future_field":{"x":1},"trigger":{"type":"manual"},"actions":[{"tool":"post_notification","args":{}}]}"""
        dao.upsert(
            WorkflowEntity(
                id = id,
                name = "Future",
                enabled = false,
                definitionJson = raw,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        )

        repository.setEnabled(id, true)
        val loaded = repository.getById(id)!!
        assertTrue(loaded.entity.enabled)
        assertTrue(loaded.definition.enabled)
        assertTrue(
            "unknown forward-compatible fields must survive an enabled toggle",
            loaded.entity.definitionJson.contains("future_field"),
        )
        assertTrue(loaded.entity.definitionJson.contains("\"enabled\":true"))
    }
}
