package me.rerere.rikkahub.data.ai.mcp.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpUrlGuardTest {

    @Test fun `headless calls reject internal and ambiguous literal addresses`() {
        for (host in listOf(
            "169.254.169.254",
            "192.168.0.1",
            "100.64.0.1",
            "[fc00::1]",
            "0x7f000001",
            "0177.0.0.1",
            "127.1",
            "2130706433",
            "10.1",
            "0300.0250.0000.0001",
            "127.0.0.1.",
            "[64:ff9b::e000:1]",
            "[::e000:1]",
            "224.0.0.1",
        )) {
            assertTrue(host, McpUrlGuard.check("https://$host/mcp", headless = true) is McpUrlGuard.Result.Reject)
        }
    }

    @Test fun `https url accepted in any context`() {
        assertTrue(McpUrlGuard.check("https://example.com/sse", headless = false) is McpUrlGuard.Result.Ok)
        assertTrue(McpUrlGuard.check("https://example.com/sse", headless = true) is McpUrlGuard.Result.Ok)
    }

    @Test fun `http public host accepted in any context`() {
        assertTrue(McpUrlGuard.check("http://example.com:9090/sse", headless = false) is McpUrlGuard.Result.Ok)
        assertTrue(McpUrlGuard.check("http://example.com:9090/sse", headless = true) is McpUrlGuard.Result.Ok)
    }

    @Test fun `non-http schemes rejected`() {
        for (bad in listOf(
            "file:///etc/passwd",
            "ftp://example.com/path",
            "data:text/plain,abc",
            "javascript:alert(1)",
            "ws://example.com/sse",
            "tcp://example.com",
        )) {
            val r = McpUrlGuard.check(bad, headless = false)
            assertTrue("expected reject for $bad", r is McpUrlGuard.Result.Reject)
            val rej = r as McpUrlGuard.Result.Reject
            assertEquals("unsupported_url_scheme", rej.error)
        }
    }

    @Test fun `loopback rejected in headless context`() {
        for (lp in listOf(
            "http://localhost:9090/sse",
            "http://127.0.0.1:9090/sse",
            "http://127.0.42.99:9090/sse",
            "http://[::1]:9090/sse",
        )) {
            val r = McpUrlGuard.check(lp, headless = true)
            assertTrue("expected reject for $lp in headless", r is McpUrlGuard.Result.Reject)
            assertEquals("loopback_in_headless_context", (r as McpUrlGuard.Result.Reject).error)
        }
    }

    @Test fun `loopback allowed in interactive context`() {
        for (lp in listOf(
            "http://localhost:9090/sse",
            "http://127.0.0.1:9090/sse",
            "http://127.0.42.99:9090/sse",
            "http://[::1]:9090/sse",
        )) {
            assertTrue("expected ok for $lp interactive", McpUrlGuard.check(lp, headless = false) is McpUrlGuard.Result.Ok)
        }
    }

    @Test fun `empty url rejected`() {
        val r = McpUrlGuard.check("", headless = false)
        assertEquals("invalid_url", (r as McpUrlGuard.Result.Reject).error)
    }

    @Test fun `malformed url rejected`() {
        val r = McpUrlGuard.check("ht!tp:::nonsense", headless = false)
        assertTrue(r is McpUrlGuard.Result.Reject)
    }

    @Test fun `url missing host rejected`() {
        // "http:///path" has no authority — URI parses but host is null.
        val r = McpUrlGuard.check("http:///nohost", headless = false)
        assertTrue(r is McpUrlGuard.Result.Reject)
    }

    @Test fun `isLoopback recognizes all forms`() {
        assertTrue(McpUrlGuard.isLoopback("localhost"))
        assertTrue(McpUrlGuard.isLoopback("127.0.0.1"))
        assertTrue(McpUrlGuard.isLoopback("127.255.255.255"))
        assertTrue(McpUrlGuard.isLoopback("127.1"))
        assertTrue(McpUrlGuard.isLoopback("2130706433"))
        assertTrue(McpUrlGuard.isLoopback("0177.0.0.1"))
        assertTrue(McpUrlGuard.isLoopback("0x7f000001"))
        assertTrue(McpUrlGuard.isLoopback("::1"))
    }

    @Test fun `isLoopback does not over-match`() {
        for (host in listOf(
            "127.example.com",
            "example.com",
            "192.168.1.1",
            "10.0.0.1",
            "myserver.local",
            "127a.0.0.1",
        )) {
            assertEquals(false, McpUrlGuard.isLoopback(host))
        }
    }

    /**
     * Bypass forms identified by the Phase 10 audit pass — every one of these MUST be
     * caught by the loopback guard so the LLM can't ferry them past the headless block.
     */
    @Test fun `isLoopback catches audit-bypass forms`() {
        assertTrue("trailing dot",
            McpUrlGuard.isLoopback("localhost."))
        assertTrue("uppercase",
            McpUrlGuard.isLoopback("LOCALHOST"))
        assertTrue("any-local 0_0_0_0",
            McpUrlGuard.isLoopback("0.0.0.0"))
        assertTrue("long-form IPv6 loopback",
            McpUrlGuard.isLoopback("0:0:0:0:0:0:0:1"))
        assertTrue("IPv4-mapped IPv6 loopback",
            McpUrlGuard.isLoopback("::ffff:127.0.0.1"))
        assertTrue("bracketed long-form IPv6",
            McpUrlGuard.isLoopback("[0:0:0:0:0:0:0:1]"))
    }

    @Test fun `audit bypass urls rejected in headless context`() {
        for (lp in listOf(
            "http://localhost.:9090/sse",
            "http://0.0.0.0:9090/sse",
            "http://[0:0:0:0:0:0:0:1]:9090/sse",
            "http://[::ffff:127.0.0.1]:9090/sse",
        )) {
            val r = McpUrlGuard.check(lp, headless = true)
            assertTrue(
                "expected reject for audit-bypass url $lp",
                r is McpUrlGuard.Result.Reject,
            )
        }
    }

    @Test fun `metadata and non-loopback private targets are rejected even interactively`() {
        for (url in listOf(
            "http://169.254.169.254/latest/meta-data",
            "http://192.168.1.20/mcp",
            "http://10.0.0.5/mcp",
            "http://100.64.0.1/mcp",
            "http://[fc00::1]/mcp",
            "http://0x7f000001/mcp",
            "http://[fe80::1%25eth0]/mcp",
            "http://[64:ff9b::e000:1]/mcp",
            "http://[::e000:1]/mcp",
            "http://224.0.0.1/mcp",
        )) {
            val r = McpUrlGuard.check(url, headless = false)
            assertTrue("expected reject for $url interactive", r is McpUrlGuard.Result.Reject)
        }
    }

    @Test fun `loopback remains allowed interactively but metadata is never allowed`() {
        assertTrue(McpUrlGuard.check("http://127.0.0.1:9000/mcp", headless = false) is McpUrlGuard.Result.Ok)
        assertTrue(McpUrlGuard.check("http://[::1]:9000/mcp", headless = false) is McpUrlGuard.Result.Ok)
        assertTrue(McpUrlGuard.check("http://169.254.169.254/latest", headless = false) is McpUrlGuard.Result.Reject)
    }

    @Test fun `IPv4-compatible IPv6 loopback is recognized and rejected in headless context`() {
        assertTrue(McpUrlGuard.isLoopback("::7f00:1"))
        assertTrue(McpUrlGuard.isLoopback("[::7f00:1]"))
        val headless = McpUrlGuard.check("http://[::7f00:1]:9090/sse", headless = true)
        assertTrue(headless is McpUrlGuard.Result.Reject)
        assertEquals("loopback_in_headless_context", (headless as McpUrlGuard.Result.Reject).error)
        assertTrue(McpUrlGuard.check("http://[::7f00:1]:9090/sse", headless = false) is McpUrlGuard.Result.Ok)
        // IPv4-compatible private (10.0.0.1 == ::a00:1) is blocked even interactively.
        assertTrue(McpUrlGuard.check("http://[::a00:1]/mcp", headless = false) is McpUrlGuard.Result.Reject)
    }
}
