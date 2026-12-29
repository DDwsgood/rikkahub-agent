package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

class RikkaVizLayoutTest {

    // ===================== Deterministic PRNG & Geometry Oracle =====================

    private class Lcg(seed: Long) {
        private var s: Long = seed and 0xFFFFFFFFL
        fun next(): Double {
            s = (s * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return s.toDouble() / 4294967296.0
        }
        fun nextInt(bound: Int): Int = floor(next() * bound).toInt().coerceIn(0, bound - 1)
    }

    private data class Box(val id: String, val l: Float, val r: Float, val t: Float, val b: Float)

    private fun hit(a: Box, b: Box, pad: Float): Boolean =
        a.l < b.r - pad && b.l < a.r - pad && a.t < b.b - pad && b.t < a.b - pad

    private fun geometryProblems(
        res: VizLayout,
        edges: List<VizEdge>,
        checkLabels: Boolean = true,
    ): List<String> {
        val bad = mutableListOf<String>()
        val boxes = res.nodes.map { n ->
            Box(n.id, n.x - n.w / 2f, n.x + n.w / 2f, n.y - n.h / 2f, n.y + n.h / 2f)
        }
        val boxById = boxes.associateBy { it.id }
        if (!res.w.isFinite() || !res.h.isFinite()) bad.add("non-finite dimensions")
        for (n in res.nodes) {
            if (!n.x.isFinite() || !n.y.isFinite() || !n.w.isFinite() || !n.h.isFinite()) {
                bad.add("non-finite node ${n.id}")
            }
        }
        for (i in boxes.indices) {
            for (j in i + 1 until boxes.size) {
                if (hit(boxes[i], boxes[j], 0.5f)) {
                    bad.add("nodes overlap ${boxes[i].id}/${boxes[j].id}")
                }
            }
        }
        val labels = mutableListOf<Box>()
        for (g in res.edges) {
            val e = edges[g.i]
            if (g.points.size < 2) {
                bad.add("degenerate edge ${e.from}->${e.to}")
                continue
            }
            for (k in 1 until g.points.size) {
                val p = g.points[k - 1]
                val q = g.points[k]
                if (abs(p.x - q.x) > 0.6f && abs(p.y - q.y) > 0.6f) {
                    bad.add("diagonal segment ${e.from}->${e.to}")
                }
                val seg = Box(
                    id = "",
                    l = min(p.x, q.x),
                    r = max(p.x, q.x),
                    t = min(p.y, q.y),
                    b = max(p.y, q.y),
                )
                for (b in boxes) {
                    if (b.id == e.from || b.id == e.to) continue
                    if (seg.l < b.r - 1f && b.l + 1f < seg.r + 0.01f && seg.t < b.b - 1f && b.t + 1f < seg.b + 0.01f) {
                        bad.add("edge ${e.from}->${e.to} crosses node ${b.id}")
                    }
                }
            }
            for ((pt, id) in listOf(g.points.first() to e.from, g.points.last() to e.to)) {
                val b = boxById[id]!!
                if (pt.x < b.l - 2f || pt.x > b.r + 2f || pt.y < b.t - 2f || pt.y > b.b + 2f) {
                    bad.add("edge end is detached from $id")
                }
            }
            val lab = g.label
            if (checkLabels && lab != null) {
                val lBox = Box(
                    id = e.label,
                    l = lab.x - lab.text.w / 2f,
                    r = lab.x + lab.text.w / 2f,
                    t = lab.y - lab.text.h / 2f,
                    b = lab.y + lab.text.h / 2f,
                )
                for (b in boxes) {
                    if (hit(lBox, b, 1f)) bad.add("label '${e.label}' covers node ${b.id}")
                }
                for (o in labels) {
                    if (hit(lBox, o, 1.5f)) bad.add("labels overlap '${e.label}'/'${o.id}'")
                }
                labels.add(lBox)
            }
        }
        return bad
    }

