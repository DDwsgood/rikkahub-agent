package me.rerere.rikkahub.data.network

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceDnsTest {

    @Test
    fun `normalizeDnsHostAddresses trims, strips IPv6 scope, drops blanks, and deduplicates`() {
        assertEquals(
            listOf("10.0.0.2", "2001:db8::1", "8.8.8.8"),
            normalizeDnsHostAddresses(
                listOf(" 10.0.0.2 ", null, " ", "2001:db8::1%wlan0", "8.8.8.8", "10.0.0.2"),
            ),
        )
    }

    @Test
    fun `activeNetworkDnsServersOrEmpty returns normalized provider results`() {
        assertEquals(
            listOf("192.168.1.1", "fd00::1"),
            activeNetworkDnsServersOrEmpty {
                listOf("192.168.1.1", "", "fd00::1%eth0", null)
            },
        )
    }

    @Test
    fun `activeNetworkDnsServersOrEmpty treats no network and platform failures as empty`() {
        assertEquals(emptyList<String>(), activeNetworkDnsServersOrEmpty { emptyList() })
        assertEquals(
            emptyList<String>(),
            activeNetworkDnsServersOrEmpty { throw IllegalStateException("connectivity unavailable") },
        )
    }
}
