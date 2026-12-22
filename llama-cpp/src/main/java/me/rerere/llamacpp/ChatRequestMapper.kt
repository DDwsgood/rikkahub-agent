package me.rerere.llamacpp

import kotlinx.serialization.json.Json
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.json.JSONArray
import org.json.JSONObject

/**
 * Converts the app's messages and tools into the OpenAI-shaped request that
 * llama.cpp's chat template layer consumes.
 */
/** Thrown when the non-droppable prompt (system + newest turn) exceeds the model budget. */
class PromptBudgetExceededException(message: String) : IllegalStateException(message)

object ChatRequestMapper {

    fun toRequestJson(
        messages: List<UIMessage>,
        tools: List<Tool>,
        temperature: Float? = null,
        topP: Float? = null,
        enableThinking: Boolean? = null,
    ): String {
        val root = JSONObject()
        root.put("messages", messagesArray(messages))
        if (tools.isNotEmpty()) {
            root.put("tools", toolsArray(tools))
        }
        temperature?.let { root.put("temperature", it.toDouble()) }
        topP?.let { root.put("top_p", it.toDouble()) }
        enableThinking?.let { root.put("enable_thinking", it) }
        return root.toString()
    }

    /**
     * Drops the oldest non-system turn groups until the serialized `messages` array fits
     * [budgetBytes]. [budgetBytes] is the budget for the whole serialized messages array,
     * including system messages; the caller already reserves tool schemas separately. This
     * intentionally counts the system prompt exactly once (its actual JSON wire size).
     *
     * A turn group is an assistant message plus any immediately following TOOL-role
     * messages, so trimming can never leave a tool result orphaned or a tool_calls message
     * without its result. System messages and the newest non-system group are always kept.
     * If the unavoidable payload (system prompt + newest group) still exceeds the budget this
     * throws [PromptBudgetExceededException] instead of silently sending an oversized prompt.
     * Sizes are computed once per group (O(N)) and include the exact array brackets/commas.
     */
    fun trimToBudget(messages: List<UIMessage>, budgetBytes: Int): List<UIMessage> {
        if (messages.isEmpty()) return messages
        val budget = budgetBytes.coerceAtLeast(0)

        data class Group(val indices: List<Int>, val wireSizes: List<Int>, val droppable: Boolean) {
            val wireBytes: Int get() = wireSizes.sum()
            val wireCount: Int get() = wireSizes.size
        }

        fun wireSizesOf(indices: List<Int>): List<Int> {
            val array = messagesArray(indices.map { messages[it] })
            return buildList(array.length()) {
                for (k in 0 until array.length()) {
                    add(wireMessage(array.getJSONObject(k)))
                }
            }
        }

        val groups = mutableListOf<Group>()
        var i = 0
        while (i < messages.size) {
            val message = messages[i]
            if (message.role == MessageRole.SYSTEM) {
                groups += Group(listOf(i), wireSizesOf(listOf(i)), droppable = false)
                i++
                continue
            }
            val indices = mutableListOf(i)
            if (message.role == MessageRole.ASSISTANT) {
                var j = i + 1
                while (j < messages.size && messages[j].role == MessageRole.TOOL) {
                    indices += j
                    j++
                }
            }
            groups += Group(indices, wireSizesOf(indices), droppable = true)
            i = indices.last() + 1
        }

        var totalWireBytes = groups.sumOf { it.wireBytes }
        var totalWireCount = groups.sumOf { it.wireCount }
        fun serializedBytes(): Int =
            2 + totalWireBytes + (totalWireCount - 1).coerceAtLeast(0)

        if (serializedBytes() <= budget) return messages

        val newestDroppable = groups.indexOfLast { it.droppable }
        val dropped = mutableSetOf<Int>()
        while (serializedBytes() > budget) {
            val victimIndex = groups.indices.firstOrNull { index ->
                index != newestDroppable &&
                    groups[index].droppable &&
                    groups[index].indices.none { it in dropped }
            } ?: break
            val victim = groups[victimIndex]
            dropped += victim.indices
            totalWireBytes -= victim.wireBytes
            totalWireCount -= victim.wireCount
        }
        val remainingBytes = serializedBytes()
        if (remainingBytes > budget) {
            throw PromptBudgetExceededException(
                "Prompt requires $remainingBytes bytes but the model budget allows $budget bytes " +
                    "after reserving tool schemas",
            )
        }
        if (dropped.isEmpty()) return messages
        return messages.filterIndexed { index, _ -> index !in dropped }
    }

