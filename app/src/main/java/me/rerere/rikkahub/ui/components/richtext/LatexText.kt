package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.takeOrElse
import com.hrm.latex.renderer.Latex
import com.hrm.latex.renderer.measure.LatexMeasurerState
import com.hrm.latex.renderer.measure.rememberLatexMeasurer
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexTheme
import com.hrm.latex.renderer.model.LineBreakingConfig
import me.rerere.rikkahub.ui.context.LocalSettings

@Composable
fun LatexText(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
) {
    val resolvedFontSize = fontSize
        .takeOrElse { style.fontSize }
        .takeOrElse { LocalTextStyle.current.fontSize }
        .takeOrElse { 16.sp }
    val resolvedColor = color
        .takeOrElse { style.color }
        .takeOrElse { LocalContentColor.current }
    val cleaned = remember(latex) { processLatex(latex) }

    if (cleaned.isBlank()) {
        if (latex.isNotBlank()) {
            Text(
                text = latex,
                style = style.merge(fontSize = resolvedFontSize, color = resolvedColor),
                modifier = modifier,
            )
        }
        return
    }

    val isDark = resolvedColor.luminance() > 0.5f
    val config = remember(resolvedFontSize, resolvedColor) {
        buildLatexConfig(
            fontSize = resolvedFontSize,
            color = resolvedColor,
        )
    }

    Latex(
        latex = cleaned,
        modifier = modifier,
        config = config,
        isDarkTheme = isDark,
    )
}

internal fun buildLatexConfig(
    fontSize: TextUnit,
    color: Color,
    maxLineWidthPx: Float? = null,
): LatexConfig = LatexConfig(
    fontSize = fontSize,
    theme = LatexTheme.light(
        color = color,
        backgroundColor = Color.Transparent,
    ),
    lineBreaking = if (maxLineWidthPx != null && maxLineWidthPx > 0f) {
        LineBreakingConfig(
            enabled = true,
            maxWidth = maxLineWidthPx,
        )
    } else {
        LineBreakingConfig()
    },
)

/**
 * Builds a pre-measured [InlineTextContent] for an inline formula using [LatexMeasurerState].
 *
 * - Strips outer `$...$`, `$$...$$`, `\(...\)`, `\[...\]` delimiters.
 * - Uses `\textstyle` when [inlineStyle] is true so fractions and `\sum`/`\int` limits stay
 *   compact inside text lines while still honoring explicit `\displaystyle` / `\dfrac`.
 * - Enables operator-aware line breaking when [maxWidthPx] is available, and gracefully scales
 *   down single indivisible wide atoms (e.g. wide matrices/fractions) so they never clip.
 */
internal fun LatexMeasurerState.buildInlineLatexContent(
    rawLatex: String,
    fontSize: TextUnit,
    color: Color,
    isDarkTheme: Boolean,
    density: Density,
    maxWidthPx: Float? = null,
    inlineStyle: Boolean = true,
): InlineTextContent? {
    val cleaned = processLatex(rawLatex)
    if (cleaned.isBlank()) return null
    val effectiveLatex = if (inlineStyle) "\\textstyle $cleaned" else cleaned
    val contentMaxWidth = maxWidthPx?.takeIf { it > 0f }?.let { avail ->
        // Reserve LatexRenderer's horizontal canvas padding (~2 * 0.15em).
        val fontSizePx = with(density) { fontSize.toPx() }
        (avail - fontSizePx * 0.4f).coerceAtLeast(fontSizePx * 2f)
    }
    val baseConfig = buildLatexConfig(
        fontSize = fontSize,
        color = color,
        maxLineWidthPx = contentMaxWidth,
    )
    val content = inlineContent(effectiveLatex, baseConfig, isDarkTheme) ?: return null
    if (maxWidthPx != null && maxWidthPx > 0f) {
        val placeholderWidthPx = with(density) { content.placeholder.width.toPx() }
        if (placeholderWidthPx > maxWidthPx) {
            val scale = (maxWidthPx / placeholderWidthPx).coerceIn(0.6f, 1f)
            if (scale < 0.99f) {
                val scaledConfig = buildLatexConfig(
                    fontSize = fontSize * scale,
                    color = color,
                    maxLineWidthPx = contentMaxWidth,
                )
                return inlineContent(effectiveLatex, scaledConfig, isDarkTheme) ?: content
            }
        }
    }
    return content
}

