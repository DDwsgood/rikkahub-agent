package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.supportedBuiltInTools
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import kotlin.uuid.Uuid

/**
 * Legacy two-argument predicate kept for callers/tests that only reason about the stored
 * model setting. New runtime code must use the provider/mode-aware overload below so a
 * disabled or unsupported built-in search always falls back to the local `search_web` tool.
 */
internal fun shouldUseExternalWebSearch(assistant: Assistant, model: Model): Boolean {
    return assistant.enableWebSearch && BuiltInTools.Search !in model.tools
}

/**
 * Resolve the provider server-side built-in tools that may actually be sent for a request.
 *
 * Built-in server tools are explicit per-model opt-ins (`Model.tools`), but only the provider
 * implementation's supported subset is meaningful. Manual approval mode never silently sends
 * provider-side tools: unless the user explicitly opted in via the persisted manual-mode
 * consent, built-ins are disabled and local fallback tools (notably `search_web`) are mounted
 * instead. AUTO_REVIEW/FULL_ACCESS/headless requests honor the explicit supported model opt-in.
 */
internal fun resolveEffectiveBuiltInTools(
    model: Model,
    provider: ProviderSetting?,
    mode: ChatPermissionMode?,
    allowRemoteBuiltInToolsInManual: Boolean,
): Set<BuiltInTools> {
    if (model.tools.isEmpty()) return emptySet()
    val supported = provider?.supportedBuiltInTools().orEmpty()
    if (supported.isEmpty()) return emptySet()
    if (mode == ChatPermissionMode.MANUAL && !allowRemoteBuiltInToolsInManual) return emptySet()
    return model.tools.filterTo(linkedSetOf()) { it in supported }
}

/**
 * Whether local search/web tools should be mounted for this request. Search intent exists
 * when the assistant enables local web search OR the model opted into built-in search.
 * Local `search_web` is mounted whenever effective built-in search is unavailable (manual
 * mode without explicit consent, unsupported provider, or no configured built-in search), so
 * search capability is never silently lost.
 */
internal fun shouldUseExternalWebSearch(
    assistant: Assistant,
    model: Model,
    provider: ProviderSetting?,
    mode: ChatPermissionMode?,
    allowRemoteBuiltInToolsInManual: Boolean,
    forceTaskSearch: Boolean = false,
): Boolean {
    val wantsSearch = forceTaskSearch || assistant.enableWebSearch || BuiltInTools.Search in model.tools
    if (!wantsSearch) return false
    val effective = resolveEffectiveBuiltInTools(
        model = model,
        provider = provider,
        mode = mode,
        allowRemoteBuiltInToolsInManual = allowRemoteBuiltInToolsInManual,
    )
    return BuiltInTools.Search !in effective
}

internal fun toolsForSearchRequest(
    base: List<Tool>,
    fallback: Collection<Tool>,
    builtIns: Set<BuiltInTools>,
    authorized: ((String) -> Boolean)?,
): List<Tool> {
    if (fallback.isEmpty() || BuiltInTools.Search in builtIns) return base
    return (base + fallback.filter { authorized?.invoke(it.name) != false }).distinctBy { it.name }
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
