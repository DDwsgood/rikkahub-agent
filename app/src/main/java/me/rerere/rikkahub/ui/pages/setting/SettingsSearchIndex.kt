package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen

/**
 * One searchable entry in the settings hub.
 * Supports both page-level rows and granular setting-level keywords ([keywords], [customTitle],
 * [customDescription]) so users can jump straight to a target tab or setting by name.
 */
data class SettingsSearchEntry(
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int? = null,
    @param:StringRes val groupRes: Int,
    val route: Screen,
    val keywords: List<String> = emptyList(),
    val customTitle: String? = null,
    val customDescription: String? = null,
)

/**
 * Search index covering both top-level settings pages and granular setting-level items
 * (proxy, AMOLED, fonts, LaTeX, auto-compaction, keepalive, Kimi search, initial tools, etc.).
 */
fun settingsSearchIndex(developerMode: Boolean): List<SettingsSearchEntry> {
    val entries = mutableListOf(
        // General & Preferences
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences,
            descriptionRes = R.string.setting_page_preferences_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.SettingPreferences,
            keywords = listOf("外观", "主题", "通用", "通知", "网络", "preferences", "appearance"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_theme,
            descriptionRes = R.string.setting_page_preferences_theme_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesTheme,
            keywords = listOf("深色", "浅色", "暗黑", "AMOLED", "动态取色", "配色", "dark", "light", "theme", "color"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_theme_setting,
            descriptionRes = R.string.setting_page_theme_setting_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingTheme,
            keywords = listOf("主题色", "颜色预设", "palette", "custom theme"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_ui,
            descriptionRes = R.string.setting_page_preferences_ui_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesUI,
            keywords = listOf(
                "字体", "字号", "代码", "行号", "换行", "气泡", "头像", "LaTeX", "数学公式", "token", "统计",
                "font", "code", "line numbers", "wrap", "bubble", "avatar", "markdown",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_general,
            descriptionRes = R.string.setting_page_preferences_general_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesGeneral,
            keywords = listOf(
                "回车发送", "音量键", "滚动", "粘贴", "自动压缩", "上下文", "语速", "启动新对话", "震动",
                "enter", "volume", "scroll", "paste", "compaction", "tts speed", "haptic",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_notification,
            descriptionRes = R.string.setting_page_preferences_notification_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesNotification,
            keywords = listOf("推送", "提醒", "更新检查", "电池优化", "实时通知", "notification", "battery", "update"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_network,
            descriptionRes = R.string.setting_page_preferences_network_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesNetwork,
            keywords = listOf("代理", "HTTP代理", "SOCKS", "User-Agent", "UA", "proxy", "network", "vpn"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.assistant_page_title,
            descriptionRes = R.string.setting_page_assistant_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.Assistant,
            keywords = listOf("助手", "系统提示词", "温度", "记忆", "工具", "assistant", "prompt", "memory"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            descriptionRes = R.string.setting_page_extensions_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.Extensions,
            keywords = listOf("扩展", "快捷消息", "世界书", "技能", "工作区", "extensions", "skills", "workspace"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_extensions,
            route = Screen.QuickMessages,
            customTitle = "快捷消息 / Quick Messages",
            customDescription = "管理聊天输入框的快捷短语",
            keywords = listOf("快捷", "短语", "quick message", "snippet"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_extensions,
            route = Screen.Prompts,
            customTitle = "提示词与世界书 / Prompts & Lorebooks",
            customDescription = "管理模式注入与世界书条目",
            keywords = listOf("提示词", "模式注入", "世界书", "prompt", "lorebook", "injection"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_extensions,
            route = Screen.Skills,
            customTitle = "技能 / Skills",
            customDescription = "管理与导入本地 Agent 技能包",
            keywords = listOf("技能", "skill", "SKILL.md"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_extensions,
            route = Screen.Workspaces,
            customTitle = "工作区 / Workspaces",
            customDescription = "管理沙盒与文件工作区",
            keywords = listOf("工作区", "终端", "文件", "workspace", "sandbox", "proot"),
        ),

        // Models & Capabilities
        SettingsSearchEntry(
            titleRes = R.string.setting_model_page_title,
            descriptionRes = R.string.setting_page_default_model_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingModels,
            keywords = listOf("默认模型", "聊天模型", "标题模型", "翻译模型", "OCR", "model", "default"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_providers,
            descriptionRes = R.string.setting_page_providers_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingProvider,
            keywords = listOf("API", "Key", "密钥", "OpenAI", "Claude", "Gemini", "Google", "DeepSeek", "服务商", "provider"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_search_service,
            descriptionRes = R.string.setting_page_search_service_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingSearch,
            keywords = listOf("联网", "搜索", "Kimi", "Tavily", "Exa", "SearXNG", "Brave", "Perplexity", "web search"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.speech_page_title,
            descriptionRes = R.string.setting_page_tts_service_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingSpeech,
            keywords = listOf("语音", "朗读", "转文字", "TTS", "ASR", "Whisper", "speech", "voice"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_mcp,
            descriptionRes = R.string.setting_page_mcp_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingMcp,
            keywords = listOf("MCP", "SSE", "Streamable HTTP", "server", "外部工具"),
        ),

        // Agent & Automation
        SettingsSearchEntry(
            titleRes = R.string.setting_page_sub_agents,
            descriptionRes = R.string.setting_page_sub_agents_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingSubAgents,
            keywords = listOf("子代理", "并发", "角色", "subagent", "sub-agent", "concurrency", "profile"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_workflows,
            descriptionRes = R.string.setting_page_workflows_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingWorkflows,
            keywords = listOf("工作流", "自动化", "触发器", "workflow", "automation"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_scheduled_jobs,
            descriptionRes = R.string.setting_page_scheduled_jobs_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingScheduledJobs,
            keywords = listOf("定时", "计划任务", "cron", "schedule", "timer"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_browser,
            descriptionRes = R.string.setting_page_browser_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingBrowser,
            keywords = listOf("浏览器", "标签页", "截图", "UA", "Cookie", "browser", "chromium", "devtools"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_termux,
            descriptionRes = R.string.setting_page_termux_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingTermux,
            keywords = listOf("Termux", "Shell", "命令行", "终端", "SSH"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_telegram,
            descriptionRes = R.string.setting_page_telegram_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingTelegram,
            keywords = listOf("Telegram", "电报", "机器人", "bot", "token"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_web_server,
            descriptionRes = R.string.setting_page_web_server_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingWeb,
            keywords = listOf("网页", "Web", "局域网", "端口", "server", "http"),
        ),

        // Security & System Hub (5-in-1 tabs)
        SettingsSearchEntry(
            titleRes = R.string.setting_page_tool_approvals,
            descriptionRes = R.string.setting_page_tool_approvals_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingToolApprovals,
            keywords = listOf("授权", "审批", "YOLO", "始终允许", "SystemOne", "approval", "permission", "security"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_initial_tools,
            descriptionRes = R.string.setting_page_initial_tools_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingInitialTools,
            keywords = listOf("初始工具", "Code Mode", "代码模式", "暴露工具", "initial tools"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_doctor,
            descriptionRes = R.string.setting_page_doctor_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingDoctor,
            keywords = listOf("体检", "诊断", "健康检查", "修复", "doctor", "diagnostic", "health"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_reliability,
            descriptionRes = R.string.setting_page_reliability_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingReliability,
            keywords = listOf("保活", "后台", "自启动", "电池优化", "白名单", "杀后台", "keepalive", "battery", "autostart"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_permissions,
            descriptionRes = R.string.setting_page_permissions_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingPermissions,
            keywords = listOf("权限", "存储", "相机", "麦克风", "悬浮窗", "permissions", "overlay"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_accessibility,
            descriptionRes = R.string.setting_page_accessibility_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingAccessibility,
            keywords = listOf("无障碍", "屏幕自动化", "点击", "截屏", "accessibility", "automation"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_notifications,
            descriptionRes = R.string.setting_page_notifications_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingNotifications,
            keywords = listOf("通知监听", "转发", "白名单", "notification listener", "forward"),
        ),

        // Data & Storage
        SettingsSearchEntry(
            titleRes = R.string.backup_page_title,
            descriptionRes = R.string.setting_page_data_backup_desc,
            groupRes = R.string.setting_page_data_settings,
            route = Screen.Backup,
            keywords = listOf("备份", "恢复", "导入", "导出", "WebDAV", "S3", "backup", "restore"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_files_page_title,
            descriptionRes = R.string.setting_page_chat_storage_desc,
            groupRes = R.string.setting_page_data_settings,
            route = Screen.SettingFiles,
            keywords = listOf("存储", "缓存", "清理", "附件", "图片", "storage", "files", "cache"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_request_logs,
            descriptionRes = R.string.setting_page_request_logs_desc,
            groupRes = R.string.setting_page_about,
            route = Screen.Log,
            keywords = listOf("日志", "请求日志", "抓包", "调试", "log", "http", "debug"),
        ),

        // About
        SettingsSearchEntry(
            titleRes = R.string.setting_page_about,
            descriptionRes = R.string.setting_page_about_desc,
            groupRes = R.string.setting_page_about,
            route = Screen.SettingAbout,
            keywords = listOf("关于", "版本", "更新", "开源", "about", "version"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_donate,
            descriptionRes = R.string.setting_page_donate_desc,
            groupRes = R.string.setting_page_about,
            route = Screen.SettingDonate,
            keywords = listOf("赞赏", "捐赠", "支持", "donate", "sponsor"),
        ),
    )

    if (developerMode) {
        entries.add(
            SettingsSearchEntry(
                titleRes = R.string.accessibility_developer_options,
                descriptionRes = null,
                groupRes = R.string.settings,
                route = Screen.Developer,
                keywords = listOf("开发者", "调试", "developer", "debug"),
            )
        )
    }

    return entries
}
