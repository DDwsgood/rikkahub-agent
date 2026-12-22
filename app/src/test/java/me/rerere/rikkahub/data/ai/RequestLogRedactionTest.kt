package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestLogRedactionTest {
    @Test
    fun `request URL redacts userinfo and sensitive query values while keeping plain params`() {
        val redacted = RequestLogRedaction.redactUrl(
            "https://alice:hunter2@example.com/api/chat?token=secret-token&query=hello&api_key=sk-123"
        )
        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("hunter2"))
        assertFalse(redacted.contains("secret-token"))
        assertFalse(redacted.contains("sk-123"))
        assertTrue(redacted.contains("token=[REDACTED]"))
        assertTrue(redacted.contains("api_key=[REDACTED]"))
        assertTrue(redacted.contains("query=hello"))
        assertTrue(redacted.startsWith("https://***@example.com/api/chat?"))
    }

    @Test
    fun `request URL redacts Google Vertex key query parameter and JSON standalone key`() {
        val vertex = "https://us-central1-aiplatform.googleapis.com/v1/projects/p/locations/l/" +
            "publishers/google/models/gemini:generateContent?key=AIzaSySYNTHETICKEYVALUE&alt=sse"
        val redacted = RequestLogRedaction.redactUrl(vertex)
        assertFalse(redacted.contains("AIzaSySYNTHETICKEYVALUE"))
        assertTrue(redacted.contains("key=[REDACTED]"))
        assertTrue(redacted.contains("alt=sse"))

        val body = RequestLogRedaction.redactBody("""{"key":"SECRET_JSON_KEY","monkey":"kept"}""", "application/json")
        assertNotNull(body)
        assertFalse(body!!.contains("SECRET_JSON_KEY"))
        assertTrue(body.contains("kept"))
        assertTrue(body.contains("[REDACTED]"))
    }

    @Test
    fun `JSON request body recursively redacts sensitive keys and core memory`() {
        val raw = """
            {
              "model": "gpt",
              "apiKey": "sk-secret",
              "messages": [{"role":"user","content":"hello"}],
              "headers": [{"name":"Authorization","value":"Bearer abc"}],
              "core_memory": {"nested": "private profile"},
              "meta": {"password": "pw", "safe": "kept"}
            }
        """.trimIndent()
        val redacted = RequestLogRedaction.redactBody(raw, "application/json")
        assertNotNull(redacted)
        assertFalse(redacted!!.contains("sk-secret"))
        assertFalse(redacted.contains("Bearer abc"))
        assertFalse(redacted.contains("private profile"))
        assertFalse(redacted.contains("\"pw\""))
        assertTrue(redacted.contains("\"model\":\"gpt\""))
        assertTrue(redacted.contains("kept"))
        assertTrue(redacted.contains("hello"))
    }

    @Test
    fun `non-JSON body redacts bearer tokens and header lines and is size capped`() {
        val text = "Cookie: session=abc\nAuthorization: Bearer xyz\nvalue=ok"
        val redacted = RequestLogRedaction.redactBody(text, "text/plain")
        assertNotNull(redacted)
        assertFalse(redacted!!.contains("session=abc"))
        assertFalse(redacted.contains("Bearer xyz"))
        assertTrue(redacted.contains("value=ok"))

        val huge = "x".repeat(RequestLogRedaction.MAX_REQUEST_BODY_CHARS + 100)
        val capped = RequestLogRedaction.redactBody(huge, "text/plain")
        assertNotNull(capped)
        assertTrue(capped!!.length <= RequestLogRedaction.MAX_REQUEST_BODY_CHARS + " [TRUNCATED]".length)
        assertTrue(capped.endsWith("[TRUNCATED]"))
    }

    @Test
    fun `binary request body is omitted rather than logged as plaintext`() {
        val redacted = RequestLogRedaction.redactBody("some-binary-bytes", "image/png")
        assertNotNull(redacted)
        assertTrue(redacted!!.startsWith("[binary request body omitted:"))
    }
}
