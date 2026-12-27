package me.rerere.rikkahub.ui.components.ai

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.delay
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal data class FanAction(
    val label: String,
    val icon: ImageVector? = null,
    val modelId: String? = null,
    val select: () -> Unit,
)

/** Angles above the horizontal, measured from the right. Leave room for the display edges. */
internal class ComposerFanGeometry(val attachments: Boolean, val count: Int) {
    val radius = if (attachments) 94f else 114f
    private val step = if (attachments) 42f else 28f
    private val first = if (attachments) 94f else 113f + step * (count - 1) / 2
    fun angle(index: Int) = first - step * index

    fun hit(x: Float, y: Float, selected: Int): Int {
        if (hypot(x, y) !in 44f..(radius + 64f) || y > 8f) return -1
        val rawDegrees = Math.toDegrees(atan2(-y, x).toDouble()).toFloat()
        // Keep angles continuous across the left horizontal axis when y is slightly positive (0..8dp).
        val degrees = if (rawDegrees < -90f) rawDegrees + 360f else rawDegrees
        if (selected in 0 until count && kotlin.math.abs(degrees - angle(selected)) <= step / 2 + 3) {
            return selected
        }
        return (0 until count).firstOrNull { kotlin.math.abs(degrees - angle(it)) <= step / 2 } ?: -1
    }
}

private val FAN_MODEL_SUFFIX = Regex(
    """([:\-_](?:20\d{6}|20\d{2}-\d{2}-\d{2}|\d{2}-\d{2}|\d{4}|preview|latest|beta|alpha|exp|chat|instruct))+$""",
    RegexOption.IGNORE_CASE,
)
private val FAN_MODEL_BRAND_PREFIX = Regex(
    """^(?:claude|gemini|deepseek|kimi|openai|anthropic|meta|mistral|qwen)[-_ ]+""",
    RegexOption.IGNORE_CASE,
)

/** Compact label shown underneath the brand icon inside a 50dp fan circle. */
internal fun fanModelShortLabel(modelId: String): String {
    val bare = modelId.substringAfterLast('/').trim()
    if (bare.isEmpty()) return ""
    val stripped = bare.replace(FAN_MODEL_SUFFIX, "").ifBlank { bare }
    if (stripped.length <= 7) return stripped
    val withoutBrand = stripped.replaceFirst(FAN_MODEL_BRAND_PREFIX, "").ifBlank { stripped }
    return withoutBrand.take(8)
}

