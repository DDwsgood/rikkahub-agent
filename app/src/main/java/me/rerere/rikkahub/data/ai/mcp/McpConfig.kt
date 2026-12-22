package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.InputSchema
import kotlin.uuid.Uuid

@Serializable
data class McpCommonOptions(
    val enable: Boolean = true,
    val name: String = "",
    val headers: List<Pair<String, String>> = emptyList(),
    val tools: List<McpTool> = emptyList(),
    val oauth: McpOAuthState? = null,
) {
    // Mask persisted headers/credentials so accidental logging of a config cannot leak them.
    override fun toString(): String =
        "McpCommonOptions(enable=$enable, name=$name, headers=${me.rerere.rikkahub.data.ai.mcp.control.McpHeaderRedactor.redactHeaders(headers)}, " +
            "tools=$tools, oauth=$oauth)"
}

/**
 * OAuth 2.1 授权状态，遵循 MCP 授权规范 (2025-11-25)。
 *
 * 持久化了动态客户端注册结果、授权服务器端点以及令牌，用于对需要
 * OAuth 授权的 MCP Server 注入 `Authorization: Bearer` 请求头并支持刷新。
 */
@Serializable
data class McpOAuthState(
    val enabled: Boolean = false,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val authorizationEndpoint: String? = null,
    val tokenEndpoint: String? = null,
    val registrationEndpoint: String? = null,
    val redirectUri: String? = null,
    val scope: String? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresAt: Long = 0L, // epoch millis, 0 表示未知/不过期
    /** 授权服务器 issuer（用于检测授权服务器切换，旧状态可能为空）。 */
    val issuer: String? = null,
    /** 该 OAuth 凭据绑定的 MCP resource（canonical server URL；旧状态可能为空）。 */
    val resource: String? = null,
) {
    val isAuthorized: Boolean get() = !accessToken.isNullOrBlank()

    // 脱敏 toString，避免 client_secret / token 随 config 打印到日志
    override fun toString(): String =
        "McpOAuthState(enabled=$enabled, clientId=$clientId, clientSecret=${clientSecret.masked()}, " +
            "authorizationEndpoint=$authorizationEndpoint, tokenEndpoint=$tokenEndpoint, " +
            "registrationEndpoint=$registrationEndpoint, redirectUri=$redirectUri, scope=$scope, " +
            "issuer=$issuer, resource=$resource, " +
            "accessToken=${accessToken.masked()}, refreshToken=${refreshToken.masked()}, expiresAt=$expiresAt)"

    private fun String?.masked(): String = when {
        this == null -> "null"
        isBlank() -> "***"
        else -> "***(${length})"
    }
}

@Serializable
data class McpTool(
    val enable: Boolean = true,
    val name: String = "",
    val description: String? = null,
    val inputSchema: InputSchema? = null,
    val needsApproval: Boolean = false
)

@Serializable
sealed class McpServerConfig {
    abstract val id: Uuid
    abstract val commonOptions: McpCommonOptions

    abstract fun clone(
        id: Uuid = this.id,
        commonOptions: McpCommonOptions = this.commonOptions
    ): McpServerConfig

    @Serializable
    @SerialName("sse")
    data class SseTransportServer(
        override val id: Uuid = Uuid.random(),
        override val commonOptions: McpCommonOptions = McpCommonOptions(),
        val url: String = "",
    ) : McpServerConfig() {
        override fun clone(id: Uuid, commonOptions: McpCommonOptions): McpServerConfig {
            return copy(id = id, commonOptions = commonOptions)
        }

        override fun toString(): String =
            "SseTransportServer(id=$id, commonOptions=$commonOptions, url=${redactMcpConfigUrl(url)})"
    }

    @Serializable
    @SerialName("streamable_http")
    data class StreamableHTTPServer(
        override val id: Uuid = Uuid.random(),
        override val commonOptions: McpCommonOptions = McpCommonOptions(),
        val url: String = "",
    ) : McpServerConfig() {
        override fun clone(id: Uuid, commonOptions: McpCommonOptions): McpServerConfig {
            return copy(id = id, commonOptions = commonOptions)
        }

        override fun toString(): String =
            "StreamableHTTPServer(id=$id, commonOptions=$commonOptions, url=${redactMcpConfigUrl(url)})"
    }

