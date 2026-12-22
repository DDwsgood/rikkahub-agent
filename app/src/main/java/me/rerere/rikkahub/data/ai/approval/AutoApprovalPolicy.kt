package me.rerere.rikkahub.data.ai.approval

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.files.WorkspacePublicExport

enum class ToolReviewAction {
    ALLOW,
    ASK_USER,
}

data class ToolReviewRequest(
    val toolName: String,
    val args: JsonObject,
    val userIntent: String,
)

data class ToolReviewResult(
    val action: ToolReviewAction,
    val reason: String,
) {
    companion object {
        fun allow(reason: String) = ToolReviewResult(ToolReviewAction.ALLOW, reason)
        fun askUser(reason: String) = ToolReviewResult(ToolReviewAction.ASK_USER, reason)
    }
}

/**
 * Lightweight approval policy for ordinary chat. Static rules only fast-path operations whose
 * scope is visible locally; the decision model handles everything else that can affect privacy,
 * the network, shared storage, or important device state.
 */
class AutoApprovalPolicy(
    private val modelReviewer: suspend (ToolReviewRequest) -> ToolReviewResult,
) {
    suspend fun review(
        toolName: String,
        args: JsonObject,
        needsApproval: Boolean,
        userIntent: String,
    ): ToolReviewResult {
        // A script can compute different arguments at runtime. A model verdict on the
        // wrapper is not a grant for the side effects of arbitrary nested calls.
        if (needsApproval && (toolName == "code_mode" || toolName == "eval_javascript")) {
            return ToolReviewResult.askUser("script_requires_approval")
        }
        // NO_ALWAYS_ALLOW tools are per-call human confirmation surfaces. A model
        // reviewer verdict must never turn one of these into an automatic execution,
        // regardless of how benign the arguments look or what the user intent says.
        if (toolName in ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
            return ToolReviewResult.askUser("requires_explicit_user_approval")
        }
        if (isBaselinePublicWebRead(toolName, args)) {
            return ToolReviewResult.allow("baseline_web_read_auto_allowed")
        }
        if (!needsApproval && isOrdinaryWorkspaceFileCall(toolName, args)) {
            return ToolReviewResult.allow("ordinary_workspace_file_operation")
        }
        if (!needsApproval && toolName !in ALWAYS_REVIEWED_TOOLS && ALWAYS_REVIEWED_PREFIXES.none(toolName::startsWith)) {
            return ToolReviewResult.allow("locally_scoped_low_risk_tool")
        }
        return try {
            modelReviewer(ToolReviewRequest(toolName, args, userIntent.take(MAX_USER_INTENT_CHARS)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ToolReviewResult.askUser("decision_model_failed")
        }
    }

    private fun isBaselinePublicWebRead(toolName: String, args: JsonObject): Boolean {
        if (toolName !in BASELINE_WEB_READ_AUTO_ALLOWED_TOOLS) return false
        if (containsSensitiveMaterial(args)) return false
        if (toolName == "web_fetch") {
            val method = (args["method"] as? JsonPrimitive)?.contentOrNull?.trim()?.uppercase()
            if (method != null && method.isNotEmpty() && method !in SAFE_WEB_FETCH_METHODS) return false
            val body = (args["body"] as? JsonPrimitive)?.contentOrNull
            if (!body.isNullOrBlank()) return false
        }
        return true
    }

    private fun isOrdinaryWorkspaceFileCall(toolName: String, args: JsonObject): Boolean {
        if (toolName !in WORKSPACE_FILE_TOOLS || containsSensitiveMaterial(args)) return false
        val paths = me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolTargetPaths(toolName, args)
            ?: return false
        if (paths.isEmpty()) return false
        return paths.all { normalized ->
            if (SENSITIVE_PATH_REGEX.containsMatchIn(normalized)) return@all false
            WORKSPACE_ROOTS.any { normalized == it || normalized.startsWith("$it/") }
        }
    }

    private fun containsSensitiveMaterial(element: JsonElement): Boolean = when (element) {
        is JsonObject -> element.any { (key, value) ->
            SENSITIVE_KEY_REGEX.containsMatchIn(key) || containsSensitiveMaterial(value)
        }
        is JsonArray -> element.any(::containsSensitiveMaterial)
        is JsonPrimitive -> element.contentOrNull?.let { value ->
            SENSITIVE_PATH_REGEX.containsMatchIn(value) || PRIVATE_KEY_REGEX.containsMatchIn(value)
        } == true
        else -> false
    }

    private companion object {
        const val MAX_USER_INTENT_CHARS = 4_000
        val SAFE_WEB_FETCH_METHODS = setOf("GET", "HEAD")
        val BASELINE_WEB_READ_AUTO_ALLOWED_TOOLS = setOf(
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
        val WORKSPACE_FILE_TOOLS = setOf(
            "workspace_read_file",
            "workspace_write_file",
            "workspace_edit_file",
            "workspace_read_folder",
            "workspace_create_folder",
        )
        val WORKSPACE_ROOTS = setOf("/workspace", "/tmp")
        val ALWAYS_REVIEWED_TOOLS = setOf(
            "web_fetch", // GET/HEAD without body fast-path in isBaselinePublicWebRead; POST/body always reviewed.
            "termux_run_command",
            "get_location",
            "list_contacts",
            "search_contacts",
            "list_sms_inbox",
            "search_sms",
            "clipboard_tool",
            "get_telephony_info",
            "list_active_notifications",
            "list_recent_notifications",
            "recent_chats",
            "conversation_search",
            "read_window_tree",
        )
        val ALWAYS_REVIEWED_PREFIXES = setOf(
            "workspace_", // Only the argument-aware fast path can skip review for workspace tools.
            "browser_",   // Baseline read tools fast-path above; stateful browser writes & cookies always reviewed.
            "mcp__",
            "telegram_",
            "share",
        )
        val SENSITIVE_KEY_REGEX = Regex(
            "(?:pass(?:word)?|secret|token|credential|cookie|authorization|api[_-]?key|private[_-]?key)",
            RegexOption.IGNORE_CASE,
        )
        val SENSITIVE_PATH_REGEX = Regex(
            "(?:^|[/\\\\])(?:\\.env(?:\\..*)?|id_(?:rsa|dsa|ecdsa|ed25519)|credentials?|secrets?|\\.ssh|\\.gnupg)(?:$|[/\\\\])",
            RegexOption.IGNORE_CASE,
        )
        val PRIVATE_KEY_REGEX = Regex("-----BEGIN (?:[A-Z ]+)?PRIVATE KEY-----")
    }
}
