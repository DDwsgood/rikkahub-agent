package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.collectTextGenerationResult
import me.rerere.ai.provider.providers.okHttpClientReturning
import me.rerere.ai.provider.providers.okHttpClientThrowing
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ChatCompletionsStreamingTest {
    private val model = Model(modelId = "gpt-test")
    private val setting = ProviderSetting.OpenAI(baseUrl = "https://example.test/v1")

    private fun api(client: okhttp3.OkHttpClient) =
        ChatCompletionsAPI(client, KeyRoulette.default())

    private fun collectFailure(client: okhttp3.OkHttpClient): Throwable? = runBlocking {
        runCatching {
            withTimeout(3_000) {
                api(client).streamText(
                    setting,
                    listOf(UIMessage.user("hi")),
                    TextGenerationParams(model = model),
                ).collectTextGenerationResult(model)
            }
        }.exceptionOrNull()
    }

    @Test
    fun `non json error body keeps status and body instead of closing normally`() {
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
        assertTrue(failure.message.orEmpty().contains("HTTP 502"))
        assertTrue(failure.message.orEmpty().contains("Bad Gateway"))
    }

    @Test
    fun `empty error body still fails with http status`() {
        val failure = collectFailure(okHttpClientReturning(code = 500, body = ""))
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(500, failure.statusCode)
        assertTrue(failure.message.orEmpty().contains("HTTP 500"))
    }

    @Test
    fun `json error body preserves status code and retry after`() {
        val failure = collectFailure(
            okHttpClientReturning(
                code = 401,
                body = """{"error":{"message":"invalid api key"}}""",
                headers = mapOf("Retry-After" to "2"),
            )
        )
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(401, failure.statusCode)
        assertEquals(2_000L, failure.retryAfterMs)
        assertTrue(failure.message.orEmpty().contains("invalid api key"))
    }

    @Test
    fun `openrouter admission 429 preserves limit source`() {
        val failure = collectFailure(
            okHttpClientReturning(
                code = 429,
                body = """{"error":{"message":"Retry shortly.","metadata":{"limit_source":"openrouter_admission_control"}}}""",
                headers = mapOf("Retry-After" to "7"),
            )
        )
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(429, failure.statusCode)
        assertEquals("openrouter_admission_control", failure.limitSource)
        assertEquals(7_000L, failure.retryAfterMs)
    }

    @Test
    fun `connection failure propagates non null exception`() {
        val failure = collectFailure(okHttpClientThrowing(IOException("connection reset")))
        assertTrue("expected IOException, got $failure", failure is IOException)
        assertTrue(failure!!.message.orEmpty().contains("connection reset"))
    }

    @Test
    fun `stream parses unknown annotations and openrouter usage cost`() = runBlocking {
        val sse = buildString {
            append("data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"ok\",\"annotations\":[{\"type\":\"url_citation\",\"url_citation\":{\"title\":\"Example\",\"url\":\"https://example.org\"}},{\"type\":\"file_citation\",\"file_id\":\"f1\"},{\"missing_type\":true}]}}]}\n\n")
            append("data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2,\"total_tokens\":12,\"cost\":0.012,\"prompt_tokens_details\":{\"cached_tokens\":4}}}\n\n")
            append("data: [DONE]\n\n")
        }
        val result = withTimeout(3_000) {
            api(okHttpClientReturning(code = 200, body = sse, contentType = "text/event-stream"))
                .streamText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = model))
                .collectTextGenerationResult(model)
        }
        assertEquals("ok", result.message.toText())
        assertEquals(1, result.message.annotations.size)
        val citation = result.message.annotations.single()
        assertTrue(citation is UIMessageAnnotation.UrlCitation)
        assertEquals("Example", (citation as UIMessageAnnotation.UrlCitation).title)
        assertEquals(0.012, result.usage?.cost ?: 0.0, 0.000001)
        assertEquals(4, result.usage?.cachedTokens)
        assertEquals(10, result.usage?.promptTokens)
    }

    @Test
    fun `cancelling stream after first text chunk completes cleanly`() = runBlocking {
        val sse = buildString {
            append("data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"a\"}}]}\n\n")
            append("data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-test\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"b\"}}]}\n\n")
            append("data: [DONE]\n\n")
        }
        val chunks = withTimeout(3_000) {
            api(okHttpClientReturning(code = 200, body = sse, contentType = "text/event-stream"))
                .streamText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = model))
                .filterIsInstance<StreamChunk.TextDelta>()
                .take(1)
                .toList()
        }
        assertEquals(listOf("a"), chunks.map { it.text })
        assertNotNull(chunks.single().id)
    }
}
