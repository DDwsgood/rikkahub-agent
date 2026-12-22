package me.rerere.rikkahub.data.ai.net

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class GuardedDnsTest {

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
        listOf("10.0.0.5", "192.168.1.10", "172.16.0.3", "169.254.169.254", "224.0.0.1", "239.255.255.255").forEach { ip ->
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
    fun `ipv6 loopback and link local are blocked`() {
        listOf("::1", "fe80::1", "fd00::1", "fc00::1").forEach { ip ->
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
    fun `a mixed answer set is rejected entirely`() {
        // If any address is unsafe the whole answer is refused, otherwise a hostile
        // resolver just adds one public address to smuggle a private one through.
        val dns = GuardedDns(fixedDns("93.184.216.34", "127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("mixed.example")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `hostIsBlockedLiteral refuses private ip literals and passes public ones`() {
        // Covers the literal-IP hosts OkHttp routes without consulting GuardedDns.
        listOf("127.0.0.1", "192.168.1.1", "169.254.169.254", "::1", "fd00::1").forEach { host ->
            assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
        }
        listOf("8.8.8.8", "2001:4860:4860::8888", "example.com", "html.duckduckgo.com").forEach { host ->
            assertFalse("$host should be allowed", hostIsBlockedLiteral(host))
        }
    }

    @Test
    fun `allowPrivate opt in permits private ranges`() {
        val dns = GuardedDns(fixedDns("192.168.1.10"), allowPrivate = true)

        assertEquals(1, dns.lookup("router.local").size)
    }

    @Test
    fun `IPv4-compatible IPv6 loopback and private addresses are blocked`() {
        for (ip in listOf("::7f00:1", "::a00:1", "::c0a8:101", "::a9fe:a9fe", "64:ff9b::7f00:1", "64:ff9b::a9fe:a9fe")) {
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
        assertTrue(hostIsBlockedLiteral("::7f00:1"))
        assertTrue(hostIsBlockedLiteral("[::a00:1]"))
        assertTrue(hostIsBlockedLiteral("64:ff9b::a9fe:a9fe"))
        assertEquals(false, hostIsBlockedLiteral("::7f00:1", allowLoopback = true))
        assertEquals(false, hostIsBlockedLiteral("2001:4860:4860::8888", allowLoopback = true))
    }

    @Test
    fun `IPv4-compatible and NAT64 embedded multicast addresses are blocked`() {
        // 224.0.0.1 embedded as IPv4-compatible (::e000:1) and NAT64 (64:ff9b::e000:1).
        // Java does not flag either Inet6Address as multicast by itself.
        for (ip in listOf("::e000:1", "64:ff9b::e000:1", "::ffff:224.0.0.1", "224.0.0.1")) {
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false, allowLoopback = true)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
        listOf("::e000:1", "[::e000:1]", "64:ff9b::e000:1", "[64:ff9b::e000:1]", "224.0.0.1", "239.0.0.1")
            .forEach { host ->
                assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
                assertTrue("$host must stay blocked even with allowLoopback", hostIsBlockedLiteral(host, allowLoopback = true))
            }
    }

    @Test
    fun `non-canonical IPv4 literal forms are parsed strictly and blocked`() {
        // OkHttp treats [\\d.]+ hosts as IP literals and skips Dns, while Android/JVM
        // resolvers accept inet_aton legacy forms. All of these map to private/loopback
        // addresses and must be rejected by the literal guard.
        val blocked = listOf(
            "127.1",
            "127.0.1",
            "2130706433",
            "10.1",
            "167772161",
            "0177.0.0.1",
            "0300.0250.0000.0001",
            "0x7f000001",
            "0x7f.0.0.1",
            "0x08080809.1", // 8.8.8.9.1 is malformed numeric, fail closed
            "127.0.0.1.",
            "127.0.0.1..",
            "1.2.3.4.5",
            "08.0.0.1",
            "999.1.1.1",
            "0x",
            "[::ffff:127.0.0.1]",
            "[0:0:0:0:0:0:0:1]",
            "fe80::1%eth0",
        )
        blocked.forEach { host ->
            assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
        }

        // Canonical and non-canonical public forms still resolve to a public address.
        listOf("8.8.8.8", "8.8.8.8.", "134744072", "0x08080808", "1.1.1.1").forEach { host ->
            assertFalse("$host should be allowed", hostIsBlockedLiteral(host))
        }
        assertFalse(hostIsBlockedLiteral("127.1", allowLoopback = true))
        assertTrue(hostIsBlockedLiteral("10.1", allowLoopback = true))
        assertTrue(hostIsBlockedLiteral("0300.0250.0000.0001", allowLoopback = true))
    }

    @Test
    fun `GuardedDns rejects non-canonical literal hostnames before consulting delegate`() {
        var delegateCalled = false
        val dns = GuardedDns(
            delegate = Dns { _ ->
                delegateCalled = true
                listOf(InetAddress.getByName("93.184.216.34"))
            }
        )
        for (host in listOf("127.1", "2130706433", "10.1", "0x7f000001", "0177.0.0.1")) {
            try {
                dns.lookup(host)
                fail("expected UnknownHostException for $host")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
        assertFalse("delegate must not be queried for blocked literals", delegateCalled)
    }

    @Test
    fun `parseNumericIpv4 understands inet_aton layouts and rejects malformed forms`() {
        assertTrue(parseNumericIpv4("127.0.0.1")!!.contentEquals(byteArrayOf(127, 0, 0, 1)))
        assertTrue(parseNumericIpv4("127.1")!!.contentEquals(byteArrayOf(127, 0, 0, 1)))
        assertTrue(parseNumericIpv4("10.1")!!.contentEquals(byteArrayOf(10, 0, 0, 1)))
        assertTrue(parseNumericIpv4("2130706433")!!.contentEquals(byteArrayOf(127, 0, 0, 1)))
        assertTrue(parseNumericIpv4("0177.0.0.1")!!.contentEquals(byteArrayOf(127, 0, 0, 1)))
        assertTrue(parseNumericIpv4("0x7f.0.0.1")!!.contentEquals(byteArrayOf(127, 0, 0, 1)))
        assertTrue(parseNumericIpv4("0x7f000001")!!.contentEquals(byteArrayOf(127, 0, 0, 1)))
        assertTrue(parseNumericIpv4("127.0.0.1.")!!.contentEquals(byteArrayOf(127, 0, 0, 1)))
        assertEquals(null, parseNumericIpv4("08.0.0.1"))
        assertEquals(null, parseNumericIpv4("1.2.3.4.5"))
        assertEquals(null, parseNumericIpv4("256.0.0.1"))
        assertEquals(null, parseNumericIpv4("example.com"))
    }

    @Test
    fun `allowLoopback permits only loopback but still blocks metadata and private ranges`() {
        val dns = GuardedDns(fixedDns("127.0.0.1", "::1"), allowPrivate = false, allowLoopback = true)
        assertEquals(2, dns.lookup("localhost").size)

        for (ip in listOf("169.254.169.254", "192.168.1.10", "10.1.2.3", "100.64.0.5", "fc00::1", "0.0.0.0")) {
            val blockedDns = GuardedDns(fixedDns(ip), allowPrivate = false, allowLoopback = true)
            try {
                blockedDns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
        assertFalse(hostIsBlockedLiteral("127.0.0.1", allowLoopback = true))
        assertTrue(hostIsBlockedLiteral("169.254.169.254", allowLoopback = true))
    }
}
