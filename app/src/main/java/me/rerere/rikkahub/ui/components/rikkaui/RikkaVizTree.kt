package me.rerere.rikkahub.ui.components.rikkaui

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM Kotlin tree layout engine (port of `viz-tree.js`):
 * - Reingold-Tilford tidy packing (`down` / `up` / `right` / `left`)
 * - Stacked leaf-rail mode (`down+stack`)
 * - Indented outline mode (`outline`, max depth 8)
 * - Automatic fallback to `layoutFlow` when graph has cycles or multi-parent nodes.
 */
internal object RikkaVizTree {

    private val TREE_MODES = listOf("auto", "tidy", "outline")
    private val TREE_MODE_ALIAS = mapOf("tree" to "auto", "flow" to "auto")

    private data class TreeBox(
        val id: String,
        var c: Float,
        val half: Float,
        val y0: Float,
        val y1: Float,
    )

    private data class NodeSpan(val c: Float, val m0: Float, val m1: Float)

    private data class TreeCandidate(
        val nodes: List<VizPlacedNode>,
        val edges: List<VizPlacedEdge>,
        val groups: List<VizPlacedGroup>,
        val w: Float,
        val h: Float,
        val direction: String,
        val mode: String,
    )

    private data class WrapTier(val wrap: Float, val compact: Boolean, val extra: Float)

    private val TIDY_TIERS = listOf(
        WrapTier(130f, false, 0f),
        WrapTier(96f, false, 4f),
        WrapTier(80f, true, 12f),
        WrapTier(58f, true, 30f),
    )

    /** Builds a spanning forest in input order; `isForest` is false if cycles or multi-parents exist. */
    fun buildForest(model: VizGraphModel): VizTreeForest {
        val byId = LinkedHashMap<String, VizNode>(model.nodes.size * 2)
        val parentEdge = LinkedHashMap<String, VizEdge>()
        val kids = LinkedHashMap<String, MutableList<String>>(model.nodes.size * 2)
        for (n in model.nodes) {
            byId[n.id] = n
            kids[n.id] = mutableListOf()
        }
        var isForest = true
        fun rootOf(id: String): String {
            var cur = id
            var steps = 0
            while (steps < 80) {
                val p = parentEdge[cur] ?: break
                cur = p.from
                steps++
            }
            return cur
        }
        for (e in model.edges) {
            if (e.to in parentEdge || rootOf(e.from) == e.to) {
                isForest = false
                continue
            }
            parentEdge[e.to] = e
            kids[e.from]?.add(e.to)
        }
        val roots = model.nodes.filter { it.id !in parentEdge }.map { it.id }
        return VizTreeForest(
            byId = byId,
            parentEdge = parentEdge,
            kids = kids,
            isForest = isForest,
            roots = roots,
        )
    }

    /** Recursive hidden descendant count per collapsible node (every node with at least 1 child). */
    fun hiddenCounts(forest: VizTreeForest): Map<String, Int> {
        val memo = HashMap<String, Int>()
        val visiting = HashSet<String>()
        fun count(id: String): Int {
            memo[id]?.let { return it }
            if (!visiting.add(id)) return 0
            var total = 0
            for (k in forest.kids[id].orEmpty()) {
                total += 1 + count(k)
            }
            visiting.remove(id)
            memo[id] = total
            return total
        }
        val out = LinkedHashMap<String, Int>()
        for ((id, kList) in forest.kids) {
            if (kList.isNotEmpty()) out[id] = count(id)
        }
        return out
    }

