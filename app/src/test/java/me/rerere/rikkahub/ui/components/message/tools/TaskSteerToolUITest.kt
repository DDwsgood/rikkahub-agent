package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TaskSteerToolUITest {

    private fun parse(raw: String) = Json.parseToJsonElement(raw)

    @Test
    fun `extractTaskSteerTaskId prefers valid content task_id and falls back to arguments`() {
        val idA = "11111111-1111-1111-1111-111111111111"
        val idB = "22222222-2222-2222-2222-222222222222"

        // Loading phase (content is null): reads from arguments and canonicalizes UUID
        assertEquals(
            idA,
            extractTaskSteerTaskId(
                content = null,
                arguments = parse("""{"task_id":"  ${idA.uppercase()}  ","message":"follow up"}"""),
            ),
        )

        // Completed phase: prefers content.task_id over arguments.task_id
        assertEquals(
            idB,
            extractTaskSteerTaskId(
                content = parse("""{"ok":true,"task_id":"$idB"}"""),
                arguments = parse("""{"task_id":"$idA","message":"follow up"}"""),
            ),
        )

        // Unhyphenated 32-hex UUID is normalized to standard lowercase hyphenated UUID
        assertEquals(
            idA,
            extractTaskSteerTaskId(
                content = null,
                arguments = parse("""{"task_id":"11111111111111111111111111111111"}"""),
            ),
        )

        // Invalid or blank UUIDs return null (fallback from invalid content still checks arguments)
        assertNull(
            extractTaskSteerTaskId(
                content = parse("""{"error":"invalid_task_id","detail":"bad id"}"""),
                arguments = parse("""{"task_id":"not-a-uuid","message":"hello"}"""),
            ),
        )
        assertEquals(
            idA,
            extractTaskSteerTaskId(
                content = parse("""{"task_id":"not-a-uuid"}"""),
                arguments = parse("""{"task_id":"$idA"}"""),
            ),
        )
        assertNull(
            extractTaskSteerTaskId(
                content = null,
                arguments = JsonObject(emptyMap()),
            ),
        )
    }

    @Test
    fun `extractTaskSteerMessage trims and rejects blank values`() {
        assertEquals(
            "Focus on unit tests first",
            extractTaskSteerMessage(parse("""{"task_id":"123","message":"  Focus on unit tests first  "}""")),
        )
        assertNull(extractTaskSteerMessage(parse("""{"message":"   \n\t  "}""")))
        assertNull(extractTaskSteerMessage(JsonObject(emptyMap())))
    }

    @Test
    fun `extractTaskSteerError parses error code and optional detail`() {
        val full = extractTaskSteerError(
            parse("""{"error":"task_not_running","detail":"  Task worker is no longer active  "}"""),
        )
        assertEquals(
            TaskSteerError(code = "task_not_running", detail = "Task worker is no longer active"),
            full,
        )
        assertEquals("Task worker is no longer active", full?.displayMessage)

        val codeOnly = extractTaskSteerError(parse("""{"error":"task_already_active","detail":"   "}"""))
        assertEquals(TaskSteerError(code = "task_already_active", detail = null), codeOnly)
        assertEquals("task_already_active", codeOnly?.displayMessage)

        assertNull(extractTaskSteerError(parse("""{"ok":true,"task_id":"11111111-1111-1111-1111-111111111111"}""")))
        assertNull(extractTaskSteerError(parse("""{"error":"  "}""")))
        assertNull(extractTaskSteerError(null))
    }

    @Test
    fun `formatTaskSteerTitle uses live title or falls back to compact message snippet`() {
        // Live session title takes precedence
        assertEquals(
            "发送任务指示 · 调研 Codex 模型",
            formatTaskSteerTitle(
                prefix = "发送任务指示",
                liveTitle = "  调研 Codex 模型  ",
                message = "请补充对比表格",
            ),
        )

        // Falls back to normalized single-line message snippet while session title is unavailable
        assertEquals(
            "发送任务指示 · 请补充 对比表格",
            formatTaskSteerTitle(
                prefix = "发送任务指示",
                liveTitle = "   ",
                message = "  请补充\n\t对比表格  ",
            ),
        )

        // Truncates overly long fallback message snippets cleanly
        val longMessage = "a".repeat(60)
        assertEquals(
            "发送任务指示 · ${"a".repeat(48)}…",
            formatTaskSteerTitle(
                prefix = "发送任务指示",
                liveTitle = null,
                message = longMessage,
            ),
        )

        // Prefix only when both liveTitle and message are blank/missing
        assertEquals(
            "发送任务指示",
            formatTaskSteerTitle(
                prefix = "发送任务指示",
                liveTitle = null,
                message = "   ",
            ),
        )
    }
}
