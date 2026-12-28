package me.rerere.ai.util

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant

class ErrorParserTest {
    @Test
    fun `parseRetryAfterMs supports delay seconds and http date`() {
        assertEquals(3_000L, parseRetryAfterMs("3"))
        assertEquals(0L, parseRetryAfterMs("0"))
        assertNull(parseRetryAfterMs("-1"))
        assertNull(parseRetryAfterMs("not-a-date"))
        assertNull(parseRetryAfterMs(null))

        val target = Instant.parse("2015-10-21T07:28:00Z").toEpochMilli()
        assertEquals(
            30_000L,
            parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT", nowMs = target - 30_000L),
        )
        assertEquals(
            0L,
            parseRetryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT", nowMs = target + 30_000L),
        )
    }

    @Test
    fun `empty or non json error body still yields status bearing exception`() {
        val empty = buildStreamFailureException(
            transportFailure = null,
            statusCode = 500,
            responseBody = "",
        )
        assertTrue(empty is HttpException)
        assertEquals(500, (empty as HttpException).statusCode)
        assertTrue(empty.message.orEmpty().contains("HTTP 500"))

        val html = buildStreamFailureException(
            transportFailure = null,
            statusCode = 502,
            responseBody = "<html>Bad Gateway</html>",
        )
        assertTrue(html is HttpException)
        val status = (html as HttpException).statusCode
        assertEquals(502, status)
        assertTrue(html.message.orEmpty().contains("Bad Gateway"))

        val noStatusNoFailure = buildStreamFailureException(
            transportFailure = null,
            statusCode = null,
            responseBody = null,
        )
        assertTrue(noStatusNoFailure is IOException)
        assertNotNull(noStatusNoFailure.message)
    }

    @Test
    fun `json error body retains provider message status and retry after`() {
        val failure = buildStreamFailureException(
            transportFailure = null,
            statusCode = 401,
            responseBody = """{"error":{"message":"invalid api key"}}""",
            retryAfterMs = 2_500L,
        )
        assertTrue(failure is HttpException)
        val http = failure as HttpException
        assertEquals(401, http.statusCode)
        assertEquals(2_500L, http.retryAfterMs)
        assertEquals("invalid api key", http.message)
    }

    @Test
    fun `transport failure is preserved when there is no http response`() {
        val reset = IOException("connection reset")
        val failure = buildStreamFailureException(
            transportFailure = reset,
            statusCode = null,
            responseBody = null,
        )
        assertSame(reset, failure)
    }

    @Test
    fun `transport failure with http status is wrapped with status and body`() {
        val reset = IOException("connection reset")
        val failure = buildStreamFailureException(
            transportFailure = reset,
            statusCode = 503,
            responseBody = "temporarily unavailable",
        )
        assertTrue(failure is HttpException)
        val http = failure as HttpException
        assertEquals(503, http.statusCode)
        assertSame(reset, http.cause)
        assertTrue(http.message.orEmpty().contains("temporarily unavailable"))
    }

    @Test
    fun `parseErrorDetail propagates status and retry after recursively`() {
        val parsed = Json.parseToJsonElement(
            """{"error":{"message":"rate limited"}}"""
        ).parseErrorDetail(statusCode = 429, retryAfterMs = 1_000L)
        assertEquals(429, parsed.statusCode)
        assertEquals(1_000L, parsed.retryAfterMs)
        assertEquals("rate limited", parsed.message)
    }
}
