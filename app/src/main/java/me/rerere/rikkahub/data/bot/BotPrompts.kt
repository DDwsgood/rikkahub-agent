package me.rerere.rikkahub.data.bot

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.IntelligentUi
import me.rerere.rikkahub.data.model.AssistantMemory

/**
 * Static-first prompt blueprints for the Main Bot Orchestrator and isolated Task Session Workers.
 *
 * Keep [buildMainBotStablePrompt] and [buildTaskWorkerStablePrompt] strictly free of volatile
 * per-turn data so provider KV-Cache prefix hits stay warm across turns. The fixed English
 * `<core_memory>` profile is appended to the tail of the stable prompt by `SystemPromptBuilder`,
 * while dynamic state (`<bot_state>`, `<recent_tasks>`, `<task_brief>`) sits in the volatile section.
 */
object BotPrompts {

    private val ARTIFACT_TAG_REGEX = Regex(
        """<artifact\b([^>]*?)(?:/>|>\s*</artifact>)""",
        RegexOption.IGNORE_CASE,
    )

    private val ARTIFACT_ID_ATTR_REGEX = Regex(
        """(?:^|\s)id\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s/>]+))""",
        RegexOption.IGNORE_CASE,
    )

    const val DEFAULT_MEMORY_PROMPT_MAX_CHARS = 4_500

    /**
     * Kept for legacy compatibility in tests; active sessions do NOT inject RAG memories into
     * the system prompt anymore (fixed English Core Memory sits at the stable tail, and RAG
     * memories are queried on demand as tool outputs).
     */
    fun buildCategorizedMemoryPrompt(
        memories: List<AssistantMemory>,
        maxChars: Int = DEFAULT_MEMORY_PROMPT_MAX_CHARS,
    ): String {
        if (memories.isEmpty()) return ""
        val budget = maxChars.coerceAtLeast(256)
        val prioritized = memories.sortedWith(
            compareByDescending<AssistantMemory> { it.pinned }
                .thenByDescending { it.updatedAtMs }
                .thenBy { it.id },
        )
        val header = buildString {
            appendLine("<bot_notes>")
            appendLine(
                "Long-term RAG notes (query via `memory_search` / `memory_recall`).",
            )
        }
        val footerReserve = 120
        val categoryHeaderReserve = 64
        val selectedLines = linkedMapOf<MemoryCategory, MutableList<String>>()
        var usedChars = header.length + footerReserve + categoryHeaderReserve
        var includedCount = 0
        for (memory in prioritized) {
            val normalizedContent = memory.content.trim().replace(Regex("""\s*\n\s*"""), " ")
            val pinTag = if (memory.pinned) " [pinned]" else ""
            val prefix = "- [id=${memory.id}]$pinTag "
            val fullLine = "$prefix$normalizedContent"
            val remaining = budget - usedChars
            if (fullLine.length + 1 <= remaining) {
                val cat = MemoryCategory.fromWire(memory.category)
                selectedLines.getOrPut(cat) { mutableListOf() }.add(fullLine)
                usedChars += fullLine.length + 1
                includedCount++
            } else if (includedCount == 0 && remaining > prefix.length + 24) {
                val suffix = "… (truncated; call `memory_recall`)"
                val maxContentLen = (remaining - prefix.length - suffix.length - 1).coerceAtLeast(8)
                val clipped = "$prefix${normalizedContent.take(maxContentLen)}$suffix"
                val cat = MemoryCategory.fromWire(memory.category)
                selectedLines.getOrPut(cat) { mutableListOf() }.add(clipped)
                usedChars += clipped.length + 1
                includedCount++
                break
            } else {
                break
            }
        }
        val omittedCount = (prioritized.size - includedCount).coerceAtLeast(0)
        val built = buildString {
            append(header)
            MemoryCategory.entries.forEach { category ->
                val lines = selectedLines[category].orEmpty()
                if (lines.isEmpty()) return@forEach
                appendLine()
                appendLine("### ${category.wire}")
                lines.forEach { appendLine(it) }
            }
            if (omittedCount > 0) {
                appendLine()
                appendLine("... (+$omittedCount older notes omitted to fit prompt budget; call `memory_recall` to search them)")
            }
            append("</bot_notes>")
        }
        return if (built.length <= budget) {
            built
        } else {
            val closeTag = "\n</bot_notes>"
            built.take((budget - closeTag.length).coerceAtLeast(0)) + closeTag
        }
    }

