package me.rerere.ai.util

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class OpenRouterAdmissionErrorTest {
    private val admissionBody =
        """{"error":{"message":"Retry shortly.","code":429,"metadata":{"limit_source":"openrouter_admission_control"}}}"""

    @Test
    fun `parseErrorDetail extracts openrouter admission limit source`() {
        val parsed = Json.parseToJsonElement(admissionBody).parseErrorDetail(
            statusCode = 429,
            retryAfterMs = 7_000L,
        )

        assertEquals(429, parsed.statusCode)
        assertEquals(7_000L, parsed.retryAfterMs)
        assertEquals("Retry shortly.", parsed.message)
        assertEquals("openrouter_admission_control", parsed.limitSource)
    }

    @Test
    fun `parseErrorDetail preserves other limit sources and null when absent`() {
        val other = Json.parseToJsonElement(
            """{"error":{"message":"rate limited","metadata":{"limit_source":"openrouter_rate_limit"}}}"""
        ).parseErrorDetail(statusCode = 429)
        assertEquals("openrouter_rate_limit", other.limitSource)

        val absent = Json.parseToJsonElement(
            """{"error":{"message":"rate limited"}}"""
        ).parseErrorDetail(statusCode = 429)
        assertNull(absent.limitSource)
    }

    @Test
    fun `parseErrorDetail finds metadata in nested error objects or arrays`() {
        val nested = Json.parseToJsonElement(
            """{"error":[{"message":"wrapped","metadata":{"limit_source":"openrouter_admission_control"}}]}"""
        ).parseErrorDetail(statusCode = 429)
        assertEquals("openrouter_admission_control", nested.limitSource)
        assertEquals("wrapped", nested.message)
    }

    @Test
    fun `buildStreamFailureException keeps status retry after and limit source`() {
        val failure = buildStreamFailureException(
            transportFailure = null,
            statusCode = 429,
            responseBody = admissionBody,
            retryAfterMs = 7_000L,
        )

        assertTrue(failure is HttpException)
        failure as HttpException
        assertEquals(429, failure.statusCode)
        assertEquals(7_000L, failure.retryAfterMs)
        assertEquals("openrouter_admission_control", failure.limitSource)
        assertEquals("Retry shortly.", failure.message)
    }

    @Test
    fun `buildStreamFailureException preserves parsed limit source when wrapping transport failure`() {
        val reset = IOException("connection reset")
        val failure = buildStreamFailureException(
            transportFailure = reset,
            statusCode = 429,
            responseBody = admissionBody,
            retryAfterMs = 5_000L,
        )

        assertTrue(failure is HttpException)
        failure as HttpException
        assertEquals(429, failure.statusCode)
        assertEquals(5_000L, failure.retryAfterMs)
        assertEquals("openrouter_admission_control", failure.limitSource)
        assertEquals(reset, failure.cause)
    }

    private fun assertTruncatedFallback(body: String, statusCode: Int): HttpException {
        val failure = buildStreamFailureException(
            transportFailure = null,
            statusCode = statusCode,
            responseBody = body,
        )
        assertTrue("expected HttpException, got $failure", failure is HttpException)
        val http = failure as HttpException
        assertEquals(statusCode, http.statusCode)
        val prefix = "Response stream failed (HTTP $statusCode): "
        assertEquals(
            prefix + body.trim().take(500 - prefix.length),
            http.message,
        )
        assertTrue("message must be bounded", (http.message?.length ?: 0) <= 500)
        return http
    }

    @Test
    fun `non json error body is truncated to a bounded length`() {
        val longHtml = "<html>" + "x".repeat(2_000) + "</html>"
        val htmlFailure = assertTruncatedFallback(longHtml, 502)
        assertTrue(!htmlFailure.message.orEmpty().contains("</html>"))

        // Plain text and a JSON string (not an object/array) also stay on the truncated fallback.
        assertTruncatedFallback("plain proxy failure " + "p".repeat(2_000), 503)
        val longJsonString = "\"" + "q".repeat(2_000) + "\""
        val stringFailure = assertTruncatedFallback(longJsonString, 500)
        assertTrue(stringFailure.message.orEmpty().startsWith("Response stream failed (HTTP 500): \""))

        // Short non-JSON text keeps the status prefix rather than being returned raw.
        val short = buildStreamFailureException(
            transportFailure = null,
            statusCode = 502,
            responseBody = "  <html>Bad Gateway</html>  ",
        ) as HttpException
        assertEquals(
            "Response stream failed (HTTP 502): <html>Bad Gateway</html>",
            short.message,
        )
    }

    @Test
    fun `parsed json error message is bounded and keeps metadata`() {
        val longMessage = "x".repeat(100_000)
        val failure = buildStreamFailureException(
            transportFailure = null,
            statusCode = 429,
            responseBody = """{"error":{"message":"$longMessage","metadata":{"limit_source":"openrouter_admission_control"}}}""",
            retryAfterMs = 7_000L,
        )

        assertTrue(failure is HttpException)
        val http = failure as HttpException
        assertEquals(429, http.statusCode)
        assertEquals(7_000L, http.retryAfterMs)
        assertEquals("openrouter_admission_control", http.limitSource)
        assertEquals(500, http.message?.length)
        assertEquals(longMessage.take(500), http.message)
    }

    @Test
    fun `no standard field long json object is bounded before unbounded serialization`() {
        val tailMarker = "TAIL_MARKER_MUST_NOT_APPEAR"
        val longBody = """{"metadata":{"limit_source":"openrouter_admission_control"},"payload":"${"y".repeat(100_000)}$tailMarker"}"""
        val failure = buildStreamFailureException(
            transportFailure = null,
            statusCode = 429,
            responseBody = longBody,
            retryAfterMs = 3_000L,
        )

        assertTrue(failure is HttpException)
        val http = failure as HttpException
        assertEquals(429, http.statusCode)
        assertEquals(3_000L, http.retryAfterMs)
        assertEquals("openrouter_admission_control", http.limitSource)
        val message = http.message.orEmpty()
        assertEquals(500, message.length)
        assertTrue(message.startsWith("{\"metadata\":"))
        assertTrue(!message.contains(tailMarker))
    }

    @Test
    fun `long json array and direct long primitive messages are bounded`() {
        val longText = "z".repeat(100_000)
        val fromArray = buildStreamFailureException(
            transportFailure = null,
            statusCode = 502,
            responseBody = """[{"message":"$longText"}]""",
        )
        assertTrue(fromArray is HttpException)
        val arrayHttp = fromArray as HttpException
        assertEquals(502, arrayHttp.statusCode)
        assertEquals(500, arrayHttp.message?.length)
        assertEquals(longText.take(500), arrayHttp.message)

        val directPrimitive = Json.parseToJsonElement("\"$longText\"").parseErrorDetail(statusCode = 503)
        assertEquals(503, directPrimitive.statusCode)
        assertEquals(500, directPrimitive.message?.length)
        assertEquals(longText.take(500), directPrimitive.message)

        val noFieldArray = buildStreamFailureException(
            transportFailure = null,
            statusCode = 429,
            responseBody = """[{"metadata":{"limit_source":"openrouter_admission_control"},"payload":"${"w".repeat(100_000)}"}]""",
            retryAfterMs = 4_000L,
        )
        assertTrue(noFieldArray is HttpException)
        val noFieldHttp = noFieldArray as HttpException
        assertEquals(429, noFieldHttp.statusCode)
        assertEquals(4_000L, noFieldHttp.retryAfterMs)
        assertEquals("openrouter_admission_control", noFieldHttp.limitSource)
        assertEquals(500, noFieldHttp.message?.length)
        // JsonArray keeps the existing recursive first-element semantics: the message is the
        // bounded serialization of the first object, not the outer array wrapper.
        assertTrue(noFieldHttp.message.orEmpty().startsWith("{\"metadata\":"))
    }

    @Test
    fun `buildStreamFailureException carries explicit limit source for non json bodies`() {
        val failure = buildStreamFailureException(
            transportFailure = null,
            statusCode = 429,
            responseBody = "<html>busy</html>",
            retryAfterMs = 3_000L,
            limitSource = "openrouter_admission_control",
        )

        assertTrue(failure is HttpException)
        failure as HttpException
        assertEquals("openrouter_admission_control", failure.limitSource)
        assertEquals(429, failure.statusCode)
        assertTrue(failure.message.orEmpty().contains("busy"))
    }
}
