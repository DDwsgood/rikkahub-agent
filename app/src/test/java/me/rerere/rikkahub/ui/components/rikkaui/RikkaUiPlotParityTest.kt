package me.rerere.rikkahub.ui.components.rikkaui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp

class RikkaUiPlotParityTest {
    private fun evalExpr(src: String, surface: RikkaUiSurface = RikkaUiSurface()): Any? =
        surface.evalExpr(RikkaUiExpr.parseExpression(src))

    private fun pureArrow(src: String): RikkaUiExpr.PureArrow =
        evalExpr(src) as RikkaUiExpr.PureArrow

    @Test
    fun `ticksFor generates nice linear steps, 2_5 steps, true minus and minor ticks`() {
        val t1 = ticksFor(PlotRange(0.0, 10.0), PlotAxisSpec(), 5)
        assertEquals(listOf("0", "2", "4", "6", "8", "10"), t1.major.map { it.label })
        assertEquals(15, t1.minor.size)

        val t25 = ticksFor(PlotRange(0.0, 10.0), PlotAxisSpec(tickCount = 4), 5)
        assertEquals(listOf("0", "2.5", "5", "7.5", "10"), t25.major.map { it.label })

        val tNeg = ticksFor(PlotRange(-4.0, 4.0), PlotAxisSpec(), 4)
        assertEquals(listOf("−4", "−2", "0", "2", "4"), tNeg.major.map { it.label })
    }

    @Test
    fun `ticksFor supports pi multiples up to denominator 12`() {
        val piAxis = PlotAxisSpec(format = "pi")
        val tPi = ticksFor(PlotRange(0.0, PI), piAxis, 6)
        assertEquals(listOf("0", "π/6", "π/3", "π/2", "2π/3", "5π/6", "π"), tPi.major.map { it.label })

        val tTwelfth = ticksFor(PlotRange(-PI / 6.0, PI / 6.0), piAxis, 4)
        assertEquals(listOf("−π/6", "−π/12", "0", "π/12", "π/6"), tTwelfth.major.map { it.label })
    }

    @Test
    fun `ticksFor generates log-decade major ticks and 2 to 9 minor ticks`() {
        val logTicks = ticksFor(PlotRange(0.01, 1000.0, log = true), PlotAxisSpec(log = true), 6)
        assertEquals(listOf("10⁻²", "10⁻¹", "1", "10", "100", "1000"), logTicks.major.map { it.label })
        assertEquals(40, logTicks.minor.size)
        assertTrue(logTicks.minor.any { abs(it.value - 2.0) < 1e-9 })
        assertTrue(logTicks.minor.any { abs(it.value - 900.0) < 1e-6 })

        val wideLog = ticksFor(PlotRange(1e-4, 1e8, log = true), PlotAxisSpec(log = true), 4)
        assertTrue(wideLog.major.size in 3..6)
    }

    @Test
    fun `ticksFor honors custom ticks and falls back to formatted values`() {
        val axis = PlotAxisSpec(
            format = "auto",
            customTicks = listOf(
                PlotTick(0.0, "起点"),
                PlotTick(5.0, ""),
                PlotTick(99.0, "out"),
            ),
        )
        val ticks = ticksFor(PlotRange(0.0, 10.0), axis, 5)
        assertEquals(listOf(0.0, 5.0), ticks.major.map { it.value })
        assertEquals(listOf("起点", "5"), ticks.major.map { it.label })
        assertTrue(ticks.minor.isEmpty())
    }