/**
 * Lightweight drop-in replacement for Material3 [Text] that renders inline and display LaTeX
 * formulas when present and [enableLatexRendering] is enabled.
 *
 * Fast-paths directly to [Text] with zero LaTeX allocations when LaTeX rendering is disabled or
 * the text contains no math delimiters (`$`, `\(`, `\[`).
 */
@Composable
fun InlineMathText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    style: TextStyle = LocalTextStyle.current,
) {
    val enableLatexRendering = LocalSettings.current.displaySetting.enableLatexRendering
    if (!enableLatexRendering || !mayContainLatex(text)) {
        Text(
            text = text,
            modifier = modifier,
            color = color,
            fontSize = fontSize,
            fontStyle = fontStyle,
            fontWeight = fontWeight,
            fontFamily = fontFamily,
            textDecoration = textDecoration,
            textAlign = textAlign,
            lineHeight = lineHeight,
            overflow = overflow,
            softWrap = softWrap,
            maxLines = maxLines,
            style = style,
        )
        return
    }

    val segments = remember(text) { parseInlineMathSegments(text) }
    val hasMath = remember(segments) {
        segments.any { it is MathSegment.InlineMath || it is MathSegment.DisplayMath }
    }
    if (!hasMath) {
        val plain = remember(segments) {
            segments.joinToString("") { (it as MathSegment.Text).value }
        }
        Text(
            text = plain,
            modifier = modifier,
            color = color,
            fontSize = fontSize,
            fontStyle = fontStyle,
            fontWeight = fontWeight,
            fontFamily = fontFamily,
            textDecoration = textDecoration,
            textAlign = textAlign,
            lineHeight = lineHeight,
            overflow = overflow,
            softWrap = softWrap,
            maxLines = maxLines,
            style = style,
        )
        return
    }

    val resolvedColor = color
        .takeOrElse { style.color }
        .takeOrElse { LocalContentColor.current }
    val resolvedFontSize = fontSize
        .takeOrElse { style.fontSize }
        .takeOrElse { LocalTextStyle.current.fontSize }
        .takeOrElse { 14.sp }

    val onlyDisplay = segments.size == 1 && segments[0] is MathSegment.DisplayMath
    if (onlyDisplay && maxLines > 1) {
        val seg = segments[0] as MathSegment.DisplayMath
        MathBlock(
            latex = seg.latex,
            fontSize = resolvedFontSize,
            color = resolvedColor,
            modifier = modifier,
        )
        return
    }

    val hasDisplayBlock = maxLines > 1 && segments.any { it is MathSegment.DisplayMath }
    if (hasDisplayBlock) {
        val blocks = remember(segments) {
            buildList<Any> {
                val inlineRun = mutableListOf<MathSegment>()
                fun flush() {
                    if (inlineRun.isNotEmpty()) {
                        if (inlineRun.any { it !is MathSegment.Text || it.value.isNotBlank() }) {
                            add(inlineRun.toList())
                        }
                        inlineRun.clear()
                    }
                }
                for (segment in segments) {
                    if (segment is MathSegment.DisplayMath) {
                        flush()
                        add(segment)
                    } else {
                        inlineRun.add(segment)
                    }
                }
                flush()
            }
        }
        Column(modifier = modifier) {
            for (block in blocks) {
                when (block) {
                    is MathSegment.DisplayMath -> {
                        MathBlock(
                            latex = block.latex,
                            fontSize = resolvedFontSize,
                            color = resolvedColor,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is List<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        InlineMathSegmentsText(
                            segments = block as List<MathSegment>,
                            modifier = Modifier.fillMaxWidth(),
                            resolvedColor = resolvedColor,
                            resolvedFontSize = resolvedFontSize,
                            fontStyle = fontStyle,
                            fontWeight = fontWeight,
                            fontFamily = fontFamily,
                            textDecoration = textDecoration,
                            textAlign = textAlign,
                            overflow = overflow,
                            softWrap = softWrap,
                            maxLines = maxLines,
                            style = style,
                        )
                    }
                }
            }
        }
        return
    }

    InlineMathSegmentsText(
        segments = segments,
        modifier = modifier,
        resolvedColor = resolvedColor,
        resolvedFontSize = resolvedFontSize,
        fontStyle = fontStyle,
        fontWeight = fontWeight,
        fontFamily = fontFamily,
        textDecoration = textDecoration,
        textAlign = textAlign,
        overflow = overflow,
        softWrap = softWrap,
        maxLines = maxLines,
        style = style,
    )
}

@Composable
private fun InlineMathSegmentsText(
    segments: List<MathSegment>,
    modifier: Modifier,
    resolvedColor: Color,
    resolvedFontSize: TextUnit,
    fontStyle: FontStyle?,
    fontWeight: FontWeight?,
    fontFamily: FontFamily?,
    textDecoration: TextDecoration?,
    textAlign: TextAlign?,
    overflow: TextOverflow,
    softWrap: Boolean,
    maxLines: Int,
    style: TextStyle,
) {
    val latexMeasurer = rememberLatexMeasurer()
    val density = LocalDensity.current
    val isSystemDark = isSystemInDarkTheme()
    val fallbackMaxWidthPx = with(density) {
        (LocalConfiguration.current.screenWidthDp.dp - 48.dp).toPx().coerceAtLeast(160f)
    }

    BoxWithConstraints(
        modifier = modifier,
        propagateMinConstraints = true,
    ) {
        val maxWidthPx = if (constraints.hasBoundedWidth && constraints.maxWidth > 0) {
            constraints.maxWidth.toFloat()
        } else {
            fallbackMaxWidthPx
        }

        val (annotated, inlineContents) = remember(
            segments,
            latexMeasurer,
            resolvedColor,
            resolvedFontSize,
            isSystemDark,
            density,
            maxWidthPx,
        ) {
            val contents = mutableMapOf<String, InlineTextContent>()
            val built = buildAnnotatedString {
                segments.forEachIndexed { idx, segment ->
                    when (segment) {
                        is MathSegment.Text -> append(segment.value)
                        is MathSegment.InlineMath -> {
                            val inline = latexMeasurer.buildInlineLatexContent(
                                rawLatex = segment.latex,
                                fontSize = resolvedFontSize,
                                color = resolvedColor,
                                isDarkTheme = isSystemDark,
                                density = density,
                                maxWidthPx = maxWidthPx,
                                inlineStyle = true,
                            )
                            if (inline != null) {
                                val key = "imath:$idx:${segment.latex}"
                                contents[key] = inline
                                appendInlineContent(key, "[Latex]")
                            } else {
                                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.95.em)) {
                                    append(segment.raw)
                                }
                            }
                        }

                        is MathSegment.DisplayMath -> {
                            val inline = latexMeasurer.buildInlineLatexContent(
                                rawLatex = segment.latex,
                                fontSize = resolvedFontSize,
                                color = resolvedColor,
                                isDarkTheme = isSystemDark,
                                density = density,
                                maxWidthPx = maxWidthPx,
                                inlineStyle = true,
                            )
                            if (inline != null) {
                                val key = "dmath:$idx:${segment.latex}"
                                contents[key] = inline
                                appendInlineContent(key, "[Latex]")
                            } else {
                                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.95.em)) {
                                    append(segment.raw)
                                }
                            }
                        }
                    }
                }
            }
            built to contents
        }

        Text(
            text = annotated,
            inlineContent = inlineContents,
            color = resolvedColor,
            fontSize = resolvedFontSize,
            fontStyle = fontStyle,
            fontWeight = fontWeight,
            fontFamily = fontFamily,
            textDecoration = textDecoration,
            textAlign = textAlign,
            lineHeight = TextUnit.Unspecified,
            overflow = overflow,
            softWrap = softWrap,
            maxLines = maxLines,
            style = style.copy(lineHeight = TextUnit.Unspecified),
        )
    }
}

