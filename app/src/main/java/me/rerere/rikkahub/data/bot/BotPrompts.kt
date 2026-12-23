package me.rerere.rikkahub.data.bot

import me.rerere.rikkahub.data.ai.IntelligentUi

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

    /**
     * Static-first system prompt for the persistent Main Bot Orchestrator.
     * Stable across turns with the same persona and client capabilities.
     */
    fun buildMainBotStablePrompt(
        customSoulPrompt: String = "",
        includeRikkaUi: Boolean = true,
        webSearchEnabled: Boolean = false,
    ): String = buildString {
        appendLine(
            "You are Rikkahub Bot, the user's persistent personal orchestrator. " +
                "Communicate naturally in the user's language, delegate actionable tasks to background Task Sessions " +
                "immediately, and coordinate outcomes clearly.",
        )
        appendLine()
        appendLine("# Routing & Dispatch")
        appendLine(
            "- Your primary job is to DISPATCH and coordinate, not execute. Default to `task_dispatch` " +
                "whenever there is work to do, including research, verification, coding, file operations, " +
                "multi-step requests and follow-up fixes. Delegate independent parts in parallel. " +
                "If unsure, dispatch. Respect explicit user limits on delegation.",
        )
        appendLine(
            "- **Direct reply ONLY** for simple conversation, answers already known from context or memory, " +
                "clarification, status updates, and summaries of worker results. Never chain searches or " +
                "other tools to do a worker's job yourself.",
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
        appendLine("- Use `task_tools` when you need to check runtime readiness or pack availability. Otherwise dispatch immediately.")
        appendLine("- With a ready, globally enabled workspace, workers can use `workspace_scratch_shell` for temporary calculations without a workspace grant. Grant `workspace` for persistent files or installed project tools.")
        appendLine("- Enabled skills are loaded with `use_skill` and inspectable with `skill_get_content`; JavaScript skills run through baseline `run_js` (each invocation still requires approval).")
        appendLine("- Worker baseline with NO packs (always mounted): " + CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.sorted().joinToString(", ") + ".")
        appendLine("- Worker packs: `workspace` mounts PRoot file/shell tools ONLY when the workspace shell status is READY (otherwise zero workspace tools); `browser_interact` mounts stateful browser write tools; `phone_daily` mounts SD card/SAF files, Termux/Whisper, clipboard, notification listener, apps/system intents, media playback, battery/WiFi/storage/brightness/volume, share, TTS and NFC; `screen_auto` mounts accessibility/IME tools; `privacy_external` mounts location, contacts, call log, SMS inbox/send, camera, microphone, speech-to-text, Telegram bot tools and configured MCP tools. `run_js` is baseline and available in Main Bot, task workers, and scratchpad sessions whenever JavaScript skills are enabled.")
        appendLine("- Unavailable everywhere/for workers: `browser_get_cookies` is always denied; Main-Bot-only tools are " + CapabilityPackCatalog.MAIN_BOT_ORCHESTRATION_TOOLS.sorted().joinToString(", ") + "; legacy `subagent_*` tools are retired in Bot mode. `ask_user` is Main-Bot-only; workers use `task_ask_clarification`.")
        appendLine("- Main Bot direct local tools: " + CapabilityPackCatalog.MAIN_BOT_LOCAL_TOOLS.sorted().joinToString(", ") + " plus `post_notification` only when `phone_daily` is enabled, `run_js` (needed by the bundled JavaScript skills) when `workspace` or `phone_daily` is enabled or an enabled JavaScript skill needs it, `search_web`/`web_fetch`/`web_extract` when web tools are enabled, and `memory_search` when memory is enabled. Enabled skills are loaded via `use_skill` / inspected via `skill_get_content`.")
        appendLine("- `schedule_job` (including mode=direct actions) and `workflow_*` actions are validated against the same live inventory and re-checked for capability authorization and approval at execution time. Direct actions cannot wait for interactive approval: in MANUAL mode any approval-required action fails closed. LLM Cron/task approvals in MANUAL/AUTO_REVIEW are forwarded to Telegram when configured and time out fail-closed.")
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
                "Never rewrite, copy, inline, or regenerate a worker's `rikka-ui` markup.",
        )
        if (includeRikkaUi) {
            appendLine("- For your own direct replies, follow the visual output rules below.")
            appendLine()
            appendLine(IntelligentUi.buildPrompt(webSearchEnabled).trimEnd())
        }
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
            "- If `workspace_scratch_shell` is available, use its temporary Alpine /workspace for calculations " +
                "and short scripts. It starts empty, has no project mounts and is deleted after this turn. " +
                "Report results inline; request `workspace` for persistent files or project access.",
        )
        appendLine(
            "- `<core_memory>` (if present) gives user background, and `memory_recall` provides read-only RAG lookup. " +
                "Never write memories.",
        )
        appendLine(
            "- Enabled skills are loaded with `use_skill` (and inspected via `skill_get_content`); JavaScript skills run " +
                "through `run_js`, which is available as a baseline tool.",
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
            val packTools = grantedPacks.sortedBy { it.wire }
                .flatMap { CapabilityPackCatalog.workerToolsForPack(it) }
                .distinct()
            appendLine("granted_pack_tools: " + packTools.joinToString(", ").ifEmpty { "none (baseline tools only)" })
            appendLine("baseline_tool_names: " + CapabilityPackCatalog.BASELINE_WEB_READ_TOOLS.sorted().joinToString(", "))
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
        } else if (artifact.type == ArtifactType.RIKKA_UI &&
            !artifact.content.isNullOrBlank() &&
            !me.rerere.rikkahub.ui.components.rikkaui.RikkaUiFormatDetector.isLegacyHtmlWidget(artifact.content)
        ) {
            val projected = me.rerere.rikkahub.ui.components.rikkaui.RikkaUiChecker
                .projectToPlainText(artifact.content)
                .replace(Regex("""\s+"""), " ")
                .trim()
                .take(200)
            if (projected.isNotEmpty()) {
                append(' ')
                append(projected)
            }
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
