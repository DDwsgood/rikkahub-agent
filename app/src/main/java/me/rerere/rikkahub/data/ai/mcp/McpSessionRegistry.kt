package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuard
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.ManagedWorkspaceProcess
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L
private val MCP_CONNECT_TIMEOUT = 30.seconds
private val MCP_TOOLS_SYNC_TIMEOUT = 60.seconds
private val MCP_LIST_TOOLS_TIMEOUT = 15.seconds

/** tools/list 分页安全上限: 防止恶意/异常 server 返回无限 nextCursor 死循环 */
private const val MAX_TOOL_LIST_PAGES = 10

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    /** True once a connection attempt has been published as connected (including test simulator). */
    @Volatile
    var connected: Boolean = false

    /** Identity of the currently published connection (real SDK Client or simulator token). */
    @Volatile
    var connectionIdentity: Any? = null

    /**
     * Identity whose transport already delivered onClose/onError, set synchronously from the
     * transport callback so even a racing addClient()/reconcile() cannot take the fast path
     * and reuse a dead connection before requestReconnect acquires [lifecycleMutex].
     */
    @Volatile
    var invalidatedIdentity: Any? = null

    /** stdio 传输对应的托管进程; 传输关闭时由会话负责回收。 */
    @Volatile
    var managedProcess: ManagedWorkspaceProcess? = null

    /** Test hook standing in for tools/list on a simulated connection without an SDK client. */
    @Volatile
    var simulatedToolSync: (suspend (McpServerConfig) -> McpServerConfig)? = null

    val lifecycleMutex = Mutex()
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0
}

private sealed interface ConnectResult {
    data object Success : ConnectResult
    data object Stale : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult

    /** workspace 未 READY, 本次不连接; 不触发重连退避, 等下一次 sync/reconcile 再试。 */
    data object WaitingForWorkspace : ConnectResult
}

internal class McpClientUnavailableException(message: String) : IllegalStateException(message)

/**
 * Result of a simulated connection. [client]/[transport] are optional test hooks so unit tests
 * can exercise the production transport-close/reconnect path through [McpSessionRegistry].
 */
internal data class McpSimulatedConnection(
    val syncedConfig: McpServerConfig,
    val client: Client? = null,
    val transport: AbstractTransport? = null,
    /** Opaque identity for simulator-only liveness checks; avoids constructing SDK Client in JVM tests. */
    val clientIdentity: Any? = null,
    /** Replaces tools/list when an established simulated connection is refreshed. */
    val syncTools: (suspend (McpServerConfig) -> McpServerConfig)? = null,
)

/** Test seam replacing transport creation + tools/list sync in [McpSessionRegistry]. */
internal fun interface McpConnectSimulator {
    suspend fun connect(
        config: McpServerConfig,
        headless: Boolean,
        onSyncedConfig: suspend (McpServerConfig) -> Unit,
    ): McpSimulatedConnection
}

internal class McpStatusStore {
    private val _status = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
    val status: StateFlow<Map<Uuid, McpStatus>> = _status.asStateFlow()

    fun get(configId: Uuid): Flow<McpStatus> =
        status.map { it[configId] ?: McpStatus.Idle }.distinctUntilChanged()

    fun update(configId: Uuid, status: McpStatus) {
        _status.update { current -> current + (configId to status) }
    }