// ---------------------------------------------------------------------------
// Pure-Kotlin LaTeX delimiter stripping, Markdown preprocessing, segmentation
// ---------------------------------------------------------------------------

internal sealed interface MathSegment {
    data class Text(val value: String) : MathSegment
    data class InlineMath(val raw: String, val latex: String) : MathSegment
    data class DisplayMath(val raw: String, val latex: String) : MathSegment
}

private val LATEX_BLOCK_LINE_BREAK_REGEX = Regex("""[ \t]*\r?\n[ \t]*""")

private val BARE_DISPLAY_ENVIRONMENTS = setOf(
    "equation", "equation*",
    "align", "align*", "aligned",
    "gather", "gather*", "gathered",
    "multline", "multline*",
    "eqnarray", "eqnarray*",
    "flalign", "flalign*",
    "alignat", "alignat*",
    "displaymath",
    "subequations",
)

private fun isEscapedAt(text: String, index: Int): Boolean {
    var backslashes = 0
    var i = index - 1
    while (i >= 0 && text[i] == '\\') {
        backslashes++
        i--
    }
    return backslashes % 2 == 1
}

/**
 * Strips one balanced outer pair of LaTeX delimiters (`$$...$$`, `$...$`, `\[...\]`, `\(...\)`)
 * and trims surrounding whitespace.
 */