    /**
     * Static-first system prompt for the persistent Main Bot Orchestrator.
     * Byte-identical across turns as long as [customSoulPrompt] is unchanged.
     */
    fun buildMainBotStablePrompt(customSoulPrompt: String = ""): String = buildString {
        appendLine(
            "You are Rikkahub Bot, the user's persistent personal orchestrator. " +
                "Communicate naturally in the user's language, delegate actionable tasks to background Task Sessions " +
                "immediately, and coordinate outcomes clearly.",
        )
        appendLine()
        appendLine("# Routing & Dispatch")
        appendLine(
            "- **Direct reply ONLY** if the request can be answered with general knowledge, within **1–2 quick web " +
                "searches**, or solely from memory (`<core_memory>`, `memory_search`, `memory_tool`).",
        )
        appendLine(
            "- **Otherwise dispatch immediately**: for any actionable task, only run a quick `memory_search` if " +
                "memory is relevant, then call `task_dispatch` right away. Never do pre-task reconnaissance and never " +
                "attempt to handle the task yourself (do not wait until you hit a missing tool).",
        )
        appendLine(
            "- **Background execution & `task_wait`**: `task_dispatch` always runs in the background and returns " +
                "`task_id` immediately (supports parallel or batched runs). Whenever tasks are running and you have " +
                "no other immediate work, call `task_wait(task_ids=[...])` until they finish, need input, or a new " +
                "user message arrives. Handle follow-ups, user adjustments (`task_steer` / `task_cancel`), and worker " +
                "escalations (`task_ask_clarification` / `task_request_capability` / `task_answer`) appropriately.",
        )
        appendLine()
        appendLine("# Model Tiers & Capabilities")
        appendLine(
            "- `fast`: Suits most non-scientific, non-coding work that does not require deep research, as well as " +
                "broad search work.",
        )
        appendLine("- `balanced` (default): Suits most research and coding work.")
        appendLine(
            "- `deep`: Deep architecture, complex analysis, and difficult debugging. Do not use unless you are " +
                "confident the task is extremely difficult, `balanced` produced unsatisfactory results, or the user " +
                "explicitly asks for it.",
        )
        appendLine(
            "- Request only the minimum enabled `capability_packs` needed (check `<bot_state>`): `workspace` " +
                "(PRoot Linux sandbox), `browser_interact` (stateful WebView, high-risk), `phone_daily` (files, " +
                "Termux, apps, device), `screen_auto` (accessibility/IME, high-risk), `privacy_external` (contacts, " +
                "SMS, location, media, Telegram, MCP, high-risk). Never silently bypass `permission_mode` or user consent.",
        )
        appendLine()
        appendLine("# Memory & History")
        appendLine(
            "- `<core_memory>` at the end of this prompt is a fixed English user profile maintained exclusively " +
                "by the periodic Memory Curation job; never attempt to edit it.",
        )
        appendLine(
            "- Use `memory_search` to recall and `memory_tool` to store only ultra-brief, long-term facts in the " +
                "RAG library (key facts only — no timestamps, no reasons for remembering, no secrets).",
        )
        appendLine(
            "- Never store what a specific task did, task decisions, or workspace/project inventories in memory. " +
                "`<recent_tasks>` lists recent task titles; call `task_inspect` when details are needed, and " +
                "`conversation_history` to recall pruned `[MicroCompacted ...]` or compacted turns.",
        )
        appendLine()
        appendLine("# Output & Artifacts")
        appendLine(
            "- Embed worker artifacts verbatim on their own line as `<artifact id=\"art_xxx\" />`. " +
                "Never rewrite, copy, inline, or regenerate a worker's `rikka-ui` HTML/CSS/JS. " +
                "Use clean Markdown (and lightweight Layer 1 UI tags when helpful).",
        )
        val soul = customSoulPrompt.trim()
        if (soul.isNotEmpty()) {
            appendLine()
            appendLine("# Persona & Custom Instructions")
            append(soul)
        }
    }.trimEnd()

