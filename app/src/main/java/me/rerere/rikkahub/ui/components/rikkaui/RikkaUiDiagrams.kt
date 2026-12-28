package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.R

internal data class DiagramNode(val id: String, val label: String)
internal data class DiagramEdge(val from: String, val to: String, val label: String)

private fun Any?.diagramText() = when (this) {
    is String, is Number -> RikkaUiExpr.displayValue(this).orEmpty().trim().take(200)
    else -> ""
}

internal fun diagramNodes(input: Any?): List<DiagramNode> = (input as? List<*>).orEmpty().take(64).mapNotNull {
    val row = it as? Map<*, *>
    val id = (row?.get("id") ?: it).diagramText()
    if (id.isBlank()) null else DiagramNode(id, (row?.get("label") ?: row?.get("name")).diagramText().ifBlank { id })
}.distinctBy { it.id }

internal fun diagramEdges(input: Any?, ids: Set<String>): List<DiagramEdge> =
    (input as? List<*>).orEmpty().take(128).mapNotNull {
        val row = it as? Map<*, *> ?: return@mapNotNull null
        val from = row["from"].diagramText()
        val to = row["to"].diagramText()
        if (from !in ids || to !in ids) null else DiagramEdge(from, to, (row["label"] ?: row["text"]).diagramText())
    }

/** A forest for the outline, plus all cross/back edges for diamonds, shared children and loops. */
internal class FlowDiagram(rawNodes: Any?, rawEdges: Any?) {
    val nodes = diagramNodes(rawNodes).associateBy { it.id }
    val edges = (diagramEdges(rawEdges, nodes.keys) + (rawNodes as? List<*>).orEmpty().take(64).mapNotNull {
        val row = it as? Map<*, *> ?: return@mapNotNull null
        val parent = row["parent"].diagramText()
        val id = row["id"].diagramText()
        if (parent in nodes && id in nodes) DiagramEdge(parent, id, "") else null
    }).distinct().take(128)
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

