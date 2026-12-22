package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid

/** Settings subscription, OAuth flow and connection registry wired together as in McpManager. */
@OptIn(ExperimentalCoroutinesApi::class)
class McpAuthorizationConnectionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    @Before
    fun setUp() {
        // The Android slf4j provider fails its first lookup on a plain JVM, then stays usable.
        runCatching { org.slf4j.LoggerFactory.getILoggerFactory() }
        Dispatchers.setMain(Dispatchers.Default)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private class FakeAppContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private inner class World(val scope: CoroutineScope) {
        val id = Uuid.random()
        val statusStore = McpStatusStore()
        val connectedTokens = CopyOnWriteArrayList<String?>()
        val authorizationUrls = Channel<String>(Channel.UNLIMITED)
        val store = SettingsStore(
            dataStore = PreferenceDataStoreFactory.create(scope = scope) {
                File(tempFolder.newFolder(), "settings.preferences_pb")
            },
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        private val http = OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build()
        private val callbackServer = OAuthLoopbackCallbackServer(port = 0, callbackPath = "/oauth/callback")
        lateinit var registry: McpSessionRegistry
        val coordinator = McpOAuthCoordinator(
            settingsStore = store,
            appScope = scope,
            oauthClient = OAuthHttpClient(http),
            discoveryClient = McpOAuthDiscoveryClient(http),
            callbackServer = callbackServer,
            authorizationLauncher = OAuthAuthorizationLauncher { _, url -> authorizationUrls.trySend(url) },
            updateStatus = statusStore::update,
            statusProvider = { statusStore.status.value[it] },
            onAuthorized = { registry.addClient(config(), headless = false) },
            openCallbackSession = { _, state, port -> callbackServer.openSession(state, port) },
        )

        fun config() = store.settingsFlow.value.mcpServers.single { it.id == id }
        fun status() = statusStore.status.value[id]

        suspend fun start() {
            val manager = WorkspaceManager(baseDir = tempFolder.newFolder(), sdcardDir = tempFolder.newFolder())
            val dao = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WorkspaceDAO::class.java)) { _, method, _ ->
                error("unexpected workspace access: ${method.name}")
            } as WorkspaceDAO
            registry = McpSessionRegistry(
                settingsStore = store,
                appScope = scope,
                httpClientProvider = { error("simulated") },
                oauthCoordinator = coordinator,
                statusStore = statusStore,
                workspaceRepository = WorkspaceRepository(dao, manager, RootfsInstaller(manager), store),
                connectSimulator = McpConnectSimulator { config, _, onSynced ->
                    val token = config.commonOptions.oauth?.accessToken
                    connectedTokens += token
                    if (token == null) error("HTTP 401 Unauthorized")
                    onSynced(config)
                    McpSimulatedConnection(config, clientIdentity = Any())
                },
            )
            withTimeout(5_000) { store.settingsFlow.first { !it.init } }
            scope.launch {
                store.settingsFlow.map { it.mcpServers }.distinctUntilChanged().collect(registry::reconcile)
            }
            store.update {
                it.copy(
                    mcpServers = listOf(
                        McpServerConfig.StreamableHTTPServer(
                            id = id,
                            commonOptions = McpCommonOptions(name = "srv", enable = true),
                            url = SERVER,
                        )
                    )
                )
            }
            awaitStatus { it == McpStatus.NeedsAuthorization }
            connectedTokens.clear()
        }

        suspend fun awaitStatus(predicate: (McpStatus?) -> Boolean) =
            withTimeout(10_000) { statusStore.status.first { predicate(it[id]) } }

        /** Returns once the browser would have opened, i.e. after the token-less draft was saved. */
        suspend fun authorizeUntilBrowser(): String {
            coordinator.startAuthorization(config(), FakeAppContext())
            return withTimeoutOrNull(20_000) { authorizationUrls.receive() }
                ?: error("the browser never opened; status=${status()}")
        }

        suspend fun approve(authorizationUrl: String) = withContext(Dispatchers.IO) {
            val url = authorizationUrl.toHttpUrl()
            val callback = url.queryParameter("redirect_uri")!!.toHttpUrl().newBuilder()
                .addQueryParameter("state", url.queryParameter("state"))
                .addQueryParameter("code", "code-1")
                .build()
            OkHttpClient().newCall(Request.Builder().url(callback).build()).execute().close()
        }

        private fun respond(request: Request): Response {
            val body = when (request.url.toString()) {
                "https://mcp.example.com/.well-known/oauth-protected-resource/mcp" ->
                    """{"resource":"$SERVER","authorization_servers":["$ISSUER"]}"""
                "$ISSUER/.well-known/oauth-authorization-server" ->
                    """{"issuer":"$ISSUER","authorization_endpoint":"$ISSUER/authorize",
                        "token_endpoint":"$ISSUER/token","registration_endpoint":"$ISSUER/register",
                        "code_challenge_methods_supported":["S256"]}"""
                "$ISSUER/register" -> """{"client_id":"client-1"}"""
                "$ISSUER/token" -> """{"access_token":"token-1","token_type":"Bearer","expires_in":3600}"""
                else -> null
            }
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (body == null) 404 else 200).message("m")
                .body(body.orEmpty().toResponseBody("application/json".toMediaType())).build()
        }
    }

    private fun withWorld(block: suspend World.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            World(scope).apply { start() }.block()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `the draft never connects and the final token connects once`() = withWorld {
        val url = authorizeUntilBrowser()
        assertTrue(config().commonOptions.oauth!!.enabled)
        // Everything that normally opens or refreshes a connection while the browser is open.
        registry.reconcile(store.settingsFlow.value.mcpServers)
        registry.addClient(config())
        registry.forceResync(id)
        registry.syncAll()
        delay(200)
        assertEquals(McpStatus.Authorizing, status())
        assertEquals(emptyList<String?>(), connectedTokens)

        approve(url)
        awaitStatus { it == McpStatus.Connected }
        delay(300)
        assertEquals(listOf<String?>("token-1"), connectedTokens)
        assertEquals(McpStatus.Connected, status())
    }

    @Test
    fun `cancelling leaves no late status and an immediate retry succeeds`() = withWorld {
        val abandoned = authorizeUntilBrowser()
        coordinator.cancelAuthorization(id)
        assertEquals(McpStatus.NeedsAuthorization, status())
        val url = authorizeUntilBrowser()
        approve(abandoned)
        assertEquals("the abandoned flow must not finish the new one", McpStatus.Authorizing, status())
        assertEquals(emptyList<String?>(), connectedTokens)

        approve(url)
        awaitStatus { it == McpStatus.Connected }
        assertEquals(listOf<String?>("token-1"), connectedTokens)
    }

    @Test
    fun `disabling or deleting the server ends the flow without a status`() {
        for (delete in listOf(false, true)) withWorld {
            authorizeUntilBrowser()
            store.update { old ->
                old.copy(
                    mcpServers = if (delete) emptyList() else old.mcpServers.map {
                        it.clone(commonOptions = it.commonOptions.copy(enable = false))
                    }
                )
            }
            awaitStatus { it == null }
            delay(200)
            assertNull(status())
            assertEquals(false, coordinator.isAuthorizing(id))
            assertEquals(emptyList<String?>(), connectedTokens)
        }
    }

    private companion object {
        const val SERVER = "https://mcp.example.com/mcp"
        const val ISSUER = "https://auth.example.com"
    }
}
