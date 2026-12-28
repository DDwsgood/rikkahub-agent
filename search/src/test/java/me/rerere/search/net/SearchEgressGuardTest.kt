package me.rerere.search.net

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SearchEgressGuardTest {

    private fun fixedDns(vararg ips: String) = Dns { _ ->
        ips.map { InetAddress.getByName(it) }
    }

    @Test
    fun `public address resolves normally`() {
        val dns = GuardedDns(fixedDns("93.184.216.34"), allowPrivate = false)

        val out = dns.lookup("example.com")

        assertEquals(1, out.size)
    }

    @Test
    fun `loopback is blocked`() {
        val dns = GuardedDns(fixedDns("127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("localhost")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `private ranges are blocked`() {
        listOf("10.0.0.5", "192.168.1.10", "172.16.0.3", "169.254.169.254").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `ipv6 loopback and unique local are blocked`() {
        listOf("::1", "fd00::1", "fc00::1").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `hostIsBlockedLiteral refuses private ip literals and passes public ones`() {
        // Covers the literal-IP hosts OkHttp routes without consulting GuardedDns.
        listOf("127.0.0.1", "192.168.1.1", "169.254.169.254", "::1", "fd00::1").forEach { host ->
            assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
        }
        listOf("8.8.8.8", "2001:4860:4860::8888", "example.com").forEach { host ->
            assertFalse("$host should be allowed", hostIsBlockedLiteral(host))
        }
    }

    @Test
    fun `hostIsBlockedLiteral treats null and blank as unblocked`() {
        assertFalse(hostIsBlockedLiteral(null))
        assertFalse(hostIsBlockedLiteral(""))
        assertFalse(hostIsBlockedLiteral("  "))
    }

    @Test
    fun `hostIsBlockedLiteral rejects legacy numeric private forms`() {
        listOf("127.1", "2130706433", "0x7f000001", "0177.0.0.1", "10.1", "127.0.0.1.", "0x").forEach { host ->
            assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
        }
        assertFalse(hostIsBlockedLiteral("134744072"))
        assertFalse(hostIsBlockedLiteral("8.8.8.8"))
    }

    @Test
    fun `IPv4-embedded IPv6 loopback private and multicast forms are blocked`() {
        val blocked = listOf(
            "::ffff:127.0.0.1",
            "::7f00:1",
            "::a00:1",
            "::c0a8:101",
            "::a9fe:a9fe",
            "64:ff9b::7f00:1",
            "64:ff9b::a9fe:a9fe",
            "::e000:1",
            "64:ff9b::e000:1",
            "::ffff:224.0.0.1",
        )
        for (ip in blocked) {
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
            assertTrue("$ip should be blocked literal", hostIsBlockedLiteral(ip))
        }
        assertTrue(hostIsBlockedLiteral("[::ffff:127.0.0.1]"))
        assertTrue(hostIsBlockedLiteral("[0:0:0:0:0:0:0:1]"))
        assertTrue(hostIsBlockedLiteral("fe80::1%eth0"))
    }

    @Test
    fun `CGNAT and benchmark ranges are blocked with explicit public boundaries allowed`() {
        val blocked = listOf(
            "100.64.0.0",
            "100.64.0.1",
            "100.127.255.255",
            "198.18.0.0",
            "198.18.0.1",
            "198.19.255.255",
        )
        for (ip in blocked) {
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
            assertTrue("$ip should be blocked literal", hostIsBlockedLiteral(ip))
        }
        val allowed = listOf(
            "100.63.255.255",
            "100.128.0.0",
            "198.17.255.255",
            "198.20.0.0",
            "8.8.8.8",
            "93.184.216.34",
        )
        for (ip in allowed) {
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            assertEquals(ip, dns.lookup("target.example").single().hostAddress)
            assertFalse("$ip should be allowed literal", hostIsBlockedLiteral(ip))
        }
    }

    @Test
    fun `mixed public and private DNS answers are rejected entirely`() {
        val dns = GuardedDns(fixedDns("93.184.216.34", "127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("mixed.example")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
            assertTrue(e.message!!.contains("mixed.example"))
        }
    }

    @Test
    fun `allowPrivate opt in permits private ranges`() {
        val dns = GuardedDns(fixedDns("192.168.1.10"), allowPrivate = true)

        assertEquals(1, dns.lookup("router.local").size)
        assertEquals("192.168.1.10", dns.lookup("router.local").single().hostAddress)
    }

    @Test
    fun `withEgressGuard rejects literal private first hop before dialing`() {
        var networkCalled = false
        val client = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                networkCalled = true
                chain.proceed(chain.request())
            }
            .build()
            .withEgressGuard()
        assertTrue(client.dns is GuardedDns)

        for (url in listOf(
            "http://127.0.0.1:1/secret",
            "http://[::ffff:127.0.0.1]/secret",
            "http://100.64.0.1/secret",
            "http://198.18.0.1/secret",
        )) {
            val error = try {
                client.newCall(Request.Builder().url(url).build()).execute()
                throw AssertionError("expected literal private block for $url")
            } catch (e: UnknownHostException) {
                e
            }
            assertTrue(
                "unexpected message for $url: ${error.message}",
                error.message.orEmpty().startsWith("blocked_private_address:"),
            )
            assertFalse("network must not be reached for $url", networkCalled)
        }
    }

    @Test
    fun `withEgressGuard blocks redirect to private literal through a proxy`() {
        val server = ServerSocket(0)
        val requestReceived = CountDownLatch(1)
        val serverThread = thread(isDaemon = true, name = "egress-redirect-proxy") {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    requestReceived.countDown()
                    val response = "HTTP/1.1 302 Found\r\n" +
                        "Location: http://127.0.0.1:9/secret\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    socket.getOutputStream().write(response.toByteArray())
                    socket.getOutputStream().flush()
                }
            } catch (_: IOException) {
                // Test teardown closes the server socket.
            }
        }
        try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.localPort))
            val client = OkHttpClient.Builder()
                .proxy(proxy)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
                .withEgressGuard()
            val error = try {
                client.newCall(Request.Builder().url("http://example.test/start").build()).execute()
                throw AssertionError("expected redirect to private literal to be blocked")
            } catch (e: IOException) {
                e
            }
            assertTrue("proxy must have received the initial request", requestReceived.await(5, TimeUnit.SECONDS))
            val blocked = generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<UnknownHostException>()
                .firstOrNull()
            assertTrue(
                "unexpected redirect error: $error (cause=${error.cause})",
                blocked?.message.orEmpty().contains("blocked_private_address: 127.0.0.1"),
            )
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }
}
