package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceShellStatus
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.rikkahub.data.ai.net.withMcpEgressGuard
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

private const val MAX_MCP_IMAGE_BYTES = 16L * 1024 * 1024
private const val MAX_MCP_IMAGE_BASE64_CHARS = ((MAX_MCP_IMAGE_BYTES + 2) / 3) * 4
private const val MAX_MCP_TEXT_CHARS = 1_000_000
private const val MCP_TEXT_TRUNCATION_SUFFIX = "\n…[truncated]"

/**
 * MCP 子系统的公共入口。
 *
 * 这里仅协调配置、OAuth、连接注册表与 UI 内容转换；单个服务器的连接状态机由
 * [McpSessionRegistry] 管理，OAuth 协议细节由 [McpOAuthCoordinator] 管理。
 */
class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
    private val workspaceRepository: WorkspaceRepository,
    appEventBus: AppEventBus,
) {
    private val baseOkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .followRedirects(false)
        .build()
        .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }

    // Connection-time SSRF/DNS guard for MCP sessions. Interactive loopback (Termux/mcp-proxy)
    // stays reachable; headless connections use a separate client that also rejects hostnames
    // resolving to loopback. Link-local/metadata, RFC1918/CGNAT/ULA and ambiguous literals are
    // blocked on DNS results and literal-IP redirect hops in both modes. Long-lived SSE streams
    // keep their read timeout.
    private val interactiveOkHttpClient = createMcpOkHttpClient(baseOkHttpClient, headless = false)
        .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }
    private val headlessOkHttpClient = createMcpOkHttpClient(baseOkHttpClient, headless = true)
        .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }
    private val interactiveHttpClient = buildMcpHttpClient(interactiveOkHttpClient)
    private val headlessHttpClient = buildMcpHttpClient(headlessOkHttpClient)

    private fun buildMcpHttpClient(okHttpClient: OkHttpClient): HttpClient = HttpClient(OkHttp) {
        followRedirects = false
        engine {
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
    }

    private val statusStore = McpStatusStore()
    private val oauthCallbackServer = OAuthLoopbackCallbackServer(
        port = MCP_OAUTH_CALLBACK_PORT,
        callbackPath = MCP_OAUTH_CALLBACK_PATH,
    )
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        oauthClient = OAuthHttpClient(baseOkHttpClient.withEgressGuard()),
        discoveryClient = McpOAuthDiscoveryClient(baseOkHttpClient),
        callbackServer = oauthCallbackServer,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        updateStatus = statusStore::update,
        statusProvider = { id -> statusStore.status.value[id] },
        onAuthorized = { id -> connectAuthorized(id) },
    )
    private val sessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        httpClientProvider = { headless ->
            if (headless) headlessHttpClient else interactiveHttpClient
        },
        oauthCoordinator = oauthCoordinator,
        statusStore = statusStore,
        workspaceRepository = workspaceRepository,
    )

    init {
        appScope.launch {
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect(sessionRegistry::reconcile)
        }
        appScope.launch {
            // rootfs 安装/重装只改 Room 的 shellStatus, 不触发 mcpServers 的 reconcile;
            // 若不观察 workspace 状态, stdio 会话会永久停在 WaitingForWorkspace。这里在
            // 被 stdio MCP 引用的 workspace 进入 READY 时强制连接, READY→INSTALLING/
            // BROKEN/删除 的反向变化时强制重连 (connectSession 会关闭连接并回到
            // WaitingForWorkspace)。
            var lastStatuses: Map<String, String>? = null
            workspaceRepository.listFlow()
                .map { workspaces -> workspaces.associate { it.id to it.shellStatus } }
                .distinctUntilChanged()
                .collect { statuses ->
                    val previous = lastStatuses
                    lastStatuses = statuses
                    if (previous == null) return@collect // 首帧只建立基线, 不触发任何重连
                    settingsStore.settingsFlow.value.mcpServers
                        .filterIsInstance<McpServerConfig.StdioTransportServer>()
                        .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
                        .forEach { server ->
                            val oldStatus = previous[server.workspaceId]
                            val newStatus = statuses[server.workspaceId]
                            // 任何状态变化都强制重连: → READY 时 connectSession 走连接路径,
                            // → INSTALLING/BROKEN/DISABLED/删除 时走 WaitingForWorkspace 路径
                            if (oldStatus != newStatus) {
                                appScope.launch { sessionRegistry.forceResync(server.id) }
                            }
                        }
                }
        }
    }

    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
        get() = statusStore.status

    fun getClient(config: McpServerConfig): Client? = sessionRegistry.getClient(config.id)

    fun getStatus(config: McpServerConfig): Flow<McpStatus> = sessionRegistry.getStatus(config.id)

    fun getAllAvailableTools(assistantId: Uuid = DEFAULT_ASSISTANT_ID): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.assistants.find { it.id == assistantId } ?: return emptyList()
        // 只暴露当前真正 Connected 的 server 工具: 断线 / WaitingForWorkspace / rootfs
        // 重装期间, 持久化配置里的旧工具不得再注入模型 (调用会失败或指向已关闭的进程)。
        val connectedServers = sessionRegistry.getConnectedServerIds()
        return settings.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers && it.id in connectedServers }
            .flatMap { server ->
                server.commonOptions.tools
                    .filter { tool -> tool.enable }
                    .map { tool -> Triple(server.id, server.commonOptions.name, tool) }
            }
    }

    suspend fun callTool(
        assistantId: Uuid,
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        headless: Boolean = false,
        // Strict no-user egress/stdio policy. Defaults to headless for callers that only
        // carry the browser-headless flag; new call sites should pass the distinct
        // unattended flag from ToolInvocationContext.
        unattended: Boolean = headless,
    ): List<UIMessagePart> {
        // A declaration can outlive a permission edit while generation/review is suspended.
        val settings = settingsStore.settingsFlow.value
        val serverAuthorized = settings.assistants.any { it.id == assistantId && serverId in it.mcpServers }
        val toolEnabled = settings.mcpServers.any { server ->
            server.id == serverId && server.commonOptions.enable &&
                server.commonOptions.tools.any { it.name == toolName && it.enable }
        }
        if (!serverAuthorized || !toolEnabled) {
            return listOf(UIMessagePart.Text("MCP tool is no longer enabled for this assistant."))
        }
        val result = try {
            sessionRegistry.callTool(serverId, toolName, args, headless = unattended)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            val message = me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer
                .redactMessage(e.message ?: e.javaClass.name)
            return listOf(UIMessagePart.Text("Failed to execute MCP tool: $message"))
        }
        return result.content.map { content ->
            when (content) {
                is TextContent -> UIMessagePart.Text(capMcpText(content.text))
                is ImageContent -> convertImageContentToFilePart(content)
                else -> UIMessagePart.Text(capMcpText(JsonInstant.encodeToString(content)))
            }
        }
    }

    fun markNextConnectionHeadless(serverId: Uuid, headless: Boolean) =
        sessionRegistry.markNextConnectionHeadless(serverId, headless)

    suspend fun addClient(config: McpServerConfig, headless: Boolean = false) =
        sessionRegistry.addClient(config, headless = headless)

    suspend fun removeClient(config: McpServerConfig) = sessionRegistry.removeClient(config)

    suspend fun syncAll() = sessionRegistry.syncAll()

    suspend fun forceResync(serverId: Uuid, headless: Boolean = false) =
        sessionRegistry.forceResync(serverId, headless = headless)

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    private suspend fun connectAuthorized(serverId: Uuid) {
        val config = settingsStore.settingsFlow.value.mcpServers.find { it.id == serverId } ?: return
        // Authorization is always launched from the interactive Settings UI, so the resulting
        // connection must not inherit a previous headless context.
        sessionRegistry.markNextConnectionHeadless(serverId, false)
        sessionRegistry.addClient(config, headless = false)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        sessionRegistry.markNextConnectionHeadless(config.id, false)
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig, headless = false)
    }

    private fun capMcpText(text: String): String =
        if (text.length > MAX_MCP_TEXT_CHARS) {
            text.take(MAX_MCP_TEXT_CHARS) + MCP_TEXT_TRUNCATION_SUFFIX
        } else {
            text
        }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart {
        if (image.data.length.toLong() > MAX_MCP_IMAGE_BASE64_CHARS) {
            return UIMessagePart.Text(
                "[MCP image omitted: encoded payload exceeds ${MAX_MCP_IMAGE_BYTES / (1024 * 1024)} MiB]"
            )
        }
        val bytes = runCatching { Base64.decode(image.data) }.getOrNull()
            ?: return UIMessagePart.Text("[MCP image omitted: invalid base64 payload]")
        if (bytes.size.toLong() > MAX_MCP_IMAGE_BYTES) {
            return UIMessagePart.Text(
                "[MCP image omitted: payload exceeds ${MAX_MCP_IMAGE_BYTES / (1024 * 1024)} MiB]"
            )
        }
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(image.mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$extension",
            mimeType = image.mimeType,
        )
        return UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
    }
}

