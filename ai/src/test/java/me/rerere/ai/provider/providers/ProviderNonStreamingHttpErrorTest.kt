package me.rerere.ai.provider.providers

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ProviderNonStreamingHttpErrorTest {
    private val admissionBody =
        """{"error":{"message":"Retry shortly.","code":429,"metadata":{"limit_source":"openrouter_admission_control"}}}"""

    private fun client() = okHttpClientReturning(
        code = 429,
        body = admissionBody,
        headers = mapOf("Retry-After" to "7"),
    )

    private suspend fun assertAdmissionFailure(block: suspend () -> Unit) {
        val failure = runCatching {
            withTimeout(3_000) { block() }
        }.exceptionOrNull()
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(429, failure.statusCode)
        assertEquals(7_000L, failure.retryAfterMs)
        assertEquals("openrouter_admission_control", failure.limitSource)
        assertEquals("Retry shortly.", failure.message)
    }

    @Test
    fun `chat completions non-streaming http error carries status retry after and limit source`() = runBlocking {
        val api = ChatCompletionsAPI(client(), KeyRoulette.default())
        assertAdmissionFailure {
            api.generateText(
                ProviderSetting.OpenAI(baseUrl = "https://example.test/v1"),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "gpt-test")),
            )
        }
    }

    @Test
    fun `responses api non-streaming http error carries status retry after and limit source`() = runBlocking {
        val api = ResponseAPI(client())
        assertAdmissionFailure {
            api.generateText(
                ProviderSetting.OpenAI(baseUrl = "https://example.test/v1"),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "gpt-test")),
            )
        }
    }

    @Test
    fun `claude non-streaming http error carries status retry after and limit source`() = runBlocking {
        val api = ClaudeProvider(client())
        assertAdmissionFailure {
            api.generateText(
                ProviderSetting.Claude(baseUrl = "https://example.test/v1"),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "claude-test")),
            )
        }
    }

    @Test
    fun `google non-streaming http error carries status retry after and limit source`() = runBlocking {
        val api = GoogleProvider(client())
        assertAdmissionFailure {
            api.generateText(
                ProviderSetting.Google(baseUrl = "https://example.test/v1beta"),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "gemini-test")),
            )
        }
    }

    private fun failingErrorBodyClient(code: Int): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("HTTP $code")
                .body(object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength(): Long = -1L
                    override fun source(): BufferedSource = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            throw IOException("error body read failed")
                        }

                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }.buffer()
                })
                .build()
        }
        .build()

    private suspend fun assertBodyReadFailure(block: suspend () -> Unit) {
        val failure = runCatching {
            withTimeout(3_000) { block() }
        }.exceptionOrNull()
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        failure as HttpException
        assertEquals(502, failure.statusCode)
        val cause = failure.cause
        assertTrue("expected body-read IOException cause, got $cause", cause is IOException)
        assertTrue(failure.message.orEmpty().contains("HTTP 502"))
        assertEquals("error body read failed", cause?.message)
    }

    @Test
    fun `non-streaming body read failure keeps status and transport cause for every provider`() = runBlocking {
        val params = TextGenerationParams(model = Model(modelId = "gpt-test"))
        assertBodyReadFailure {
            ChatCompletionsAPI(failingErrorBodyClient(502), KeyRoulette.default()).generateText(
                ProviderSetting.OpenAI(baseUrl = "https://example.test/v1"),
                listOf(UIMessage.user("hi")),
                params,
            )
        }
        assertBodyReadFailure {
            ResponseAPI(failingErrorBodyClient(502)).generateText(
                ProviderSetting.OpenAI(baseUrl = "https://example.test/v1"),
                listOf(UIMessage.user("hi")),
                params,
            )
        }
        assertBodyReadFailure {
            ClaudeProvider(failingErrorBodyClient(502)).generateText(
                ProviderSetting.Claude(baseUrl = "https://example.test/v1"),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "claude-test")),
            )
        }
        assertBodyReadFailure {
            GoogleProvider(failingErrorBodyClient(502)).generateText(
                ProviderSetting.Google(baseUrl = "https://example.test/v1beta"),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "gemini-test")),
            )
        }
    }
}
