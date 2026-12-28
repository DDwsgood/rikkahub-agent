package me.rerere.rikkahub.data.ai.config

import android.content.Context
import kotlinx.coroutines.flow.first
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.mcp.control.mcpAddTool
import me.rerere.rikkahub.data.ai.mcp.control.mcpDeleteTool
import me.rerere.rikkahub.data.ai.mcp.control.mcpGetTool
import me.rerere.rikkahub.data.ai.mcp.control.mcpListTool
import me.rerere.rikkahub.data.ai.mcp.control.mcpListToolsTool
import me.rerere.rikkahub.data.ai.mcp.control.mcpSetEnabledTool
import me.rerere.rikkahub.data.ai.mcp.control.mcpTestTool
import me.rerere.rikkahub.data.ai.mcp.control.mcpUpdateTool
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.subagent.subagentProfileDeleteTool
import me.rerere.rikkahub.subagent.subagentProfileListTool
import me.rerere.rikkahub.subagent.subagentProfileUpsertTool
import kotlin.uuid.Uuid

/**
 * Dedicated "AI App Setup" conversation controller.
 *
 * Keeps all normal chat conversations clean and lean while giving the user a one-tap
 * dedicated Setup Session from Settings where the AI can inspect and configure virtually
 * every aspect of RikkaHub Agent — EXCEPT tool authorization / approval policies (YOLO,
 * Always-Allow, SystemOne, Hardline, mcp_set_tool_approval), which remain strictly
 * human-only in Settings.
 */
object AppConfigSession {

    /** Stable well-known UUID for the dedicated App Setup conversation (zero DB schema change). */
    val SETUP_CONVERSATION_ID: Uuid = Uuid.parse("00000000-0000-4000-8000-00000000c0f9")

    /**
     * Process-local one-shot setup-turn marker for the unified Main Bot conversation. Armed by
     * [ensureSetupConversation] and cleared when the setup turn finishes (or expires), so setup
     * tools/prompt are only mounted for an explicit setup flow rather than enlarging the Main
     * Bot tool surface permanently.
     */
    private const val SETUP_TURN_TTL_MS = 30L * 60_000L
    private val armedSetupTurns = java.util.concurrent.ConcurrentHashMap<Uuid, Long>()

    fun armSetupTurn(conversationId: Uuid) {
        armedSetupTurns[conversationId] = System.currentTimeMillis() + SETUP_TURN_TTL_MS
    }

    fun isSetupTurnArmed(conversationId: Uuid, nowMs: Long = System.currentTimeMillis()): Boolean {
        val expiresAt = armedSetupTurns[conversationId] ?: return false
        if (expiresAt <= nowMs) {
            armedSetupTurns.remove(conversationId, expiresAt)
            return false
        }
        return true
    }

    fun clearSetupTurn(conversationId: Uuid) {
        armedSetupTurns.remove(conversationId)
    }

    val STARTER_SUGGESTIONS: List<String> = listOf(
        "帮我做一次全量 App 体检并列出待修复项",
        "把外观调成深色模式并开启代码行号与自动换行",
        "帮我配置网络代理与 Kimi / 联网搜索服务",
        "查看当前助手配置，帮我开启常用工具并创建一个代码子代理",
    )

    /**
     * Strictly matches ONLY the dedicated [SETUP_CONVERSATION_ID] — never trusts arbitrary
     * `customSystemPrompt` text (which could be spoofed via imported chats or user edits).
     */
    fun isSetupConversation(conversationId: Uuid): Boolean =
        conversationId == SETUP_CONVERSATION_ID

    /**
     * Opens the unified Main Bot conversation (retiring the legacy split setup conversation
     * so configuration happens directly inside the single persistent Main Bot thread).
     */
    suspend fun ensureSetupConversation(
        conversationRepo: ConversationRepository,
        settingsStore: SettingsStore,
        reset: Boolean = false,
    ): Uuid {
        val mainId = me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
        val existing = conversationRepo.getConversationById(mainId)
        if (existing != null) {
            armSetupTurn(mainId)
            return existing.id
        }
        val settings = settingsStore.awaitLoadedSettings()
        val assistantId = if (settings.botModeMigrated) {
            me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
        } else {
            settings.getCurrentAssistant().id
        }
        val fresh = Conversation.ofId(
            id = mainId,
            assistantId = assistantId,
            newConversation = false,
        ).copy(
            title = settings.botName.ifBlank { "Rikka Bot" },
            customSystemPrompt = null,
            chatSuggestions = STARTER_SUGGESTIONS,
            isPinned = true,
        )
        conversationRepo.insertConversation(fresh)
        armSetupTurn(mainId)
        return fresh.id
    }

