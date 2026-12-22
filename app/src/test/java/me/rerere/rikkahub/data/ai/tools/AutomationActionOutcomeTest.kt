package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.DirectModeActionRunner
import me.rerere.rikkahub.workflow.execution.WorkflowActionRunner
import me.rerere.rikkahub.workflow.model.WorkflowAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationActionOutcomeTest {
    private fun failure(vararg texts: String) = automationActionFailure(texts.map { UIMessagePart.Text(it) })

    @Test
    fun `tool-declared failures are failures`() {
        assertEquals("notification permission not granted", failure("""{"error":"notification permission not granted"}"""))
        assertEquals("not_found (File not found: /a)", failure("""{"error":"not_found","detail":"File not found: /a"}"""))
        listOf(
            """{"success":false}""",
            """{"ok":false,"error":"x"}""",
            """{"exitCode":2,"stdout":"","stderr":"","timedOut":false}""",
            """{"exitCode":0,"timedOut":true}""",
            """{"success":1,"failed":[{"path":"/a","error":"not_found"}]}""",
            """{"error":{"code":1}}""",
        ).forEach { assertNotNull(it, failure(it)) }
        assertNotNull("any failing part counts", failure("fine", """{"error":"x"}"""))
    }

    @Test
    fun `ordinary results are not failures`() {
        listOf(
            "The error log is empty, nothing failed",
            "error: this is the text of a file",
            """{"success":true,"content":"error: disk full"}""",
            """{"success":true,"error":"ignored warning"}""",
            """{"content":{"error":"nested data"}}""",
            """{"error":null}""",
            """{"error":""}""",
            """{"exitCode":0,"stderr":"error: warning only"}""",
            """{"success":3,"failed":[]}""",
            """[{"error":"list item"}]""",
            "{not json",
            "",
        ).forEach { assertNull(it, failure(it)) }
        assertNull(automationActionFailure(emptyList()))
    }

    @Test
    fun `both runners stop at the failed action`() = runBlocking {
        var laterCalls = 0
        fun tool(name: String, output: String, onCall: () -> Unit = {}) = Tool(
            name = name, description = "", execute = { onCall(); listOf(UIMessagePart.Text(output)) },
        )
        val tools = listOf(
            tool("first", """{"success":true}"""),
            tool("notify", """{"error":"notification permission not granted"}"""),
            tool("later", "ok") { laterCalls++ },
        )
        val names = listOf("first", "notify", "later")
        val empty = JsonObject(emptyMap())

        val direct = DirectModeActionRunner(Json).run(names.map { DirectModeActionRunner.Action(it, empty) }, tools)
        assertEquals("failed", direct.finalOutcome)
        assertTrue(direct.errorMessage!!, direct.errorMessage!!.startsWith("action 1: notify"))
        assertEquals(1, direct.stepSummaries.size)

        val workflow = WorkflowActionRunner().run(names.map { WorkflowAction(tool = it, args = empty) }, tools)
        assertFalse(workflow.success)
        assertTrue(workflow.error!!, workflow.error!!.startsWith("action 1: notify"))
        assertEquals(0, laterCalls)
    }
}
