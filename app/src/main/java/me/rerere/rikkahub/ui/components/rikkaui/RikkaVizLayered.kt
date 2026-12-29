package me.rerere.rikkahub.ui.components.rikkaui

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/**
 * Sugiyama-style layered directed graph layout engine (pure JVM Kotlin port of `viz-layered.js`).
 *
 * Operates in an abstract `(cross, main)` frame:
 * - `down` / `up`: cross -> x, main -> y
 * - `right` / `left`: cross -> y, main -> x
 * Pipeline: break cycles -> assign ranks -> order layers -> solve cross coordinates -> route -> separate labels.
 */
internal object RikkaVizLayered {

    private data class GroupPad(
        val crossStart: Double,
        val crossEnd: Double,
        val mainStart: Double,
        val mainEnd: Double,
    )

    private data class LayeredOpt(
        val direction: String,
        val gapNode: Double,
        val gapLane: Double,
        val gapMain: Double,
        val track: Double,
        val groupPad: GroupPad,
        val swap: Pair<Int, Int>? = null,
    )

    private data class LayeredEdgeStyle(
        val arrow: String,
        val key: String,
    )

    private data class LayeredInputNode(
        val sized: VizSizedNode,
        val g: Int,
    )

    private data class LayeredInputEdge(
        val i: Int,
        val u: Int,
        val v: Int,
        val label: VizTextBlock?,
        val style: LayeredEdgeStyle,
    )

    private data class LayeredInputGroup(
        val id: String,
        val label: String,
        val tone: String?,
        val labelW: Double,
    )

    private data class LayeredInput(
        val nodes: List<LayeredInputNode>,
        val edges: List<LayeredInputEdge>,
        val groups: List<LayeredInputGroup>,
    )

    private class WorkingNode(
        val input: LayeredInputNode,
        val v: Int,
        val cs: Double,
        val ms: Double,
        val g: Int,
        var c: Double = 0.0,
        var m: Double = 0.0,
    )

    private class WorkingGroup(
        val id: String,
        val label: String,
        val tone: String?,
        val labelW: Double,
        val minCross: Double,
        var r0: Int = 0,
        var r1: Int = 0,
        var x0: Double = 0.0,
        var x1: Double = 0.0,
    )

    private data class RankArc(val u: Int, val v: Int, val w: Double)

    private class LayerItem(
        val kind: Char, // 'n' = real node, 'd' = long/back-edge dummy, 'p' = group placeholder
        val v: Int = -1,
        val lane: EdgeLane? = null,
        val g: Int = -1,
        var lo: Double = 0.0,
        var hi: Double = 0.0,
        var r: Int = 0,
        var pos: Int = 0,
        var k: Int = 0,
        var x: Double = 0.0,
    )

    private class LayerSeg(
        val a: LayerItem,
        val b: LayerItem,
        val arc: FlowArc,
    )

    private class EdgeLane(
        val arc: FlowArc,
        val back: Boolean,
        val sign: Int = 0,
        val uItem: LayerItem? = null,
        val vItem: LayerItem? = null,
        val items: MutableList<LayerItem> = mutableListOf(),
        var labelRank: Int = 0,
    )

    private class PortSpec(
        val xs: MutableList<Double> = mutableListOf(),
        var straight: Boolean = false,
        var off: Double = 0.0,
    )

    private data class PortSideKey(val v: Int, val which: String)

    private class Bus(
        val tops: MutableList<Double> = mutableListOf(),
        val bottoms: MutableList<Double> = mutableListOf(),
        var lo: Double = Double.POSITIVE_INFINITY,
        var hi: Double = Double.NEGATIVE_INFINITY,
        var track: Int = 0,
        var y: Double = 0.0,
    )

    private class GapRun(
        val x1: Double,
        val x2: Double,
        val gap: Int,
        val arc: FlowArc,
        val first: Boolean = false,
        val last: Boolean = false,
        val which: String = "",
        var bus: Bus? = null,
        var trackEnd: Double = 0.0,
    )

    private class GapInfo(
        val y0: Double,
        val y1: Double,
        val t0: Double,
        val zs: Double,
        val closes: Double,
        val opens: Double,
    )

    private class FlowArc(
        val u: Int,
        val v: Int,
        val e: LayeredInputEdge,
        val back: Boolean,
        var lane: EdgeLane? = null,
        var chain: List<LayerItem> = emptyList(),
        var labelAt: String = "target",
        var sideU: Boolean = false,
        var sideV: Boolean = false,
        var topX: Double = 0.0,
        var bottomX: Double = 0.0,
        var corner: Int = 0,
        var portU: PortSpec? = null,
        var portV: PortSpec? = null,
        val runs: MutableList<GapRun> = mutableListOf(),
        var runU: GapRun? = null,
        var runV: GapRun? = null,
    )

    private data class Pull(val a: Int, val b: Int, val w: Double)
    private data class SepConstraint(val a: Int, val b: Int, val gap: Double)

    private class LayeredResult(
        val nodes: List<VizPlacedNode>,
        val edges: List<VizPlacedEdge>,
        val groups: List<VizPlacedGroup>,
        val w: Float,
        val h: Float,
        val crossings: Int,
        val awkward: Int,
        val layerSizes: List<Int>,
    )

    // ===================== Cycles & Ranks =====================

    private fun findBackEdges(n: Int, edges: List<LayeredInputEdge>): Set<LayeredInputEdge> {
        val out = Array(n) { mutableListOf<LayeredInputEdge>() }
        for (e in edges) out[e.u].add(e)
        val state = IntArray(n)
        val back = HashSet<LayeredInputEdge>()
        fun visit(start: Int) {
            val stackNode = IntArray(n + 1)
            val stackIdx = IntArray(n + 1)
            var sp = 0
            stackNode[0] = start
            stackIdx[0] = 0
            state[start] = 1
            while (sp >= 0) {
                val u = stackNode[sp]
                val idx = stackIdx[sp]
                val adj = out[u]
                if (idx >= adj.size) {
                    state[u] = 2
                    sp--
                } else {
                    stackIdx[sp] = idx + 1
                    val e = adj[idx]
                    when (state[e.v]) {
                        1 -> back.add(e)
                        0 -> {
                            state[e.v] = 1
                            sp++
                            stackNode[sp] = e.v
                            stackIdx[sp] = 0
                        }
                    }
                }
            }
        }
        for (i in 0 until n) if (state[i] == 0) visit(i)
        return back
    }

    private fun reachable(n: Int, arcs: List<RankArc>): Array<BooleanArray> {
        val out = Array(n) { mutableListOf<Int>() }
        for (a in arcs) out[a.u].add(a.v)
        val stack = IntArray(n)
        return Array(n) { s ->
            val seen = BooleanArray(n)
            var sp = 0
            stack[0] = s
            while (sp >= 0) {
                val u = stack[sp--]
                for (v in out[u]) {
                    if (!seen[v]) {
                        seen[v] = true
                        stack[++sp] = v
                    }
                }
            }
            seen
        }
    }

    private fun assignRanks(n: Int, arcs: List<RankArc>): IntArray {
        val ins = Array(n) { mutableListOf<RankArc>() }
        val outs = Array(n) { mutableListOf<RankArc>() }
        for (a in arcs) {
            ins[a.v].add(a)
            outs[a.u].add(a)
        }
        val rank = IntArray(n)
        val indeg = IntArray(n) { ins[it].size }
        val queue = IntArray(n)
        var head = 0
        var tail = 0
        for (i in 0 until n) if (indeg[i] == 0) queue[tail++] = i
        while (head < tail) {
            val u = queue[head++]
            for (a in outs[u]) {
                if (rank[u] + 1 > rank[a.v]) rank[a.v] = rank[u] + 1
                indeg[a.v]--
                if (indeg[a.v] == 0) queue[tail++] = a.v
            }
        }
        // Slide nodes inside their slack toward the heavier edge side.
        for (pass in 0 until 40) {
            var moved = false
            for (qi in 0 until tail) {
                val v = queue[qi]
                var wIn = 0.0
                var lo = 0
                for (a in ins[v]) {
                    wIn += a.w
                    if (rank[a.u] + 1 > lo) lo = rank[a.u] + 1
                }
                var wOut = 0.0
                var hi = Int.MAX_VALUE
                for (a in outs[v]) {
                    wOut += a.w
                    if (rank[a.v] - 1 < hi) hi = rank[a.v] - 1
                }
                val target = when {
                    wIn > wOut -> lo
                    wIn < wOut && hi != Int.MAX_VALUE -> hi
                    else -> rank[v]
                }
                if (target != rank[v]) {
                    rank[v] = target
                    moved = true
                }
            }
            if (!moved) break
        }
        val used = rank.distinct().sorted()
        val index = HashMap<Int, Int>(used.size * 2)
        used.forEachIndexed { i, r -> index[r] = i }
        return IntArray(n) { index[rank[it]] ?: 0 }
    }

