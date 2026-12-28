package me.rerere.rikkahub.data.ai.tools

import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.QuickJSContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.quickjs.QuickJSInterrupt
import me.rerere.common.quickjs.QuickJSInterruptHandle
import me.rerere.rikkahub.data.ai.approval.ToolApprovalDecision
import me.rerere.rikkahub.utils.JsonInstant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

const val CODE_MODE_TOOL_NAME = "code_mode"
const val CODE_MODE_CALLS_METADATA_KEY = "code_mode_calls"
private const val CODE_MODE_TIMEOUT_MS = 60_000L
private const val CODE_MODE_MAX_TOOL_CALLS = 50
private const val CODE_MODE_MAX_BATCH_CALLS = 25
private const val CODE_MODE_MAX_BATCH_CONCURRENCY = 8
private const val CODE_MODE_HEAP_LIMIT_BYTES = 64 * 1024 * 1024
private const val CODE_MODE_STACK_LIMIT_BYTES = 512 * 1024
private const val CODE_MODE_MAX_LOG_ENTRIES = 200
private const val CODE_MODE_MAX_LOG_ENTRY_CHARS = 2_000
private const val CODE_MODE_MAX_LOG_TOTAL_CHARS = 30_000
private const val CODE_MODE_MAX_RESULT_PAYLOAD_CHARS = 256 * 1024
private const val CODE_MODE_MAX_TRACE_STRING_CHARS = 200

private val CODE_MODE_SENSITIVE_ARG_TOKENS = listOf(
    "password",
    "passwd",
    "secret",
    "token",
    "api_key",
    "apikey",
    "auth",
    "credential",
    "private_key",
    "cookie",
    "header",
)
private val CODE_MODE_SENSITIVE_NAME_REGEX = Regex(
    "(?:pass(?:word)?|secret|token|credential|cookie|authorization|api[_-]?key|private[_-]?key|auth|(?:^|[^a-z0-9])key(?:$|[^a-z0-9]))",
    RegexOption.IGNORE_CASE,
)
private val CODE_MODE_ENV_KEYS = setOf("env", "environment", "variables")

internal fun redactCodeModeTraceArgs(args: JsonObject): JsonObject =
    JsonObject(args.mapValues { (key, value) -> redactCodeModeTraceValue(key, value) })

private fun isCodeModeSensitiveKey(key: String): Boolean {
    val lower = key.lowercase()
    return CODE_MODE_SENSITIVE_ARG_TOKENS.any { it in lower } ||
        CODE_MODE_SENSITIVE_NAME_REGEX.containsMatchIn(key)
}

