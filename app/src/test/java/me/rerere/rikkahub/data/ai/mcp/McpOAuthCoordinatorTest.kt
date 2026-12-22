package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/**
 * Behavioural regression tests for [McpOAuthCoordinator]:
 * - serialized refresh with re-read of persisted config;
 * - credentials are never reused after an endpoint mismatch / expired token clear;
 * - refresh endpoints are validated with public-HTTPS rules before any token POST;
 * - needsAuthorization short-circuits and discovery probe semantics;
 * - cancelAuthorization only transitions an active Authorizing flow.
 *
 * Uses real [SettingsStore] + DataStore and synthetic OkHttp interceptors. Production log
 * calls are wrapped in runCatching so JVM's unmocked `android.util.Log` stub cannot abort
 * these paths and every security-relevant assertion runs unconditionally.
 */
class McpOAuthCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private class FakeAppContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private class BlockingDiscovery {
        val requests = CopyOnWriteArrayList<Request>()
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val returned = CompletableDeferred<Unit>()
        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                started.complete(Unit)
                try {
                    release.await(10, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    // Test teardown releases the latch.
                } finally {
                    returned.complete(Unit)
                }
                syntheticResponse(request, 404, "")
            }
            .build()
    }

    // -- ensureFreshToken ------------------------------------------------------------------

    @Test
    fun `ensureFreshToken re-reads persisted config inside refresh lock and persists refreshed token`() = runBlocking {
        withStore { store, scope ->
            val serverUrl = "https://mcp.example.com/mcp"
            val config = httpConfig(
                url = serverUrl,
                oauth = oauthState(serverUrl, refreshToken = "stored-refresh"),
            )
            seed(store, config)
            val staleInput = config.clone(
                commonOptions = config.commonOptions.copy(
                    oauth = config.commonOptions.oauth!!.copy(
                        accessToken = "stale-input-access",
                        refreshToken = "stale-input-refresh",
                        expiresAt = System.currentTimeMillis() - 120_000L,
                    ),
                ),
            )
            val oauthRequests = CopyOnWriteArrayList<Request>()
            val oauthHttp = syntheticHttpClient { request ->
                oauthRequests += request
                syntheticResponse(
                    request,
                    200,
                    tokenJson(accessToken = "fresh-access", refreshToken = "fresh-refresh"),
                )
            }
            val statusStore = McpStatusStore()
            val updates = CopyOnWriteArrayList<Pair<Uuid, McpStatus>>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                oauthHttpClient = oauthHttp,
                statusStore = statusStore,
                updates = updates,
            )

            val beforeRefresh = System.currentTimeMillis()
            val refreshed = withTimeout(5_000) { coordinator.ensureFreshToken(staleInput) }

            assertEquals(1, oauthRequests.size)
            val request = oauthRequests.single()
            assertEquals("POST", request.method)
            assertEquals("https://auth.example.com/token", request.url.toString())
            val params = request.formParams()
            assertEquals("refresh_token", params["grant_type"])
            assertEquals("stored-refresh", params["refresh_token"])
            assertEquals("client-1", params["client_id"])
            assertEquals("secret-1", params["client_secret"])
            assertEquals("mcp", params["scope"])
            assertEquals(
                McpOAuthDiscoveryClient.canonicalResource(serverUrl),
                params["resource"],
            )

            val refreshedOAuth = refreshed.commonOptions.oauth ?: error("expected refreshed oauth state")
            assertEquals("fresh-access", refreshedOAuth.accessToken)
            assertEquals("fresh-refresh", refreshedOAuth.refreshToken)
            assertEquals("mcp", refreshedOAuth.scope)
            assertTrue(
                "refreshed token expiry should be in the future",
                refreshedOAuth.expiresAt >= beforeRefresh + 3_000_000L,
            )
            assertEquals(
                listOf("Authorization" to "Bearer fresh-access"),
                refreshed.connectionKey().headers,
            )
            val persisted = store.settingsFlow.value.mcpServers.first { it.id == config.id }
            assertEquals(refreshedOAuth, persisted.commonOptions.oauth)
            assertTrue(updates.none { it.first == config.id && it.second is McpStatus.Error })
        }
    }

    @Test
    fun `concurrent ensureFreshToken calls serialize and only refresh once`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val serverUrl = "https://mcp.example.com/mcp"
            val config = httpConfig(
                url = serverUrl,
                oauth = oauthState(serverUrl, refreshToken = "stored-refresh"),
            )
            seed(store, config)
            val oauthRequests = CopyOnWriteArrayList<Request>()
            val oauthHttp = syntheticHttpClient { request ->
                oauthRequests += request
                started.complete(Unit)
                release.await(10, TimeUnit.SECONDS)
                syntheticResponse(
                    request,
                    200,
                    tokenJson(accessToken = "fresh-access", refreshToken = "fresh-refresh"),
                )
            }
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                oauthHttpClient = oauthHttp,
            )

            val first = async(Dispatchers.IO) { coordinator.ensureFreshToken(config) }
            withTimeout(5_000) { started.await() }
            val second = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                coordinator.ensureFreshToken(config)
            }
            release.countDown()
            val firstResult = withTimeout(5_000) { first.await() }
            val secondResult = withTimeout(5_000) { second.await() }

            assertEquals("second caller must reuse the refreshed token", 1, oauthRequests.size)
            assertEquals("fresh-access", firstResult.commonOptions.oauth?.accessToken)
            assertEquals("fresh-access", secondResult.commonOptions.oauth?.accessToken)
            assertEquals("fresh-refresh", secondResult.commonOptions.oauth?.refreshToken)
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    @Test
    fun `ensureFreshToken clears mismatched persisted credentials without sending them`() = runBlocking {
        withStore { store, scope ->
            val oldUrl = "https://old.example.com/mcp"
            val newUrl = "https://new.example.com/mcp"
            val config = httpConfig(
                url = newUrl,
                oauth = oauthState(oldUrl),
            )
            seed(store, config)
            val requests = CopyOnWriteArrayList<Request>()
            val statusStore = McpStatusStore()
            val updates = CopyOnWriteArrayList<Pair<Uuid, McpStatus>>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                oauthHttpClient = syntheticHttpClient { request ->
                    requests += request
                    syntheticResponse(request, 200, tokenJson())
                },
                statusStore = statusStore,
                updates = updates,
            )

            val result = withTimeout(5_000) { coordinator.ensureFreshToken(config) }

            assertNull("stale credentials must be removed", result.commonOptions.oauth)
            assertTrue(
                "stale bearer token must never be injected",
                result.connectionKey().headers.none { it.first.equals("Authorization", ignoreCase = true) },
            )
            assertTrue("no refresh request may be sent for mismatched endpoint", requests.isEmpty())
            assertEquals(McpStatus.NeedsAuthorization, statusStore.status.value[config.id])
            assertEquals(
                McpStatus.NeedsAuthorization,
                updates.lastOrNull { it.first == config.id }?.second,
            )
            val persisted = store.settingsFlow.value.mcpServers.first { it.id == config.id }
            assertNull("cleared credentials must be persisted", persisted.commonOptions.oauth)
        }
    }

    @Test
    fun `ensureFreshToken clears expired token when no usable refresh path exists`() = runBlocking {
        withStore { store, scope ->
            val serverUrl = "https://mcp.example.com/mcp"
            val config = httpConfig(
                url = serverUrl,
                oauth = oauthState(
                    serverUrl,
                    accessToken = "expired-access",
                    refreshToken = "kept-refresh",
                    tokenEndpoint = null,
                ),
            )
            seed(store, config)
            val requests = CopyOnWriteArrayList<Request>()
            val statusStore = McpStatusStore()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                oauthHttpClient = syntheticHttpClient { request ->
                    requests += request
                    syntheticResponse(request, 500, "")
                },
                statusStore = statusStore,
            )

            val result = withTimeout(5_000) { coordinator.ensureFreshToken(config) }

            assertTrue(requests.isEmpty())
            val oauth = result.commonOptions.oauth ?: error("expected retained oauth state")
            assertNull("expired access token must be cleared", oauth.accessToken)
            assertEquals(0L, oauth.expiresAt)
            assertEquals("refresh token stays for a later retry", "kept-refresh", oauth.refreshToken)
            assertEquals(McpStatus.NeedsAuthorization, statusStore.status.value[config.id])
            val persisted = store.settingsFlow.value.mcpServers.first { it.id == config.id }
            assertNull(persisted.commonOptions.oauth?.accessToken)
            assertEquals("kept-refresh", persisted.commonOptions.oauth?.refreshToken)
            assertTrue(
                result.connectionKey().headers.none { it.first.equals("Authorization", ignoreCase = true) },
            )
        }
    }

    @Test
    fun `ensureFreshToken leaves unexpired token untouched without refresh`() = runBlocking {
        withStore { store, scope ->
            val serverUrl = "https://mcp.example.com/mcp"
            val config = httpConfig(
                url = serverUrl,
                oauth = oauthState(
                    serverUrl,
                    accessToken = "valid-access",
                    expiresAt = System.currentTimeMillis() + 3_600_000L,
                ),
            )
            seed(store, config)
            val requests = CopyOnWriteArrayList<Request>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                oauthHttpClient = syntheticHttpClient { request ->
                    requests += request
                    syntheticResponse(request, 500, "")
                },
            )

            val result = withTimeout(5_000) { coordinator.ensureFreshToken(config) }

            assertTrue(requests.isEmpty())
            assertEquals("valid-access", result.commonOptions.oauth?.accessToken)
        }
    }

    @Test
    fun `ensureFreshToken rejects non-public token endpoints before sending any refresh request`() = runBlocking {
        withStore { store, scope ->
            val id = Uuid.random()
            val serverUrl = "https://mcp.example.com/mcp"
            val oauthRequests = CopyOnWriteArrayList<Request>()
            val statusStore = McpStatusStore()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                oauthHttpClient = syntheticHttpClient { request ->
                    oauthRequests += request
                    syntheticResponse(
                        request,
                        200,
                        tokenJson(accessToken = "fresh-access", refreshToken = "fresh-refresh"),
                    )
                },
                statusStore = statusStore,
            )
            val rejectedEndpoints = listOf(
                "http://auth.example.com/token",
                "https://127.0.0.1/token",
                "https://10.0.0.1/token",
                "https://169.254.169.254/token",
                "https://[fc00::1]/token",
                "https://user:pass@auth.example.com/token",
            )
            for (endpoint in rejectedEndpoints) {
                val config = httpConfig(
                    id = id,
                    url = serverUrl,
                    oauth = oauthState(serverUrl, tokenEndpoint = endpoint),
                )
                seed(store, config)
                val before = oauthRequests.size
                val returned = withTimeout(5_000) { coordinator.ensureFreshToken(config) }
                assertEquals(
                    "rejected token endpoint must not receive a refresh POST: $endpoint",
                    0,
                    oauthRequests.size - before,
                )
                assertNull(
                    "expired access token must be cleared for $endpoint",
                    returned.commonOptions.oauth?.accessToken,
                )
                assertEquals(
                    "token expiry must be reset for $endpoint",
                    0L,
                    returned.commonOptions.oauth?.expiresAt,
                )
                assertEquals(
                    "needs authorization must be reported for $endpoint",
                    McpStatus.NeedsAuthorization,
                    statusStore.status.value[id],
                )
                val persisted = store.settingsFlow.value.mcpServers.first { it.id == id }
                assertNull("cleared token must be persisted", persisted.commonOptions.oauth?.accessToken)
                assertEquals(0L, persisted.commonOptions.oauth?.expiresAt)
            }
        }
    }

    @Test
    fun `clearAuthorization removes persisted oauth credentials`() = runBlocking {
        withStore { store, scope ->
            val serverUrl = "https://mcp.example.com/mcp"
            val config = httpConfig(
                url = serverUrl,
                oauth = oauthState(serverUrl, accessToken = "live-access"),
            )
            seed(store, config)
            val requests = CopyOnWriteArrayList<Request>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                oauthHttpClient = syntheticHttpClient { request ->
                    requests += request
                    syntheticResponse(request, 500, "")
                },
                discoveryHttpClient = syntheticHttpClient { request ->
                    requests += request
                    syntheticResponse(request, 500, "")
                },
            )

            val cleared = withTimeout(5_000) { coordinator.clearAuthorization(config) }

            assertNull(cleared.commonOptions.oauth)
            assertNull(store.settingsFlow.value.mcpServers.first { it.id == config.id }.commonOptions.oauth)
            assertTrue(requests.isEmpty())
        }
    }

    // -- needsAuthorization ----------------------------------------------------------------

    @Test
    fun `needsAuthorization returns false for stdio explicit authorization header and non-unauthorized errors`() = runBlocking {
        withStore { store, scope ->
            val discoveryRequests = CopyOnWriteArrayList<Request>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                discoveryHttpClient = syntheticHttpClient { request ->
                    discoveryRequests += request
                    syntheticResponse(
                        request,
                        200,
                        protectedResourceMetadataJson(
                            "https://mcp.example.com/mcp",
                            listOf("https://auth.example.com"),
                        ),
                    )
                },
            )
            val stdio = McpServerConfig.StdioTransportServer(
                commonOptions = McpCommonOptions(name = "stdio"),
                workspaceId = "ws",
                command = "echo",
            )
            assertFalse(
                coordinator.needsAuthorization(stdio, IOException("HTTP 401 Unauthorized")),
            )
            val withHeader = httpConfig(
                url = "https://mcp.example.com/mcp",
                headers = listOf("authorization" to "Bearer manual"),
            )
            assertFalse(
                coordinator.needsAuthorization(withHeader, IOException("HTTP 401 Unauthorized")),
            )
            val nonUnauthorized = httpConfig(url = "https://mcp.example.com/mcp")
            assertFalse(
                coordinator.needsAuthorization(nonUnauthorized, IOException("connection reset")),
            )
            assertTrue("short-circuited cases must not probe discovery", discoveryRequests.isEmpty())
        }
    }

    @Test
    fun `needsAuthorization trusts enabled oauth without probing and still requires suspected unauthorized error`() = runBlocking {
        withStore { store, scope ->
            val discoveryRequests = CopyOnWriteArrayList<Request>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                discoveryHttpClient = syntheticHttpClient { request ->
                    discoveryRequests += request
                    syntheticResponse(request, 404, "")
                },
            )
            val config = httpConfig(
                url = "https://mcp.example.com/mcp",
                oauth = McpOAuthState(enabled = true),
            )
            assertTrue(coordinator.needsAuthorization(config, IOException("HTTP 401")))
            assertFalse(coordinator.needsAuthorization(config, IOException("HTTP 500")))
            assertTrue(discoveryRequests.isEmpty())
        }
    }

    @Test
    fun `needsAuthorization probes discovery when no oauth or header is configured`() = runBlocking {
        withStore { store, scope ->
            val serverUrl = "https://mcp.example.com/mcp"
            val metadataUrl = "https://mcp.example.com/.well-known/oauth-protected-resource/mcp"
            val discoveryRequests = CopyOnWriteArrayList<Request>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                discoveryHttpClient = syntheticHttpClient { request ->
                    discoveryRequests += request
                    when (request.url.toString()) {
                        serverUrl -> syntheticResponse(
                            request,
                            401,
                            headers = mapOf("WWW-Authenticate" to "Bearer resource_metadata=\"$metadataUrl\""),
                        )
                        metadataUrl -> syntheticResponse(
                            request,
                            200,
                            protectedResourceMetadataJson(serverUrl, listOf("https://auth.example.com")),
                        )
                        else -> syntheticResponse(request, 404, "")
                    }
                },
            )

            val required = withTimeout(5_000) {
                coordinator.needsAuthorization(
                    httpConfig(url = serverUrl),
                    IOException("HTTP 401"),
                )
            }

            assertTrue(required)
            assertEquals(listOf(serverUrl, metadataUrl), discoveryRequests.map { it.url.toString() })
        }
    }

    @Test
    fun `needsAuthorization does not return true when discovery probe fails`() = runBlocking {
        withStore { store, scope ->
            val serverUrl = "https://mcp.example.com/mcp"
            val discoveryRequests = CopyOnWriteArrayList<Request>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                discoveryHttpClient = syntheticHttpClient { request ->
                    discoveryRequests += request
                    syntheticResponse(request, 404, "")
                },
            )

            val returned = withTimeout(5_000) {
                coordinator.needsAuthorization(
                    httpConfig(url = serverUrl),
                    IOException("HTTP 401"),
                )
            }

            assertTrue("discovery probe should have been attempted", discoveryRequests.size >= 2)
            assertFalse("failed discovery probe must not require authorization", returned)
        }
    }

    // -- cancelAuthorization / startAuthorization -----------------------------------------

    @Test
    fun `cancelAuthorization transitions an active authorization from Authorizing to NeedsAuthorization`() = runBlocking {
        val parentJob = Job()
        val scope = CoroutineScope(parentJob + Dispatchers.IO)
        val blockingDiscovery = BlockingDiscovery()
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val config = httpConfig()
            seed(store, config)
            val statusStore = McpStatusStore()
            val updates = CopyOnWriteArrayList<Pair<Uuid, McpStatus>>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                discoveryHttpClient = blockingDiscovery.client,
                statusStore = statusStore,
                updates = updates,
            )

            val jobsBefore = parentJob.children.toSet()
            coordinator.startAuthorization(config, FakeAppContext())
            val authorization = (parentJob.children.toSet() - jobsBefore).single()
            assertEquals(McpStatus.Authorizing, statusStore.status.value[config.id])
            withTimeout(5_000) { blockingDiscovery.started.await() }

            coordinator.cancelAuthorization(config.id)
            blockingDiscovery.release.countDown()
            withTimeout(5_000) { authorization.join() }

            assertEquals(McpStatus.NeedsAuthorization, statusStore.status.value[config.id])
            assertEquals(
                listOf(McpStatus.Authorizing, McpStatus.NeedsAuthorization),
                updates.filter { it.first == config.id }.map { it.second },
            )
        } finally {
            blockingDiscovery.release.countDown()
            runCatching { withTimeout(2_000) { blockingDiscovery.returned.await() } }
            runCatching { withTimeout(2_000) { parentJob.cancelAndJoin() } }
        }
    }

    @Test
    fun `cancelAuthorization never overwrites a non Authorizing status`() = runBlocking {
        val parentJob = Job()
        val scope = CoroutineScope(parentJob + Dispatchers.IO)
        val blockingDiscovery = BlockingDiscovery()
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            val config = httpConfig()
            seed(store, config)
            val statusStore = McpStatusStore()
            val updates = CopyOnWriteArrayList<Pair<Uuid, McpStatus>>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                discoveryHttpClient = blockingDiscovery.client,
                statusStore = statusStore,
                updates = updates,
            )

            coordinator.startAuthorization(config, FakeAppContext())
            withTimeout(5_000) { blockingDiscovery.started.await() }
            statusStore.update(config.id, McpStatus.Connected)
            val updatesBeforeCancel = updates.count { it.first == config.id }

            coordinator.cancelAuthorization(config.id)

            assertEquals(McpStatus.Connected, statusStore.status.value[config.id])
            assertEquals(updatesBeforeCancel, updates.count { it.first == config.id })
        } finally {
            blockingDiscovery.release.countDown()
            runCatching { withTimeout(2_000) { blockingDiscovery.returned.await() } }
            runCatching { withTimeout(2_000) { parentJob.cancelAndJoin() } }
        }
    }

    @Test
    fun `cancelAuthorization for an unknown id is a no-op`() = runBlocking {
        withStore { store, scope ->
            val statusStore = McpStatusStore()
            val updates = CopyOnWriteArrayList<Pair<Uuid, McpStatus>>()
            val coordinator = buildCoordinator(
                store = store,
                scope = scope,
                statusStore = statusStore,
                updates = updates,
            )
            val unknownId = Uuid.random()
            statusStore.update(unknownId, McpStatus.Connected)
            coordinator.cancelAuthorization(unknownId)
            assertEquals(McpStatus.Connected, statusStore.status.value[unknownId])
            assertTrue(updates.isEmpty())
        }
    }

    // -- helpers ---------------------------------------------------------------------------

    private fun newStore(scope: CoroutineScope): SettingsStore {
        val dsFile = File(tempFolder.newFolder("oauth_ds_${System.nanoTime()}"), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        return SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
    }

    private suspend fun awaitSettings(
        store: SettingsStore,
        predicate: (Settings) -> Boolean,
    ) = withTimeout(2_000L) {
        store.settingsFlow.first { !it.init && predicate(it) }
    }

    private suspend fun seed(store: SettingsStore, vararg servers: McpServerConfig) {
        val expected = servers.toList()
        store.update { it.copy(mcpServers = expected) }
        awaitSettings(store) { it.mcpServers == expected }
    }

    private suspend fun <T> withStore(block: suspend (SettingsStore, CoroutineScope) -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = newStore(scope)
            awaitSettings(store) { it.mcpServers.isEmpty() }
            return block(store, scope)
        } finally {
            scope.cancel()
        }
    }

    private fun buildCoordinator(
        store: SettingsStore,
        scope: CoroutineScope,
        oauthHttpClient: OkHttpClient = syntheticHttpClient { syntheticResponse(it, 500, "") },
        discoveryHttpClient: OkHttpClient = syntheticHttpClient { syntheticResponse(it, 500, "") },
        statusStore: McpStatusStore = McpStatusStore(),
        updates: MutableList<Pair<Uuid, McpStatus>>? = null,
    ): McpOAuthCoordinator = McpOAuthCoordinator(
        settingsStore = store,
        appScope = scope,
        oauthClient = OAuthHttpClient(oauthHttpClient),
        discoveryClient = McpOAuthDiscoveryClient(discoveryHttpClient),
        callbackServer = OAuthLoopbackCallbackServer(),
        authorizationLauncher = OAuthAuthorizationLauncher { _, _ -> },
        updateStatus = { id, status ->
            updates?.add(id to status)
            statusStore.update(id, status)
        },
        statusProvider = { id -> statusStore.status.value[id] },
    )

    private fun httpConfig(
        id: Uuid = Uuid.random(),
        url: String = "https://mcp.example.com/mcp",
        oauth: McpOAuthState? = null,
        headers: List<Pair<String, String>> = emptyList(),
        name: String = "demo",
    ) = McpServerConfig.StreamableHTTPServer(
        id = id,
        commonOptions = McpCommonOptions(name = name, enable = true, oauth = oauth, headers = headers),
        url = url,
    )

    private fun oauthState(
        serverUrl: String,
        accessToken: String? = "old-access",
        refreshToken: String? = "old-refresh",
        expiresAt: Long = System.currentTimeMillis() - 60_000L,
        tokenEndpoint: String? = "https://auth.example.com/token",
        resource: String? = McpOAuthDiscoveryClient.canonicalResource(serverUrl),
    ) = McpOAuthState(
        enabled = true,
        clientId = "client-1",
        clientSecret = "secret-1",
        authorizationEndpoint = "https://auth.example.com/authorize",
        tokenEndpoint = tokenEndpoint,
        registrationEndpoint = "https://auth.example.com/register",
        redirectUri = "http://127.0.0.1:52134/oauth/callback",
        scope = "mcp",
        accessToken = accessToken,
        refreshToken = refreshToken,
        expiresAt = expiresAt,
        issuer = "https://auth.example.com",
        resource = resource,
    )
}

