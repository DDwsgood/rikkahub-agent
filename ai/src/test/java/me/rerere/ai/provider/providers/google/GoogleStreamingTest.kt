package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

class GoogleStreamingTest {
    private val model = Model(modelId = "gemini-test")
    private val setting = ProviderSetting.Google(baseUrl = "https://example.test/v1beta")

    private fun collectFailure(client: okhttp3.OkHttpClient): Throwable? = runBlocking {
        runCatching {
            withTimeout(3_000) {
                GoogleProvider(client).streamText(
                    setting,
                    listOf(UIMessage.user("hi")),
                    TextGenerationParams(model = model),
                ).collectTextGenerationResult(model)
            }
        }.exceptionOrNull()
    }

    @Test
    fun `empty error body fails with status`() {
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
    fun `json error keeps status retry after and provider message`() {
        val failure = collectFailure(
            okHttpClientReturning(
                code = 401,
                body = """{"error":{"message":"API key not valid"}}""",
                headers = mapOf("Retry-After" to "4"),
            )
        )
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(401, failure.statusCode)
        assertEquals(4_000L, failure.retryAfterMs)
        assertTrue(failure.message.orEmpty().contains("API key not valid"))
    }

    @Test
    fun `connection failure propagates non null exception`() {
        val failure = collectFailure(okHttpClientThrowing(IOException("connection reset")))
        assertTrue("expected IOException, got $failure", failure is IOException)
        assertTrue(failure!!.message.orEmpty().contains("connection reset"))
    }
}
