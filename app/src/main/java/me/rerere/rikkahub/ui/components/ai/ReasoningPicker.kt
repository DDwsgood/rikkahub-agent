package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.ToggleSurface
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import kotlin.math.roundToInt

private val GRADIENT_LIGHT_BLUE = Color(0xFF90CFFF)
private val GRADIENT_BLUE = Color(0xFF3483F5)
private val GRADIENT_INDIGO = Color(0xFF685BF5)
private val GRADIENT_PURPLE_LIGHT_THEME = Color(0xFF7C35CF)
private val GRADIENT_PURPLE_DARK_THEME = Color(0xFF934CEB)

internal fun reasoningGradientAt(t: Float, isDark: Boolean): Color {
    val clamped = t.coerceIn(0f, 1f)
    val deepPurple = if (isDark) GRADIENT_PURPLE_DARK_THEME else GRADIENT_PURPLE_LIGHT_THEME
    val lightBlue = if (isDark) GRADIENT_LIGHT_BLUE else Color(0xFF4CA9F7)
    return when {
        clamped < 1f / 3f -> lerp(lightBlue, GRADIENT_BLUE, clamped * 3f)
        clamped < 2f / 3f -> lerp(GRADIENT_BLUE, GRADIENT_INDIGO, clamped * 3f - 1f)
        else -> lerp(GRADIENT_INDIGO, deepPurple, clamped * 3f - 2f)
    }
}

internal fun reasoningEffortFraction(level: ReasoningLevel, levels: List<ReasoningLevel>): Float {
    val efforts = levels.filterNot { it == ReasoningLevel.OFF || it == ReasoningLevel.AUTO }
    if (efforts.isEmpty()) return 0f
    val idx = efforts.indexOf(level)
    if (idx < 0) return 0f
    return if (efforts.size == 1) 0.5f else idx.toFloat() / (efforts.size - 1)
}

internal fun reasoningLevelColor(
    level: ReasoningLevel,
    levels: List<ReasoningLevel>,
    isDark: Boolean,
): Color = when (level) {
    ReasoningLevel.OFF -> if (isDark) Color(0xFFE6EDF6) else Color(0xFF6B778C)
    ReasoningLevel.AUTO -> if (isDark) Color(0xFF86B8EC) else Color(0xFF4B8FD6)
    else -> reasoningGradientAt(reasoningEffortFraction(level, levels), isDark)
}

internal fun reasoningTrackGradientColors(
    level: ReasoningLevel,
    levels: List<ReasoningLevel>,
    isDark: Boolean,
): List<Color> = when (level) {
    ReasoningLevel.OFF -> {
        val c = reasoningLevelColor(ReasoningLevel.OFF, levels, isDark)
        listOf(c.copy(alpha = 0.7f), c)
    }
    ReasoningLevel.AUTO -> {
        val c = reasoningLevelColor(ReasoningLevel.AUTO, levels, isDark)
        listOf(if (isDark) Color(0xFFC7DFF7) else Color(0xFF86B8EC), c)
    }
    else -> {
        val t = reasoningEffortFraction(level, levels)
        val stops = listOf(0f, 1f / 3f, 2f / 3f).filter { it < t } + t
        val colors = stops.map { reasoningGradientAt(it, isDark) }
        if (colors.size == 1) listOf(colors.first(), colors.first()) else colors
    }
}

/** Compact gradient-colored text indicator for the chat composer's model pill. */
@Composable
internal fun ReasoningBadge(
    level: ReasoningLevel,
    levels: List<ReasoningLevel>,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalDarkMode.current
    val fullLabel = level.label()
    val short = level.shortLabel()
    val color = reasoningLevelColor(level, levels, isDark)
    Text(
        text = short,
        color = color,
        fontSize = 11.sp,
        lineHeight = 13.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        softWrap = false,
        modifier = modifier
            .padding(horizontal = 2.dp)
            .semantics { contentDescription = fullLabel },
    )
}

