package me.rerere.ai.provider.providers.claude

import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.collectTextGenerationResult
import me.rerere.ai.provider.providers.okHttpClientReturning
import me.rerere.ai.provider.providers.okHttpClientThrowing
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ClaudeStreamingTest {
    private val model = Model(modelId = "claude-test")
    private val setting = ProviderSetting.Claude(baseUrl = "https://example.test/v1")

    private fun collectFailure(client: okhttp3.OkHttpClient): Throwable? = runBlocking {
        runCatching {
            withTimeout(3_000) {
                ClaudeProvider(client).streamText(
                    setting,
                    listOf(UIMessage.user("hi")),
                    TextGenerationParams(model = model),
                ).collectTextGenerationResult(model)
            }
        }.exceptionOrNull()
    }

    @Test
    fun `empty error body fails with status instead of close null`() {
        val failure = collectFailure(okHttpClientReturning(code = 500, body = ""))
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(500, failure.statusCode)
        assertTrue(failure.message.orEmpty().contains("HTTP 500"))
    }

    @Test
    fun `html error body keeps status and body`() {
        val failure = collectFailure(
            okHttpClientReturning(
                code = 502,
                body = "<html>Bad Gateway</html>",
                contentType = "text/html",
            )
        )
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(502, failure.statusCode)
        assertTrue(failure.message.orEmpty().contains("Bad Gateway"))
    }

    @Test
    fun `json auth error keeps status and retry after`() {
        val failure = collectFailure(
            okHttpClientReturning(
                code = 401,
                body = """{"error":{"type":"authentication_error","message":"invalid x-api-key"}}""",
                headers = mapOf("Retry-After" to "3"),
            )
        )
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(401, failure.statusCode)
        assertEquals(3_000L, failure.retryAfterMs)
        assertTrue(failure.message.orEmpty().contains("invalid x-api-key"))
    }

    @Test
    fun `connection failure propagates non null exception`() {
        val failure = collectFailure(okHttpClientThrowing(IOException("connection reset")))
        assertTrue("expected IOException, got $failure", failure is IOException)
        assertTrue(failure!!.message.orEmpty().contains("connection reset"))
    }

    @Test
    fun `claude sse stream still collects text`() = runBlocking {
        val sse = buildString {
            append("event: message_start\n")
            append("data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-test\"}}\n\n")
            append("event: content_block_start\n")
            append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\n")
            append("event: content_block_stop\n")
            append("data: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
            append("event: message_stop\n")
            append("data: {\"type\":\"message_stop\"}\n\n")
        }
        val result = withTimeout(3_000) {
            ClaudeProvider(okHttpClientReturning(code = 200, body = sse, contentType = "text/event-stream"))
                .streamText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = model))
                .collectTextGenerationResult(model)
        }
        assertEquals("ok", result.message.toText())
    }

    @Test
    fun `cancelling stream after first text chunk completes cleanly`() = runBlocking {
        val sse = buildString {
            append("event: message_start\n")
            append("data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"model\":\"claude-test\"}}\n\n")
            append("event: content_block_start\n")
            append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"a\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"b\"}}\n\n")
            append("event: content_block_stop\n")
            append("data: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
            append("event: message_stop\n")
            append("data: {\"type\":\"message_stop\"}\n\n")
        }
        val chunks = withTimeout(3_000) {
            ClaudeProvider(okHttpClientReturning(code = 200, body = sse, contentType = "text/event-stream"))
                .streamText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = model))
                .filterIsInstance<StreamChunk.TextDelta>()
                .take(1)
                .toList()
        }
        assertEquals(listOf("a"), chunks.map { it.text })
    }
}
