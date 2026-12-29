package me.rerere.rikkahub.ui.components.rikkaui

import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** Injectable text width measurer `(text, fontSizePx, bold) -> widthPx`. */
internal typealias VizTextMeasurer = (String, Float, Boolean) -> Float

internal const val VIZ_MAX_NODES = 64
internal const val VIZ_MAX_EDGES = 128
internal const val VIZ_MAX_GROUPS = 12
internal const val VIZ_MAX_PARTICIPANTS = 12

internal const val VIZ_FONT_NODE = 13f
internal const val VIZ_FONT_SUB = 11f
internal const val VIZ_FONT_EDGE = 11f
internal const val VIZ_SKEW = 11f
internal const val VIZ_MIN_SCALE = 0.8f

internal val VIZ_TONES = listOf(
    "neutral", "accent", "success", "warning", "danger", "info",
    "chart-1", "chart-2", "chart-3", "chart-4", "chart-5", "chart-6",
)

internal val VIZ_SHAPES = listOf(
    "auto", "rect", "round", "pill", "circle", "diamond",
    "hexagon", "parallelogram", "cylinder", "document", "subroutine", "note", "actor",
)

internal val VIZ_SHAPE_ALIAS = mapOf(
    "rectangle" to "rect",
    "process" to "rect",
    "box" to "rect",
    "rounded" to "round",
    "stadium" to "pill",
    "terminal" to "pill",
    "start" to "pill",
    "end" to "pill",
    "decision" to "diamond",
    "rhombus" to "diamond",
    "condition" to "diamond",
    "io" to "parallelogram",
    "input" to "parallelogram",
    "output" to "parallelogram",
    "database" to "cylinder",
    "db" to "cylinder",
    "storage" to "cylinder",
    "doc" to "document",
    "file" to "document",
    "prepare" to "hexagon",
    "module" to "subroutine",
    "function" to "subroutine",
    "person" to "actor",
    "user" to "actor",
    "comment" to "note",
)

internal val VIZ_LINES = listOf("solid", "dashed", "dotted", "thick")

internal val VIZ_LINE_ALIAS = mapOf(
    "dash" to "dashed",
    "dot" to "dotted",
    "bold" to "thick",
)

internal val VIZ_ARROWS = listOf("forward", "back", "both", "none")

internal val VIZ_ARROW_ALIAS = mapOf(
    "->" to "forward",
    "-->" to "forward",
    "end" to "forward",
    "single" to "forward",
    "one" to "forward",
    "to" to "forward",
    "<-" to "back",
    "start" to "back",
    "backward" to "back",
    "from" to "back",
    "<->" to "both",
    "bidirectional" to "both",
    "double" to "both",
    "two" to "both",
    "--" to "none",
    "-" to "none",
    "false" to "none",
    "true" to "forward",
)

internal val VIZ_DIRECTIONS = listOf("auto", "down", "right", "up", "left")

internal val VIZ_DIRECTION_ALIAS = mapOf(
    "tb" to "down",
    "td" to "down",
    "vertical" to "down",
    "lr" to "right",
    "horizontal" to "right",
    "bt" to "up",
    "rl" to "left",
)

internal val VIZ_ROUTINGS = listOf("auto", "orthogonal", "curved")
internal val VIZ_VARIANTS = listOf("soft", "solid", "outline")

internal enum class VizSide { TOP, BOTTOM, LEFT, RIGHT }

internal data class VizPoint(val x: Float, val y: Float)

internal data class VizTextBlock(
    val lines: List<String>,
    val w: Float,
    val h: Float,
    val size: Float,
    val weight: Int = 400,
    val brokenWords: Int = 0,
    val truncated: Boolean = false,
)

internal data class VizNode(
    val id: String,
    val label: String,
    val sub: String = "",
    val shape: String = "auto",
    val tone: String? = null,
    val variant: String = "soft",
    val icon: String = "",
    val group: String = "",
    val parent: String = "",
    val collapsed: Boolean = false,
    val edgeLabel: String = "",
    val parentLine: String? = null,
    val parentArrow: String? = null,
)

internal data class VizEdge(
    val i: Int,
    val from: String,
    val to: String,
    val label: String = "",
    val line: String = "solid",
    val arrow: String = "forward",
    val tone: String? = null,
)

internal data class VizGroup(
    val id: String,
    val label: String,
    val tone: String? = null,
)

internal data class VizGraphModel(
    val nodes: List<VizNode>,
    val edges: List<VizEdge>,
    val groups: List<VizGroup>,
    val outs: Map<String, List<VizEdge>>,
    val ins: Map<String, List<VizEdge>>,
    val direction: String = "auto",
    val routing: String = "auto",
    val highlight: List<String> = emptyList(),
)

internal data class VizSizedNode(
    val node: VizNode,
    val w: Float,
    val h: Float,
    val title: VizTextBlock,
    val subText: VizTextBlock?,
    val iconW: Float,
    val textH: Float,
)

internal data class VizPlacedNode(
    val id: String,
    val label: String,
    val sub: String,
    val shape: String,
    val tone: String?,
    val variant: String,
    val icon: String,
    val group: String,
    val collapsed: Boolean,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val title: VizTextBlock,
    val subText: VizTextBlock?,
    val iconW: Float,
    val textH: Float,
)

