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
            val wasFocused = draft.focused
            var updated = draft
            if (wasFocused && !state.isFocused) {
                updated = updated.syncExternal(value.toString())
                val resolution = resolveNumberDraft(value, updated.text)
                updated = updated.copy(text = resolution.text)
                resolution.commit?.let(onValueChange)
            }
            draft = updated.onFocusChanged(state.isFocused)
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
            val wasFocused = draft.focused
            var updated = draft
            if (wasFocused && !state.isFocused) {
                updated = updated.syncExternal(value.toString())
                val resolution = resolveNumberDraft(value, updated.text)
                updated = updated.copy(text = resolution.text)
                resolution.commit?.let(onValueChange)
            }
            draft = updated.onFocusChanged(state.isFocused)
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
 * Normalize a number draft on focus loss. Invalid/empty input reverts to [value]; valid input
 * is canonicalized and committed only when it differs from [value].
 */
internal fun <T : Number> resolveNumberDraft(value: T, rawText: String): NumberDraftResolution<T> {
    val parsed = parseNumberInput(value, rawText)
    if (parsed == null) return NumberDraftResolution(value.toString(), null)
    return NumberDraftResolution(
        text = parsed.toString(),
        commit = parsed.takeIf { it != value },
    )
}

@Suppress("UNCHECKED_CAST")
internal fun <T : Number> parseNumberInput(value: T, text: String): T? = when (value) {
    is Int -> text.toIntOrNull() as T?
    is Float -> parseDecimalOrNull(text) as T?
    is Double -> parseDecimalDoubleOrNull(text) as T?
    else -> null
}
