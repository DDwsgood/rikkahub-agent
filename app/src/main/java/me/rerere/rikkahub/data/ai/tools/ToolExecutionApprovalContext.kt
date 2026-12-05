package me.rerere.rikkahub.data.ai.tools

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Carries whether the currently executing top-level tool invocation was explicitly
 * approved by the user in this turn ([ToolApprovalState.Approved]) and whether the
 * active permission mode (`AUTO_REVIEW` / `FULL_ACCESS`) permits unobstructed inner
 * tool execution inside `code_mode`.
 *
 * Used by composite tools (`batch`, `code_mode`) to enforce inner-tool approval rules
 * without weakening [HardlineCommandGuard] or manual-mode approval prompts.
 */
class ToolExecutionApprovalContext(
    val approvedByUser: Boolean,
    val allowCodeModeInnerTools: Boolean = false,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolExecutionApprovalContext>
}