    /** Only use a layered diagram when every arrow can be routed between adjacent rows. */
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

internal data class SequenceModel(
    val actors: List<DiagramNode>,
    val messages: List<DiagramEdge>,
    val laneIndices: Map<String, Int>,
)

internal fun buildSequence(participants: Any?, messages: Any?): SequenceModel {
    val actors = diagramNodes(participants)
    val ids = actors.mapTo(HashSet<String>()) { it.id }
    val edges = diagramEdges(messages, ids)
    val lanes = LinkedHashMap<String, Int>(actors.size)
    actors.forEachIndexed { index, actor -> lanes[actor.id] = index }
    return SequenceModel(actors, edges, lanes)
}

internal fun emitDiagramValue(node: RikkaNode.ElementNode, ctx: RenderCtx, name: String, value: Any) {
    findBindExpr(node, name)?.let { ctx.surface.writeBinding(it, value, ctx.scope) }
    findHandlerExpr(node, "change")?.let { ctx.surface.runHandler(it, ctx.scope, value) }
}

private fun DrawScope.arrow(start: Offset, end: Offset, color: Color) {
    val vector = end - start
    val length = vector.getDistance()
    if (length < 1f) return
    val unit = vector / length
    val back = end - unit * 6.dp.toPx()
    val normal = Offset(-unit.y, unit.x) * 3.dp.toPx()
    fun project(p: Offset) = if (layoutDirection == LayoutDirection.Rtl) Offset(size.width - p.x, p.y) else p
    drawLine(color, project(start), project(end), 1.5.dp.toPx())
    drawLine(color, project(back + normal), project(end), 1.5.dp.toPx())
    drawLine(color, project(back - normal), project(end), 1.5.dp.toPx())
}

@Composable
internal fun RenderFlow(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val graph = remember(props["nodes"], props["edges"]) { FlowDiagram(props["nodes"], props["edges"]) }
    if (graph.nodes.isEmpty()) return DiagramFallback(props, ctx)
    var selection by remember(node.pos) { mutableStateOf("") }
    var folded by remember(node.pos) { mutableStateOf(emptySet<String>()) }
    val selected = if ("selected" in props) props["selected"].diagramText() else selection
    val path = graph.ancestors(selected) + selected
    val palette = ctx.palette
    val tree = node.name == "Tree" || props["layout"] == "tree"
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val maxColumns = (maxWidth.value / (108 * scale)).toInt().coerceIn(1, 4)
        val layers = remember(graph, tree, maxColumns) { if (tree) null else graph.layers(maxColumns) }
        @Composable
        fun item(id: String, modifier: Modifier) {
            val shape = RoundedCornerShape(12.dp)
            val active = id in path
            val incoming = if (layers == null) listOfNotNull(graph.parent[id]) else graph.incoming[id].orEmpty()
            val links = incoming.map { e -> listOfNotNull(graph.nodes[e.from]?.label, e.label.takeIf(String::isNotBlank)).joinToString(" · ") }
            val label = graph.nodes.getValue(id).label
            Row(modifier.heightIn(min = 48.dp).clip(shape)
                .background(if (active) palette.accent.copy(alpha = .12f) else palette.muted.copy(alpha = .5f))
                .border(1.dp, if (active) palette.accent else palette.border, shape)
                .semantics {
                    contentDescription = (links + label).joinToString(" → ")
                    this.selected = id == selected
                }
                .clickable {
                    selection = id
                    emitDiagramValue(node, ctx, "selected", id)
                }, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val hint = if (incoming.size > 1) links.joinToString(" / ") else incoming.firstOrNull()?.label.orEmpty()
                    if (hint.isNotBlank()) Text(hint, fontSize = 12.sp, color = palette.mutedForeground, textAlign = TextAlign.Center)
                    Text(label, color = if (active) palette.accent else palette.foreground, fontSize = 14.sp,
                        fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
                    if (layers == null) graph.children[id].orEmpty().filter { graph.parent[it.to] != it }.forEach {
                        Text("${it.label} → ${graph.nodes[it.to]?.label}", fontSize = 12.sp, color = palette.mutedForeground)
                    }
                }
                if (layers == null && graph.children[id].orEmpty().any { graph.parent[it.to] == it }) {
                    Box(Modifier.size(48.dp).clickable {
                        folded = if (id in folded) folded - id else folded + id
                    }.semantics { contentDescription = "$label ${if (id in folded) "+" else "−"}" }, contentAlignment = Alignment.Center) {
                        RikkaUiIcons.RikkaIcon(if (id in folded) "chevron-right" else "chevron-down", 18.dp, palette.accent)
                    }
                }
            }
        }
        Column(Modifier.fillMaxWidth()) {
            if (layers != null) {
                layers.forEachIndexed { index, row ->
                    if (index > 0) {
                        val previous = layers[index - 1]
                        Canvas(Modifier.fillMaxWidth().height(30.dp)) {
                            row.forEachIndexed { j, target ->
                                graph.incoming[target].orEmpty().forEach { edge ->
                                    val start = Offset((previous.indexOf(edge.from) + .5f) * size.width / previous.size, 0f)
                                    val end = Offset((j + .5f) * size.width / row.size, size.height)
                                    arrow(start, end, if (edge.from in path && target in path) palette.accent else palette.mutedForeground)
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
                        row.forEach { id -> key(id) { item(id, Modifier.weight(1f).fillMaxHeight().padding(horizontal = 3.dp)) } }
                    }
                }
            } else {
                graph.order.forEach { id ->
                    if (graph.ancestors(id).none { it in folded }) key(id) {
                        val depth = graph.depths.getValue(id)
                        val inset = minOf(depth * 18f, this@BoxWithConstraints.maxWidth.value * .35f).dp
                        Box(Modifier.fillMaxWidth().drawBehind {
                            if (depth > 0) {
                                val bend = Offset((inset.toPx() - 9.dp.toPx()).coerceAtLeast(0f), size.height / 2)
                                val color = if (id in path) palette.accent else palette.mutedForeground
                                val x = if (layoutDirection == LayoutDirection.Rtl) size.width - bend.x else bend.x
                                drawLine(color, Offset(x, 0f), Offset(x, bend.y), 1.5.dp.toPx())
                                arrow(bend, Offset(inset.toPx(), bend.y), color)
                            }
                        }.padding(start = inset, top = 4.dp, bottom = 4.dp)) { item(id, Modifier.fillMaxWidth()) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RenderSequence(node: RikkaNode.ElementNode, props: Map<String, Any?>, ctx: RenderCtx) {
    val model = remember(props["participants"], props["messages"]) {
        buildSequence(props["participants"], props["messages"])
    }
    val actors = model.actors
    val messages = model.messages
    if (messages.isEmpty()) return DiagramFallback(props, ctx)
    val palette = ctx.palette
    var index by remember(node.pos) { mutableIntStateOf(-1) }
    val current = (props["step"] as? Number)?.toDouble()?.takeIf { it.isFinite() }?.toInt() ?: index
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    var expanded by remember(node.pos) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillBlockWidth(ctx)) {
        val laneWidth = (actors.size * 78 * scale).dp
        val narrow = maxWidth < laneWidth
        val lanes = !narrow || expanded
        val lanesCount = actors.size
        Column(Modifier.fillMaxWidth()) {
            if (narrow) {
                Text(stringResource(if (expanded) R.string.rikka_ui_sequence_list else R.string.rikka_ui_sequence_diagram),
                    Modifier.clickable { expanded = !expanded }.heightIn(min = 48.dp).padding(12.dp),
                    color = palette.accent, fontSize = 13.sp)
            }
            val panel = if (narrow && expanded) Modifier.horizontalScroll(rememberScrollState()).width(laneWidth)
                else Modifier.fillMaxWidth()
            Column(panel) {
                if (lanes) Row(Modifier.fillMaxWidth()) {
                    actors.forEach {
                        Text(it.label, Modifier.weight(1f).padding(4.dp), fontSize = 13.sp, textAlign = TextAlign.Center,
                            color = palette.foreground, fontWeight = FontWeight.SemiBold)
                    }
                }
                // Draw the vertical participant guide lines once for the whole sequence, not once
                // per message row (avoids O(messages * actors) draw calls on large diagrams).
                Box(
                    Modifier.fillMaxWidth().then(
                        if (lanes && lanesCount > 0) Modifier.drawBehind {
                            if (size.width > 0f) {
                                val w = size.width / lanesCount
                                for (k in 0 until lanesCount) {
                                    val x = w * (k + .5f)
                                    drawLine(palette.border, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                                }
                            }
                        } else Modifier
                    )
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        messages.forEachIndexed { i, message ->
                            val active = i == current
                            val color = if (active) palette.accent else palette.mutedForeground
                            val fromIndex = model.laneIndices[message.from]
                            val toIndex = model.laneIndices[message.to]
                            val route = "${actors.getOrNull(fromIndex ?: -1)?.label ?: message.from} → ${actors.getOrNull(toIndex ?: -1)?.label ?: message.to}"
                            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).drawBehind {
                                if (active) drawRect(color.copy(alpha = .1f))
                                if (lanes && lanesCount > 0 && fromIndex != null && toIndex != null && size.width > 0f) {
                                    val w = size.width / lanesCount
                                    val a = Offset(w * (fromIndex + .5f), size.height - 14.dp.toPx())
                                    val b = Offset(w * (toIndex + .5f), a.y)
                                    if (a == b) {
                                        val corner = a + Offset(18.dp.toPx(), 0f)
                                        val lower = corner + Offset(0f, 9.dp.toPx())
                                        fun mirror(p: Offset) = if (layoutDirection == LayoutDirection.Rtl) Offset(size.width - p.x, p.y) else p
                                        drawLine(color, mirror(a), mirror(corner), 1.5.dp.toPx())
                                        drawLine(color, mirror(corner), mirror(lower), 1.5.dp.toPx())
                                        arrow(lower, Offset(a.x, lower.y), color)
                                    } else arrow(a, b, color)
                                }
                            }.semantics {
                                contentDescription = "$route: ${message.label}"
                                selected = active
                            }.clickable {
                                index = i
                                emitDiagramValue(node, ctx, "step", i.toDouble())
                            }.padding(horizontal = 6.dp, vertical = 5.dp), horizontalAlignment = if (lanes) Alignment.CenterHorizontally else Alignment.Start) {
                                if (!lanes) Text(route, fontSize = 12.sp, color = color)
                                Text("${i + 1}. ${message.label}", Modifier.background(palette.surface, RoundedCornerShape(5.dp)).padding(horizontal = 5.dp),
                                    fontSize = 13.sp, color = if (active) color else palette.foreground)
                                if (lanes) Spacer(Modifier.height(18.dp))
                            }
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
