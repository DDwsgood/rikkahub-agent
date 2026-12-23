package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Focused coverage for the recent-task digest half of the periodic Memory Curation session:
 * digest validation/redaction, the task read window, and tool registration.
 */
class MemoryCurationTaskDigestTest {

    private val dayMs = 24L * 3600L * 1_000L

    private fun task(
        index: Int,
        kind: SessionKind = SessionKind.TASK,
        title: String = "task-$index",
        summary: String? = null,
        updatedAtMs: Long,
        finishedAtMs: Long? = null,
        status: TaskSessionStatus = TaskSessionStatus.SUCCEEDED,
        trigger: TaskTriggerSource = TaskTriggerSource.USER_DISPATCH,
    ): TaskSession = TaskSession(
        conversationId = Uuid.parse("00000000-0000-4000-8000-" + index.toString().padStart(12, '0')),
        parentConversationId = null,
        agentRunId = null,
        sessionKind = kind,
        triggerSource = trigger,
        title = title,
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = emptySet(),
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = status,
        summary = summary,
        createdAtMs = updatedAtMs,
        updatedAtMs = updatedAtMs,
        finishedAtMs = finishedAtMs,
    )

    private suspend fun Tool.runJson(args: JsonObject = buildJsonObject {}): JsonObject {
        val parts = execute(args)
        val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        return Json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun `digest write accepts any language, redacts secrets, and clears on blank content`() = runBlocking {
        val writes = mutableListOf<String>()
        val tool = buildMemoryCurationTaskTools(
            loadRecentTasks = null,
            readTaskDigest = null,
            writeTaskDigest = { content -> writes += content },
            taskSummaryDays = 14,
            sessionId = null,
        ).single()

        val accepted = tool.runJson(
            buildJsonObject {
                put("content", "12-20 修复构建：部署时用了 sk-abcdefghijklmnopqrstuvwxyz，任务 task_id=abc")
            }
        )
        assertEquals("memory_curation_write_task_digest", tool.name)
        assertTrue(accepted["ok"]!!.jsonPrimitive.boolean)
        assertEquals(RECENT_TASK_DIGEST_MAX_TOKENS, accepted["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(1, writes.size)
        assertTrue(writes.single().contains("[REDACTED_TOKEN]"))
        assertFalse(writes.single().contains("sk-abcdefghijklmnopqrstuvwxyz"))
        assertTrue(writes.single().contains("task_id=abc"))

        val cleared = tool.runJson(buildJsonObject { put("content", "   ") })
        assertTrue(cleared["ok"]!!.jsonPrimitive.boolean)
        assertEquals("", writes.last())
    }

    @Test
    fun `oversized digest write is rejected with the core memory JSON error shape`() = runBlocking {
        val writes = mutableListOf<String>()
        val tool = buildMemoryCurationTaskTools(
            loadRecentTasks = null,
            readTaskDigest = null,
            writeTaskDigest = { content -> writes += content },
            taskSummaryDays = 14,
            sessionId = null,
        ).single()

        val rejected = tool.runJson(buildJsonObject { put("content", "a".repeat(20_000)) })
        assertFalse(rejected["ok"]!!.jsonPrimitive.boolean)
        assertEquals("token_limit_exceeded", rejected["error"]!!.jsonPrimitive.content)
        assertEquals(RECENT_TASK_DIGEST_MAX_TOKENS, rejected["max_tokens"]!!.jsonPrimitive.int)
        assertTrue(rejected["estimated_tokens"]!!.jsonPrimitive.int > RECENT_TASK_DIGEST_MAX_TOKENS)
        assertTrue(rejected["detail"]!!.jsonPrimitive.content.contains("Compress and retry"))
        assertTrue("rejected write must not reach the store", writes.isEmpty())
    }

    @Test
    fun `read_tasks keeps only TASK rows inside the window newest first and capped at 100`() = runBlocking {
        val now = System.currentTimeMillis()
        val recent = (0 until 105).map { i ->
            task(
                index = i,
                title = "recent-$i",
                updatedAtMs = now - i * 1_000L,
                finishedAtMs = now - i * 1_000L,
            )
        }
        val stale = task(index = 900, title = "stale", updatedAtMs = now - 30 * dayMs, finishedAtMs = now - 30 * dayMs)
        val mainBot = task(index = 901, kind = SessionKind.MAIN_BOT, title = "main-bot", updatedAtMs = now)
        val scratchpad = task(index = 902, kind = SessionKind.SCRATCHPAD, title = "scratchpad", updatedAtMs = now)

        val tool = buildMemoryCurationTaskTools(
            loadRecentTasks = { sinceMs ->
                assertTrue("sinceMs must be before now", sinceMs < now)
                recent + stale + mainBot + scratchpad
            },
            readTaskDigest = null,
            writeTaskDigest = null,
            taskSummaryDays = 14,
            sessionId = null,
        ).single()

        val payload = tool.runJson()
        assertEquals(14, payload["window_days"]!!.jsonPrimitive.int)
        assertEquals(RECENT_TASK_DIGEST_MAX_TOKENS, payload["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(105, payload["total_tasks"]!!.jsonPrimitive.int)
        assertEquals(100, payload["returned"]!!.jsonPrimitive.int)
        assertTrue(payload["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(5, payload["dropped_count"]!!.jsonPrimitive.int)

        val rows = payload["tasks"]!!.jsonArray.map { it.jsonObject }
        assertEquals("recent-0", rows.first()["title"]!!.jsonPrimitive.content)
        assertEquals("recent-99", rows.last()["title"]!!.jsonPrimitive.content)
        val titles = rows.map { it["title"]!!.jsonPrimitive.content }.toSet()
        assertFalse(titles.contains("stale"))
        assertFalse(titles.contains("main-bot"))
        assertFalse(titles.contains("scratchpad"))
    }

    @Test
    fun `read_tasks returns the stored digest, wire values, redacted summary, and local date`() = runBlocking {
        val now = System.currentTimeMillis()
        val finishedAt = now - dayMs
        val stored = task(
            index = 1,
            title = "Deploy bot",
            summary = "token=secretvalue1234 " + "y".repeat(900),
            updatedAtMs = now,
            finishedAtMs = finishedAt,
            status = TaskSessionStatus.FAILED,
            trigger = TaskTriggerSource.CRON,
        )
        val tool = buildMemoryCurationTaskTools(
            loadRecentTasks = { listOf(stored) },
            readTaskDigest = { RecentTaskDigest(content = "昨天：部署失败", updatedAtMs = now) },
            writeTaskDigest = null,
            taskSummaryDays = 3,
            sessionId = null,
        ).single()

        val payload = tool.runJson()
        val digest = payload["digest"]!!.jsonObject
        assertEquals("昨天：部署失败", digest["content"]!!.jsonPrimitive.content)
        assertEquals(now, digest["updated_at_ms"]!!.jsonPrimitive.long)

        val row = payload["tasks"]!!.jsonArray.single().jsonObject
        assertEquals(stored.conversationId.toString(), row["task_id"]!!.jsonPrimitive.content)
        assertEquals("failed", row["status"]!!.jsonPrimitive.content)
        assertEquals("cron", row["trigger_source"]!!.jsonPrimitive.content)
        assertTrue(Regex("""\d{4}-\d{2}-\d{2}""").matches(row["date"]!!.jsonPrimitive.content))
        val summary = row["summary"]!!.jsonPrimitive.content
        assertEquals(RECENT_TASK_DIGEST_SUMMARY_MAX_CHARS, summary.length)
        assertFalse(summary.contains("secretvalue1234"))
    }

    @Test
    fun `task tools are absent unless their lambdas are wired`() {
        assertTrue(
            buildMemoryCurationTaskTools(
                loadRecentTasks = null,
                readTaskDigest = null,
                writeTaskDigest = null,
                taskSummaryDays = 14,
                sessionId = null,
            ).isEmpty()
        )

        val readOnly = buildMemoryCurationTaskTools(
            loadRecentTasks = { emptyList() },
            readTaskDigest = null,
            writeTaskDigest = null,
            taskSummaryDays = 14,
            sessionId = null,
        )
        assertEquals(listOf("memory_curation_read_tasks"), readOnly.map { it.name })

        val writeOnly = buildMemoryCurationTaskTools(
            loadRecentTasks = null,
            readTaskDigest = null,
            writeTaskDigest = {},
            taskSummaryDays = 14,
            sessionId = null,
        )
        assertEquals(listOf("memory_curation_write_task_digest"), writeOnly.map { it.name })

        assertTrue(MEMORY_CURATION_TOOL_NAMES.containsAll(readOnly.map { it.name } + writeOnly.map { it.name }))
    }

    @Test
    fun `digest-only update is reported as updated memory`() {
        val (ok, text) = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(
                readMemoriesSucceeded = true,
                readConversationsSucceeded = true,
                taskDigestWritten = true,
            ),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertTrue(ok)
        assertEquals("[已更新记忆]", text)

        // Unchanged sessions keep the previous evaluation.
        val (unchangedOk, unchangedText) = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(
                readMemoriesSucceeded = true,
                readConversationsSucceeded = true,
            ),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertTrue(unchangedOk)
        assertEquals("[已完成检查，无需更新]", unchangedText)
    }
}