    private fun buildTreeGroups(
        model: VizGraphModel,
        nodes: List<VizPlacedNode>,
        fontScale: Float,
        measurer: VizTextMeasurer,
    ): List<VizPlacedGroup> {
        if (model.groups.isEmpty()) return emptyList()
        val out = mutableListOf<VizPlacedGroup>()
        val header = 22f * fontScale
        for (g in model.groups) {
            val members = nodes.filter { it.group == g.id }
            if (members.isEmpty()) continue
            var x0 = Float.POSITIVE_INFINITY
            var y0 = Float.POSITIVE_INFINITY
            var x1 = Float.NEGATIVE_INFINITY
            var y1 = Float.NEGATIVE_INFINITY
            for (n in members) {
                x0 = min(x0, n.x - n.w / 2f)
                y0 = min(y0, n.y - n.h / 2f)
                x1 = max(x1, n.x + n.w / 2f)
                y1 = max(y1, n.y + n.h / 2f)
            }
            val tw = measurer(g.label, 11f * fontScale, true) + 22f
            val gx0 = x0 - 10f
            val gy0 = y0 - header - 4f
            val gx1 = max(x1 + 10f, gx0 + tw)
            val gy1 = y1 + 10f
            val clean = nodes.all { n ->
                n.group == g.id ||
                    n.x + n.w / 2f <= gx0 + 2f ||
                    n.x - n.w / 2f >= gx1 - 2f ||
                    n.y + n.h / 2f <= gy0 + 2f ||
                    n.y - n.h / 2f >= gy1 - 2f
            }
            if (clean) {
                out.add(VizPlacedGroup(id = g.id, label = g.label, tone = g.tone, x = gx0, y = gy0, w = gx1 - gx0, h = gy1 - gy0))
            }
        }
        return out
    }