    @Test
    fun `aspect equal enforces 1 to 1 pixel scale and resamples expanded x range`() {
        // Tall y range on wide plot -> expands xr and resamples curve
        val tall = buildPlot(
            props = mapOf(
                "fn" to pureArrow("x => 2 * x"),
                "domain" to listOf(-1.0, 1.0),
                "aspect" to "equal",
            ),
            plotW = 400.0,
            plotH = 200.0,
        )!!
        val kxTall = (tall.x.high - tall.x.low) / 400.0
        val kyTall = (tall.y.high - tall.y.low) / 200.0
        assertEquals(kyTall, kxTall, 1e-6)
        assertTrue("xr must expand beyond [-1, 1]", tall.x.low < -3.0 && tall.x.high > 3.0)
        val curvePts = tall.lines.single().points
        assertEquals(tall.x.low, curvePts.first().x, 1e-6)
        assertEquals(tall.x.high, curvePts.last().x, 1e-6)

        // Wide x range on plot -> expands yr
        val wide = buildPlot(
            props = mapOf(
                "fn" to pureArrow("x => 0.1 * x"),
                "domain" to listOf(-10.0, 10.0),
                "aspect" to "equal",
            ),
            plotW = 400.0,
            plotH = 200.0,
        )!!
        val kxWide = (wide.x.high - wide.x.low) / 400.0
        val kyWide = (wide.y.high - wide.y.low) / 200.0
        assertEquals(kxWide, kyWide, 1e-6)
        assertTrue("yr must expand to match 1:1 pixel scale", wide.y.high - wide.y.low > 9.9)
    }

    @Test
    fun `bars and step series modes support barFloor, x padding, log padding and legacy auto mode`() {
        val bars = buildPlot(
            mapOf(
                "series" to listOf(
                    mapOf(
                        "label" to "A",
                        "mode" to "bars",
                        "data" to listOf(listOf(1.0, 2.0), listOf(2.0, 4.0), listOf(3.0, 3.0)),
                    ),
                ),
            ),
        )!!
        assertEquals("bars", bars.lines.single().mode)
        assertEquals(0.0, bars.y.low, 1e-9)
        assertTrue(bars.x.low < 1.0 && bars.x.high > 3.0)

        val step = buildPlot(
            mapOf(
                "series" to listOf(
                    mapOf(
                        "label" to "S",
                        "mode" to "step",
                        "data" to listOf(listOf(0.0, 1.0), listOf(1.0, 3.0), listOf(2.0, 2.0)),
                    ),
                ),
            ),
        )!!
        assertEquals("step", step.lines.single().mode)
        assertEquals(-0.08, step.x.low, 1e-6)
        assertEquals(2.08, step.x.high, 1e-6)

        val logSeries = buildPlot(
            mapOf(
                "xScale" to "log",
                "series" to listOf(
                    mapOf("data" to listOf(listOf(1.0, 2.0), listOf(100.0, 5.0))),
                ),
            ),
        )!!
        assertEquals(1.0 / 1.15, logSeries.x.low, 1e-6)
        assertEquals(100.0 * 1.15, logSeries.x.high, 1e-6)

        val legacySmall = buildPlot(mapOf("data" to listOf(listOf(0.0, 1.0), listOf(1.0, 2.0))))!!
        assertEquals("both", legacySmall.lines.single().mode)
        val legacyFit = buildPlot(mapOf("data" to listOf(listOf(0.0, 1.0), listOf(1.0, 2.0)), "fit" to "linear"))!!
        assertEquals("points", legacyFit.lines.single().mode)
        val legacyLarge = buildPlot(mapOf("data" to (0..50).map { listOf(it.toDouble(), it.toDouble()) }))!!
        assertEquals("line", legacyLarge.lines.single().mode)
    }

    @Test
    fun `uniform grid pole y-range prevents pole approach samples from blowing up y bounds`() {
        val model = buildPlot(
            mapOf(
                "fn" to pureArrow("x => 1 / (x - 0.001)"),
                "domain" to listOf(-2.0, 2.0),
            ),
        )!!
        val line = model.lines.single()
        assertTrue("Pole must be detected", line.poles.isNotEmpty())
        assertEquals(161, line.grid.size)
        assertTrue("y.high should stay compact using uniform grid quantiles (was ${model.y.high})", model.y.high < 15.0)
        assertTrue("y.low should stay compact using uniform grid quantiles (was ${model.y.low})", model.y.low > -15.0)
    }

