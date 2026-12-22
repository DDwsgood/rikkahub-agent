package me.rerere.rikkahub.data.ai.mcp

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class McpSessionRegistryConcurrencyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class EmptyWorkspaceDao : WorkspaceDAO {
        private val state = MutableStateFlow<List<WorkspaceEntity>>(emptyList())
        override fun listFlow(): Flow<List<WorkspaceEntity>> = state
        override suspend fun getById(id: String): WorkspaceEntity? = null
        override suspend fun upsert(workspace: WorkspaceEntity) = Unit
        override suspend fun getAll(): List<WorkspaceEntity> = emptyList()
        override suspend fun updateName(id: String, name: String, updatedAt: Long): Int = 0
        override suspend fun updateToolApprovals(id: String, approvals: String, updatedAt: Long): Int = 0
        override suspend fun updateSdcardMode(id: String, mode: String, updatedAt: Long) = Unit
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = 0
        override suspend fun deleteById(id: String): Int = 0
    }

    private fun newStore(scope: CoroutineScope): SettingsStore {
        val dsFile = File(tempFolder.newFolder("mcp_ds_${System.nanoTime()}"), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        return SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
    }

    private suspend fun awaitSettings(
        store: SettingsStore,
        predicate: (me.rerere.rikkahub.data.datastore.Settings) -> Boolean,
    ) = withTimeout(2_000L) {
        store.settingsFlow.first { !it.init && predicate(it) }
    }

    private suspend fun newRegistry(
        scope: CoroutineScope,
        store: SettingsStore,
        statusStore: McpStatusStore,
        simulator: McpConnectSimulator,
    ): McpSessionRegistry {
        val baseDir = tempFolder.newFolder("ws_base_${System.nanoTime()}")
        val sdcardDir = tempFolder.newFolder("ws_sdcard_${System.nanoTime()}")
        val workspaceManager = WorkspaceManager(baseDir = baseDir, sdcardDir = sdcardDir)
        val workspaceRepository = WorkspaceRepository(
            dao = EmptyWorkspaceDao(),
            manager = workspaceManager,
            rootfsInstaller = RootfsInstaller(workspaceManager),
            settingsStore = store,
        )
        val coordinator = McpOAuthCoordinator(
            settingsStore = store,
            appScope = scope,
            oauthClient = OAuthHttpClient(OkHttpClient()),
            discoveryClient = McpOAuthDiscoveryClient(OkHttpClient()),
            callbackServer = OAuthLoopbackCallbackServer(),
            authorizationLauncher = OAuthAuthorizationLauncher { _, _ -> },
            updateStatus = statusStore::update,
            statusProvider = { statusStore.status.value[it] },
        )
        return McpSessionRegistry(
            settingsStore = store,
            appScope = scope,
            httpClientProvider = { throw IllegalStateException("simulator path must not create HTTP client") },
            oauthCoordinator = coordinator,
            statusStore = statusStore,
            workspaceRepository = workspaceRepository,
            connectSimulator = simulator,
        )
    }

    @Test
    fun `config edit during connect reconnects latest config instead of sticking in Connecting`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val id = Uuid.random()
            val old = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "srv", enable = true),
                url = "https://old.example.com/mcp",
            )
            val updated = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "srv", enable = true),
                url = "https://new.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(old)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id && it == old } }

            val statusStore = McpStatusStore()
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstFinish = CompletableDeferred<Unit>()
            val seenUrls = CopyOnWriteArrayList<String>()
            val calls = AtomicInteger(0)
            val simulator = McpConnectSimulator { config, _, onSynced ->
                seenUrls += config.serverUrl
                if (calls.getAndIncrement() == 0) {
                    firstStarted.complete(Unit)
                    allowFirstFinish.await()
                    // Simulate syncTools observing a concurrent settings edit mid-flight and
                    // publishing the new stored config as the synced config.
                    store.update { s -> s.copy(mcpServers = s.mcpServers.map { if (it.id == id) updated else it }) }
                    onSynced(updated)
                    McpSimulatedConnection(updated)
                } else {
                    onSynced(config)
                    McpSimulatedConnection(config)
                }
            }
            val registry = newRegistry(scope, store, statusStore, simulator)

            val connectJob = scope.launch { registry.addClient(old, headless = false) }
            withTimeout(5_000L) { firstStarted.await() }
            allowFirstFinish.complete(Unit)
            withTimeout(5_000L) {
                statusStore.status.first { it[id] == McpStatus.Connected }
            }
            assertTrue("final simulated session must be published", registry.isSessionConnected(id))
            assertTrue("latest config must be connected: $seenUrls", seenUrls.contains(updated.serverUrl))
            assertTrue("status must not remain Connecting", statusStore.status.value[id] == McpStatus.Connected)
            withTimeout(5_000L) { connectJob.join() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `cancelled connect does not leave session stuck in Connecting`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val id = Uuid.random()
            val config = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "srv", enable = true),
                url = "https://old.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(config)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val statusStore = McpStatusStore()
            val started = CompletableDeferred<Unit>()
            val never = CompletableDeferred<McpSimulatedConnection>()
            val simulator = McpConnectSimulator { _, _, _ ->
                started.complete(Unit)
                never.await()
            }
            val registry = newRegistry(scope, store, statusStore, simulator)
            val job = scope.launch { registry.addClient(config, headless = false) }
            withTimeout(5_000L) { started.await() }
            withTimeout(2_000L) { statusStore.status.first { it[id] == McpStatus.Connecting } }
            withTimeout(5_000L) { job.cancelAndJoin() }
            withTimeout(2_000L) {
                statusStore.status.first { it[id] != McpStatus.Connecting }
            }
            assertFalse(registry.isSessionConnected(id))
            assertTrue(
                "cancelled connect should surface a terminal error, got ${statusStore.status.value[id]}",
                statusStore.status.value[id] is McpStatus.Error,
            )
        } finally {
            scope.cancel()
        }
    }

    private class FakeTransport : AbstractTransport() {
        override suspend fun start() = Unit
        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) = Unit
        override suspend fun close() = Unit
        fun triggerClose() = invokeOnCloseCallback()
    }

    @Test
    fun `transport close invalidates dead client and next addClient reconnects instead of reusing it`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val id = Uuid.random()
            val config = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "srv", enable = true),
                url = "https://close.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(config)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val statusStore = McpStatusStore()
            val calls = AtomicInteger(0)
            val transports = CopyOnWriteArrayList<FakeTransport>()
            val simulator = McpConnectSimulator { cfg, _, onSynced ->
                calls.incrementAndGet()
                onSynced(cfg)
                val transport = FakeTransport()
                transports += transport
                McpSimulatedConnection(
                    syncedConfig = cfg,
                    transport = transport,
                    clientIdentity = Any(),
                )
            }
            val registry = newRegistry(scope, store, statusStore, simulator)

            registry.addClient(config, headless = false)
            withTimeout(5_000) { statusStore.status.first { it[id] == McpStatus.Connected } }
            assertEquals(1, calls.get())
            assertTrue(registry.isSessionConnected(id))

            transports.single().triggerClose()
            withTimeout(5_000) { statusStore.status.first { it[id] is McpStatus.Reconnecting } }
            assertNull("simulator has no SDK client", registry.getClient(id))
            assertFalse(registry.isSessionConnected(id))

            // forceReconnect=false (the config-edit path) must not reuse the dead client and
            // must cancel the pending delayed reconnect in favour of an immediate fresh connect.
            registry.addClient(config, headless = false)
            withTimeout(5_000) { statusStore.status.first { it[id] == McpStatus.Connected } }
            assertEquals("must open a fresh connection", 2, calls.get())
            assertTrue(registry.isSessionConnected(id))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `connected session with null client is not fast-path reused`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val id = Uuid.random()
            val config = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "srv", enable = true),
                url = "https://null-client.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(config)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val statusStore = McpStatusStore()
            val calls = AtomicInteger(0)
            val simulator = McpConnectSimulator { cfg, _, onSynced ->
                calls.incrementAndGet()
                onSynced(cfg)
                McpSimulatedConnection(cfg)
            }
            val registry = newRegistry(scope, store, statusStore, simulator)

            registry.addClient(config, headless = false)
            withTimeout(5_000) { statusStore.status.first { it[id] == McpStatus.Connected } }
            assertEquals(1, calls.get())
            assertNull(registry.getClient(id))

            registry.addClient(config, headless = false)
            withTimeout(5_000) { statusStore.status.first { it[id] == McpStatus.Connected } }
            assertEquals("connected=true with a null client must reconnect rather than reuse", 2, calls.get())
            assertTrue(registry.isSessionConnected(id))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `pending headless context survives stale reconcile before new server is persisted`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val existing = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(name = "existing", enable = true),
                url = "https://existing.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(existing)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == existing.id } }

            val statusStore = McpStatusStore()
            val headlessCalls = CopyOnWriteArrayList<Pair<Uuid, Boolean>>()
            val simulator = McpConnectSimulator { cfg, headless, onSynced ->
                headlessCalls += cfg.id to headless
                onSynced(cfg)
                McpSimulatedConnection(cfg)
            }
            val registry = newRegistry(scope, store, statusStore, simulator)
            val newId = Uuid.random()
            val newConfig = McpServerConfig.StreamableHTTPServer(
                id = newId,
                commonOptions = McpCommonOptions(name = "new-srv", enable = true),
                url = "https://new.example.com/mcp",
            )

            registry.markNextConnectionHeadless(newId, true)
            // An unrelated emission of the old settings snapshot (without newId) arrives first.
            registry.reconcile(listOf(existing))
            assertTrue("stale reconcile must not connect the not-yet-persisted server",
                headlessCalls.none { it.first == newId })

            store.update { it.copy(mcpServers = listOf(existing, newConfig)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == newId } }
            registry.reconcile(listOf(existing, newConfig))
            withTimeout(5_000) { statusStore.status.first { it[newId] == McpStatus.Connected } }
            val recorded = headlessCalls.filter { it.first == newId }
            assertEquals(1, recorded.size)
            assertTrue("first connection must use the headless context", recorded.single().second)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `pending headless context survives reconcile of disabled server before re-enable`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val id = Uuid.random()
            val disabled = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "disabled", enable = false),
                url = "https://reenable.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(disabled)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val statusStore = McpStatusStore()
            val calls = CopyOnWriteArrayList<Pair<Uuid, Boolean>>()
            val simulator = McpConnectSimulator { cfg, headless, onSynced ->
                calls += cfg.id to headless
                onSynced(cfg)
                McpSimulatedConnection(cfg)
            }
            val registry = newRegistry(scope, store, statusStore, simulator)
            registry.reconcile(listOf(disabled))
            assertTrue(calls.isEmpty())

            val enabled = disabled.clone(
                commonOptions = disabled.commonOptions.copy(enable = true),
            )
            registry.markNextConnectionHeadless(id, true)
            // Stale reconcile of the still-disabled settings snapshot must not drop pending.
            registry.reconcile(listOf(disabled))
            assertTrue(calls.none { it.first == id })

            store.update { it.copy(mcpServers = listOf(enabled)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id && it.commonOptions.enable } }
            registry.reconcile(listOf(enabled))
            withTimeout(5_000) { statusStore.status.first { it[id] == McpStatus.Connected } }
            val recorded = calls.filter { it.first == id }
            assertEquals(1, recorded.size)
            assertTrue("re-enabled server must connect with the headless client", recorded.single().second)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `reconcile recovers a session left Connecting without a client`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val id = Uuid.random()
            val config = McpServerConfig.StreamableHTTPServer(
                id = id,
                commonOptions = McpCommonOptions(name = "srv", enable = true),
                url = "https://recover.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(config)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == id } }

            val statusStore = McpStatusStore()
            val calls = AtomicInteger(0)
            val simulator = McpConnectSimulator { cfg, _, onSynced ->
                if (calls.getAndIncrement() == 0) {
                    // First attempt fails before publishing a client and leaves Connecting.
                    throw IllegalStateException("simulated transient failure")
                }
                onSynced(cfg)
                McpSimulatedConnection(cfg)
            }
            val registry = newRegistry(scope, store, statusStore, simulator)
            registry.reconcile(listOf(config))
            withTimeout(5_000L) {
                statusStore.status.first { it[id] is McpStatus.Error }
            }
            assertFalse(registry.isSessionConnected(id))
            // Reconcile with the same connection parameters must heal the Connecting/no-client
            // state if a stale attempt was interrupted before status publication.
            statusStore.update(id, McpStatus.Connecting)
            registry.reconcile(listOf(config))
            withTimeout(5_000L) {
                statusStore.status.first { it[id] == McpStatus.Connected }
            }
            assertTrue(registry.isSessionConnected(id))
            assertEquals(2, calls.get())
        } finally {
            scope.cancel()
        }
    }

    private class RefreshWorld(
        val registry: McpSessionRegistry,
        val statusStore: McpStatusStore,
        val store: SettingsStore,
        val config: McpServerConfig,
        val transports: List<FakeTransport>,
        val refreshStarted: CompletableDeferred<Unit>,
        val finishRefresh: CompletableDeferred<Unit>,
    )

    private fun withRefresh(refreshError: Exception?, block: suspend RefreshWorld.(CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val config = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(name = "srv", enable = true, oauth = McpOAuthState(enabled = true, accessToken = "t")),
                url = "https://refresh.example.com/mcp",
            )
            store.update { it.copy(mcpServers = listOf(config)) }
            awaitSettings(store) { s -> s.mcpServers.any { it.id == config.id } }
            val transports = CopyOnWriteArrayList<FakeTransport>()
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val statusStore = McpStatusStore()
            val registry = newRegistry(scope, store, statusStore) { cfg, _, onSynced ->
                onSynced(cfg)
                val transport = FakeTransport().also { transports += it }
                McpSimulatedConnection(cfg, transport = transport, clientIdentity = Any(), syncTools = {
                    started.complete(Unit)
                    finish.await()
                    refreshError?.let { throw it }
                    it
                })
            }
            registry.addClient(config)
            assertEquals(McpStatus.Connected, statusStore.status.value[config.id])
            RefreshWorld(registry, statusStore, store, config, transports, started, finish).block(scope)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `losing the connection during a refresh still reconnects`() {
        for (error in listOf(null, java.io.IOException("connection reset"))) withRefresh(error) { scope ->
            val refresh = scope.launch { registry.syncAll() }
            refreshStarted.await()
            transports.single().triggerClose()
            finishRefresh.complete(Unit)
            refresh.join()
            withTimeout(5_000) { statusStore.status.first { it[config.id] is McpStatus.Reconnecting } }
            withTimeout(10_000) { statusStore.status.first { it[config.id] == McpStatus.Connected } }
            assertEquals(2, transports.size)
        }
    }

    @Test
    fun `an unauthorized refresh is not retried`() = withRefresh(java.io.IOException("HTTP 401 Unauthorized")) { scope ->
        val refresh = scope.launch { registry.syncAll() }
        refreshStarted.await()
        transports.single().triggerClose()
        finishRefresh.complete(Unit)
        refresh.join()
        kotlinx.coroutines.delay(300)
        assertEquals(McpStatus.NeedsAuthorization, statusStore.status.value[config.id])
        assertEquals(1, transports.size)
    }

    @Test
    fun `a refresh of a removed session does not publish onto its replacement`() = withRefresh(null) { scope ->
        val refresh = scope.launch { registry.syncAll() }
        refreshStarted.await()
        registry.reconcile(emptyList())
        assertNull(statusStore.status.value[config.id])
        finishRefresh.complete(Unit)
        refresh.join()
        assertNull("the removed session must stay silent", statusStore.status.value[config.id])

        registry.addClient(config)
        assertEquals(McpStatus.Connected, statusStore.status.value[config.id])
        // An intentional close of the old transport must not schedule a reconnect.
        transports.first().triggerClose()
        kotlinx.coroutines.delay(300)
        assertEquals(McpStatus.Connected, statusStore.status.value[config.id])
        assertEquals(2, transports.size)
    }
}
