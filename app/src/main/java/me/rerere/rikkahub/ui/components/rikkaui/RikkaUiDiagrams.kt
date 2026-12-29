package me.rerere.rikkahub.ui.components.rikkaui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

// ===================== Legacy Data Models (retained for JVM unit-test compatibility) =====================

internal data class DiagramNode(
    val id: String,
    val label: String,
    val sub: String = "",
    val shape: String = "round",
    val tone: String? = null,
    val variant: String = "soft",
    val group: String? = null,
    val icon: String? = null,
    val collapsed: Boolean = false,
)

internal data class DiagramEdge(
    val from: String,
    val to: String,
    val label: String,
    val line: String = "solid",
    val arrow: String = "forward",
    val tone: String? = null,
    val kind: String = "call",
)

internal data class DiagramGroup(
    val id: String,
    val label: String,
    val tone: String? = null,
)

private fun Any?.diagramText() = when (this) {
    is String, is Number -> RikkaUiExpr.displayValue(this).orEmpty().trim().take(200)
    else -> ""
}

private fun inferDiagramShape(rawShape: String?, label: String): String {
    val s = rawShape?.trim()?.lowercase().orEmpty()
    if (s.isNotEmpty()) return s
    val lower = label.lowercase()
    return when {
        label.endsWith("?") || label.endsWith("？") -> "diamond"
        lower in setOf("start", "end", "begin", "done", "开始", "结束", "完成") -> "pill"
        else -> "round"
    }
}

internal fun diagramNodes(input: Any?): List<DiagramNode> = (input as? List<*>).orEmpty().take(64).mapNotNull {
    val row = it as? Map<*, *>
    val id = (row?.get("id") ?: it).diagramText()
    if (id.isBlank()) return@mapNotNull null
    val label = (row?.get("label") ?: row?.get("name")).diagramText().ifBlank { id }
    DiagramNode(
        id = id,
        label = label,
        sub = row?.get("sub").diagramText(),
        shape = inferDiagramShape(row?.get("shape")?.toString(), label),
        tone = (row?.get("tone") ?: row?.get("color"))?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() },
        variant = row?.get("variant")?.toString()?.trim()?.lowercase()?.takeIf { v -> v in setOf("soft", "solid", "outline") } ?: "soft",
        group = row?.get("group")?.toString()?.trim()?.takeIf { g -> g.isNotEmpty() },
        icon = row?.get("icon")?.toString()?.trim()?.takeIf { ic -> ic.isNotEmpty() },
        collapsed = row?.get("collapsed") == true,
    )
}.distinctBy { it.id }

internal fun diagramEdges(input: Any?, ids: Set<String>): List<DiagramEdge> =
    (input as? List<*>).orEmpty().take(128).mapNotNull {
        val row = it as? Map<*, *> ?: return@mapNotNull null
        val from = row["from"].diagramText()
        val to = row["to"].diagramText()
        if (from !in ids || to !in ids) return@mapNotNull null
        val kind = row["kind"]?.toString()?.trim()?.lowercase() ?: "call"
        val defaultLine = if (kind == "return") "dashed" else "solid"
        DiagramEdge(
            from = from,
            to = to,
            label = (row["label"] ?: row["text"]).diagramText(),
            line = row["line"]?.toString()?.trim()?.lowercase() ?: defaultLine,
            arrow = row["arrow"]?.toString()?.trim()?.lowercase() ?: "forward",
            tone = (row["tone"] ?: row["color"])?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() },
            kind = kind,
        )
    }

internal fun diagramGroups(input: Any?): List<DiagramGroup> = (input as? List<*>).orEmpty().take(16).mapNotNull {
    val row = it as? Map<*, *> ?: return@mapNotNull null
    val id = row["id"].diagramText()
    if (id.isBlank()) return@mapNotNull null
    DiagramGroup(
        id = id,
        label = (row["label"] ?: row["name"]).diagramText().ifBlank { id },
        tone = (row["tone"] ?: row["color"])?.toString()?.trim()?.takeIf { t -> t.isNotEmpty() },
    )
}.distinctBy { it.id }

internal class FlowDiagram(rawNodes: Any?, rawEdges: Any?, rawGroups: Any? = null) {
    val nodes = diagramNodes(rawNodes).associateBy { it.id }
    val groups = diagramGroups(rawGroups).associateBy { it.id }
    val edges = (diagramEdges(rawEdges, nodes.keys) + (rawNodes as? List<*>).orEmpty().take(64).mapNotNull {
        val row = it as? Map<*, *> ?: return@mapNotNull null
        val parent = row["parent"].diagramText()
        val id = row["id"].diagramText()
        val edgeLabel = row["edgeLabel"].diagramText()
        if (parent in nodes && id in nodes) DiagramEdge(parent, id, edgeLabel) else null
    }).distinctBy { Triple(it.from, it.to, it.label) }.take(128)
    val children = edges.groupBy { it.from }
    val incoming = edges.groupBy { it.to }
    val parent = mutableMapOf<String, DiagramEdge>()
    val order = mutableListOf<String>()
    val depths = mutableMapOf<String, Int>()
    private val ancestorCache = HashMap<String, Set<String>>()
    private val layersCache = HashMap<Int, List<List<String>>>()
    private val failedLayers = HashSet<Int>()

    init {
        fun visit(id: String, via: DiagramEdge?, depth: Int) {
            if (id in depths) return
            depths[id] = depth
            order += id
            if (via != null) parent[id] = via
            children[id].orEmpty().forEach { visit(it.to, it, depth + 1) }
        }
        nodes.keys.filterNot { it in incoming }.forEach { visit(it, null, 0) }
        nodes.keys.forEach { visit(it, null, 0) }
    }

    fun ancestors(id: String): Set<String> = ancestorCache.getOrPut(id) {
        generateSequence(parent[id]?.from) { parent[it]?.from }.toSet()
    }

    fun layers(maxColumns: Int): List<List<String>>? {
        layersCache[maxColumns]?.let { return it }
        if (maxColumns in failedLayers) return null
        val remaining = nodes.keys.toMutableSet()
        val result = mutableListOf<List<String>>()
        while (remaining.isNotEmpty()) {
            val row = remaining.filter { id -> incoming[id].orEmpty().none { it.from in remaining } }
            if (row.isEmpty() || row.size > maxColumns) {
                failedLayers.add(maxColumns)
                return null
            }
            if (result.isNotEmpty() && row.any { id -> incoming[id].orEmpty().any { it.from !in result.last() } }) {
                failedLayers.add(maxColumns)
                return null
            }
            result.add(row)
            remaining.removeAll(row.toSet())
        }
        layersCache[maxColumns] = result
        return result
    }
}

internal sealed interface SequenceRow {
    data class Message(val stepIndex: Int, val edge: DiagramEdge, val isReturn: Boolean, val blockTag: String?) : SequenceRow
    data class Note(val text: String, val over: List<String>) : SequenceRow
    data class Divider(val label: String) : SequenceRow
    data class BlockHeader(val kind: String, val label: String, val depth: Int) : SequenceRow
}

internal data class SequenceModel(
    val actors: List<DiagramNode>,
    val messages: List<DiagramEdge>,
    val laneIndices: Map<String, Int>,
    val rows: List<SequenceRow> = emptyList(),
)

