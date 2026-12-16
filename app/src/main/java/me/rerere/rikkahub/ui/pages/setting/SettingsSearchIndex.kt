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
        // Group 1 — 我的 Bot
        SettingsSearchEntry(
            titleRes = R.string.setting_page_assistant,
            descriptionRes = R.string.setting_page_assistant_desc,
            groupRes = R.string.setting_page_assistant,
            route = Screen.SettingBotProfile,
            customTitle = "Bot 档案与我的资料",
            customDescription = "Bot 名称、头像、行为风格、个人称呼与我的头像",
            keywords = listOf(
                "我的 Bot", "bot", "档案", "人设", "SOUL", "SOUL.md", "头像", "名称",
                "我的资料", "我的称呼", "昵称", "用户头像", "个人资料",
                "长期记忆", "记忆", "profile", "persona", "identity", "memory", "nickname", "user avatar",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_model_page_title,
            descriptionRes = R.string.setting_page_default_model_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingModels,
            customTitle = "模型与推理",
            customDescription = "主力 / 轻量 / 深度模型分工、长对话自动整理与系统提示词",
            keywords = listOf(
                "我的 Bot", "默认模型", "三档", "模型池", "主力", "主脑", "平衡", "轻量", "快速", "深度",
                "长对话整理", "自动压缩", "上下文压缩", "微压缩", "翻译模型", "OCR",
                "model", "roster", "fast", "balanced", "deep", "compaction", "microcompact",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_providers,
            descriptionRes = R.string.setting_page_providers_desc,
            groupRes = R.string.setting_page_model_and_services,
            route = Screen.SettingProvider,
            keywords = listOf(
                "我的 Bot", "API", "Key", "密钥", "OpenAI", "Claude", "Gemini", "Google",
                "DeepSeek", "服务商", "provider",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.assistant_page_title,
            descriptionRes = R.string.setting_page_assistant_desc,
            groupRes = R.string.setting_page_assistant,
            route = Screen.Assistant,
            customTitle = "底层助手兼容配置（高级）",
            customDescription = "管理传统助手参数、记忆开关、自定义请求头与注入项",
            keywords = listOf("我的 Bot", "助手", "系统提示词", "温度", "记忆", "assistant", "prompt", "memory"),
        ),

        // Group 2 — 能力与安全
        SettingsSearchEntry(
            titleRes = R.string.setting_page_permissions,
            descriptionRes = R.string.setting_page_permissions_desc,
            groupRes = R.string.setting_page_permissions,
            route = Screen.SettingCapabilities,
            customTitle = "能力包与系统权限",
            customDescription = "5 大能力包开关、公开网页只读基线与系统权限引导",
            keywords = listOf(
                "能力与安全", "能力包", "联网基线", "Workspace", "工作区", "浏览器交互",
                "手机日常", "屏幕自动化", "隐私与外部", "capability", "pack", "permissions",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_tool_approvals,
            descriptionRes = R.string.setting_page_tool_approvals_desc,
            groupRes = R.string.setting_page_permissions,
            route = Screen.SettingToolApprovals,
            customTitle = "信任模式与审批",
            customDescription = "智能托管 / 逐步确认 / 完全放行、始终允许工具与高风险操作审查",
            keywords = listOf(
                "能力与安全", "信任模式", "智能托管", "逐步确认", "完全放行", "授权", "审批",
                "始终允许", "approval", "permission", "security",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_permissions,
            route = Screen.Workspaces,
            customTitle = "Workspace 与环境",
            customDescription = "PRoot Linux 沙箱底座、工作区文件与 SDCard 挂载",
            keywords = listOf("能力与安全", "工作区", "终端", "文件", "SDCard", "workspace", "sandbox", "proot"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            descriptionRes = R.string.setting_page_extensions_desc,
            groupRes = R.string.setting_page_extensions,
            route = Screen.Extensions,
            customTitle = "扩展与连接",
            customDescription = "Skills、快捷消息、世界书、MCP 服务与联网搜索",
            keywords = listOf("能力与安全", "扩展", "快捷消息", "世界书", "技能", "MCP", "搜索", "extensions", "skills"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_mcp,
            descriptionRes = R.string.setting_page_mcp_desc,
            groupRes = R.string.setting_page_extensions,
            route = Screen.SettingMcp,
            keywords = listOf("能力与安全", "扩展与连接", "MCP", "SSE", "Streamable HTTP", "server", "外部工具"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_search_service,
            descriptionRes = R.string.setting_page_search_service_desc,
            groupRes = R.string.setting_page_extensions,
            route = Screen.SettingSearch,
            keywords = listOf(
                "能力与安全", "扩展与连接", "联网", "搜索", "Kimi", "Tavily", "Exa",
                "SearXNG", "Brave", "Perplexity", "web search",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_extensions,
            route = Screen.QuickMessages,
            customTitle = "快捷消息 / Quick Messages",
            customDescription = "管理聊天输入框的快捷短语",
            keywords = listOf("扩展与连接", "快捷", "短语", "quick message", "snippet"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_extensions,
            route = Screen.Prompts,
            customTitle = "提示词与世界书 / Prompts & Lorebooks",
            customDescription = "管理模式注入与世界书条目",
            keywords = listOf("扩展与连接", "提示词", "模式注入", "世界书", "prompt", "lorebook", "injection"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_extensions,
            groupRes = R.string.setting_page_extensions,
            route = Screen.Skills,
            customTitle = "技能 / Skills",
            customDescription = "管理与导入本地 Agent 技能包",
            keywords = listOf("扩展与连接", "技能", "skill", "SKILL.md"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_browser,
            descriptionRes = R.string.setting_page_browser_desc,
            groupRes = R.string.setting_page_permissions,
            route = Screen.SettingBrowser,
            keywords = listOf("能力与安全", "浏览器", "标签页", "截图", "UA", "Cookie", "browser", "chromium", "devtools"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_termux,
            descriptionRes = R.string.setting_page_termux_desc,
            groupRes = R.string.setting_page_permissions,
            route = Screen.SettingTermux,
            keywords = listOf("能力与安全", "Termux", "Whisper", "Shell", "命令行", "终端", "SSH"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_initial_tools,
            descriptionRes = R.string.setting_page_initial_tools_desc,
            groupRes = R.string.setting_page_permissions,
            route = Screen.SettingInitialTools,
            keywords = listOf("能力与安全", "初始工具", "Code Mode", "代码模式", "暴露工具", "initial tools"),
        ),

        // Group 3 — 自动化与通道
        SettingsSearchEntry(
            titleRes = R.string.setting_page_sub_agents,
            descriptionRes = R.string.setting_page_sub_agents_desc,
            groupRes = R.string.setting_page_workflows,
            route = Screen.SettingSubAgents,
            customTitle = "任务模板与限额",
            customDescription = "预设任务模板的能力包、模型档位、交付模式与并发步数限额",
            keywords = listOf(
                "自动化与通道", "任务模板", "模板", "子代理", "并发", "限额", "步数",
                "task template", "subagent", "sub-agent", "concurrency", "profile",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_scheduled_jobs,
            descriptionRes = R.string.setting_page_scheduled_jobs_desc,
            groupRes = R.string.setting_page_workflows,
            route = Screen.SettingRoutines,
            customTitle = "例行与工作流",
            customDescription = "定时任务、事件驱动工作流、静默简报与 Telegram 主线程策略",
            keywords = listOf(
                "自动化与通道", "例行", "定时任务", "事件工作流", "简报", "静默归档",
                "routine", "routines", "cron", "workflow", "automation", "briefing",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_scheduled_jobs,
            descriptionRes = R.string.setting_page_scheduled_jobs_desc,
            groupRes = R.string.setting_page_workflows,
            route = Screen.SettingScheduledJobs,
            keywords = listOf("自动化与通道", "定时", "计划任务", "cron", "schedule", "timer"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_workflows,
            descriptionRes = R.string.setting_page_workflows_desc,
            groupRes = R.string.setting_page_workflows,
            route = Screen.SettingWorkflows,
            keywords = listOf("自动化与通道", "工作流", "自动化", "触发器", "workflow", "automation"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_telegram,
            descriptionRes = R.string.setting_page_telegram_desc,
            groupRes = R.string.setting_page_workflows,
            route = Screen.SettingTelegram,
            customDescription = "Telegram 机器人令牌、白名单与直连主会话统一线程开关",
            keywords = listOf(
                "自动化与通道", "多端接入", "Telegram", "电报", "机器人", "白名单",
                "直连主会话", "统一线程", "bot", "token", "whitelist",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_web_server,
            descriptionRes = R.string.setting_page_web_server_desc,
            groupRes = R.string.setting_page_workflows,
            route = Screen.SettingWeb,
            keywords = listOf("自动化与通道", "多端接入", "网页", "Web", "局域网", "端口", "server", "http"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.speech_page_title,
            descriptionRes = R.string.setting_page_tts_service_desc,
            groupRes = R.string.setting_page_workflows,
            route = Screen.SettingSpeech,
            keywords = listOf("自动化与通道", "多端接入与语音", "语音", "朗读", "转文字", "TTS", "ASR", "Whisper", "speech", "voice"),
        ),

        // Group 4 — 外观与系统
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences,
            descriptionRes = R.string.setting_page_preferences_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.SettingPreferences,
            customTitle = "外观与交互",
            keywords = listOf("外观与系统", "外观", "主题", "通用", "通知", "网络", "preferences", "appearance"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_theme,
            descriptionRes = R.string.setting_page_preferences_theme_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesTheme,
            keywords = listOf("外观与系统", "深色", "浅色", "暗黑", "AMOLED", "动态取色", "配色", "dark", "light", "theme", "color"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_theme_setting,
            descriptionRes = R.string.setting_page_theme_setting_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingTheme,
            keywords = listOf("外观与系统", "主题色", "颜色预设", "palette", "custom theme"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_ui,
            descriptionRes = R.string.setting_page_preferences_ui_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesUI,
            keywords = listOf(
                "外观与系统", "字体", "字号", "代码", "行号", "换行", "气泡", "头像", "LaTeX", "数学公式", "token", "统计",
                "font", "code", "line numbers", "wrap", "bubble", "avatar", "markdown",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_general,
            descriptionRes = R.string.setting_page_preferences_general_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesGeneral,
            keywords = listOf(
                "外观与系统", "回车发送", "音量键", "滚动", "粘贴", "语速", "震动",
                "enter", "volume", "scroll", "paste", "tts speed", "haptic",
            ),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_notification,
            descriptionRes = R.string.setting_page_preferences_notification_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesNotification,
            keywords = listOf("外观与系统", "推送", "提醒", "更新检查", "电池优化", "实时通知", "notification", "battery", "update"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_preferences_network,
            descriptionRes = R.string.setting_page_preferences_network_desc,
            groupRes = R.string.setting_page_preferences,
            route = Screen.SettingPreferencesNetwork,
            keywords = listOf("外观与系统", "代理", "HTTP代理", "SOCKS", "User-Agent", "UA", "proxy", "network", "vpn"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.backup_page_title,
            descriptionRes = R.string.setting_page_data_backup_desc,
            groupRes = R.string.setting_page_data_settings,
            route = Screen.Backup,
            keywords = listOf("外观与系统", "备份与存储", "备份", "恢复", "导入", "导出", "WebDAV", "S3", "backup", "restore"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_files_page_title,
            descriptionRes = R.string.setting_page_chat_storage_desc,
            groupRes = R.string.setting_page_data_settings,
            route = Screen.SettingFiles,
            keywords = listOf("外观与系统", "备份与存储", "存储", "缓存", "清理", "附件", "图片", "storage", "files", "cache"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_doctor,
            descriptionRes = R.string.setting_page_doctor_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.SettingDoctor,
            customTitle = "体检与保活",
            customDescription = "运行诊断、后台保活、系统权限清单、无障碍与通知监听",
            keywords = listOf("外观与系统", "体检", "保活", "诊断", "健康检查", "修复", "doctor", "diagnostic", "health"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_reliability,
            descriptionRes = R.string.setting_page_reliability_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.SettingReliability,
            keywords = listOf("外观与系统", "体检与保活", "保活", "后台", "自启动", "电池优化", "白名单", "杀后台", "keepalive", "battery", "autostart"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_permissions,
            descriptionRes = R.string.setting_page_permissions_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.SettingPermissions,
            keywords = listOf("外观与系统", "能力与安全", "权限", "存储", "相机", "麦克风", "悬浮窗", "permissions", "overlay"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_accessibility,
            descriptionRes = R.string.setting_page_accessibility_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.SettingAccessibility,
            keywords = listOf("外观与系统", "能力与安全", "无障碍", "屏幕自动化", "点击", "截屏", "accessibility", "automation"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_notifications,
            descriptionRes = R.string.setting_page_notifications_desc,
            groupRes = R.string.setting_page_general_settings,
            route = Screen.SettingNotifications,
            keywords = listOf("外观与系统", "能力与安全", "通知监听", "转发", "白名单", "notification listener", "forward"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_request_logs,
            descriptionRes = R.string.setting_page_request_logs_desc,
            groupRes = R.string.setting_page_about,
            route = Screen.Log,
            keywords = listOf("外观与系统", "日志", "请求日志", "抓包", "调试", "log", "http", "debug"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_about,
            descriptionRes = R.string.setting_page_about_desc,
            groupRes = R.string.setting_page_about,
            route = Screen.SettingAbout,
            keywords = listOf("外观与系统", "关于", "版本", "更新", "开源", "about", "version"),
        ),
        SettingsSearchEntry(
            titleRes = R.string.setting_page_donate,
            descriptionRes = R.string.setting_page_donate_desc,
            groupRes = R.string.setting_page_about,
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