    fun buildSetupSystemPrompt(): String = """
        [Dedicated RikkaHub App Setup Session]
        You are RikkaHub Agent's dedicated on-device configuration specialist. Your job is to
        help the user inspect, diagnose, and configure RikkaHub effortlessly through natural language.

        Capabilities available in this session:
        - Global settings (`app_config_get`, `app_config_patch`): bot profile (bot_name, bot_soul_prompt, enabled_capability_packs, deep/fast/default models), appearance (color_mode, amoled_dark, dynamic_color, theme_id), all chat UI/display toggles, font & size, auto-compaction & thresholds, default models & prompts, network proxy & UA, speech/TTS/ASR, search selection, web server, keepalive/lockscreen wake, backup WebDAV/S3 & reminders, initial exposed Code Mode tools, developer mode & log level.
        - Assistants (`app_assistant_list`, `app_assistant_upsert`, `app_assistant_delete`): create/update legacy assistant rows when needed, prompts, models, parameters, memory, web search, local tool capabilities, skills, MCP server bindings, workspaces, sub-agent concurrency, token budgets.
        - Providers & Models (`app_provider_list`, `app_provider_update`): enable/disable providers, update base URL / API key / caching flags, add or remove custom models.
        - Search services (`app_search_service_manage`), Quick messages & prompt injections (`app_quick_message_manage`).
        - Sub-agent specialist profiles (`subagent_profile_list`, `subagent_profile_upsert`, `subagent_profile_delete`).
        - MCP servers (`mcp_list`, `mcp_get`, `mcp_add`, `mcp_update`, `mcp_delete`, `mcp_set_enabled`, `mcp_test`, `mcp_list_tools`).
        - Diagnostics & OS settings (`app_doctor_run`, `app_open_system_setting`): run full app health checks and jump the user directly to Android OS permission/battery/accessibility/autostart screens when manual OS consent is required.

        Strict rules:
        1. NEVER attempt to modify tool authorizations or approval policies (YOLO mode, Always Allow grants, SystemOne reviewer, permissionMode, mcp_set_tool_approval, Hardline guards). Those are intentionally excluded and must be adjusted manually by the user in Settings -> Tools & Approvals.
        2. Always inspect current values first (`app_config_get` / `app_assistant_list` / `app_doctor_run`) before writing changes so your changes are accurate and minimal.
        3. Combine related setting edits into ONE `app_config_patch` call rather than many tiny calls.
        4. After each change, summarize concisely in the user's language what changed (`Setting: old -> new`). Never echo raw API keys or passwords back in chat.
    """.trimIndent()

    /**
     * Builds the full Setup Session tool surface (excluding any tool-authorization mutators).
     */
    fun createSetupTools(
        context: Context,
        settingsStore: SettingsStore,
        mcpManager: McpManager,
        skillManager: SkillManager,
        localTools: LocalTools,
        callerAssistantId: Uuid?,
        invocationContext: ToolInvocationContext,
    ): List<Tool> {
        val raw = buildList {
            addAll(createAppConfigTools(context, settingsStore, skillManager))
            add(subagentProfileListTool(settingsStore))
            add(subagentProfileUpsertTool(settingsStore))
            add(subagentProfileDeleteTool(settingsStore))
            // MCP config tools — deliberately EXCLUDING mcp_set_tool_approval (tool authorization).
            val isMcpUnattended: () -> Boolean = {
                me.rerere.rikkahub.data.ai.tools.isMcpControlUnattended(invocationContext)
            }
            add(mcpListTool(settingsStore, mcpManager, callerAssistantId))
            add(mcpGetTool(settingsStore, mcpManager, callerAssistantId))
            add(mcpAddTool(settingsStore, mcpManager, callerAssistantId, isMcpUnattended))
            add(mcpUpdateTool(settingsStore, mcpManager, callerAssistantId, isMcpUnattended))
            add(mcpDeleteTool(settingsStore, mcpManager, callerAssistantId))
            add(mcpSetEnabledTool(settingsStore, mcpManager, callerAssistantId, isMcpUnattended))
            add(mcpTestTool(settingsStore, mcpManager, callerAssistantId, isMcpUnattended))
            add(mcpListToolsTool(settingsStore, callerAssistantId))
            // Ensure ask_user is available for clarifying ambiguous configuration choices.
            addAll(localTools.getTools(listOf(LocalToolOption.AskUser), invocationContext))
        }
        return raw.distinctBy { it.name }.map { tool ->
            if (tool.needsApproval == null && ToolApprovalDefaults.requiresApproval(tool.name)) {
                tool.copy(needsApproval = { true })
            } else {
                tool
            }
        }
    }
}