    @Serializable
    @SerialName("stdio")
    data class StdioTransportServer(
        override val id: Uuid = Uuid.random(),
        override val commonOptions: McpCommonOptions = McpCommonOptions(),
        /** 目标 workspace 的实体 id: rootfs 就绪(READY)后在此 workspace 内启动 MCP server 进程 */
        val workspaceId: String = "",
        /** 在 workspace rootfs 内执行的命令（绝对路径或 PATH 可解析名称） */
        val command: String = "",
        /** 结构化 argv，不经 shell 拼接 */
        val args: List<String> = emptyList(),
        /** rootfs 内工作目录（相对 /workspace 的路径），空则默认 /workspace */
        val cwd: String = "",
        /** 附加环境变量，覆盖基础 HOME/PATH/TERM/LANG 环境 */
        val env: Map<String, String> = emptyMap(),
    ) : McpServerConfig() {
        override fun clone(id: Uuid, commonOptions: McpCommonOptions): McpServerConfig {
            return copy(id = id, commonOptions = commonOptions)
        }

        override fun toString(): String {
            val maskedEnv = env.keys.sorted().associateWith { "***" }
            return "StdioTransportServer(id=$id, commonOptions=$commonOptions, workspaceId=$workspaceId, " +
                "command=${me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer.redactStdioCommand(command)}, " +
                "args=${me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer.redactStdioArgs(args)}, " +
                "cwd=$cwd, env=$maskedEnv)"
        }
    }
}

private fun redactMcpConfigUrl(raw: String): String {
    if (raw.isBlank()) return raw
    val queryStart = raw.indexOf('?')
    val fragmentStart = raw.indexOf('#')
    val pathEnd = when {
        queryStart >= 0 -> queryStart
        fragmentStart >= 0 -> fragmentStart
        else -> raw.length
    }
    val schemeEnd = raw.indexOf("://")
    val authStart = if (schemeEnd >= 0) schemeEnd + 3 else -1
    val beforeQuery = raw.substring(0, pathEnd).let { prefix ->
        if (authStart >= 0) {
            val authorityEnd = prefix.indexOf('/', startIndex = authStart).let { if (it < 0) prefix.length else it }
            val at = prefix.indexOf('@', startIndex = authStart)
            if (at in authStart until authorityEnd) {
                prefix.substring(0, authStart) + "***@" + prefix.substring(at + 1)
            } else prefix
        } else prefix
    }
    if (queryStart < 0) {
        return beforeQuery + if (fragmentStart >= 0) raw.substring(fragmentStart) else ""
    }
    val queryEnd = if (fragmentStart > queryStart) fragmentStart else raw.length
    val query = raw.substring(queryStart + 1, queryEnd)
    val sensitiveRegex = Regex(
        "(?:token|secret|pass(?:word)?|api[_-]?key|auth|cookie|signature|(?:^|[^A-Za-z0-9])key(?:$|[^A-Za-z0-9]))",
        RegexOption.IGNORE_CASE,
    )
    val redactedQuery = query.split('&').joinToString("&") { pair ->
        val separator = pair.indexOf('=')
        if (separator < 0) pair else {
            val name = pair.substring(0, separator)
            val value = pair.substring(separator + 1)
            if (sensitiveRegex.containsMatchIn(name) || sensitiveRegex.containsMatchIn(value)) {
                "$name=***"
            } else pair
        }
    }
    return beforeQuery + "?" + redactedQuery + if (queryEnd < raw.length) raw.substring(queryEnd) else ""
}

/** MCP Server 的连接地址（作为 OAuth 的 canonical resource 标识）。 */
val McpServerConfig.serverUrl: String
    get() = when (this) {
        is McpServerConfig.SseTransportServer -> url
        is McpServerConfig.StreamableHTTPServer -> url
        is McpServerConfig.StdioTransportServer -> "stdio:$command"
    }

/**
 * True when [this] OAuth state belongs to the MCP server at [serverUrl].
 * Legacy persisted states have no `resource` binding and remain usable; newly issued states
 * are always pinned to their canonical resource so a URL change can never reuse old tokens.
 */
fun McpOAuthState.matchesServerUrl(serverUrl: String): Boolean =
    resource == null || resource == McpOAuthDiscoveryClient.canonicalResource(serverUrl)

private fun McpServerConfig.oauthEndpointIdentity(): Pair<String, String> = when (this) {
    is McpServerConfig.SseTransportServer -> "sse" to url.trim()
    is McpServerConfig.StreamableHTTPServer -> "streamable_http" to url.trim()
    is McpServerConfig.StdioTransportServer -> "stdio" to "stdio:${command.trim()}"
}

/**
 * OAuth credentials are only reusable when the transport and server endpoint are unchanged.
 * Mirrors `mcp_update`'s preserve-OAuth policy so Settings edits and LLM-driven edits agree.
 */
fun McpServerConfig.preservesOAuthFrom(previous: McpServerConfig): Boolean =
    oauthEndpointIdentity() == previous.oauthEndpointIdentity()

/**
 * Drops persisted OAuth client/token state when an edit points this server at a different
 * transport or endpoint, ensuring old bearer tokens / client secrets are never sent to a new
 * endpoint.
 */
fun McpServerConfig.withOAuthClearedIfEndpointChanged(previous: McpServerConfig): McpServerConfig =
    if (commonOptions.oauth == null || preservesOAuthFrom(previous)) {
        this
    } else {
        clone(commonOptions = commonOptions.copy(oauth = null))
    }