    // ===================== Layer Ordering =====================

    private fun countCrossings(layers: List<MutableList<LayerItem>>, segs: List<List<LayerSeg>>): Int {
        var total = 0
        for (l in layers) l.forEachIndexed { i, it -> it.pos = i }
        for (gap in segs) {
            for (i in gap.indices) {
                val gi = gap[i]
                for (j in i + 1 until gap.size) {
                    val gj = gap[j]
                    if ((gi.a.pos - gj.a.pos).toLong() * (gi.b.pos - gj.b.pos).toLong() < 0L) total++
                }
            }
        }
        return total
    }

    private class OrderUnit(val g: Int, val items: MutableList<LayerItem>) {
        var key: Double = 0.0
        var pos: Int = 0
    }

    private fun orderLayers(
        layers: List<MutableList<LayerItem>>,
        segs: List<List<LayerSeg>>,
        groupCount: Int,
    ): Int {
        val up = HashMap<LayerItem, MutableList<LayerItem>>()
        val down = HashMap<LayerItem, MutableList<LayerItem>>()
        for (l in layers) {
            for (it in l) {
                up[it] = mutableListOf()
                down[it] = mutableListOf()
            }
        }
        for (gap in segs) {
            for (s in gap) {
                down[s.a]!!.add(s.b)
                up[s.b]!!.add(s.a)
            }
        }
        fun setPos(l: List<LayerItem>) = l.forEachIndexed { i, it -> it.pos = i }
        fun groupOrder(): DoubleArray {
            val sum = DoubleArray(groupCount)
            val cnt = IntArray(groupCount)
            for (l in layers) {
                if (l.isEmpty()) continue
                val len = l.size.toDouble()
                for (it in l) {
                    if (it.g >= 0) {
                        sum[it.g] += (it.pos + 0.5) / len
                        cnt[it.g]++
                    }
                }
            }
            return DoubleArray(groupCount) { g -> if (cnt[g] > 0) sum[g] / cnt[g] else 0.0 }
        }
        fun arrange(l: MutableList<LayerItem>, keyOf: (LayerItem) -> Double, gPos: DoubleArray) {
            val units = mutableListOf<OrderUnit>()
            val byGroup = HashMap<Int, OrderUnit>()
            for (it in l) {
                if (it.g < 0) {
                    units.add(OrderUnit(-1, mutableListOf(it)))
                } else {
                    val existing = byGroup[it.g]
                    if (existing != null) {
                        existing.items.add(it)
                    } else {
                        val u = OrderUnit(it.g, mutableListOf(it))
                        byGroup[it.g] = u
                        units.add(u)
                    }
                }
            }
            for (u in units) {
                u.items.sortWith(compareBy<LayerItem>({ keyOf(it) }, { it.pos }))
                var s = 0.0
                var minPos = Int.MAX_VALUE
                for (it in u.items) {
                    s += keyOf(it)
                    if (it.pos < minPos) minPos = it.pos
                }
                u.key = s / u.items.size
                u.pos = minPos
            }
            units.sortWith(compareBy<OrderUnit>({ it.key }, { it.pos }))
            val slots = mutableListOf<Int>()
            for (i in units.indices) if (units[i].g >= 0) slots.add(i)
            val grouped = slots.map { units[it] }.sortedBy { gPos[it.g] }
            slots.forEachIndexed { idx, slot -> units[slot] = grouped[idx] }
            l.clear()
            for (u in units) l.addAll(u.items)
            setPos(l)
        }
        layers.forEach(::setPos)
        fun settle() {
            val g = groupOrder()
            for (l in layers) arrange(l, { it.pos.toDouble() }, g)
        }
        settle()
        var best = layers.map { it.toList() }
        var bestScore = countCrossings(layers, segs)

        fun sweep(downward: Boolean) {
            val indices = if (downward) layers.indices.toList() else layers.indices.reversed()
            for (i in indices) {
                val adj = if (downward) up else down
                val g = groupOrder()
                val other = if (downward) layers.getOrNull(i - 1) else layers.getOrNull(i + 1)
                val scale = if (other != null && other.isNotEmpty()) {
                    layers[i].size.toDouble() / other.size.toDouble()
                } else {
                    1.0
                }
                val keys = HashMap<LayerItem, Double>(layers[i].size * 2)
                for (it in layers[i]) {
                    val ns = adj[it].orEmpty()
                    keys[it] = if (ns.isNotEmpty()) {
                        var sum = 0.0
                        for (x in ns) sum += x.pos
                        ((sum / ns.size + 0.5) * scale - 0.5)
                    } else {
                        it.pos.toDouble()
                    }
                }
                arrange(layers[i], { keys[it] ?: it.pos.toDouble() }, g)
            }
        }
        fun localCross(list: List<LayerItem>, i: Int): Int {
            var c = 0
            val a = list[i]
            val b = list[i + 1]
            for (adj in listOf(up, down)) {
                val pa = adj[a].orEmpty()
                val pb = adj[b].orEmpty()
                for (p in pa) {
                    for (q in pb) {
                        c += (p.pos - q.pos).sign
                    }
                }
            }
            return c
        }
        fun transpose() {
            var round = 0
            var changed = true
            while (changed && round < 6) {
                changed = false
                for (l in layers) {
                    for (i in 0 until l.size - 1) {
                        if (l[i].g != l[i + 1].g || localCross(l, i) <= 0) continue
                        val tmp = l[i]
                        l[i] = l[i + 1]
                        l[i + 1] = tmp
                        l[i].pos = i
                        l[i + 1].pos = i + 1
                        changed = true
                    }
                }
                round++
            }
        }

        var iter = 0
        while (iter < 16 && bestScore > 0) {
            sweep(iter % 2 == 0)
            transpose()
            settle()
            val score = countCrossings(layers, segs)
            if (score < bestScore) {
                bestScore = score
                best = layers.map { it.toList() }
            }
            iter++
        }
        best.forEachIndexed { i, l ->
            layers[i].clear()
            layers[i].addAll(l)
            setPos(layers[i])
        }
        return bestScore
    }

    // ===================== Cross Coordinates (QP Dual Projected Gauss-Seidel) =====================

    /** Solves min sum w*(x_i - x_j)^2 subject to x_b - x_a >= gap via dual projected Gauss-Seidel. */
    private fun solveSeparation(
        n: Int,
        pulls: List<Pull>,
        cons: List<SepConstraint>,
        init: DoubleArray,
    ): DoubleArray {
        if (n == 0) return DoubleArray(0)
        val q = Array(n) { DoubleArray(n) }
        val b = DoubleArray(n)
        for (i in 0 until n) {
            q[i][i] += 0.02
            b[i] += 0.02 * init[i]
        }
        for (p in pulls) {
            if (p.a == p.b) continue
            q[p.a][p.a] += p.w
            q[p.b][p.b] += p.w
            q[p.a][p.b] -= p.w
            q[p.b][p.a] -= p.w
        }
        val inv = Array(n) { i -> DoubleArray(n).also { it[i] = 1.0 } }
        for (c in 0 until n) {
            val d = q[c][c]
            if (abs(d) < 1e-12) continue
            val qc = q[c]
            val invc = inv[c]
            for (k in 0 until n) {
                qc[k] /= d
                invc[k] /= d
            }
            for (r in 0 until n) {
                if (r == c) continue
                val m = q[r][c]
                if (m == 0.0) continue
                val qr = q[r]
                val invr = inv[r]
                for (k in 0 until n) {
                    qr[k] -= m * qc[k]
                    invr[k] -= m * invc[k]
                }
            }
        }
        val x = DoubleArray(n)
        for (i in 0 until n) {
            var sum = 0.0
            val invi = inv[i]
            for (k in 0 until n) sum += invi[k] * b[k]
            x[i] = sum
        }
        val lambda = DoubleArray(cons.size)
        val diag = DoubleArray(cons.size) { k ->
            val c = cons[k]
            inv[c.a][c.a] + inv[c.b][c.b] - 2.0 * inv[c.a][c.b]
        }
        for (it in 0 until 400) {
            var worst = 0.0
            for (k in cons.indices) {
                val dk = diag[k]
                if (dk <= 1e-12) continue
                val c = cons[k]
                val next = max(0.0, lambda[k] + (c.gap - (x[c.b] - x[c.a])) / dk)
                val delta = next - lambda[k]
                if (delta == 0.0) continue
                lambda[k] = next
                val err = abs(delta) * dk
                if (err > worst) worst = err
                val ra = inv[c.a]
                val rb = inv[c.b]
                for (i in 0 until n) x[i] += delta * (rb[i] - ra[i])
            }
            if (worst < 0.05) break
        }
        return x
    }