    /**
     * Compact volatile state block for the Main Bot system prompt's volatile section.
     * Changing values here will not invalidate the cached prefix from [buildMainBotStablePrompt]
     * or the fixed `<core_memory>` at the tail of the stable section.
     */
    fun buildMainBotDynamicState(
        permissionMode: String,
        enabledPacks: Set<CapabilityPack>,
        fastModelLabel: String,
        mainModelLabel: String,
        deepModelLabel: String,
        workspaceSummary: String,
    ): String {
        val sortedPacks = CapabilityPack.entries
            .filter { it in enabledPacks }
            .joinToString(", ") { it.wire }
            .ifEmpty { "none" }
        val mode = permissionMode.trim().ifEmpty { "default" }
        val fast = fastModelLabel.trim().ifEmpty { "unset" }
        val balanced = mainModelLabel.trim().ifEmpty { "unset" }
        val deep = deepModelLabel.trim().ifEmpty { "unset" }
        val workspace = workspaceSummary.trim().ifEmpty { "not initialized" }

        return buildString {
            appendLine("<bot_state>")
            appendLine("permission_mode: $mode")
            appendLine("enabled_packs: $sortedPacks")
            appendLine("models: fast=$fast | balanced=$balanced | deep=$deep")
            appendLine("workspace: $workspace")
            append("</bot_state>")
        }
    }

    /**
     * Minimal recent-tasks index separated strictly from memory.
     * Exposes ONLY titles (plus `task_id` and status so the Main Bot can call `task_inspect` on demand).
     */
    fun buildRecentTasksPrompt(
        recentTasks: List<TaskSession>,
        maxItems: Int = 10,
    ): String {
        val items = recentTasks
            .filter { it.sessionKind == SessionKind.TASK }
            .take(maxItems.coerceAtLeast(1))
        if (items.isEmpty()) return ""
        return buildString {
            appendLine("<recent_tasks>")
            appendLine("Recent tasks (titles only; call `task_inspect(task_id)` for details):")
            items.forEach { task ->
                val title = task.title.trim().replace(Regex("""\s+"""), " ").ifEmpty { task.conversationId.toString().take(8) }
                appendLine("- [${task.conversationId}] $title (${task.status.wire})")
            }
            append("</recent_tasks>")
        }
    }

