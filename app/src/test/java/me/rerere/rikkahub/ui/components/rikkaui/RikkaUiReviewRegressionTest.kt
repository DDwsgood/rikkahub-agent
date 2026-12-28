package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaUiReviewRegressionTest {
    private fun node(source: String) = RikkaUiParser.parse(source).children.single() as RikkaNode.ElementNode

    @Test
    fun `plot arrows compare by expression and captured dependencies rather than tick identity`() {
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("""<state n={2} tick={0} />"""))
        fun arrow() = surface.evalExpr(RikkaUiExpr.parseExpression("x => n * x")) as RikkaUiExpr.PureArrow

        val first = arrow()
        assertEquals(first, arrow())
        surface.set("tick", 1.0)
        assertEquals(first, arrow())
        surface.set("n", 3.0)
        val changed = arrow()
        assertFalse(first == changed)
        assertEquals(9.0, changed.call(listOf(3.0)))

        fun builtin() = surface.evalExpr(RikkaUiExpr.parseExpression("x => Math.sin(x) + x")) as RikkaUiExpr.PureArrow
        assertEquals(builtin(), builtin())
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
}