    private fun assignCross(
        layers: List<List<LayerItem>>,
        items: List<LayerItem>,
        segs: List<List<LayerSeg>>,
        lanes: List<EdgeLane>,
        groups: List<WorkingGroup>,
        depth: IntArray,
        height: IntArray,
        opt: LayeredOpt,
    ) {
        val total = items.size + groups.size * 2
        items.forEachIndexed { i, it -> it.k = i }
        fun leftVar(g: Int) = items.size + g * 2
        fun rightVar(g: Int) = items.size + g * 2 + 1

        val cons = mutableListOf<SepConstraint>()
        fun gapOf(a: LayerItem, b: LayerItem) = if (a.kind == 'n' && b.kind == 'n') opt.gapNode else opt.gapLane

        for (l in layers) {
            for (i in l.indices) {
                val a = l[i]
                val p = if (i > 0) l[i - 1] else null
                val opens = a.g >= 0 && (p == null || p.g != a.g)
                val closes = p != null && p.g >= 0 && p.g != a.g
                if (p != null && !opens && !closes) {
                    cons.add(SepConstraint(p.k, a.k, p.hi + a.lo + gapOf(p, a)))
                }
                if (closes) {
                    cons.add(SepConstraint(p!!.k, rightVar(p.g), p.hi + opt.groupPad.crossEnd))
                }
                val left = if (p != null) (if (closes) rightVar(p.g) else p.k) else -1
                val leftSize = if (p != null) (if (closes) 0.0 else p.hi) else 0.0
                if (opens) {
                    if (left >= 0) cons.add(SepConstraint(left, leftVar(a.g), leftSize + 10.0))
                    cons.add(SepConstraint(leftVar(a.g), a.k, a.lo + opt.groupPad.crossStart))
                } else if (closes) {
                    cons.add(SepConstraint(left, a.k, a.lo + 10.0))
                }
            }
            val last = l.lastOrNull()
            if (last != null && last.g >= 0) {
                cons.add(SepConstraint(last.k, rightVar(last.g), last.hi + opt.groupPad.crossEnd))
            }
        }
        groups.forEachIndexed { i, g ->
            cons.add(SepConstraint(leftVar(i), rightVar(i), g.minCross))
        }

        // Contract aligned spine/lane items into one variable whenever constraints remain acyclic.
        val rep = IntArray(total) { it }
        fun find(start: Int): Int {
            var i = start
            while (rep[i] != i) {
                rep[i] = rep[rep[i]]
                i = rep[i]
            }
            return i
        }
        val next = Array(total) { mutableListOf<Int>() }
        for (c in cons) next[c.a].add(c.b)

        val seenStamp = IntArray(total)
        var stamp = 0
        val stack = IntArray(total + 1)
        fun reaches(from: Int, to: Int): Boolean {
            stamp++
            seenStamp[from] = stamp
            var sp = 0
            stack[0] = from
            while (sp >= 0) {
                val u = stack[sp--]
                for (v in next[u]) {
                    val r = find(v)
                    if (r == to) return true
                    if (seenStamp[r] != stamp) {
                        seenStamp[r] = stamp
                        stack[++sp] = r
                    }
                }
            }
            return false
        }
        fun merge(rawA: Int, rawB: Int): Boolean {
            val a = find(rawA)
            val b = find(rawB)
            if (a == b) return true
            if (reaches(a, b) || reaches(b, a)) return false
            rep[b] = a
            next[a].addAll(next[b])
            return true
        }
        for (lane in lanes) {
            for (i in 1 until lane.items.size) {
                merge(lane.items[i - 1].k, lane.items[i].k)
            }
        }

        val down = HashMap<LayerItem, MutableList<LayerItem>>()
        val up = HashMap<LayerItem, MutableList<LayerItem>>()
        for (gap in segs) {
            for (s in gap) {
                down.getOrPut(s.a) { mutableListOf() }.add(s.b)
                up.getOrPut(s.b) { mutableListOf() }.add(s.a)
            }
        }
        fun through(it: LayerItem): Int = if (it.kind == 'n') depth[it.v] + height[it.v] else 0
        fun mainOf(list: List<LayerItem>?): LayerItem? {
            if (list.isNullOrEmpty()) return null
            val near = list.filter { it.kind == 'n' }
            val c = (if (near.isNotEmpty()) near else list).sortedBy { it.pos }
            if (c.size % 2 == 1) return c[(c.size - 1) / 2]
            var top = Int.MIN_VALUE
            var topCount = 0
            var topIdx = -1
            for (i in c.indices) {
                val sc = through(c[i])
                if (sc > top) {
                    top = sc
                    topCount = 1
                    topIdx = i
                } else if (sc == top) {
                    topCount++
                }
            }
            return if (topCount == 1) c[topIdx] else null
        }
        val wanted = mutableListOf<LayerSeg>()
        for (gap in segs) {
            for (s in gap) {
                if (s.a.kind == 'd' && s.b.kind == 'd') continue
                if (mainOf(down[s.a]) === s.b && mainOf(up[s.b]) === s.a) wanted.add(s)
            }
        }
        wanted.sortByDescending { through(it.a) + through(it.b) }
        for (s in wanted) merge(s.a.k, s.b.k)

        val ids = HashMap<Int, Int>(total * 2)
        for (i in 0 until total) {
            val r = find(i)
            if (!ids.containsKey(r)) ids[r] = ids.size
        }
        fun varId(i: Int) = ids[find(i)]!!
        val varCount = ids.size

        val init = DoubleArray(varCount)
        for (l in layers) {
            var cx = 0.0
            var width = 0.0
            for (it in l) width += it.lo + it.hi + opt.gapNode
            for (it in l) {
                cx += it.lo
                init[varId(it.k)] = cx - width / 2.0
                cx += it.hi + opt.gapNode
            }
        }
        val pulls = mutableListOf<Pull>()
        for (gap in segs) {
            for (s in gap) {
                val both = s.a.kind == 'n' && s.b.kind == 'n'
                pulls.add(Pull(varId(s.a.k), varId(s.b.k), if (both) 1.0 else 0.4))
            }
        }
        for (lane in lanes) {
            if (lane.back && lane.items.isNotEmpty()) {
                lane.uItem?.let { pulls.add(Pull(varId(lane.items.first().k), varId(it.k), 0.15)) }
                lane.vItem?.let { pulls.add(Pull(varId(lane.items.last().k), varId(it.k), 0.15)) }
            }
        }
        groups.indices.forEach { i ->
            pulls.add(Pull(varId(leftVar(i)), varId(rightVar(i)), 0.3))
        }
        val merged = LinkedHashMap<Long, SepConstraint>()
        for (c in cons) {
            val a = varId(c.a)
            val b = varId(c.b)
            if (a == b) continue
            val key = (a.toLong() shl 20) or (b.toLong() and 0xFFFFFL)
            val prev = merged[key]
            if (prev == null || prev.gap < c.gap) merged[key] = SepConstraint(a, b, c.gap)
        }
        val consList = merged.values.toList()
        val x = solveSeparation(varCount, pulls, consList, init)

        // Final topological projection eliminates any residual solver error so nothing can overlap.
        val indeg = IntArray(varCount)
        val outs = Array(varCount) { mutableListOf<SepConstraint>() }
        for (c in consList) {
            indeg[c.b]++
            outs[c.a].add(c)
        }
        val queue = IntArray(varCount)
        var head = 0
        var tail = 0
        for (i in 0 until varCount) if (indeg[i] == 0) queue[tail++] = i
        while (head < tail) {
            val u = queue[head++]
            for (c in outs[u]) {
                val need = x[c.a] + c.gap
                if (need > x[c.b]) x[c.b] = need
                indeg[c.b]--
                if (indeg[c.b] == 0) queue[tail++] = c.b
            }
        }
        for (it in items) it.x = jsRound(x[varId(it.k)] * 2.0) / 2.0
        groups.forEachIndexed { i, g ->
            g.x0 = x[varId(leftVar(i))]
            g.x1 = x[varId(rightVar(i))]
        }
    }