internal data class VizPlacedLabel(
    val x: Float,
    val y: Float,
    val text: VizTextBlock,
)

internal data class VizPlacedEdge(
    val i: Int,
    val points: List<VizPoint>,
    val label: VizPlacedLabel?,
)

internal data class VizPlacedGroup(
    val id: String,
    val label: String,
    val tone: String?,
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
)

internal data class VizTreeForest(
    val byId: Map<String, VizNode>,
    val parentEdge: Map<String, VizEdge>,
    val kids: Map<String, List<String>>,
    val isForest: Boolean,
    val roots: List<String>,
)

internal data class VizHighlightState(
    val activeNodes: Set<String>,
    val activeEdges: Set<Int>,
)

internal data class VizLayout(
    val nodes: List<VizPlacedNode>,
    val edges: List<VizPlacedEdge>,
    val groups: List<VizPlacedGroup>,
    val w: Float,
    val h: Float,
    val scale: Float,
    val direction: String,
    val routing: String = "auto",
    val mode: String = "flow",
    val crossings: Int = 0,
    val model: VizGraphModel,
    val forest: VizTreeForest? = null,
    val hiddenCounts: Map<String, Int> = emptyMap(),
    val highlight: VizHighlightState = VizHighlightState(emptySet(), emptySet()),
)

internal data class VizLayoutScore(
    val cost: Float,
    val scale: Float,
)

internal data class VizEdgeStyle(
    val tone: String?,
    val line: String,
    val arrow: String,
)

internal data class VizArrowHead(
    val kind: String,
    val points: List<VizPoint>,
    val secondarySegment: Pair<VizPoint, VizPoint>? = null,
)

internal sealed interface VizPathCommand {
    data class MoveTo(val x: Float, val y: Float) : VizPathCommand
    data class LineTo(val x: Float, val y: Float) : VizPathCommand
    data class QuadTo(val cx: Float, val cy: Float, val x: Float, val y: Float) : VizPathCommand
    data class CubicTo(
        val c1x: Float,
        val c1y: Float,
        val c2x: Float,
        val c2y: Float,
        val x: Float,
        val y: Float,
    ) : VizPathCommand
}

internal data class VizOriginResult(
    val nodes: List<VizPlacedNode>,
    val edges: List<VizPlacedEdge>,
    val groups: List<VizPlacedGroup>,
    val w: Float,
    val h: Float,
)

// ===================== Text Measurement & Wrapping =====================

private fun isWideCodePoint(code: Int): Boolean =
    code >= 0x2e80 && (
        code <= 0xa4cf ||
            (code in 0xac00..0xd7a3) ||
            (code in 0xf900..0xfaff) ||
            (code in 0xfe30..0xfe4f) ||
            (code in 0xff00..0xff60) ||
            code >= 0x1f300
        )

private fun isCjkTokenBreak(code: Int): Boolean =
    (code in 0x2e80..0xa4cf) ||
        (code in 0xac00..0xd7a3) ||
        (code in 0xf900..0xfaff) ||
        (code in 0xfe30..0xfe4f) ||
        (code in 0xff00..0xff60)

private fun isJsWhitespace(code: Int): Boolean =
    code == 0x20 || code == 0x09 || code == 0x0A || code == 0x0D || code == 0x0B || code == 0x0C ||
        code == 0xA0 || code == 0xFEFF || Character.isWhitespace(code)

/**
 * Pure JVM CJK+ASCII heuristic text width measurer matching `viz-core.js`'s fallback table.
 * Compose renderers may pass a `TextMeasurer`-backed [VizTextMeasurer] or reuse this directly.
 */
internal fun defaultVizMeasureWidth(text: String, fontSize: Float, bold: Boolean = false): Float {
    if (text.isEmpty()) return 0f
    var w = 0.0
    val sz = fontSize.toDouble()
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val factor = when {
            isWideCodePoint(cp) -> 1.0
            cp == 'i'.code || cp == 'l'.code || cp == 'j'.code ||
                cp == '.'.code || cp == ','.code || cp == ':'.code || cp == ';'.code ||
                cp == '\''.code || cp == '|'.code || cp == '!'.code ||
                cp == '('.code || cp == ')'.code || cp == '['.code || cp == ']'.code ||
                isJsWhitespace(cp) -> 0.32
            cp == 'm'.code || cp == 'w'.code || cp == 'M'.code || cp == 'W'.code || cp == '@'.code -> 0.86
            else -> 0.56
        }
        w += sz * factor
        i += Character.charCount(cp)
    }
    return w.toFloat()
}

private val NO_START_REGEX = Regex("""^[，。、；：？！）】》」』”’,.;:?!)\]}%…]""")
private val NO_END_REGEX = Regex("""[（【《「『“‘(\[{]$""")
private val NUM_UNIT_REGEX = Regex("""^[万亿元度天步个次项条秒分时年月日层级组页]$""")
private val OPEN_CALL_REGEX = Regex("""[A-Za-z0-9_]\($""")
private val SHORT_ASCII_REGEX = Regex("""^[A-Za-z0-9_-]{1,14}$""")