private fun redactCodeModeTraceValue(key: String?, value: JsonElement): JsonElement {
    if (key != null && isCodeModeSensitiveKey(key)) return JsonPrimitive("***")
    if (key != null && key.lowercase() in CODE_MODE_ENV_KEYS) {
        return when (value) {
            is JsonObject -> JsonObject(value.mapValues { JsonPrimitive("***") })
            is JsonArray -> JsonArray(value.map { JsonPrimitive("***") })
            else -> redactCodeModeTraceValue(null, value)
        }
    }
    return when (value) {
        is JsonObject -> {
            val headerName = (value["name"] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
            val sensitiveHeaderObject = headerName != null && isCodeModeSensitiveKey(headerName)
            JsonObject(value.mapValues { (childKey, childValue) ->
                if (sensitiveHeaderObject && childKey == "value") {
                    JsonPrimitive("***")
                } else {
                    redactCodeModeTraceValue(childKey, childValue)
                }
            })
        }

        is JsonArray -> JsonArray(value.map { redactCodeModeTraceValue(null, it) })
        is JsonPrimitive -> if (value.isString) {
            JsonPrimitive(redactCodeModeTraceString(value.content))
        } else {
            value
        }

        JsonNull -> JsonNull
    }
}

private fun redactCodeModeTraceString(raw: String): String {
    val urlSafe = redactCodeModeUrlTokens(raw)
    val redacted = me.rerere.rikkahub.data.ai.approval.redactReviewText(urlSafe)
    return if (redacted.length > CODE_MODE_MAX_TRACE_STRING_CHARS) {
        redacted.take(CODE_MODE_MAX_TRACE_STRING_CHARS) + "…"
    } else {
        redacted
    }
}

private fun redactCodeModeUrlTokens(raw: String): String {
    val schemeEnd = raw.indexOf("://")
    if (schemeEnd < 0) return raw
    val authorityStart = schemeEnd + 3
    val queryStartRaw = raw.indexOf('?', startIndex = authorityStart).let { if (it < 0) raw.length else it }
    val fragmentStartRaw = raw.indexOf('#', startIndex = authorityStart).let { if (it < 0) raw.length else it }
    val pathStart = raw.indexOf('/', startIndex = authorityStart).let { if (it < 0) raw.length else it }
    val authorityEnd = minOf(pathStart, queryStartRaw, fragmentStartRaw)
    val at = raw.indexOf('@', startIndex = authorityStart)
    val cleaned = if (at in authorityStart until authorityEnd) {
        raw.substring(0, authorityStart) + "***@" + raw.substring(at + 1)
    } else raw
    val queryStart = cleaned.indexOf('?')
    if (queryStart < 0) return cleaned
    val fragmentStart = cleaned.indexOf('#', startIndex = queryStart).let { if (it < 0) cleaned.length else it }
    val query = cleaned.substring(queryStart + 1, fragmentStart)
    val redactedQuery = query.split('&').joinToString("&") { pair ->
        val separator = pair.indexOf('=')
        if (separator < 0) pair else {
            val name = pair.substring(0, separator)
            val value = pair.substring(separator + 1)
            val decodedName = runCatching { java.net.URLDecoder.decode(name, "UTF-8") }
                .getOrDefault(name)
            if (CODE_MODE_SENSITIVE_NAME_REGEX.containsMatchIn(decodedName) ||
                CODE_MODE_SENSITIVE_NAME_REGEX.containsMatchIn(value)
            ) {
                "$name=***"
            } else {
                pair
            }
        }
    }
    return cleaned.substring(0, queryStart + 1) + redactedQuery + cleaned.substring(fragmentStart)
}

/**
 * Formats a recorded codemode tool invocation in opencode style:
 * `tool_name [key1=val1, key2=val2]` (or just `tool_name` when args is empty).
 */
internal fun formatCodeModeInvocationSummary(toolName: String, args: JsonObject): String {
    if (args.isEmpty()) return toolName
    val parts = args.entries.take(5).mapNotNull { (k, v) ->
        val raw = when (v) {
            is JsonPrimitive -> v.content.replace(Regex("\\s+"), " ").trim()
            is JsonArray -> "[${v.size} items]"
            is JsonObject -> "{…}"
        }
        if (raw.isEmpty()) return@mapNotNull null
        val clipped = if (raw.length > 72) raw.take(72) + "…" else raw
        "$k=$clipped"
    }
    return if (parts.isEmpty()) toolName else "$toolName [${parts.joinToString(", ")}]"
}

private val codeModeJson = Json { ignoreUnknownKeys = true }

/**
 * Static approval analyzer for [CODE_MODE_TOOL_NAME] scripts.
 *
 * Allows pure JS computation, `tools.search_tools(...)`, and read-only/already-approved
 * device calls to execute smoothly without interrupting the user, while still requiring
 * approval whenever the script invokes any approval-gated tool or uses dynamic dispatch
 * (`tools[...]`, `tools.call(...)`, `callTool(...)`, `eval(...)`, `Function(...)`).
 */
internal object CodeModeApprovalAnalyzer {
    private val DYNAMIC_DISPATCH_PATTERNS = listOf(
        Regex("""\btools\s*\[\s*"""),
        Regex("""\btools\s*\?\.\s*\[\s*"""),
        Regex("""\btools\s*\??\.\s*call\s*\("""),
        Regex("""\bcallTool\s*\("""),
        Regex("""\beval\s*\("""),
        Regex("""\bnew\s+Function\s*\("""),
        Regex("""\bglobalThis\s*\[\s*"""),
        Regex("""\bglobalThis\s*\.\s*tools\s*(?:\[|\?\.\s*\[|\??\.\s*call\s*\()"""),
        Regex("""\bReflect\s*\.\s*get\s*\(\s*tools\b"""),
    )

    private val FETCH_PATTERNS = listOf(
        Regex("""\bfetch\s*\("""),
        Regex("""\bglobalThis\s*\.\s*fetch\b"""),
    )

    private val TOOL_DOT_ACCESS = Regex("""\btools\s*(?:\?\.|\.)\s*([A-Za-z0-9_$]+)""")
    private val GLOBAL_TOOL_DOT_ACCESS = Regex("""\bglobalThis\s*\.\s*tools\s*(?:\?\.|\.)\s*([A-Za-z0-9_$]+)""")
    private val TOOL_ALIAS_ASSIGNMENT = Regex(
        """\b(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*(?:globalThis\s*\.\s*)?tools\b(?!\s*(?:\?\.|\.|\[))|(?:^|[;{}\n])\s*([A-Za-z_$][\w$]*)\s*=\s*(?:globalThis\s*\.\s*)?tools\b(?!\s*(?:\?\.|\.|\[))"""
    )
    private val TOOL_DESTRUCTURE = Regex(
        """\b(?:const|let|var)?\s*\{([^}]*)\}\s*=\s*(?:globalThis\s*\.\s*)?tools\b"""
    )
    private val STRING_LITERAL = Regex("""['"`]([A-Za-z0-9_]+)['"`]""")

    fun requiresApproval(
        code: String,
        codemodeTools: Map<String, Tool>,
        isInnerToolAutoApproved: (String) -> Boolean,
        isHeadless: Boolean = false,
        allowFetch: Boolean = "web_fetch" in codemodeTools,
    ): Boolean {
        if (code.isBlank()) return false

        fun innerNeedsApproval(toolName: String): Boolean {
            if (toolName == "search_tools") return false
            val tool = codemodeTools[toolName]
            // Static analysis cannot inspect runtime arguments. Treat web_fetch as gated unless
            // explicitly auto-approved, and fail closed for unknown/removed tool names.
            val needs = if (toolName == "web_fetch") {
                true
            } else {
                (tool?.needsApproval(JsonObject(emptyMap())) ?: false) ||
                    ToolApprovalDefaults.requiresApproval(toolName)
            }
            if (!needs) return false
            if (tool == null) return true
            return if (toolName in ToolApprovalDefaults.NO_ALWAYS_ALLOW && !isHeadless) {
                true
            } else {
                !isInnerToolAutoApproved(toolName)
            }
        }

        val fetchNeedsApproval = allowFetch && !isHeadless && !isInnerToolAutoApproved("web_fetch")
        if (fetchNeedsApproval && FETCH_PATTERNS.any { it.containsMatchIn(code) }) {
            return true
        }

        val hasAnyUnapprovedTool = fetchNeedsApproval || codemodeTools.keys.any { innerNeedsApproval(it) }

        // Dynamic dispatch could invoke any codemode tool (or fetch) at runtime — require approval
        // whenever at least one enabled codemode tool or fetch is approval-gated.
        if (hasAnyUnapprovedTool && DYNAMIC_DISPATCH_PATTERNS.any { it.containsMatchIn(code) }) {
            return true
        }

        // Aliases: `const t = tools`, `t = tools` and destructuring `const { send_sms } = tools`
        // give the script another handle to the tool table; dynamic access through an alias
        // is treated the same as `tools[...]`, and statically named accesses are inspected.
        val aliases = linkedSetOf<String>()
        TOOL_ALIAS_ASSIGNMENT.findAll(code).forEach { match ->
            val alias = match.groupValues[1].ifEmpty { match.groupValues[2] }
            if (alias.isNotBlank() && alias != "tools") aliases += alias
        }
        val destructuredNames = linkedSetOf<String>()
        var destructuresRest = false
        TOOL_DESTRUCTURE.findAll(code).forEach { match ->
            match.groupValues[1].split(',').forEach { rawEntry ->
                val entry = rawEntry.trim().removePrefix("...")
                if (rawEntry.trim().startsWith("...")) {
                    destructuresRest = true
                }
                val propertyName = entry.substringBefore(':').trim()
                if (propertyName.matches(Regex("""[A-Za-z_$][A-Za-z0-9_$]*"""))) {
                    destructuredNames += propertyName
                }
            }
        }
        if (hasAnyUnapprovedTool && destructuresRest) return true
        for (name in destructuredNames) {
            if (name != "search_tools" && innerNeedsApproval(name)) return true
        }

        // Check static `tools.<name>` / `tools?.<name>` accesses.
        val staticMatches = buildList {
            TOOL_DOT_ACCESS.findAll(code).forEach { add(it.groupValues[1]) }
            GLOBAL_TOOL_DOT_ACCESS.findAll(code).forEach { add(it.groupValues[1]) }
            for (alias in aliases) {
                Regex("""\b${Regex.escape(alias)}\s*(?:\?\.|\.)\s*([A-Za-z0-9_$]+)""")
                    .findAll(code)
                    .forEach { add(it.groupValues[1]) }
            }
        }
        var usesBatch = false
        for (name in staticMatches) {
            if (name == "batch") {
                usesBatch = true
                continue
            }
            if (innerNeedsApproval(name)) return true
        }

        if (hasAnyUnapprovedTool) {
            for (alias in aliases) {
                val escaped = Regex.escape(alias)
                if (Regex("""\b$escaped\s*\?\.\s*\[""").containsMatchIn(code) ||
                    Regex("""\b$escaped\s*\[\s*""").containsMatchIn(code) ||
                    Regex("""\b$escaped\s*\??\.\s*call\s*\(""").containsMatchIn(code)
                ) {
                    return true
                }
            }
        }

        if (usesBatch || Regex("""\bbatch\s*\(""").containsMatchIn(code)) {
            if (hasAnyUnapprovedTool) {
                // Inspect literal tool names passed into batch; if any referenced literal
                // needs approval OR if `tool:` is populated dynamically, require approval.
                val literalNames = STRING_LITERAL.findAll(code).map { it.groupValues[1] }.toSet()
                if (literalNames.any { it in codemodeTools && innerNeedsApproval(it) }) {
                    return true
                }
                val hasDynamicToolKey = Regex("""\btool\s*:\s*[^'"`\s]""").containsMatchIn(code)
                if (hasDynamicToolKey) return true
            }
        }

        return false
    }
}

/**
 * Builds the progressive-disclosure `<code_mode>` system prompt section:
 * - `tools.search_tools` is ALWAYS documented with full parameter schema.
 * - Every enabled codemode tool in [initialExposedToolNames] is documented with full
 *   description and parameter schema.
 * - Every other enabled codemode tool (Android device tools + MCP tools) is listed by
 *   name only, grouped by category, so the agent can discover full usage via
 *   `tools.search_tools(...)`.
 */
internal fun buildCodeModeSystemPrompt(
    codemodeTools: List<Tool>,
    initialExposedToolNames: Set<String>,
    allowFetch: Boolean = true,
): String = buildString {
    val fullyExposed = codemodeTools.filter { it.name in initialExposedToolNames }
    val nameOnly = codemodeTools.filter { it.name !in initialExposedToolNames }

    appendLine("<code_mode>")
    appendLine("You have a restricted QuickJS (ES2020) runtime via the `$CODE_MODE_TOOL_NAME` tool for MCP tools, Android device tools, and local JavaScript computation in a single turn.")
    appendLine("Runtime API (`async`/`await` and top-level `await` are supported; `tools.*` calls return values synchronously):")
    appendLine("- `tools.search_tools({ query?, category?, limit? })` — search enabled codemode tools by keyword or category and return their full descriptions & JSON parameter schemas.")
    appendLine("- `tools.<toolName>(argsObject)` — invoke any enabled codemode tool synchronously and receive its parsed JSON result.")
    appendLine("- `tools.batch([{ tool, args }, ...])` — run up to $CODE_MODE_MAX_BATCH_CALLS codemode tool calls concurrently and return `[{ index, tool, ok, output|error }, ...]`.")
    if (allowFetch) {
        appendLine("- Standard APIs: `setTimeout`/`clearTimeout`/`setInterval`/`clearInterval`, `sleep(ms)`/`delay(ms)`, `queueMicrotask`, `TextEncoder`/`TextDecoder`, `crypto` (`getRandomValues`, `randomUUID`, `subtle.digest`), `structuredClone`, `URL`/`URLSearchParams`, `atob`/`btoa`, `Intl` (`NumberFormat`, `DateTimeFormat`, `Collator`, `ListFormat`), `performance`, `AbortController`, `fetch`, `Headers`/`Request`/`Response`.")
        appendLine("- `fetch` returns a Promise, requires approval (unless `web_fetch` is auto-approved), and supports HTTP(S) only; private/loopback/link-local targets are blocked. Request bodies are capped at 1 MiB and responses at 8 MiB. No file/content URL or filesystem API exists.")
    } else {
        appendLine("- Standard APIs: `setTimeout`/`clearTimeout`/`setInterval`/`clearInterval`, `sleep(ms)`/`delay(ms)`, `queueMicrotask`, `TextEncoder`/`TextDecoder`, `crypto` (`getRandomValues`, `randomUUID`, `subtle.digest`), `structuredClone`, `URL`/`URLSearchParams`, `atob`/`btoa`, `Intl` (`NumberFormat`, `DateTimeFormat`, `Collator`, `ListFormat`), `performance`, `AbortController`, `Headers`/`Request`/`Response` (network `fetch` is disabled in this session; no file/content URL or filesystem API exists).")
    }
    appendLine("- `console.log(...)` — captured in `logs`. Return a value with `return ...` or as the final expression.")
    appendLine("Sandbox limits: no DOM/Node/file/shell APIs, 64 MiB heap, max $CODE_MODE_MAX_TOOL_CALLS tool calls/script, ${CODE_MODE_TIMEOUT_MS / 1000}s timeout.")
    appendLine()

    appendLine("### Initially Exposed Codemode Tools (full usage)")
    appendLine("- `tools.search_tools(args)`: Search enabled Android/MCP codemode tools by keyword(s) or category and return full schemas.")
    appendLine("""  params: {"query":"string (optional, space-separated AND keywords)","category":"string (optional, browse category)","limit":"number (optional, 1..50, default 10)"}""")
    fullyExposed.forEach { tool ->
        val desc = tool.description.replace(Regex("\\s+"), " ").trim().take(280)
        appendLine("- `tools.${tool.name}(args)`: $desc")
        val schema = runCatching { tool.parameters() }.getOrNull()
        if (schema != null) {
            val encoded = runCatching { JsonInstant.encodeToJsonElement(schema).toString() }.getOrNull()
            if (!encoded.isNullOrBlank()) {
                appendLine("  params: $encoded")
            }
        }
    }

    if (nameOnly.isNotEmpty()) {
        appendLine()
        appendLine("### Other Available Codemode Tools (name-only — call `tools.search_tools({ query })` for full schema)")
        val byCategory = nameOnly.groupBy { tool ->
            ToolRegistry.get(tool.name)?.category ?: categorizeTool(tool.name)
        }.toSortedMap()
        byCategory.forEach { (category, catTools) ->
            val names = catTools.map { it.name }.sorted().joinToString(", ")
            appendLine("- [$category] $names")
        }
    }
    append("</code_mode>")
}

private fun buildJsBootstrap(toolNames: Collection<String>): String {
    val namesJson = buildJsonArray {
        toolNames.sorted().forEach { add(JsonPrimitive(it)) }
    }.toString()
    return """
        (function() {
            var __callNative = globalThis.__cm_call;
            var __batchNative = globalThis.__cm_batch;
            var __parse = function(raw) {
                var env = JSON.parse(raw);
                if (env && env.__cm_error) {
                    throw new Error(env.__cm_error);
                }
                return env ? env.result : null;
            };
            var __tools = {};
            __tools.search_tools = function(args) {
                return __parse(__callNative("search_tools", JSON.stringify(args || {})));
            };
            __tools.call = function(name, args) {
                return __parse(__callNative(String(name), JSON.stringify(args || {})));
            };
            __tools.batch = function(calls) {
                if (!Array.isArray(calls)) {
                    throw new Error("tools.batch expects an array of { tool, args } objects");
                }
                return __parse(__batchNative(JSON.stringify(calls)));
            };
            var __names = $namesJson;
            for (var i = 0; i < __names.length; i++) {
                (function(n) {
                    __tools[n] = function(args) {
                        return __parse(__callNative(n, JSON.stringify(args || {})));
                    };
                })(__names[i]);
            }
            Object.freeze(__tools);
            globalThis.tools = __tools;
            globalThis.searchTools = __tools.search_tools;
            globalThis.callTool = __tools.call;
            globalThis.batch = __tools.batch;
            delete globalThis.__cm_call;
            delete globalThis.__cm_batch;
        })();
    """.trimIndent()
}

/**
 * Selects the correct async wrapper by probe-compiling candidates in priority order:
 * 1. Raw [code] compiles directly -> direct `eval` preserves final-expression completion values.
 * 2. Single awaited expression (even with a trailing `;`) -> `(async function() { return (\n...\n); })()`.
 * 3. Multi-statement async body (e.g. `const r = await ...; return r;`) -> `(async function() {\n...\n})()`.
 */
internal fun selectCodeModeUserProgram(
    code: String,
    canCompile: (String) -> Boolean,
): String {
    if (canCompile(code)) {
        return "(async function() { return eval(${JsonPrimitive(code)}); })()"
    }
    val trimmedExpr = code.trimEnd().removeSuffix(";").trimEnd()
    if (trimmedExpr.isNotEmpty()) {
        val exprWrapper = "(async function() { return (\n$trimmedExpr\n); })()"
        if (canCompile(exprWrapper)) {
            return exprWrapper
        }
    }
    val bodyWrapper = "(async function() {\n$code\n})()"
    if (canCompile(bodyWrapper)) {
        return bodyWrapper
    }
    return "(async function() { return eval(${JsonPrimitive(code)}); })()"
}

internal fun wrapCodeModeExecutionProgram(userProgram: String): String = """
    (function() {
        globalThis.__cm_execution_result = { status: "pending" };
        Promise.resolve().then(function() {
            return $userProgram;
        }).then(function(value) {
            globalThis.__cm_execution_result = { status: "fulfilled", value: value };
        }, function(error) {
            var message = error && error.stack ? error.stack : String(error);
            globalThis.__cm_execution_result = { status: "rejected", error: String(message) };
        });
    })();
""".trimIndent()

/**
 * Legacy helper retained for callers/tests that pass a single precomputed [compileError].
 * Production execution uses [selectCodeModeUserProgram] with live `qjs.compile` probing.
 */
internal fun buildCodeModeExecutionScript(code: String, compileError: String? = null): String {
    val trimmedExpr = code.trimEnd().removeSuffix(";").trimEnd()
    val hasTopLevelStatements = Regex("""\b(return|const|let|var|for|while|if|try|switch|throw)\b|;""").containsMatchIn(trimmedExpr)
    val userProgram = when {
        compileError == null -> "(async function() { return eval(${JsonPrimitive(code)}); })()"
        compileError.contains("return", ignoreCase = true) ->
            "(async function() {\n$code\n})()"
        Regex("\\bawait\\b").containsMatchIn(code) && !hasTopLevelStatements ->
            "(async function() { return (\n$trimmedExpr\n); })()"
        Regex("\\bawait\\b").containsMatchIn(code) ->
            "(async function() {\n$code\n})()"
        else -> "(async function() { return eval(${JsonPrimitive(code)}); })()"
    }
    return wrapCodeModeExecutionProgram(userProgram)
}

private const val SAFE_RESULT_STRINGIFY_JS = """
(function() {
    var seen = new WeakSet();
    return JSON.stringify(globalThis.__cm_execution_result, function(k, v) {
        if (typeof v === "bigint") return v.toString();
        if (v && typeof v === "object") {
            if (seen.has(v)) return "[Circular]";
            seen.add(v);
        }
        return v;
    });
})()
"""

private fun encodeOkEnvelope(value: JsonElement): String = buildJsonObject {
    put("result", value)
}.toString()

private fun encodeErrorEnvelope(message: String): String = buildJsonObject {
    put("__cm_error", message)
}.toString()

private fun partsToJsonElement(parts: List<UIMessagePart>): JsonElement {
    val texts = parts.filterIsInstance<UIMessagePart.Text>().map { it.text }.filter { it.isNotBlank() }
    if (texts.isEmpty()) {
        val imageCount = parts.count { it is UIMessagePart.Image }
        return if (imageCount > 0) {
            buildJsonObject { put("images", imageCount) }
        } else {
            JsonNull
        }
    }
    if (texts.size == 1) {
        return runCatching { codeModeJson.parseToJsonElement(texts.single()) }
            .getOrElse { JsonPrimitive(texts.single()) }
    }
    return buildJsonArray {
        texts.forEach { t ->
            add(runCatching { codeModeJson.parseToJsonElement(t) }.getOrElse { JsonPrimitive(t) })
        }
    }
}

/**
 * Restricted QuickJS runtime tool (`code_mode`) hosting all enabled MCP tools, Android-side
 * device tools, and `search_tools`.
 */
internal fun isCodeModeInnerToolAllowed(
    toolName: String,
    needsApproval: Boolean,
    approvedByUser: Boolean,
    allowCodeModeInnerTools: Boolean,
    isHeadless: Boolean,
    isInnerToolAutoApproved: (String) -> Boolean,
): Boolean = isCodeModeInnerToolAllowedWithArgs(
    toolName = toolName,
    args = null,
    needsApproval = needsApproval,
    approvedByUser = approvedByUser,
    allowCodeModeInnerTools = allowCodeModeInnerTools,
    isHeadless = isHeadless,
    isInnerToolAutoApproved = isInnerToolAutoApproved,
)

internal fun isCodeModeInnerToolAllowedWithArgs(
    toolName: String,
    args: JsonObject?,
    needsApproval: Boolean,
    approvedByUser: Boolean,
    allowCodeModeInnerTools: Boolean,
    isHeadless: Boolean,
    isInnerToolAutoApproved: (String) -> Boolean,
): Boolean = ToolApprovalDecision.isCodeModeInnerToolAllowed(
    toolName = toolName,
    args = args,
    needsApproval = needsApproval,
    approvedByUser = approvedByUser,
    allowCodeModeInnerTools = allowCodeModeInnerTools,
    isHeadless = isHeadless,
    isInnerToolAutoApproved = isInnerToolAutoApproved,
)

/**
 * Bridges QuickJS worker startup with cancellation arriving before/while the native
 * interrupt handle is installed. A cancel that lands before [install] is remembered and
 * applied immediately after install so the worker never evaluates the user script.
 * Pure Kotlin so it can be unit-tested on the JVM without QuickJS native libraries.
 */
internal class CodeModeInterruptGate {
    private val lock = Any()
    private var cancelled = false
    private var interrupt: (() -> Unit)? = null
    private var interruptSent = false

    /** Called from CodeModeRuntimeControl.onCancel on timeout/Stop. */
    fun cancel() {
        val callback = synchronized(lock) {
            cancelled = true
            if (interruptSent) {
                null
            } else {
                val cb = interrupt
                if (cb != null) interruptSent = true
                cb
            }
        }
        callback?.invoke()
    }

    /**
     * Registers the worker's interrupt callback. Returns false when cancellation has
     * already occurred; in that case the callback is invoked immediately (once) and the
     * caller must abort before evaluating user code.
     */
    fun install(interrupt: () -> Unit): Boolean {
        val deliverNow = synchronized(lock) {
            this.interrupt = interrupt
            if (cancelled && !interruptSent) {
                interruptSent = true
                true
            } else {
                false
            }
        }
        if (deliverNow) runCatching { interrupt() }
        return !synchronized(lock) { cancelled }
    }

    fun isCancelled(): Boolean = synchronized(lock) { cancelled }
}

fun createCodeModeTool(
    codemodeTools: List<Tool>,
    initialExposedToolNames: Set<String>,
    onDiscovered: (Collection<String>) -> Unit = {},
    isInnerToolAutoApproved: (String) -> Boolean = { false },
    isHeadless: Boolean = false,
    allowFetch: Boolean = codemodeTools.any { it.name == "web_fetch" },
    isToolAuthorized: (String) -> Boolean = { true },
    dynamicToolsProvider: () -> List<Tool> = { emptyList() },
): Tool {
    val toolMap: Map<String, Tool> = codemodeTools.associateBy { it.name }
    val promptSection = buildCodeModeSystemPrompt(
        codemodeTools = codemodeTools,
        initialExposedToolNames = initialExposedToolNames,
        allowFetch = allowFetch,
    )

    return Tool(
        name = CODE_MODE_TOOL_NAME,
        description = """
            Execute restricted JavaScript (QuickJS ES2020 with async/await) with direct bindings to enabled MCP tools, Android device tools, and `tools.search_tools`. Chain multiple tool calls, filter/transform results, use standard Web APIs and guarded HTTP(S) fetch, or run parallel batches via `tools.batch([...])` in a single turn.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("code", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "ES2020 JavaScript with async/await and standard Web APIs. Use `tools.<name>(args)`, `tools.search_tools({ query, category })`, `tools.batch([{ tool, args }])`, and Promise-based `fetch`. Return a value with `return ...` or as the last expression."
                        )
                    })
                },
                required = listOf("code"),
            )
        },
        systemPrompt = { _, _ -> promptSection },
        needsApproval = { input ->
            val code = (input as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull.orEmpty()
            CodeModeApprovalAnalyzer.requiresApproval(
                code = code,
                codemodeTools = toolMap,
                isInnerToolAutoApproved = isInnerToolAutoApproved,
                isHeadless = isHeadless,
                allowFetch = allowFetch,
            )
        },
        execute = { input ->
            val code = (input as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: error("code is required")
            val approvalCtx = coroutineContext[ToolExecutionApprovalContext]
            val approvedByUser = approvalCtx?.approvedByUser == true
            val allowCodeModeInnerTools = approvalCtx?.allowCodeModeInnerTools == true
            val collectedImages = Collections.synchronizedList(mutableListOf<UIMessagePart.Image>())
            val recordedCalls = Collections.synchronizedList(mutableListOf<JsonObject>())
            val callCounter = AtomicInteger(0)

            fun recordCall(toolName: String, argsObj: JsonObject, ok: Boolean, error: String? = null) {
                recordedCalls.add(
                    buildJsonObject {
                        put("tool", toolName)
                        put("args", redactCodeModeTraceArgs(argsObj))
                        put("ok", ok)
                        if (!error.isNullOrBlank()) put("error", error.take(200))
                    }
                )
            }

            val quickJsInterrupt = AtomicReference<QuickJSInterruptHandle?>(null)
            val interruptGate = CodeModeInterruptGate()
            val runtime = CodeModeRuntimeControl(
                deadlineMs = System.currentTimeMillis() + CODE_MODE_TIMEOUT_MS,
                fetchEnabled = allowFetch,
                checkFetchApproval = {
                    val allowed = isCodeModeInnerToolAllowed(
                        toolName = "web_fetch",
                        needsApproval = true,
                        approvedByUser = approvedByUser,
                        allowCodeModeInnerTools = allowCodeModeInnerTools,
                        isHeadless = isHeadless,
                        isInnerToolAutoApproved = isInnerToolAutoApproved,
                    )
                    if (allowed) null
                    else "approval_required: fetch() requires explicit user approval. Call fetch(...) directly so the approval prompt triggers."
                },
                onFetchRecorded = { method, url, ok, err ->
                    recordCall(
                        toolName = "code_mode_fetch",
                        argsObj = buildJsonObject {
                            put("method", method)
                            put("url", redactCodeModeUrlTokens(url).substringBefore('?').substringBefore('#'))
                        },
                        ok = ok,
                        error = err,
                    )
                },
                onCancel = { interruptGate.cancel() },
            )

            suspend fun invokeInner(toolName: String, argsObj: JsonObject): Result<JsonElement> {
                if (runtime.isCancelled()) {
                    return Result.failure(InterruptedException("code_mode execution was cancelled or timed out"))
                }
                val count = callCounter.incrementAndGet()
                if (count > CODE_MODE_MAX_TOOL_CALLS) {
                    val err = "code_mode exceeded maximum of $CODE_MODE_MAX_TOOL_CALLS tool calls in a single script"
                    recordCall(toolName, argsObj, ok = false, error = err)
                    return Result.failure(IllegalStateException(err))
                }

                if (toolName == "search_tools") {
                    return runCatching {
                        val available = (toolMap.keys + dynamicToolsProvider().map { it.name })
                            .filterTo(linkedSetOf(), isToolAuthorized)
                        val parts = toolSearchTool(
                            availableToolNames = available,
                            onDiscovered = onDiscovered,
                        ).execute(argsObj)
                        partsToJsonElement(parts)
                    }.also { res ->
                        recordCall(
                            toolName = toolName,
                            argsObj = argsObj,
                            ok = res.isSuccess,
                            error = res.exceptionOrNull()?.message,
                        )
                    }
                }

                val hardlineReason = HardlineCommandGuard.checkToolParsed(toolName, argsObj)
                if (hardlineReason != null) {
                    val err = "blocked by safety floor (hardline): $hardlineReason"
                    recordCall(toolName, argsObj, ok = false, error = err)
                    return Result.failure(SecurityException(err))
                }

                // P0-05: Live runtime capability check BEFORE execution so revoking a capability
                // pack mid-run immediately blocks CodeMode invocations of tools from that pack.
                if (!isToolAuthorized(toolName)) {
                    val err = "capability_revoked: Tool '$toolName' is no longer authorized."
                    recordCall(toolName, argsObj, ok = false, error = err)
                    return Result.failure(SecurityException(err))
                }

                val toolDef = toolMap[toolName]
                    ?: dynamicToolsProvider().firstOrNull { it.name == toolName }
                if (toolDef == null) {
                    val err = "Tool '$toolName' is not available in code_mode. Call tools.search_tools({ query: \"$toolName\" }) to inspect available tools."
                    recordCall(toolName, argsObj, ok = false, error = err)
                    return Result.failure(IllegalArgumentException(err))
                }

                val allowed = isCodeModeInnerToolAllowedWithArgs(
                    toolName = toolName,
                    args = argsObj,
                    needsApproval = toolDef.needsApproval(argsObj) ||
                        ToolApprovalDefaults.requiresApproval(toolName, argsObj),
                    approvedByUser = approvedByUser,
                    allowCodeModeInnerTools = allowCodeModeInnerTools,
                    isHeadless = isHeadless,
                    isInnerToolAutoApproved = isInnerToolAutoApproved,
                )
                if (!allowed) {
                    val err = "approval_required: Tool '$toolName' requires explicit user approval. Invoke it directly as tools.$toolName(...) so the approval prompt triggers."
                    recordCall(toolName, argsObj, ok = false, error = err)
                    return Result.failure(SecurityException(err))
                }

                return try {
                    val parts = toolDef.execute(argsObj)
                    parts.filterIsInstance<UIMessagePart.Image>().forEach { collectedImages.add(it) }
                    recordCall(toolName, argsObj, ok = true)
                    Result.success(partsToJsonElement(parts))
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    recordCall(toolName, argsObj, ok = false, error = t.message ?: t.javaClass.simpleName)
                    Result.failure(t)
                }
            }

            val done = CompletableDeferred<String>()
            val worker = Thread {
                val logs = arrayListOf<String>()
                var logChars = 0
                var qjs: QuickJSContext? = null
                fun ensureNotCancelled() {
                    if (runtime.isCancelled()) {
                        quickJsInterrupt.get()?.requestInterrupt()
                        throw InterruptedException("code_mode execution was cancelled or timed out")
                    }
                }
                try {
                    ensureNotCancelled()
                    qjs = QuickJSContext.create()
                    val handle = QuickJSInterrupt.install(qjs)
                    quickJsInterrupt.set(handle)
                    if (!interruptGate.install { handle?.requestInterrupt() } || runtime.isCancelled()) {
                        handle?.requestInterrupt()
                        throw InterruptedException("code_mode execution was cancelled or timed out")
                    }
                    qjs.setMemoryLimit(CODE_MODE_HEAP_LIMIT_BYTES)
                    qjs.setMaxStackSize(CODE_MODE_STACK_LIMIT_BYTES)
                    qjs.setConsole(object : QuickJSContext.Console {
                        private fun record(prefix: String, info: String?) {
                            if (logs.size >= CODE_MODE_MAX_LOG_ENTRIES) return
                            val raw = info.orEmpty()
                            val clipped = if (raw.length > CODE_MODE_MAX_LOG_ENTRY_CHARS) {
                                raw.take(CODE_MODE_MAX_LOG_ENTRY_CHARS) + "…"
                            } else {
                                raw
                            }
                            val line = "[$prefix] $clipped"
                            if (logChars + line.length > CODE_MODE_MAX_LOG_TOTAL_CHARS) return
                            logs.add(line)
                            logChars += line.length
                        }
                        override fun log(info: String?) = record("LOG", info)
                        override fun info(info: String?) = record("INFO", info)
                        override fun warn(info: String?) = record("WARN", info)
                        override fun error(info: String?) = record("ERROR", info)
                    })

                    qjs.globalObject.setProperty("__cm_call", JSCallFunction { callArgs ->
                        if (runtime.isCancelled()) {
                            return@JSCallFunction encodeErrorEnvelope("code_mode execution was cancelled or timed out")
                        }
                        val name = callArgs.getOrNull(0) as? String
                            ?: return@JSCallFunction encodeErrorEnvelope("tool name must be a string")
                        val rawJson = callArgs.getOrNull(1) as? String ?: "{}"
                        val parsedObj = runCatching {
                            codeModeJson.parseToJsonElement(rawJson.ifBlank { "{}" }) as? JsonObject
                        }.getOrNull()
                            ?: return@JSCallFunction encodeErrorEnvelope("arguments for '$name' must be a JSON object")

                        val res = runBlocking(Dispatchers.IO) { invokeInner(name, parsedObj) }
                        res.fold(
                            onSuccess = { encodeOkEnvelope(it) },
                            onFailure = { encodeErrorEnvelope((it.message ?: it.javaClass.simpleName).take(500)) },
                        )
                    })

                    qjs.globalObject.setProperty("__cm_batch", JSCallFunction { batchArgs ->
                        if (runtime.isCancelled()) {
                            return@JSCallFunction encodeErrorEnvelope("code_mode execution was cancelled or timed out")
                        }
                        val rawCalls = batchArgs.getOrNull(0) as? String ?: "[]"
                        val callsArr = runCatching {
                            codeModeJson.parseToJsonElement(rawCalls) as? JsonArray
                        }.getOrNull()
                            ?: return@JSCallFunction encodeErrorEnvelope("tools.batch expects a JSON array")
                        if (callsArr.size > CODE_MODE_MAX_BATCH_CALLS) {
                            return@JSCallFunction encodeErrorEnvelope(
                                "tools.batch supports at most $CODE_MODE_MAX_BATCH_CALLS calls (got ${callsArr.size})"
                            )
                        }

                        val batchResult = runBlocking(Dispatchers.IO) {
                            val sem = Semaphore(CODE_MODE_MAX_BATCH_CONCURRENCY)
                            coroutineScope {
                                callsArr.mapIndexed { idx, elem ->
                                    async(Dispatchers.IO) {
                                        sem.withPermit {
                                            val item = elem as? JsonObject
                                            val name = item?.get("tool")?.jsonPrimitive?.contentOrNull?.trim()
                                                ?: item?.get("name")?.jsonPrimitive?.contentOrNull?.trim()
                                            if (name.isNullOrEmpty()) {
                                                return@withPermit buildJsonObject {
                                                    put("index", idx)
                                                    put("ok", false)
                                                    put("error", "calls[$idx].tool is required")
                                                }
                                            }
                                            val rawInnerArgs = item?.get("args") ?: item?.get("arguments") ?: JsonObject(emptyMap())
                                            val innerArgsObj = rawInnerArgs as? JsonObject
                                                ?: return@withPermit buildJsonObject {
                                                    put("index", idx)
                                                    put("tool", name)
                                                    put("ok", false)
                                                    put("error", "calls[$idx].args must be an object")
                                                }
                                            val res = invokeInner(name, innerArgsObj)
                                            buildJsonObject {
                                                put("index", idx)
                                                put("tool", name)
                                                res.fold(
                                                    onSuccess = { value ->
                                                        put("ok", true)
                                                        put("output", value)
                                                    },
                                                    onFailure = { err ->
                                                        put("ok", false)
                                                        put("error", (err.message ?: err.javaClass.simpleName).take(500))
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }.awaitAll()
                            }
                        }
                        encodeOkEnvelope(JsonArray(batchResult))
                    })

                    ensureNotCancelled()
                    CodeModeStandardLibrary.install(qjs, runtime)
                    ensureNotCancelled()
                    qjs.evaluate(buildJsBootstrap(toolMap.keys))

                    // Probe-compile raw script, awaited expression, and async function body in order
                    // so multi-statement top-level await (`const r = await ...; return r;`) and
                    // trailing-semicolon expressions (`await sleep(10);`) both compile reliably.
                    ensureNotCancelled()
                    val userProgram = selectCodeModeUserProgram(code) { candidate ->
                        try {
                            qjs.compile(candidate)
                            true
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    ensureNotCancelled()
                    qjs.evaluate(wrapCodeModeExecutionProgram(userProgram))

                    // Drive the real deadline-sorted timer + async-fetch event loop on the
                    // single QuickJS thread until the top-level promise settles, timers/fetches
                    // drain, or the timeout/cancel fires.
                    while (!runtime.isCancelled()) {
                        qjs.evaluate("globalThis.__cm_fetch_dispatch && globalThis.__cm_fetch_dispatch()")
                        val status = qjs.evaluate("globalThis.__cm_execution_result && globalThis.__cm_execution_result.status") as? String
                        if (status != "pending") break
                        val timerWaitMs = (qjs.evaluate("globalThis.__cm_next_timer_wait_ms()") as? Number)?.toLong() ?: -1L
                        val pendingFetches = (qjs.evaluate(
                            "globalThis.__cm_pending_fetches ? globalThis.__cm_pending_fetches() : 0"
                        ) as? Number)?.toInt() ?: 0
                        if (timerWaitMs < 0L && pendingFetches <= 0) break
                        val remaining = runtime.remainingBudgetMs()
                        if (remaining <= 0L) {
                            runtime.cancel()
                            throw InterruptedException("code_mode execution exceeded ${CODE_MODE_TIMEOUT_MS}ms timeout")
                        }
                        val waitMs = when {
                            pendingFetches <= 0 -> timerWaitMs
                            timerWaitMs < 0L -> CODE_MODE_FETCH_POLL_INTERVAL_MS
                            else -> minOf(timerWaitMs, CODE_MODE_FETCH_POLL_INTERVAL_MS)
                        }
                        if (waitMs > 0L) {
                            Thread.sleep(minOf(waitMs, remaining))
                        }
                        if (runtime.isCancelled()) break
                        qjs.evaluate("globalThis.__cm_fire_due_timers()")
                    }

                    val execution = qjs.evaluate(SAFE_RESULT_STRINGIFY_JS) as? String
                        ?: error("code_mode did not produce an execution result")
                    if (execution.length > CODE_MODE_MAX_RESULT_PAYLOAD_CHARS) {
                        val payload = buildJsonObject {
                            put("toolCalls", callCounter.get())
                            if (logs.isNotEmpty()) {
                                put("logs", JsonPrimitive(logs.joinToString("\n")))
                            }
                            put(
                                "error",
                                "code_mode result exceeded the ${CODE_MODE_MAX_RESULT_PAYLOAD_CHARS / 1024} KB limit; return a smaller value.",
                            )
                        }
                        done.complete(payload.toString())
                    } else {
                        val executionResult = codeModeJson.parseToJsonElement(execution).jsonObject
                        val payload = buildJsonObject {
                            put("toolCalls", callCounter.get())
                            if (logs.isNotEmpty()) {
                                put("logs", JsonPrimitive(logs.joinToString("\n")))
                            }
                            when (executionResult["status"]?.jsonPrimitive?.contentOrNull) {
                                "fulfilled" -> put("result", executionResult["value"] ?: JsonNull)
                                "rejected" -> put(
                                    "error",
                                    JsonPrimitive(
                                        executionResult["error"]?.jsonPrimitive?.contentOrNull
                                            ?: "JavaScript execution failed",
                                    ),
                                )
                                else -> put(
                                    "error",
                                    "JavaScript execution finished with a pending Promise. Await the operation you intend to wait for.",
                                )
                            }
                        }
                        val serialized = payload.toString()
                        done.complete(
                            if (serialized.length > CODE_MODE_MAX_RESULT_PAYLOAD_CHARS) {
                                buildJsonObject {
                                    put("toolCalls", callCounter.get())
                                    if (logs.isNotEmpty()) {
                                        put("logs", JsonPrimitive(logs.joinToString("\n")))
                                    }
                                    put(
                                        "error",
                                        "code_mode result exceeded the ${CODE_MODE_MAX_RESULT_PAYLOAD_CHARS / 1024} KB limit; return a smaller value.",
                                    )
                                }.toString()
                            } else {
                                serialized
                            },
                        )
                    }
                } catch (e: Throwable) {
                    val payload = buildJsonObject {
                        put("toolCalls", callCounter.get())
                        if (logs.isNotEmpty()) {
                            put("logs", JsonPrimitive(logs.joinToString("\n")))
                        }
                        put("error", JsonPrimitive((e.message ?: e.toString()).take(1000)))
                    }
                    done.complete(payload.toString())
                } finally {
                    runtime.cancel()
                    quickJsInterrupt.getAndSet(null)?.close()
                    try {
                        qjs?.destroy()
                    } catch (_: Throwable) {
                        // Best-effort native context cleanup.
                    }
                }
            }.apply {
                name = "code-mode-${System.nanoTime()}"
                isDaemon = true
                start()
            }

            val payload = try {
                withTimeoutOrNull(CODE_MODE_TIMEOUT_MS) { done.await() }
                    ?: buildJsonObject {
                        put("toolCalls", callCounter.get())
                        put(
                            "error",
                            JsonPrimitive(
                                "code_mode execution exceeded ${CODE_MODE_TIMEOUT_MS}ms and was abandoned. " +
                                    "Split long operations or avoid infinite loops."
                            )
                        )
                    }.toString()
            } finally {
                if (!done.isCompleted) {
                    runtime.cancel()
                    quickJsInterrupt.get()?.requestInterrupt()
                    worker.interrupt()
                }
                // Give the QuickJS worker a bounded window to unwind, close the interrupt
                // handler and destroy the native context so timeouts do not leak a CPU thread
                // or the 64 MiB native heap.
                if (Thread.currentThread() !== worker) {
                    runCatching { worker.join(2_000) }
                }
            }

            val callsMetadata = synchronized(recordedCalls) {
                if (recordedCalls.isEmpty()) {
                    null
                } else {
                    buildJsonObject {
                        put(CODE_MODE_CALLS_METADATA_KEY, JsonArray(recordedCalls.toList()))
                    }
                }
            }

            buildList {
                add(UIMessagePart.Text(text = payload, metadata = callsMetadata))
                synchronized(collectedImages) {
                    addAll(collectedImages)
                }
            }
        },
    )
}
