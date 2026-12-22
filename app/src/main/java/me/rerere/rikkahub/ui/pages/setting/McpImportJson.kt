package me.rerere.rikkahub.ui.pages.setting

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal sealed interface McpImportIssue {
    data class Parse(val message: String) : McpImportIssue
    data object MissingServers : McpImportIssue
    data object NoValidConfig : McpImportIssue
    data class EntryNotObject(val name: String) : McpImportIssue
    data class InvalidName(val name: String) : McpImportIssue
    data class DuplicateName(val name: String) : McpImportIssue
    data class UnsupportedTransport(val name: String, val type: String) : McpImportIssue
    data class UrlRequired(val name: String, val type: String) : McpImportIssue
    data class InvalidUrl(val name: String, val url: String) : McpImportIssue
    data class WorkspaceRequired(val name: String) : McpImportIssue
    data class WorkspaceNotFound(val name: String, val workspaceId: String) : McpImportIssue
    data class CommandRequired(val name: String) : McpImportIssue
    data class InvalidFields(val name: String, val message: String) : McpImportIssue
}

internal data class McpImportParseResult(
    val configs: List<McpServerConfig>,
    val issues: List<McpImportIssue>,
)

internal enum class McpValueError {
    BlankKey,
    DuplicateKey,
    InvalidHeaderName,
    ControlCharacter,
    TooManyEntries,
}

private const val MAX_MCP_NAME_LENGTH = 60
private const val MAX_HEADERS = 32
private const val MAX_ENV = 32

internal fun isValidMcpName(name: String): Boolean =
    name.isNotEmpty() &&
        name.length <= MAX_MCP_NAME_LENGTH &&
        name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }

internal fun isValidMcpHttpUrl(url: String): Boolean {
    if (url.isBlank() || url.any { it.isWhitespace() || it.isISOControl() }) return false
    val parsed = url.toHttpUrlOrNull() ?: return false
    return parsed.scheme == "http" || parsed.scheme == "https"
}

private fun isHeaderTokenChar(ch: Char): Boolean =
    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch in "!#$%&'*+-.^_`|~"

internal fun containsMcpControlChar(value: String, allowTab: Boolean): Boolean {
    for (ch in value) {
        val code = ch.code
        if (code == 0x7F) return true
        if (code < 0x20) {
            if (allowTab && code == 0x09) continue
            return true
        }
    }
    return false
}

internal fun validateMcpHeaderEntries(entries: List<Pair<String, String>>): McpValueError? {
    if (entries.size > MAX_HEADERS) return McpValueError.TooManyEntries
    val seen = mutableSetOf<String>()
    for ((name, value) in entries) {
        if (name.isBlank()) return McpValueError.BlankKey
        if (!name.all(::isHeaderTokenChar)) return McpValueError.InvalidHeaderName
        if (containsMcpControlChar(name, allowTab = false) || containsMcpControlChar(value, allowTab = true)) {
            return McpValueError.ControlCharacter
        }
        if (!seen.add(name.lowercase())) return McpValueError.DuplicateKey
    }
    return null
}

internal fun validateMcpEnvEntries(entries: List<Pair<String, String>>): McpValueError? {
    if (entries.size > MAX_ENV) return McpValueError.TooManyEntries
    val seen = mutableSetOf<String>()
    for ((key, value) in entries) {
        if (key.isBlank()) return McpValueError.BlankKey
        if (containsMcpControlChar(key, allowTab = false) || containsMcpControlChar(value, allowTab = true)) {
            return McpValueError.ControlCharacter
        }
        if (!seen.add(key)) return McpValueError.DuplicateKey
    }
    return null
}

/**
 * Keys are trimmed when the env editor persists, so validate both the raw draft (to catch
 * control chars/blank keys) and the normalized form (to catch `FOO` / ` FOO` collisions).
 */
internal fun normalizeMcpEnvEntries(entries: List<Pair<String, String>>): List<Pair<String, String>> =
    entries.map { (key, value) -> key.trim() to value }

internal fun validateMcpEnvDraft(entries: List<Pair<String, String>>): McpValueError? =
    validateMcpEnvEntries(entries) ?: validateMcpEnvEntries(normalizeMcpEnvEntries(entries))

/** Returns the normalized env map, or null if the draft would silently merge/drop entries. */
internal fun buildMcpEnvMap(entries: List<Pair<String, String>>): Map<String, String>? {
    if (validateMcpEnvDraft(entries) != null) return null
    val normalized = LinkedHashMap<String, String>()
    normalizeMcpEnvEntries(entries).forEach { (key, value) -> normalized[key] = value }
    return normalized
}

