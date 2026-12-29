package me.rerere.rikkahub.ui.components.rikkaui

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

internal val VIZ_SEQUENCE_BLOCKS = listOf("alt", "opt", "loop", "par", "critical", "break", "group")
internal val VIZ_SEQUENCE_BLOCK_ALIAS = mapOf(
    "else" to "alt",
    "if" to "alt",
    "parallel" to "par",
    "optional" to "opt",
)
internal val VIZ_SEQUENCE_HEADS = listOf("filled", "open", "cross")

internal sealed interface VizSeqItem {
    data class Message(
        val a: Int,
        val b: Int,
        val index: Int,
        val label: String,
        val kind: String,
        val head: String,
        val lineGiven: Boolean,
        val line: String,
        val arrow: String,
        val tone: String?,
    ) : VizSeqItem

    data class Note(
        val text: String,
        val a: Int,
        val b: Int,
        val tone: String?,
    ) : VizSeqItem

    data class Divider(
        val text: String,
    ) : VizSeqItem

    data class Block(
        val kind: String,
        val title: String,
        val parts: List<VizSeqBlockBranch>,
        val tone: String?,
    ) : VizSeqItem
}

internal data class VizSeqBlockBranch(
    val label: String,
    val items: List<VizSeqItem>,
)

internal data class VizSeqModel(
    val actors: List<VizNode>,
    val items: List<VizSeqItem>,
    val messages: List<VizSeqItem.Message>,
    val activations: Boolean = true,
)

internal data class VizSeqActor(
    val id: String,
    val label: String,
    val sub: String,
    val shape: String,
    val tone: String?,
    val variant: String,
    val icon: String,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val title: VizTextBlock,
    val subText: VizTextBlock?,
    val iconW: Float,
    val textH: Float,
)

internal data class VizSeqPlacedMessage(
    val index: Int,
    val a: Int,
    val b: Int,
    val label: String,
    val kind: String,
    val line: String,
    val arrow: String,
    val head: String,
    val tone: String?,
    val isReturn: Boolean,
    val x0: Float,
    val x1: Float,
    val y0: Float,
    val y: Float,
    val labelX: Float,
    val labelY: Float,
    val loopSign: Int,
    val top: Float,
    val bottom: Float,
    val box: VizTextBlock,
)

internal data class VizSeqBar(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val lane: Int,
    val level: Int,
    val startIndex: Int,
    val endIndex: Int,
)

internal data class VizSeqBlockPart(
    val x: Float,
    val y: Float,
    val box: VizTextBlock,
    val firstStep: Int,
)

internal data class VizSeqBlock(
    val kind: String,
    val tone: String?,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val tagW: Float,
    val parts: List<VizSeqBlockPart>,
    val firstStep: Int,
)

internal data class VizSeqNote(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val box: VizTextBlock,
    val tone: String?,
    val afterStep: Int,
)

internal data class VizSeqDivider(
    val y: Float,
    val box: VizTextBlock,
    val firstStep: Int,
)

internal data class VizSeqLayout(
    val actors: List<VizSeqActor>,
    val xs: List<Float>,
    val messages: List<VizSeqPlacedMessage>,
    val bars: List<VizSeqBar>,
    val blocks: List<VizSeqBlock>,
    val notes: List<VizSeqNote>,
    val dividers: List<VizSeqDivider>,
    val headH: Float,
    val bodyEnd: Float,
    val footer: Boolean,
    val w: Float,
    val h: Float,
    val scale: Float,
)

/**
 * Pure JVM Kotlin sequence diagram normalizer, activation/return inferencer, and layout engine
 * (faithful port of `viz-sequence.js`).
 */
internal object RikkaVizSequence {

    private val WRAP_CAPS = listOf(170f, 130f, 104f, 84f, 68f, 54f)

    private class WorkingMsg(
        val raw: VizSeqItem.Message,
        var line: String = raw.line,
        var head: String = raw.head,
        var isReturn: Boolean = false,
        var box: VizTextBlock = VizTextBlock(emptyList(), 0f, 0f, 12f),
        var x0: Float = 0f,
        var x1: Float = 0f,
        var y0: Float = 0f,
        var y: Float = 0f,
        var labelX: Float = 0f,
        var labelY: Float = 0f,
        var loopSign: Int = 1,
        var top: Float = 0f,
        var bottom: Float = 0f,
    )

