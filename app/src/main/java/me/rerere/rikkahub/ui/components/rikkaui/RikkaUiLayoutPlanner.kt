package me.rerere.rikkahub.ui.components.rikkaui

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin constraint & row-allocation planner for declarative `rikka-ui`.
 *
 * Prevents horizontal rows (`<row>`, `<box direction="row">`, `<MetricRow>`, `<Stepper>`,
 * `<Slider>`, `<Progress>`, `<Toggle>`) from ever starving sibling text or containers into
 * 1-character-per-line vertical wrapping ("竖向排版") on narrow mobile cards or large font scales.
 */
internal enum class RowItemKind {
    SPACER,
    COMPACT_ATOM,
    BUTTON,
    CONTAINER_BLOCK,
    FLEX_FLOW,
}

internal data class RowItemMeasure(
    val index: Int,
    val kind: RowItemKind,
    val naturalWidthPx: Int,
)

internal data class PlannedRowCell(
    val index: Int,
    val allocatedWidthPx: Int,
    val fillExactWidth: Boolean,
    val needsRemeasure: Boolean,
)

internal data class AdaptiveRowPlan(
    val lines: List<List<PlannedRowCell>>,
)

internal data class KeyValueRowPlan(
    val stacked: Boolean,
    val leadWidthPx: Int,
    val trailWidthPx: Int,
    val remeasureLead: Boolean,
    val remeasureTrail: Boolean,
)

internal data class GridCellPlacement(
    val index: Int,
    val startColumn: Int,
    val span: Int,
)

internal data class GridRowPlan(
    val placements: List<GridCellPlacement>,
    val occupiedColumns: Int,
)

internal object RikkaUiLayoutPlanner {
    private const val UNBOUNDED_THRESHOLD = Int.MAX_VALUE / 4

    fun classifyNode(node: RikkaNode): RowItemKind = when (node) {
        is RikkaNode.ElementNode -> when (node.name) {
            "spacer" -> RowItemKind.SPACER
            "icon", "divider", "badge", "Number" -> RowItemKind.COMPACT_ATOM
            "Button" -> RowItemKind.BUTTON
            "card", "box", "grid", "grid-item",
            "Callout", "MetricRow", "Stat", "Chart", "DataTable", "Flow", "Tree", "Sequence", "Plot", "Media",
            "Slider", "DiscreteSlider", "ContinuousSlider", "Progress", "Stepper", "Toggle",
            "SearchImage", "image", "Skeleton", "Quiz", "Flashcard", "TextInput", "QRCode",
            "Gauge", "Collapsible", "Tabs", "Steps", "svg", "row", "Segmented",
            -> RowItemKind.CONTAINER_BLOCK
            else -> RowItemKind.FLEX_FLOW
        }
        is RikkaNode.LegacyBlock,
        is RikkaNode.LegacyHtmlWidget,
        is RikkaNode.ArtifactRef,
        -> RowItemKind.CONTAINER_BLOCK
        else -> RowItemKind.FLEX_FLOW
    }

