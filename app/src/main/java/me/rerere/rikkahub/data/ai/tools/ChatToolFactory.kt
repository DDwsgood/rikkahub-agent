package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid

internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

class InvalidMcpServerNamesException(val names: List<String>) :
    IllegalStateException("Invalid MCP server names: ${names.joinToString(", ")}")

class ChatToolFactory(
    private val mcpManager: McpManager,
) {
    /**
     * Validates that every enabled MCP server's name can form a valid `mcp__<name>__tool`
     * surface, throwing [InvalidMcpServerNamesException] otherwise. Returns the available
     * tools so callers don't have to re-fetch them.
     */
    suspend fun validateMcpServerNames(assistantId: Uuid): List<Triple<Uuid, String, McpTool>> {
        val mcpTools = mcpManager.getAllAvailableTools(assistantId)
        val invalidNames = mcpTools
            .map { it.second }
            .distinct()
            .filter { name -> name.isEmpty() || !name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' } }
        if (invalidNames.isNotEmpty()) {
            throw InvalidMcpServerNamesException(invalidNames)
        }
        return mcpTools
    }
}
