package me.rerere.rikkahub.data.ai.mcp.control

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpOAuthState
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpStatus
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.buildMcpToolName
import me.rerere.rikkahub.data.ai.mcp.serverUrl
import me.rerere.rikkahub.data.ai.mcp.withOAuthClearedIfEndpointChanged
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid

/**
 * The nine LLM-callable mcp_* tools that let an assistant CRUD MCP servers without the
 * user opening Settings. Builders here are pure factories — they capture the manager and
 * settings store, then return a [Tool] whose execute lambda parses args, validates, calls
 * through to the existing infra, and returns a JSON envelope.
 *
 * All side-effecting tools share a common shape:
 *   - validate args (return `{error, detail}` on bad input)
 *   - mutate the settings store (PreferencesStore takes care of persistence + Flow refresh)
 *   - call McpManager methods to keep its in-memory client map in sync
 *   - return the canonical "server view" envelope so the LLM gets the post-state
 *
 * The header redactor + URL guard are shared with the approval-prompt rendering layer so
 * the user sees the same redacted view the tool result returns.
 */
private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 15
private const val MAX_CONNECT_TIMEOUT_SECONDS = 60
private const val MAX_STDIO_ENV = 32
private const val ROLLBACK_SETTINGS_VISIBILITY_TIMEOUT_MS = 2_000L

/** Minimal runtime surface the control tools need, extractable for JVM tests. */
internal interface McpControlConnection {
    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
    fun markNextConnectionHeadless(serverId: Uuid, headless: Boolean)
    suspend fun addClient(config: McpServerConfig, headless: Boolean = false)
    suspend fun removeClient(config: McpServerConfig)
    suspend fun forceResync(serverId: Uuid, headless: Boolean = false)
}

private fun McpManager.asControlConnection(): McpControlConnection {
    val manager = this
    return object : McpControlConnection {
        override val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
            get() = manager.syncingStatus
        override fun markNextConnectionHeadless(serverId: Uuid, headless: Boolean) =
            manager.markNextConnectionHeadless(serverId, headless)
        override suspend fun addClient(config: McpServerConfig, headless: Boolean) =
            manager.addClient(config, headless = headless)
        override suspend fun removeClient(config: McpServerConfig) =
            manager.removeClient(config)
        override suspend fun forceResync(serverId: Uuid, headless: Boolean) =
            manager.forceResync(serverId, headless = headless)
    }
}

/** ---------- Shared helpers ---------- */

private fun errEnv(error: String, detail: String, extra: Map<String, JsonElement> = emptyMap()): List<UIMessagePart> {
    val obj = buildJsonObject {
        put("error", error)
        put("detail", detail)
        for ((k, v) in extra) put(k, v)
    }
    return listOf(UIMessagePart.Text(obj.toString()))
}

private fun okEnv(builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): List<UIMessagePart> {
    return listOf(UIMessagePart.Text(buildJsonObject(builder).toString()))
}

/**
 * Waits for the settings StateFlow to reflect a just-committed server config before calling
 * McpManager.addClient (which re-reads settingsFlow.value as the source of truth).
 */
private suspend fun SettingsStore.awaitServerConfig(
    serverId: Uuid,
    predicate: (McpServerConfig) -> Boolean = { true },
): Boolean = withTimeoutOrNull(ROLLBACK_SETTINGS_VISIBILITY_TIMEOUT_MS) {
    settingsFlow.first { s -> s.mcpServers.any { it.id == serverId && predicate(it) } }
} != null

/**
 * Render the canonical server-view envelope used by mcp_add / mcp_update / mcp_test results
 * and as elements of mcp_list. Always redacts headers — the LLM doesn't need plain bytes
 * back since it just typed them. If the server isn't registered with the manager, status
 * defaults to DISABLED (the user can have a config in settings with enable=false).
 */
internal fun serverViewEnvelope(
    config: McpServerConfig,
    status: McpStatus?,
    builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {},
): JsonObject = buildJsonObject {
    put("id", config.id.toString())
    put("name", config.commonOptions.name)
    put("transport", transportLabel(config))
    put(
        "url",
        if (config is McpServerConfig.StdioTransportServer) {
            urlOf(config)
        } else {
            McpApprovalRenderer.redactDisplayUrl(urlOf(config))
        },
    )
    put("enabled", config.commonOptions.enable)
    val (statusLabel, errorMessage) = renderStatus(config.commonOptions.enable, status)
    put("status", statusLabel)
    put("tool_count", config.commonOptions.tools.size)
    if (errorMessage != null) put("error", McpApprovalRenderer.redactMessage(errorMessage))
    putJsonArray("headers") {
        McpHeaderRedactor.redactHeaders(config.commonOptions.headers).forEach { (n, v) ->
            addJsonObject {
                put("name", n)
                put("value", v)
            }
        }
    }
    if (config is McpServerConfig.StdioTransportServer) {
        put("workspace_id", config.workspaceId)
        put("command", McpApprovalRenderer.redactStdioCommand(config.command))
        putJsonArray("args") { McpApprovalRenderer.redactStdioArgs(config.args).forEach { add(it) } }
        put("cwd", config.cwd)
        // env 值不返回给 LLM, 只暴露 key 集合 (与审批渲染一致)
        putJsonArray("env_keys") { config.env.keys.sorted().forEach { add(it) } }
    }
    builder()
}

private fun transportLabel(config: McpServerConfig): String = when (config) {
    is McpServerConfig.SseTransportServer -> "sse"
    is McpServerConfig.StreamableHTTPServer -> "streamable_http"
    is McpServerConfig.StdioTransportServer -> "stdio"
}

private fun urlOf(config: McpServerConfig): String = when (config) {
    is McpServerConfig.SseTransportServer -> config.url
    is McpServerConfig.StreamableHTTPServer -> config.url
    is McpServerConfig.StdioTransportServer -> McpApprovalRenderer.redactStdioCommand(config.command)
}