private fun isAsciiDelim(ch: Char): Boolean =
    ch == '-' || ch == '_' || ch == '/' || ch == '.' || ch == '(' || ch == ':' || ch == ','

internal fun splitAsciiToken(tok: String): List<String> {
    if (tok.length <= 4) return listOf(tok)
    val parts = mutableListOf<String>()
    val cur = StringBuilder()
    for (i in tok.indices) {
        val ch = tok[i]
        val prev = if (i > 0) tok[i - 1] else '\u0000'
        if (cur.isNotEmpty() && (prev in 'a'..'z' || prev in '0'..'9') && ch in 'A'..'Z') {
            parts.add(cur.toString())
            cur.setLength(0)
            cur.append(ch)
            continue
        }
        cur.append(ch)
        if (isAsciiDelim(ch) && i + 1 < tok.length && !isAsciiDelim(tok[i + 1])) {
            parts.add(cur.toString())
            cur.setLength(0)
        }
    }
    if (cur.isNotEmpty()) parts.add(cur.toString())
    return parts
}

private fun tokenizeLine(line: String): List<String> {
    val expanded = mutableListOf<String>()
    var i = 0
    val n = line.length
    while (i < n) {
        val cp = line.codePointAt(i)
        when {
            isJsWhitespace(cp) -> {
                val start = i
                while (i < n && isJsWhitespace(line.codePointAt(i))) {
                    i += Character.charCount(line.codePointAt(i))
                }
                expanded.add(line.substring(start, i))
            }
            isCjkTokenBreak(cp) -> {
                val step = Character.charCount(cp)
                expanded.add(line.substring(i, i + step))
                i += step
            }
            else -> {
                val start = i
                while (i < n) {
                    val c = line.codePointAt(i)
                    if (isJsWhitespace(c) || isCjkTokenBreak(c)) break
                    i += Character.charCount(c)
                }
                val tok = line.substring(start, i)
                expanded.addAll(splitAsciiToken(tok))
            }
        }
    }
    val out = mutableListOf<String>()
    for (t in expanded) {
        val prev = out.lastOrNull()
        val openCall = prev != null && OPEN_CALL_REGEX.containsMatchIn(prev)
        val prevBlank = prev == null || prev.all { isJsWhitespace(it.code) }
        if (prev != null && !prevBlank && !openCall && (
                NO_START_REGEX.containsMatchIn(t) ||
                    NO_END_REGEX.containsMatchIn(prev) ||
                    (prev.last().isDigit() && NUM_UNIT_REGEX.matches(t))
                )
        ) {
            out[out.lastIndex] = prev + t
        } else {
            out.add(t)
        }
    }
    return out
}

private data class GreedyWrapResult(val lines: List<String>, val brokenWords: Int)

private fun greedyWrap(
    text: String,
    maxW: Float,
    size: Float,
    bold: Boolean,
    measurer: VizTextMeasurer,
): GreedyWrapResult {
    val lines = mutableListOf<String>()
    var brokenWords = 0
    val safeMaxW = max(1f, maxW)
    val flexW = min(safeMaxW + 16f, safeMaxW * 1.24f)
    for (para in text.split('\n')) {
        var cur = ""
        for (rawTok in tokenizeLine(para)) {
            var tok = rawTok
            if (measurer((cur + tok).trimEnd(), size, bold) <= safeMaxW) {
                cur += tok
                continue
            }
            if (cur.trim().isNotEmpty()) lines.add(cur.trim())
            cur = ""
            tok = tok.trimStart()
            val limit = if (SHORT_ASCII_REGEX.matches(tok)) flexW else safeMaxW
            while (measurer(tok, size, bold) > limit && tok.length > 1) {
                var cut = tok.length - 1
                if (cut > 1 && Character.isLowSurrogate(tok[cut])) cut--
                while (cut > 1 && measurer(tok.substring(0, cut), size, bold) > safeMaxW) {
                    cut--
                    if (cut > 1 && Character.isLowSurrogate(tok[cut])) cut--
                }
                if (cut <= 0) cut = 1
                if (cut == 1 && tok.length >= 2 && Character.isHighSurrogate(tok[0]) && Character.isLowSurrogate(tok[1])) {
                    if (tok.length == 2) break
                    cut = 2
                }
                lines.add(tok.substring(0, cut))
                tok = tok.substring(cut)
                brokenWords++
            }
            cur = tok
        }
        if (cur.trim().isNotEmpty() || lines.isEmpty()) lines.add(cur.trim())
    }
    return GreedyWrapResult(lines, brokenWords)
}

/**
 * Greedy wrap followed by 7-step binary-search line balancing so multi-line labels stay balanced
 * without orphan glyphs or unnecessary mid-word breaks.
 */
