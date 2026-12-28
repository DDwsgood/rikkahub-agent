package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class RikkaUiReviewRegressionTest {
    private fun node(source: String) = RikkaUiParser.parse(source).children.single() as RikkaNode.ElementNode

    @Test
    fun `plot arrows compare by live dependencies and invalidate stored closures`() {
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("""<state n={2} tick={0} />"""))
        fun arrow() = surface.evalExpr(RikkaUiExpr.parseExpression("x => n * x")) as RikkaUiExpr.PureArrow

        val first = arrow()
        val same = arrow()
        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
        surface.set("tick", 1.0)
        assertEquals(first, arrow())
        surface.set("n", 3.0)
        assertEquals(first, arrow())
        assertEquals(9.0, first.call(listOf(3.0)))

        fun builtin() = surface.evalExpr(RikkaUiExpr.parseExpression("x => Math.sin(x) + x")) as RikkaUiExpr.PureArrow
        assertEquals(builtin(), builtin())

        val storedSurface = RikkaUiSurface()
        storedSurface.update(RikkaUiParser.parse("""<state k={2} f={x => k * x} tick={0} />"""))
        val stored = storedSurface.get("f") as RikkaUiExpr.PureArrow
        val keyBefore = plotPropsKey(mapOf("fn" to stored))
        val modelBefore = buildPlot(mapOf("fn" to stored, "domain" to listOf(0.0, 1.0)))!!
        assertEquals(2.0, modelBefore.lines.single().points.last().y!!, 0.0)
        assertEquals(4.0, stored.call(listOf(2.0)))
        storedSurface.set("tick", 1.0)
        assertEquals(keyBefore, plotPropsKey(mapOf("fn" to stored)))
        storedSurface.set("k", 3.0)
        assertEquals(6.0, stored.call(listOf(2.0)))
        assertFalse(keyBefore == plotPropsKey(mapOf("fn" to stored)))
        val modelAfter = buildPlot(mapOf("fn" to stored, "domain" to listOf(0.0, 1.0)))!!
        assertEquals(3.0, modelAfter.lines.single().points.last().y!!, 0.0)
    }

    @Test
    fun `stored nested and clock dependent arrows invalidate plot keys`() {
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("""
            <query source="clock" into="now" refresh="minute"/>
            <state k={2} g={x => f(x)} f={x => k * x} h={x => now.time == '07:03' ? x : x} />
        """.trimIndent()))
        val g = surface.get("g") as RikkaUiExpr.PureArrow
        val gKey = plotPropsKey(mapOf("fn" to g))
        surface.set("k", 3.0)
        assertFalse(gKey == plotPropsKey(mapOf("fn" to g)))
        assertEquals(6.0, g.call(listOf(2.0)))

        val h = surface.get("h") as RikkaUiExpr.PureArrow
        val hKey = plotPropsKey(mapOf("fn" to h))
        surface.refreshClocks(ZonedDateTime.parse("2026-12-28T07:03:00+08:00[Asia/Shanghai]"))
        assertFalse(hKey == plotPropsKey(mapOf("fn" to h)))
    }

    @Test
    fun `derived and precreated arrow closures share caller step budgets`() {
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("""<derive heavy={x => range(0, 10000).map(v => v + x).map(v => v * 2).length} />"""))
        val derivedHeavy = surface.evalExpr(RikkaUiExpr.parseExpression("x => heavy(x) + heavy(x)")) as RikkaUiExpr.PureArrow
        assertNull(buildPlot(mapOf("fn" to derivedHeavy, "domain" to listOf(-1.0, 1.0))))
        val simple = surface.evalExpr(RikkaUiExpr.parseExpression("x => x * 2")) as RikkaUiExpr.PureArrow
        val model = buildPlot(mapOf(
            "functions" to listOf(
                mapOf("label" to "derived", "fn" to derivedHeavy),
                mapOf("label" to "simple", "fn" to simple),
            ),
            "domain" to listOf(-1.0, 1.0),
        ))!!
        assertFalse(model.lines.any { it.label == "derived" })
        assertTrue(model.lines.any { it.label == "simple" })

        val precreatedSurface = RikkaUiSurface()
        precreatedSurface.update(RikkaUiParser.parse(
            """<state fs={[x => range(0, 10000).map(v => v + x).map(v => v * 2).length, x => range(0, 10000).map(v => v + x).map(v => v * 2).length]} />"""
        ))
        val nested = precreatedSurface.evalExpr(RikkaUiExpr.parseExpression("x => fs[0](x) + fs[1](x)")) as RikkaUiExpr.PureArrow
        var failed = false
        try {
            nested.call(listOf(1.0))
        } catch (_: ExprRuntimeError) {
            failed = true
        }
        assertTrue("Nested pre-created closures must share the caller budget", failed)

        val singleSurface = RikkaUiSurface()
        singleSurface.update(RikkaUiParser.parse("""<derive heavy={x => range(0, 10000).map(v => v + x).map(v => v * 2).length} />"""))
        val single = singleSurface.evalExpr(RikkaUiExpr.parseExpression("heavy")) as RikkaUiExpr.PureArrow
        assertEquals(10000.0, single.call(listOf(0.0)))
    }

    @Test
    fun `plot sampling isolates per-function step budgets and keeps sibling lines`() {
        val surface = RikkaUiSurface()
        val props = node(
            """<Plot functions={[{label:'heavy',fn:x => range(0, 3000).map(v => v + x).length},{label:'line',fn:x => x * 2}]} domain={[-1,1]}/>"""
        ).attrs.associate { it.name to surface.evalAttr(it.value) }
        val built = buildPlot(props)
        assertNotNull(built)
        val model = built!!
        assertTrue(model.lines.any { it.label == "line" })
        assertFalse(model.lines.any { it.label == "heavy" })
        val line = model.lines.first { it.label == "line" }
        assertEquals(-2.0, line.points.first().y!!, 1e-9)
        assertEquals(2.0, line.points.last().y!!, 1e-9)
    }

    @Test
    fun `exhausting one arrow closure does not poison sibling arrow closures`() {
        val surface = RikkaUiSurface()
        val arrows = surface.evalExpr(
            RikkaUiExpr.parseExpression("[x => range(0, 3000).map(v => v + x).length, x => x + 1]")
        ) as List<*>
        val heavy = arrows[0] as RikkaUiExpr.PureArrow
        val simple = arrows[1] as RikkaUiExpr.PureArrow
        var failed = false
        for (i in 0 until 20) {
            try {
                heavy.call(listOf(1.0))
            } catch (_: ExprRuntimeError) {
                failed = true
                break
            }
        }
        assertTrue("Heavy arrow should hit its own step budget", failed)
        assertEquals(3.0, simple.call(listOf(2.0)))
    }

    @Test
    fun `plot handles empty abnormal and oversized inputs with finite geometry`() {
        assertNull(buildPlot(emptyMap()))
        assertNull(buildPlot(mapOf("data" to listOf(listOf(Double.NaN, 1.0), listOf(1.0, Double.POSITIVE_INFINITY)))))
        val capped = buildPlot(mapOf("data" to (0..1200).map { listOf(it.toDouble(), it.toDouble()) }))!!
        assertEquals(1024, capped.lines.single().points.size)

        val zeroRange = PlotRange(0.0, 0.0)
        assertTrue(zeroRange.fraction(Double.NaN).isFinite())
        assertTrue(zeroRange.fraction(1.0).isFinite())
        assertTrue(zeroRange.value(Float.NaN).isFinite())
        assertTrue(zeroRange.value(1f).isFinite())
        val huge = PlotRange(-1e100, 1e100)
        assertTrue(huge.fraction(1e100).isFinite())
        assertTrue(huge.value(1f).isFinite())
    }

    @Test
    fun `checker rejects malformed diagram plot and media structures`() {
        val invalid = listOf(
            """<Flow nodes={[]}/>""",
            """<Flow nodes="x"/>""",
            """<Flow nodes={[{label:'no-id'}]}/>""",
            """<Flow nodes={['a']} edges={[{from:'a',to:'b'}]}/>""",
            """<Tree nodes={[{id:'a',parent:'missing'}]}/>""",
            """<Sequence participants={['A']} messages={[]}/>""",
            """<Sequence participants={['A']} messages={[{from:'A',to:'B'}]}/>""",
            """<Sequence participants={['A']} messages={[{from:'A'}]}/>""",
            """<Plot fn={42}/>""",
            """<Plot fn={x => x++}/>""",
            """<Plot functions={[x => n++, x => x * 2]}/>""",
            """<Plot functions={[x => { n = 1; return x }]}/>""",
            """<Plot functions={[x => [1, 2].push(x)]}/>""",
            """<Plot functions={[]}/>""",
            """<Plot functions={[{label:'x'}]}/>""",
            """<Plot functions={[1,2,3,4,5]}/>""",
            """<Plot data={[]}/>""",
            """<Plot data={[['x', 1]]} fn={x => x}/>""",
            """<Plot domain="[-1,1]" fn={x => x}/>""",
            """<Plot fn={x => x}>caption</Plot>""",
            """<SearchImage query="   "/>""",
            """<Media src=""/>""",
            """<Media ref=""/>""",
            """<image src=""/>""",
        )
        invalid.forEach { source ->
            assertFalse("Expected failure for $source: ${RikkaUiChecker.check(source).issues}", RikkaUiChecker.check(source).ok)
        }

        val valid = listOf(
            """<Flow nodes={['a','b']} edges={[{from:'a',to:'b'}]}/>""",
            """<Tree nodes={[{id:'a'},{id:'b',parent:'a'}]}/>""",
            """<Sequence participants={['A','B']} messages={[{from:'A',to:'B',label:'req'}]}/>""",
            """<Plot fn={x => Math.sin(x)} domain={[-6,6]}/>""",
            """<Plot functions={[x => x]}/>""",
            """<Plot functions={[x => { let y = x * 2; return y + 1 }]}/>""",
            """<Plot fn={x => ({push: v => v}).push(x)}/>""",
            """<Plot functions={[{label:'Square',fn:x=>x*x},{label:'Line',fn:x=>x}]} data={[[0,0],[1,1]]}/>""",
            """<Plot data={[{x:0,y:0},{x:1,y:1}]} range={[-1,2]}/>""",
            """<plot domain={[-1,1]} fn={x => x}/>""",
            """<Media ref="img_abc" layout="auto"/>""",
            """<SearchImage query="Eiffel Tower" kind="landmark"/>""",
        )
        valid.forEach { source ->
            val result = RikkaUiChecker.check(source)
            assertTrue("Expected valid markup for $source: ${result.issues}", result.ok)
        }
    }

    @Test
    fun `sequence model caps inputs resolves lanes and filters dangling messages`() {
        val actors = (0..200).map { "a$it" }
        val messages = (0..300).map {
            mapOf("from" to "a${it % 64}", "to" to "a${(it + 1) % 64}", "label" to "m$it")
        }
        val model = buildSequence(actors, messages)
        assertEquals(64, model.actors.size)
        assertEquals(128, model.messages.size)
        assertEquals(0, model.laneIndices["a0"])
        assertEquals(63, model.laneIndices["a63"])

        val filtered = buildSequence(
            listOf("A"),
            listOf(mapOf("from" to "A", "to" to "B"), mapOf("from" to "A", "to" to "A")),
        )
        assertEquals(1, filtered.messages.size)
        assertTrue(buildSequence(null, null).messages.isEmpty())
    }

    @Test
    fun `memory snapshot restores state declared after an empty streaming frame`() {
        val surface = RikkaUiSurface(initialSnapshot = mapOf("n" to 7.0))
        surface.update(RikkaUiParser.parse("", streaming = true))
        surface.update(RikkaUiParser.parse("""<state n={0} />""", streaming = true))
        assertEquals(7.0, surface.get("n"))
    }

    @Test
    fun `media guards non-finite layout inputs and treats literal templates as static`() {
        assertFalse(mediaSideBySide(Float.NaN, 1f, 1f, "side"))
        assertFalse(mediaSideBySide(320f, 1f, Float.NaN, "auto"))
        assertTrue(mediaSideBySide(320f, 1f, .65f, "auto"))
        assertTrue(staticMediaRequest(node("""<SearchImage query={`Eiffel Tower`} kind="landmark"/>""")))
        assertFalse(staticMediaRequest(node("""<Media ref={now.ref} />""")))
    }

    @Test
    fun `media error transitions and callback generations are monotonic`() {
        val search = mediaFailureTransition(MediaResolutionKind.SEARCH, "https://a.test/img.jpg", emptySet())
        assertTrue(search.pending)
        assertTrue(search.clearLoaded)
        assertEquals(setOf("https://a.test/img.jpg"), search.rejected)
        val duplicate = mediaFailureTransition(
            MediaResolutionKind.SEARCH, "https://a.test/img.jpg", setOf("https://a.test/img.jpg"),
        )
        assertFalse(duplicate.pending)
        assertTrue(duplicate.clearLoaded)
        val ref = mediaFailureTransition(MediaResolutionKind.REF, "https://a.test/img.jpg", emptySet())
        assertFalse(ref.pending)
        assertEquals(setOf("https://a.test/img.jpg"), ref.rejected)
        val direct = mediaFailureTransition(MediaResolutionKind.DIRECT, null, emptySet())
        assertTrue(direct.directFailed)
        assertFalse(direct.pending)

        val generation = MediaCallbackGeneration()
        val first = generation.next()
        val second = generation.next()
        assertTrue(second > first)
        assertTrue(generation.isCurrent(second))
        assertFalse(generation.isCurrent(first))
        assertEquals(second, generation.current)
    }

    @Test
    fun `checker warns on clock query name conflicts and flags each empty branch children`() {
        val collision = RikkaUiChecker.check(
            """<query source="clock" into="now"/><query artifact="art_1" into="now"/><text>{now.time}</text>"""
        )
        assertTrue(collision.ok)
        assertTrue(collision.issues.any { it.code == "duplicate-name" && it.severity == DiagnosticSeverity.WARNING })

        val eachEmpty = RikkaUiChecker.check(
            """<Flow nodes={['a']}>{#each items as item}{:else}<text>empty</text>{/each}</Flow>"""
        )
        assertFalse(eachEmpty.ok)
        assertTrue(eachEmpty.issues.any { it.code == "unexpected-children" })
    }
}