    // ===================== Track Assignment & Routing =====================

    private fun assignTracks(buses: List<Bus>): Int {
        fun cost(a: Bus, b: Bus): Int {
            var c = 0
            for (x in b.tops) {
                if (a.bottoms.any { y -> abs(x - y) < 5.0 }) c += 8
                if (x > a.lo + 1.0 && x < a.hi - 1.0) c++
            }
            for (x in a.bottoms) {
                if (x > b.lo + 1.0 && x < b.hi - 1.0) c++
            }
            return c
        }
        val order = mutableListOf<Bus>()
        val sorted = buses.sortedWith(compareBy<Bus>({ it.lo }, { it.hi }))
        for (b in sorted) {
            var bestAt = order.size
            var bestCost = Int.MAX_VALUE
            for (at in order.size downTo 0) {
                var c = 0
                for (i in order.indices) {
                    c += if (i < at) cost(order[i], b) else cost(b, order[i])
                }
                if (c < bestCost) {
                    bestCost = c
                    bestAt = at
                }
            }
            order.add(bestAt, b)
        }
        var tracks = 0
        for (i in order.indices) {
            val b = order[i]
            b.track = 0
            for (j in 0 until i) {
                val o = order[j]
                if (o.lo < b.hi + 8.0 && b.lo < o.hi + 8.0) {
                    b.track = max(b.track, o.track + 1)
                }
            }
            tracks = max(tracks, b.track + 1)
        }
        return tracks
    }

    private data class RoutedLabel(val lab: VizTextBlock, val c: Double, val m: Double)
    private data class RoutedEdge(val e: LayeredInputEdge, val pts: List<Pair<Double, Double>>, val label: RoutedLabel?)

