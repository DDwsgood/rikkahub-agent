package me.rerere.llamacpp

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlinx.coroutines.flow.toList
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRequestMapperRegressionTest {

    @Test
    fun `non-text parts become placeholders instead of being silently dropped`() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("look "),
                UIMessagePart.Image("file:///a.png"),
                UIMessagePart.Document("file:///d", "doc.pdf"),
                UIMessagePart.Audio("file:///a.mp3"),
            ),
        )
        val content = JSONObject(ChatRequestMapper.toRequestJson(listOf(message), emptyList()))
            .getJSONArray("messages").getJSONObject(0).getString("content")
        assertEquals("look [image][document: doc.pdf][audio]", content)
    }

    @Test
    fun `trimToBudget never leaves an orphan TOOL message or splits a tool pair`() {
        val system = UIMessage.system("sys")
        val assistantWithTool = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "c1",
                    toolName = "tool",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("result")),
                )
            ),
        )
        val toolMessage = UIMessage(role = MessageRole.TOOL, parts = listOf(UIMessagePart.Text("result")))
        val user = UIMessage.user("latest")
        val messages = listOf(system, assistantWithTool, toolMessage, user)

        val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = 100)
        assertTrue("latest user must survive", trimmed.contains(user))
        assertTrue("system must survive", trimmed.contains(system))
        // The assistant+TOOL group is dropped atomically: either both or neither.
        assertFalse(trimmed.contains(assistantWithTool) && !trimmed.contains(toolMessage))
        assertFalse(trimmed.contains(toolMessage) && !trimmed.contains(assistantWithTool))
    }

    @Test
    fun `request json forwards sampling and thinking hints when supplied`() {
        val json = JSONObject(
            ChatRequestMapper.toRequestJson(
                messages = listOf(UIMessage.user("hi")),
                tools = emptyList(),
                temperature = 0.4f,
                topP = 0.8f,
                enableThinking = false,
            )
        )
        assertEquals(0.4, json.getDouble("temperature"), 0.0001)
        assertEquals(0.8, json.getDouble("top_p"), 0.0001)
        assertEquals(false, json.getBoolean("enable_thinking"))
    }

    @Test
    fun `provider streams usage, tool_calls finish reason, and filters dropped tools`() = kotlinx.coroutines.runBlocking {
        val capturedRequest = java.util.concurrent.atomic.AtomicReference<String>()
        val native = object : LlamaCppNative by NoopNative() {
            override fun loadModel(path: String): Long = 1L
            override fun modelInfo(handle: Long): String = """
                {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
                 "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":4096,
                 "sliding_window":0,"weights_bytes":2600000000}
            """.trimIndent()
            override fun applyTemplate(modelHandle: Long, requestJson: String): String {
                capturedRequest.set(requestJson)
                return "{}"
            }
            override fun generate(
                ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
                maxTokens: Int, onPiece: (String) -> Boolean,
            ) {
                onPiece("ok")
            }
            override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
                """{"role":"assistant","content":"","reasoning_content":"",
                    "tool_calls":[{"id":"call_1","type":"function",
                      "function":{"name":"do_thing","arguments":"{}"}}]}"""
        }
        val runtime = LlamaCppRuntime(native)
        val requestTools = (1..40).map { i ->
            Tool(
                name = "tool_$i",
                description = "test tool $i",
                execute = { emptyList() },
            )
        }
        val tools = requestTools.map { i ->
            ToolDeclaration(i.name, 700)
        }
        runtime.load("/tmp/m.gguf", tools, 500, 12_000_000_000L)
        val dropped = runtime.droppedToolNames()
        assertTrue("expected some tools dropped", dropped.isNotEmpty())

        val params = TextGenerationParams(
            model = Model(modelId = "test.gguf"),
            maxTokens = 32,
            reasoningLevel = ReasoningLevel.OFF,
            tools = requestTools,
        )
        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = params,
        ).toList()
        val request = JSONObject(capturedRequest.get())
        val sentToolNames = if (request.has("tools")) {
            val arr = request.getJSONArray("tools")
            (0 until arr.length()).map { arr.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
        } else emptySet()
        assertTrue("dropped tools must not be in request", sentToolNames.none { it in dropped })
        assertTrue(sentToolNames.isNotEmpty())
        assertFalse(request.getBoolean("enable_thinking"))
        assertTrue(chunks.any { it is me.rerere.ai.ui.StreamChunk.Usage })
        val finish = chunks.filterIsInstance<me.rerere.ai.ui.StreamChunk.Finish>().single()
        assertEquals("tool_calls", finish.finishReason)
        runtime.unload()
    }
}
