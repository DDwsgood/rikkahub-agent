package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaUiVisibilityLayoutTest {
    private fun expanded(surface: RikkaUiSurface, doc: RikkaDoc): List<RikkaNode> =
        RikkaUiExpansion(surface).expand(doc.children) ?: error("expansion unexpectedly failed")

    private fun element(nodes: List<RikkaNode>, name: String): RikkaNode.ElementNode =
        nodes.filterIsInstance<RikkaNode.ElementNode>().single { it.name == name }

    private fun prop(
        node: RikkaNode.ElementNode,
        name: String,
        surface: RikkaUiSurface,
        scope: RikkaUiExpr.RikkaScope,
    ): Any? = RikkaUiVisibility.resolveProp(node, name, surface, scope).second

    @Test
    fun `hidden tabs steps list items and row children leave selection numbering and layout`() {
        val source = """
            <state showA={false} />
            <Tabs>
              <Tab show={showA} value="a" label="A"><text>hidden tab body</text></Tab>
              <Tab value="b" label="B"><text>visible tab body</text></Tab>
            </Tabs>
            <Steps>
              <Step show={false} title="hidden step" />
              <Step title="visible step" />
            </Steps>
            <list marker="number">
              <list-item show={showA}>hidden item</list-item>
              <list-item>visible item</list-item>
            </list>
            <row>
              <text show={false}>hidden row text</text>
              <text>left</text>
              <badge show={true}>right</badge>
            </row>
        """.trimIndent()
        val doc = RikkaUiParser.parse(source)
        val surface = RikkaUiSurface()
        surface.update(doc)

        fun visibleTabs(): List<Any?> {
            val tabs = element(expanded(surface, doc), "Tabs")
            return flattenVisibleFlowEntries(tabs.children, surface, surface.rootScope, false).map { (n, scope) ->
                prop(n as RikkaNode.ElementNode, "value", surface, scope)
            }
        }
        fun visibleSteps(): List<Any?> {
            val steps = element(expanded(surface, doc), "Steps")
            return flattenVisibleFlowEntries(steps.children, surface, surface.rootScope, false)
                .filter { (n, _) -> n is RikkaNode.ElementNode && n.name == "Step" }
                .map { (n, scope) -> prop(n as RikkaNode.ElementNode, "title", surface, scope) }
        }
        fun visibleListItems(): List<RikkaNode.ElementNode> {
            val list = element(expanded(surface, doc), "list")
            return flattenVisibleFlowEntries(list.children, surface, surface.rootScope, false)
                .map { it.first }
                .filterIsInstance<RikkaNode.ElementNode>()
                .filter { it.name == "list-item" }
        }

        assertEquals(listOf("b"), visibleTabs())
        assertEquals(listOf("visible step"), visibleSteps())
        assertEquals(1, visibleListItems().size)

        val row = element(expanded(surface, doc), "row")
        val rowEntries = flattenVisibleFlowEntries(row.children, surface, surface.rootScope, true)
        assertEquals(2, rowEntries.size)
        assertFalse(rowEntries.any { (n, scope) -> collectPlainText(listOf(n), surface, scope).contains("hidden") })

        surface.set("showA", 1.0)
        val expandedAgain = expanded(surface, doc)
        val tabsAgain = element(expandedAgain, "Tabs")
        assertEquals(
            listOf("a", "b"),
            flattenVisibleFlowEntries(tabsAgain.children, surface, surface.rootScope, false).map { (n, scope) ->
                prop(n as RikkaNode.ElementNode, "value", surface, scope)
            },
        )
        assertEquals(2, visibleListItems().size)
    }

    @Test
    fun `template instance and slot show attrs stay live after expansion`() {
        val doc = RikkaUiParser.parse(
            """
            <state open={false} />
            <define name="Panel"><slot show={open} /></define>
            <Panel><text>slot content</text></Panel>
            """.trimIndent()
        )
        val surface = RikkaUiSurface()
        surface.update(doc)
        fun slotEntries(): List<RikkaNode> = flattenVisibleFlowEntries(
            expanded(surface, doc), surface, surface.rootScope, false,
        ).map { it.first }

        assertTrue(slotEntries().isEmpty())
        surface.set("open", 1.0)
        val shown = slotEntries()
        assertEquals(1, shown.size)
        assertTrue(shown.single() is RikkaNode.ElementNode)
        assertEquals("slot content", collectPlainText(listOf(shown.single()), surface, surface.rootScope))

        val templateDoc = RikkaUiParser.parse(
            """
            <state open={false} />
            <define name="CardTemplate"><card><text>inside</text></card></define>
            <CardTemplate show={open} />
            """.trimIndent()
        )
        val templateSurface = RikkaUiSurface()
        templateSurface.update(templateDoc)
        fun templateEntries(): List<RikkaNode> = flattenVisibleFlowEntries(
            expanded(templateSurface, templateDoc), templateSurface, templateSurface.rootScope, false,
        ).map { it.first }

        assertTrue(templateEntries().isEmpty())
        templateSurface.set("open", 1.0)
        val templateShown = templateEntries()
        assertEquals(1, templateShown.size)
        assertEquals("card", (templateShown.single() as RikkaNode.ElementNode).name)
    }

    @Test
    fun `each empty branch respects show and hidden grid cells do not consume slots`() {
        val doc = RikkaUiParser.parse(
            """
            <state showEmpty={false} showHidden={false} />
            <row>
              {#each [] as item}
                <text>{item}</text>
              {:else}
                <text show={showEmpty}>empty hidden</text>
                <text>empty visible</text>
              {/each}
            </row>
            <grid columns={3}>
              <grid-item show={showHidden} span={2}><text>hidden cell</text></grid-item>
              <grid-item span={2}><text>span two</text></grid-item>
              <grid-item><text>span one</text></grid-item>
            </grid>
            """.trimIndent()
        )
        val surface = RikkaUiSurface()
        surface.update(doc)
        val expandedNodes = expanded(surface, doc)
        val row = element(expandedNodes, "row")
        val rowEntries = flattenVisibleFlowEntries(row.children, surface, surface.rootScope, false)
        assertEquals(1, rowEntries.size)
        assertTrue(collectPlainText(row.children, surface, surface.rootScope).contains("empty visible"))
        assertFalse(collectPlainText(row.children, surface, surface.rootScope).contains("empty hidden"))

        val grid = element(expandedNodes, "grid")
        val cells = collectVisibleGridCells(grid.children, surface, surface.rootScope)
        assertEquals(2, cells.size)
        val spans = cells.map { (node, scope) ->
            resolveGridCellSpan(node, surface, scope, 3)
        }
        assertEquals(listOf(2, 1), spans)
        val rows = RikkaUiLayoutPlanner.planGridRows(spans, 3)
        assertEquals(1, rows.size)
        assertEquals(3, rows.single().occupiedColumns)

        surface.set("showHidden", 1.0)
        val gridAgain = element(expanded(surface, doc), "grid")
        val cellsAgain = collectVisibleGridCells(gridAgain.children, surface, surface.rootScope)
        assertEquals(3, cellsAgain.size)
        val spansAgain = cellsAgain.map { (node, scope) ->
            resolveGridCellSpan(node, surface, scope, 3)
        }
        assertEquals(listOf(2, 2, 1), spansAgain)
        val rowsAgain = RikkaUiLayoutPlanner.planGridRows(spansAgain, 3)
        assertEquals(2, rowsAgain.size)
        assertEquals(2, rowsAgain[0].occupiedColumns)
        assertEquals(3, rowsAgain[1].occupiedColumns)
    }

    @Test
    fun `grid spans across any column count without overflowing row geometry`() {
        assertEquals(1, RikkaUiLayoutPlanner.normalizeGridSpan(Double.NaN, 3))
        assertEquals(1, RikkaUiLayoutPlanner.normalizeGridSpan(Double.POSITIVE_INFINITY, 3))
        assertEquals(1, RikkaUiLayoutPlanner.normalizeGridSpan(-2.0, 3))
        assertEquals(3, RikkaUiLayoutPlanner.normalizeGridSpan(99.0, 3))
        assertEquals(2, RikkaUiLayoutPlanner.normalizeGridSpan(2.0, 3))

        val threeCols = RikkaUiLayoutPlanner.planGridRows(listOf(1, 2), 3)
        assertEquals(1, threeCols.size)
        assertEquals(listOf(0, 1), threeCols[0].placements.map { it.startColumn })
        assertEquals(listOf(1, 2), threeCols[0].placements.map { it.span })
        assertEquals(3, threeCols[0].occupiedColumns)

        val wraps = RikkaUiLayoutPlanner.planGridRows(listOf(2, 2), 3)
        assertEquals(2, wraps.size)
        assertEquals(listOf(0), wraps[0].placements.map { it.startColumn })
        assertEquals(listOf(0), wraps[1].placements.map { it.startColumn })
        assertEquals(2, wraps[0].placements.single().span)
        assertEquals(2, wraps[1].placements.single().span)

        val fourCols = RikkaUiLayoutPlanner.planGridRows(listOf(2, 1, 2), 4)
        assertEquals(2, fourCols.size)
        assertEquals(listOf(0, 2), fourCols[0].placements.map { it.startColumn })
        assertEquals(3, fourCols[0].occupiedColumns)
        assertEquals(listOf(0), fourCols[1].placements.map { it.startColumn })

        val fullSpan = RikkaUiLayoutPlanner.planGridRows(listOf(5, 1, 1), 2)
        assertEquals(2, fullSpan.size)
        assertEquals(GridCellPlacement(0, 0, 2), fullSpan[0].placements.single())
        assertEquals(2, fullSpan[1].occupiedColumns)

        val singleCol = RikkaUiLayoutPlanner.planGridRows(listOf(1, 2), 1)
        assertEquals(2, singleCol.size)
        assertTrue(singleCol.all { it.occupiedColumns == 1 && it.placements.single().span == 1 })

        val widths = RikkaUiLayoutPlanner.gridColumnWidthsPx(300, 10, 3)
        assertEquals(listOf(94, 93, 93), widths.toList())
        assertEquals(197, RikkaUiLayoutPlanner.gridSpanWidthPx(widths, 10, 0, 2))
        assertEquals(300, widths.sum() + 10 * 2)
        val oddWidths = RikkaUiLayoutPlanner.gridColumnWidthsPx(301, 10, 3)
        assertEquals(301, oddWidths.sum() + 10 * 2)
        val narrowWidths = RikkaUiLayoutPlanner.gridColumnWidthsPx(170, 10, 2)
        assertEquals(170, narrowWidths.sum() + 10)
        assertEquals(170, RikkaUiLayoutPlanner.gridSpanWidthPx(narrowWidths, 10, 0, 2))
    }

    @Test
    fun `hidden svg nodes do not draw hit test or contribute text`() {
        val doc = RikkaUiParser.parse(
            """
            <state on={false} />
            <svg viewBox="0 0 100 100">
              <rect x="0" y="0" width="20" height="20" show={on} on:click={toast('a')} />
              <rect x="25" y="0" width="20" height="20" on:click={toast('b')} />
              <g show={false}>
                <circle cx="50" cy="50" r="10" on:click={toast('c')} />
                <rect x="60" y="0" width="10" height="10" on:click={toast('c2')} />
              </g>
              <g show={true}>
                <rect x="70" y="0" width="20" height="20" on:click={toast('d')} />
              </g>
            </svg>
            <svg viewBox="0 0 100 100">
              <text x="10" y="20"><tspan show={false}>secret</tspan><tspan>shown</tspan></text>
            </svg>
            """.trimIndent()
        )
        val surface = RikkaUiSurface()
        surface.update(doc)
        val svgs = doc.children.filterIsInstance<RikkaNode.ElementNode>().filter { it.name == "svg" }
        assertEquals(2, svgs.size)
        val hitRegions = mutableListOf<SvgHitRegion>()
        collectHitRegions(svgs[0].children, surface, surface.rootScope, 0f, 0f, hitRegions)
        assertEquals(2, hitRegions.size)
        assertEquals(25f, hitRegions[0].rect.left, 0f)
        assertEquals(70f, hitRegions[1].rect.left, 0f)

        surface.set("on", 1.0)
        hitRegions.clear()
        collectHitRegions(svgs[0].children, surface, surface.rootScope, 0f, 0f, hitRegions)
        assertEquals(3, hitRegions.size)

        assertEquals("shown", collectSvgText(svgs[1].children, surface, surface.rootScope).trim())
        val nestedText = svgs[1].children.filterIsInstance<RikkaNode.ElementNode>().single { it.name == "text" }
        assertEquals("shown", collectPlainText(nestedText.children, surface, surface.rootScope))
    }

    @Test
    fun `non finite numeric style expressions fall back to defaults`() {
        val surface = RikkaUiSurface()
        val expressionFailures = listOf(
            "0 / 0",
            "1 / 0",
            "-1 / 0",
            "Math.sqrt(-1)",
            "Number('abc')",
        ).map { surface.evalExpr(RikkaUiExpr.parseExpression(it)) }
        assertTrue(expressionFailures.all { it is Double && !it.isFinite() })

        val cases = expressionFailures + listOf(
            "NaN", "Infinity", "-Infinity", Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
        )
        for (value in cases) {
            assertEquals(8f, spacingDp(value, 8.dp).value, 0f)
            assertEquals(14f, spacingDp(value, 14.dp).value, 0f)
            assertEquals(16f, RikkaUiIcons.resolveSizeDp(value).value, 0f)
        }
        assertNull(parseFiniteStyleFloat("NaN"))
        assertNull(parseFiniteStyleFloat(Double.POSITIVE_INFINITY))
        assertEquals(2.5f, parseFiniteStyleFloat("2.5")!!, 0f)

        assertEquals(0f, spacingDp(0, 8.dp).value, 0f)
        assertEquals(8f, spacingDp(2, 5.dp).value, 0f)
        assertEquals(8f, spacingDp("2", 5.dp).value, 0f)
        assertEquals(12f, spacingDp("md", 5.dp).value, 0f)
        assertEquals(36f, spacingDp(100, 5.dp).value, 0f)
        assertEquals(16f, RikkaUiIcons.resolveSizeDp("md").value, 0f)
        assertEquals(22f, RikkaUiIcons.resolveSizeDp("lg").value, 0f)
        assertEquals(22f, RikkaUiIcons.resolveSizeDp(22.0).value, 0f)
        assertEquals(64f, RikkaUiIcons.resolveSizeDp(100.0).value, 0f)
        assertEquals(10f, RikkaUiIcons.resolveSizeDp(1.0).value, 0f)
    }

    @Test
    fun `plain text collection skips hidden nested elements`() {
        val doc = RikkaUiParser.parse(
            """<text>visible<text show={false}>hidden</text><badge show={true}>ok</badge></text>"""
        )
        val surface = RikkaUiSurface()
        surface.update(doc)
        val root = doc.children.single() as RikkaNode.ElementNode
        assertEquals("visibleok", collectPlainText(root.children, surface, surface.rootScope))
    }
}