    @Test
    fun `auto y-range includes explicit reference lines y and key points y`() {
        val model = buildPlot(
            mapOf(
                "fn" to pureArrow("x => Math.sin(x)"),
                "domain" to listOf(0.0, 6.0),
                "lines" to listOf(mapOf("y" to 5.0, "label" to "ceiling")),
                "points" to listOf(mapOf("x" to 1.0, "y" to -4.0, "label" to "floor", "showValue" to true, "style" to "hollow")),
            ),
        )!!
        assertTrue(model.y.high >= 5.0)
        assertTrue(model.y.low <= -4.0)
        val kp = model.keyPoints.single()
        assertEquals("open", kp.marker)
        assertTrue(kp.showValue)
    }

    @Test
    fun `curved guide lines fn, explicit asymptote kind, auto equation labels and line styles work`() {
        val model = buildPlot(
            mapOf(
                "fn" to pureArrow("x => Math.sin(x)"),
                "domain" to listOf(-2.0, 2.0),
                "asymptotes" to listOf(
                    mapOf("x" to 1.5),
                    mapOf("slope" to 1.0, "intercept" to -2.0, "line" to "thick"),
                ),
                "lines" to listOf(
                    mapOf("fn" to pureArrow("x => x * x"), "line" to "dotted", "label" to "envelope"),
                ),
            ),
        )!!
        val asymX = model.guides.first { it.x != null }
        assertEquals("asymptote", asymX.kind)
        assertEquals("x = 1.5", asymX.label)
        assertEquals("dashed", asymX.lineStyle)

        val asymSlant = model.guides.first { it.slope != null }
        assertEquals("asymptote", asymSlant.kind)
        assertEquals("y = x − 2", asymSlant.label)
        assertEquals("thick", asymSlant.lineStyle)

        val curvedGuide = model.guides.first { it.points != null }
        assertEquals("ref", curvedGuide.kind)
        assertEquals("dotted", curvedGuide.lineStyle)
        assertEquals("envelope", curvedGuide.label)
        assertTrue(curvedGuide.points!!.size >= 161)
        assertEquals(4.0, curvedGuide.points!!.last().y!!, 1e-6)
    }

    @Test
    fun `coinciding auto features merge into autoExtra and inflections promote diamond marker`() {
        val quad = buildPlot(
            mapOf(
                "fn" to pureArrow("x => x * x"),
                "domain" to listOf(-2.0, 2.0),
                "features" to listOf("roots", "intercepts", "extrema"),
            ),
        )!!
        assertEquals(1, quad.keyPoints.size)
        val origin = quad.keyPoints.single()
        assertEquals(0.0, origin.x, 1e-4)
        assertEquals("root", origin.autoKind)
        assertTrue("intercept" in origin.autoExtra)
        assertTrue("min" in origin.autoExtra)
        assertTrue(origin.showValue)

        val cubic = buildPlot(
            mapOf(
                "fn" to pureArrow("x => x * x * x"),
                "domain" to listOf(-2.0, 2.0),
                "features" to listOf("roots", "inflections"),
            ),
        )!!
        assertEquals(1, cubic.keyPoints.size)
        val infl = cubic.keyPoints.single()
        assertEquals("root", infl.autoKind)
        assertTrue("inflection" in infl.autoExtra)
        assertEquals("diamond", infl.marker)
    }

    @Test
    fun `probe enforces ownDomain guard and computes accurate tangent slope`() {
        val model = buildPlot(
            mapOf(
                "functions" to listOf(
                    mapOf("fn" to pureArrow("x => x * x"), "domain" to listOf(0.0, 2.0)),
                ),
                "domain" to listOf(-2.0, 2.0),
            ),
        )!!
        val outRow = probePlotAt(model, -1.0).single()
        assertNull("Probe outside ownDomain must return null y", outRow.y)
        assertNull("Slope outside ownDomain must return null", slopePlotAt(outRow.line, model, -1.0))

        val inRow = probePlotAt(model, 1.5).single()
        assertEquals(2.25, inRow.y!!, 1e-9)
        val slope = slopePlotAt(inRow.line, model, 1.5)!!
        assertEquals(3.0, slope, 1e-4)
    }