private fun syntheticHttpClient(responder: (Request) -> Response): OkHttpClient =
    OkHttpClient.Builder()
        .addInterceptor { chain -> responder(chain.request()) }
        .build()

private fun syntheticResponse(
    request: Request,
    code: Int,
    body: String = "",
    headers: Map<String, String> = emptyMap(),
): Response = Response.Builder()
    .request(request)
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message(when (code) { 200 -> "OK"; 401 -> "Unauthorized"; 404 -> "Not Found"; else -> "Error" })
    .apply { headers.forEach { (name, value) -> header(name, value) } }
    .body(body.toResponseBody("application/json".toMediaType()))
    .build()

private fun tokenJson(
    accessToken: String = "fresh-access",
    refreshToken: String? = "fresh-refresh",
    expiresIn: Long? = 3600L,
    scope: String? = "mcp",
): String = buildJsonObject {
    put("access_token", JsonPrimitive(accessToken))
    put("token_type", JsonPrimitive("Bearer"))
    if (expiresIn != null) put("expires_in", JsonPrimitive(expiresIn))
    if (refreshToken != null) put("refresh_token", JsonPrimitive(refreshToken))
    if (scope != null) put("scope", JsonPrimitive(scope))
}.toString()

private fun protectedResourceMetadataJson(
    resource: String,
    authorizationServers: List<String>,
): String = buildJsonObject {
    put("resource", JsonPrimitive(resource))
    put("authorization_servers", JsonArray(authorizationServers.map { JsonPrimitive(it) }))
}.toString()

private fun Request.formParams(): Map<String, String> {
    val form = body as? FormBody ?: error("expected FormBody, got ${body?.javaClass?.name}")
    return (0 until form.size).associate { form.name(it) to form.value(it) }
}
