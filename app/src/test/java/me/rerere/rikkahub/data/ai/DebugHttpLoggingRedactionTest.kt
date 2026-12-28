package me.rerere.rikkahub.data.ai

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugHttpLoggingRedactionTest {

    @Test
    fun `sensitive authorization bearer basic and cookie headers are redacted`() {
        val bearer = DebugHttpLogRedactor.sanitizeLine("Authorization: Bearer sk-synthetic-SECRET")
        assertEquals("Authorization: ***", bearer)
        assertFalse(bearer.contains("SECRET"))

        val basic = DebugHttpLogRedactor.sanitizeLine(
            "Proxy-Authorization: Basic dXNlcjpwYXNz",
        )
        assertEquals("Proxy-Authorization: ***", basic)
        assertFalse(basic.contains("dXNlcjpwYXNz"))

        val cookie = DebugHttpLogRedactor.sanitizeLine("Cookie: session=COOKIE_VALUE; theme=dark")
        assertEquals("Cookie: ***", cookie)
        assertFalse(cookie.contains("COOKIE_VALUE"))

        val setCookie = DebugHttpLogRedactor.sanitizeLine(
            "Set-Cookie: sid=SET_COOKIE_SECRET; Path=/; HttpOnly",
        )
        assertEquals("Set-Cookie: ***", setCookie)
        assertFalse(setCookie.contains("SET_COOKIE_SECRET"))

        assertEquals("x-api-key: ***", DebugHttpLogRedactor.sanitizeLine("x-api-key: KEY_123"))
        assertEquals("X-Goog-Api-Key: ***", DebugHttpLogRedactor.sanitizeLine("X-Goog-Api-Key: GOOG_SECRET"))
        assertEquals("X-Custom-Token: ***", DebugHttpLogRedactor.sanitizeLine("X-Custom-Token: TOK"))
        assertEquals("X-Secret: ***", DebugHttpLogRedactor.sanitizeLine("X-Secret: TOP_SECRET"))
    }

    @Test
    fun `multiple headers are sanitized independently and non-sensitive headers stay intact`() {
        val lines = listOf(
            "Authorization: Bearer HEADER_SECRET",
            "Cookie: a=1; b=2",
            "Content-Type: application/json; charset=utf-8",
            "User-Agent: RikkaHub-Android/2.6.1",
            "X-Request-Id: req-123",
            "Accept-Language: en-US",
        ).map(DebugHttpLogRedactor::sanitizeLine)
        assertEquals("Authorization: ***", lines[0])
        assertEquals("Cookie: ***", lines[1])
        assertEquals("Content-Type: application/json; charset=utf-8", lines[2])
        assertEquals("User-Agent: RikkaHub-Android/2.6.1", lines[3])
        assertEquals("X-Request-Id: req-123", lines[4])
        assertEquals("Accept-Language: en-US", lines[5])
        assertFalse(lines.joinToString("\n").contains("HEADER_SECRET"))
    }

    @Test
    fun `URL userinfo and query values are redacted while method path and status remain`() {
        val requestLine = DebugHttpLogRedactor.sanitizeLine(
            "--> GET https://user:pass@api.example.com/v1/messages?api_key=QUERY_SECRET&safe=visible",
        )
        assertTrue(requestLine.startsWith("--> GET https://***@api.example.com/v1/messages?"))
        assertTrue(requestLine.contains("api_key=***"))
        assertTrue(requestLine.contains("safe=***"))
        assertFalse(requestLine.contains("user:pass"))
        assertFalse(requestLine.contains("QUERY_SECRET"))
        assertFalse(requestLine.contains("visible"))

        val responseLine = DebugHttpLogRedactor.sanitizeLine(
            "<-- 200 OK https://api.example.com/v1/models?token=RESPONSE_QUERY_SECRET",
        )
        assertEquals("<-- 200 OK https://api.example.com/v1/models?token=***", responseLine)
    }

    @Test
    fun `inline bearer tokens in arbitrary log lines are redacted too`() {
        val line = DebugHttpLogRedactor.sanitizeLine(
            "header injection check Bearer sk-inline-secret and Basic dXNlcjpwYXNz",
        )
        assertEquals("header injection check Bearer *** and Basic ***", line)
    }

    @Test
    fun `HttpLoggingInterceptor with redacting logger never emits real secrets`() {
        val captured = mutableListOf<String>()
        val logger = RedactingHttpLoggingLogger { message -> captured.add(message) }
        val logging = HttpLoggingInterceptor(logger).apply {
            level = HttpLoggingInterceptor.Level.HEADERS
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(logging)
            .addInterceptor { chain ->
                val request = chain.request()
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .addHeader("Set-Cookie", "sid=SET_COOKIE_SECRET; Path=/")
                    .addHeader("Content-Type", "application/json")
                    .body("""{"ok":true}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        client.newCall(
            Request.Builder()
                .url("https://user:pass@api.example.com/v1/chat?api_key=QUERY_SECRET&alt=json")
                .header("Authorization", "Bearer HEADER_SECRET")
                .header("X-Api-Key", "XKEY_SECRET")
                .header("Content-Type", "application/json")
                .build()
        ).execute().use { response ->
            assertEquals(200, response.code)
        }

        val all = captured.joinToString("\n")
        assertTrue("expected request line, got:\n$all", all.contains("--> GET https://***@api.example.com/v1/chat?"))
        assertTrue("expected path preserved, got:\n$all", all.contains("/v1/chat"))
        assertTrue("expected status preserved, got:\n$all", all.contains("<-- 200 OK"))
        assertTrue("expected non-sensitive header preserved, got:\n$all", all.contains("Content-Type: application/json"))
        assertTrue("expected redacted marker, got:\n$all", all.contains("Authorization: ***"))
        for (secret in listOf(
            "HEADER_SECRET",
            "XKEY_SECRET",
            "QUERY_SECRET",
            "SET_COOKIE_SECRET",
            "user:pass",
        )) {
            assertFalse("raw secret '$secret' leaked in debug HTTP log:\n$all", all.contains(secret))
        }
    }
}
