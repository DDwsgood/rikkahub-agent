package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * Search results only expose `node_id` for real messages: task/artifact/memory hits reuse the
 * column for other identifiers, which `conversation_history(record_id=...)` cannot open.
 */
class ConversationSearchResultJsonTest {

    private fun result(source: MessageSearchSource) = MessageSearchResult(
        nodeId = "node-1",
        messageId = "message-1",
        conversationId = "conversation-1",
        title = "",
        updateAt = Instant.parse("2026-01-02T03:04:05Z"),
        snippet = "snippet",
        source = source,
    )

    @Test
    fun `message hits expose node_id while other sources do not`() {
        val message = buildConversationSearchResultJson(result(MessageSearchSource.MESSAGE))
        assertEquals("conversation-1", message["conversation_id"]!!.jsonPrimitive.content)
        assertEquals("Untitled", message["title"]!!.jsonPrimitive.content)
        assertEquals("node-1", message["node_id"]!!.jsonPrimitive.content)

        MessageSearchSource.entries
            .filter { it != MessageSearchSource.MESSAGE }
            .forEach { source ->
                val hit = buildConversationSearchResultJson(result(source))
                assertFalse("$source must not expose node_id", "node_id" in hit)
            }
    }

    @Test
    fun `conversation_history advertises node ids from the context archive log`() {
        val tool = createConversationHistoryToolWithLoader(
            loadConversation = { null },
            loadCompaction = { null },
        )
        assertTrue(tool.description.contains("<context_archive>"))

        val properties = (tool.parameters() as InputSchema.Obj).properties
        val recordId = properties["record_id"]!!.jsonObject["description"]!!.jsonPrimitive.content
        assertTrue(recordId.contains("node id"))
        assertTrue(recordId.contains("<context_archive>"))
    }
}