/** Inline bottom draggable reasoning slider used inside the chat ModelListSheet. */
@Composable
internal fun InlineReasoningSliderBar(
    reasoningLevel: ReasoningLevel,
    levels: List<ReasoningLevel>,
    onUpdateReasoningLevel: (ReasoningLevel) -> Unit,
    modifier: Modifier = Modifier,
) {
    val levelCount = levels.size
    if (levelCount < 2) return
    val isDark = LocalDarkMode.current
    val haptic = LocalHapticFeedback.current
    val currentIndex = levels.indexOf(reasoningLevel).coerceAtLeast(0)
    var sliderValue by remember(levels) { mutableFloatStateOf(currentIndex.toFloat()) }
    var lastHapticIndex by remember(levels) { mutableIntStateOf(currentIndex) }
    val snappedIndex = sliderValue.roundToInt().coerceIn(levels.indices)
    val preview = levels[snappedIndex]
    val activeColor = reasoningLevelColor(preview, levels, isDark)
    val trackColors = reasoningTrackGradientColors(preview, levels, isDark)

    LaunchedEffect(currentIndex) {
        sliderValue = currentIndex.toFloat()
        lastHapticIndex = currentIndex
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.reasoning_picker_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(activeColor.copy(alpha = if (isDark) 0.16f else 0.12f))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = preview.label(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = activeColor,
                    )
                }
            }

            ReasoningGradientSlider(
                value = sliderValue,
                levelCount = levelCount,
                activeColor = activeColor,
                trackColors = trackColors,
                onValueChange = { next ->
                    sliderValue = next
                    val idx = next.roundToInt().coerceIn(0, levelCount - 1)
                    if (idx != lastHapticIndex) {
                        lastHapticIndex = idx
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                },
                onValueChangeFinished = {
                    val idx = sliderValue.roundToInt().coerceIn(0, levelCount - 1)
                    sliderValue = idx.toFloat()
                    if (levels[idx] != reasoningLevel) {
                        onUpdateReasoningLevel(levels[idx])
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(28.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                levels.forEachIndexed { index, item ->
                    val isSelected = index == snappedIndex
                    val itemColor = if (isSelected) {
                        activeColor
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(6.dp))
                            .clickable {
                                sliderValue = index.toFloat()
                                lastHapticIndex = index
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onUpdateReasoningLevel(item)
                            }
                            .padding(vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = item.shortLabel(),
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            maxLines = 1,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                            color = itemColor,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReasoningGradientSlider(
    value: Float,
    levelCount: Int,
    activeColor: Color,
    trackColors: List<Color>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
    val stopDotColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f)
    val thumbCoreColor = MaterialTheme.colorScheme.surface
    val maxIndex = (levelCount - 1).coerceAtLeast(1)

    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = 0f..maxIndex.toFloat(),
        steps = (levelCount - 2).coerceAtLeast(0),
        modifier = modifier,
        thumb = {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(activeColor)
                    .border(1.5.dp, thumbCoreColor.copy(alpha = 0.7f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(thumbCoreColor),
                )
            }
        },
        track = { sliderState ->
            val fraction = ((sliderState.value - sliderState.valueRange.start) /
                (sliderState.valueRange.endInclusive - sliderState.valueRange.start).coerceAtLeast(0.001f))
                .coerceIn(0f, 1f)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(20.dp),
            ) {
                val trackHeight = 6.dp.toPx()
                val top = (size.height - trackHeight) / 2f
                val corner = CornerRadius(trackHeight / 2f)
                // Inactive full track
                drawRoundRect(
                    color = inactiveTrackColor,
                    topLeft = Offset(0f, top),
                    size = Size(size.width, trackHeight),
                    cornerRadius = corner,
                )
                // Active gradient track
                val activeWidth = (size.width * fraction).coerceAtLeast(trackHeight)
                if (fraction > 0f) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            colors = trackColors,
                            startX = 0f,
                            endX = activeWidth,
                        ),
                        topLeft = Offset(0f, top),
                        size = Size(activeWidth, trackHeight),
                        cornerRadius = corner,
                    )
                }
                // Discrete notch stops
                val dotRadius = 1.6.dp.toPx()
                val inset = trackHeight / 2f
                val usableWidth = (size.width - inset * 2f).coerceAtLeast(1f)
                for (i in 0 until levelCount) {
                    val stopFraction = i.toFloat() / maxIndex
                    val cx = inset + usableWidth * stopFraction
                    val dotColor = if (stopFraction <= fraction) {
                        thumbCoreColor.copy(alpha = 0.65f)
                    } else {
                        stopDotColor
                    }
                    drawCircle(
                        color = dotColor,
                        radius = dotRadius,
                        center = Offset(cx, size.height / 2f),
                    )
                }
            }
        },
    )
}

@Composable
fun ReasoningButton(
    modifier: Modifier = Modifier,
    onlyIcon: Boolean = false,
    reasoningLevel: ReasoningLevel,
    levels: List<ReasoningLevel> = ReasoningLevel.entries,
    hint: String = stringResource(R.string.reasoning_picker_hint),
    onUpdateReasoningLevel: (ReasoningLevel) -> Unit,
) {
    if (levels.size < 2) return
    var showPicker by remember { mutableStateOf(false) }

    if (showPicker) {
        ReasoningPicker(
            levels = levels,
            hint = hint,
            reasoningLevel = reasoningLevel,
            onDismissRequest = { showPicker = false },
            onUpdateReasoningLevel = onUpdateReasoningLevel
        )
    }

    ToggleSurface(
        checked = reasoningLevel.isEnabled,
        onClick = { showPicker = true },
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center
            ) {
                ReasoningIcon(reasoningLevel, levels)
            }
            if (!onlyIcon) Text(reasoningLevel.label())
        }
    }
}