    @Test
    fun `parsePlotMathRuns parses TeX frac, sqrt, Greek symbols and nested superscripts and subscripts`() {
        assertEquals("(x+1)/2", plainPlotMath("""\frac{x+1}{2}"""))
        assertEquals("√(x+1)", plainPlotMath("""\sqrt{x+1}"""))
        assertEquals("√2", plainPlotMath("""\sqrt{2}"""))
        assertEquals("α+β≤∞", plainPlotMath("""\alpha+\beta\le\infty"""))
        assertEquals("sin x + α", plainPlotMath("""\sin x + \alpha"""))

        val gauss = parsePlotMathRuns("e^{-x^2/2}")
        assertEquals(listOf(PlotMathRun("e", 0), PlotMathRun("-x²/2", 1)), gauss)

        val dollar = parsePlotMathRuns("\$x_{10} + y^2\$")
        assertEquals(
            listOf(
                PlotMathRun("x", 0),
                PlotMathRun("10", -1),
                PlotMathRun(" + y", 0),
                PlotMathRun("2", 1),
            ),
            dollar,
        )
    }

    @Test
    fun `plotFormatLabel, regression formulas and default curve labels match lab formatting`() {
        assertEquals("−3.5", plotFormatLabel(-3.5))
        assertEquals("10⁵", plotFormatLabel(1e5))
        assertEquals("−2.5×10⁵", plotFormatLabel(-2.5e5))
        assertEquals("5×10⁻⁴", plotFormatLabel(5e-4))
        assertEquals("π/12", plotFormatLabel(PI / 12.0, "pi"))
        assertEquals("−5π/8", plotFormatLabel(-5.0 * PI / 8.0, "pi"))
        assertEquals("48π", plotFormatLabel(48.0 * PI, "pi"))
        assertEquals("12.5%", plotFormatLabel(0.125, "percent"))
        assertEquals("—", plotFormatLabel(Double.NaN))

        val negLinear = buildPlot(
            mapOf(
                "series" to listOf(
                    mapOf("fit" to "linear", "data" to listOf(listOf(0.0, -3.0), listOf(1.0, -1.0), listOf(2.0, 1.0))),
                ),
            ),
        )!!
        assertEquals("y = 2x − 3", negLinear.lines.single().fitEq)

        val shiftedExp = buildPlot(
            mapOf(
                "series" to listOf(
                    mapOf(
                        "fit" to "exponential",
                        "data" to listOf(
                            listOf(2020.0, 1.0),
                            listOf(2021.0, exp(0.1)),
                            listOf(2022.0, exp(0.2)),
                            listOf(2023.0, exp(0.3)),
                        ),
                    ),
                ),
            ),
        )!!
        assertEquals("y = e^{0.1(x−2020)}", shiftedExp.lines.single().fitEq)

        val singleUnnamed = buildPlot(mapOf("fn" to pureArrow("x => x")))!!
        assertEquals("", singleUnnamed.lines.single().label)

        val twoUnnamed = buildPlot(
            mapOf("functions" to listOf(pureArrow("x => x"), pureArrow("x => -x"))),
        )!!
        assertEquals(listOf("f₁(x)", "f₂(x)"), twoUnnamed.lines.map { it.label })
    }