private fun renderStatus(enabled: Boolean, status: McpStatus?): Pair<String, String?> {
    if (!enabled) return "DISABLED" to null
    return when (status) {
        null, McpStatus.Idle, McpStatus.Connecting -> "CONNECTING" to null
        McpStatus.Connected -> "CONNECTED" to null
        is McpStatus.Reconnecting -> "CONNECTING" to "reconnecting (attempt ${status.attempt}/${status.maxAttempts})"
        is McpStatus.Error -> "ERROR" to status.message
        McpStatus.Authorizing -> "CONNECTING" to "authorizing"
        McpStatus.NeedsAuthorization -> "ERROR" to "needs authorization"
        McpStatus.WaitingForWorkspace -> "CONNECTING" to "waiting for workspace ready"
    }
}

private fun parseHeaders(raw: JsonElement?): List<Pair<String, String>> {
    val arr = raw?.let { runCatching { it.jsonArray }.getOrNull() } ?: return emptyList()
    return arr.mapNotNull { entry ->
        val obj = runCatching { entry.jsonObject }.getOrNull() ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val value = obj["value"]?.jsonPrimitive?.contentOrNull ?: ""
        name to value
    }
}

private fun parseUuid(raw: String?): Uuid? = raw?.let { runCatching { Uuid.parse(it.trim()) }.getOrNull() }

private fun Settings.callingAssistantId(callerId: Uuid?): Uuid = callerId ?: DEFAULT_ASSISTANT_ID

private fun Settings.callingAssistantMcpServers(callerId: Uuid?): Set<Uuid> =
    assistants.find { it.id == callingAssistantId(callerId) }?.mcpServers.orEmpty()

/**
 * #88: whether [serverId] is in the calling assistant's per-assistant MCP allowlist — the
 * same test [me.rerere.rikkahub.data.ai.mcp.McpManager.getAllAvailableTools] applies to decide
 * what actually gets dispatched. Shared by mcp_list / mcp_get / mcp_list_tools so their
 * `enabled_for_assistant` field can't drift from each other. Pure.
 */
internal fun isEnabledForAssistant(serverId: Uuid, assistantMcpServers: Set<Uuid>): Boolean =
    serverId in assistantMcpServers

/**
 * #88: add [newServerId] to the [callingAssistantId] assistant's `mcpServers` set, leaving
 * every other assistant untouched. A model that adds a server via mcp_add is adding it in
 * order to use it, and has no other way to reach the per-assistant picker. Pure.
 */
internal fun addServerToCallingAssistant(
    assistants: List<Assistant>,
    callingAssistantId: Uuid,
    newServerId: Uuid,
): List<Assistant> = assistants.map { a ->
    if (a.id == callingAssistantId) a.copy(mcpServers = a.mcpServers + newServerId) else a
}

/**
 * Render an [InputSchema] as a plain JSON-Schema-shaped object so the LLM can see each
 * MCP tool's argument shape. Returns null when the server didn't supply a schema (older
 * MCP servers, or tools/list responses without inputSchema) — callers omit the field
 * gracefully in that case rather than emitting an empty object.
 */
internal fun inputSchemaJson(schema: InputSchema?): JsonObject? = when (schema) {
    null -> null
    is InputSchema.Obj -> buildJsonObject {
        put("type", "object")
        put("properties", schema.properties)
        schema.required?.let { req ->
            putJsonArray("required") { req.forEach { add(it) } }
        }
    }
}

private fun buildConfig(
    id: Uuid,
    transport: String,
    name: String,
    url: String,
    enabled: Boolean,
    headers: List<Pair<String, String>>,
    existingTools: List<McpTool> = emptyList(),
    workspaceId: String = "",
    command: String = "",
    args: List<String> = emptyList(),
    cwd: String = "",
    env: Map<String, String> = emptyMap(),
    oauth: McpOAuthState? = null,
): McpServerConfig {
    val common = McpCommonOptions(
        enable = enabled,
        name = name,
        headers = headers,
        tools = existingTools,
        oauth = oauth,
    )
    return when (transport) {
        "sse" -> McpServerConfig.SseTransportServer(id = id, commonOptions = common, url = url)
        "streamable_http" -> McpServerConfig.StreamableHTTPServer(id = id, commonOptions = common, url = url)
        "stdio" -> McpServerConfig.StdioTransportServer(
            id = id,
            commonOptions = common,
            workspaceId = workspaceId,
            command = command,
            args = args,
            cwd = cwd,
            env = env,
        )
        else -> error("unsupported transport (validation should have caught this earlier): $transport")
    }
}

/** stdio 特有的参数校验: workspace/command 必填, env 上限, 拒绝注入字符, 过 hardline 命令底线。 */
private fun validateStdioFields(
    workspaceId: String,
    command: String,
    args: List<String>,
    cwd: String = "",
    env: Map<String, String>,
): McpControlValidation.Result<Unit> {
    if (workspaceId.isBlank()) {
        return McpControlValidation.Result.Reject(
            "invalid_workspace",
            "workspace_id is required for stdio transport"
        )
    }
    if (command.isBlank()) {
        return McpControlValidation.Result.Reject(
            "invalid_command",
            "command is required for stdio transport"
        )
    }
    if (env.size > MAX_STDIO_ENV) {
        return McpControlValidation.Result.Reject(
            "too_many_env",
            "env exceeds $MAX_STDIO_ENV entries (got ${env.size})"
        )
    }
    if (McpControlValidation.containsControlCharacter(command, allowTab = false) ||
        args.any { McpControlValidation.containsControlCharacter(it, allowTab = false) } ||
        McpControlValidation.containsControlCharacter(workspaceId, allowTab = false) ||
        (cwd.isNotEmpty() && McpControlValidation.containsControlCharacter(cwd, allowTab = false))
    ) {
        return McpControlValidation.Result.Reject(
            "invalid_command",
            "stdio workspace/command/args/cwd may not contain NUL or control characters"
        )
    }
    for ((key, value) in env) {
        if (key.isBlank()) {
            return McpControlValidation.Result.Reject("invalid_env_key", "env key may not be blank")
        }
        if (McpControlValidation.containsControlCharacter(key, allowTab = false) ||
            McpControlValidation.containsControlCharacter(value, allowTab = true)
        ) {
            return McpControlValidation.Result.Reject(
                "invalid_env_value",
                "env key/value may not contain NUL or control characters"
            )
        }
    }
    // 命令将直接 exec 在 workspace rootfs 内, 过一遍 argv-aware 硬线命令底线
    // (逐元素 + shell -c 脚本识别, 防 `/bin/sh -c reboot` 拼接绕过)
    val blocked = HardlineCommandGuard.checkCommandArgv(command, args)
    if (blocked != null) {
        return McpControlValidation.Result.Reject(
            "hardline_blocked",
            "stdio command blocked by hardline guard: $blocked"
        )
    }
    return McpControlValidation.Result.Ok(Unit)
}

