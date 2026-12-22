package me.rerere.rikkahub.utils

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationNetworkRecoveryTest {

    @Test
    fun `waits until probe becomes ready and notifies waiting then ready`() = runBlocking {
        var nowMs = 0L
        var probes = 0
        val probe = object : NetworkReadinessProbe {
            override fun isReady(): Boolean {
                probes++
                return probes >= 3
            }
            override fun describe(): String = "fake-unavailable"
        }
        val recovery = GenerationNetworkRecovery(
            probe = probe,
            pollIntervalMs = 10L,
            nowMs = { nowMs },
            sleepMs = { nowMs += it },
        )

        var waiting = 0
        var ready = 0
        val result = recovery.awaitReady(
            maxWaitMs = 1_000L,
            onWaiting = { waiting++ },
            onReady = { ready++ },
        )

        assertTrue(result)
        assertEquals(1, waiting)
        assertEquals(1, ready)
        assertTrue(probes >= 3)
        assertTrue(nowMs in 1L..1_000L)
    }

    @Test
    fun `wait is bounded and reports failure when network does not recover`() = runBlocking {
        var nowMs = 0L
        val probe = object : NetworkReadinessProbe {
            override fun isReady(): Boolean = false
        }
        val recovery = GenerationNetworkRecovery(
            probe = probe,
            pollIntervalMs = 10L,
            nowMs = { nowMs },
            sleepMs = { nowMs += it },
        )

        var waiting = 0
        val result = recovery.awaitReady(maxWaitMs = 25L, onWaiting = { waiting++ })

        assertFalse(result)
        assertEquals(1, waiting)
        assertEquals(25L, nowMs)
    }

    @Test
    fun `ready probe returns immediately without waiting`() = runBlocking {
        var sleeps = 0
        val recovery = GenerationNetworkRecovery(
            probe = object : NetworkReadinessProbe {
                override fun isReady(): Boolean = true
            },
            sleepMs = { sleeps++ },
        )
        assertTrue(recovery.isReady())
        assertTrue(recovery.awaitReady(maxWaitMs = 1_000L))
        assertEquals(0, sleeps)
    }

    @Test
    fun `probe failure fails open so chat is not permanently blocked`() = runBlocking {
        val recovery = GenerationNetworkRecovery(
            probe = object : NetworkReadinessProbe {
                override fun isReady(): Boolean = error("connectivity service unavailable")
            },
        )
        assertTrue(recovery.isReady())
        assertTrue(recovery.awaitReady(maxWaitMs = 100L))
    }

    @Test
    fun `wait is cancellable by parent coroutine`() = runBlocking {
        val recovery = GenerationNetworkRecovery(
            probe = object : NetworkReadinessProbe {
                override fun isReady(): Boolean = false
            },
        )
        val result = withTimeoutOrNull(50L) {
            recovery.awaitReady(maxWaitMs = 10_000L)
        }
        assertNull(result)
    }

    @Test
    fun `network change helper evicts only when default network handle changes`() {
        assertTrue(shouldEvictForDefaultNetworkChange(null, 1L))
        assertFalse(shouldEvictForDefaultNetworkChange(1L, 1L))
        assertTrue(shouldEvictForDefaultNetworkChange(1L, 2L))
        // Safe no-op when no clients are registered.
        NetworkChangeMonitor.evictIdleConnections("unit_test")
    }

    @Test
    fun `register deduplicates clients and eviction remains safe with registered clients`() {
        val client = OkHttpClient.Builder().build()
        NetworkChangeMonitor.register(client)
        NetworkChangeMonitor.register(client)
        NetworkChangeMonitor.evictIdleConnections("unit_test_registered")
    }
}
