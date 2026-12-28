package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Single source of truth for which tools require user approval before they execute.
 *
 * Classification is intentionally fail-closed: only tools explicitly known to be harmless
 * read-only/local status tools, baseline public web reads, or ordinary in-root workspace file
 * operations may run without approval. Any new or unknown tool (including MCP tools) requires
 * approval until it is deliberately classified here.
 *
 * Workspace file tools are argument-aware: ordinary paths inside `/workspace` or `/tmp`
 * without sensitive material remain low risk, while sensitive paths (credentials, keys, `.ssh`,
 * …), outside-root writes, malformed/conflicting arguments and sensitive content require
 * approval.
 *
 * MCP-relayed tools (any name starting with `mcp__`) are always gated because the MCP server's
 * tool surface is opaque to us.
 *
 * If you add a new LLM-callable tool, decide:
 *   - Is it a pure read / harmless status query with no private data, network egress or device
 *     control? -> add it to [SAFE_READ_ONLY_TOOLS].
 *   - Is it side-effecting (writes to disk, runs shell, controls hardware, posts to a remote
 *     service, manipulates UI) or privacy-sensitive? -> add it to [ALWAYS_ASK] (or ensure it is
 *     intentionally sensitive and thus fail-closed); add to [NO_ALWAYS_ALLOW] when a standing
 *     grant would be privilege escalation.
 *
 * Privacy-sensitive READS (contacts, sms, call log, clipboard, location, notifications, screen
 * tree, conversation search, telephony info) ARE gated: reading PII off the device into an LLM
 * context deserves the same friction as a write does — the secret is leaving the device either
 * way.
 */
object ToolApprovalDefaults {

