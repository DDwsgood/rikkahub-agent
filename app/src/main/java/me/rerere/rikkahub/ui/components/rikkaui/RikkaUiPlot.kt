package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

internal data class PlotPoint(val x: Double, val y: Double?)
internal data class PlotLine(val label: String, val color: Any?, val points: List<PlotPoint>)
internal data class PlotRange(val low: Double, val high: Double) {
    fun fraction(v: Double): Float {
        val span = high - low
        if (!v.isFinite() || !span.isFinite() || span <= 0.0) return 0f
        val raw = (v - low) / span
        if (!raw.isFinite()) return 0f
        return raw.coerceIn(-10.0, 11.0).toFloat()
    }

    fun value(fraction: Float): Double {
        if (!fraction.isFinite()) return low
        val v = low + fraction * (high - low)
        return if (v.isFinite()) v else low
    }
}
internal data class PlotModel(val x: PlotRange, val y: PlotRange, val lines: List<PlotLine>)

private fun Any?.coordinate() = (this as? Number)?.toDouble()?.takeIf { it.isFinite() && abs(it) <= 1e100 }

private fun Any?.plotRange(): PlotRange? {
    val pair = this as? List<*> ?: return null
    val low = pair.getOrNull(0).coordinate() ?: return null
    val high = pair.getOrNull(1).coordinate() ?: return null
    return if (high > low) PlotRange(low, high) else null
}

private fun List<Double>.bounds(): PlotRange {
    val lo = minOrNull() ?: return PlotRange(-5.0, 5.0)
    val hi = maxOrNull() ?: lo
    val pad = if (lo == hi) maxOf(1.0, abs(lo) * .05) else 0.0
    return PlotRange(lo - pad, hi + pad)
}

internal fun buildPlot(props: Map<String, Any?>): PlotModel? {
    val lines = mutableListOf<PlotLine>()
    val points = (props["data"] as? List<*>).orEmpty().take(1024).mapNotNull { row ->
        val x = when (row) {
            is Map<*, *> -> row["x"]
            is List<*> -> row.getOrNull(0)
            else -> null
        }.coordinate() ?: return@mapNotNull null
        val y = if (row is Map<*, *>) row["y"] else (row as? List<*>)?.getOrNull(1)
        PlotPoint(x, y.coordinate())
    }.sortedBy { it.x }
    if (points.isNotEmpty()) lines += PlotLine(props["label"]?.toString() ?: "y", props["color"], points)
    val domain = props["domain"].plotRange() ?: points.map { it.x }.bounds()
    val functions = props["functions"] as? List<*> ?: listOfNotNull(props["fn"])
    // Each Plot function line gets a fresh shared budget; every nested/derived/stored closure
    // invoked by that line is charged to the same budget, so work stays bounded per line.
    for ((index, entry) in functions.take(4).withIndex()) {
        val options = entry as? Map<*, *>
        val fn = (options?.get("fn") ?: entry) as? RikkaUiExpr.PureArrow ?: continue
        val samples = ArrayList<PlotPoint>(161)
        try {
            RikkaUiExpr.withFreshStepBudget {
                for (i in 0..160) {
                    val x = domain.value(i / 160f)
                    val y = fn.call(listOf(x)).coordinate()
                    val last = samples.lastOrNull()
                    // Probe sign reversals to avoid joining opposite sides of an unsampled pole.
                    if (last?.y != null && y != null && last.y * y < 0) {
                        val mid = (x + last.x) / 2
                        val test = fn.call(listOf(mid)).coordinate()
                        if (test == null || test !in minOf(y, last.y)..maxOf(y, last.y)) samples += PlotPoint(mid, null)
                    }
                    samples += PlotPoint(x, y)
                }
            }
        } catch (_: Exception) {
            // A failed function is skipped without hiding sibling lines.
            continue
        }
        lines += PlotLine(options?.get("label")?.toString() ?: "f${index + 1}(x)", options?.get("color"), samples)
    }
    val values = lines.flatMap { line -> line.points.mapNotNull { it.y } }
    if (values.isEmpty()) return null
    return PlotModel(domain, props["range"].plotRange() ?: values.bounds(), lines)
}

