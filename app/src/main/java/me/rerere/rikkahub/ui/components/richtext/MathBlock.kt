package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.takeOrElse

@Composable
fun MathInline(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    color: Color = Color.Unspecified,
) {
    val resolvedColor = color.takeOrElse { LocalContentColor.current }
    val resolvedFontSize = fontSize
        .takeOrElse { LocalTextStyle.current.fontSize }
        .takeOrElse { 16.sp }
    val cleaned = remember(latex) { processLatex(latex) }
    if (cleaned.isBlank()) {
        if (latex.isNotBlank()) {
            Text(
                text = latex,
                color = resolvedColor,
                fontSize = resolvedFontSize,
                modifier = modifier,
            )
        }
        return
    }
    val inlineLatex = remember(cleaned) { "\\textstyle $cleaned" }
    LatexText(
        latex = inlineLatex,
        color = resolvedColor,
        fontSize = resolvedFontSize,
        modifier = modifier,
    )
}

@Composable
fun MathBlock(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    color: Color = Color.Unspecified,
) {
    val resolvedColor = color.takeOrElse { LocalContentColor.current }
    val resolvedFontSize = fontSize
        .takeOrElse { LocalTextStyle.current.fontSize }
        .takeOrElse { 16.sp }
    Box(
        modifier = modifier.padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        LatexText(
            latex = latex,
            color = resolvedColor,
            fontSize = resolvedFontSize,
            modifier = Modifier
                .align(Alignment.Center)
                .horizontalScroll(
                    rememberScrollState()
                ),
        )
    }
}
