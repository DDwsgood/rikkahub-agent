package me.rerere.rikkahub.data.ai.approval

import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.preferences.ChatPermissionMode

/**
 * Shared, side-effect-free approval decision core used by every tool execution entry point:
 * GenerationLoop (interactive turns), LocalTools.automationTools (workflow/cron direct actions),
 * ChatService fast-path/rerun checks and CodeMode inner tool dispatch.
 *
 * The classification itself lives solely in [ToolApprovalDefaults]; this object only applies
 * the permission-mode semantics on top of it and keeps the fail-closed default consistent:
 * an unreviewed / unknown tool needs approval in MANUAL and AUTO_REVIEW, NO_ALWAYS_ALLOW tools
 * always require fresh human confirmation outside FULL_ACCESS / unattended headless runs.
 */
object ToolApprovalDecision {

    /**
     * Decide whether a tool call may auto-execute under [mode]. [review] is the AUTO_REVIEW
     * decision when one was produced; [effectiveNeedsApproval] is the tool/argument-aware flag
     * from the caller; [autoApproved] captures user allow-list grants / unattended auto-approval.
     */
    fun evaluateInteractive(
        mode: ChatPermissionMode?,
        toolName: String,
        args: JsonObject?,
        review: ToolReviewResult?,
        effectiveNeedsApproval: Boolean,
        autoApproved: Boolean,
    ): ToolReviewResult {
        val noAlwaysAllow = toolName in ToolApprovalDefaults.NO_ALWAYS_ALLOW
        if (mode == ChatPermissionMode.FULL_ACCESS) {
            // ask_user is a human-input request, not a permission gate: it must still pause
            // whenever an interactive surface exists (headless autoApproved remains allowed).
            if (toolName == "ask_user" && !autoApproved) {
                return ToolReviewResult.askUser("ask_user_requires_input")
            }
            if (review != null && review.action != ToolReviewAction.ALLOW) return review
            return ToolReviewResult.allow("full_access")
        }
        if (mode == null) {
            if (review != null) {
                if (review.action != ToolReviewAction.ALLOW) return review
                if (noAlwaysAllow) return ToolReviewResult.askUser("requires_explicit_user_approval")
                return review
            }
            val requiresApproval = effectiveNeedsApproval ||
                ToolApprovalDefaults.requiresHumanApprovalInManual(toolName, args)
            return if (!requiresApproval || autoApproved) {
                ToolReviewResult.allow("unattended_auto_approved")
            } else {
                ToolReviewResult.askUser("approval_required")
            }
        }
        // Interactive non-full access: CRITICAL tools are per-call human confirmation only.
        if (noAlwaysAllow) {
            return ToolReviewResult.askUser("requires_explicit_user_approval")
        }
        if (mode == ChatPermissionMode.MANUAL) {
            if (review != null && review.action != ToolReviewAction.ALLOW) return review
            val requiresApproval = effectiveNeedsApproval ||
                ToolApprovalDefaults.requiresHumanApprovalInManual(toolName, args)
            return if (!requiresApproval || autoApproved) {
                ToolReviewResult.allow("manual_allowed")
            } else {
                ToolReviewResult.askUser("manual_approval_required")
            }
        }
        // AUTO_REVIEW: a review verdict is authoritative for non-CRITICAL tools; if no review
        // was produced (e.g. human-input tools) fall back to the same fail-closed manual rule.
        if (review != null) return review
        val requiresApproval = effectiveNeedsApproval ||
            ToolApprovalDefaults.requiresHumanApprovalInManual(toolName, args)
        return if (!requiresApproval || autoApproved) {
            ToolReviewResult.allow("auto_review_no_review")
        } else {
            ToolReviewResult.askUser("review_required")
        }
    }

    /**
     * Automation / workflow / cron direct-action decision. There is no interactive prompt, so
     * anything requiring user approval fails closed. AUTO_REVIEW may consult the decision model
     * for non-CRITICAL tools; CRITICAL tools always fail closed.
     */
    suspend fun evaluateNonInteractive(
        mode: ChatPermissionMode,
        toolName: String,
        args: JsonObject?,
        toolNeedsApproval: Boolean,
        autoApproved: Boolean = false,
        review: (suspend () -> ToolReviewResult)? = null,
    ): ToolReviewResult {
        val effectiveNeedsApproval = toolNeedsApproval ||
            ToolApprovalDefaults.requiresApproval(toolName, args)
        val reviewResult = if (
            mode == ChatPermissionMode.AUTO_REVIEW &&
            toolName !in ToolApprovalDefaults.NO_ALWAYS_ALLOW &&
            review != null
        ) {
            review()
        } else {
            null
        }
        return evaluateInteractive(
            mode = mode,
            toolName = toolName,
            args = args,
            review = reviewResult,
            effectiveNeedsApproval = effectiveNeedsApproval,
            autoApproved = autoApproved,
        )
    }

    /**
     * Shared CodeMode inner-tool gate. An outer script approval must not silently grant
     * NO_ALWAYS_ALLOW nested tools: those require direct per-call confirmation (or FULL_ACCESS /
     * truly unattended headless execution).
     */
    fun isCodeModeInnerToolAllowed(
        toolName: String,
        args: JsonObject?,
        needsApproval: Boolean,
        approvedByUser: Boolean,
        allowCodeModeInnerTools: Boolean,
        isHeadless: Boolean,
        isInnerToolAutoApproved: (String) -> Boolean,
    ): Boolean {
        val effectiveNeedsApproval = needsApproval ||
            ToolApprovalDefaults.requiresApproval(toolName, args)
        if (!effectiveNeedsApproval) return true
        if (allowCodeModeInnerTools) return true
        if (isHeadless) return true
        if (toolName in ToolApprovalDefaults.NO_ALWAYS_ALLOW) return false
        return approvedByUser || isInnerToolAutoApproved(toolName)
    }
}
