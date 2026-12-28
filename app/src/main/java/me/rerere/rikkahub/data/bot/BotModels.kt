package me.rerere.rikkahub.data.bot

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.SCRATCH_SHELL
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.SkillMetadata
import kotlin.uuid.Uuid

/**
 * Stable, well-known UUID for the single persistent Main Bot conversation.
 */
val MAIN_BOT_CONVERSATION_ID: Uuid = Uuid.parse("00000000-0000-4000-8000-00000000b070")

/**
 * Coarse-grained, user-friendly capability packs replacing 50+ per-assistant tool switches.
 * Public web read (`search_web`, `web_fetch`, `web_extract`, read-only `browser_*`, and
 * `code_mode` pure JS calculation) is an always-on baseline and does not require a pack grant.
 */
@Serializable
enum class CapabilityPack(val wire: String) {
    /**
     * Persistent PRoot Linux workspace (`/workspace`) with the core developer toolchain.
     * Without it, an active task may only get the temporary scratch shell (same toolchain,
     * isolated `/tmp`, no `/workspace` or user storage) when the bound workspace is READY.
     */
    @SerialName("workspace")
    WORKSPACE("workspace"),

    /** Stateful WebView browser interactions sharing persistent cookies/login state. */
    @SerialName("browser_interact")
    BROWSER_INTERACT("browser_interact"),

    /** Host-side SDCard/SAF files, Embedded Termux + Whisper, notifications, apps, NFC, core device controls. */
    @SerialName("phone_daily")
    PHONE_DAILY("phone_daily"),

    /** Android Accessibility screen automation + IME keyboard control. */
    @SerialName("screen_auto")
    SCREEN_AUTO("screen_auto"),

    /** Sensitive personal data (contacts/SMS/call log/location/camera/mic) + external channels (Telegram/MCP). */
    @SerialName("privacy_external")
    PRIVACY_EXTERNAL("privacy_external");

    companion object {
        fun fromWire(value: String?): CapabilityPack? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }

        val HIGH_RISK: Set<CapabilityPack> = setOf(
            BROWSER_INTERACT,
            SCREEN_AUTO,
            PRIVACY_EXTERNAL,
        )
    }
}

/**
 * Semantic model tier chosen by the Main Bot orchestrator based on task complexity.
 */
@Serializable
enum class ModelTier(val wire: String) {
    @SerialName("fast")
    FAST("fast"),

    @SerialName("balanced")
    BALANCED("balanced"),

    @SerialName("deep")
    DEEP("deep"),

    @SerialName("custom")
    CUSTOM("custom");

    companion object {
        fun fromWire(value: String?): ModelTier =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }
                ?: BALANCED
    }
}

@Serializable
enum class TaskPresentationMode(val wire: String) {
    @SerialName("internal_report")
    INTERNAL_REPORT("internal_report"),

    @SerialName("direct_deliverable")
    DIRECT_DELIVERABLE("direct_deliverable");

    companion object {
        fun fromWire(value: String?): TaskPresentationMode =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }
                ?: INTERNAL_REPORT
    }
}

@Serializable
enum class SessionKind(val wire: String) {
    @SerialName("main_bot")
    MAIN_BOT("main_bot"),

    @SerialName("task")
    TASK("task"),

    @SerialName("scratchpad")
    SCRATCHPAD("scratchpad");

    companion object {
        fun fromWire(value: String?): SessionKind =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }
                ?: SCRATCHPAD
    }
}

@Serializable
enum class TaskTriggerSource(val wire: String) {
    @SerialName("user_dispatch")
    USER_DISPATCH("user_dispatch"),

    @SerialName("cron")
    CRON("cron"),

    @SerialName("workflow")
    WORKFLOW("workflow"),

    @SerialName("telegram")
    TELEGRAM("telegram"),

    @SerialName("external")
    EXTERNAL("external");

    companion object {
        fun fromWire(value: String?): TaskTriggerSource =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }
                ?: USER_DISPATCH
    }
}

@Serializable
enum class TaskSessionStatus(val wire: String) {
    @SerialName("queued")
    QUEUED("queued"),

    @SerialName("running")
    RUNNING("running"),

