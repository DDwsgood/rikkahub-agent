package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import me.rerere.rikkahub.R

/**
 * Text draft paired with the last authoritative external value it was synced from.
 *
 * - While unfocused, external updates always replace the draft.
 * - While focused, an untouched draft still follows external updates so an async settings
 *   refresh can never be overwritten by stale text on blur.
 * - A dirty draft is preserved while the user types, but the baseline still advances to the
 *   external value so blur compares against the real persisted state.
 */
internal data class DraftTextState(
    val text: String,
    val baseline: String,
    val focused: Boolean = false,
) {
    val isDirty: Boolean get() = text != baseline

    fun onEdit(next: String): DraftTextState = copy(text = next)

    fun onFocusChanged(focused: Boolean): DraftTextState = copy(focused = focused)

    fun syncExternal(external: String): DraftTextState {
        if (external == baseline) return this
        return copy(
            text = if (!focused || !isDirty) external else text,
            baseline = external,
        )
    }
}

internal data class IntDraftResolution(val text: String, val commit: Int?)

/**
 * Normalize an integer draft on focus loss. Invalid/empty input reverts, out-of-range values
 * clamp, and no commit is emitted when the normalized value already matches [externalValue].
 */
internal fun resolveIntDraft(
    rawText: String,
    externalValue: Int,
    range: IntRange = 0..Int.MAX_VALUE,
): IntDraftResolution {
    val raw = rawText.toIntOrNull()
    if (raw == null) return IntDraftResolution(externalValue.toString(), null)
    val clamped = raw.coerceIn(range.first, range.last)
    return IntDraftResolution(
        text = clamped.toString(),
        commit = clamped.takeIf { it != externalValue },
    )
}

internal fun filterMaxTokensInput(raw: String): String =
    raw.filter(Char::isDigit).take(7)

internal fun parseMaxTokensInput(text: String): Int? =
    if (text.isBlank()) null else text.toIntOrNull()?.takeIf { it > 0 }

internal data class MaxTokensDraftResolution(
    val text: String,
    val commit: Boolean,
    val value: Int?,
)

internal fun resolveMaxTokensDraft(rawText: String, externalValue: Int?): MaxTokensDraftResolution {
    val normalized = parseMaxTokensInput(rawText)
    return MaxTokensDraftResolution(
        text = normalized?.toString().orEmpty(),
        commit = normalized != externalValue,
        value = normalized,
    )
}

/**
 * Parse a user-entered decimal number, accepting both '.' and ',' as the decimal separator.
 *
 * Input is trimmed at both ends. Only an optional leading sign, ASCII digits and at most one
 * decimal separator are accepted, so grouped input such as "1,234,567" or "1 234" is rejected
 * instead of being misread as a thousands-separated number. A single comma is always treated
 * as the decimal separator (e.g. "1,234" means 1.234), matching comma-decimal keyboard layouts.
 * Returns null for empty, malformed or non-finite input.
 */
internal fun parseDecimalOrNull(raw: String): Float? {
    val normalized = normalizeDecimal(raw) ?: return null
    return normalized.toFloatOrNull()?.takeIf { it.isFinite() }
}

/** Double counterpart of [parseDecimalOrNull], for higher-precision decimal settings. */
internal fun parseDecimalDoubleOrNull(raw: String): Double? {
    val normalized = normalizeDecimal(raw) ?: return null
    return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
}

private fun normalizeDecimal(raw: String): String? {
    val text = raw.trim { it.isWhitespace() || Character.isSpaceChar(it) }
    if (text.isEmpty()) return null

    var index = 0
    var negative = false
    when (text[0]) {
        '+' -> index = 1
        '-' -> {
            negative = true
            index = 1
        }
    }
    if (index >= text.length) return null

    val result = StringBuilder(text.length + 2)
    if (negative) result.append('-')
    var seenSeparator = false
    var digits = 0
    for (i in index until text.length) {
        val c = text[i]
        when {
            c in '0'..'9' -> {
                result.append(c)
                digits++
            }
            (c == '.' || c == ',') && !seenSeparator -> {
                seenSeparator = true
                if (digits == 0) result.append('0')
                result.append('.')
            }
            else -> return null
        }
    }
    if (digits == 0) return null
    if (result[result.length - 1] == '.') result.append('0')
    return result.toString()
}

