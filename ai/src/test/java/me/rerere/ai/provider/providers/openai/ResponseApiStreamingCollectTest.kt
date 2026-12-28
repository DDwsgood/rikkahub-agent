package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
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
import me.rerere.ai.provider.providers.okHttpClientReturning
import me.rerere.ai.provider.providers.okHttpClientThrowing
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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

    private fun collectFailure(client: OkHttpClient): Throwable? = runBlocking {
        runCatching {
            withTimeout(3_000) {
                ResponseAPI(client).streamText(
                    ProviderSetting.OpenAI(),
                    listOf(UIMessage.user("hi")),
                    TextGenerationParams(model = Model(modelId = "gpt-test")),
                ).collectTextGenerationResult(Model(modelId = "gpt-test"))
            }
        }.exceptionOrNull()
    }

    @Test
    fun `http html error preserves status and body`() {
        val failure = collectFailure(
            okHttpClientReturning(
                code = 502,
                body = "<html>Bad Gateway</html>",
                contentType = "text/html",
            )
        )
        assertTrue("expected IOException, got $failure", failure is IOException)
        val error = failure!!
        assertTrue(error.message.orEmpty().contains("HTTP 502"))
        assertTrue(error.message.orEmpty().contains("Bad Gateway"))
        val status = generateSequence(error) { it.cause }
            .filterIsInstance<HttpException>()
            .firstOrNull()?.statusCode
        assertEquals(502, status)
    }

    @Test
    fun `http json error preserves status code and retry after`() {
        val failure = collectFailure(
            okHttpClientReturning(
                code = 429,
                body = """{"error":{"message":"rate limited","code":"rate_limit_exceeded"}}""",
                headers = mapOf("Retry-After" to "2"),
            )
        )
        assertTrue("expected IOException, got $failure", failure is IOException)
        val error = failure!!
        val http = generateSequence(error) { it.cause }
            .filterIsInstance<HttpException>()
            .firstOrNull()
        assertNotNull("expected HttpException in cause chain", http)
        assertEquals(429, http!!.statusCode)
        assertEquals(2_000L, http.retryAfterMs)
        assertTrue(error.message.orEmpty().contains("rate limited"))
    }

    @Test
    fun `empty error body fails with status`() {
        val failure = collectFailure(okHttpClientReturning(code = 500, body = ""))
        assertTrue("expected IOException, got $failure", failure is IOException)
        val error = failure!!
        val status = generateSequence(error) { it.cause }
            .filterIsInstance<HttpException>()
            .firstOrNull()?.statusCode
        assertEquals(500, status)
        assertTrue(error.message.orEmpty().contains("HTTP 500"))
    }

    @Test
    fun `connection failure propagates non null exception`() {
        val failure = collectFailure(okHttpClientThrowing(IOException("connection reset")))
        assertTrue("expected IOException, got $failure", failure is IOException)
        assertTrue(failure!!.message.orEmpty().contains("connection reset"))
    }

    @Test
    fun `cancelling stream after first text delta completes cleanly`() = runBlocking {
        val sse = buildString {
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\"item_id\":\"msg_1\",\"content_index\":0,\"delta\":\"a\"}\n\n")
            append("event: response.output_text.delta\n")
            append("data: {\"type\":\"response.output_text.delta\",\"item_id\":\"msg_1\",\"content_index\":0,\"delta\":\"b\"}\n\n")
            append("event: response.completed\n")
            append("data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"model\":\"gpt-test\",\"status\":\"completed\"}}\n\n")
        }
        val chunks = withTimeout(3_000) {
            ResponseAPI(okHttpClientReturning(code = 200, body = sse, contentType = "text/event-stream"))
                .streamText(
                    ProviderSetting.OpenAI(),
                    listOf(UIMessage.user("hi")),
                    TextGenerationParams(model = Model(modelId = "gpt-test")),
                )
                .filterIsInstance<StreamChunk.TextDelta>()
                .take(1)
                .toList()
        }
        assertEquals(listOf("a"), chunks.map { it.text })
    }
}