    @SerialName("awaiting_user")
    AWAITING_USER("awaiting_user"),

    @SerialName("awaiting_approval")
    AWAITING_APPROVAL("awaiting_approval"),

    @SerialName("succeeded")
    SUCCEEDED("succeeded"),

    @SerialName("failed")
    FAILED("failed"),

    @SerialName("cancelled")
    CANCELLED("cancelled");

    val isActive: Boolean
        get() = this == QUEUED || this == RUNNING || this == AWAITING_USER || this == AWAITING_APPROVAL

    val isAwaiting: Boolean
        get() = this == AWAITING_USER || this == AWAITING_APPROVAL

    val isTerminal: Boolean
        get() = this == SUCCEEDED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(value: String?): TaskSessionStatus =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }
                ?: RUNNING
    }
}

@Serializable
enum class ArtifactType(val wire: String) {
    @SerialName("image")
    IMAGE("image"),

    @SerialName("video")
    VIDEO("video"),

    @SerialName("url")
    URL("url"),

    @SerialName("text")
    TEXT("text"),

    @SerialName("file")
    FILE("file"),

    @SerialName("rikka_ui")
    RIKKA_UI("rikka_ui");

    companion object {
        fun fromWire(value: String?): ArtifactType =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }
                ?: TEXT
    }
}

@Serializable
enum class MemoryCategory(val wire: String) {
    @SerialName("preferences")
    PREFERENCES("preferences"),

    @SerialName("projects")
    PROJECTS("projects"),

    @SerialName("routines")
    ROUTINES("routines"),

    @SerialName("decisions")
    DECISIONS("decisions");

    companion object {
        fun fromWire(value: String?): MemoryCategory =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) || it.name.equals(value?.trim(), ignoreCase = true) }
                ?: PREFERENCES
    }
}

/**
 * Structured escalation payload persisted when a Task Session suspends waiting on
 * either a clarification (`kind == "clarification"`) or a capability expansion
 * (`kind == "capability_request"`).
 */
