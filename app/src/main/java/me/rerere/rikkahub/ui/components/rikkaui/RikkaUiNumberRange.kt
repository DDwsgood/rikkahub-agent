package me.rerere.rikkahub.ui.components.rikkaui

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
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

internal data class IntervalBounds(
    val code: String,
    val leftOpen: Boolean,
    val rightOpen: Boolean,
)

internal fun normalizeIntervalBounds(raw: Any?): IntervalBounds {
    val s = raw?.toString()?.trim()?.lowercase().orEmpty()
    return when (s) {
        "()", "open" -> IntervalBounds("()", leftOpen = true, rightOpen = true)
        "(]", "left-open", "open-closed" -> IntervalBounds("(]", leftOpen = true, rightOpen = false)
        "[)", "right-open", "closed-open" -> IntervalBounds("[)", leftOpen = false, rightOpen = true)
        else -> IntervalBounds("[]", leftOpen = false, rightOpen = false)
    }
}

internal data class FitOutcome<T>(
    val ok: Boolean,
    val value: T?,
    val rejected: Boolean,
    val errored: Boolean,
)

internal fun evalNumericFit(
    fitFn: RikkaUiExpr.PureArrow?,
    candidate: Double,
    onWarn: ((String) -> Unit)? = null,
): FitOutcome<Double> {
    if (fitFn == null) return FitOutcome(ok = true, value = candidate, rejected = false, errored = false)
    return try {
        val res = RikkaUiExpr.withFreshStepBudget { fitFn.call(listOf(candidate)) }
        when {
            res == null || res == false -> FitOutcome(ok = false, value = null, rejected = true, errored = false)
            res is Number && res.toDouble().isFinite() -> FitOutcome(ok = true, value = res.toDouble(), rejected = false, errored = false)
            else -> {
                onWarn?.invoke("fit must return a finite number or null; ignoring fit")
                FitOutcome(ok = true, value = candidate, rejected = false, errored = true)
            }
        }
    } catch (e: Throwable) {
        onWarn?.invoke("fit threw an error (${e.message}); ignoring fit")
        FitOutcome(ok = true, value = candidate, rejected = false, errored = true)
    }
}

internal fun evalTextFit(
    fitFn: RikkaUiExpr.PureArrow?,
    candidate: Any,
    isNumber: Boolean,
    onWarn: ((String) -> Unit)? = null,
): FitOutcome<Any> {
    if (fitFn == null) return FitOutcome(ok = true, value = candidate, rejected = false, errored = false)
    return try {
        val res = RikkaUiExpr.withFreshStepBudget { fitFn.call(listOf(candidate)) }
        when {
            res == null || res == false -> FitOutcome(ok = false, value = null, rejected = true, errored = false)
            isNumber -> {
                if (res is Number && res.toDouble().isFinite()) {
                    FitOutcome(ok = true, value = res.toDouble(), rejected = false, errored = false)
                } else {
                    onWarn?.invoke("TextInput number fit must return a finite number or null; ignoring fit")
                    FitOutcome(ok = true, value = candidate, rejected = false, errored = true)
                }
            }
            res is String -> FitOutcome(ok = true, value = res, rejected = false, errored = false)
            res is Number && res.toDouble().isFinite() -> FitOutcome(ok = true, value = RikkaUiExpr.formatNum(res.toDouble()), rejected = false, errored = false)
            else -> {
                onWarn?.invoke("TextInput fit must return a string, number, or null; ignoring fit")
                FitOutcome(ok = true, value = candidate, rejected = false, errored = true)
            }
        }
    } catch (e: Throwable) {
        onWarn?.invoke("fit threw an error (${e.message}); ignoring fit")
        FitOutcome(ok = true, value = candidate, rejected = false, errored = true)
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
    private val fitFn: RikkaUiExpr.PureArrow? = null,
    private val onWarn: ((String) -> Unit)? = null,
) {
    private var fitBroken = false

    val canDecrease: Boolean get() = resolveWrite(current - step, directionHint = -1)?.let { it < current } == true
    val canIncrease: Boolean get() = resolveWrite(current + step, directionHint = 1)?.let { it > current } == true

    private fun testFit(v: Double): FitOutcome<Double> {
        if (fitFn == null || fitBroken) return FitOutcome(ok = true, value = v, rejected = false, errored = false)
        val r = evalNumericFit(fitFn, v) { msg -> if (!fitBroken) onWarn?.invoke(msg) }
        if (r.errored) fitBroken = true
        return r
    }

    fun resolveWrite(next: Double, directionHint: Int = 0): Double? {
        if (next.isNaN()) return null
        val written = roundRikkaStepperWrite(next, range, step)
        if (!written.isFinite()) return null
        val clamped = range.clamp(written)
        if (fitFn == null || fitBroken) return clamped
        val r0 = testFit(clamped)
        if (r0.ok) return range.clamp(r0.value!!)
        val dir = when {
            directionHint > 0 -> 1
            directionHint < 0 -> -1
            next > current -> 1
            next < current -> -1
            else -> 0
        }
        if (dir != 0) {
            var prev = clamped
            for (k in 1..64) {
                val probe = roundRikkaStepperWrite(clamped + dir * k * step, range, step)
                if (probe == prev) break
                prev = probe
                val rk = testFit(probe)
                if (rk.errored) return clamped
                if (rk.ok) return range.clamp(rk.value!!)
                if ((dir > 0 && probe >= range.max) || (dir < 0 && probe <= range.min)) break
            }
            return null
        }
        for (k in 1..64) {
            for (s in intArrayOf(-1, 1)) {
                val probe = roundRikkaStepperWrite(clamped + s * k * step, range, step)
                val rk = testFit(probe)
                if (rk.errored) return clamped
                if (rk.ok) return range.clamp(rk.value!!)
            }
        }
        return null
    }
}

internal fun resolveRikkaStepperModel(
    props: Map<String, Any?>,
    onWarn: ((String) -> Unit)? = null,
): RikkaStepperModel {
    val rawCur = RikkaUiExpr.toDouble(props["value"])
    val fallbackMin = if (rawCur.isFinite() && rawCur < 1.0) minOf(0.0, rawCur) else 0.0
    val minVal = props["min"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() } ?: fallbackMin
    val maxVal = props["max"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() } ?: 99.0
    val step = sanitizeRikkaStep(RikkaUiExpr.toDouble(props["step"]))
    val range = RikkaNumberRange.of(minVal, maxVal, maxOf(step, 1.0))
    val rawValue = if (rawCur.isFinite()) rawCur else range.min
    val fitFn = props["fit"] as? RikkaUiExpr.PureArrow
    return RikkaStepperModel(range, step, range.clamp(rawValue), fitFn, onWarn)
}

internal data class SliderSnap(
    val value: Double,
    val kind: String, // "feature" | "break" | "pole"
    val label: String = "",
    val snap: Boolean = true,
)

internal data class SliderForbiddenPoint(
    val frac: Double,
    val value: Double,
)

internal data class SliderSnapResult(
    val value: Double,
    val snap: SliderSnap?,
)

private val sliderSnapCache = object : LinkedHashMap<Any, List<SliderSnap>>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, List<SliderSnap>>?): Boolean = size > 64
}