internal fun buildSequence(participants: Any?, messages: Any?): SequenceModel {
    val actors = diagramNodes(participants)
    val ids = actors.mapTo(HashSet<String>()) { it.id }
    val lanes = LinkedHashMap<String, Int>(actors.size)
    actors.forEachIndexed { index, actor -> lanes[actor.id] = index }

    val flatMessages = ArrayList<DiagramEdge>()
    val rows = ArrayList<SequenceRow>()
    val callStack = ArrayDeque<Pair<String, String>>()

    fun walkEntries(rawList: Any?, depth: Int, activeBlock: String?) {
        if (depth > 8 || flatMessages.size >= 128) return
        for (entry in (rawList as? List<*>).orEmpty()) {
            if (flatMessages.size >= 128) break
            val m = entry as? Map<*, *> ?: continue
            if (m.containsKey("divider")) {
                rows.add(SequenceRow.Divider(m["divider"].diagramText()))
                continue
            }
            if (m.containsKey("note")) {
                val overRaw = m["over"]
                val over = when (overRaw) {
                    is List<*> -> overRaw.mapNotNull { it.diagramText().takeIf { s -> s in ids } }
                    else -> listOfNotNull(overRaw.diagramText().takeIf { it in ids })
                }
                rows.add(SequenceRow.Note(m["note"].diagramText(), over))
                continue
            }
            if (m.containsKey("block")) {
                val kind = m["block"].diagramText().ifEmpty { "group" }.lowercase()
                val branches = m["branches"] as? List<*>
                if (branches != null) {
                    branches.forEachIndexed { bIdx, br ->
                        val bm = br as? Map<*, *> ?: return@forEachIndexed
                        val tag = if (bIdx == 0) kind else "else"
                        val lbl = bm["label"].diagramText()
                        rows.add(SequenceRow.BlockHeader(tag, lbl, depth))
                        walkEntries(bm["messages"], depth + 1, "$tag $lbl".trim())
                    }
                } else {
                    val lbl = m["label"].diagramText()
                    rows.add(SequenceRow.BlockHeader(kind, lbl, depth))
                    walkEntries(m["messages"], depth + 1, "$kind $lbl".trim())
                }
                continue
            }
            val from = m["from"].diagramText()
            val to = m["to"].diagramText()
            if (from !in ids || to !in ids) continue
            val rawKind = m["kind"]?.toString()?.trim()?.lowercase().orEmpty()
            val inferredReturn = rawKind == "return" ||
                (rawKind.isEmpty() && callStack.isNotEmpty() && callStack.last() == (to to from))
            if (inferredReturn) {
                if (callStack.isNotEmpty() && callStack.last() == (to to from)) callStack.removeLast()
            } else if (rawKind != "async" && rawKind != "lost" && from != to) {
                callStack.addLast(from to to)
            }
            val line = m["line"]?.toString()?.trim()?.lowercase()
                ?: if (inferredReturn) "dashed" else "solid"
            val edge = DiagramEdge(
                from = from,
                to = to,
                label = (m["label"] ?: m["text"]).diagramText(),
                line = line,
                arrow = m["arrow"]?.toString()?.trim()?.lowercase() ?: "forward",
                tone = (m["tone"] ?: m["color"])?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                kind = if (inferredReturn) "return" else rawKind.ifEmpty { "call" },
            )
            val stepIdx = flatMessages.size
            flatMessages.add(edge)
            rows.add(SequenceRow.Message(stepIdx, edge, inferredReturn, activeBlock))
        }
    }

    walkEntries(messages, depth = 0, activeBlock = null)
    return SequenceModel(actors, flatMessages, lanes, rows)
}

internal fun emitDiagramValue(node: RikkaNode.ElementNode, ctx: RenderCtx, name: String, value: Any) {
    findBindExpr(node, name)?.let { ctx.surface.writeBinding(it, value, ctx.scope) }
    findHandlerExpr(node, "change")?.let { ctx.surface.runHandler(it, ctx.scope, value) }
}

// ===================== Shared Vector Canvas Drawing Primitives (viz-render.js parity) =====================

private data class VizNodeColorSet(
    val fill: Color,
    val stroke: Color,
    val text: Color,
    val sub: Color,
)

private fun SvgPalette.isDarkSurface(): Boolean = wcagLuminance(surface.toArgb()) < 0.35

private fun vizTint(tone: String?, palette: SvgPalette, fallback: Color?): Color? {
    val raw = vizWord(tone)
    if (raw.isEmpty() || raw == "neutral" || raw == "default" || raw == "muted") return fallback
    return toneColor(tone, palette, fallback ?: palette.foreground)
}

private fun vizNodeColors(tone: String?, variant: String, palette: SvgPalette): VizNodeColorSet {
    val isDark = palette.isDarkSurface()
    val color = vizTint(tone, palette, null)
    val surface = palette.surface
    if (color == null) {
        val base = if (isDark) Color(0xFF94A3B8) else Color(0xFF64748B)
        if (variant == "solid") {
            val solidBg = lerp(surface, base, 0.85f)
            return VizNodeColorSet(solidBg, solidBg, surface, surface)
        }
        return VizNodeColorSet(
            fill = if (variant == "outline") surface else lerp(surface, base, if (isDark) 0.16f else 0.09f),
            stroke = lerp(surface, base, 0.62f),
            text = palette.foreground,
            sub = palette.mutedForeground,
        )
    }
    if (variant == "solid") {
        val textCol = if (bestTextOn(color.toArgb())) Color(0xFF081221) else Color.White
        return VizNodeColorSet(color, color, textCol, textCol)
    }
    return VizNodeColorSet(
        fill = if (variant == "outline") surface else lerp(surface, color, if (isDark) 0.20f else 0.11f),
        stroke = lerp(surface, color, 0.80f),
        text = palette.foreground,
        sub = palette.mutedForeground,
    )
}

private fun vizDashEffect(line: String, s: Float): PathEffect? = when (line) {
    "dashed" -> PathEffect.dashPathEffect(floatArrayOf(6f * s, 4f * s), 0f)
    "dotted" -> PathEffect.dashPathEffect(floatArrayOf(1.5f * s, 4f * s), 0f)
    else -> null
}

