package me.rerere.rikkahub.data.ai.tools

import com.whl.quickjs.wrapper.JSCallFunction
import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSObject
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
import me.rerere.rikkahub.utils.JsonInstant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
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

internal fun redactCodeModeTraceArgs(args: JsonObject): JsonObject = buildJsonObject {
    args.entries.forEach { (k, v) ->
        val lower = k.lowercase()
        if (CODE_MODE_SENSITIVE_ARG_TOKENS.any { it in lower }) {
            put(k, "***")
        } else if (v is JsonPrimitive && v.isString && v.content.length > 200) {
            put(k, v.content.take(200) + "…")
        } else {
            put(k, v)
        }
    }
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
        Regex("""\btools\s*\.\s*call\s*\("""),
        Regex("""\bcallTool\s*\("""),
        Regex("""\beval\s*\("""),
        Regex("""\bnew\s+Function\s*\("""),
        Regex("""\bglobalThis\s*\[\s*"""),
    )

    private val TOOL_DOT_ACCESS = Regex("""\btools\s*\.\s*([A-Za-z0-9_]+)""")
    private val STRING_LITERAL = Regex("""['"`]([A-Za-z0-9_]+)['"`]""")

    fun requiresApproval(
        code: String,
        codemodeTools: Map<String, Tool>,
        isInnerToolAutoApproved: (String) -> Boolean,
        isHeadless: Boolean = false,
    ): Boolean {
        if (code.isBlank()) return false

        fun innerNeedsApproval(toolName: String): Boolean {
            if (toolName == "search_tools") return false
            val tool = codemodeTools[toolName] ?: return false
            val needs = tool.needsApproval(JsonObject(emptyMap()))
            if (!needs) return false
            return if (toolName in ToolApprovalDefaults.NO_ALWAYS_ALLOW && !isHeadless) {
                true
            } else {
                !isInnerToolAutoApproved(toolName)
            }
        }

        val hasAnyUnapprovedTool = codemodeTools.keys.any { innerNeedsApproval(it) }

        // Dynamic dispatch could invoke any codemode tool at runtime — require approval
        // whenever at least one enabled codemode tool is approval-gated.
        if (hasAnyUnapprovedTool && DYNAMIC_DISPATCH_PATTERNS.any { it.containsMatchIn(code) }) {
            return true
        }

        // Check static `tools.<name>` accesses.
        val dotMatches = TOOL_DOT_ACCESS.findAll(code).map { it.groupValues[1] }.toList()
        var usesBatch = false
        for (name in dotMatches) {
            if (name == "batch") {
                usesBatch = true
                continue
            }
            if (innerNeedsApproval(name)) return true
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
): String = buildString {
    val fullyExposed = codemodeTools.filter { it.name in initialExposedToolNames }
    val nameOnly = codemodeTools.filter { it.name !in initialExposedToolNames }

    appendLine("<code_mode>")
    appendLine("You have a restricted QuickJS (ES2020) runtime via the `$CODE_MODE_TOOL_NAME` tool for MCP tools, Android device tools, and local JavaScript computation in a single turn.")
    appendLine("Runtime API (all `tools.*` calls are SYNCHRONOUS — do NOT use `async`/`await`):")
    appendLine("- `tools.search_tools({ query?, category?, limit? })` — search enabled codemode tools by keyword or category and return their full descriptions & JSON parameter schemas.")
    appendLine("- `tools.<toolName>(argsObject)` — invoke any enabled codemode tool synchronously and receive its parsed JSON result.")
    appendLine("- `tools.batch([{ tool, args }, ...])` — run up to $CODE_MODE_MAX_BATCH_CALLS codemode tool calls concurrently and return `[{ index, tool, ok, output|error }, ...]`.")
    appendLine("- `console.log(...)` — captured in `logs`. Return a value with `return ...` or as the final expression.")
    appendLine("Sandbox limits: no DOM/Node/network fetch, 64 MiB heap, max $CODE_MODE_MAX_TOOL_CALLS tool calls/script, ${CODE_MODE_TIMEOUT_MS / 1000}s timeout.")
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
            var __parse = function(raw) {
                var env = JSON.parse(raw);
                if (env && env.__cm_error) {
                    throw new Error(env.__cm_error);
                }
                return env ? env.result : null;
            };
            var __tools = {};
            __tools.search_tools = function(args) {
                return __parse(__cm_call("search_tools", JSON.stringify(args || {})));
            };
            __tools.call = function(name, args) {
                return __parse(__cm_call(String(name), JSON.stringify(args || {})));
            };
            __tools.batch = function(calls) {
                if (!Array.isArray(calls)) {
                    throw new Error("tools.batch expects an array of { tool, args } objects");
                }
                return __parse(__cm_batch(JSON.stringify(calls)));
            };
            var __names = $namesJson;
            for (var i = 0; i < __names.length; i++) {
                (function(n) {
                    __tools[n] = function(args) {
                        return __parse(__cm_call(n, JSON.stringify(args || {})));
                    };
                })(__names[i]);
            }
            Object.freeze(__tools);
            globalThis.tools = __tools;
            globalThis.searchTools = __tools.search_tools;
            globalThis.callTool = __tools.call;
            globalThis.batch = __tools.batch;
        })();
    """.trimIndent()
}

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
): Boolean {
    if (!needsApproval) return true
    if (allowCodeModeInnerTools) return true
    return if (toolName in ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
        approvedByUser || isHeadless
    } else {
        approvedByUser || isInnerToolAutoApproved(toolName)
    }
}

fun createCodeModeTool(
    codemodeTools: List<Tool>,
    initialExposedToolNames: Set<String>,
    onDiscovered: (Collection<String>) -> Unit = {},
    isInnerToolAutoApproved: (String) -> Boolean = { false },
    isHeadless: Boolean = false,
): Tool {
    val toolMap: Map<String, Tool> = codemodeTools.associateBy { it.name }
    val searchTool = toolSearchTool(
        availableToolNames = toolMap.keys,
        onDiscovered = onDiscovered,
    )
    val promptSection = buildCodeModeSystemPrompt(
        codemodeTools = codemodeTools,
        initialExposedToolNames = initialExposedToolNames,
    )

    return Tool(
        name = CODE_MODE_TOOL_NAME,
        description = """
            Execute restricted JavaScript (QuickJS ES2020, synchronous) with direct bindings to enabled MCP tools, Android device tools, and `tools.search_tools`. Chain multiple tool calls, filter/transform results, or run parallel batches via `tools.batch([...])` in a single turn. Do NOT use `async`/`await`.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("code", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Synchronous ES2020 JavaScript code. Use `tools.<name>(args)`, `tools.search_tools({ query, category })`, and `tools.batch([{ tool, args }])`. Return a value with `return ...` or as the last expression."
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

            suspend fun invokeInner(toolName: String, argsObj: JsonObject): Result<JsonElement> {
                val count = callCounter.incrementAndGet()
                if (count > CODE_MODE_MAX_TOOL_CALLS) {
                    val err = "code_mode exceeded maximum of $CODE_MODE_MAX_TOOL_CALLS tool calls in a single script"
                    recordCall(toolName, argsObj, ok = false, error = err)
                    return Result.failure(IllegalStateException(err))
                }

                if (toolName == "search_tools") {
                    return runCatching {
                        val parts = searchTool.execute(argsObj)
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

                val toolDef = toolMap[toolName]
                if (toolDef == null) {
                    val err = "Tool '$toolName' is not available in code_mode. Call tools.search_tools({ query: \"$toolName\" }) to inspect available tools."
                    recordCall(toolName, argsObj, ok = false, error = err)
                    return Result.failure(IllegalArgumentException(err))
                }

                val allowed = isCodeModeInnerToolAllowed(
                    toolName = toolName,
                    needsApproval = toolDef.needsApproval(argsObj),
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
            Thread {
                val logs = arrayListOf<String>()
                var qjs: QuickJSContext? = null
                try {
                    qjs = QuickJSContext.create()
                    qjs.setMemoryLimit(CODE_MODE_HEAP_LIMIT_BYTES)
                    qjs.setMaxStackSize(CODE_MODE_STACK_LIMIT_BYTES)
                    qjs.setConsole(object : QuickJSContext.Console {
                        private fun record(prefix: String, info: String?) {
                            if (logs.size < CODE_MODE_MAX_LOG_ENTRIES) {
                                logs.add("[$prefix] $info")
                            }
                        }
                        override fun log(info: String?) = record("LOG", info)
                        override fun info(info: String?) = record("INFO", info)
                        override fun warn(info: String?) = record("WARN", info)
                        override fun error(info: String?) = record("ERROR", info)
                    })

                    qjs.globalObject.setProperty("__cm_call", JSCallFunction { callArgs ->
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

                    qjs.evaluate(buildJsBootstrap(toolMap.keys))

                    // Support both expression-style scripts (final expression is returned) and
                    // function-body scripts with top-level `return ...;`.
                    val scriptToRun = try {
                        qjs.compile(code)
                        code
                    } catch (e: Throwable) {
                        if (e.message?.contains("return", ignoreCase = true) == true) {
                            "(function() {\n$code\n})()"
                        } else {
                            code
                        }
                    }

                    val evalResult = qjs.evaluate(scriptToRun)
                    val payload = buildJsonObject {
                        put("toolCalls", callCounter.get())
                        if (logs.isNotEmpty()) {
                            put("logs", JsonPrimitive(logs.joinToString("\n")))
                        }
                        put(
                            key = "result",
                            element = when (evalResult) {
                                null -> JsonNull
                                is QuickJSObject -> {
                                    val s = evalResult.stringify()
                                    runCatching { codeModeJson.parseToJsonElement(s) }
                                        .getOrElse { JsonPrimitive(s) }
                                }
                                is Boolean -> JsonPrimitive(evalResult)
                                is Number -> JsonPrimitive(evalResult)
                                else -> JsonPrimitive(evalResult.toString())
                            }
                        )
                    }
                    done.complete(payload.toString())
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

            val payload = withTimeoutOrNull(CODE_MODE_TIMEOUT_MS) { done.await() }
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