internal fun processLatex(latex: String): String {
    val trimmed = latex.trim()
    return when {
        trimmed.length >= 4 && trimmed.startsWith("$$") && trimmed.endsWith("$$") &&
            !isEscapedAt(trimmed, trimmed.length - 2) ->
            trimmed.substring(2, trimmed.length - 2).trim()

        trimmed.length >= 4 && trimmed.startsWith("\\[") && trimmed.endsWith("\\]") &&
            !isEscapedAt(trimmed, trimmed.length - 2) ->
            trimmed.substring(2, trimmed.length - 2).trim()

        trimmed.length >= 4 && trimmed.startsWith("\\(") && trimmed.endsWith("\\)") &&
            !isEscapedAt(trimmed, trimmed.length - 2) ->
            trimmed.substring(2, trimmed.length - 2).trim()

        trimmed.length >= 2 && trimmed.startsWith("$") && trimmed.endsWith("$") &&
            !trimmed.startsWith("$$") && !isEscapedAt(trimmed, trimmed.length - 1) ->
            trimmed.substring(1, trimmed.length - 1).trim()

        else -> trimmed
    }
}

/**
 * Zero-allocation fast check for whether [text] may contain LaTeX math delimiters.
 */
internal fun mayContainLatex(text: String): Boolean {
    for (i in text.indices) {
        val c = text[i]
        if (c == '$') return true
        if (c == '\\' && i + 1 < text.length) {
            val next = text[i + 1]
            if (next == '(' || next == '[') return true
        }
    }
    return false
}

/**
 * Normalizes display block math content for Markdown GFM `BLOCK_MATH` parsing:
 * - Strips unescaped LaTeX `%` line comments (preserving `\%`) so collapsing newlines never
 *   swallows subsequent tokens.
 * - Collapses raw `\r?\n` line breaks to single spaces while preserving `\\` LaTeX row breaks
 *   (e.g. inside `\begin{align}`, `\begin{cases}`, `\begin{pmatrix}`).
 */
internal fun normalizeBlockMath(raw: String): String {
    val withoutComments = stripLatexLineComments(raw)
    return withoutComments.trim().replace(LATEX_BLOCK_LINE_BREAK_REGEX, " ")
}

private fun stripLatexLineComments(input: String): String {
    if ('%' !in input) return input
    val sb = StringBuilder(input.length)
    var i = 0
    while (i < input.length) {
        val ch = input[i]
        if (ch == '%' && !isEscapedAt(input, i)) {
            while (i < input.length && input[i] != '\n' && input[i] != '\r') {
                i++
            }
            continue
        }
        sb.append(ch)
        i++
    }
    return sb.toString()
}

