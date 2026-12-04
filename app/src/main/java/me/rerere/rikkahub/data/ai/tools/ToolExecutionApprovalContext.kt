package me.rerere.rikkahub.data.ai.tools

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Carries whether the currently executing top-level tool invocation was explicitly
 * approved by the user in this turn ([ToolApprovalState.Approved]).
 *
 * Used by composite tools (`batch`, `code_mode`) to enforce inner-tool approval rules
 * without weakening [ToolApprovalDefaults.NO_ALWAYS_ALLOW] or allowing dynamically
 * constructed JS calls to bypass approval prompts.
 */
class ToolExecutionApprovalContext(
    val approvedByUser: Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolExecutionApprovalContext>
}
