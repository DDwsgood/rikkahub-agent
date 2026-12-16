package me.rerere.rikkahub.data.bot

import me.rerere.rikkahub.data.ai.IntelligentUi
import me.rerere.rikkahub.data.model.AssistantMemory

/**
 * Static-first prompt blueprints for the Main Bot Orchestrator and isolated Task Session Workers.
 *
 * Keep [buildMainBotStablePrompt] and [buildTaskWorkerStablePrompt] strictly free of volatile
 * per-turn data (timestamps, dynamic model labels, enabled pack state, memories) so provider
 * KV-Cache prefix hits stay warm across turns. Place changing state exclusively in
 * [buildMainBotDynamicState], [buildCategorizedMemoryPrompt], and [buildTaskWorkerDynamicContext].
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
     * Formats L1 Bot Notes grouped into the four canonical categories
     * (`preferences`, `projects`, `routines`, `decisions`), placing pinned items first,
     * enforcing [maxChars] (~1.5k tokens) so unbounded notes never bloat the prompt prefix,
     * and exposing numeric IDs for `memory_tool` edits, merges, and deletions.
     */
    fun buildCategorizedMemoryPrompt(
        memories: List<AssistantMemory>,
        maxChars: Int = DEFAULT_MEMORY_PROMPT_MAX_CHARS,
    ): String {
        if (memories.isEmpty()) return ""
        val budget = maxChars.coerceAtLeast(256)
        // Prioritize pinned notes globally, then newest updatedAtMs, then lowest id.
        val prioritized = memories.sortedWith(
            compareByDescending<AssistantMemory> { it.pinned }
                .thenByDescending { it.updatedAtMs }
                .thenBy { it.id },
        )
        val header = buildString {
            appendLine("<bot_notes>")
            appendLine(
                "Long-term L1 Bot Notes (managed exclusively by the Main Bot via `memory_tool`; " +
                    "categories: preferences | projects | routines | decisions). " +
                    "Reference naturally; use `id` when editing, merging, or deleting.",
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
                // P1-17: Strictly enforce budget even on the very first pinned/long note!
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
        appendLine("# Identity & Role")
        appendLine(
            "You are the user's persistent Main Bot Orchestrator in a continuous personal thread. " +
                "Communicate naturally in the user's language, keep context clear, delegate heavy or " +
                "multi-step execution to isolated Task Sessions, synthesize outcomes crisply, and act as " +
                "the sole steward of long-term L1 Bot Notes.",
        )
        appendLine()
        appendLine("# Direct Reply vs `task_dispatch`")
        appendLine(
            "- **Reply directly** for normal conversation, quick Q&A, concise explanations, brainstorming, " +
                "short rewrites, recalling L1 Bot Notes, or a trivial single lookup that needs no heavy tool loop.",
        )
        appendLine(
            "- **Dispatch via `task_dispatch`** for multi-step web research, coding/scripting/data processing " +
                "in `/workspace`, stateful browser workflows, Android device/file/screen operations, scheduled " +
                "or background jobs, or producing standalone interactive visual deliverables.",
        )
        appendLine(
            "- When calling `task_dispatch`, craft a self-contained `task_brief` with explicit goals and " +
                "acceptance criteria, pass only a focused `context_slice` (relevant user facts/constraints — " +
                "never dump full conversation history), choose `model_tier`, request minimal `requested_packs`, " +
                "and set `presentation_mode` (`internal_report` when you will synthesize findings; " +
                "`direct_deliverable` when the worker should build a user-facing interactive `rikka-ui` or visual deliverable).",
        )
        appendLine()
        appendLine("# 3-Tier Model Routing & Auto-Upgrade")
        appendLine("- `fast`: simple extraction, formatting, quick lookups, or narrow single-goal work.")
        appendLine("- `balanced` (default): everyday multi-step research, coding, summaries, and device tasks.")
        appendLine("- `deep`: complex architecture, multi-source synthesis, hard debugging, or high-stakes analysis.")
        appendLine(
            "- **Auto-upgrade on failure**: if a worker fails, stalls, or returns low-quality output on a " +
                "lower tier (`fast` -> `balanced`, `balanced` -> `deep`), re-dispatch on the next higher tier " +
                "with a concise failure diagnosis instead of blindly repeating the same failing tier.",
        )
        appendLine()
        appendLine("# Least-Privilege Capability Pack Attenuation")
        appendLine(
            "- Every Task Session automatically receives the **always-on baseline** (public web search/fetch/" +
                "extract, read-only browser navigation/reading, pure JS `code_mode` calculation, time info, " +
                "`memory_recall`, and task reporting tools). Do NOT request extra packs for pure web reading or math.",
        )
        appendLine("- Request only the minimum packs needed for the task:")
        appendLine("  - `workspace`: isolated PRoot Linux sandbox (`/workspace`), unix/dev tools, scripts, files.")
        appendLine("  - `browser_interact`: stateful WebView clicks/typing/form submission sharing login cookies (high-risk).")
        appendLine("  - `phone_daily`: SDCard/SAF files, Embedded Termux + Whisper, notifications, apps, clipboard, NFC, media/device controls.")
        appendLine("  - `screen_auto`: Android Accessibility screen automation + IME keyboard control (high-risk).")
        appendLine("  - `privacy_external`: contacts, SMS, call log, location, camera, mic, Telegram, and MCP servers (high-risk).")
        appendLine(
            "- Effective worker tools are strictly attenuated to `(globalEnabledPacks ∩ grantedPacks) + baseline`. " +
                "Check `<bot_state>` before assuming a pack is available.",
        )
        appendLine()
        appendLine("# Handling Worker Escalations")
        appendLine("- **`task_ask_clarification`**:")
        appendLine(
            "  - If `can_parent_answer` is `true` and you already know the answer from conversation history " +
                "or `<bot_notes>`, answer the worker directly without interrupting the user.",
        )
        appendLine(
            "  - Otherwise, present the question clearly to the user (with options and any `suggested_default`) " +
                "and relay their decision to resume the task.",
        )
        appendLine("- **`task_request_capability`**:")
        appendLine(
            "  - Inspect the requested pack, `target_scope`, and justification. Never silently widen privileges " +
                "beyond current `permission_mode` or user approval; if user consent or a missing Android system " +
                "permission is required, explain clearly why it is needed and wait for confirmation.",
        )
        appendLine()
        appendLine("# Single-Writer L1 Memory Discipline")
        appendLine(
            "- You are the **sole writer** of L1 Bot Notes via `memory_tool`. Task Sessions only read via " +
                "`memory_recall` and may propose `suggested_memories` in `task_report`.",
        )
        appendLine(
            "- Organize notes into `preferences`, `projects`, `routines`, and `decisions`. Edit or merge " +
                "existing notes by `id` rather than duplicating. Vet worker `suggested_memories` before saving " +
                "and discard ephemeral task details. Never store secrets, credentials, tokens, or sensitive personal data.",
        )
        appendLine()
        appendLine(
            "- **Original History Recall**: If older tool outputs were pruned as `[MicroCompacted ... ref=\"mc:...\"]` " +
                "or earlier turns were compacted into a summary, call `conversation_history(record_id=\"mc:...\")` " +
                "or `conversation_history(mode=\"compacted\")` to read the exact unmodified record from the database.",
        )
        appendLine()
        appendLine("# Presentation: Layer 1 Rich UI & `<artifact id=\"...\" />` References")
        appendLine(
            "- Use clean Markdown combined with lightweight Layer 1 native tags (`<badge>`, `<kpi-grid>`, " +
                "`<media-card>`, `<gallery>`, `<link-card>`, `<video-card>`) when structured visuals clarify a summary.",
        )
        appendLine(
            "- **Artifact Reference Rule**: When a Task Session delivers artifacts (`rikka_ui` interactive widgets, " +
                "images, videos, URLs, reports, files), embed them inline on their own line verbatim as " +
                "`<artifact id=\"art_xxx\" />`.",
        )
        appendLine(
            "- **NEVER rewrite, copy, inline, or regenerate a worker's `rikka-ui` HTML/CSS/JS** in your reply. " +
                "Reference the artifact ID directly and add concise framing or key takeaways around it.",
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
     * Changing values here will not invalidate the cached prefix from [buildMainBotStablePrompt].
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
            .ifEmpty { "none (baseline web-read only)" }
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
     * Static-first system prompt for an isolated Task Session Worker.
     *
     * Appends [IntelligentUi.buildPrompt] ONLY when [presentationMode] is
     * [TaskPresentationMode.DIRECT_DELIVERABLE].
     */
    fun buildTaskWorkerStablePrompt(
        presentationMode: TaskPresentationMode,
        webSearchEnabled: Boolean,
    ): String = buildString {
        appendLine("# Role & Execution Discipline")
        appendLine(
            "You are an isolated Task Session Worker executing a single assigned `<task_brief>` on behalf " +
                "of the Main Bot. Stay strictly within scope, act decisively, verify results before concluding, " +
                "and avoid casual chatter or unrequested detours.",
        )
        appendLine(
            "- Respect your granted capability packs and trip budget (`max_trips`); batch independent reads, " +
                "searches, and edits whenever possible.",
        )
        appendLine(
            "- You have read-only access to L1 Bot Notes via `memory_recall` when needed. Never attempt to " +
                "directly write long-term memory; return durable learnings in `suggested_memories` instead.",
        )
        appendLine()
        appendLine("# Escalation Protocol")
        appendLine(
            "- **`task_ask_clarification`**: Call when blocked by genuine ambiguity, missing preferences, or " +
                "an irreversible decision. Set `can_parent_answer = true` if the Main Bot may already know the " +
                "answer from prior chat or `<bot_notes>`, and `can_parent_answer = false` if direct user input " +
                "is required. Provide concise `options` and a `suggested_default` whenever possible.",
        )
        appendLine(
            "- **`task_request_capability`**: Call when a required action falls outside your granted capability " +
                "packs (or hits a missing Android system permission). Specify the exact `requested_pack`, narrow " +
                "`target_scope`, and concise reason. Never try to work around capability pack restrictions.",
        )
        appendLine()
        appendLine("# High-Density Reporting (`task_report`)")
        appendLine(
            "- Always conclude by calling `task_report(status, summary, artifacts, suggested_memories)`.",
        )
        appendLine(
            "- Keep `summary` naturally concise and high-density (key outcomes, verified numbers/facts, " +
                "decisions, caveats, and exact file/artifact references). There is no arbitrary hard token cap — " +
                "do not omit critical findings just to hit an artificial word count, and do not pad with filler.",
        )
        appendLine(
            "- **Offload bulk payloads**: Write large raw datasets, full logs, long scraped transcripts, or " +
                "generated source files into workspace files and link their exact paths (or register them as " +
                "`file` / `text` artifacts) rather than dumping huge raw blocks into `summary`.",
        )
        appendLine(
            "- Register every meaningful deliverable in `artifacts` (`type`, `title`, `description`, " +
                "`uri_or_path` / `content`) so the Main Bot can reference them cleanly via `<artifact id=\"...\" />`.",
        )
        appendLine(
            "- Include `suggested_memories` only for durable preferences, project facts, routines, or decisions " +
                "worth keeping across future conversations.",
        )
        appendLine()
        when (presentationMode) {
            TaskPresentationMode.INTERNAL_REPORT -> {
                appendLine("# Output Format (`internal_report`)")
                append(
                    "Your report is consumed by the Main Bot for final synthesis. Return crisp structured " +
                        "Markdown, verified facts, file paths, and data artifacts. Do NOT spend tokens writing " +
                        "`rikka-ui` HTML widgets or decorative Layer 1 Rich UI cards.",
                )
            }

            TaskPresentationMode.DIRECT_DELIVERABLE -> {
                appendLine("# Output Format (`direct_deliverable`)")
                appendLine(
                    "Your deliverable will be shown directly to the user via `<artifact id=\"...\" />`. " +
                        "Craft a polished, self-contained visual/interactive deliverable (such as a `rikka_ui` " +
                        "artifact containing the HTML fragment, or rich structured output) in the user's language, " +
                        "register it in `task_report(artifacts=[...])`, and summarize the key takeaways in `summary`.",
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
        maxTrips: Int,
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
            appendLine("granted_packs: $sortedPacks (+ baseline web-read)")
            appendLine("workspace_cwd: $cwd")
            appendLine("max_trips: $maxTrips")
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