private fun buildShapePathPair(shape: String, x0: Float, y0: Float, w: Float, h: Float, s: Float): Pair<Path, Path?> {
    fun px(vx: Float) = (x0 + vx) * s
    fun py(vy: Float) = (y0 + vy) * s
    fun roundRect(rad: Float): Path = Path().apply {
        val r = min(rad, min(w / 2f, h / 2f))
        moveTo(px(r), py(0f))
        lineTo(px(w - r), py(0f))
        quadraticTo(px(w), py(0f), px(w), py(r))
        lineTo(px(w), py(h - r))
        quadraticTo(px(w), py(h), px(w - r), py(h))
        lineTo(px(r), py(h))
        quadraticTo(px(0f), py(h), px(0f), py(h - r))
        lineTo(px(0f), py(r))
        quadraticTo(px(0f), py(0f), px(r), py(0f))
        close()
    }
    return when (shape) {
        "rect" -> roundRect(3f) to null
        "pill" -> roundRect(h / 2f) to null
        "circle" -> Path().apply {
            addOval(Rect(px(0f), py(0f), px(w), py(h)))
        } to null
        "diamond" -> Path().apply {
            moveTo(px(w / 2f), py(0f))
            lineTo(px(w), py(h / 2f))
            lineTo(px(w / 2f), py(h))
            lineTo(px(0f), py(h / 2f))
            close()
        } to null
        "hexagon" -> Path().apply {
            val ins = min(12f, w * 0.25f)
            moveTo(px(ins), py(0f))
            lineTo(px(w - ins), py(0f))
            lineTo(px(w), py(h / 2f))
            lineTo(px(w - ins), py(h))
            lineTo(px(ins), py(h))
            lineTo(px(0f), py(h / 2f))
            close()
        } to null
        "parallelogram" -> Path().apply {
            val skew = min(11f, w * 0.22f)
            moveTo(px(skew), py(0f))
            lineTo(px(w), py(0f))
            lineTo(px(w - skew), py(h))
            lineTo(px(0f), py(h))
            close()
        } to null
        "cylinder" -> {
            val ry = min(6f, h * 0.22f)
            val main = Path().apply {
                arcTo(Rect(px(0f), py(0f), px(w), py(ry * 2f)), 180f, 180f, forceMoveTo = true)
                lineTo(px(w), py(h - ry))
                arcTo(Rect(px(0f), py(h - ry * 2f), px(w), py(h)), 0f, 180f, forceMoveTo = false)
                close()
            }
            val extra = Path().apply {
                arcTo(Rect(px(0f), py(0f), px(w), py(ry * 2f)), 0f, 180f, forceMoveTo = true)
            }
            main to extra
        }
        "document" -> Path().apply {
            moveTo(px(0f), py(0f))
            lineTo(px(w), py(0f))
            lineTo(px(w), py(h - 7f))
            quadraticTo(px(w * 0.75f), py(h - 14f), px(w / 2f), py(h - 7f))
            quadraticTo(px(w * 0.25f), py(h), px(0f), py(h - 7f))
            close()
        } to null
        "subroutine" -> {
            val extra = Path().apply {
                moveTo(px(7f), py(0f))
                lineTo(px(7f), py(h))
                moveTo(px(w - 7f), py(0f))
                lineTo(px(w - 7f), py(h))
            }
            roundRect(3f) to extra
        }
        "note" -> {
            val fold = min(10f, min(w * 0.25f, h * 0.4f))
            val main = Path().apply {
                moveTo(px(0f), py(0f))
                lineTo(px(w - fold), py(0f))
                lineTo(px(w), py(fold))
                lineTo(px(w), py(h))
                lineTo(px(0f), py(h))
                close()
            }
            val extra = Path().apply {
                moveTo(px(w - fold), py(0f))
                lineTo(px(w - fold), py(fold))
                lineTo(px(w), py(fold))
            }
            main to extra
        }
        else -> roundRect(min(10f, h / 2f)) to null
    }
}