    /**
     * Computes a 1-row or multi-row width allocation plan guaranteeing every text/block cell stays
     * at or above its minimum readable horizontal width floor.
     */
    fun computeAdaptiveRowPlan(
        items: List<RowItemMeasure>,
        availWidthPx: Int,
        gapPx: Int,
        explicitWrap: Boolean,
        minTextColPx: Int,
        minBlockColPx: Int,
        minButtonColPx: Int,
    ): AdaptiveRowPlan {
        if (items.isEmpty()) return AdaptiveRowPlan(emptyList())
        if (availWidthPx <= 0 || availWidthPx >= UNBOUNDED_THRESHOLD) {
            return AdaptiveRowPlan(
                listOf(
                    items.map {
                        PlannedRowCell(
                            index = it.index,
                            allocatedWidthPx = it.naturalWidthPx.coerceAtLeast(0),
                            fillExactWidth = false,
                            needsRemeasure = false,
                        )
                    }
                )
            )
        }

        val safeGap = gapPx.coerceAtLeast(0)

        fun floorOf(item: RowItemMeasure): Int {
            val nat = item.naturalWidthPx.coerceIn(0, availWidthPx)
            return when (item.kind) {
                RowItemKind.SPACER -> 0
                RowItemKind.COMPACT_ATOM -> {
                    val cap = max(minTextColPx, (availWidthPx * 0.45f).roundToInt()).coerceAtMost(availWidthPx)
                    min(nat, cap)
                }
                RowItemKind.BUTTON -> {
                    val cap = max(minButtonColPx, (availWidthPx * 0.48f).roundToInt()).coerceAtMost(availWidthPx)
                    min(nat, cap)
                }
                RowItemKind.CONTAINER_BLOCK -> min(nat, minBlockColPx.coerceAtMost(availWidthPx))
                RowItemKind.FLEX_FLOW -> min(nat, minTextColPx.coerceAtMost(availWidthPx))
            }
        }

        // Symmetric equal-column check when a row consists purely of 2..4 container blocks (<box> / <card>)
        val allBlocks = !explicitWrap &&
            items.size in 2..4 &&
            items.all { it.kind == RowItemKind.CONTAINER_BLOCK }
        if (allBlocks) {
            val totalGap = safeGap * (items.size - 1)
            val budget = (availWidthPx - totalGap).coerceAtLeast(0)
            val equalW = budget / items.size
            val readableFloor = minBlockColPx.coerceAtMost(availWidthPx)
            if (equalW >= readableFloor || items.all { it.naturalWidthPx <= equalW }) {
                val rem = budget - equalW * items.size
                return AdaptiveRowPlan(
                    listOf(
                        items.mapIndexed { idx, item ->
                            val w = equalW + if (idx < rem) 1 else 0
                            PlannedRowCell(
                                index = item.index,
                                allocatedWidthPx = w,
                                fillExactWidth = true,
                                needsRemeasure = true,
                            )
                        }
                    )
                )
            }
            // Otherwise fall through to multi-row wrapping below so narrow blocks don't crush text!
        }

        if (!explicitWrap && !allBlocks) {
            val totalGap = safeGap * (items.size - 1)
            val floorSum = items.sumOf { floorOf(it) }
            if (floorSum + totalGap <= availWidthPx) {
                return AdaptiveRowPlan(
                    listOf(allocateLine(items, availWidthPx, safeGap, ::floorOf, isMultiLine = false))
                )
            }
        }

        // Multi-row packing:
        // - explicitWrap packs by natural single-line width (CSS flex-wrap semantics).
        // - implicit overflow fallback packs by readable floor width so items only wrap when needed
        //   to prevent vertical text compression.
        val contentItems = items.filter { it.kind != RowItemKind.SPACER }
        if (contentItems.isEmpty()) {
            return AdaptiveRowPlan(
                listOf(allocateLine(items, availWidthPx, safeGap, ::floorOf, isMultiLine = false))
            )
        }

        val rawLines = mutableListOf<MutableList<RowItemMeasure>>()
        var currentLine = mutableListOf<RowItemMeasure>()
        var currentUsed = 0

        for (item in contentItems) {
            val basis = if (explicitWrap) {
                item.naturalWidthPx.coerceIn(0, availWidthPx)
            } else {
                // Use minBlockColPx for wide container blocks so 3 cramped boxes wrap cleanly to 2 + 1
                if (item.kind == RowItemKind.CONTAINER_BLOCK) {
                    max(floorOf(item), min(item.naturalWidthPx, minBlockColPx.coerceAtMost(availWidthPx)))
                } else {
                    floorOf(item)
                }
            }
            val needed = if (currentLine.isEmpty()) basis else safeGap + basis
            if (currentLine.isNotEmpty() && currentUsed + needed > availWidthPx) {
                rawLines.add(currentLine)
                currentLine = mutableListOf(item)
                currentUsed = basis
            } else {
                currentLine.add(item)
                currentUsed += needed
            }
        }
        if (currentLine.isNotEmpty()) rawLines.add(currentLine)

        val multi = rawLines.size > 1
        return AdaptiveRowPlan(
            rawLines.map { line ->
                allocateLine(line, availWidthPx, safeGap, ::floorOf, isMultiLine = multi && !explicitWrap)
            }
        )
    }