    private fun layoutLayered(input: LayeredInput, opt: LayeredOpt): LayeredResult {
        val horizontal = opt.direction == "right" || opt.direction == "left"
        val reversed = opt.direction == "up" || opt.direction == "left"
        val nodes = input.nodes.mapIndexed { i, n ->
            WorkingNode(
                input = n,
                v = i,
                cs = if (horizontal) n.sized.h.toDouble() else n.sized.w.toDouble(),
                ms = if (horizontal) n.sized.w.toDouble() else n.sized.h.toDouble(),
                g = n.g,
            )
        }
        fun crossSize(l: VizTextBlock): Double = if (horizontal) l.h.toDouble() else l.w.toDouble()
        fun mainSize(l: VizTextBlock): Double = if (horizontal) l.w.toDouble() else l.h.toDouble()
        fun sideOf(which: String): VizSide {
            val start = if (reversed) which != "start" else which == "start"
            return if (horizontal) {
                if (start) VizSide.LEFT else VizSide.RIGHT
            } else {
                if (start) VizSide.TOP else VizSide.BOTTOM
            }
        }
        fun outlineMain(n: WorkingNode, which: String, off: Double): Double =
            outline(n.input.sized, sideOf(which), off.toFloat()).toDouble()
        fun outlineCross(n: WorkingNode, signDir: Int, off: Double): Double {
            val side = if (horizontal) {
                if (signDir > 0) VizSide.BOTTOM else VizSide.TOP
            } else {
                if (signDir > 0) VizSide.RIGHT else VizSide.LEFT
            }
            return outline(n.input.sized, side, (if (reversed) -off else off).toFloat()).toDouble()
        }

        val loops = input.edges.filter { it.u == it.v }
        val plain = input.edges.filter { it.u != it.v }
        val backSet = findBackEdges(nodes.size, plain)
        val arcs = plain.map { e ->
            if (e in backSet) FlowArc(u = e.v, v = e.u, e = e, back = true)
            else FlowArc(u = e.u, v = e.v, e = e, back = false)
        }
        val rankArcs = arcs.mapTo(mutableListOf()) { RankArc(it.u, it.v, if (it.back) 0.2 else 1.0) }
        val groups = input.groups.map { g ->
            WorkingGroup(
                id = g.id,
                label = g.label,
                tone = g.tone,
                labelW = g.labelW,
                minCross = if (horizontal) 0.0 else g.labelW + 22.0,
            )
        }
        // Stack related groups instead of interleaving their layers when acyclic.
        for (a in groups.indices) {
            for (b in groups.indices) {
                if (a == b || arcs.none { nodes[it.u].g == a && nodes[it.v].g == b }) continue
                val reach = reachable(nodes.size, rankArcs)
                val groupA = nodes.filter { it.g == a }
                val groupB = nodes.filter { it.g == b }
                if (groupB.any { q -> groupA.any { p -> reach[q.v][p.v] } }) continue
                for (p in groupA) {
                    for (q in groupB) {
                        rankArcs.add(RankArc(p.v, q.v, 0.0))
                    }
                }
            }
        }
        val rank = assignRanks(nodes.size, rankArcs)
        val layerCount = (rank.maxOrNull() ?: 0) + 1
        val depth = IntArray(nodes.size)
        val height = IntArray(nodes.size)
        val byRank = nodes.indices.sortedBy { rank[it] }
        val forward = arcs.filter { !it.back }
        for (v in byRank) {
            for (a in forward) {
                if (a.u == v && depth[v] + 1 > depth[a.v]) depth[a.v] = depth[v] + 1
            }
        }
        for (v in byRank.reversed()) {
            for (a in forward) {
                if (a.v == v && height[v] + 1 > height[a.u]) height[a.u] = height[v] + 1
            }
        }

        // Layer items: real nodes, long-edge dummies ('d'), and group placeholders ('p').
        val layers = List(layerCount) { mutableListOf<LayerItem>() }
        val segs = List(max(0, layerCount - 1)) { mutableListOf<LayerSeg>() }
        val items = mutableListOf<LayerItem>()
        val nodeItem = arrayOfNulls<LayerItem>(nodes.size)
        val lanes = mutableListOf<EdgeLane>()
        fun addItem(r: Int, it: LayerItem): LayerItem {
            it.r = r
            items.add(it)
            layers[r].add(it)
            return it
        }
        val outArcs = Array(nodes.size) { mutableListOf<FlowArc>() }
        val hasForwardIn = BooleanArray(nodes.size)
        for (a in forward) {
            outArcs[a.u].add(a)
            hasForwardIn[a.v] = true
        }
        val seen = BooleanArray(nodes.size)
        fun place(v: Int) {
            if (seen[v]) return
            seen[v] = true
            val n = nodes[v]
            nodeItem[v] = addItem(rank[v], LayerItem(kind = 'n', v = v, g = n.g, lo = n.cs / 2.0, hi = n.cs / 2.0))
            for (a in outArcs[v]) {
                if (rank[a.v] - rank[v] > 1) {
                    val lane = EdgeLane(arc = a, back = false)
                    val g = if (n.g >= 0 && n.g == nodes[a.v].g) n.g else -1
                    for (r in rank[v] + 1 until rank[a.v]) {
                        lane.items.add(addItem(r, LayerItem(kind = 'd', lane = lane, g = g, lo = 3.0, hi = 3.0)))
                    }
                    lanes.add(lane)
                    a.lane = lane
                }
                place(a.v)
            }
        }
        for (v in byRank) if (!hasForwardIn[v]) place(v)
        for (v in byRank) place(v)

        for (a in forward) {
            val chain = mutableListOf<LayerItem>()
            chain.add(nodeItem[a.u]!!)
            a.lane?.let { chain.addAll(it.items) }
            chain.add(nodeItem[a.v]!!)
            a.chain = chain
            for (i in 1 until chain.size) {
                segs[chain[i - 1].r].add(LayerSeg(chain[i - 1], chain[i], a))
            }
        }
        groups.forEachIndexed { gi, g ->
            var r0 = Int.MAX_VALUE
            var r1 = Int.MIN_VALUE
            for (n in nodes) {
                if (n.g == gi) {
                    if (rank[n.v] < r0) r0 = rank[n.v]
                    if (rank[n.v] > r1) r1 = rank[n.v]
                }
            }
            if (r0 <= r1) {
                g.r0 = r0
                g.r1 = r1
                for (r in r0..r1) {
                    if (layers[r].none { it.g == gi }) {
                        addItem(r, LayerItem(kind = 'p', g = gi, lo = 0.0, hi = 0.0))
                    }
                }
            }
        }
        var crossCount = orderLayers(layers, segs, groups.size)
        opt.swap?.let { (r, i) ->
            val l = layers[r]
            if (i >= 0 && i + 1 < l.size && l[i].g == l[i + 1].g) {
                val tmp = l[i]
                l[i] = l[i + 1]
                l[i + 1] = tmp
            }
            crossCount = countCrossings(layers, segs)
        }
        val layerSizes = layers.map { it.size }

        // Edge labels claim cross space at the item they hang from.
        fun widen(it: LayerItem, half: Double) {
            if (half > it.lo) it.lo = half
            if (half > it.hi) it.hi = half
        }
        fun labelledInto(v: Int): Int {
            val r = rank[v] - 1
            if (r < 0 || r >= segs.size) return 0
            val targetItem = nodeItem[v]
            var cnt = 0
            for (s in segs[r]) {
                if (s.b === targetItem && s.arc.chain[1] === s.b && s.arc.e.label != null) cnt++
            }
            return cnt
        }
        for (a in forward) {
            val lab = a.e.label ?: continue
            val target = a.chain[1]
            val crowded = target.kind == 'n' && labelledInto(a.v) > 1
            a.labelAt = if (crowded) (if (outArcs[a.u].size == 1) "source" else "own") else "target"
            widen(if (a.labelAt == "source") nodeItem[a.u]!! else target, crossSize(lab) / 2.0 + 3.0)
        }
        for (e in loops) {
            val it = nodeItem[e.u]!!
            val need = nodes[e.u].cs / 2.0 + 20.0 + (e.label?.let { crossSize(it) + 4.0 } ?: 0.0)
            if (need > it.hi) it.hi = need
        }

        // Back edges run in outer lanes on the less obstructed side.
        val backs = arcs.filter { it.back }.sortedBy { rank[it.v] - rank[it.u] }
        val taken = HashMap<String, MutableList<String>>()
        for (a in backs) {
            val gu = nodes[a.u].g
            val g = if (gu >= 0 && gu == nodes[a.v].g) gu else -1
            fun blockers(v: Int, signDir: Int): Int {
                val it = nodeItem[v]!!
                return layers[it.r].count { o ->
                    o.kind == 'n' && (g < 0 || o.g == g) && (o.pos - it.pos) * signDir > 0
                }
            }
            val right = blockers(a.u, 1) + blockers(a.v, 1)
            val left = blockers(a.u, -1) + blockers(a.v, -1)
            val signDir = if (left < right) -1 else 1
            val lane = EdgeLane(
                arc = a,
                back = true,
                sign = signDir,
                uItem = nodeItem[a.u],
                vItem = nodeItem[a.v],
            )
            val labelRank = (rank[a.u] + rank[a.v]) / 2
            for (r in rank[a.u]..rank[a.v]) {
                val it = LayerItem(kind = 'd', lane = lane, g = g, lo = 4.0, hi = 4.0, r = r)
                a.e.label?.let { lab ->
                    if (r == labelRank || r == labelRank + 1) widen(it, crossSize(lab) / 2.0 + 3.0)
                }
                items.add(it)
                val l = layers[r]
                val own = if (g >= 0) l.filter { o -> o.g == g } else emptyList()
                if (g < 0 || own.isEmpty()) {
                    if (signDir > 0) l.add(it) else l.add(0, it)
                } else {
                    val anchor = if (signDir > 0) own.last() else own.first()
                    val insertIdx = l.indexOf(anchor) + (if (signDir > 0) 1 else 0)
                    l.add(insertIdx, it)
                }
                lane.items.add(it)
            }
            for (l in layers) l.forEachIndexed { i, it -> it.pos = i }
            lane.labelRank = labelRank
            lanes.add(lane)
            a.lane = lane
        }

        assignCross(layers, items, segs, lanes, groups, depth, height, opt)

        // --- Attachment decisions (side entries for back edges, corner exits for diamonds)
        fun sideUse(v: Int, signDir: Int, key: String): List<String> {
            val k = "$v:$signDir"
            val list = taken.getOrPut(k) { mutableListOf() }
            if (key !in list) list.add(key)
            return list
        }
        fun clearBetween(it: LayerItem, x: Double, signDir: Int): Boolean =
            layers[it.r].all { o ->
                o === it || o.kind != 'n' || (
                    if (signDir > 0) {
                        o.x < it.x || o.x - nodes[o.v].cs / 2.0 > x + 4.0
                    } else {
                        o.x > it.x || o.x + nodes[o.v].cs / 2.0 < x - 4.0
                    }
                    )
            }
        for (a in backs) {
            val lane = a.lane!!
            val x = lane.items.first().x
            a.sideU = clearBetween(nodeItem[a.u]!!, x, lane.sign)
            a.sideV = clearBetween(nodeItem[a.v]!!, x, lane.sign)
            if (a.sideU) sideUse(a.u, lane.sign, "in")
            if (a.sideV) sideUse(a.v, lane.sign, "out")
            a.topX = x
            a.bottomX = lane.items.last().x
        }
        for (a in forward) {
            val n = nodes[a.u]
            if (n.input.sized.node.shape != "diamond" || outArcs[a.u].size < 2) continue
            val x = a.chain[1].x
            val it = nodeItem[a.u]!!
            val signDir = sign(x - it.x).toInt()
            if (signDir == 0 || abs(x - it.x) < n.cs / 2.0 + 8.0 || taken.containsKey("${a.u}:$signDir")) continue
            val clear = layers[it.r].all { o ->
                o === it || (o.x - it.x) * signDir < 0.0 || (
                    if (signDir > 0) {
                        o.x - (if (o.kind == 'n') nodes[o.v].cs / 2.0 else 4.0) > x + 5.0
                    } else {
                        o.x + (if (o.kind == 'n') nodes[o.v].cs / 2.0 else 4.0) < x - 5.0
                    }
                    )
            }
            if (!clear) continue
            a.corner = signDir
            sideUse(a.u, signDir, "out")
        }

        // --- Style-grouped ports on main-axis sides
        val ports = LinkedHashMap<PortSideKey, LinkedHashMap<String, PortSpec>>()
        fun attach(v: Int, which: String, styleKey: String, otherX: Double, straight: Boolean): PortSpec {
            val sideMap = ports.getOrPut(PortSideKey(v, which)) { LinkedHashMap() }
            val spec = sideMap.getOrPut(styleKey) { PortSpec() }
            spec.xs.add(otherX)
            spec.straight = spec.straight || straight
            return spec
        }
        val pairCount = HashMap<Long, Int>()
        for (a in forward) {
            val pk = (a.u.toLong() shl 20) or a.v.toLong()
            pairCount[pk] = (pairCount[pk] ?: 0) + 1
        }
        for (a in forward) {
            val first = a.chain[0]
            val second = a.chain[1]
            val last = a.chain[a.chain.lastIndex]
            val prev = a.chain[a.chain.lastIndex - 1]
            val own = if (a.labelAt == "own") "#${a.e.i}" else ""
            val isParallel = (pairCount[(a.u.toLong() shl 20) or a.v.toLong()] ?: 0) > 1
            val parallel = if (isParallel) "#p${a.e.i}" else ""
            val s = a.e.style
            val twoWay = s.arrow == "both" || s.arrow == "back"
            if (a.corner == 0) {
                a.portU = attach(
                    a.u,
                    "end",
                    s.key + parallel + (if (twoWay) "#${a.e.i}" else ""),
                    second.x,
                    abs(second.x - first.x) < 1.0 && !isParallel,
                )
            }
            a.portV = attach(
                a.v,
                "start",
                s.key + parallel + own,
                prev.x,
                abs(prev.x - last.x) < 1.0 && !isParallel,
            )
        }
        for (a in backs) {
            if (!a.sideU) a.portU = attach(a.u, "end", "back" + a.e.style.key, a.topX, false)
            if (!a.sideV) a.portV = attach(a.v, "start", "back" + a.e.style.key, a.bottomX, false)
        }
        for ((k, m) in ports) {
            val n = nodes[k.v]
            val list = m.values.sortedBy { it.xs.average() }
            val shape = n.input.sized.node.shape
            val usable = n.cs * when (shape) {
                "diamond" -> 0.4
                "circle", "pill" -> 0.5
                else -> 0.7
            }
            val step = min(20.0, usable / max(1, list.size - 1).toDouble())
            val pivot = list.indexOfFirst { it.straight }
            val canPivot = pivot >= 0 && max(pivot, list.size - 1 - pivot) * step <= usable / 2.0 + 0.01
            val center = if (canPivot) pivot.toDouble() else (list.size - 1) / 2.0
            list.forEachIndexed { i, p ->
                p.off = max(-usable / 2.0, min(usable / 2.0, (i - center) * step))
            }
        }
        // Absorb tiny jogs (< 7px) into port positions while staying inside node rims.
        fun maxPortOff(v: Int): Double {
            val shape = nodes[v].input.sized.node.shape
            return nodes[v].cs * when (shape) {
                "diamond" -> 0.2
                "circle", "pill" -> 0.25
                else -> 0.35
            }
        }
        for (a in forward) {
            val pu = a.portU ?: continue
            val pv = a.portV ?: continue
            if (pu.xs.size > 1 || pv.xs.size > 1 || a.chain.size != 2) continue
            val dx = a.chain[0].x + pu.off - a.chain[1].x - pv.off
            if (dx != 0.0 && abs(dx) < 7.0) {
                if (pu.straight && abs(pv.off + dx) <= maxPortOff(a.v)) pv.off += dx
                else if (abs(pu.off - dx) <= maxPortOff(a.u)) pu.off -= dx
            }
        }

        // --- Horizontal runs & orthogonal bus/track assignment in each gap
        val gapSegs = List(layerCount + 1) { mutableListOf<GapRun>() }
        for (a in forward) {
            val c = a.chain
            for (i in 1 until c.size) {
                val x1 = if (i == 1) (if (a.corner != 0) c[1].x else c[0].x + a.portU!!.off) else c[i - 1].x
                val x2 = if (i == c.size - 1) c[i].x + a.portV!!.off else c[i].x
                val run = GapRun(x1 = x1, x2 = x2, gap = c[i - 1].r + 1, arc = a, first = i == 1, last = i == c.size - 1)
                a.runs.add(run)
                gapSegs[run.gap].add(run)
            }
        }
        for (a in backs) {
            fun push(x1: Double, x2: Double, gap: Int, which: String): GapRun {
                val run = GapRun(x1 = x1, x2 = x2, gap = gap, arc = a, which = which)
                a.runs.add(run)
                gapSegs[gap].add(run)
                return run
            }
            if (!a.sideU) a.runU = push(nodeItem[a.u]!!.x + a.portU!!.off, a.topX, rank[a.u] + 1, "u")
            if (!a.sideV) a.runV = push(a.bottomX, nodeItem[a.v]!!.x + a.portV!!.off, rank[a.v], "v")
        }

        val layerMs = DoubleArray(layerCount) { r ->
            var best = 0.0
            for (it in layers[r]) {
                if (it.kind == 'n' && nodes[it.v].ms > best) best = nodes[it.v].ms
            }
            best
        }
        if (horizontal) {
            for (g in groups) {
                if (g.r0 == g.r1) {
                    val need = g.labelW + 24.0 - (opt.groupPad.mainStart + opt.groupPad.mainEnd - 8.0)
                    if (need > layerMs[g.r0]) layerMs[g.r0] = need
                }
            }
        }

        val layerY = DoubleArray(layerCount)
        val gapInfo = ArrayList<GapInfo>(layerCount + 1)
        var y = 0.0
        for (g in 0..layerCount) {
            val runs = gapSegs[g]
            val buses = mutableListOf<Bus>()
            fun srcKey(r: GapRun) = if (r.first && r.arc.portU != null) "s${r.arc.u}:${r.arc.portU!!.off}" else "x${r.arc.e.i}"
            fun dstKey(r: GapRun) = if (r.last && r.arc.portV != null) "t${r.arc.v}:${r.arc.portV!!.off}" else "x${r.arc.e.i}"
            val srcCount = HashMap<String, Int>()
            val dstCount = HashMap<String, Int>()
            for (r in runs) {
                val sk = srcKey(r)
                srcCount[sk] = (srcCount[sk] ?: 0) + 1
                val dk = dstKey(r)
                dstCount[dk] = (dstCount[dk] ?: 0) + 1
            }
            val byKey = LinkedHashMap<String, Bus>()
            for (r in runs) {
                if (abs(r.x1 - r.x2) < 0.5) continue
                val sk = srcKey(r)
                val dk = dstKey(r)
                val key = when {
                    (srcCount[sk] ?: 0) > 1 -> sk
                    (dstCount[dk] ?: 0) > 1 -> dk
                    else -> "o${r.arc.e.i}${r.which}"
                }
                val b = byKey.getOrPut(key) { Bus().also { buses.add(it) } }
                b.tops.add(r.x1)
                b.bottoms.add(r.x2)
                b.lo = min(b.lo, min(r.x1, r.x2))
                b.hi = max(b.hi, max(r.x1, r.x2))
                r.bus = b
            }
            val tracks = assignTracks(buses)
            fun zone(atSource: Boolean): Double {
                var best = 0.0
                for (r in runs) {
                    val lab = r.arc.e.label
                    if (!r.arc.back && r.first && lab != null && (r.arc.labelAt == "source") == atSource) {
                        best = max(best, mainSize(lab) + 6.0)
                    }
                }
                return best
            }
            val zs = zone(true)
            val zt = zone(false)
            var backLabel = 0.0
            for (a in backs) {
                val lab = a.e.label
                if (lab != null && a.lane!!.labelRank + 1 == g) {
                    backLabel = max(backLabel, mainSize(lab) + 8.0)
                }
            }
            val opens = if (groups.any { it.r0 == g }) opt.groupPad.mainStart else 0.0
            val closes = if (groups.any { it.r1 + 1 == g }) opt.groupPad.mainEnd else 0.0
            val inner = g > 0 && g < layerCount
            val size = if (inner || tracks > 0) {
                max(opt.gapMain, max(9.0 + zs + max(0, tracks - 1) * opt.track + 14.0 + zt, backLabel + 4.0)) + opens + closes
            } else {
                opens + closes + (if (tracks > 0) 10.0 else 0.0)
            }
            val slack = size - opens - closes - (9.0 + zs + max(0, tracks - 1) * opt.track + 14.0 + zt)
            val t0 = y + closes + 9.0 + zs + max(0.0, slack) / 2.0
            gapInfo.add(GapInfo(y0 = y, y1 = y + size, t0 = t0, zs = zs, closes = closes, opens = opens))
            for (b in buses) b.y = t0 + b.track * opt.track
            val trackEnd = t0 + max(0, tracks - 1) * opt.track
            for (r in runs) r.trackEnd = trackEnd
            y += size
            if (g < layerCount) {
                layerY[g] = y + layerMs[g] / 2.0
                y += layerMs[g]
            }
        }
        for (n in nodes) {
            n.c = nodeItem[n.v]!!.x
            n.m = layerY[rank[n.v]]
        }

        // --- Polylines in (cross, main) coordinates
        val routed = mutableListOf<RoutedEdge>()
        for (a in forward) {
            val n = nodes[a.u]
            val t = nodes[a.v]
            val pts = mutableListOf<Pair<Double, Double>>()
            if (a.corner != 0) {
                pts.add(Pair(n.c + a.corner * outlineCross(n, a.corner, 0.0), n.m))
                pts.add(Pair(a.chain[1].x, n.m))
            } else {
                pts.add(Pair(n.c + a.portU!!.off, n.m + outlineMain(n, "end", a.portU!!.off)))
            }
            for (r in a.runs) {
                val bus = r.bus
                if (bus != null) {
                    pts.add(Pair(r.x1, bus.y))
                    pts.add(Pair(r.x2, bus.y))
                }
            }
            val lastX = a.runs.last().x2
            pts.add(Pair(lastX, t.m - outlineMain(t, "start", a.portV!!.off)))
            var label: RoutedLabel? = null
            a.e.label?.let { lab ->
                val r = a.runs.first()
                val info = gapInfo[r.gap]
                label = if (a.labelAt == "source") {
                    RoutedLabel(lab, r.x1, info.y0 + info.closes + 6.0 + mainSize(lab) / 2.0)
                } else {
                    val from = if (r.bus != null || gapSegs[r.gap].any { it.bus != null }) r.trackEnd else info.y0 + info.closes
                    val to = info.y1 - info.opens - (if (r.last) 7.0 else 0.0)
                    RoutedLabel(lab, r.x2, (from + to) / 2.0)
                }
            }
            routed.add(RoutedEdge(a.e, pts, label))
        }

        fun sideOffset(v: Int, signDir: Int, key: String): Double {
            val l = taken["$v:$signDir"] ?: return 0.0
            return if (l.size > 1 && nodes[v].input.sized.node.shape != "diamond") {
                (l.indexOf(key) - (l.size - 1) / 2.0) * 12.0
            } else {
                0.0
            }
        }
        for (a in backs) {
            val n = nodes[a.u]
            val t = nodes[a.v]
            val lane = a.lane!!
            val s = lane.sign
            val pts = mutableListOf<Pair<Double, Double>>()
            if (a.sideU) {
                val o = sideOffset(a.u, s, "in")
                pts.add(Pair(n.c + s * outlineCross(n, s, o), n.m + o))
                pts.add(Pair(a.topX, n.m + o))
            } else {
                val ru = a.runU!!
                val by = ru.bus?.y ?: gapInfo[ru.gap].t0
                pts.add(Pair(ru.x1, n.m + outlineMain(n, "end", a.portU!!.off)))
                pts.add(Pair(ru.x1, by))
                pts.add(Pair(a.topX, by))
            }
            val li = lane.items
            for (i in 1 until li.size) {
                if (li[i].x != li[i - 1].x) {
                    val my = gapInfo[li[i].r].t0
                    pts.add(Pair(li[i - 1].x, my))
                    pts.add(Pair(li[i].x, my))
                }
            }
            if (a.sideV) {
                val o = sideOffset(a.v, s, "out")
                pts.add(Pair(a.bottomX, t.m + o))
                pts.add(Pair(t.c + s * outlineCross(t, s, o), t.m + o))
            } else {
                val rv = a.runV!!
                val by = rv.bus?.y ?: gapInfo[rv.gap].t0
                pts.add(Pair(a.bottomX, by))
                pts.add(Pair(rv.x2, by))
                pts.add(Pair(rv.x2, t.m - outlineMain(t, "start", a.portV!!.off)))
            }
            var label: RoutedLabel? = null
            a.e.label?.let { lab ->
                val info = gapInfo[lane.labelRank + 1]
                val idx = min(li.size - 1, max(0, lane.labelRank - rank[a.u]))
                label = RoutedLabel(lab, li[idx].x, (info.y0 + info.y1) / 2.0)
            }
            routed.add(RoutedEdge(a.e, pts.reversed(), label))
        }
        for (e in loops) {
            val n = nodes[e.u]
            val x0 = n.c + outlineCross(n, 1, -7.0)
            val x1 = n.c + n.cs / 2.0 + 16.0
            val pts = listOf(
                Pair(x0, n.m - 7.0),
                Pair(x1, n.m - 7.0),
                Pair(x1, n.m + 7.0),
                Pair(n.c + outlineCross(n, 1, 7.0), n.m + 7.0),
            )
            val label = e.label?.let { RoutedLabel(it, x1 + crossSize(it) / 2.0 + 5.0, n.m) }
            routed.add(RoutedEdge(e, pts, label))
        }

        // --- Map to screen coordinates and separate labels
        val total = y
        fun mapPt(c: Double, m: Double): VizPoint = if (horizontal) {
            VizPoint(x = (if (reversed) total - m else m).toFloat(), y = c.toFloat())
        } else {
            VizPoint(x = c.toFloat(), y = (if (reversed) total - m else m).toFloat())
        }
        val awkward = backs.sumOf { (if (it.sideU) 0 else 1) + (if (it.sideV) 0 else 1) } +
            forward.count {
                nodes[it.u].input.sized.node.shape == "diamond" &&
                    it.corner == 0 &&
                    abs(it.chain[1].x - it.chain[0].x) > 1.0
            }
        val outNodes = nodes.map { n ->
            val pt = mapPt(n.c, n.m)
            n.input.sized.toPlaced(pt.x, pt.y)
        }
        val outEdges = routed.map { r ->
            val pts = dedupe(r.pts.map { (c, m) -> mapPt(c, m) })
            val lab = r.label?.let {
                val p = mapPt(it.c, it.m)
                VizPlacedLabel(p.x, p.y, it.lab)
            }
            VizPlacedEdge(i = r.e.i, points = pts, label = lab)
        }.toMutableList()
        separateLabels(outEdges, outNodes)

        val outGroups = groups.map { g ->
            val m0 = layerY[g.r0] - layerMs[g.r0] / 2.0 - opt.groupPad.mainStart + 4.0
            val m1 = layerY[g.r1] + layerMs[g.r1] / 2.0 + opt.groupPad.mainEnd - 4.0
            val a = mapPt(g.x0, m0)
            val b = mapPt(g.x1, m1)
            VizPlacedGroup(
                id = g.id,
                label = g.label,
                tone = g.tone,
                x = min(a.x, b.x),
                y = min(a.y, b.y),
                w = abs(a.x - b.x),
                h = abs(a.y - b.y),
            )
        }
        val norm = normalizeOrigin(outNodes, outEdges, outGroups)
        return LayeredResult(
            nodes = norm.nodes,
            edges = norm.edges,
            groups = norm.groups,
            w = norm.w,
            h = norm.h,
            crossings = crossCount,
            awkward = awkward,
            layerSizes = layerSizes,
        )
    }

