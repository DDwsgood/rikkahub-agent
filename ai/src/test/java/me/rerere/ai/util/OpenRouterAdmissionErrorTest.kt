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

    @Test
    fun `non json error body is truncated to a bounded length`() {
        val longBody = "<html>" + "x".repeat(2_000) + "</html>"
        val failure = buildStreamFailureException(
            transportFailure = null,
            statusCode = 502,
            responseBody = longBody,
        )

        assertTrue(failure is HttpException)
        failure as HttpException
        assertEquals(502, failure.statusCode)
        assertEquals(
            "Response stream failed (HTTP 502): " + longBody.take(500),
            failure.message,
        )
        assertTrue(!failure.message.orEmpty().contains("</html>"))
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