@Serializable
data class PendingTaskEscalation(
    val id: String,
    val kind: String, // "clarification" | "capability_request"
    val question: String = "",
    val options: List<String> = emptyList(),
    val blockingReason: String = "",
    val suggestedDefault: String? = null,
    val canParentAnswer: Boolean = false,
    val requestedPack: CapabilityPack? = null,
    val targetScope: String? = null,
    val missingSystemPermission: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolArgsPreview: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class TaskSession(
    val conversationId: Uuid,
    val parentConversationId: Uuid?,
    val agentRunId: String?,
    val sessionKind: SessionKind,
    val triggerSource: TaskTriggerSource,
    val title: String,
    val modelTier: ModelTier,
    val resolvedModelId: Uuid?,
    val grantedPacks: Set<CapabilityPack>,
    /** Per-task one-time exceptions granted while the global pack stays disabled. */
    val oneTimeExceptionPacks: Set<CapabilityPack> = emptySet(),
    val presentationMode: TaskPresentationMode,
    val status: TaskSessionStatus,
    val pendingEscalation: PendingTaskEscalation? = null,
    val summary: String? = null,
    val workspaceCwd: String? = null,
    val tripCount: Int = 0,
    val maxTrips: Int = 0,
    val tokensIn: Long = 0L,
    val tokensOut: Long = 0L,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val finishedAtMs: Long? = null,
)

data class TaskArtifact(
    val id: String,
    val taskConversationId: Uuid,
    val type: ArtifactType,
    val title: String,
    val description: String,
    val uriOrPath: String? = null,
    val content: String? = null,
    val mimeType: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val exposeToParent: Boolean = false,
)

/**
 * Authoritative mapping from Capability Packs to concrete tool names & LocalToolOptions,
 * plus model-tier resolution and legacy assistant migration helpers.
 */
object CapabilityPackCatalog {

    /**
     * Always-on baseline web read + pure JS + task meta tools available to every task session
     * without requiring explicit pack authorization.
     */
    val BASELINE_WEB_READ_TOOLS: Set<String> = setOf(
        "search_web",
        "search_media",
        "web_fetch",
        "web_extract",
        "get_time_info",
        "code_mode",
        "search_tools",
        "use_skill",
        "skill_get_content",
        "run_js",
        "browser_open",
        "browser_current_url",
        "browser_get_text",
        "browser_get_dom",
        "browser_get_links",
        "browser_back",
        "browser_forward",
        "browser_wait_for",
        "browser_list_tabs",
        "browser_new_tab",
        "browser_select_tab",
        "browser_close_tab",
        "browser_set_user_agent",
        "browser_screenshot",
        "browser_snapshot",
        "browser_console_messages",
        "browser_network_requests",
        "browser_scroll",
        "browser_done",
        // Worker lifecycle & memory / history read tools
        "task_register_artifact",
        "task_fail",
        "task_ask_clarification",
        "task_request_capability",
        "memory_recall",
        "conversation_history",
    )

    val BROWSER_INTERACT_TOOLS: Set<String> = setOf(
        "browser_click",
        "browser_type",
        "browser_submit",
        "browser_select",
        "browser_press_key",
        "browser_click_and_read",
        "browser_eval_js",
        "browser_handle_dialog",
        "browser_set_viewport",
    )

    val PHONE_DAILY_TOOL_PREFIXES: Set<String> = setOf(
        "sdcard_",
        "termux_",
        "notification_",
        "nfc_",
    )

    val PHONE_DAILY_EXACT_TOOLS: Set<String> = setOf(
        "write_text_file",
        "transcribe_audio_file",
        "whisper_status",
        "clipboard_tool",
        "list_active_notifications",
        "list_recent_notifications",
        "post_notification",
        "dismiss_notification",
        "notification_action_click",
        "notification_reply",
        "notification_status",
        "launch_app",
        "launch_activity",
        "list_installed_apps",
        "list_app_activities",
        "open_url",
        "open_file",
        "show_image",
        "list_storage_volumes",
        "list_granted_directories",
        "grant_directory_access",
        "play_media",
        "pause_media",
        "resume_media",
        "seek_media",
        "stop_media",
        "get_media_status",
        "get_battery_status",
        "get_wifi_info",
        "get_storage_info",
        "get_brightness",
        "set_brightness",
        "get_volume",
        "set_volume",
        "get_audio_info",
        "share",
        "share_file",
        "text_to_speech",
        "create_calendar_event",
        "create_contact",
        "send_email_intent",
        "send_sms_intent",
        "open_wifi_settings",
        "show_location_on_map",
    )

    val SCREEN_AUTO_EXACT_TOOLS: Set<String> = setOf(
        "read_window_tree",
        "find_node",
        "click_node",
        "set_text",
        "tap",
        "long_press",
        "swipe",
        "scroll",
        "global_action",
        "wake_screen",
        "keyboard_read_field",
        "keyboard_editor_info",
        "keyboard_type",
        "keyboard_press_key",
        "keyboard_delete",
        "keyboard_clear",
        "keyboard_set_cursor",
        "keyboard_select_range",
    )

    val PRIVACY_EXTERNAL_EXACT_TOOLS: Set<String> = setOf(
        "get_location",
        "list_contacts",
        "search_contacts",
        "list_call_log",
        "list_sms_inbox",
        "search_sms",
        "send_sms",
        "take_photo",
        "record_audio",
        "speech_to_text",
    )

    /** Concrete worker file/shell tools mounted when WORKSPACE is enabled and PRoot is READY. */
    val WORKSPACE_EXACT_TOOLS: Set<String> = setOf(
        "workspace_read_file",
        "workspace_write_file",
        "workspace_edit_file",
        "workspace_create_folder",
        "workspace_read_folder",
        "workspace_shell",
        "workspace_export_to_downloads",
        "run_js",
    )

    /** Main Bot direct orchestration / scheduling / introspection tools (never mounted in workers). */
    val MAIN_BOT_ORCHESTRATION_TOOLS: Set<String> = setOf(
        "task_dispatch",
        "task_wait",
        "task_list",
        "task_inspect",
        "task_steer",
        "task_answer",
        "task_cancel",
        "task_tools",
        "workspace_status",
        "workspace_manage",
        "memory_search",
        "conversation_history",
    )

    /** Local Main Bot direct tools (always present; Notification only with PHONE_DAILY). */
    val MAIN_BOT_LOCAL_TOOLS: Set<String> = setOf(
        "get_time_info",
        "ask_user",
        "schedule_job",
        "list_jobs",
        "delete_job",
        "pause_job",
        "resume_job",
        "trigger_job_now",
        "get_job_history",
        "workflow_create",
        "workflow_list",
        "workflow_get",
        "workflow_update",
        "workflow_delete",
        "workflow_set_enabled",
        "workflow_run",
    )

    /**
     * Canonical worker catalog used by prompts and task_tools introspection. Baseline tools are
     * always mounted with empty packs; other entries are gated by their pack + runtime readiness.
     *
     * `workspace_scratch_shell` is intentionally NOT listed under WORKSPACE: it is a conditional
     * task-only fallback (gated by [scratchShellAvailable]) and is advertised separately in
     * [describeWorkerTools].
     */
    fun workerToolsForPack(pack: CapabilityPack): List<String> = when (pack) {
        CapabilityPack.WORKSPACE -> WORKSPACE_EXACT_TOOLS.sorted()
        CapabilityPack.BROWSER_INTERACT -> BROWSER_INTERACT_TOOLS.sorted()
        CapabilityPack.PHONE_DAILY -> (PHONE_DAILY_EXACT_TOOLS + setOf(
            "run_js",
            "write_text_file",
            "sdcard_list_files", "sdcard_read_file", "sdcard_write_binary_file",
            "sdcard_delete_file", "sdcard_move_file", "sdcard_copy_file",
            "sdcard_create_directory", "sdcard_file_info", "sdcard_find_files",
            "sdcard_batch_copy", "sdcard_batch_move", "sdcard_batch_delete",
            "termux_run_command", "nfc_read_tag", "nfc_write_tag",
        )).sorted()
        CapabilityPack.SCREEN_AUTO -> SCREEN_AUTO_EXACT_TOOLS.sorted()
        CapabilityPack.PRIVACY_EXTERNAL -> (PRIVACY_EXTERNAL_EXACT_TOOLS + setOf(
            "telegram_send_message", "telegram_send_photo", "telegram_send_document",
            "telegram_status", "telegram_enable", "telegram_disable", "telegram_set_token",
            "telegram_add_whitelist", "telegram_remove_whitelist", "telegram_set_default_chat",
            "telegram_set_assistant", "telegram_set_commands", "telegram_get_commands",
            "telegram_delete_commands",
        )).sorted() + listOf("mcp__<server>__<tool> (configured MCP servers)")
    }

    /** Human-readable, deterministic catalog for prompts / task_tools introspection. */
    fun describeWorkerTools(packs: Set<CapabilityPack>): String = buildString {
        appendLine("baseline (always mounted, no pack): ${BASELINE_WEB_READ_TOOLS.sorted().joinToString(", ")}")
        appendLine(
            "conditional task-only shell (not pack-owned; requires an active task, global workspace enabled, " +
                "bound workspace READY, and no task workspace pack): $SCRATCH_SHELL " +
                "(temporary isolated /tmp with the full workspace toolchain; no /workspace or user storage)",
        )
        for (pack in CapabilityPack.entries) {
            val enabled = pack in packs
            val tools = workerToolsForPack(pack)
            appendLine(
                "${pack.wire}: " + when {
                    !enabled -> "disabled"
                    pack == CapabilityPack.WORKSPACE -> "requires PRoot workspace READY; mounts: ${tools.joinToString(", ")}"
                    pack == CapabilityPack.PHONE_DAILY -> "also requires Termux installed for termux_*/whisper_*/transcribe_audio_file; mounts: ${tools.joinToString(", ")}"
                    pack == CapabilityPack.PRIVACY_EXTERNAL -> "configured MCP tools and Telegram tools depend on their own settings; mounts: ${tools.joinToString(", ")}"
                    else -> tools.joinToString(", ")
                },
            )
        }
        appendLine("unavailable in workers: browser_get_cookies (always denied); ask_user (Main Bot only — workers use task_ask_clarification); task_dispatch/task_wait/task_steer/task_answer/task_cancel/task_tools/schedule_job/workflow_* (Main Bot only); legacy subagent_* tools are retired in Bot mode.")
    }

    fun mainToolOptions(packs: Set<CapabilityPack>): List<LocalToolOption> = buildList {
        add(LocalToolOption.TimeInfo)
        add(LocalToolOption.AskUser)
        add(LocalToolOption.CronJobs)
        add(LocalToolOption.Workflows)
        if (CapabilityPack.WORKSPACE in packs || CapabilityPack.PHONE_DAILY in packs) {
            add(LocalToolOption.JsSkills)
        }
        if (CapabilityPack.PHONE_DAILY in packs) add(LocalToolOption.Notification)
    }

    fun localToolOptionsFor(packs: Set<CapabilityPack>): List<LocalToolOption> = buildList {
        // Always-on baseline options. ask_user is intentionally Main-Bot-only; workers use
        // task_ask_clarification so headless tasks never mount a placeholder ask_user tool.
        add(LocalToolOption.TimeInfo)
        add(LocalToolOption.Browser) // Read-only browser tools are baseline; write tools gated by BROWSER_INTERACT
        // JS skills execute local WebView skill assets and are individually approval-gated;
        // `run_js` is baseline so bundled JS skills work regardless of capability packs.
        add(LocalToolOption.JsSkills)
        if (CapabilityPack.PHONE_DAILY in packs) {
            add(LocalToolOption.Files)
            add(LocalToolOption.ExternalStorage)
            add(LocalToolOption.Termux)
            add(LocalToolOption.Clipboard)
            add(LocalToolOption.Notification)
            add(LocalToolOption.NotificationListener)
            add(LocalToolOption.AppLauncher)
            add(LocalToolOption.SystemIntents)
            add(LocalToolOption.MediaPlayer)
            add(LocalToolOption.Battery)
            add(LocalToolOption.WifiInfo)
            add(LocalToolOption.StorageInfo)
            add(LocalToolOption.Brightness)
            add(LocalToolOption.Volume)
            add(LocalToolOption.Share)
            add(LocalToolOption.Tts)
            add(LocalToolOption.Nfc)
        }
        if (CapabilityPack.SCREEN_AUTO in packs) {
            add(LocalToolOption.ScreenAutomation)
            add(LocalToolOption.KeyboardControl)
        }
        if (CapabilityPack.PRIVACY_EXTERNAL in packs) {
            add(LocalToolOption.Location)
            add(LocalToolOption.Contacts)
            add(LocalToolOption.CallLog)
            add(LocalToolOption.SmsInbox)
            add(LocalToolOption.SmsSend)
            add(LocalToolOption.CameraPhoto)
            add(LocalToolOption.MicRecorder)
            add(LocalToolOption.SpeechToText)
            add(LocalToolOption.TelegramBot)
        }
    }.distinct()

    /**
     * Enforces exact tool-level attenuation for isolated task sessions:
     * `effectiveTools = (globalEnabledPacks ∩ taskGrantedPacks) + BASELINE_WEB_READ_TOOLS`.
     */
    fun isToolAllowedForPacks(toolName: String, effectivePacks: Set<CapabilityPack>): Boolean {
        if (toolName == "browser_get_cookies") return false
        // Optional provider tool: mounted by createSearchTools only when opted in.
        if (toolName == "scrape_web") return true
        if (toolName in BASELINE_WEB_READ_TOOLS) return true
        // Task-only temporary fallback: NOT owned by WORKSPACE. It is only available when the
        // task does not have WORKSPACE; runtime gating (active task, global WORKSPACE enabled,
        // bound workspace READY, Main Bot/unscoped denied) is enforced by ChatService via
        // [scratchShellAvailable]. Keep the legacy `workspace_` prefix exception explicit so
        // scratch never leaks through the generic workspace prefix rule.
        if (toolName == SCRATCH_SHELL) return CapabilityPack.WORKSPACE !in effectivePacks
        if (toolName.startsWith("workspace_")) return CapabilityPack.WORKSPACE in effectivePacks
        if (toolName in BROWSER_INTERACT_TOOLS) return CapabilityPack.BROWSER_INTERACT in effectivePacks
        if (toolName in PHONE_DAILY_EXACT_TOOLS || PHONE_DAILY_TOOL_PREFIXES.any(toolName::startsWith)) {
            return CapabilityPack.PHONE_DAILY in effectivePacks
        }
        if (toolName in SCREEN_AUTO_EXACT_TOOLS) return CapabilityPack.SCREEN_AUTO in effectivePacks
        if (toolName in PRIVACY_EXTERNAL_EXACT_TOOLS || toolName.startsWith("telegram_") || toolName.startsWith("mcp__")) {
            return CapabilityPack.PRIVACY_EXTERNAL in effectivePacks
        }
        return false
    }

    /**
     * True when the assistant has at least one enabled skill whose frontmatter declares
     * `compatibility: js`. Used to decide whether the Main Bot should mount `run_js` even
     * when neither WORKSPACE nor PHONE_DAILY is enabled (workers always get it as baseline).
     */
    fun hasEnabledJsSkill(enabledSkills: Set<String>, skills: List<SkillMetadata>): Boolean =
        skills.any { skill ->
            skill.name in enabledSkills &&
                skill.compatibility?.trim().equals("js", ignoreCase = true)
        }

    /**
     * Determines which capability pack owns a given tool name (for escalation suggestions).
     */
    fun owningPackFor(toolName: String): CapabilityPack? = when {
        // The scratch shell is a task-only conditional fallback, not a WORKSPACE pack tool.
        toolName == SCRATCH_SHELL -> null
        toolName.startsWith("workspace_") -> CapabilityPack.WORKSPACE
        toolName in BROWSER_INTERACT_TOOLS -> CapabilityPack.BROWSER_INTERACT
        toolName in PHONE_DAILY_EXACT_TOOLS || PHONE_DAILY_TOOL_PREFIXES.any(toolName::startsWith) -> CapabilityPack.PHONE_DAILY
        toolName in SCREEN_AUTO_EXACT_TOOLS -> CapabilityPack.SCREEN_AUTO
        toolName in PRIVACY_EXTERNAL_EXACT_TOOLS || toolName.startsWith("telegram_") || toolName.startsWith("mcp__") -> CapabilityPack.PRIVACY_EXTERNAL
        else -> null
    }

    /**
     * Conservatively infers low-risk CapabilityPacks from legacy per-assistant `localTools`
     * during one-time Bot migration. [CapabilityPack.WORKSPACE] is included as the baseline
     * default (matching fresh installs); callers that merge into an existing explicit global
     * pack set must not re-add WORKSPACE when the user has removed it (see [BotLegacyMigrator]).
     * High-risk packs ([CapabilityPack.SCREEN_AUTO] and [CapabilityPack.PRIVACY_EXTERNAL]) are
     * NEVER silently auto-granted from legacy configs (e.g. a single MCP binding or clipboard
     * tool) — the user explicitly enables them in Settings.
     *
     * Legacy MCP server *bindings* are preserved separately by merging them into the pinned
     * default assistant row during migration; that data repair does not bypass the
     * PRIVACY_EXTERNAL gate below.
     */
    @Suppress("UNUSED_PARAMETER")
    fun migrateLegacyLocalTools(options: Collection<LocalToolOption>, hasMcp: Boolean = false): Set<CapabilityPack> {
        // `hasMcp` is intentionally NOT mapped to PRIVACY_EXTERNAL: MCP exposure is high-risk and
        // must be explicitly enabled by the user (pinned by regression tests). Binding IDs live
        // on the pinned default assistant row, while runtime MCP mounting still requires the pack.
        val result = linkedSetOf(CapabilityPack.WORKSPACE)
        val set = options.toSet()
        if (LocalToolOption.Browser in set) result += CapabilityPack.BROWSER_INTERACT
        if (
            LocalToolOption.Files in set ||
            LocalToolOption.ExternalStorage in set ||
            LocalToolOption.Termux in set ||
            LocalToolOption.Notification in set ||
            LocalToolOption.NotificationListener in set ||
            LocalToolOption.Clipboard in set ||
            LocalToolOption.Tts in set ||
            LocalToolOption.Battery in set ||
            LocalToolOption.WifiInfo in set ||
            LocalToolOption.StorageInfo in set ||
            LocalToolOption.Share in set ||
            LocalToolOption.Brightness in set ||
            LocalToolOption.Volume in set ||
            LocalToolOption.MediaPlayer in set ||
            LocalToolOption.AppLauncher in set ||
            LocalToolOption.SystemIntents in set
        ) {
            result += CapabilityPack.PHONE_DAILY
        }
        return result
    }

    fun defaultMaxTrips(tier: ModelTier): Int = 0

    /**
     * Single source of truth for the temporary task scratch shell gate shared by runtime tool
     * authorization, worker baseline readiness, and TaskToolReadiness introspection.
     *
     * The scratch shell is only a task-only fallback: it requires a live active Task Session,
     * the global WORKSPACE capability enabled (so users can still disable PRoot globally),
     * a bound workspace whose rootfs is READY, and a task that itself has NOT been granted
     * WORKSPACE (which would mount the full persistent workspace tools instead). Main Bot,
     * Scratchpad, Cron LLM registrations, and inactive task rows never satisfy this gate.
     */
    fun scratchShellAvailable(
        isActiveTask: Boolean,
        globalEnabledPacks: Set<CapabilityPack>,
        effectiveTaskPacks: Set<CapabilityPack>,
        boundWorkspaceReady: Boolean,
    ): Boolean = isActiveTask &&
        CapabilityPack.WORKSPACE in globalEnabledPacks &&
        CapabilityPack.WORKSPACE !in effectiveTaskPacks &&
        boundWorkspaceReady

    /**
     * Resolves a semantic [ModelTier] into a configured chat model UUID from [settings].
     * Always gracefully falls back to `settings.chatModelId` if Fast/Deep slot is unset or missing.
     */
    /** Local on-device models below this window cannot reliably host task tool schemas. */
    const val MIN_LOCAL_TASK_CONTEXT_TOKENS = 4096

    private fun isCompatibleTaskModel(provider: ProviderSetting, model: Model): Boolean {
        if (model.type != ModelType.CHAT) return false
        val isLocal = provider is ProviderSetting.LiteRtLocal || provider is ProviderSetting.LlamaCppLocal
        if (!isLocal) return true
        if (model.modelId.isBlank()) return false
        // Every local model that can drive tools must advertise TOOL capability.
        if (ModelAbility.TOOL !in model.abilities) return false
        val context = model.contextLength
        if (context != null && context < MIN_LOCAL_TASK_CONTEXT_TOKENS) return false
        return true
    }

    fun resolveModelId(
        settings: Settings,
        tier: ModelTier,
        overrideModelId: Uuid? = null,
    ): Uuid? {
        val enabledChatModelIds = settings.providers
            .asSequence()
            .filter { it.enabled }
            .flatMap { provider -> provider.models.asSequence().map { provider to it } }
            .filter { (provider, model) -> isCompatibleTaskModel(provider, model) }
            .map { (_, model) -> model.id }
            .toSet()

        fun validOrNull(id: Uuid?): Uuid? = id?.takeIf { it in enabledChatModelIds }

        if (overrideModelId != null) {
            validOrNull(overrideModelId)?.let { return it }
        }
        // Single-Main-Bot invariant: read the pinned DEFAULT_ASSISTANT_ID row and the explicit
        // global chatModelId mirror only. Never consult the drifting legacy `assistantId`
        // pointer via getCurrentAssistant().
        val pinnedMainAssistantModelId = settings.assistants
            .firstOrNull { it.id == me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID }
            ?.chatModelId
        val mainFallback = validOrNull(pinnedMainAssistantModelId) ?: validOrNull(settings.chatModelId)
        return when (tier) {
            ModelTier.FAST -> validOrNull(settings.fastModelId) ?: mainFallback
            ModelTier.DEEP -> validOrNull(settings.deepModelId) ?: mainFallback
            ModelTier.BALANCED, ModelTier.CUSTOM -> mainFallback
        }
    }
}