/** 解析 mcp_add / mcp_update 的 stdio 参数为结构化字段。 */
private fun parseStdioParams(
    params: JsonObject,
): StdioFields {
    val args = runCatching { params["args"]?.jsonArray }
        .getOrNull()
        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
        ?: emptyList()
    val env = runCatching { params["env"]?.jsonObject }
        .getOrNull()
        ?.mapNotNull { (k, v) -> k to (v.jsonPrimitive.contentOrNull ?: "") }
        ?.toMap()
        ?: emptyMap()
    return StdioFields(
        workspaceId = params["workspace_id"]?.jsonPrimitive?.contentOrNull?.trim() ?: "",
        command = params["command"]?.jsonPrimitive?.contentOrNull?.trim() ?: "",
        args = args,
        cwd = params["cwd"]?.jsonPrimitive?.contentOrNull?.trim() ?: "",
        env = env,
    )
}

private data class StdioFields(
    val workspaceId: String,
    val command: String,
    val args: List<String>,
    val cwd: String,
    val env: Map<String, String>,
)

/**
 * Wait until the manager reports a terminal status for [serverId], or the timeout elapses.
 * WaitingForWorkspace and NeedsAuthorization are terminal for the current attempt: they
 * cannot become Connected without an external event (rootfs install / user OAuth), so
 * waiting for the full timeout would just stall the LLM uselessly.
 */
/**
 * True when [config] is allowed to connect under the strict unattended MCP egress policy.
 * Stdio servers require an interactive workspace, and loopback/private HTTP endpoints are
 * rejected by [McpUrlGuard] in headless mode.
 */
internal fun canConnectUnderHeadlessPolicy(config: McpServerConfig): Boolean = when (config) {
    is McpServerConfig.StdioTransportServer -> false
    else -> McpUrlGuard.check(config.serverUrl, headless = true) is McpUrlGuard.Result.Ok
}

internal fun isMcpTerminalStatus(status: McpStatus?): Boolean = when (status) {
    McpStatus.Connected,
    McpStatus.NeedsAuthorization,
    McpStatus.WaitingForWorkspace,
    is McpStatus.Error -> true
    else -> false
}

private suspend fun awaitTerminal(manager: McpControlConnection, serverId: Uuid, timeoutMs: Long): McpStatus? {
    return withTimeoutOrNull(timeoutMs) {
        while (true) {
            val s = manager.syncingStatus.value[serverId]
            if (isMcpTerminalStatus(s)) return@withTimeoutOrNull s
            delay(150)
        }
        @Suppress("UNREACHABLE_CODE") null
    } ?: manager.syncingStatus.value[serverId]
}

/**
 * Classify a raw McpStatus.Error message into a normalized `error_kind` plus a short
 * actionable hint. The MCP SDK and underlying transport (OkHttp / kotlinx-serialization)
 * surface failures as opaque exception messages — without classification the LLM can't
 * tell a network problem from a malformed-tool-def from an auth failure, and tells the
 * user the wrong thing to fix.
 *
 * Returns (error_kind, hint). Both end up in the rollback envelope.
 */
internal fun classifyMcpError(message: String): Pair<String, String> {
    val m = message.lowercase()
    return when {
        // kotlinx-serialization shape: "Field 'X' is required for type with serial name 'io.modelcontextprotocol...'"
        m.contains("field '") && m.contains("is required for type") -> {
            "remote_invalid_tool_def" to
                "The server returned a tool definition missing a required field. " +
                "Fix the server so each tool entry has all required MCP fields (name, description, inputSchema)."
        }
        m.contains("missingfieldexception") || m.contains("serializationexception") -> {
            "remote_invalid_response" to
                "The server's response did not match the MCP protocol. Check that the server " +
                "implements the MCP spec and returns the expected JSON shapes."
        }
        m.contains("failed to connect to") || m.contains("connectexception") ||
            m.contains("connection refused") -> {
            "connect_failed" to
                "Couldn't open a TCP connection to the URL. If the server runs on this device, " +
                "make sure it's bound to 0.0.0.0 (or the LAN IP) — not 127.0.0.1 — and that the " +
                "port matches the URL."
        }
        m.contains("sockettimeoutexception") || m.contains("read timed out") ||
            m.contains("connect timed out") -> {
            "request_timeout" to
                "The server didn't respond before the timeout. Try a longer connect_timeout_seconds " +
                "or check that the server is actually serving requests."
        }
        m.contains("unknownhostexception") || m.contains("no address associated") -> {
            "host_not_found" to
                "DNS couldn't resolve the host. Check the URL spelling and that the device can reach this hostname."
        }
        m.contains(" 401") || m.contains("unauthorized") -> {
            "auth_required" to
                "The server returned 401. Check that the right Authorization / API-key header is set."
        }
        m.contains(" 403") || m.contains("forbidden") -> {
            "auth_forbidden" to
                "The server returned 403. The credentials are recognised but not allowed to access this endpoint."
        }
        m.contains(" 404") || m.contains("not found") -> {
            "endpoint_not_found" to
                "The server returned 404. Verify the URL points at the MCP endpoint (often /mcp or /sse)."
        }
        else -> "connect_failed" to
            "Server didn't reach Connected state. Check the URL, transport, and headers, then retry."
    }
}

/** ---------- Tool factories ---------- */

fun mcpListTool(settingsStore: SettingsStore, manager: McpManager, callerId: Uuid?): Tool =
    buildMcpListTool(settingsStore, manager.asControlConnection(), callerId)

