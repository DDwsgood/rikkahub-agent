package me.rerere.rikkahub.data.ai.mcp

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * Exercises the real OkHttp DNS/connection-time guards used by MCP sessions:
 * - headless client rejects a hostname resolving to 127.0.0.1;
 * - interactive client keeps the controlled loopback allowance;
 * - literal loopback is rejected in headless mode as well.
 */
class McpHeadlessEgressTest {

    private fun fakeDns(): Dns = Dns { hostname ->
        when (hostname.lowercase()) {
            "loopback.test" -> listOf(InetAddress.getByName("127.0.0.1"))
            else -> Dns.SYSTEM.lookup(hostname)
        }
    }

    private fun baseClient(): OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private class LoopbackHttpServer : java.io.Closeable {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        private val thread = Thread {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { client ->
                        client.soTimeout = 2_000
                        val reader = client.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = "ok"
                        val response = "HTTP/1.1 200 OK\r\n" +
                            "Content-Length: ${body.length}\r\n" +
                            "Connection: close\r\n\r\n$body"
                        client.getOutputStream().apply {
                            write(response.toByteArray(Charsets.UTF_8))
                            flush()
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        override fun close() {
            runCatching { socket.close() }
            thread.join(1_000)
        }
    }

    private fun assertBlocked(host: String, port: Int) {
        val client = createMcpOkHttpClient(baseClient(), headless = true, dns = fakeDns())
        val failure = runCatching {
            client.newCall(
                Request.Builder().url("http://$host:$port/mcp").build()
            ).execute().use { it.code }
        }.exceptionOrNull()
        assertNotNull("headless request to $host must be blocked", failure)
        val messages = generateSequence(failure) { it.cause }
            .take(8)
            .mapNotNull { it.message }
            .joinToString(" | ")
        assertTrue(
            "expected blocked_private_address for $host, got: $messages",
            messages.contains("blocked_private_address"),
        )
    }

    private fun assertAllowed(host: String, port: Int) {
        val client = createMcpOkHttpClient(baseClient(), headless = false, dns = fakeDns())
        client.newCall(
            Request.Builder().url("http://$host:$port/mcp").build()
        ).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("ok", response.body.string())
        }
    }

    @Test
    fun `headless MCP client blocks DNS resolving to 127_0_0_1 while interactive allows it`() {
        LoopbackHttpServer().use { server ->
            assertAllowed("loopback.test", server.port)
            assertBlocked("loopback.test", server.port)
        }
    }

    @Test
    fun `headless MCP client blocks literal loopback while interactive allows it`() {
        LoopbackHttpServer().use { server ->
            assertAllowed("127.0.0.1", server.port)
            assertBlocked("127.0.0.1", server.port)
            assertAllowed("127.1", server.port)
            assertAllowed("2130706433", server.port)
        }
    }

    @Test
    fun `headless MCP client blocks non-canonical IPv4 literal forms`() {
        LoopbackHttpServer().use { server ->
            for (host in listOf(
                "127.1",
                "2130706433",
                "10.1",
                "0177.0.0.1",
                "0x7f000001",
                "0300.0250.0000.0001",
            )) {
                assertBlocked(host, server.port)
            }
        }
    }
}