/** Props key with live PureArrow dependency snapshots so stored closures invalidate reliably. */
internal fun plotPropsKey(props: Map<String, Any?>): Map<String, Any?> =
    props.mapValues { (key, value) ->
        if (key == "fn" || key == "functions") RikkaUiExpr.plotKeyValue(value) else value
    }

private fun plotLabel(value: Double) = if (!value.isFinite()) "—" else if (value != 0.0 && (abs(value) < .001 || abs(value) >= 1e6)) {
    String.format(java.util.Locale.ROOT, "%.2g", value)
} else RikkaUiExpr.formatNum(kotlin.math.round(value * 1000) / 1000)

@Composable
internal fun RenderPlot(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    // PureArrow keys use live dependency snapshots, so state-stored closures invalidate when their
    // dependencies change while unrelated state/timer ticks preserve equality and skip re-sampling.
    val plotKey = plotPropsKey(props)
    val model = remember(plotKey) { buildPlot(props) } ?: return DiagramFallback(props, ctx)
    val palette = ctx.palette
    val colors = model.lines.mapIndexed { i, line -> toneColor(line.color, palette, palette.chartColors[i % palette.chartColors.size]) }
    var probe by remember(node.pos) { mutableStateOf<Double?>(null) }
    val selected = (props["x"].coordinate() ?: probe)?.coerceIn(model.x.low, model.x.high)
    val focusPoints = remember(model, selected) {
        model.lines.map { line -> selected?.let { x -> line.points.minByOrNull { abs(it.x - x) } } }
    }
    val interactive = props["interactive"] != false
    val height = (props["height"].coordinate() ?: 192.0).coerceIn(100.0, 360.0).toFloat()
    Column(Modifier.fillBlockWidth(ctx), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("y  ${plotLabel(model.y.high)}", fontSize = 12.sp, color = palette.mutedForeground)
        Canvas(Modifier.fillMaxWidth().height(height.dp).semantics {
            contentDescription = props["alt"]?.toString() ?: model.lines.joinToString { it.label }
        }.then(if (!interactive) Modifier else Modifier.pointerInput(model.x, node, ctx.scope) {
            detectTapGestures {
                val value = model.x.value((it.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f))
                probe = value
                emitDiagramValue(node, ctx, "x", value)
            }
        })) {
            fun px(v: Double) = model.x.fraction(v) * size.width
            fun py(v: Double) = (1f - model.y.fraction(v)) * size.height
            clipRect {
                if (props["grid"] != false) for (i in 0..4) {
                    val x = size.width * i / 4
                    val y = size.height * i / 4
                    drawLine(palette.border, Offset(x, 0f), Offset(x, size.height))
                    drawLine(palette.border, Offset(0f, y), Offset(size.width, y))
                }
                drawLine(palette.mutedForeground, Offset(px(0.0), 0f), Offset(px(0.0), size.height), 1.dp.toPx())
                drawLine(palette.mutedForeground, Offset(0f, py(0.0)), Offset(size.width, py(0.0)), 1.dp.toPx())
                if (selected != null) drawLine(palette.mutedForeground, Offset(px(selected), 0f), Offset(px(selected), size.height), 1.dp.toPx())
                model.lines.forEachIndexed { i, line ->
                    var previous: Offset? = null
                    val focus = focusPoints.getOrNull(i)
                    for (p in line.points) {
                        val point = p.y?.let { Offset(px(p.x), py(it)) }
                        if (point != null) {
                            previous?.let { drawLine(colors[i], it, point, 2.dp.toPx()) }
                            if (p == focus || line.points.size <= 32 || previous == null) {
                                drawCircle(colors[i], (if (p == focus) 4 else 2).dp.toPx(), point)
                            }
                        }
                        previous = point
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${plotLabel(model.x.low)}  /  y ${plotLabel(model.y.low)}", fontSize = 12.sp, color = palette.mutedForeground)
            Text("x  ${plotLabel(model.x.high)}", fontSize = 12.sp, color = palette.mutedForeground)
        }
        model.lines.forEachIndexed { i, line ->
            val point = focusPoints.getOrNull(i)
            val label = if (point == null) line.label else "${line.label}  (${plotLabel(point.x)}, ${point.y?.let(::plotLabel) ?: "—"})"
            Text(label, color = colors[i], fontSize = 13.sp)
        }
    }
}