internal class McpJsonImporter(
    private val defaultWorkspaceId: String? = null,
    private val validWorkspaceIds: Set<String>? = null,
    private val existingNames: Set<String> = emptySet(),
) {
    private val json = Json { prettyPrint = true }

    fun parse(rawJson: String): McpImportParseResult {
        val root = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrElse {
            return McpImportParseResult(emptyList(), listOf(McpImportIssue.Parse(it.message ?: "?")))
        }
        val serversElement = root["mcpServers"] ?: return McpImportParseResult(
            emptyList(),
            listOf(McpImportIssue.MissingServers),
        )
        val servers = runCatching { serversElement.jsonObject }.getOrElse {
            return McpImportParseResult(emptyList(), listOf(McpImportIssue.MissingServers))
        }
        val configs = mutableListOf<McpServerConfig>()
        val issues = mutableListOf<McpImportIssue>()
        val seenNames = existingNames.mapTo(mutableSetOf()) { it.trim().lowercase() }

        for ((rawName, element) in servers.entries) {
            val name = rawName.trim()
            if (!isValidMcpName(name)) {
                issues += McpImportIssue.InvalidName(rawName)
                continue
            }
            val normalizedName = name.lowercase()
            if (normalizedName in seenNames) {
                issues += McpImportIssue.DuplicateName(name)
                continue
            }

            val parsed = runCatching { parseEntry(name, element) }
            parsed.onSuccess { outcome ->
                when (outcome) {
                    is EntryOutcome.Success -> {
                        // Only a successfully validated entry reserves its name; a failed entry
                        // must not block a later valid entry with the same name from importing.
                        seenNames.add(normalizedName)
                        configs += outcome.config
                    }
                    is EntryOutcome.Failure -> issues += outcome.issue
                }
            }.onFailure { err ->
                issues += McpImportIssue.InvalidFields(name, err.message ?: err.javaClass.simpleName)
            }
        }
        return McpImportParseResult(configs, issues)
    }

    fun export(configs: List<McpServerConfig>): String {
        val root = buildJsonObject {
            put("mcpServers", buildJsonObject {
                configs.forEach { config ->
                    val name = config.commonOptions.name.ifBlank { config.id.toString() }
                    put(name, buildJsonObject {
                        put("enabled", JsonPrimitive(config.commonOptions.enable))
                        when (config) {
                            is McpServerConfig.SseTransportServer -> {
                                put("type", JsonPrimitive("sse"))
                                put("url", JsonPrimitive(config.url))
                            }
                            is McpServerConfig.StreamableHTTPServer -> {
                                put("type", JsonPrimitive("streamable_http"))
                                put("url", JsonPrimitive(config.url))
                            }
                            is McpServerConfig.StdioTransportServer -> {
                                put("type", JsonPrimitive("stdio"))
                                put("workspace_id", JsonPrimitive(config.workspaceId))
                                put("command", JsonPrimitive(config.command))
                                if (config.args.isNotEmpty()) {
                                    put("args", buildJsonArray { config.args.forEach { add(JsonPrimitive(it)) } })
                                }
                                if (config.cwd.isNotBlank()) put("cwd", JsonPrimitive(config.cwd))
                                if (config.env.isNotEmpty()) {
                                    put("env", buildJsonObject {
                                        config.env.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
                                    })
                                }
                            }
                        }
                        if (config.commonOptions.headers.isNotEmpty()) {
                            put("headers", buildJsonObject {
                                config.commonOptions.headers.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
                            })
                        }
                        // Tool-level user configuration (enable / approval) survives a round trip.
                        // Server-derived metadata (description / inputSchema) and OAuth credentials
                        // are intentionally not part of the portable export: metadata is refreshed
                        // on reconnect and OAuth tokens/client secrets must not leave the device.
                        if (config.commonOptions.tools.isNotEmpty()) {
                            put("tools", buildJsonArray {
                                config.commonOptions.tools.forEach { tool ->
                                    add(buildJsonObject {
                                        put("name", JsonPrimitive(tool.name))
                                        put("enabled", JsonPrimitive(tool.enable))
                                        put("needs_approval", JsonPrimitive(tool.needsApproval))
                                    })
                                }
                            })
                        }
                    })
                }
            })
        }
        return root.toString()
    }

    private sealed interface EntryOutcome {
        data class Success(val config: McpServerConfig) : EntryOutcome
        data class Failure(val issue: McpImportIssue) : EntryOutcome
    }

    private fun parseEntry(name: String, element: JsonElement): EntryOutcome {
        val obj = element.jsonObject
        val headers = parseKeyValueObject(obj["headers"], isHeader = true)
        val enabled = parseOptionalBoolean(obj["enabled"] ?: obj["enable"], "enabled", default = true)
        val tools = parseTools(obj["tools"])
        val type = obj["type"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: when {
                obj["command"] != null -> "stdio"
                obj["url"] != null -> "streamable_http"
                else -> "streamable_http"
            }
        val commonOptions = McpCommonOptions(
            enable = enabled,
            name = name,
            headers = headers,
            tools = tools,
        )
        return when (type) {
            "sse", "streamable_http" -> {
                val url = obj["url"]?.jsonPrimitive?.contentOrNull?.trim() ?: ""
                if (url.isBlank()) return EntryOutcome.Failure(McpImportIssue.UrlRequired(name, type))
                if (!isValidMcpHttpUrl(url)) return EntryOutcome.Failure(McpImportIssue.InvalidUrl(name, url))
                val config = if (type == "sse") {
                    McpServerConfig.SseTransportServer(commonOptions = commonOptions, url = url)
                } else {
                    McpServerConfig.StreamableHTTPServer(commonOptions = commonOptions, url = url)
                }
                EntryOutcome.Success(config)
            }
            "stdio" -> {
                val workspaceId = (
                    obj["workspace_id"]?.jsonPrimitive?.contentOrNull
                        ?: obj["workspaceId"]?.jsonPrimitive?.contentOrNull
                    )?.trim().orEmpty().ifBlank { defaultWorkspaceId.orEmpty() }
                val command = obj["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (workspaceId.isBlank()) return EntryOutcome.Failure(McpImportIssue.WorkspaceRequired(name))
                if (validWorkspaceIds != null && workspaceId !in validWorkspaceIds) {
                    return EntryOutcome.Failure(McpImportIssue.WorkspaceNotFound(name, workspaceId))
                }
                if (command.isBlank()) return EntryOutcome.Failure(McpImportIssue.CommandRequired(name))
                val args = parseStringArray(obj["args"])
                val envEntries = parseKeyValueEntries(obj["env"])
                if (validateMcpEnvEntries(envEntries) != null) {
                    return EntryOutcome.Failure(
                        McpImportIssue.InvalidFields(name, "invalid environment variables")
                    )
                }
                val cwd = obj["cwd"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (containsMcpControlChar(command, allowTab = false) ||
                    args.any { containsMcpControlChar(it, allowTab = false) } ||
                    containsMcpControlChar(cwd, allowTab = false) ||
                    envEntries.any { (k, v) ->
                        containsMcpControlChar(k, allowTab = false) || containsMcpControlChar(v, allowTab = true)
                    }
                ) {
                    return EntryOutcome.Failure(
                        McpImportIssue.InvalidFields(name, "control characters are not allowed")
                    )
                }
                EntryOutcome.Success(
                    McpServerConfig.StdioTransportServer(
                        commonOptions = commonOptions,
                        workspaceId = workspaceId,
                        command = command,
                        args = args,
                        cwd = cwd,
                        env = envEntries.toMap(),
                    )
                )
            }
            else -> EntryOutcome.Failure(McpImportIssue.UnsupportedTransport(name, type))
        }
    }

    private fun parseOptionalBoolean(element: JsonElement?, field: String, default: Boolean): Boolean {
        if (element == null || element is JsonNull) return default
        val primitive = element.jsonPrimitive
        return primitive.booleanOrNull ?: error("$field must be a boolean")
    }

    private fun parseTools(element: JsonElement?): List<McpTool> {
        if (element == null || element is JsonNull) return emptyList()
        val array = element.jsonArray
        val seen = mutableSetOf<String>()
        return array.mapIndexed { index, toolElement ->
            val toolObj = runCatching { toolElement.jsonObject }.getOrElse {
                error("tools[$index] must be an object")
            }
            val nameElement = toolObj["name"]
            if (nameElement == null || nameElement is JsonNull) {
                error("tools[$index].name is required")
            }
            val namePrimitive = nameElement.jsonPrimitive
            if (!namePrimitive.isString) {
                error("tools[$index].name must be a string")
            }
            val toolName = namePrimitive.content.trim()
            if (toolName.isBlank()) {
                error("tools[$index].name is required")
            }
            if (containsMcpControlChar(toolName, allowTab = false)) {
                error("tools[$index].name contains control characters")
            }
            if (!seen.add(toolName)) {
                error("duplicate tool name: $toolName")
            }
            val toolEnabled = parseOptionalBoolean(
                toolObj["enabled"] ?: toolObj["enable"],
                "tools[$index].enabled",
                default = true,
            )
            val needsApproval = parseOptionalBoolean(
                toolObj["needs_approval"] ?: toolObj["needsApproval"],
                "tools[$index].needs_approval",
                default = false,
            )
            McpTool(
                enable = toolEnabled,
                name = toolName,
                needsApproval = needsApproval,
            )
        }
    }

    private fun parseKeyValueObject(element: JsonElement?, isHeader: Boolean): List<Pair<String, String>> {
        return parseKeyValueEntries(element).also { entries ->
            val error = if (isHeader) validateMcpHeaderEntries(entries) else validateMcpEnvEntries(entries)
            if (error != null) error("invalid ${if (isHeader) "headers" else "environment"} fields")
        }
    }

    private fun parseKeyValueEntries(element: JsonElement?): List<Pair<String, String>> {
        if (element == null) return emptyList()
        return element.jsonObject.entries.map { (k, v) -> k to (v.jsonPrimitive.contentOrNull ?: "") }
    }

    private fun parseStringArray(element: JsonElement?): List<String> {
        if (element == null) return emptyList()
        val array: JsonArray = element.jsonArray
        return array.map { it.jsonPrimitive.contentOrNull ?: "" }
    }
}
