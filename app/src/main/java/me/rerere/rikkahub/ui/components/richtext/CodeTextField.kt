package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlinx.coroutines.flow.drop
import me.rerere.highlight.CodeHighlighter
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.highlight.buildHighlightText
import me.rerere.rikkahub.ui.theme.AtomOneDarkPalette
import me.rerere.rikkahub.ui.theme.AtomOneLightPalette
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalDarkMode

/**
 * Inputs longer than this are shown as plain text. Highlighting runs on the main thread on every
 * text change (as an [OutputTransformation]), and long scripts with thousands of spans also slow
 * down text layout enough to freeze the UI. Matches the previous VisualTransformation cap.
 */
const val MAX_HIGHLIGHTED_LENGTH = 8_000

internal fun shouldHighlightCode(length: Int): Boolean =
    length in 1..MAX_HIGHLIGHTED_LENGTH

internal fun buildHighlightedCode(
    text: String,
    language: String,
    highlighter: CodeHighlighter,
    darkMode: Boolean,
): AnnotatedString? {
    if (!shouldHighlightCode(text.length)) return null
    val palette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
    return try {
        buildAnnotatedString {
            highlighter.highlight(text, language).forEach { token ->
                buildHighlightText(token, palette)
            }
        }
    } catch (e: Exception) {
        null
    }
}

/** Returns only span ranges fully inside [length], guarding against malformed token offsets. */
internal fun boundedHighlightStyles(
    highlighted: AnnotatedString,
    length: Int,
): List<AnnotatedString.Range<SpanStyle>> =
    highlighted.spanStyles.filter { range ->
        range.start >= 0 && range.end <= length && range.start <= range.end
    }

/**
 * Tracks the last text sent through the field so user input is not echoed back from the parent
 * value and an external value change replaces the field exactly once.
 */
internal class CodeTextFieldTextSync(initialValue: String) {
    private var lastSentValue = initialValue

    fun onExternalValue(newValue: String): String? {
        if (newValue == lastSentValue) return null
        lastSentValue = newValue
        return newValue
    }

    fun onUserInput(text: String): String? {
        if (text == lastSentValue) return null
        lastSentValue = text
        return text
    }
}

/**
 * Highlights the text of a text field as code. Text longer than [MAX_HIGHLIGHTED_LENGTH] is shown
 * unhighlighted.
 */
data class HighlightCodeOutputTransformation(
    val language: String,
    val highlighter: CodeHighlighter,
    val darkMode: Boolean,
) : OutputTransformation {
    override fun TextFieldBuffer.transformOutput() {
        if (!shouldHighlightCode(length)) return
        val highlighted = buildHighlightedCode(
            text = asCharSequence().toString(),
            language = language,
            highlighter = highlighter,
            darkMode = darkMode,
        ) ?: return
        // The tokens cover the text exactly, but don't add a style past the end if they don't.
        boundedHighlightStyles(highlighted, length).forEach { range ->
            addStyle(range.item, range.start, range.end)
        }
    }
}

/**
 * An outlined text field that edits [value] as code in [language], highlighted and in a monospace
 * font.
 *
 * [onValueChange] must update [value] right away (such as by setting a state): a [value] that
 * differs from the last text sent through it is treated as a change from outside, and replaces
 * the text in the field.
 */
@Composable
fun CodeTextField(
    value: String,
    onValueChange: (String) -> Unit,
    language: String,
    modifier: Modifier = Modifier,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.MultiLine(),
    textStyle: TextStyle = LocalTextStyle.current,
) {
    // Not rememberTextFieldState: it writes the whole text and its undo history to the saved
    // state, so long scripts/JSON bodies can throw TransactionTooLargeException when the app
    // goes to the background. The text is already persisted through onValueChange.
    val state = remember { TextFieldState(value) }
    val textSync = remember { CodeTextFieldTextSync(value) }
    val currentOnValueChange by rememberUpdatedState(onValueChange)

    LaunchedEffect(value) {
        textSync.onExternalValue(value)?.let { external ->
            state.setTextAndPlaceCursorAtEnd(external)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }
            .drop(1)
            .collect { text ->
                textSync.onUserInput(text)?.let { changed ->
                    currentOnValueChange(changed)
                }
            }
    }

    val highlighter = LocalCodeHighlighter.current
    val darkMode = LocalDarkMode.current
    val outputTransformation = remember(language, highlighter, darkMode) {
        HighlightCodeOutputTransformation(language, highlighter, darkMode)
    }

    OutlinedTextField(
        state = state,
        modifier = modifier,
        label = label?.let { { it() } },
        placeholder = placeholder,
        supportingText = supportingText,
        isError = isError,
        outputTransformation = outputTransformation,
        lineLimits = lineLimits,
        textStyle = textStyle.merge(fontFamily = JetbrainsMono),
    )
}
