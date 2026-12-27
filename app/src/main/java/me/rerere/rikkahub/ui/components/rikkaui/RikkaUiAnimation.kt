package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

/** Measure changes to this particular target; an unrelated timer must not disable all motion. */
internal class RikkaUpdateCadence {
    private var lastChange: Long? = null

    fun isRapid(nowNanos: Long): Boolean {
        val previous = lastChange
        lastChange = nowNanos
        return previous != null && nowNanos - previous < 200_000_000L
    }
}

@Composable
internal fun <T> rikkaAnimatedValue(
    target: T,
    enabled: Boolean,
    interpolate: (T, T, Float) -> T,
): State<T> {
    if (!enabled) return rememberUpdatedState(target)
    val frame = remember { mutableStateOf(target) }
    val cadence = remember { RikkaUpdateCadence() }
    LaunchedEffect(target) {
        // Cancellation leaves the last displayed frame intact, even on a reversal.
        val from = frame.value
        if (from == target) return@LaunchedEffect
        if (!cadence.isRapid(System.nanoTime())) {
            animate(0f, 1f, animationSpec = tween(200, easing = FastOutSlowInEasing)) { t, _ ->
                frame.value = interpolate(from, target, t)
            }
        }
        frame.value = target
    }
    return frame
}

@Composable
internal fun rikkaAnimatedFloat(target: Float, enabled: Boolean): Float =
    rikkaAnimatedValue(target, enabled) { a, b, t -> a + (b - a) * t }.value