internal data class DecimalDraftResolution(val text: String, val commit: Float?)

internal data class NullableDecimalDraftResolution(
    val text: String,
    val hasCommit: Boolean,
    val commit: Double?,
)

/**
 * Resolve an optional decimal draft (e.g. a max-price limit) on focus loss.
 *
 * Blank input means clearing to null, invalid non-blank input reverts without committing, and
 * valid input yields a candidate only when it differs from [externalValue]. [text] is always
 * the authoritative external text until the caller echoes an accepted value back.
 */
internal fun resolveNullableDecimalDraft(
    rawText: String,
    externalValue: Double?,
): NullableDecimalDraftResolution {
    val externalText = externalValue?.toString().orEmpty()
    val blank = rawText.all { it.isWhitespace() || Character.isSpaceChar(it) }
    if (blank) {
        return NullableDecimalDraftResolution(
            text = externalText,
            hasCommit = externalValue != null,
            commit = null,
        )
    }
    val parsed = parseDecimalDoubleOrNull(rawText) ?: return NullableDecimalDraftResolution(
        text = externalText,
        hasCommit = false,
        commit = null,
    )
    return NullableDecimalDraftResolution(
        text = externalText,
        hasCommit = parsed != externalValue,
        commit = parsed,
    )
}

/**
 * Normalize a decimal draft on focus loss. Comma and dot decimal separators are accepted.
 * Non-finite/invalid input reverts, values clamp into [range], and no commit is emitted when
 * the clamped value already matches [externalValue].
 */
internal fun resolveDecimalDraft(
    rawText: String,
    externalValue: Float,
    range: ClosedFloatingPointRange<Float>,
): DecimalDraftResolution {
    val raw = parseDecimalOrNull(rawText)
    if (raw == null || !raw.isFinite()) {
        return DecimalDraftResolution(externalValue.toString(), null)
    }
    val clamped = raw.coerceIn(range.start, range.endInclusive)
    return DecimalDraftResolution(
        text = clamped.toString(),
        commit = clamped.takeIf { it != externalValue },
    )
}

/**
 * Numeric text field with a local draft buffer so clearing/backspacing works, out-of-range
 * values are clamped on focus loss / IME Done, and negatives are never accepted.
 */
@Composable
fun IntDraftField(
    value: Int,
    onCommit: (Int) -> Unit,
    modifier: Modifier = Modifier,
    range: IntRange = 0..9_999,
    label: String? = null,
    maxDigits: Int = 6,
    enabled: Boolean = true,
) {
    var draft by remember {
        mutableStateOf(DraftTextState(value.toString(), value.toString()))
    }
    val focusManager = LocalFocusManager.current
    val parsed = draft.text.toIntOrNull()
    val inRange = draft.text.isEmpty() || (parsed != null && parsed in range)

    LaunchedEffect(value) {
        draft = draft.syncExternal(value.toString())
    }

    OutlinedTextField(
        value = draft.text,
        onValueChange = { new ->
            val filtered = new.filter(Char::isDigit).take(maxDigits)
            draft = draft.onEdit(filtered)
            val next = filtered.toIntOrNull()
            if (next != null && next in range && next != value) {
                onCommit(next)
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .onFocusChanged { state ->
                val wasFocused = draft.focused
                var updated = draft
                if (wasFocused && !state.isFocused) {
                    // Reconcile with the latest external value before committing on blur so an
                    // untouched draft cannot overwrite an async update that has not yet reached
                    // the LaunchedEffect sync.
                    updated = updated.syncExternal(value.toString())
                    val resolution = resolveIntDraft(updated.text, value, range)
                    // Keep showing the authoritative value until an accepted value is echoed back.
                    updated = updated.copy(text = value.toString())
                    resolution.commit?.let(onCommit)
                }
                draft = updated.onFocusChanged(state.isFocused)
            },
        label = label?.let { { Text(it) } },
        isError = !inRange,
        supportingText = if (!inRange) {
            { Text(stringResource(R.string.common_number_range_error, range.first, range.last)) }
        } else null,
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
    )
}
