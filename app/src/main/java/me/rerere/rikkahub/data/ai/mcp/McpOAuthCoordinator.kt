package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.oauth.OAuthLoopbackCallbackSession
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private const val TAG = "McpOAuthCoordinator"
private const val TOKEN_REFRESH_LEEWAY_MS = 60_000L
internal const val MCP_OAUTH_CALLBACK_PORT = 0
internal const val MCP_OAUTH_CALLBACK_PATH = "/oauth/callback"
private val OAUTH_CALLBACK_TIMEOUT = 5.minutes
private const val OAUTH_SETTINGS_VISIBILITY_TIMEOUT_MS = 2_000L

/**
 * 负责 MCP OAuth 的授权、令牌刷新与持久化。
 *
 * 连接生命周期由配置流的消费者管理。授权流程进行期间由该流程独占状态写入：中间配置不触发连接，
 * 普通连接的状态也不会覆盖授权状态；最终令牌持久化后通过 [onAuthorized] 显式发起一次连接。
 */
internal class McpOAuthCoordinator(
    private val settingsStore: SettingsStore,
    private val appScope: CoroutineScope,
    private val oauthClient: OAuthHttpClient,
    private val discoveryClient: McpOAuthDiscoveryClient,
    callbackServer: OAuthLoopbackCallbackServer,
    private val authorizationLauncher: OAuthAuthorizationLauncher,
    private val updateStatus: (Uuid, McpStatus) -> Unit,
    private val statusProvider: (Uuid) -> McpStatus? = { null },
    private val onAuthorized: suspend (Uuid) -> Unit = {},
    /** The default needs an Android foreground service; JVM tests open a plain session. */
    private val openCallbackSession: suspend (Context, String, Int?) -> OAuthLoopbackCallbackSession =
        { context, state, port -> callbackServer.openSession(context, state, port) },
) {
    private class AuthorizationFlow {
        @Volatile
        var job: Job? = null
    }

    /** Ownership checks and the status writes they guard happen together under this lock. */
    private val statusLock = Any()
    private val authorizations = ConcurrentHashMap<Uuid, AuthorizationFlow>()
    private val refreshLocks = ConcurrentHashMap<Uuid, Mutex>()
    private val localStatuses = ConcurrentHashMap<Uuid, McpStatus>()

    private fun writeStatus(configId: Uuid, status: McpStatus) {
        localStatuses[configId] = status
        updateStatus(configId, status)
    }

    fun isAuthorizing(configId: Uuid): Boolean = authorizations.containsKey(configId)

    /** Status of an ordinary connection; dropped while an authorization flow owns the server. */
    fun reportStatus(configId: Uuid, status: McpStatus) = synchronized(statusLock) {
        if (!isAuthorizing(configId)) writeStatus(configId, status)
    }

    /** Ends [flow] with [status]. A cancelled or replaced flow no longer owns the status. */
    private fun finishFlow(configId: Uuid, flow: AuthorizationFlow, status: McpStatus): Boolean =
        synchronized(statusLock) {
            authorizations.remove(configId, flow).also { owned -> if (owned) writeStatus(configId, status) }
        }

    fun startAuthorization(config: McpServerConfig, context: Context) {
        val flow = AuthorizationFlow()
        val replaced = synchronized(statusLock) {
            authorizations.put(config.id, flow).also { writeStatus(config.id, McpStatus.Authorizing) }
        }
        replaced?.job?.cancel()
        val job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                authorize(config, context.applicationContext, flow)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { Log.e(TAG, "OAuth authorization failed for ${config.commonOptions.name}", e) }
                finishFlow(config.id, flow, McpStatus.Error.from(e, fallbackMessage = "OAuth authorization failed"))
                return@launch
            }
            if (finishFlow(config.id, flow, McpStatus.Idle)) onAuthorized(config.id)
        }
        flow.job = job
        job.invokeOnCompletion { authorizations.remove(config.id, flow) }
        // A cancel that arrived before the job was attached found nothing to cancel.
        if (authorizations[config.id] === flow) job.start() else job.cancel()
    }

    fun cancelAuthorization(configId: Uuid) {
        val flow = synchronized(statusLock) {
            val active = authorizations.remove(configId) ?: return
            // Only an in-flight authorization is transitioned to NeedsAuthorization; cancelling a
            // stale/completed job must not overwrite a healthy Connected/Error status.
            if ((statusProvider(configId) ?: localStatuses[configId]) == McpStatus.Authorizing) {
                writeStatus(configId, McpStatus.NeedsAuthorization)
            }
            active
        }
        flow.job?.cancel()
    }

    fun forget(configId: Uuid) {
        synchronized(statusLock) { authorizations.remove(configId) }?.job?.cancel()
        refreshLocks.remove(configId)
        localStatuses.remove(configId)
    }

    suspend fun clearAuthorization(config: McpServerConfig): McpServerConfig {
        persistOAuthState(config.id, null)
        val visible = settingsStore.settingsFlow.value.mcpServers.find { it.id == config.id }
        return visible?.takeIf { it.commonOptions.oauth == null }
            ?: config.clone(commonOptions = config.commonOptions.copy(oauth = null))
    }

    /**
     * 按 serverId 串行刷新。获得锁后重新读取配置，避免并发工具调用重复使用同一个 refresh token。
     */
    suspend fun ensureFreshToken(configInput: McpServerConfig): McpServerConfig {
        // stdio 传输没有 HTTP 端点, 不存在令牌刷新
        if (configInput is McpServerConfig.StdioTransportServer) return configInput
        val lock = refreshLocks.computeIfAbsent(configInput.id) { Mutex() }
        return lock.withLock {
            val config = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
                ?: configInput
            val oauth = config.commonOptions.oauth ?: return@withLock config
            if (!oauth.matchesServerUrl(config.serverUrl)) {
                // Persisted credentials belong to a different endpoint (for example from an
                // older edit path). Never refresh or hand them to the current server URL.
                persistOAuthState(config.id, null)
                reportStatus(config.id, McpStatus.NeedsAuthorization)
                return@withLock config.clone(commonOptions = config.commonOptions.copy(oauth = null))
            }
            if (!oauth.enabled) return@withLock config

            val expired = oauth.expiresAt > 0 &&
                System.currentTimeMillis() >= oauth.expiresAt - TOKEN_REFRESH_LEEWAY_MS
            if (!oauth.accessToken.isNullOrBlank() && !expired) return@withLock config

            if (oauth.refreshToken.isNullOrBlank()) {
                return@withLock invalidateExpiredAuthorization(config, oauth)
            }
            val tokenEndpoint = oauth.tokenEndpoint
                ?: return@withLock invalidateExpiredAuthorization(config, oauth)
            val clientId = oauth.clientId
                ?: return@withLock invalidateExpiredAuthorization(config, oauth)
            return@withLock try {
                McpOAuthDiscoveryClient.requirePublicEndpoint(tokenEndpoint)
                val token = oauthClient.refreshToken(
                    OAuthHttpClient.RefreshTokenRequest(
                        tokenEndpoint = tokenEndpoint,
                        clientId = clientId,
                        clientSecret = oauth.clientSecret,
                        refreshToken = oauth.refreshToken,
                        resources = listOf(McpOAuthDiscoveryClient.canonicalResource(config.serverUrl)),
                        scope = oauth.scope,
                    )
                )
                val updated = oauth.copy(
                    accessToken = token.accessToken,
                    refreshToken = token.refreshToken ?: oauth.refreshToken,
                    expiresAt = computeExpiry(token.expiresIn),
                    scope = token.scope ?: oauth.scope,
                )
                persistOAuthState(config.id, updated)
                config.clone(commonOptions = config.commonOptions.copy(oauth = updated))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                runCatching { Log.w(TAG, "Token refresh failed for ${config.commonOptions.name}: ${e.message}") }
                invalidateExpiredAuthorization(config, oauth)
            }
        }
    }

    private suspend fun invalidateExpiredAuthorization(
        config: McpServerConfig,
        oauth: McpOAuthState,
    ): McpServerConfig {
        // Never hand an expired access token to the transport again. Keep refreshToken so
        // a later retry (after network recovery) can still refresh, but clear the token.
        val invalidated = oauth.copy(accessToken = null, expiresAt = 0L)
        if (invalidated != oauth) {
            persistOAuthState(config.id, invalidated)
        }
        reportStatus(config.id, McpStatus.NeedsAuthorization)
        return config.clone(commonOptions = config.commonOptions.copy(oauth = invalidated))
    }

    suspend fun needsAuthorization(config: McpServerConfig, error: Throwable): Boolean {
        // stdio 传输没有 HTTP/401 语义
        if (config is McpServerConfig.StdioTransportServer) return false
        if (!looksUnauthorized(error)) return false
        if (config.commonOptions.oauth?.enabled == true) return true
        if (config.commonOptions.headers.any { it.first.equals("Authorization", ignoreCase = true) }) {
            return false
        }
        return try {
            discoveryClient.discoverProtectedResource(config.serverUrl)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching { Log.i(TAG, "OAuth probe failed for ${config.commonOptions.name}: ${e.message}") }
            false
        }
    }

    private suspend fun authorize(
        config: McpServerConfig,
        context: Context,
        flow: AuthorizationFlow,
    ) = withContext(Dispatchers.IO) {
        suspend fun persist(oauth: McpOAuthState) = persistOAuthState(config.id, oauth) {
            authorizations[config.id] === flow
        }
        // Re-read the persisted config: the UI snapshot passed to startAuthorization may
        // predate the OAuth state saved by a previous authorization (clientId/redirectUri),
        // and stale snapshots caused unnecessary dynamic client re-registration.
        val latestConfig = settingsStore.settingsFlow.value.mcpServers
            .firstOrNull { it.id == config.id } ?: config
        val serverUrl = latestConfig.serverUrl
        require(serverUrl.isNotBlank()) { "Server URL 为空，无法授权" }

        // Clear any old bearer/refresh tokens before starting a new authorization flow, and
        // discard client registration state when the OAuth resource (server URL) changed.
        val resource = McpOAuthDiscoveryClient.canonicalResource(serverUrl)
        val existingRaw = latestConfig.commonOptions.oauth
        val existing = McpOAuthClientPolicy.sanitizeForNewAuthorization(existingRaw, serverUrl)
        if (existingRaw != null && existing != existingRaw) {
            persist(existing)
        }

        val protectedResource = discoveryClient.discoverProtectedResource(serverUrl)
        val issuer = protectedResource.authorizationServers.firstOrNull()
            ?: error("受保护资源未声明授权服务器")
        val metadata = discoveryClient.discoverAuthorizationServer(issuer)
        val authorizationEndpoint = metadata.authorizationEndpoint
            ?: error("授权服务器缺少 authorization_endpoint")
        val tokenEndpoint = metadata.tokenEndpoint
            ?: error("授权服务器缺少 token_endpoint")
        val scope = existing.scope
            ?: protectedResource.scopesSupported?.joinToString(" ")
            ?: metadata.scopesSupported?.joinToString(" ")

        val pkce = oauthClient.generatePkce()
        val state = oauthClient.generateState()
        val preferredPort = McpOAuthClientPolicy.preferredCallbackPort(existing.redirectUri)
        val callbackSession = openCallbackSession(context, state, preferredPort)
        try {
            val redirectUri = callbackSession.redirectUri
            val registrationEndpoint = metadata.registrationEndpoint
            val canFallbackToExisting = McpOAuthClientPolicy.canReuseExistingClient(
                existing = existing,
                authorizationEndpoint = authorizationEndpoint,
                tokenEndpoint = tokenEndpoint,
                registrationEndpoint = registrationEndpoint,
                issuer = issuer,
            )
            val reuseWithoutRegistration = McpOAuthClientPolicy.shouldReuseClientWithoutRegistration(
                existing = existing,
                authorizationEndpoint = authorizationEndpoint,
                tokenEndpoint = tokenEndpoint,
                registrationEndpoint = registrationEndpoint,
                redirectUri = redirectUri,
                issuer = issuer,
            )
            var clientId: String? = null
            var clientSecret: String? = null
            if (reuseWithoutRegistration) {
                clientId = existing.clientId
                clientSecret = existing.clientSecret
            } else if (registrationEndpoint != null) {
                try {
                    val registration = oauthClient.registerClient(
                        registrationEndpoint = registrationEndpoint,
                        request = OAuthHttpClient.ClientRegistrationRequest(
                            clientName = latestConfig.commonOptions.name.ifBlank { "RikkaHub" },
                            redirectUris = listOf(redirectUri),
                            scope = scope,
                        ),
                    )
                    clientId = registration.clientId
                    clientSecret = registration.clientSecret
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!canFallbackToExisting) throw e
                    // DCR may be disabled/unavailable even if advertised; keep a pre-existing
                    // (for example manually configured) client rather than failing the auth.
                    // Endpoint compatibility was already verified above, so the old secret is
                    // only ever presented to the same token endpoint.
                    runCatching {
                        Log.w(
                            TAG,
                            "Dynamic client registration failed for ${latestConfig.commonOptions.name}; " +
                                "falling back to existing OAuth client",
                        )
                    }
                    clientId = existing.clientId
                    clientSecret = existing.clientSecret
                }
            } else if (canFallbackToExisting) {
                // No DCR endpoint advertised: allow a previously registered/preconfigured
                // clientId to complete a loopback-port-only redirect change per RFC 8252.
                clientId = existing.clientId
                clientSecret = existing.clientSecret
            } else {
                error("授权服务器不支持动态注册，且未预配置 client_id")
            }
            val activeClientId = clientId ?: error("OAuth client_id 为空")
            if (activeClientId.isBlank()) error("OAuth client_id 为空")

            persist(
                existing.copy(
                    enabled = true,
                    clientId = activeClientId,
                    clientSecret = clientSecret,
                    authorizationEndpoint = authorizationEndpoint,
                    tokenEndpoint = tokenEndpoint,
                    registrationEndpoint = registrationEndpoint,
                    issuer = issuer,
                    resource = resource,
                    redirectUri = redirectUri,
                    scope = scope,
                    // An in-flight re-authorization must never keep exposing an old bearer token.
                    accessToken = null,
                    refreshToken = null,
                    expiresAt = 0L,
                )
            )

            val authorizationUrl = oauthClient.buildAuthorizationUrl(
                OAuthHttpClient.AuthorizationRequest(
                    authorizationEndpoint = authorizationEndpoint,
                    clientId = activeClientId,
                    redirectUri = redirectUri,
                    pkce = pkce,
                    state = state,
                    scope = scope,
                    resources = listOf(resource),
                )
            )
            withContext(Dispatchers.Main) {
                authorizationLauncher.launch(context, authorizationUrl)
            }

            val callback = callbackSession.awaitCallback(OAUTH_CALLBACK_TIMEOUT)
                ?: error("OAuth 授权超时")
            callback.error?.let { error(buildAuthorizationError(it, callback.errorDescription)) }
            val code = callback.code ?: error("授权失败: 未返回授权码")

            val token = oauthClient.exchangeAuthorizationCode(
                OAuthHttpClient.AuthorizationCodeTokenRequest(
                    tokenEndpoint = tokenEndpoint,
                    clientId = activeClientId,
                    clientSecret = clientSecret,
                    code = code,
                    codeVerifier = pkce.verifier,
                    redirectUri = redirectUri,
                    resources = listOf(resource),
                )
            )
            persist(
                McpOAuthState(
                    enabled = true,
                    clientId = activeClientId,
                    clientSecret = clientSecret,
                    authorizationEndpoint = authorizationEndpoint,
                    tokenEndpoint = tokenEndpoint,
                    registrationEndpoint = registrationEndpoint,
                    issuer = issuer,
                    resource = resource,
                    redirectUri = redirectUri,
                    scope = token.scope ?: scope,
                    accessToken = token.accessToken,
                    refreshToken = token.refreshToken,
                    expiresAt = computeExpiry(token.expiresIn),
                )
            )
        } finally {
            withContext(NonCancellable) {
                callbackSession.close()
            }
        }
    }

    private fun buildAuthorizationError(error: String, description: String?): String =
        if (description.isNullOrBlank()) "授权失败: $error" else "授权失败: $error ($description)"

    private suspend fun persistOAuthState(
        configId: Uuid,
        oauth: McpOAuthState?,
        isCurrent: () -> Boolean = { true },
    ) {
        settingsStore.update { old ->
            // Checked inside the write: a retry may have replaced this flow while it waited.
            if (!isCurrent()) throw CancellationException("OAuth flow is no longer current")
            old.copy(
                mcpServers = old.mcpServers.map { server ->
                    if (server.id != configId) server
                    else server.clone(commonOptions = server.commonOptions.copy(oauth = oauth))
                }
            )
        }
        // DataStore.update completes before settingsFlow (a separate collector) publishes the
        // new snapshot. Wait for visibility so the very next addClient/connectSession cannot
        // re-read a stale config and reconnect with an old/expired token (or cleared token).
        withTimeoutOrNull(OAUTH_SETTINGS_VISIBILITY_TIMEOUT_MS) {
            settingsStore.settingsFlow.first { settings ->
                settings.mcpServers.none { it.id == configId } ||
                    settings.mcpServers.any { server ->
                        server.id == configId && server.commonOptions.oauth == oauth
                    }
            }
        }
    }

    private fun computeExpiry(expiresIn: Long?): Long =
        if (expiresIn != null && expiresIn > 0) {
            System.currentTimeMillis() + expiresIn * 1000
        } else {
            0L
        }

    private fun looksUnauthorized(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
            .lowercase()
        return message.contains("401") ||
            message.contains("unauthorized") ||
            message.contains("invalid_token") ||
            message.contains("invalid access token") ||
            message.contains("missing or invalid")
    }
}
