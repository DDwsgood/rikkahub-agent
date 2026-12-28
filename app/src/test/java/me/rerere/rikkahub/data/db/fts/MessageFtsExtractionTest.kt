package me.rerere.rikkahub.data.db.fts

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class MessageFtsExtractionTest {

    @Test
    fun `extractFtsText covers text reasoning and tool output while ignoring media`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("plain text body"),
                UIMessagePart.Reasoning("reasoning trace"),
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "search_web",
                    input = """{"q":"kotlin"}""",
                    output = listOf(UIMessagePart.Text("tool output hit")),
                ),
                UIMessagePart.ServerTool(
                    toolCallId = "call-2",
                    toolName = "web_search",
                    input = JsonPrimitive("server-input"),
                    output = JsonPrimitive("server-output"),
                    status = ServerToolStatus.COMPLETED,
                ),
                UIMessagePart.Image("file:///tmp/image.png"),
            ),
        )
        val text = message.extractFtsText()
        assertTrue(text.contains("plain text body"))
        assertTrue(text.contains("reasoning trace"))
        assertTrue(text.contains("search_web"))
        assertTrue(text.contains("tool output hit"))
        assertTrue(text.contains("server-output"))
        assertFalse(text.contains("file:///tmp/image.png"))
    }

    @Test
    fun `extractFtsText respects maxChars bound`() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("x".repeat(100_000))),
        )
        assertEquals(500, message.extractFtsText(maxChars = 500).length)
        assertTrue("default bound must be large enough for tool output", MAX_INDEXED_TEXT >= 20_000)
        assertEquals(MAX_INDEXED_TEXT, message.extractFtsText().length)
    }

    @Test
    fun `selectMessageForFts indexes only the selected variant`() {
        val first = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("old branch")))
        val second = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("selected branch")))
        val node = MessageNode(messages = listOf(first, second), selectIndex = 1)
        val selected = MessageFtsManager.selectMessageForFts(node)!!
        assertEquals(second.id, selected.id)

        val fallback = MessageNode(messages = listOf(first), selectIndex = 99)
        assertEquals(first.id, MessageFtsManager.selectMessageForFts(fallback)!!.id)
        assertEquals(null, MessageFtsManager.selectMessageForFts(MessageNode(messages = emptyList())))
    }

    @Test
    fun `task session and artifact rows include title summary description and content`() {
        val session = TaskSessionEntity(
            conversationId = Uuid.random().toString(),
            title = "Analyze logs",
            summary = "Found 3 root causes",
            createdAtMs = 1,
            updatedAtMs = 2,
        )
        val sessionText = buildTaskSessionFtsText(session)
        assertTrue(sessionText.contains("Analyze logs"))
        assertTrue(sessionText.contains("Found 3 root causes"))

        val artifact = TaskArtifactEntity(
            id = "art-1",
            taskConversationId = session.conversationId,
            type = "text",
            title = "Incident report",
            description = "Root cause table",
            content = "Full report body",
            createdAtMs = 3,
        )
        val artifactText = buildArtifactFtsText(artifact)
        assertTrue(artifactText.contains("Incident report"))
        assertTrue(artifactText.contains("Root cause table"))
        assertTrue(artifactText.contains("Full report body"))
        assertTrue(buildTaskSessionFtsText(session.copy(summary = "y".repeat(100_000))).length <= MAX_INDEXED_TEXT)
    }

    @Test
    fun `search query unions memory notes and excludes scratchpad conversations`() {
        for (sort in MessageSearchSort.entries) {
            val sql = MessageFtsManager.buildSearchQuerySql(sort)
            assertTrue(sql.contains("INNER JOIN ConversationEntity"))
            assertTrue(sql.contains("ts.session_kind = 'scratchpad'"))
            assertTrue(sql.contains("COALESCE(c.title, message_fts.title)"))
            assertTrue(sql.contains("message_fts.update_at"))
            assertTrue(sql.contains("message_fts.rank"))
            assertTrue("must search memory_fts", sql.contains("FROM memory_fts"))
            assertTrue("must join memory notes", sql.contains("INNER JOIN memoryentity"))
            assertTrue("must tag task metadata rows", sql.contains("THEN 'task'"))
            assertTrue("must tag artifact rows", sql.contains("THEN 'artifact'"))
            assertTrue("must keep message rows for main bot metadata", sql.contains("ELSE 'message'"))
            assertTrue("must tag memory rows", sql.contains("'memory' AS source"))
            assertTrue(sql.contains("ORDER BY ${sort.orderBy}"))
            assertTrue(sql.contains("LIMIT 50"))
        }
    }

    @Test
    fun `search query placeholders match bound parameters for both assistant scopes`() {
        // SQLite/FTS5 execution itself (jieba_query/simple_snippet extension functions, MATCH,
        // scratchpad exclusion) is covered on-device by Wave2DataLayerInstrumentedTest. Here we
        // pin the binding shape so SQL/parameter drift is caught in fast JVM tests too.
        for (sort in MessageSearchSort.entries) {
            val unfilteredSql = MessageFtsManager.buildSearchQuerySql(sort)
            val unfilteredParams = MessageFtsManager.buildSearchQueryParams("kotlin", assistantId = null)
            assertEquals(4, unfilteredParams.size)
            assertEquals("kotlin", unfilteredParams[0])
            assertEquals(MAIN_BOT_CONVERSATION_ID.toString(), unfilteredParams[1])
            assertEquals(MAIN_BOT_CONVERSATION_ID.toString(), unfilteredParams[2])
            assertEquals("kotlin", unfilteredParams[3])
            assertEquals(
                "SQL placeholders must match bound parameter count",
                unfilteredSql.count { it == '?' },
                unfilteredParams.size,
            )

            val assistantFilter = MessageFtsManager.buildAssistantFilter("assistant-1")
            assertTrue(assistantFilter.contains("EXISTS"))
            assertTrue(assistantFilter.contains("conversation.assistant_id = ?"))
            val memoryOwnerFilter = MessageFtsManager.buildMemoryOwnerFilter("assistant-1")
            assertTrue("memory branch must filter by owner", memoryOwnerFilter.contains("memory_fts.owner = ?"))
            assertTrue("global shared memories remain visible", memoryOwnerFilter.contains("'__global__'"))
            val filteredSql = MessageFtsManager.buildSearchQuerySql(sort, assistantFilter, memoryOwnerFilter)
            val filteredParams = MessageFtsManager.buildSearchQueryParams("kotlin", "assistant-1")
            assertEquals(6, filteredParams.size)
            assertEquals("kotlin", filteredParams[0])
            assertEquals("assistant-1", filteredParams[1])
            assertEquals(MAIN_BOT_CONVERSATION_ID.toString(), filteredParams[2])
            assertEquals(MAIN_BOT_CONVERSATION_ID.toString(), filteredParams[3])
            assertEquals("kotlin", filteredParams[4])
            assertEquals("assistant-1", filteredParams[5])
            assertEquals(
                "filtered SQL placeholders must match bound parameter count",
                filteredSql.count { it == '?' },
                filteredParams.size,
            )

            val visibilityFilter = MessageFtsManager.buildVisibleMainBotFilter()
            assertTrue("visibility filter must exclude private/unknown sessions", visibilityFilter.contains("NOT EXISTS"))
            assertTrue(visibilityFilter.contains("ts_visible.session_kind"))
            assertTrue(visibilityFilter.contains("!= 'main_bot'"))
            val visibleSql = MessageFtsManager.buildSearchQuerySql(
                sort = sort,
                assistantFilter = assistantFilter,
                memoryOwnerFilter = memoryOwnerFilter,
                visibilityFilter = visibilityFilter,
            )
            assertTrue(
                "Web-scoped search SQL must include the strict session visibility predicate",
                visibleSql.contains(visibilityFilter),
            )
            assertTrue(
                "Web-scoped search SQL must include the assistant ownership predicate",
                visibleSql.contains(assistantFilter),
            )
            assertTrue(
                "Web-scoped search SQL must include the memory owner predicate",
                visibleSql.contains(memoryOwnerFilter),
            )
            assertEquals(
                "visibility filter must not add bound placeholders",
                6,
                visibleSql.count { it == '?' },
            )
        }
        assertEquals("", MessageFtsManager.buildAssistantFilter(null))
        assertEquals("", MessageFtsManager.buildMemoryOwnerFilter(null))
    }

    @Test
    fun `web visible search filters assistant ownership and private sessions before limit`() {
        for (sort in MessageSearchSort.entries) {
            val sql = MessageFtsManager.buildSearchQuerySql(
                sort = sort,
                assistantFilter = MessageFtsManager.buildAssistantFilter("assistant-1"),
                memoryOwnerFilter = MessageFtsManager.buildMemoryOwnerFilter("assistant-1"),
                visibilityFilter = MessageFtsManager.buildVisibleMainBotFilter(),
            )
            assertTrue(sql.contains("conversation.assistant_id = ?"))
            assertTrue(sql.contains("ts_visible.conversation_id = c.id"))
            assertTrue(sql.contains("!= 'main_bot'"))
            assertTrue(sql.contains("memory_fts.owner = ? OR memory_fts.owner = '__global__'"))
            assertTrue("visibility predicate must run inside the message branch", sql.indexOf("ts_visible") < sql.indexOf("UNION ALL"))
            assertTrue("visibility predicate must run before LIMIT", sql.indexOf("ts_visible") < sql.lastIndexOf("LIMIT 50"))
        }
    }

    @Test
    fun `main bot metadata rows are not tagged as task search sources`() {
        for (sort in MessageSearchSort.entries) {
            val sql = MessageFtsManager.buildSearchQuerySql(sort)
            assertTrue(
                "source detection must join the task session kind",
                sql.contains("LEFT JOIN task_sessions AS ts_meta"),
            )
            assertTrue(
                "task source requires an actual TASK session kind",
                sql.contains("message_fts.message_id = 'task_session'") &&
                    sql.contains("ts_meta.session_kind = 'task'"),
            )
        }
    }

    @Test
    fun `search source wire values round trip and unknown falls back to message`() {
        assertEquals(MessageSearchSource.MESSAGE, MessageSearchSource.fromWire("message"))
        assertEquals(MessageSearchSource.TASK, MessageSearchSource.fromWire("task"))
        assertEquals(MessageSearchSource.ARTIFACT, MessageSearchSource.fromWire("artifact"))
        assertEquals(MessageSearchSource.MEMORY, MessageSearchSource.fromWire("memory"))
        assertEquals(MessageSearchSource.MESSAGE, MessageSearchSource.fromWire(null))
        assertEquals(MessageSearchSource.MESSAGE, MessageSearchSource.fromWire(""))
        assertEquals(MessageSearchSource.MESSAGE, MessageSearchSource.fromWire("unknown"))
    }

    @Test
    fun `memory fts schema uses standalone table and tokenizer`() {
        assertTrue(MEMORY_FTS_CREATE_SQL.contains("CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5"))
        assertTrue(MEMORY_FTS_CREATE_SQL.contains("memory_id UNINDEXED"))
        assertTrue(MEMORY_FTS_CREATE_SQL.contains("tokenize = 'simple'"))
        assertTrue(MESSAGE_FTS_CREATE_SQL.contains("message_fts"))
    }

    @Test
    fun `scoped search builds matching SQL and params across every scope and sort`() {
        for (scope in MessageSearchScope.entries) {
            for (sort in MessageSearchSort.entries) {
                val sql = MessageFtsManager.buildScopedSearchQuerySql(sort, scope, limit = 80)
                val params = MessageFtsManager.buildScopedSearchQueryParams("report", scope, assistantId = null)
                assertEquals(
                    "Unfiltered placeholder count must match for scope=$scope sort=$sort",
                    sql.count { it == '?' },
                    params.size,
                )
                assertTrue(sql.contains("char(1), char(2)"))
                assertTrue(sql.contains("ORDER BY ${sort.orderBy}"))
                assertTrue(sql.contains("LIMIT 80"))

                val filteredSql = MessageFtsManager.buildScopedSearchQuerySql(
                    sort = sort,
                    scope = scope,
                    limit = 80,
                    assistantFilter = MessageFtsManager.buildAssistantFilter("a1"),
                    memoryOwnerFilter = MessageFtsManager.buildMemoryOwnerFilter("a1"),
                )
                val filteredParams = MessageFtsManager.buildScopedSearchQueryParams("report", scope, assistantId = "a1")
                assertEquals(
                    "Filtered placeholder count must match for scope=$scope sort=$sort",
                    filteredSql.count { it == '?' },
                    filteredParams.size,
                )
            }
        }
        val artifactsSql = MessageFtsManager.buildScopedSearchQuerySql(MessageSearchSort.RELEVANCE, MessageSearchScope.ARTIFACTS)
        assertTrue(artifactsSql.contains("message_fts.message_id LIKE 'artifact:%'"))
        assertFalse(artifactsSql.contains("FROM memory_fts"))

        val memoriesSql = MessageFtsManager.buildScopedSearchQuerySql(MessageSearchSort.RELEVANCE, MessageSearchScope.MEMORIES)
        assertTrue(memoriesSql.contains("FROM memory_fts"))
        assertFalse(memoriesSql.contains("LEFT JOIN ConversationEntity"))

        val tasksSql = MessageFtsManager.buildScopedSearchQuerySql(MessageSearchSort.RELEVANCE, MessageSearchScope.TASKS)
        assertTrue("Direct-mode cron tasks without ConversationEntity must be searchable", tasksSql.contains("LEFT JOIN ConversationEntity"))
        assertTrue(tasksSql.contains("ts_meta.session_kind = 'task'"))
    }
}