private fun DrawScope.drawVizTextBlock(
    block: VizTextBlock,
    cx: Float,
    cy: Float,
    color: Color,
    s: Float,
    align: Paint.Align = Paint.Align.CENTER,
    boldOverride: Boolean? = null,
) {
    if (block.lines.isEmpty()) return
    val step = block.size * 1.32f
    val y0 = cy - (block.lines.size * step) / 2f + step * 0.5f + block.size * 0.35f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color.toArgb()
        textSize = block.size * s
        textAlign = align
        val isBold = boldOverride ?: (block.weight >= 600)
        typeface = if (isBold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
    drawIntoCanvas { canvas ->
        block.lines.forEachIndexed { idx, line ->
            canvas.nativeCanvas.drawText(line, cx * s, (y0 + idx * step) * s, paint)
        }
    }
}

private fun DrawScope.drawVizNode(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    shape: String,
    tone: String?,
    variant: String,
    title: VizTextBlock,
    subText: VizTextBlock?,
    iconW: Float,
    textH: Float,
    palette: SvgPalette,
    s: Float,
    on: Boolean,
    selected: Boolean,
    dim: Boolean,
) {
    val isDark = palette.isDarkSurface()
    val alpha = if (dim) (if (isDark) 0.52f else 0.38f) else 1f
    val c = vizNodeColors(tone, variant, palette)
    val x0 = x - w / 2f
    val y0 = y - h / 2f
    val strokeColor = (if (on) palette.accent else c.stroke).copy(alpha = (if (on) palette.accent else c.stroke).alpha * alpha)
    var cy = y0 + h / 2f

    if (shape == "actor") {
        val midX = x0 + w / 2f
        val strokeW = 1.7f * s
        drawCircle(
            color = strokeColor,
            radius = 6f * s,
            center = Offset(midX * s, (y0 + 9f) * s),
            style = Stroke(width = strokeW),
        )
        drawLine(strokeColor, Offset(midX * s, (y0 + 15f) * s), Offset(midX * s, (y0 + 26f) * s), strokeW, StrokeCap.Round)
        drawLine(strokeColor, Offset((midX - 9f) * s, (y0 + 19f) * s), Offset((midX + 9f) * s, (y0 + 19f) * s), strokeW, StrokeCap.Round)
        drawLine(strokeColor, Offset((midX - 8f) * s, (y0 + 35f) * s), Offset(midX * s, (y0 + 26f) * s), strokeW, StrokeCap.Round)
        drawLine(strokeColor, Offset(midX * s, (y0 + 26f) * s), Offset((midX + 8f) * s, (y0 + 35f) * s), strokeW, StrokeCap.Round)
        cy = y0 + h - textH / 2f - 1f
    } else {
        val (mainPath, extraPath) = buildShapePathPair(shape, x0, y0, w, h, s)
        if (selected) {
            drawPath(
                path = mainPath,
                color = palette.accent.copy(alpha = 0.24f * alpha),
                style = Stroke(width = 7f * s, join = StrokeJoin.Round),
            )
        }
        val fillColor = if (selected && variant != "solid") {
            lerp(palette.surface, palette.accent, if (isDark) 0.26f else 0.14f)
        } else {
            c.fill
        }
        drawPath(path = mainPath, color = fillColor.copy(alpha = fillColor.alpha * alpha), style = Fill)
        drawPath(
            path = mainPath,
            color = strokeColor,
            style = Stroke(width = (if (on) 1.8f else 1.3f) * s, join = StrokeJoin.Round),
        )
        if (extraPath != null) {
            drawPath(
                path = extraPath,
                color = strokeColor,
                style = Stroke(width = 1.2f * s, join = StrokeJoin.Round),
            )
        }
        if (shape == "cylinder") cy += 4f
        else if (shape == "document") cy -= 4f
    }
    val top = cy - textH / 2f
    val titleX = x0 + w / 2f + iconW / 2f
    drawVizTextBlock(title, titleX, top + title.h / 2f, c.text.copy(alpha = c.text.alpha * alpha), s)
    if (subText != null) {
        drawVizTextBlock(subText, x0 + w / 2f, top + title.h + 2f + subText.h / 2f, c.sub.copy(alpha = c.sub.alpha * alpha), s)
    }
}

private fun commandsToComposePath(cmds: List<VizPathCommand>, s: Float): Path = Path().apply {
    for (c in cmds) {
        when (c) {
            is VizPathCommand.MoveTo -> moveTo(c.x * s, c.y * s)
            is VizPathCommand.LineTo -> lineTo(c.x * s, c.y * s)
            is VizPathCommand.QuadTo -> quadraticTo(c.cx * s, c.cy * s, c.x * s, c.y * s)
            is VizPathCommand.CubicTo -> cubicTo(c.c1x * s, c.c1y * s, c.c2x * s, c.c2y * s, c.x * s, c.y * s)
        }
    }
}

private fun DrawScope.drawVizArrowHead(tip: VizPoint, from: VizPoint, color: Color, kind: String, s: Float) {
    val head = arrowHeadPoints(tip, from, kind)
    when (head.kind) {
        "cross" -> {
            if (head.points.size >= 2) {
                drawLine(color, Offset(head.points[0].x * s, head.points[0].y * s), Offset(head.points[1].x * s, head.points[1].y * s), 1.8f * s, StrokeCap.Round)
            }
            head.secondarySegment?.let { (a, b) ->
                drawLine(color, Offset(a.x * s, a.y * s), Offset(b.x * s, b.y * s), 1.8f * s, StrokeCap.Round)
            }
        }
        "open" -> if (head.points.size >= 3) {
            val p = Path().apply {
                moveTo(head.points[0].x * s, head.points[0].y * s)
                lineTo(head.points[1].x * s, head.points[1].y * s)
                lineTo(head.points[2].x * s, head.points[2].y * s)
            }
            drawPath(p, color, style = Stroke(width = 1.6f * s, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        else -> if (head.points.size >= 3) {
            val p = Path().apply {
                moveTo(head.points[0].x * s, head.points[0].y * s)
                lineTo(head.points[1].x * s, head.points[1].y * s)
                lineTo(head.points[2].x * s, head.points[2].y * s)
                close()
            }
            drawPath(p, color, style = Fill)
            drawPath(p, color, style = Stroke(width = 0.8f * s, join = StrokeJoin.Round))
        }
    }
}

private fun DrawScope.drawVizEdge(
    edge: VizEdge,
    geo: VizPlacedEdge,
    palette: SvgPalette,
    s: Float,
    on: Boolean,
    dim: Boolean,
    curved: Boolean,
) {
    if (geo.points.size < 2) return
    val isDark = palette.isDarkSurface()
    val alpha = if (dim) (if (isDark) 0.45f else 0.32f) else 1f
    val fallback = if (isDark) Color(0xFF8B98AD) else Color(0xFF76839A)
    val baseColor = if (on) palette.accent else (vizTint(edge.tone, palette, fallback) ?: fallback)
    val color = baseColor.copy(alpha = baseColor.alpha * alpha)

    var pts = geo.points
    val tip = pts.last()
    val before = pts[pts.size - 2]
    val tail = pts.first()
    val after = pts[1]
    val hasEnd = edge.arrow == "forward" || edge.arrow == "both"
    val hasStart = edge.arrow == "back" || edge.arrow == "both"
    if (hasEnd) pts = trimEnd(pts, 6f)
    if (hasStart) pts = trimEnd(pts.reversed(), 6f).reversed()

    val cmds = if (curved) buildCurvedPathCommands(pts, geo.label != null) else buildRoundedPathCommands(pts, 8f)
    val path = commandsToComposePath(cmds, s)
    val strokeW = ((if (edge.line == "thick") 2.8f else 1.5f) + (if (on) 0.5f else 0f)) * s
    drawPath(
        path = path,
        color = color,
        style = Stroke(
            width = strokeW,
            cap = if (edge.line == "dotted") StrokeCap.Round else StrokeCap.Butt,
            join = StrokeJoin.Round,
            pathEffect = vizDashEffect(edge.line, s),
        ),
    )
    if (hasEnd) drawVizArrowHead(tip, before, color, "filled", s)
    if (hasStart) drawVizArrowHead(tail, after, color, "filled", s)
}

private fun DrawScope.drawVizEdgeLabel(
    edge: VizEdge,
    geo: VizPlacedEdge,
    palette: SvgPalette,
    s: Float,
    on: Boolean,
    dim: Boolean,
) {
    val lab = geo.label ?: return
    val isDark = palette.isDarkSurface()
    val alpha = if (dim) (if (isDark) 0.45f else 0.32f) else 1f
    val b = lab.text
    drawRoundRect(
        color = palette.surface.copy(alpha = 0.94f * alpha),
        topLeft = Offset((lab.x - b.w / 2f - 3f) * s, (lab.y - b.h / 2f - 1f) * s),
        size = Size((b.w + 6f) * s, (b.h + 2f) * s),
        cornerRadius = CornerRadius(4f * s, 4f * s),
    )
    val toned = vizTint(edge.tone, palette, null)
    val textColor = (if (on) palette.accent else toned ?: palette.mutedForeground).let { it.copy(alpha = it.alpha * alpha) }
    drawVizTextBlock(b, lab.x, lab.y, textColor, s)
}

@Composable
private fun VizDiagramFrame(
    layoutW: Float,
    layoutH: Float,
    availDp: Float,
    fitAll: Boolean,
    onToggleFit: () -> Unit,
    palette: SvgPalette,
    alt: String,
    content: @Composable (scale: Float) -> Unit,
) {
    val safeW = layoutW.coerceAtLeast(1f)
    val safeH = layoutH.coerceAtLeast(1f)
    val fit = min(1f, availDp / safeW)
    val overflow = fit < VIZ_MIN_SCALE
    val scale = if (overflow && !fitAll) max(fit, 0.92f) else fit
    val canvasW = ceil(safeW * scale).dp
    val canvasH = ceil(safeH * scale).dp

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = alt },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (overflow) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (fitAll) "已缩至全图" else "左右滑动查看全图",
                    fontSize = 11.sp,
                    color = palette.mutedForeground,
                )
                Text(
                    text = if (fitAll) "放大查看" else "缩放至全图",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(palette.accent.copy(alpha = 0.10f))
                        .clickable { onToggleFit() }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
        if (overflow && !fitAll) {
            val scrollState = rememberScrollState()
            Box(Modifier.fillMaxWidth()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(scrollState),
                ) {
                    Box(Modifier.size(canvasW, canvasH)) {
                        content(scale)
                    }
                }
                if (scrollState.value > 4) {
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .width(18.dp)
                            .height(canvasH)
                            .background(Brush.horizontalGradient(listOf(palette.surface.copy(alpha = 0.85f), Color.Transparent))),
                    )
                }
                if (scrollState.value < scrollState.maxValue - 4) {
                    Box(
                        Modifier
                            .align(Alignment.CenterEnd)
                            .width(18.dp)
                            .height(canvasH)
                            .background(Brush.horizontalGradient(listOf(Color.Transparent, palette.surface.copy(alpha = 0.85f)))),
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(canvasW, canvasH)) {
                    content(scale)
                }
            }
        }
    }
}

// ===================== Flow / Tree Renderer (RikkaVizLayered + RikkaVizTree) =====================

@Composable
internal fun RenderFlow(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val isTree = node.name == "Tree" || vizWord(props["layout"]) in setOf("tree", "outline")
    val model = remember(props["nodes"], props["edges"], props["groups"], props["direction"], props["routing"], props["highlight"], isTree) {
        normalizeGraph(props, isTree = isTree)
    }
    if (model.nodes.isEmpty()) return DiagramFallback(props, ctx)

    var selection by remember(node.pos) { mutableStateOf("") }
    var folded by remember(node.pos) {
        mutableStateOf(model.nodes.filter { it.collapsed }.mapTo(HashSet()) { it.id }.toSet())
    }
    var fitAll by remember(node.pos) { mutableStateOf(false) }

    val selected = if ("selected" in props) vizText(props["selected"]) else selection
    val palette = ctx.palette
    val isDark = palette.isDarkSurface()
    val fontScale = LocalDensity.current.fontScale.coerceIn(0.8f, 1.8f)
    val mode = vizPick(props["layout"], listOf("auto", "tidy", "outline"), mapOf("tree" to "auto", "flow" to "auto"), "auto")

    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val availDp = maxWidth.value.coerceAtLeast(180f)
        val geo = remember(model, isTree, mode, availDp, fontScale, folded) {
            if (isTree) layoutTree(model, availDp, folded, mode, fontScale)
            else layoutFlow(model, availDp, fontScale)
        }
        val forest = remember(geo) { geo.forest ?: buildForest(model) }

        val trail = remember(selected, forest) {
            val nodesSet = HashSet<String>()
            val edgesSet = HashSet<Int>()
            var cur = selected
            var k = 0
            while (cur in forest.byId && cur !in nodesSet && k < 80) {
                nodesSet.add(cur)
                val e = forest.parentEdge[cur] ?: break
                edgesSet.add(e.i)
                cur = e.from
                k++
            }
            nodesSet to edgesSet
        }
        val litOrder = remember(props["highlight"], forest) {
            (props["highlight"] as? List<*>).orEmpty().map { vizText(it) }
        }
        val litSet = remember(litOrder, forest) {
            litOrder.filterTo(HashSet()) { it in forest.byId }
        }
        val litSteps = remember(litOrder) {
            val s = HashSet<String>()
            for (i in 1 until litOrder.size) s.add("${litOrder[i - 1]}\u0000${litOrder[i]}")
            s
        }
        val focus = litSet.isNotEmpty()
        val curved = model.routing == "curved" ||
            (model.routing == "auto" && isTree && geo.mode == "tidy" && (geo.direction == "right" || geo.direction == "left"))
        val byIndex = remember(model) { model.edges.associateBy { it.i } }
        val groupMeta = remember(model) { model.groups.associateBy { it.id } }

        val foldAnchors = remember(geo, isTree, forest, folded) {
            if (!isTree || !forest.isForest) emptyList()
            else geo.nodes.mapNotNull { n ->
                val kids = forest.kids[n.id].orEmpty()
                if (kids.isEmpty()) return@mapNotNull null
                val closed = n.id in folded
                val allLeafKids = kids.size > 1 && kids.all { k -> forest.kids[k].orEmpty().isEmpty() || k in folded }
                val pt = when {
                    geo.mode == "outline" -> VizPoint(n.x + n.w / 2f + 15f, n.y)
                    geo.direction == "right" -> VizPoint(n.x + n.w / 2f, n.y)
                    geo.direction == "left" -> VizPoint(n.x - n.w / 2f, n.y)
                    geo.mode == "stacked" && !closed && allLeafKids -> VizPoint(n.x - n.w / 2f + 9f, n.y + n.h / 2f)
                    else -> VizPoint(n.x, n.y + if (geo.direction == "up") -n.h / 2f else n.h / 2f)
                }
                Triple(n.id, closed, pt)
            }
        }

        val alt = props["alt"]?.toString()?.takeIf { it.isNotBlank() } ?: model.nodes.joinToString("、") { it.label }
        VizDiagramFrame(
            layoutW = geo.w,
            layoutH = geo.h,
            availDp = availDp,
            fitAll = fitAll,
            onToggleFit = { fitAll = !fitAll },
            palette = palette,
            alt = alt,
        ) { scale ->
            val density = LocalDensity.current.density
            val pxScale = scale * density
            Box(Modifier.fillMaxSize()) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(geo, foldAnchors, pxScale) {
                            detectTapGestures { offset ->
                                val lx = offset.x / pxScale
                                val ly = offset.y / pxScale
                                // Fold badges take hit priority
                                for ((nid, closed, pt) in foldAnchors) {
                                    if (hypot(lx - pt.x, ly - pt.y) <= 18f) {
                                        folded = if (closed) folded - nid else folded + nid
                                        return@detectTapGestures
                                    }
                                }
                                // Node selection
                                for (n in geo.nodes.asReversed()) {
                                    if (lx >= n.x - n.w / 2f - 4f && lx <= n.x + n.w / 2f + 4f &&
                                        ly >= n.y - n.h / 2f - 4f && ly <= n.y + n.h / 2f + 4f
                                    ) {
                                        selection = n.id
                                        emitDiagramValue(node, ctx, "selected", n.id)
                                        return@detectTapGestures
                                    }
                                }
                            }
                        },
                ) {
                    val s = pxScale
                    // 1. Group container boxes
                    for (g in geo.groups) {
                        val meta = groupMeta[g.id]
                        val fallback = if (isDark) Color(0xFF8B98AD) else Color(0xFF64748B)
                        val color = vizTint(meta?.tone, palette, fallback) ?: fallback
                        drawRoundRect(
                            color = color.copy(alpha = if (isDark) 0.10f else 0.06f),
                            topLeft = Offset(g.x * s, g.y * s),
                            size = Size(g.w * s, g.h * s),
                            cornerRadius = CornerRadius(12f * s, 12f * s),
                        )
                        drawRoundRect(
                            color = color.copy(alpha = 0.50f),
                            topLeft = Offset(g.x * s, g.y * s),
                            size = Size(g.w * s, g.h * s),
                            cornerRadius = CornerRadius(12f * s, 12f * s),
                            style = Stroke(width = 1f * s, pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f * s, 4f * s))),
                        )
                    }

                    // 2. Edges (inactive first, active on top)
                    fun edgeFlags(e: VizEdge): Pair<Boolean, Boolean> {
                        if (focus) {
                            val on = "${e.from}\u0000${e.to}" in litSteps ||
                                (e.arrow != "forward" && "${e.to}\u0000${e.from}" in litSteps)
                            return on to !on
                        }
                        return (e.i in trail.second) to false
                    }
                    val ordered = geo.edges.sortedBy { pe ->
                        val e = byIndex[pe.i]
                        if (e != null && edgeFlags(e).first) 1 else 0
                    }
                    for (pe in ordered) {
                        val e = byIndex[pe.i] ?: continue
                        val (on, dim) = edgeFlags(e)
                        drawVizEdge(e, pe, palette, s, on, dim, curved)
                    }
                    for (pe in ordered) {
                        val e = byIndex[pe.i] ?: continue
                        val (on, dim) = edgeFlags(e)
                        drawVizEdgeLabel(e, pe, palette, s, on, dim)
                    }

                    // 3. Smart group headers avoiding crossing edges
                    for (g in geo.groups) {
                        val meta = groupMeta[g.id] ?: continue
                        val fallback = if (isDark) Color(0xFF8B98AD) else Color(0xFF64748B)
                        val color = vizTint(meta.tone, palette, fallback) ?: fallback
                        val tw = defaultVizMeasureWidth(meta.label, 11f * fontScale, true)
                        fun hits(xPos: Float): Int = geo.edges.sumOf { pe ->
                            var c = 0
                            for (i in 1 until pe.points.size) {
                                val r = pe.points[i - 1]
                                val q = pe.points[i]
                                if (max(q.x, r.x) > xPos - 4f && min(q.x, r.x) < xPos + tw + 4f &&
                                    max(q.y, r.y) > g.y && min(q.y, r.y) < g.y + 22f * fontScale
                                ) c++
                            }
                            c
                        }
                        val spots = listOf(g.x + 11f, g.x + g.w - tw - 11f, g.x + (g.w - tw) / 2f)
                        val bestX = spots.minByOrNull { hits(it) } ?: (g.x + 11f)
                        val pillBg = lerp(palette.surface, color, if (isDark) 0.10f else 0.06f)
                        drawRoundRect(
                            color = pillBg,
                            topLeft = Offset((bestX - 3f) * s, (g.y + 5f) * s),
                            size = Size((tw + 6f) * s, (14f * fontScale) * s),
                            cornerRadius = CornerRadius(4f * s, 4f * s),
                        )
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            this.color = lerp(palette.foreground, color, 0.6f).toArgb()
                            textSize = 11f * fontScale * s
                            typeface = Typeface.DEFAULT_BOLD
                            textAlign = Paint.Align.LEFT
                        }
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawText(meta.label, bestX * s, (g.y + 11f * fontScale + 5f) * s, paint)
                        }
                    }

                    // 4. Placed vector nodes
                    for (n in geo.nodes) {
                        val on = if (focus) n.id in litSet else n.id in trail.first
                        drawVizNode(
                            x = n.x, y = n.y, w = n.w, h = n.h,
                            shape = n.shape, tone = n.tone, variant = n.variant,
                            title = n.title, subText = n.subText,
                            iconW = n.iconW, textH = n.textH,
                            palette = palette, s = s,
                            on = on, selected = n.id == selected, dim = focus && !on,
                        )
                    }

                    // 5. Tree rim fold badges
                    for ((nid, closed, pt) in foldAnchors) {
                        val r = if (closed) 8.5f else 6.5f
                        val fill = if (closed) palette.accent else palette.surface
                        val stroke = if (closed) palette.accent else lerp(palette.surface, palette.mutedForeground, 0.7f)
                        drawCircle(fill, radius = r * s, center = Offset(pt.x * s, pt.y * s))
                        drawCircle(stroke, radius = r * s, center = Offset(pt.x * s, pt.y * s), style = Stroke(width = 1.2f * s))
                        if (closed) {
                            val count = geo.hiddenCounts[nid] ?: 0
                            val fg = if (bestTextOn(palette.accent.toArgb())) Color(0xFF081221) else Color.White
                            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                this.color = fg.toArgb()
                                textSize = 9.5f * s
                                textAlign = Paint.Align.CENTER
                                typeface = Typeface.DEFAULT_BOLD
                            }
                            drawIntoCanvas { canvas ->
                                canvas.nativeCanvas.drawText(count.toString(), pt.x * s, (pt.y + 3.3f) * s, p)
                            }
                        } else {
                            drawLine(
                                color = palette.mutedForeground,
                                start = Offset((pt.x - 3f) * s, pt.y * s),
                                end = Offset((pt.x + 3f) * s, pt.y * s),
                                strokeWidth = 1.5f * s,
                                cap = StrokeCap.Round,
                            )
                        }
                    }
                }

                // Overlay crisp Lucide icons for nodes that specify `icon`
                for (n in geo.nodes) {
                    if (n.icon.isEmpty() || n.iconW <= 0f) continue
                    val on = if (focus) n.id in litSet else n.id in trail.first
                    val c = vizNodeColors(n.tone, n.variant, palette)
                    val iconTint = if (n.variant == "solid") c.text else (vizTint(n.tone, palette, palette.mutedForeground) ?: palette.mutedForeground)
                    val cyOffset = when (n.shape) {
                        "actor" -> n.h - n.textH / 2f - 1f
                        "cylinder" -> n.h / 2f + 4f
                        "document" -> n.h / 2f - 4f
                        else -> n.h / 2f
                    }
                    val top = cyOffset - n.textH / 2f
                    val titleX = n.w / 2f + n.iconW / 2f
                    val iconSize = (n.iconW - 6f).coerceAtLeast(10f)
                    val ix = (n.x - n.w / 2f + titleX - n.title.w / 2f - n.iconW) * scale
                    val iy = (n.y - n.h / 2f + top + n.title.h / 2f - iconSize / 2f) * scale
                    Box(Modifier.offset(x = ix.dp, y = iy.dp)) {
                        RikkaUiIcons.RikkaIcon(
                            name = n.icon,
                            size = (iconSize * scale).dp,
                            tint = if (focus && !on) iconTint.copy(alpha = 0.45f) else iconTint,
                            variant = "line",
                        )
                    }
                }
            }
        }
    }
}

