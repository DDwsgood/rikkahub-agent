package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.MemoryCategory
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.time.LocalDate

/** Bind all operations to the same library, never to an owner supplied by a tool call. */
internal fun buildAssistantMemoryTools(
    json: Json,
    assistant: Assistant,
    repository: MemoryRepository,
    isTaskWorker: Boolean,
    today: LocalDate = LocalDate.now(),
): List<Tool> {
    if (!assistant.enableMemory) return emptyList()
    val owner = if (assistant.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else assistant.id.toString()
    if (isTaskWorker) {
        return listOf(buildMemoryRecallTool { repository.getMemoriesOfAssistant(owner) })
    }
    return buildMemoryTools(
        json = json,
        onCreation = { content, category, pinned -> repository.addMemory(owner, content, category, pinned) },
        onUpdate = { id, content, category, pinned ->
            repository.updateContent(id, content, category, pinned, expectedOwnerId = owner)
        },
        onDelete = { id -> repository.deleteMemory(id, expectedOwnerId = owner) },
        today = today,
    )
}

/**
 * On-demand RAG memory write tool for the Main Bot.
 *
 * Strictly writes ONLY to the searchable RAG memory library (NEVER modifies the fixed English
 * Core Profile Memory in the system prompt). Keeps entries ultra-short, durable, and free of
 * task-execution details, timestamps, or meta explanations.
 */
fun buildMemoryTools(
    json: Json,
    onCreation: suspend (content: String, category: String, pinned: Boolean) -> AssistantMemory,
    onUpdate: suspend (id: Int, content: String, category: String?, pinned: Boolean?) -> AssistantMemory,
    onDelete: suspend (Int) -> Unit,
    today: LocalDate = LocalDate.now(),
): List<Tool> = listOf(
    Tool(
        name = "memory_tool",
        description = """
            Manage the on-demand RAG memory library (loaded ONLY via tool search — never injected into system prompt).
            action: 'create' (+content), 'edit' (+id+content), 'delete' (+id). Pass `operations` array to batch.
            Rules: store ONLY durable, long-term facts. Be ultra-brief (key fact only, no timestamps, no 'remembered because...').
            NEVER store what happened in a specific task, workspace tool/file inventories, or secrets/credentials.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { add("create"); add("edit"); add("delete") })
                        put("description", "Operation to perform: create, edit, or delete")
                    })
                    put("id", buildJsonObject {
                        put("type", "integer")
                        put("description", "The id of the RAG memory record (required for edit/delete)")
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "Ultra-short durable fact only; no dates, no filler, no task logs")
                    })
                    put("operations", buildJsonObject {
                        put("type", "array")
                        put("description", "Multiple RAG memory operations to execute in one call.")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("action", buildJsonObject {
                                    put("type", "string")
                                    put("enum", buildJsonArray { add("create"); add("edit"); add("delete") })
                                })
                                put("id", buildJsonObject { put("type", "integer") })
                                put("content", buildJsonObject { put("type", "string") })
                            })
                            put("required", buildJsonArray { add("action") })
                        })
                    })
                },
                required = emptyList(),
            )
        },
        execute = { input ->
            suspend fun runOp(params: JsonObject): kotlinx.serialization.json.JsonElement {
                val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
                val rawCategory = params["category"]?.jsonPrimitive?.contentOrNull
                val normalizedCategory = rawCategory?.let { MemoryCategory.fromWire(it).wire }
                val pinned = params["pinned"]?.jsonPrimitive?.booleanOrNull
                return when (action) {
                    "create" -> {
                        val content = params["content"]?.jsonPrimitive?.contentOrNull?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: error("content is required")
                        json.encodeToJsonElement(
                            AssistantMemory.serializer(),
                            onCreation(content, normalizedCategory ?: MemoryCategory.PREFERENCES.wire, pinned ?: false),
                        )
                    }
                    "edit" -> {
                        val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                        val content = params["content"]?.jsonPrimitive?.contentOrNull?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: error("content is required")
                        json.encodeToJsonElement(
                            AssistantMemory.serializer(),
                            onUpdate(id, content, normalizedCategory, pinned),
                        )
                    }
                    "delete" -> {
                        val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                        onDelete(id)
                        buildJsonObject {
                            put("success", true)
                            put("id", id)
                        }
                    }
                    else -> error("unknown action: $action, must be one of [create, edit, delete]")
                }
            }

            val params = input.jsonObject
            val ops = params["operations"] as? JsonArray
            val payload = if (ops != null) {
                require(ops.isNotEmpty()) { "operations must not be empty" }
                buildJsonObject {
                    put("results", buildJsonArray {
                        ops.forEachIndexed { idx, elem ->
                            val opObj = elem as? JsonObject ?: error("operations[$idx] must be an object")
                            add(runOp(opObj))
                        }
                    })
                }
            } else {
                runOp(params)
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    )
)

/**
 * Pure relevance ranker for RAG memory lookup (supports both Latin tokens and CJK 2-grams).
 */
internal fun rankRagMemories(
    allMemories: List<AssistantMemory>,
    query: String,
    limit: Int = 10,
): List<AssistantMemory> {
    val safeLimit = limit.coerceIn(1, 50)
    val q = query.trim().lowercase()
    if (q.isEmpty()) {
        return allMemories.sortedByDescending { it.updatedAtMs }.take(safeLimit)
    }

    val terms = extractSearchTerms(q)
    return allMemories
        .mapNotNull { mem ->
            val text = mem.content.lowercase()
            var score = 0.0
            if (text.contains(q)) score += 10.0
            for (term in terms) {
                if (text.contains(term)) {
                    score += if (term.length >= 3) 3.0 else 1.5
                }
            }
            if (score > 0.0) mem to score else null
        }
        .sortedWith(
            compareByDescending<Pair<AssistantMemory, Double>> { it.second }
                .thenByDescending { it.first.updatedAtMs }
        )
        .take(safeLimit)
        .map { it.first }
}

private fun extractSearchTerms(normalizedQuery: String): Set<String> {
    val terms = linkedSetOf<String>()
    // Latin/digit words
    Regex("""[a-z0-9_.-]{2,}""").findAll(normalizedQuery).forEach { terms += it.value }
    // CJK substrings & 2-grams so Chinese/Japanese/Korean queries match flexibly
    Regex("""[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]+""").findAll(normalizedQuery).forEach { match ->
        val seg = match.value
        terms += seg
        if (seg.length >= 2) {
            for (i in 0 until seg.length - 1) {
                terms += seg.substring(i, i + 2)
            }
        }
    }
    return terms
}

/**
 * On-demand RAG memory search tool. Returned results stay strictly in ToolResult messages and
 * are NEVER injected into the system prompt, preserving KV prompt-cache prefix stability.
 */
fun buildMemoryRecallTool(
    toolName: String = "memory_recall",
    loadMemories: suspend () -> List<AssistantMemory>,
): Tool = Tool(
    name = toolName,
    description = "Search the on-demand RAG long-term memory library by keywords. Results are returned as tool output (never added to system prompt).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Keywords or short phrase to search for; omit to list most recent RAG memories.")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Max entries to return (default 10, max 30).")
                })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val query = obj["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 30)
        val all = loadMemories()
        val matched = rankRagMemories(all, query, limit)
        val payload = buildJsonObject {
            put("total_in_library", all.size)
            put("count", matched.size)
            put("memories", buildJsonArray {
                matched.forEach { m ->
                    add(buildJsonObject {
                        put("id", m.id)
                        put("content", m.content)
                    })
                }
            })
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
