package me.rerere.rikkahub.ui.components.rikkaui

/**
 * Parses numeric style props (spacing, icon size, etc.) while treating NaN/Infinity and
 * non-numeric strings as absent so callers fall back to their default instead of emitting
 * `NaN.dp` (which Compose silently lays out as zero).
 */
internal fun parseFiniteStyleFloat(v: Any?): Float? = when (v) {
    is Number -> v.toFloat().takeIf { it.isFinite() }
    is String -> v.trim().toFloatOrNull()?.takeIf { it.isFinite() }
    else -> null
}
