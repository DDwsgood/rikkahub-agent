package me.rerere.rikkahub.data.ai.config

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.effectiveInitialExposedTools
import me.rerere.rikkahub.data.ai.tools.isCodeModeTool
import me.rerere.rikkahub.data.datastore.AiLogLevel
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.ChatFontFamily
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ContextArchiveSettings
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.subagent.SubAgentDefaults
import me.rerere.rikkahub.subagent.SubAgentModelResolver
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.writeBooleanPreference
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import me.rerere.rikkahub.ui.pages.setting.doctor.DoctorChecks
import me.rerere.rikkahub.ui.pages.setting.doctor.Severity
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.RomUtils
import me.rerere.search.KimiSearchService
import me.rerere.search.SearchServiceOptions
import org.koin.java.KoinJavaComponent.getKoin
import kotlin.uuid.Uuid

internal val FORBIDDEN_TOOL_AUTH_KEYS: Set<String> = setOf(
    "yolo",
    "global_yolo",
    "always_allow",
    "alwaysallow",
    "tool_approval",
    "tool_approvals",
    "permission_mode",
    "permissionmode",
    "decision_model",
    "system_one",
    "systemone",
    "hardline",
    "approval_mode",
)

private val LOCAL_TOOL_OPTIONS_BY_NAME: Map<String, LocalToolOption> = mapOf(
    "time_info" to LocalToolOption.TimeInfo,
    "clipboard" to LocalToolOption.Clipboard,
    "tts" to LocalToolOption.Tts,
    "ask_user" to LocalToolOption.AskUser,
    "battery" to LocalToolOption.Battery,
    "wifi_info" to LocalToolOption.WifiInfo,
    "storage_info" to LocalToolOption.StorageInfo,
    "notification" to LocalToolOption.Notification,
    "share" to LocalToolOption.Share,
    "brightness" to LocalToolOption.Brightness,
    "volume" to LocalToolOption.Volume,
    "media_player" to LocalToolOption.MediaPlayer,
    "location" to LocalToolOption.Location,
    "contacts" to LocalToolOption.Contacts,
    "call_log" to LocalToolOption.CallLog,
    "sms_inbox" to LocalToolOption.SmsInbox,
    "camera_photo" to LocalToolOption.CameraPhoto,
    "mic_recorder" to LocalToolOption.MicRecorder,
    "speech_to_text" to LocalToolOption.SpeechToText,
    "cron_jobs" to LocalToolOption.CronJobs,
    "telegram_bot" to LocalToolOption.TelegramBot,
    "screen_automation" to LocalToolOption.ScreenAutomation,
    "app_launcher" to LocalToolOption.AppLauncher,
    "termux" to LocalToolOption.Termux,
    "notification_listener" to LocalToolOption.NotificationListener,
    "files" to LocalToolOption.Files,
    // Deliberately excludes `mcp_control` (`LocalToolOption.McpControl`) because it bundles
    // `mcp_set_tool_approval`, which mutates tool authorization policies.
    "external_automation" to LocalToolOption.ExternalAutomation,
    "reliability" to LocalToolOption.Reliability,
    "sub_agents" to LocalToolOption.SubAgents,
    "cost_guards" to LocalToolOption.CostGuards,
    "workflows" to LocalToolOption.Workflows,
    "skill_import" to LocalToolOption.SkillImport,
    "js_skills" to LocalToolOption.JsSkills,
    "system_intents" to LocalToolOption.SystemIntents,
    "browser" to LocalToolOption.Browser,
    "sms_send" to LocalToolOption.SmsSend,
    "nfc" to LocalToolOption.Nfc,
    "external_storage" to LocalToolOption.ExternalStorage,
    "keyboard_control" to LocalToolOption.KeyboardControl,
)

private val LOCAL_TOOL_NAMES_BY_OPTION: Map<LocalToolOption, String> =
    LOCAL_TOOL_OPTIONS_BY_NAME.entries.associate { (k, v) -> v to k }

private fun textJson(obj: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(obj.toString()))

private fun maskSecret(value: String): String = if (value.isBlank()) "" else "***set***"

/** `HH:mm` rendering of a local day cutoff expressed in minutes after midnight. */
internal fun formatDayCutoff(minutes: Int): String {
    val safe = minutes.coerceIn(ContextArchiveSettings.DAY_CUTOFF_MINUTES_RANGE)
    return String.format(java.util.Locale.US, "%02d:%02d", safe / 60, safe % 60)
}

/** Parses `HH:mm` (00:00..23:59); returns null for anything else so writes can ignore it. */
internal fun parseDayCutoffMinutes(raw: String): Int? {
    val parts = raw.trim().split(':')
    if (parts.size != 2) return null
    val hour = parts[0].toIntOrNull() ?: return null
    val minute = parts[1].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour * 60 + minute
}

internal fun buildContextArchiveJson(settings: ContextArchiveSettings): JsonObject = buildJsonObject {
    put("idle_enabled", settings.idleEnabled)
    put("idle_minutes", settings.idleMinutes)
    put("idle_min_tokens_k", settings.idleMinTokensK)
    put("idle_keep_turns", settings.idleKeepTurns)
    put("overnight_enabled", settings.overnightEnabled)
    put("day_cutoff", formatDayCutoff(settings.dayCutoffMinutes))
    put("log_days", settings.logDays)
    put("task_summary_days", settings.taskSummaryDays)
}

/**
 * Applies a partial snake_case `context_archive` patch. Every numeric field is range-normalized,
 * an unparsable `day_cutoff` is reported and skipped, and each accepted key is appended to
 * [changed] the same way the neighbouring compaction keys are.
 */
internal fun applyContextArchivePatch(
    current: ContextArchiveSettings,
    obj: JsonObject,
    changed: MutableList<String>,
    warnings: MutableList<String>,
): ContextArchiveSettings {
    var a = current
    obj["idle_enabled"]?.jsonPrimitive?.booleanOrNull?.let {
        a = a.copy(idleEnabled = it); changed.add("compaction.context_archive.idle_enabled=$it")
    }
    obj["idle_minutes"]?.jsonPrimitive?.intOrNull?.let {
        a = a.copy(idleMinutes = it).normalized(); changed.add("compaction.context_archive.idle_minutes=${a.idleMinutes}")
    }
    obj["idle_min_tokens_k"]?.jsonPrimitive?.intOrNull?.let {
        a = a.copy(idleMinTokensK = it).normalized(); changed.add("compaction.context_archive.idle_min_tokens_k=${a.idleMinTokensK}")
    }
    obj["idle_keep_turns"]?.jsonPrimitive?.intOrNull?.let {
        a = a.copy(idleKeepTurns = it).normalized(); changed.add("compaction.context_archive.idle_keep_turns=${a.idleKeepTurns}")
    }
    obj["overnight_enabled"]?.jsonPrimitive?.booleanOrNull?.let {
        a = a.copy(overnightEnabled = it); changed.add("compaction.context_archive.overnight_enabled=$it")
    }
    obj["day_cutoff"]?.jsonPrimitive?.contentOrNull?.let { raw ->
        val minutes = parseDayCutoffMinutes(raw)
        if (minutes != null) {
            a = a.copy(dayCutoffMinutes = minutes).normalized()
            changed.add("compaction.context_archive.day_cutoff=${formatDayCutoff(a.dayCutoffMinutes)}")
        } else {
            warnings.add("Invalid day_cutoff '$raw' (expected HH:mm)")
        }
    }
    obj["log_days"]?.jsonPrimitive?.intOrNull?.let {
        a = a.copy(logDays = it).normalized(); changed.add("compaction.context_archive.log_days=${a.logDays}")
    }
    obj["task_summary_days"]?.jsonPrimitive?.intOrNull?.let {
        a = a.copy(taskSummaryDays = it).normalized(); changed.add("compaction.context_archive.task_summary_days=${a.taskSummaryDays}")
    }
    return a
}

internal fun containsForbiddenAuthKey(obj: JsonObject): String? {
    for ((k, v) in obj) {
        val norm = k.lowercase().trim()
        if (norm in FORBIDDEN_TOOL_AUTH_KEYS) return k
        if (v is JsonObject) {
            containsForbiddenAuthKey(v)?.let { return "$k.$it" }
        }
    }
    return null
}

fun createAppConfigTools(
    context: Context,
    settingsStore: SettingsStore,
    skillManager: SkillManager,
): List<Tool> = listOf(
    appConfigGetTool(context, settingsStore),
    appConfigPatchTool(context, settingsStore),
    appAssistantListTool(settingsStore, skillManager),
    appAssistantUpsertTool(settingsStore, skillManager),
    appAssistantDeleteTool(settingsStore),
    appProviderListTool(settingsStore),
    appProviderUpdateTool(settingsStore),
    appSearchServiceManageTool(settingsStore),
    appQuickMessageManageTool(settingsStore),
    appDoctorRunTool(),
    appOpenSystemSettingTool(context),
)

