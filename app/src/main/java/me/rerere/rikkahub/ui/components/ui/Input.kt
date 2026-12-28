package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType

@Composable
fun <T : Number> OutlinedNumberInput(
    value: T,
    onValueChange: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: String = "",
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors()
) {
    var textFieldValue by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        modifier = modifier,
        value = textFieldValue,
        onValueChange = { newValue ->
            textFieldValue = newValue
            parseNumberInput(value, newValue)?.let(onValueChange)
        },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = value.numberKeyboardType()),
        isError = parseNumberInput(value, textFieldValue) == null,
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
    var textFieldValue by remember(value) { mutableStateOf(value.toString()) }
    TextField(
        modifier = modifier,
        value = textFieldValue,
        onValueChange = { newValue ->
            textFieldValue = newValue
            parseNumberInput(value, newValue)?.let(onValueChange)
        },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = value.numberKeyboardType()),
        isError = parseNumberInput(value, textFieldValue) == null,
        colors = colors
    )
}

private fun <T : Number> T.numberKeyboardType(): KeyboardType =
    if (this is Float || this is Double) KeyboardType.Decimal else KeyboardType.Number

@Suppress("UNCHECKED_CAST")
private fun <T : Number> parseNumberInput(value: T, text: String): T? {
    // Do not commit a live edit while a decimal separator is still waiting for digits; the
    // caller rebinds its text buffer from [value], which would otherwise snap "0." to "0.0".
    val trimmed = text.trimEnd { it.isWhitespace() || Character.isSpaceChar(it) }
    if (trimmed.endsWith('.') || trimmed.endsWith(',')) return null
    return when (value) {
        is Int -> text.toIntOrNull() as T?
        is Float -> parseDecimalOrNull(text) as T?
        is Double -> parseDecimalDoubleOrNull(text) as T?
        else -> null
    }
}