    private fun randomFlowProps(seed: Int, direction: String = "auto"): Map<String, Any?> {
        val r = Lcg(seed.toLong())
        val n = 3 + r.nextInt(16)
        val shapes = listOf("round", "rect", "diamond", "pill", "circle", "cylinder", "document", "hexagon", "parallelogram")
        val useGroups = r.next() < 0.35
        val nodes = List(n) { i ->
            val m = LinkedHashMap<String, Any?>()
            m["id"] = "n$i"
            m["label"] = "节点$i" + if (r.next() < 0.3) "说明文字" else ""
            m["shape"] = shapes[r.nextInt(shapes.size)]
            if (useGroups && r.next() < 0.7) m["group"] = "g${r.nextInt(3)}"
            m
        }
        val edges = mutableListOf<Map<String, Any?>>()
        for (i in 1 until n) {
            edges.add(
                mapOf(
                    "from" to "n${r.nextInt(i)}",
                    "to" to "n$i",
                    "label" to if (r.next() < 0.4) "条件$i" else "",
                ),
            )
        }
        val extra = floor(n * 0.45).toInt()
        for (k in 0 until extra) {
            edges.add(
                mapOf(
                    "from" to "n${r.nextInt(n)}",
                    "to" to "n${r.nextInt(n)}",
                    "label" to if (r.next() < 0.3) "跳转$k" else "",
                    "line" to if (r.next() < 0.3) "dashed" else "solid",
                    "arrow" to if (r.next() < 0.2) "both" else "forward",
                ),
            )
        }
        return mapOf("nodes" to nodes, "edges" to edges, "direction" to direction)
    }

    // ===================== Flow Layout Stress & Invariants =====================

    @Test
    fun `random flow graphs across all directions have zero overlaps or edge defects`() {
        for (direction in listOf("auto", "down", "right", "up", "left")) {
            for (seed in 1..120) {
                val props = randomFlowProps(seed, direction)
                val model = normalizeGraph(props, isTree = false)
                val res = layoutFlow(model, availW = 335f)
                assertEquals("direction=$direction seed=$seed lost nodes", model.nodes.size, res.nodes.size)
                assertEquals("direction=$direction seed=$seed lost edges", model.edges.size, res.edges.size)
                val bad = geometryProblems(res, model.edges)
                assertTrue("direction=$direction seed=$seed defects: ${bad.take(3)}", bad.isEmpty())
            }
        }
    }

    @Test
    fun `flow groups contain exactly their own member nodes`() {
        var checked = 0
        for (seed in 1..120) {
            for (direction in listOf("down", "right")) {
                val model = normalizeGraph(randomFlowProps(seed, direction), isTree = false)
                val res = layoutFlow(model, availW = 335f)
                for (g in res.groups) {
                    for (n in res.nodes) {
                        val inside = n.x > g.x && n.x < g.x + g.w && n.y > g.y && n.y < g.y + g.h
                        assertEquals(
                            "seed=$seed $direction node=${n.id} group=${g.id}",
                            n.group == g.id,
                            inside,
                        )
                        checked++
                    }
                }
            }
        }
        assertTrue("expected group checks to run", checked > 0)
    }

    @Test
    fun `flow direction adapts to available width`() {
        val names = listOf("需求", "设计", "开发", "测试", "发布", "运营", "复盘")
        val edges = names.zipWithNext { a, b -> mapOf("from" to a, "to" to b) }
        val model = normalizeGraph(mapOf("nodes" to names, "edges" to edges), isTree = false)
        assertEquals("down", layoutFlow(model, availW = 300f).direction)
        assertEquals("right", layoutFlow(model, availW = 900f).direction)
    }

    @Test
    fun `flow layout is deterministic`() {
        val props = randomFlowProps(7, "auto")
        val a = layoutFlow(props, availW = 335f)
        val b = layoutFlow(props, availW = 335f)
        assertEquals(a.direction, b.direction)
        assertEquals(a.w, b.w, 0f)
        assertEquals(a.h, b.h, 0f)
        assertEquals(a.nodes, b.nodes)
        assertEquals(a.edges, b.edges)
        assertEquals(a.groups, b.groups)
    }

    @Test
    fun `worst case 64 nodes and 128 edges completes fast with zero overlaps`() {
        val r = Lcg(3L)
        val nodes = List(64) { "n$it" }
        val edges = List(128) { i ->
            mapOf(
                "from" to "n${if (i < 63) r.nextInt(i + 1) else r.nextInt(64)}",
                "to" to "n${if (i < 63) i + 1 else r.nextInt(64)}",
                "label" to "L$i",
            )
        }
        val model = normalizeGraph(mapOf("nodes" to nodes, "edges" to edges), isTree = false)
        val startNs = System.nanoTime()
        val res = layoutFlow(model, availW = 335f)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertEquals(64, res.nodes.size)
        assertEquals(128, res.edges.size)
        val overlapIssues = geometryProblems(res, model.edges, checkLabels = false).filter {
            "overlap" in it || "non-finite" in it || "detached" in it
        }
        assertTrue("overlap/detached issues: ${overlapIssues.take(3)}", overlapIssues.isEmpty())
        assertTrue("worst-case 64/128 layout took ${elapsedMs}ms (limit 3000ms)", elapsedMs < 3000L)
    }

