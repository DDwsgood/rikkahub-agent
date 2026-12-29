package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class RikkaUiProgrammabilityTest {
    private fun evalExpr(src: String, surface: RikkaUiSurface = RikkaUiSurface()): Any? =
        surface.evalExpr(RikkaUiExpr.parseExpression(src))

    @Test
    fun `fit and pure arrow interactions allocate fresh step budget per interaction`() {
        val fn = evalExpr("v => v >= 0 && v <= 100000 ? v : null") as RikkaUiExpr.PureArrow
        var last = 0.0
        for (i in 0 until 25_000) {
            last = evalNumericFit(fn, i.toDouble()).value!!
        }
        assertEquals(24_999.0, last, 0.0)
    }

    @Test
    fun `inRange builtin respects all interval endpoint combinations`() {
        assertEquals(true, evalExpr("""inRange(20, [20, 80], "[)")"""))
        assertEquals(false, evalExpr("""inRange(80, [20, 80], "[)")"""))
        assertEquals(true, evalExpr("""inRange(80, [20, 80], "(]")"""))
        assertEquals(false, evalExpr("""inRange(20, [20, 80], "(]")"""))
        assertEquals(false, evalExpr("""inRange(20, [20, 80], "()")"""))
        assertEquals(true, evalExpr("""inRange(50, [20, 80], "()")"""))
        assertEquals(true, evalExpr("""inRange(20, [80, 20], "[]")"""))
    }

    @Test
    fun `unified slider supports step any, fit constraints, forbidden zones, pole non-snap and custom scale bisection`() {
        // 1. step="any" on [0, 1]
        val cont01 = resolveRikkaSliderModel(mapOf("min" to 0, "max" to 1, "step" to "any", "value" to 0.425))
        assertTrue(cont01.isContinuous)
        assertEquals(0.425, cont01.resolveWrite(0.425)!!, 1e-9)

        // 2. Open endpoints via fit
        val openEnd = resolveRikkaSliderModel(
            mapOf("min" to 0, "max" to 1, "step" to "any", "value" to 0.5, "fit" to evalExpr("v => v > 0 && v < 1 ? v : null")),
        )
        val nearZero = openEnd.resolveWrite(0.0)!!
        assertTrue("Expected value strictly in (0, 0.05), got $nearZero", nearZero > 0.0 && nearZero < 0.05)
        assertTrue(openEnd.forbiddenPoints.size >= 2)

        // 3. Forbidden interval (40, 60)
        val skipBand = resolveRikkaSliderModel(
            mapOf("min" to 0, "max" to 100, "step" to "any", "value" to 20, "fit" to evalExpr("v => v > 40 && v < 60 ? null : v")),
        )
        assertEquals(40.0, skipBand.resolveWrite(48.0)!!, 1e-6)
        assertEquals(60.0, skipBand.resolveWrite(52.0)!!, 1e-6)
        assertEquals(1, skipBand.forbiddenRanges.size)
        assertTrue(skipBand.forbiddenRanges[0].first <= 0.41 && skipBand.forbiddenRanges[0].second >= 0.59)

        // 4. Discrete single forbidden point
        val skipThree = resolveRikkaSliderModel(
            mapOf("min" to 0, "max" to 10, "step" to 1, "value" to 2, "fit" to evalExpr("v => v == 3 ? null : v")),
        )
        val moved = skipThree.resolveWrite(3.0)!!
        assertTrue(moved == 2.0 || moved == 4.0)
        assertTrue(skipThree.forbiddenPoints.any { it.value == 3.0 })

        // 5. Broken fit warns and is ignored (never treats all values as forbidden)
        val warns = mutableListOf<String>()
        val brokenFit = resolveRikkaSliderModel(
            mapOf("min" to 0, "max" to 10, "step" to "any", "value" to 5, "fit" to evalExpr("""v => "bad"""")),
            onWarn = { warns += it },
        )
        assertTrue(brokenFit.fitBroken)
        assertTrue(warns.isNotEmpty())
        assertEquals(3.5, brokenFit.resolveWrite(3.5)!!, 1e-9)

        // 6. Pole on (x^2+1)/(x-1) never snaps & filter-before-snap order
        val poleSlider = resolveRikkaSliderModel(
            mapOf(
                "min" to -2, "max" to 4, "step" to "any", "value" to 0,
                "snaps" to evalExpr("x => (x * x + 1) / (x - 1)"),
                "fit" to evalExpr("v => Math.abs(v - 1) < 1e-4 ? null : v"),
            ),
        )
        val poleSnap = poleSlider.snaps.firstOrNull { abs(it.value - 1.0) < 0.01 }
        assertNotNull(poleSnap)
        assertEquals("pole", poleSnap!!.kind)
        assertFalse(poleSnap.snap)
        assertEquals(0.95, poleSlider.resolveWrite(0.95, snapRadiusFrac = 0.025)!!, 1e-6)
        assertEquals(1.02, poleSlider.resolveWrite(1.02, snapRadiusFrac = 0.025)!!, 1e-6)
        assertEquals(1.1, poleSlider.resolveWrite(1.1, snapRadiusFrac = 0.025)!!, 1e-6)

        // 7. Custom monotonic scale bisection (< 1e-11) & non-monotonic fallback
        val cubic = resolveRikkaSliderModel(
            mapOf("min" to 0, "max" to 1000, "scale" to evalExpr("t => 1000 * t * t * t"), "value" to 125),
        )
        assertEquals("custom", cubic.scaleMode)
        for (t in doubleArrayOf(0.1, 0.25, 0.5, 0.73, 0.95)) {
            val v = cubic.valAt(t)
            val tBack = cubic.fracOf(v)
            assertTrue("Expected |tBack - $t| < 1e-11, got ${abs(tBack - t)}", abs(tBack - t) < 1e-11)
        }
        val scaleWarns = mutableListOf<String>()
        val badScale = resolveRikkaSliderModel(
            mapOf("min" to -1, "max" to 1, "scale" to evalExpr("t => Math.sin(t * 6)"), "value" to 0),
            onWarn = { scaleWarns += it },
        )
        assertEquals("linear", badScale.scaleMode)
        assertTrue(scaleWarns.isNotEmpty())
    }

    @Test
    fun `stepper fit skips forbidden steps in movement direction`() {
        val up = resolveRikkaStepperModel(mapOf("min" to 1, "max" to 10, "step" to 1, "value" to 2, "fit" to evalExpr("v => v == 3 ? null : v")))
        assertEquals(4.0, up.resolveWrite(3.0, directionHint = 1)!!, 0.0)
        val down = resolveRikkaStepperModel(mapOf("min" to 1, "max" to 10, "step" to 1, "value" to 4, "fit" to evalExpr("v => v == 3 ? null : v")))
        assertEquals(2.0, down.resolveWrite(3.0, directionHint = -1)!!, 0.0)
    }

    @Test
    fun `define template forwards bind and on event handlers to caller state`() {
        val src = """
            <state x={5} hits={0} last={0} />
            <define name="Dial" props="value, onChange">
              <Slider min={0} max={10} step={1} bind:value={value} on:change={onChange} />
            </define>
            <card><Dial bind:value={x} on:change={v => { hits = hits + 1; last = v }} /></card>
        """.trimIndent()
        val doc = RikkaUiParser.parse(src, streaming = false)
        val surface = RikkaUiSurface()
        surface.update(doc)
        val expanded = RikkaUiExpansion(surface).expand(doc.children)!!

        var sliderNode: RikkaNode.ElementNode? = null
        var sliderScope: RikkaUiExpr.RikkaScope? = null
        fun find(nodes: List<RikkaNode>, scope: RikkaUiExpr.RikkaScope) {
            for (n in nodes) {
                when (n) {
                    is RikkaNode.Scoped -> find(n.children, n.scope)
                    is RikkaNode.ElementNode -> {
                        if (n.name == "Slider") { sliderNode = n; sliderScope = scope }
                        else find(n.children, scope)
                    }
                    else -> {}
                }
            }
        }
        find(expanded, surface.rootScope)
        val slider = sliderNode ?: error("Slider not found")
        val scope = sliderScope ?: error("Scope not found")
        val bindExpr = findBindExpr(slider, "value")!!
        val onExpr = findHandlerExpr(slider, "change")!!
        surface.writeBinding(bindExpr, 8.0, scope)
        surface.runHandler(onExpr, scope, 8.0)
        assertEquals(8.0, surface.get("x"))
        assertEquals(1.0, surface.get("hits"))
        assertEquals(8.0, surface.get("last"))
    }

    @Test
    fun `datatable formats and colors cells while preserving raw numeric sort order`() {
        val surface = RikkaUiSurface()
        val fmt = evalExpr("""v => currency(v, "$")""", surface) as RikkaUiExpr.PureArrow
        val colFn = evalExpr("""v => v >= 5000 ? "success" : "warning"""", surface) as RikkaUiExpr.PureArrow
        val rows = listOf(
            mapOf("name" to "A", "amt" to 12000.0),
            mapOf("name" to "B", "amt" to 3500.0),
            mapOf("name" to "C", "amt" to 900.0),
        )
        val cols = RikkaUiDataTablePolicy.parseColumns(
            rows,
            listOf(mapOf("key" to "name", "label" to "Item"), mapOf("key" to "amt", "label" to "Amount", "format" to fmt, "color" to colFn)),
        )
        val sorted = RikkaUiDataTablePolicy.sortRows(rows, "amt", descending = false)
        assertEquals(listOf(900.0, 3500.0, 12000.0), sorted.map { it["amt"] })
        assertEquals("$900", RikkaUiDataTablePolicy.cellText(sorted[0], cols[1]))
        assertEquals("$12,000", RikkaUiDataTablePolicy.cellText(sorted[2], cols[1]))
        assertEquals("warning", RikkaUiDataTablePolicy.cellColorToken(sorted[0], cols[1]))
        assertEquals("success", RikkaUiDataTablePolicy.cellColorToken(sorted[2], cols[1]))
    }

    @Test
    fun `scientific plot computes roots, extrema, asymptotes, regression and cross-pole integral guard`() {
        val cubic = buildPlot(
            mapOf(
                "functions" to listOf(mapOf("fn" to evalExpr("x => x * x * x - 3 * x"))),
                "domain" to listOf(-3.0, 3.0),
                "features" to listOf("roots", "extrema"),
            ),
        )!!
        assertEquals(3, cubic.keyPoints.count { it.autoKind == "root" })
        assertTrue(cubic.keyPoints.any { it.autoKind == "max" && abs(it.x - (-1.0)) < 1e-3 })
        assertTrue(cubic.keyPoints.any { it.autoKind == "min" && abs(it.x - 1.0) < 1e-3 })

        val rational = buildPlot(
            mapOf(
                "functions" to listOf(mapOf("fn" to evalExpr("x => 1 / (x - 1.001)"))),
                "domain" to listOf(0.0, 2.5),
                "asymptotes" to "auto",
                "areas" to listOf(mapOf("under" to 0, "x" to listOf(0.2, 2.0), "integral" to true)),
            ),
        )!!
        assertTrue(rational.guides.any { it.x != null && abs(it.x - 1.001) < 0.01 })
        assertTrue("Cross-pole integral must be marked divergent", rational.areas.single().divergent)

        val reg = buildPlot(
            mapOf(
                "series" to listOf(
                    mapOf("label" to "ohm", "fit" to "linear", "data" to listOf(listOf(1.0, 3.0), listOf(2.0, 5.0), listOf(3.0, 7.0))),
                ),
            ),
        )!!
        assertTrue((reg.lines.single().fitR2 ?: 0.0) > 0.9999)
    }

    @Test
    fun `checker validates unknown props, svg on drag, step any, impure functions and sequence blocks`() {
        val unknown = RikkaUiChecker.check("""<state x={5}/><card on:drag={x = 1}><Slider min={0} max={10} snapp={3} forbid={1} bind:value={x}/></card>""")
        assertTrue(unknown.ok)
        assertTrue(unknown.issues.count { it.code == "unknown-prop" } >= 3)

        val valid = RikkaUiChecker.check(
            """
            <state x={0.5} r={[20,80]} b="[)" px={50} py={50} />
            <card>
              <Slider min={0} max={1} step="any" fit={v => v > 0 && v < 1 ? v : null} bind:value={x} />
              <Slider min={0} max={100} scale={t => 100 * t * t} bounds={b} bind:value={r} bind:bounds={b} />
              <DataTable data={[{n:"A",v:10}]} columns={[{key:"n",label:"名"},{key:"v",label:"额",format:v => currency(v,"¥"),color:v => v > 0 ? "success" : "danger"}]} />
              <Chart type="bar" data={[{k:"A",v:10}]} x="k" y="v" format={v => v + "元"} color={v => v > 5 ? "success" : "danger"} />
              <Sequence participants={['u','api']} messages={[{from:'u',to:'api',label:'req'},{block:'alt',branches:[{label:'ok',messages:[{from:'api',to:'u',label:'200'}]}]},{note:'cached',over:'api'}]} />
              <svg viewBox="0 0 100 100" on:drag={p => { px = p.x; py = p.y }}><circle cx={px} cy={py} r="6" fill="accent" /></svg>
            </card>
            """.trimIndent(),
        )
        assertTrue("Expected zero issues, got: ${valid.issues}", valid.issues.isEmpty())

        val impure = RikkaUiChecker.check("""<state x={5}/><card><Slider min={0} max={10} fit={v => x = v} bind:value={x}/></card>""")
        assertFalse(impure.ok)

        val unitWarn = RikkaUiChecker.check("""<state x={0.5}/><card><Slider min={0} max={1} bind:value={x}/></card>""")
        assertTrue(unitWarn.issues.any { it.code == "invalid-step" && it.severity == DiagnosticSeverity.WARNING })
    }

    @Test
    fun `checker reviews graph styles, sequence nesting and notes, plot series and styles, and minSpan`() {
        // 1. Flow / Tree presentation warnings: unknown-style, ignored-position, unused-group
        val flowReview = RikkaUiChecker.check(
            """
            <Flow
              direction="diagonal"
              routing="zigzag"
              groups={[{id:'g1',label:'Group 1',tone:'neon'},{id:'g2',label:'Used'}]}
              nodes={[{id:'a',shape:'star',variant:'glass',tone:'magenta',x:10,y:20,group:'g2'},{id:'b'}]}
              edges={[{from:'a',to:'b',line:'wavy',arrow:'triple',tone:'ultraviolet'}]}
            />
            """.trimIndent(),
        )
        assertTrue("Presentation issues must remain warnings: ${flowReview.issues}", flowReview.ok)
        assertTrue(flowReview.issues.any { it.code == "ignored-position" && it.severity == DiagnosticSeverity.WARNING })
        assertTrue(flowReview.issues.any { it.code == "unused-group" && it.severity == DiagnosticSeverity.WARNING && it.message.contains("g1") })
        assertFalse(flowReview.issues.any { it.code == "unused-group" && it.message.contains("g2") })
        assertTrue(flowReview.issues.count { it.code == "unknown-style" } >= 7)

        // 2. Sequence: empty-block warning, unknown-style on block/note/message, unknown note.over error, depth > 4 error
        val seqWarn = RikkaUiChecker.check(
            """
            <Sequence
              participants={[{id:'a',x:5},'b']}
              messages={[
                {from:'a',to:'b',kind:'teleport',line:'zigzag'},
                {block:'mystery',tone:'neon',messages:[{divider:'only-divider'}]},
                {note:'hi',over:'a',tone:'neon'}
              ]}
            />
            """.trimIndent(),
        )
        assertTrue(seqWarn.ok)
        assertTrue(seqWarn.issues.any { it.code == "ignored-position" })
        assertTrue(seqWarn.issues.any { it.code == "empty-block" && it.severity == DiagnosticSeverity.WARNING })
        assertTrue(seqWarn.issues.count { it.code == "unknown-style" } >= 4)

        val badNote = RikkaUiChecker.check(
            """<Sequence participants={['a','b']} messages={[{from:'a',to:'b'},{note:'bad',over:['a','ghost']}]} />""",
        )
        assertFalse(badNote.ok)
        assertTrue(badNote.issues.any { it.code == "unknown-value" && it.message.contains("ghost") })

        val deepBlock = RikkaUiChecker.check(
            """
            <Sequence participants={['a','b']} messages={[
              {block:'opt',messages:[
                {block:'loop',messages:[
                  {block:'par',messages:[
                    {block:'group',messages:[
                      {block:'break',messages:[{from:'a',to:'b'}]}
                    ]}
                  ]}
                ]}
              ]}
            ]} />
            """.trimIndent(),
        )
        assertFalse(deepBlock.ok)
        assertTrue(deepBlock.issues.any { it.code == "too-many" && it.severity == DiagnosticSeverity.ERROR })

        // 3. Plot series validation & reviewPlotStyle
        val badSeriesEmpty = RikkaUiChecker.check("""<Plot series={[]} />""")
        assertFalse(badSeriesEmpty.ok)
        assertTrue(badSeriesEmpty.issues.any { it.code == "wrong-type" })

        val badSeriesMissingData = RikkaUiChecker.check("""<Plot series={[{label:'s1'}]} />""")
        assertFalse(badSeriesMissingData.ok)
        assertTrue(badSeriesMissingData.issues.any { it.code == "missing-prop" })

        val tooManySeries = RikkaUiChecker.check(
            """<Plot series={[${(1..7).joinToString(",") { "{label:'s$it',data:[[0,1],[1,2]]}" }}]} />""",
        )
        assertFalse(tooManySeries.ok)
        assertTrue(tooManySeries.issues.any { it.code == "too-many" })

        val plotStyle = RikkaUiChecker.check(
            """
            <Plot
              series={[{label:'s',data:[[1,2],[2,4]],mode:'radar',fit:'cubic',tone:'neon'}]}
              grid="hex"
              axes="polar"
              legend="floating"
              aspect="wide"
              asymptotes="maybe"
              xAxis={{scale:'log',format:'roman',min:-5,max:10}}
              yAxis={{min:10,max:2}}
              features={['roots','magic']}
              points={[{x:1,y:2,marker:'star',tone:'neon'}]}
              areas={[{under:0,pattern:'dots',tone:'neon'}]}
              lines={[{x:1,line:'wavy',tone:'neon'}]}
            />
            """.trimIndent(),
        )
        assertFalse(plotStyle.ok)
        assertTrue(plotStyle.issues.any { it.code == "invalid-range" && it.severity == DiagnosticSeverity.ERROR && it.message.contains("yAxis") })
        assertTrue(plotStyle.issues.any { it.code == "invalid-range" && it.severity == DiagnosticSeverity.WARNING && it.message.contains("xAxis") })
        assertTrue(plotStyle.issues.count { it.code == "unknown-style" } >= 10)

        val validSeriesAndStyle = RikkaUiChecker.check(
            """
            <Plot
              series={[{label:'ohm',data:[[1,3],[2,5]],mode:'both',fit:'linear',tone:'accent'}]}
              grid="both"
              axes="cross"
              legend="below"
              aspect="equal"
              asymptotes="auto"
              xAxis={{scale:'log',format:'sci',min:1,max:100}}
              features={['roots','extrema','all']}
              points={[{x:1,y:3,marker:'hollow',tone:'success'}]}
              areas={[{under:0,pattern:'hatch',tone:'info'}]}
              lines={[{x:1,line:'dashed',tone:'warning'}]}
            />
            """.trimIndent(),
        )
        assertTrue("Expected zero issues for valid plot series/style, got: ${validSeriesAndStyle.issues}", validSeriesAndStyle.issues.isEmpty())

        // 4. Static minSpan <= 0 warning & unclosed-tag error promotion
        val badMinSpan = RikkaUiChecker.check("""<state r={[2,8]} /><Slider min={0} max={10} minSpan={0} bind:value={r} />""")
        assertTrue(badMinSpan.ok)
        assertTrue(badMinSpan.issues.any { it.code == "invalid-range" && it.severity == DiagnosticSeverity.WARNING && it.message.contains("minSpan") })

        val unclosedTag = RikkaUiChecker.check("""<card><text>hello</text><Slider min={0""")
        assertFalse(unclosedTag.ok)
        assertTrue(unclosedTag.issues.any { it.code == "unclosed-tag" && it.severity == DiagnosticSeverity.ERROR })
    }

    @Test
    fun `surface runtimeWarnings deduplicates, caps at 32, and captures eval host warnings`() {
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("""<state x={1} /><derive doubled={x * 2} /><text>{doubled}</text>"""))
        surface.warnRuntime("   ")
        assertTrue(surface.runtimeWarnings.isEmpty())

        // Writing to a computed <derive> triggers host.warn -> runtimeWarnings
        surface.runHandler(RikkaUiExpr.parseProgram("doubled = 10"))
        assertTrue(surface.runtimeWarnings.any { it.contains("doubled") && it.contains("computed") })

        // Deduplication & 32-entry cap
        surface.warnRuntime("dup msg")
        surface.warnRuntime("dup msg")
        assertEquals(1, surface.runtimeWarnings.count { it == "dup msg" })
        for (i in 1..40) surface.warnRuntime("warning-$i")
        assertEquals(32, surface.runtimeWarnings.size)
    }

    @Test
    fun `layout planner classifies legacy sliders as container blocks and datatable detects numeric columns`() {
        for (tag in listOf("Slider", "DiscreteSlider", "ContinuousSlider")) {
            val node = RikkaNode.ElementNode(name = tag, attrs = emptyList(), children = emptyList(), closed = true)
            assertEquals("Expected CONTAINER_BLOCK for <$tag>", RowItemKind.CONTAINER_BLOCK, RikkaUiLayoutPlanner.classifyNode(node))
        }

        val rows = listOf(
            mapOf("name" to "A", "price" to 12.5, "qty" to 3, "active" to true, "mixed" to 1, "nanCol" to Double.NaN, "empty" to null),
            mapOf("name" to "B", "price" to null, "qty" to 5, "active" to false, "mixed" to "2", "nanCol" to 1.0, "empty" to null),
        )
        val cols = RikkaUiDataTablePolicy.parseColumns(rows, null)
        assertEquals(setOf("price", "qty"), RikkaUiDataTablePolicy.detectNumericColumns(rows, cols))
        assertEquals(emptySet<String>(), RikkaUiDataTablePolicy.detectNumericColumns(emptyList(), cols))

        assertNotNull(RikkaUiIcons.resolveLucideVector("rotate-cw"))
        assertEquals("一二三…", truncateChartLabel("一二三四五六", 4.5f))
        assertEquals("abcdef…", truncateChartLabel("abcdefghij", 4.5f))

        // Empirical prompt-harness fixes: Stat.tone, box/row on:click, card.align, Callout tone="accent"
        val ergoCheck = RikkaUiChecker.check(
            """
            <state picked={0} />
            <card padding={3} align="center">
              <Stat label="净省利息" value="¥18.5万" tone="success" icon="sparkles" />
              <box padding={2} background="muted" on:click={picked = 1}><text>方案 A</text></box>
              <row gap={2} on:click={picked = 2}><text>方案 B</text></row>
              <Callout tone="accent" title="重点">支持 accent 语义色</Callout>
            </card>
            """.trimIndent()
        )
        assertTrue("Expected zero errors/warnings: ${ergoCheck.issues}", ergoCheck.ok && ergoCheck.issues.isEmpty())
    }
}