    private data class RectBox(val l: Float, val t: Float, val r: Float, val b: Float)

    /** Slides any colliding edge label along its own polyline to the nearest conflict-free spot. */
    private fun separateLabels(edges: MutableList<VizPlacedEdge>, nodes: List<VizPlacedNode>) {
        fun rect(x: Float, y: Float, t: VizTextBlock, pad: Float): RectBox = RectBox(
            l = x - t.w / 2f - pad,
            t = y - t.h / 2f - (if (pad > 0f) 1f else 0f),
            r = x + t.w / 2f + pad,
            b = y + t.h / 2f + (if (pad > 0f) 1f else 0f),
        )
        fun hits(a: RectBox, b: RectBox): Boolean = a.l < b.r && b.l < a.r && a.t < b.b && b.t < a.b
        fun segHits(p: VizPoint, q: VizPoint, r: RectBox): Boolean =
            min(p.x, q.x) < r.r && max(p.x, q.x) > r.l && min(p.y, q.y) < r.b && max(p.y, q.y) > r.t

        val solid = nodes.map { n ->
            RectBox(n.x - n.w / 2f - 2.5f, n.y - n.h / 2f - 2.5f, n.x + n.w / 2f + 2.5f, n.y + n.h / 2f + 2.5f)
        }
        val placed = mutableListOf<RectBox>()
        for (ei in edges.indices) {
            val e = edges[ei]
            val initialLabel = e.label ?: continue
            val t = initialLabel.text
            val otherSegs = mutableListOf<Pair<VizPoint, VizPoint>>()
            for (oi in edges.indices) {
                if (oi == ei) continue
                val pts = edges[oi].points
                for (i in 1 until pts.size) otherSegs.add(Pair(pts[i - 1], pts[i]))
            }
            fun conflicts(x: Float, y: Float): Int {
                val r = rect(x, y, t, 1.5f)
                var c = 0
                for (o in placed) if (hits(r, o)) c += 3
                for (o in solid) if (hits(r, o)) c += 4
                for ((p, q) in otherSegs) if (segHits(p, q, r)) c += 2
                return c
            }
            var curX = initialLabel.x
            var curY = initialLabel.y
            var best = conflicts(curX, curY)
            if (best > 0) {
                val homeX = curX
                val homeY = curY
                val spots = mutableListOf<VizPoint>()
                for (i in 1 until e.points.size) {
                    val a = e.points[i - 1]
                    val b = e.points[i]
                    val steps = max(1, (hypot(b.x - a.x, b.y - a.y) / 5f).toInt())
                    val vertical = abs(a.x - b.x) < 0.5f
                    val off = if (vertical) t.w / 2f + 6f else t.h / 2f + 5f
                    for (k in 0..steps) {
                        val frac = k.toFloat() / steps.toFloat()
                        val sx = a.x + (b.x - a.x) * frac
                        val sy = a.y + (b.y - a.y) * frac
                        spots.add(VizPoint(sx, sy))
                        if (vertical) {
                            spots.add(VizPoint(sx + off, sy))
                            spots.add(VizPoint(sx - off, sy))
                        } else {
                            spots.add(VizPoint(sx, sy + off))
                            spots.add(VizPoint(sx, sy - off))
                        }
                    }
                }
                spots.sortBy { hypot(it.x - homeX, it.y - homeY) }
                for (sp in spots) {
                    val c = conflicts(sp.x, sp.y)
                    if (c < best) {
                        best = c
                        curX = sp.x
                        curY = sp.y
                        if (c == 0) break
                    }
                }
                edges[ei] = e.copy(label = initialLabel.copy(x = curX, y = curY))
            }
            placed.add(rect(curX, curY, t, 1f))
        }
    }