    private fun allocateLine(
        lineItems: List<RowItemMeasure>,
        availWidthPx: Int,
        gapPx: Int,
        floorOf: (RowItemMeasure) -> Int,
        isMultiLine: Boolean,
    ): List<PlannedRowCell> {
        if (lineItems.isEmpty()) return emptyList()
        val m = lineItems.size
        val totalGap = gapPx * (m - 1)
        val budget = (availWidthPx - totalGap).coerceAtLeast(0)

        // When overflow forced a container block (<box> / <card>) onto its own row, stretch to full width.
        if (isMultiLine && m == 1 && lineItems[0].kind == RowItemKind.CONTAINER_BLOCK) {
            val item = lineItems[0]
            return listOf(
                PlannedRowCell(
                    index = item.index,
                    allocatedWidthPx = availWidthPx,
                    fillExactWidth = true,
                    needsRemeasure = true,
                )
            )
        }

        // Multiple container blocks sharing a wrapped line (e.g. 2 boxes on line 1 of a 3-box wrap)
        if (isMultiLine && m >= 2 && lineItems.all { it.kind == RowItemKind.CONTAINER_BLOCK }) {
            val eq = budget / m
            val rem = budget - eq * m
            return lineItems.mapIndexed { idx, item ->
                val w = eq + if (idx < rem) 1 else 0
                PlannedRowCell(
                    index = item.index,
                    allocatedWidthPx = w,
                    fillExactWidth = true,
                    needsRemeasure = true,
                )
            }
        }

        val spacerCount = lineItems.count { it.kind == RowItemKind.SPACER }
        val nonSpacerNatSum = lineItems
            .filter { it.kind != RowItemKind.SPACER }
            .sumOf { it.naturalWidthPx.coerceIn(0, availWidthPx) }

        if (spacerCount > 0 && nonSpacerNatSum <= budget) {
            val leftover = (budget - nonSpacerNatSum).coerceAtLeast(0)
            val eachSpacer = leftover / spacerCount
            val remSpacer = leftover - eachSpacer * spacerCount
            var seenSpacer = 0
            return lineItems.map { item ->
                if (item.kind == RowItemKind.SPACER) {
                    val w = eachSpacer + if (seenSpacer < remSpacer) 1 else 0
                    seenSpacer++
                    PlannedRowCell(
                        index = item.index,
                        allocatedWidthPx = w,
                        fillExactWidth = true,
                        needsRemeasure = true,
                    )
                } else {
                    val nat = item.naturalWidthPx.coerceIn(0, availWidthPx)
                    PlannedRowCell(
                        index = item.index,
                        allocatedWidthPx = nat,
                        fillExactWidth = false,
                        needsRemeasure = nat != item.naturalWidthPx,
                    )
                }
            }
        }

        val totalNat = lineItems.sumOf {
            if (it.kind == RowItemKind.SPACER) 0 else it.naturalWidthPx.coerceIn(0, availWidthPx)
        }
        if (totalNat <= budget) {
            return lineItems.map { item ->
                val nat = if (item.kind == RowItemKind.SPACER) 0 else item.naturalWidthPx.coerceIn(0, availWidthPx)
                PlannedRowCell(
                    index = item.index,
                    allocatedWidthPx = nat,
                    fillExactWidth = item.kind == RowItemKind.SPACER,
                    needsRemeasure = nat != item.naturalWidthPx,
                )
            }
        }

        // Water-filling allocation across [floorW, natW]:
        // - Short items (natW <= floorW, such as badges, icons, dates) have cap = 0 and stay intact.
        // - Long items share the remaining budget above their readable floor proportionally.
        val floors = IntArray(m) { floorOf(lineItems[it]) }
        val nats = IntArray(m) { idx ->
            val item = lineItems[idx]
            if (item.kind == RowItemKind.SPACER) 0 else item.naturalWidthPx.coerceIn(floors[idx], availWidthPx)
        }
        val floorSum = floors.sum()
        val alloc = IntArray(m) { floors[it] }

        if (floorSum > budget && floorSum > 0) {
            // Single line still slightly exceeds budget (e.g. a single item wider than tiny parent): clamp proportionally
            var used = 0
            for (k in 0 until m) {
                val w = if (k == m - 1) {
                    (budget - used).coerceAtLeast(0)
                } else {
                    ((budget.toLong() * floors[k]) / floorSum).toInt().coerceAtLeast(0)
                }
                alloc[k] = w
                used += w
            }
        } else {
            val extra = (budget - floorSum).coerceAtLeast(0)
            val caps = IntArray(m) { (nats[it] - floors[it]).coerceAtLeast(0) }
            val capSum = caps.sum()
            if (extra > 0 && capSum > 0) {
                var distributed = 0
                for (k in 0 until m) {
                    if (caps[k] > 0) {
                        val add = ((extra.toLong() * caps[k]) / capSum).toInt().coerceIn(0, caps[k])
                        alloc[k] += add
                        distributed += add
                    }
                }
                var rem = (extra - distributed).coerceAtLeast(0)
                if (rem > 0) {
                    for (k in 0 until m) {
                        if (rem <= 0) break
                        val room = (nats[k] - alloc[k]).coerceAtLeast(0)
                        if (room > 0) {
                            val give = min(rem, room)
                            alloc[k] += give
                            rem -= give
                        }
                    }
                }
            }
        }

        return lineItems.mapIndexed { k, item ->
            val w = alloc[k]
            PlannedRowCell(
                index = item.index,
                allocatedWidthPx = w,
                fillExactWidth = item.kind == RowItemKind.CONTAINER_BLOCK || item.kind == RowItemKind.SPACER,
                needsRemeasure = w != item.naturalWidthPx || item.kind == RowItemKind.CONTAINER_BLOCK,
            )
        }
    }

