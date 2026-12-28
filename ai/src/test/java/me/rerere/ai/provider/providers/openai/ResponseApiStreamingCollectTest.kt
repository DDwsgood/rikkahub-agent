package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.StreamChunk
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.collectTextGenerationResult
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponseApiStreamingCollectTest {
    @Test
    fun `collects a complete responses SSE stream`() = runBlocking {
        val sse = buildString {
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\"item_id\":\"msg_1\",\"content_index\":0,\"delta\":\"ok\"}\n\n")
            append("event: response.completed\n")
            append("data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"model\":\"gpt-test\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":2,\"total_tokens\":12}}}\n\n")
        }
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/event-stream")
                    .body(sse.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()
        val api = ResponseAPI(client)
        val model = Model(modelId = "gpt-test")
        val result = withTimeout(5_000) {
            api.streamText(
                ProviderSetting.OpenAI(),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = model),
            ).collectTextGenerationResult(model)
        }
        assertEquals("ok", result.message.toText())
        assertEquals("resp_1", result.id)
    }

    @Test
    fun `non-sse error response fails instead of hanging`() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(500)
                    .message("Server Error")
                    .body("boom".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        val api = ResponseAPI(client)
        val model = Model(modelId = "gpt-test")
        val failure = runCatching {
            withTimeout(2_000) {
                val outer: Flow<StreamChunk> = flow {
                    emitAll(api.streamText(
                        ProviderSetting.OpenAI(),
                        listOf(UIMessage.user("hi")),
                        TextGenerationParams(model = model),
                    ))
                }
                outer.collectTextGenerationResult(model)
            }
        }.exceptionOrNull()
        assertTrue("expected stream error, got $failure", failure is java.io.IOException)
    }
}
