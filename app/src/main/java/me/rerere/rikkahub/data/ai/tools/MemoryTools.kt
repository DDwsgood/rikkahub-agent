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
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.utils.toLocalString
import java.time.LocalDate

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
            Manage unified L1 Bot Notes across conversations (Single-Writer: Main Bot only).
            action: 'create' (+content, optional category/pinned), 'edit' (+id+content, optional category/pinned), 'delete' (+id).
            Categories: 'preferences' | 'projects' | 'routines' | 'decisions'.
            Pass `operations` (array) to batch multiple memory edits in one call.
            Merge similar facts instead of duplicating. Never store secrets/passwords/health/politics. Today is ${today.toLocalString(true)}.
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
                        put("description", "The id of the memory record (required for edit/delete)")
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "The content of the memory record (required for create/edit)")
                    })
                    put("category", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray {
                            add("preferences"); add("projects"); add("routines"); add("decisions")
                        })
                        put("description", "L1 Bot Note category (default 'preferences')")
                    })
                    put("pinned", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Pin critical constraints/preferences near the top of L1 memory")
                    })
                    put("operations", buildJsonObject {
                        put("type", "array")
                        put("description", "Multiple memory operations to execute in one call.")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("action", buildJsonObject {
                                    put("type", "string")
                                    put("enum", buildJsonArray { add("create"); add("edit"); add("delete") })
                                })
                                put("id", buildJsonObject { put("type", "integer") })
                                put("content", buildJsonObject { put("type", "string") })
                                put("category", buildJsonObject {
                                    put("type", "string")
                                    put("enum", buildJsonArray {
                                        add("preferences"); add("projects"); add("routines"); add("decisions")
                                    })
                                })
                                put("pinned", buildJsonObject { put("type", "boolean") })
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
                        val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
                        json.encodeToJsonElement(
                            AssistantMemory.serializer(),
                            onCreation(content, normalizedCategory ?: MemoryCategory.PREFERENCES.wire, pinned ?: false),
                        )
                    }
                    "edit" -> {
                        val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                        val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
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
 * Read-only L1 memory lookup tool for isolated Task Sessions so workers can query
 * relevant Bot Notes on demand without mutating shared memory (Single-Writer discipline).
 */
fun buildMemoryRecallTool(
    loadMemories: suspend () -> List<AssistantMemory>,
): Tool = Tool(
    name = "memory_recall",
    description = "Read-only search over the Bot's unified L1 memories (preferences, projects, routines, decisions). Workers cannot edit memories directly; suggest new facts via `task_report.suggested_memories`.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional keyword filter (case-insensitive); omit to list all")
                })
                put("category", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray {
                        add("preferences"); add("projects"); add("routines"); add("decisions")
                    })
                    put("description", "Optional category filter")
                })
            },
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val query = obj["query"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val category = obj["category"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
        val all = loadMemories()
        val filtered = all.filter { m ->
            val catMatch = category.isEmpty() || m.category.equals(category, ignoreCase = true)
            val queryMatch = query.isEmpty() || m.content.contains(query, ignoreCase = true)
            catMatch && queryMatch
        }
        val payload = buildJsonObject {
            put("count", filtered.size)
            put("memories", buildJsonArray {
                filtered.forEach { m ->
                    add(buildJsonObject {
                        put("id", m.id)
                        put("category", m.category)
                        put("pinned", m.pinned)
                        put("content", m.content)
                    })
                }
            })
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
