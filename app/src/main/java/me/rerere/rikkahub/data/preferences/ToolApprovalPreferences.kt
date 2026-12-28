package me.rerere.rikkahub.data.preferences

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.ai.approval.SystemOneConfiguration
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults

private const val TAG = "ToolApprovalPreferences"

private val Context.toolApprovalDataStore by preferencesDataStore(name = "tool_approval")

/** Raw preference key for the persistent "Always Allow" tool-name set. */
internal val TOOL_APPROVAL_ALWAYS_ALLOW_KEY = stringSetPreferencesKey("always_allow_tool_names")

/**
 * Explicit opt-in allowing provider-executed built-in server tools to be sent in MANUAL
 * approval mode. Defaults to false (fail closed): manual mode must not trigger remote
 * provider-side tool execution without the user's explicit acknowledgement, and built-in
 * search falls back to the locally approval-gated `search_web` tool instead.
 */
internal val ALLOW_BUILT_IN_SERVER_TOOLS_IN_MANUAL_KEY =
    booleanPreferencesKey("allow_builtin_server_tools_in_manual")

enum class ChatPermissionMode {
    MANUAL,
    AUTO_REVIEW,
    FULL_ACCESS;

    companion object {
        fun fromStored(value: String?, legacyYolo: Boolean): ChatPermissionMode {
            if (value == null) return if (legacyYolo) FULL_ACCESS else AUTO_REVIEW
            return entries.firstOrNull { it.name == value } ?: MANUAL
        }
    }
}

/**
 * True iff [toolName] may be persisted in the global "Always Allow" set. Runtime policy
 * ([ToolApprovalDefaults.NO_ALWAYS_ALLOW]) requires per-call confirmation for privileged tools
 * such as code_mode, mcp_add/update, skill install, and browser JS/cookie access; refusing them
 * at the write/read boundary prevents stale or externally-polluted grants from surfacing in
 * Settings or being picked up by any future caller.
 */
internal fun isAlwaysAllowEligible(toolName: String): Boolean =
    toolName.isNotBlank() && ToolApprovalDefaults.allowsAlwaysAllow(toolName)

/** Drops blank and NO_ALWAYS_ALLOW entries from a persisted Always Allow snapshot. */
internal fun sanitizeAlwaysAllowTools(stored: Set<String>): Set<String> =
    stored.filterTo(linkedSetOf<String>(), ::isAlwaysAllowEligible)

/**
 * Persistent tool-approval prefs. Two pieces:
 *
 * 1. **"Always Allow" allow-list** — per-tool grants that survive app restart until the
 *    user revokes them from Settings → Tool approvals. The HARDLINE floor still applies
 *    even with Always Allow granted. Tools in [ToolApprovalDefaults.NO_ALWAYS_ALLOW] are
 *    rejected on write and filtered on read (runtime enforcement is the second line of defense).
 *
 * 2. **"I AM STUPID" global auto-approve** — single boolean that, when true, treats every
 *    tool as pre-approved across every conversation and every surface (in-app, Telegram,
 *    cron). HARDLINE STILL APPLIES — there is no override for that. This is the user's
 *    explicit "I trust the agent fully, stop asking me" escape hatch. Surfaced as a
 *    bright-red toggle behind a confirm dialog because it's a live foot-gun.
 *
 * The companion in-memory "Allow for this chat" allow-list lives in
 * [me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList] and resets on /new or app
 * process restart.
 */