    // ===================== Component Splitting & Multi-tier Auto Layout =====================

    private fun splitComponents(nodes: List<LayeredInputNode>, edges: List<LayeredInputEdge>): List<List<Int>> {
        val rep = IntArray(nodes.size) { it }
        fun find(start: Int): Int {
            var i = start
            while (rep[i] != i) {
                rep[i] = rep[rep[i]]
                i = rep[i]
            }
            return i
        }
        for (e in edges) rep[find(e.u)] = find(e.v)
        val firstOf = HashMap<Int, Int>()
        nodes.forEachIndexed { i, n ->
            if (n.g < 0) return@forEachIndexed
            val first = firstOf[n.g]
            if (first != null) rep[find(i)] = find(first) else firstOf[n.g] = i
        }
        val comps = LinkedHashMap<Int, MutableList<Int>>()
        for (i in nodes.indices) {
            comps.getOrPut(find(i)) { mutableListOf() }.add(i)
        }
        return comps.values.toList()
    }

    private data class PackedLayout(
        val nodes: List<VizPlacedNode>,
        val edges: List<VizPlacedEdge>,
        val groups: List<VizPlacedGroup>,
        val w: Float,
        val h: Float,
        val crossings: Int,
        val direction: String,
    )

    private fun layoutOnce(
        model: VizGraphModel,
        direction: String,
        compact: Boolean,
        wrap: Float,
        fontScale: Float,
        availW: Float,
        measurer: VizTextMeasurer,
    ): PackedLayout {
        val s = fontScale
        val horizontal = direction == "right" || direction == "left"
        val groupIndex = model.groups.withIndex().associate { (i, g) -> g.id to i }
        val nodeIndex = model.nodes.withIndex().associate { (i, n) -> n.id to i }
        val nodes = model.nodes.map { n ->
            val sized = sizeNode(n, wrap, s, measurer)
            LayeredInputNode(sized = sized, g = groupIndex[n.group] ?: -1)
        }
        val labelWrap = (if (horizontal) 84f else min(96f, wrap)) * s
        val edges = model.edges.map { e ->
            LayeredInputEdge(
                i = e.i,
                u = nodeIndex[e.from]!!,
                v = nodeIndex[e.to]!!,
                label = if (e.label.isNotEmpty()) wrapText(e.label, labelWrap, VIZ_FONT_EDGE * s, 500, 3, measurer) else null,
                style = LayeredEdgeStyle(
                    arrow = e.arrow,
                    key = "${e.line}|${vizWord(e.tone)}|${if (e.arrow == "none") "n" else "a"}",
                ),
            )
        }
        val header = 20.0 * s
        val pad = when (direction) {
            "down" -> GroupPad(crossStart = 10.0, crossEnd = 10.0, mainStart = header + 10.0, mainEnd = 14.0)
            "up" -> GroupPad(crossStart = 10.0, crossEnd = 10.0, mainStart = 14.0, mainEnd = header + 10.0)
            else -> GroupPad(crossStart = header + 4.0, crossEnd = 10.0, mainStart = 14.0, mainEnd = 14.0)
        }
        val opt = LayeredOpt(
            direction = direction,
            gapNode = if (compact) 12.0 else 20.0,
            gapLane = if (compact) 9.0 else 12.0,
            gapMain = if (compact) 26.0 else 34.0,
            track = if (compact) 9.0 else 11.0,
            groupPad = pad,
        )
        val parts = splitComponents(nodes, edges).map { idx ->
            val local = HashMap<Int, Int>(idx.size * 2)
            idx.forEachIndexed { i, v -> local[v] = i }
            val usedGroups = idx.mapNotNull { v -> nodes[v].g.takeIf { it >= 0 } }.distinct()
            val groupRemap = usedGroups.withIndex().associate { (i, g) -> g to i }
            val part = LayeredInput(
                nodes = idx.map { v -> LayeredInputNode(nodes[v].sized, groupRemap[nodes[v].g] ?: -1) },
                edges = edges.filter { it.u in local }.map { e ->
                    e.copy(u = local[e.u]!!, v = local[e.v]!!)
                },
                groups = usedGroups.map { g ->
                    val meta = model.groups[g]
                    LayeredInputGroup(
                        id = meta.id,
                        label = meta.label,
                        tone = meta.tone,
                        labelW = measurer(meta.label, 11f * s, true).toDouble(),
                    )
                },
            )
            var best = layoutLayered(part, opt)
            fun rate(r: LayeredResult): Double =
                r.crossings * 30.0 + r.awkward * 14.0 + max(0f, r.w - availW) * 0.5 + r.w * 0.04 + r.h * 0.1
            if (best.awkward > 0 && idx.size <= 40) {
                var bestRate = rate(best)
                best.layerSizes.forEachIndexed { r, size ->
                    for (i in 0 until size - 1) {
                        val alt = layoutLayered(part, opt.copy(swap = Pair(r, i)))
                        val altRate = rate(alt)
                        if (altRate < bestRate - 1.0) {
                            best = alt
                            bestRate = altRate
                        }
                    }
                }
            }
            best
        }

        // Pack disconnected components into rows.
        val outNodes = mutableListOf<VizPlacedNode>()
        val outEdges = mutableListOf<VizPlacedEdge>()
        val outGroups = mutableListOf<VizPlacedGroup>()
        var w = 0f
        var h = 0f
        var totalCrossings = 0
        var x = 0f
        var rowY = 0f
        var rowH = 0f
        for (p in parts) {
            if (x > 0f && x + p.w > availW) {
                x = 0f
                rowY += rowH + 18f
                rowH = 0f
            }
            for (n in p.nodes) outNodes.add(n.copy(x = n.x + x, y = n.y + rowY))
            for (g in p.groups) outGroups.add(g.copy(x = g.x + x, y = g.y + rowY))
            for (e in p.edges) {
                outEdges.add(
                    e.copy(
                        points = e.points.map { VizPoint(it.x + x, it.y + rowY) },
                        label = e.label?.let { it.copy(x = it.x + x, y = it.y + rowY) },
                    ),
                )
            }
            totalCrossings += p.crossings
            w = max(w, x + p.w)
            rowH = max(rowH, p.h)
            h = max(h, rowY + rowH)
            x += p.w + 22f
        }
        return PackedLayout(
            nodes = outNodes,
            edges = outEdges,
            groups = outGroups,
            w = w,
            h = h,
            crossings = totalCrossings,
            direction = direction,
        )
    }

