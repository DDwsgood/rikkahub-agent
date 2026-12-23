package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.blur.hazeBlur
import me.rerere.rikkahub.ui.context.LocalSettings

/**
 * Background-only [HazeState] attached to [me.rerere.rikkahub.ui.pages.chat.AssistantBackground].
 * Used by inline chat cards (ChainOfThought, tables) so they can blur the underlying chat
 * background without capturing the scrolling LazyColumn itself.
 */
val LocalBackgroundHazeState = staticCompositionLocalOf<HazeState?> { null }

/**
 * High-opacity frosted glass / acrylic surface matching RikkaUI cards while preserving strong
 * foreground text contrast.
 */
fun Modifier.acrylicSurface(
    shape: Shape,
    highOpacity: Boolean = true,
    borderWidth: Dp = 1.dp,
    hazeStateOverride: HazeState? = null,
): Modifier = composed {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val settings = LocalSettings.current
    val bgHazeState = hazeStateOverride ?: LocalBackgroundHazeState.current

    val highOpacityColor = if (dark) {
        MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.75f)
    }
    // Airy frosted glass matching RikkaHub's signature luminous smoked-glass cards & tables
    val glassTintColor = if (highOpacity) {
        highOpacityColor
    } else if (dark) {
        Color.White.copy(alpha = 0.068f)
    } else {
        Color.White.copy(alpha = 0.44f)
    }
    val blurBackdropColor = if (highOpacity) {
        highOpacityColor
    } else if (dark) {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.16f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.52f)
    }
    val fallbackSurfaceColor = if (highOpacity) {
        highOpacityColor
    } else if (dark) {
        Color.White.copy(alpha = 0.068f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.68f)
    }
    val borderBrush = if (dark) {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = if (highOpacity) 0.16f else 0.18f),
                Color.White.copy(alpha = if (highOpacity) 0.07f else 0.08f),
            )
        )
    } else {
        Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = if (highOpacity) 0.75f else 0.80f),
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (highOpacity) 0.50f else 0.45f),
            )
        )
    }

    val blurRadiusDp = if (highOpacity) 20.dp else 24.dp
    val surfaceModifier = if (settings.displaySetting.enableBlurEffect && bgHazeState != null) {
        Modifier
            .clip(shape)
            .hazeBlur(
                input = HazeInput.Sources(bgHazeState),
                style = HazeBlurStyle {
                    blurRadius(blurRadiusDp)
                    noiseFactor(0.04f)
                    backgroundColor(blurBackdropColor)
                    colorEffects(listOf(HazeColorEffect.tint(glassTintColor)))
                    fallbackColorEffect(HazeColorEffect.tint(fallbackSurfaceColor))
                },
            )
    } else {
        Modifier
            .clip(shape)
            .background(fallbackSurfaceColor)
    }

    this
        .then(surfaceModifier)
        .border(borderWidth, borderBrush, shape)
}

@Composable
fun acrylicHeaderTint(): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return if (dark) Color.White.copy(alpha = 0.07f)
    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
}

@Composable
fun acrylicSubSurfaceTint(): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return if (dark) Color.White.copy(alpha = 0.055f)
    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f)
}

@Composable
fun acrylicDividerColor(): Color {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return if (dark) Color.White.copy(alpha = 0.11f)
    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.50f)
}
