package me.rerere.rikkahub.ui.components.rikkaui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

// ===================== Data Models =====================

internal data class PlotPoint(
    val x: Double,
    val y: Double?,
    val errLow: Double? = null,
    val errHigh: Double? = null,
    val label: String = "",
)

internal data class PlotLine(
    val label: String,
    val color: Any?,
    val points: List<PlotPoint>,
    val lineStyle: String = "solid",
    val poles: List<Double> = emptyList(),
    val jumps: List<Double> = emptyList(),
    val call: ((Double) -> Double?)? = null,
    val ownDomain: Pair<Double, Double>? = null,
    val isSeries: Boolean = false,
    val mode: String = "line",
    val marker: String = "solid",
    val fitEq: String? = null,
    val fitR2: Double? = null,
    val fitFn: ((Double) -> Double?)? = null,
    val grid: List<PlotPoint> = emptyList(),
    val curveIndex: Int? = null,
    val kind: String = if (isSeries) "series" else if (call != null) "fn" else "param",
)

internal data class PlotTick(
    val value: Double,
    val label: String = "",
)

internal data class PlotTicks(
    val major: List<PlotTick>,
    val minor: List<PlotTick>,
)

internal data class PlotAxisSpec(
    val label: String = "",
    val unit: String = "",
    val log: Boolean = false,
    val format: String = "auto",
    val fixed: Pair<Double, Double>? = null,
    val min: Double? = null,
    val max: Double? = null,
    val tickCount: Int? = null,
    val customTicks: List<PlotTick>? = null,
)

internal data class PlotKeyPoint(
    val x: Double,
    val y: Double,
    val label: String,
    val tone: Any?,
    val marker: String,
    val guides: Boolean,
    val autoKind: String? = null,
    val lineIndex: Int? = null,
    val showValue: Boolean = false,
    val autoExtra: List<String> = emptyList(),
)

internal data class PlotGuide(
    val kind: String, // "asymptote" | "ref"
    val x: Double? = null,
    val slope: Double? = null,
    val intercept: Double? = null,
    val label: String = "",
    val tone: Any? = null,
    val lineStyle: String = "dashed",
    val call: ((Double) -> Double?)? = null,
    val points: List<PlotPoint>? = null,
)

internal data class PlotAreaStrip(
    val x: Double,
    val topY: Double,
    val bottomY: Double,
)

internal data class PlotArea(
    val strips: List<List<PlotAreaStrip>>,
    val integralValue: Double?,
    val divergent: Boolean,
    val label: String,
    val tone: Any?,
    val pattern: String,
    val lineIndex: Int?,
    val edges: Boolean = false,
    val xRange: Pair<Double, Double>? = null,
)

internal data class PlotBand(
    val axis: String, // "x" | "y"
    val low: Double,
    val high: Double,
    val label: String,
    val tone: Any?,
)

internal data class PlotRange(val low: Double, val high: Double, val log: Boolean = false) {
    fun fractionDouble(v: Double): Double {
        if (!v.isFinite()) return 0.0
        if (log) {
            if (v <= 0.0 || low <= 0.0 || high <= low) return -10.0
            val a = log10(low)
            val b = log10(high)
            val span = b - a
            if (!span.isFinite() || span <= 0.0) return 0.0
            val raw = (log10(v) - a) / span
            return if (raw.isFinite()) raw.coerceIn(-10.0, 11.0) else 0.0
        }
        val span = high - low
        if (!span.isFinite() || span <= 0.0) return 0.0
        val raw = (v - low) / span
        return if (raw.isFinite()) raw.coerceIn(-10.0, 11.0) else 0.0
    }

    fun fraction(v: Double): Float = fractionDouble(v).toFloat()

    fun valueAt(fraction: Double): Double {
        if (!fraction.isFinite()) return low
        if (log && low > 0.0 && high > low) {
            val a = log10(low)
            val b = log10(high)
            val v = 10.0.pow(a + fraction * (b - a))
            return if (v.isFinite()) v else low
        }
        val v = low + fraction * (high - low)
        return if (v.isFinite()) v else low
    }

    fun value(fraction: Float): Double = valueAt(fraction.toDouble())
}

internal data class PlotModel(
    val x: PlotRange,
    val y: PlotRange,
    val lines: List<PlotLine>,
    val xAxis: PlotAxisSpec = PlotAxisSpec(),
    val yAxis: PlotAxisSpec = PlotAxisSpec(),
    val keyPoints: List<PlotKeyPoint> = emptyList(),
    val guides: List<PlotGuide> = emptyList(),
    val areas: List<PlotArea> = emptyList(),
    val bands: List<PlotBand> = emptyList(),
    val totalCurveCount: Int = lines.count { !it.isSeries },
)

internal data class PlotProbeRow(
    val lineIndex: Int,
    val line: PlotLine,
    val x: Double,
    val y: Double?,
)

internal data class PlotMargins(
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
)

internal data class PlotLayoutResult(
    val model: PlotModel,
    val width: Float,
    val height: Float,
    val margins: PlotMargins,
    val plotW: Float,
    val plotH: Float,
    val cross: Boolean,
    val bare: Boolean,
    val xTicks: PlotTicks,
    val yTicks: PlotTicks,
    val xTitle: String,
    val yTitle: String,
    val fontSize: Float,
)

internal data class PlotMathRun(
    val text: String,
    val script: Int, // 0 = baseline, 1 = superscript, -1 = subscript
)

internal data class PlotLabelRect(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val isLabel: Boolean = false,
)

internal data class PlotLabelCandidate(
    val ax: Float,
    val ay: Float,
    val anchor: String, // "start" | "middle" | "end"
)

internal data class PlotLabelJob(
    val text: String,
    val color: Color,
    val candidates: List<PlotLabelCandidate>,
    val rank: Float,
    val size: Float,
    val bold: Boolean = true,
    val inside: Boolean = false,
    val optional: Boolean = false,
    val lineIndex: Int? = null,
)

internal data class PlacedPlotLabel(
    val job: PlotLabelJob,
    val rect: PlotLabelRect,
)

internal data class PlotLabelPlacementResult(
    val placed: List<PlacedPlotLabel>,
    val droppedLineIndices: Set<Int>,
)

private data class PlotJumpDot(
    val x: Double,
    val y: Double,
    val solid: Boolean,
    val lineIndex: Int,
)

private const val PLOT_MAX_CURVES = 6
private const val PLOT_MAX_SERIES = 6
private const val PLOT_MAX_POINTS = 1024

private val PLOT_FEATURES = listOf("roots", "extrema", "inflections", "intersections", "intercepts")
private val PLOT_SERIES_MODES = listOf("auto", "line", "points", "both", "step", "bars")
private val PLOT_MARKERS = listOf("solid", "open", "cross", "diamond", "square", "none")
private val PLOT_MARKER_ALIAS = mapOf("hollow" to "open", "filled" to "solid", "text" to "none")
private val PLOT_FITS = listOf("none", "linear", "quadratic", "exponential", "power")
private val PLOT_FIT_ALIAS = mapOf("exp" to "exponential", "poly2" to "quadratic")
private val PLOT_FORMATS = listOf("auto", "pi", "percent", "sci")
private val PLOT_AXES_MODES = listOf("auto", "box", "cross", "none")
private val PLOT_GRID_MODES = listOf("none", "x", "y", "both", "minor")
private val PLOT_GRID_ALIAS = mapOf("off" to "none", "false" to "none", "true" to "both", "major" to "both")
private val PLOT_LEGEND_MODES = listOf("auto", "inline", "below", "none")
private val PLOT_LEGEND_ALIAS = mapOf("false" to "none", "bottom" to "below", "true" to "auto")
private val PLOT_LAYOUT_KEYS = listOf(
    "data", "fn", "functions", "series", "label", "color", "tone", "mode", "fit",
    "domain", "range", "xAxis", "yAxis", "xLabel", "xUnit", "yLabel", "yUnit",
    "xScale", "yScale", "xTicks", "yTicks", "xFormat", "yFormat",
    "grid", "axes", "legend", "points", "features", "asymptotes", "lines", "areas", "bands",
    "aspect", "height", "title",
)

private val PLOT_SUBSCRIPT_DIGITS = charArrayOf('₁', '₂', '₃', '₄', '₅', '₆')

private fun Any?.coordinate(): Double? =
    (this as? Number)?.toDouble()?.takeIf { it.isFinite() && abs(it) <= 1e100 }

private fun plotList(v: Any?): List<Any?> = when (v) {
    is List<*> -> v
    null -> emptyList()
    else -> listOf(v)
}

private fun plotStr(v: Any?): String = when (v) {
    null, is Map<*, *>, is List<*>, is RikkaUiExpr.PureArrow, is RikkaUiExpr.SafeCallable -> ""
    is Number -> RikkaUiExpr.formatNum(v.toDouble()).trim().take(120)
    else -> v.toString().trim().take(120)
}

private fun Any?.plotPair(): Pair<Double, Double>? {
    val pair = this as? List<*> ?: return null
    val low = pair.getOrNull(0).coordinate() ?: return null
    val high = pair.getOrNull(1).coordinate() ?: return null
    return if (high > low) low to high else null
}

private fun medianOf(values: List<Double>): Double {
    if (values.isEmpty()) return 0.0
    val sorted = values.sorted()
    return sorted[sorted.size / 2]
}

// ===================== Number Formatting =====================

private val SUP_MAP = mapOf(
    '0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴',
    '5' to '⁵', '6' to '⁶', '7' to '⁷', '8' to '⁸', '9' to '⁹',
    '-' to '⁻', '−' to '⁻', '+' to '⁺', 'n' to 'ⁿ',
)

private fun supStr(v: Int): String =
    v.toString().map { SUP_MAP[it] ?: it }.joinToString("")

private fun trimNum(v: Double, digits: Int): String {
    val d = digits.coerceIn(0, 12)
    val s = String.format(Locale.ROOT, "%.${d}f", v)
    val t = if ('.' in s) s.trimEnd('0').trimEnd('.') else s
    val clean = if (t == "-0" || t.isEmpty()) "0" else t
    return clean.replace('-', '−')
}

private fun sciFormat(v: Double, digits: Int): String {
    if (v == 0.0) return "0"
    var e = floor(log10(abs(v)) + 1e-12).toInt()
    var m = v / 10.0.pow(e)
    if (abs(m) >= 9.9995) {
        m /= 10.0
        e++
    }
    val ms = trimNum(m, digits)
    val prefix = when (ms) {
        "1" -> ""
        "−1" -> "−"
        else -> "${ms}×"
    }
    return "${prefix}10${supStr(e)}"
}

private val PI_DENOMINATORS = intArrayOf(1, 2, 3, 4, 6, 8, 12)

internal fun piText(v: Double): String? {
    if (v == 0.0) return "0"
    val q = v / PI
    for (d in PI_DENOMINATORS) {
        val n = round(q * d).toInt()
        if (n != 0 && abs(n) <= 48 && abs(q * d - n) < 1e-6 * d) {
            val sign = if (n < 0) "−" else ""
            val numPart = if (abs(n) == 1) "" else abs(n).toString()
            val denPart = if (d == 1) "" else "/$d"
            return "$sign${numPart}π$denPart"
        }
    }
    return null
}

internal fun plotFormatLabel(value: Double, fmt: String = "auto"): String {
    if (!value.isFinite()) return "—"
    if (fmt == "pi") {
        piText(value)?.let { return it }
    }
    if (fmt == "percent") return "${trimNum(value * 100.0, 1)}%"
    if (abs(value) < 1e-9) return "0"
    if (fmt == "sci" || abs(value) >= 1e5 || abs(value) < 1e-3) return sciFormat(value, 2)
    val a = abs(value)
    val digits = when {
        a >= 1000.0 -> 0
        a >= 100.0 -> 1
        a >= 10.0 -> 2
        else -> 3
    }
    return trimNum(value, digits)
}

internal fun plotLineText(slope: Double, b: Double): String {
    val c = piText(b) ?: plotFormatLabel(b)
    if (slope == 0.0) return "y = $c"
    val k = when (slope) {
        1.0 -> "x"
        -1.0 -> "−x"
        else -> "${plotFormatLabel(slope)}x"
    }
    val tail = when {
        abs(b) < 1e-9 -> ""
        b > 0.0 -> " + $c"
        else -> " − ${c.replace("−", "")}"
    }
    return "y = $k$tail"
}

// ===================== TeX / Math Runs Typography =====================

private val PLOT_GREEK_TEX = mapOf(
    "alpha" to "α", "beta" to "β", "gamma" to "γ", "delta" to "δ", "epsilon" to "ε", "varepsilon" to "ε",
    "zeta" to "ζ", "eta" to "η", "theta" to "θ", "iota" to "ι", "kappa" to "κ", "lambda" to "λ",
    "mu" to "μ", "nu" to "ν", "xi" to "ξ", "pi" to "π", "rho" to "ρ", "sigma" to "σ", "tau" to "τ",
    "phi" to "φ", "varphi" to "φ", "chi" to "χ", "psi" to "ψ", "omega" to "ω",
    "Gamma" to "Γ", "Delta" to "Δ", "Theta" to "Θ", "Lambda" to "Λ", "Pi" to "Π",
    "Sigma" to "Σ", "Phi" to "Φ", "Psi" to "Ψ", "Omega" to "Ω",
    "infty" to "∞", "cdot" to "·", "times" to "×", "div" to "÷",
    "le" to "≤", "leq" to "≤", "ge" to "≥", "geq" to "≥", "ne" to "≠", "neq" to "≠",
    "approx" to "≈", "equiv" to "≡", "sim" to "∼", "propto" to "∝", "pm" to "±", "mp" to "∓",
    "int" to "∫", "sum" to "∑", "prod" to "∏", "partial" to "∂", "nabla" to "∇",
    "forall" to "∀", "exists" to "∃", "to" to "→", "rightarrow" to "→", "leftarrow" to "←",
    "degree" to "°", "prime" to "′",
    "sin" to "sin", "cos" to "cos", "tan" to "tan", "ln" to "ln", "log" to "log", "exp" to "exp", "lim" to "lim",
    "left" to "", "right" to "",
)

private val PLOT_TEX_FUNC_CMDS = setOf("sin", "cos", "tan", "ln", "log", "exp", "lim")
private val INNER_SUP_REGEX = Regex("""\^([0-9n+\-−])""")
private val INNER_BRACE_REGEX = Regex("""\{([^{}]*)\}""")
private val BARE_SUP_REGEX = Regex("""^[-−]?[A-Za-z0-9_.]+""")
private val BARE_SUB_REGEX = Regex("""^[A-Za-z0-9_]""")

private fun readBalancedBraces(s: String, pos: Int): Pair<String, Int>? {
    if (pos >= s.length || s[pos] != '{') return null
    var depth = 0
    var i = pos
    while (i < s.length) {
        val ch = s[i]
        if (ch == '\\') {
            i += 2
            continue
        }
        if (ch == '{') {
            depth++
        } else if (ch == '}') {
            depth--
            if (depth == 0) return s.substring(pos + 1, i) to (i + 1)
        }
        i++
    }
    return null
}

private fun expandPlotTex(src: String): String {
    val out = StringBuilder(src.length)
    var i = 0
    while (i < src.length) {
        if (src[i] == '\\') {
            var j = i + 1
            while (j < src.length && (src[j] in 'A'..'Z' || src[j] in 'a'..'z')) j++
            val cmd = src.substring(i + 1, j)
            if (cmd == "frac") {
                val a = readBalancedBraces(src, j)
                val b = a?.let { readBalancedBraces(src, it.second) }
                if (a != null && b != null) {
                    val na = expandPlotTex(a.first)
                    val nb = expandPlotTex(b.first)
                    val left = if (na.length > 1 && na.any { it == '+' || it == '-' || it == '−' }) "($na)" else na
                    val right = if (nb.length > 1 && nb.any { it == '+' || it == '-' || it == '−' || it == '*' || it == '/' || it == '√' }) "($nb)" else nb
                    out.append(left).append('/').append(right)
                    i = b.second
                    continue
                }
            } else if (cmd == "sqrt") {
                val a = readBalancedBraces(src, j)
                if (a != null) {
                    val na = expandPlotTex(a.first)
                    out.append('√')
                    if (na.length > 1) out.append('(').append(na).append(')') else out.append(na)
                    i = a.second
                    continue
                }
            } else if (cmd.isNotEmpty() && PLOT_GREEK_TEX.containsKey(cmd)) {
                val hasSpace = j < src.length && src[j] == ' '
                val gap = if (hasSpace && cmd in PLOT_TEX_FUNC_CMDS) " " else ""
                out.append(PLOT_GREEK_TEX[cmd]).append(gap)
                i = j + if (hasSpace) 1 else 0
                continue
            }
        }
        out.append(src[i++])
    }
    return out.toString()
}

private fun flattenInnerSup(s: String): String {
    val mapped = INNER_SUP_REGEX.replace(s) { m ->
        val c = m.groupValues[1][0]
        SUP_MAP[c]?.toString() ?: "^$c"
    }
    return INNER_BRACE_REGEX.replace(mapped, "$1")
}

private fun isSubscriptAnchor(ch: Char): Boolean =
    ch in 'A'..'Z' || ch in 'a'..'z' || ch in 'α'..'ω' || ch in 'Α'..'Ω' || ch == ')'