private fun extractSliderSnaps(
    props: Map<String, Any?>,
    range: RikkaNumberRange,
    isLog: Boolean,
): List<SliderSnap> {
    val out = ArrayList<SliderSnap>()
    val span = range.max - range.min
    val tol = if (span > 0.0) span * 1e-4 else 1e-6

    fun push(v: Double, kind: String, label: String, snapFlag: Boolean? = null) {
        if (!v.isFinite()) return
        if (v < range.min - tol || v > range.max + tol) return
        val clamped = range.clamp(v)
        val isPole = kind == "pole"
        val allowSnap = snapFlag ?: !isPole
        val hitIdx = out.indexOfFirst { abs(it.value - clamped) <= tol }
        if (hitIdx >= 0) {
            val hit = out[hitIdx]
            if (isPole) {
                out[hitIdx] = hit.copy(kind = "pole", snap = false, label = label.ifEmpty { hit.label })
            } else if (kind == "break" && hit.kind != "pole" && hit.kind != "break") {
                out[hitIdx] = hit.copy(kind = "break", label = label.ifEmpty { hit.label })
            }
            return
        }
        out.add(SliderSnap(clamped, kind, label, allowSnap))
    }

    fun normKind(raw: Any?): String = when (raw?.toString()?.trim()?.lowercase()) {
        "pole", "asymptote" -> "pole"
        "break", "jump", "discontinuity" -> "break"
        else -> "feature"
    }

    val fnSources = ArrayList<RikkaUiExpr.PureArrow>()
    when (val rawSnaps = props["snaps"]) {
        is RikkaUiExpr.PureArrow -> fnSources.add(rawSnaps)
        is List<*> -> {
            for (it in rawSnaps.take(48)) {
                when (it) {
                    is RikkaUiExpr.PureArrow -> fnSources.add(it)
                    is Number -> push(it.toDouble(), "feature", "", true)
                    is Map<*, *> -> {
                        val v = RikkaUiExpr.toDouble(it["value"] ?: it["x"])
                        val kind = normKind(it["kind"] ?: it["type"])
                        val explicitSnap = if (it.containsKey("snap")) RikkaUiExpr.isTruthy(it["snap"]) else null
                        val lbl = it["label"]?.toString()?.take(24).orEmpty()
                        push(v, kind, lbl, explicitSnap)
                    }
                }
            }
        }
    }
    when (val rawSnapTo = props["snapTo"]) {
        is RikkaUiExpr.PureArrow -> fnSources.add(rawSnapTo)
        is List<*> -> rawSnapTo.forEach { if (it is RikkaUiExpr.PureArrow) fnSources.add(it) }
    }

    if (fnSources.isNotEmpty() && span > 0.0 && (!isLog || range.min > 0.0)) {
        val key = listOf(range.min, range.max, isLog, fnSources.map { RikkaUiExpr.plotKeyValue(it) })
        val cached = synchronized(sliderSnapCache) { sliderSnapCache[key] }
        val computed = cached ?: extractPlotSliderSnaps(fnSources, range.min, range.max, isLog).also { res ->
            synchronized(sliderSnapCache) { sliderSnapCache[key] = res }
        }
        for (item in computed) push(item.value, item.kind, item.label, item.snap)
    }
    return out.sortedBy { it.value }.take(32)
}

