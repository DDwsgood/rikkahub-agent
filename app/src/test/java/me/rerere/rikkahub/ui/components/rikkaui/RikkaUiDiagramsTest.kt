package me.rerere.rikkahub.ui.components.rikkaui

import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class RikkaUiDiagramsTest {
    private fun node(source: String) = RikkaUiParser.parse(source).children.single() as RikkaNode.ElementNode
    private fun edge(a: String, b: String) = mapOf("from" to a, "to" to b)

    @Test
    fun `new components work outside fences and project readable summaries`() {
        for (tag in listOf(
            """<Flow nodes={['a','b']} edges={[{from:'a',to:'b'}]} alt="summary"/>""",
            """<Tree nodes={[{id:'a'},{id:'b',parent:'a'}]} alt="summary"/>""",
            """<Sequence participants={['App','API']} messages={[{from:'App',to:'API',label:'Request'}]} alt="summary"/>""",
            """<Plot fn={x => Math.sin(x)} domain={[-6,6]} alt="summary"/>""",
            """<Media ref="img_abc" layout="auto" alt="summary">Details</Media>""",
            """<image ref="img_abc" alt="summary"/>""",
            """<SearchImage query="Eiffel Tower" kind="landmark" ratio="auto" alt="summary"/>""",
        )) {
            assertTrue(tag, RikkaUiFormatDetector.isDeclarativeRikkaUi(tag))
            val check = RikkaUiChecker.check(tag)
            assertTrue("$tag: ${check.issues}", check.ok)
            assertTrue(tag, "summary" in RikkaUiChecker.projectToPlainText(tag))
        }
        listOf("<Plot/>", "<Sequence participants={[]}/>", "<Media/>", "<Flow/>", "<Tree/>").forEach {
            assertFalse(it, RikkaUiChecker.check(it).ok)
        }
        assertFalse(RikkaUiChecker.check("<Plot domain={[1,1]} fn={x=>x}/>").ok)
        assertFalse(RikkaUiChecker.check("<Plot range={[5,-1]} fn={x=>x}/>").ok)
        assertTrue(RikkaUiChecker.check("<state n={2}/><Plot domain={[-n,n]} fn={x=>x}/>").ok)
    }

    @Test
    fun `layers retain joins and outline terminates on cycles and repeated ids`() {
        val edges = listOf(edge("a", "b"), edge("a", "c"), edge("b", "d"), edge("c", "d"))
        val graph = FlowDiagram(listOf("a", "b", "c", "d", "d"), edges + edge("a", "missing"))
        assertEquals(listOf(listOf("a"), listOf("b", "c"), listOf("d")), graph.layers(2))
        assertNull(graph.layers(1))
        assertEquals(2, graph.incoming["d"]?.size)
        val cycle = FlowDiagram(graph.nodes.keys.toList(), edges + edge("d", "a"))
        assertNull(cycle.layers(4))
        assertEquals(4, cycle.order.distinct().size)
        assertEquals(setOf("a", "b"), cycle.ancestors("d"))
        val tree = FlowDiagram(listOf(mapOf("id" to "leaf", "parent" to "root"), "root"), null)
        assertEquals(listOf("root", "leaf"), tree.order)
        assertEquals(64, diagramNodes((0..500).toList()).size)
        assertEquals(128, diagramEdges(List(200) { edge("x", "x") }, setOf("x")).size)
    }

    @Test
    fun `plot uses numeric distances, breaks at poles and cannot write state`() {
        val points = buildPlot(mapOf("data" to listOf(listOf(10, 3), listOf(0, 0), listOf(1, null))))!!
        val relOne = (points.x.fraction(1.0) - points.x.fraction(0.0)) / (points.x.fraction(10.0) - points.x.fraction(0.0))
        assertEquals(.1f, relOne, .0001f)
        assertNull(points.lines.single().points[1].y)
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("<state n={2}/>"))
        fun plot(src: String) = buildPlot(node(src).attrs.associate { it.name to surface.evalAttr(it.value) })
        val functions = plot("""<Plot functions={[{fn:x=>1/x},{fn:x=>1/(x-.01)},{fn:x=>n*x}]} domain={[-1,1]}/>""")!!
        assertEquals(3, functions.lines.size)
        assertTrue(functions.lines[0].points.any { it.x == 0.0 && it.y == null })
        assertTrue(functions.lines[1].points.any { it.y == null })
        assertEquals(2.0, functions.lines[2].points.last().y!!, 0.0)
        assertNull(plot("""<Plot fn={x => n++}/>"""))
        assertEquals(2.0, surface.get("n"))
        assertNull(buildPlot(mapOf("fn" to RikkaUiExpr.SafeCallable { fail("unsafe callback") })))
    }

    @Test
    fun `plot cannot invoke actions indirectly from a previous handler`() {
        val calls = mutableListOf<String>()
        val surface = RikkaUiSurface(onToast = { calls += it })
        surface.runHandler(RikkaUiExpr.parseProgram("notify = toast; callback = x => toast(x)"))
        val fn = surface.evalExpr(RikkaUiExpr.parseExpression("x => notify(x) || callback(x)"))
        assertNull(buildPlot(mapOf("fn" to fn)))
        assertTrue(calls.isEmpty())
        surface.runHandler(RikkaUiExpr.parseExpression("x => toast(x)"), eventValue = "clicked")
        assertEquals(listOf("clicked"), calls)
    }

    @Test
    fun `clock is read only and tool calls require an explicit completed button`() {
        val source = """<state stamp={null}/><query source="clock" into="now" refresh="second"/><query source="clock" into="minute"/>"""
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse(source))
        surface.refreshClocks(ZonedDateTime.parse("2026-12-28T07:03:00+08:00[Asia/Shanghai]"))
        surface.runHandler(RikkaUiExpr.parseProgram("now.time = 'bad'"))
        assertEquals("07:03:00", (surface.get("now") as Map<*, *>)["time"])
        assertEquals("07:03", (surface.get("minute") as Map<*, *>)["time"])
        assertFalse(surface.snapshot().containsKey("now"))
        val action = RikkaUiExpr.parseProgram("stamp = tool('get_time_info')")
        surface.runHandler(action, origin = RikkaHandlerOrigin.TIMER_SYSTEM)
        assertNull(surface.get("stamp"))
        surface.runHandler(action)
        assertNull(surface.get("stamp"))
        surface.update(RikkaUiParser.parse(source, streaming = true))
        surface.runHandler(action, origin = RikkaHandlerOrigin.USER_BUTTON)
        assertNull(surface.get("stamp"))
        surface.update(RikkaUiParser.parse(source))
        surface.runHandler(action, origin = RikkaHandlerOrigin.USER_BUTTON)
        assertTrue((surface.get("stamp") as Map<*, *>)["timestamp_ms"] is Number)
        surface.runHandler(RikkaUiExpr.parseProgram("stamp = tool('read_file')"), origin = RikkaHandlerOrigin.USER_BUTTON)
        assertNull(surface.get("stamp"))
        assertFalse(RikkaUiChecker.check("""<query source="clock" into="now" refresh="frame"/>""").ok)
    }

    @Test
    fun `media respects width, font scale and dynamic request boundaries`() {
        assertTrue(mediaSideBySide(320f, 1f, .65f, "auto"))
        assertFalse(mediaSideBySide(320f, 1.5f, .65f, "auto"))
        assertFalse(mediaSideBySide(400f, 1f, 1.7f, "auto"))
        assertTrue(mediaSideBySide(640f, 1f, 1.7f, "auto"))
        assertFalse(mediaSideBySide(640f, 1f, .6f, "stack"))
        assertTrue(staticMediaRequest(node("""<image src="https://example.org/photo.jpg" alt={title}/>""")))
        assertFalse(staticMediaRequest(node("""<image src="https://example.org/{now.time}"/>""")))
        assertFalse(staticMediaRequest(node("""<SearchImage query={input}/>""")))
        assertFalse(staticMediaRequest(node("""<Media ref={now.ref}/>""")))
    }

    @Test
    fun `clock declarations trim names and reject duplicate or excessive clocks`() {
        val source = """<query source="clock" into=" now " refresh="second"/><text>{now.time}</text>"""
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse(source))
        surface.refreshClocks(ZonedDateTime.parse("2026-12-28T07:03:00+08:00[Asia/Shanghai]"))
        assertEquals("07:03:00", (surface.get("now") as Map<*, *>)["time"])
        assertTrue(RikkaUiChecker.check(source).ok)

        val duplicate = """<query source="clock" into="now"/><query source="clock" into="now"/><text>{now.time}</text>"""
        assertTrue(RikkaUiChecker.check(duplicate).issues.any { it.code == "duplicate-name" })

        val tooMany = (1..9).joinToString("") { """<query source="clock" into="c$it"/>""" } + "<text>{c1.time}</text>"
        assertFalse(RikkaUiChecker.check(tooMany).ok)
        assertFalse(RikkaUiChecker.check("""<query source="clock" into="bad name"/><text>x</text>""").ok)
    }
}