    /** Tool names that ALWAYS require approval unless the user has granted an exception. */
    val ALWAYS_ASK: Set<String> = setOf(
        // Shell execution
        "termux_run_command",
        "transcribe_audio_file",  // shells out to whisper-cli via Termux; reads arbitrary audio files
        "eval_javascript",        // defense-in-depth even after tool removal

        // Filesystem writes
        "write_text_file",

        // Cron mutations (read is free; mutate asks)
        "schedule_job",
        "delete_job",
        "pause_job",
        "resume_job",
        "trigger_job_now",
        "get_job_history",

        // UI manipulation through the AccessibilityService
        "tap",
        "long_press",
        "swipe",
        "scroll",
        "set_text",
        "click_node",
        "global_action",
        "launch_app",
        "launch_activity",   // launches a specific activity, same trust footprint as launch_app
        "open_url",          // can dial tel:, draft mailto:, hand a URI to any app
        "open_file",         // ACTION_VIEW on a user-supplied path — same surface as launch_app
        "wake_screen",       // acquires wake lock, turns screen on at night

        // Privacy / hardware actuation
        "take_photo",
        "record_audio",
        "speech_to_text",    // activates the microphone + uploads audio to recognizer
        "share",
        "share_file",         // exfiltrates a file from the device via Sharesheet — NO_ALWAYS_ALLOW below
        "set_brightness",
        "set_volume",
        "play_media",
        "stop_media",
        "pause_media",
        "resume_media",
        "seek_media",
        // get_media_status is read-only — no approval needed
        "post_notification",

        // Privacy reads — PII leaves the device into the model's context
        "list_call_log",
        "list_contacts",
        "search_contacts",
        "list_sms_inbox",
        "search_sms",
        "clipboard_tool",
        "get_location",
        "get_telephony_info",
        "list_active_notifications",
        "list_recent_notifications",
        "read_window_tree",
        "find_node",
        "recent_chats",
        "conversation_search",
        "conversation_history",

        // Notification listener side effects (read-only listing is sensitive above; mutating is too)
        "dismiss_notification",
        "notification_action_click",
        "notification_reply",       // fires a notification's direct-reply RemoteInput action

        // File manager — all ops are side-effecting or read PII from arbitrary paths
        "sdcard_list_files",
        "sdcard_read_file",
        "sdcard_write_binary_file",
        "sdcard_delete_file",
        "sdcard_move_file",
        "sdcard_copy_file",
        "sdcard_create_directory",
        "sdcard_file_info",
        "sdcard_find_files",
        // Batch file ops (item 5.5) — list-or-glob copy / move / delete. Side-effecting
        // over potentially many paths in one call, so each gets the same approval gate as
        // the single-path file tools.
        "sdcard_batch_copy",
        "sdcard_batch_move",
        "sdcard_batch_delete",

        // Telegram outbound — the bot can DM other chats / change its own config.
        // Telegram configuration tools below are also in NO_ALWAYS_ALLOW: a standing Always
        // Allow / chat-scope grant must never let a model or prompt injection silently change
        // the bot token, whitelist, default destination, or enabled state.
        "telegram_send_message",
        "telegram_send_photo",
        "telegram_send_document",
        "telegram_set_token",
        "telegram_enable",
        "telegram_disable",
        "telegram_add_whitelist",
        "telegram_remove_whitelist",
        "telegram_set_default_chat",
        "telegram_set_assistant",
        "telegram_set_commands",
        "telegram_delete_commands",

        // MCP control — all side-effecting MCP tools require approval.
        // mcp_add and mcp_update are also flagged with "no always-allow" below because a
        // hostile MCP server can exfiltrate everything the LLM has access to and we want
        // a per-call confirmation each time, not a one-shot blanket grant.
        "mcp_add",
        "mcp_update",
        "mcp_delete",
        "mcp_set_enabled",
        "mcp_set_tool_approval",

        // External Automation Intent API — flipping any of these changes who can fire
        // the assistant from outside the app. Privilege-escalation surface, requires
        // approval. Reads (`external_automation_status`) are free.
        "external_automation_set_enabled",
        "external_automation_add_trusted_package",
        "external_automation_remove_trusted_package",

        // Reliability bundle — generate_bug_report writes a file to disk that includes
        // a redacted logcat dump. The redactor catches the common token shapes; we still
        // gate so the user can review what's being created and decide whether to share.
        // check_app_updates is read-only and has no entry here.
        "generate_bug_report",

        // Sub-agents — subagent_dispatch spawns an autonomous LLM run with the parent's
        // tool surface. Approval-required so the user sees the task + tools before
        // delegation happens. list / get / cancel are read-only or user-controlling and
        // have no entry here.
        "subagent_dispatch",

        // Workflows (Phase 12) — every mutator goes through the existing approval flow
        // with a human-readable summary rendered by WorkflowApprovalRenderer. workflow_run
        // fires immediately on approve, with HARDLINE still applied to every action.
        // workflow_list / workflow_get are read-only and have no entry here.
        "workflow_create",
        "workflow_update",
        "workflow_delete",
        "workflow_set_enabled",
        "workflow_run",

        // Skill import (Phase 16) — pulls a markdown / JSON skill from an arbitrary URL
        // (or from raw text the LLM already fetched via ssh / curl / MCP) and installs
        // it. Whatever is in the skill rides along with the assistant's tool surface,
        // so this is privilege-escalation-adjacent. NO_ALWAYS_ALLOW below.
        "skill_install_from_url",
        "skill_install_from_text",

        // JS skills (Phase 18) — run a skill's JavaScript inside a hidden WebView.
        // The script can issue arbitrary network requests on behalf of the user, so
        // every invocation gets per-call approval. Eligible for "Always allow" once a
        // particular skill is trusted (NOT in NO_ALWAYS_ALLOW — the skill's body has
        // already been reviewed at install time).
        "run_js",

        // Native intent tools (Phase 18) — open the system Calendar / Contacts / SMS /
        // Email composer / WiFi settings / Maps app. Each fires a system intent the user
        // finalises in the destination app. Approval gate ensures the user reviews the
        // pre-filled fields before the LLM hands the action off.
        "create_calendar_event",
        "create_contact",
        "send_email_intent",
        "send_sms_intent",
        "open_wifi_settings",
        "show_location_on_map",

        // In-app browser write / auth tools. The browser can carry auth tokens in cookies,
        // so anything that mutates page state, runs JS, or reads cookies is approval-gated.
        // Public web read (`web_fetch`, `web_extract`, read-only `browser_*`) is baseline auto-allowed.
        "browser_click",
        "browser_type",
        "browser_submit",
        "browser_select",
        "browser_press_key",
        "browser_eval_js",
        "browser_get_cookies",
        "browser_click_and_read",
        "browser_handle_dialog",
        "browser_set_viewport",

        // SMS send, NFC write, SAF grant.
        "send_sms",                 // sends a real SMS — costs money / leaves the device
        "nfc_read_tag",             // opens a foreground reader session
        "nfc_write_tag",            // writes NDEF to a physical tag (NO_ALWAYS_ALLOW below)
        "grant_directory_access",   // persistent read+write to a whole tree (NO_ALWAYS_ALLOW below)

        // Workspace management / status tools are host-level inspection/mutation surfaces.
        // Ordinary file tools stay argument-aware below; explicit management tools always prompt.
        "workspace_status",
        "workspace_manage",

        // agent-keyboard control — every tool that mutates the focused text field or cursor
        // is side-effecting and approval-gated. The two read tools (keyboard_read_field,
        // keyboard_editor_info) are deliberately NOT in this set. No HARDLINE arm is needed:
        // typing a string into a focused field is not shell execution, and agent-keyboard
        // itself refuses password / sensitive fields at the IME boundary.
        "keyboard_type",
        "keyboard_press_key",
        "keyboard_delete",
        "keyboard_clear",
        "keyboard_set_cursor",
        "keyboard_select_range",
        // Dedicated App Setup Session & Sub-agent profile mutators (read tools remain free).
        "app_config_patch",
        "app_assistant_upsert",
        "app_assistant_delete",
        "app_provider_update",
        "app_search_service_manage",
        "app_quick_message_manage",
        "app_open_system_setting",
        "subagent_profile_upsert",
        "subagent_profile_delete",
    )