internal class RikkaSliderModel(
    val range: RikkaNumberRange,
    val step: Double,
    val current: Double,
    val isContinuous: Boolean,
    val scaleMode: String, // "linear" | "log" | "custom"
    val scaleWarning: String?,
    val isInterval: Boolean,
    val currentRange: Pair<Double, Double>?,
    val bounds: IntervalBounds,
    val snaps: List<SliderSnap>,
    val forbiddenRanges: List<Pair<Double, Double>>,
    val forbiddenPoints: List<SliderForbiddenPoint>,
    val fitBroken: Boolean,
    val minSpan: Double,
    val tickCount: Int,
    private val fracFn: (Double) -> Double,
    private val valFn: (Double) -> Double,
    private val snapFn: (Double, Double, Double?, Double?) -> SliderSnapResult,
    private val snapAtFn: (Double) -> SliderSnap?,
    private val writeScalarFn: (Double, Double) -> Double?,
    private val writeIntervalFn: (Double, Double, String?, Double) -> Pair<Double, Double>?,
    private val panIntervalFn: (Pair<Double, Double>, Double) -> Pair<Double, Double>?,
) {
    val isLog: Boolean get() = scaleMode == "log"
    val fraction: Float get() = fracOf(current).toFloat().coerceIn(0f, 1f)

    val steps: Int
        get() {
            if (isContinuous) return 0
            val span = range.max - range.min
            if (!span.isFinite() || span <= 0.0) return 0
            val intervals = span / step
            return if (intervals.isFinite() && intervals in 2.0..1001.0 && abs(intervals - round(intervals)) < 1e-6) {
                round(intervals).toInt() - 1
            } else {
                0
            }
        }

    fun fracOf(value: Double): Double = fracFn(value)
    fun valAt(frac: Double): Double = valFn(frac)
    fun applySnap(rawVal: Double, snapRadiusFrac: Double, excludeLow: Double? = null, excludeHigh: Double? = null): SliderSnapResult =
        snapFn(rawVal, snapRadiusFrac, excludeLow, excludeHigh)
    fun snapAt(value: Double): SliderSnap? = snapAtFn(value)
    fun resolveWrite(next: Double, snapRadiusFrac: Double = 0.0): Double? = writeScalarFn(next, snapRadiusFrac)
    fun resolveIntervalWrite(a: Double, b: Double, anchor: String? = null, snapRadiusFrac: Double = 0.0): Pair<Double, Double>? =
        writeIntervalFn(a, b, anchor, snapRadiusFrac)
    fun panInterval(startPair: Pair<Double, Double>, deltaFrac: Double): Pair<Double, Double>? =
        panIntervalFn(startPair, deltaFrac)
}

