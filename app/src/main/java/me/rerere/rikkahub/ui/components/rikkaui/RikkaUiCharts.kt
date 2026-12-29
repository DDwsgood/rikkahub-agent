package me.rerere.rikkahub.ui.components.rikkaui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.components.ui.acrylicSubSurfaceTint
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

internal data class ChartSeriesData(
    val key: String,
    val label: String,
    val color: Color,
    val values: List<Double>,
)

internal data class ParsedChartData(
    val labels: List<String>,
    val series: List<ChartSeriesData>,
)

internal fun interpolateChart(from: ParsedChartData, to: ParsedChartData, t: Float) =
    to.copy(series = to.series.mapIndexed { index, series ->
        val previous = from.series[index].values
        series.copy(values = series.values.mapIndexed { i, value ->
            val start = previous.getOrElse(i) { value }
            start + (value - start) * t
        })
    })

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RikkaChartView(
    type: String,
    rawData: Any?,
    xKeyProp: String?,
    yProp: Any?,
    namesProp: Any?,
    colorsProp: Any?,
    heightDp: Float,
    unit: String?,
    palette: SvgPalette,
    title: String? = null,
    goal: Double? = null,
    goalLabel: String? = null,
    formatProp: Any? = null,
    colorProp: Any? = null,
    animate: Boolean = false,
    isDragging: Boolean = false,
    unclosedStreaming: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val targetParsed = remember(rawData, xKeyProp, yProp, namesProp, colorsProp, palette) {
        parseChartData(rawData, xKeyProp, yProp, namesProp, colorsProp, palette)
    }
    val parsed = key(type, targetParsed.labels, targetParsed.series.map { it.key }) {
        rikkaAnimatedValue(targetParsed, animate && !isDragging, ::interpolateChart).value
    }
    var activeIndex by remember(rawData) { mutableStateOf<Int?>(null) }

    val formatFn = formatProp as? RikkaUiExpr.PureArrow
    val colorFn = colorProp as? RikkaUiExpr.PureArrow
    val staticColorToken = colorProp as? String
    val fmtChartVal: (Double, String, String) -> String = { v, lbl, seriesKey ->
        val custom = if (formatFn != null) {
            try {
                val res = RikkaUiExpr.withFreshStepBudget { formatFn.call(listOf(v, lbl, seriesKey)) }
                RikkaUiExpr.displayValue(res)
            } catch (_: Throwable) { null }
        } else null
        custom ?: (RikkaUiExpr.formatNum(v) + unit.orEmpty())
    }
    val pointColor: (Double, String, String, Int, Color) -> Color = { v, lbl, seriesKey, idx, fallback ->
        when {
            colorFn != null -> {
                val token = try {
                    RikkaUiExpr.withFreshStepBudget { colorFn.call(listOf(v, lbl, seriesKey, idx.toDouble())) }?.toString()
                } catch (_: Throwable) { null }
                if (!token.isNullOrBlank()) toneColor(token, palette, fallback) else fallback
            }
            !staticColorToken.isNullOrBlank() -> toneColor(staticColorToken, palette, fallback)
            else -> fallback
        }
    }

    if (parsed.labels.isEmpty() || parsed.series.isEmpty()) {
        Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(80.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(acrylicSubSurfaceTint()),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (unclosedStreaming) "正在生成图表…" else "暂无图表数据",
                    fontSize = 12.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (unclosedStreaming) StreamingAutoShimmerBar()
        }
        return
    }

    val normalizedType = type.lowercase().trim()
    val isSpark = normalizedType == "spark" || normalizedType == "sparkline"
    val isRound = normalizedType == "donut" || normalizedType == "pie"
    val isRadar = normalizedType == "radar"
    val chartHeight = if (heightDp > 20f) heightDp.coerceIn(36f, 380f).dp
    else if (isSpark) 44.dp else if (isRound || isRadar) 216.dp else 196.dp

    val chartDesc = buildString {
        if (!title.isNullOrBlank()) append(title).append(' ')
        append(normalizedType)
        if (!unit.isNullOrBlank()) append(" (").append(unit).append(')')
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = chartDesc },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!isSpark && (!title.isNullOrBlank() || !unit.isNullOrBlank())) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!title.isNullOrBlank()) {
                    Text(
                        text = title,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                if (!unit.isNullOrBlank()) {
                    Text(
                        text = "单位：$unit",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        // Active tap readout pill
        val active = activeIndex?.takeIf { it in parsed.labels.indices }
        if (active != null && !isSpark) {
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(acrylicSubSurfaceTint())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = parsed.labels[active],
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    parsed.series.forEach { s ->
                        val v = s.values.getOrElse(active) { 0.0 }
                        val formatted = fmtChartVal(v, parsed.labels[active], s.key)
                        val c = pointColor(v, parsed.labels[active], s.key, active, s.color)
                        Text(
                            text = if (parsed.series.size > 1) "${s.label}: $formatted" else formatted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = c,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        when {
            isRound -> {
                RikkaDonutChart(
                    labels = parsed.labels,
                    series = parsed.series.first(),
                    isPie = normalizedType == "pie",
                    activeIndex = active,
                    palette = palette,
                    pointColor = pointColor,
                    fmtChartVal = fmtChartVal,
                    onSelect = { activeIndex = if (activeIndex == it) null else it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(chartHeight),
                )
            }
            isRadar -> {
                RikkaRadarChart(
                    parsed = parsed,
                    activeIndex = active,
                    palette = palette,
                    onSelect = { activeIndex = if (activeIndex == it) null else it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(chartHeight),
                )
            }
            else -> {
                if (!isSpark && goal != null && goal.isFinite()) {
                    // Keep the label outside the plot, including when the goal is its upper bound.
                    Row(
                        modifier = Modifier.align(Alignment.End),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Canvas(Modifier.size(22.dp, 2.dp)) {
                            drawLine(
                                palette.warning, Offset(0f, center.y), Offset(size.width, center.y),
                                strokeWidth = 1.6.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                            )
                        }
                        Text(
                            goalLabel?.takeIf { it.isNotBlank() } ?: ("目标 " + if (formatFn != null) fmtChartVal(goal, "", "") else (formatCompactTick(goal) + unit.orEmpty())),
                            color = palette.warning, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                RikkaCartesianChart(
                    type = if (isSpark) "spark" else normalizedType,
                    parsed = parsed,
                    activeIndex = active,
                    palette = palette,
                    goal = goal,
                    pointColor = pointColor,
                    fmtTick = if (formatFn != null) { v -> fmtChartVal(v, "", "") } else null,
                    onSelect = { activeIndex = if (activeIndex == it) null else it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(chartHeight),
                )
            }
        }

        // Legend for multi-series, radar, or donut/pie
        if ((parsed.series.size > 1 || isRound || isRadar) && !isSpark) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (isRound) {
                    val s = parsed.series.first()
                    parsed.labels.forEachIndexed { idx, lbl ->
                        val valNum = s.values.getOrElse(idx) { 0.0 }
                        val c = pointColor(valNum, lbl, s.key, idx, palette.chartColors[idx % palette.chartColors.size])
                        val v = fmtChartVal(valNum, lbl, s.key)
                        LegendDot(color = c, label = "$lbl ($v)")
                    }
                } else {
                    parsed.series.forEach { s ->
                        LegendDot(color = s.color, label = s.label)
                    }
                }
            }
        }
        if (unclosedStreaming) {
            StreamingAutoShimmerBar()
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            fontSize = 11.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal fun computeChartYRange(
    type: String,
    values: List<Double>,
    includeZero: Boolean? = null,
): Pair<Double, Double> {
    val finite = values.filter { it.isFinite() }
    if (finite.isEmpty()) return 0.0 to 1.0
    val dataMin = finite.minOrNull() ?: 0.0
    val dataMax = finite.maxOrNull() ?: 1.0
    val normType = type.lowercase()
    val forceZero = includeZero ?: (normType !in setOf("line", "spark", "sparkline"))
    if (forceZero) {
        val lo = min(0.0, dataMin)
        val hi = max(0.0, dataMax).let { if (it - lo <= 1e-9) lo + 1.0 else it }
        return lo to hi
    }
    val span = dataMax - dataMin
    val pad = if (span > 1e-9) span * 0.1 else max(kotlin.math.abs(dataMax) * 0.1, 1.0)
    return (dataMin - pad) to (dataMax + pad)
}

@Composable
private fun RikkaCartesianChart(
    type: String,
    parsed: ParsedChartData,
    activeIndex: Int?,
    palette: SvgPalette,
    goal: Double? = null,
    pointColor: (Double, String, String, Int, Color) -> Color = { _, _, _, _, fallback -> fallback },
    fmtTick: ((Double) -> String)? = null,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = parsed.labels.size
    val isStackedBar = type == "stacked-bar"
    val rangeVals = buildList {
        if (isStackedBar) {
            for (i in 0 until count) {
                var posSum = 0.0
                var negSum = 0.0
                parsed.series.forEach { s ->
                    val v = s.values.getOrElse(i) { 0.0 }
                    if (v.isFinite()) {
                        if (v >= 0.0) posSum += v else negSum += v
                    }
                }
                add(posSum)
                if (negSum < 0.0) add(negSum)
            }
        } else {
            parsed.series.forEach { s -> s.values.filter { it.isFinite() }.forEach(::add) }
        }
        if (goal != null && goal.isFinite()) add(goal)
    }
    val (rawMin, rawMax) = computeChartYRange(type, rangeVals)
    val span = (rawMax - rawMin).takeIf { it > 1e-9 } ?: 1.0
    val isSpark = type == "spark"
    val isBar = type == "bar" || isStackedBar || type !in setOf("line", "area", "spark")
    val fontScale = LocalDensity.current.fontScale.coerceIn(0.8f, 1.8f)

    Canvas(
        modifier = modifier.pointerInput(count, isBar, isSpark, fontScale) {
            detectTapGestures { offset ->
                if (count <= 0) return@detectTapGestures
                val leftPad = if (isSpark) 4f else (38f * fontScale).dp.toPx()
                val rightPad = if (isSpark) 4f else 8.dp.toPx()
                val plotW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                val rel = ((offset.x - leftPad) / plotW).coerceIn(0f, 1f)
                val idx = if (isBar || count == 1) {
                    (rel.coerceAtMost(0.9999f) * count).toInt().coerceIn(0, count - 1)
                } else {
                    kotlin.math.round(rel * (count - 1)).toInt().coerceIn(0, count - 1)
                }
                onSelect(idx)
            }
        }
    ) {
        val leftPad = if (isSpark) 4f else (38f * fontScale).dp.toPx()
        val rightPad = if (isSpark) 4f else 8.dp.toPx()
        val topPad = if (isSpark) 4f else 10.dp.toPx()
        val bottomPad = if (isSpark) 4f else (24f * fontScale).dp.toPx()
        val plotW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
        val plotH = (size.height - topPad - bottomPad).coerceAtLeast(1f)

        fun yFor(v: Double): Float {
            val norm = ((v - rawMin) / span).toFloat().coerceIn(0f, 1f)
            return topPad + plotH * (1f - norm)
        }

        // Subtle horizontal gridlines + Y labels
        if (!isSpark) {
            val gridSteps = 3
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.mutedForeground.toArgb()
                textSize = 10.sp.toPx()
                textAlign = Paint.Align.RIGHT
            }
            for (g in 0..gridSteps) {
                val frac = g.toFloat() / gridSteps
                val y = topPad + plotH * (1f - frac)
                drawLine(
                    color = palette.border.copy(alpha = 0.55f),
                    start = Offset(leftPad, y),
                    end = Offset(leftPad + plotW, y),
                    strokeWidth = 1f,
                )
                val tickVal = rawMin + span * frac
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(
                        fmtTick?.invoke(tickVal) ?: formatCompactTick(tickVal),
                        leftPad - 6.dp.toPx(),
                        y + 3.5.dp.toPx(),
                        labelPaint,
                    )
                }
            }
        }

        if (isStackedBar) {
            val groupW = plotW / count
            val barW = (groupW * 0.58f).coerceAtLeast(6f)
            for (i in 0 until count) {
                val bx = leftPad + i * groupW + (groupW - barW) / 2f
                var posAcc = 0.0
                var negAcc = 0.0
                val dim = activeIndex != null && activeIndex != i
                val lastPosIdx = parsed.series.indexOfLast { it.values.getOrElse(i) { 0.0 } > 0.0 }
                parsed.series.forEachIndexed { sIdx, s ->
                    val v = s.values.getOrElse(i) { 0.0 }
                    if (!v.isFinite() || v == 0.0) return@forEachIndexed
                    val (segTop, segBot) = if (v >= 0.0) {
                        val b = posAcc
                        posAcc += v
                        yFor(posAcc) to yFor(b)
                    } else {
                        val t = negAcc
                        negAcc += v
                        yFor(t) to yFor(negAcc)
                    }
                    val h = (segBot - segTop).coerceAtLeast(2f)
                    val baseCol = pointColor(v, parsed.labels[i], s.key, i, s.color)
                    val barColor = if (dim) baseCol.copy(alpha = 0.45f) else baseCol
                    val cr = if (sIdx == lastPosIdx) CornerRadius(4.dp.toPx(), 4.dp.toPx()) else CornerRadius(1.dp.toPx(), 1.dp.toPx())
                    drawRoundRect(
                        color = barColor,
                        topLeft = Offset(bx, segTop),
                        size = Size(barW, h),
                        cornerRadius = cr,
                    )
                }
            }
        } else if (isBar) {
            val groupW = plotW / count
            val seriesCount = parsed.series.size
            val barAreaW = groupW * 0.72f
            val singleBarW = (barAreaW / seriesCount).coerceAtLeast(3f)
            val baseY = yFor(0.0)

            for (i in 0 until count) {
                val groupX = leftPad + i * groupW + (groupW - barAreaW) / 2f
                parsed.series.forEachIndexed { sIdx, s ->
                    val v = s.values.getOrElse(i) { 0.0 }
                    val topY = yFor(max(0.0, v))
                    val botY = yFor(min(0.0, v))
                    val h = (botY - topY).coerceAtLeast(2f)
                    val bx = groupX + sIdx * singleBarW
                    val dim = activeIndex != null && activeIndex != i
                    val baseCol = pointColor(v, parsed.labels[i], s.key, i, s.color)
                    val barColor = if (dim) baseCol.copy(alpha = 0.45f) else baseCol
                    drawRoundRect(
                        brush = Brush.verticalGradient(listOf(barColor, barColor.copy(alpha = 0.72f))),
                        topLeft = Offset(bx, topY),
                        size = Size((singleBarW - 2f).coerceAtLeast(2f), h),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    )
                }
            }
        } else {
            // Line / Area / Spark
            parsed.series.forEach { s ->
                val pts = List(count) { i ->
                    val x = if (count == 1) leftPad + plotW / 2f else leftPad + plotW * i / (count - 1)
                    Offset(x, yFor(s.values.getOrElse(i) { 0.0 }))
                }
                if (pts.isEmpty()) return@forEach
                val linePath = Path().apply {
                    moveTo(pts[0].x, pts[0].y)
                    for (i in 1 until pts.size) {
                        val prev = pts[i - 1]
                        val cur = pts[i]
                        val midX = (prev.x + cur.x) / 2f
                        cubicTo(midX, prev.y, midX, cur.y, cur.x, cur.y)
                    }
                }
                if (type == "area" || isSpark) {
                    val areaPath = Path().apply {
                        addPath(linePath)
                        lineTo(pts.last().x, topPad + plotH)
                        lineTo(pts.first().x, topPad + plotH)
                        close()
                    }
                    drawPath(
                        areaPath,
                        Brush.verticalGradient(
                            colors = listOf(s.color.copy(alpha = 0.32f), s.color.copy(alpha = 0.02f)),
                            startY = topPad,
                            endY = topPad + plotH,
                        ),
                    )
                }
                drawPath(
                    linePath,
                    color = s.color,
                    style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
                if (!isSpark && count <= 24) {
                    pts.forEachIndexed { idx, pt ->
                        val isActive = activeIndex == idx
                        val v = s.values.getOrElse(idx) { 0.0 }
                        val pCol = pointColor(v, parsed.labels[idx], s.key, idx, s.color)
                        drawCircle(
                            color = pCol,
                            radius = if (isActive) 5.dp.toPx() else 3.2.dp.toPx(),
                            center = pt,
                        )
                    }
                }
            }
        }

        // Optional dashed horizontal goal reference line
        if (!isSpark && goal != null && goal.isFinite()) {
            val gy = yFor(goal)
            val goalColor = palette.warning
            drawLine(
                color = goalColor.copy(alpha = 0.85f),
                start = Offset(leftPad, gy),
                end = Offset(leftPad + plotW, gy),
                strokeWidth = 1.6.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f),
            )
        }

        // X-axis category labels (auto-thinned and truncated by slot width & CJK/ASCII weights)
        if (!isSpark && count > 0) {
            val step = max(1, (count + 4) / 5)
            val axisFontPx = 10.sp.toPx()
            val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.mutedForeground.toArgb()
                textSize = axisFontPx
                textAlign = Paint.Align.CENTER
            }
            val slotW = if (isBar) (plotW / max(1, count)) else if (count > 1) (plotW * step) / (count - 1) else plotW
            val maxUnits = if (isBar) {
                max(4.5f, (slotW - 4.dp.toPx()) / max(8f, axisFontPx))
            } else {
                max(4.5f, 8f / fontScale)
            }
            for (i in 0 until count step step) {
                val x = if (isBar) leftPad + (i + 0.5f) * (plotW / count)
                else if (count == 1) leftPad + plotW / 2f
                else leftPad + plotW * i / (count - 1)
                val lbl = truncateChartLabel(parsed.labels[i], maxUnits)
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(lbl, x, size.height - 4.dp.toPx(), xPaint)
                }
            }
        }
    }
}

internal fun truncateChartLabel(text: String, maxUnits: Float): String {
    var units = 0f
    val out = StringBuilder()
    for (ch in text) {
        val w = if (ch.code > 127) 1.0f else 0.58f
        if (units + w > maxUnits) {
            while (out.length > 1 && units + 0.7f > maxUnits) {
                val last = out[out.length - 1]
                units -= if (last.code > 127) 1.0f else 0.58f
                out.setLength(out.length - 1)
            }
            return out.toString() + "…"
        }
        out.append(ch)
        units += w
    }
    return text
}

@Composable
private fun RikkaRadarChart(
    parsed: ParsedChartData,
    activeIndex: Int?,
    palette: SvgPalette,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val axes = parsed.labels.size
    if (axes < 3) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text("雷达图至少需要 3 个维度", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val allVals = parsed.series.flatMap { it.values }.filter { it.isFinite() && it >= 0.0 }
    val maxVal = (allVals.maxOrNull() ?: 100.0).let { if (it <= 1e-6) 100.0 else it }
    val fontScale = LocalDensity.current.fontScale.coerceIn(0.8f, 1.8f)

    Canvas(
        modifier = modifier.pointerInput(axes) {
            detectTapGestures { offset ->
                val cx = size.width / 2f
                val cy = size.height / 2f
                val deg = ((atan2(offset.y - cy, offset.x - cx) * 180.0 / PI) + 450.0) % 360.0
                val sector = 360.0 / axes
                val idx = (((deg + sector / 2.0) % 360.0) / sector).toInt().coerceIn(0, axes - 1)
                onSelect(idx)
            }
        }
    ) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radiusFactor = 0.36f / fontScale.coerceAtLeast(1f).toDouble().pow(0.45).toFloat()
        val radius = (min(size.width, size.height) * radiusFactor).coerceAtLeast(32f)
        val levels = 4

        fun vertex(axis: Int, frac: Float): Offset {
            val angle = -PI / 2.0 + 2.0 * PI * axis / axes
            return Offset(
                cx + (radius * frac * cos(angle)).toFloat(),
                cy + (radius * frac * sin(angle)).toFloat(),
            )
        }

        // Concentric web rings
        for (lv in 1..levels) {
            val frac = lv.toFloat() / levels
            val ringPath = Path().apply {
                val p0 = vertex(0, frac)
                moveTo(p0.x, p0.y)
                for (a in 1 until axes) {
                    val pa = vertex(a, frac)
                    lineTo(pa.x, pa.y)
                }
                close()
            }
            drawPath(
                ringPath,
                color = palette.border.copy(alpha = if (lv == levels) 0.72f else 0.42f),
                style = Stroke(width = 1.dp.toPx()),
            )
        }

        // Spokes + Axis labels
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10.5.sp.toPx()
        }
        for (a in 0 until axes) {
            val outer = vertex(a, 1f)
            val isAct = activeIndex == a
            drawLine(
                color = if (isAct) palette.accent.copy(alpha = 0.75f) else palette.border.copy(alpha = 0.45f),
                start = Offset(cx, cy),
                end = outer,
                strokeWidth = if (isAct) 1.6.dp.toPx() else 1.dp.toPx(),
            )
            val lblPos = vertex(a, 1.22f)
            val dx = lblPos.x - cx
            labelPaint.color = if (isAct) palette.accent.toArgb() else palette.mutedForeground.toArgb()
            labelPaint.isFakeBoldText = isAct
            labelPaint.textAlign = when {
                dx < -10f -> Paint.Align.RIGHT
                dx > 10f -> Paint.Align.LEFT
                else -> Paint.Align.CENTER
            }
            val lbl = parsed.labels[a].let { if (it.length > 8) it.take(7) + "…" else it }
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(lbl, lblPos.x, lblPos.y + 3.5.dp.toPx(), labelPaint)
            }
        }

        // Series polygons
        parsed.series.forEach { s ->
            val pts = List(axes) { a ->
                val v = s.values.getOrElse(a) { 0.0 }.coerceIn(0.0, maxVal)
                vertex(a, (v / maxVal).toFloat())
            }
            val poly = Path().apply {
                moveTo(pts[0].x, pts[0].y)
                for (a in 1 until axes) lineTo(pts[a].x, pts[a].y)
                close()
            }
            drawPath(poly, color = s.color.copy(alpha = 0.22f), style = Fill)
            drawPath(poly, color = s.color, style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round))
            pts.forEachIndexed { idx, pt ->
                drawCircle(
                    color = s.color,
                    radius = if (activeIndex == idx) 4.8.dp.toPx() else 2.8.dp.toPx(),
                    center = pt,
                )
            }
        }
    }
}

@Composable
private fun RikkaDonutChart(
    labels: List<String>,
    series: ChartSeriesData,
    isPie: Boolean,
    activeIndex: Int?,
    palette: SvgPalette,
    pointColor: (Double, String, String, Int, Color) -> Color = { _, _, _, _, fallback -> fallback },
    fmtChartVal: ((Double, String, String) -> String)? = null,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val positiveVals = series.values.map { if (it.isFinite() && it > 0.0) it else 0.0 }
    val total = positiveVals.sum()
    if (total <= 0.0) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text("0", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }

    Canvas(
        modifier = modifier.pointerInput(positiveVals) {
            detectTapGestures { offset ->
                val cx = size.width / 2f
                val cy = size.height / 2f
                val deg = ((atan2(offset.y - cy, offset.x - cx) * 180.0 / PI) + 450.0) % 360.0
                var acc = 0.0
                for (i in positiveVals.indices) {
                    val sweep = positiveVals[i] / total * 360.0
                    if (deg in acc..(acc + sweep)) {
                        onSelect(i)
                        break
                    }
                    acc += sweep
                }
            }
        }
    ) {
        val diameter = min(size.width, size.height) * 0.84f
        val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
        val arcSize = Size(diameter, diameter)
        val ringWidth = if (isPie) diameter / 2f else diameter * 0.24f

        var startAngle = -90f
        positiveVals.forEachIndexed { i, v ->
            val sweep = (v / total * 360.0).toFloat()
            val c = pointColor(v, labels.getOrElse(i) { "" }, series.key, i, palette.chartColors[i % palette.chartColors.size])
            val finalColor = if (activeIndex != null && activeIndex != i) c.copy(alpha = 0.42f) else c
            if (isPie) {
                drawArc(finalColor, startAngle, sweep, useCenter = true, topLeft = topLeft, size = arcSize)
            } else {
                drawArc(
                    color = finalColor,
                    startAngle = startAngle,
                    sweepAngle = (sweep - 1.5f).coerceAtLeast(0.5f),
                    useCenter = false,
                    topLeft = Offset(topLeft.x + ringWidth / 2f, topLeft.y + ringWidth / 2f),
                    size = Size(diameter - ringWidth, diameter - ringWidth),
                    style = Stroke(width = ringWidth, cap = StrokeCap.Butt),
                )
            }
            startAngle += sweep
        }

        if (!isPie) {
            val centerText = if (activeIndex != null && activeIndex in labels.indices) {
                fmtChartVal?.invoke(positiveVals[activeIndex], labels[activeIndex], series.key)
                    ?: RikkaUiExpr.formatNum(positiveVals[activeIndex])
            } else {
                formatCompactTick(total)
            }
            val subText = if (activeIndex != null && activeIndex in labels.indices) {
                truncateChartLabel(labels[activeIndex], 6f)
            } else {
                "合计"
            }
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.foreground.toArgb()
                textSize = 15.5.sp.toPx()
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            val subP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.mutedForeground.toArgb()
                textSize = 11.sp.toPx()
                textAlign = Paint.Align.CENTER
            }
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(centerText, size.width / 2f, size.height / 2f - 1.dp.toPx(), p)
                canvas.nativeCanvas.drawText(subText, size.width / 2f, size.height / 2f + 13.dp.toPx(), subP)
            }
        }
    }
}

private fun formatCompactTick(v: Double): String {
    if (!v.isFinite()) return ""
    val a = kotlin.math.abs(v)
    return when {
        a >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", v / 1_000_000)
        a >= 1_000 -> String.format(java.util.Locale.US, "%.1fK", v / 1_000)
        else -> RikkaUiExpr.formatNum(kotlin.math.round(v * 10.0) / 10.0)
    }
}

private fun parseChartData(
    rawData: Any?,
    xKeyProp: String?,
    yProp: Any?,
    namesProp: Any?,
    colorsProp: Any?,
    palette: SvgPalette,
): ParsedChartData {
    val input = rawData as? List<*> ?: return ParsedChartData(emptyList(), emptyList())
    val rows: List<Map<String, Any?>> = input.mapIndexedNotNull { idx, item ->
        when (item) {
            is Map<*, *> -> item.entries.associate { (k, v) -> k.toString() to v }
            is Number -> mapOf("label" to (idx + 1).toString(), "value" to item.toDouble())
            else -> null
        }
    }
    if (rows.isEmpty()) return ParsedChartData(emptyList(), emptyList())
    val first = rows.first()
    val keys = first.keys.toList()
    val xKey = xKeyProp?.takeIf { it.isNotBlank() }
        ?: keys.firstOrNull { first[it] is String }
        ?: keys.firstOrNull()
        ?: "label"
    val yKeys: List<String> = when (yProp) {
        is List<*> -> yProp.mapNotNull { it?.toString()?.takeIf { s -> s.isNotBlank() } }
        is String -> if (yProp.isNotBlank()) listOf(yProp) else emptyList()
        else -> keys.filter { it != xKey && first[it] is Number }
    }.ifEmpty { keys.filter { it != xKey }.take(1) }

    val names = namesProp as? Map<*, *>
    val customColors = colorsProp as? List<*>
    val labels = rows.map { it[xKey]?.toString().orEmpty() }
    val series = yKeys.mapIndexed { idx, key ->
        val label = names?.get(key)?.toString() ?: key
        val color = resolveSvgColor(customColors?.getOrNull(idx)?.toString(), palette)
            ?: palette.chartColors[idx % palette.chartColors.size]
        val vals = rows.map { row ->
            val d = RikkaUiExpr.toDouble(row[key])
            if (d.isFinite()) d else 0.0
        }
        ChartSeriesData(key, label, color, vals)
    }
    return ParsedChartData(labels, series)
}