/**
 * Single-pass Markdown LaTeX preprocessor shared by [MarkdownBlock] and [MarkdownNew].
 *
 * - Preserves fenced code blocks (`` ``` `` / `~~~`) and inline code spans verbatim.
 * - Converts `\(...\)` to `$...$` and `\[...\]` to `$$...$$` with safe newline normalization.
 * - Normalizes multi-line `$$...$$` blocks so blank lines / newlines don't break GFM `BLOCK_MATH`
 *   while preserving `\\` line breaks inside environments like `align` and `cases`.
 * - Wraps bare top-level math environments (`\begin{equation}...\end{equation}`,
 *   `\begin{align}...\end{align}`, `\begin{align*}...\end{align*}`, etc.) in `$$...$$`.
 */
internal fun preprocessMarkdownLatex(content: String): String {
    if (content.isEmpty()) return content
    if ('$' !in content && '\\' !in content) return content

    val n = content.length
    val out = StringBuilder(n + 16)
    var i = 0

    while (i < n) {
        // 1. Fenced code block at line start (up to 3 leading spaces, 3+ ` or ~)
        val fenceEnd = matchFencedCodeBlock(content, i)
        if (fenceEnd != null) {
            out.append(content, i, fenceEnd)
            i = fenceEnd
            continue
        }

        val ch = content[i]

        // 2. Inline code span (`...` or ``...``)
        if (ch == '`') {
            val spanEnd = matchInlineCodeSpan(content, i)
            if (spanEnd != null) {
                out.append(content, i, spanEnd)
                i = spanEnd
                continue
            }
            out.append(ch)
            i++
            continue
        }

        // 3. Escaped backslash or escaped delimiter outside math/code
        if (ch == '\\' && i + 1 < n) {
            val next = content[i + 1]
            if (next == '\\' || next == '$') {
                out.append(ch).append(next)
                i += 2
                continue
            }

            // 4. Inline math \(...\)
            if (next == '(') {
                val close = findClosingLatexDelimiter(content, i + 2, "\\)", allowBlankLine = false)
                if (close != null) {
                    val inner = content.substring(i + 2, close)
                    if (inner.isNotBlank()) {
                        val normalized = stripLatexLineComments(inner)
                            .trim()
                            .replace(LATEX_BLOCK_LINE_BREAK_REGEX, " ")
                        out.append('$').append(normalized).append('$')
                        i = close + 2
                        continue
                    }
                }
            }

            // 5. Display math \[...\]
            if (next == '[') {
                val close = findClosingLatexDelimiter(content, i + 2, "\\]", allowBlankLine = true)
                if (close != null) {
                    val inner = content.substring(i + 2, close)
                    if (inner.isNotBlank()) {
                        val normalized = normalizeBlockMath(inner)
                        out.append("$$").append(normalized).append("$$")
                        i = close + 2
                        continue
                    }
                }
            }

            // 6. Bare top-level display math environment \begin{env}...\end{env}
            if (content.startsWith("\\begin{", i)) {
                val envEnd = matchBareDisplayEnvironment(content, i)
                if (envEnd != null) {
                    val normalized = normalizeBlockMath(content.substring(i, envEnd))
                    out.append("$$").append(normalized).append("$$")
                    i = envEnd
                    continue
                }
            }
        }

        // 7. Display math $$...$$
        if (ch == '$' && i + 1 < n && content[i + 1] == '$') {
            val close = findClosingDoubleDollar(content, i + 2)
            if (close != null) {
                val inner = content.substring(i + 2, close)
                if (inner.isNotBlank()) {
                    val normalized = normalizeBlockMath(inner)
                    out.append("$$").append(normalized).append("$$")
                    i = close + 2
                    continue
                }
            }
            out.append("$$")
            i += 2
            continue
        }

        // 8. Existing inline math $...$ — keep verbatim so inner \begin{...} or \( aren't altered
        if (ch == '$') {
            val close = findClosingInlineDollar(content, i, allowLeadingSpace = true)
            if (close != null) {
                out.append(content, i, close + 1)
                i = close + 1
                continue
            }
        }

        out.append(ch)
        i++
    }

    return out.toString()
}

/**
 * Segments plain text containing `$...$`, `$$...$$`, `\(...\)`, `\[...\]` into ordered
 * [MathSegment] items while preserving fenced/inline code spans, currency amounts (`$5`, `$5 to $10`),
 * and escaped dollars (`\$`).
 */