@Composable
fun ReasoningPicker(
    reasoningLevel: ReasoningLevel,
    levels: List<ReasoningLevel> = ReasoningLevel.entries,
    hint: String = stringResource(R.string.reasoning_picker_hint),
    onDismissRequest: () -> Unit = {},
    onUpdateReasoningLevel: (ReasoningLevel) -> Unit,
) {
    val levelCount = levels.size
    if (levelCount < 2) return
    val isDark = LocalDarkMode.current
    val currentIndex = levels.indexOf(reasoningLevel).coerceAtLeast(0)
    var sliderValue by remember(levels) { mutableFloatStateOf(currentIndex.toFloat()) }
    val preview = levels[sliderValue.roundToInt().coerceIn(levels.indices)]
    val activeColor = reasoningLevelColor(preview, levels, isDark)
    val trackColors = reasoningTrackGradientColors(preview, levels, isDark)

    LaunchedEffect(currentIndex) {
        sliderValue = currentIndex.toFloat()
    }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 标题
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.reasoning_picker_title),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }

            // 当前等级展示
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ReasoningIcon(preview, levels, Modifier.size(36.dp))
                Text(
                    text = preview.label(),
                    style = MaterialTheme.typography.titleMedium,
                    color = activeColor,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            ReasoningGradientSlider(
                value = sliderValue,
                levelCount = levelCount,
                activeColor = activeColor,
                trackColors = trackColors,
                onValueChange = { sliderValue = it },
                onValueChangeFinished = {
                    val snappedIndex = sliderValue.roundToInt().coerceIn(0, levelCount - 1)
                    sliderValue = snappedIndex.toFloat()
                    onUpdateReasoningLevel(levels[snappedIndex])
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun ReasoningIcon(
    level: ReasoningLevel,
    levels: List<ReasoningLevel>,
    modifier: Modifier = Modifier.size(22.dp),
) {
    val isDark = LocalDarkMode.current
    val label = level.label()
    val efforts = levels.filterNot { it == ReasoningLevel.OFF || it == ReasoningLevel.AUTO }
    val count = if (efforts.size < 2) 3 else efforts.size
    val active = if (efforts.size == 1 && level == efforts.first()) count else efforts.indexOf(level) + 1
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = .23f)
    val offFill = MaterialTheme.colorScheme.surfaceContainerLowest
    Canvas(modifier.semantics { contentDescription = label }) {
        val gap = size.width * .055f
        val width = (size.width - gap * (count - 1)) / count
        val borderPx = 1.dp.toPx()
        repeat(count) { index ->
            val t = index.toFloat() / (count - 1).coerceAtLeast(1)
            val color = when {
                level == ReasoningLevel.OFF -> offFill
                level == ReasoningLevel.AUTO -> reasoningLevelColor(ReasoningLevel.AUTO, levels, isDark)
                index >= active -> muted
                else -> reasoningGradientAt(t, isDark)
            }
            val height = size.height * when (level) {
                ReasoningLevel.OFF -> .22f
                ReasoningLevel.AUTO -> .56f
                else -> .34f + .60f * t
            }
            val rect = Size(width, height)
            val top = Offset(index * (width + gap), size.height - height)
            val radius = CornerRadius(width * .38f)
            if (level == ReasoningLevel.OFF) {
                drawRoundRect(
                    muted,
                    top - Offset(borderPx, borderPx),
                    Size(width + borderPx * 2f, height + borderPx * 2f),
                    radius,
                )
            }
            drawRoundRect(color, top, rect, radius)
        }
    }
}

@Composable
internal fun ReasoningLevel.label(): String = when (this) {
    ReasoningLevel.OFF -> stringResource(R.string.reasoning_off)
    ReasoningLevel.AUTO -> stringResource(R.string.reasoning_auto)
    ReasoningLevel.LOW -> stringResource(R.string.reasoning_light)
    ReasoningLevel.MEDIUM -> stringResource(R.string.reasoning_medium)
    ReasoningLevel.HIGH -> stringResource(R.string.reasoning_heavy)
    ReasoningLevel.XHIGH -> stringResource(R.string.reasoning_xhigh)
    ReasoningLevel.MAX -> stringResource(R.string.reasoning_max)
}

@Composable
internal fun ReasoningLevel.shortLabel(): String = when (this) {
    ReasoningLevel.OFF -> stringResource(R.string.reasoning_short_off)
    ReasoningLevel.AUTO -> stringResource(R.string.reasoning_short_auto)
    ReasoningLevel.LOW -> stringResource(R.string.reasoning_short_low)
    ReasoningLevel.MEDIUM -> stringResource(R.string.reasoning_short_medium)
    ReasoningLevel.HIGH -> stringResource(R.string.reasoning_short_high)
    ReasoningLevel.XHIGH -> stringResource(R.string.reasoning_short_xhigh)
    ReasoningLevel.MAX -> stringResource(R.string.reasoning_short_max)
}

@Composable
@Preview(showBackground = true)
private fun ReasoningPickerPreview() {
    MaterialTheme {
        var level by remember { mutableStateOf(ReasoningLevel.AUTO) }
        ReasoningPicker(
            reasoningLevel = level,
            onUpdateReasoningLevel = { level = it }
        )
    }
}