internal fun wrapText(
    text: String,
    maxW: Float,
    size: Float,
    weight: Int = 400,
    maxLines: Int = 4,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizTextBlock {
    val cap = if (maxLines > 0) maxLines else 4
    val bold = weight >= 600
    val safeMaxW = max(1f, maxW)
    val res = greedyWrap(text, safeMaxW, size, bold, measurer)
    var lines = res.lines
    var brokenWords = res.brokenWords
    var truncated = false
    if (lines.size > cap) {
        truncated = true
        val trimmed = lines.subList(0, cap).toMutableList()
        var last = trimmed[cap - 1]
        while (last.length > 1 && measurer("$last…", size, bold) > safeMaxW) {
            val drop = if (last.length >= 2 && Character.isLowSurrogate(last[last.length - 1])) 2 else 1
            if (last.length <= drop) break
            last = last.substring(0, last.length - drop)
        }
        trimmed[cap - 1] = "$last…"
        lines = trimmed
    } else if (lines.size > 1) {
        var lo = safeMaxW / lines.size
        var hi = safeMaxW
        repeat(7) {
            val mid = (lo + hi) / 2f
            val cand = greedyWrap(text, mid, size, bold, measurer)
            if (cand.lines.size <= lines.size && cand.brokenWords <= brokenWords) hi = mid else lo = mid
        }
        val fin = greedyWrap(text, hi, size, bold, measurer)
        lines = fin.lines
        brokenWords = fin.brokenWords
    }
    var w = 0f
    for (l in lines) w = max(w, measurer(l, size, bold))
    return VizTextBlock(
        lines = lines,
        w = ceil(w),
        h = ceil(lines.size * size * 1.32f),
        size = size,
        weight = weight,
        brokenWords = brokenWords,
        truncated = truncated,
    )
}

// ===================== Semantic Normalization =====================

internal fun vizWord(v: Any?): String =
    v?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()

internal fun vizPick(
    v: Any?,
    allowed: List<String>,
    alias: Map<String, String>? = null,
    fallback: String,
): String {
    val s = vizWord(v)
    if (s in allowed) return s
    return alias?.get(s) ?: fallback
}

private fun formatVizDouble(d: Double): String {
    if (!d.isFinite()) return ""
    if (d == 0.0) return "0"
    val l = d.toLong()
    return if (d == l.toDouble() && abs(d) < 1e15) l.toString() else d.toString()
}

internal fun vizText(v: Any?, cap: Int = 200): String = when (v) {
    is String -> v.trim().take(cap)
    is Number -> formatVizDouble(v.toDouble()).trim().take(cap)
    else -> ""
}

internal fun vizTone(row: Map<*, *>): String? =
    (row["tone"] ?: row["color"])?.toString()?.trim()?.takeIf { it.isNotEmpty() }

private val DECISION_TEXT_REGEX = Regex("""[?？]$|^(是否|能否|有无)|(是否|吗$)""")
private val YES_NO_REGEX = Regex(
    """^(是|否|对|错|有|无|能|不能|通过|不通过|未通过|成功|失败|满足|不满足|yes|no|y|n|true|false|ok|pass|fail)$""",
    RegexOption.IGNORE_CASE,
)
private val TERMINAL_TEXT_REGEX = Regex(
    """^(开始|结束|完成|起点|终点|start|end|begin|finish|done|stop)$""",
    RegexOption.IGNORE_CASE,
)

internal fun parseVizEdgeStyle(row: Map<*, *>, defaultArrow: String): VizEdgeStyle = VizEdgeStyle(
    tone = vizTone(row),
    line = vizPick(row["line"] ?: row["style"], VIZ_LINES, VIZ_LINE_ALIAS, "solid"),
    arrow = vizPick(row["arrow"], VIZ_ARROWS, VIZ_ARROW_ALIAS, defaultArrow),
)

internal fun normalizeNodes(input: Any?): List<VizNode> {
    val list = (input as? List<*>).orEmpty().take(VIZ_MAX_NODES)
    val out = mutableListOf<VizNode>()
    val seen = HashSet<String>()
    for (it in list) {
        val row = it as? Map<*, *>
        val id = vizText(if (row != null) row["id"] else it)
        if (id.isEmpty() || !seen.add(id)) continue
        val label = vizText(row?.get("label") ?: row?.get("name")).ifEmpty { id }
        val sub = vizText(row?.get("sub") ?: row?.get("description"), 120)
        val shape = vizPick(row?.get("shape") ?: row?.get("kind"), VIZ_SHAPES, VIZ_SHAPE_ALIAS, "auto")
        val tone = row?.let { vizTone(it) }
        val variant = vizPick(row?.get("variant"), VIZ_VARIANTS, null, "soft")
        val icon = row?.get("icon")?.toString()?.trim().orEmpty()
        val group = vizText(row?.get("group"))
        val parent = vizText(row?.get("parent"))
        val collapsed = row?.get("collapsed") == true
        val edgeLabel = vizText(row?.get("edgeLabel"), 80)
        val parentLine = (row?.get("line") ?: row?.get("style"))?.toString()
        val parentArrow = row?.get("arrow")?.toString()
        out.add(
            VizNode(
                id = id,
                label = label,
                sub = sub,
                shape = shape,
                tone = tone,
                variant = variant,
                icon = icon,
                group = group,
                parent = parent,
                collapsed = collapsed,
                edgeLabel = edgeLabel,
                parentLine = parentLine,
                parentArrow = parentArrow,
            ),
        )
    }
    return out
}

internal fun normalizeEdges(input: Any?, ids: Set<String>, defaultArrow: String): List<VizEdge> {
    val list = (input as? List<*>).orEmpty().take(VIZ_MAX_EDGES)
    val out = mutableListOf<VizEdge>()
    for (it in list) {
        val row = it as? Map<*, *> ?: continue
        val from = vizText(row["from"])
        val to = vizText(row["to"])
        if (from !in ids || to !in ids) continue
        val style = parseVizEdgeStyle(row, defaultArrow)
        out.add(
            VizEdge(
                i = out.size,
                from = from,
                to = to,
                label = vizText(row["label"] ?: row["text"], 80),
                line = style.line,
                arrow = style.arrow,
                tone = style.tone,
            ),
        )
    }
    return out
}

/** Normalizes Flow / Tree props into one canonical graph model; unknown values safely fall back. */
internal fun normalizeGraph(props: Map<String, Any?>, isTree: Boolean = false): VizGraphModel {
    val rawNodes = normalizeNodes(props["nodes"])
    val ids = rawNodes.mapTo(HashSet()) { it.id }
    val defaultArrow = if (isTree) "none" else "forward"
    val rawEdges = normalizeEdges(props["edges"], ids, defaultArrow).toMutableList()
    val knownPairs = rawEdges.mapTo(HashSet()) { "${it.from}\u0000${it.to}" }
    for (n in rawNodes) {
        if (n.parent.isEmpty() || n.parent !in ids || "${n.parent}\u0000${n.id}" in knownPairs) continue
        rawEdges.add(
            VizEdge(
                i = rawEdges.size,
                from = n.parent,
                to = n.id,
                label = n.edgeLabel,
                line = vizPick(n.parentLine, VIZ_LINES, VIZ_LINE_ALIAS, "solid"),
                arrow = vizPick(n.parentArrow, VIZ_ARROWS, VIZ_ARROW_ALIAS, defaultArrow),
                tone = null,
            ),
        )
    }
    val seenEdges = HashSet<String>()
    val uniqueEdges = mutableListOf<VizEdge>()
    for (e in rawEdges) {
        if (uniqueEdges.size >= VIZ_MAX_EDGES) break
        val key = "${e.from}\u0000${e.to}\u0000${e.label}"
        if (seenEdges.add(key)) {
            uniqueEdges.add(e.copy(i = uniqueEdges.size))
        }
    }
    val outs = LinkedHashMap<String, MutableList<VizEdge>>()
    val ins = LinkedHashMap<String, MutableList<VizEdge>>()
    for (e in uniqueEdges) {
        outs.getOrPut(e.from) { mutableListOf() }.add(e)
        ins.getOrPut(e.to) { mutableListOf() }.add(e)
    }
    val resolvedNodes = rawNodes.map { n ->
        if (n.shape != "auto") {
            n
        } else {
            val o = outs[n.id].orEmpty()
            val inferred = when {
                !isTree && o.size >= 2 && (
                    DECISION_TEXT_REGEX.containsMatchIn(n.label) ||
                        o.all { YES_NO_REGEX.matches(it.label) }
                    ) -> "diamond"
                !isTree && TERMINAL_TEXT_REGEX.matches(n.label) -> "pill"
                else -> "round"
            }
            n.copy(shape = inferred)
        }
    }
    val groupMeta = LinkedHashMap<String, VizGroup>()
    val rawGroups = (props["groups"] as? List<*>).orEmpty().take(VIZ_MAX_GROUPS)
    for (g in rawGroups) {
        val row = g as? Map<*, *>
        val id = vizText(if (row != null) row["id"] else g)
        if (id.isEmpty()) continue
        val label = vizText(row?.get("label") ?: row?.get("name")).ifEmpty { id }
        val tone = row?.let { vizTone(it) }
        groupMeta[id] = VizGroup(id = id, label = label, tone = tone)
    }
    val groups = mutableListOf<VizGroup>()
    val groupIds = HashSet<String>()
    for (n in resolvedNodes) {
        if (n.group.isEmpty() || n.group in groupIds) continue
        if (groups.size >= VIZ_MAX_GROUPS) break
        groupIds.add(n.group)
        groups.add(groupMeta[n.group] ?: VizGroup(id = n.group, label = n.group, tone = null))
    }
    val finalNodes = if (resolvedNodes.any { it.group.isNotEmpty() && it.group !in groupIds }) {
        resolvedNodes.map { n -> if (n.group in groupIds) n else n.copy(group = "") }
    } else {
        resolvedNodes
    }
    val highlight = (props["highlight"] as? List<*>)
        ?.map { vizText(it) }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    return VizGraphModel(
        nodes = finalNodes,
        edges = uniqueEdges,
        groups = groups,
        outs = outs,
        ins = ins,
        direction = vizPick(props["direction"], VIZ_DIRECTIONS, VIZ_DIRECTION_ALIAS, "auto"),
        routing = vizPick(props["routing"], VIZ_ROUTINGS, null, "auto"),
        highlight = highlight,
    )
}

/** Computes highlighted node IDs and edge indices along an ordered `highlight` path. */
internal fun computeVizHighlight(
    model: VizGraphModel,
    highlight: List<String> = model.highlight,
): VizHighlightState {
    if (highlight.isEmpty()) return VizHighlightState(emptySet(), emptySet())
    val nodeIds = model.nodes.mapTo(HashSet()) { it.id }
    val activeNodes = highlight.filterTo(LinkedHashSet()) { it in nodeIds }
    if (activeNodes.isEmpty()) return VizHighlightState(emptySet(), emptySet())
    val steps = HashSet<String>()
    for (i in 1 until highlight.size) {
        steps.add("${highlight[i - 1]}\u0000${highlight[i]}")
    }
    val activeEdges = LinkedHashSet<Int>()
    for (e in model.edges) {
        val fwd = "${e.from}\u0000${e.to}" in steps
        val rev = e.arrow != "forward" && "${e.to}\u0000${e.from}" in steps
        if (fwd || rev) activeEdges.add(e.i)
    }
    return VizHighlightState(activeNodes = activeNodes, activeEdges = activeEdges)
}

// ===================== Node Sizing & Analytical Outlines =====================

internal fun jsRound(v: Double): Double = floor(v + 0.5)

internal fun sizeNode(
    node: VizNode,
    wrap: Float,
    fontScale: Float = 1f,
    measurer: VizTextMeasurer = ::defaultVizMeasureWidth,
): VizSizedNode {
    val s = fontScale
    val inner = if (node.shape == "diamond") min(wrap, 100f * s) else wrap
    val title = wrapText(node.label, inner, VIZ_FONT_NODE * s, 600, 4, measurer)
    val sub = if (node.sub.isNotEmpty()) {
        wrapText(node.sub, max(inner, title.w), VIZ_FONT_SUB * s, 400, 3, measurer)
    } else {
        null
    }
    val iconW = if (node.icon.isNotEmpty()) 16f * s + 6f else 0f
    val tw = max(title.w + iconW, sub?.w ?: 0f)
    val th = title.h + (if (sub != null) sub.h + 2f else 0f)
    var w = tw + 24f
    var h = th + 18f
    when (node.shape) {
        "pill" -> w = tw + 34f
        "circle" -> {
            val d = max(44f, hypot(tw, th) + 12f)
            w = d
            h = d
        }
        "diamond" -> {
            w = tw + th * 1.5f + 22f
            h = (th * w) / (w - tw) + 8f
        }
        "hexagon" -> w = tw + 40f
        "parallelogram" -> w = tw + 26f + VIZ_SKEW * 2f
        "cylinder" -> h = th + 32f
        "document" -> h = th + 28f
        "subroutine" -> w = tw + 38f
        "note" -> w = tw + 30f
        "actor" -> {
            w = max(40f, tw + 8f)
            h = th + 40f
        }
    }
    return VizSizedNode(
        node = node,
        w = jsRound(max(w, 44f).toDouble()).toFloat(),
        h = jsRound(max(h, 36f).toDouble()).toFloat(),
        title = title,
        subText = sub,
        iconW = iconW,
        textH = th,
    )
}

/** Distance from center to shape outline on [side], at [off] px from that side's midpoint. */
internal fun outline(shape: String, w: Float, h: Float, side: VizSide, off: Float): Float {
    val hw = w / 2f
    val hh = h / 2f
    val vertical = side == VizSide.TOP || side == VizSide.BOTTOM
    val o = abs(off)
    return when {
        shape == "diamond" -> {
            if (vertical) hh * max(0f, 1f - o / hw) else hw * max(0f, 1f - o / hh)
        }
        shape == "circle" -> sqrt(max(0f, hw * hw - o * o))
        shape == "pill" -> {
            val r = hh
            if (!vertical) {
                hw - r + sqrt(max(0f, r * r - o * o))
            } else if (o > hw - r) {
                val d = o - hw + r
                sqrt(max(0f, r * r - d * d))
            } else {
                hh
            }
        }
        shape == "hexagon" && !vertical -> hw - 12f * (o / hh)
        shape == "parallelogram" && !vertical -> {
            val frac = if (side == VizSide.RIGHT) 0.5f + off / h else 0.5f - off / h
            hw - VIZ_SKEW * frac
        }
        shape == "cylinder" && vertical -> {
            val ratio = o / hw
            hh - 6f * (1f - sqrt(max(0f, 1f - ratio * ratio)))
        }
        shape == "document" && side == VizSide.BOTTOM -> {
            val t = 1f - o / hw
            hh - 7f - sign(off) * 2f * t * (1f - t) * 7f
        }
        else -> if (vertical) hh else hw
    }
}

internal fun outline(node: VizSizedNode, side: VizSide, off: Float): Float =
    outline(node.node.shape, node.w, node.h, side, off)

internal fun outline(node: VizPlacedNode, side: VizSide, off: Float): Float =
    outline(node.shape, node.w, node.h, side, off)

internal fun VizSizedNode.toPlaced(x: Float, y: Float): VizPlacedNode = VizPlacedNode(
    id = node.id,
    label = node.label,
    sub = node.sub,
    shape = node.shape,
    tone = node.tone,
    variant = node.variant,
    icon = node.icon,
    group = node.group,
    collapsed = node.collapsed,
    x = x,
    y = y,
    w = w,
    h = h,
    title = title,
    subText = subText,
    iconW = iconW,
    textH = textH,
)

// ===================== Path Geometry & Arrowheads =====================

internal fun dedupe(points: List<VizPoint>): List<VizPoint> {
    val out = mutableListOf<VizPoint>()
    for (p in points) {
        val a = out.lastOrNull()
        if (a != null && abs(a.x - p.x) < 0.01f && abs(a.y - p.y) < 0.01f) continue
        val b = if (out.size >= 2) out[out.size - 2] else null
        if (a != null && b != null && (
                (abs(a.x - b.x) < 0.01f && abs(a.x - p.x) < 0.01f) ||
                    (abs(a.y - b.y) < 0.01f && abs(a.y - p.y) < 0.01f)
                )
        ) {
            out.removeAt(out.lastIndex)
        }
        out.add(p)
    }
    return out
}

/** Shortens the final segment of [points] by up to [by] px so strokes never poke past arrow tips. */
internal fun trimEnd(points: List<VizPoint>, by: Float): List<VizPoint> {
    if (points.size < 2) return points
    val p = points.toMutableList()
    val a = p[p.size - 2]
    val b = p[p.size - 1]
    val len = hypot(b.x - a.x, b.y - a.y).let { if (it == 0f) 1f else it }
    val k = min(by, len * 0.6f) / len
    p[p.lastIndex] = VizPoint(b.x - (b.x - a.x) * k, b.y - (b.y - a.y) * k)
    return p
}

/** Computes arrowhead geometry for `filled` (closed triangle), `open` (chevron), or `cross` (X). */
internal fun arrowHeadPoints(tip: VizPoint, from: VizPoint, kind: String = "filled"): VizArrowHead {
    val a = atan2((tip.y - from.y).toDouble(), (tip.x - from.x).toDouble())
    val cosA = cos(a)
    val sinA = sin(a)
    val len = if (kind == "cross") 5.0 else 8.5
    val half = if (kind == "cross") 5.0 else 4.0
    fun at(u: Double, v: Double): VizPoint = VizPoint(
        x = (tip.x + cosA * u - sinA * v).toFloat(),
        y = (tip.y + sinA * u + cosA * v).toFloat(),
    )
    return when (kind) {
        "cross" -> VizArrowHead(
            kind = "cross",
            points = listOf(at(-len - 5.0, -half), at(-1.0, half)),
            secondarySegment = Pair(at(-len - 5.0, half), at(-1.0, -half)),
        )
        "open" -> VizArrowHead(
            kind = "open",
            points = listOf(at(-len, -half - 0.5), tip, at(-len, half + 0.5)),
        )
        else -> VizArrowHead(
            kind = "filled",
            points = listOf(at(-len, -half), tip, at(-len, half)),
        )
    }
}

internal fun buildRoundedPathCommands(points: List<VizPoint>, radius: Float = 8f): List<VizPathCommand> {
    val p = dedupe(points)
    if (p.size < 2) return emptyList()
    val out = mutableListOf<VizPathCommand>()
    out.add(VizPathCommand.MoveTo(p[0].x, p[0].y))
    for (i in 1 until p.size - 1) {
        val a = p[i - 1]
        val b = p[i]
        val c = p[i + 1]
        val l1 = hypot(b.x - a.x, b.y - a.y)
        val l2 = hypot(c.x - b.x, c.y - b.y)
        if (l1 < 1e-4f || l2 < 1e-4f) {
            out.add(VizPathCommand.LineTo(b.x, b.y))
            continue
        }
        val r = min(radius, min(l1 / 2f, l2 / 2f))
        out.add(VizPathCommand.LineTo(b.x + ((a.x - b.x) / l1) * r, b.y + ((a.y - b.y) / l1) * r))
        out.add(VizPathCommand.QuadTo(b.x, b.y, b.x + ((c.x - b.x) / l2) * r, b.y + ((c.y - b.y) / l2) * r))
    }
    val end = p.last()
    out.add(VizPathCommand.LineTo(end.x, end.y))
    return out
}

/** Smooth S-curve variant for single-gap orthogonal jogs; multi-segment bypasses keep rounded corners. */
internal fun buildCurvedPathCommands(points: List<VizPoint>, keepLanding: Boolean = false): List<VizPathCommand> {
    val p = dedupe(points)
    if (p.size <= 2) return buildRoundedPathCommands(p, 0f)
    if (p.size == 4) {
        val (a, b, c, e) = p
        val zigzagV = abs(a.x - b.x) < 0.01f && abs(c.x - e.x) < 0.01f && (b.y - a.y) * (e.y - c.y) > 0f
        val zigzagH = abs(a.y - b.y) < 0.01f && abs(c.y - e.y) < 0.01f && (b.x - a.x) * (e.x - c.x) > 0f
        if (zigzagV && abs(e.y - a.y) <= 160f) {
            if (keepLanding && abs(e.y - c.y) > abs(b.y - a.y) + 8f) {
                val my = (a.y + c.y) / 2f
                return listOf(
                    VizPathCommand.MoveTo(a.x, a.y),
                    VizPathCommand.CubicTo(a.x, my, c.x, my, c.x, c.y),
                    VizPathCommand.LineTo(e.x, e.y),
                )
            }
            val my = (a.y + e.y) / 2f
            return listOf(
                VizPathCommand.MoveTo(a.x, a.y),
                VizPathCommand.CubicTo(a.x, my, e.x, my, e.x, e.y),
            )
        }
        if (zigzagH && abs(e.x - a.x) <= 220f) {
            if (keepLanding && abs(e.x - c.x) > abs(b.x - a.x) + 8f) {
                val mx = (a.x + c.x) / 2f
                return listOf(
                    VizPathCommand.MoveTo(a.x, a.y),
                    VizPathCommand.CubicTo(mx, a.y, mx, c.y, c.x, c.y),
                    VizPathCommand.LineTo(e.x, e.y),
                )
            }
            val mx = (a.x + e.x) / 2f
            return listOf(
                VizPathCommand.MoveTo(a.x, a.y),
                VizPathCommand.CubicTo(mx, a.y, mx, e.y, e.x, e.y),
            )
        }
    }
    return buildRoundedPathCommands(p, 14f)
}

// ===================== Shared Origin Normalization & Layout Scoring =====================

internal fun normalizeOrigin(
    nodes: List<VizPlacedNode>,
    edges: List<VizPlacedEdge>,
    groups: List<VizPlacedGroup>,
): VizOriginResult {
    var x0 = Float.POSITIVE_INFINITY
    var y0 = Float.POSITIVE_INFINITY
    var x1 = Float.NEGATIVE_INFINITY
    var y1 = Float.NEGATIVE_INFINITY
    fun grow(l: Float, t: Float, r: Float, b: Float) {
        x0 = min(x0, l)
        y0 = min(y0, t)
        x1 = max(x1, r)
        y1 = max(y1, b)
    }
    for (n in nodes) grow(n.x - n.w / 2f, n.y - n.h / 2f, n.x + n.w / 2f, n.y + n.h / 2f)
    for (g in groups) grow(g.x, g.y, g.x + g.w, g.y + g.h)
    for (e in edges) {
        for (p in e.points) grow(p.x - 2f, p.y - 2f, p.x + 2f, p.y + 2f)
        e.label?.let { lab ->
            grow(
                lab.x - lab.text.w / 2f - 3f,
                lab.y - lab.text.h / 2f - 1f,
                lab.x + lab.text.w / 2f + 3f,
                lab.y + lab.text.h / 2f + 1f,
            )
        }
    }
    if (!x0.isFinite()) {
        x0 = 0f
        y0 = 0f
        x1 = 0f
        y1 = 0f
    }
    val dx = 2f - x0
    val dy = 2f - y0
    return VizOriginResult(
        nodes = nodes.map { it.copy(x = it.x + dx, y = it.y + dy) },
        edges = edges.map { e ->
            e.copy(
                points = e.points.map { VizPoint(it.x + dx, it.y + dy) },
                label = e.label?.let { it.copy(x = it.x + dx, y = it.y + dy) },
            )
        },
        groups = groups.map { it.copy(x = it.x + dx, y = it.y + dy) },
        w = x1 - x0 + 4f,
        h = y1 - y0 + 4f,
    )
}

/** Shared layout cost function: legibility first, then height, wrapping, crossings and vertical bias. */
internal fun scoreLayout(
    nodes: List<VizPlacedNode>,
    w: Float,
    h: Float,
    crossings: Int,
    availW: Float,
    extra: Float,
): VizLayoutScore {
    val scale = if (w > 0f) min(1f, availW / w) else 1f
    var cost = h * scale * 0.5f + (1f - scale) * 420f + extra
    if (scale < VIZ_MIN_SCALE) {
        cost += 400f + (VIZ_MIN_SCALE - scale) * 2500f
    }
    cost += crossings * 18f
    for (n in nodes) {
        cost += max(0, n.title.lines.size - 2) * 14f
        if (n.title.truncated || n.title.lines.any { it.endsWith("…") }) cost += 60f
        cost += n.title.brokenWords * 26f
        n.subText?.let { cost += it.brokenWords * 12f }
    }
    return VizLayoutScore(cost = cost, scale = scale)
}

// ===================== WCAG Contrast =====================

internal fun wcagLuminance(argb: Int): Double {
    fun linear(channel: Int): Double {
        val s = (channel and 0xFF) / 255.0
        return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    return 0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b)
}

internal fun wcagContrastRatio(argbA: Int, argbB: Int): Double {
    val la = wcagLuminance(argbA)
    val lb = wcagLuminance(argbB)
    val lighter = max(la, lb)
    val darker = min(la, lb)
    return (lighter + 0.05) / (darker + 0.05)
}

/** Returns `true` when dark text (`#081221`) has higher WCAG contrast than white (`#FFFFFF`) on [argb]. */
internal fun bestTextOn(argb: Int): Boolean {
    val whiteContrast = wcagContrastRatio(0xFFFFFFFF.toInt(), argb)
    val darkContrast = wcagContrastRatio(0xFF081221.toInt(), argb)
    return darkContrast > whiteContrast
}