class ToolApprovalPreferences private constructor(
    private val store: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.toolApprovalDataStore)

    private val K_ALWAYS_ALLOW = TOOL_APPROVAL_ALWAYS_ALLOW_KEY
    private val K_GLOBAL_YOLO = booleanPreferencesKey("global_auto_approve_yolo")
    private val K_PERMISSION_MODE = stringPreferencesKey("chat_permission_mode")
    private val K_ALLOW_BUILT_IN_SERVER_TOOLS_IN_MANUAL =
        ALLOW_BUILT_IN_SERVER_TOOLS_IN_MANUAL_KEY
    private val K_SYSTEMONE_ENDPOINT = stringPreferencesKey("systemone_endpoint")
    private val K_SYSTEMONE_MODEL = stringPreferencesKey("systemone_model")
    private val K_SYSTEMONE_API_KEY = stringPreferencesKey("systemone_api_key")

    // The old chat-model UUID and chat-provider credentials are never read for SystemOne review.
    internal val decisionModelFlow: Flow<SystemOneConfiguration?> = store.data.map {
        SystemOneConfiguration.create(
            endpoint = it[K_SYSTEMONE_ENDPOINT].orEmpty(),
            model = it[K_SYSTEMONE_MODEL].orEmpty(),
            apiKey = it[K_SYSTEMONE_API_KEY].orEmpty(),
        )
    }

    internal suspend fun currentDecisionModel(): SystemOneConfiguration? = decisionModelFlow.first()

    internal suspend fun setDecisionModel(config: SystemOneConfiguration?) {
        store.edit {
            if (config == null) {
                it.remove(K_SYSTEMONE_ENDPOINT)
                it.remove(K_SYSTEMONE_MODEL)
                it.remove(K_SYSTEMONE_API_KEY)
            } else {
                it[K_SYSTEMONE_ENDPOINT] = config.endpoint.toString()
                it[K_SYSTEMONE_MODEL] = config.model
                it[K_SYSTEMONE_API_KEY] = config.apiKey
            }
        }
    }

    // Unified 3-tier permission system: all tools (including workspace tools) share the global
    // Always Allow store; ineligible NO_ALWAYS_ALLOW entries are filtered on every read.
    val alwaysAllowFlow: Flow<Set<String>> = store.data.map {
        sanitizeAlwaysAllowTools(it[K_ALWAYS_ALLOW].orEmpty())
    }

    /** Global ordinary-chat permission mode. Existing YOLO users migrate to FULL_ACCESS. */
    val permissionModeFlow: Flow<ChatPermissionMode> = store.data.map {
        ChatPermissionMode.fromStored(it[K_PERMISSION_MODE], it[K_GLOBAL_YOLO] ?: false)
    }

    /** Live flow of the legacy "I AM STUPID" switch, backed by the three-mode setting. */
    val globalYoloFlow: Flow<Boolean> = permissionModeFlow.map { it == ChatPermissionMode.FULL_ACCESS }

    /**
     * Explicit user consent for provider-executed built-in server tools in MANUAL mode.
     * Missing/legacy store values default to false (fail closed). Independent of the local
     * tool permission mode and allow-lists.
     */
    val allowBuiltInServerToolsInManualFlow: Flow<Boolean> = store.data.map {
        it[K_ALLOW_BUILT_IN_SERVER_TOOLS_IN_MANUAL] ?: false
    }

    suspend fun current(): Set<String> = alwaysAllowFlow.first()

    suspend fun currentPermissionMode(): ChatPermissionMode = permissionModeFlow.first()

    suspend fun currentAllowBuiltInServerToolsInManual(): Boolean =
        allowBuiltInServerToolsInManualFlow.first()

    suspend fun setAllowBuiltInServerToolsInManual(enabled: Boolean) {
        store.edit { it[K_ALLOW_BUILT_IN_SERVER_TOOLS_IN_MANUAL] = enabled }
    }

    suspend fun setPermissionMode(mode: ChatPermissionMode) {
        store.edit {
            it[K_PERMISSION_MODE] = mode.name
            it[K_GLOBAL_YOLO] = mode == ChatPermissionMode.FULL_ACCESS
        }
    }

    /** Snapshot read of the YOLO flag. Used by the per-call auto-approval check. */
    suspend fun currentYolo(): Boolean = currentPermissionMode() == ChatPermissionMode.FULL_ACCESS

    suspend fun setYolo(enabled: Boolean) {
        // Turning the shortcut off must not silently demote an AUTO_REVIEW user to MANUAL.
        setPermissionMode(if (enabled) ChatPermissionMode.FULL_ACCESS else ChatPermissionMode.AUTO_REVIEW)
    }

    suspend fun grantAlways(toolName: String) {
        if (!isAlwaysAllowEligible(toolName)) {
            runCatching {
                Log.w(TAG, "refusing to persist always-allow-ineligible tool '$toolName'")
            }
            return
        }
        store.edit { prefs ->
            // Also strip any legacy ineligible entries while performing a legitimate write.
            val existing = sanitizeAlwaysAllowTools(prefs[K_ALWAYS_ALLOW].orEmpty())
            prefs[K_ALWAYS_ALLOW] = existing + toolName
        }
    }

    suspend fun revoke(toolName: String) {
        store.edit { prefs ->
            prefs[K_ALWAYS_ALLOW] =
                sanitizeAlwaysAllowTools(prefs[K_ALWAYS_ALLOW].orEmpty()) - toolName
        }
    }

    suspend fun revokeAll() {
        store.edit { it.remove(K_ALWAYS_ALLOW) }
    }

    internal companion object {
        internal fun createForTest(dataStore: DataStore<Preferences>): ToolApprovalPreferences =
            ToolApprovalPreferences(dataStore)
    }
}