/** Splits `"x^2"`, `"e^{-x^2/2}"`, `"x_{10}"` and `$LaTeX$` into baseline / superscript / subscript runs. */
internal fun parsePlotMathRuns(raw: String): List<PlotMathRun> {
    val dollar = '$' in raw
    val s = expandPlotTex(raw.replace("$", ""))
    val runs = ArrayList<PlotMathRun>()
    var last = 0
    var i = 0
    while (i < s.length) {
        val ch = s[i]
        val isScript = ch == '^' || (ch == '_' && (dollar || (i > 0 && isSubscriptAnchor(s[i - 1]))))
        if (!isScript || i + 1 >= s.length) {
            i++
            continue
        }
        var content: String? = null
        var end = i + 1
        if (s[i + 1] == '{') {
            val g = readBalancedBraces(s, i + 1)
            if (g != null) {
                content = flattenInnerSup(g.first)
                end = g.second
            }
        } else if (dollar) {
            content = s[i + 1].toString()
            end = i + 2
        } else {
            val m = (if (ch == '^') BARE_SUP_REGEX else BARE_SUB_REGEX).find(s.substring(i + 1))
            if (m != null) {
                content = m.value
                end = i + 1 + m.value.length
            }
        }
        if (content != null) {
            if (i > last) runs.add(PlotMathRun(s.substring(last, i), 0))
            runs.add(PlotMathRun(content, if (ch == '^') 1 else -1))
            last = end
            i = end
            continue
        }
        i++
    }
    if (last < s.length) runs.add(PlotMathRun(s.substring(last), 0))
    return runs
}

internal fun plainPlotMath(raw: String): String =
    parsePlotMathRuns(raw).joinToString("") { it.text }

internal fun measurePlotMathWidth(
    raw: String,
    fontSize: Float,
    bold: Boolean = false,
    measureText: VizTextMeasurer = ::defaultVizMeasureWidth,
): Float {
    var total = 0f
    for (r in parsePlotMathRuns(raw)) {
        total += measureText(r.text, if (r.script != 0) fontSize * 0.74f else fontSize, bold)
    }
    return total
}

internal fun buildPlotMathAnnotatedString(raw: String, baseFontSizeSp: Float): AnnotatedString =
    buildAnnotatedString {
        for (r in parsePlotMathRuns(raw)) {
            when (r.script) {
                1 -> withStyle(
                    SpanStyle(
                        fontSize = (baseFontSizeSp * 0.74f).sp,
                        baselineShift = BaselineShift.Superscript,
                    ),
                ) { append(r.text) }
                -1 -> withStyle(
                    SpanStyle(
                        fontSize = (baseFontSizeSp * 0.74f).sp,
                        baselineShift = BaselineShift.Subscript,
                    ),
                ) { append(r.text) }
                else -> append(r.text)
            }
        }
    }

// ===================== Axes & Ticks =====================