internal fun resolveRikkaSliderModel(
    props: Map<String, Any?>,
    forcedKind: String? = null,
    onWarn: ((String) -> Unit)? = null,
): RikkaSliderModel {
    val minVal = RikkaUiExpr.toDouble(props["min"]).let { if (it.isFinite()) it else 0.0 }
    val rawMax = props["max"]?.let { RikkaUiExpr.toDouble(it) }?.takeIf { it.isFinite() } ?: 100.0
    val range = RikkaNumberRange.of(minVal, rawMax, 1.0)
    val span = range.max - range.min

    val rawStepProp = props["step"]
    val stepIsAny = rawStepProp is String && rawStepProp.trim().equals("any", ignoreCase = true)
    val rawStepNum = if (rawStepProp != null && !stepIsAny) RikkaUiExpr.toDouble(rawStepProp) else Double.NaN
    val hasExplicitNumericStep = rawStepNum.isFinite() && rawStepNum > 0.0
    val customScaleFn = props["scale"] as? RikkaUiExpr.PureArrow
    val isLogRequested = props["scale"] is String && (props["scale"] as String).trim().equals("log", ignoreCase = true)
    val hasFnSnaps = props["snaps"] is RikkaUiExpr.PureArrow ||
        props["snapTo"] is RikkaUiExpr.PureArrow ||
        ((props["snaps"] as? List<*>)?.any { it is RikkaUiExpr.PureArrow } == true) ||
        ((props["snapTo"] as? List<*>)?.any { it is RikkaUiExpr.PureArrow } == true)

    val isContinuous = when (forcedKind) {
        "continuous" -> true
        "discrete" -> false
        else -> stepIsAny || (!hasExplicitNumericStep && (isLogRequested || customScaleFn != null || props["bounds"] != null || hasFnSnaps))
    }
    val step = if (isContinuous) 0.0 else sanitizeRikkaStep(if (hasExplicitNumericStep) rawStepNum else 1.0)

    var scaleMode = "linear"
    var scaleWarning: String? = null
    var logLo = 0.0
    var logHi = 1.0
    var activeScaleFn: RikkaUiExpr.PureArrow? = null
    var customMin = range.min
    var customMax = range.max

    if (customScaleFn != null) {
        val ys = ArrayList<Double>(17)
        var valid = true
        try {
            RikkaUiExpr.withFreshStepBudget {
                for (i in 0..16) {
                    val y = RikkaUiExpr.toDouble(customScaleFn.call(listOf(i / 16.0)))
                    if (!y.isFinite() || (i > 0 && y <= ys[i - 1])) {
                        valid = false
                        break
                    }
                    ys.add(y)
                }
            }
        } catch (_: Throwable) {
            valid = false
        }
        if (valid && ys.size == 17 && ys[16] > ys[0]) {
            scaleMode = "custom"
            activeScaleFn = customScaleFn
            customMin = ys[0]
            customMax = ys[16]
        } else {
            scaleWarning = "Slider scale function must be strictly increasing on [0, 1]; falling back to linear scale"
            onWarn?.invoke(scaleWarning)
        }
    } else if (isLogRequested && range.min > 0.0 && range.max > range.min) {
        scaleMode = "log"
        logLo = log10(range.min)
        logHi = log10(range.max)
    }
    val isLog = scaleMode == "log"

    fun valAt(f: Double): Double {
        val cf = if (f.isFinite()) f.coerceIn(0.0, 1.0) else 0.0
        val fn = activeScaleFn
        if (scaleMode == "custom" && fn != null) {
            try {
                val y = RikkaUiExpr.toDouble(RikkaUiExpr.withFreshStepBudget { fn.call(listOf(cf)) })
                if (y.isFinite()) return range.clamp(y)
            } catch (_: Throwable) {}
            return range.valueAt(cf.toFloat())
        }
        if (scaleMode == "log") return range.clamp(10.0.pow(logLo + cf * (logHi - logLo)))
        return range.valueAt(cf.toFloat())
    }

    fun fracOf(v: Double): Double {
        if (!v.isFinite()) return 0.0
        val c = range.clamp(v)
        val fn = activeScaleFn
        if (scaleMode == "custom" && fn != null) {
            if (c <= customMin) return 0.0
            if (c >= customMax) return 1.0
            return try {
                RikkaUiExpr.withFreshStepBudget {
                    var lo = 0.0
                    var hi = 1.0
                    for (i in 0 until 44) {
                        val mid = (lo + hi) * 0.5
                        val ym = RikkaUiExpr.toDouble(fn.call(listOf(mid)))
                        if (!ym.isFinite()) return@withFreshStepBudget range.fraction(c).toDouble()
                        if (ym < c) lo = mid else hi = mid
                    }
                    (lo + hi) * 0.5
                }
            } catch (_: Throwable) {
                range.fraction(c).toDouble()
            }
        }
        if (scaleMode == "log") {
            return ((log10(max(range.min, c)) - logLo) / (logHi - logLo)).coerceIn(0.0, 1.0)
        }
        return range.fraction(c).toDouble()
    }

    fun cleanContinuous(v: Double): Double {
        if (!v.isFinite()) return range.min
        val c = range.clamp(v)
        if (c == range.min || c == range.max) return c
        if (scaleMode == "log") {
            val mag = 10.0.pow(floor(log10(abs(c))) - 2.0)
            val r = round(c / mag) * mag
            return range.clamp(round(r * 1e9) / 1e9)
        }
        var localSpan = span
        if (scaleMode == "custom") {
            val f = fracOf(c)
            val dVal = abs(valAt(min(1.0, f + 0.005)) - valAt(max(0.0, f - 0.005))) / 0.01
            if (dVal.isFinite() && dVal > 0.0) localSpan = dVal
        }
        if (!localSpan.isFinite() || localSpan <= 0.0) return c
        val digits = when {
            localSpan >= 500.0 -> 0
            localSpan >= 50.0 -> 1
            localSpan >= 5.0 -> 2
            localSpan >= 0.5 -> 3
            localSpan >= 0.05 -> 4
            else -> 5
        }
        val k = 10.0.pow(digits)
        val r = round(c * k) / k
        val clean = if (r == 0.0) 0.0 else r
        return range.clamp(clean)
    }

    fun snapStepOnly(next: Double): Double? {
        if (!next.isFinite()) return null
        val target = range.clamp(next)
        if (isContinuous) return cleanContinuous(target)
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
        return if (bounded.isFinite()) (if (bounded == 0.0) 0.0 else bounded) else null
    }

    var tickCount = 0
    if (!isContinuous && span.isFinite() && span > 0.0) {
        val iv = span / step
        if (iv.isFinite() && iv in 2.0..20.0 && abs(iv - round(iv)) < 1e-6) {
            tickCount = round(iv).toInt()
        }
    }

    val bounds = normalizeIntervalBounds(props["bounds"])
    val snaps = extractSliderSnaps(props, range, isLog)

    val fitFn = props["fit"] as? RikkaUiExpr.PureArrow
    var fitBroken = false
    var fitWarned = false
    fun checkFit(v: Double): FitOutcome<Double> {
        if (fitFn == null || fitBroken) return FitOutcome(ok = true, value = v, rejected = false, errored = false)
        val r = evalNumericFit(fitFn, v) { msg ->
            if (!fitWarned) {
                fitWarned = true
                onWarn?.invoke(msg)
            }
        }
        if (r.errored) fitBroken = true
        return r
    }

    val forbiddenRanges = ArrayList<Pair<Double, Double>>()
    val forbiddenPoints = ArrayList<SliderForbiddenPoint>()
    if (fitFn != null && span > 0.0) {
        if (!isContinuous && step > 0.0 && span / step <= 200.0) {
            val cnt = round(span / step).toInt()
            val grid = ArrayList<Triple<Double, Double, Boolean>>(cnt + 1)
            try {
                RikkaUiExpr.withFreshStepBudget {
                    for (k in 0..cnt) {
                        val v = snapStepOnly(range.min + k * step) ?: continue
                        val res = fitFn.call(listOf(v))
                        when {
                            res == null || res == false -> grid.add(Triple(fracOf(v), v, false))
                            res is Number && res.toDouble().isFinite() -> grid.add(Triple(fracOf(v), v, true))
                            else -> {
                                fitBroken = true
                                if (!fitWarned) { fitWarned = true; onWarn?.invoke("fit must return a finite number or null; ignoring fit") }
                                break
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                fitBroken = true
                if (!fitWarned) { fitWarned = true; onWarn?.invoke("fit threw an error (${e.message}); ignoring fit") }
            }
            if (!fitBroken && grid.size == cnt + 1) {
                var i = 0
                while (i <= cnt) {
                    if (!grid[i].third) {
                        val sIdx = i
                        while (i <= cnt && !grid[i].third) i++
                        val eIdx = i - 1
                        if (sIdx == eIdx) forbiddenPoints.add(SliderForbiddenPoint(grid[sIdx].first, grid[sIdx].second))
                        else forbiddenRanges.add(grid[sIdx].first to grid[eIdx].first)
                    } else i++
                }
            }
        } else {
            val nSamples = 96
            val states = ArrayList<Triple<Double, Double, Boolean>>(nSamples + 1)
            try {
                RikkaUiExpr.withFreshStepBudget {
                    for (i in 0..nSamples) {
                        val f = i.toDouble() / nSamples
                        val v = when (i) {
                            0 -> range.min
                            nSamples -> range.max
                            else -> cleanContinuous(valAt(f))
                        }
                        val res = fitFn.call(listOf(v))
                        when {
                            res == null || res == false -> states.add(Triple(f, v, false))
                            res is Number && res.toDouble().isFinite() -> states.add(Triple(f, v, true))
                            else -> {
                                fitBroken = true
                                if (!fitWarned) { fitWarned = true; onWarn?.invoke("fit must return a finite number or null; ignoring fit") }
                                break
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                fitBroken = true
                if (!fitWarned) { fitWarned = true; onWarn?.invoke("fit threw an error (${e.message}); ignoring fit") }
            }
            if (!fitBroken && states.size == nSamples + 1) {
                fun refineBoundary(fBad: Double, fGood: Double): Double {
                    var a = fBad
                    var b = fGood
                    for (k in 0 until 8) {
                        val m = (a + b) * 0.5
                        val r = checkFit(valAt(m))
                        if (r.errored) break
                        if (r.ok) b = m else a = m
                    }
                    return (a + b) * 0.5
                }
                var i = 0
                while (i <= nSamples) {
                    if (!states[i].third) {
                        val startIdx = i
                        while (i <= nSamples && !states[i].third) i++
                        val endIdx = i - 1
                        if (startIdx == endIdx && (startIdx == 0 || startIdx == nSamples)) {
                            forbiddenPoints.add(SliderForbiddenPoint(states[startIdx].first, states[startIdx].second))
                        } else {
                            val fL = if (startIdx > 0) refineBoundary(states[startIdx].first, states[startIdx - 1].first) else 0.0
                            val fR = if (endIdx < nSamples) refineBoundary(states[endIdx].first, states[endIdx + 1].first) else 1.0
                            if (fR - fL > 0.006) forbiddenRanges.add(fL to fR)
                            else forbiddenPoints.add(SliderForbiddenPoint((fL + fR) * 0.5, states[startIdx].second))
                        }
                    } else i++
                }
                fun insideForbidden(f: Double): Boolean =
                    forbiddenRanges.any { (a, b) -> f >= a - 0.006 && f <= b + 0.006 } ||
                        forbiddenPoints.any { abs(it.frac - f) <= 0.008 }
                for (sp in snaps) {
                    if (!checkFit(sp.value).ok) {
                        val f = fracOf(sp.value)
                        if (!insideForbidden(f)) forbiddenPoints.add(SliderForbiddenPoint(f, sp.value))
                    }
                }
            }
        }
    }

    fun fitNearest(cand: Double, candFrac: Double, loLimit: Double?, hiLimit: Double?): Double? {
        val loB = max(range.min, loLimit ?: range.min)
        val hiB = min(range.max, hiLimit ?: range.max)
        val clampedCand = cand.coerceIn(loB, hiB)
        if (fitFn == null || fitBroken) return clampedCand
        val r0 = checkFit(clampedCand)
        if (r0.errored) return clampedCand
        if (r0.ok) {
            val out = range.clamp(r0.value!!)
            if (out in (loB - 1e-12)..(hiB + 1e-12)) return out.coerceIn(loB, hiB)
        }
        if (!isContinuous && step > 0.0) {
            val maxSteps = min(400, (span / step).toInt() + 2)
            var bestVal: Double? = null
            var bestDist = Double.POSITIVE_INFINITY
            for (k in 1..maxSteps) {
                var foundAtK = false
                for (dir in intArrayOf(-1, 1)) {
                    val raw = clampedCand + dir * k * step
                    if (raw < loB - 1e-9 || raw > hiB + 1e-9) continue
                    val sv = snapStepOnly(raw) ?: continue
                    if (sv < loB - 1e-9 || sv > hiB + 1e-9) continue
                    val rk = checkFit(sv)
                    if (rk.errored) return clampedCand
                    if (rk.ok) {
                        val v = range.clamp(rk.value!!).coerceIn(loB, hiB)
                        val d = abs(fracOf(v) - candFrac)
                        if (d < bestDist) { bestDist = d; bestVal = v }
                        foundAtK = true
                    }
                }
                if (foundAtK) break
            }
            return bestVal
        }
        val fLo = fracOf(loB)
        val fHi = fracOf(hiB)
        val f0 = candFrac.coerceIn(fLo, fHi)
        val df = 1.0 / 128.0
        var bestVal: Double? = null
        var bestDist = Double.POSITIVE_INFINITY
        for (dir in intArrayOf(-1, 1)) {
            var prevBad = f0
            for (k in 1..130) {
                val fk = (f0 + dir * k * df).coerceIn(fLo, fHi)
                val vk = valAt(fk)
                val rk = checkFit(vk)
                if (rk.errored) return clampedCand
                if (rk.ok) {
                    var a = prevBad
                    var b = fk
                    var goodVal = range.clamp(rk.value!!).coerceIn(loB, hiB)
                    for (it in 0 until 16) {
                        val m = (a + b) * 0.5
                        val rm = checkFit(valAt(m))
                        if (rm.errored) break
                        if (rm.ok) {
                            b = m
                            goodVal = range.clamp(rm.value!!).coerceIn(loB, hiB)
                        } else a = m
                    }
                    val cleaned = cleanContinuous(goodVal)
                    if (cleaned in (loB - 1e-12)..(hiB + 1e-12)) {
                        val rc = checkFit(cleaned)
                        if (!rc.errored && rc.ok) goodVal = range.clamp(rc.value!!).coerceIn(loB, hiB)
                    }
                    val d = abs(fracOf(goodVal) - f0)
                    if (d < bestDist) { bestDist = d; bestVal = goodVal }
                    break
                }
                prevBad = fk
                if ((dir < 0 && fk <= fLo) || (dir > 0 && fk >= fHi)) break
            }
        }
        return bestVal
    }

    val rawValProp = props["value"]
    val isInterval = rawValProp is List<*>
    val rawMinSpan = props["minSpan"]?.let { RikkaUiExpr.toDouble(it) } ?: Double.NaN
    val minSpan = if (isContinuous) {
        if (isLog) {
            if (rawMinSpan.isFinite() && rawMinSpan > 0.0) min(rawMinSpan, span * 0.9) else 0.0
        } else {
            if (rawMinSpan.isFinite() && rawMinSpan > 0.0) min(rawMinSpan, span) else span * 0.01
        }
    } else {
        if (rawMinSpan.isFinite() && rawMinSpan > 0.0) min(rawMinSpan, max(0.0, span)) else min(step, max(0.0, span))
    }
    val minFracGap = if (isContinuous) {
        if (scaleMode != "linear") 0.025 else if (span > 0.0) min(0.95, minSpan / span) else 0.0
    } else {
        if (span > 0.0) min(0.95, minSpan / span) else 0.0
    }

    val rawScalar = if (!isInterval) RikkaUiExpr.toDouble(rawValProp) else Double.NaN
    val current = if (isContinuous) {
        cleanContinuous(if (rawScalar.isFinite()) rawScalar else range.min)
    } else {
        range.clamp(if (rawScalar.isFinite()) rawScalar else range.min)
    }

    val currentRange: Pair<Double, Double>? = if (isInterval) {
        val list = rawValProp as List<*>
        val a0 = RikkaUiExpr.toDouble(list.getOrNull(0))
        val b0 = RikkaUiExpr.toDouble(list.getOrNull(1))
        var lo = snapStepOnly(if (a0.isFinite()) a0 else range.min) ?: range.min
        var hi = snapStepOnly(if (b0.isFinite()) b0 else range.max) ?: range.max
        if (lo > hi) { val t = lo; lo = hi; hi = t }
        if (fracOf(hi) - fracOf(lo) < minFracGap && span > 0.0) {
            val fHi = min(1.0, fracOf(lo) + minFracGap)
            hi = snapStepOnly(valAt(fHi)) ?: range.max
            if (fracOf(hi) - fracOf(lo) < minFracGap) {
                lo = snapStepOnly(valAt(max(0.0, fracOf(hi) - minFracGap))) ?: range.min
            }
        }
        lo to hi
    } else null

    fun applySnap(rawVal: Double, snapRadiusFrac: Double, excludeLow: Double?, excludeHigh: Double?): SliderSnapResult {
        if (snaps.isEmpty() || !rawVal.isFinite()) return SliderSnapResult(snapStepOnly(rawVal) ?: range.min, null)
        val f = fracOf(rawVal)
        var best: SliderSnap? = null
        var bestVal = range.min
        var bestDist = snapRadiusFrac
        for (s in snaps) {
            if (!s.snap) continue
            if (excludeLow != null && s.value < excludeLow - 1e-12) continue
            if (excludeHigh != null && s.value > excludeHigh + 1e-12) continue
            val fitRes = checkFit(s.value)
            if (!fitRes.ok) continue
            val finalV = range.clamp(fitRes.value!!)
            if (excludeLow != null && finalV < excludeLow - 1e-12) continue
            if (excludeHigh != null && finalV > excludeHigh + 1e-12) continue
            val d = abs(fracOf(s.value) - f)
            if (d <= bestDist) {
                bestDist = d
                best = s
                bestVal = finalV
            }
        }
        return if (best != null) SliderSnapResult(bestVal, best)
        else SliderSnapResult(snapStepOnly(rawVal) ?: range.min, null)
    }

    fun snapAt(value: Double): SliderSnap? {
        if (snaps.isEmpty() || !value.isFinite()) return null
        val eps = if (span > 0.0) span * 1e-4 else 1e-6
        return snaps.firstOrNull { it.snap && abs(it.value - value) <= eps }
    }

    fun resolveWrite(next: Double, snapRadiusFrac: Double): Double? {
        if (!next.isFinite()) return null
        val cand = snapStepOnly(next) ?: return null
        if (snapRadiusFrac > 0.0 && snaps.isNotEmpty()) {
            val s = applySnap(next, snapRadiusFrac, null, null)
            if (s.snap != null) return s.value
        }
        return fitNearest(cand, fracOf(cand), null, null)
    }

    fun resolveIntervalWrite(a: Double, b: Double, anchor: String?, snapRadiusFrac: Double): Pair<Double, Double>? {
        var fA = fracOf(a)
        var fB = fracOf(b)
        when (anchor) {
            "start" -> fA = fA.coerceIn(0.0, max(0.0, fB - minFracGap))
            "end" -> fB = fB.coerceIn(min(1.0, fA + minFracGap), 1.0)
            else -> {
                if (fA > fB) { val t = fA; fA = fB; fB = t }
                if (fB - fA < minFracGap) {
                    fB = min(1.0, fA + minFracGap)
                    if (fB - fA < minFracGap) fA = max(0.0, fB - minFracGap)
                }
            }
        }
        var lo = snapStepOnly(if (anchor == "end") a else valAt(fA)) ?: range.min
        var hi = snapStepOnly(if (anchor == "start") b else valAt(fB)) ?: range.max
        if (scaleMode == "linear" && minSpan > 0.0 && hi - lo < minSpan && span >= minSpan) {
            if (anchor == "start") lo = snapStepOnly(max(range.min, hi - minSpan)) ?: range.min
            else hi = snapStepOnly(min(range.max, lo + minSpan)) ?: range.max
        }
        when (anchor) {
            "start" -> {
                val hiLim = if (scaleMode == "linear") hi - minSpan else valAt(max(0.0, fracOf(hi) - minFracGap))
                lo = if (snapRadiusFrac > 0.0 && snaps.isNotEmpty()) {
                    val sr = applySnap(a, snapRadiusFrac, range.min, hiLim)
                    if (sr.snap != null) sr.value else fitNearest(lo, fracOf(lo), range.min, hiLim) ?: return null
                } else {
                    fitNearest(lo, fracOf(lo), range.min, hiLim) ?: return null
                }
            }
            "end" -> {
                val loLim = if (scaleMode == "linear") lo + minSpan else valAt(min(1.0, fracOf(lo) + minFracGap))
                hi = if (snapRadiusFrac > 0.0 && snaps.isNotEmpty()) {
                    val sr = applySnap(b, snapRadiusFrac, loLim, range.max)
                    if (sr.snap != null) sr.value else fitNearest(hi, fracOf(hi), loLim, range.max) ?: return null
                } else {
                    fitNearest(hi, fracOf(hi), loLim, range.max) ?: return null
                }
            }
            else -> {
                lo = fitNearest(lo, fracOf(lo), range.min, range.max) ?: return null
                hi = fitNearest(hi, fracOf(hi), lo, range.max) ?: return null
                if (lo > hi) { val t = lo; lo = hi; hi = t }
            }
        }
        return lo to hi
    }

    fun panInterval(startPair: Pair<Double, Double>, deltaFrac: Double): Pair<Double, Double>? {
        val fA = fracOf(startPair.first)
        val fB = fracOf(startPair.second)
        val d = deltaFrac.coerceIn(-fA, 1.0 - fB)
        var lo: Double
        var hi: Double
        if (!isContinuous && scaleMode == "linear") {
            val width = startPair.second - startPair.first
            lo = snapStepOnly(valAt(fA + d)) ?: range.min
            hi = snapStepOnly(lo + width) ?: range.max
            if (hi > range.max) { hi = range.max; lo = snapStepOnly(hi - width) ?: range.min }
            if (lo < range.min) { lo = range.min; hi = snapStepOnly(lo + width) ?: range.max }
        } else {
            lo = snapStepOnly(valAt(fA + d)) ?: range.min
            hi = snapStepOnly(valAt(fB + d)) ?: range.max
        }
        if (fitFn != null && !fitBroken) {
            val rA = checkFit(lo)
            val rB = checkFit(hi)
            if (!rA.ok || !rB.ok) {
                val fLo = fitNearest(lo, fracOf(lo), range.min, hi) ?: return null
                val fHi = fitNearest(hi, fracOf(hi), fLo, range.max) ?: return null
                lo = fLo
                hi = fHi
            } else {
                lo = range.clamp(rA.value!!)
                hi = range.clamp(rB.value!!)
            }
        }
        return lo to hi
    }

    return RikkaSliderModel(
        range = range,
        step = step,
        current = current,
        isContinuous = isContinuous,
        scaleMode = scaleMode,
        scaleWarning = scaleWarning,
        isInterval = isInterval,
        currentRange = currentRange,
        bounds = bounds,
        snaps = snaps,
        forbiddenRanges = forbiddenRanges,
        forbiddenPoints = forbiddenPoints,
        fitBroken = fitBroken,
        minSpan = minSpan,
        tickCount = tickCount,
        fracFn = ::fracOf,
        valFn = ::valAt,
        snapFn = ::applySnap,
        snapAtFn = ::snapAt,
        writeScalarFn = ::resolveWrite,
        writeIntervalFn = ::resolveIntervalWrite,
        panIntervalFn = ::panInterval,
    )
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