    private class WorkingActivation(
        val lane: Int,
        val caller: Int,
        val start: WorkingMsg,
        var end: WorkingMsg? = null,
        var touch: WorkingMsg = start,
        val level: Int,
    )

    private data class ResolvedActivation(
        val lane: Int,
        val start: WorkingMsg,
        val end: WorkingMsg,
        val level: Int,
    )

    private data class LanePlan(
        val actors: List<VizSizedNode>,
        val gaps: FloatArray,
        val left: Float,
        val right: Float,
        val w: Float,
        val cap: Float,
    )

    fun normalize(props: Map<String, Any?>): VizSeqModel {
        val actors = normalizeNodes(props["participants"]).take(VIZ_MAX_PARTICIPANTS)
        val lane = actors.withIndex().associate { (i, a) -> a.id to i }
        val messages = mutableListOf<VizSeqItem.Message>()
        var budget = VIZ_MAX_EDGES

        fun read(list: Any?, depth: Int): List<VizSeqItem> {
            val rows = (list as? List<*>).orEmpty()
            val out = mutableListOf<VizSeqItem>()
            for (entry in rows) {
                val row = entry as? Map<*, *> ?: continue
                if (budget <= 0) break
                when {
                    row["note"] != null -> {
                        val overRaw = row["over"]
                        val overVals = (if (overRaw is List<*>) overRaw else listOf(overRaw))
                            .mapNotNull { lane[vizText(it)] }
                        budget--
                        val a = overVals.minOrNull() ?: 0
                        val b = overVals.maxOrNull() ?: max(0, actors.size - 1)
                        out.add(
                            VizSeqItem.Note(
                                text = vizText(row["note"]),
                                a = a,
                                b = b,
                                tone = vizTone(row),
                            ),
                        )
                    }
                    row["divider"] != null -> {
                        budget--
                        out.add(VizSeqItem.Divider(text = vizText(row["divider"], 80)))
                    }
                    row["block"] != null -> {
                        if (depth >= 4) continue
                        val branchesRaw = row["branches"]
                        val branchMaps = (
                            if (branchesRaw is List<*>) branchesRaw.take(6) else listOf(row)
                            ).filterIsInstance<Map<*, *>>()
                        val kind = vizPick(row["block"], VIZ_SEQUENCE_BLOCKS, VIZ_SEQUENCE_BLOCK_ALIAS, "group")
                        val parts = branchMaps.map { b ->
                            VizSeqBlockBranch(
                                label = vizText(b["label"], 80),
                                items = read(b["messages"], depth + 1),
                            )
                        }.filter { it.items.isNotEmpty() }
                        if (parts.isNotEmpty()) {
                            out.add(
                                VizSeqItem.Block(
                                    kind = kind,
                                    title = if (branchesRaw != null) vizText(row["label"], 80) else "",
                                    parts = parts,
                                    tone = vizTone(row),
                                ),
                            )
                        }
                    }
                    else -> {
                        val a = lane[vizText(row["from"])] ?: continue
                        val b = lane[vizText(row["to"])] ?: continue
                        budget--
                        val style = parseVizEdgeStyle(row, "forward")
                        val m = VizSeqItem.Message(
                            a = a,
                            b = b,
                            index = messages.size,
                            label = vizText(row["label"] ?: row["text"], 160),
                            kind = vizWord(row["kind"]),
                            head = vizPick(row["head"], VIZ_SEQUENCE_HEADS, null, ""),
                            lineGiven = row["line"] != null || row["style"] != null,
                            line = style.line,
                            arrow = style.arrow,
                            tone = style.tone,
                        )
                        messages.add(m)
                        out.add(m)
                    }
                }
            }
            return out
        }

        val items = read(props["messages"], 0)
        return VizSeqModel(
            actors = actors,
            items = items,
            messages = messages,
            activations = props["activations"] != false,
        )
    }