    // ===================== Core Vocabulary, Wrapping & Geometry =====================

    @Test
    fun `style vocabulary aliases, shape inference, group synthesis and highlight work faithfully`() {
        val props = mapOf(
            "nodes" to listOf(
                mapOf("id" to "a", "label" to "起点", "description" to "x".repeat(200), "group" to "g1"),
                mapOf("id" to "b", "label" to "通过？", "group" to "g1"),
                mapOf("id" to "c", "kind" to "database", "group" to "undeclared"),
                mapOf("id" to "d", "shape" to "nonsense", "parent" to "b", "edgeLabel" to "否", "line" to "dot", "arrow" to false),
                mapOf("id" to "e", "label" to "finish"),
            ),
            "edges" to listOf(
                mapOf("from" to "a", "to" to "b", "arrow" to "<->", "style" to "dash"),
                mapOf("from" to "b", "to" to "c", "label" to "是"),
                mapOf("from" to "c", "to" to "e"),
            ),
            "groups" to listOf("g1"),
            "direction" to "lr",
            "highlight" to listOf("a", "b", "c"),
        )
        val m = normalizeGraph(props, isTree = false)
        assertEquals(listOf("pill", "diamond", "cylinder", "round", "pill"), m.nodes.map { it.shape })
        assertEquals(120, m.nodes[0].sub.length)
        assertEquals("right", m.direction)
        assertEquals("both", m.edges[0].arrow)
        assertEquals("dashed", m.edges[0].line)
        val parentInferred = m.edges.first { it.from == "b" && it.to == "d" }
        assertEquals("dotted", parentInferred.line)
        assertEquals("none", parentInferred.arrow)
        assertEquals(listOf("g1", "undeclared"), m.groups.map { it.id })

        val hl = computeVizHighlight(m)
        assertEquals(setOf("a", "b", "c"), hl.activeNodes)
        assertEquals(setOf(0, 1), hl.activeEdges)

        // A service with 2+ non-yes/no labelled outgoing edges must NOT be inferred as a diamond.
        val svc = normalizeGraph(
            mapOf(
                "nodes" to listOf("订单服务", "x", "y"),
                "edges" to listOf(
                    mapOf("from" to "订单服务", "to" to "x", "label" to "读写"),
                    mapOf("from" to "订单服务", "to" to "y", "label" to "异步"),
                ),
            ),
            isTree = false,
        )
        assertEquals("round", svc.nodes[0].shape)

        // Undeclared group synthesis caps at 12 groups.
        val manyGroups = normalizeGraph(
            mapOf("nodes" to List(20) { i -> mapOf("id" to "n$i", "group" to "grp$i") }),
            isTree = false,
        )
        assertEquals(12, manyGroups.groups.size)
    }

    @Test
    fun `wrapText handles CJK punctuation, identifiers, balancing, truncation and contrast`() {
        val camel = wrapText("getUserProfileSettings(id)", maxW = 90f, size = 13f, weight = 600, maxLines = 4)
        assertTrue("should wrap across multiple lines", camel.lines.size >= 2)
        assertEquals(0, camel.brokenWords)

        val cjk = wrapText("共100万元，包含服务费。", maxW = 70f, size = 13f, weight = 400, maxLines = 4)
        for (line in cjk.lines) {
            assertFalse("punctuation must not start line: $line", line.startsWith("，") || line.startsWith("。"))
        }

        val trunc = wrapText("这是一段非常非常非常长的说明文本用来测试最大行数截断与省略号处理行为", maxW = 60f, size = 13f, maxLines = 2)
        assertTrue(trunc.truncated)
        assertEquals(2, trunc.lines.size)
        assertTrue(trunc.lines.last().endsWith("…"))

        assertTrue(bestTextOn(0xFFFFFFFF.toInt()))
        assertFalse(bestTextOn(0xFF000000.toInt()))

        val filled = arrowHeadPoints(VizPoint(100f, 50f), VizPoint(50f, 50f), "filled")
        assertEquals(3, filled.points.size)
        val cross = arrowHeadPoints(VizPoint(100f, 50f), VizPoint(50f, 50f), "cross")
        assertNotNull(cross.secondarySegment)
        val trimmed = trimEnd(listOf(VizPoint(0f, 0f), VizPoint(100f, 0f)), 6f)
        assertEquals(94f, trimmed.last().x, 0.01f)
    }