private fun readAxisSpec(props: Map<String, Any?>, name: String, rangeProp: String): PlotAxisSpec {
    val raw = props["${name}Axis"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
    fun get(k: String): Any? = raw[k] ?: props["$name${k.replaceFirstChar { it.uppercaseChar() }}"]
    val fixed = props[rangeProp].plotPair()
        ?: listOf(raw["min"], raw["max"]).plotPair()
        ?: raw["range"].plotPair()
    val ticksRaw = get("ticks")
    val tickCount = ticksRaw.coordinate()?.let { round(it).toInt().coerceIn(2, 12) }
    val customTicks = (ticksRaw as? List<*>)?.take(24)?.mapNotNull { entry ->
        when (entry) {
            is Map<*, *> -> entry["value"].coordinate()?.let { v -> PlotTick(v, plotStr(entry["label"])) }
            else -> entry.coordinate()?.let { v -> PlotTick(v, "") }
        }
    }
    return PlotAxisSpec(
        label = plotStr(get("label")),
        unit = plotStr(get("unit")),
        log = vizWord(get("scale")) == "log",
        format = vizPick(get("format"), PLOT_FORMATS, null, "auto"),
        fixed = fixed,
        min = raw["min"].coordinate(),
        max = raw["max"].coordinate(),
        tickCount = tickCount,
        customTicks = customTicks,
    )
}

internal fun ticksFor(scale: PlotRange, axis: PlotAxisSpec, count: Int): PlotTicks {
    val lo = scale.low
    val hi = scale.high
    if (!lo.isFinite() || !hi.isFinite() || hi <= lo) return PlotTicks(emptyList(), emptyList())
    fun inside(v: Double) = v >= lo - (hi - lo) * 1e-9 && v <= hi + (hi - lo) * 1e-9

    val custom = axis.customTicks
    if (custom != null) {
        return PlotTicks(
            major = custom.filter { inside(it.value) }.map { t ->
                PlotTick(t.value, t.label.ifEmpty { plotFormatLabel(t.value, axis.format) })
            },
            minor = emptyList(),
        )
    }

    if (scale.log && lo > 0.0) {
        val major = ArrayList<PlotTick>()
        val minor = ArrayList<PlotTick>()
        val e0 = floor(log10(lo) + 1e-9).toInt()
        val e1 = ceil(log10(hi) - 1e-9).toInt()
        val skip = max(1, ceil((e1 - e0).toDouble() / max(3, count)).toInt())
        val decadeSpan = e1 - e0
        if (decadeSpan <= 300) {
            for (e in e0..e1) {
                val v = 10.0.pow(e)
                if (inside(v)) {
                    if ((e - e0) % skip == 0) {
                        val lbl = if (e in 0..3) trimNum(v, 0) else "10${supStr(e)}"
                        major.add(PlotTick(v, lbl))
                    } else {
                        minor.add(PlotTick(v, ""))
                    }
                }
                if (decadeSpan <= 6) {
                    for (k in 2..9) {
                        val mv = v * k
                        if (inside(mv)) minor.add(PlotTick(mv, ""))
                    }
                }
            }
        }
        return PlotTicks(major, minor)
    }

    val target = axis.tickCount ?: max(1, count)
    val step: Double
    val parts: Int
    if (axis.format == "pi") {
        val options = doubleArrayOf(
            1.0 / 12.0, 1.0 / 6.0, 1.0 / 4.0, 1.0 / 2.0,
            1.0, 2.0, 4.0, 5.0, 10.0, 20.0, 50.0,
        ).map { it * PI }
        step = options.firstOrNull { (hi - lo) / it <= target + 0.5 } ?: options.last()
        parts = 2
    } else {
        val raw = (hi - lo) / target
        if (!raw.isFinite() || raw <= 0.0) return PlotTicks(emptyList(), emptyList())
        val mag = 10.0.pow(floor(log10(raw)))
        val m = doubleArrayOf(1.0, 2.0, 2.5, 5.0, 10.0).firstOrNull { raw / mag <= it * 1.0001 } ?: 10.0
        step = m * mag
        parts = if (m == 2.0) 4 else 5
    }
    if (!step.isFinite() || step <= 0.0) return PlotTicks(emptyList(), emptyList())

    val major = ArrayList<PlotTick>()
    val minor = ArrayList<PlotTick>()
    val stepMag = floor(log10(step))
    val stepNorm = step / 10.0.pow(stepMag)
    val is25 = abs(stepNorm - 2.5) < 1e-6
    val digits = (-floor(log10(step) + 1e-9).toInt() + if (is25) 1 else 0).coerceIn(0, 12)

    var idx = ceil(lo / step - 1e-9).toLong()
    while (idx * step <= hi + step * 1e-9 && major.size < 40) {
        val rawV = idx * step
        val v = if (abs(rawV) < step * 1e-9) 0.0 else rawV
        val label = when {
            axis.format == "pi" -> piText(v) ?: plotFormatLabel(v)
            axis.format == "percent" -> "${trimNum(v * 100.0, max(0, digits - 2))}%"
            axis.format == "sci" || max(abs(lo), abs(hi)) >= 1e5 || step < 1e-3 ->
                if (v == 0.0) "0" else sciFormat(v, 2)
            else -> trimNum(v, digits)
        }
        major.add(PlotTick(v, label))
        idx++
    }

    var mIdx = ceil((lo * parts) / step - 1e-9).toLong()
    while ((mIdx * step) / parts <= hi + 1e-12 * abs(hi) && minor.size < 200) {
        if (mIdx % parts != 0L) minor.add(PlotTick((mIdx * step) / parts, ""))
        mIdx++
    }
    return PlotTicks(major, minor)
}

// ===================== Sampling & Curvature Refinement =====================

private data class SampledCurve(
    val pts: List<PlotPoint>,
    val poles: List<Double>,
    val jumps: List<Double>,
    val grid: List<PlotPoint>,
)

private fun samplePlotFunction(
    call: (Double) -> Double?,
    lo: Double,
    hi: Double,
    log: Boolean,
): SampledCurve {
    val n = 160
    val scale = PlotRange(lo, hi, log)
    val base = ArrayList<PlotPoint>(n + 1)
    for (i in 0..n) {
        val x = when (i) {
            0 -> lo
            n -> hi
            else -> scale.valueAt(i.toDouble() / n)
        }
        base.add(PlotPoint(x, call(x)))
    }
    val poles = ArrayList<Double>()
    val jumps = ArrayList<Double>()
    val ys = base.mapNotNull { it.y?.let(::abs) }
    val deltas = ArrayList<Double>(n)
    for (i in 1..n) {
        val a = base[i - 1].y
        val b = base[i].y
        if (a != null && b != null) deltas.add(abs(b - a))
    }
    val typical = max(medianOf(deltas), 1e-12)
    val size = max(medianOf(ys), 1e-9)
    val out = ArrayList<PlotPoint>(n + 64)
    val extra = ArrayList<PlotPoint>()
    var budget = 900
    fun probe(x: Double): Double? {
        budget--
        return call(x)
    }
    fun addPole(x: Double): Double {
        val near = round(x * 1e6) / 1e6
        val v = if (abs(near - x) < (hi - lo) * 1e-7) near else x
        if (poles.none { abs(it - v) < (hi - lo) * 1e-5 }) poles.add(v)
        return v
    }
    fun approach(from: PlotPoint, pole: Double, target: MutableList<PlotPoint>) {
        var denom = 3.0
        for (k in 1..7) {
            val x = pole + (from.x - pole) / denom
            val y = probe(x)
            if (y != null) target.add(PlotPoint(x, y))
            denom *= 3.0
        }
    }

    for (i in 0..n) {
        val p = base[i]
        val q = if (i > 0) base[i - 1] else null
        if (q != null && budget > 60) {
            val qPt: PlotPoint = q
            val qy = qPt.y
            val py = p.y
            if (qy != null && py != null && abs(py - qy) > typical * 6.0) {
                var a = qPt
                var b = p
                var hitX: Double? = null
                for (k in 0 until 34) {
                    val ay = a.y ?: break
                    val by = b.y ?: break
                    val mx = (a.x + b.x) * 0.5
                    val my = probe(mx)
                    if (my == null) {
                        hitX = mx
                        break
                    }
                    val m = PlotPoint(mx, my)
                    if (abs(my - ay) > abs(by - my)) b = m else a = m
                    val ay2 = a.y ?: break
                    val by2 = b.y ?: break
                    if (abs(by2 - ay2) < abs(py - qy) * 0.3) break
                }
                val ayFinal = a.y
                val byFinal = b.y
                val gap = if (ayFinal != null && byFinal != null) abs(byFinal - ayFinal) else Double.POSITIVE_INFINITY
                if (hitX != null || gap > abs(py - qy) * 0.5) {
                    val grew = (ayFinal != null && byFinal != null) &&
                        max(abs(ayFinal), abs(byFinal)) > 40.0 * max(max(abs(py), abs(qy)), size)
                    val at = hitX ?: ((a.x + b.x) * 0.5)
                    if (grew || hitX != null) {
                        val v = addPole(at)
                        approach(qPt, v, out)
                        out.add(PlotPoint(v, null))
                        val right = ArrayList<PlotPoint>()
                        approach(p, v, right)
                        out.addAll(right.asReversed())
                    } else {
                        jumps.add(at)
                        out.add(a)
                        out.add(PlotPoint(at, null))
                        out.add(b)
                    }
                }
            } else if ((qy == null) != (py == null)) {
                var good: PlotPoint = if (qy == null) p else qPt
                var bad: Double = if (qy == null) qPt.x else p.x
                val start: PlotPoint = good
                for (k in 0 until 40) {
                    val mx = (good.x + bad) * 0.5
                    val y = probe(mx)
                    if (y == null) bad = mx else good = PlotPoint(mx, y)
                }
                fun atPow(k: Int) = probe(bad + (start.x - bad) / 2.0.pow(k))
                val y1 = atPow(8)
                val y2 = atPow(16)
                val y3 = atPow(24)
                val slow = y1 != null && y2 != null && y3 != null &&
                    abs(y3 - y2) > 0.8 * abs(y2 - y1) && abs(y3 - y2) > typical
                val gy = good.y
                val isPole = slow || (gy != null && abs(gy) > 60.0 * max(abs(start.y ?: 0.0), size))
                val edge = ArrayList<PlotPoint>()
                if (isPole) {
                    val v = addPole(bad)
                    approach(start, v, edge)
                } else {
                    edge.add(good)
                }
                if (qy == null) {
                    out.add(PlotPoint(bad, null))
                    out.addAll(edge.asReversed())
                } else {
                    out.addAll(edge)
                    out.add(PlotPoint(bad, null))
                }
            }
        }
        out.add(p)
        val next = if (i + 1 <= n) base[i + 1] else null
        val qy2 = q?.y
        val py2 = p.y
        val ny2 = next?.y
        if (q != null && next != null && py2 != null && qy2 != null && ny2 != null &&
            budget > 120 && abs(py2) > size * 5.0 &&
            abs(py2) >= abs(qy2) && abs(py2) >= abs(ny2) &&
            py2 * qy2 > 0.0 && py2 * ny2 > 0.0
        ) {
            var a = q.x
            var b = next.x
            for (k in 0 until 40) {
                val m1 = a + (b - a) / 3.0
                val m2 = b - (b - a) / 3.0
                val y1 = probe(m1)
                val y2 = probe(m2)
                if (y1 == null || y2 == null) {
                    a = if (y1 == null) m1 else m2
                    b = a
                    break
                }
                if (abs(y1) > abs(y2)) b = m2 else a = m1
            }
            val c = (a + b) * 0.5
            val y = probe(c)
            if (y == null || abs(y) > 500.0 * abs(py2)) {
                extra.add(PlotPoint(addPole(c), null))
            }
        }
    }
    val pts = (out + extra).sortedBy { it.x }
    return SampledCurve(pts, poles.sorted(), jumps, base)
}

/** Adds screen-space curvature samples where the drawn polyline would visibly bend (>1.5px, >0.12 rad). */
internal fun refinePlotCurve(
    points: List<PlotPoint>,
    call: (Double) -> Double?,
    sx: PlotRange,
    sy: PlotRange,
    w: Double,
    h: Double,
): List<PlotPoint> {
    if (w <= 0.0 || h <= 0.0 || points.size < 2) return points
    var budget = 420
    fun atX(p: PlotPoint) = sx.fractionDouble(p.x) * w
    fun atY(p: PlotPoint) = sy.fractionDouble(p.y!!) * h
    fun turn(p: PlotPoint?, q: PlotPoint, r: PlotPoint?): Double {
        if (p == null || r == null || p.y == null || q.y == null || r.y == null) return 0.0
        val px = atX(p); val py = atY(p)
        val qx = atX(q); val qy = atY(q)
        val rx = atX(r); val ry = atY(r)
        val t = abs(atan2(ry - qy, rx - qx) - atan2(qy - py, qx - px))
        return min(t, 2.0 * PI - t)
    }

    var pts = points
    for (pass in 0 until 4) {
        if (budget <= 0) break
        val next = ArrayList<PlotPoint>(pts.size + 64)
        var added = 0
        for (i in pts.indices) {
            val b = pts[i]
            next.add(b)
            val c = pts.getOrNull(i + 1) ?: continue
            if (b.y == null || c.y == null || budget <= 0) continue
            val fb = sy.fractionDouble(b.y)
            val fc = sy.fractionDouble(c.y)
            if (max(fb, fc) < -0.2 || min(fb, fc) > 1.2) continue
            val a = pts.getOrNull(i - 1)
            val d = pts.getOrNull(i + 2)
            val dist = hypot(atX(c) - atX(b), atY(c) - atY(b))
            if (dist > 1.5 && max(turn(a, b, c), turn(b, c, d)) > 0.12) {
                val x = (b.x + c.x) * 0.5
                budget--
                val y = call(x)
                if (y != null) {
                    next.add(PlotPoint(x, y))
                    added++
                }
            }
        }
        pts = next
        if (added == 0) break
    }
    return pts
}

// ===================== Numeric Analysis =====================

private fun bisectRoot(g: (Double) -> Double?, a0: Double, b0: Double): Double? {
    var a = a0
    var b = b0
    var ga = g(a) ?: return null
    if (ga == 0.0) return a
    for (k in 0 until 60) {
        val m = (a + b) * 0.5
        val gm = g(m) ?: return null
        if (gm == 0.0) return m
        if (ga * gm < 0.0) b = m else { a = m; ga = gm }
    }
    return (a + b) * 0.5
}

private fun tidyCoord(v: Double, span: Double): Double {
    val r = round(v * 1e6) / 1e6
    return if (abs(r - v) < max(1e-7, span * 1e-7)) r else v
}

private fun eachRun(pts: List<PlotPoint>, visit: (List<PlotPoint>) -> Unit) {
    val run = ArrayList<PlotPoint>()
    for (p in pts) {
        if (p.y == null) {
            if (run.size > 2) visit(run.toList())
            run.clear()
        } else {
            run.add(p)
        }
    }
    if (run.size > 2) visit(run.toList())
}

private fun findExtrema(
    pts: List<PlotPoint>,
    call: (Double) -> Double?,
    span: Double,
): List<Triple<Double, Double, Boolean>> {
    val out = ArrayList<Triple<Double, Double, Boolean>>()
    eachRun(pts) { run ->
        for (i in 1 until run.size - 1) {
            val p = run[i - 1]
            val q = run[i]
            val r = run[i + 1]
            val py = p.y ?: continue
            val qy = q.y ?: continue
            val ry = r.y ?: continue
            val up = qy > py && qy >= ry
            val down = qy < py && qy <= ry
            if (!up && !down) continue
            var a = p.x
            var b = r.x
            var aborted = false
            for (k in 0 until 60) {
                val m1 = a + (b - a) * 0.382
                val m2 = a + (b - a) * 0.618
                val y1 = call(m1)
                val y2 = call(m2)
                if (y1 == null || y2 == null) {
                    aborted = true
                    break
                }
                if ((up && y1 > y2) || (down && y1 < y2)) b = m2 else a = m1
            }
            if (aborted) continue
            var x = (a + b) * 0.5
            val near = round(x * 1e4) / 1e4
            val yn = call(near)
            val y = call(x) ?: continue
            if (yn != null && abs(near - x) < span * 1e-5 && (if (up) yn >= y - 1e-12 else yn <= y + 1e-12)) x = near
            val flat = abs(py - qy) + abs(ry - qy)
            val fx = call(x) ?: continue
            if (flat > 1e-12 && out.none { abs(it.first - x) < span * 1e-3 }) {
                out.add(Triple(x, fx, up))
            }
        }
    }
    return out.take(24)
}

private fun findRoots(
    pts: List<PlotPoint>,
    call: (Double) -> Double?,
    span: Double,
    ySpan: Double,
): List<Double> {
    val out = ArrayList<Double>()
    fun push(x: Double?) {
        if (x != null && out.none { abs(it - x) < span * 1e-4 }) out.add(tidyCoord(x, span))
    }
    eachRun(pts) { run ->
        for (i in run.indices) {
            val yi = run[i].y ?: continue
            if (yi == 0.0 && (i == 0 || i == run.lastIndex || run[i - 1].y != 0.0 || run[i + 1].y != 0.0)) {
                push(run[i].x)
            } else if (i > 0) {
                val prevY = run[i - 1].y ?: continue
                if (prevY * yi < 0.0) push(bisectRoot(call, run[i - 1].x, run[i].x))
            }
        }
    }
    for (e in findExtrema(pts, call, span)) {
        if (abs(e.second) < ySpan * 1e-6) push(e.first)
    }
    return out.take(24)
}

private fun findInflections(pts: List<PlotPoint>, call: (Double) -> Double?, span: Double): List<Double> {
    val h = span / 600.0
    fun second(x: Double): Double? {
        val a = call(x - h) ?: return null
        val b = call(x) ?: return null
        val c = call(x + h) ?: return null
        return (a - 2.0 * b + c) / (h * h)
    }
    val out = ArrayList<Double>()
    eachRun(pts) { run ->
        val step = max(1, run.size / 90)
        val g = ArrayList<Pair<Double, Double?>>()
        var idx = step
        while (idx < run.size - step) {
            g.add(run[idx].x to second(run[idx].x))
            idx += step
        }
        val scale = (g.mapNotNull { it.second?.let(::abs) }.maxOrNull() ?: 0.0) * 1e-4
        var prev: Pair<Double, Double>? = null
        for ((px, py) in g) {
            if (py == null || abs(py) < scale) continue
            if (prev != null && prev.second * py < 0.0) {
                val x = bisectRoot(::second, prev.first, px)
                if (x != null) {
                    val r = round(x * 1e3) / 1e3
                    out.add(tidyCoord(if (abs(r - x) < span * 2e-5) r else x, span))
                }
            }
            prev = px to py
        }
    }
    return out.take(16)
}

private fun farAsymptotes(call: (Double) -> Double?): List<Pair<Double, Double>> {
    val out = ArrayList<Pair<Double, Double>>()
    for (sign in doubleArrayOf(1.0, -1.0)) {
        val xs = doubleArrayOf(10000.37 * sign, 37000.71 * sign, 100000.13 * sign, 310000.59 * sign)
        val ys = xs.map(call)
        if (ys.any { it == null }) continue
        val y = ys.map { it!! }
        val m = (y[3] - y[1]) / (xs[3] - xs[1])
        val m2 = (y[2] - y[0]) / (xs[2] - xs[0])
        if (abs(m - m2) > 1e-6 * (1.0 + abs(m))) continue
        val slope = if (abs(m) < 1e-6) 0.0 else round(m * 1e5) / 1e5
        val rest = xs.indices.map { i -> y[i] - slope * xs[i] }
        if (abs(rest[3] - rest[1]) > 2e-3 * (1.0 + abs(rest[3])) ||
            abs(rest[2] - rest[0]) > 2e-3 * (1.0 + abs(rest[2]))
        ) continue
        val piRatio = rest[3] / PI
        val snapPi = round(piRatio * 12.0) / 12.0
        val b = when {
            abs(rest[3] - round(rest[3] * 1e3) / 1e3) < 2e-4 -> round(rest[3] * 1e3) / 1e3
            abs(piRatio - snapPi) < 1e-4 -> snapPi * PI
            else -> rest[3]
        }
        if (slope != 0.0 && xs.indices.all { i -> abs(y[i] - slope * xs[i] - b) < 1e-7 }) continue
        val same = doubleArrayOf(-3.3, -1.7, 0.7, 1.9, 4.1).all { x ->
            val v = call(x)
            v == null || abs(v - slope * x - b) < 1e-9
        }
        if (!same && out.none { it.first == slope && abs(it.second - b) < 1e-3 }) {
            out.add(slope to b)
        }
    }
    return out
}

private fun polyfit(xs: List<Double>, ys: List<Double>, deg: Int): DoubleArray? {
    val n = deg + 1
    val a = Array(n) { i ->
        DoubleArray(n + 1) { j ->
            if (j < n) xs.sumOf { it.pow(i + j) }
            else xs.indices.sumOf { k -> ys[k] * xs[k].pow(i) }
        }
    }
    for (c in 0 until n) {
        var p = c
        for (r in c + 1 until n) if (abs(a[r][c]) > abs(a[p][c])) p = r
        if (abs(a[p][c]) < 1e-14) return null
        val tmp = a[c]; a[c] = a[p]; a[p] = tmp
        for (r in 0 until n) if (r != c) {
            val m = a[r][c] / a[c][c]
            for (k in c..n) a[r][k] -= m * a[c][k]
        }
    }
    return DoubleArray(n) { i -> a[i][n] / a[i][i] }
}

private data class FitSeriesResult(val fn: (Double) -> Double?, val eq: String, val r2: Double)

private fun fitSeries(pts: List<PlotPoint>, kind: String): FitSeriesResult? {
    val lx = kind == "power"
    val ly = kind == "power" || kind == "exponential"
    val use = pts.filter { p -> p.y != null && (!lx || p.x > 0.0) && (!ly || p.y > 0.0) }
    val deg = if (kind == "quadratic") 2 else 1
    if (use.size <= deg) return null
    val mx = if (lx) 0.0 else use.sumOf { it.x } / use.size
    val c = polyfit(
        use.map { if (lx) ln(it.x) else it.x - mx },
        use.map { if (ly) ln(it.y!!) else it.y!! },
        deg,
    ) ?: return null
    val fn: (Double) -> Double? = when (kind) {
        "power" -> { x -> if (x > 0.0) exp(c[0]) * x.pow(c[1]) else null }
        "exponential" -> { x -> exp(c[0] + c[1] * (x - mx)) }
        else -> { x ->
            var s = 0.0
            for (i in c.indices) s += c[i] * (x - mx).pow(i)
            s
        }
    }
    val mean = use.sumOf { it.y!! } / use.size
    val tot = use.sumOf { (it.y!! - mean).pow(2) }
    val res = use.sumOf { p -> (p.y!! - (fn(p.x) ?: p.y)).pow(2) }
    val r2 = if (tot > 0.0) 1.0 - res / tot else 1.0
    fun term(v: Double, tail: String): String =
        (if (v < 0.0) " − " else " + ") + plotFormatLabel(abs(v)) + tail
    fun lead(v: Double): String {
        val s = plotFormatLabel(v)
        return if (s == "1") "" else "${s}·"
    }
    val eq = when {
        kind == "power" -> "y = ${lead(exp(c[0]))}x^{${plotFormatLabel(c[1])}}"
        kind == "exponential" && abs(c[1] * mx) > 12.0 ->
            "y = ${lead(exp(c[0] + c[1] * (use[0].x - mx)))}e^{${plotFormatLabel(c[1])}(x−${plotFormatLabel(use[0].x)})}"
        kind == "exponential" ->
            "y = ${lead(exp(c[0] - c[1] * mx))}e^{${plotFormatLabel(c[1])}x}"
        deg == 1 ->
            "y = ${plotFormatLabel(c[1])}x${term(c[0] - c[1] * mx, "")}"
        else ->
            "y = ${plotFormatLabel(c[2])}x²${term(c[1] - 2.0 * c[2] * mx, "x")}${term(c[0] - c[1] * mx + c[2] * mx * mx, "")}"
    }
    return FitSeriesResult(fn, eq, r2)
}

internal fun extractPlotSliderSnaps(
    fns: List<RikkaUiExpr.PureArrow>,
    minVal: Double,
    maxVal: Double,
    isLog: Boolean,
): List<SliderSnap> {
    if (fns.isEmpty() || maxVal <= minVal || (isLog && minVal <= 0.0)) return emptyList()
    val model = buildPlot(
        mapOf(
            "functions" to fns.map { mapOf("fn" to it) },
            "domain" to listOf(minVal, maxVal),
            "xAxis" to if (isLog) mapOf("scale" to "log") else emptyMap<String, Any?>(),
            "features" to listOf("roots", "extrema", "intersections"),
        ),
    ) ?: return emptyList()
    val out = ArrayList<SliderSnap>()
    for (line in model.lines) {
        for (p in line.poles) out.add(SliderSnap(p, "pole", "极点", snap = false))
        for (j in line.jumps) out.add(SliderSnap(j, "break", "断点", snap = true))
    }
    val tagMap = mapOf("max" to "极大", "min" to "极小", "root" to "零点", "intersection" to "交点")
    for (pt in model.keyPoints) {
        if (pt.autoKind != null) out.add(SliderSnap(pt.x, "feature", tagMap[pt.autoKind] ?: "特征点", snap = true))
    }
    return out
}

// ===================== Model Builder & Probe =====================

private fun readSeriesPoints(raw: Any?): List<PlotPoint> = (raw as? List<*>).orEmpty().take(PLOT_MAX_POINTS).mapNotNull { row ->
    when (row) {
        is Map<*, *> -> {
            val x = row["x"].coordinate() ?: return@mapNotNull null
            val y = row["y"].coordinate()
            val errRaw = row["err"] ?: row["yerr"]
            val (eL, eH) = when (errRaw) {
                is List<*> -> {
                    val a = errRaw.getOrNull(0).coordinate()?.let(::abs)
                    val b = errRaw.getOrNull(1).coordinate()?.let(::abs)
                    if (a != null && b != null) a to b else null to null
                }
                else -> errRaw.coordinate()?.let(::abs).let { it to it }
            }
            PlotPoint(x, y, eL, eH, plotStr(row["label"]))
        }
        is List<*> -> {
            val x = row.getOrNull(0).coordinate() ?: return@mapNotNull null
            val y = row.getOrNull(1).coordinate()
            val err = row.getOrNull(2).coordinate()?.let(::abs)
            PlotPoint(x, y, err, err)
        }
        else -> null
    }
}

internal fun buildPlot(
    props: Map<String, Any?>,
    plotW: Double = 320.0,
    plotH: Double = 200.0,
): PlotModel? {
    val xAxis = readAxisSpec(props, "x", "domain")
    val yAxis = readAxisSpec(props, "y", "range")

    val seriesLines = ArrayList<PlotLine>()
    val legacyPts = readSeriesPoints(props["data"]).sortedBy { it.x }
    if (legacyPts.isNotEmpty()) {
        val fitKind = vizPick(props["fit"], PLOT_FITS, PLOT_FIT_ALIAS, "none")
        val fitted = if (fitKind != "none") fitSeries(legacyPts, fitKind) else null
        val rawMode = vizPick(props["mode"], PLOT_SERIES_MODES, null, "auto")
        val resolvedMode = if (rawMode == "auto") {
            if (fitKind != "none") "points" else if (legacyPts.size <= 40) "both" else "line"
        } else rawMode
        seriesLines.add(
            PlotLine(
                label = plotStr(props["label"]),
                color = props["color"] ?: props["tone"],
                points = legacyPts,
                isSeries = true,
                mode = resolvedMode,
                marker = "solid",
                fitEq = fitted?.eq,
                fitR2 = fitted?.r2,
                fitFn = fitted?.fn,
                kind = "series",
            ),
        )
    }

    for (entry in plotList(props["series"]).take(PLOT_MAX_SERIES)) {
        val m = entry as? Map<*, *> ?: continue
        val pts = readSeriesPoints(m["data"])
        if (pts.isEmpty()) continue
        val fitKind = vizPick(m["fit"], PLOT_FITS, PLOT_FIT_ALIAS, "none")
        val fitted = if (fitKind != "none") fitSeries(pts, fitKind) else null
        val rawMode = vizPick(m["mode"], PLOT_SERIES_MODES, null, "auto")
        val resolvedMode = if (rawMode == "auto") {
            if (fitKind != "none") "points" else if (pts.size <= 40) "both" else "line"
        } else rawMode
        seriesLines.add(
            PlotLine(
                label = plotStr(m["label"]),
                color = m["tone"] ?: m["color"],
                points = pts,
                lineStyle = vizPick(m["line"], VIZ_LINES, VIZ_LINE_ALIAS, "solid"),
                isSeries = true,
                mode = resolvedMode,
                marker = vizPick(m["marker"], PLOT_MARKERS, PLOT_MARKER_ALIAS, "solid"),
                fitEq = fitted?.eq,
                fitR2 = fitted?.r2,
                fitFn = fitted?.fn,
                kind = "series",
            ),
        )
    }

    fun guarded(fn: RikkaUiExpr.PureArrow): (Double) -> Double? = { x ->
        try {
            fn.call(listOf(x)).coordinate()
        } catch (e: ExprRuntimeError) {
            if (e.message?.contains("step limit", ignoreCase = true) == true) throw e
            null
        } catch (_: Throwable) {
            null
        }
    }

    data class CurveSpec(
        val index: Int,
        var label: String,
        val color: Any?,
        val lineStyle: String,
        val ownDomain: Pair<Double, Double>?,
        val kind: String, // "fn" | "param"
        val call: ((Double) -> Double?)? = null,
        val cx: ((Double) -> Double?)? = null,
        val cy: ((Double) -> Double?)? = null,
        val tRange: Pair<Double, Double> = 0.0 to 2.0 * PI,
        var pts: List<PlotPoint> = emptyList(),
        var grid: List<PlotPoint> = emptyList(),
        var poles: List<Double> = emptyList(),
        var jumps: List<Double> = emptyList(),
    )

    val rawFunctions = (props["functions"] as? List<*>) ?: listOfNotNull(props["fn"])
    val curves = ArrayList<CurveSpec>()
    for ((rawIdx, entry) in rawFunctions.take(PLOT_MAX_CURVES).withIndex()) {
        val opts = if (entry is Map<*, *> && entry !is RikkaUiExpr.PureArrow) entry else emptyMap<Any?, Any?>()
        val fn = (if (entry is RikkaUiExpr.PureArrow) entry else opts["fn"]) as? RikkaUiExpr.PureArrow
        val polarR = opts["r"] as? RikkaUiExpr.PureArrow
        val paramX = opts["x"] as? RikkaUiExpr.PureArrow
        val paramY = opts["y"] as? RikkaUiExpr.PureArrow
        val label = plotStr(opts["label"])
        val color = opts["tone"] ?: opts["color"]
        val lineStyle = vizPick(opts["line"], VIZ_LINES, VIZ_LINE_ALIAS, "solid")
        val ownDomain = opts["domain"].plotPair()
        val tRange = opts["t"].plotPair() ?: (0.0 to 2.0 * PI)
        when {
            fn != null -> curves.add(
                CurveSpec(
                    index = rawIdx, label = label, color = color, lineStyle = lineStyle,
                    ownDomain = ownDomain, kind = "fn", call = guarded(fn),
                ),
            )
            polarR != null -> {
                val rCall = guarded(polarR)
                curves.add(
                    CurveSpec(
                        index = rawIdx, label = label, color = color, lineStyle = lineStyle,
                        ownDomain = ownDomain, kind = "param",
                        cx = { t -> rCall(t)?.times(cos(t)) },
                        cy = { t -> rCall(t)?.times(sin(t)) },
                        tRange = tRange,
                    ),
                )
            }
            paramX != null && paramY != null -> curves.add(
                CurveSpec(
                    index = rawIdx, label = label, color = color, lineStyle = lineStyle,
                    ownDomain = ownDomain, kind = "param",
                    cx = guarded(paramX), cy = guarded(paramY), tRange = tRange,
                ),
            )
        }
    }

    if (props["label"] != null && curves.size == 1 && curves[0].label.isEmpty() && legacyPts.isEmpty()) {
        curves[0].label = plotStr(props["label"])
    }
    curves.forEachIndexed { i, c ->
        if (c.label.isEmpty()) {
            c.label = if (curves.size > 1) "f${PLOT_SUBSCRIPT_DIGITS[i]}(x)" else ""
        }
    }

    for (c in curves) {
        if (c.kind != "param") continue
        c.pts = try {
            RikkaUiExpr.withFreshStepBudget {
                val out = ArrayList<PlotPoint>(481)
                val (t0, t1) = c.tRange
                for (i in 0..480) {
                    val t = t0 + (t1 - t0) * i / 480.0
                    val px = c.cx?.invoke(t)
                    val py = c.cy?.invoke(t)
                    out.add(if (px == null || py == null) PlotPoint(0.0, null) else PlotPoint(px, py))
                }
                out
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    // --- X range resolution + padding
    val givenX = ArrayList<Double>()
    for (s in seriesLines) for (p in s.points) givenX.add(p.x)
    for (c in curves) if (c.kind == "param") for (p in c.pts) if (p.y != null) givenX.add(p.x)
    var xr = xAxis.fixed
    if (xr == null) {
        if (givenX.isNotEmpty()) {
            var lo = givenX.min()
            var hi = givenX.max()
            val hasBars = seriesLines.any { it.mode == "bars" }
            val pad = if (lo == hi) {
                max(1.0, abs(lo) * 0.05)
            } else {
                val frac = when {
                    hasBars -> 0.5 / max(1, givenX.size - 1) + 0.03
                    curves.any { it.kind == "fn" } && seriesLines.isEmpty() -> 0.06
                    else -> 0.04
                }
                (hi - lo) * frac
            }
            if (xAxis.log) {
                lo = max(lo, 1e-300) / 1.15
                hi *= 1.15
            } else {
                lo -= pad
                hi += pad
            }
            xr = (xAxis.min ?: lo) to (xAxis.max ?: hi)
            if (xr.second <= xr.first) xr = lo to hi
        } else {
            xr = if (xAxis.log) 0.1 to 1000.0 else -5.0 to 5.0
        }
    }
    if (xAxis.log && xr.first <= 0.0) {
        val hi = if (xr.second > 0.0) xr.second else 1000.0
        xr = (hi / 1000.0) to hi
    }

    // --- Sample function curves
    for (c in curves) {
        if (c.kind != "fn" || c.call == null) continue
        val lo = c.ownDomain?.let { max(xr.first, it.first) } ?: xr.first
        val hi = c.ownDomain?.let { min(xr.second, it.second) } ?: xr.second
        if (hi <= lo) continue
        val sampled = try {
            RikkaUiExpr.withFreshStepBudget { samplePlotFunction(c.call, lo, hi, xAxis.log) }
        } catch (_: Throwable) {
            null
        }
        if (sampled != null) {
            c.pts = sampled.pts
            c.grid = sampled.grid
            c.poles = sampled.poles
            c.jumps = sampled.jumps
        }
    }

    val aliveCurves = curves.filter { c -> c.pts.any { it.y != null } }
    if (aliveCurves.isEmpty() && seriesLines.none { s -> s.points.any { it.y != null } }) return null

    // --- Y range resolution: use uniform grid for pole quantiles, include bars=0, lines[].y, points[].y
    val refs = plotList(props["lines"]).filterIsInstance<Map<*, *>>()
    val rawPoints = plotList(props["points"]).filterIsInstance<Map<*, *>>()
    var yr = yAxis.fixed
    if (yr == null) {
        val vals = ArrayList<Double>()
        for (c in aliveCurves) {
            val src = if (c.grid.isNotEmpty()) c.grid else c.pts
            val v = src.mapNotNull { it.y }.sorted()
            if (c.poles.isNotEmpty() && v.isNotEmpty()) {
                fun q(f: Double) = v[min(v.lastIndex, floor(f * v.size).toInt())]
                val qLo = q(0.14)
                val qHi = q(0.86)
                vals.add(max(v.first(), qLo - (qHi - qLo) * 0.45))
                vals.add(min(v.last(), qHi + (qHi - qLo) * 0.45))
            } else if (v.isNotEmpty()) {
                vals.add(v.first())
                vals.add(v.last())
            }
        }
        for (s in seriesLines) {
            for (p in s.points) if (p.y != null) {
                vals.add(p.y - (p.errLow ?: 0.0))
                vals.add(p.y + (p.errHigh ?: 0.0))
                if (s.mode == "bars") vals.add(0.0)
            }
        }
        for (r in refs) r["y"].coordinate()?.let { vals.add(it) }
        for (p in rawPoints) p["y"].coordinate()?.let { vals.add(it) }

        val pos = if (yAxis.log) vals.filter { it > 0.0 } else vals
        var lo = pos.minOrNull() ?: 0.1
        var hi = pos.maxOrNull() ?: 10.0
        if (yAxis.log) {
            lo /= 1.3
            hi *= 1.3
        } else {
            val pad = if (lo == hi) max(1.0, abs(lo) * 0.1) else (hi - lo) * 0.09
            val barFloor = seriesLines.any { it.mode == "bars" } && lo == 0.0
            lo -= if (barFloor) 0.0 else pad
            hi += pad
        }
        yr = (yAxis.min ?: lo) to (yAxis.max ?: hi)
        if (yr.second <= yr.first) yr = lo to hi
    }
    if (yAxis.log && yr.first <= 0.0) {
        val hi = if (yr.second > 0.0) yr.second else 10.0
        yr = (hi / 1000.0) to hi
    }

    // --- aspect="equal": expand xr (with curve re-sampling) or yr to match 1:1 unit-to-pixel ratio
    if (vizWord(props["aspect"]) == "equal" && !xAxis.log && !yAxis.log && plotW > 0.0 && plotH > 0.0) {
        val kx = (xr.second - xr.first) / plotW
        val ky = (yr.second - yr.first) / plotH
        fun grow(r: Pair<Double, Double>, f: Double): Pair<Double, Double> {
            val mid = (r.first + r.second) * 0.5
            val half = ((r.second - r.first) * 0.5) * f
            return (mid - half) to (mid + half)
        }
        if (kx < ky && kx > 0.0) {
            xr = grow(xr, ky / kx)
            for (c in aliveCurves) {
                if (c.kind == "fn" && c.ownDomain == null && c.call != null) {
                    val got = try {
                        RikkaUiExpr.withFreshStepBudget { samplePlotFunction(c.call, xr.first, xr.second, false) }
                    } catch (_: Throwable) {
                        null
                    }
                    if (got != null) {
                        c.pts = got.pts
                        c.grid = got.grid
                        c.poles = got.poles
                        c.jumps = got.jumps
                    }
                }
            }
        } else if (ky > 0.0 && kx > ky) {
            yr = grow(yr, kx / ky)
        }
    }

    val xRange = PlotRange(xr.first, xr.second, xAxis.log)
    val yRange = PlotRange(yr.first, yr.second, yAxis.log)

    // --- Screen-space curvature refinement
    for (c in aliveCurves) {
        if (c.kind == "fn" && c.call != null) {
            val refined = try {
                RikkaUiExpr.withFreshStepBudget { refinePlotCurve(c.pts, c.call, xRange, yRange, plotW, plotH) }
            } catch (_: Throwable) {
                null
            }
            if (refined != null) c.pts = refined
        }
    }

    val curveLines = aliveCurves.map { c ->
        PlotLine(
            label = c.label,
            color = c.color,
            points = c.pts,
            lineStyle = c.lineStyle,
            poles = c.poles,
            jumps = c.jumps,
            call = c.call,
            ownDomain = c.ownDomain,
            isSeries = false,
            grid = c.grid,
            curveIndex = c.index,
            kind = c.kind,
        )
    }
    val allLines = seriesLines + curveLines
    val lineIndexByCurveSpecIndex = HashMap<Int, Int>()
    curveLines.forEachIndexed { offset, line ->
        line.curveIndex?.let { lineIndexByCurveSpecIndex[it] = seriesLines.size + offset }
    }

    fun curveByRef(ref: Any?): CurveSpec? = when (ref) {
        is Number -> curves.getOrNull(ref.toInt())
        else -> {
            val s = plotStr(ref)
            if (s.isNotEmpty()) curves.firstOrNull { it.label == s } else null
        }
    }

    val span = xRange.high - xRange.low
    val ySpan = yRange.high - yRange.low
    fun inX(v: Double) = v >= xRange.low - span * 1e-9 && v <= xRange.high + span * 1e-9
    fun inY(v: Double) = v >= yRange.low - ySpan * 1e-9 && v <= yRange.high + ySpan * 1e-9

    // --- Key points & automatic features with coinciding-feature merging
    val keyPoints = ArrayList<PlotKeyPoint>()
    for (raw in rawPoints.take(32)) {
        val px = raw["x"].coordinate() ?: continue
        val c = if (raw["on"] != null) curveByRef(raw["on"]) else curves.firstOrNull { it.kind == "fn" }
        val explicitY = raw["y"].coordinate()
        val py = explicitY ?: if (c != null && c.kind == "fn" && c.call != null) {
            try { RikkaUiExpr.withFreshStepBudget { c.call.invoke(px) } } catch (_: Throwable) { null }
        } else null
        if (py == null) continue
        val marker = vizPick(raw["marker"] ?: raw["style"], PLOT_MARKERS, PLOT_MARKER_ALIAS, "solid")
        keyPoints.add(
            PlotKeyPoint(
                x = px,
                y = py,
                label = plotStr(raw["label"]),
                tone = raw["tone"] ?: raw["color"],
                marker = marker,
                guides = raw["guides"] == true,
                showValue = raw["showValue"] == true,
                lineIndex = if (explicitY == null && c != null) lineIndexByCurveSpecIndex[c.index] else null,
            ),
        )
    }

    val wanted = plotList(props["features"]).map(::vizWord).toMutableSet()
    if ("all" in wanted) wanted.addAll(PLOT_FEATURES)
    fun addFeature(kind: String, px: Double, py: Double?, curveSpec: CurveSpec) {
        if (py == null || !inX(px) || !inY(py)) return
        val sameIdx = keyPoints.indexOfFirst { abs(it.x - px) < span * 2e-3 && abs(it.y - py) < ySpan * 2e-3 }
        if (sameIdx >= 0) {
            val same = keyPoints[sameIdx]
            if (same.autoKind != null && same.autoKind != kind) {
                val extra = if (kind in same.autoExtra) same.autoExtra else same.autoExtra + kind
                val marker = if (kind == "inflection") "diamond" else same.marker
                keyPoints[sameIdx] = same.copy(autoExtra = extra, marker = marker)
            }
            return
        }
        val marker = when (kind) {
            "inflection" -> "diamond"
            "intercept" -> "square"
            "intersection", "root" -> "open"
            else -> "solid"
        }
        keyPoints.add(
            PlotKeyPoint(
                x = px,
                y = py,
                label = "",
                tone = null,
                marker = marker,
                guides = false,
                autoKind = kind,
                lineIndex = lineIndexByCurveSpecIndex[curveSpec.index],
                showValue = true,
            ),
        )
    }

    val aliveFnCurves = aliveCurves.filter { it.kind == "fn" && it.call != null }
    for (c in aliveFnCurves) {
        val call = c.call ?: continue
        if ("roots" in wanted || "intercepts" in wanted) {
            val roots = try { RikkaUiExpr.withFreshStepBudget { findRoots(c.pts, call, span, ySpan) } } catch (_: Throwable) { emptyList() }
            roots.forEach { addFeature("root", it, 0.0, c) }
        }
        if ("intercepts" in wanted && inX(0.0)) {
            val y0 = try { RikkaUiExpr.withFreshStepBudget { call(0.0) } } catch (_: Throwable) { null }
            addFeature("intercept", 0.0, y0, c)
        }
        if ("extrema" in wanted) {
            val ext = try { RikkaUiExpr.withFreshStepBudget { findExtrema(c.pts, call, span) } } catch (_: Throwable) { emptyList() }
            ext.forEach { (ex, ey, isMax) -> addFeature(if (isMax) "max" else "min", ex, ey, c) }
        }
        if ("inflections" in wanted) {
            val infs = try { RikkaUiExpr.withFreshStepBudget { findInflections(c.pts, call, span) } } catch (_: Throwable) { emptyList() }
            infs.forEach { ix ->
                val iy = try { RikkaUiExpr.withFreshStepBudget { call(ix) } } catch (_: Throwable) { null }
                addFeature("inflection", ix, iy, c)
            }
        }
    }
    if ("intersections" in wanted) {
        for (i in aliveFnCurves.indices) {
            for (j in i + 1 until aliveFnCurves.size) {
                val c1 = aliveFnCurves[i].call ?: continue
                val c2 = aliveFnCurves[j].call ?: continue
                val diff: (Double) -> Double? = { x ->
                    val a = c1(x); val b = c2(x)
                    if (a == null || b == null) null else a - b
                }
                val roots = try {
                    RikkaUiExpr.withFreshStepBudget {
                        val s = samplePlotFunction(diff, xRange.low, xRange.high, xAxis.log)
                        findRoots(s.pts, diff, span, ySpan)
                    }
                } catch (_: Throwable) { emptyList() }
                for (r in roots) {
                    val ry = try { RikkaUiExpr.withFreshStepBudget { c1(r) } } catch (_: Throwable) { null }
                    addFeature("intersection", r, ry, aliveFnCurves[i])
                }
            }
        }
    }

    // --- Asymptotes & reference lines
    val guides = ArrayList<PlotGuide>()
    fun addGuide(g: PlotGuide) {
        val dup = guides.any { o ->
            if (o.x != null && g.x != null) {
                abs(o.x - g.x) < span * 1e-4
            } else {
                o.x == null && g.x == null && o.call == null && g.call == null &&
                    o.slope == g.slope && abs((o.intercept ?: 0.0) - (g.intercept ?: 0.0)) < ySpan * 1e-4
            }
        }
        if (!dup) guides.add(g)
    }
    fun readGuide(raw: Map<*, *>, kind: String) {
        val baseLabel = plotStr(raw["label"])
        val baseTone = raw["tone"] ?: raw["color"]
        val lineStyle = vizPick(raw["line"], VIZ_LINES, VIZ_LINE_ALIAS, "dashed")
        val gx = raw["x"].coordinate()
        val gFn = raw["fn"] as? RikkaUiExpr.PureArrow
        if (gx != null) {
            val lbl = baseLabel.ifEmpty { if (kind == "asymptote") "x = ${piText(gx) ?: plotFormatLabel(gx)}" else "" }
            addGuide(PlotGuide(kind = kind, x = gx, label = lbl, tone = baseTone, lineStyle = lineStyle))
        } else if (gFn != null) {
            val call = guarded(gFn)
            val pts = try {
                RikkaUiExpr.withFreshStepBudget { samplePlotFunction(call, xRange.low, xRange.high, xAxis.log).pts }
            } catch (_: Throwable) { emptyList() }
            addGuide(PlotGuide(kind = kind, label = baseLabel, tone = baseTone, lineStyle = lineStyle, call = call, points = pts))
        } else {
            val sl = raw["slope"].coordinate()
            val gy = raw["y"].coordinate()
            val inter = raw["intercept"].coordinate()
            if (gy != null || sl != null) {
                val slope = sl ?: 0.0
                val b = gy ?: inter ?: 0.0
                val lbl = baseLabel.ifEmpty { if (kind == "asymptote") plotLineText(slope, b) else "" }
                addGuide(PlotGuide(kind = kind, slope = slope, intercept = b, label = lbl, tone = baseTone, lineStyle = lineStyle))
            }
        }
    }

    val asymList = plotList(props["asymptotes"])
    for (raw in asymList.filterIsInstance<Map<*, *>>()) readGuide(raw, "asymptote")
    if (asymList.any { it == true || vizWord(it) == "auto" }) {
        for (c in aliveFnCurves) {
            for (p in c.poles) {
                addGuide(PlotGuide(kind = "asymptote", x = p, label = "x = ${piText(p) ?: plotFormatLabel(p)}", lineStyle = "dashed"))
            }
            if (c.ownDomain == null && !xAxis.log && !yAxis.log && c.call != null) {
                val far = try { RikkaUiExpr.withFreshStepBudget { farAsymptotes(c.call) } } catch (_: Throwable) { emptyList() }
                for ((sl, b) in far) {
                    addGuide(PlotGuide(kind = "asymptote", slope = sl, intercept = b, label = plotLineText(sl, b), lineStyle = "dashed"))
                }
            }
        }
    }
    for (raw in refs) readGuide(raw, "ref")

    // --- Areas + Simpson numerical integration with jump splitting & cross-pole divergence guard
    val areas = ArrayList<PlotArea>()
    for (raw in plotList(props["areas"]).take(8).filterIsInstance<Map<*, *>>()) {
        fun resolveSide(ref: Any?): Pair<((Double) -> Double?)?, CurveSpec?> = when {
            ref is Map<*, *> && ref["y"].coordinate() != null -> {
                val yConst = ref["y"].coordinate()!!
                ({ _: Double -> yConst }) to null
            }
            ref == null || ref == "axis" -> ({ _: Double -> if (yAxis.log) yRange.low else 0.0 }) to null
            else -> curveByRef(ref)?.takeIf { it.kind == "fn" && it.call != null }?.let { it.call to it } ?: (null to null)
        }
        val between = raw["between"] as? List<*>
        val (topCall, topCurve) = resolveSide(if (between != null) between.getOrNull(0) else (raw["under"] ?: 0))
        val (botCall, botCurve) = resolveSide(if (between != null) between.getOrNull(1) else "axis")
        if (topCall == null || botCall == null) continue
        val axRaw = raw["x"] as? List<*>
        val ax0 = axRaw?.getOrNull(0).coordinate() ?: xRange.low
        val ax1 = axRaw?.getOrNull(1).coordinate() ?: xRange.high
        if (ax1 <= ax0) continue
        val lo = max(ax0, xRange.low)
        val hi = min(ax1, xRange.high)
        if (hi <= lo) continue
        try {
            RikkaUiExpr.withFreshStepBudget {
                val strips = ArrayList<MutableList<PlotAreaStrip>>().apply { add(ArrayList()) }
                for (i in 0..200) {
                    val xv = lo + (hi - lo) * i / 200.0
                    val a = topCall(xv)
                    val b = botCall(xv)
                    if (a == null || b == null) {
                        if (strips.last().isNotEmpty()) strips.add(ArrayList())
                    } else {
                        strips.last().add(PlotAreaStrip(xv, a, b))
                    }
                }
                var sum: Double? = null
                var divergent = false
                if (raw["integral"] == true) {
                    val allPoles = (topCurve?.poles.orEmpty()) + (botCurve?.poles.orEmpty())
                    val tol = (ax1 - ax0) * 1e-6
                    if (allPoles.any { it in (ax0 - tol)..(ax1 + tol) }) {
                        divergent = true
                    } else {
                        val cuts = ArrayList<Double>().apply { add(ax0) }
                        val allJumps = (topCurve?.jumps.orEmpty() + botCurve?.jumps.orEmpty()).sorted()
                        for (j in allJumps) if (j > ax0 + tol && j < ax1 - tol && j - cuts.last() > tol) cuts.add(j)
                        cuts.add(ax1)
                        fun simpson(l: Double, r: Double, nSeg: Int, nudgeL: Boolean, nudgeR: Boolean): Double? {
                            val k = (r - l) / nSeg
                            val eps = min(k * 1e-5, 1e-9 * max(1.0, r - l))
                            var acc = 0.0
                            for (i in 0..nSeg) {
                                val xv = when (i) {
                                    0 -> if (nudgeL) l + eps else l
                                    nSeg -> if (nudgeR) r - eps else r
                                    else -> l + k * i
                                }
                                val a = topCall(xv) ?: return null
                                val b = botCall(xv) ?: return null
                                if (abs(a - b) > 1e12) return null
                                val w = if (i == 0 || i == nSeg) 1.0 else if (i % 2 == 1) 4.0 else 2.0
                                acc += (a - b) * w
                            }
                            return acc * k / 3.0
                        }
                        var total = 0.0
                        var ok = true
                        for (seg in 0 until cuts.size - 1) {
                            val sl = cuts[seg]; val sr = cuts[seg + 1]
                            val nFine = max(40, (round(400.0 * (sr - sl) / (ax1 - ax0) / 2.0) * 2).toInt())
                            val sCoarse = simpson(sl, sr, max(20, nFine / 2), seg > 0, seg + 1 < cuts.size - 1)
                            val sFine = simpson(sl, sr, nFine, seg > 0, seg + 1 < cuts.size - 1)
                            if (sCoarse == null || sFine == null || (abs(sFine) > 1e4 && abs(sFine - sCoarse) > 0.1 * (1.0 + abs(sFine)))) {
                                divergent = true
                                ok = false
                                break
                            }
                            total += sFine
                        }
                        if (ok) sum = total
                    }
                }
                val validStrips = strips.filter { it.size > 1 }
                val refLineIdx = topCurve?.let { lineIndexByCurveSpecIndex[it.index] }
                    ?: botCurve?.let { lineIndexByCurveSpecIndex[it.index] }
                areas.add(
                    PlotArea(
                        strips = validStrips,
                        integralValue = sum,
                        divergent = divergent,
                        label = plotStr(raw["label"]),
                        tone = raw["tone"] ?: raw["color"],
                        pattern = vizPick(raw["pattern"], listOf("solid", "hatch"), null, "solid"),
                        lineIndex = refLineIdx,
                        edges = axRaw != null,
                        xRange = lo to hi,
                    ),
                )
            }
        } catch (_: Throwable) {}
    }

    // --- Bands
    val bands = ArrayList<PlotBand>()
    for (raw in plotList(props["bands"]).take(8).filterIsInstance<Map<*, *>>()) {
        val bx = raw["x"] as? List<*>
        val by = raw["y"] as? List<*>
        if (bx != null) {
            val lo = max(xRange.low, bx.getOrNull(0).coordinate() ?: xRange.low)
            val hi = min(xRange.high, bx.getOrNull(1).coordinate() ?: xRange.high)
            if (hi > lo) bands.add(PlotBand("x", lo, hi, plotStr(raw["label"]), raw["tone"] ?: raw["color"]))
        } else if (by != null) {
            val lo = max(yRange.low, by.getOrNull(0).coordinate() ?: yRange.low)
            val hi = min(yRange.high, by.getOrNull(1).coordinate() ?: yRange.high)
            if (hi > lo) bands.add(PlotBand("y", lo, hi, plotStr(raw["label"]), raw["tone"] ?: raw["color"]))
        }
    }

    return PlotModel(
        x = xRange,
        y = yRange,
        lines = allLines,
        xAxis = xAxis,
        yAxis = yAxis,
        keyPoints = keyPoints,
        guides = guides,
        areas = areas,
        bands = bands,
        totalCurveCount = curves.size,
    )
}

internal fun probePlotAt(model: PlotModel, value: Double): List<PlotProbeRow> {
    val rows = ArrayList<PlotProbeRow>()
    // Function curves first (enforcing ownDomain), then nearest series points
    model.lines.forEachIndexed { idx, line ->
        if (line.kind == "fn" && line.call != null) {
            val inside = line.ownDomain == null || (value >= line.ownDomain.first && value <= line.ownDomain.second)
            val y = if (inside) {
                try { RikkaUiExpr.withFreshStepBudget { line.call.invoke(value) } } catch (_: Throwable) { null }
            } else null
            rows.add(PlotProbeRow(idx, line, value, y))
        }
    }
    model.lines.forEachIndexed { idx, line ->
        if (line.isSeries) {
            val best = line.points.filter { it.y != null }.minByOrNull { abs(it.x - value) }
            if (best != null) rows.add(PlotProbeRow(idx, line, best.x, best.y))
        }
    }
    return rows
}

internal fun slopePlotAt(line: PlotLine, model: PlotModel, value: Double): Double? {
    val call = line.call ?: return null
    if (line.kind != "fn" || model.x.log || model.y.log) return null
    if (line.ownDomain != null && (value < line.ownDomain.first || value > line.ownDomain.second)) return null
    val h = (model.x.high - model.x.low) * 1e-5
    if (h <= 0.0 || !h.isFinite()) return null
    return try {
        RikkaUiExpr.withFreshStepBudget {
            val a = call(value - h)
            val b = call(value + h)
            if (a != null && b != null) ((b - a) / (2.0 * h)).takeIf { it.isFinite() } else null
        }
    } catch (_: Throwable) {
        null
    }
}

/** Props key with live PureArrow dependency snapshots so stored closures invalidate reliably. */
internal fun plotPropsKey(props: Map<String, Any?>): Map<String, Any?> =
    props.mapValues { (key, value) ->
        if (key == "fn" || key == "functions" || key == "fit" || key == "lines") RikkaUiExpr.plotKeyValue(value) else value
    }

private fun plotLayoutKey(props: Map<String, Any?>): List<Any?> =
    PLOT_LAYOUT_KEYS.map { key ->
        val value = props[key]
        if (key == "fn" || key == "functions" || key == "fit" || key == "lines") RikkaUiExpr.plotKeyValue(value) else value
    }

// ===================== Layout & Collision-Free Label Placement =====================

internal fun computePlotLayout(
    props: Map<String, Any?>,
    totalWidth: Float,
    fontScale: Float = 1f,
    measureText: VizTextMeasurer = ::defaultVizMeasureWidth,
): PlotLayoutResult? {
    val scale = fontScale.coerceIn(0.8f, 1.8f)
    val fs = 11f * scale
    val wTotal = totalWidth.coerceAtLeast(120f)
    val hTotal = (props["height"].coordinate() ?: 240.0).coerceIn(120.0, 420.0).toFloat()
    val draft = buildPlot(
        props,
        (wTotal - 56f).coerceAtLeast(40f).toDouble(),
        (hTotal - 48f).coerceAtLeast(40f).toDouble(),
    ) ?: return null

    fun axisTitle(a: PlotAxisSpec): String = when {
        a.label.isNotEmpty() && a.unit.isNotEmpty() -> "${a.label} (${a.unit})"
        a.label.isNotEmpty() -> a.label
        a.unit.isNotEmpty() -> "(${a.unit})"
        else -> ""
    }
    val xTitle = axisTitle(draft.xAxis)
    val yTitle = axisTitle(draft.yAxis)
    fun zeroIn(s: PlotRange) = !s.log && s.low < 0.0 && s.high > 0.0
    fun zeroInterior(s: PlotRange) = zeroIn(s) && s.fraction(0.0) > 0.1f && s.fraction(0.0) < 0.9f

    val style = vizPick(props["axes"], PLOT_AXES_MODES, null, "auto")
    val hasSeries = draft.lines.any { it.isSeries }
    val cross = when (style) {
        "cross" -> zeroIn(draft.x) && zeroIn(draft.y)
        "auto" -> !hasSeries && draft.xAxis.unit.isEmpty() && draft.yAxis.unit.isEmpty() &&
            zeroInterior(draft.x) && zeroInterior(draft.y)
        else -> false
    }
    val bare = style == "none"

    val yCount = round((hTotal - 40f) / 40.0).toInt().coerceIn(3, 7)
    val draftYTicks = ticksFor(draft.y, draft.yAxis, yCount)
    val tickW = draftYTicks.major.maxOfOrNull { measurePlotMathWidth(it.label, fs, false, measureText) } ?: 0f
    val margins = if (cross || bare) {
        PlotMargins(left = 10f, right = 14f, top = 16f, bottom = 12f)
    } else {
        PlotMargins(
            left = ceil(tickW) + 9f + if (yTitle.isNotEmpty()) fs * 1.5f else 2f,
            right = 12f,
            top = 10f,
            bottom = ceil(fs * 1.5f) + 5f + if (xTitle.isNotEmpty()) fs * 1.45f else 0f,
        )
    }
    val plotW = (wTotal - margins.left - margins.right).coerceAtLeast(24f)
    val plotH = (hTotal - margins.top - margins.bottom).coerceAtLeast(24f)

    // Final model pass with exact plot box dimensions (for equal aspect & curvature refinement)
    val model = buildPlot(props, plotW.toDouble(), plotH.toDouble()) ?: draft
    val longest = max(
        20f,
        ticksFor(model.x, model.xAxis, 6).major.maxOfOrNull { measurePlotMathWidth(it.label, fs, false, measureText) } ?: 0f,
    )
    val xCount = floor(plotW / (longest + 20f)).toInt().coerceIn(2, 9)
    val xTicks = ticksFor(model.x, model.xAxis, xCount)
    val yTicks = ticksFor(model.y, model.yAxis, yCount)

    return PlotLayoutResult(
        model = model,
        width = wTotal,
        height = hTotal,
        margins = margins,
        plotW = plotW,
        plotH = plotH,
        cross = cross,
        bare = bare,
        xTicks = xTicks,
        yTicks = yTicks,
        xTitle = xTitle,
        yTitle = yTitle,
        fontSize = fs,
    )
}

private fun aroundCandidates(x: Float, y: Float, fs: Float): List<PlotLabelCandidate> {
    val d = fs * 1.15f
    return listOf(
        PlotLabelCandidate(x, y - d, "middle"),
        PlotLabelCandidate(x + 8f, y - d * 0.7f, "start"),
        PlotLabelCandidate(x - 8f, y - d * 0.7f, "end"),
        PlotLabelCandidate(x, y + d * 1.05f, "middle"),
        PlotLabelCandidate(x + 8f, y + d * 0.75f, "start"),
        PlotLabelCandidate(x - 8f, y + d * 0.75f, "end"),
        PlotLabelCandidate(x + 10f, y, "start"),
        PlotLabelCandidate(x - 10f, y, "end"),
        PlotLabelCandidate(x, y - d * 2f, "middle"),
        PlotLabelCandidate(x, y + d * 2.1f, "middle"),
    )
}

internal fun placePlotLabels(
    jobs: List<PlotLabelJob>,
    initialBusy: List<PlotLabelRect>,
    ink: List<Pair<Float, Float>>,
    totalW: Float,
    totalH: Float,
    marginTop: Float,
    plotH: Float,
    measureText: VizTextMeasurer = ::defaultVizMeasureWidth,
): PlotLabelPlacementResult {
    val busy = ArrayList<PlotLabelRect>(initialBusy.size + jobs.size).apply { addAll(initialBusy) }
    val sorted = jobs.sortedBy { it.rank }
    val placed = ArrayList<PlacedPlotLabel>()
    val dropped = LinkedHashSet<Int>()

    for (job in sorted) {
        val tw = measurePlotMathWidth(job.text, job.size, job.bold, measureText)
        var bestCost = Float.POSITIVE_INFINITY
        var bestRect: PlotLabelRect? = null
        var bestHitLabel = false

        job.candidates.forEachIndexed { k, cand ->
            var x0 = when (cand.anchor) {
                "middle" -> cand.ax - tw / 2f
                "end" -> cand.ax - tw
                else -> cand.ax
            }
            x0 = x0.coerceIn(1f, max(1f, totalW - tw - 1f))
            val y0 = (cand.ay - job.size * 0.65f).coerceIn(0f, max(0f, totalH - job.size * 1.3f))
            val r = PlotLabelRect(x0 - 2f, y0 - 1f, tw + 4f, job.size * 1.3f + 2f, isLabel = true)
            var cost = k * 0.05f
            var hitLabel = false
            for (o in busy) {
                val ox = min(r.x + r.w, o.x + o.w) - max(r.x, o.x)
                val oy = min(r.y + r.h, o.y + o.h) - max(r.y, o.y)
                if (ox > 0f && oy > 0f) {
                    cost += (if (o.isLabel) 36f else 8f) + (ox * oy) / 14f
                    if (o.isLabel) hitLabel = true
                }
            }
            val inkW = when {
                job.inside -> 0.6f
                job.lineIndex != null -> 2.4f
                else -> 1.5f
            }
            for ((ix, iy) in ink) {
                if (ix > r.x - 1f && ix < r.x + r.w + 1f && iy > r.y && iy < r.y + r.h) {
                    cost += inkW
                }
            }
            if (r.y < marginTop - 12f || r.y + r.h > marginTop + plotH + 4f) cost += 6f
            if (bestRect == null || cost < bestCost) {
                bestCost = cost
                bestRect = r
                bestHitLabel = hitLabel
            }
        }

        val chosen = bestRect
        if (chosen == null ||
            (job.optional && (bestHitLabel || bestCost > 14f)) ||
            (job.lineIndex != null && bestHitLabel)
        ) {
            job.lineIndex?.let { dropped.add(it) }
            continue
        }
        busy.add(chosen)
        placed.add(PlacedPlotLabel(job, chosen))
    }

    return PlotLabelPlacementResult(placed = placed, droppedLineIndices = dropped)
}

internal fun computePlotLabelPlacement(
    layout: PlotLayoutResult,
    lineColors: List<Color>,
    legendMode: String,
    accentColor: Color = Color.Unspecified,
    infoColor: Color = Color.Unspecified,
    dangerColor: Color = Color.Unspecified,
    mutedForeground: Color = Color.Unspecified,
    foreground: Color = Color.Unspecified,
    toneResolver: (Any?, Color) -> Color = { _, fb -> fb },
    measureText: VizTextMeasurer = ::defaultVizMeasureWidth,
): PlotLabelPlacementResult {
    val model = layout.model
    val m = layout.margins
    val w = layout.plotW
    val h = layout.plotH
    val fs = layout.fontSize
    val scale = fs / 11f
    fun xOf(v: Double) = m.left + model.x.fraction(v) * w
    fun yOf(v: Double) = m.top + (1f - model.y.fraction(v)) * h
    fun inBox(px: Float, py: Float, pad: Float) =
        px >= m.left - pad && px <= m.left + w + pad && py >= m.top - pad && py <= m.top + h + pad

    val busy = ArrayList<PlotLabelRect>()
    val ink = ArrayList<Pair<Float, Float>>()
    val jobs = ArrayList<PlotLabelJob>()

    fun addInk(pts: List<PlotPoint>) {
        var last: Pair<Float, Float>? = null
        for (q in pts) {
            val qy = q.y
            if (qy == null) {
                last = null
                continue
            }
            val c = xOf(q.x) to yOf(qy)
            if (last != null) {
                val n = min(12, floor(hypot(c.first - last.first, c.second - last.second) / 6f).toInt())
                for (k in 1 until n) {
                    ink.add(
                        (last.first + (c.first - last.first) * k / n) to
                            (last.second + (c.second - last.second) * k / n),
                    )
                }
            }
            ink.add(c)
            last = c
        }
    }

    // 1. Bands (rank 3)
    for (b in model.bands) {
        if (b.label.isEmpty()) continue
        val color = toneResolver(b.tone, infoColor)
        val rx: Float; val ry: Float; val rw: Float; val rh: Float
        if (b.axis == "x") {
            rx = xOf(b.low); ry = m.top; rw = xOf(b.high) - rx; rh = h
        } else {
            rx = m.left; ry = yOf(b.high); rw = w; rh = yOf(b.low) - ry
        }
        val at = if (b.axis == "x") {
            listOf(
                PlotLabelCandidate(rx + rw / 2f, ry + fs * 0.9f, "middle"),
                PlotLabelCandidate(rx + rw / 2f, ry + rh - fs, "middle"),
            )
        } else {
            listOf(
                PlotLabelCandidate(rx + rw - 6f, ry + fs * 0.9f, "end"),
                PlotLabelCandidate(rx + 6f, ry + fs * 0.9f, "start"),
            )
        }
        jobs.add(PlotLabelJob(text = b.label, color = color, candidates = at, rank = 3f, size = fs))
    }

    // 2. Areas (rank 1, inside=true)
    for (a in model.areas) {
        val color = if (a.tone != null) toneResolver(a.tone, accentColor)
        else a.lineIndex?.let { lineColors.getOrNull(it) } ?: accentColor
        var cx = 0f; var cy = 0f; var mass = 0f
        for (strip in a.strips) {
            for (q in strip) {
                val ya = yOf(q.topY).coerceIn(m.top, m.top + h)
                val yb = yOf(q.bottomY).coerceIn(m.top, m.top + h)
                val k = abs(ya - yb)
                cx += xOf(q.x) * k
                cy += ((ya + yb) * 0.5f) * k
                mass += k
            }
        }
        val valTxt = when {
            a.divergent -> "积分发散"
            a.integralValue != null -> "∫ = ${plotFormatLabel(a.integralValue, "auto")}"
            else -> ""
        }
        val text = listOf(a.label, valTxt).filter { it.isNotEmpty() }.joinToString("  ")
        if (text.isNotEmpty() && mass > 0f) {
            val gx = cx / mass
            val gy = cy / mass
            jobs.add(
                PlotLabelJob(
                    text = text,
                    color = color,
                    candidates = listOf(
                        PlotLabelCandidate(gx, gy, "middle"),
                        PlotLabelCandidate(gx, gy - fs * 1.6f, "middle"),
                        PlotLabelCandidate(gx, gy + fs * 1.6f, "middle"),
                        PlotLabelCandidate(gx, m.top + fs, "middle"),
                    ),
                    rank = 1f,
                    size = fs,
                    inside = true,
                ),
            )
        }
    }

    // 3. Cross-axis ink & tick/title busy boxes
    if (layout.cross) {
        val ox = xOf(0.0)
        val oy = yOf(0.0)
        var k = 0f
        while (k <= w) { ink.add((m.left + k) to oy); k += 7f }
        k = 0f
        while (k <= h) { ink.add(ox to (m.top + k)); k += 7f }
        val below = oy + fs * 1.25f < layout.height - 1f
        val leftSide = ox > 26f * scale
        for (t in layout.xTicks.major) {
            val txRaw = xOf(t.value)
            if (abs(txRaw - ox) < 2f) continue
            val half = measurePlotMathWidth(t.label, fs, false, measureText) / 2f
            val tx = txRaw.coerceIn(half + 1f, max(half + 1f, layout.width - half - 1f))
            val by = if (below) oy + 2f else oy - 6f - fs * 1.2f
            busy.add(PlotLabelRect(tx - half, by, half * 2f, fs * 1.2f))
        }
        for (t in layout.yTicks.major) {
            val ty = yOf(t.value)
            if (abs(ty - oy) < 2f) continue
            val tw = measurePlotMathWidth(t.label, fs, false, measureText)
            busy.add(PlotLabelRect(if (leftSide) ox - 6f - tw else ox + 6f, ty - fs * 0.6f, tw, fs * 1.2f))
        }
        val xt = layout.xTitle.ifEmpty { "x" }
        val yt = layout.yTitle.ifEmpty { "y" }
        val xw = measurePlotMathWidth(xt, fs + 1f, true, measureText)
        val xy = if (oy - 8f > fs) oy - 8f else oy + fs * 2.4f
        busy.add(PlotLabelRect(layout.width - 2f - xw, xy - fs, xw, fs * 1.3f))
        val yw = measurePlotMathWidth(yt, fs + 1f, true, measureText)
        val yRight = ox + 9f + yw < layout.width
        busy.add(PlotLabelRect(if (yRight) ox + 5f else ox - 13f - yw, 0f, yw + 8f, fs * 1.4f))
    }

    // 4. Guides & asymptotes ink + labels (rank 2)
    for (g in model.guides) {
        val color = toneResolver(g.tone, if (g.kind == "asymptote") dangerColor else mutedForeground)
        if (g.x != null) {
            val gx = xOf(g.x)
            for (k in 0..20) ink.add(gx to (m.top + h * k / 20f))
            if (g.label.isNotEmpty()) {
                jobs.add(
                    PlotLabelJob(
                        text = g.label,
                        color = color,
                        candidates = listOf(
                            PlotLabelCandidate(gx + 5f, m.top + fs * 0.8f, "start"),
                            PlotLabelCandidate(gx - 5f, m.top + fs * 0.8f, "end"),
                            PlotLabelCandidate(gx + 5f, m.top + h - fs * 0.8f, "start"),
                            PlotLabelCandidate(gx - 5f, m.top + h - fs * 0.8f, "end"),
                        ),
                        rank = 2f,
                        size = fs,
                    ),
                )
            }
        } else {
            val pts = g.points ?: run {
                val sl = g.slope ?: 0.0
                val b = g.intercept ?: 0.0
                (0..40).map { k ->
                    val xv = model.x.valueAt(k / 40.0)
                    PlotPoint(xv, sl * xv + b)
                }
            }
            for (q in pts) if (q.y != null) ink.add(xOf(q.x) to yOf(q.y))
            if (g.label.isNotEmpty()) {
                val at = ArrayList<PlotLabelCandidate>()
                for (frac in doubleArrayOf(0.97, 0.03, 0.84, 0.16, 0.70, 0.30)) {
                    val v = model.x.valueAt(frac)
                    val q = pts.filter { it.y != null }.minByOrNull { abs(it.x - v) } ?: continue
                    val qy = yOf(q.y!!)
                    if (qy < m.top || qy > m.top + h) continue
                    val anchor = if (frac > 0.8) "end" else if (frac < 0.2) "start" else "middle"
                    val qx = xOf(q.x)
                    at.add(PlotLabelCandidate(qx, qy - fs * 0.8f, anchor))
                    at.add(PlotLabelCandidate(qx, qy + fs * 0.9f, anchor))
                }
                if (at.isNotEmpty()) {
                    jobs.add(PlotLabelJob(text = g.label, color = color, candidates = at, rank = 2f, size = fs))
                }
            }
        }
    }

    // 5. Series & curves ink, error-bar busy boxes, point labels (rank 1)
    model.lines.forEachIndexed { idx, line ->
        val col = lineColors.getOrElse(idx) { accentColor }
        if (line.isSeries) {
            val fitFn = line.fitFn
            if (fitFn != null && line.points.isNotEmpty()) {
                val lo = line.points.minOf { it.x }
                val hi = line.points.maxOf { it.x }
                val fPts = (0..80).map { k ->
                    val v = lo + (hi - lo) * k / 80.0
                    PlotPoint(v, fitFn(v))
                }
                addInk(fPts)
            }
            if (line.mode != "bars") {
                val sorted = line.points.sortedBy { it.x }
                if (line.mode == "step") {
                    val stepPts = ArrayList<PlotPoint>(sorted.size * 2)
                    sorted.forEachIndexed { k, q ->
                        if (k > 0 && q.y != null && sorted[k - 1].y != null) {
                            stepPts.add(PlotPoint(q.x, sorted[k - 1].y))
                        }
                        stepPts.add(q)
                    }
                    addInk(stepPts)
                } else if (line.mode != "points") {
                    addInk(sorted)
                }
                for (q in line.points) {
                    val qy = q.y ?: continue
                    val cx = xOf(q.x)
                    val cy = yOf(qy)
                    if (q.errLow != null && q.errHigh != null) {
                        val y0 = yOf(qy - q.errLow)
                        val y1 = yOf(qy + q.errHigh)
                        busy.add(PlotLabelRect(cx - 4f, min(y0, y1), 8f, abs(y0 - y1)))
                    }
                    if (q.label.isNotEmpty()) {
                        jobs.add(
                            PlotLabelJob(
                                text = q.label,
                                color = col,
                                candidates = aroundCandidates(cx, cy, fs),
                                rank = 1f,
                                size = fs,
                            ),
                        )
                    }
                }
            }
        } else {
            addInk(line.points)
        }
    }

    // 6. Key points busy boxes & labels (rank 0 explicit, rank 4 optional auto)
    val tagMap = mapOf(
        "max" to "极大", "min" to "极小", "root" to "零",
        "inflection" to "拐", "intersection" to "交", "intercept" to "截",
    )
    for (kp in model.keyPoints) {
        val px = xOf(kp.x)
        val py = yOf(kp.y)
        if (!inBox(px, py, 1f)) continue
        val col = if (kp.tone != null) toneResolver(kp.tone, foreground)
        else kp.lineIndex?.let { lineColors.getOrNull(it) } ?: foreground
        busy.add(PlotLabelRect(px - 5f, py - 5f, 10f, 10f))
        val valStr = "(${plotFormatLabel(kp.x, model.xAxis.format)}, ${plotFormatLabel(kp.y, model.yAxis.format)})"
        val autoTag = if (kp.autoKind != null) {
            (listOf(kp.autoKind) + kp.autoExtra).mapNotNull { tagMap[it] }.joinToString("/")
        } else ""
        val text = listOf(kp.label.ifEmpty { autoTag }, if (kp.showValue) valStr else "")
            .filter { it.isNotEmpty() }.joinToString(" ")
        if (text.isNotEmpty()) {
            jobs.add(
                PlotLabelJob(
                    text = text,
                    color = col,
                    candidates = aroundCandidates(px, py, fs),
                    rank = if (kp.autoKind != null) 4f else 0f,
                    size = fs,
                    optional = kp.autoKind != null,
                ),
            )
        }
    }

    // 7. Inline curve labels (rank 1.5)
    val namedCurves = model.lines.withIndex().filter { !it.value.isSeries && it.value.label.isNotEmpty() }
    val inline = legendMode == "inline" || (legendMode == "auto" && namedCurves.size <= 4)
    if (inline) {
        for ((idx, line) in namedCurves) {
            val col = lineColors.getOrElse(idx) { accentColor }
            val vis = line.points.filter { q -> q.y != null && inBox(xOf(q.x), yOf(q.y), -fs) }
            val at = ArrayList<PlotLabelCandidate>()
            if (vis.isNotEmpty()) {
                val stride = max(1, vis.size / 36)
                var k = 0
                while (k < vis.size) {
                    val q = vis[vis.lastIndex - k]
                    val qx = xOf(q.x)
                    val qy = yOf(q.y!!)
                    for (dy in floatArrayOf(-fs * 1.15f, fs * 1.2f)) {
                        at.add(PlotLabelCandidate(qx, qy + dy, "middle"))
                        at.add(PlotLabelCandidate(qx + 8f, qy + dy * 0.65f, "start"))
                        at.add(PlotLabelCandidate(qx - 8f, qy + dy * 0.65f, "end"))
                    }
                    k += stride
                }
            }
            jobs.add(
                PlotLabelJob(
                    text = line.label,
                    color = col,
                    candidates = at,
                    rank = 1.5f,
                    size = fs + 1.5f,
                    bold = true,
                    lineIndex = idx,
                ),
            )
        }
    }

    return placePlotLabels(
        jobs = jobs,
        initialBusy = busy,
        ink = ink,
        totalW = layout.width,
        totalH = layout.height,
        marginTop = m.top,
        plotH = h,
        measureText = measureText,
    )
}

// ===================== Canvas Drawing Helpers =====================

private fun mixColor(base: Color, over: Color, alpha: Float): Color {
    val a = alpha.coerceIn(0f, 1f)
    return Color(
        red = base.red * (1f - a) + over.red * a,
        green = base.green * (1f - a) + over.green * a,
        blue = base.blue * (1f - a) + over.blue * a,
        alpha = 1f,
    )
}

private fun plotTint(tone: Any?, palette: SvgPalette, fallback: Color): Color {
    val raw = vizWord(tone)
    if (raw.isEmpty() || raw == "neutral" || raw == "default" || raw == "muted") return fallback
    return toneColor(tone, palette, fallback)
}

private fun plotDashEffect(lineStyle: String, pxScale: Float): PathEffect? = when (lineStyle) {
    "dashed" -> PathEffect.dashPathEffect(floatArrayOf(6f * pxScale, 4f * pxScale))
    "dotted" -> PathEffect.dashPathEffect(floatArrayOf(1.5f * pxScale, 4f * pxScale))
    else -> null
}

private fun drawPlotMathText(
    canvas: android.graphics.Canvas,
    raw: String,
    xPx: Float,
    yPx: Float,
    anchor: String,
    fontSizePx: Float,
    fillColor: Color,
    bold: Boolean = false,
    italic: Boolean = false,
    haloColor: Color? = null,
    haloWidthPx: Float = 0f,
) {
    val runs = parsePlotMathRuns(raw)
    if (runs.isEmpty()) return
    val tfStyle = when {
        bold && italic -> Typeface.BOLD_ITALIC
        bold -> Typeface.BOLD
        italic -> Typeface.ITALIC
        else -> Typeface.NORMAL
    }
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, tfStyle)
        textAlign = Paint.Align.LEFT
    }
    val widths = FloatArray(runs.size)
    var totalW = 0f
    for (i in runs.indices) {
        val r = runs[i]
        paint.textSize = if (r.script != 0) fontSizePx * 0.74f else fontSizePx
        val w = paint.measureText(r.text)
        widths[i] = w
        totalW += w
    }
    val startX = when (anchor) {
        "middle" -> xPx - totalW / 2f
        "end" -> xPx - totalW
        else -> xPx
    }

    fun emitPass() {
        var curX = startX
        for (i in runs.indices) {
            val r = runs[i]
            val runSize = if (r.script != 0) fontSizePx * 0.74f else fontSizePx
            val dy = when (r.script) {
                1 -> -fontSizePx * 0.36f
                -1 -> fontSizePx * 0.20f
                else -> 0f
            }
            paint.textSize = runSize
            canvas.drawText(r.text, curX, yPx + dy, paint)
            curX += widths[i]
        }
    }

    if (haloColor != null && haloWidthPx > 0f) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = haloWidthPx
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = haloColor.toArgb()
        emitPass()
    }
    paint.style = Paint.Style.FILL
    paint.color = fillColor.toArgb()
    emitPass()
}

private fun DrawScope.drawPlotMarker(
    kind: String,
    cx: Float,
    cy: Float,
    color: Color,
    radiusDp: Float,
    surfaceColor: Color,
    pxScale: Float,
) {
    val r = radiusDp * pxScale
    when (kind) {
        "none" -> return
        "cross" -> {
            val sw = 2f * pxScale
            drawLine(color, Offset(cx - r, cy - r), Offset(cx + r, cy + r), sw, cap = StrokeCap.Round)
            drawLine(color, Offset(cx + r, cy - r), Offset(cx - r, cy + r), sw, cap = StrokeCap.Round)
        }
        "diamond" -> {
            val d = r + pxScale
            val path = Path().apply {
                moveTo(cx, cy - d)
                lineTo(cx + d, cy)
                lineTo(cx, cy + d)
                lineTo(cx - d, cy)
                close()
            }
            drawPath(path, color)
            drawPath(path, surfaceColor, style = Stroke(width = 1.2f * pxScale))
        }
        "square" -> {
            val topLeft = Offset(cx - r, cy - r)
            val sz = Size(r * 2f, r * 2f)
            val cr = CornerRadius(pxScale, pxScale)
            drawRoundRect(color, topLeft, sz, cr)
            drawRoundRect(surfaceColor, topLeft, sz, cr, style = Stroke(width = pxScale))
        }
        "open" -> {
            drawCircle(surfaceColor, r, Offset(cx, cy))
            drawCircle(color, r, Offset(cx, cy), style = Stroke(width = 1.9f * pxScale))
        }
        else -> {
            drawCircle(color, r, Offset(cx, cy))
            drawCircle(surfaceColor, r, Offset(cx, cy), style = Stroke(width = 1.2f * pxScale))
        }
    }
}

private fun DrawScope.drawPlotArrowHead(
    tipX: Float,
    tipY: Float,
    fromX: Float,
    fromY: Float,
    color: Color,
    pxScale: Float,
) {
    val head = arrowHeadPoints(VizPoint(tipX, tipY), VizPoint(fromX, fromY), "filled")
    if (head.points.size < 3) return
    val path = Path().apply {
        moveTo(head.points[0].x * pxScale, head.points[0].y * pxScale)
        for (i in 1 until head.points.size) {
            lineTo(head.points[i].x * pxScale, head.points[i].y * pxScale)
        }
        close()
    }
    drawPath(path, color)
}

private fun DrawScope.drawPlotHatch(
    clipShape: Path,
    minX: Float,
    minY: Float,
    maxX: Float,
    maxY: Float,
    color: Color,
    pxScale: Float,
) {
    val hBox = max(1f, maxY - minY)
    val step = 7f * sqrt(2f) * pxScale
    val sw = 1.6f * pxScale
    val strokeColor = color.copy(alpha = 0.55f)
    clipPath(clipShape) {
        var d = minX
        val end = maxX + hBox
        while (d <= end) {
            drawLine(strokeColor, Offset(d, minY), Offset(d - hBox, maxY), strokeWidth = sw)
            d += step
        }
    }
}

private fun DrawScope.strokePlotPolyline(
    pts: List<PlotPoint>,
    xPx: (Double) -> Float,
    yPx: (Double) -> Float,
    color: Color,
    strokeWidthPx: Float,
    pathEffect: PathEffect?,
) {
    var path: Path? = null
    var hasSegment = false
    fun flush() {
        val p = path ?: return
        if (hasSegment) {
            drawPath(
                path = p,
                color = color,
                style = Stroke(
                    width = strokeWidthPx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                    pathEffect = pathEffect,
                ),
            )
        }
        path = null
        hasSegment = false
    }
    for (q in pts) {
        val qy = q.y
        if (qy == null) {
            flush()
            continue
        }
        val px = xPx(q.x)
        val py = yPx(qy)
        if (path == null) {
            path = Path().apply { moveTo(px, py) }
        } else {
            path!!.lineTo(px, py)
            hasSegment = true
        }
    }
    flush()
}

// ===================== Compose Renderer =====================

private data class PlotLegendItem(
    val color: Color,
    val text: String,
    val isMarkerSwatch: Boolean,
    val markerKind: String,
    val lineStyle: String,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RenderPlot(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val palette = ctx.palette
    val densityObj = LocalDensity.current
    val fontScale = densityObj.fontScale.coerceIn(0.8f, 1.8f)
    val layoutKey = plotLayoutKey(props)

    var probe by remember(node.pos) { mutableStateOf<Double?>(null) }
    val fitFn = props["fit"] as? RikkaUiExpr.PureArrow
    val showTangent = props["tangent"] == true
    val titleText = remember(props["title"]) {
        props["title"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }
    val legendMode = remember(props["legend"]) {
        vizPick(props["legend"], PLOT_LEGEND_MODES, PLOT_LEGEND_ALIAS, "auto")
    }
    val gridMode = remember(props["grid"]) {
        if (props["grid"] == false) "none" else vizPick(props["grid"], PLOT_GRID_MODES, PLOT_GRID_ALIAS, "both")
    }

    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val availWidthDp = if (maxWidth.value.isFinite() && maxWidth.value > 0f) maxWidth.value else 340f
        val layout = remember(layoutKey, availWidthDp, fontScale) {
            computePlotLayout(props, availWidthDp, fontScale)
        } ?: return@BoxWithConstraints DiagramFallback(props, ctx)

        val model = layout.model
        val lineColors = remember(model, palette) {
            val seriesCount = model.lines.count { it.isSeries }
            var seriesSlot = 0
            model.lines.map { line ->
                val slot = if (line.isSeries) {
                    seriesSlot++
                } else {
                    seriesCount + (line.curveIndex ?: seriesSlot++)
                }
                plotTint(line.color, palette, palette.chartColors[slot % palette.chartColors.size])
            }
        }

        val placement = remember(layout, lineColors, legendMode, palette) {
            computePlotLabelPlacement(
                layout = layout,
                lineColors = lineColors,
                legendMode = legendMode,
                accentColor = palette.accent,
                infoColor = palette.info,
                dangerColor = palette.danger,
                mutedForeground = palette.mutedForeground,
                foreground = palette.foreground,
                toneResolver = { tone, fb -> plotTint(tone, palette, fb) },
            )
        }

        val jumpDots = remember(layout) {
            val out = ArrayList<PlotJumpDot>()
            model.lines.forEachIndexed { idx, line ->
                val call = line.call ?: return@forEachIndexed
                for (j in line.jumps) {
                    val k = line.points.indexOfFirst { it.y == null && abs(it.x - j) < 1e-12 }
                    if (k < 0) continue
                    val valAt = try {
                        RikkaUiExpr.withFreshStepBudget { call(round(j * 1e6) / 1e6) }
                    } catch (_: Throwable) { null }
                    for (neighbor in listOfNotNull(line.points.getOrNull(k - 1), line.points.getOrNull(k + 1))) {
                        val ny = neighbor.y ?: continue
                        val solid = valAt != null && abs(ny - valAt) < 1e-6 * (1.0 + abs(valAt))
                        out.add(PlotJumpDot(neighbor.x, ny, solid, idx))
                    }
                }
            }
            out
        }

        fun applyProbeFit(rawX: Double): Double {
            val clamped = rawX.coerceIn(model.x.low, model.x.high)
            if (fitFn == null) return clamped
            val r0 = evalNumericFit(fitFn, clamped)
            if (r0.errored) return clamped
            if (r0.ok) return r0.value!!.coerceIn(model.x.low, model.x.high)
            val f0 = model.x.fractionDouble(clamped)
            for (k in 1..64) {
                for (dir in intArrayOf(-1, 1)) {
                    val fk = (f0 + dir * k / 128.0).coerceIn(0.0, 1.0)
                    val vk = model.x.valueAt(fk)
                    val rk = evalNumericFit(fitFn, vk)
                    if (rk.errored) return clamped
                    if (rk.ok) return rk.value!!.coerceIn(model.x.low, model.x.high)
                }
            }
            return probe ?: clamped
        }

        val interactive = props["interactive"] != false && model.lines.any { it.kind == "fn" || it.isSeries }
        val selected = if (interactive) (props["x"].coordinate() ?: probe)?.coerceIn(model.x.low, model.x.high) else null
        val probeRows = remember(model, selected) {
            if (selected != null) probePlotAt(model, selected) else emptyList()
        }
        val tangentSlopes = remember(model, selected, probeRows, showTangent) {
            if (!showTangent || selected == null || model.x.log || model.y.log) emptyMap()
            else probeRows.mapNotNull { row ->
                if (row.line.kind == "fn" && row.y != null) {
                    slopePlotAt(row.line, model, selected)?.let { row.lineIndex to it }
                } else null
            }.toMap()
        }

        val legendItems = remember(model, lineColors, legendMode, placement) {
            if (legendMode == "none") return@remember emptyList<PlotLegendItem>()
            val out = ArrayList<PlotLegendItem>()
            model.lines.forEachIndexed { idx, line ->
                if (line.isSeries && (line.label.isNotEmpty() || line.fitEq != null)) {
                    val extra = line.fitEq?.let { eq ->
                        val r2Str = String.format(Locale.ROOT, "%.4f", line.fitR2 ?: 1.0).replace(Regex("^1\\.0000$"), "1")
                        "$eq，R² = $r2Str"
                    }.orEmpty()
                    val text = listOf(line.label, extra).filter { it.isNotEmpty() }.joinToString("：")
                    val isMarker = line.mode == "points" || line.mode == "bars"
                    out.add(
                        PlotLegendItem(
                            color = lineColors[idx],
                            text = text,
                            isMarkerSwatch = isMarker,
                            markerKind = if (line.mode == "bars") "square" else line.marker,
                            lineStyle = line.lineStyle,
                        ),
                    )
                }
            }
            val namedCurves = model.lines.withIndex().filter { !it.value.isSeries && it.value.label.isNotEmpty() }
            val inline = legendMode == "inline" || (legendMode == "auto" && namedCurves.size <= 4)
            val legendCurves = if (inline) namedCurves.filter { it.index in placement.droppedLineIndices } else namedCurves
            for ((idx, line) in legendCurves) {
                out.add(
                    PlotLegendItem(
                        color = lineColors[idx],
                        text = line.label,
                        isMarkerSwatch = false,
                        markerKind = "solid",
                        lineStyle = line.lineStyle,
                    ),
                )
            }
            out
        }

        val a11yDesc = remember(props["alt"], model) {
            props["alt"]?.toString()?.takeIf { it.isNotBlank() }
                ?: model.lines.map { plainPlotMath(it.label) }.filter { it.isNotEmpty() }.joinToString("、").ifEmpty { "plot" }
        }

        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (titleText != null) {
                Text(
                    text = buildPlotMathAnnotatedString(titleText, 13.5f),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.foreground,
                )
            }

            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(layout.height.dp)
                    .semantics { contentDescription = a11yDesc }
                    .then(
                        if (!interactive) Modifier
                        else Modifier
                            .pointerInput(model.x, layout.width, layout.margins.left, layout.plotW, fitFn, node, ctx.scope) {
                                detectTapGestures { offset ->
                                    val pxScale = size.width / layout.width.coerceAtLeast(1f)
                                    val mLeftPx = layout.margins.left * pxScale
                                    val plotWPx = (layout.plotW * pxScale).coerceAtLeast(1f)
                                    val frac = ((offset.x - mLeftPx) / plotWPx).coerceIn(0f, 1f)
                                    val fitted = applyProbeFit(model.x.value(frac))
                                    probe = fitted
                                    emitDiagramValue(node, ctx, "x", fitted)
                                }
                            }
                            .pointerInput(model.x, layout.width, layout.margins.left, layout.plotW, fitFn, node, ctx.scope) {
                                detectHorizontalDragGestures(
                                    onDragStart = { ctx.isDraggingControl.value = true },
                                    onDragEnd = { ctx.isDraggingControl.value = false },
                                    onDragCancel = { ctx.isDraggingControl.value = false },
                                    onHorizontalDrag = { change, _ ->
                                        val pxScale = size.width / layout.width.coerceAtLeast(1f)
                                        val mLeftPx = layout.margins.left * pxScale
                                        val plotWPx = (layout.plotW * pxScale).coerceAtLeast(1f)
                                        val frac = ((change.position.x - mLeftPx) / plotWPx).coerceIn(0f, 1f)
                                        val fitted = applyProbeFit(model.x.value(frac))
                                        probe = fitted
                                        emitDiagramValue(node, ctx, "x", fitted)
                                    },
                                )
                            },
                    ),
            ) {
                val pxScale = size.width / layout.width.coerceAtLeast(1f)
                val m = layout.margins
                val plotW = layout.plotW
                val plotH = layout.plotH
                val fs = layout.fontSize

                fun lx(v: Double) = m.left + model.x.fraction(v) * plotW
                fun ly(v: Double) = m.top + (1f - model.y.fraction(v)) * plotH
                fun xPx(v: Double) = lx(v) * pxScale
                fun yPx(v: Double) = ly(v) * pxScale
                fun inPlotBox(px: Float, py: Float, padDp: Float) =
                    px >= (m.left - padDp) * pxScale && px <= (m.left + plotW + padDp) * pxScale &&
                        py >= (m.top - padDp) * pxScale && py <= (m.top + plotH + padDp) * pxScale

                val clipL = m.left * pxScale
                val clipT = m.top * pxScale
                val clipR = (m.left + plotW) * pxScale
                val clipB = (m.top + plotH) * pxScale

                // --- 1. Grid
                if (gridMode != "none") {
                    val minorX = gridMode == "minor" || (model.x.log && gridMode != "y")
                    val minorY = gridMode == "minor" || (model.y.log && gridMode != "x")
                    val minorColor = palette.mutedForeground.copy(alpha = 0.09f)
                    val majorColor = palette.mutedForeground.copy(alpha = 0.20f)
                    val gw = 1f * pxScale
                    if (minorX) for (t in layout.xTicks.minor) {
                        val x = xPx(t.value)
                        drawLine(minorColor, Offset(x, clipT), Offset(x, clipB), gw)
                    }
                    if (minorY) for (t in layout.yTicks.minor) {
                        val y = yPx(t.value)
                        drawLine(minorColor, Offset(clipL, y), Offset(clipR, y), gw)
                    }
                    if (gridMode != "y") for (t in layout.xTicks.major) {
                        val x = xPx(t.value)
                        drawLine(majorColor, Offset(x, clipT), Offset(x, clipB), gw)
                    }
                    if (gridMode != "x") for (t in layout.yTicks.major) {
                        val y = yPx(t.value)
                        drawLine(majorColor, Offset(clipL, y), Offset(clipR, y), gw)
                    }
                }

                // --- 2. Clipped plot content: bands, areas, guides, series, curves, jump dots
                clipRect(left = clipL, top = clipT, right = clipR, bottom = clipB) {
                    // Bands
                    for (band in model.bands) {
                        val baseColor = plotTint(band.tone, palette, palette.info)
                        val fill = baseColor.copy(alpha = if (ctx.dark) 0.16f else 0.10f)
                        if (band.axis == "x") {
                            val x0 = xPx(band.low)
                            val x1 = xPx(band.high)
                            drawRect(fill, Offset(x0, clipT), Size((x1 - x0).coerceAtLeast(1f), clipB - clipT))
                        } else {
                            val y0 = yPx(band.high)
                            val y1 = yPx(band.low)
                            drawRect(fill, Offset(clipL, y0), Size(clipR - clipL, (y1 - y0).coerceAtLeast(1f)))
                        }
                    }

                    // Shaded areas
                    val edgeDash = PathEffect.dashPathEffect(floatArrayOf(4f * pxScale, 3f * pxScale))
                    for (area in model.areas) {
                        val baseColor = if (area.tone != null) plotTint(area.tone, palette, palette.accent)
                        else area.lineIndex?.let { lineColors.getOrNull(it) } ?: palette.accent
                        val solidFill = baseColor.copy(alpha = if (ctx.dark) 0.30f else 0.20f)
                        for (strip in area.strips) {
                            if (strip.size < 2) continue
                            var minX = Float.POSITIVE_INFINITY
                            var maxX = Float.NEGATIVE_INFINITY
                            var minY = Float.POSITIVE_INFINITY
                            var maxY = Float.NEGATIVE_INFINITY
                            val path = Path().apply {
                                val fx = xPx(strip.first().x)
                                val fy = yPx(strip.first().topY)
                                moveTo(fx, fy)
                                for (s in strip) {
                                    val sx = xPx(s.x); val sy = yPx(s.topY)
                                    lineTo(sx, sy)
                                    if (sx < minX) minX = sx; if (sx > maxX) maxX = sx
                                    if (sy < minY) minY = sy; if (sy > maxY) maxY = sy
                                }
                                for (s in strip.asReversed()) {
                                    val sx = xPx(s.x); val sy = yPx(s.bottomY)
                                    lineTo(sx, sy)
                                    if (sy < minY) minY = sy; if (sy > maxY) maxY = sy
                                }
                                close()
                            }
                            if (area.pattern == "hatch") {
                                drawPlotHatch(
                                    clipShape = path,
                                    minX = minX.coerceIn(clipL, clipR),
                                    minY = minY.coerceIn(clipT, clipB),
                                    maxX = maxX.coerceIn(clipL, clipR),
                                    maxY = maxY.coerceIn(clipT, clipB),
                                    color = baseColor,
                                    pxScale = pxScale,
                                )
                            } else {
                                drawPath(path, solidFill)
                            }
                            if (area.edges) {
                                for (q in listOf(strip.first(), strip.last())) {
                                    val ex = xPx(q.x)
                                    drawLine(
                                        color = baseColor,
                                        start = Offset(ex, yPx(q.topY)),
                                        end = Offset(ex, yPx(q.bottomY)),
                                        strokeWidth = 1.2f * pxScale,
                                        pathEffect = edgeDash,
                                    )
                                }
                            }
                        }
                    }

                    // Asymptotes & reference lines
                    for (g in model.guides) {
                        val gc = plotTint(g.tone, palette, if (g.kind == "asymptote") palette.danger else palette.mutedForeground).copy(alpha = 0.90f)
                        val sw = (if (g.lineStyle == "thick") 2.6f else if (g.kind == "asymptote") 1.3f else 1.4f) * pxScale
                        val effect = plotDashEffect(g.lineStyle, pxScale)
                        if (g.x != null) {
                            val gx = xPx(g.x)
                            drawLine(gc, Offset(gx, clipT), Offset(gx, clipB), sw, pathEffect = effect)
                        } else {
                            val pts = g.points ?: run {
                                val sl = g.slope ?: 0.0
                                val b = g.intercept ?: 0.0
                                (0..40).map { k ->
                                    val xv = model.x.valueAt(k / 40.0)
                                    PlotPoint(xv, sl * xv + b)
                                }
                            }
                            strokePlotPolyline(pts, ::xPx, ::yPx, gc, sw, effect)
                        }
                    }

                    // Series
                    val barSets = model.lines.withIndex().filter { it.value.isSeries && it.value.mode == "bars" }
                    val fitDash = plotDashEffect("dashed", pxScale)
                    model.lines.forEachIndexed { idx, line ->
                        val col = lineColors[idx]
                        if (line.isSeries) {
                            val fitFnLine = line.fitFn
                            if (fitFnLine != null && line.points.isNotEmpty()) {
                                val lo = line.points.minOf { it.x }
                                val hi = line.points.maxOf { it.x }
                                val fitPts = (0..80).map { k ->
                                    val v = lo + (hi - lo) * k / 80.0
                                    PlotPoint(v, fitFnLine(v))
                                }
                                strokePlotPolyline(fitPts, ::xPx, ::yPx, col, 1.8f * pxScale, fitDash)
                            }
                            if (line.mode == "bars") {
                                val xs = line.points.map { lx(it.x) }.sorted()
                                var gap = if (xs.size > 1) Float.POSITIVE_INFINITY else plotW * 0.3f
                                for (k in 1 until xs.size) {
                                    val diff = xs[k] - xs[k - 1]
                                    if (diff > 0f && diff < gap) gap = diff
                                }
                                if (!gap.isFinite()) gap = plotW * 0.3f
                                val bw = max(2f, (gap * 0.76f) / barSets.size.coerceAtLeast(1))
                                val barSlot = barSets.indexOfFirst { it.index == idx }.coerceAtLeast(0)
                                val off = (barSlot - (barSets.size - 1) / 2f) * bw
                                val baseY = yPx(if (model.y.log) model.y.low else 0.0)
                                val barFill = col.copy(alpha = 0.72f)
                                val cr = CornerRadius(1.5f * pxScale, 1.5f * pxScale)
                                for (q in line.points) {
                                    val qy = q.y ?: continue
                                    val py = yPx(qy)
                                    val rx = (lx(q.x) + off - bw / 2f + 0.5f) * pxScale
                                    val rw = max(1f, (bw - 1f) * pxScale)
                                    drawRoundRect(
                                        color = barFill,
                                        topLeft = Offset(rx, min(baseY, py)),
                                        size = Size(rw, abs(baseY - py)),
                                        cornerRadius = cr,
                                    )
                                }
                            } else {
                                val sorted = line.points.sortedBy { it.x }
                                val sw = (if (line.lineStyle == "thick") 3.2f else 2.1f) * pxScale
                                val effect = plotDashEffect(line.lineStyle, pxScale)
                                if (line.mode == "step") {
                                    val stepPts = ArrayList<PlotPoint>(sorted.size * 2)
                                    sorted.forEachIndexed { k, q ->
                                        if (k > 0 && q.y != null && sorted[k - 1].y != null) {
                                            stepPts.add(PlotPoint(q.x, sorted[k - 1].y))
                                        }
                                        stepPts.add(q)
                                    }
                                    strokePlotPolyline(stepPts, ::xPx, ::yPx, col, sw, effect)
                                } else if (line.mode != "points") {
                                    strokePlotPolyline(sorted, ::xPx, ::yPx, col, sw, effect)
                                }
                                for (q in line.points) {
                                    val qy = q.y ?: continue
                                    val cx = xPx(q.x)
                                    val cy = yPx(qy)
                                    if (q.errLow != null && q.errHigh != null) {
                                        val y0 = yPx(qy - q.errLow)
                                        val y1 = yPx(qy + q.errHigh)
                                        val cap = 4f * pxScale
                                        val esw = 1.3f * pxScale
                                        drawLine(col, Offset(cx, y0), Offset(cx, y1), esw)
                                        drawLine(col, Offset(cx - cap, y0), Offset(cx + cap, y0), esw)
                                        drawLine(col, Offset(cx - cap, y1), Offset(cx + cap, y1), esw)
                                    }
                                    if (line.mode != "line" && line.mode != "step") {
                                        drawPlotMarker(line.marker, cx, cy, col, 3.2f, palette.surface, pxScale)
                                    }
                                }
                            }
                        } else {
                            // Function / parametric curve
                            val sw = (if (line.lineStyle == "thick") 3.2f else 2.1f) * pxScale
                            val effect = plotDashEffect(line.lineStyle, pxScale)
                            strokePlotPolyline(line.points, ::xPx, ::yPx, col, sw, effect)
                        }
                    }

                    // Jump discontinuity open/closed endpoint dots
                    for (dot in jumpDots) {
                        val px = xPx(dot.x)
                        val py = yPx(dot.y)
                        if (inPlotBox(px, py, 0f)) {
                            drawPlotMarker(
                                kind = if (dot.solid) "solid" else "open",
                                cx = px,
                                cy = py,
                                color = lineColors[dot.lineIndex],
                                radiusDp = 3.4f,
                                surfaceColor = palette.surface,
                                pxScale = pxScale,
                            )
                        }
                    }

                    // Clipped tangent lines when probe active
                    if (selected != null && tangentSlopes.isNotEmpty()) {
                        val ySpan = model.y.high - model.y.low
                        if (ySpan > 0.0 && ySpan.isFinite()) {
                            val tanDash = PathEffect.dashPathEffect(floatArrayOf(7f * pxScale, 4f * pxScale))
                            val yLoExt = model.y.low - ySpan
                            val yHiExt = model.y.high + ySpan
                            for (row in probeRows) {
                                val k = tangentSlopes[row.lineIndex] ?: continue
                                val ry = row.y ?: continue
                                var x0 = model.x.low
                                var x1 = model.x.high
                                if (k > 1e-12) {
                                    x0 = max(x0, selected + (yLoExt - ry) / k)
                                    x1 = min(x1, selected + (yHiExt - ry) / k)
                                } else if (k < -1e-12) {
                                    x0 = max(x0, selected + (yHiExt - ry) / k)
                                    x1 = min(x1, selected + (yLoExt - ry) / k)
                                }
                                if (x1 <= x0) continue
                                val y0 = ry + k * (x0 - selected)
                                val y1 = ry + k * (x1 - selected)
                                val py0 = (m.top + (1f - ((y0 - model.y.low) / ySpan).toFloat()) * plotH) * pxScale
                                val py1 = (m.top + (1f - ((y1 - model.y.low) / ySpan).toFloat()) * plotH) * pxScale
                                drawLine(
                                    color = lineColors[row.lineIndex],
                                    start = Offset(xPx(x0), py0),
                                    end = Offset(xPx(x1), py1),
                                    strokeWidth = 1.4f * pxScale,
                                    pathEffect = tanDash,
                                )
                            }
                        }
                    }
                }

                // --- 3. Axes & ticks
                val axisColor = mixColor(palette.surface, palette.foreground, 0.72f)
                val axisW = 1.3f * pxScale
                if (layout.cross) {
                    val ox = lx(0.0)
                    val oy = ly(0.0)
                    val oxPx = ox * pxScale
                    val oyPx = oy * pxScale
                    drawLine(axisColor, Offset((m.left - 4f) * pxScale, oyPx), Offset((m.left + plotW + 6f) * pxScale, oyPx), axisW)
                    drawLine(axisColor, Offset(oxPx, (m.top + plotH + 4f) * pxScale), Offset(oxPx, (m.top - 6f) * pxScale), axisW)
                    drawPlotArrowHead(m.left + plotW + 11f, oy, 0f, oy, axisColor, pxScale)
                    drawPlotArrowHead(ox, m.top - 11f, ox, layout.height, axisColor, pxScale)

                    val below = oy + fs * 1.25f < layout.height - 1f
                    val leftSide = ox > 26f * fontScale
                    for (t in layout.xTicks.major) {
                        val tx = lx(t.value)
                        if (abs(tx - ox) < 2f) continue
                        drawLine(axisColor, Offset(tx * pxScale, (oy - 3f) * pxScale), Offset(tx * pxScale, (oy + 3f) * pxScale), 1f * pxScale)
                    }
                    for (t in layout.yTicks.major) {
                        val ty = ly(t.value)
                        if (abs(ty - oy) < 2f) continue
                        drawLine(axisColor, Offset((ox - 3f) * pxScale, ty * pxScale), Offset((ox + 3f) * pxScale, ty * pxScale), 1f * pxScale)
                    }
                    drawIntoCanvas { canvas ->
                        val nc = canvas.nativeCanvas
                        val haloW = 3f * pxScale
                        for (t in layout.xTicks.major) {
                            val txRaw = lx(t.value)
                            if (abs(txRaw - ox) < 2f) continue
                            val half = measurePlotMathWidth(t.label, fs, false) / 2f
                            val tx = txRaw.coerceIn(half + 1f, max(half + 1f, layout.width - half - 1f))
                            drawPlotMathText(
                                canvas = nc,
                                raw = t.label,
                                xPx = tx * pxScale,
                                yPx = (if (below) oy + fs * 1.2f else oy - 6f) * pxScale,
                                anchor = "middle",
                                fontSizePx = fs * pxScale,
                                fillColor = palette.mutedForeground,
                                haloColor = palette.surface,
                                haloWidthPx = haloW,
                            )
                        }
                        for (t in layout.yTicks.major) {
                            val ty = ly(t.value)
                            if (abs(ty - oy) < 2f) continue
                            drawPlotMathText(
                                canvas = nc,
                                raw = t.label,
                                xPx = (if (leftSide) ox - 6f else ox + 6f) * pxScale,
                                yPx = (ty + fs * 0.35f) * pxScale,
                                anchor = if (leftSide) "end" else "start",
                                fontSizePx = fs * pxScale,
                                fillColor = palette.mutedForeground,
                                haloColor = palette.surface,
                                haloWidthPx = haloW,
                            )
                        }
                        drawPlotMathText(
                            canvas = nc,
                            raw = "0",
                            xPx = (if (leftSide) ox - 5f else ox + 5f) * pxScale,
                            yPx = (if (below) oy + fs * 1.2f else oy - 5f) * pxScale,
                            anchor = if (leftSide) "end" else "start",
                            fontSizePx = fs * pxScale,
                            fillColor = palette.mutedForeground,
                            haloColor = palette.surface,
                            haloWidthPx = haloW,
                        )
                        val xt = layout.xTitle.ifEmpty { "x" }
                        val yt = layout.yTitle.ifEmpty { "y" }
                        val xy = if (oy - 8f > fs) oy - 8f else oy + fs * 2.4f
                        drawPlotMathText(
                            canvas = nc,
                            raw = xt,
                            xPx = (layout.width - 2f) * pxScale,
                            yPx = xy * pxScale,
                            anchor = "end",
                            fontSizePx = (fs + 1f) * pxScale,
                            fillColor = palette.foreground,
                            bold = true,
                            italic = layout.xTitle.isEmpty(),
                        )
                        val yw = measurePlotMathWidth(yt, fs + 1f, true)
                        val yRight = ox + 9f + yw < layout.width
                        drawPlotMathText(
                            canvas = nc,
                            raw = yt,
                            xPx = (if (yRight) ox + 9f else ox - 9f) * pxScale,
                            yPx = fs * pxScale,
                            anchor = if (yRight) "start" else "end",
                            fontSizePx = (fs + 1f) * pxScale,
                            fillColor = palette.foreground,
                            bold = true,
                            italic = layout.yTitle.isEmpty(),
                        )
                    }
                } else if (!layout.bare) {
                    val framePath = Path().apply {
                        moveTo(clipL, clipT)
                        lineTo(clipL, clipB)
                        lineTo(clipR, clipB)
                    }
                    drawPath(framePath, axisColor, style = Stroke(width = axisW))
                    if (!model.x.log && model.x.low < 0.0 && model.x.high > 0.0) {
                        val zx = xPx(0.0)
                        drawLine(axisColor.copy(alpha = 0.5f), Offset(zx, clipT), Offset(zx, clipB), 1f * pxScale)
                    }
                    if (!model.y.log && model.y.low < 0.0 && model.y.high > 0.0) {
                        val zy = yPx(0.0)
                        drawLine(axisColor.copy(alpha = 0.5f), Offset(clipL, zy), Offset(clipR, zy), 1f * pxScale)
                    }
                    for (t in layout.xTicks.major) {
                        val tx = xPx(t.value)
                        drawLine(axisColor, Offset(tx, clipB), Offset(tx, clipB + 4f * pxScale), 1f * pxScale)
                    }
                    for (t in layout.yTicks.major) {
                        val ty = yPx(t.value)
                        drawLine(axisColor, Offset(clipL - 4f * pxScale, ty), Offset(clipL, ty), 1f * pxScale)
                    }
                    drawIntoCanvas { canvas ->
                        val nc = canvas.nativeCanvas
                        var prevRight = Float.NEGATIVE_INFINITY
                        for (t in layout.xTicks.major) {
                            val half = measurePlotMathWidth(t.label, fs, false) / 2f
                            val tx = lx(t.value).coerceIn(half + 1f, max(half + 1f, layout.width - half - 1f))
                            if (tx - half < prevRight + 4f) continue
                            prevRight = tx + half
                            drawPlotMathText(
                                canvas = nc,
                                raw = t.label,
                                xPx = tx * pxScale,
                                yPx = (m.top + plotH + 5f + fs) * pxScale,
                                anchor = "middle",
                                fontSizePx = fs * pxScale,
                                fillColor = palette.mutedForeground,
                            )
                        }
                        for (t in layout.yTicks.major) {
                            drawPlotMathText(
                                canvas = nc,
                                raw = t.label,
                                xPx = (m.left - 6f) * pxScale,
                                yPx = (ly(t.value) + fs * 0.35f) * pxScale,
                                anchor = "end",
                                fontSizePx = fs * pxScale,
                                fillColor = palette.mutedForeground,
                            )
                        }
                        if (layout.xTitle.isNotEmpty()) {
                            drawPlotMathText(
                                canvas = nc,
                                raw = layout.xTitle,
                                xPx = (m.left + plotW / 2f) * pxScale,
                                yPx = (layout.height - 3f) * pxScale,
                                anchor = "middle",
                                fontSizePx = (fs + 0.5f) * pxScale,
                                fillColor = palette.foreground,
                                bold = true,
                            )
                        }
                        if (layout.yTitle.isNotEmpty()) {
                            nc.save()
                            nc.translate((fs + 0.5f) * pxScale, (m.top + plotH / 2f) * pxScale)
                            nc.rotate(-90f)
                            drawPlotMathText(
                                canvas = nc,
                                raw = layout.yTitle,
                                xPx = 0f,
                                yPx = 0f,
                                anchor = "middle",
                                fontSizePx = (fs + 0.5f) * pxScale,
                                fillColor = palette.foreground,
                                bold = true,
                            )
                            nc.restore()
                        }
                    }
                }

                // --- 4. Key points (markers + coordinate guide lines)
                val kpDash = PathEffect.dashPathEffect(floatArrayOf(3f * pxScale, 3f * pxScale))
                for (kp in model.keyPoints) {
                    val px = xPx(kp.x)
                    val py = yPx(kp.y)
                    if (!inPlotBox(px, py, 1f)) continue
                    val col = if (kp.tone != null) plotTint(kp.tone, palette, palette.foreground)
                    else kp.lineIndex?.let { lineColors.getOrNull(it) } ?: palette.foreground
                    if (kp.guides) {
                        val ax = if (layout.cross) xPx(0.0) else clipL
                        val ay = if (layout.cross) yPx(0.0) else clipB
                        val gPath = Path().apply {
                            moveTo(ax, py)
                            lineTo(px, py)
                            lineTo(px, ay)
                        }
                        drawPath(gPath, col.copy(alpha = 0.8f), style = Stroke(width = 1f * pxScale, pathEffect = kpDash))
                    }
                    if (kp.marker != "none") {
                        drawPlotMarker(kp.marker, px, py, col, 4f, palette.surface, pxScale)
                    }
                }

                // --- 5. Placed collision-free on-canvas labels with surface halo
                drawIntoCanvas { canvas ->
                    val nc = canvas.nativeCanvas
                    val haloW = 3.6f * pxScale
                    for (pl in placement.placed) {
                        val job = pl.job
                        val r = pl.rect
                        drawPlotMathText(
                            canvas = nc,
                            raw = job.text,
                            xPx = (r.x + 2f) * pxScale,
                            yPx = (r.y + 1f + job.size * 0.98f) * pxScale,
                            anchor = "start",
                            fontSizePx = job.size * pxScale,
                            fillColor = mixColor(job.color, palette.foreground, 0.12f),
                            bold = job.bold,
                            haloColor = palette.surface,
                            haloWidthPx = haloW,
                        )
                    }
                }

                // --- 6. Probe crosshair & open highlight circles
                if (selected != null) {
                    val sxPx = xPx(selected)
                    drawLine(
                        color = palette.foreground.copy(alpha = 0.45f),
                        start = Offset(sxPx, clipT),
                        end = Offset(sxPx, clipB),
                        strokeWidth = 1f * pxScale,
                        pathEffect = kpDash,
                    )
                    for (row in probeRows) {
                        val ry = row.y ?: continue
                        val rxPx = xPx(row.x)
                        val ryPx = yPx(ry)
                        if (inPlotBox(rxPx, ryPx, 1f)) {
                            drawPlotMarker("open", rxPx, ryPx, lineColors[row.lineIndex], 4.4f, palette.surface, pxScale)
                        }
                    }
                }
            }

            // --- Legend (below or auto-demoted inline labels + series/fits)
            if (legendItems.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (item in legendItems) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Canvas(Modifier.size(16.dp, 10.dp)) {
                                val s = size.width / 16f
                                if (item.isMarkerSwatch) {
                                    drawPlotMarker(
                                        kind = item.markerKind,
                                        cx = size.width / 2f,
                                        cy = size.height / 2f,
                                        color = item.color,
                                        radiusDp = 3.4f,
                                        surfaceColor = palette.surface,
                                        pxScale = s,
                                    )
                                } else {
                                    drawLine(
                                        color = item.color,
                                        start = Offset(0f, size.height / 2f),
                                        end = Offset(size.width, size.height / 2f),
                                        strokeWidth = 2.4f * s,
                                        pathEffect = plotDashEffect(item.lineStyle, s),
                                    )
                                }
                            }
                            Text(
                                text = buildPlotMathAnnotatedString(item.text, 12f),
                                fontSize = 12.sp,
                                color = palette.foreground,
                            )
                        }
                    }
                }
            }

            // --- Interactive probe readout (or idle prompt)
            if (interactive) {
                if (selected == null) {
                    Text(
                        text = "在图上点按或拖动可读数",
                        fontSize = 12.sp,
                        color = palette.mutedForeground,
                    )
                } else {
                    val xName = if (model.xAxis.label.isNotEmpty() && model.xAxis.label.length <= 8) model.xAxis.label else "x"
                    val xUnit = if (model.xAxis.unit.isNotEmpty()) " ${model.xAxis.unit}" else ""
                    val yUnit = if (model.yAxis.unit.isNotEmpty()) " ${model.yAxis.unit}" else ""
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = buildPlotMathAnnotatedString("$xName = ${plotFormatLabel(selected, model.xAxis.format)}$xUnit", 12f),
                            fontSize = 12.sp,
                            color = palette.foreground,
                            fontWeight = FontWeight.Medium,
                        )
                        for (row in probeRows) {
                            val name = row.line.label.ifEmpty { "y" }
                            val sep = if (row.line.isSeries) "：" else " = "
                            val valStr = when {
                                row.line.isSeries && row.x != selected && row.y != null ->
                                    "(${plotFormatLabel(row.x, model.xAxis.format)}, ${plotFormatLabel(row.y, model.yAxis.format)})"
                                row.y == null -> "无定义"
                                else -> plotFormatLabel(row.y, model.yAxis.format)
                            }
                            val slopeStr = tangentSlopes[row.lineIndex]?.let { k ->
                                "，切线斜率 ${plotFormatLabel(k, "auto")}"
                            }.orEmpty()
                            Text(
                                text = buildPlotMathAnnotatedString("$name$sep$valStr$yUnit$slopeStr", 12f),
                                fontSize = 12.sp,
                                color = lineColors[row.lineIndex],
                            )
                        }
                    }
                }
            }
        }
    }
}
