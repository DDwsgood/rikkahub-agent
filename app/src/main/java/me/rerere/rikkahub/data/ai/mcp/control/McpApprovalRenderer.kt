package me.rerere.rikkahub.data.ai.mcp.control

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Approval-prompt body renderer for the mcp_* tools.
 *
 * The default prompt path serialises the raw args JSON into a `<pre>` block — for
 * mcp_add and mcp_update that would expose Authorization tokens, API keys, and cookies
 * verbatim to whoever is reading the prompt (in-app dialog or Telegram chat). Spec
 * 2026-05-05-mcp-control-design §6 + §"Approval prompt rendering" require these prompts
 * to use [McpHeaderRedactor] before display.
 *
 * The renderer returns plain text (no HTML / Compose). Each calling surface decides how
 * to escape and present it — Telegram wraps in `<pre>` after HTML-escaping, the in-app
 * approval card renders it as a `Text` block.
 *
 * Returns null when the tool isn't an MCP tool that needs custom rendering — callers
 * fall back to the generic args display.
 */
object McpApprovalRenderer {

    fun render(toolName: String, args: JsonObject): String? = when (toolName) {
        "mcp_add" -> renderAdd(args)
        "mcp_update" -> renderUpdate(args)
        "mcp_delete" -> renderDelete(args)
        "mcp_set_enabled" -> renderSetEnabled(args)
        "mcp_set_tool_approval" -> renderSetToolApproval(args)
        else -> null
    }