// ===================== Sequence Renderer (RikkaVizSequence) =====================

@Composable
internal fun RenderSequence(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val model = remember(props["participants"], props["messages"], props["activations"]) {
        normalizeSequence(props)
    }
    if (model.messages.isEmpty()) return DiagramFallback(props, ctx)

    var index by remember(node.pos) { mutableIntStateOf(-1) }
    var fitAll by remember(node.pos) { mutableStateOf(false) }
    val current = (props["step"] as? Number)?.toDouble()?.takeIf { it.isFinite() }?.toInt() ?: index
    val reveal = RikkaUiExpr.isTruthy(props["reveal"])
    val palette = ctx.palette
    val isDark = palette.isDarkSurface()
    val fontScale = LocalDensity.current.fontScale.coerceIn(0.8f, 1.8f)

    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val availDp = maxWidth.value.coerceAtLeast(180f)
        val geo = remember(model, availDp, fontScale) {
            layoutSequence(model, availDp, fontScale)
        }
        val alt = props["alt"]?.toString()?.takeIf { it.isNotBlank() } ?: geo.actors.joinToString("、") { it.label }
        val dimAlpha = if (isDark) 0.48f else 0.35f
        fun isFuture(stepIdx: Int): Boolean = reveal && current >= 0 && stepIdx > current

        VizDiagramFrame(
            layoutW = geo.w,
            layoutH = geo.h,
            availDp = availDp,
            fitAll = fitAll,
            onToggleFit = { fitAll = !fitAll },
            palette = palette,
            alt = alt,
        ) { scale ->
            val density = LocalDensity.current.density
            val pxScale = scale * density
            val active = geo.messages.getOrNull(current)
            val lineCol = if (isDark) Color(0xFF5D6A80) else Color(0xFFA9B4C4)

            Box(Modifier.fillMaxSize()) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(geo, pxScale) {
                            detectTapGestures { offset ->
                                val ly = offset.y / pxScale
                                for (m in geo.messages) {
                                    if (ly >= m.top && ly <= m.bottom) {
                                        index = m.index
                                        emitDiagramValue(node, ctx, "step", m.index.toDouble())
                                        return@detectTapGestures
                                    }
                                }
                            }
                        },
                ) {
                    val s = pxScale
                    // 1. UML fragment block boxes
                    for (b in geo.blocks) {
                        val alpha = if (isFuture(b.firstStep)) dimAlpha else 1f
                        val fallback = if (isDark) Color(0xFF8B98AD) else Color(0xFF64748B)
                        val color = vizTint(b.tone, palette, fallback) ?: fallback
                        drawRoundRect(
                            color = color.copy(alpha = (if (isDark) 0.09f else 0.05f) * alpha),
                            topLeft = Offset(b.x * s, b.y * s),
                            size = Size(b.w * s, b.h * s),
                            cornerRadius = CornerRadius(6f * s, 6f * s),
                        )
                        drawRoundRect(
                            color = color.copy(alpha = 0.65f * alpha),
                            topLeft = Offset(b.x * s, b.y * s),
                            size = Size(b.w * s, b.h * s),
                            cornerRadius = CornerRadius(6f * s, 6f * s),
                            style = Stroke(width = 1f * s),
                        )
                    }

                    // 2. Lifelines
                    for (x in geo.xs) {
                        drawLine(
                            color = lineCol,
                            start = Offset(x * s, geo.headH * s),
                            end = Offset(x * s, geo.bodyEnd * s),
                            strokeWidth = 1.1f * s,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f * s, 4f * s)),
                        )
                    }

                    // 3. Activation bars (with reveal split support)
                    val neutralBarBase = if (isDark) Color(0xFF94A3B8) else Color(0xFF64748B)
                    val idleFill = lerp(palette.surface, neutralBarBase, 0.24f)
                    val idleStroke = lerp(palette.surface, neutralBarBase, 0.75f)
                    for (b in geo.bars) {
                        val on = active != null && active.y >= b.y - 1f && active.y <= b.y + b.h + 1f &&
                            (active.a == b.lane || active.b == b.lane)
                        val fill = if (on) lerp(palette.surface, palette.accent, 0.35f) else idleFill
                        val stroke = if (on) palette.accent else idleStroke
                        if (reveal && current >= 0 && active != null && b.startIndex <= current && b.endIndex > current &&
                            active.y >= b.y - 1f && active.y < b.y + b.h - 4f
                        ) {
                            val splitY = min(b.y + b.h - 2f, max(b.y + 6f, active.y + 4f))
                            drawRoundRect(fill, Offset(b.x * s, b.y * s), Size(b.w * s, (splitY - b.y) * s), CornerRadius(2f * s, 2f * s))
                            drawRoundRect(stroke, Offset(b.x * s, b.y * s), Size(b.w * s, (splitY - b.y) * s), CornerRadius(2f * s, 2f * s), style = Stroke(1f * s))
                            drawRoundRect(idleFill.copy(alpha = dimAlpha), Offset(b.x * s, splitY * s), Size(b.w * s, (b.y + b.h - splitY) * s), CornerRadius(2f * s, 2f * s))
                            drawRoundRect(idleStroke.copy(alpha = dimAlpha), Offset(b.x * s, splitY * s), Size(b.w * s, (b.y + b.h - splitY) * s), CornerRadius(2f * s, 2f * s), style = Stroke(1f * s))
                        } else {
                            val alpha = if (isFuture(b.startIndex)) dimAlpha else 1f
                            drawRoundRect(fill.copy(alpha = fill.alpha * alpha), Offset(b.x * s, b.y * s), Size(b.w * s, b.h * s), CornerRadius(2f * s, 2f * s))
                            drawRoundRect(stroke.copy(alpha = stroke.alpha * alpha), Offset(b.x * s, b.y * s), Size(b.w * s, b.h * s), CornerRadius(2f * s, 2f * s), style = Stroke(1f * s))
                        }
                    }

                    // 4. UML fragment notched keyword tags, branch dividers, and guard pills
                    for (b in geo.blocks) {
                        val blockFuture = isFuture(b.firstStep)
                        val fallback = if (isDark) Color(0xFF8B98AD) else Color(0xFF64748B)
                        val color = vizTint(b.tone, palette, fallback) ?: fallback
                        b.parts.forEachIndexed { idx, part ->
                            val alpha = if (blockFuture || isFuture(part.firstStep)) dimAlpha else 1f
                            if (idx > 0) {
                                drawLine(
                                    color = color.copy(alpha = 0.65f * alpha),
                                    start = Offset(b.x * s, (part.y - 4f) * s),
                                    end = Offset((b.x + b.w) * s, (part.y - 4f) * s),
                                    strokeWidth = 1f * s,
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * s, 4f * s)),
                                )
                            } else {
                                val hgt = 16f * fontScale
                                val tagPath = Path().apply {
                                    moveTo(b.x * s, (b.y + 6f) * s)
                                    quadraticTo(b.x * s, b.y * s, (b.x + 6f) * s, b.y * s)
                                    lineTo((b.x + b.tagW) * s, b.y * s)
                                    lineTo((b.x + b.tagW) * s, (b.y + hgt - 5f) * s)
                                    lineTo((b.x + b.tagW - 5f) * s, (b.y + hgt) * s)
                                    lineTo(b.x * s, (b.y + hgt) * s)
                                    close()
                                }
                                val tagFill = lerp(palette.surface, color, 0.22f)
                                drawPath(tagPath, tagFill.copy(alpha = tagFill.alpha * alpha), style = Fill)
                                drawPath(tagPath, color.copy(alpha = 0.65f * alpha), style = Stroke(1f * s))
                                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                    this.color = lerp(palette.foreground, color, 0.4f).let { it.copy(alpha = it.alpha * alpha) }.toArgb()
                                    textSize = 11f * fontScale * s
                                    typeface = Typeface.DEFAULT_BOLD
                                    textAlign = Paint.Align.LEFT
                                }
                                drawIntoCanvas { canvas ->
                                    canvas.nativeCanvas.drawText(b.kind, (b.x + 7f) * s, (b.y + hgt * 0.5f + 4f * fontScale) * s, p)
                                }
                            }
                            if (part.box.w > 0f) {
                                drawRoundRect(
                                    color = palette.surface.copy(alpha = 0.96f * alpha),
                                    topLeft = Offset((part.x - 3f) * s, part.y * s),
                                    size = Size((part.box.w + 6f) * s, (part.box.h + 2f) * s),
                                    cornerRadius = CornerRadius(4f * s, 4f * s),
                                )
                                drawVizTextBlock(
                                    part.box,
                                    part.x,
                                    part.y + 1f + part.box.h / 2f,
                                    lerp(palette.foreground, color, 0.4f).let { it.copy(alpha = it.alpha * alpha) },
                                    s,
                                    align = Paint.Align.LEFT,
                                )
                            }
                        }
                    }

                    // 5. Dividers
                    for (d in geo.dividers) {
                        val alpha = if (isFuture(d.firstStep)) dimAlpha else 1f
                        drawLine(lineCol.copy(alpha = lineCol.alpha * alpha), Offset(2f * s, d.y * s), Offset((geo.w - 2f) * s, d.y * s), 1.2f * s)
                        val pillFill = lerp(palette.surface, palette.mutedForeground, 0.14f)
                        drawRoundRect(
                            color = pillFill.copy(alpha = pillFill.alpha * alpha),
                            topLeft = Offset((geo.w / 2f - d.box.w / 2f - 10f) * s, (d.y - d.box.h / 2f - 2f) * s),
                            size = Size((d.box.w + 20f) * s, (d.box.h + 4f) * s),
                            cornerRadius = CornerRadius(9f * s, 9f * s),
                        )
                        drawRoundRect(
                            color = lineCol.copy(alpha = lineCol.alpha * alpha),
                            topLeft = Offset((geo.w / 2f - d.box.w / 2f - 10f) * s, (d.y - d.box.h / 2f - 2f) * s),
                            size = Size((d.box.w + 20f) * s, (d.box.h + 4f) * s),
                            cornerRadius = CornerRadius(9f * s, 9f * s),
                            style = Stroke(1f * s),
                        )
                        drawVizTextBlock(d.box, geo.w / 2f, d.y, palette.foreground.copy(alpha = alpha), s)
                    }

                    // 6. Positioned dog-ear notes
                    for (q in geo.notes) {
                        val alpha = if (isFuture(q.afterStep)) dimAlpha else 1f
                        val color = vizTint(q.tone, palette, palette.warning) ?: palette.warning
                        val fill = lerp(palette.surface, color, if (isDark) 0.20f else 0.12f)
                        val stroke = lerp(palette.surface, color, 0.60f)
                        val (mainPath, extraPath) = buildShapePathPair("note", q.x, q.y, q.w, q.h, s)
                        drawPath(mainPath, fill.copy(alpha = fill.alpha * alpha), style = Fill)
                        drawPath(mainPath, stroke.copy(alpha = stroke.alpha * alpha), style = Stroke(1f * s))
                        if (extraPath != null) drawPath(extraPath, stroke.copy(alpha = stroke.alpha * alpha), style = Stroke(1f * s))
                        drawVizTextBlock(q.box, q.x + q.w / 2f, q.y + q.h / 2f, palette.foreground.copy(alpha = alpha), s)
                    }

                    // 7. Messages
                    for (m in geo.messages) {
                        val on = m.index == current
                        val alpha = if (isFuture(m.index)) dimAlpha else 1f
                        val fallback = if (isDark) Color(0xFFA9B5C8) else Color(0xFF4B586C)
                        val baseCol = if (on) palette.accent else (vizTint(m.tone, palette, fallback) ?: fallback)
                        val color = baseCol.copy(alpha = baseCol.alpha * alpha)
                        if (on) {
                            val lo = max(0f, minOf(m.x0, m.x1, m.labelX - m.box.w / 2f, if (m.a == m.b && m.loopSign < 0) geo.xs[m.a] - 30f else Float.POSITIVE_INFINITY) - 6f)
                            val hi = min(geo.w, maxOf(m.x0, m.x1, m.labelX + m.box.w / 2f, if (m.a == m.b && m.loopSign > 0) geo.xs[m.a] + 30f else 0f) + 6f)
                            drawRoundRect(
                                color = palette.accent.copy(alpha = 0.10f),
                                topLeft = Offset(lo * s, m.top * s),
                                size = Size((hi - lo).coerceAtLeast(1f) * s, (m.bottom - m.top).coerceAtLeast(1f) * s),
                                cornerRadius = CornerRadius(6f * s, 6f * s),
                            )
                        }
                        val strokeW = (if (m.line == "thick") 2.6f else 1.5f) * s
                        val effect = vizDashEffect(m.line, s)
                        val tip: VizPoint
                        val from: VizPoint
                        val tail: VizPoint
                        if (m.a == m.b) {
                            val out = geo.xs[m.a] + m.loopSign * 26f
                            tip = VizPoint(m.x1, m.y)
                            from = VizPoint(out, m.y)
                            tail = VizPoint(m.x0, m.y0)
                            val cmds = buildRoundedPathCommands(
                                listOf(tail, VizPoint(out, m.y0), from, VizPoint(m.x1 + m.loopSign * 5f, m.y)),
                                5f,
                            )
                            drawPath(
                                commandsToComposePath(cmds, s),
                                color = color,
                                style = Stroke(width = strokeW, join = StrokeJoin.Round, pathEffect = effect),
                            )
                        } else {
                            val dir = sign(m.x1 - m.x0)
                            tip = VizPoint(m.x1, m.y)
                            tail = VizPoint(m.x0, m.y)
                            from = tail
                            val end = m.arrow == "forward" || m.arrow == "both"
                            val start = m.arrow == "back" || m.arrow == "both"
                            val xStart = m.x0 + if (start) dir * 6f else 0f
                            val xEnd = m.x1 - if (end && m.head != "open") dir * 6f else 0f
                            drawLine(
                                color = color,
                                start = Offset(xStart * s, m.y * s),
                                end = Offset(xEnd * s, m.y * s),
                                strokeWidth = strokeW,
                                cap = if (m.line == "dotted") StrokeCap.Round else StrokeCap.Butt,
                                pathEffect = effect,
                            )
                        }
                        val headKind = m.head.ifEmpty { if (m.isReturn) "open" else "filled" }
                        if (m.arrow == "forward" || m.arrow == "both") drawVizArrowHead(tip, from, color, headKind, s)
                        if (m.arrow == "back" || m.arrow == "both") {
                            val backRef = if (m.a == m.b) VizPoint(tail.x + m.loopSign * 9f, tail.y) else tip
                            drawVizArrowHead(tail, backRef, color, headKind, s)
                        }
                        if (m.box.w > 0f) {
                            val labelBg = if (on) lerp(palette.surface, palette.accent, 0.10f) else palette.surface.copy(alpha = 0.90f * alpha)
                            drawRoundRect(
                                color = labelBg,
                                topLeft = Offset((m.labelX - m.box.w / 2f - 3f) * s, (m.labelY - m.box.h / 2f) * s),
                                size = Size((m.box.w + 6f) * s, m.box.h * s),
                                cornerRadius = CornerRadius(3f * s, 3f * s),
                            )
                            val labelColor = when {
                                on -> palette.accent
                                !m.tone.isNullOrBlank() -> color
                                else -> palette.foreground.copy(alpha = alpha)
                            }
                            drawVizTextBlock(m.box, m.labelX, m.labelY, labelColor, s, boldOverride = on)
                        }
                    }

                    // 8. Top & optional footer actor boxes
                    fun drawActorsAt(yOffset: Float) {
                        geo.actors.forEachIndexed { idx, a ->
                            val isActiveActor = active != null && (active.a == idx || active.b == idx)
                            drawVizNode(
                                x = a.x, y = a.y + yOffset, w = a.w, h = a.h,
                                shape = a.shape, tone = a.tone, variant = a.variant,
                                title = a.title, subText = a.subText,
                                iconW = a.iconW, textH = a.textH,
                                palette = palette, s = s,
                                on = isActiveActor, selected = false, dim = false,
                            )
                        }
                    }
                    drawActorsAt(0f)
                    if (geo.footer) drawActorsAt(geo.bodyEnd)
                }

                // Actor icon overlays (top & optional footer)
                val actorYOffsets = if (geo.footer) listOf(0f, geo.bodyEnd) else listOf(0f)
                for (yOff in actorYOffsets) {
                    for (a in geo.actors) {
                        if (a.icon.isEmpty() || a.iconW <= 0f) continue
                        val c = vizNodeColors(a.tone, a.variant, palette)
                        val iconTint = if (a.variant == "solid") c.text else (vizTint(a.tone, palette, palette.mutedForeground) ?: palette.mutedForeground)
                        val cyOffset = when (a.shape) {
                            "actor" -> a.h - a.textH / 2f - 1f
                            "cylinder" -> a.h / 2f + 4f
                            "document" -> a.h / 2f - 4f
                            else -> a.h / 2f
                        }
                        val top = cyOffset - a.textH / 2f
                        val titleX = a.w / 2f + a.iconW / 2f
                        val iconSize = (a.iconW - 6f).coerceAtLeast(10f)
                        val ix = (a.x - a.w / 2f + titleX - a.title.w / 2f - a.iconW) * scale
                        val iy = (a.y + yOff - a.h / 2f + top + a.title.h / 2f - iconSize / 2f) * scale
                        Box(Modifier.offset(x = ix.dp, y = iy.dp)) {
                            RikkaUiIcons.RikkaIcon(
                                name = a.icon,
                                size = (iconSize * scale).dp,
                                tint = iconTint,
                                variant = "line",
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiagramFallback(props: Map<String, Any?>, ctx: RenderCtx) {
    val label = (props["alt"] ?: props["title"]).diagramText()
    if (label.isNotEmpty()) Text(label, color = ctx.palette.mutedForeground)
}
