package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class RikkaUiSvgCanvasTest {
    private fun palette() = SvgPalette(
        background = Color(0xFF000000),
        surface = Color(0xFF111111),
        foreground = Color(0xFFFFFFFF),
        muted = Color(0xFF888888),
        mutedForeground = Color(0xFFAAAAAA),
        border = Color(0xFF555555),
        primary = Color(0xFF3366FF),
        accent = Color(0xFF00CCCC),
        success = Color(0xFF22CC55),
        warning = Color(0xFFCCAA00),
        danger = Color(0xFFCC3333),
        info = Color(0xFFAA33CC),
        chartColors = listOf(
            Color(0xFFEF4444),
            Color(0xFF22C55E),
            Color(0xFF3B82F6),
            Color(0xFFF59E0B),
            Color(0xFF8B5CF6),
            Color(0xFFEC4899),
        ),
    )

    private fun findSvg(nodes: List<RikkaNode>): RikkaNode.ElementNode? {
        for (node in nodes) {
            when (node) {
                is RikkaNode.ElementNode -> {
                    if (node.name == "svg") return node
                    findSvg(node.children)?.let { return it }
                }
                is RikkaNode.Scoped -> findSvg(node.children)?.let { return it }
                else -> {}
            }
        }
        return null
    }

    private fun expandedSvg(source: String): Pair<RikkaNode.ElementNode, RikkaUiSurface> {
        val doc = RikkaUiParser.parse(source)
        val surface = RikkaUiSurface()
        surface.update(doc)
        val expanded = RikkaUiExpansion(surface).expand(doc.children) ?: error("SVG expansion failed")
        val svg = findSvg(expanded) ?: error("No SVG node found")
        return svg to surface
    }

    private fun collectHits(source: String): Pair<List<SvgHitRegion>, RikkaUiSurface> {
        val (svg, surface) = expandedSvg(source)
        val out = mutableListOf<SvgHitRegion>()
        collectSvgHitRegions(svg.children, surface, surface.rootScope, out)
        return out to surface
    }

    @Test
    fun `collects gradients through if each const and nested definition containers`() {
        val source = """
            <state show={true} hue="accent" />
            <svg viewBox="0 0 100 100">
              {#if show}
                <defs>
                  <linearGradient id="ifGrad">
                    <stop offset="0%" stop-color="red" />
                    <stop offset="100%" stop-color="blue" />
                  </linearGradient>
                </defs>
              {/if}
              {@const loopHue = hue}
              {#each ["green", "yellow"] as color, i}
                <radialGradient id={"eachGrad" + i}>
                  <stop offset="0%" stop-color={color} />
                  <stop offset="100%" stop-color={loopHue} />
                </radialGradient>
              {/each}
              <clipPath id="clip">
                <linearGradient id="nestedGrad">
                  <stop offset="0" stop-color="white" />
                  <stop offset="1" stop-color="black" />
                </linearGradient>
              </clipPath>
              <rect x="0" y="0" width="10" height="10" fill="url(#ifGrad)" stroke="url(#eachGrad0)" />
            </svg>
        """.trimIndent()
        val (svg, surface) = expandedSvg(source)
        val colors = palette()
        val defs = collectSvgGradients(svg.children, surface, surface.rootScope, colors)

        assertNotNull(defs["ifGrad"])
        assertNotNull(defs["eachGrad0"])
        assertNotNull(defs["eachGrad1"])
        assertNotNull(defs["nestedGrad"])
        assertTrue(defs["eachGrad0"]!!.isRadial)
        assertEquals(resolveSvgColor("green", colors), defs["eachGrad0"]!!.stops[0].second)
        assertEquals(resolveSvgColor("accent", colors), defs["eachGrad0"]!!.stops[1].second)
        assertEquals(resolveSvgColor("yellow", colors), defs["eachGrad1"]!!.stops[0].second)

        val bounds = Rect(0f, 0f, 20f, 10f)
        assertNotNull(resolveSvgPaintBrush("url(#ifGrad)", bounds, 1f, colors, defs))
        assertNotNull(resolveSvgPaintBrush("url('#nestedGrad')", bounds, 1f, colors, defs))
        assertNotNull(resolveSvgStrokePaint(SvgStyleState(stroke = "url(#eachGrad0)"), bounds, colors, defs))
        assertNull(resolveSvgStrokePaint(SvgStyleState(stroke = "url(#missing)"), bounds, colors, defs))
    }

    @Test
    fun `duplicate gradient ids keep first valid definition in document order`() {
        val source = """
            <svg viewBox="0 0 100 100">
              <defs>
                <linearGradient id="dup">
                  <stop offset="0" stop-color="red" />
                  <stop offset="1" stop-color="green" />
                </linearGradient>
                <linearGradient id="dup">
                  <stop offset="0" stop-color="blue" />
                  <stop offset="1" stop-color="yellow" />
                </linearGradient>
              </defs>
              <rect x="0" y="0" width="10" height="10" fill="url(#dup)" />
            </svg>
        """.trimIndent()
        val (svg, surface) = expandedSvg(source)
        val colors = palette()
        val defs = collectSvgGradients(svg.children, surface, surface.rootScope, colors)

        assertEquals(1, defs.size)
        assertEquals(resolveSvgColor("red", colors), defs["dup"]!!.stops[0].second)
        assertEquals(resolveSvgColor("green", colors), defs["dup"]!!.stops[1].second)
    }

    @Test
    fun `transform affine composes translate rotate and scale in draw order`() {
        val matrix = parseSvgTransformAffine("translate(10 20) rotate(90) scale(2)")
        val point = matrix.map(1f, 0f)
        assertEquals(10f, point.x, 1e-3f)
        assertEquals(22f, point.y, 1e-3f)
    }

    @Test
    fun `hit regions follow rotate and scale transforms`() {
        val (regions, surface) = collectHits(
            """
                <state n={0} />
                <svg viewBox="0 0 200 200">
                  <rect x="0" y="0" width="20" height="10" transform="translate(100 50) rotate(90)" on:click={n++} />
                </svg>
            """.trimIndent(),
        )
        assertEquals(1, regions.size)
        val region = regions.single()
        assertTrue(region.contains(Offset(95f, 55f)))
        assertTrue(region.contains(Offset(95f, 60f)))
        assertFalse(region.contains(Offset(110f, 55f)))
        assertFalse(region.contains(Offset(95f, 75f)))
        region.onClick()
        assertEquals(1.0, surface.get("n"))

        val (scaled, scaleSurface) = collectHits(
            """
                <state n={0} />
                <svg viewBox="0 0 200 200">
                  <rect x="0" y="0" width="10" height="10" transform="translate(20 20) scale(2)" on:click={n++} />
                </svg>
            """.trimIndent(),
        )
        val scaledRegion = scaled.single()
        assertTrue(scaledRegion.contains(Offset(25f, 25f)))
        assertTrue(scaledRegion.contains(Offset(39f, 39f)))
        assertFalse(scaledRegion.contains(Offset(15f, 25f)))
        assertFalse(scaledRegion.contains(Offset(45f, 25f)))
        scaledRegion.onClick()
        assertEquals(1.0, scaleSurface.get("n"))
    }

    @Test
    fun `group hit regions inherit nested transforms and child handlers win`() {
        val (regions, surface) = collectHits(
            """
                <state a={0} b={0} />
                <svg viewBox="0 0 200 200">
                  <g on:click={a++} transform="translate(50 50) rotate(90)">
                    <g transform="scale(2)">
                      <rect x="0" y="0" width="10" height="10" on:click={b++} />
                      <rect x="20" y="0" width="5" height="5" />
                    </g>
                  </g>
                </svg>
            """.trimIndent(),
        )
        assertEquals(2, regions.size)
        val childHit = regions.asReversed().first { it.contains(Offset(40f, 60f)) }
        childHit.onClick()
        assertEquals(0.0, surface.get("a"))
        assertEquals(1.0, surface.get("b"))

        val groupHit = regions.asReversed().first { it.contains(Offset(45f, 95f)) }
        groupHit.onClick()
        assertEquals(1.0, surface.get("a"))
        assertEquals(1.0, surface.get("b"))
    }

    @Test
    fun `text hit regions respect inherited anchor and font size`() {
        val (regions, surface) = collectHits(
            """
                <state n={0} />
                <svg viewBox="0 0 200 200">
                  <g font-size="20" text-anchor="end">
                    <text x="100" y="100" on:click={n++}>ABCDE</text>
                  </g>
                </svg>
            """.trimIndent(),
        )
        val region = regions.single()
        assertTrue(region.contains(Offset(90f, 95f)))
        assertTrue(region.contains(Offset(50f, 95f)))
        assertFalse(region.contains(Offset(110f, 95f)))
        region.onClick()
        assertEquals(1.0, surface.get("n"))
    }

    @Test
    fun `hit regions traverse conditional scopes`() {
        val (regions, surface) = collectHits(
            """
                <state show={true} n={0} />
                <svg viewBox="0 0 100 100">
                  {#if show}
                    <circle cx="30" cy="30" r="12" on:click={n++} />
                  {/if}
                </svg>
            """.trimIndent(),
        )
        val region = regions.single()
        assertTrue(region.contains(Offset(30f, 30f)))
        assertFalse(region.contains(Offset(70f, 70f)))
        region.onClick()
        assertEquals(1.0, surface.get("n"))
    }

    @Test
    fun `path hit regions follow transforms`() {
        val (regions, surface) = collectHits(
            """
                <state n={0} />
                <svg viewBox="0 0 100 100">
                  <path d="M0 0 L20 0 L20 20 L0 20 Z" transform="rotate(90)" on:click={n++} />
                </svg>
            """.trimIndent(),
        )
        val region = regions.single()
        assertTrue(region.contains(Offset(-5f, 10f)))
        assertFalse(region.contains(Offset(5f, 10f)))
        region.onClick()
        assertEquals(1.0, surface.get("n"))
    }

    @Test
    fun `clock revision updates svg visibility gradients and hit regions`() {
        val doc = RikkaUiParser.parse(
            """
                <query source="clock" into="now" refresh="minute" />
                <svg viewBox="0 0 100 100">
                  <defs>
                    <linearGradient id="clockGrad" show={now.time === "07:03"}>
                      <stop offset="0" stop-color="red" />
                      <stop offset="1" stop-color="blue" />
                    </linearGradient>
                  </defs>
                  <rect x="10" y="10" width="20" height="20" show={now.time === "07:03"} fill="url(#clockGrad)" on:click={toast("hit")} />
                </svg>
            """.trimIndent(),
        )
        val surface = RikkaUiSurface()
        surface.update(doc)
        val svg = doc.children.filterIsInstance<RikkaNode.ElementNode>().single { it.name == "svg" }
        val colors = palette()

        assertEquals(0, surface.clockRevision)
        assertNull(collectSvgGradients(svg.children, surface, surface.rootScope, colors)["clockGrad"])
        val beforeHits = mutableListOf<SvgHitRegion>()
        collectSvgHitRegions(svg.children, surface, surface.rootScope, beforeHits)
        assertTrue(beforeHits.isEmpty())

        surface.refreshClocks(ZonedDateTime.parse("2026-12-28T07:03:00+08:00[Asia/Shanghai]"))
        assertEquals(1, surface.clockRevision)
        assertEquals(0, surface.version.intValue)
        assertNotNull(collectSvgGradients(svg.children, surface, surface.rootScope, colors)["clockGrad"])
        val afterHits = mutableListOf<SvgHitRegion>()
        collectSvgHitRegions(svg.children, surface, surface.rootScope, afterHits)
        val region = afterHits.single()
        assertTrue(region.contains(Offset(15f, 15f)))
        assertFalse(region.contains(Offset(50f, 50f)))

        surface.refreshClocks(ZonedDateTime.parse("2026-12-28T07:04:00+08:00[Asia/Shanghai]"))
        assertEquals(2, surface.clockRevision)
        assertNull(collectSvgGradients(svg.children, surface, surface.rootScope, colors)["clockGrad"])
        val afterTickHits = mutableListOf<SvgHitRegion>()
        collectSvgHitRegions(svg.children, surface, surface.rootScope, afterTickHits)
        assertTrue(afterTickHits.isEmpty())
    }

    @Test
    fun `tap coordinates map through viewBox origin and scale`() {
        val mapped = svgPointFromTap(
            tapX = 100f,
            tapY = 50f,
            viewBoxX = 10f,
            viewBoxY = 20f,
            viewBoxWidth = 100f,
            viewBoxHeight = 50f,
            canvasWidth = 200f,
            canvasHeight = 100f,
        )
        assertEquals(60f, mapped.x, 1e-4f)
        assertEquals(45f, mapped.y, 1e-4f)
        val zero = svgPointFromTap(5f, 5f, 0f, 0f, 10f, 10f, 0f, 0f)
        assertTrue(zero.x.isFinite())
        assertTrue(zero.y.isFinite())
    }
}