    private data class FlowTier(val compact: Boolean, val wrap: Float, val extra: Float)

    private val TIERS = listOf(
        FlowTier(compact = false, wrap = 150f, extra = 0f),
        FlowTier(compact = false, wrap = 110f, extra = 4f),
        FlowTier(compact = true, wrap = 110f, extra = 12f),
        FlowTier(compact = true, wrap = 78f, extra = 26f),
        FlowTier(compact = true, wrap = 58f, extra = 48f),
    )

    fun layout(
        model: VizGraphModel,
        availW: Float,
        fontScale: Float = 1f,
        measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
    ): VizLayout {
        val highlight = computeVizHighlight(model)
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
                mode = "flow",
                crossings = 0,
                model = model,
                highlight = highlight,
            )
        }
        val directions = if (model.direction == "auto") listOf("down", "right") else listOf(model.direction)
        var bestRes: PackedLayout? = null
        var bestCost = Float.POSITIVE_INFINITY
        var bestScale = 1f
        for (direction in directions) {
            val dirBias = if (direction == "right") 24f else 0f
            for (tier in TIERS) {
                val res = layoutOnce(model, direction, tier.compact, tier.wrap * fontScale, fontScale, availW, measurer)
                val sc = scoreLayout(res.nodes, res.w, res.h, res.crossings, availW, tier.extra + dirBias)
                if (bestRes == null || sc.cost < bestCost - 0.01f) {
                    bestRes = res
                    bestCost = sc.cost
                    bestScale = sc.scale
                }
                if (sc.scale >= 1f && !tier.compact) break
            }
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
            mode = "flow",
            crossings = win.crossings,
            model = model,
            highlight = highlight,
        )
    }
}

internal fun layoutFlow(
    model: VizGraphModel,
    availW: Float,
    fontScale: Float = 1f,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizLayout = RikkaVizLayered.layout(model, availW, fontScale, measurer)

internal fun layoutFlow(
    props: Map<String, Any?>,
    availW: Float,
    fontScale: Float = 1f,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizLayout = RikkaVizLayered.layout(normalizeGraph(props, isTree = false), availW, fontScale, measurer)
