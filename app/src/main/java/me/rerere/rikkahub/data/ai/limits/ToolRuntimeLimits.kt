package me.rerere.rikkahub.data.ai.limits

import me.rerere.rikkahub.data.preferences.TermuxDefaults

/**
 * Fixed app-wide tool execution limits that span all tool families (not just Termux).
 *
 * Tool calls have no generation-loop wall-clock timeout; individual tools may enforce their
 * own operation-specific timeouts. The per-turn tool-step cap is intentionally fixed at 0
 * (unlimited) so long tasks/conversations are never artificially truncated; runaway loops are
 * bounded by the identical-call loop guard, hardline command guard, user Stop, and cancellation.
 * There is no user-configurable setting for it (the legacy Termux preference/UI entry was
 * removed to avoid implying false configurability).
 */
object ToolRuntimeLimits {
    const val maxToolSteps: Int = TermuxDefaults.DEFAULT_MAX_TOOL_STEPS
}