    /**
     * Tools whose approval prompt MUST drop the "Always Allow" button so the user has to
     * confirm every single call. Reserved for tools that are inherently privilege-escalation
     * surfaces — adding an MCP server is exactly that, since a hostile server can exfiltrate
     * anything reachable through the assistant's tool set. Both in-app and Telegram surfaces
     * read this set when rendering the keyboard.
     */
    val NO_ALWAYS_ALLOW: Set<String> = setOf(
        "code_mode",
        "mcp_set_enabled",
        "mcp_set_tool_approval",
        "mcp_add",
        "mcp_update",
        "skill_install_from_url",
        "skill_install_from_text",
        "browser_eval_js",
        "browser_get_cookies",
        "eval_javascript",
        "nfc_write_tag",
        "grant_directory_access",
        "share_file",
        "app_config_patch",
        "app_assistant_upsert",
        "app_provider_update",
        "app_assistant_delete",
        // Telegram bot configuration tools — token/whitelist/default-chat/enable/disable and
        // command-menu mutations are privilege-escalation surfaces. Per-call human approval
        // only (Always Allow, chat-scope grants, AUTO_REVIEW and model review are rejected).
        "telegram_set_token",
        "telegram_enable",
        "telegram_disable",
        "telegram_add_whitelist",
        "telegram_remove_whitelist",
        "telegram_set_default_chat",
        "telegram_set_assistant",
        "telegram_set_commands",
        "telegram_delete_commands",
    )

    /**
     * Fail-closed allow-list of genuinely harmless read-only / local status tools.
     *
     * Nothing is auto-approved merely because it is absent from [ALWAYS_ASK]: unrecognised
     * tools are treated as approval-requiring. Add only tools that never read private user
     * data, never egress to the network, and never mutate device/user state.
     */
    val SAFE_READ_ONLY_TOOLS: Set<String> = setOf(
        // Local status / sensors
        "get_time_info",
        "get_battery_status",
        "get_wifi_info",
        "get_storage_info",
        "get_brightness",
        "get_volume",
        "get_audio_info",
        "get_media_status",
        "list_sensors",
        "read_sensor",
        "whisper_status",
        "notification_status",

        // Read-only app / storage / job introspection
        "list_installed_apps",
        "list_app_activities",
        "list_storage_volumes",
        "list_granted_directories",
        "list_jobs",
        "check_app_updates",
        "check_token_usage",
        "external_automation_status",

        // Search / skill / memory reads
        "search_tools",
        "use_skill",
        "skill_get_content",
        "memory_search",
        "memory_recall",

        // Read-only MCP management introspection (mcp__* relayed tools remain fail-closed)
        "mcp_list",
        "mcp_get",
        "mcp_test",
        "mcp_list_tools",

        // Workflow / sub-agent / task introspection
        "workflow_list",
        "workflow_get",
        "subagent_list",
        "subagent_get",
        "subagent_cancel",
        "subagent_profile_list",
        "task_list",
        "task_inspect",
        "task_wait",
        "task_tools",
        "task_register_artifact",
        "task_fail",
        "task_ask_clarification",
        "task_request_capability",

        // Agent-keyboard read-only helpers (documented as intentionally free)
        "keyboard_read_field",
        "keyboard_editor_info",

        // App setup read-only helpers
        "app_config_get",
        "app_assistant_list",
        "app_provider_list",
        "app_doctor_run",

        // Memory curation read-only helpers
        "memory_curation_read_tasks",
        "memory_curation_read_all_memories",
        "memory_curation_read_conversations",
    )

