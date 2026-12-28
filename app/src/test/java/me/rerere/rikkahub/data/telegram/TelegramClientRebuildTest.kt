package me.rerere.rikkahub.data.telegram

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy

class TelegramClientRebuildTest {

    private fun testClient(
        initial: TelegramBotConfig,
        provider: () -> TelegramBotConfig = { initial },
        created: MutableList<TelegramBotConfig> = mutableListOf(),
        clients: MutableList<Pair<OkHttpClient, OkHttpClient>> = mutableListOf(),
        registered: MutableList<OkHttpClient> = mutableListOf(),
        unregistered: MutableList<OkHttpClient> = mutableListOf(),
    ): TelegramBotClient = TelegramBotClient(
        tokenProvider = { "1234567890:VALID_TOKEN_abcdef" },
        proxyConfigProvider = provider,
        clientFactory = { cfg ->
            created += cfg
            val short = OkHttpClient.Builder().build()
            val poll = OkHttpClient.Builder().build()
            clients += short to poll
            TelegramHttpClients(short, poll)
        },
        registerClient = { registered += it },
        unregisterClient = { unregistered += it },
    )

    @Test
    fun `sameTelegramProxyConfig only compares proxy fields`() {
        val base = TelegramBotConfig(
            token = "a",
            enabled = false,
            whitelist = setOf(1L),
            proxyEnabled = true,
            proxyType = "HTTP",
            proxyHost = "proxy.example.com",
            proxyPort = 8080,
            proxyUsername = "alice",
            proxyPassword = "secret",
        )
        assertTrue(
            sameTelegramProxyConfig(
                base,
                base.copy(token = "b", enabled = true, whitelist = setOf(2L), proxyPassword = "secret"),
            )
        )
        assertFalse(sameTelegramProxyConfig(base, base.copy(proxyEnabled = false)))
        assertFalse(sameTelegramProxyConfig(base, base.copy(proxyType = "SOCKS5")))
        assertFalse(sameTelegramProxyConfig(base, base.copy(proxyHost = "other.example.com")))
        assertFalse(sameTelegramProxyConfig(base, base.copy(proxyPort = 9090)))
        assertFalse(sameTelegramProxyConfig(base, base.copy(proxyUsername = "bob")))
        assertFalse(sameTelegramProxyConfig(base, base.copy(proxyPassword = "other")))
    }

    @Test
    fun `rebuildNetwork rebuilds only on proxy change and cleans old clients`() {
        val initial = TelegramBotConfig(
            proxyEnabled = true,
            proxyType = "HTTP",
            proxyHost = "proxy1.example.com",
            proxyPort = 8080,
            proxyUsername = "alice",
            proxyPassword = "secret",
        )
        val created = mutableListOf<TelegramBotConfig>()
        val clients = mutableListOf<Pair<OkHttpClient, OkHttpClient>>()
        val registered = mutableListOf<OkHttpClient>()
        val unregistered = mutableListOf<OkHttpClient>()
        val client = testClient(initial, created = created, clients = clients, registered = registered, unregistered = unregistered)

        assertEquals(listOf(initial), created)
        assertEquals(2, registered.size)
        assertTrue(unregistered.isEmpty())

        // Non-proxy config changes must not touch the network layer.
        assertFalse(client.rebuildNetwork(initial.copy(enabled = true, whitelist = setOf(99L), token = "other")))
        assertEquals(1, created.size)
        assertTrue(unregistered.isEmpty())

        val updated = initial.copy(proxyHost = "proxy2.example.com", proxyPort = 9090, proxyPassword = "new-secret")
        assertTrue(client.rebuildNetwork(updated))
        assertEquals(2, created.size)
        assertEquals(updated, created.last())
        assertEquals(4, registered.size)
        assertEquals(2, unregistered.size)

        val (oldShort, oldPoll) = clients[0]
        val (newShort, newPoll) = clients[1]
        assertTrue(unregistered.contains(oldShort))
        assertTrue(unregistered.contains(oldPoll))
        assertTrue(oldShort.dispatcher.executorService.isShutdown)
        assertTrue(oldPoll.dispatcher.executorService.isShutdown)
        assertFalse(newShort.dispatcher.executorService.isShutdown)
        assertFalse(newPoll.dispatcher.executorService.isShutdown)

        // Same proxy config again is a no-op.
        assertFalse(client.rebuildNetwork(updated))
        assertEquals(2, created.size)
    }

    @Test
    fun `refreshNetwork reads latest provider config and rebuilds when proxy changed`() {
        var current = TelegramBotConfig(
            proxyEnabled = true,
            proxyType = "SOCKS5",
            proxyHost = "socks1.example.com",
            proxyPort = 1080,
        )
        val created = mutableListOf<TelegramBotConfig>()
        val client = testClient(current, provider = { current }, created = created)

        assertFalse(client.refreshNetwork())
        assertEquals(1, created.size)

        current = current.copy(proxyHost = "socks2.example.com", proxyPort = 1081)
        assertTrue(client.refreshNetwork())
        assertEquals(2, created.size)
        assertEquals(current, created.last())
    }

    @Test
    fun `default factory preserves proxy timeouts and proxy type behavior`() {
        val cfg = TelegramBotConfig(
            proxyEnabled = true,
            proxyType = "HTTP",
            proxyHost = "proxy.example.com",
            proxyPort = 8080,
            proxyUsername = "alice",
            proxyPassword = "secret",
        )
        val clients = createTelegramHttpClients(cfg)
        try {
            val shortProxy = clients.shortClient.proxy
            assertNotNull(shortProxy)
            val resolvedShortProxy = shortProxy!!
            assertEquals(Proxy.Type.HTTP, resolvedShortProxy.type())
            val address = resolvedShortProxy.address() as InetSocketAddress
            assertEquals("proxy.example.com", address.hostString)
            assertEquals(8080, address.port)

            val pollProxy = clients.pollClient.proxy
            assertEquals(Proxy.Type.HTTP, pollProxy!!.type())

            assertEquals(15_000, clients.shortClient.connectTimeoutMillis)
            assertEquals(30_000, clients.shortClient.readTimeoutMillis)
            assertEquals(600_000, clients.shortClient.callTimeoutMillis)
            assertEquals(15_000, clients.pollClient.connectTimeoutMillis)
            assertEquals(60_000, clients.pollClient.readTimeoutMillis)
            assertEquals(120_000, clients.pollClient.callTimeoutMillis)
        } finally {
            listOf(clients.shortClient, clients.pollClient).forEach {
                it.dispatcher.cancelAll()
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun `default factory without proxy leaves direct connection and defaults`() {
        val clients = createTelegramHttpClients(TelegramBotConfig())
        try {
            assertNull(clients.shortClient.proxy)
            assertNull(clients.pollClient.proxy)
            assertEquals(30_000, clients.shortClient.readTimeoutMillis)
            assertEquals(60_000, clients.pollClient.readTimeoutMillis)
        } finally {
            listOf(clients.shortClient, clients.pollClient).forEach {
                it.dispatcher.cancelAll()
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdown()
            }
        }
    }
}
