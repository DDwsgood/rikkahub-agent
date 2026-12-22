package me.rerere.rikkahub.ui.pages.setting

/**
 * Result of normalising a timeout text field when it loses focus.
 *
 * [displayText] is always the canonical text to show in the field; [valueToCommit] is null
 * when the field already matches the persisted value (including when an out-of-range input
 * clamps back onto the current boundary value).
 */
internal data class TimeoutInputCommit(
    val displayText: String,
    val valueToCommit: Long?,
)

/**
 * Resolves a timeout input on focus loss.
 *
 * The persisted value is clamped by the repository, so a value outside the supported range
 * may clamp to the SAME value that is already current. In that case no commit is needed
 * (and no StateFlow change will arrive to reset the `remember(currentValue)` buffer), so the
 * caller must still restore the canonical text itself.
 */
internal fun resolveTimeoutInputOnFocusLost(
    text: String,
    currentValue: Long,
    normalize: (Long) -> Long,
): TimeoutInputCommit {
    val parsed = text.trim().toLongOrNull()
        ?: return TimeoutInputCommit(displayText = currentValue.toString(), valueToCommit = null)
    val canonical = normalize(parsed)
    if (canonical == currentValue) {
        return TimeoutInputCommit(displayText = currentValue.toString(), valueToCommit = null)
    }
    return TimeoutInputCommit(displayText = canonical.toString(), valueToCommit = canonical)
}

/**
 * Converts a display-unit value into milliseconds, clamps it, and converts the clamped value
 * back into the display unit. Saturating multiplication avoids overflow for extreme input.
 */
internal fun clampTimeoutDisplayValue(
    value: Long,
    unitMs: Long,
    clampMs: (Long) -> Long,
): Long {
    val millis = if (unitMs > 0L && value > Long.MAX_VALUE / unitMs) {
        Long.MAX_VALUE
    } else {
        value * unitMs
    }
    return clampMs(millis) / unitMs
}
