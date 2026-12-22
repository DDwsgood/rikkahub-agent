package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.InputSchema

private const val REF = "\$ref"

/**
 * 将 MCP 工具的 inputSchema 转成内部 [InputSchema]。
 *
 * [InputSchema.Obj] 不携带 `$defs`，且部分 provider（如 Gemini）不接受 `$ref`，
 * 因此在这里把文档内引用（`#/...`）内联展开，避免发出悬空引用导致整个请求被拒绝。
 */
internal fun ToolSchema.toSchema(): InputSchema {
    val properties = properties ?: JsonObject(emptyMap())
    val root = JsonObject(buildMap {
        put("type", JsonPrimitive(type))
        put("properties", properties)
        defs?.let { put("\$defs", it) }
    })
    return InputSchema.Obj(
        properties = inlineSchemaMap(properties, root, emptySet(), SchemaBudget(), 0),
        required = required,
    )
}

// 值为子 Schema（或子 Schema 数组）的关键字
private val SCHEMA_KEYWORDS = setOf(
    "items", "prefixItems", "additionalItems", "unevaluatedItems", "contains",
    "additionalProperties", "unevaluatedProperties", "propertyNames",
    "allOf", "anyOf", "oneOf", "not", "if", "then", "else", "contentSchema",
)

// 值为「名称 -> 子 Schema」映射的关键字
private val SCHEMA_MAP_KEYWORDS = setOf(
    "properties", "patternProperties", "dependentSchemas", "\$defs", "definitions",
)

// Share a single budget across siblings. Limiting just the $ref chain does not
// bound repeated expansion of a small, branching graph.
private class SchemaBudget(var remaining: Int = 8192)

private fun inlineSchemaMap(
    schemas: JsonObject, root: JsonObject, resolving: Set<String>, budget: SchemaBudget, depth: Int,
): JsonObject = JsonObject(schemas.mapValues { inlineSchema(it.value, root, resolving, budget, depth) })

/**
 * 只沿承载子 Schema 的关键字向下遍历；`enum`、`const`、`default`、`examples` 等字面量数据
 * 即使含有 `$ref` 字段也原样保留。
 */
private fun inlineSchema(
    schema: JsonElement, root: JsonObject, resolving: Set<String>, budget: SchemaBudget, depth: Int,
): JsonElement {
    require(depth <= 64 && --budget.remaining >= 0) { "MCP schema expansion limit exceeded" }
    if (schema !is JsonObject) return schema
    val ref = (schema[REF] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val inlined = (if (ref != null) schema - REF else schema).mapValues { (key, value) ->
        when {
            key in SCHEMA_KEYWORDS && value is JsonArray ->
                JsonArray(value.map { inlineSchema(it, root, resolving, budget, depth + 1) })

            key in SCHEMA_KEYWORDS -> inlineSchema(value, root, resolving, budget, depth + 1)
            key in SCHEMA_MAP_KEYWORDS && value is JsonObject -> inlineSchemaMap(value, root, resolving, budget, depth + 1)
            else -> value
        }
    }
    if (ref == null) return JsonObject(inlined)

    val target = root.resolvePointer(ref) as? JsonObject
    val expanded = when {
        // 无法解析的引用（外部 URL、指针不存在）退化为不限制类型
        target == null -> emptyMap()
        // 循环引用无法完全展开，在回到自身的位置只保留类型
        ref in resolving -> target.filterKeys { it == "type" }
        else -> inlineSchema(target, root, resolving + ref, budget, depth + 1) as JsonObject
    }
    // 与 $ref 同级的关键字（description、default 等）覆盖被引用的定义
    return JsonObject(expanded + inlined)
}

/**
 * 解析文档内 JSON Pointer 引用（如 `#/$defs/Foo`），找不到时返回 null。
 * URI fragment 标识符需先按 RFC 6901 §6 做 percent-decoding（如 `%20`），再按
 * `~1` / `~0` 解转义；`+` 不转空格，非法 `%` 序列直接视为无法解析。
 */
private fun JsonObject.resolvePointer(ref: String): JsonElement? {
    if (ref != "#" && !ref.startsWith("#/")) return null
    if (ref == "#") return this
    val tokens = mutableListOf<String>()
    for (rawToken in ref.removePrefix("#/").split('/')) {
        val decoded = percentDecodeUtf8(rawToken) ?: return null
        tokens += decoded.replace("~1", "/").replace("~0", "~")
    }
    return tokens.fold<String, JsonElement?>(this) { current, token ->
        when (current) {
            is JsonObject -> current[token]
            is JsonArray -> token.toIntOrNull()?.let(current::getOrNull)
            else -> null
        }
    }
}

private fun percentDecodeUtf8(raw: String): String? {
    if ('%' !in raw) return raw
    val bytes = java.io.ByteArrayOutputStream(raw.length)
    var index = 0
    while (index < raw.length) {
        val ch = raw[index]
        if (ch == '%') {
            if (index + 2 >= raw.length) return null
            val hi = raw[index + 1].digitToIntOrNull(16) ?: return null
            val lo = raw[index + 2].digitToIntOrNull(16) ?: return null
            bytes.write((hi shl 4) or lo)
            index += 3
        } else {
            val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
            bytes.write(utf8, 0, utf8.size)
            index += 1
        }
    }
    return runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray()))
            .toString()
    }.getOrNull()
}