    private fun wireMessage(obj: JSONObject): Int = obj.toString().toByteArray(Charsets.UTF_8).size

    fun toolDeclarations(tools: List<Tool>): List<ToolDeclaration> {
        val array = toolsArray(tools)
        return tools.mapIndexed { index, tool ->
            ToolDeclaration(
                name = tool.name,
                jsonBytes = array.getJSONObject(index).toString().toByteArray().size,
            )
        }
    }

    private fun messagesArray(messages: List<UIMessage>): JSONArray {
        val array = JSONArray()
        for (message in messages) {
            if (message.role == MessageRole.ASSISTANT) {
                addAssistantMessages(array, message)
            } else {
                addPlainMessage(array, message)
            }
        }
        return array
    }

    /** Render non-text content as explicit placeholders instead of silently dropping it. */
    private fun placeholdersFor(parts: List<UIMessagePart>): String = buildString {
        for (part in parts) {
            when (part) {
                is UIMessagePart.Text -> append(part.text)
                is UIMessagePart.Image -> append("[image]")
                is UIMessagePart.Audio -> append("[audio]")
                is UIMessagePart.Video -> append("[video]")
                is UIMessagePart.Document -> append("[document: ${part.fileName}]")
                is UIMessagePart.Reasoning -> append("[reasoning]")
                else -> Unit
            }
        }
    }

    private fun addPlainMessage(array: JSONArray, message: UIMessage) {
        val role = when (message.role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.TOOL -> "tool"
            MessageRole.ASSISTANT -> "assistant" // handled by addAssistantMessages
        }
        val text = placeholdersFor(message.parts)
        array.put(JSONObject().put("role", role).put("content", text))
    }

    /**
     * Splits an assistant message on tool boundaries using the same grouping the app's
     * own Chat Completions provider uses.
     */
    private fun addAssistantMessages(array: JSONArray, message: UIMessage) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<UIMessagePart>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    contentBuffer += group.parts
                }

                is PartGroup.Tools -> {
                    assistantMessage(contentBuffer, group.tools)?.let { array.put(it) }
                    contentBuffer.clear()
                    for (tool in group.tools) {
                        array.put(toolResultMessage(tool))
                    }
                }
            }
        }

        assistantMessage(contentBuffer, emptyList())?.let { array.put(it) }
    }

    /** Null when there is nothing to say and nothing was called, matching the reference. */
    private fun assistantMessage(contentParts: List<UIMessagePart>, tools: List<UIMessagePart.Tool>): JSONObject? {
        val text = placeholdersFor(contentParts)
        if (text.isBlank() && tools.isEmpty()) return null

        val obj = JSONObject().put("role", "assistant").put("content", text)
        if (tools.isNotEmpty()) {
            val calls = JSONArray()
            for (part in tools) {
                calls.put(
                    JSONObject()
                        .put("id", part.toolCallId)
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", part.toolName)
                                .put("arguments", part.inputAsJson().toString()),
                        )
                )
            }
            obj.put("tool_calls", calls)
        }
        return obj
    }

    private fun toolResultMessage(tool: UIMessagePart.Tool): JSONObject {
        val output = placeholdersFor(tool.output)
        return JSONObject()
            .put("role", "tool")
            .put("name", tool.toolName)
            .put("tool_call_id", tool.toolCallId)
            .put("content", output)
    }

    private fun toolsArray(tools: List<Tool>): JSONArray {
        val array = JSONArray()
        for (tool in tools) {
            val schema = tool.parameters()
            val schemaJson = if (schema == null) {
                JSONObject().put("type", "object").put("properties", JSONObject())
            } else {
                JSONObject(Json.encodeToString(InputSchema.serializer(), schema))
            }
            array.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", tool.name)
                            .put("description", tool.description)
                            .put("parameters", schemaJson)
                    )
            )
        }
        return array
    }
}
