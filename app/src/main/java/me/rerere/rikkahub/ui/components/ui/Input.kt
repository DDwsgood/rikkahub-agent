package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.KeyboardType

@Composable
fun <T : Number> OutlinedNumberInput(
    value: T,
    onValueChange: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors()
) {
    var draft by remember {
        mutableStateOf(DraftTextState(value.toString(), value.toString()))
    }
    LaunchedEffect(value) {
        draft = draft.syncExternal(value.toString())
    }
    OutlinedTextField(
        modifier = modifier.onFocusChanged { state ->
            if (draft.focused && !state.isFocused) {
                val blur = resolveNumberBlur(draft, value)
                draft = blur.draft
                blur.commit?.let(onValueChange)
            } else {
                draft = draft.onFocusChanged(state.isFocused)
            }
        },
        value = draft.text,
        onValueChange = { newValue ->
            draft = draft.onEdit(newValue)
            parseNumberInput(value, newValue)?.takeIf { it != value }?.let(onValueChange)
        },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = value.numberKeyboardType()),
        isError = parseNumberInput(value, draft.text) == null,
        colors = colors
    )
}

@Composable
fun <T : Number> NumberInput(
    value: T,
    onValueChange: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    colors: TextFieldColors = TextFieldDefaults.colors()
) {
    var draft by remember {
        mutableStateOf(DraftTextState(value.toString(), value.toString()))
    }
    LaunchedEffect(value) {
        draft = draft.syncExternal(value.toString())
    }
    TextField(
        modifier = modifier.onFocusChanged { state ->
            if (draft.focused && !state.isFocused) {
                val blur = resolveNumberBlur(draft, value)
                draft = blur.draft
                blur.commit?.let(onValueChange)
            } else {
                draft = draft.onFocusChanged(state.isFocused)
            }
        },
        value = draft.text,
        onValueChange = { newValue ->
            draft = draft.onEdit(newValue)
            parseNumberInput(value, newValue)?.takeIf { it != value }?.let(onValueChange)
        },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = value.numberKeyboardType()),
        isError = parseNumberInput(value, draft.text) == null,
        colors = colors
    )
}

private fun <T : Number> T.numberKeyboardType(): KeyboardType =
    if (this is Float || this is Double) KeyboardType.Decimal else KeyboardType.Number

internal data class NumberDraftResolution<T : Number>(val text: String, val commit: T?)

/**
 * Resolve a number draft on focus loss without assuming the caller accepts [commit].
 *
 * [text] is always the authoritative external text. The parsed value is only displayed after
 * the caller echoes an accepted (or clamped) value back through [DraftTextState.syncExternal];
 * if the callback rejects the value, the field immediately falls back to [value].
 */
internal fun <T : Number> resolveNumberDraft(value: T, rawText: String): NumberDraftResolution<T> {
    val externalText = value.toString()
    val parsed = parseNumberInput(value, rawText)
        ?: return NumberDraftResolution(externalText, null)
    return NumberDraftResolution(
        text = externalText,
        commit = parsed.takeIf { it != value },
    )
}

internal data class NumberBlurResolution<T : Number>(
    val draft: DraftTextState,
    val commit: T?,
)

/**
 * Full blur transition for shared number inputs: reconcile against the latest external value,
 * resolve the edited text, and keep showing the external value until an accepted value is
 * echoed back by the caller.
 */
internal fun <T : Number> resolveNumberBlur(
    draft: DraftTextState,
    value: T,
): NumberBlurResolution<T> {
    val synced = draft.syncExternal(value.toString())
    val resolution = resolveNumberDraft(value, synced.text)
    return NumberBlurResolution(
        draft = synced.copy(text = resolution.text).onFocusChanged(false),
        commit = resolution.commit,
    )
}

@Suppress("UNCHECKED_CAST")
internal fun <T : Number> parseNumberInput(value: T, text: String): T? = when (value) {
    is Int -> text.toIntOrNull() as T?
    is Float -> parseDecimalOrNull(text) as T?
    is Double -> parseDecimalDoubleOrNull(text) as T?
    else -> null
}
