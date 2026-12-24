package me.rerere.rikkahub.data.ai

/**
 * Single place for assembling the system prompt that is sent to every provider.
 *
 * Callers provide pre-rendered sections so the ordering and formatting live in one spot
 * rather than being reimplemented in GenerationHandler and the provider adapters.
 *
 * Ordering is **stable-first**: the assistant prompt and tool prompts (byte-identical turn
 * to turn) come first, then the volatile sections (memory, recent chats, per-call
 * addendum) that change between turns. This lets prompt caching work: auto-caching
 * providers (OpenAI/DeepSeek/Grok/Gemini) reuse the stable byte-prefix, and OpenRouter's
 * explicit cache_control breakpoint is placed at the stable/volatile boundary (see
 * ChatCompletionsAPI). Volatile text in the prefix busts the cache every turn, which is
 * what happened before when memory was enabled.
 */
class SystemPromptBuilder {

    companion object {
        const val PROCESS_REPORTING_PROMPT =
            "You **must** report your working process during task.Update the user on meaningful progress, a decision, a major finding, a blocker, or a need for intervention, so material changes stay trackable.Do not report only when you'll be idle.\n" +
                "**ALL** communication is in the language the user uses."
    }

    /**
     * Returns the system prompt split into `(stable, volatile)`.
     * - stable: assistant prompt + communication policy + tool guidance + tool prompts + fixed English core memory at the tail.
     * - volatile: legacy memory fallback (if any) + recent chats + per-call dynamic state/addendum.
     * Either may be blank.
     */
    fun buildSections(
        assistantPrompt: String,
        memoryPrompt: String = "",
        recentChatsPrompt: String = "",
        toolPrompts: List<String> = emptyList(),
        systemAddendum: String? = null,
        coreMemoryPrompt: String = "",
        includeProcessReporting: Boolean = true,
    ): Pair<String, String> {
        val stable = buildString {
            if (assistantPrompt.isNotBlank()) append(assistantPrompt)
            if (includeProcessReporting) {
                if (isNotEmpty()) appendLine()
                append(PROCESS_REPORTING_PROMPT)
            }
            if (toolPrompts.isNotEmpty()) {
                if (isNotEmpty()) appendLine()
                appendLine("Tool guidance: prefer low-cost text tools before visual ones. Core file/search/memory tools (`workspace_read_file`, `workspace_write_file`, `workspace_edit_file`, `workspace_export_to_downloads`, `search_web`, `memory_tool`) natively accept batch arrays (`paths`/`files`/`edits`/`queries`/`operations`) to act on multiple targets in one call. Use `code_mode` (restricted JS runtime) to run MCP and Android device tools efficiently; call `tools.search_tools(...)` inside `code_mode` to inspect full schemas of unlisted tools.")
                toolPrompts.forEachIndexed { index, toolPrompt ->
                    if (index > 0) appendLine()
                    append(toolPrompt)
                }
            }
            if (coreMemoryPrompt.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                appendLine()
                append(coreMemoryPrompt.trim())
            }
        }.trim()

        val volatile = buildString {
            if (memoryPrompt.isNotBlank()) append(memoryPrompt)
            if (recentChatsPrompt.isNotBlank()) {
                if (isNotEmpty()) appendLine()
                append(recentChatsPrompt)
            }
            if (!systemAddendum.isNullOrBlank()) {
                if (isNotEmpty()) appendLine()
                append(systemAddendum)
            }
        }.trim()

        return stable to volatile
    }

    /** Combined single-string prompt (stable then volatile), for callers/providers that do
     *  not split into cache blocks. */
    fun build(
        assistantPrompt: String,
        memoryPrompt: String = "",
        recentChatsPrompt: String = "",
        toolPrompts: List<String> = emptyList(),
        systemAddendum: String? = null,
        coreMemoryPrompt: String = "",
        includeProcessReporting: Boolean = true,
    ): String {
        val (stable, volatile) = buildSections(
            assistantPrompt = assistantPrompt,
            memoryPrompt = memoryPrompt,
            recentChatsPrompt = recentChatsPrompt,
            toolPrompts = toolPrompts,
            systemAddendum = systemAddendum,
            coreMemoryPrompt = coreMemoryPrompt,
            includeProcessReporting = includeProcessReporting,
        )
        return listOf(stable, volatile).filter { it.isNotBlank() }.joinToString("\n")
    }
}