    fun remove(configId: Uuid) {
        _status.update { current -> current - configId }
    }
}

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]，该 Session 的连接、同步、关闭和重连通过同一把 Mutex 串行执行。
 * Client 只有在 connect 与首次工具同步都成功后才对外可见。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: CoroutineScope,
    private val httpClientProvider: (headless: Boolean) -> HttpClient,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
    private val workspaceRepository: WorkspaceRepository,
    private val connectSimulator: McpConnectSimulator? = null,
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()
    private val headlessContexts = McpHeadlessContextTracker()

    /**
     * Record the interaction context for the next connection/reconcile of [serverId].
     * MCP control tools call this BEFORE persisting a config mutation so the settings-flow
     * collector cannot connect a headless mutation with the interactive client.
     */
    fun markNextConnectionHeadless(serverId: Uuid, headless: Boolean) {
        headlessContexts.markPending(serverId, headless)
    }

    fun getClient(configId: Uuid): Client? = sessions[configId]?.client

    /**
     * 当前真正已连接 (有 client 且状态为 Connected) 的 server id 集合。
     * 运行时工具表 (McpManager.getAllAvailableTools) 只暴露这些 server 的工具 ——
     * 断线 / Waiting / workspace 重装期间持久化配置里的旧工具仍在, 但不能注入模型。
     */
    fun getConnectedServerIds(): Set<Uuid> {
        val connected = statusStore.status.value
        return sessions.entries
            .asSequence()
            .filter { (id, session) -> session.connected && connected[id] == McpStatus.Connected }
            .mapTo(mutableSetOf()) { it.key }
    }

    internal fun isSessionConnected(configId: Uuid): Boolean {
        val session = sessions[configId] ?: return false
        return session.connected && statusStore.status.value[configId] == McpStatus.Connected
    }

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    suspend fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            val detached = sessions.remove(configId) ?: return@forEach
            oauthCoordinator.forget(configId)
            // Keep a pending intent for this id: a concurrent re-enable may have marked it
            // before the old disabled settings emission was reconciled.
            headlessContexts.clearActive(configId)
            statusStore.remove(configId)
            appScope.launch { closeSession(detached) }
        }
        headlessContexts.retainOnly(activeConfigs.keys)

        activeConfigs.values.forEach { newConfig ->
            val existing = sessions[newConfig.id]
            if (oauthCoordinator.isAuthorizing(newConfig.id)) {
                val known = existing?.lifecycleMutex?.withLock { existing.config }
                if (known == null || known.withoutOAuth().connectionKey() == newConfig.withoutOAuth().connectionKey()) {
                    // The flow saves drafts without a token; it connects by itself at the end.
                    return@forEach
                }
                // The user pointed the server elsewhere, so the running flow is for the old one.
                oauthCoordinator.forget(newConfig.id)
            }
            if (existing == null) {
                val headless = headlessContexts.consumePending(newConfig.id) ?: false
                val session = McpSession(newConfig)
                if (sessions.putIfAbsent(newConfig.id, session) == null) {
                    appScope.launch { addClient(newConfig, headless = headless) }
                }
                return@forEach
            }

            val pendingHeadless = headlessContexts.consumePending(newConfig.id)
            var mustReconnect = false
            // Read the connection state under the same lifecycleMutex connectSession/syncSession
            // use. Computing the decision before waiting on the lock could read a stale
            // session.config (already replaced by an in-flight syncTools) and skip the
            // reconnect needed to recover a session left Connecting without a client.
            // Not nested: reconcile runs on the settings-collector coroutine and never holds
            // this lock itself; any reconnect it triggers happens afterwards via
            // appScope.launch, outside this block, so it cannot deadlock.
            existing.lifecycleMutex.withLock {
                val currentStatus = statusStore.status.value[newConfig.id]
                mustReconnect = !hasSameConnectionParameters(existing.config, newConfig) ||
                    (existing.client == null && currentStatus == McpStatus.Connecting)
                existing.config = newConfig
            }
            if (mustReconnect || pendingHeadless != null) {
                val effectiveHeadless = pendingHeadless ?: headlessContexts.headlessFor(newConfig.id)
                appScope.launch { addClient(newConfig, headless = effectiveHeadless) }
            }
        }
    }

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        headless: Boolean = false,
    ): CallToolResult {
        val session = sessions[serverId]
            ?: throw McpClientUnavailableException("No MCP session for server $serverId")
        if (headless) {
            validateHeadlessCall(session.config)
        }
        val freshConfig = oauthCoordinator.ensureFreshToken(session.config)
        if (headless) {
            validateHeadlessCall(freshConfig)
        }
        if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
            // Written under the same lifecycleMutex connectSession/syncSession use to
            // read-modify-write session.config, so this refresh can't land in the middle
            // of their critical section and get lost. Not nested: the lock is released
            // before addClient() runs, and addClient()/connectSession() acquire it fresh
            // (this call site is not itself inside a withLock), so this cannot deadlock.
            session.lifecycleMutex.withLock { session.config = freshConfig }
            addClient(freshConfig, headless = if (headless) true else headlessContexts.headlessFor(freshConfig.id))
        } else if (
            requiresHeadlessReconnect(
                connectedHeadless = headlessContexts.headlessFor(freshConfig.id),
                callHeadless = headless,
            )
        ) {
            // An interactive connection was created with the loopback-allowing client. A
            // headless call must never reuse it; reconnect with the headless-guarded client
            // after the URL-level headless check passed above (loopback/private literals were
            // rejected before touching the healthy interactive session).
            session.lifecycleMutex.withLock { session.config = freshConfig }
            addClient(freshConfig, headless = true)
        }

        val sdkClient = session.client
            ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
        if (session.connectionIdentity != null && session.invalidatedIdentity === session.connectionIdentity) {
            throw McpClientUnavailableException("MCP client $serverId is reconnecting")
        }
        if (headless && !headlessContexts.headlessFor(serverId)) {
            throw McpClientUnavailableException(
                "MCP client $serverId is not connected in a headless-safe context",
            )
        }
        val config = session.connectedConfig ?: session.config
        runCatching { Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})") }
        return try {
            sdkClient.callTool(
                request = CallToolRequest(
                    params = CallToolRequestParams(name = toolName, arguments = args),
                ),
                options = RequestOptions(timeout = 120.seconds),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (oauthCoordinator.needsAuthorization(config, e)) {
                oauthCoordinator.reportStatus(config.id, McpStatus.NeedsAuthorization)
            }
            throw e
        }
    }

    suspend fun addClient(configInput: McpServerConfig, headless: Boolean = false) {
        // SettingsStore 是配置真源。旧任务排队后可能晚于新配置执行，不能再写回旧快照。
        val desiredConfig = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
        if (desiredConfig == null) {
            removeClient(configInput)
            return
        }
        if (!desiredConfig.commonOptions.enable || desiredConfig.commonOptions.name.isBlank()) {
            removeClient(desiredConfig)
            return
        }

        val session = sessions.computeIfAbsent(desiredConfig.id) { McpSession(desiredConfig) }
        // Guarded with the same lifecycleMutex connectSession's read-modify-write of
        // session.config uses, so this fast-path config adoption can't race with (and lose
        // to, or clobber) an in-flight connectSession/syncSession for the same session. Not
        // nested: the lock is released before connectSession(...) below, which acquires it
        // fresh (this call site is not itself inside a withLock), so this cannot deadlock.
        // The write still happens before connectSession runs, so its "no reconnect needed"
        // fast path (which never re-reads requestedConfig) still adopts this config.
        session.lifecycleMutex.withLock { session.config = desiredConfig }
        connectSession(
            session = session,
            requestedConfig = desiredConfig,
            cancelPendingReconnect = true,
            forceReconnect = false,
            headless = headless,
        )
    }

    suspend fun removeClient(config: McpServerConfig) {
        val session = sessions.remove(config.id)
        oauthCoordinator.forget(config.id)
        headlessContexts.clear(config.id)
        if (session != null) closeSession(session)
        statusStore.remove(config.id)
    }

    suspend fun syncAll() {
        sessions.values.toList().forEach { session -> syncSession(session) }
    }

    /**
     * 强制对指定 server 做一次完整的断开重连 (mcp_test / 手动 resync 工具用):
     * 复用 connectSession 的 forceReconnect 路径, 并重置退避计数。
     */
    suspend fun forceResync(serverId: Uuid, headless: Boolean = false) {
        val config = settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId } ?: return
        if (!config.commonOptions.enable || config.commonOptions.name.isBlank()) {
            removeClient(config)
            return
        }
        val session = sessions.computeIfAbsent(serverId) { McpSession(config) }
        session.lifecycleMutex.withLock { session.config = config }
        connectSession(
            session = session,
            requestedConfig = config,
            cancelPendingReconnect = true,
            forceReconnect = true,
            headless = headless,
        )
    }

    private suspend fun connectSession(
        session: McpSession,
        requestedConfig: McpServerConfig,
        cancelPendingReconnect: Boolean,
        forceReconnect: Boolean,
        headless: Boolean,
    ): ConnectResult = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            if (sessions[requestedConfig.id] !== session) return@withLock ConnectResult.Stale
            if (oauthCoordinator.isAuthorizing(requestedConfig.id)) return@withLock ConnectResult.Stale
            if (!hasSameConnectionParameters(session.config, requestedConfig)) {
                return@withLock ConnectResult.Stale
            }

            // Resolve the pending interaction context inside the lifecycle lock, at the last
            // possible moment: a reconcile of the older settings snapshot must not be able to
            // steal the pending intent before this connection consumes it.
            val effectiveHeadless = headlessContexts.consumePending(requestedConfig.id) ?: headless
            if (cancelPendingReconnect) {
                session.reconnectJob?.cancel()
                session.reconnectJob = null
                session.reconnectAttempt = 0
            }

            val config = oauthCoordinator.ensureFreshToken(session.config)
            session.config = config
            val liveIdentity = session.connectionIdentity
            if (!forceReconnect &&
                session.connected &&
                liveIdentity != null &&
                session.invalidatedIdentity !== liveIdentity &&
                headlessContexts.headlessFor(config.id) == effectiveHeadless &&
                statusStore.status.value[config.id] == McpStatus.Connected &&
                hasSameConnectionParameters(session.connectedConfig, config)
            ) {
                return@withLock ConnectResult.Success
            }

            // stdio 依赖的 workspace 未就绪: 不启动进程, 关闭已有连接, 标记 WaitingForWorkspace。
            // 下次 reconcile / syncAll / mcp_test 时 workspace 若已 READY 会自动连接。
            if (config is McpServerConfig.StdioTransportServer &&
                !workspaceRepository.isStdioWorkspaceReady(config.workspaceId)
            ) {
                val idleClient = session.client
                session.client = null
                session.connectionIdentity = null
                session.connected = false
                session.connectedConfig = null
                session.invalidatedIdentity = null
                idleClient?.let { closeClient(it, config.commonOptions.name) }
                closeManagedProcess(session)
                if (sessions[config.id] === session) {
                    oauthCoordinator.reportStatus(config.id, McpStatus.WaitingForWorkspace)
                }
                return@withLock ConnectResult.WaitingForWorkspace
            }

            oauthCoordinator.reportStatus(config.id, McpStatus.Connecting)
            headlessContexts.setActive(config.id, effectiveHeadless)
            val oldClient = session.client
            session.client = null
            session.connectionIdentity = null
            session.connected = false
            session.connectedConfig = null
            session.invalidatedIdentity = null
            oldClient?.let { closeClient(it, config.commonOptions.name) }
            // 兜底: 即使旧 transport 的 onClose 没有触发, 也要回收旧的 stdio 进程
            closeManagedProcess(session)

            val simulator = connectSimulator
            val sdkClient: Client? = if (simulator == null) createSdkClient(config) else null
            var connectedClient: Client? = null
            var connectedIdentity: Any? = null
            try {
                val syncedConfig = if (simulator != null) {
                    val simulated = withTimeoutOrNull(MCP_TOOLS_SYNC_TIMEOUT) {
                        simulator.connect(config, effectiveHeadless) { synced ->
                            session.config = synced
                        }
                    } ?: throw IllegalStateException("MCP tools/list timed out")
                    connectedClient = simulated.client
                    session.simulatedToolSync = simulated.syncTools
                    val identity = simulated.clientIdentity ?: simulated.client
                    connectedIdentity = identity
                    if (identity != null && simulated.transport != null) {
                        installTransportCallbacks(config, identity, simulated.transport, session)
                    }
                    simulated.syncedConfig
                } else {
                    val realClient = sdkClient!!
                    connectedIdentity = realClient
                    val transport = createTransport(config, session, effectiveHeadless)
                    installTransportCallbacks(config, realClient, transport, session)

                    val connected = withTimeoutOrNull(MCP_CONNECT_TIMEOUT) {
                        realClient.connect(transport)
                    }
                    if (connected == null) {
                        throw IllegalStateException("MCP connect timed out")
                    }
                    val synced = withTimeoutOrNull(MCP_TOOLS_SYNC_TIMEOUT) {
                        syncTools(session, realClient, config)
                    } ?: throw IllegalStateException("MCP tools/list timed out")
                    connectedClient = realClient
                    synced
                }
                if (sessions[config.id] !== session) {
                    connectedClient?.let { closeClient(it, config.commonOptions.name) }
                    closeManagedProcess(session)
                    return@withLock ConnectResult.Stale
                }
                if (!hasSameConnectionParameters(config, syncedConfig)) {
                    // The stored config was edited while connecting / syncing tools. Close the
                    // stale attempt and reconnect with the latest config after releasing this
                    // mutex instead of leaving the session stuck in Connecting with no client.
                    session.config = syncedConfig
                    session.connected = false
                    connectedClient?.let { closeClient(it, config.commonOptions.name) }
                    closeManagedProcess(session)
                    oauthCoordinator.reportStatus(config.id, McpStatus.Idle)
                    appScope.launch {
                        // addClient re-reads settingsFlow as the source of truth; wait briefly for
                        // the Settings StateFlow to expose the edited config so the retry does
                        // not immediately reconnect the stale config snapshot.
                        val settled = withTimeoutOrNull(2_000L) {
                            settingsStore.settingsFlow.first { s ->
                                s.mcpServers.any { server ->
                                    server.id == syncedConfig.id &&
                                        hasSameConnectionParameters(server, syncedConfig)
                                }
                            }
                        } ?: settingsStore.settingsFlow.value
                        val desired = settled.mcpServers.firstOrNull { it.id == syncedConfig.id }
                            ?: syncedConfig
                        val pendingHeadless = headlessContexts.consumePending(syncedConfig.id)
                        addClient(desired, headless = pendingHeadless ?: effectiveHeadless)
                    }
                    return@withLock ConnectResult.Stale
                }

                session.config = syncedConfig
                session.connectedConfig = syncedConfig
                session.client = connectedClient
                session.connectionIdentity = connectedIdentity
                session.connected = true
                session.invalidatedIdentity = null
                session.reconnectAttempt = 0
                oauthCoordinator.reportStatus(config.id, McpStatus.Connected)
                runCatching { Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})") }
                ConnectResult.Success
            } catch (e: CancellationException) {
                session.connected = false
                (connectedClient ?: sdkClient)?.let { closeClient(it, config.commonOptions.name) }
                closeManagedProcess(session)
                if (sessions[config.id] === session) {
                    oauthCoordinator.reportStatus(config.id, McpStatus.Error("连接已取消"))
                }
                throw e
            } catch (e: Exception) {
                session.connected = false
                (connectedClient ?: sdkClient)?.let { closeClient(it, config.commonOptions.name) }
                closeManagedProcess(session)
                if (sessions[config.id] !== session) return@withLock ConnectResult.Stale
                runCatching { Log.e(TAG, "Failed to connect MCP server ${config.id}", e) }
                if (oauthCoordinator.needsAuthorization(config, e)) {
                    oauthCoordinator.reportStatus(config.id, McpStatus.NeedsAuthorization)
                    ConnectResult.NeedsAuthorization
                } else {
                    oauthCoordinator.reportStatus(config.id, McpStatus.Error.from(e))
                    ConnectResult.Failed
                }
            }
        }
    }

    private suspend fun syncSession(session: McpSession) {
        val serverId = session.config.id
        if (oauthCoordinator.isAuthorizing(serverId)) return
        if (session.client == null && session.simulatedToolSync == null) {
            if (!session.connected) {
                addClient(session.config, headless = headlessContexts.headlessFor(serverId))
            }
            return
        }

        var reconnectConfig: McpServerConfig? = null
        withContext(Dispatchers.IO) {
            session.lifecycleMutex.withLock {
                val config = session.config
                val sdkClient = session.client
                val simulatedSync = session.simulatedToolSync
                if (sessions[config.id] !== session || (sdkClient == null && simulatedSync == null)) return@withLock
                val identity = session.connectionIdentity
                val connectedConfig = session.connectedConfig ?: return@withLock
                // A result only describes this connection. Once it is lost or the session was
                // replaced, requestReconnect or the new session owns the status.
                fun isCurrent() = sessions[config.id] === session &&
                    session.connectionIdentity === identity &&
                    (identity == null || session.invalidatedIdentity !== identity)
                val previousStatus = statusStore.status.value[config.id]
                oauthCoordinator.reportStatus(config.id, McpStatus.Connecting)
                try {
                    val syncedConfig = simulatedSync?.invoke(config) ?: syncTools(session, sdkClient!!, config)
                    if (!isCurrent()) return@withLock
                    session.config = syncedConfig
                    if (hasSameConnectionParameters(connectedConfig, syncedConfig)) {
                        session.connectedConfig = syncedConfig
                        oauthCoordinator.reportStatus(config.id, McpStatus.Connected)
                    } else {
                        reconnectConfig = syncedConfig
                    }
                } catch (e: CancellationException) {
                    if (sessions[config.id] === session &&
                        statusStore.status.value[config.id] == McpStatus.Connecting
                    ) {
                        oauthCoordinator.reportStatus(
                            config.id,
                            previousStatus?.takeUnless { it == McpStatus.Connecting }
                                ?: McpStatus.Error("同步已取消"),
                        )
                    }
                    throw e
                } catch (e: Exception) {
                    val needsAuthorization = oauthCoordinator.needsAuthorization(config, e)
                    if (sessions[config.id] !== session) return@withLock
                    if (needsAuthorization) {
                        oauthCoordinator.reportStatus(config.id, McpStatus.NeedsAuthorization)
                    } else if (isCurrent()) {
                        oauthCoordinator.reportStatus(config.id, McpStatus.Error.from(e))
                    }
                }
            }
        }
        reconnectConfig?.let { addClient(it, headless = headlessContexts.headlessFor(it.id)) }
    }

    private suspend fun syncTools(
        session: McpSession,
        sdkClient: Client,
        connectionConfig: McpServerConfig,
    ): McpServerConfig {
        val serverTools = listAllTools(sdkClient)
        runCatching { Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}") }
        var updatedConfig = connectionConfig
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { storedConfig ->
                    if (storedConfig.id != connectionConfig.id) return@map storedConfig
                    if (!hasSameConnectionParameters(storedConfig, connectionConfig)) {
                        // Endpoint changed while tools/list was in flight: do not merge the
                        // old server's tool list into the new configuration.
                        updatedConfig = storedConfig
                        return@map storedConfig
                    }
                    val tools = mergeTools(storedConfig.commonOptions.tools, serverTools)
                    storedConfig.clone(commonOptions = storedConfig.commonOptions.copy(tools = tools))
                        .also { updatedConfig = it }
                }
            )
        }
        if (hasSameConnectionParameters(updatedConfig, connectionConfig)) {
            session.config = updatedConfig
        }
        return updatedConfig
    }

    /**
     * 拉取 server 的全部工具, 自动翻页 (ListToolsResult.nextCursor)。
     * 翻页循环是防环的: 重复 cursor 立即失败, 超过 MAX_TOOL_LIST_PAGES 页仍有 nextCursor
     * 时明确抛错 (由调用方转成 Error 状态) 而不是静默截断, 防止模型拿到不完整工具表。
     */
    private suspend fun listAllTools(sdkClient: Client): List<Tool> =
        paginateTools { cursor ->
            val request = if (cursor == null) {
                ListToolsRequest()
            } else {
                ListToolsRequest(PaginatedRequestParams(cursor = cursor))
            }
            val page = sdkClient.listTools(
                request = request,
                options = RequestOptions(timeout = MCP_LIST_TOOLS_TIMEOUT),
            )
            ToolListPage(tools = page.tools, nextCursor = page.nextCursor)
        }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        identity: Any,
        transport: AbstractTransport,
        session: McpSession,
    ) {
        // stdio 进程的生命周期挂在 transport 的 onClose 上: 无论传输是主动关闭
        // (closeClient/closeSession) 还是进程自然退出导致 EOF, 都在这里回收进程。
        // 这里捕获"本 transport 安装时挂到 session 上的那个进程", 并只在 session 当前
        // 仍持有同一进程时才回收 —— 旧传输延迟触发的 onClose 绝不能误杀重连后的新进程
        // (重连临界区 session.client 为 null, 不能用作唯一判断依据)。
        val installedProcess = session.managedProcess
        transport.onClose {
            if (session.managedProcess === installedProcess) {
                session.managedProcess = null
                installedProcess?.close()
            }
            runCatching { Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})") }
            if (session.connectionIdentity === identity) session.invalidatedIdentity = identity
            requestReconnect(config.id, identity)
        }
        transport.onError { error ->
            runCatching { Log.e(TAG, "Transport error for ${config.id}: ${error.message}") }
            if (!isSseStreamGiveUpError(error)) {
                if (session.connectionIdentity === identity) session.invalidatedIdentity = identity
                requestReconnect(config.id, identity)
            }
        }
    }

    /** 无条件关闭并清空 session 的托管进程 (会话拆除 / 重连前清理用)。 */
    private fun closeManagedProcess(session: McpSession) {
        val process = session.managedProcess ?: return
        session.managedProcess = null
        process.close()
    }

    /** 合并重复的 onError/onClose 通知，并保证每个 Session 最多只有一个重连任务。 */
    private fun requestReconnect(
        configId: Uuid,
        sourceIdentity: Any?,
        retryAfterFailure: Boolean = false,
    ) {
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session) return@withLock
                if (sourceIdentity != null && session.connectionIdentity !== sourceIdentity) return@withLock
                // The status cannot tell whether a working connection was lost: a refresh sets
                // Connecting, and its failed call Error, while the transport is going down.
                val lostConnection = session.connected &&
                    statusStore.status.value[configId] != McpStatus.NeedsAuthorization &&
                    !oauthCoordinator.isAuthorizing(configId)
                if (!retryAfterFailure && !lostConnection) {
                    // Clear the dead reference so the fast path can never reuse it. Without
                    // authorization a reconnect would only be rejected again.
                    if (sourceIdentity != null && session.connectionIdentity === sourceIdentity) {
                        val dead = session.client
                        session.client = null
                        session.connectionIdentity = null
                        session.connected = false
                        session.connectedConfig = null
                        session.invalidatedIdentity = null
                        dead?.let { closeClient(it, session.config.commonOptions.name) }
                        closeManagedProcess(session)
                    }
                    return@withLock
                }
                if (sourceIdentity != null && session.connectionIdentity === sourceIdentity) {
                    // Invalidate the dead connection under the lifecycle lock before scheduling
                    // any reconnect; a later addClient()/reconcile must see disconnected/no-client
                    // instead of taking the fast path with the closed transport.
                    val dead = session.client
                    session.client = null
                    session.connectionIdentity = null
                    session.connected = false
                    session.connectedConfig = null
                    session.invalidatedIdentity = null
                    dead?.let { closeClient(it, session.config.commonOptions.name) }
                    closeManagedProcess(session)
                }
                if (session.reconnectJob?.isActive == true) {
                    if (retryAfterFailure) return@withLock
                    // A reconnect job may still be finishing after publishing a client that
                    // immediately died; cancel it and schedule a fresh attempt below.
                    session.reconnectJob?.cancel()
                    session.reconnectJob = null
                }

                val attempt = session.reconnectAttempt + 1
                if (attempt > MAX_RECONNECT_ATTEMPTS) {
                    val failedClient = session.client
                    session.client = null
                    session.connectionIdentity = null
                    session.connected = false
                    session.connectedConfig = null
                    session.invalidatedIdentity = null
                    failedClient?.let { closeClient(it, session.config.commonOptions.name) }
                    closeManagedProcess(session)
                    oauthCoordinator.reportStatus(configId, McpStatus.Error("连接断开，已达最大重连次数"))
                    return@withLock
                }

                session.reconnectAttempt = attempt
                oauthCoordinator.reportStatus(configId, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
                session.reconnectJob = appScope.launch {
                    reconnectAfterDelay(session, calculateBackoffDelay(attempt))
                }
            }
        }
    }

    private suspend fun reconnectAfterDelay(session: McpSession, delayMs: Long) {
        val runningJob = currentCoroutineContext().job
        var retry = false
        try {
            delay(delayMs)
            val latestConfig = settingsStore.settingsFlow.value.mcpServers.find {
                it.id == session.config.id &&
                    it.commonOptions.enable &&
                    it.commonOptions.name.isNotBlank()
            } ?: return
            var reconnectHeadless = false
            val shouldReconnect = session.lifecycleMutex.withLock {
                if (session.reconnectJob !== runningJob) return@withLock false
                session.config = latestConfig
                reconnectHeadless = headlessContexts.headlessFor(latestConfig.id)
                val client = session.client
                val connected = session.connectedConfig
                val liveIdentity = session.connectionIdentity
                val healthy = session.connected && liveIdentity != null &&
                    session.invalidatedIdentity !== liveIdentity &&
                    connected != null &&
                    hasSameConnectionParameters(connected, latestConfig) &&
                    statusStore.status.value[latestConfig.id] == McpStatus.Connected
                if (healthy) {
                    session.reconnectAttempt = 0
                    false
                } else {
                    true
                }
            }
            if (!shouldReconnect) return
            retry = connectSession(
                session = session,
                requestedConfig = latestConfig,
                cancelPendingReconnect = false,
                forceReconnect = true,
                headless = reconnectHeadless,
            ) == ConnectResult.Failed
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                session.lifecycleMutex.withLock {
                    if (session.reconnectJob === runningJob) session.reconnectJob = null
                }
            }
        }

        if (retry) requestReconnect(session.config.id, sourceIdentity = null, retryAfterFailure = true)
    }

    private suspend fun closeSession(session: McpSession) = withContext(Dispatchers.IO) {
        session.lifecycleMutex.withLock {
            session.reconnectJob?.cancel()
            session.reconnectJob = null
            session.reconnectAttempt = 0
            val sdkClient = session.client
            session.client = null
            session.connectionIdentity = null
            session.connected = false
            session.connectedConfig = null
            session.invalidatedIdentity = null
            sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
            closeManagedProcess(session)
        }
    }

    private suspend fun closeClient(client: Client, serverName: String) {
        runCatching { client.close() }
            .onFailure { runCatching { Log.w(TAG, "Failed to close MCP client $serverName", it) } }
    }

    private fun createSdkClient(config: McpServerConfig): Client = Client(
        clientInfo = Implementation(name = config.commonOptions.name, version = "1.0")
    )

    /** 检查 stdio 配置依赖的 workspace 是否已就绪 (存在且 shellStatus == READY)。 */
    private suspend fun isStdioWorkspaceReady(workspaceId: String): Boolean =
        workspaceRepository.isStdioWorkspaceReady(workspaceId)

    private suspend fun createTransport(
        config: McpServerConfig,
        session: McpSession,
        headless: Boolean,
    ): AbstractTransport {
        if (config is McpServerConfig.StdioTransportServer) {
            if (headless) throw SecurityException("stdio_requires_interactive")
            return createStdioTransport(config, session)
        }
        val urlCheck = McpUrlGuard.check(config.serverUrl, headless = headless)
        if (urlCheck is McpUrlGuard.Result.Reject) {
            throw SecurityException("${urlCheck.error}: ${urlCheck.detail}")
        }
        val client = httpClientProvider(headless)
        return when (config) {
            is McpServerConfig.SseTransportServer -> SseClientTransport(
                urlString = config.url,
                client = client,
                requestBuilder = { appendResolvedHeaders(config) },
            )

            is McpServerConfig.StreamableHTTPServer -> StreamableHttpClientTransport(
                url = config.url,
                client = client,
                requestBuilder = { appendResolvedHeaders(config) },
            )

            is McpServerConfig.StdioTransportServer -> error("unreachable")
        }
    }

    /**
     * 在 workspace rootfs 内启动 stdio MCP server 进程并包装为 SDK 传输。
     * 进程挂到 [session.managedProcess], 由传输 onClose 统一回收。
     */
    private suspend fun createStdioTransport(
        config: McpServerConfig.StdioTransportServer,
        session: McpSession,
    ): StdioClientTransport {
        // 纵深防御: 从备份/导入恢复的 settings.json 也可能带恶意 command, 启动前再过一次
        // argv-aware 硬线检查 (逐元素 + shell -c 脚本识别, 防 `/bin/sh -c reboot` 拼接绕过)
        val blocked = HardlineCommandGuard.checkCommandArgv(config.command, config.args)
        if (blocked != null) {
            throw IllegalStateException("stdio command blocked by hardline guard: $blocked")
        }
        // 启动 + 向 session 安装所有权是不可取消的原子交接: 进程一旦在 WorkspaceManager
        // 注册, 即使外层协程在结果交还前被取消, 也必须先挂到 session.managedProcess 让
        // 会话的取消/拆除路径能回收它, 否则调用方拿不到引用而泄漏进程。
        val process = withContext(NonCancellable) {
            workspaceRepository.startManagedMcpProcess(
                workspaceId = config.workspaceId,
                command = config.command,
                args = config.args,
                cwd = config.cwd,
                env = config.env,
            ).also { session.managedProcess = it }
        }
        return StdioClientTransport(
            input = process.inputStream.asSource().buffered(),
            output = process.outputStream.asSink().buffered(),
            error = process.errorStream.asSource().buffered(),
        )
    }

    private fun HttpRequestBuilder.appendResolvedHeaders(config: McpServerConfig) {
        headers.appendAll(StringValues.build {
            config.resolvedHeaders().forEach { (name, value) -> append(name, value) }
        })
    }

    private fun calculateBackoffDelay(attempt: Int): Long {
        val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
        return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

/** 只包含会影响实际连接的字段；工具开关和 Schema 变化不会触发重连。 */
internal data class McpConnectionKey(
    val transportType: String,
    val serverUrl: String,
    val clientName: String,
    val headers: List<Pair<String, String>>,
    /** stdio 传输专用: argv 变化会触发重连 */
    val stdioArgs: List<String> = emptyList(),
    /** stdio 传输专用: 工作目录变化会触发重连 */
    val stdioCwd: String = "",
    val stdioWorkspaceId: String = "",
    /** stdio 传输专用: 环境变量变化会触发重连 (key 排序后的稳定视图) */
    val stdioEnv: List<Pair<String, String>> = emptyList(),
)

internal fun McpServerConfig.connectionKey(): McpConnectionKey = McpConnectionKey(
    transportType = when (this) {
        is McpServerConfig.SseTransportServer -> "sse"
        is McpServerConfig.StreamableHTTPServer -> "streamable_http"
        is McpServerConfig.StdioTransportServer -> "stdio"
    },
    serverUrl = serverUrl,
    clientName = commonOptions.name,
    headers = resolvedHeaders(),
    stdioArgs = (this as? McpServerConfig.StdioTransportServer)?.args ?: emptyList(),
    stdioWorkspaceId = (this as? McpServerConfig.StdioTransportServer)?.workspaceId.orEmpty(),
    stdioCwd = (this as? McpServerConfig.StdioTransportServer)?.cwd ?: "",
    stdioEnv = (this as? McpServerConfig.StdioTransportServer)
        ?.env
        ?.entries
        ?.sortedBy { it.key }
        ?.map { it.key to it.value }
        ?: emptyList(),
)

private fun McpServerConfig.withoutOAuth(): McpServerConfig =
    clone(commonOptions = commonOptions.copy(oauth = null))

private fun hasSameConnectionParameters(
    left: McpServerConfig?,
    right: McpServerConfig?,
): Boolean = left != null && right != null && left.connectionKey() == right.connectionKey()

/** A headless call may only reuse a connection that was established headless (no loopback). */
internal fun requiresHeadlessReconnect(connectedHeadless: Boolean, callHeadless: Boolean): Boolean =
    callHeadless && !connectedHeadless

private fun validateHeadlessCall(config: McpServerConfig) {
    if (config is McpServerConfig.StdioTransportServer) {
        throw McpClientUnavailableException(
            "stdio_requires_interactive: headless contexts cannot call stdio MCP servers",
        )
    }
    val check = McpUrlGuard.check(config.serverUrl, headless = true)
    if (check is McpUrlGuard.Result.Reject) {
        throw McpClientUnavailableException("${check.error}: ${check.detail}")
    }
}

private fun McpServerConfig.resolvedHeaders(): List<Pair<String, String>> {
    // 设置页“添加请求头”后未填写会留下空名称，OkHttp 会直接抛出 "name is empty"
    val base = commonOptions.headers.filter { it.first.isNotBlank() }
    val oauth = commonOptions.oauth
    val token = oauth?.takeIf { it.enabled && it.matchesServerUrl(serverUrl) }?.accessToken
    val hasAuthorization = base.any { it.first.equals("Authorization", ignoreCase = true) }
    return if (!token.isNullOrBlank() && !hasAuthorization) {
        base + ("Authorization" to "Bearer $token")
    } else {
        base
    }
}

/** tools/list 翻页的一个页面。 */
internal data class ToolListPage(
    val tools: List<Tool>,
    val nextCursor: String?,
)

/**
 * 防环的翻页循环: 维护 seenCursors, 重复 cursor 立即失败; 达到 [MAX_TOOL_LIST_PAGES]
 * 页上限仍有 nextCursor 时抛错 (明确标记而非静默 partial)。抽成纯函数便于单测。
 */
internal suspend fun paginateTools(fetchPage: suspend (cursor: String?) -> ToolListPage): List<Tool> {
    val seenCursors = HashSet<String>()
    var cursor: String? = null
    val tools = mutableListOf<Tool>()
    var pages = 0
    while (true) {
        if (pages >= MAX_TOOL_LIST_PAGES) {
            throw IllegalStateException(
                "MCP server paginated beyond $MAX_TOOL_LIST_PAGES pages; aborting tools/list"
            )
        }
        if (cursor != null && !seenCursors.add(cursor)) {
            throw IllegalStateException(
                "MCP server repeated a pagination cursor (${cursor.take(32)}…); aborting tools/list"
            )
        }
        val page = fetchPage(cursor)
        tools += page.tools
        cursor = page.nextCursor
        pages++
        if (cursor.isNullOrBlank()) break
    }
    return tools
}

internal fun mergeTools(storedTools: List<McpTool>, serverTools: List<Tool>): List<McpTool> {
    val toolsByName = storedTools.associateBy { it.name }
    // 同一 server 返回重复名工具时保留第一个, 丢弃后续重复项, 避免运行时工具表出现同名冲突
    val seenNames = HashSet<String>()
    return serverTools.mapNotNull { serverTool ->
        if (!seenNames.add(serverTool.name)) {
            return@mapNotNull null
        }
        toolsByName[serverTool.name]?.copy(
            description = serverTool.description,
            inputSchema = serverTool.inputSchema.toSchema(),
        ) ?: McpTool(
            name = serverTool.name,
            description = serverTool.description,
            enable = true,
            inputSchema = serverTool.inputSchema.toSchema(),
        )
    }
}