@Composable
internal fun ComposerFanButton(
    label: String,
    actions: List<FanAction>,
    attachments: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
    menuLabel: String = label,
    content: @Composable () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val direction = if (rtl) -1 else 1
    val geometry = remember(attachments, actions.size) { ComposerFanGeometry(attachments, actions.size) }
    val currentActions by rememberUpdatedState(actions)
    var open by remember { mutableStateOf(false) }
    var selected by remember { mutableIntStateOf(-1) }
    var hasHoveredAction by remember { mutableStateOf(false) }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.clip(CircleShape)
            .semantics {
                contentDescription = label
                customActions = actions.map { action ->
                    CustomAccessibilityAction(action.label) { action.select(); true }
                }
            }
            .clickable(role = Role.Button, onClick = onClick)
            .pointerInput(geometry, direction, actions.map { it.label }) {
                if (geometry.count == 0) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    if (press.id != down.id) return@awaitEachGesture
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    hasHoveredAction = false
                    open = true
                    try {
                        while (true) {
                            val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                            if (changes.size != 1) {
                                changes.forEach { it.consume() }
                                break
                            }
                            val change = changes.single()
                            if (change.id != press.id || change.isConsumed) break
                            change.consume() // including UP: do not also open the tap sheet
                            val hit = geometry.hit(
                                (change.position.x - size.width / 2f) * direction / density,
                                (change.position.y - size.height / 2f) / density,
                                selected,
                            )
                            if (hit >= 0) {
                                hasHoveredAction = true
                            }
                            if (hit != selected && hit >= 0) {
                                haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                            }
                            selected = hit
                            if (!change.pressed) {
                                currentActions.getOrNull(hit)?.select?.invoke()
                                break
                            }
                        }
                    } finally {
                        selected = -1
                        hasHoveredAction = false
                        open = false
                    }
                }
            },
    ) {
        content()
        if (!open) return@Box
        // A non-focusable window draws outside the clipped input surface without stealing the
        // current pointer sequence or dismissing the IME. Coordinates share the button centre.
        val width = if (attachments) 212 else 240
        val origin = if (attachments) 38 else 147
        val centerX = if (rtl) width - origin else origin
        val centerY = 208
        val offset = with(LocalDensity.current) { IntOffset(centerX.dp.roundToPx(), centerY.dp.roundToPx()) }
        val position = remember(offset) {
            object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
                ) = anchorBounds.center - offset
            }
        }
        Popup(
            popupPositionProvider = position,
            properties = PopupProperties(focusable = false, excludeFromSystemGesture = false, clippingEnabled = false),
        ) {
            val headerAlpha = remember { Animatable(0f) }
            LaunchedEffect(Unit) {
                headerAlpha.animateTo(1f, tween(150, easing = FastOutSlowInEasing))
            }
            val inCancelZone = selected < 0 && hasHoveredAction
            val releaseCancelText = stringResource(R.string.composer_fan_release_to_cancel)
            val pillLabel = when {
                selected >= 0 -> actions.getOrNull(selected)?.label ?: menuLabel
                inCancelZone -> releaseCancelText
                else -> menuLabel
            }
            val pillBg by animateColorAsState(
                targetValue = if (inCancelZone) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.inverseSurface,
                animationSpec = tween(140),
                label = "FanPillBg",
            )
            val pillFg by animateColorAsState(
                targetValue = if (inCancelZone) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.inverseOnSurface,
                animationSpec = tween(140),
                label = "FanPillFg",
            )

            Box(Modifier.size(width.dp, 236.dp), contentAlignment = AbsoluteAlignment.TopLeft) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = (width - 12).dp)
                        .graphicsLayer {
                            alpha = headerAlpha.value
                            val s = 0.92f + 0.08f * headerAlpha.value
                            scaleX = s
                            scaleY = s
                        },
                    shape = MaterialTheme.shapes.medium,
                    color = pillBg,
                    contentColor = pillFg,
                    shadowElevation = 3.dp,
                ) {
                    Text(
                        text = pillLabel,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                actions.forEachIndexed { index, action ->
                    val enterProgress = remember(index) { Animatable(0f) }
                    LaunchedEffect(index) {
                        if (index > 0) delay(index * 20L)
                        enterProgress.animateTo(1f, tween(150, easing = FastOutSlowInEasing))
                    }
                    val p = enterProgress.value
                    val radians = Math.toRadians(geometry.angle(index).toDouble())
                    // Expand cleanly from anchor center with 150ms scale(0.92 -> 1f) + alpha & 20ms stagger
                    val effectiveRadius = geometry.radius * (0.72f + 0.28f * p)
                    val x = centerX + direction * effectiveRadius * cos(radians).toFloat()
                    val y = centerY - effectiveRadius * sin(radians).toFloat()
                    val isSel = index == selected
                    val diameter by animateDpAsState(
                        targetValue = if (isSel) 58.dp else 50.dp,
                        animationSpec = spring(dampingRatio = 0.72f, stiffness = 460f),
                        label = "FanItemDiameter",
                    )
                    val scheme = MaterialTheme.colorScheme
                    val itemBg by animateColorAsState(
                        targetValue = if (isSel) scheme.primaryContainer else scheme.surfaceContainerHigh,
                        animationSpec = tween(140),
                        label = "FanItemBg",
                    )
                    val itemBorder by animateColorAsState(
                        targetValue = if (isSel) scheme.primary else scheme.outlineVariant,
                        animationSpec = tween(140),
                        label = "FanItemBorder",
                    )
                    Surface(
                        modifier = Modifier
                            .absoluteOffset(x.dp - diameter / 2, y.dp - diameter / 2)
                            .size(diameter)
                            .graphicsLayer {
                                alpha = p
                                val s = 0.92f + 0.08f * p
                                scaleX = s
                                scaleY = s
                            },
                        color = itemBg,
                        shape = CircleShape,
                        shadowElevation = if (isSel) 7.dp else 4.dp,
                        border = androidx.compose.foundation.BorderStroke(
                            if (isSel) 2.dp else 1.dp,
                            itemBorder,
                        ),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (action.icon != null) {
                                Icon(action.icon, null, Modifier.size(24.dp))
                            } else {
                                val name = action.modelId.orEmpty()
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    AutoAIIcon(name, Modifier.size(22.dp), color = Color.Transparent)
                                    Text(
                                        text = fanModelShortLabel(name),
                                        modifier = Modifier.padding(horizontal = 3.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontSize = 10.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
