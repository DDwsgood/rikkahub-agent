package me.rerere.rikkahub.data.ai

import okhttp3.ResponseBody.Companion.toResponseBody
import me.rerere.common.android.Logging
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RequestLoggingInterceptorTest {

    @Test
    fun `one-shot request body is not consumed by request logging`() {
        val previous = Logging.isRequestLoggingEnabled()
        Logging.clear()
        Logging.setRequestLoggingEnabled(true)
        try {
            var writes = 0
            val oneShot = object : RequestBody() {
                override fun contentType() = "text/plain".toMediaType()
                override fun writeTo(sink: BufferedSink) {
                    writes++
                    if (writes > 1) throw IOException("one-shot body already consumed")
                    sink.writeUtf8("secret-token=ONE_SHOT_SECRET")
                }

                override fun isOneShot(): Boolean = true
            }
            var terminalBody: String? = null
            val client = OkHttpClient.Builder()
                .addInterceptor(RequestLoggingInterceptor())
                .addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    terminalBody = buffer.readUtf8()
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                .build()

            client.newCall(
                Request.Builder()
                    .url("https://example.com/api?token=QUERY_SECRET")
                    .header("Authorization", "Bearer HEADER_SECRET")
                    .post(oneShot)
                    .build()
            ).execute().use { response ->
                assertEquals(200, response.code)
            }

            assertEquals("one-shot body must be written exactly once", 1, writes)
            assertEquals("secret-token=ONE_SHOT_SECRET", terminalBody)
            val log = Logging.getRequestLogs().first()
            assertTrue(
                "one-shot body should be skipped in logs: ${log.requestBody}",
                log.requestBody.orEmpty().contains("one-shot"),
            )
            assertFalse(log.url.contains("QUERY_SECRET"))
            assertFalse(log.requestHeaders.values.joinToString().contains("HEADER_SECRET"))
        } finally {
            Logging.clear()
            Logging.setRequestLoggingEnabled(previous)
        }
    }

    @Test
    fun `repeatable request body is captured with secrets redacted`() {
        val previous = Logging.isRequestLoggingEnabled()
        Logging.clear()
        Logging.setRequestLoggingEnabled(true)
        try {
            val client = OkHttpClient.Builder()
                .addInterceptor(RequestLoggingInterceptor())
                .addInterceptor { chain ->
                    val request = chain.request()
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    assertEquals("""{"apiKey":"BODY_SECRET","keep":"ok"}""", buffer.readUtf8())
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody("text/plain".toMediaType()))
                        .build()
                }
                .build()

            client.newCall(
                Request.Builder()
                    .url("https://example.com/v1/messages")
                    .header("X-Api-Key", "HEADER_SECRET")
                    .post(
                        """{"apiKey":"BODY_SECRET","keep":"ok"}"""
                            .toRequestBody("application/json".toMediaType())
                    )
                    .build()
            ).execute().use { response ->
                assertEquals(200, response.code)
            }

            val log = Logging.getRequestLogs().first()
            assertTrue(log.requestBody.orEmpty().contains("keep"))
            assertFalse(log.requestBody.orEmpty().contains("BODY_SECRET"))
            assertFalse(log.requestHeaders.values.joinToString().contains("HEADER_SECRET"))
        } finally {
            Logging.clear()
            Logging.setRequestLoggingEnabled(previous)
        }
    }
}