internal fun buildMcpListTool(
    settingsStore: SettingsStore,
    manager: McpControlConnection,
    callerId: Uuid?,
): Tool = Tool(
    name = "mcp_list",
    description = """
        List all configured MCP servers with their connection status and tool counts. Read-only.
        Use this to find out what's already wired up before deciding whether to add a new server,
        or to confirm a previously-added server is healthy. enabled_for_assistant is false when a
        server is connected and listed here but not wired up for you to call - its tools will
        fail as not found until it's enabled (mcp_add enables the server it creates for you
        automatically). Headers are redacted in the result.
    """.trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
    execute = {
        val settings = settingsStore.settingsFlow.value
        val statuses = manager.syncingStatus.value
        val assistantServerIds = settings.callingAssistantMcpServers(callerId)
        val arr = buildJsonArray {
            settings.mcpServers.forEach { config ->
                add(serverViewEnvelope(config, statuses[config.id]) {
                    put("enabled_for_assistant", isEnabledForAssistant(config.id, assistantServerIds))
                })
            }
        }
        listOf(UIMessagePart.Text(buildJsonObject { put("servers", arr) }.toString()))
    },
)

fun mcpGetTool(settingsStore: SettingsStore, manager: McpManager, callerId: Uuid?): Tool =
    buildMcpGetTool(settingsStore, manager.asControlConnection(), callerId)

internal fun buildMcpGetTool(
    settingsStore: SettingsStore,
    manager: McpControlConnection,
    callerId: Uuid?,
): Tool = Tool(
    name = "mcp_get",
    description = """
        Return the full configuration of a single MCP server by id, including its redacted
        headers and the list of tools it currently exposes. Read-only.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "UUID of the server, as returned by mcp_list or mcp_add")
                })
            },
            required = listOf("id"),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val rawId = params["id"]?.jsonPrimitive?.contentOrNull
        val serverId = parseUuid(rawId)
            ?: return@Tool errEnv("invalid_id", "id is required and must be a valid UUID; got '$rawId'")
        val settings = settingsStore.settingsFlow.value
        val config = settings.mcpServers.firstOrNull { it.id == serverId }
            ?: return@Tool errEnv("unknown_mcp_server_id", "no MCP server registered with id $serverId")
        val status = manager.syncingStatus.value[serverId]
        val enabledForAssistant = isEnabledForAssistant(serverId, settings.callingAssistantMcpServers(callerId))
        val toolList = buildJsonArray {
            config.commonOptions.tools.forEach { tool ->
                addJsonObject {
                    put("name", tool.name)
                    put("description", tool.description ?: "")
                    put("enabled", tool.enable)
                    put("needs_approval", tool.needsApproval)
                }
            }
        }
        listOf(UIMessagePart.Text(serverViewEnvelope(config, status) {
            put("enabled_for_assistant", enabledForAssistant)
            put("tools", toolList)
        }.toString()))
    },
)

fun mcpAddTool(
    settingsStore: SettingsStore,
    manager: McpManager,
    callerId: Uuid?,
    isHeadless: () -> Boolean,
): Tool = buildMcpAddTool(settingsStore, manager.asControlConnection(), callerId, isHeadless)

internal fun buildMcpAddTool(
    settingsStore: SettingsStore,
    manager: McpControlConnection,
    callerId: Uuid?,
    isHeadless: () -> Boolean,
): Tool = Tool(
    name = "mcp_add",
    description = """
        Add a new MCP server. Pass transport="sse" or "streamable_http" with an http(s)
        url, or transport="stdio" to run a local server process inside a workspace rootfs
        (pass workspace_id, command, and optional args as a string array, cwd, and env as
        an object of string-to-string). A unique name (≤60 ASCII letters and digits), optional enabled
        (default true), and optional headers as a list of {name, value} pairs (max 32
        entries; sensitive values like Authorization or X-Api-Key are redacted in display
        layers but stored verbatim).

        After registering, the tool waits up to connect_timeout_seconds (default 15, max 60)
        for the first sync to complete and returns the resulting status. If still CONNECTING
        when the timeout elapses, poll with mcp_test.

        Typical flow: install your MCP server in Termux or on a remote box, expose it over
        HTTP/SSE (e.g. via mcp-proxy), then mcp_add with the URL. Loopback URLs (localhost,
        127.x.x.x, ::1) are accepted only in interactive contexts — scheduled jobs and other
        headless callers cannot wire up loopback servers. Stdio servers require an
        interactive context and a workspace whose rootfs is installed (READY).

        "Always Allow" is INTENTIONALLY not offered for this tool — a hostile MCP server can
        exfiltrate everything the assistant has access to, so each install is per-call confirmed.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("transport", buildJsonObject {
                    put("type", "string")
                    put("description", "Either 'sse', 'streamable_http', or 'stdio' (local process in a workspace rootfs).")
                })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Name shown to the user. Use up to 60 ASCII letters or digits. Must be unique (case-insensitive).")
                })
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "http:// or https:// URL of the MCP endpoint (required for sse/streamable_http). Other schemes are rejected.")
                })
                put("workspace_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Workspace entity id whose rootfs runs the server (required for stdio).")
                })
                put("command", buildJsonObject {
                    put("type", "string")
                    put("description", "Executable to launch inside the workspace rootfs (required for stdio).")
                })
                put("args", buildJsonObject {
                    put("type", "array")
                    put("description", "Optional argv passed to the stdio command without shell evaluation.")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("cwd", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional working directory relative to the workspace files dir.")
                })
                put("env", buildJsonObject {
                    put("type", "object")
                    put("description", "Optional environment variables (string keys/values) merged over the base rootfs env.")
                    put("additionalProperties", buildJsonObject { put("type", "string") })
                })
                put("enabled", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Whether the server is enabled on creation. Defaults to true.")
                })
                put("headers", buildJsonObject {
                    put("type", "array")
                    put("description", "Optional HTTP headers as [{name, value}, ...]. Max 32 entries. Ignored for stdio.")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("name", buildJsonObject { put("type", "string") })
                            put("value", buildJsonObject { put("type", "string") })
                        })
                        put("required", buildJsonArray { add("name"); add("value") })
                    })
                })
                put("connect_timeout_seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "How long to wait for the first sync. Default 15, max 60.")
                })
            },
            required = listOf("transport", "name"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = args.jsonObject
        val headless = isHeadless()
        val transport = params["transport"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return@Tool errEnv("invalid_transport", "transport is required and must be 'sse', 'streamable_http', or 'stdio'")
        if (transport != "sse" && transport != "streamable_http" && transport != "stdio") {
            return@Tool errEnv(
                "unsupported_transport",
                "unsupported transport: $transport. Supported: sse, streamable_http, stdio"
            )
        }
        val rawName = params["name"]?.jsonPrimitive?.contentOrNull ?: ""
        val rawUrl = params["url"]?.jsonPrimitive?.contentOrNull ?: ""
        val enabled = params["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val headers = parseHeaders(params["headers"])
        val timeoutSec = (params["connect_timeout_seconds"]?.jsonPrimitive?.intOrNull ?: DEFAULT_CONNECT_TIMEOUT_SECONDS)
            .coerceIn(1, MAX_CONNECT_TIMEOUT_SECONDS)

        if (transport == "stdio") {
            if (headless) {
                return@Tool errEnv(
                    "stdio_requires_interactive",
                    "stdio MCP servers require an interactive context (the user must be present); " +
                        "this call is running headless"
                )
            }
        } else {
            if (rawUrl.isBlank()) {
                return@Tool errEnv("invalid_url", "url is required for $transport transport")
            }
            val urlCheck = McpUrlGuard.check(rawUrl, headless = headless)
            if (urlCheck is McpUrlGuard.Result.Reject) {
                return@Tool errEnv(urlCheck.error, urlCheck.detail)
            }
        }
        val stdio = if (transport == "stdio") parseStdioParams(params) else null
        if (stdio != null) {
            val stdioCheck = validateStdioFields(stdio.workspaceId, stdio.command, stdio.args, stdio.cwd, stdio.env)
            if (stdioCheck is McpControlValidation.Result.Reject) {
                return@Tool errEnv(stdioCheck.error, stdioCheck.detail)
            }
        }
        val existing = settingsStore.settingsFlow.value.mcpServers
        val nameCheck = McpControlValidation.validateName(rawName, existing, excludingId = null)
        if (nameCheck is McpControlValidation.Result.Reject) {
            return@Tool errEnv(nameCheck.error, nameCheck.detail)
        }
        val headerCheck = McpControlValidation.validateHeaders(headers)
        if (headerCheck is McpControlValidation.Result.Reject) {
            return@Tool errEnv(headerCheck.error, headerCheck.detail)
        }
        val name = (nameCheck as McpControlValidation.Result.Ok).value
        val newId = Uuid.random()
        val config = buildConfig(
            id = newId,
            transport = transport,
            name = name,
            url = rawUrl.trim(),
            enabled = enabled,
            headers = headers,
            workspaceId = stdio?.workspaceId ?: "",
            command = stdio?.command ?: "",
            args = stdio?.args ?: emptyList(),
            cwd = stdio?.cwd ?: "",
            env = stdio?.env ?: emptyMap(),
        )
        if (enabled) {
            manager.markNextConnectionHeadless(newId, headless)
        }
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers + config,
                // An unbound caller must not grant access to the app's current assistant.
                assistants = callerId?.let { addServerToCallingAssistant(old.assistants, it, newId) }
                    ?: old.assistants,
            )
        }
        if (enabled) {
            settingsStore.awaitServerConfig(newId) { it == config }
            manager.addClient(config, headless = headless)
            awaitTerminal(manager, newId, timeoutSec * 1000L)
        }
        val finalStatus = manager.syncingStatus.value[newId]
        // Rollback on permanent failure (Error). Without this the failed config sits in
        // settings; the next mcp_add with the same name hits name_already_in_use and the
        // user has to manually mcp_delete first. Connecting/null timeouts are KEPT
        // because the LLM is told to poll with mcp_test — pulling the row out from
        // under the next poll would be a worse UX than leaving a row marked CONNECTING.
        if (finalStatus is McpStatus.Error) {
            manager.removeClient(config)
            settingsStore.update { settings ->
                settings.copy(
                    mcpServers = settings.mcpServers.filter { it.id != newId },
                    assistants = settings.assistants.map { it.copy(mcpServers = it.mcpServers - newId) },
                )
            }
            val (kind, hint) = classifyMcpError(finalStatus.message)
            val safeError = McpApprovalRenderer.redactMessage(finalStatus.message)
            return@Tool errEnv(
                kind,
                "MCP add failed: $safeError. $hint Server config rolled back; you can retry with the same name.",
                extra = mapOf(
                    "raw_error" to JsonPrimitive(safeError),
                    "name" to JsonPrimitive(name),
                    "url" to JsonPrimitive(
                        if (transport == "stdio") {
                            McpApprovalRenderer.redactStdioCommand(stdio?.command ?: "")
                        } else {
                            McpApprovalRenderer.redactDisplayUrl(rawUrl.trim())
                        }
                    ),
                ),
            )
        }
        // Re-read after sync — sync mutates tool list.
        val finalConfig = settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == newId } ?: config
        listOf(UIMessagePart.Text(serverViewEnvelope(finalConfig, finalStatus).toString()))
    },
)