    private fun layoutTidy(
        model: VizGraphModel,
        forest: VizTreeForest,
        folded: Set<String>,
        direction: String,
        stacked: Boolean,
        wrap: Float,
        fontScale: Float,
        compact: Boolean,
        measurer: VizTextMeasurer,
    ): TreeCandidate {
        val s = fontScale
        val horizontal = direction == "right" || direction == "left"
        val reversed = direction == "up" || direction == "left"
        val size = model.nodes.associate { it.id to sizeNode(it, wrap, s, measurer) }
        fun cs(id: String): Float = if (horizontal) size[id]!!.h else size[id]!!.w
        fun ms(id: String): Float = if (horizontal) size[id]!!.w else size[id]!!.h

        val labels = HashMap<String, VizTextBlock>()
        for ((id, e) in forest.parentEdge) {
            if (e.label.isNotEmpty()) {
                val maxW = (if (horizontal) 88f else min(84f, wrap)) * s
                labels[id] = wrapText(e.label, maxW, VIZ_FONT_EDGE * s, 500, 2, measurer)
            }
        }
        fun kidsOf(id: String): List<String> = if (id in folded) emptyList() else forest.kids[id].orEmpty()

        val levelMs = mutableListOf<Float>()
        val levelLabel = mutableListOf<Float>()
        fun walk(id: String, d: Int) {
            while (levelMs.size <= d) {
                levelMs.add(0f)
                levelLabel.add(0f)
            }
            levelMs[d] = max(levelMs[d], ms(id))
            labels[id]?.let { lab ->
                levelLabel[d] = max(levelLabel[d], if (horizontal) lab.w + 14f else lab.h + 6f)
            }
            for (k in kidsOf(id)) walk(k, d + 1)
        }
        for (r in forest.roots) walk(r, 0)

        val levelY = FloatArray(levelMs.size)
        for (d in levelMs.indices) {
            val gap = (if (compact) 26f else 34f) + levelLabel[d]
            levelY[d] = if (d == 0) 0f else levelY[d - 1] + levelMs[d - 1] + gap
        }
        val gapSib = if (horizontal) (if (compact) 7f else 10f) else (if (compact) 9f else 14f)
        val stackedKids = HashSet<String>()

        fun place(id: String, d: Int): MutableList<TreeBox> {
            val lab = labels[id]
            val own = max(cs(id), if (lab != null && !horizontal) lab.w + 6f else 0f)
            val boxes = mutableListOf(TreeBox(id = id, c = 0f, half = own / 2f, y0 = levelY[d], y1 = levelY[d] + ms(id)))
            val kids = kidsOf(id)
            if (kids.isEmpty()) return boxes
            if (stacked && !horizontal && kids.size >= 2 && kids.all { kidsOf(it).isEmpty() }) {
                var y = levelY[d] + ms(id) + 12f
                for (k in kids) {
                    stackedKids.add(k)
                    labels[k]?.let { y += it.h + 4f }
                    boxes.add(
                        TreeBox(
                            id = k,
                            c = -cs(id) / 2f + 20f + cs(k) / 2f,
                            half = max(cs(k) / 2f, 0f),
                            y0 = y,
                            y1 = y + ms(k),
                        ),
                    )
                    y += ms(k) + 8f
                }
                return boxes
            }
            val subs = kids.map { place(it, d + 1) }
            val at = FloatArray(subs.size)
            for (i in 1 until subs.size) {
                var need = Float.NEGATIVE_INFINITY
                for (j in 0 until i) {
                    for (a in subs[j]) {
                        for (b in subs[i]) {
                            if (a.y0 < b.y1 + 6f && b.y0 < a.y1 + 6f) {
                                need = max(need, at[j] + a.c + a.half + gapSib - (b.c - b.half))
                            }
                        }
                    }
                }
                at[i] = if (need.isFinite()) need else 0f
            }
            val mid = (at.first() + at.last()) / 2f
            for (i in subs.indices) {
                val shift = at[i] - mid
                for (b in subs[i]) {
                    b.c += shift
                    boxes.add(b)
                }
            }
            return boxes
        }

        val placed = mutableListOf<TreeBox>()
        val cursor = mutableListOf<TreeBox>()
        val groupPad = if (model.groups.isNotEmpty()) (if (horizontal) ceil(22f * s + 28f) else 28f) else 0f
        for (r in forest.roots) {
            val boxes = place(r, 0)
            var shift = 0f
            val rg = forest.byId[r]!!.group
            for (a in cursor) {
                val ag = forest.byId[a.id]!!.group
                val extra = if (ag != rg) groupPad else 0f
                for (b in boxes) {
                    if (a.y0 < b.y1 + 6f && b.y0 < a.y1 + 6f) {
                        shift = max(shift, a.c + a.half + gapSib * 2f + extra - (b.c - b.half))
                    }
                }
            }
            for (b in boxes) b.c += shift
            cursor.addAll(boxes)
            placed.addAll(boxes)
        }

        val total = placed.maxOfOrNull { it.y1 } ?: 0f
        fun mapPt(c: Float, m: Float): VizPoint = if (horizontal) {
            VizPoint(x = if (reversed) total - m else m, y = c)
        } else {
            VizPoint(x = c, y = if (reversed) total - m else m)
        }
        val pos = HashMap<String, NodeSpan>(placed.size * 2)
        for (b in placed) pos[b.id] = NodeSpan(b.c, b.y0, b.y1)

        val nodes = placed.map { b ->
            val pt = mapPt(b.c, (b.y0 + b.y1) / 2f)
            size[b.id]!!.toPlaced(pt.x, pt.y)
        }
        val edges = mutableListOf<VizPlacedEdge>()
        val sideStart = if (horizontal) {
            if (reversed) VizSide.RIGHT else VizSide.LEFT
        } else {
            if (reversed) VizSide.BOTTOM else VizSide.TOP
        }
        val sideEnd = if (horizontal) {
            if (reversed) VizSide.LEFT else VizSide.RIGHT
        } else {
            if (reversed) VizSide.TOP else VizSide.BOTTOM
        }
        for (b in placed) {
            val e = forest.parentEdge[b.id] ?: continue
            val p = pos[e.from] ?: continue
            val pn = size[e.from]!!
            val cn = size[b.id]!!
            val lab = labels[b.id]
            val pts: List<VizPoint>
            var label: VizPlacedLabel? = null
            if (b.id in stackedKids) {
                val rail = p.c - cs(e.from) / 2f + 9f
                val my = (b.y0 + b.y1) / 2f
                val start = (p.m0 + p.m1) / 2f + outline(pn, sideEnd, rail - p.c)
                pts = dedupe(
                    listOf(
                        mapPt(rail, start),
                        mapPt(rail, my),
                        mapPt(b.c - cs(b.id) / 2f, my),
                    ),
                )
                if (lab != null) {
                    val lp = mapPt(rail + 12f + lab.w / 2f, b.y0 - lab.h / 2f - 3f)
                    label = VizPlacedLabel(lp.x, lp.y, lab)
                }
            } else {
                val m0 = (p.m0 + p.m1) / 2f + outline(pn, sideEnd, 0f)
                val m1 = (b.y0 + b.y1) / 2f - outline(cn, sideStart, 0f)
                val d = levelY.indexOfFirst { abs(it - b.y0) < 0.5f }.coerceAtLeast(0)
                val bend = levelY[d] - levelLabel[d] - (if (compact) 13f else 17f)
                pts = dedupe(
                    listOf(
                        mapPt(p.c, m0),
                        mapPt(p.c, bend),
                        mapPt(b.c, bend),
                        mapPt(b.c, m1),
                    ),
                )
                if (lab != null) {
                    val lp = mapPt(b.c, (bend + b.y0) / 2f)
                    label = VizPlacedLabel(lp.x, lp.y, lab)
                }
            }
            edges.add(VizPlacedEdge(i = e.i, points = pts, label = label))
        }
        val groups = buildTreeGroups(model, nodes, s, measurer)
        val norm = normalizeOrigin(nodes, edges, groups)
        var outW = norm.w
        var outH = norm.h
        // Keep room for fold badges drawn on node rims.
        for (n in norm.nodes) {
            if (forest.kids[n.id].orEmpty().isEmpty()) continue
            if (direction == "right") outW = max(outW, n.x + n.w / 2f + 12f)
            else if (direction == "down") outH = max(outH, n.y + n.h / 2f + 12f)
        }
        return TreeCandidate(
            nodes = norm.nodes,
            edges = norm.edges,
            groups = norm.groups,
            w = outW,
            h = outH,
            direction = direction,
            mode = if (stacked) "stacked" else "tidy",
        )
    }