/**
 * Build the model-facing dispatchable name for one MCP tool:
 * `mcp__<slug>_<serverName>__<toolName>`. Shared by the tool-registration path (ChatService's
 * inline tool assembly + rerun path) and the mcp_list_tools diagnostic listing
 * (McpControlTools) so the two can never drift (#88) — a name shown to the model as "this is
 * what you call" must be byte-identical to the name the dispatch table was actually built
 * with. Keep the `mcp__` prefix intact: HardlineCommandGuard and ToolApprovalDefaults both
 * branch on `startsWith("mcp__")`. The slug is the first 8 hex chars of the server id with
 * dashes stripped, so two identically-named servers never collide. Pure.
 */
fun buildMcpToolName(serverId: Uuid, serverName: String, toolName: String): String {
    val serverSlug = serverId.toString().take(8).replace("-", "")
    return "mcp__" + serverSlug + "_" + serverName + "__" + toolName
}

/**
 * Builds the OkHttp client used for one MCP connection mode. Headless connections reject
 * loopback DNS answers (including hostnames that resolve to 127.0.0.1/::1); interactive
 * connections keep the existing controlled loopback allowance for local mcp-proxy setups.
 */
internal fun createMcpOkHttpClient(
    base: OkHttpClient,
    headless: Boolean,
    dns: okhttp3.Dns = okhttp3.Dns.SYSTEM,
): OkHttpClient = base.withMcpEgressGuard(
    allowLoopback = !headless,
    dns = dns,
).newBuilder()
    // Never share the connection pool between interactive and headless MCP clients: a
    // pooled loopback connection opened interactively must not let a headless call bypass
    // the per-mode DNS guard.
    .connectionPool(okhttp3.ConnectionPool())
    .build()
