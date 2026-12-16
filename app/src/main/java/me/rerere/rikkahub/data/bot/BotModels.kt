package me.rerere.rikkahub.data.bot

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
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
    /** Isolated PRoot Linux sandbox (`/workspace`), with core unix/dev tools. */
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
    val presentationMode: TaskPresentationMode,
    val status: TaskSessionStatus,
    val pendingEscalation: PendingTaskEscalation? = null,
    val summary: String? = null,
    val workspaceCwd: String? = null,
    val tripCount: Int = 0,
    val maxTrips: Int = 15,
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
        "scrape_web",
        "search_media",
        "web_fetch",
        "web_extract",
        "get_time_info",
        "ask_user",
        "code_mode",
        "search_tools",
        "use_skill",
        "skill_get_content",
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
        "task_report",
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
        "transcribe_audio_file",
        "whisper_status",
        "clipboard_tool",
        "list_active_notifications",
        "list_recent_notifications",
        "post_notification",
        "dismiss_notification",
        "notification_status",
        "launch_app",
        "launch_activity",
        "list_installed_apps",
        "open_url",
        "open_file",
        "show_image",
        "write_text_file",
        "list_files",
        "find_files",
        "read_file",
        "write_binary_file",
        "file_info",
        "copy_file",
        "move_file",
        "delete_file",
        "create_directory",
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
        "read_screen",
        "take_screenshot",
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

    fun localToolOptionsFor(packs: Set<CapabilityPack>): List<LocalToolOption> = buildList {
        // Always-on baseline options
        add(LocalToolOption.TimeInfo)
        add(LocalToolOption.AskUser)
        add(LocalToolOption.Browser) // Read-only browser tools are baseline; write tools gated by BROWSER_INTERACT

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
        if (toolName in BASELINE_WEB_READ_TOOLS) return true
        if (toolName.startsWith("workspace_")) return CapabilityPack.WORKSPACE in effectivePacks
        if (toolName in BROWSER_INTERACT_TOOLS) return CapabilityPack.BROWSER_INTERACT in effectivePacks
        if (toolName in PHONE_DAILY_EXACT_TOOLS || PHONE_DAILY_TOOL_PREFIXES.any(toolName::startsWith)) {
            return CapabilityPack.PHONE_DAILY in effectivePacks
        }
        if (toolName in SCREEN_AUTO_EXACT_TOOLS) return CapabilityPack.SCREEN_AUTO in effectivePacks
        if (toolName in PRIVACY_EXTERNAL_EXACT_TOOLS || toolName.startsWith("telegram_") || toolName.startsWith("mcp__")) {
            return CapabilityPack.PRIVACY_EXTERNAL in effectivePacks
        }
        // Scheduling / workflow / cost-guard / js_skills only for explicit orchestration or privacy/workspace
        if (toolName == "run_js") return CapabilityPack.WORKSPACE in effectivePacks || CapabilityPack.PHONE_DAILY in effectivePacks
        return false
    }

    /**
     * Determines which capability pack owns a given tool name (for escalation suggestions).
     */
    fun owningPackFor(toolName: String): CapabilityPack? = when {
        toolName.startsWith("workspace_") -> CapabilityPack.WORKSPACE
        toolName in BROWSER_INTERACT_TOOLS -> CapabilityPack.BROWSER_INTERACT
        toolName in PHONE_DAILY_EXACT_TOOLS || PHONE_DAILY_TOOL_PREFIXES.any(toolName::startsWith) -> CapabilityPack.PHONE_DAILY
        toolName in SCREEN_AUTO_EXACT_TOOLS -> CapabilityPack.SCREEN_AUTO
        toolName in PRIVACY_EXTERNAL_EXACT_TOOLS || toolName.startsWith("telegram_") || toolName.startsWith("mcp__") -> CapabilityPack.PRIVACY_EXTERNAL
        else -> null
    }

    /**
     * Conservatively infers low-risk CapabilityPacks from legacy per-assistant `localTools`
     * during one-time Bot migration. High-risk packs ([CapabilityPack.SCREEN_AUTO] and
     * [CapabilityPack.PRIVACY_EXTERNAL]) are NEVER silently auto-granted from legacy configs
     * (e.g. a single MCP binding or clipboard tool) — the user explicitly enables them in Settings.
     */
    fun migrateLegacyLocalTools(options: Collection<LocalToolOption>, hasMcp: Boolean = false): Set<CapabilityPack> {
        val result = linkedSetOf(CapabilityPack.WORKSPACE)
        val set = options.toSet()
        if (LocalToolOption.Browser in set) result += CapabilityPack.BROWSER_INTERACT
        if (
            LocalToolOption.Files in set ||
            LocalToolOption.ExternalStorage in set ||
            LocalToolOption.Termux in set ||
            LocalToolOption.Notification in set ||
            LocalToolOption.NotificationListener in set
        ) {
            result += CapabilityPack.PHONE_DAILY
        }
        return result
    }

    fun defaultMaxTrips(tier: ModelTier): Int = when (tier) {
        ModelTier.FAST -> 8
        ModelTier.BALANCED -> 15
        ModelTier.DEEP -> 25
        ModelTier.CUSTOM -> 15
    }

    /**
     * Resolves a semantic [ModelTier] into a configured chat model UUID from [settings].
     * Always gracefully falls back to `settings.chatModelId` if Fast/Deep slot is unset or missing.
     */
    fun resolveModelId(
        settings: Settings,
        tier: ModelTier,
        overrideModelId: Uuid? = null,
    ): Uuid? {
        val enabledChatModelIds = settings.providers
            .asSequence()
            .filter { it.enabled }
            .flatMap { it.models.asSequence() }
            .filter { it.type == me.rerere.ai.provider.ModelType.CHAT }
            .map { it.id }
            .toSet()

        fun validOrNull(id: Uuid?): Uuid? = id?.takeIf { it in enabledChatModelIds }

        if (overrideModelId != null) {
            validOrNull(overrideModelId)?.let { return it }
        }
        val pinnedMainAssistantModelId = settings.assistants
            .firstOrNull { it.id == me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID }
            ?.chatModelId
            ?: runCatching { settings.getCurrentAssistant().chatModelId }.getOrNull()
        val mainFallback = validOrNull(pinnedMainAssistantModelId) ?: validOrNull(settings.chatModelId)
        return when (tier) {
            ModelTier.FAST -> validOrNull(settings.fastModelId) ?: mainFallback
            ModelTier.DEEP -> validOrNull(settings.deepModelId) ?: mainFallback
            ModelTier.BALANCED, ModelTier.CUSTOM -> mainFallback
        }
    }
}