    /**
     * Plans a 2-slot Leading (label/description) + Trailing (value/readout/control) row.
     * Automatically stacks onto 2 clean horizontal rows whenever side-by-side placement would
     * compress Leading below [minLeadReadablePx] (e.g. inside 2-column KPI grid cards).
     */
    fun computeKeyValueRowPlan(
        availWidthPx: Int,
        gapPx: Int,
        leadNaturalPx: Int,
        trailNaturalPx: Int,
        minLeadReadablePx: Int,
        minTrailReadablePx: Int,
        maxTrailFraction: Float = 0.48f,
        trailCanWrap: Boolean = true,
    ): KeyValueRowPlan {
        if (availWidthPx <= 0 || availWidthPx >= UNBOUNDED_THRESHOLD) {
            return KeyValueRowPlan(
                stacked = false,
                leadWidthPx = leadNaturalPx.coerceAtLeast(0),
                trailWidthPx = trailNaturalPx.coerceAtLeast(0),
                remeasureLead = false,
                remeasureTrail = false,
            )
        }
        val safeGap = gapPx.coerceAtLeast(0)
        val leadNat = leadNaturalPx.coerceIn(0, availWidthPx)
        val trailNat = trailNaturalPx.coerceIn(0, availWidthPx)

        if (leadNat == 0 || trailNat == 0 || leadNat + safeGap + trailNat <= availWidthPx) {
            return KeyValueRowPlan(
                stacked = false,
                leadWidthPx = leadNat,
                trailWidthPx = trailNat,
                remeasureLead = leadNat != leadNaturalPx,
                remeasureTrail = trailNat != trailNaturalPx,
            )
        }

        val trailSide = if (trailCanWrap) {
            val cap = max(
                (availWidthPx * maxTrailFraction).roundToInt(),
                min(trailNat, minTrailReadablePx.coerceAtMost(availWidthPx)),
            ).coerceAtMost(availWidthPx)
            min(trailNat, cap)
        } else {
            trailNat
        }

        val remLead = availWidthPx - safeGap - trailSide
        val neededLead = min(leadNat, minLeadReadablePx.coerceAtMost(availWidthPx))
        if (remLead >= neededLead && remLead > 0 && trailSide <= availWidthPx) {
            return KeyValueRowPlan(
                stacked = false,
                leadWidthPx = remLead,
                trailWidthPx = trailSide,
                remeasureLead = remLead != leadNaturalPx,
                remeasureTrail = trailSide != trailNaturalPx,
            )
        }

        return KeyValueRowPlan(
            stacked = true,
            leadWidthPx = availWidthPx,
            trailWidthPx = min(trailNat, availWidthPx),
            remeasureLead = leadNaturalPx != availWidthPx,
            remeasureTrail = trailNaturalPx > availWidthPx,
        )
    }

