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
 * Search index covering the 4 consolidated Bot Settings groups (我的 Bot / 能力与安全 /
 * 自动化与通道 / 外观与系统) plus granular sub-pages and feature keywords.
 */
fun settingsSearchIndex(developerMode: Boolean): List<SettingsSearchEntry> {
    val entries = mutableListOf(
        // Group 1 — My Bot
        SettingsSearchEntry(
            titleRes = R.string.setting_bot_profile_row_title,
            descriptionRes = R.string.setting_bot_profile_search_desc,
            groupRes = R.string.setting_group_my_bot,
            route = Screen.SettingBotProfile,
            keywords = listOf(
                "我的 Bot", "bot", "档案", "人设", "SOUL", "SOUL.md", "头像", "名称",
                "我的资料", "我的称呼", "昵称", "用户头像", "个人资料",
                "长期记忆", "记忆", "profile", "persona", "identity", "memory", "nickname", "user avatar",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_models_reasoning_title,
            descriptionRes = R.string.setting_models_reasoning_search_desc,
            groupRes = R.string.setting_group_my_bot,
            route = Screen.SettingModels,
            keywords = listOf(
                "我的 Bot", "默认模型", "三档", "模型池", "主力", "主脑", "平衡", "轻量", "快速", "深度",
                "长对话整理", "自动压缩", "上下文压缩", "微压缩", "翻译模型", "OCR",
                "model", "roster", "fast", "balanced", "deep", "compaction", "microcompact",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_providers,
            descriptionRes = R.string.setting_page_providers_desc,
            groupRes = R.string.setting_group_my_bot,
            route = Screen.SettingProvider,
            keywords = listOf(
                "我的 Bot", "API", "Key", "密钥", "OpenAI", "Claude", "Gemini", "Google",
                "DeepSeek", "服务商", "provider",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_bot_memory_title,
            descriptionRes = R.string.setting_bot_memory_desc,
            groupRes = R.string.setting_group_my_bot,
            route = Screen.SettingBotMemory,
            keywords = listOf(
                "我的 Bot", "记忆", "长期记忆", "笔记", "核心记忆", "记忆整理", "最近对话", "时间提醒",
                "memory", "notes", "core memory", "curation", "recent chats", "time reminder",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.context_archive_title,
            descriptionRes = R.string.context_archive_desc,
            groupRes = R.string.setting_group_my_bot,
            route = Screen.SettingContextArchive,
            keywords = listOf(
                "我的 Bot", "上下文", "归档", "闲时压缩", "隔夜压缩", "切日", "任务总结",
                "上下文压缩", "会话日志", "context", "archive", "idle", "overnight",
                "compaction", "task summary", "day cutoff",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_bot_advanced_title,
            descriptionRes = R.string.setting_bot_advanced_desc,
            groupRes = R.string.setting_group_my_bot,
            route = Screen.SettingBotAdvanced(),
            keywords = listOf(
                "我的 Bot", "高级", "温度", "Top P", "最大 Token", "上下文消息", "流式输出", "快速路径",
                "消息模板", "正则", "提示词注入", "世界书", "快捷短语", "技能", "MCP", "请求头", "请求体", "背景",
                "advanced", "temperature", "max tokens", "stream", "template", "regex", "lorebook",
                "injection", "quick message", "skills", "headers", "body", "background",
            ),
        ),

        // Group 2 — Capabilities & Security
        SettingsSearchEntry(
            titleRes = R.string.setting_capabilities_title,
            descriptionRes = R.string.setting_capabilities_search_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.SettingCapabilities,
            keywords = listOf(
                "能力与安全", "能力包", "联网基线", "Workspace", "工作区", "浏览器交互",
                "手机日常", "屏幕自动化", "隐私与外部", "capability", "pack", "permissions",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_trust_approvals_title,
            descriptionRes = R.string.setting_trust_approvals_search_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.SettingToolApprovals,
            keywords = listOf(
                "能力与安全", "信任模式", "智能托管", "逐步确认", "完全放行", "授权", "审批",
                "始终允许", "approval", "permission", "security",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_workspace_env_title,
            descriptionRes = R.string.setting_workspace_env_search_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.Workspaces,
            keywords = listOf("能力与安全", "工作区", "终端", "文件", "SDCard", "workspace", "sandbox", "proot"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_extensions_connections_title,
            descriptionRes = R.string.setting_extensions_connections_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.Extensions,
            keywords = listOf("能力与安全", "扩展", "快捷消息", "世界书", "技能", "MCP", "搜索", "extensions", "skills"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_mcp,
            descriptionRes = R.string.setting_page_mcp_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.SettingMcp,
            keywords = listOf("能力与安全", "扩展与连接", "MCP", "SSE", "Streamable HTTP", "server", "外部工具"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_search_service,
            descriptionRes = R.string.setting_page_search_service_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.SettingSearch,
            keywords = listOf(
                "能力与安全", "扩展与连接", "联网", "搜索", "Kimi", "Tavily", "Exa",
                "SearXNG", "Brave", "Perplexity", "web search",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_quick_messages_search_title,
            descriptionRes = R.string.setting_quick_messages_search_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.QuickMessages,
            keywords = listOf("扩展与连接", "快捷", "短语", "quick message", "snippet"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_prompts_lorebooks_search_title,
            descriptionRes = R.string.setting_prompts_lorebooks_search_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.Prompts,
            keywords = listOf("扩展与连接", "提示词", "模式注入", "世界书", "prompt", "lorebook", "injection"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_skills_search_title,
            descriptionRes = R.string.setting_skills_search_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.Skills,
            keywords = listOf("扩展与连接", "技能", "skill", "SKILL.md"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_browser,
            descriptionRes = R.string.setting_page_browser_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.SettingBrowser,
            keywords = listOf("能力与安全", "浏览器", "标签页", "截图", "UA", "Cookie", "browser", "chromium", "devtools"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_initial_tools,
            descriptionRes = R.string.setting_page_initial_tools_desc,
            groupRes = R.string.setting_group_capabilities_security,
            route = Screen.SettingInitialTools,
            keywords = listOf("能力与安全", "初始工具", "Code Mode", "代码模式", "暴露工具", "initial tools"),
        ),

        // Group 3 — Automation & Channels
        SettingsSearchEntry(
            titleRes = R.string.setting_sub_agents_bot_title,
            descriptionRes = R.string.setting_task_templates_search_desc,
            groupRes = R.string.setting_group_automation_channels,
            route = Screen.SettingSubAgents,
            keywords = listOf(
                "自动化与通道", "任务模板", "模板", "子代理", "并发", "限额", "步数",
                "task template", "subagent", "sub-agent", "concurrency", "profile",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_routines_title,
            descriptionRes = R.string.setting_routines_search_desc,
            groupRes = R.string.setting_group_automation_channels,
            route = Screen.SettingRoutines,
            keywords = listOf(
                "自动化与通道", "例行", "定时任务", "事件工作流", "简报", "静默归档",
                "routine", "routines", "cron", "workflow", "automation", "briefing",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_scheduled_jobs,
            descriptionRes = R.string.setting_page_scheduled_jobs_desc,
            groupRes = R.string.setting_group_automation_channels,
            route = Screen.SettingScheduledJobs,
            keywords = listOf("自动化与通道", "定时", "计划任务", "cron", "schedule", "timer"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_workflows,
            descriptionRes = R.string.setting_page_workflows_desc,
            groupRes = R.string.setting_group_automation_channels,
            route = Screen.SettingWorkflows,
            keywords = listOf("自动化与通道", "工作流", "自动化", "触发器", "workflow", "automation"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_telegram,
            descriptionRes = R.string.setting_telegram_search_desc,
            groupRes = R.string.setting_group_automation_channels,
            route = Screen.SettingTelegram,
            keywords = listOf(
                "自动化与通道", "多端接入", "Telegram", "电报", "机器人", "白名单",
                "直连主会话", "统一线程", "bot", "token", "whitelist",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_web_server,
            descriptionRes = R.string.setting_page_web_server_desc,
            groupRes = R.string.setting_group_automation_channels,
            route = Screen.SettingWeb,
            keywords = listOf("自动化与通道", "多端接入", "网页", "Web", "局域网", "端口", "server", "http"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.speech_page_title,
            descriptionRes = R.string.setting_page_tts_service_desc,
            groupRes = R.string.setting_group_automation_channels,
            route = Screen.SettingSpeech,
            keywords = listOf("自动化与通道", "多端接入与语音", "语音", "朗读", "转文字", "TTS", "ASR", "Whisper", "speech", "voice"),
        ),

        // Group 4 — Appearance & System
        SettingsSearchEntry(
            titleRes = R.string.setting_appearance_interaction_title,
            descriptionRes = R.string.setting_page_preferences_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingPreferences,
            keywords = listOf("外观与系统", "外观", "主题", "通用", "通知", "网络", "preferences", "appearance"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_theme_setting,
            descriptionRes = R.string.setting_page_theme_setting_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingTheme,
            keywords = listOf("外观与系统", "主题色", "颜色预设", "palette", "custom theme"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_ui,
            descriptionRes = R.string.setting_page_preferences_ui_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingPreferencesUI,
            keywords = listOf(
                "外观与系统", "字体", "字号", "代码", "行号", "换行", "气泡", "头像", "LaTeX", "数学公式", "token", "统计",
                "font", "code", "line numbers", "wrap", "bubble", "avatar", "markdown",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_general,
            descriptionRes = R.string.setting_page_preferences_general_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingPreferencesGeneral,
            keywords = listOf(
                "外观与系统", "回车发送", "音量键", "滚动", "粘贴", "语速", "震动",
                "enter", "volume", "scroll", "paste", "tts speed", "haptic",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_notification,
            descriptionRes = R.string.setting_page_preferences_notification_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingPreferencesNotification,
            keywords = listOf("外观与系统", "推送", "提醒", "更新检查", "电池优化", "实时通知", "notification", "battery", "update"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_network,
            descriptionRes = R.string.setting_page_preferences_network_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingPreferencesNetwork,
            keywords = listOf("外观与系统", "代理", "HTTP代理", "SOCKS", "User-Agent", "UA", "proxy", "network", "vpn"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.stats_page_title,
            descriptionRes = R.string.usage_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.Stats,
            keywords = listOf("统计", "用量", "消耗", "模型排行", "热力图", "token", "usage", "worker", "stats"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.backup_page_title,
            descriptionRes = R.string.setting_page_data_backup_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.Backup,
            keywords = listOf("外观与系统", "备份与存储", "备份", "恢复", "导入", "导出", "WebDAV", "S3", "backup", "restore"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_files_page_title,
            descriptionRes = R.string.setting_page_chat_storage_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingFiles,
            keywords = listOf("外观与系统", "备份与存储", "存储", "缓存", "清理", "附件", "图片", "storage", "files", "cache"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_doctor_keepalive_title,
            descriptionRes = R.string.setting_doctor_keepalive_search_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingDoctor,
            keywords = listOf("外观与系统", "体检", "保活", "诊断", "健康检查", "修复", "doctor", "diagnostic", "health"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_reliability,
            descriptionRes = R.string.setting_page_reliability_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingReliability,
            keywords = listOf("外观与系统", "体检与保活", "保活", "后台", "自启动", "电池优化", "白名单", "杀后台", "keepalive", "battery", "autostart"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_permissions,
            descriptionRes = R.string.setting_page_permissions_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingPermissions,
            keywords = listOf("外观与系统", "能力与安全", "权限", "存储", "相机", "麦克风", "悬浮窗", "permissions", "overlay"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_accessibility,
            descriptionRes = R.string.setting_page_accessibility_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingAccessibility,
            keywords = listOf("外观与系统", "能力与安全", "无障碍", "屏幕自动化", "点击", "截屏", "accessibility", "automation"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_notifications,
            descriptionRes = R.string.setting_page_notifications_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingNotifications,
            keywords = listOf("外观与系统", "能力与安全", "通知监听", "转发", "白名单", "notification listener", "forward"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_request_logs,
            descriptionRes = R.string.setting_page_request_logs_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.Log,
            keywords = listOf("外观与系统", "日志", "请求日志", "抓包", "调试", "log", "http", "debug"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_about,
            descriptionRes = R.string.setting_page_about_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingAbout,
            keywords = listOf("外观与系统", "关于", "版本", "更新", "开源", "about", "version"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_donate,
            descriptionRes = R.string.setting_page_donate_desc,
            groupRes = R.string.setting_group_appearance_system,
            route = Screen.SettingDonate,
            keywords = listOf("外观与系统", "赞赏", "捐赠", "支持", "donate", "sponsor"),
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
