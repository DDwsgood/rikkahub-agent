package me.rerere.rikkahub.data.ai.approval

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults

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
 *
 * The risk classification lives exclusively in [ToolApprovalDefaults] (fail-closed):
 * unclassified tools are sent to the reviewer rather than silently treated as low risk.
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
        if (ToolApprovalDefaults.isBaselinePublicWebRead(toolName, args)) {
            return ToolReviewResult.allow("baseline_web_read_auto_allowed")
        }
        if (!needsApproval && ToolApprovalDefaults.isOrdinaryWorkspaceFileCall(toolName, args)) {
            return ToolReviewResult.allow("ordinary_workspace_file_operation")
        }
        if (
            !needsApproval &&
            ToolApprovalDefaults.classify(toolName, args) == ToolApprovalDefaults.ToolApprovalClass.SAFE
        ) {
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

    private companion object {
        const val MAX_USER_INTENT_CHARS = 4_000
    }
}