internal fun parseInlineMathSegments(text: String): List<MathSegment> {
    if (text.isEmpty()) return emptyList()
    val segments = mutableListOf<MathSegment>()
    val textBuf = StringBuilder()
    val n = text.length
    var i = 0

    fun flushText() {
        if (textBuf.isNotEmpty()) {
            segments.add(MathSegment.Text(textBuf.toString()))
            textBuf.clear()
        }
    }

    while (i < n) {
        // Fenced code block
        val fenceEnd = matchFencedCodeBlock(text, i)
        if (fenceEnd != null) {
            textBuf.append(text, i, fenceEnd)
            i = fenceEnd
            continue
        }

        val ch = text[i]

        // Inline code span
        if (ch == '`') {
            val spanEnd = matchInlineCodeSpan(text, i)
            if (spanEnd != null) {
                textBuf.append(text, i, spanEnd)
                i = spanEnd
                continue
            }
            textBuf.append(ch)
            i++
            continue
        }

        // Backslash escapes & \(...\) / \[...\]
        if (ch == '\\' && i + 1 < n) {
            val next = text[i + 1]
            if (next == '$') {
                // Escaped dollar \$ renders as literal '$' and never opens math
                textBuf.append('$')
                i += 2
                continue
            }
            if (next == '\\') {
                textBuf.append("\\\\")
                i += 2
                continue
            }
            if (next == '(') {
                val close = findClosingLatexDelimiter(text, i + 2, "\\)", allowBlankLine = false)
                if (close != null) {
                    val inner = text.substring(i + 2, close).trim()
                    if (inner.isNotEmpty()) {
                        flushText()
                        segments.add(MathSegment.InlineMath(text.substring(i, close + 2), inner))
                        i = close + 2
                        continue
                    }
                }
            }
            if (next == '[') {
                val close = findClosingLatexDelimiter(text, i + 2, "\\]", allowBlankLine = true)
                if (close != null) {
                    val inner = text.substring(i + 2, close).trim()
                    if (inner.isNotEmpty()) {
                        flushText()
                        segments.add(MathSegment.DisplayMath(text.substring(i, close + 2), inner))
                        i = close + 2
                        continue
                    }
                }
            }
        }

        // Display math $$...$$
        if (ch == '$' && i + 1 < n && text[i + 1] == '$') {
            val close = findClosingDoubleDollar(text, i + 2)
            if (close != null) {
                val inner = text.substring(i + 2, close).trim()
                if (inner.isNotEmpty()) {
                    flushText()
                    segments.add(MathSegment.DisplayMath(text.substring(i, close + 2), inner))
                    i = close + 2
                    continue
                }
            }
            textBuf.append("$$")
            i += 2
            continue
        }

        // Inline math $...$
        if (ch == '$') {
            val close = findClosingInlineDollar(text, i, allowLeadingSpace = false)
            if (close != null) {
                val inner = text.substring(i + 1, close).trim()
                if (inner.isNotEmpty()) {
                    flushText()
                    segments.add(MathSegment.InlineMath(text.substring(i, close + 1), inner))
                    i = close + 1
                    continue
                }
            }
        }

        textBuf.append(ch)
        i++
    }

    flushText()
    return segments
}

private fun matchFencedCodeBlock(text: String, pos: Int): Int? {
    if (pos > 0 && text[pos - 1] != '\n') return null
    val n = text.length
    var p = pos
    var spaces = 0
    while (p < n && text[p] == ' ' && spaces < 3) {
        p++
        spaces++
    }
    if (p >= n) return null
    val fenceChar = text[p]
    if (fenceChar != '`' && fenceChar != '~') return null
    var fenceLen = 0
    while (p < n && text[p] == fenceChar) {
        fenceLen++
        p++
    }
    if (fenceLen < 3) return null
    // Advance to end of opening fence line (for backtick fences, info string cannot contain backtick)
    while (p < n && text[p] != '\n') {
        if (fenceChar == '`' && text[p] == '`') return null
        p++
    }
    if (p == n) return n
    p++ // skip '\n'

    while (p < n) {
        var linePos = p
        var indent = 0
        while (linePos < n && text[linePos] == ' ' && indent < 3) {
            linePos++
            indent++
        }
        var closeLen = 0
        while (linePos < n && text[linePos] == fenceChar) {
            closeLen++
            linePos++
        }
        if (closeLen >= fenceLen) {
            while (linePos < n && (text[linePos] == ' ' || text[linePos] == '\t' || text[linePos] == '\r')) {
                linePos++
            }
            if (linePos == n || text[linePos] == '\n') {
                return if (linePos < n) linePos + 1 else n
            }
        }
        while (p < n && text[p] != '\n') p++
        if (p < n) p++
    }
    // Unclosed fenced code block extends to EOF (CommonMark)
    return n
}

