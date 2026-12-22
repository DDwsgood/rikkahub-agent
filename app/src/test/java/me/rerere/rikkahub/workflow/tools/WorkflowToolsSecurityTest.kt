package me.rerere.rikkahub.workflow.tools

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity
import me.rerere.rikkahub.workflow.execution.resolveWorkflowAuthoringAssistantId
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WorkflowToolsSecurityTest {

    private val mainId = DEFAULT_ASSISTANT_ID.toString()
    private val legacyId = "22222222-2222-4222-8222-222222222222"

    @Test
    fun `workflow_create ignores model supplied authoring id and pins the main bot`() = runBlocking {
        val dao = InMemoryWorkflowDao()
        val repo = WorkflowRepository(dao, InMemoryWorkflowRunDao())
        val tool = workflowCreateTool(
            repository = repo,
            knownToolNamesProvider = { listOf("post_notification") },
            callerContext = ToolInvocationContext(callerAssistantId = legacyId),
        )
        val definition = buildJsonObject {
            put("name", "Pinned")
            put("trigger", buildJsonObject { put("type", "manual") })
            put("authoring_assistant_id", legacyId)
            put("actions", buildJsonArray {
                add(buildJsonObject {
                    put("tool", "post_notification")
                    put("args", buildJsonObject { put("text", "hi") })
                })
            })
        }
        val result = tool.execute(buildJsonObject { put("definition", definition) })
        val text = (result.single() as UIMessagePart.Text).text
        assertTrue(text, text.contains("\"ok\":true"))

        val saved = repo.listAll().single()
        assertEquals(mainId, saved.definition.authoringAssistantId)
        val stored = dao.getById(saved.definition.id)!!
        assertTrue("stored JSON must carry the pinned main bot id", stored.definitionJson.contains(mainId))
        assertFalse("stored JSON must not carry the model-supplied legacy id", stored.definitionJson.contains(legacyId))
    }

    @Test
    fun `workflow_update ignores model supplied id and normalizes legacy binding to main bot`() = runBlocking {
        val dao = InMemoryWorkflowDao()
        val repo = WorkflowRepository(dao, InMemoryWorkflowRunDao())
        val existing = WorkflowDefinition(
            id = "wf-1",
            name = "Old",
            trigger = TriggerSpec.Manual,
            actions = listOf(WorkflowAction("post_notification", buildJsonObject { })),
            createdAtMs = 1L,
            updatedAtMs = 1L,
            authoringAssistantId = legacyId,
        )
        repo.upsert(existing)

        val tool = workflowUpdateTool(
            repository = repo,
            knownToolNamesProvider = { listOf("post_notification") },
            callerContext = ToolInvocationContext(callerAssistantId = legacyId),
        )
        val anotherLegacy = "33333333-3333-4333-8333-333333333333"
        val definition = buildJsonObject {
            put("id", "wf-1")
            put("name", "Updated")
            put("trigger", buildJsonObject { put("type", "manual") })
            put("authoring_assistant_id", anotherLegacy)
            put("actions", buildJsonArray {
                add(buildJsonObject {
                    put("tool", "post_notification")
                    put("args", buildJsonObject { put("text", "new") })
                })
            })
        }
        val result = tool.execute(buildJsonObject { put("definition", definition) })
        val text = (result.single() as UIMessagePart.Text).text
        assertTrue(text, text.contains("\"ok\":true"))

        val saved = repo.getById("wf-1")!!.definition
        assertEquals("Updated", saved.name)
        assertEquals(mainId, saved.authoringAssistantId)
        val stored = dao.getById("wf-1")!!
        assertFalse(stored.definitionJson.contains(legacyId))
        assertFalse(stored.definitionJson.contains(anotherLegacy))
    }

    @Test
    fun `corrupt stored workflow with undecodable condition is not exposed as fireable`() = runBlocking {
        val dao = InMemoryWorkflowDao()
        dao.upsert(WorkflowEntity(
            id = "corrupt",
            name = "Corrupt",
            enabled = true,
            definitionJson = """
                {"id":"corrupt","name":"Corrupt","trigger":{"type":"manual"},
                 "conditions":[{"type":"time_between","params":{"start":"22:00","end":"06:00"}},
                               {"type":"future_condition","params":{}}],
                 "actions":[{"tool":"post_notification","args":{}}]}
            """.trimIndent(),
            createdAtMs = 1L,
            updatedAtMs = 1L,
        ))
        val repo = WorkflowRepository(dao, InMemoryWorkflowRunDao())

        assertNull(repo.getById("corrupt"))
        assertTrue(repo.listAll().isEmpty())
        assertTrue(repo.listEnabled().isEmpty())
    }

    @Test
    fun `bot mode pins workflow runtime assistant to main bot regardless of legacy stored binding`() {
        val definition = WorkflowDefinition(
            id = "wf-legacy",
            name = "Legacy",
            trigger = TriggerSpec.Manual,
            actions = emptyList(),
            authoringAssistantId = legacyId,
        )
        val botSettings = Settings(
            botModeMigrated = true,
            assistants = listOf(
                Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot"),
                Assistant(id = Uuid.parse(legacyId), name = "Legacy"),
            ),
        )
        assertEquals(mainId, resolveWorkflowAuthoringAssistantId(definition, botSettings))

        val preMigration = botSettings.copy(botModeMigrated = false)
        assertEquals(legacyId, resolveWorkflowAuthoringAssistantId(definition, preMigration))
        assertEquals(
            mainId,
            resolveWorkflowAuthoringAssistantId(definition.copy(authoringAssistantId = null), preMigration),
        )
    }

    @Test
    fun `approval renderer exposes bound assistant and workspace context`() {
        val workspaceId = "44444444-4444-4444-8444-444444444444"
        val settings = Settings(
            botModeMigrated = true,
            assistants = listOf(
                Assistant(
                    id = DEFAULT_ASSISTANT_ID,
                    name = "Rikka",
                    workspaceId = Uuid.parse(workspaceId),
                ),
            ),
        )
        val summary = WorkflowApprovalRenderer.workflowBindingContextSummary(legacyId, settings)
        assertTrue(summary, summary.contains("Main Bot \"Rikka\""))
        assertTrue(summary, summary.contains(mainId))
        assertTrue(summary, summary.contains(workspaceId))
        assertTrue(summary, summary.contains("ignored in single-bot mode"))

        val args = buildJsonObject {
            put("definition", Json.parseToJsonElement(
                """{"name":"X","trigger":{"type":"manual"},"authoring_assistant_id":"$legacyId","actions":[{"tool":"post_notification","args":{"text":"hi"}}]}"""
            ))
        }.toString()
        val plain = WorkflowApprovalRenderer.renderPlain("workflow_create", args)
        val html = WorkflowApprovalRenderer.renderTelegramHtml("workflow_create", args)
        assertTrue(plain, plain.contains("Bound assistant:"))
        assertTrue(plain, plain.contains("Main Bot"))
        assertTrue(html, html.contains("Bound assistant:"))
        assertTrue(html, html.contains("Main Bot"))
    }

    @Test
    fun `approval renderer redacts secrets when definition cannot be parsed strictly`() {
        val args = buildJsonObject {
            put("definition", buildJsonObject {
                put("name", "Broken")
                put("trigger", buildJsonObject { put("type", "manual") })
                put("conditions", buildJsonArray {
                    add(buildJsonObject { put("type", "future_unknown_condition") })
                })
                put("actions", buildJsonArray {
                    add(buildJsonObject {
                        put("tool", "web_fetch")
                        put("args", buildJsonObject {
                            put("token", "top-secret-token")
                            put("headers", buildJsonObject {
                                put("Authorization", "Bearer super-secret-bearer")
                            })
                        })
                    })
                })
            })
        }.toString()
        val plain = WorkflowApprovalRenderer.renderPlain("workflow_create", args)
        val html = WorkflowApprovalRenderer.renderTelegramHtml("workflow_create", args)
        for (secret in listOf("top-secret-token", "super-secret-bearer")) {
            assertFalse("plain leaked $secret: $plain", plain.contains(secret))
            assertFalse("html leaked $secret: $html", html.contains(secret))
        }
        assertTrue(plain, plain.contains("***"))
    }
}

