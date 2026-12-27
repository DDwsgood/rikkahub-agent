package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolTitleFormattingTest {

    private fun parse(raw: String) = Json.parseToJsonElement(raw)

    @Test
    fun `search_tools formats query category and combined arguments`() {
        assertEquals(
            "搜索工具: clipboard",
            formatToolTitle("搜索工具", "search_tools", parse("""{"query":"clipboard"}""")),
        )
        assertEquals(
            "搜索工具: category=file",
            formatToolTitle("搜索工具", "search_tools", parse("""{"category":"file"}""")),
        )
        assertEquals(
            "搜索工具: read (file)",
            formatToolTitle("搜索工具", "search_tools", parse("""{"query":"read","category":"file"}""")),
        )
    }

    @Test
    fun `common default tools surface command url and path previews`() {
        assertEquals(
            "运行 Termux 命令: ls -la /sdcard",
            formatToolTitle("运行 Termux 命令", "termux_run_command", parse("""{"command":"ls -la /sdcard"}""")),
        )
        assertEquals(
            "打开浏览器: https://example.com",
            formatToolTitle("打开浏览器", "browser_open", parse("""{"url":"https://example.com"}""")),
        )
        assertEquals(
            "读取 SD 卡文件: /sdcard/notes.txt",
            formatToolTitle("读取 SD 卡文件", "sdcard_read_file", parse("""{"path":"/sdcard/notes.txt"}""")),
        )
    }

    @Test
    fun `multi-field transfer and ssh tools format pairs cleanly`() {
        assertEquals(
            "移动 SD 卡文件: /sdcard/a.txt → /sdcard/b.txt",
            formatToolTitle(
                "移动 SD 卡文件",
                "sdcard_move_file",
                parse("""{"source":"/sdcard/a.txt","destination":"/sdcard/b.txt"}"""),
            ),
        )
        assertEquals(
            "在已保存主机运行 SSH 命令: prod: uptime",
            formatToolTitle(
                "在已保存主机运行 SSH 命令",
                "ssh_exec_saved",
                parse("""{"alias":"prod","command":"uptime"}"""),
            ),
        )
    }

    @Test
    fun `empty arguments return display name only`() {
        assertEquals("搜索工具", formatToolTitle("搜索工具", "search_tools", JsonObject(emptyMap())))
        assertNull(formatToolArgumentSummary("search_tools", parse("""{"query":"   "}""")))
    }

    @Test
    fun `sensitive keys are skipped and long summaries are truncated`() {
        assertEquals(
            "prod",
            formatToolArgumentSummary(
                "ssh_exec",
                parse("""{"password":"super-secret","token":"tok","host":"prod"}"""),
            ),
        )
        assertNull(
            formatToolArgumentSummary(
                "custom_tool",
                parse("""{"api_key":"sk-123","authorization":"Bearer x","headers":{"a":"b"}}"""),
            ),
        )
        val longCmd = "a".repeat(80)
        val summary = formatToolArgumentSummary("termux_run_command", parse("""{"command":"$longCmd"}"""))
        assertEquals("a".repeat(60) + "…", summary)
    }

    @Test
    fun `task_wait title displays task names instead of task ids`() {
        val idA = "11111111-1111-1111-1111-111111111111"
        val idB = "22222222-2222-2222-2222-222222222222"
        val args = parse("""{"task_ids":["$idA","$idB"]}""")
        assertEquals(listOf(idA, idB), extractTaskWaitIds(args))

        val singleArg = parse("""{"task_id":"$idA"}""")
        assertEquals(listOf(idA), extractTaskWaitIds(singleArg))

        // While running (no content yet), resolves from live repository titles.
        assertEquals(
            "等待任务完成 · 调研 Codex 模型, 修复工具显示",
            formatTaskWaitTitle(
                prefix = "等待任务完成",
                taskIds = listOf(idA, idB),
                contentTitlesById = emptyMap(),
                liveTitlesById = mapOf(idA to "调研 Codex 模型", idB to "修复工具显示"),
            ),
        )

        // When completed, reads titles from tool output JSON (case-insensitive id match).
        val output = parse(
            """{"reason":"all_completed","tasks":[{"task_id":"$idA","title":"调研 Codex 模型"},{"task_id":"$idB","title":"修复工具显示"}]}"""
        )
        val (byId, ordered) = extractTaskWaitContentTitles(output)
        assertEquals(
            "等待任务完成 · 调研 Codex 模型, 修复工具显示",
            formatTaskWaitTitle(
                prefix = "等待任务完成",
                taskIds = listOf(idA.uppercase(), idB),
                contentTitlesById = byId,
                liveTitlesById = emptyMap(),
                contentFallbackTitles = ordered,
            ),
        )

        // Never leaks raw UUIDs if titles are unavailable.
        assertEquals(
            "等待任务完成",
            formatTaskWaitTitle(
                prefix = "等待任务完成",
                taskIds = listOf(idA),
                contentTitlesById = emptyMap(),
                liveTitlesById = emptyMap(),
            ),
        )

        // Caps long lists with +N overflow indicator.
        assertEquals(
            "等待任务完成 · 任务1, 任务2, 任务3 +1",
            formatTaskWaitTitle(
                prefix = "等待任务完成",
                taskIds = listOf("a", "b", "c", "d"),
                contentTitlesById = mapOf("a" to "任务1", "b" to "任务2", "c" to "任务3", "d" to "任务4"),
                liveTitlesById = emptyMap(),
            ),
        )

        // Canonicalizes unhyphenated 32-hex and mixed-case duplicate UUIDs.
        val unhyphenatedA = "11111111111111111111111111111111"
        assertEquals(
            listOf(idA),
            extractTaskWaitIds(parse("""{"task_ids":["$unhyphenatedA","${idA.uppercase()}"],"task_id":"$idA"}""")),
        )
        assertEquals(
            "等待任务完成 · 调研 Codex 模型",
            formatTaskWaitTitle(
                prefix = "等待任务完成",
                taskIds = listOf(unhyphenatedA),
                contentTitlesById = byId,
                liveTitlesById = emptyMap(),
            ),
        )

        // Partial content + live resolution and error/blank content handling.
        assertEquals(
            "等待任务完成 · 调研 Codex 模型, 修复工具显示",
            formatTaskWaitTitle(
                prefix = "等待任务完成",
                taskIds = listOf(idA, idB),
                contentTitlesById = mapOf(idA to "调研 Codex 模型"),
                liveTitlesById = mapOf(idB to "修复工具显示"),
            ),
        )
        val (errById, errOrdered) = extractTaskWaitContentTitles(
            parse("""{"error":"not_found","tasks":[{"task_id":"$idA","title":"   "}]}""")
        )
        assertEquals(emptyMap<String, String>(), errById)
        assertEquals(emptyList<String>(), errOrdered)
    }
}
