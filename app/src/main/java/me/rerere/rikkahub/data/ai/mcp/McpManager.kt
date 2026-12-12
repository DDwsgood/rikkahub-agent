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
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceShellStatus
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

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
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followSslRedirects(true)
        .followRedirects(true)
        .build()
        .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }

    private val httpClient = HttpClient(OkHttp) {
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
        oauthClient = OAuthHttpClient(okHttpClient),
        discoveryClient = McpOAuthDiscoveryClient(okHttpClient),
        callbackServer = oauthCallbackServer,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        updateStatus = statusStore::update,
    )
    private val sessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        httpClient = httpClient,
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

    fun getAllAvailableTools(assistantId: Uuid? = null): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        val assistant = if (assistantId == null) settings.getCurrentAssistant()
        else settings.assistants.find { it.id == assistantId } ?: return emptyList()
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

    suspend fun callTool(assistantId: Uuid, serverId: Uuid, toolName: String, args: JsonObject): List<UIMessagePart> {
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
            sessionRegistry.callTool(serverId, toolName, args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            return listOf(UIMessagePart.Text("Failed to execute MCP tool: ${e.message ?: e.javaClass.name}"))
        }
        return result.content.map { content ->
            when (content) {
                is TextContent -> UIMessagePart.Text(content.text)
                is ImageContent -> convertImageContentToFilePart(content)
                else -> UIMessagePart.Text(JsonInstant.encodeToString(content))
            }
        }
    }

    suspend fun addClient(config: McpServerConfig) = sessionRegistry.addClient(config)

    suspend fun removeClient(config: McpServerConfig) = sessionRegistry.removeClient(config)

    suspend fun syncAll() = sessionRegistry.syncAll()

    suspend fun forceResync(serverId: Uuid) = sessionRegistry.forceResync(serverId)

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig)
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart.Image {
        val bytes = Base64.decode(image.data)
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