    // ===================== Tree Layout, Folding & Graph Fallback =====================

    @Test
    fun `random trees across tidy, outline and auto modes have zero overlaps`() {
        for (seed in 1..80) {
            val r = Lcg(seed.toLong())
            val n = 2 + r.nextInt(32)
            val nodes = List(n) { i ->
                val m = LinkedHashMap<String, Any?>()
                m["id"] = "n$i"
                m["label"] = "条目$i"
                if (i > 0) m["parent"] = "n${r.nextInt(i)}"
                if (r.next() < 0.2) m["edgeLabel"] = "是"
                m
            }
            for ((direction, mode) in listOf(
                "auto" to "auto",
                "down" to "tidy",
                "right" to "tidy",
                "up" to "tidy",
                "auto" to "outline",
            )) {
                val model = normalizeGraph(mapOf("nodes" to nodes, "direction" to direction), isTree = true)
                assertTrue(model.edges.all { it.arrow == "none" })
                val res = layoutTree(model, availW = 335f, collapsedIds = emptySet(), mode = mode)
                assertEquals("seed=$seed $direction/$mode lost nodes", n, res.nodes.size)
                val bad = geometryProblems(res, model.edges, checkLabels = false).filter {
                    "overlap" in it || "non-finite" in it || "detached" in it
                }
                assertTrue("seed=$seed $direction/$mode bad=${bad.take(2)}", bad.isEmpty())
            }
        }
    }

    @Test
    fun `tree folding hides subtrees and computes recursive hiddenCounts per collapsible node`() {
        val props = mapOf(
            "nodes" to listOf(
                mapOf("id" to "root", "label" to "系统"),
                mapOf("id" to "a", "label" to "模块A", "parent" to "root"),
                mapOf("id" to "a1", "label" to "子项1", "parent" to "a"),
                mapOf("id" to "a2", "label" to "子项2", "parent" to "a"),
                mapOf("id" to "a2i", "label" to "孙项", "parent" to "a2"),
                mapOf("id" to "b", "label" to "模块B", "parent" to "root"),
            ),
        )
        val expanded = layoutTree(props, availW = 335f, collapsedIds = emptySet())
        assertEquals(6, expanded.nodes.size)
        assertEquals(mapOf("root" to 5, "a" to 3, "a2" to 1), expanded.hiddenCounts)

        val collapsed = layoutTree(props, availW = 335f, collapsedIds = setOf("a"))
        assertEquals(setOf("root", "a", "b"), collapsed.nodes.map { it.id }.toSet())
        assertEquals(mapOf("root" to 5, "a" to 3, "a2" to 1), collapsed.hiddenCounts)
    }

    @Test
    fun `tree with cycle or multi-parent falls back cleanly to layered graph layout`() {
        val diamondDag = mapOf(
            "nodes" to listOf("A", "B", "C", "D"),
            "edges" to listOf(
                mapOf("from" to "A", "to" to "B"),
                mapOf("from" to "A", "to" to "C"),
                mapOf("from" to "B", "to" to "D"),
                mapOf("from" to "C", "to" to "D"),
            ),
        )
        val resDag = layoutTree(diamondDag, availW = 335f)
        assertEquals("graph", resDag.mode)
        assertFalse(resDag.forest!!.isForest)
        assertEquals(4, resDag.nodes.size)
        assertEquals(4, resDag.edges.size)
        assertTrue(geometryProblems(resDag, resDag.model.edges).isEmpty())

        val cyclic = mapOf(
            "nodes" to listOf("A", "B", "C"),
            "edges" to listOf(
                mapOf("from" to "A", "to" to "B"),
                mapOf("from" to "B", "to" to "C"),
                mapOf("from" to "C", "to" to "A"),
            ),
        )
        val resCycle = layoutTree(cyclic, availW = 335f)
        assertEquals("graph", resCycle.mode)
        assertFalse(resCycle.forest!!.isForest)
        assertEquals(3, resCycle.nodes.size)
        assertTrue(geometryProblems(resCycle, resCycle.model.edges).isEmpty())
    }

    // ===================== Sequence Layout =====================

