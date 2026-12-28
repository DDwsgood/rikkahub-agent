package me.rerere.rikkahub.ui.components.rikkaui

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round

/**
 * Normalized numeric range shared by RikkaUI numeric components.
 *
 * Invariants: [min] and [max] are finite and `min <= max`. All operations are total:
 * no input (NaN/Infinity, reversed bounds, precision-folded bounds) can throw.
 */
internal class RikkaNumberRange private constructor(
    val min: Double,
    val max: Double,
) {
    val isPoint: Boolean get() = max <= min

    fun clamp(value: Double): Double = when {
        value.isNaN() -> min
        value < min -> min
        value > max -> max
        else -> value
    }

    fun fraction(value: Double): Float {
        if (max <= min) return 0f
        val v = clamp(value)
        if (v <= min) return 0f
        if (v >= max) return 1f
        val span = max - min
        val ratio = if (span.isFinite()) {
            (v - min) / span
        } else {
            // Avoid overflow for ranges spanning huge magnitudes, e.g. -1e308..1e308.
            val halfSpan = max * 0.5 - min * 0.5
            if (halfSpan.isFinite() && halfSpan > 0.0) (v * 0.5 - min * 0.5) / halfSpan else Double.NaN
        }
        return if (ratio.isFinite()) ratio.toFloat().coerceIn(0f, 1f) else 0f
    }

    fun valueAt(fraction: Float): Double {
        if (max <= min) return min
        val f = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
        if (f <= 0f) return min
        if (f >= 1f) return max
        val t = f.toDouble()
        // Convex combination avoids `max - min` overflow.
        val candidate = min * (1.0 - t) + max * t
        return if (candidate.isFinite()) clamp(candidate) else min
    }

    companion object {
        fun of(rawMin: Double, rawMax: Double, fallbackSpan: Double): RikkaNumberRange {
            val lo = if (rawMin.isFinite()) rawMin else 0.0
            val span = if (fallbackSpan.isFinite() && fallbackSpan > 0.0) fallbackSpan else 1.0
            val hi = when {
                !rawMax.isFinite() -> extendUpperSafely(lo, span)
                rawMax < lo -> extendUpperSafely(lo, span)
                else -> rawMax
            }
            return RikkaNumberRange(lo, if (hi.isFinite() && hi >= lo) hi else lo)
        }

        private fun extendUpperSafely(lo: Double, span: Double): Double {
            val candidate = lo + span
            if (candidate.isFinite() && candidate > lo) return candidate
            val next = Math.nextUp(lo)
            return if (next.isFinite() && next > lo) next else lo
        }
    }
}

internal fun sanitizeRikkaStep(raw: Double): Double =
    if (raw.isFinite() && raw > 0.0) raw else 1.0

private fun roundHalfUp(value: Double): Double =
    if (value.isFinite()) floor(value + 0.5) else value

internal fun roundRikkaStepperWrite(value: Double, range: RikkaNumberRange, step: Double): Double {
    val clamped = range.clamp(value)
    val rounded = if (step >= 1.0 && range.min == roundHalfUp(range.min)) {
        roundHalfUp(clamped)
    } else {
        val scaled = clamped * 1000.0
        if (scaled.isFinite()) roundHalfUp(scaled) / 1000.0 else clamped
    }
    return range.clamp(if (rounded.isFinite()) rounded else clamped)
}

internal data class RikkaStepperModel(
    val range: RikkaNumberRange,
    val step: Double,
    val current: Double,
) {
    val canDecrease: Boolean get() = resolveWrite(current - step)?.let { it < current } == true
    val canIncrease: Boolean get() = resolveWrite(current + step)?.let { it > current } == true

    fun resolveWrite(next: Double): Double? {
        if (next.isNaN()) return null
        val written = roundRikkaStepperWrite(next, range, step)
        return if (written.isFinite()) range.clamp(written) else null
    }
}

internal fun resolveRikkaStepperModel(props: Map<String, Any?>): RikkaStepperModel {
    val rawCur = RikkaUiExpr.toDouble(props["value"])
    val fallbackMin = if (rawCur.isFinite() && rawCur < 1.0) minOf(0.0, rawCur) else 0.0
    val minVal = props["min"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() } ?: fallbackMin
    val maxVal = props["max"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() } ?: 99.0
    val step = sanitizeRikkaStep(RikkaUiExpr.toDouble(props["step"]))
    val range = RikkaNumberRange.of(minVal, maxVal, maxOf(step, 1.0))
    val rawValue = if (rawCur.isFinite()) rawCur else range.min
    return RikkaStepperModel(range, step, range.clamp(rawValue))
}

internal data class RikkaSliderModel(
    val range: RikkaNumberRange,
    val step: Double,
    val current: Double,
) {
    val fraction: Float get() = range.fraction(current)

    val steps: Int
        get() {
            val span = range.max - range.min
            if (!span.isFinite() || span <= 0.0) return 0
            val intervals = span / step
            return if (intervals.isFinite() && intervals in 2.0..1001.0 && abs(intervals - round(intervals)) < 1e-6) {
                round(intervals).toInt() - 1
            } else {
                0
            }
        }

    fun resolveWrite(next: Double): Double? {
        if (!next.isFinite()) return null
        val target = range.clamp(next)
        val offset = (target - range.min) / step
        val snapped = if (offset.isFinite()) {
            val candidate = range.min + round(offset) * step
            if (candidate.isFinite()) range.clamp(candidate) else target
        } else {
            target
        }
        val scaled = snapped * 1e9
        val rounded = if (scaled.isFinite()) round(scaled) / 1e9 else snapped
        val bounded = if (rounded.isFinite()) range.clamp(rounded) else snapped
        return if (bounded.isFinite()) bounded else null
    }
}

internal fun resolveRikkaSliderModel(props: Map<String, Any?>): RikkaSliderModel {
    val minVal = RikkaUiExpr.toDouble(props["min"]).let { if (it.isFinite()) it else 0.0 }
    val rawMax = props["max"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() } ?: 100.0
    val step = sanitizeRikkaStep(RikkaUiExpr.toDouble(props["step"]))
    val range = RikkaNumberRange.of(minVal, rawMax, 1.0)
    val rawVal = RikkaUiExpr.toDouble(props["value"]).let { if (it.isFinite()) it else range.min }
    return RikkaSliderModel(range, step, range.clamp(rawVal))
}

internal data class RikkaGaugeModel(
    val range: RikkaNumberRange,
    val current: Double,
) {
    val fraction: Float get() = range.fraction(current)
}

internal fun resolveRikkaGaugeModel(props: Map<String, Any?>): RikkaGaugeModel {
    val minVal = RikkaUiExpr.toDouble(props["min"]).let { if (it.isFinite()) it else 0.0 }
    val rawMax = props["max"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() } ?: 100.0
    val range = RikkaNumberRange.of(minVal, rawMax, 100.0)
    val rawVal = RikkaUiExpr.toDouble(props["value"]).let { if (it.isFinite()) it else range.min }
    return RikkaGaugeModel(range, range.clamp(rawVal))
}
