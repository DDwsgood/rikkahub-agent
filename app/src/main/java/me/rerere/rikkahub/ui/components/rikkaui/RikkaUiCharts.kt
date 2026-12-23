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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.components.ui.acrylicSubSurfaceTint
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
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
    modifier: Modifier = Modifier,
) {
    val parsed = remember(rawData, xKeyProp, yProp, namesProp, colorsProp, palette) {
        parseChartData(rawData, xKeyProp, yProp, namesProp, colorsProp, palette)
    }
    var activeIndex by remember(rawData) { mutableStateOf<Int?>(null) }

    if (parsed.labels.isEmpty() || parsed.series.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(80.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(acrylicSubSurfaceTint()),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "暂无图表数据",
                fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val normalizedType = type.lowercase().trim()
    val isSpark = normalizedType == "spark" || normalizedType == "sparkline"
    val isRound = normalizedType == "donut" || normalizedType == "pie"
    val chartHeight = if (heightDp > 20f) heightDp.coerceIn(36f, 380f).dp
    else if (isSpark) 44.dp else if (isRound) 190.dp else 196.dp

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Active tap readout pill
        val active = activeIndex?.takeIf { it in parsed.labels.indices }
        if (active != null && !isSpark) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(acrylicSubSurfaceTint())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = parsed.labels[active],
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    parsed.series.forEach { s ->
                        val v = s.values.getOrElse(active) { 0.0 }
                        val formatted = RikkaUiExpr.formatNum(v) + unit.orEmpty()
                        Text(
                            text = if (parsed.series.size > 1) "${s.label}: $formatted" else formatted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = s.color,
                        )
                    }
                }
            }
        }

        if (isRound) {
            RikkaDonutChart(
                labels = parsed.labels,
                series = parsed.series.first(),
                isPie = normalizedType == "pie",
                activeIndex = active,
                palette = palette,
                onSelect = { activeIndex = if (activeIndex == it) null else it },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(chartHeight),
            )
        } else {
            RikkaCartesianChart(
                type = if (isSpark) "spark" else normalizedType,
                parsed = parsed,
                activeIndex = active,
                palette = palette,
                onSelect = { activeIndex = if (activeIndex == it) null else it },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(chartHeight),
            )
        }

        // Legend for multi-series or donut/pie
        if ((parsed.series.size > 1 || isRound) && !isSpark) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (isRound) {
                    val s = parsed.series.first()
                    parsed.labels.forEachIndexed { idx, lbl ->
                        val c = palette.chartColors[idx % palette.chartColors.size]
                        val v = RikkaUiExpr.formatNum(s.values.getOrElse(idx) { 0.0 }) + unit.orEmpty()
                        LegendDot(color = c, label = "$lbl ($v)")
                    }
                } else {
                    parsed.series.forEach { s ->
                        LegendDot(color = s.color, label = s.label)
                    }
                }
            }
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

@Composable
private fun RikkaCartesianChart(
    type: String,
    parsed: ParsedChartData,
    activeIndex: Int?,
    palette: SvgPalette,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = parsed.labels.size
    val allVals = parsed.series.flatMap { it.values }.filter { it.isFinite() }
    val rawMax = allVals.maxOrNull() ?: 1.0
    val rawMin = min(0.0, allVals.minOrNull() ?: 0.0)
    val span = (rawMax - rawMin).takeIf { it > 1e-9 } ?: 1.0
    val isSpark = type == "spark"
    val isBar = type == "bar" || type !in setOf("line", "area", "spark")

    Canvas(
        modifier = modifier.pointerInput(count) {
            detectTapGestures { offset ->
                if (count <= 0) return@detectTapGestures
                val leftPad = if (isSpark) 4f else 40f
                val rightPad = 8f
                val plotW = (size.width - leftPad - rightPad).coerceAtLeast(1f)
                val rel = ((offset.x - leftPad) / plotW).coerceIn(0f, 0.999f)
                onSelect((rel * count).toInt().coerceIn(0, count - 1))
            }
        }
    ) {
        val leftPad = if (isSpark) 4f else 38.dp.toPx()
        val rightPad = if (isSpark) 4f else 8.dp.toPx()
        val topPad = if (isSpark) 4f else 10.dp.toPx()
        val bottomPad = if (isSpark) 4f else 24.dp.toPx()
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
                        formatCompactTick(tickVal),
                        leftPad - 6.dp.toPx(),
                        y + 3.5.dp.toPx(),
                        labelPaint,
                    )
                }
            }
        }

        if (isBar) {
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
                    val barColor = if (dim) s.color.copy(alpha = 0.45f) else s.color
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
                        drawCircle(
                            color = s.color,
                            radius = if (isActive) 5.dp.toPx() else 3.dp.toPx(),
                            center = pt,
                        )
                    }
                }
            }
        }

        // X-axis category labels (auto-thinned so labels never collide on mobile)
        if (!isSpark && count > 0) {
            val step = max(1, (count + 4) / 5)
            val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.mutedForeground.toArgb()
                textSize = 10.sp.toPx()
                textAlign = Paint.Align.CENTER
            }
            for (i in 0 until count step step) {
                val x = if (isBar) leftPad + (i + 0.5f) * (plotW / count)
                else if (count == 1) leftPad + plotW / 2f
                else leftPad + plotW * i / (count - 1)
                val lbl = parsed.labels[i].let { if (it.length > 8) it.take(7) + "…" else it }
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(lbl, x, size.height - 4.dp.toPx(), xPaint)
                }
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
            val c = palette.chartColors[i % palette.chartColors.size]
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
                RikkaUiExpr.formatNum(positiveVals[activeIndex])
            } else {
                formatCompactTick(total)
            }
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette.foreground.toArgb()
                textSize = 16.sp.toPx()
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(centerText, size.width / 2f, size.height / 2f + 6.dp.toPx(), p)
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
