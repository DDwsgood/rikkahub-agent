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
                "Communicate naturally in the user's language, delegate actionable tasks to background Task Sessions " +
                "immediately, and coordinate outcomes clearly.",
        )
        appendLine()
        appendLine("# Routing & Dispatch")
        appendLine(
            "- Default to `task_dispatch` for any actionable work (research, verification, coding, file/device " +
                "operations, multi-step requests, follow-up fixes). Dispatch independent parts in parallel; if unsure, " +
                "dispatch. Respect explicit user limits on delegation.",
        )
        appendLine(
            "- **Direct reply ONLY** for simple conversation, answers already known from context or memory, " +
                "clarification, status updates, and synthesizing worker results. Never do pre-task reconnaissance or " +
                "chain tools to do a worker's job yourself.",
        )
        appendLine(
            "- **Main Bot vs. Worker**: You handle conversation, orchestration, memory, and schedules/workflows " +
                "(without direct file, shell, browser, or device execution tools). Workers run in isolated background " +
                "sessions with web/browser-read, enabled skills, and any granted `capability_packs`. With the " +
                "`workspace` pack and a READY workspace they get persistent `/workspace` file tools plus a shell using " +
                "the workspace toolchain. Without `workspace`, a worker may instead get `workspace_scratch_shell`: a " +
                "temporary shell with the same full workspace toolchain, task-private config/runtime dirs (`/etc`, " +
                "`/opt`, `/usr/local`, `/var`, `/root`, `/home`, `/tmp`, `/run`, etc.), hidden host `/proc` and `/sys` " +
                "(empty private shadows) with only safe `/dev` devices (no `/dev/fd`), and no access to `/workspace` " +
                "or user storage; system toolchain dirs (`/usr`, `/bin`, `/lib`) are reused read/write from the bound " +
                "workspace rootfs, so workers must not modify them. Alpine apk public keys/db are seeded, but apt or " +
                "global package installs into task-private dirs are not guaranteed to match workspace tooling. Scratch " +
                "is only available when the bound workspace is READY; otherwise no shell is mounted. Workers escalate " +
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
            "- You own all visual & interactive `rikka-ui` presentation. Verify worker claims against exposed " +
                "`<artifact_content>` factual evidence when provided; embed only user-facing deliverables verbatim " +
                "on their own line as `<artifact id=\"art_xxx\" />` (readable text artifacts marked `expose_to_parent` " +
                "include their contents directly in task completion reports so you can inspect them without forcing " +
                "internal evidence cards into the user reply). For JSON/CSV worker text marked `expose_to_parent`, bind " +
                "them directly with `<query artifact=\"art_xxx\" format=\"json|csv\" into=\"rows\" />` instead of " +
                "re-copying raw arrays into `<state>`.",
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
            "- If your tools include workspace file/shell tools, keep projects you expect to persist in " +
                "`/workspace`, put transient work in `/tmp`, and never put reports, documents, or similar files " +
                "directly in the `/workspace` root — create your own working directory under `/workspace` and keep " +
                "related files there.",
        )
        appendLine(
            "- If your tools include `workspace_scratch_shell`, it runs in a temporary environment with the same " +
                "full workspace toolchain as the workspace shell (`bash`, `python3`, `node`, `git`, `rg`, `fd`, " +
                "`jq`, `curl`, `ssh`, `zip`, `uv`, etc.). `/etc`, `/opt`, `/usr/local`, `/root`, `/home`, `/tmp`, " +
                "`/var`, `/run`, `/srv`, `/mnt`, `/media`, and `/dev/shm` are task-private and cleaned up after the " +
                "turn, and `/workspace`, `/sdcard`, and other user storage are inaccessible. Host `/proc` and `/sys` " +
                "are hidden with empty task-private shadows and `/dev` exposes only safe basic devices (no `/dev/fd`, " +
                "`/dev/stdin`, `/dev/stdout`, `/dev/stderr`, or `/dev/core`). System toolchain dirs " +
                "(`/usr`, `/bin`, `/sbin`, `/lib`, `/lib64`) are shared with the bound workspace rootfs — do not modify " +
                "them; Alpine apk public keys/db are seeded, but `apt` writes to shared `/usr` and `/var` (not " +
                "task-private), and global npm/pip/cargo installs into `/usr/local`, `/opt`, or `/root` are " +
                "task-private/ephemeral and not guaranteed. Store scratch files under `/tmp`; " +
                "`/tmp` files survive across calls in this task turn but unregistered files are deleted after the turn, " +
                "so register deliverables with `task_register_artifact` before the turn ends. Request `workspace` only " +
                "if files must persist in `/workspace`.",
        )
        appendLine(
            "- If no shell tool is available, do not assume shell commands or extra tools exist; use only your " +
                "granted tools or request `workspace` when shell access is actually needed.",
        )
        appendLine("- `<core_memory>` and `memory_recall` are read-only background context; never write memories.")
        appendLine(
            "- Proactively submit deliverables and key factual evidence via `task_register_artifact` for non-trivial " +
                "research, analysis, verification, data extraction, or coding tasks — especially parent-visible " +
                "evidence (`expose_to_parent=true`, e.g., source excerpts with URLs, structured comparison tables, " +
                "parsed text extracts, or command/test verification logs) so the Main Bot can independently verify " +
                "your findings. Skip creating artifacts for trivial one-line lookups.",
        )
        appendLine(
            "- When registering deliverables with `task_register_artifact`, classify report-style Markdown " +
                "(reports, analyses, summaries, plans, briefings, notes) as `type=\"text\"` (with " +
                "`mime_type=\"text/markdown\"`), NOT `type=\"file\"`; reserve `type=\"file\"` for source code, " +
                "HTML pages, data exports, binary files, or persistent workspace files.",
        )
        append(
            "- Your final direct assistant reply IS your task summary delivered to the Main Bot — write concise, " +
                "verified plain Markdown (no raw HTML).",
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
        // WORKSPACE pack (workspace shell); scratch shells always start in isolated /tmp.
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