    /** Infers return lines (dashed unless explicit), async/lost heads, and nested activation bars. */
    private fun inferActivations(
        items: List<VizSeqItem>,
        workingMsgs: List<WorkingMsg>,
    ): List<ResolvedActivation> {
        val bars = mutableListOf<WorkingActivation>()
        fun run(list: List<VizSeqItem>, stack: MutableList<WorkingActivation>) {
            for (it in list) {
                when (it) {
                    is VizSeqItem.Block -> {
                        val before = stack.toList()
                        val ends = it.parts.map { p ->
                            val local = before.toMutableList()
                            run(p.items, local)
                            local
                        }
                        val kept = if (it.kind == "opt" || it.kind == "break" || it.kind == "loop") {
                            before
                        } else {
                            ends[0].filter { act -> ends.all { branchStack -> act in branchStack } }
                        }
                        stack.clear()
                        stack.addAll(kept)
                    }
                    is VizSeqItem.Message -> {
                        val m = workingMsgs[it.index]
                        if (it.a == it.b) {
                            for (act in stack) if (act.lane == it.a) act.touch = m
                            continue
                        }
                        for (act in stack) if (act.lane == it.a || act.lane == it.b) act.touch = m
                        val canReturn = it.kind == "return" || (
                            it.kind.isEmpty() && it.arrow == "forward" && (!it.lineGiven || m.line == "dashed")
                            )
                        var open = -1
                        if (canReturn) {
                            for (i in stack.lastIndex downTo 0) {
                                if (stack[i].lane == it.a && stack[i].caller == it.b) {
                                    open = i
                                    break
                                }
                            }
                        }
                        when {
                            open >= 0 || it.kind == "return" -> {
                                if (!it.lineGiven) m.line = "dashed"
                                m.isReturn = true
                                if (open >= 0) {
                                    val act = stack.removeAt(open)
                                    act.end = m
                                }
                            }
                            it.kind == "async" || it.kind == "lost" -> {
                                if (m.head.isEmpty()) m.head = if (it.kind == "lost") "cross" else "open"
                            }
                            it.arrow == "forward" && m.line != "dashed" -> {
                                val level = stack.count { s -> s.lane == it.b }
                                val act = WorkingActivation(lane = it.b, caller = it.a, start = m, level = level)
                                bars.add(act)
                                stack.add(act)
                            }
                        }
                    }
                    is VizSeqItem.Note, is VizSeqItem.Divider -> Unit
                }
            }
        }
        run(items, mutableListOf())
        return bars
            .filter { (it.end ?: it.touch) !== it.start }
            .map { ResolvedActivation(lane = it.lane, start = it.start, end = it.end ?: it.touch, level = it.level) }
    }