private class InMemoryWorkflowDao : WorkflowDao {
    private val rows = MutableStateFlow<Map<String, WorkflowEntity>>(emptyMap())

    override fun observeAll(): Flow<List<WorkflowEntity>> =
        rows.map { map -> map.values.sortedBy { it.name.lowercase() } }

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
    ): Int {
        val current = rows.value[id] ?: return 0
        rows.value = rows.value + (id to current.copy(
            lastRunAtMs = firedAtMs,
            lastRunStatus = status,
            lastRunError = errorMessage,
            runsTodayCount = runsTodayCount,
            runsTodayDate = runsTodayDate,
        ))
        return 1
    }
}

private class InMemoryWorkflowRunDao : WorkflowRunDao {
    private val runs = MutableStateFlow<List<WorkflowRunEntity>>(emptyList())
    private var nextId = 1L
    override suspend fun insert(entity: WorkflowRunEntity): Long {
        val id = nextId++
        runs.value = runs.value + entity.copy(rowId = id)
        return id
    }

    override suspend fun lastN(workflowId: String, limit: Int): List<WorkflowRunEntity> =
        runs.value.filter { it.workflowId == workflowId }.sortedByDescending { it.firedAtMs }.take(limit)

    override suspend fun trim(workflowId: String, keepFires: Int, keepSkips: Int) {
        val (fires, skips) = lastN(workflowId, Int.MAX_VALUE).partition { it.status == "SUCCESS" || it.status == "FAILED" }
        val kept = (fires.take(keepFires) + skips.take(keepSkips)).map { it.rowId }.toSet()
        runs.value = runs.value.filter { it.workflowId != workflowId || it.rowId in kept }
    }

    override suspend fun deleteAllFor(workflowId: String): Int {
        val count = runs.value.count { it.workflowId == workflowId }
        runs.value = runs.value.filterNot { it.workflowId == workflowId }
        return count
    }

    override suspend fun countCountedFiresSince(workflowId: String, sinceMs: Long): Int =
        runs.value.count {
            it.workflowId == workflowId && it.firedAtMs >= sinceMs &&
                (it.status == "SUCCESS" || it.status == "FAILED")
        }

    override suspend fun lastActualFireAtMs(workflowId: String): Long? =
        runs.value.filter {
            it.workflowId == workflowId && (it.status == "SUCCESS" || it.status == "FAILED")
        }.maxOfOrNull { it.firedAtMs }
}