    private fun layoutOutline(
        model: VizGraphModel,
        forest: VizTreeForest,
        folded: Set<String>,
        availW: Float,
        fontScale: Float,
        measurer: VizTextMeasurer,
    ): TreeCandidate {
        val s = fontScale
        val nodes = mutableListOf<VizPlacedNode>()
        val edges = mutableListOf<VizPlacedEdge>()
        val at = HashMap<String, VizPlacedNode>()
        var y = 0f

        fun walk(id: String, d: Int) {
            val indent = min(d, 8) * 20f
            val hasKids = forest.kids[id].orEmpty().isNotEmpty()
            val foldPad = if (hasKids) 28f else 0f
            val baseNode = forest.byId[id]!!.copy(shape = "round")
            val sized = sizeNode(baseNode, max(80f, availW - indent - 42f - foldPad), s, measurer)
            val nodeH = max(32f, sized.h - 4f)
            val e = forest.parentEdge[id]
            val lab = if (e != null && e.label.isNotEmpty()) {
                wrapText(e.label, 160f * s, VIZ_FONT_EDGE * s, 500, 1, measurer)
            } else {
                null
            }
            if (lab != null) y += lab.h + 3f
            val placed = sized.copy(h = nodeH).toPlaced(indent + sized.w / 2f, y + nodeH / 2f)
            y += nodeH + 7f
            at[id] = placed
            nodes.add(placed)
            if (e != null) {
                val p = at[e.from]!!
                val rail = p.x - p.w / 2f + 10f
                edges.add(
                    VizPlacedEdge(
                        i = e.i,
                        points = listOf(
                            VizPoint(rail, p.y + p.h / 2f),
                            VizPoint(rail, placed.y),
                            VizPoint(placed.x - placed.w / 2f, placed.y),
                        ),
                        label = lab?.let {
                            VizPlacedLabel(rail + 10f + it.w / 2f, placed.y - placed.h / 2f - it.h / 2f - 2f, it)
                        },
                    ),
                )
            }
            if (id !in folded) {
                for (k in forest.kids[id].orEmpty()) walk(k, d + 1)
            }
        }
        for (r in forest.roots) walk(r, 0)
        val groups = buildTreeGroups(model, nodes, s, measurer)
        val norm = normalizeOrigin(nodes, edges, groups)
        var outW = norm.w
        for (n in norm.nodes) {
            if (forest.kids[n.id].orEmpty().isNotEmpty()) outW = max(outW, n.x + n.w / 2f + 28f)
        }
        return TreeCandidate(
            nodes = norm.nodes,
            edges = norm.edges,
            groups = norm.groups,
            w = outW,
            h = norm.h,
            direction = "right",
            mode = "outline",
        )
    }