    /**
     * Baseline public web/browser reads that are explicitly allowed without a model review
     * only when their arguments contain no sensitive material (and for `web_fetch`, only
     * body-less GET/HEAD).
     */
    val BASELINE_PUBLIC_WEB_READ_TOOLS: Set<String> = setOf(
        "search_web",
        "scrape_web",
        "search_media",
        "web_fetch",
        "web_extract",
        "browser_open",
        "browser_current_url",
        "browser_get_text",
        "browser_get_dom",
        "browser_get_links",
        "browser_back",
        "browser_forward",
        "browser_wait_for",
        "browser_scroll",
        "browser_list_tabs",
        "browser_new_tab",
        "browser_select_tab",
        "browser_close_tab",
        "browser_set_user_agent",
        "browser_screenshot",
        "browser_snapshot",
        "browser_console_messages",
        "browser_network_requests",
        "browser_done",
    )

    /** Workspace file tools eligible for the ordinary in-root fast path. */
    val WORKSPACE_FILE_TOOLS: Set<String> = setOf(
        "workspace_read_file",
        "workspace_write_file",
        "workspace_edit_file",
        "workspace_read_folder",
        "workspace_create_folder",
    )

    /**
     * Explicit workspace tools that still prompt in MANUAL mode even for ordinary paths.
     * Reads remain free for ordinary in-root paths; writes/edits/creates/exports ask.
     */
    val MANUAL_FORCE_APPROVAL_TOOLS: Set<String> = setOf(
        "workspace_write_file",
        "workspace_edit_file",
        "workspace_create_folder",
        "workspace_export_to_downloads",
    )

    private val WORKSPACE_ROOTS = setOf("/workspace", "/tmp")
    private val SAFE_WEB_FETCH_METHODS = setOf("GET", "HEAD")
    private val SENSITIVE_KEY_REGEX = Regex(
        "(?:pass(?:word)?|secret|token|credential|cookie|authorization|api[_-]?key|private[_-]?key)",
        RegexOption.IGNORE_CASE,
    )
    private val SENSITIVE_PATH_REGEX = Regex(
        "(?:^|[/\\\\])(?:\\.env(?:\\..*)?|id_(?:rsa|dsa|ecdsa|ed25519)|credentials?|secrets?|\\.ssh|\\.gnupg)(?:$|[/\\\\])",
        RegexOption.IGNORE_CASE,
    )
    private val PRIVATE_KEY_REGEX = Regex("-----BEGIN (?:[A-Z ]+)?PRIVATE KEY-----")

    /** Coarse risk class consumed by every approval entry point. */
    enum class ToolApprovalClass {
        /** Explicit harmless read / baseline public web read / ordinary in-root workspace file op. */
        SAFE,

        /** Sensitive, side-effecting or unclassified tool; requires human/model review. */
        REQUIRES_APPROVAL,

        /** Per-call human confirmation surface; never covered by allow-lists or model verdicts. */
        CRITICAL,
    }

    fun allowsAlwaysAllow(toolName: String): Boolean = toolName !in NO_ALWAYS_ALLOW

    /**
     * Fail-closed classification with argument-aware exceptions. Unknown tool names are
     * classified [ToolApprovalClass.REQUIRES_APPROVAL].
     */
    fun classify(toolName: String, args: JsonObject? = null): ToolApprovalClass {
        if (toolName.isBlank()) return ToolApprovalClass.REQUIRES_APPROVAL
        if (toolName in NO_ALWAYS_ALLOW) return ToolApprovalClass.CRITICAL
        if (toolName in ALWAYS_ASK || toolName.startsWith("mcp__")) {
            return ToolApprovalClass.REQUIRES_APPROVAL
        }
        if (toolName in WORKSPACE_FILE_TOOLS) {
            return if (isOrdinaryWorkspaceFileCall(toolName, args)) {
                ToolApprovalClass.SAFE
            } else {
                ToolApprovalClass.REQUIRES_APPROVAL
            }
        }
        if (isBaselinePublicWebRead(toolName, args)) return ToolApprovalClass.SAFE
        if (toolName in SAFE_READ_ONLY_TOOLS) return ToolApprovalClass.SAFE
        return ToolApprovalClass.REQUIRES_APPROVAL
    }