fun mcpUpdateTool(
    settingsStore: SettingsStore,
    manager: McpManager,
    callerId: Uuid? = null,
    isHeadless: () -> Boolean,
): Tool = buildMcpUpdateTool(settingsStore, manager.asControlConnection(), callerId, isHeadless)

internal fun buildMcpUpdateTool(
    settingsStore: SettingsStore,
    manager: McpControlConnection,
    callerId: Uuid? = null,
    isHeadless: () -> Boolean,
): Tool = Tool(
    name = "mcp_update",
    description = """
        Replace an existing MCP server's configuration in one shot. Body matches mcp_add plus
        an `id` field. Internally tears down the old client and adds the new one to ensure
        transport / URL / command changes take effect. The tool list is preserved across
        the update; sync runs automatically after re-add. For stdio servers pass
        workspace_id + command (plus optional args/cwd/env) instead of url.

        Like mcp_add, "Always Allow" is intentionally NOT offered: a hostile updated config
        could exfiltrate everything the assistant has access to.
    """.trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string") })
                put("transport", buildJsonObject { put("type", "string") })
                put("name", buildJsonObject { put("type", "string") })
                put("url", buildJsonObject { put("type", "string") })
                put("workspace_id", buildJsonObject { put("type", "string") })
                put("command", buildJsonObject { put("type", "string") })
                put("args", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("cwd", buildJsonObject { put("type", "string") })
                put("env", buildJsonObject {
                    put("type", "object")
                    put("additionalProperties", buildJsonObject { put("type", "string") })
                })
                put("enabled", buildJsonObject { put("type", "boolean") })
                put("headers", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("name", buildJsonObject { put("type", "string") })
                            put("value", buildJsonObject { put("type", "string") })
                        })
                        put("required", buildJsonArray { add("name"); add("value") })
                    })
                })
                put("connect_timeout_seconds", buildJsonObject { put("type", "integer") })
            },
            required = listOf("id", "transport", "name"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = args.jsonObject
        val headless = isHeadless()
        val rawId = params["id"]?.jsonPrimitive?.contentOrNull
        val serverId = parseUuid(rawId)
            ?: return@Tool errEnv("invalid_id", "id is required and must be a valid UUID; got '$rawId'")
        val transport = params["transport"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?: return@Tool errEnv("invalid_transport", "transport is required")
        if (transport != "sse" && transport != "streamable_http" && transport != "stdio") {
            return@Tool errEnv("unsupported_transport", "unsupported transport: $transport")
        }
        val rawName = params["name"]?.jsonPrimitive?.contentOrNull ?: ""
        val rawUrl = params["url"]?.jsonPrimitive?.contentOrNull ?: ""
        val enabled = params["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val headers = parseHeaders(params["headers"])
        val timeoutSec = (params["connect_timeout_seconds"]?.jsonPrimitive?.intOrNull ?: DEFAULT_CONNECT_TIMEOUT_SECONDS)
            .coerceIn(1, MAX_CONNECT_TIMEOUT_SECONDS)

        val all = settingsStore.settingsFlow.value.mcpServers
        val old = all.firstOrNull { it.id == serverId }
            ?: return@Tool errEnv("unknown_mcp_server_id", "no MCP server registered with id $serverId")
        if (transport == "stdio") {
            if (headless) {
                return@Tool errEnv(
                    "stdio_requires_interactive",
                    "stdio MCP servers require an interactive context (the user must be present); " +
                        "this call is running headless"
                )
            }
        } else {
            if (rawUrl.isBlank()) {
                return@Tool errEnv("invalid_url", "url is required for $transport transport")
            }
            val urlCheck = McpUrlGuard.check(rawUrl, headless = headless)
            if (urlCheck is McpUrlGuard.Result.Reject) {
                return@Tool errEnv(urlCheck.error, urlCheck.detail)
            }
        }
        val stdio = if (transport == "stdio") parseStdioParams(params) else null
        if (stdio != null) {
            val stdioCheck = validateStdioFields(stdio.workspaceId, stdio.command, stdio.args, stdio.cwd, stdio.env)
            if (stdioCheck is McpControlValidation.Result.Reject) {
                return@Tool errEnv(stdioCheck.error, stdioCheck.detail)
            }
        }
        val nameCheck = McpControlValidation.validateName(rawName, all, excludingId = serverId.toString())
        if (nameCheck is McpControlValidation.Result.Reject) {
            return@Tool errEnv(nameCheck.error, nameCheck.detail)
        }
        val headerCheck = McpControlValidation.validateHeaders(headers)
        if (headerCheck is McpControlValidation.Result.Reject) {
            return@Tool errEnv(headerCheck.error, headerCheck.detail)
        }
        val name = (nameCheck as McpControlValidation.Result.Ok).value
        val newConfig = buildConfig(
            id = serverId,
            transport = transport,
            name = name,
            url = rawUrl.trim(),
            enabled = enabled,
            headers = headers,
            existingTools = old.commonOptions.tools, // preserve known tools across update
            workspaceId = stdio?.workspaceId ?: "",
            command = stdio?.command ?: "",
            args = stdio?.args ?: emptyList(),
            cwd = stdio?.cwd ?: "",
            env = stdio?.env ?: emptyMap(),
            oauth = old.commonOptions.oauth,
        ).let { updated ->
            // Never send an old authorization token to a new endpoint; only reuse OAuth
            // client/authorization state when transport and server URL are unchanged.
            updated.withOAuthClearedIfEndpointChanged(old)
        }
        manager.removeClient(old)
        if (enabled) {
            manager.markNextConnectionHeadless(serverId, headless)
        }
        settingsStore.update { s ->
            s.copy(mcpServers = s.mcpServers.map { if (it.id == serverId) newConfig else it })
        }
        if (enabled) {
            settingsStore.awaitServerConfig(serverId) { it == newConfig }
            manager.addClient(newConfig, headless = headless)
            awaitTerminal(manager, serverId, timeoutSec * 1000L)
        }
        val finalConfig = settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId } ?: newConfig
        val finalStatus = manager.syncingStatus.value[serverId]
        if (finalStatus is McpStatus.Error) {
            // A failed update must not replace a previously working server configuration.
            val (kind, hint) = classifyMcpError(finalStatus.message)
            val safeError = McpApprovalRenderer.redactMessage(finalStatus.message)
            manager.removeClient(newConfig)
            // The restored config may be a stdio server or a loopback endpoint that is only
            // allowed in an interactive context (for example when a headless caller failed to
            // switch it to a remote HTTP URL). Reconnect it under the interactive policy so
            // rollback actually restores the previously working server instead of leaving it
            // permanently broken; headless calls still reject it at call time.
            val rollbackHeadless = headless && canConnectUnderHeadlessPolicy(old)
            if (old.commonOptions.enable) {
                manager.markNextConnectionHeadless(serverId, rollbackHeadless)
            }
            settingsStore.update { s ->
                s.copy(mcpServers = s.mcpServers.map { if (it.id == serverId) old else it })
            }
            // Wait briefly for the settings StateFlow to expose the restored config so the old
            // client can be reconnected deterministically (the settings-flow reconciler also
            // picks up the restored config as a fallback).
            val restoredVisible = settingsStore.awaitServerConfig(serverId) { it == old }
            if (old.commonOptions.enable && restoredVisible) {
                manager.addClient(old, headless = rollbackHeadless)
            }
            return@Tool errEnv(
                kind,
                "MCP update failed: $safeError. $hint Previous server configuration restored.",
                extra = mapOf(
                    "raw_error" to JsonPrimitive(safeError),
                    "name" to JsonPrimitive(old.commonOptions.name),
                    "url" to JsonPrimitive(
                        if (old is McpServerConfig.StdioTransportServer) {
                            McpApprovalRenderer.redactStdioCommand(old.command)
                        } else {
                            McpApprovalRenderer.redactDisplayUrl(old.serverUrl)
                        }
                    ),
                ),
            )
        }
        listOf(UIMessagePart.Text(serverViewEnvelope(finalConfig, finalStatus).toString()))
    },
)