    @Test
    fun `refinePlotCurve adds screen-space curvature samples within 420 budget and skips breaks`() {
        val sx = PlotRange(-2.0, 2.0)
        val sy = PlotRange(0.0, 1.1)
        val gauss: (Double) -> Double? = { x -> exp(-40.0 * x * x) }
        val coarse = (0..40).map { i ->
            val x = -2.0 + 4.0 * i / 40.0
            PlotPoint(x, gauss(x))
        }
        val refined = refinePlotCurve(coarse, gauss, sx, sy, 400.0, 240.0)
        assertTrue("Curved Gaussian peak should gain samples", refined.size > coarse.size)
        assertTrue("Added samples must respect 420 budget", refined.size - coarse.size <= 420)
        for (i in 1 until refined.size) {
            assertTrue("Refined points must remain ordered by x", refined[i].x >= refined[i - 1].x)
        }

        val linear: (Double) -> Double? = { x -> 0.25 * x + 0.5 }
        val linearCoarse = (0..20).map { i ->
            val x = -2.0 + 4.0 * i / 20.0
            PlotPoint(x, linear(x))
        }
        assertEquals(linearCoarse.size, refinePlotCurve(linearCoarse, linear, sx, sy, 400.0, 240.0).size)

        // Break (y == null) is preserved without crashing or interpolating across the jump
        val stepFn: (Double) -> Double? = { x -> if (x < 0.0) 0.2 else 0.8 }
        val broken = listOf(
            PlotPoint(-2.0, 0.2),
            PlotPoint(-0.1, 0.2),
            PlotPoint(0.0, null),
            PlotPoint(0.1, 0.8),
            PlotPoint(2.0, 0.8),
        )
        val brokenRefined = refinePlotCurve(broken, stepFn, sx, sy, 400.0, 240.0)
        assertTrue(brokenRefined.any { it.x == 0.0 && it.y == null })
    }

    @Test
    fun `computePlotLayout selects axes modes, area bottom fallback and label demotion`() {
        val crossLayout = computePlotLayout(
            mapOf("fn" to pureArrow("x => x * x - 1"), "domain" to listOf(-2.0, 2.0)),
            totalWidth = 360f,
        )!!
        assertTrue(crossLayout.cross)
        assertFalse(crossLayout.bare)

        val boxLayout = computePlotLayout(
            mapOf("fn" to pureArrow("x => x * x - 1"), "domain" to listOf(-2.0, 2.0), "xUnit" to "s", "yLabel" to "速度"),
            totalWidth = 360f,
        )!!
        assertFalse(boxLayout.cross)
        assertTrue(boxLayout.margins.left > crossLayout.margins.left)
        assertTrue(boxLayout.margins.bottom > crossLayout.margins.bottom)

        val bareLayout = computePlotLayout(
            mapOf("fn" to pureArrow("x => x"), "axes" to "none"),
            totalWidth = 360f,
        )!!
        assertTrue(bareLayout.bare)
        assertFalse(bareLayout.cross)

        // Area edges flag + fallback to bottomLine when top is constant {y: 2}
        val areaModel = buildPlot(
            mapOf(
                "fn" to pureArrow("x => x * x"),
                "domain" to listOf(-2.0, 2.0),
                "areas" to listOf(
                    mapOf("between" to listOf(mapOf("y" to 2.0), 0), "x" to listOf(-1.0, 1.0), "pattern" to "hatch"),
                ),
            ),
        )!!
        val area = areaModel.areas.single()
        assertTrue(area.edges)
        assertEquals("hatch", area.pattern)
        assertEquals(0, area.lineIndex)

        // Collision-free placement: optional rank-4 drops on collision; colliding inline curve demotes
        val fixedJob = PlotLabelJob(
            text = "Pinned",
            color = Color.Black,
            candidates = listOf(PlotLabelCandidate(100f, 100f, "middle")),
            rank = 0f,
            size = 11f,
        )
        val collidingAuto = PlotLabelJob(
            text = "极大 (0, 0)",
            color = Color.Black,
            candidates = listOf(PlotLabelCandidate(100f, 100f, "middle")),
            rank = 4f,
            size = 11f,
            optional = true,
        )
        val collidingCurve = PlotLabelJob(
            text = "f₁(x)",
            color = Color.Blue,
            candidates = listOf(PlotLabelCandidate(100f, 100f, "middle")),
            rank = 1.5f,
            size = 12.5f,
            lineIndex = 0,
        )
        val result = placePlotLabels(
            jobs = listOf(collidingAuto, collidingCurve, fixedJob),
            initialBusy = emptyList(),
            ink = emptyList(),
            totalW = 300f,
            totalH = 200f,
            marginTop = 10f,
            plotH = 180f,
        )
        assertEquals(listOf("Pinned"), result.placed.map { it.job.text })
        assertTrue("Colliding inline curve label must be demoted to legend", 0 in result.droppedLineIndices)
    }
}
