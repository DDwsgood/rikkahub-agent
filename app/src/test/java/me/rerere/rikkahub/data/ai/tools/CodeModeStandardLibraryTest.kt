package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeModeStandardLibraryTest {
    private fun parseUrl(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun `URL parser resolves relative URLs and exposes standard components`() {
        val result = parseUrl(parseCodeModeUrl("/a b?q=hello#part", "https://user:pass@example.com:8443/root/"))

        assertNull(result["__cm_error"])
        assertEquals("https", result["protocol"]?.jsonPrimitive?.contentOrNull?.removeSuffix(":"))
        assertEquals("example.com:8443", result["host"]?.jsonPrimitive?.contentOrNull)
        assertEquals("example.com", result["hostname"]?.jsonPrimitive?.contentOrNull)
        assertEquals("8443", result["port"]?.jsonPrimitive?.contentOrNull)
        assertEquals("/a%20b", result["pathname"]?.jsonPrimitive?.contentOrNull)
        assertEquals("?q=hello", result["search"]?.jsonPrimitive?.contentOrNull)
        assertEquals("#part", result["hash"]?.jsonPrimitive?.contentOrNull)
        assertEquals("https://example.com:8443", result["origin"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `URL mutation updates components without exposing filesystem access`() {
        val changedPath = parseUrl(mutateCodeModeUrl("https://example.com/a?x=1", "pathname", "/new path"))
        assertEquals("/new%20path", changedPath["pathname"]?.jsonPrimitive?.contentOrNull)
        assertEquals("?x=1", changedPath["search"]?.jsonPrimitive?.contentOrNull)

        val changedSearch = parseUrl(mutateCodeModeUrl("https://example.com/a?x=1#old", "search", "?q=2"))
        assertEquals("?q=2", changedSearch["search"]?.jsonPrimitive?.contentOrNull)
        assertEquals("#old", changedSearch["hash"]?.jsonPrimitive?.contentOrNull)

        // Preserves existing percent-encoding without double-encoding %20 -> %2520
        val preservePct = parseUrl(mutateCodeModeUrl("https://example.com/a%20b?x=1", "search", "?q=2"))
        assertEquals("/a%20b", preservePct["pathname"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `URL parser handles IPv6 without double brackets and defaults empty web pathname to slash`() {
        val ipv6 = parseUrl(parseCodeModeUrl("http://[::1]:8080/api", null))
        assertNull(ipv6["__cm_error"])
        assertEquals("[::1]:8080", ipv6["host"]?.jsonPrimitive?.contentOrNull)
        assertEquals("http://[::1]:8080", ipv6["origin"]?.jsonPrimitive?.contentOrNull)
        assertEquals("::1", ipv6["hostname"]?.jsonPrimitive?.contentOrNull)

        val rootUrl = parseUrl(parseCodeModeUrl("https://example.com", null))
        assertEquals("/", rootUrl["pathname"]?.jsonPrimitive?.contentOrNull)
        assertEquals("https://example.com/", rootUrl["href"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `fetch enforces capability gate, approval check, and cancellation before connecting`() {
        val disabledRuntime = CodeModeRuntimeControl(
            deadlineMs = System.currentTimeMillis() + 5_000L,
            fetchEnabled = false,
        )
        val disabledErr = parseUrl(
            executeCodeModeFetch(buildJsonObject { put("url", "https://example.com") }.toString(), disabledRuntime)
        )["__cm_error"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(disabledErr.contains("fetch_disabled"))

        val unapprovedRuntime = CodeModeRuntimeControl(
            deadlineMs = System.currentTimeMillis() + 5_000L,
            fetchEnabled = true,
            checkFetchApproval = { "approval_required: fetch requires confirmation" },
        )
        val unapprovedErr = parseUrl(
            executeCodeModeFetch(buildJsonObject { put("url", "https://example.com") }.toString(), unapprovedRuntime)
        )["__cm_error"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(unapprovedErr.contains("approval_required"))

        val cancelledRuntime = CodeModeRuntimeControl(
            deadlineMs = System.currentTimeMillis() + 5_000L,
            fetchEnabled = true,
        ).apply { cancel() }
        val cancelledErr = parseUrl(
            executeCodeModeFetch(buildJsonObject { put("url", "https://example.com") }.toString(), cancelledRuntime)
        )["__cm_error"]?.jsonPrimitive?.contentOrNull.orEmpty()
        assertTrue(cancelledErr.contains("cancelled"))
    }

    @Test
    fun `fetch rejects local URL schemes and private addresses before connecting`() {
        listOf(
            "file:///sdcard/secret.txt",
            "content://media/external/file/1",
            "ftp://example.com/file",
        ).forEach { url ->
            val result = fetchError(url)
            assertTrue(url, result.contains("http://") && result.contains("https://"))
        }

        listOf("http://127.0.0.1:8080/admin", "http://[::1]/", "http://169.254.169.254/latest").forEach { url ->
            assertTrue(url, fetchError(url).contains("blocked_private_address"))
        }
    }

    @Test
    fun `fetch rejects oversized or invalid GET request bodies before connecting`() {
        val error = executeCodeModeFetch(buildJsonObject {
            put("url", "https://example.com")
            put("method", "GET")
            put("body", "not allowed")
        }.toString()).let(::parseUrl)

        assertTrue(error["__cm_error"]?.jsonPrimitive?.contentOrNull.orEmpty().contains("cannot have a body"))
    }

    private fun fetchError(url: String): String {
        val raw = executeCodeModeFetch(buildJsonObject { put("url", url) }.toString())
        return parseUrl(raw)["__cm_error"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }
}