fun appConfigGetTool(context: Context, settingsStore: SettingsStore): Tool = Tool(
    name = "app_config_get",
    description = "Read current RikkaHub app settings (with all secrets masked). Optional `section`: all, bot, appearance, display, models, network, compaction, search, speech, web_server, reliability, backup, initial_tools.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("section", buildJsonObject {
                    put("type", "string")
                    put("description", "Section to inspect (default 'all')")
                })
            }
        )
    },
    execute = { input ->
        val section = input.jsonObject["section"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim() ?: "all"
        val s = settingsStore.awaitLoadedSettings()
        val colorMode = context.readStringPreference("colorMode", ColorMode.SYSTEM.name)
        val amoledDark = context.readBooleanPreference("amoledDark", false)
        val modelLabels = s.providers.flatMap { it.models }.associate { it.id to "${it.displayName} (${it.modelId})" }

        fun include(name: String) = section == "all" || section == name

        val payload = buildJsonObject {
            if (include("bot")) {
                val mainBot = s.assistants.firstOrNull {
                    it.id == me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
                }
                val mainModelId = mainBot?.chatModelId ?: s.chatModelId
                put("bot", buildJsonObject {
                    put("bot_name", s.botName)
                    put("bot_soul_prompt", s.botSoulPrompt)
                    put("bot_mode_migrated", s.botModeMigrated)
                    put("enabled_capability_packs", buildJsonArray {
                        s.enabledCapabilityPacks.map { it.wire }.sorted().forEach { add(JsonPrimitive(it)) }
                    })
                    put("main_model_id", mainModelId.toString())
                    modelLabels[mainModelId]?.let { put("main_model_label", it) }
                    s.deepModelId?.let { id ->
                        put("deep_model_id", id.toString())
                        modelLabels[id]?.let { put("deep_model_label", it) }
                    }
                    put("fast_model_id", s.fastModelId.toString())
                    modelLabels[s.fastModelId]?.let { put("fast_model_label", it) }
                })
            }
            if (include("appearance")) {
                put("appearance", buildJsonObject {
                    put("color_mode", colorMode)
                    put("amoled_dark", amoledDark)
                    put("dynamic_color", s.dynamicColor)
                    put("theme_id", s.themeId)
                    put("available_preset_themes", buildJsonArray { PresetThemes.forEach { add(JsonPrimitive(it.id)) } })
                })
            }
            if (include("display")) {
                val d = s.displaySetting
                put("display", buildJsonObject {
                    put("user_nickname", d.userNickname)
                    put("use_app_icon_loading", d.useAppIconStyleLoadingIndicator)
                    put("show_user_avatar", d.showUserAvatar)
                    put("show_assistant_bubble", d.showAssistantBubble)
                    put("bubble_opacity", d.bubbleOpacity)
                    put("show_model_icon", d.showModelIcon)
                    put("show_model_name", d.showModelName)
                    put("show_date_time_in_message", d.showDateTimeInMessage)
                    put("show_token_usage", d.showTokenUsage)
                    put("show_thinking_content", d.showThinkingContent)
                    put("auto_close_thinking", d.autoCloseThinking)
                    put("show_message_jumper", d.showMessageJumper)
                    put("message_jumper_on_left", d.messageJumperOnLeft)
                    put("font_size_ratio", d.fontSizeRatio)
                    put("enable_haptics", d.enableMessageGenerationHapticEffect)
                    put("skip_crop_image", d.skipCropImage)
                    put("enable_generation_notification", d.enableNotificationOnMessageGeneration)
                    put("enable_live_update_notification", d.enableLiveUpdateNotification)
                    put("code_block_auto_wrap", d.codeBlockAutoWrap)
                    put("code_block_auto_collapse", d.codeBlockAutoCollapse)
                    put("show_line_numbers", d.showLineNumbers)
                    put("tts_only_read_quoted", d.ttsOnlyReadQuoted)
                    put("tts_only_read_outside_brackets", d.ttsOnlyReadOutsideBrackets)
                    put("auto_play_tts", d.autoPlayTTSAfterGeneration)
                    put("paste_long_text_as_file", d.pasteLongTextAsFile)
                    put("paste_long_text_threshold", d.pasteLongTextThreshold)
                    put("send_on_enter", d.sendOnEnter)
                    put("enable_auto_scroll", d.enableAutoScroll)
                    put("enable_latex_rendering", d.enableLatexRendering)
                    put("enable_blur_effect", d.enableBlurEffect)
                    put("chat_font_family", d.chatFontFamily.name)
                    put("enable_volume_key_scroll", d.enableVolumeKeyScroll)
                    put("volume_key_scroll_ratio", d.volumeKeyScrollRatio)
                })
            }
            if (include("models")) {
                put("models", buildJsonObject {
                    put("active_assistant_id", s.assistantId.toString())
                    put("chat_model_id", s.chatModelId.toString())
                    modelLabels[s.chatModelId]?.let { put("chat_model_label", it) }
                    put("fast_model_id", s.fastModelId.toString())
                    modelLabels[s.fastModelId]?.let { put("fast_model_label", it) }
                    s.deepModelId?.let { id ->
                        put("deep_model_id", id.toString())
                        modelLabels[id]?.let { put("deep_model_label", it) }
                    }
                    put("fast_model_reasoning_level", s.fastModelReasoningLevel.name)
                    put("deep_model_reasoning_level", s.deepModelReasoningLevel.name)
                    put("image_generation_model_id", s.imageGenerationModelId.toString())
                    put("translate_model_id", s.translateModeId.toString())
                    put("translate_thinking_budget", s.translateThinkingBudget)
                    put("ocr_model_id", s.ocrModelId.toString())
                    put("compress_model_id", s.compressModelId.toString())
                    put("enable_suggestion", s.enableSuggestion)
                })
            }
            if (include("compaction")) {
                put("compaction", buildJsonObject {
                    put("enable_auto_compaction", s.enableAutoCompaction)
                    put("threshold_mode", s.autoCompactionThresholdMode.name)
                    put("threshold_percent", s.autoCompactionThresholdPercent)
                    put("threshold_tokens_k", s.autoCompactionThresholdTokensK)
                    put("keep_recent_tool_calls", s.autoCompactionKeepRecentToolCalls)
                    s.contextCompactionTargetTokensK?.let { put("target_tokens_k", it) }
                    put("response_stream_max_retries", s.responseStreamMaxRetries)
                    put("context_archive", buildContextArchiveJson(s.contextArchive.normalized()))
                })
            }
            if (include("network")) {
                put("network", buildJsonObject {
                    put("user_agent", s.networkSetting.userAgent)
                    put("proxy_url", s.networkSetting.proxyUrl)
                    put("proxy_username", s.networkSetting.proxyUsername)
                    put("proxy_password", maskSecret(s.networkSetting.proxyPassword))
                    put("enable_auto_retry", s.networkSetting.enableAutoRetry)
                })
            }
            if (include("search")) {
                put("search", buildJsonObject {
                    put("selected_index", s.searchServiceSelected)
                    put("result_size", s.searchCommonOptions.resultSize)
                    put("enable_web_fetch_tools", s.enableWebFetchTools)
                    put("enable_provider_scrape", s.searchCommonOptions.enableProviderScrape)
                    put("services", buildJsonArray {
                        s.searchServices.forEachIndexed { idx, svc ->
                            add(buildJsonObject {
                                put("index", idx)
                                put("id", svc.id.toString())
                                put("name", svc.displayName)
                                put("selected", idx == s.searchServiceSelected)
                            })
                        }
                    })
                })
            }
            if (include("speech")) {
                put("speech", buildJsonObject {
                    put("selected_tts_provider_id", s.selectedTTSProviderId.toString())
                    put("default_tts_playback_speed", s.defaultTTSPlaybackSpeed)
                    s.selectedASRProviderId?.let { put("selected_asr_provider_id", it.toString()) }
                    put("tts_providers", buildJsonArray {
                        s.ttsProviders.forEach { p ->
                            add(buildJsonObject {
                                put("id", p.id.toString())
                                put("name", p.name)
                            })
                        }
                    })
                    put("asr_providers", buildJsonArray {
                        s.asrProviders.forEach { p ->
                            add(buildJsonObject {
                                put("id", p.id.toString())
                                put("name", p.name)
                            })
                        }
                    })
                })
            }
            if (include("web_server")) {
                put("web_server", buildJsonObject {
                    put("enabled", s.webServerEnabled)
                    put("port", s.webServerPort)
                    put("jwt_enabled", s.webServerJwtEnabled)
                    put("access_password", maskSecret(s.webServerAccessPassword))
                    put("localhost_only", s.webServerLocalhostOnly)
                })
            }
            if (include("reliability")) {
                put("reliability", buildJsonObject {
                    put("keepalive_enabled", s.keepaliveEnabled)
                    put("scheduled_job_wake_on_lock_screen", s.scheduledJobWakeOnLockScreen)
                    if (BuildConfig.DEBUG) {
                        put("ai_log_level", s.aiLogLevel.preferenceName)
                        put("developer_mode", s.developerMode)
                    }
                })
            }
            if (include("backup")) {
                put("backup", buildJsonObject {
                    put("reminder_enabled", s.backupReminderConfig.enabled)
                    put("reminder_interval_days", s.backupReminderConfig.intervalDays)
                    put("webdav", buildJsonObject {
                        put("url", s.webDavConfig.url)
                        put("username", s.webDavConfig.username)
                        put("password", maskSecret(s.webDavConfig.password))
                        put("path", s.webDavConfig.path)
                    })
                    put("s3", buildJsonObject {
                        put("endpoint", s.s3Config.endpoint)
                        put("bucket", s.s3Config.bucket)
                        put("region", s.s3Config.region)
                        put("access_key_id", maskSecret(s.s3Config.accessKeyId))
                        put("secret_access_key", maskSecret(s.s3Config.secretAccessKey))
                        put("path_style", s.s3Config.pathStyle)
                    })
                })
            }
            if (include("initial_tools")) {
                put("initial_tools", buildJsonArray {
                    effectiveInitialExposedTools(s.initialExposedTools).sorted().forEach { add(JsonPrimitive(it)) }
                })
            }
        }
        textJson(payload)
    },
)