    @Test
    fun `sequence infers returns, activation bars, nested blocks, left-flipped self-calls and reveal steps`() {
        val props = mapOf(
            "participants" to listOf("A", "B", "C"),
            "messages" to listOf(
                mapOf("from" to "A", "to" to "B", "label" to "1"),
                mapOf(
                    "block" to "alt",
                    "branches" to listOf(
                        mapOf(
                            "label" to "x",
                            "messages" to listOf(
                                mapOf("from" to "B", "to" to "A", "label" to "2"),
                            ),
                        ),
                        mapOf(
                            "label" to "y",
                            "messages" to listOf(
                                mapOf("from" to "B", "to" to "C", "label" to "3"),
                                mapOf("from" to "C", "to" to "C", "label" to "self"),
                                mapOf("from" to "C", "to" to "B", "label" to "4"),
                                mapOf("from" to "B", "to" to "A", "label" to "5"),
                            ),
                        ),
                    ),
                ),
                mapOf("divider" to "Phase 2"),
                mapOf("note" to "Done", "over" to listOf("A", "C"), "tone" to "info"),
                mapOf("from" to "A", "to" to "C", "label" to "6", "line" to "solid", "kind" to "async"),
            ),
        )
        val geo = layoutSequence(props, availW = 335f)
        assertEquals(listOf("1", "2", "3", "self", "4", "5", "6"), geo.messages.map { it.label })
        // 1=call(solid), 2=return(dashed), 3=call(solid), self=solid, 4=return(dashed), 5=return(dashed), 6=async(solid)
        assertEquals(listOf("solid", "dashed", "solid", "solid", "dashed", "dashed", "solid"), geo.messages.map { it.line })
        assertEquals("open", geo.messages.last().head)
        assertEquals(2, geo.bars.size)

        // Rightmost lane self-call flips left!
        val selfCall = geo.messages[3]
        assertEquals(-1, selfCall.loopSign)
        assertTrue("self-call label should sit left of rightmost lane", selfCall.labelX < geo.xs[2])

        // Time strictly increases downward.
        for (i in 1 until geo.messages.size) {
            assertTrue("message $i must be below ${i - 1}", geo.messages[i].y > geo.messages[i - 1].y)
        }
        // Alt block encloses messages 1..5.
        val outer = geo.blocks.single()
        assertEquals("alt", outer.kind)
        assertEquals(1, outer.firstStep)
        for (m in geo.messages.subList(1, 6)) {
            assertTrue(m.y > outer.y && m.y < outer.y + outer.h)
        }
        assertEquals(6, geo.dividers.single().firstStep)
        assertEquals(5, geo.notes.single().afterStep)

        // Determinism check.
        assertEquals(geo, layoutSequence(props, availW = 335f))

        // activations = false suppresses bars while still inferring return dashed lines.
        val noBars = layoutSequence(props + ("activations" to false), availW = 335f)
        assertTrue(noBars.bars.isEmpty())
        assertEquals("dashed", noBars.messages[1].line)
    }

    @Test
    fun `sequence sets footer flag on tall diagrams and clips arrows to nested activation bars`() {
        val msgs = List(16) { i ->
            if (i % 2 == 0) mapOf("from" to "Client", "to" to "Server", "label" to "req $i")
            else mapOf("from" to "Server", "to" to "Client", "label" to "res $i")
        }
        val tall = layoutSequence(
            mapOf("participants" to listOf("Client", "Server"), "messages" to msgs),
            availW = 335f,
        )
        assertTrue("tall sequence bodyEnd=${tall.bodyEnd} headH=${tall.headH} should enable footer", tall.footer)
        assertTrue(tall.h > tall.bodyEnd + tall.headH)

        // Nested activation level staggering + bar-edge clipping.
        val nested = layoutSequence(
            mapOf(
                "participants" to listOf("A", "B"),
                "messages" to listOf(
                    mapOf("from" to "A", "to" to "B", "label" to "outer"),
                    mapOf("from" to "A", "to" to "B", "label" to "inner"),
                    mapOf("from" to "B", "to" to "A", "label" to "innerRet"),
                    mapOf("from" to "B", "to" to "A", "label" to "outerRet"),
                ),
            ),
            availW = 335f,
        )
        assertEquals(listOf(0, 1), nested.bars.map { it.level })
        assertTrue("inner call should stop at active bar left edge", nested.messages[1].x1 < nested.xs[1])
    }
}