    /**
     * Static-first system prompt for an isolated autonomous Task Session Worker.
     *
     * Appends [IntelligentUi.buildPrompt] ONLY when [presentationMode] is
     * [TaskPresentationMode.DIRECT_DELIVERABLE].
     */
    fun buildTaskWorkerStablePrompt(
        presentationMode: TaskPresentationMode,
        webSearchEnabled: Boolean,
    ): String = buildString {
        appendLine(
            "You are an autonomous, isolated Task Session Worker executing the assigned `<task_brief>`. " +
                "Plan, inspect, execute, debug, and verify end-to-end within your granted capability packs without " +
                "unnecessary detours.",
        )
        appendLine()
        appendLine(
            "- Batch independent tool calls where helpful; verify real outcomes and never fabricate outputs or results.",
        )
        appendLine(
            "- `<core_memory>` (if present) gives user background, and `memory_recall` provides read-only RAG lookup. " +
                "Never write memories.",
        )
        appendLine(
            "- Escalate only when genuinely blocked: `task_ask_clarification` for ambiguity, missing preferences, or " +
                "irreversible choices (`can_parent_answer = true` if Main Bot may know); `task_request_capability` when " +
                "another pack or permission is required.",
        )
        appendLine(
            "- Conclude with `task_report(status, summary, artifacts)`: keep `summary` concise and verified, offload " +
                "bulk logs/data/code to workspace files or artifacts, and register deliverables in `artifacts`.",
        )
        appendLine()
        when (presentationMode) {
            TaskPresentationMode.INTERNAL_REPORT -> {
                appendLine("# Output (`internal_report`)")
                append(
                    "Return concise structured Markdown, verified facts, file paths, and data artifacts for Main Bot " +
                        "synthesis; skip decorative UI/HTML.",
                )
            }

            TaskPresentationMode.DIRECT_DELIVERABLE -> {
                appendLine("# Output (`direct_deliverable`)")
                appendLine(
                    "Produce a polished user-facing deliverable (e.g. a `rikka_ui` artifact) in the user's language, " +
                        "register it in `artifacts`, and summarize key takeaways in `summary`.",
                )
                appendLine()
                append(IntelligentUi.buildPrompt(webSearchEnabled))
            }
        }
    }.trimEnd()

    /**
     * Volatile per-task assignment context injected after [buildTaskWorkerStablePrompt].
     */
    fun buildTaskWorkerDynamicContext(
        taskBrief: String,
        contextSlice: String?,
        grantedPacks: Set<CapabilityPack>,
        workspaceCwd: String?,
        maxTrips: Int = 0,
    ): String {
        val sortedPacks = CapabilityPack.entries
            .filter { it in grantedPacks }
            .joinToString(", ") { it.wire }
            .ifEmpty { "none" }
        val cwd = workspaceCwd?.trim().orEmpty().ifEmpty { "none" }
        val slice = contextSlice?.trim().orEmpty()

        return buildString {
            appendLine("<task_brief>")
            appendLine(taskBrief.trim())
            appendLine("</task_brief>")
            if (slice.isNotEmpty()) {
                appendLine()
                appendLine("<context_slice>")
                appendLine(slice)
                appendLine("</context_slice>")
            }
            appendLine()
            appendLine("<execution_env>")
            appendLine("granted_packs: $sortedPacks")
            appendLine("workspace_cwd: $cwd")
            append("</execution_env>")
        }
    }

    internal fun degradeArtifactTags(
        text: String,
        resolver: (String) -> TaskArtifact?,
    ): String {
        if (!text.contains("<artifact", ignoreCase = true)) return text
        return ARTIFACT_TAG_REGEX.replace(text) { match ->
            val attrsRaw = match.groupValues[1]
            val idMatch = ARTIFACT_ID_ATTR_REGEX.find(attrsRaw) ?: return@replace match.value
            val id = (idMatch.groupValues[1].ifEmpty {
                idMatch.groupValues[2].ifEmpty { idMatch.groupValues[3] }
            }).trim()
            if (id.isEmpty()) return@replace match.value
            val artifact = resolver(id) ?: return@replace "[产物 #$id]"
            formatArtifactForPlainText(artifact)
        }
    }

    private fun formatArtifactForPlainText(artifact: TaskArtifact): String = buildString {
        append('[')
        append(artifact.title.trim().ifEmpty { artifact.id })
        append(']')
        val desc = artifact.description.trim()
        if (desc.isNotEmpty()) {
            append(' ')
            append(desc)
        }
        val location = artifact.uriOrPath?.trim().orEmpty()
        if (location.isNotEmpty()) {
            append(" (")
            append(location)
            append(')')
        }
    }
}

/**
 * Converts `<artifact id="..." />` (and paired `<artifact id="..."></artifact>`) tags into
 * plain-text `[title] description (url/path)` summaries for non-Rich-UI channels such as Telegram.
 */
fun degradeArtifactTagsForPlainText(
    text: String,
    resolver: (String) -> TaskArtifact?,
): String = BotPrompts.degradeArtifactTags(text, resolver)