fun appConfigPatchTool(context: Context, settingsStore: SettingsStore): Tool = Tool(
    name = "app_config_patch",
    description = """
        Batch-update RikkaHub global app settings in a single call. Supports nested objects `bot`, `appearance`, `display`, `network`, `compaction`, `models`, `search`, `speech`, `web_server`, `reliability`, `backup`, and `initial_tools` (or top-level flat keys).
        Tool authorizations (YOLO, Always Allow, SystemOne, Hardline, permission_mode) are strictly forbidden and rejected.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("bot", buildJsonObject {
                    put("type", "object")
                    put("description", "bot_name, bot_soul_prompt, enabled_capability_packs (workspace/browser_interact/phone_daily/screen_auto/privacy_external), main_model/fast_model/deep_model (UUID/modelId/displayName or null to clear deep_model)")
                })
                put("appearance", buildJsonObject {
                    put("type", "object")
                    put("description", "color_mode (SYSTEM/LIGHT/DARK), amoled_dark (bool), dynamic_color (bool), theme_id (string)")
                })
                put("display", buildJsonObject {
                    put("type", "object")
                    put("description", "DisplaySetting fields: user_nickname, show_user_avatar, show_assistant_bubble, bubble_opacity, show_model_icon, show_model_name, show_date_time_in_message, show_token_usage, show_thinking_content, auto_close_thinking, show_message_jumper, message_jumper_on_left, font_size_ratio, enable_haptics, skip_crop_image, enable_generation_notification, enable_live_update_notification, code_block_auto_wrap, code_block_auto_collapse, show_line_numbers, tts_only_read_quoted, tts_only_read_outside_brackets, auto_play_tts, paste_long_text_as_file, paste_long_text_threshold, send_on_enter, enable_auto_scroll, enable_latex_rendering, enable_blur_effect, chat_font_family (DEFAULT/SERIF/MONOSPACE), enable_volume_key_scroll, volume_key_scroll_ratio")
                })
                put("models", buildJsonObject {
                    put("type", "object")
                    put("description", "chat_model, fast_model, deep_model (UUID/modelId/displayName; deep_model may be null), fast_model_reasoning_level, image_generation_model, translate_model, ocr_model, compress_model, active_assistant (UUID/name), enable_suggestion, title_prompt, translate_prompt, translate_thinking_budget, suggestion_prompt, ocr_prompt, compress_prompt")
                })
                put("compaction", buildJsonObject {
                    put("type", "object")
                    put("description", "enable_auto_compaction, threshold_mode (PERCENT/TOKENS), threshold_percent (10..95), threshold_tokens_k, keep_recent_tool_calls, target_tokens_k (int or null), response_stream_max_retries (0..10), context_archive ({idle_enabled, idle_minutes (10..1440), idle_min_tokens_k (0..1000), idle_keep_turns (0..20), overnight_enabled, day_cutoff \"HH:mm\", log_days (1..30), task_summary_days (1..90)})")
                })
                put("network", buildJsonObject {
                    put("type", "object")
                    put("description", "user_agent, proxy_url, proxy_username, proxy_password, enable_auto_retry")
                })
                put("search", buildJsonObject {
                    put("type", "object")
                    put("description", "selected_index (int or service name), result_size (1..30), enable_web_fetch_tools (bool), enable_provider_scrape (bool)")
                })
                put("speech", buildJsonObject {
                    put("type", "object")
                    put("description", "selected_tts_provider_id, default_tts_playback_speed (0.25..4.0), selected_asr_provider_id")
                })
                put("web_server", buildJsonObject {
                    put("type", "object")
                    put("description", "enabled, port (1024..65535), jwt_enabled, access_password, localhost_only")
                })
                put("reliability", buildJsonObject {
                    put("type", "object")
                    val debugOptions = if (BuildConfig.DEBUG) ", ai_log_level (off/info/debug), developer_mode" else ""
                    put("description", "keepalive_enabled, scheduled_job_wake_on_lock_screen$debugOptions")
                })
                put("backup", buildJsonObject {
                    put("type", "object")
                    put("description", "reminder_enabled, reminder_interval_days, webdav ({url,username,password,path}), s3 ({endpoint,bucket,region,access_key_id,secret_access_key,path_style})")
                })
                put("initial_tools", buildJsonObject {
                    put("type", "array")
                    put("description", "Optional list of Code Mode tool names exposed upfront (pass empty array or reset_initial_tools=true to restore defaults)")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("reset_initial_tools", buildJsonObject {
                    put("type", "boolean")
                    put("description", "If true, resets initial_exposed_tools to built-in defaults")
                })
            }
        )
    },
    needsApproval = { true },
    execute = { input ->
        val root = input.jsonObject
        containsForbiddenAuthKey(root)?.let { forbidden ->
            return@Tool textJson(buildJsonObject {
                put("error", "tool_authorization_forbidden")
                put("detail", "Modifying '$forbidden' is forbidden: tool authorization / approval settings must be changed manually by the user.")
            })
        }

        val changed = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        // Apply SharedPreferences-backed appearance toggles immediately
        val appearance = root["appearance"] as? JsonObject ?: root
        appearance["color_mode"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let { modeStr ->
            val parsed = runCatching { ColorMode.valueOf(modeStr) }.getOrNull()
            if (parsed != null) {
                context.writeStringPreference("colorMode", parsed.name)
                changed.add("appearance.color_mode=${parsed.name}")
            } else {
                warnings.add("Invalid color_mode '$modeStr' (expected SYSTEM/LIGHT/DARK)")
            }
        }
        appearance["amoled_dark"]?.jsonPrimitive?.booleanOrNull?.let { enabled ->
            context.writeBooleanPreference("amoledDark", enabled)
            changed.add("appearance.amoled_dark=$enabled")
        }

        settingsStore.update { current ->
            var s = current

            // Bot profile / capability packs (supports nested `bot` or flat keys)
            val botObj = root["bot"] as? JsonObject ?: root
            run {
                botObj["bot_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    s = s.copy(botName = it.take(80)); changed.add("bot.bot_name=$it")
                }
                botObj["bot_soul_prompt"]?.jsonPrimitive?.contentOrNull?.let {
                    s = s.copy(botSoulPrompt = it); changed.add("bot.bot_soul_prompt")
                }
                val packsRaw = botObj["enabled_capability_packs"]
                if (packsRaw != null) {
                    val arr = packsRaw as? JsonArray
                    if (arr == null) {
                        warnings.add("bot.enabled_capability_packs must be an array")
                    } else {
                        val packs = linkedSetOf<me.rerere.rikkahub.data.bot.CapabilityPack>()
                        val unknown = mutableListOf<String>()
                        arr.forEach { el ->
                            val raw = el.jsonPrimitive.contentOrNull?.trim().orEmpty()
                            if (raw.isEmpty()) return@forEach
                            val parsedPack = me.rerere.rikkahub.data.bot.CapabilityPack.fromWire(raw)
                            if (parsedPack != null) packs += parsedPack else unknown += raw
                        }
                        if (unknown.isNotEmpty()) {
                            warnings.add("Unknown capability packs ignored: ${unknown.joinToString(", ")}")
                        }
                        s = s.copy(enabledCapabilityPacks = packs)
                        changed.add("bot.enabled_capability_packs=${packs.map { it.wire }.sorted()}")
                    }
                }
            }

            // Appearance in Settings
            appearance["dynamic_color"]?.jsonPrimitive?.booleanOrNull?.let {
                s = s.copy(dynamicColor = it); changed.add("appearance.dynamic_color=$it")
            }
            appearance["theme_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { tid ->
                s = s.copy(themeId = tid); changed.add("appearance.theme_id=$tid")
            }

            // DisplaySetting (supports nested `display` or top-level flat keys)
            val dispObj = root["display"] as? JsonObject ?: root
            run {
                var d = s.displaySetting
                dispObj["user_nickname"]?.jsonPrimitive?.contentOrNull?.let { d = d.copy(userNickname = it); changed.add("display.user_nickname") }
                dispObj["use_app_icon_loading"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(useAppIconStyleLoadingIndicator = it); changed.add("display.use_app_icon_loading=$it") }
                dispObj["show_user_avatar"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showUserAvatar = it); changed.add("display.show_user_avatar=$it") }
                dispObj["show_assistant_bubble"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showAssistantBubble = it); changed.add("display.show_assistant_bubble=$it") }
                dispObj["bubble_opacity"]?.jsonPrimitive?.floatOrNull?.let { d = d.copy(bubbleOpacity = it.coerceIn(0.1f, 1.0f)); changed.add("display.bubble_opacity=${d.bubbleOpacity}") }
                dispObj["show_model_icon"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showModelIcon = it); changed.add("display.show_model_icon=$it") }
                dispObj["show_model_name"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showModelName = it); changed.add("display.show_model_name=$it") }
                dispObj["show_date_time_in_message"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showDateTimeInMessage = it); changed.add("display.show_date_time_in_message=$it") }
                dispObj["show_token_usage"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showTokenUsage = it); changed.add("display.show_token_usage=$it") }
                dispObj["show_thinking_content"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showThinkingContent = it); changed.add("display.show_thinking_content=$it") }
                dispObj["auto_close_thinking"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(autoCloseThinking = it); changed.add("display.auto_close_thinking=$it") }
                dispObj["show_message_jumper"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showMessageJumper = it); changed.add("display.show_message_jumper=$it") }
                dispObj["message_jumper_on_left"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(messageJumperOnLeft = it); changed.add("display.message_jumper_on_left=$it") }
                dispObj["font_size_ratio"]?.jsonPrimitive?.floatOrNull?.let { d = d.copy(fontSizeRatio = it.coerceIn(0.75f, 1.6f)); changed.add("display.font_size_ratio=${d.fontSizeRatio}") }
                dispObj["enable_haptics"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(enableMessageGenerationHapticEffect = it); changed.add("display.enable_haptics=$it") }
                dispObj["skip_crop_image"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(skipCropImage = it); changed.add("display.skip_crop_image=$it") }
                dispObj["enable_generation_notification"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(enableNotificationOnMessageGeneration = it); changed.add("display.enable_generation_notification=$it") }
                dispObj["enable_live_update_notification"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(enableLiveUpdateNotification = it); changed.add("display.enable_live_update_notification=$it") }
                dispObj["code_block_auto_wrap"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(codeBlockAutoWrap = it); changed.add("display.code_block_auto_wrap=$it") }
                dispObj["code_block_auto_collapse"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(codeBlockAutoCollapse = it); changed.add("display.code_block_auto_collapse=$it") }
                dispObj["show_line_numbers"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(showLineNumbers = it); changed.add("display.show_line_numbers=$it") }
                dispObj["tts_only_read_quoted"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(ttsOnlyReadQuoted = it); changed.add("display.tts_only_read_quoted=$it") }
                dispObj["tts_only_read_outside_brackets"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(ttsOnlyReadOutsideBrackets = it); changed.add("display.tts_only_read_outside_brackets=$it") }
                dispObj["auto_play_tts"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(autoPlayTTSAfterGeneration = it); changed.add("display.auto_play_tts=$it") }
                dispObj["paste_long_text_as_file"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(pasteLongTextAsFile = it); changed.add("display.paste_long_text_as_file=$it") }
                dispObj["paste_long_text_threshold"]?.jsonPrimitive?.intOrNull?.let { d = d.copy(pasteLongTextThreshold = it.coerceIn(100, 50_000)); changed.add("display.paste_long_text_threshold=${d.pasteLongTextThreshold}") }
                dispObj["send_on_enter"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(sendOnEnter = it); changed.add("display.send_on_enter=$it") }
                dispObj["enable_auto_scroll"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(enableAutoScroll = it); changed.add("display.enable_auto_scroll=$it") }
                dispObj["enable_latex_rendering"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(enableLatexRendering = it); changed.add("display.enable_latex_rendering=$it") }
                dispObj["enable_blur_effect"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(enableBlurEffect = it); changed.add("display.enable_blur_effect=$it") }
                dispObj["chat_font_family"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let { f ->
                    runCatching { ChatFontFamily.valueOf(f) }.getOrNull()?.let {
                        d = d.copy(chatFontFamily = it); changed.add("display.chat_font_family=${it.name}")
                    }
                }
                dispObj["enable_volume_key_scroll"]?.jsonPrimitive?.booleanOrNull?.let { d = d.copy(enableVolumeKeyScroll = it); changed.add("display.enable_volume_key_scroll=$it") }
                dispObj["volume_key_scroll_ratio"]?.jsonPrimitive?.floatOrNull?.let { d = d.copy(volumeKeyScrollRatio = it.coerceIn(0.2f, 2.0f)); changed.add("display.volume_key_scroll_ratio=${d.volumeKeyScrollRatio}") }
                s = s.copy(displaySetting = d)
            }

            // Models & default prompts (supports nested `models` or top-level flat keys)
            val modelsObj = root["models"] as? JsonObject ?: root
            run {
                fun resolveModel(key: String): Uuid? {
                    val raw = modelsObj[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    return when (val res = SubAgentModelResolver.resolve(raw, s.providers)) {
                        is SubAgentModelResolver.Result.Resolved -> res.modelId
                        else -> {
                            warnings.add("Could not resolve $key='$raw'")
                            null
                        }
                    }
                }
                fun resolveModelFrom(obj: JsonObject, key: String): Uuid? {
                    val raw = obj[key]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                    return when (val res = SubAgentModelResolver.resolve(raw, s.providers)) {
                        is SubAgentModelResolver.Result.Resolved -> res.modelId
                        else -> {
                            warnings.add("Could not resolve $key='$raw'")
                            null
                        }
                    }
                }
                resolveModel("chat_model")?.let { resolved ->
                    s = s.copy(
                        chatModelId = resolved,
                        assistants = if (s.botModeMigrated) s.assistants.map { a ->
                            if (a.id == me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID) {
                                a.copy(chatModelId = resolved)
                            } else a
                        } else s.assistants,
                    )
                    changed.add("models.chat_model=$resolved")
                }
                resolveModel("fast_model")?.let { s = s.copy(fastModelId = it); changed.add("models.fast_model=$it") }
                if (modelsObj.containsKey("deep_model")) {
                    val deepVal = modelsObj["deep_model"]
                    if (deepVal is JsonNull || deepVal?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
                        s = s.copy(deepModelId = null)
                        changed.add("models.deep_model=null")
                    } else {
                        resolveModel("deep_model")?.let {
                            s = s.copy(deepModelId = it); changed.add("models.deep_model=$it")
                        }
                    }
                }
                // Bot-profile nested aliases for main/fast/deep models.
                val botObjModels = root["bot"] as? JsonObject
                botObjModels?.let { bo ->
                    resolveModelFrom(bo, "main_model")?.let { resolved ->
                        s = s.copy(
                            chatModelId = resolved,
                            assistants = s.assistants.map { a ->
                                if (a.id == me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID) {
                                    a.copy(chatModelId = resolved)
                                } else a
                            },
                        )
                        changed.add("bot.main_model=$resolved")
                    }
                    resolveModelFrom(bo, "fast_model")?.let {
                        s = s.copy(fastModelId = it); changed.add("bot.fast_model=$it")
                    }
                    if (bo.containsKey("deep_model")) {
                        val deepVal = bo["deep_model"]
                        if (deepVal is JsonNull || deepVal?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
                            s = s.copy(deepModelId = null); changed.add("bot.deep_model=null")
                        } else {
                            resolveModelFrom(bo, "deep_model")?.let {
                                s = s.copy(deepModelId = it); changed.add("bot.deep_model=$it")
                            }
                        }
                    }
                }
                resolveModel("image_generation_model")?.let { s = s.copy(imageGenerationModelId = it); changed.add("models.image_generation_model=$it") }
                resolveModel("translate_model")?.let { s = s.copy(translateModeId = it); changed.add("models.translate_model=$it") }
                resolveModel("ocr_model")?.let { s = s.copy(ocrModelId = it); changed.add("models.ocr_model=$it") }
                resolveModel("compress_model")?.let { s = s.copy(compressModelId = it); changed.add("models.compress_model=$it") }
                modelsObj["fast_model_reasoning_level"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let { lv ->
                    runCatching { ReasoningLevel.valueOf(lv) }.getOrNull()?.let {
                        s = s.copy(fastModelReasoningLevel = it); changed.add("models.fast_model_reasoning_level=${it.name}")
                    }
                }
                modelsObj["deep_model_reasoning_level"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let { lv ->
                    runCatching { ReasoningLevel.valueOf(lv) }.getOrNull()?.let {
                        s = s.copy(deepModelReasoningLevel = it); changed.add("models.deep_model_reasoning_level=${it.name}")
                    }
                }
                modelsObj["active_assistant"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    val asstUuid = runCatching { Uuid.parse(raw) }.getOrNull()
                    val found = s.assistants.firstOrNull { (asstUuid != null && it.id == asstUuid) || it.name.equals(raw, ignoreCase = true) }
                    if (found != null) {
                        s = s.copy(assistantId = found.id); changed.add("models.active_assistant=${found.name}")
                    } else warnings.add("Assistant '$raw' not found")
                }
                modelsObj["enable_suggestion"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(enableSuggestion = it); changed.add("models.enable_suggestion=$it") }
                modelsObj["title_prompt"]?.jsonPrimitive?.contentOrNull?.let { s = s.copy(titlePrompt = it); changed.add("models.title_prompt") }
                modelsObj["translate_prompt"]?.jsonPrimitive?.contentOrNull?.let { s = s.copy(translatePrompt = it); changed.add("models.translate_prompt") }
                modelsObj["translate_thinking_budget"]?.jsonPrimitive?.intOrNull?.let { s = s.copy(translateThinkingBudget = it.coerceIn(0, 65536)); changed.add("models.translate_thinking_budget=$it") }
                modelsObj["suggestion_prompt"]?.jsonPrimitive?.contentOrNull?.let { s = s.copy(suggestionPrompt = it); changed.add("models.suggestion_prompt") }
                modelsObj["ocr_prompt"]?.jsonPrimitive?.contentOrNull?.let { s = s.copy(ocrPrompt = it); changed.add("models.ocr_prompt") }
                modelsObj["compress_prompt"]?.jsonPrimitive?.contentOrNull?.let { s = s.copy(compressPrompt = it); changed.add("models.compress_prompt") }
            }

            // Compaction (supports nested `compaction` or top-level flat keys)
            val compObj = root["compaction"] as? JsonObject ?: root
            run {
                compObj["enable_auto_compaction"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(enableAutoCompaction = it); changed.add("compaction.enable_auto_compaction=$it") }
                compObj["threshold_mode"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let { m ->
                    runCatching { AutoCompactionThresholdMode.valueOf(m) }.getOrNull()?.let {
                        s = s.copy(autoCompactionThresholdMode = it); changed.add("compaction.threshold_mode=${it.name}")
                    }
                }
                compObj["threshold_percent"]?.jsonPrimitive?.intOrNull?.let { s = s.copy(autoCompactionThresholdPercent = it.coerceIn(10, 95)); changed.add("compaction.threshold_percent=${s.autoCompactionThresholdPercent}") }
                compObj["threshold_tokens_k"]?.jsonPrimitive?.intOrNull?.let { s = s.copy(autoCompactionThresholdTokensK = it.coerceIn(1, 2000)); changed.add("compaction.threshold_tokens_k=${s.autoCompactionThresholdTokensK}") }
                compObj["keep_recent_tool_calls"]?.jsonPrimitive?.intOrNull?.let { s = s.copy(autoCompactionKeepRecentToolCalls = it.coerceIn(0, 50)); changed.add("compaction.keep_recent_tool_calls=${s.autoCompactionKeepRecentToolCalls}") }
                if (compObj.containsKey("target_tokens_k")) {
                    val v = compObj["target_tokens_k"]
                    s = s.copy(contextCompactionTargetTokensK = if (v is JsonNull) null else v?.jsonPrimitive?.intOrNull?.coerceIn(1, 200))
                    changed.add("compaction.target_tokens_k=${s.contextCompactionTargetTokensK}")
                }
                compObj["response_stream_max_retries"]?.jsonPrimitive?.intOrNull?.let { s = s.copy(responseStreamMaxRetries = it.coerceIn(0, 10)); changed.add("compaction.response_stream_max_retries=${s.responseStreamMaxRetries}") }
                // Context housekeeping lives in its own Settings block; nested or flat snake_case keys.
                val archiveObj = compObj["context_archive"] as? JsonObject ?: compObj
                val patchedArchive = applyContextArchivePatch(s.contextArchive, archiveObj, changed, warnings)
                if (patchedArchive != s.contextArchive) s = s.copy(contextArchive = patchedArchive)
            }

            // Network (supports nested `network` or top-level flat keys)
            val netObj = root["network"] as? JsonObject ?: root
            run {
                var n = s.networkSetting
                netObj["user_agent"]?.jsonPrimitive?.contentOrNull?.let { n = n.copy(userAgent = it); changed.add("network.user_agent") }
                netObj["proxy_url"]?.jsonPrimitive?.contentOrNull?.let { n = n.copy(proxyUrl = it.trim()); changed.add("network.proxy_url=${n.proxyUrl}") }
                netObj["proxy_username"]?.jsonPrimitive?.contentOrNull?.let { n = n.copy(proxyUsername = it); changed.add("network.proxy_username") }
                netObj["proxy_password"]?.jsonPrimitive?.contentOrNull?.let { n = n.copy(proxyPassword = it); changed.add("network.proxy_password=***") }
                netObj["enable_auto_retry"]?.jsonPrimitive?.booleanOrNull?.let { n = n.copy(enableAutoRetry = it); changed.add("network.enable_auto_retry=$it") }
                s = s.copy(networkSetting = n)
            }

            // Search (supports nested `search` or top-level flat keys)
            val searchObj = root["search"] as? JsonObject ?: root
            run {
                searchObj["selected_index"]?.jsonPrimitive?.let { prim ->
                    val byInt = prim.intOrNull
                    val resolvedIdx = if (byInt != null && byInt in s.searchServices.indices) {
                        byInt
                    } else {
                        val name = prim.contentOrNull
                        s.searchServices.indexOfFirst { it.displayName.equals(name, ignoreCase = true) }
                    }
                    if (resolvedIdx in s.searchServices.indices) {
                        s = s.copy(searchServiceSelected = resolvedIdx)
                        changed.add("search.selected_index=$resolvedIdx")
                    }
                }
                searchObj["result_size"]?.jsonPrimitive?.intOrNull?.let { sz ->
                    s = s.copy(searchCommonOptions = s.searchCommonOptions.copy(resultSize = sz.coerceIn(1, 30)))
                    changed.add("search.result_size=${s.searchCommonOptions.resultSize}")
                }
                searchObj["enable_provider_scrape"]?.jsonPrimitive?.booleanOrNull?.let {
                    s = s.copy(searchCommonOptions = s.searchCommonOptions.copy(enableProviderScrape = it))
                    changed.add("search.enable_provider_scrape=$it")
                }
                searchObj["enable_web_fetch_tools"]?.jsonPrimitive?.booleanOrNull?.let {
                    s = s.copy(enableWebFetchTools = it); changed.add("search.enable_web_fetch_tools=$it")
                }
            }

            // Speech (supports nested `speech` or top-level flat keys)
            val speechObj = root["speech"] as? JsonObject ?: root
            run {
                speechObj["selected_tts_provider_id"]?.jsonPrimitive?.contentOrNull?.let { raw ->
                    val uid = runCatching { Uuid.parse(raw) }.getOrNull()
                    val found = s.ttsProviders.firstOrNull { (uid != null && it.id == uid) || it.name.equals(raw, ignoreCase = true) }
                    if (found != null) { s = s.copy(selectedTTSProviderId = found.id); changed.add("speech.tts=${found.name}") }
                }
                speechObj["default_tts_playback_speed"]?.jsonPrimitive?.floatOrNull?.let {
                    s = s.copy(defaultTTSPlaybackSpeed = it.coerceIn(0.25f, 4.0f)); changed.add("speech.tts_speed=${s.defaultTTSPlaybackSpeed}")
                }
                if (speechObj.containsKey("selected_asr_provider_id")) {
                    val raw = speechObj["selected_asr_provider_id"]?.jsonPrimitive?.contentOrNull
                    if (raw.isNullOrBlank()) {
                        s = s.copy(selectedASRProviderId = null); changed.add("speech.asr=none")
                    } else {
                        val uid = runCatching { Uuid.parse(raw) }.getOrNull()
                        val found = s.asrProviders.firstOrNull { (uid != null && it.id == uid) || it.name.equals(raw, ignoreCase = true) }
                        if (found != null) { s = s.copy(selectedASRProviderId = found.id); changed.add("speech.asr=${found.name}") }
                    }
                }
            }

            // Web server
            val webObj = root["web_server"] as? JsonObject
            if (webObj != null) {
                webObj["enabled"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(webServerEnabled = it); changed.add("web_server.enabled=$it") }
                webObj["port"]?.jsonPrimitive?.intOrNull?.let { s = s.copy(webServerPort = it.coerceIn(1024, 65535)); changed.add("web_server.port=${s.webServerPort}") }
                webObj["jwt_enabled"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(webServerJwtEnabled = it); changed.add("web_server.jwt_enabled=$it") }
                webObj["access_password"]?.jsonPrimitive?.contentOrNull?.let { s = s.copy(webServerAccessPassword = it); changed.add("web_server.access_password=***") }
                webObj["localhost_only"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(webServerLocalhostOnly = it); changed.add("web_server.localhost_only=$it") }
            }

            // Reliability & Misc (supports nested `reliability` or top-level flat keys)
            val relObj = root["reliability"] as? JsonObject ?: root
            run {
                relObj["keepalive_enabled"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(keepaliveEnabled = it); changed.add("reliability.keepalive_enabled=$it") }
                relObj["scheduled_job_wake_on_lock_screen"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(scheduledJobWakeOnLockScreen = it); changed.add("reliability.scheduled_job_wake_on_lock_screen=$it") }
                if (BuildConfig.DEBUG) {
                    relObj["ai_log_level"]?.jsonPrimitive?.contentOrNull?.let { lv ->
                        val parsed = AiLogLevel.fromPreference(lv.lowercase())
                        s = s.copy(aiLogLevel = parsed); changed.add("reliability.ai_log_level=${parsed.preferenceName}")
                    }
                    relObj["developer_mode"]?.jsonPrimitive?.booleanOrNull?.let { s = s.copy(developerMode = it); changed.add("reliability.developer_mode=$it") }
                } else if ("ai_log_level" in relObj || "developer_mode" in relObj) {
                    warnings.add("Developer settings are disabled in release builds")
                }
            }

            // Backup
            val bkObj = root["backup"] as? JsonObject
            if (bkObj != null) {
                var rem = s.backupReminderConfig
                bkObj["reminder_enabled"]?.jsonPrimitive?.booleanOrNull?.let { rem = rem.copy(enabled = it); changed.add("backup.reminder_enabled=$it") }
                bkObj["reminder_interval_days"]?.jsonPrimitive?.intOrNull?.let { rem = rem.copy(intervalDays = it.coerceIn(1, 365)); changed.add("backup.reminder_interval_days=${rem.intervalDays}") }
                s = s.copy(backupReminderConfig = rem)

                (bkObj["webdav"] as? JsonObject)?.let { wd ->
                    var cfg = s.webDavConfig
                    wd["url"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(url = it.trim()); changed.add("backup.webdav.url") }
                    wd["username"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(username = it); changed.add("backup.webdav.username") }
                    wd["password"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(password = it); changed.add("backup.webdav.password=***") }
                    wd["path"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(path = it.trim()); changed.add("backup.webdav.path") }
                    s = s.copy(webDavConfig = cfg)
                }
                (bkObj["s3"] as? JsonObject)?.let { s3 ->
                    var cfg = s.s3Config
                    s3["endpoint"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(endpoint = it.trim()); changed.add("backup.s3.endpoint") }
                    s3["bucket"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(bucket = it.trim()); changed.add("backup.s3.bucket") }
                    s3["region"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(region = it.trim()); changed.add("backup.s3.region") }
                    s3["access_key_id"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(accessKeyId = it.trim()); changed.add("backup.s3.access_key_id=***") }
                    s3["secret_access_key"]?.jsonPrimitive?.contentOrNull?.let { cfg = cfg.copy(secretAccessKey = it.trim()); changed.add("backup.s3.secret_access_key=***") }
                    s3["path_style"]?.jsonPrimitive?.booleanOrNull?.let { cfg = cfg.copy(pathStyle = it); changed.add("backup.s3.path_style=$it") }
                    s = s.copy(s3Config = cfg)
                }
            }

            // Initial exposed tools
            if (root["reset_initial_tools"]?.jsonPrimitive?.booleanOrNull == true) {
                s = s.copy(initialExposedTools = null)
                changed.add("initial_tools=default")
            } else (root["initial_tools"] as? JsonArray)?.let { arr ->
                if (arr.isEmpty()) {
                    s = s.copy(initialExposedTools = null)
                    changed.add("initial_tools=default")
                } else {
                    val filtered = arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                        .filter { it.isNotEmpty() && isCodeModeTool(it) }
                        .toSet()
                    s = s.copy(initialExposedTools = filtered)
                    changed.add("initial_tools=[${filtered.size} tools]")
                }
            }

            s
        }

        textJson(buildJsonObject {
            put("success", true)
            put("changed_count", changed.size)
            put("changed", buildJsonArray { changed.forEach { add(JsonPrimitive(it)) } })
            if (warnings.isNotEmpty()) {
                put("warnings", buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })
            }
        })
    },
)

fun appAssistantListTool(settingsStore: SettingsStore, skillManager: SkillManager): Tool = Tool(
    name = "app_assistant_list",
    description = "List all assistants, their models, enabled local tools, skills, MCP servers, memory/search/sub-agent settings, plus available local tool and skill names.",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val s = settingsStore.awaitLoadedSettings()
        val allSkills = runCatching { skillManager.listSkills().map { it.name } }.getOrDefault(emptyList())
        val modelLabels = s.providers.flatMap { it.models }.associate { it.id to "${it.displayName} (${it.modelId})" }
        textJson(buildJsonObject {
            put("active_assistant_id", s.assistantId.toString())
            put("available_local_tools", buildJsonArray { LOCAL_TOOL_OPTIONS_BY_NAME.keys.sorted().forEach { add(JsonPrimitive(it)) } })
            put("available_skills", buildJsonArray { allSkills.sorted().forEach { add(JsonPrimitive(it)) } })
            put("assistants", buildJsonArray {
                s.assistants.forEach { a ->
                    add(buildJsonObject {
                        put("id", a.id.toString())
                        put("name", a.name)
                        put("is_active", a.id == s.assistantId)
                        a.chatModelId?.let { mid ->
                            put("chat_model_id", mid.toString())
                            modelLabels[mid]?.let { put("chat_model_label", it) }
                        }
                        put("system_prompt", a.systemPrompt.take(400))
                        put("reasoning_level", a.reasoningLevel.name)
                        a.temperature?.let { put("temperature", it) }
                        a.topP?.let { put("top_p", it) }
                        a.maxTokens?.let { put("max_tokens", it) }
                        put("context_message_limit", a.contextMessageLimit)
                        put("stream_output", a.streamOutput)
                        put("enable_memory", a.enableMemory)
                        put("use_global_memory", a.useGlobalMemory)
                        put("enable_recent_chats_reference", a.enableRecentChatsReference)
                        put("enable_web_search", a.enableWebSearch)
                        put("max_concurrent_sub_agents", a.maxConcurrentSubAgents)
                        put("use_gradient_background", a.useGradientBackground)
                        put("enable_time_reminder", a.enableTimeReminder)
                        put("time_reminder_interval_minutes", a.timeReminderIntervalMinutes)
                        put("local_tools", buildJsonArray {
                            a.localTools.mapNotNull { LOCAL_TOOL_NAMES_BY_OPTION[it] }.sorted().forEach { add(JsonPrimitive(it)) }
                        })
                        put("enabled_skills", buildJsonArray { a.enabledSkills.sorted().forEach { add(JsonPrimitive(it)) } })
                        put("mcp_servers", buildJsonArray { a.mcpServers.forEach { add(JsonPrimitive(it.toString())) } })
                        a.workspaceId?.let { put("workspace_id", it.toString()) }
                    })
                }
            })
        })
    },
)

fun appAssistantUpsertTool(settingsStore: SettingsStore, skillManager: SkillManager): Tool = Tool(
    name = "app_assistant_upsert",
    description = "Create a new Assistant or update an existing one (match by `id` or `target_name`). Supports editing name, model, system_prompt, temperature, top_p, max_tokens, reasoning_level, memory, web_search, local_tools (set/add/remove), enabled_skills (set/add/remove), mcp_servers, max_concurrent_sub_agents, time reminder, gradient background, and token budgets.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type", "string"); put("description", "Existing assistant UUID to update (omit to create new or match target_name)") })
                put("target_name", buildJsonObject { put("type", "string"); put("description", "Existing assistant name to update (case-insensitive)") })
                put("name", buildJsonObject { put("type", "string"); put("description", "Display name of the assistant") })
                put("chat_model", buildJsonObject { put("type", "string"); put("description", "Model UUID/modelId/displayName, or empty string to inherit global default") })
                put("system_prompt", buildJsonObject { put("type", "string") })
                put("temperature", buildJsonObject { put("type", "number") })
                put("top_p", buildJsonObject { put("type", "number") })
                put("max_tokens", buildJsonObject { put("type", "integer") })
                put("context_message_limit", buildJsonObject { put("type", "integer") })
                put("stream_output", buildJsonObject { put("type", "boolean") })
                put("reasoning_level", buildJsonObject { put("type", "string"); put("description", "AUTO/OFF/LOW/MEDIUM/HIGH/XHIGH/MAX") })
                put("enable_memory", buildJsonObject { put("type", "boolean") })
                put("use_global_memory", buildJsonObject { put("type", "boolean") })
                put("enable_recent_chats_reference", buildJsonObject { put("type", "boolean") })
                put("enable_web_search", buildJsonObject { put("type", "boolean") })
                put("use_gradient_background", buildJsonObject { put("type", "boolean") })
                put("enable_time_reminder", buildJsonObject { put("type", "boolean") })
                put("time_reminder_interval_minutes", buildJsonObject { put("type", "integer") })
                put("max_concurrent_sub_agents", buildJsonObject { put("type", "integer"); put("description", "1..12") })
                put("sub_agent_system_prompt", buildJsonObject { put("type", "string") })
                put("token_budget_soft_cap", buildJsonObject { put("type", "integer") })
                put("token_budget_hard_cap", buildJsonObject { put("type", "integer") })
                put("local_tools", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }); put("description", "Replace full local tool set") })
                put("add_local_tools", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }); put("description", "Add local tool options by name (e.g. files, browser, sub_agents)") })
                put("remove_local_tools", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }) })
                put("enabled_skills", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }) })
                put("add_skills", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }) })
                put("remove_skills", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }) })
                put("mcp_servers", buildJsonObject { put("type", "array"); put("items", buildJsonObject { put("type", "string") }); put("description", "Replace bound MCP server UUIDs or names") })
                put("workspace_id", buildJsonObject { put("type", "string"); put("description", "Bind workspace UUID, or empty string to clear") })
                put("set_active", buildJsonObject { put("type", "boolean"); put("description", "If true, switch active assistant to this one") })
            }
        )
    },
    needsApproval = { true },
    execute = { input ->
        val obj = input.jsonObject
        val idArg = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val parsedId = idArg?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        val targetName = obj["target_name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val availableSkillNames = runCatching { skillManager.listSkills().map { it.name }.toSet() }.getOrDefault(emptySet())

        var resultId: Uuid? = null
        var resultName = ""
        var action = "created"
        val unknownTools = mutableListOf<String>()
        val forbiddenTools = mutableListOf<String>()

        settingsStore.update { s ->
            val existing = s.assistants.firstOrNull { a ->
                (parsedId != null && a.id == parsedId) ||
                    (targetName != null && a.name.equals(targetName, ignoreCase = true))
            }
            action = if (existing != null) "updated" else "created"
            var a = existing ?: Assistant(
                id = parsedId ?: Uuid.random(),
                name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "New Assistant" },
            )
            obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { a = a.copy(name = it) }
            if (obj.containsKey("chat_model")) {
                val raw = obj["chat_model"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                a = if (raw.isEmpty()) {
                    a.copy(chatModelId = null)
                } else {
                    when (val res = SubAgentModelResolver.resolve(raw, s.providers)) {
                        is SubAgentModelResolver.Result.Resolved -> a.copy(chatModelId = res.modelId)
                        else -> a
                    }
                }
            }
            obj["system_prompt"]?.jsonPrimitive?.contentOrNull?.let { a = a.copy(systemPrompt = it) }
            if (obj.containsKey("temperature")) a = a.copy(temperature = obj["temperature"]?.jsonPrimitive?.floatOrNull?.coerceIn(0f, 2f))
            if (obj.containsKey("top_p")) a = a.copy(topP = obj["top_p"]?.jsonPrimitive?.floatOrNull?.coerceIn(0f, 1f))
            if (obj.containsKey("max_tokens")) a = a.copy(maxTokens = obj["max_tokens"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1))
            obj["context_message_limit"]?.jsonPrimitive?.intOrNull?.let { a = a.copy(contextMessageLimit = it.coerceAtLeast(0)) }
            obj["stream_output"]?.jsonPrimitive?.booleanOrNull?.let { a = a.copy(streamOutput = it) }
            val reasoning = obj["reasoning_level"]?.jsonPrimitive?.contentOrNull?.uppercase()?.let { lv ->
                ReasoningLevel.entries.find { it.name == lv }
            }
            obj["enable_memory"]?.jsonPrimitive?.booleanOrNull?.let { a = a.copy(enableMemory = it) }
            obj["use_global_memory"]?.jsonPrimitive?.booleanOrNull?.let { a = a.copy(useGlobalMemory = it) }
            obj["enable_recent_chats_reference"]?.jsonPrimitive?.booleanOrNull?.let { a = a.copy(enableRecentChatsReference = it) }
            obj["enable_web_search"]?.jsonPrimitive?.booleanOrNull?.let { a = a.copy(enableWebSearch = it) }
            obj["use_gradient_background"]?.jsonPrimitive?.booleanOrNull?.let { a = a.copy(useGradientBackground = it) }
            obj["enable_time_reminder"]?.jsonPrimitive?.booleanOrNull?.let { a = a.copy(enableTimeReminder = it) }
            obj["time_reminder_interval_minutes"]?.jsonPrimitive?.intOrNull?.let { a = a.copy(timeReminderIntervalMinutes = it.coerceAtLeast(1)) }
            obj["max_concurrent_sub_agents"]?.jsonPrimitive?.intOrNull?.let {
                a = a.copy(maxConcurrentSubAgents = it.coerceIn(SubAgentDefaults.MIN_PER_ASSISTANT_CAP, SubAgentDefaults.MAX_PER_ASSISTANT_CAP))
            }
            obj["sub_agent_system_prompt"]?.jsonPrimitive?.contentOrNull?.let { a = a.copy(subAgentSystemPrompt = it) }
            if (obj.containsKey("token_budget_soft_cap")) a = a.copy(tokenBudgetSoftCap = obj["token_budget_soft_cap"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1))
            if (obj.containsKey("token_budget_hard_cap")) a = a.copy(tokenBudgetHardCap = obj["token_budget_hard_cap"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(1))

            fun resolveToolOptions(arr: JsonArray): List<LocalToolOption> = arr.mapNotNull { elem ->
                val raw = elem.jsonPrimitive.contentOrNull?.trim()?.lowercase() ?: return@mapNotNull null
                if (raw == "mcp_control") {
                    forbiddenTools.add(raw)
                    return@mapNotNull null
                }
                LOCAL_TOOL_OPTIONS_BY_NAME[raw] ?: run { unknownTools.add(raw); null }
            }
            (obj["local_tools"] as? JsonArray)?.let { a = a.copy(localTools = resolveToolOptions(it).distinct()) }
            (obj["add_local_tools"] as? JsonArray)?.let { a = a.copy(localTools = (a.localTools + resolveToolOptions(it)).distinct()) }
            (obj["remove_local_tools"] as? JsonArray)?.let { rem ->
                val toRemove = resolveToolOptions(rem).toSet()
                a = a.copy(localTools = a.localTools.filterNot { it in toRemove })
            }

            (obj["mcp_servers"] as? JsonArray)?.let { arr ->
                val resolvedMcpIds = arr.mapNotNull { elem ->
                    val raw = elem.jsonPrimitive.contentOrNull?.trim().orEmpty()
                    if (raw.isEmpty()) return@mapNotNull null
                    val uid = runCatching { Uuid.parse(raw) }.getOrNull()
                    s.mcpServers.firstOrNull { srv ->
                        (uid != null && srv.id == uid) || srv.commonOptions.name.equals(raw, ignoreCase = true)
                    }?.id
                }.toSet()
                a = a.copy(mcpServers = resolvedMcpIds)
            }
            if (obj.containsKey("workspace_id")) {
                val rawWs = obj["workspace_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                a = if (rawWs.isEmpty()) {
                    a.copy(workspaceId = null)
                } else {
                    val wsUid = runCatching { Uuid.parse(rawWs) }.getOrNull()
                    if (wsUid != null) a.copy(workspaceId = wsUid) else a
                }
            }

            fun resolveSkills(arr: JsonArray): Set<String> = arr.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                .filter { it.isNotEmpty() && (availableSkillNames.isEmpty() || it in availableSkillNames) }
                .toSet()
            (obj["enabled_skills"] as? JsonArray)?.let { a = a.copy(enabledSkills = resolveSkills(it)) }
            (obj["add_skills"] as? JsonArray)?.let { a = a.copy(enabledSkills = a.enabledSkills + resolveSkills(it)) }
            (obj["remove_skills"] as? JsonArray)?.let { rem ->
                val drop = rem.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }.toSet()
                a = a.copy(enabledSkills = a.enabledSkills - drop)
            }

            resultId = a.id
            resultName = a.name
            val nextAssistants = if (existing != null) {
                s.assistants.map { if (it.id == existing.id) a else it }
            } else {
                s.assistants + a
            }
            val nextActiveId = if (obj["set_active"]?.jsonPrimitive?.booleanOrNull == true) a.id else s.assistantId
            s.copy(
                assistants = nextAssistants,
                assistantId = nextActiveId,
                modelReasoningLevels = if (reasoning == null) s.modelReasoningLevels else
                    s.modelReasoningLevels + ((a.chatModelId ?: s.chatModelId) to reasoning),
            )
        }

        textJson(buildJsonObject {
            put("success", true)
            put("action", action)
            put("id", resultId.toString())
            put("name", resultName)
            if (unknownTools.isNotEmpty()) {
                put("unknown_local_tools", buildJsonArray { unknownTools.forEach { add(JsonPrimitive(it)) } })
            }
            if (forbiddenTools.isNotEmpty()) {
                put("forbidden_local_tools", buildJsonArray { forbiddenTools.forEach { add(JsonPrimitive(it)) } })
                put("note", "mcp_control is excluded from AI setup tools because it exposes mcp_set_tool_approval.")
            }
        })
    },
)

fun appAssistantDeleteTool(settingsStore: SettingsStore): Tool = Tool(
    name = "app_assistant_delete",
    description = "Delete an assistant by UUID or exact name. Refuses to delete the last remaining assistant.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("target", buildJsonObject { put("type", "string"); put("description", "Assistant UUID or exact name") })
            },
            required = listOf("target"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val key = input.jsonObject["target"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (key.isEmpty()) return@Tool textJson(buildJsonObject { put("error", "missing_target") })
        val uid = runCatching { Uuid.parse(key) }.getOrNull()
        var outcome: String? = null
        var deletedName: String? = null
        settingsStore.update { s ->
            val found = s.assistants.firstOrNull { (uid != null && it.id == uid) || it.name.equals(key, ignoreCase = true) }
            if (found == null) {
                outcome = "not_found"
                s
            } else if (s.assistants.size <= 1) {
                outcome = "cannot_delete_last_assistant"
                s
            } else {
                deletedName = found.name
                val remaining = s.assistants.filterNot { it.id == found.id }
                val nextActive = if (s.assistantId == found.id) remaining.first().id else s.assistantId
                s.copy(assistants = remaining, assistantId = nextActive)
            }
        }
        if (outcome != null) {
            textJson(buildJsonObject { put("error", outcome) })
        } else {
            textJson(buildJsonObject { put("success", true); put("deleted_name", deletedName) })
        }
    },
)

fun appProviderListTool(settingsStore: SettingsStore): Tool = Tool(
    name = "app_provider_list",
    description = "List all configured model providers (enabled state, type, baseUrl, masked API key status, and their models).",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    execute = {
        val s = settingsStore.awaitLoadedSettings()
        textJson(buildJsonObject {
            put("count", s.providers.size)
            put("providers", buildJsonArray {
                s.providers.forEach { p ->
                    add(buildJsonObject {
                        put("id", p.id.toString())
                        put("name", p.name)
                        put("type", p::class.simpleName ?: "Unknown")
                        put("enabled", p.enabled)
                        when (p) {
                            is ProviderSetting.OpenAI -> {
                                put("base_url", p.baseUrl)
                                put("api_key", maskSecret(p.apiKey))
                                put("use_response_api", p.useResponseApi)
                                put("prompt_caching", p.promptCaching)
                                put("include_history_reasoning", p.includeHistoryReasoning)
                            }
                            is ProviderSetting.Google -> {
                                put("base_url", p.baseUrl)
                                put("api_key", maskSecret(p.apiKey))
                            }
                            is ProviderSetting.Claude -> {
                                put("base_url", p.baseUrl)
                                put("api_key", maskSecret(p.apiKey))
                            }
                            else -> Unit
                        }
                        put("models", buildJsonArray {
                            p.models.forEach { m ->
                                add(buildJsonObject {
                                    put("id", m.id.toString())
                                    put("model_id", m.modelId)
                                    put("display_name", m.displayName)
                                    put("type", m.type.name)
                                })
                            }
                        })
                    })
                }
            })
        })
    },
)

fun appProviderUpdateTool(settingsStore: SettingsStore): Tool = Tool(
    name = "app_provider_update",
    description = "Update a model provider matched by `provider` (UUID or exact name): toggle `enabled`, rename, update `base_url` / `api_key` / `use_response_api` / `prompt_caching` / `include_history_reasoning`, or add/remove models (`add_model_id`, `add_model_display_name`, `remove_model_id`).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("provider", buildJsonObject { put("type", "string"); put("description", "Provider UUID or name (case-insensitive)") })
                put("enabled", buildJsonObject { put("type", "boolean") })
                put("name", buildJsonObject { put("type", "string") })
                put("base_url", buildJsonObject { put("type", "string") })
                put("api_key", buildJsonObject { put("type", "string") })
                put("use_response_api", buildJsonObject { put("type", "boolean") })
                put("prompt_caching", buildJsonObject { put("type", "boolean") })
                put("include_history_reasoning", buildJsonObject { put("type", "boolean") })
                put("add_model_id", buildJsonObject { put("type", "string") })
                put("add_model_display_name", buildJsonObject { put("type", "string") })
                put("remove_model_id", buildJsonObject { put("type", "string") })
            },
            required = listOf("provider"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val obj = input.jsonObject
        val key = obj["provider"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (key.isEmpty()) return@Tool textJson(buildJsonObject { put("error", "missing_provider") })
        val uid = runCatching { Uuid.parse(key) }.getOrNull()
        var updatedName: String? = null
        var errorCode: String? = null
        var errorDetail: String? = null
        val requestedRemoteFields = obj.containsKey("base_url") || obj.containsKey("api_key") ||
            obj.containsKey("use_response_api") || obj.containsKey("prompt_caching") ||
            obj.containsKey("include_history_reasoning")

        settingsStore.update { s ->
            val matched = s.providers.filter { p ->
                (uid != null && p.id == uid) || p.name.equals(key, ignoreCase = true)
            }
            if (matched.isEmpty()) {
                errorCode = "provider_not_found"
                errorDetail = "No provider matched '$key'"
                return@update s
            }
            if (matched.size > 1) {
                errorCode = "ambiguous_provider"
                errorDetail = "Multiple providers matched '$key': ${matched.joinToString { "${it.name} (${it.id})" }}. Pass the exact UUID."
                return@update s
            }
            val targetId = matched.first().id
            val next = s.providers.map { p ->
                if (p.id != targetId) return@map p
                updatedName = p.name
                var cur: ProviderSetting = p
                obj["enabled"]?.jsonPrimitive?.booleanOrNull?.let { cur = cur.copyProvider(enabled = it) }
                obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    cur = cur.copyProvider(name = it); updatedName = it
                }
                cur = when (cur) {
                    is ProviderSetting.OpenAI -> cur.copy(
                        baseUrl = obj["base_url"]?.jsonPrimitive?.contentOrNull?.trim() ?: cur.baseUrl,
                        apiKey = obj["api_key"]?.jsonPrimitive?.contentOrNull?.trim() ?: cur.apiKey,
                        useResponseApi = obj["use_response_api"]?.jsonPrimitive?.booleanOrNull ?: cur.useResponseApi,
                        promptCaching = obj["prompt_caching"]?.jsonPrimitive?.booleanOrNull ?: cur.promptCaching,
                        includeHistoryReasoning = obj["include_history_reasoning"]?.jsonPrimitive?.booleanOrNull ?: cur.includeHistoryReasoning,
                    )
                    is ProviderSetting.Google -> cur.copy(
                        baseUrl = obj["base_url"]?.jsonPrimitive?.contentOrNull?.trim() ?: cur.baseUrl,
                        apiKey = obj["api_key"]?.jsonPrimitive?.contentOrNull?.trim() ?: cur.apiKey,
                    )
                    is ProviderSetting.Claude -> cur.copy(
                        baseUrl = obj["base_url"]?.jsonPrimitive?.contentOrNull?.trim() ?: cur.baseUrl,
                        apiKey = obj["api_key"]?.jsonPrimitive?.contentOrNull?.trim() ?: cur.apiKey,
                    )
                    else -> {
                        if (requestedRemoteFields) {
                            errorCode = "unsupported_provider_fields"
                            errorDetail = "Provider '${cur.name}' (${cur::class.simpleName}) does not support base_url/api_key/OpenAI-specific fields."
                        }
                        cur
                    }
                }
                if (errorCode != null) return@map p
                obj["add_model_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { mid ->
                    if (cur.models.none { it.modelId == mid }) {
                        val disp = obj["add_model_display_name"]?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { mid } ?: mid
                        cur = cur.addModel(Model(modelId = mid, displayName = disp, type = ModelType.CHAT))
                    }
                }
                obj["remove_model_id"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { rem ->
                    val targetModel = cur.models.firstOrNull { it.modelId == rem || it.id.toString() == rem }
                    if (targetModel != null) cur = cur.delModel(targetModel)
                }
                cur
            }
            if (errorCode != null) s else s.copy(providers = next)
        }

        if (errorCode != null) {
            textJson(buildJsonObject {
                put("error", errorCode!!)
                put("detail", errorDetail.orEmpty())
            })
        } else {
            textJson(buildJsonObject { put("success", true); put("provider", updatedName.orEmpty()) })
        }
    },
)

fun appSearchServiceManageTool(settingsStore: SettingsStore): Tool = Tool(
    name = "app_search_service_manage",
    description = "Manage web search services: action='add' (type: kimi/tavily/exa/brave/searxng/bocha/metaso/perplexity/firecrawl/jina/serper/ollama/duckduckgo/bing, optional api_key, base_url, select=true), 'select' (index or name), or 'delete' (index or id).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject { put("type", "string"); put("description", "add | select | delete") })
                put("type", buildJsonObject { put("type", "string"); put("description", "For action=add: kimi, tavily, exa, brave, searxng, bocha, metaso, perplexity, firecrawl, jina, serper, ollama, duckduckgo, bing") })
                put("api_key", buildJsonObject { put("type", "string") })
                put("base_url", buildJsonObject { put("type", "string") })
                put("target", buildJsonObject { put("type", "string"); put("description", "For select/delete: 0-based index, UUID, or display name") })
                put("select", buildJsonObject { put("type", "boolean"); put("description", "Select newly added service immediately (default true)") })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val obj = input.jsonObject
        val action = obj["action"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
        val apiKey = obj["api_key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val baseUrl = obj["base_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        var message = ""
        var error: String? = null

        settingsStore.update { s ->
            when (action) {
                "add" -> {
                    val type = obj["type"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
                    val created: SearchServiceOptions? = when (type) {
                        "kimi" -> SearchServiceOptions.KimiOptions(apiKey = apiKey, baseUrl = baseUrl.ifBlank { KimiSearchService.DEFAULT_BASE_URL })
                        "tavily" -> SearchServiceOptions.TavilyOptions(apiKey = apiKey)
                        "exa" -> SearchServiceOptions.ExaOptions(apiKey = apiKey)
                        "brave" -> SearchServiceOptions.BraveOptions(apiKey = apiKey)
                        "searxng" -> SearchServiceOptions.SearXNGOptions(url = baseUrl)
                        "bocha" -> SearchServiceOptions.BochaOptions(apiKey = apiKey)
                        "metaso" -> SearchServiceOptions.MetasoOptions(apiKey = apiKey)
                        "perplexity" -> SearchServiceOptions.PerplexityOptions(apiKey = apiKey)
                        "firecrawl" -> SearchServiceOptions.FirecrawlOptions(apiKey = apiKey)
                        "jina" -> SearchServiceOptions.JinaOptions(apiKey = apiKey)
                        "serper" -> SearchServiceOptions.SerperOptions(apiKey = apiKey)
                        "ollama" -> SearchServiceOptions.OllamaOptions(apiKey = apiKey)
                        "duckduckgo", "built-in" -> SearchServiceOptions.DuckDuckGoOptions()
                        "bing" -> SearchServiceOptions.BingLocalOptions()
                        else -> null
                    }
                    if (created == null) {
                        error = "unsupported_search_type: '$type'"
                        s
                    } else {
                        val nextList = s.searchServices + created
                        val selectNow = obj["select"]?.jsonPrimitive?.booleanOrNull ?: true
                        val nextIdx = if (selectNow) nextList.lastIndex else s.searchServiceSelected
                        message = "Added ${created.displayName} at index ${nextList.lastIndex}"
                        s.copy(searchServices = nextList, searchServiceSelected = nextIdx)
                    }
                }
                "select" -> {
                    val target = obj["target"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val idx = target.toIntOrNull()?.takeIf { it in s.searchServices.indices }
                        ?: s.searchServices.indexOfFirst { it.id.toString() == target || it.displayName.equals(target, ignoreCase = true) }
                    if (idx in s.searchServices.indices) {
                        message = "Selected ${s.searchServices[idx].displayName} (index $idx)"
                        s.copy(searchServiceSelected = idx)
                    } else {
                        error = "search_service_not_found"
                        s
                    }
                }
                "delete" -> {
                    val target = obj["target"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    val idx = target.toIntOrNull()?.takeIf { it in s.searchServices.indices }
                        ?: s.searchServices.indexOfFirst { it.id.toString() == target || it.displayName.equals(target, ignoreCase = true) }
                    if (idx !in s.searchServices.indices) {
                        error = "search_service_not_found"; s
                    } else if (s.searchServices.size <= 1) {
                        error = "cannot_delete_last_search_service"; s
                    } else {
                        val removedName = s.searchServices[idx].displayName
                        val nextList = s.searchServices.filterIndexed { i, _ -> i != idx }
                        val nextSel = s.searchServiceSelected.coerceIn(0, nextList.lastIndex)
                        message = "Deleted $removedName"
                        s.copy(searchServices = nextList, searchServiceSelected = nextSel)
                    }
                }
                else -> {
                    error = "invalid_action (expected add/select/delete)"
                    s
                }
            }
        }
        if (error != null) textJson(buildJsonObject { put("error", error) })
        else textJson(buildJsonObject { put("success", true); put("message", message) })
    },
)

fun appQuickMessageManageTool(settingsStore: SettingsStore): Tool = Tool(
    name = "app_quick_message_manage",
    description = "Manage Quick Messages: action='list' | 'upsert' (title, content, optional id) | 'delete' (id or title).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject { put("type", "string"); put("description", "list | upsert | delete") })
                put("id", buildJsonObject { put("type", "string") })
                put("title", buildJsonObject { put("type", "string") })
                put("content", buildJsonObject { put("type", "string") })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { input ->
        (input as? JsonObject)?.get("action")?.jsonPrimitive?.contentOrNull?.lowercase()?.trim() != "list"
    },
    execute = { input ->
        val obj = input.jsonObject
        val action = obj["action"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
        when (action) {
            "list" -> {
                val list = settingsStore.awaitLoadedSettings().quickMessages
                textJson(buildJsonObject {
                    put("count", list.size)
                    put("quick_messages", buildJsonArray {
                        list.forEach { q ->
                            add(buildJsonObject {
                                put("id", q.id.toString())
                                put("title", q.title)
                                put("content", q.content)
                            })
                        }
                    })
                })
            }
            "upsert" -> {
                val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val content = obj["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (title.isEmpty() || content.isBlank()) {
                    return@Tool textJson(buildJsonObject { put("error", "title_and_content_required") })
                }
                val idArg = obj["id"]?.jsonPrimitive?.contentOrNull?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                var savedId: Uuid? = null
                settingsStore.update { s ->
                    val existing = s.quickMessages.firstOrNull { (idArg != null && it.id == idArg) || it.title.equals(title, ignoreCase = true) }
                    val item = QuickMessage(id = existing?.id ?: idArg ?: Uuid.random(), title = title, content = content)
                    savedId = item.id
                    val next = if (existing != null) s.quickMessages.map { if (it.id == existing.id) item else it } else s.quickMessages + item
                    s.copy(quickMessages = next)
                }
                textJson(buildJsonObject { put("success", true); put("id", savedId.toString()); put("title", title) })
            }
            "delete" -> {
                val key = obj["id"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: obj["title"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: ""
                val uid = runCatching { Uuid.parse(key) }.getOrNull()
                var removed = false
                settingsStore.update { s ->
                    val next = s.quickMessages.filterNot { (uid != null && it.id == uid) || it.title.equals(key, ignoreCase = true) }
                    removed = next.size < s.quickMessages.size
                    s.copy(quickMessages = next)
                }
                textJson(buildJsonObject { put("success", removed) })
            }
            else -> textJson(buildJsonObject { put("error", "invalid_action") })
        }
    },
)

fun appDoctorRunTool(): Tool = Tool(
    name = "app_doctor_run",
    description = "Run RikkaHub's full diagnostic check suite (permissions, battery optimization, accessibility, notification listener, providers, database, network, MCP, Termux, workspaces, skills) and return structured findings.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("only_issues", buildJsonObject {
                    put("type", "boolean")
                    put("description", "If true, only return WARN and FAIL checks (default false)")
                })
            }
        )
    },
    execute = { input ->
        val onlyIssues = input.jsonObject["only_issues"]?.jsonPrimitive?.booleanOrNull ?: false
        val checks = runCatching { getKoin().get<DoctorChecks>().runAll() }.getOrElse { e ->
            return@Tool textJson(buildJsonObject {
                put("error", "doctor_failed")
                put("detail", e.message ?: e::class.simpleName.orEmpty())
            })
        }
        val filtered = if (onlyIssues) {
            checks.filter { it.severity == Severity.WARN || it.severity == Severity.FAIL }
        } else {
            checks
        }
        textJson(buildJsonObject {
            put("total_checks", checks.size)
            put("fail_count", checks.count { it.severity == Severity.FAIL })
            put("warn_count", checks.count { it.severity == Severity.WARN })
            put("ok_count", checks.count { it.severity == Severity.OK })
            put("checks", buildJsonArray {
                filtered.forEach { c ->
                    add(buildJsonObject {
                        put("id", c.id)
                        put("category", c.category.name)
                        put("severity", c.severity.name)
                        put("label", c.label)
                        put("detail", c.detail)
                    })
                }
            })
        })
    },
)

fun appOpenSystemSettingTool(context: Context): Tool = Tool(
    name = "app_open_system_setting",
    description = "Open an Android OS settings screen for permissions that require manual user consent: target must be one of `battery_optimization`, `accessibility`, `notification_listener`, `app_notifications`, `app_details`, or `oem_autostart`.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("target", buildJsonObject {
                    put("type", "string")
                    put("description", "battery_optimization | accessibility | notification_listener | app_notifications | app_details | oem_autostart")
                })
            },
            required = listOf("target"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val target = input.jsonObject["target"]?.jsonPrimitive?.contentOrNull?.lowercase()?.trim().orEmpty()
        if (target == "oem_autostart") {
            val opened = runCatching { RomUtils.openAutostartSettings(context) }.getOrElse { false }
            return@Tool textJson(buildJsonObject {
                put("success", opened)
                put("target", target)
            })
        }
        val intent: Intent? = when (target) {
            "battery_optimization" -> Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            "accessibility" -> Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
            "notification_listener" -> Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "app_notifications" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
                }
            } else {
                Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
            }
            "app_details" -> Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
            }
            else -> null
        }
        if (intent == null) {
            return@Tool textJson(buildJsonObject {
                put("error", "invalid_target")
                put("detail", "target must be one of battery_optimization, accessibility, notification_listener, app_notifications, app_details, oem_autostart")
            })
        }
        val launched = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        }.getOrElse { false }
        textJson(buildJsonObject {
            put("success", launched)
            put("target", target)
        })
    },
)