fun mcpDeleteTool(
    settingsStore: SettingsStore,
    manager: McpManager,
    callerId: Uuid? = null,
): Tool = buildMcpDeleteTool(settingsStore, manager.asControlConnection(), callerId)

internal fun buildMcpDeleteTool(
    settingsStore: SettingsStore,
    manager: McpControlConnection,
    callerId: Uuid? = null,
): Tool = Tool(
    name = "mcp_delete",
    description = """
        Remove an MCP server. Disconnects the client, cancels any pending reconnect, and
        deletes the config from settings. The user's existing assistants will lose access
        to any tools that server exposed. Irreversible.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type", "string") }) },
            required = listOf("id"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = args.jsonObject
        val rawId = params["id"]?.jsonPrimitive?.contentOrNull
        val serverId = parseUuid(rawId)
            ?: return@Tool errEnv("invalid_id", "id is required and must be a valid UUID; got '$rawId'")
        val all = settingsStore.settingsFlow.value.mcpServers
        val old = all.firstOrNull { it.id == serverId }
            ?: return@Tool errEnv("unknown_mcp_server_id", "no MCP server registered with id $serverId")
        manager.removeClient(old)
        // Delete the config and every assistant reference in a single transactional update.
        settingsStore.update { s ->
            s.copy(
                mcpServers = s.mcpServers.filter { it.id != serverId },
                assistants = s.assistants.map { a ->
                    a.copy(mcpServers = a.mcpServers.filter { it != serverId }.toSet())
                },
            )
        }
        okEnv {
            put("deleted", true)
            put("id", serverId.toString())
            put("name", old.commonOptions.name)
        }
    },
)

fun mcpSetEnabledTool(
    settingsStore: SettingsStore,
    manager: McpManager,
    callerId: Uuid? = null,
    isHeadless: () -> Boolean,
): Tool = buildMcpSetEnabledTool(settingsStore, manager.asControlConnection(), callerId, isHeadless)

internal fun buildMcpSetEnabledTool(
    settingsStore: SettingsStore,
    manager: McpControlConnection,
    callerId: Uuid? = null,
    isHeadless: () -> Boolean,
): Tool = Tool(
    name = "mcp_set_enabled",
    description = """
        Toggle a server's enabled flag. Disabling tears down its client; enabling reconnects.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string") })
                put("enabled", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("id", "enabled"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = args.jsonObject
        val headless = isHeadless()
        val rawId = params["id"]?.jsonPrimitive?.contentOrNull
        val serverId = parseUuid(rawId)
            ?: return@Tool errEnv("invalid_id", "id is required and must be a valid UUID; got '$rawId'")
        val enabled = params["enabled"]?.jsonPrimitive?.booleanOrNull
            ?: return@Tool errEnv("invalid_enabled", "enabled is required and must be true/false")
        val all = settingsStore.settingsFlow.value.mcpServers
        val old = all.firstOrNull { it.id == serverId }
            ?: return@Tool errEnv("unknown_mcp_server_id", "no MCP server registered with id $serverId")
        // 与 mcp_add/mcp_update 一致: headless (定时任务/子代理/工作流) 下禁止启用 stdio
        // 本地进程 —— 它会无提示地拉起一个 workspace rootfs 内的进程
        if (enabled && old is McpServerConfig.StdioTransportServer && headless) {
            return@Tool errEnv(
                "stdio_requires_interactive",
                "stdio MCP servers require an interactive context (the user must be present); " +
                    "this call is running headless"
            )
        }
        if (enabled && old !is McpServerConfig.StdioTransportServer) {
            val urlCheck = McpUrlGuard.check(old.serverUrl, headless = headless)
            if (urlCheck is McpUrlGuard.Result.Reject) {
                return@Tool errEnv(urlCheck.error, urlCheck.detail)
            }
        }
        if (old.commonOptions.enable == enabled) {
            // No-op: still return the current view so the LLM knows.
            return@Tool listOf(
                UIMessagePart.Text(
                    serverViewEnvelope(old, manager.syncingStatus.value[serverId]).toString()
                )
            )
        }
        val newConfig = old.clone(commonOptions = old.commonOptions.copy(enable = enabled))
        if (enabled) {
            manager.markNextConnectionHeadless(serverId, headless)
        }
        settingsStore.update { s ->
            s.copy(mcpServers = s.mcpServers.map { if (it.id == serverId) newConfig else it })
        }
        // Manager's settings-flow collector will pick up the change and add/remove the
        // client. We don't await sync here — the call returns the post-write view.
        listOf(
            UIMessagePart.Text(
                serverViewEnvelope(newConfig, manager.syncingStatus.value[serverId]).toString()
            )
        )
    },
)

fun mcpTestTool(
    settingsStore: SettingsStore,
    manager: McpManager,
    callerId: Uuid? = null,
    isHeadless: () -> Boolean,
): Tool = buildMcpTestTool(settingsStore, manager.asControlConnection(), callerId, isHeadless)

internal fun buildMcpTestTool(
    settingsStore: SettingsStore,
    manager: McpControlConnection,
    callerId: Uuid? = null,
    isHeadless: () -> Boolean,
): Tool = Tool(
    name = "mcp_test",
    description = """
        Force a re-connect + tool re-sync for a server right now and report the result. Read-only
        from the user's perspective (no config change), but the connection is exercised.
        Useful as a poll companion to mcp_add when the initial sync is still running, and as
        a quick "is it really alive" check. Resets the per-server reconnect-backoff counter
        so the next failure starts at the lowest delay.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string") })
                put("wait_seconds", buildJsonObject { put("type", "integer") })
            },
            required = listOf("id"),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val headless = isHeadless()
        val rawId = params["id"]?.jsonPrimitive?.contentOrNull
        val serverId = parseUuid(rawId)
            ?: return@Tool errEnv("invalid_id", "id is required and must be a valid UUID; got '$rawId'")
        val timeoutSec = (params["wait_seconds"]?.jsonPrimitive?.intOrNull ?: DEFAULT_CONNECT_TIMEOUT_SECONDS)
            .coerceIn(1, MAX_CONNECT_TIMEOUT_SECONDS)
        val current = settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId }
            ?: return@Tool errEnv("unknown_mcp_server_id", "no MCP server registered with id $serverId")
        if (!current.commonOptions.enable) {
            return@Tool errEnv("server_disabled", "server '${current.commonOptions.name}' is disabled; enable it first with mcp_set_enabled")
        }
        if (current is McpServerConfig.StdioTransportServer && headless) {
            return@Tool errEnv(
                "stdio_requires_interactive",
                "stdio MCP servers require an interactive context (the user must be present); " +
                    "this call is running headless"
            )
        }
        if (current !is McpServerConfig.StdioTransportServer) {
            val urlCheck = McpUrlGuard.check(current.serverUrl, headless = headless)
            if (urlCheck is McpUrlGuard.Result.Reject) {
                return@Tool errEnv(urlCheck.error, urlCheck.detail)
            }
        }
        manager.markNextConnectionHeadless(serverId, headless)
        manager.forceResync(serverId, headless = headless)
        awaitTerminal(manager, serverId, timeoutSec * 1000L)
        val finalConfig = settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId } ?: current
        val finalStatus = manager.syncingStatus.value[serverId]
        listOf(UIMessagePart.Text(serverViewEnvelope(finalConfig, finalStatus).toString()))
    },
)

fun mcpListToolsTool(settingsStore: SettingsStore, callerId: Uuid?): Tool = Tool(
    name = "mcp_list_tools",
    description = """
        List the MCP tools exposed by one server (when id is provided), or aggregated across
        all enabled servers (when id is null/absent). Each entry includes server name + id,
        tool name, dispatchable_name (the exact name to pass when calling this tool -
        tool_name alone is not callable), enabled_for_assistant (false means this server is
        connected and listed but not wired up for you - use mcp_add or ask the user to enable
        it in Settings before calling), whether it requires approval, and (when the server
        supplied one) the tool's input_schema describing its argument shape.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string") })
            },
            required = emptyList(),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val rawId = params["id"]?.jsonPrimitive?.contentOrNull
        val settings = settingsStore.settingsFlow.value
        val all = settings.mcpServers
        val targets = if (rawId.isNullOrBlank()) {
            all.filter { it.commonOptions.enable }
        } else {
            val serverId = parseUuid(rawId)
                ?: return@Tool errEnv("invalid_id", "id is required and must be a valid UUID; got '$rawId'")
            val one = all.firstOrNull { it.id == serverId }
                ?: return@Tool errEnv("unknown_mcp_server_id", "no MCP server registered with id $serverId")
            listOf(one)
        }
        // #88: same resolution as mcp_list / McpManager.getAllAvailableTools(). Not-enabled
        // servers stay in the listing (kept above, unchanged) — this only adds the flag so
        // the gap is diagnosable rather than filtering it away.
        val assistantServerIds = settings.callingAssistantMcpServers(callerId)
        val arr = buildJsonArray {
            for (server in targets) {
                val enabledForAssistant = isEnabledForAssistant(server.id, assistantServerIds)
                for (tool in server.commonOptions.tools) {
                    addJsonObject {
                        put("server_id", server.id.toString())
                        put("server_name", server.commonOptions.name)
                        put("tool_name", tool.name)
                        // The name to actually call this tool by — built by the exact same
                        // helper the registration path uses, so a model can never end up
                        // with a name that was never offered (#88).
                        put("dispatchable_name", buildMcpToolName(server.id, server.commonOptions.name, tool.name))
                        put("enabled_for_assistant", enabledForAssistant)
                        put("description", tool.description ?: "")
                        put("enabled", tool.enable)
                        put("needs_approval", tool.needsApproval)
                        // Pass the MCP server's per-tool inputSchema through so the LLM
                        // can see each tool's argument shape. Omitted when the server
                        // didn't supply one.
                        inputSchemaJson(tool.inputSchema)?.let { put("input_schema", it) }
                    }
                }
            }
        }
        listOf(UIMessagePart.Text(buildJsonObject { put("tools", arr) }.toString()))
    },
)