    fun normalizeGridSpan(rawSpan: Double, cols: Int): Int {
        val safeCols = cols.coerceAtLeast(1)
        if (!rawSpan.isFinite() || rawSpan <= 0.0) return 1
        return rawSpan.roundToInt().coerceIn(1, safeCols)
    }

    /**
     * Packs grid cells onto rows by column slots. A cell whose span exceeds the remaining
     * columns on the current row wraps to the next row; spans larger than [cols] clamp to a
     * full row. Placements always stay within `0 until cols`.
     */
    fun planGridRows(spans: List<Int>, cols: Int): List<GridRowPlan> {
        val safeCols = cols.coerceAtLeast(1)
        val rows = mutableListOf<GridRowPlan>()
        val current = mutableListOf<GridCellPlacement>()
        var used = 0

        fun flush() {
            if (current.isEmpty()) return
            rows += GridRowPlan(current.toList(), used)
            current.clear()
            used = 0
        }

        spans.forEachIndexed { index, raw ->
            val span = raw.coerceIn(1, safeCols)
            if (span >= safeCols) {
                flush()
                rows += GridRowPlan(listOf(GridCellPlacement(index, 0, safeCols)), safeCols)
                return@forEachIndexed
            }
            if (used + span > safeCols) flush()
            current += GridCellPlacement(index, used, span)
            used += span
            if (used == safeCols) flush()
        }
        flush()
        return rows
    }

    /** Exact pixel column widths for a grid of [cols] columns including [gapPx] between columns. */
    fun gridColumnWidthsPx(totalWidthPx: Int, gapPx: Int, cols: Int): IntArray {
        val safeCols = cols.coerceAtLeast(1)
        val gap = gapPx.coerceAtLeast(0)
        val total = totalWidthPx.coerceAtLeast(0)
        val available = (total - gap * (safeCols - 1)).coerceAtLeast(0)
        val base = available / safeCols
        val remainder = available - base * safeCols
        return IntArray(safeCols) { base + if (it < remainder) 1 else 0 }
    }

    fun gridSpanWidthPx(columnWidths: IntArray, gapPx: Int, startColumn: Int, span: Int): Int {
        if (columnWidths.isEmpty()) return 0
        val start = startColumn.coerceIn(0, columnWidths.lastIndex)
        val end = (start + span.coerceAtLeast(1)).coerceAtMost(columnWidths.size)
        var width = 0
        for (i in start until end) width += columnWidths[i]
        val gap = gapPx.coerceAtLeast(0)
        width += gap * (end - start - 1).coerceAtLeast(0)
        return width
    }
}
