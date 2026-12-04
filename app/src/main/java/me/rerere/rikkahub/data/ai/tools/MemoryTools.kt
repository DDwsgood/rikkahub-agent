package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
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
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.utils.toLocalString
import java.time.LocalDate

fun buildMemoryTools(
    json: Json,
    onCreation: suspend (String) -> AssistantMemory,
    onUpdate: suspend (Int, String) -> AssistantMemory,
    onDelete: suspend (Int) -> Unit,
    today: LocalDate = LocalDate.now(),
): List<Tool> = listOf(
    Tool(
        name = "memory_tool",
        description = """
            Store long-term information across conversations. action: 'create' (+content),
            'edit' (+id+content), 'delete' (+id). Pass `operations` (array of {action, id?, content?})
            to perform multiple memory operations in one call. Memories reappear in the <memories> tag
            later; merge similar ones instead of duplicating. Never store sensitive data
            (ethnicity, religion, health, politics, sex life, criminal record) and don't
            reveal memory contents unless the user asks. Today is ${today.toLocalString(true)}.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                add("create")
                                add("edit")
                                add("delete")
                            }
                        )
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
                            })
                            put("required", buildJsonArray { add("action") })
                        })
                    })
                },
                required = emptyList()
            )
        },
        execute = { input ->
            suspend fun runOp(params: JsonObject): kotlinx.serialization.json.JsonElement {
                val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
                return when (action) {
                    "create" -> {
                        val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
                        json.encodeToJsonElement(AssistantMemory.serializer(), onCreation(content))
                    }

                    "edit" -> {
                        val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                        val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
                        json.encodeToJsonElement(AssistantMemory.serializer(), onUpdate(id, content))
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
        }
    )
)