    fun layout(
        model: VizSeqModel,
        availW: Float,
        fontScale: Float = 1f,
        measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
    ): VizSeqLayout {
        val n = model.actors.size
        if (n == 0) {
            return VizSeqLayout(
                actors = emptyList(),
                xs = emptyList(),
                messages = emptyList(),
                bars = emptyList(),
                blocks = emptyList(),
                notes = emptyList(),
                dividers = emptyList(),
                headH = 0f,
                bodyEnd = 0f,
                footer = false,
                w = 0f,
                h = 0f,
                scale = 1f,
            )
        }
        val s = fontScale
        val workingMsgs = model.messages.map { WorkingMsg(it) }
        val inferred = inferActivations(model.items, workingMsgs)
        val bars = if (model.activations) inferred else emptyList()

        val fs = 12f * s
        val lastLane = n - 1
        fun loopLeft(m: VizSeqItem.Message): Boolean = m.a == m.b && m.a == lastLane && n > 1

        var maxDepth = 0
        fun depthOf(items: List<VizSeqItem>, d: Int) {
            if (d > maxDepth) maxDepth = d
            for (it in items) {
                if (it is VizSeqItem.Block) {
                    for (p in it.parts) depthOf(p.items, d + 1)
                }
            }
        }
        depthOf(model.items, 0)
        val side = maxDepth * 7f + 4f

        var plan: LanePlan? = null
        for (cap in WRAP_CAPS) {
            val sizedActors = model.actors.map { a ->
                val resolved = if (a.shape == "auto") a.copy(shape = "round") else a
                sizeNode(resolved, min(cap, 110f) * s, s, measurer)
            }
            val gaps = FloatArray(max(0, n - 1)) { i ->
                max(56f, (sizedActors[i].w + sizedActors[i + 1].w) / 2f + 10f)
            }
            val wide = mutableListOf<WorkingMsg>()
            for (m in workingMsgs) {
                m.box = if (m.raw.label.isNotEmpty()) {
                    wrapText(m.raw.label, cap * s, fs, 500, 5, measurer)
                } else {
                    VizTextBlock(emptyList(), 0f, 0f, fs, 500)
                }
                val need = m.box.w + 18f
                when {
                    m.raw.a == m.raw.b -> {
                        val g = if (loopLeft(m.raw)) m.raw.a - 1 else m.raw.a
                        if (g in gaps.indices) gaps[g] = max(gaps[g], need + 24f)
                    }
                    abs(m.raw.a - m.raw.b) == 1 -> {
                        val g = min(m.raw.a, m.raw.b)
                        gaps[g] = max(gaps[g], need)
                    }
                    else -> wide.add(m)
                }
            }
            for (m in wide) {
                val lo = min(m.raw.a, m.raw.b)
                val hi = max(m.raw.a, m.raw.b)
                var have = 0f
                for (i in lo until hi) have += gaps[i]
                val miss = m.box.w + 18f - have
                if (miss > 0f) {
                    val add = miss / (hi - lo).toFloat()
                    for (i in lo until hi) gaps[i] += add
                }
            }
            val left = sizedActors[0].w / 2f + side
            val soloLoop = if (n == 1) (workingMsgs.maxOfOrNull { it.box.w + 40f } ?: 0f) else 0f
            val right = max(max(sizedActors[lastLane].w / 2f, soloLoop), 12f) + side
            var gapSum = 0f
            for (g in gaps) gapSum += g
            val w = left + right + gapSum
            plan = LanePlan(sizedActors, gaps, left, right, w, cap)
            if (w <= availW) break
        }
        val chosen = plan!!
        val spare = min(max(0f, availW - chosen.w), max(0f, (n - 1) * 60f))
        val xs = FloatArray(n)
        xs[0] = chosen.left
        val perGapSpare = spare / max(1, n - 1).toFloat()
        for (i in chosen.gaps.indices) {
            xs[i + 1] = xs[i] + chosen.gaps[i] + perGapSpare
        }
        val width = chosen.w + (if (n > 1) spare else 0f)
        val headH = chosen.actors.maxOf { it.h }
        val placedActors = chosen.actors.mapIndexed { i, a ->
            VizSeqActor(
                id = a.node.id,
                label = a.node.label,
                sub = a.node.sub,
                shape = a.node.shape,
                tone = a.node.tone,
                variant = a.node.variant,
                icon = a.node.icon,
                x = xs[i],
                y = headH - a.h / 2f + 2f,
                w = a.w,
                h = a.h,
                title = a.title,
                subText = a.subText,
                iconW = a.iconW,
                textH = a.textH,
            )
        }

        var y = headH + 14f
        val blocks = mutableListOf<VizSeqBlock>()
        val notes = mutableListOf<VizSeqNote>()
        val dividers = mutableListOf<VizSeqDivider>()

        fun spanOf(items: List<VizSeqItem>): Pair<Int, Int> {
            var lo = n
            var hi = -1
            fun grow(l: Int, h: Int) {
                lo = min(lo, l)
                hi = max(hi, h)
            }
            for (it in items) {
                when (it) {
                    is VizSeqItem.Message -> grow(min(it.a, it.b), max(it.a, it.b))
                    is VizSeqItem.Note -> grow(it.a, it.b)
                    is VizSeqItem.Block -> {
                        for (p in it.parts) {
                            val r = spanOf(p.items)
                            if (r.first <= r.second) grow(r.first, r.second)
                        }
                    }
                    is VizSeqItem.Divider -> Unit
                }
            }
            return if (lo <= hi) Pair(lo, hi) else Pair(0, max(0, n - 1))
        }

        fun firstMsgOf(items: List<VizSeqItem>, fallback: Int): Int {
            for (it in items) {
                when (it) {
                    is VizSeqItem.Message -> return it.index
                    is VizSeqItem.Block -> {
                        for (p in it.parts) {
                            val found = firstMsgOf(p.items, -1)
                            if (found >= 0) return found
                        }
                    }
                    is VizSeqItem.Note, is VizSeqItem.Divider -> Unit
                }
            }
            return fallback
        }

        var seenMsg = -1
        fun flow(items: List<VizSeqItem>, depth: Int, boundX0: Float?, boundX1: Float?) {
            for (idx in items.indices) {
                when (val it = items[idx]) {
                    is VizSeqItem.Message -> {
                        val m = workingMsgs[it.index]
                        seenMsg = max(seenMsg, it.index)
                        if (it.a == it.b) {
                            val h = max(m.box.h, 18f)
                            m.y0 = y + h / 2f - 8f
                            m.y = m.y0 + 16f
                            m.labelY = y + h / 2f
                            m.loopSign = if (loopLeft(it)) -1 else 1
                            m.labelX = xs[it.a] + m.loopSign * (30f + m.box.w / 2f)
                            m.top = y - 4f
                            y += h + 14f
                        } else {
                            m.top = y - 4f
                            m.labelY = y + m.box.h / 2f
                            m.y0 = y + m.box.h + 5f
                            m.y = m.y0
                            m.labelX = (xs[it.a] + xs[it.b]) / 2f
                            y = m.y + 14f
                        }
                        m.bottom = y - 5f
                    }
                    is VizSeqItem.Note -> {
                        val loX = if (boundX0 != null) boundX0 + 6f else 2f
                        val hiX = if (boundX1 != null) boundX1 - 6f else width - 2f
                        val avail = max(64f, hiX - loX)
                        val span = if (it.b > it.a) min(avail, xs[it.b] - xs[it.a] + 44f) else 0f
                        val cx = (xs[it.a] + xs[it.b]) / 2f
                        val maxW = max(48f, min(avail - 26f, max(span - 24f, min(width - 32f, 150f * s))))
                        val box = wrapText(it.text, maxW, 11.5f * s, 400, 6, measurer)
                        val w = min(avail, max(span, box.w + 26f))
                        val h = box.h + 12f
                        val x = min(max(loX, cx - w / 2f), hiX - w)
                        notes.add(VizSeqNote(x = x, y = y, w = w, h = h, box = box, tone = it.tone, afterStep = seenMsg))
                        y += h + 12f
                    }
                    is VizSeqItem.Divider -> {
                        val box = wrapText(it.text, max(40f, width - 60f), 11.5f * s, 600, 2, measurer)
                        val nextStep = firstMsgOf(items.subList(idx + 1, items.size), seenMsg + 1)
                        dividers.add(VizSeqDivider(y = y + box.h / 2f + 2f, box = box, firstStep = nextStep))
                        y += box.h + 16f
                    }
                    is VizSeqItem.Block -> {
                        val (lo, hi) = spanOf(listOf(it))
                        val inset = depth * 7f
                        val x0 = max(
                            if (boundX0 != null) boundX0 + 5f else 1f + inset,
                            xs[lo] - chosen.actors[lo].w / 2f - (maxDepth - depth) * 7f,
                        )
                        val x1 = min(
                            if (boundX1 != null) boundX1 - 5f else width - 1f - inset,
                            xs[hi] + max(chosen.actors[hi].w / 2f, if (hi == lo) 40f else 0f) + (maxDepth - depth) * 7f,
                        )
                        val blockY = y
                        val blockW = max(40f, x1 - x0)
                        val firstStep = firstMsgOf(listOf(it), seenMsg + 1)
                        val tagW = measurer(it.kind, 11f * s, true) + 18f
                        val blockIndex = blocks.size
                        // Placeholder added in pre-order so outer frames always precede inner frames.
                        blocks.add(VizSeqBlock(it.kind, it.tone, x0, blockY, blockW, 0f, tagW, emptyList(), firstStep))
                        val partsOut = mutableListOf<VizSeqBlockPart>()
                        it.parts.forEachIndexed { i, p ->
                            if (i > 0) y += 4f
                            val top = y
                            val labelText = if (i == 0 && it.title.isNotEmpty()) {
                                it.title + (if (p.label.isNotEmpty()) " · ${p.label}" else "")
                            } else {
                                p.label
                            }
                            val box = if (labelText.isNotEmpty()) {
                                wrapText(
                                    "[$labelText]",
                                    max(60f, blockW - (if (i == 0) tagW else 0f) - 18f),
                                    11f * s,
                                    500,
                                    3,
                                    measurer,
                                )
                            } else {
                                VizTextBlock(emptyList(), 0f, 0f, 11f * s, 500)
                            }
                            partsOut.add(
                                VizSeqBlockPart(
                                    x = x0 + (if (i == 0) tagW + 6f else 8f),
                                    y = top,
                                    box = box,
                                    firstStep = firstMsgOf(p.items, firstStep),
                                ),
                            )
                            y += max(box.h, if (i == 0) 16f * s else 0f) + 12f
                            flow(p.items, depth + 1, x0, x0 + blockW)
                        }
                        blocks[blockIndex] = blocks[blockIndex].copy(h = y - blockY, parts = partsOut)
                        y += 12f
                    }
                }
            }
        }
        flow(model.items, 0, null, null)

        val bodyEnd = y
        val footer = (bodyEnd - headH) > 420f
        val placedBars = bars.map { b ->
            VizSeqBar(
                x = xs[b.lane] - 4f + b.level * 4f,
                y = b.start.y,
                w = 8f,
                h = max(12f, b.end.y0 - b.start.y),
                lane = b.lane,
                level = b.level,
                startIndex = b.start.raw.index,
                endIndex = b.end.raw.index,
            )
        }
        fun edgeAt(laneIdx: Int, py: Float, signDir: Int): Float {
            var off = 0f
            for (b in placedBars) {
                if (b.lane == laneIdx && py >= b.y - 0.5f && py <= b.y + b.h + 0.5f) {
                    val dist = if (signDir > 0) b.x + b.w - xs[laneIdx] else xs[laneIdx] - b.x
                    if (dist > off) off = dist
                }
            }
            return xs[laneIdx] + signDir * off
        }
        val placedMessages = workingMsgs.map { m ->
            if (m.raw.a == m.raw.b) {
                m.x0 = edgeAt(m.raw.a, m.y0, m.loopSign)
                m.x1 = edgeAt(m.raw.a, m.y, m.loopSign)
            } else {
                val dir = (m.raw.b - m.raw.a).sign
                m.x0 = edgeAt(m.raw.a, m.y, dir)
                m.x1 = edgeAt(m.raw.b, m.y, -dir)
            }
            val effectiveHead = m.head.ifEmpty { if (m.isReturn) "open" else "filled" }
            VizSeqPlacedMessage(
                index = m.raw.index,
                a = m.raw.a,
                b = m.raw.b,
                label = m.raw.label,
                kind = m.raw.kind,
                line = m.line,
                arrow = m.raw.arrow,
                head = effectiveHead,
                tone = m.raw.tone,
                isReturn = m.isReturn,
                x0 = m.x0,
                x1 = m.x1,
                y0 = m.y0,
                y = m.y,
                labelX = m.labelX,
                labelY = m.labelY,
                loopSign = m.loopSign,
                top = m.top,
                bottom = m.bottom,
                box = m.box,
            )
        }
        return VizSeqLayout(
            actors = placedActors,
            xs = xs.toList(),
            messages = placedMessages,
            bars = placedBars,
            blocks = blocks,
            notes = notes,
            dividers = dividers,
            headH = headH + 2f,
            bodyEnd = bodyEnd,
            footer = footer,
            w = width,
            h = bodyEnd + (if (footer) headH + 4f else 4f),
            scale = if (width > 0f) min(1f, availW / width) else 1f,
        )
    }
}

internal fun normalizeSequence(props: Map<String, Any?>): VizSeqModel = RikkaVizSequence.normalize(props)

internal fun layoutSequence(
    model: VizSeqModel,
    availW: Float,
    fontScale: Float = 1f,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizSeqLayout = RikkaVizSequence.layout(model, availW, fontScale, measurer)

internal fun layoutSequence(
    props: Map<String, Any?>,
    availW: Float,
    fontScale: Float = 1f,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizSeqLayout = RikkaVizSequence.layout(normalizeSequence(props), availW, fontScale, measurer)