fun mcpSetToolApprovalTool(
    settingsStore: SettingsStore,
    callerId: Uuid? = null,
): Tool = Tool(
    name = "mcp_set_tool_approval",
    description = """
        Set the needsApproval flag on a single MCP tool exposed by a given server. Useful
        for marking specific tools as side-effecting on a server whose tool list is
        otherwise read-only — without flipping approval for every other call.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("server_id", buildJsonObject { put("type", "string") })
                put("tool_name", buildJsonObject { put("type", "string") })
                put("needs_approval", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("server_id", "tool_name", "needs_approval"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = args.jsonObject
        val rawServerId = params["server_id"]?.jsonPrimitive?.contentOrNull
        val serverId = parseUuid(rawServerId)
            ?: return@Tool errEnv("invalid_id", "server_id is required and must be a valid UUID; got '$rawServerId'")
        val toolName = params["tool_name"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool errEnv("invalid_tool_name", "tool_name is required")
        val needs = params["needs_approval"]?.jsonPrimitive?.booleanOrNull
            ?: return@Tool errEnv("invalid_needs_approval", "needs_approval is required (true/false)")
        val all = settingsStore.settingsFlow.value.mcpServers
        val server = all.firstOrNull { it.id == serverId }
            ?: return@Tool errEnv("unknown_mcp_server_id", "no MCP server registered with id $serverId")
        val tool = server.commonOptions.tools.firstOrNull { it.name == toolName }
            ?: return@Tool errEnv(
                "unknown_tool_name",
                "server '${server.commonOptions.name}' does not currently expose a tool named '$toolName'"
            )
        if (tool.needsApproval == needs) {
            return@Tool okEnv {
                put("server_id", serverId.toString())
                put("tool_name", toolName)
                put("needs_approval", needs)
                put("changed", false)
            }
        }
        val newServer = server.clone(
            commonOptions = server.commonOptions.copy(
                tools = server.commonOptions.tools.map { t ->
                    if (t.name == toolName) t.copy(needsApproval = needs) else t
                }
            )
        )
        settingsStore.update { s ->
            s.copy(mcpServers = s.mcpServers.map { if (it.id == serverId) newServer else it })
        }
        okEnv {
            put("server_id", serverId.toString())
            put("tool_name", toolName)
            put("needs_approval", needs)
            put("changed", true)
        }
    },
)
