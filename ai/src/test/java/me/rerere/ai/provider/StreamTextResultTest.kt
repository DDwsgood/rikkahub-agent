package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTextResultTest {
    private val model = Model(modelId = "test-model")

    @Test
    fun `collects text deltas usage and finish metadata into a final result`() = runBlocking {
        val usage = TokenUsage(promptTokens = 12, completionTokens = 3, totalTokens = 15)
        val result = flowOf(
            StreamChunk.TextStart("t1"),
            StreamChunk.TextDelta("t1", "Hello, "),
            StreamChunk.TextDelta("t1", "world"),
            StreamChunk.TextEnd("t1"),
            StreamChunk.Usage(usage),
            StreamChunk.Finish(finishReason = "stop", responseId = "resp_1", model = "served-model"),
        ).collectTextGenerationResult(model)

        assertEquals("Hello, world", result.message.toText())
        assertEquals("resp_1", result.id)
        assertEquals("served-model", result.model)
        assertEquals("stop", result.finishReason)
        assertEquals(usage, result.usage)
        assertEquals(MessageRole.ASSISTANT, result.message.role)
        assertNotNull(result.message.finishedAt)
    }

    @Test
    fun `collects tool call deltas and reasoning`() = runBlocking {
        val result = flowOf(
            StreamChunk.ReasoningStart("r1"),
            StreamChunk.ReasoningDelta("r1", "thinking"),
            StreamChunk.ReasoningEnd("r1"),
            StreamChunk.ToolCallStart("call_1", "get_time"),
            StreamChunk.ToolCallDelta("call_1", inputDelta = "{\"tz\":"),
            StreamChunk.ToolCallDelta("call_1", inputDelta = "\"UTC\"}"),
            StreamChunk.ToolCallEnd("call_1"),
            StreamChunk.Finish(finishReason = "tool_calls", responseId = "resp_tools"),
        ).collectTextGenerationResult(model)

        assertEquals("resp_tools", result.id)
        assertEquals("tool_calls", result.finishReason)
        assertEquals("thinking", result.message.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        val tool = result.message.parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("get_time", tool.toolName)
        assertEquals("{\"tz\":\"UTC\"}", tool.input)
        assertTrue(result.message.parts.any { it is UIMessagePart.Tool })
    }

    @Test
    fun `finalizes partial output when stream closes without finish chunk`() = runBlocking {
        val result = flowOf(
            StreamChunk.ReasoningStart("r1"),
            StreamChunk.TextDelta("t1", "partial"),
        ).collectTextGenerationResult(model)

        assertEquals(
            "partial",
            result.message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text },
        )
        assertEquals(model.modelId, result.model)
        assertNull(result.finishReason)
        assertNotNull(result.message.finishedAt)
        assertNotNull(result.message.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `propagates stream errors instead of returning partial output`() {
        val error = flow<StreamChunk> {
            emit(StreamChunk.TextDelta("t1", "partial"))
            throw IOException("connection reset")
        }
        val failure = runCatching {
            runBlocking { error.collectTextGenerationResult(model) }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals("connection reset", failure?.message)
    }

    @Test
    fun `propagates cancellation to the producer`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val stream: Flow<StreamChunk> = flow {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val job = launch {
            try {
                stream.collectTextGenerationResult(model)
            } catch (_: CancellationException) {
                // expected
            }
        }
        started.await()
        job.cancel()
        job.join()
        cancelled.await()
        assertTrue(job.isCancelled)
    }

    @Test
    fun `provider helper uses streamText and never calls generateText`() = runBlocking {
        var generateTextCalls = 0
        val provider = object : Provider<ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> =
                emptyList()

            override suspend fun generateText(
                providerSetting: ProviderSetting.OpenAI,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult {
                generateTextCalls++
                error("non-streaming path must not be used")
            }

            override suspend fun streamText(
                providerSetting: ProviderSetting.OpenAI,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flowOf(
                StreamChunk.TextDelta("t1", "streamed"),
                StreamChunk.Finish(finishReason = "stop", responseId = "resp_stream"),
            )

            override suspend fun generateImage(
                providerSetting: ProviderSetting,
                params: ImageGenerationParams,
            ): Flow<ImageGenerationItem> = error("unused")
        }

        val result = provider.generateTextFromStream(
            providerSetting = ProviderSetting.OpenAI(),
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = model),
        )

        assertEquals(0, generateTextCalls)
        assertEquals("streamed", result.message.toText())
        assertEquals("resp_stream", result.id)
    }
}
