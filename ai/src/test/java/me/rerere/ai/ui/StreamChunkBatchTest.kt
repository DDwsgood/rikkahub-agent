package me.rerere.ai.ui

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamChunkBatchTest {
    private val model = Model(modelId = "test-model")

    @Test
    fun `coalesces adjacent text deltas and keeps metadata override semantics`() {
        val firstMeta = buildJsonObject { put("sig", JsonPrimitive("first")) }
        val lastMeta = buildJsonObject { put("sig", JsonPrimitive("last")) }
        val chunks = listOf(
            StreamChunk.TextDelta("t", "a", metadata = firstMeta),
            StreamChunk.TextDelta("t", "b"),
            StreamChunk.TextDelta("t", "c", metadata = lastMeta),
            StreamChunk.TextEnd("t"),
            StreamChunk.TextDelta("u", "d"),
        )

        val coalesced = coalesceStreamChunks(chunks)

        assertEquals(3, coalesced.size)
        val merged = coalesced[0] as StreamChunk.TextDelta
        assertEquals("abc", merged.text)
        assertEquals("last", merged.metadata?.get("sig")?.jsonPrimitive?.content)
        assertEquals(StreamChunk.TextEnd("t"), coalesced[1])
        assertEquals(StreamChunk.TextDelta("u", "d"), coalesced[2])
    }

    @Test
    fun `interleaved ids and different reasoning types are not coalesced`() {
        val chunks = listOf(
            StreamChunk.ReasoningDelta("r", "a"),
            StreamChunk.ReasoningDelta("r", "b"),
            StreamChunk.ReasoningDelta("r", "summary", reasoningType = ReasoningType.SUMMARY_TEXT),
            StreamChunk.TextDelta("t1", "x"),
            StreamChunk.TextDelta("t2", "y"),
            StreamChunk.TextDelta("t1", "z"),
        )

        val coalesced = coalesceStreamChunks(chunks)

        assertEquals(5, coalesced.size)
        assertEquals("ab", (coalesced[0] as StreamChunk.ReasoningDelta).text)
        assertEquals(ReasoningType.REASONING_TEXT, (coalesced[0] as StreamChunk.ReasoningDelta).reasoningType)
        assertEquals(ReasoningType.SUMMARY_TEXT, (coalesced[1] as StreamChunk.ReasoningDelta).reasoningType)
        assertEquals(listOf("x", "y", "z"), coalesced.drop(2).map { (it as StreamChunk.TextDelta).text })
    }

    @Test
    fun `tool call and server tool deltas coalesce with merged metadata`() {
        val chunks = listOf(
            StreamChunk.ToolCallDelta("call-1", toolNameDelta = "sea", inputDelta = "{\"q\":"),
            StreamChunk.ToolCallDelta("call-1", toolNameDelta = "rch", inputDelta = "\"x\"}"),
            StreamChunk.ServerToolStart(
                id = "srv-1",
                toolName = "web_search",
                metadata = buildJsonObject { put("call", JsonPrimitive("raw")) },
            ),
            StreamChunk.ServerToolInputDelta(
                "srv-1",
                "{\"query\":",
                metadata = buildJsonObject { put("first", JsonPrimitive(1)) },
            ),
            StreamChunk.ServerToolInputDelta(
                "srv-1",
                "\"kotlin\"}",
                metadata = buildJsonObject { put("second", JsonPrimitive(2)) },
            ),
            StreamChunk.ServerToolInputEnd("srv-1"),
        )

        val coalesced = coalesceStreamChunks(chunks)

        assertEquals(4, coalesced.size)
        val tool = coalesced[0] as StreamChunk.ToolCallDelta
        assertEquals("search", tool.toolNameDelta)
        assertEquals("{\"q\":\"x\"}", tool.inputDelta)
        val serverInput = coalesced[2] as StreamChunk.ServerToolInputDelta
        assertEquals("{\"query\":\"kotlin\"}", serverInput.inputDelta)
        assertEquals(1, serverInput.metadata?.get("first")?.jsonPrimitive?.content?.toInt())
        assertEquals(2, serverInput.metadata?.get("second")?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun `handleBatch matches sequential handling for mixed interleaved events`() {
        val chunks = listOf(
            StreamChunk.ReasoningStart("r1"),
            StreamChunk.ReasoningDelta("r1", "thin"),
            StreamChunk.ReasoningDelta("r1", "king"),
            StreamChunk.ReasoningEnd("r1"),
            StreamChunk.TextStart("t1"),
            StreamChunk.TextDelta("t1", "Hel"),
            StreamChunk.TextDelta("t1", "lo"),
            StreamChunk.TextStart("t2"),
            StreamChunk.TextDelta("t2", " world"),
            StreamChunk.TextDelta("t1", "!"),
            StreamChunk.ToolCallStart("call-1", toolName = "search"),
            StreamChunk.ToolCallDelta("call-1", inputDelta = "{\"q\":"),
            StreamChunk.ToolCallDelta("call-1", inputDelta = "\"kotlin\"}"),
            StreamChunk.ToolCallEnd("call-1"),
            StreamChunk.TextEnd("t1"),
            StreamChunk.TextEnd("t2"),
            StreamChunk.Usage(TokenUsage(promptTokens = 12, completionTokens = 4)),
        )

        val initial = listOf(UIMessage.user("hi"))
        var sequential = initial
        val sequentialHandler = StreamChunkHandler(model)
        for (chunk in chunks) {
            sequential = sequentialHandler.handle(sequential, chunk)
        }

        val batchedHandler = StreamChunkHandler(model)
        val batched = batchedHandler.handleBatch(initial, chunks)

        val sequentialAssistant = sequential.last()
        val assistant = batched.last()
        assertEquals(MessageRole.ASSISTANT, assistant.role)
        assertEquals(sequentialAssistant.role, assistant.role)
        assertEquals(sequentialAssistant.parts.size, assistant.parts.size)
        assertEquals(sequentialAssistant.usage, assistant.usage)
        assertEquals(
            sequentialAssistant.parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
            assistant.parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
        )
        assertEquals("Hello! world", assistant.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
        val sequentialReasoning = sequentialAssistant.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        val batchedReasoning = assistant.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(sequentialReasoning.reasoning, batchedReasoning.reasoning)
        assertTrue(sequentialReasoning.finishedAt != null)
        assertTrue(batchedReasoning.finishedAt != null)
        val sequentialTool = sequentialAssistant.parts.filterIsInstance<UIMessagePart.Tool>().single()
        val tool = assistant.parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals(sequentialTool, tool)
        assertEquals("search", tool.toolName)
        assertEquals("{\"q\":\"kotlin\"}", tool.input)
    }

    @Test
    fun `handleBatch preserves tool call id reuse across separate requests`() {
        val executed = UIMessagePart.Tool(
            toolCallId = "call_0",
            toolName = "read",
            input = """{"path":"a"}""",
            output = listOf(UIMessagePart.Text("done")),
        )
        val initial = listOf(
            UIMessage.user("go"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(executed)),
        )
        val chunks = listOf(
            StreamChunk.ToolCallStart("call_0", toolName = "write"),
            StreamChunk.ToolCallDelta("call_0", inputDelta = """{"path":"""),
            StreamChunk.ToolCallStart("call_0", toolName = "write"),
            StreamChunk.ToolCallDelta("call_0", inputDelta = "\"b\"}"),
        )

        var sequential = initial
        val sequentialHandler = StreamChunkHandler(model)
        for (chunk in chunks) {
            sequential = sequentialHandler.handle(sequential, chunk)
        }
        val batched = StreamChunkHandler(model).handleBatch(initial, chunks)

        val tools = batched.last().getTools()
        assertEquals(sequential.last().getTools(), tools)
        assertEquals(2, tools.size)
        assertEquals(executed, tools[0])
        assertEquals("""{"path":"b"}""", tools[1].input)
        assertTrue(tools.map { it.toolCallId }.toSet().size == 2)
    }

    @Test
    fun `empty batch returns input unchanged`() {
        val messages = listOf(UIMessage.user("hi"))
        val result = StreamChunkHandler(model).handleBatch(messages, emptyList())
        assertSame(messages, result)
    }
}