private fun matchInlineCodeSpan(text: String, pos: Int): Int? {
    val n = text.length
    var tickLen = 0
    var p = pos
    while (p < n && text[p] == '`') {
        tickLen++
        p++
    }
    while (p < n) {
        if (text[p] == '\n' && p + 1 < n && text[p + 1] == '\n') return null
        if (text[p] == '`') {
            var closeLen = 0
            while (p < n && text[p] == '`') {
                closeLen++
                p++
            }
            if (closeLen == tickLen) return p
        } else {
            p++
        }
    }
    return null
}

private fun findClosingLatexDelimiter(
    text: String,
    from: Int,
    close: String,
    allowBlankLine: Boolean,
): Int? {
    val n = text.length
    var i = from
    while (i + close.length <= n) {
        if (!allowBlankLine && text[i] == '\n' && i + 1 < n && text[i + 1] == '\n') {
            return null
        }
        if (text[i] == '\\') {
            if (text.startsWith(close, i)) return i
            i += 2
            continue
        }
        i++
    }
    return null
}

private fun findClosingDoubleDollar(text: String, from: Int): Int? {
    val n = text.length
    var i = from
    while (i + 1 < n) {
        if (text[i] == '\\') {
            i += 2
            continue
        }
        if (text[i] == '$' && text[i + 1] == '$') {
            return i
        }
        i++
    }
    return null
}

private fun findClosingInlineDollar(
    text: String,
    openPos: Int,
    allowLeadingSpace: Boolean,
): Int? {
    val n = text.length
    if (openPos + 1 >= n) return null
    if (!allowLeadingSpace && text[openPos + 1].isWhitespace()) return null
    if (text[openPos + 1] == '$') return null

    var i = openPos + 1
    while (i < n) {
        val c = text[i]
        if (c == '\n') return null
        if (c == '\\') {
            i += 2
            continue
        }
        if (c == '$') {
            // Currency/spacing/template guard: closing '$' cannot be preceded by whitespace,
            // immediately followed by a digit (e.g. "$5 to $10"), or immediately followed by '{'
            // (e.g. "${a}/${b}").
            val prevIsWs = text[i - 1].isWhitespace()
            val nextIsDigit = i + 1 < n && text[i + 1].isDigit()
            val nextIsOpenBrace = i + 1 < n && text[i + 1] == '{'
            if (prevIsWs || nextIsDigit || nextIsOpenBrace) return null
            if (i == openPos + 1) return null
            if (text.substring(openPos + 1, i).isBlank()) return null
            return i
        }
        i++
    }
    return null
}

private fun matchBareDisplayEnvironment(text: String, pos: Int): Int? {
    val nameStart = pos + "\\begin{".length
    val nameEnd = text.indexOf('}', nameStart)
    if (nameEnd <= nameStart) return null
    val envName = text.substring(nameStart, nameEnd).trim()
    if (envName !in BARE_DISPLAY_ENVIRONMENTS) return null

    val beginTag = "\\begin{$envName}"
    val endTag = "\\end{$envName}"
    var depth = 1
    var i = nameEnd + 1
    val n = text.length
    while (i < n) {
        if (text[i] == '\\') {
            if (text.startsWith(beginTag, i)) {
                depth++
                i += beginTag.length
                continue
            }
            if (text.startsWith(endTag, i)) {
                depth--
                i += endTag.length
                if (depth == 0) return i
                continue
            }
            i += 2
            continue
        }
        i++
    }
    return null
}