    fun layout(
        model: VizGraphModel,
        availW: Float,
        collapsedIds: Set<String> = model.nodes.filter { it.collapsed }.mapTo(HashSet()) { it.id },
        rawMode: String = "auto",
        fontScale: Float = 1f,
        measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
    ): VizLayout {
        val highlight = computeVizHighlight(model)
        val forest = buildForest(model)
        if (model.nodes.isEmpty()) {
            return VizLayout(
                nodes = emptyList(),
                edges = emptyList(),
                groups = emptyList(),
                w = 0f,
                h = 0f,
                scale = 1f,
                direction = if (model.direction == "auto") "down" else model.direction,
                routing = model.routing,
                mode = "tidy",
                crossings = 0,
                model = model,
                forest = forest,
                hiddenCounts = emptyMap(),
                highlight = highlight,
            )
        }
        if (!forest.isForest) {
            return layoutFlow(model, availW, fontScale, measurer).copy(
                mode = "graph",
                forest = forest,
                hiddenCounts = emptyMap(),
            )
        }
        val mode = vizPick(rawMode, TREE_MODES, TREE_MODE_ALIAS, "auto")
        val counts = hiddenCounts(forest)
        var bestRes: TreeCandidate? = null
        var bestCost = Float.POSITIVE_INFINITY
        var bestScale = 1f

        fun consider(res: TreeCandidate, extra: Float): Float {
            val sc = scoreLayout(res.nodes, res.w, res.h, 0, availW, extra)
            if (bestRes == null || sc.cost < bestCost - 0.01f) {
                bestRes = res
                bestCost = sc.cost
                bestScale = sc.scale
            }
            return sc.scale
        }

        if (mode != "outline") {
            val dirs = if (model.direction == "auto") listOf("down", "right") else listOf(model.direction)
            for (direction in dirs) {
                val stackedOpts = if (direction == "down") listOf(false, true) else listOf(false)
                for (stacked in stackedOpts) {
                    val bias = when {
                        stacked -> 12f
                        direction == "right" -> 10f
                        else -> 0f
                    }
                    for (tier in TIDY_TIERS) {
                        val res = layoutTidy(
                            model = model,
                            forest = forest,
                            folded = collapsedIds,
                            direction = direction,
                            stacked = stacked,
                            wrap = tier.wrap * fontScale,
                            fontScale = fontScale,
                            compact = tier.compact,
                            measurer = measurer,
                        )
                        val sc = consider(res, tier.extra + bias)
                        if (sc >= 1f && !tier.compact) break
                    }
                }
            }
        }
        if (mode == "outline" || (mode == "auto" && model.direction == "auto")) {
            consider(layoutOutline(model, forest, collapsedIds, availW, fontScale, measurer), 130f)
        }
        val win = bestRes!!
        return VizLayout(
            nodes = win.nodes,
            edges = win.edges,
            groups = win.groups,
            w = win.w,
            h = win.h,
            scale = bestScale,
            direction = win.direction,
            routing = model.routing,
            mode = win.mode,
            crossings = 0,
            model = model,
            forest = forest,
            hiddenCounts = counts,
            highlight = highlight,
        )
    }
}

internal fun buildForest(model: VizGraphModel): VizTreeForest = RikkaVizTree.buildForest(model)

internal fun computeTreeHiddenCounts(forest: VizTreeForest): Map<String, Int> = RikkaVizTree.hiddenCounts(forest)

internal fun layoutTree(
    model: VizGraphModel,
    availW: Float,
    collapsedIds: Set<String> = model.nodes.filter { it.collapsed }.mapTo(HashSet()) { it.id },
    mode: String = "auto",
    fontScale: Float = 1f,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizLayout = RikkaVizTree.layout(model, availW, collapsedIds, mode, fontScale, measurer)

internal fun layoutTree(
    props: Map<String, Any?>,
    availW: Float,
    collapsedIds: Set<String>? = null,
    fontScale: Float = 1f,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizLayout {
    val model = normalizeGraph(props, isTree = true)
    val folded = collapsedIds ?: model.nodes.filter { it.collapsed }.mapTo(HashSet()) { it.id }
    val mode = props["layout"]?.toString() ?: "auto"
    return RikkaVizTree.layout(model, availW, folded, mode, fontScale, measurer)
}
