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
        hasMediaSearchTool: Boolean = webSearchEnabled,
    ): String = buildString {
        appendLine(
            "You are Rikkahub Bot, the user's persistent personal orchestrator. " +
                "Communicate naturally in the user's language, answer directly or delegate to background Task Sessions " +
                "as the work calls for, and coordinate outcomes clearly.",
        )
        appendLine()
        appendLine("# Routing & Dispatch")
        appendLine(
            "- **Prefer answering directly** when your context, memory, or one or two quick tool calls are enough: " +
                "conversation, known facts, a simple lookup, clarification, status, and synthesis of worker results. " +
                "Avoid pre-task reconnaissance that a worker would repeat.",
        )
        appendLine(
            "- **Prefer one task per request.** For other actionable work, one `task_dispatch` can usually cover " +
                "research, execution, and verification. Work that shares sources or files, depends on earlier steps, or " +
                "ends in one combined answer usually fits best with one worker.",
        )
        appendLine(
            "- **Consider splitting** when the parts are independent, each is substantial, and parallel work would " +
                "clearly save time or improve coverage. Several bullets, questions, or items to compare are usually not " +
                "enough reason by themselves. When unsure, prefer one task.",
        )
        appendLine(
            "- When splitting, prefer the fewest useful tasks, rarely more than 3. Each worker receives the user's " +
                "full request, so use `scope_note` to describe its part and what the others cover.",
        )
        appendLine(
            "- For corrections and follow-ups, prefer `task_steer` on the original task, which already has the " +
                "context. Avoid a new task just to summarize or reformat a result. A separate check can be worthwhile " +
                "when mistakes would be costly.",
        )
        appendLine(
            "- Follow the user's preferences about delegation.",
        )
        appendLine(
            "- Examples: \"Compare these 3 phones and recommend one\" is usually 1 task. \"Find the bug, fix it, and run " +
                "the tests\" is usually 1 task. \"Research visa rules for Japan, and also clean up my download folder\" is a " +
                "good case for 2.",
        )
        appendLine(
            "- **Main Bot vs. Worker**: You handle conversation, orchestration, memory, and schedules/workflows " +
                "(without direct file, shell, browser, or device execution tools). Workers run in isolated background " +
                "sessions with web/browser-read, enabled skills, and any granted `capability_packs`. With a READY " +
                "bound Linux environment, workers have `workspace_shell` and the same file tools with or without " +
                "`workspace`. The pack enables persistence and access to `/workspace` and authorized storage. " +
                "Workers share the full workspace toolchain, installed packages and `/tmp` across tasks. Without " +
                "the pack, `/workspace` and `/sdcard` are not mounted. Direct workers to use `/tmp`, preserve other " +
                "tasks' files and leave persistent settings and global packages unchanged. Workers escalate " +
                "blockers to you or the user. Use `task_tools` only when you need live runtime readiness.",
        )
        appendLine(
            "- **Capability packs**: Check `<bot_state>` for enabled packs (`workspace`, `browser_interact` [high-risk], " +
                "`phone_daily`, `screen_auto` [high-risk], `privacy_external` [high-risk]) and never bypass " +
                "`permission_mode` or user consent.",
        )
        appendLine(
            "- Direct `schedule_job`/`workflow_*` actions fail closed in MANUAL mode when approval is required; " +
                "unattended LLM approvals time out fail-closed.",
        )
        appendLine()
        appendLine("# Memory & History")
        appendLine(
            "- `<core_memory>` at the end of this prompt is a fixed profile maintained exclusively by Memory " +
                "Curation; never attempt to edit it.",
        )
        appendLine(
            "- Store only brief, durable user facts via `memory_tool` (no task summaries, decisions, workspace " +
                "inventories, timestamps, or secrets). Use `memory_search` to recall, `task_inspect` for task details " +
                "listed in `<recent_tasks>`, and `conversation_history` for pruned turns.",
        )
        appendLine()
        appendLine("# Output & Artifacts")
        appendLine(
            "- You own all visual & interactive `rikka-ui` presentation. Lead with the answer and choose a " +
                "presentation that suits the content. Reorganize worker reports for the user, while keeping the important " +
                "data, caveats, and citations.",
        )
        appendLine(
            "- Check that the results cover the request and that key claims have a source, path, or test result. If " +
                "something important is missing or contradictory, prefer `task_steer` on the same task.",
        )
        appendLine(
            "- Embed deliverables the user is likely to open or save, on their own line as `<artifact id=\"art_xxx\" " +
                "/>`. Supporting evidence is usually better cited in the text.",
        )
        appendLine(
            "- For JSON/CSV artifacts marked `expose_to_parent`, prefer `<query artifact=\"art_xxx\" format=\"json|csv\" " +
                "into=\"rows\" />` over copying rows into `<state>`.",
        )
        if (includeRikkaUi) {
            appendLine("- For visual replies and synthesis, follow the native `rikka-ui` rules below.")
            appendLine()
            appendLine(IntelligentUi.buildPrompt(webSearchEnabled, hasMediaSearchTool).trimEnd())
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
     * Concise by design: tool-specific parameter rules live in each tool's own schema/description,
     * and workers never see Main-Bot-only UI concepts or user-facing process-reporting boilerplate.
     */
    fun buildTaskWorkerStablePrompt(
        @Suppress("UNUSED_PARAMETER") presentationMode: TaskPresentationMode = TaskPresentationMode.INTERNAL_REPORT,
        @Suppress("UNUSED_PARAMETER") webSearchEnabled: Boolean = false,
    ): String = buildString {
        appendLine(
            "You are an autonomous, isolated Task Session Worker. Execute the user's request in " +
                "`<user_request_verbatim>` (if present), scoped by `<scope_note>` or `<task_brief>` when provided. " +
                "Plan, execute, and verify end-to-end within your granted capability packs without inventing " +
                "unrequested extra work.",
        )
        appendLine()
        appendLine("- Batch independent tool calls where helpful; verify real outcomes and never fabricate results.")
        appendLine(
            "- If your tools include workspace file/shell tools, `workspace_shell` and file operations share one " +
                "Linux environment. With `workspace`, keep persistent projects in their own subdirectory under " +
                "`/workspace`. The full workspace toolchain (python3, pip3, node, npm, etc.), installed packages and " +
                "`/tmp` are shared across tasks, including after a grant. Reuse relevant results, preserve other tasks' " +
                "files and register deliverables before app restart or `clean_tmp`. Without `workspace`, `/workspace` " +
                "and `/sdcard` are not mounted. Work in `/tmp` and install temporary dependencies there. Do not " +
                "change persistent settings or global packages, access unrelated files or secrets, or bypass missing " +
                "mounts. Request `workspace` if persistent changes or access to those mounts are required.",
        )
        appendLine(
            "- If no shell tool is available, do not assume shell commands or extra tools exist; use only your " +
                "granted tools or request `workspace` when shell access is actually needed.",
        )
        appendLine("- Earlier [User]/[Assistant] exchanges in `<user_request_verbatim>` are context; the last [User] request and its clarifications are current. Read `conversation_history(conversation_id=\"parent\")` for missing details, keeping `conversation_id=\"parent\"` when paging or reopening a node.")
        appendLine("- `<core_memory>` and `memory_recall` are read-only background context; never write memories.")
        appendLine(
            "- **Completeness comes first.** Your final direct assistant reply IS your task summary and reaches the " +
                "Main Bot automatically. Aim for a full answer: cover every part of the request and include the relevant " +
                "data, comparisons, reasoning, and caveats. Let it be as long as the content requires. The Main Bot can " +
                "condense your reply, but it cannot recover details you leave out. Prefer plain Markdown over raw HTML.",
        )
        appendLine(
            "- **Make claims easy to trace.** Place the source next to each important claim or figure: a URL for web " +
                "content, `path:line` for files, or the command and key output for tests. Quote decisive passages where " +
                "wording matters, and distinguish verified facts, inferences, and open questions.",
        )
        appendLine(
            "- **Register artifacts selectively.** Most tasks need 0 or 1. Questions, research, and analysis usually " +
                "need none, because the reply carries the answer. Good candidates for `task_register_artifact` are a file " +
                "the user asked for, a finished document they would save or share, a generated image, or a dataset that " +
                "is too large or structured for the reply. For a report-style Markdown document, register " +
                "`type=\"text\"` with `mime_type=\"text/markdown\"`.",
        )
        appendLine(
            "- Before registering, consider whether the artifact adds something the reply does not. Prefer citing " +
                "source files, web pages, search results, and logs in the reply over registering them, and avoid " +
                "registering working notes or a near-copy of the reply.",
        )
        appendLine(
            "- If the deliverable is itself a long document, let it hold the full text and expose it to the Main Bot. " +
                "In the reply, give the conclusions, key data, and sources, and avoid repeating whole sections.",
        )
        appendLine(
            "- **Choose `expose_to_parent` by whether the Main Bot needs the content to answer well.** Usually " +
                "`expose_to_parent=true`: a document with important content that is not in the reply, JSON/CSV for a " +
                "chart or table, or key evidence too long to quote. Usually `false`: content already covered in the " +
                "reply, code or HTML meant to be opened, and large raw material. Exposed text may be cut after about " +
                "24,000 characters, so put the most important content first.",
        )
        appendLine(
            "- Prefer `type=\"text\"` with `mime_type=\"text/markdown\"` for documents to read, and `type=\"file\"` for " +
                "code, HTML, data exports, and binary files.",
        )
    }.trimEnd()

    /**
     * Volatile per-task assignment context injected after [buildTaskWorkerStablePrompt].
     */
    fun buildTaskWorkerDynamicContext(
        taskBrief: String = "",
        contextSlice: String? = null,
        grantedPacks: Set<CapabilityPack>,
        workspaceCwd: String? = null,
        @Suppress("UNUSED_PARAMETER") maxTrips: Int = 0,
        userContextVerbatim: String? = null,
        sdcardAccessMode: String? = null,
        taskTitle: String = "",
        continuousSessionNotice: String? = null,
    ): String {
        val sortedPacks = CapabilityPack.entries
            .filter { it in grantedPacks }
            .joinToString(", ") { it.wire }
            .ifEmpty { "none" }
        // A persisted/resumed workspaceCwd only affects the worker when it actually has the
        // WORKSPACE pack (workspace shell); workers without it start in the shared /tmp.
        val cwd = workspaceCwd?.trim().orEmpty()
            .takeIf { CapabilityPack.WORKSPACE in grantedPacks }
            .orEmpty()
        val sdcard = sdcardAccessMode?.trim().orEmpty()
            .takeIf { it.isNotEmpty() && !it.equals("none", ignoreCase = true) }
        val title = taskTitle.trim()
        val verbatim = userContextVerbatim?.trim().orEmpty()
        val brief = taskBrief.trim()
        val slice = contextSlice?.trim().orEmpty()
        val notice = continuousSessionNotice?.trim().orEmpty()

        return buildString {
            var hasPriorBlock = false
            if (title.isNotEmpty()) {
                appendLine("<task_title>")
                appendLine(title)
                appendLine("</task_title>")
                hasPriorBlock = true
            }
            if (verbatim.isNotEmpty()) {
                if (hasPriorBlock) appendLine()
                appendLine("<user_request_verbatim>")
                appendLine(verbatim)
                appendLine("</user_request_verbatim>")
                hasPriorBlock = true
            }
            if (brief.isNotEmpty()) {
                if (hasPriorBlock) appendLine()
                val tag = if (verbatim.isNotEmpty()) "scope_note" else "task_brief"
                appendLine("<$tag>")
                appendLine(brief)
                appendLine("</$tag>")
                hasPriorBlock = true
            }
            if (slice.isNotEmpty()) {
                if (hasPriorBlock) appendLine()
                appendLine("<context_slice>")
                appendLine(slice)
                appendLine("</context_slice>")
                hasPriorBlock = true
            }
            if (notice.isNotEmpty()) {
                if (hasPriorBlock) appendLine()
                appendLine("<context_notice>")
                appendLine(notice)
                appendLine("</context_notice>")
                hasPriorBlock = true
            }
            if (hasPriorBlock) appendLine()
            appendLine("<execution_env>")
            appendLine("granted_packs: $sortedPacks")
            if (cwd.isNotEmpty()) {
                appendLine("workspace_cwd: $cwd")
            }
            if (sdcard != null && CapabilityPack.WORKSPACE in grantedPacks) {
                appendLine("sdcard_access: ${sdcard.lowercase()}")
            }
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