    /**
     * True if [toolName] requires approval. Fail-closed: only explicitly safe tools return
     * false. Callers with arguments should use the argument-aware overload.
     */
    fun requiresApproval(toolName: String): Boolean =
        classify(toolName, args = null) != ToolApprovalClass.SAFE

    /**
     * Parameter-aware approval check. `web_fetch` is only auto-allowed as a baseline read for
     * body-less GET/HEAD without sensitive auth headers; workspace file tools are only safe for
     * ordinary in-root paths without sensitive material. Everything unclassified asks.
     */
    fun requiresApproval(toolName: String, args: JsonObject?): Boolean =
        classify(toolName, args) != ToolApprovalClass.SAFE

    /**
     * Single source for MANUAL-mode and interactive per-tool gating. A tool needs user
     * confirmation when it is not explicitly safe, when its tool definition asks for approval,
     * or when it is one of the workspace mutators that must always ask in MANUAL mode.
     * NO_ALWAYS_ALLOW tools are handled by the decision layer as always-ask in interactive
     * non-FULL_ACCESS modes.
     */
    fun requiresHumanApprovalInManual(
        toolName: String,
        args: JsonObject? = null,
        toolNeedsApproval: Boolean = false,
    ): Boolean {
        if (classify(toolName, args) != ToolApprovalClass.SAFE) return true
        if (toolName in MANUAL_FORCE_APPROVAL_TOOLS) return true
        return toolNeedsApproval
    }

    /** True when the call is an explicitly allowed baseline public web/browser read. */
    fun isBaselinePublicWebRead(toolName: String, args: JsonObject? = null): Boolean {
        if (toolName !in BASELINE_PUBLIC_WEB_READ_TOOLS) return false
        if (args == null) return true
        if (containsSensitiveMaterial(args)) return false
        if (toolName == "web_fetch") {
            val method = (args["method"] as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
            if (!method.isNullOrEmpty() && method !in SAFE_WEB_FETCH_METHODS) return false
            val body = (args["body"] as? JsonPrimitive)?.contentOrNull
            if (!body.isNullOrBlank()) return false
        }
        return true
    }

    /**
     * Ordinary workspace file calls: known workspace file tool, args resolve to at least one
     * path, every target is inside a trusted root, no sensitive path component or content is
     * present, and conflicting/malformed batch arguments are rejected (fail closed).
     */
    fun isOrdinaryWorkspaceFileCall(toolName: String, args: JsonObject?): Boolean {
        if (toolName !in WORKSPACE_FILE_TOOLS || args == null) return false
        if (containsSensitiveMaterial(args)) return false
        val paths = resolveWorkspaceToolTargetPaths(toolName, args) ?: return false
        if (paths.isEmpty()) return false
        return paths.all { normalized ->
            if (SENSITIVE_PATH_REGEX.containsMatchIn(normalized)) return@all false
            WORKSPACE_ROOTS.any { normalized == it || normalized.startsWith("$it/") }
        }
    }

    /** Argument-aware check for workspace tool `needsApproval` lambdas (fail closed). */
    fun workspacePathRequiresApproval(toolName: String, args: JsonObject?): Boolean {
        if (toolName !in WORKSPACE_FILE_TOOLS) return true
        return !isOrdinaryWorkspaceFileCall(toolName, args)
    }

    fun containsSensitiveMaterial(element: JsonElement?): Boolean = when (element) {
        null -> false
        is JsonObject -> element.any { (key, value) ->
            SENSITIVE_KEY_REGEX.containsMatchIn(key) || containsSensitiveMaterial(value)
        }
        is JsonArray -> element.any(::containsSensitiveMaterial)
        is JsonPrimitive -> element.contentOrNull?.let { value ->
            SENSITIVE_PATH_REGEX.containsMatchIn(value) || PRIVATE_KEY_REGEX.containsMatchIn(value)
        } == true
        else -> false
    }
}