    private fun renderAdd(args: JsonObject): String {
        val name = args["name"]?.jsonPrimitive?.contentOrNull ?: "(unnamed)"
        val rawTransport = args["transport"]?.jsonPrimitive?.contentOrNull?.trim()
        val transport = rawTransport?.takeIf { it.isNotEmpty() } ?: "(unknown)"
        val enabled = args["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val headers = parseHeadersForDisplay(args)
        return buildString {
            append("Add MCP server \"$name\"\n\n")
            append("Transport: ").append(transport).append('\n')
            if (transport.equals("stdio", ignoreCase = true)) {
                appendStdioBlock(this, args)
            } else {
                append("URL: ").append(redactDisplayText(args["url"]?.jsonPrimitive?.contentOrNull ?: "(no url)")).append('\n')
            }
            appendHeadersBlock(this, headers)
            append("\nEnabled: ${if (enabled) "yes" else "no"}")
        }
    }

    private fun renderUpdate(args: JsonObject): String {
        val name = args["name"]?.jsonPrimitive?.contentOrNull ?: "(unnamed)"
        val rawTransport = args["transport"]?.jsonPrimitive?.contentOrNull?.trim()
        val transport = rawTransport?.takeIf { it.isNotEmpty() } ?: "(unknown)"
        val enabled = args["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
        val headers = parseHeadersForDisplay(args)
        return buildString {
            append("Update MCP server \"$name\"\n\n")
            append("Transport: ").append(transport).append('\n')
            if (transport.equals("stdio", ignoreCase = true)) {
                appendStdioBlock(this, args)
            } else {
                append("URL: ").append(redactDisplayText(args["url"]?.jsonPrimitive?.contentOrNull ?: "(no url)")).append('\n')
            }
            appendHeadersBlock(this, headers)
            append("\nEnabled: ${if (enabled) "yes" else "no"}")
        }
    }

    /**
     * stdio 审批块: 展示 workspace/command/args/cwd, 环境变量只列 key, 值一律 `***`
     * (与 header 脱敏同一策略 — 值会随配置持久化, 但绝不能出现在审批提示里)。
     */
    private fun appendStdioBlock(out: StringBuilder, args: JsonObject) {
        val workspaceId = args["workspace_id"]?.jsonPrimitive?.contentOrNull ?: "(none)"
        val command = args["command"]?.jsonPrimitive?.contentOrNull ?: "(none)"
        val argsList = runCatching { args["args"]?.jsonArray }.getOrNull()
        val cwd = args["cwd"]?.jsonPrimitive?.contentOrNull
        val envObj = runCatching { args["env"]?.jsonObject }.getOrNull()
        out.append("Workspace: ").append(workspaceId).append('\n')
        out.append("Command: ").append(redactStdioCommand(command))
        if (!argsList.isNullOrEmpty()) {
            out.append("\nArgs:")
            var previousArg: String? = null
            argsList.forEach { arg ->
                val raw = arg.jsonPrimitive.contentOrNull ?: ""
                val rendered = redactStdioArg(raw, previousArg)
                out.append("\n  ").append(rendered)
                previousArg = raw
            }
        }
        if (!cwd.isNullOrBlank()) {
            out.append("\nWorking dir: ").append(redactDisplayText(cwd))
        }
        if (!envObj.isNullOrEmpty()) {
            out.append("\nEnv:")
            envObj.keys.sorted().forEach { key ->
                out.append("\n  ").append(key).append(" = ***")
            }
        }
        out.append('\n')
    }

    private fun renderDelete(args: JsonObject): String {
        val id = args["id"]?.jsonPrimitive?.contentOrNull ?: "(unknown)"
        return "Delete MCP server (id $id)\n\nThis will disconnect the server and remove all of its tools from the assistant."
    }

    private fun renderSetEnabled(args: JsonObject): String {
        val id = args["id"]?.jsonPrimitive?.contentOrNull ?: "(unknown)"
        val enabled = args["enabled"]?.jsonPrimitive?.booleanOrNull
        val verb = when (enabled) {
            true -> "Enable"
            false -> "Disable"
            null -> "Toggle"
        }
        return "$verb MCP server (id $id)"
    }

    private fun renderSetToolApproval(args: JsonObject): String {
        val serverId = args["server_id"]?.jsonPrimitive?.contentOrNull ?: "(unknown)"
        val toolName = args["tool_name"]?.jsonPrimitive?.contentOrNull ?: "(unknown)"
        val needs = args["needs_approval"]?.jsonPrimitive?.booleanOrNull
        val verb = when (needs) {
            true -> "Require approval"
            false -> "Drop approval requirement"
            null -> "Update approval flag"
        }
        return "$verb for tool \"$toolName\" on MCP server (id $serverId)"
    }

    private fun parseHeadersForDisplay(args: JsonObject): List<Pair<String, String>> {
        val arr = runCatching { args["headers"]?.jsonArray }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { entry ->
            val obj = runCatching { entry.jsonObject }.getOrNull() ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val value = obj["value"]?.jsonPrimitive?.contentOrNull ?: ""
            name to value
        }
    }

    private val SENSITIVE_NAME_REGEX = Regex(
        "(?:token|secret|pass(?:word)?|api[_-]?key|credential|authorization|cookie|signature|access[_-]?key|(?:^|[^a-z0-9])key(?:$|[^a-z0-9]))",
        RegexOption.IGNORE_CASE,
    )

    private val COMMAND_TOKEN_REGEX = Regex("""\S+|\s+""")

    /**
     * Redact sensitive stdio argv values using the same rules as the approval renderer:
     * a hidden value after a sensitive flag (`--token SECRET`), `--api-key=SECRET`, and
     * generic bearer/assignment/URL-query secrets. Non-sensitive flags stay readable.
     */
    fun redactStdioArgs(args: List<String>): List<String> {
        val out = ArrayList<String>(args.size)
        var previousArg: String? = null
        for (arg in args) {
            out += redactStdioArg(arg, previousArg)
            previousArg = arg
        }
        return out
    }

    /** Redact credentials/query secrets embedded in a URL before display to the user/LLM. */
    fun redactDisplayUrl(raw: String): String = redactDisplayText(raw)

    /** Redact secrets embedded in a single stdio command string while preserving layout. */
    fun redactStdioCommand(command: String): String {
        if (command.isEmpty()) return command
        val out = StringBuilder(command.length)
        var previousToken: String? = null
        for (token in COMMAND_TOKEN_REGEX.findAll(command)) {
            val raw = token.value
            if (raw.all { it.isWhitespace() }) {
                out.append(raw)
            } else {
                out.append(redactStdioArg(raw, previousToken))
                previousToken = raw
            }
        }
        return out.toString()
    }

    private fun redactStdioArg(arg: String, previousArg: String?): String {
        if (previousArg != null && previousArg.startsWith("-") &&
            SENSITIVE_NAME_REGEX.containsMatchIn(previousArg.removePrefix("-").substringBefore('='))
        ) {
            return "***"
        }
        if (arg.startsWith("-") && '=' in arg) {
            val flag = arg.substringBefore('=')
            if (SENSITIVE_NAME_REGEX.containsMatchIn(flag)) {
                return "$flag=***"
            }
        }
        return redactDisplayText(arg)
    }

    private val URL_IN_TEXT_REGEX = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    /**
     * Redact every URL's userinfo/query secrets plus generic token/key assignments in a
     * free-form message (connection errors, config display, approval prompts, ...).
     */
    fun redactMessage(raw: String): String {
        if (raw.isEmpty()) return raw
        val urlRedacted = URL_IN_TEXT_REGEX.replace(raw) { match ->
            redactSensitiveQueryParams(match.value)
        }
        return me.rerere.rikkahub.data.ai.approval.redactReviewText(urlRedacted)
    }

    private fun redactDisplayText(raw: String): String = redactMessage(raw)

    private fun redactSensitiveQueryParams(raw: String): String {
        val schemeEnd = raw.indexOf("://")
        val cleaned = if (schemeEnd >= 0) {
            val authorityStart = schemeEnd + 3
            val queryStart = raw.indexOf('?', startIndex = authorityStart).let { if (it < 0) raw.length else it }
            val fragmentStart = raw.indexOf('#', startIndex = authorityStart).let { if (it < 0) raw.length else it }
            val pathStart = raw.indexOf('/', startIndex = authorityStart).let { if (it < 0) raw.length else it }
            val authorityEnd = minOf(pathStart, queryStart, fragmentStart)
            val at = raw.indexOf('@', startIndex = authorityStart)
            if (at in authorityStart until authorityEnd) {
                raw.substring(0, authorityStart) + "***@" + raw.substring(at + 1)
            } else raw
        } else raw
        val queryStart = cleaned.indexOf('?')
        if (queryStart < 0) return cleaned
        val fragmentStart = cleaned.indexOf('#', startIndex = queryStart).let { if (it < 0) cleaned.length else it }
        val query = cleaned.substring(queryStart + 1, fragmentStart)
        val redactedQuery = query.split('&').joinToString("&") { pair ->
            val separator = pair.indexOf('=')
            if (separator < 0) pair else {
                val name = pair.substring(0, separator)
                val decodedName = runCatching {
                    java.net.URLDecoder.decode(name, "UTF-8")
                }.getOrDefault(name)
                val value = pair.substring(separator + 1)
                if (SENSITIVE_NAME_REGEX.containsMatchIn(decodedName) ||
                    SENSITIVE_NAME_REGEX.containsMatchIn(value)
                ) {
                    "$name=***"
                } else {
                    pair
                }
            }
        }
        return cleaned.substring(0, queryStart + 1) + redactedQuery + cleaned.substring(fragmentStart)
    }

    private fun appendHeadersBlock(out: StringBuilder, headers: List<Pair<String, String>>) {
        if (headers.isEmpty()) {
            out.append("Headers: (none)\n")
            return
        }
        out.append("Headers:\n")
        for ((name, value) in McpHeaderRedactor.redactHeaders(headers)) {
            out.append("  ").append(name).append(": ").append(value).append('\n')
        }
        val (sensitive, plain) = McpHeaderRedactor.classify(headers)
        out.append("(")
        out.append(sensitive).append(" secret header").append(if (sensitive == 1) "" else "s")
        out.append(", ")
        out.append(plain).append(" plain")
        out.append(")\n")
    }
}
