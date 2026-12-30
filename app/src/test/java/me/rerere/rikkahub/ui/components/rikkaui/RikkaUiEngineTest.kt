package me.rerere.rikkahub.ui.components.rikkaui

import me.rerere.rikkahub.ui.components.richtext.RichBlock
import me.rerere.rikkahub.ui.components.richtext.RichContentParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RikkaUiEngineTest {
    @Test
    fun `native tags tolerate case errors without claiming legacy html or rewriting svg and templates`() {
        val source = """<State n={1}/><Card><stepper bind:value={n}/><button on:click={n++}>+</BUTTON><progress value={n}/><Badge>ok</badge><metricrow label="n" value={n}/></card>"""
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi("<stepper value={1}/>"))
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi("<button on:click={n++}>+</button>"))
        assertFalse(RikkaUiFormatDetector.isLegacyHtmlWidget(source))
        assertTrue(RikkaUiChecker.check(source).ok)
        val nodes = RikkaUiParser.parse(source).children.filterIsInstance<RikkaNode.ElementNode>()
        assertEquals(listOf("state", "card"), nodes.map { it.name })
        assertTrue(nodes.last().closed)
        assertEquals(listOf("Stepper", "Button", "Progress", "badge", "MetricRow"),
            nodes.last().children.filterIsInstance<RikkaNode.ElementNode>().map { it.name })
        val legacy = """<div><button onclick="play()">Play</button><progress value="5"></progress></div>"""
        assertTrue(RikkaUiFormatDetector.isLegacyHtmlWidget(legacy))
        assertFalse(RikkaUiFormatDetector.isDeclarativeRikkaUi(legacy))
        assertFalse(RikkaUiFormatDetector.isDeclarativeRikkaUi("`<Card/>`"))
        val custom = RikkaUiParser.parse("""<Card/><define name="Card"><text>template</text></define><card/>""")
        assertEquals(listOf("Card", "define", "card"), custom.children.map { (it as RikkaNode.ElementNode).name })
        val svg = RikkaUiParser.parse("""<svg viewBox="0 0 10 10"><linearGradient id="g"/><Text/></svg>""")
        assertEquals(listOf("linearGradient", "Text"), (svg.children.single() as RikkaNode.ElementNode)
            .children.map { (it as RikkaNode.ElementNode).name })
    }

    @Test
    fun `bold markdown on its own line before a text component keeps block rendering`() {
        val box = RikkaUiParser.parse("""
            <box gap={1}>
                **后台任务模型**
                <text size="sm" color="muted">执行 Python、计算、清洗数据</text>
            </box>
        """.trimIndent()).children.single() as RikkaNode.ElementNode
        val heading = (box.children.first() as RikkaNode.Markdown).text
        assertTrue(hasBlockMarkdownStructure(heading))
        assertEquals("**后台任务模型**", heading.trim())
        assertFalse(hasBlockMarkdownStructure("Status: **OK** "))
    }

    @Test
    fun `local card and template bindings survive re-expansion and reset independently`() {
        val doc = RikkaUiParser.parse("""
            Introduction
            <state n={99}/>
            <define name="Counter"><state scope="local" n={2}/><Stepper bind:value={n}/></define>
            <card><state scope="local" n={1}/><Stepper bind:value={n}/></card>
            <card><state scope="local" n={3}/><Stepper bind:value={n}/></card>
            <Counter/><Counter/>
        """.trimIndent())
        val surface = RikkaUiSurface()
        surface.update(doc)
        fun scopes() = RikkaUiExpansion(surface).expand(doc.children)!!.filterIsInstance<RikkaNode.Scoped>().map { it.scope }
        val n = RikkaExpr.Ident("n")
        fun values() = scopes().map { surface.evalExpr(n, it) }
        assertEquals(listOf(1.0, 3.0, 2.0, 2.0), values())
        surface.writeBinding(n, 7.0, scopes()[0])
        surface.runHandler(RikkaUiExpr.parseProgram("n++"), scopes()[3])
        assertEquals(listOf(7.0, 3.0, 2.0, 3.0), values())
        surface.runHandler(RikkaUiExpr.parseProgram("reset()"), scopes()[0])
        assertEquals(listOf(1.0, 3.0, 2.0, 3.0), values())
        assertEquals(99.0, surface.get("n"))
    }

    @Test
    fun `conversation persistence is explicit and writes only changed fields`() {
        val writes = mutableMapOf<RikkaPersistKey, Map<String, Any?>>()
        val surface = RikkaUiSurface(onSavePersisted = { k, v -> writes[k] = v })
        surface.update(RikkaUiParser.parse("""
            <state scope="segment" persist="study" own={1}/>
            <state scope="conversation" persist="study" score={0} unit="C"/>
        """.trimIndent()))
        val (own, shared) = surface.persistKeys
        assertEquals("c:m1_0", own.namespace("c:m1_0", "c"))
        assertEquals("c:shared", shared.namespace("c:m2_0", "c"))
        assertNull(shared.namespace("anon", null))
        assertFalse(shared.namespace("c:m1_0", "c") == shared.namespace("d:m1_0", "d"))
        surface.restorePersisted(shared, mapOf("score" to 5.0, "own" to 9.0))
        assertEquals(1.0, surface.get("own"))
        assertEquals(5.0, surface.get("score"))
        surface.set("score", 6.0)
        assertEquals(mapOf("score" to 6.0), writes[shared])
        assertNull(surface.get("scope"))
    }

    @Test
    fun `deletion prefixes cover all text parts but preserve shared and other owners`() {
        val message = RikkaUiDataBridge.storagePrefix("chat", "msg")
        val conversation = RikkaUiDataBridge.storagePrefix("chat")
        val first = RikkaUiDataBridge.storageFileName("chat:msg_0", "a")
        val last = RikkaUiDataBridge.storageFileName("chat:msg_3", "../../中文")
        val shared = RikkaUiDataBridge.storageFileName("chat:shared", "a")
        assertTrue(first.startsWith(message) && last.startsWith(message))
        assertTrue(first.startsWith(conversation) && shared.startsWith(conversation))
        assertFalse(shared.startsWith(message))
        assertFalse(last.contains('/'))
        assertFalse(RikkaUiDataBridge.storageFileName("chat:msg2_0", "a").startsWith(message))
        assertFalse(RikkaUiDataBridge.storageFileName("fork:msg_0", "a").startsWith(conversation))
    }

    @Test
    fun `structured reply drafts only explicit fields and never sends immediately`() {
        val replies = mutableListOf<Pair<String, Boolean>>()
        var invalid = 0
        val surface = RikkaUiSurface(onReply = { text, immediate -> replies.add(text to immediate) }, onInvalidData = { invalid++ })
        surface.update(RikkaUiParser.parse("""<state n={3} secret="private"/>"""))
        val action = RikkaUiExpr.parseProgram("""reply("Review", {data: {count: n, options: ["a", true]}, immediate: true})""")
        surface.runHandler(action, origin = RikkaHandlerOrigin.TIMER_SYSTEM)
        assertTrue(replies.isEmpty())
        surface.runHandler(action, origin = RikkaHandlerOrigin.USER_BUTTON)
        assertEquals("Review\n\n" + """{"count":3.0,"options":["a",true]}""" to false, replies.single())
        surface.runHandler(RikkaUiExpr.parseProgram("""reply("bad", {data: 1, immediate: true})"""), origin = RikkaHandlerOrigin.USER_BUTTON)
        assertEquals(1, invalid)
        assertEquals(1, replies.size)
        assertNull(RikkaUiDataBridge.encodeReplyData(mapOf("a" to "字".repeat(25000))))
    }

    @Test
    fun `interrupted svg and chart resume at the displayed frame and rapid samples snap`() {
        val cadence = RikkaUpdateCadence()
        assertFalse(cadence.isRapid(0L))
        assertTrue(cadence.isRapid(40_000_000L))
        assertTrue(cadence.isRapid(80_000_000L))
        assertTrue(cadence.isRapid(230_000_000L))
        assertFalse(cadence.isRapid(430_000_000L))
        fun svg(x: Int) = SvgAnimState(mapOf("x" to x.toFloat()), mapOf("g" to "translate($x 0)"))
        val frame = interpolateSvg(svg(0), svg(100), 0.5f)
        val reverse = interpolateSvg(frame, svg(0), 0.5f)
        assertEquals(25f, reverse.numbers["x"])
        assertEquals("translate(25.0 0.0)", reverse.transforms["g"])
        fun chart(x: Double) = ParsedChartData(listOf("a"), listOf(
            ChartSeriesData("x", "X", androidx.compose.ui.graphics.Color.Red, listOf(x))))
        val mid = interpolateChart(chart(0.0), chart(100.0), 0.5f)
        assertEquals(chart(25.0), interpolateChart(mid, chart(0.0), 0.5f))
    }

    @Test
    fun `persistent widgets distinguish unicode keys and message namespaces`() {
        val key = RikkaUiDataBridge.sanitizePersistKey("日记")!!
        val first = RikkaUiDataBridge.storageKey("thread:message", key)
        assertFalse(first == RikkaUiDataBridge.storageKey("thread:message", "账本"))
        assertFalse(first == RikkaUiDataBridge.storageKey("other:message", key))
        assertFalse(first == RikkaUiDataBridge.storageKey("thread:branch", key))
        assertTrue(first.matches(Regex("[a-f0-9]{64}")))
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("""<state persist="日记" note="" /><state persist="账本" total={0} />"""))
        surface.restorePersisted(RikkaPersistKey("日记"), mapOf("note" to "A", "total" to 10.0))
        assertEquals("A", surface.get("note"))
        assertEquals(0.0, surface.get("total"))
    }

    @Test
    fun `pin keeps only the selected card and declarations after fence normalization`() {
        val source = "```rikka-ui\r\n<state n={1} />\r\nPrivate text\r\n" +
            "<card><title>First</title></card>\r\n<card><title>Second</title><text>{n}</text></card>\r\n```"
        val doc = RikkaUiParser.parse(source)
        val cards = doc.children.filterIsInstance<RikkaNode.ElementNode>().filter { it.name == "card" }
        assertEquals(2, cards.size)
        val pinned = RikkaUiDataBridge.pinSource(source, doc, cards.last())!!
        assertEquals("<state n={1} />\n<card><title>Second</title><text>{n}</text></card>", pinned)
        assertFalse(pinned.contains("Private"))
        assertFalse(pinned.contains("First"))
        val mixed = "intro\n```rikka-ui\n<card>One</card>\n```\nprivate\n```rikka-ui\n<card>Two</card>\n```"
        val mixedDoc = RikkaUiParser.parse(mixed)
        val last = mixedDoc.children.filterIsInstance<RikkaNode.ElementNode>().last()
        assertEquals("<card>Two</card>", RikkaUiDataBridge.pinSource(mixed, mixedDoc, last))
    }

    @Test
    fun `timer cannot copy or export while user button exports only its own card`() {
        val effects = mutableListOf<String>()
        val surface = RikkaUiSurface(
            onCopy = { effects.add(it) },
            onExportCard = { _, _ -> effects.add("document") },
            onToast = { effects.add(it) },
        )
        val action = RikkaUiExpr.parseProgram("""copy("text"); toast("notice"); exportCard("png"); n += 1""")
        surface.set("n", 0.0)
        surface.runHandler(action, origin = RikkaHandlerOrigin.TIMER_SYSTEM, exportPng = { effects.add("card") })
        assertTrue(effects.isEmpty())
        assertEquals(1.0, surface.get("n"))
        surface.runHandler(action, origin = RikkaHandlerOrigin.USER_BUTTON, exportPng = { effects.add("card") })
        assertEquals(listOf("text", "notice", "card"), effects)
    }

    @Test
    fun `QR code preserves Chinese and rejects oversize input without throwing`() {
        val matrix = requireNotNull(me.rerere.rikkahub.ui.components.ui.encodeQrCode("中文测试", 384))
        val pixels = IntArray(384 * 384) { if (matrix[it % 384, it / 384]) 0 else 0xffffff }
        val source = com.google.zxing.RGBLuminanceSource(384, 384, pixels)
        val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
        assertEquals("中文测试", com.google.zxing.qrcode.QRCodeReader().decode(bitmap).text)
        assertNull(me.rerere.rikkahub.ui.components.ui.encodeQrCode("a".repeat(3000), 384))
        assertNull(me.rerere.rikkahub.ui.components.ui.encodeQrCode("", 384))
    }


    @Test
    fun `legacy blocks retain their original parser inside a declarative message`() {
        val doc = RikkaUiParser.parse("""
            <state x={2} />
            <kpi-grid><kpi label="score" value="9.5" /></kpi-grid>
            <media-card title="old">**Hello** <badge tone="ok">ok</badge></media-card>
            <gallery><photo query="mountain" /></gallery>
            <link-card href="https://example.org" />
            <video-card href="https://example.org/video" />
            <card>{x}</card>
            `<kpi-grid>example</kpi-grid>`
        """.trimIndent())
        val legacy = doc.children.filterIsInstance<RikkaNode.LegacyBlock>()
            .map { RichContentParser.parse(it.source).single() }
        assertEquals(5, legacy.size)
        assertEquals("9.5", (legacy[0] as RichBlock.KpiGrid).items.single().value)
        assertTrue((legacy[1] as RichBlock.MediaCard).body.contains("<badge"))
        assertTrue(legacy[2] is RichBlock.Gallery)
        assertTrue(legacy[3] is RichBlock.LinkCard)
        assertTrue(legacy[4] is RichBlock.VideoCard)
        assertTrue(doc.children.any { it is RikkaNode.ElementNode && it.name == "card" })
    }

    @Test
    fun `legacy semantic HTML fences and following declarative cards are both preserved`() {
        val html = "<details><summary>Summary</summary><p>Data</p></details>"
        val fence = "```rikka-ui\n$html\n```"
        assertTrue(RikkaUiFormatDetector.isLegacyHtmlWidget(html))
        assertTrue(RikkaUiFormatDetector.isLegacyHtmlWidget("<figure>Old widget</figure>"))
        assertFalse(RikkaUiFormatDetector.isLegacyHtmlWidget("<Button>Click</Button>"))
        assertFalse(RikkaUiFormatDetector.isDeclarativeRikkaUi(fence))
        val mixed = RikkaUiParser.parse("```rikka-ui\n<card>New</card>\n```\nExplanation\n$fence")
        assertEquals(html, mixed.children.filterIsInstance<RikkaNode.LegacyHtmlWidget>().single().html)
        assertTrue(mixed.children.any { it is RikkaNode.Markdown && "Explanation" in it.text })
    }

    @Test
    fun `latex groups survive alongside reactive expressions and partial streams`() {
        val formulas = listOf(
            "\$\$\\frac{a}{b} = \\sqrt{x}\$\$", "\$x^{n}\$", "\\(\\sqrt{x}\\)", "\\[\\frac{1}{2}\\]",
        )
        for (formula in formulas) {
            val doc = RikkaUiParser.parse("<card>$formula {total}</card>")
            val children = (doc.children.single() as RikkaNode.ElementNode).children
            assertEquals(formula, (children.first() as RikkaNode.Markdown).text.trim())
            assertEquals("total", children.filterIsInstance<RikkaNode.ExprNode>().single().src)
        }
        val partial = "\$\$\\frac{x}{"
        val doc = RikkaUiParser.parse(partial, streaming = true)
        assertEquals(partial, (doc.children.single() as RikkaNode.Markdown).text)
    }

    @Test
    fun `currency prefixes do not turn adjacent reactive labels into one formula`() {
        val source = "<text>\${price}</text><text>\${total}</text>"
        for (streaming in listOf(false, true)) {
            val nodes = RikkaUiParser.parse(source, streaming).children
            assertEquals(listOf("price", "total"), nodes.map {
                (it as RikkaNode.ElementNode).children.filterIsInstance<RikkaNode.ExprNode>().single().src
            })
        }
    }

    @Test
    fun `one expansion budget covers sibling loops grids SVG and templates`() {
        fun expand(text: String): List<RikkaNode>? {
            val doc = RikkaUiParser.parse(text)
            val surface = RikkaUiSurface()
            surface.update(doc)
            return RikkaUiExpansion(surface).expand(doc.children)
        }
        val many = "{#each 500 as i}{#each 500 as j}<text>{j}</text>{/each}{/each}"
        assertNull(expand(many))
        assertNull(expand("<grid>$many</grid>"))
        assertNull(expand("<svg viewBox=\"0 0 20 20\">$many</svg>"))
        assertNull(expand("<define name=\"Tree\"><Tree/><Tree/></define><Tree/>"))
        assertNull(expand("{#each 500 as i}<divider/>{/each}".repeat(3)))
        assertNotNull(expand("{#if false}$many{:else}<card>ok</card>{/if}"))
        assertNotNull(expand("{#each 5 as i}{#each 3 as j}<text>{j}</text>{/each}{/each}"))
    }

    @Test
    fun `template slots retain loop caller scope and update when state changes`() {
        val doc = RikkaUiParser.parse("""
            <state count={2} />
            <define name="Panel"><grid><slot /></grid></define>
            {#each count as i}<Panel><text>{i}</text></Panel>{/each}
        """.trimIndent())
        val surface = RikkaUiSurface()
        surface.update(doc)
        fun values() = RikkaUiExpansion(surface).expand(doc.children)!!.map {
            val template = (it as RikkaNode.Scoped).children.single() as RikkaNode.Scoped
            val grid = template.children.single() as RikkaNode.ElementNode
            val slot = grid.children.single() as RikkaNode.Scoped
            val text = slot.children.single() as RikkaNode.ElementNode
            surface.evalExpr((text.children.single() as RikkaNode.ExprNode).expr, slot.scope)
        }
        assertEquals(listOf(0.0, 1.0), values())
        surface.set("count", 1.0)
        assertEquals(listOf(0.0), values())
    }

    @Test
    fun `format detector cleanly separates legacy HTML rikka-ui from declarative rikka-ui`() {
        val legacyHtml = """
            ```rikka-ui
            <div class="w-card"><div class="w-title">Speed</div><canvas id="c"></canvas></div>
            <script>const x = document.getElementById('c');</script>
            ```
        """.trimIndent()
        assertTrue(RikkaUiFormatDetector.isLegacyHtmlWidget("""<div class="w-card">Hi</div><script>1</script>"""))
        assertFalse(RikkaUiFormatDetector.isDeclarativeRikkaUi(legacyHtml))

        val declarativeBare = """
            <state unit="C" />
            <derive temp={unit === "C" ? 18 : 64} />
            今日气温 **{temp}°{unit}**。
            <card padding={3}><MetricRow label="温度" value="{temp}°" icon="thermometer" /></card>
        """.trimIndent()
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi(declarativeBare))
        assertFalse(RikkaUiFormatDetector.isLegacyHtmlWidget(declarativeBare))

        val declarativeFenced = """
            ```rikka-ui
            <card><title>天气</title><badge icon="sun">晴</badge></card>
            ```
        """.trimIndent()
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi(declarativeFenced))
        assertFalse(RikkaUiFormatDetector.isDeclarativeRikkaUi("```xml\n<card>code sample</card>\n```"))
        assertFalse(RikkaUiFormatDetector.isDeclarativeRikkaUi("普通 Markdown 回答 <30% 且 x < y"))
    }

    @Test
    fun `parser never throws on null, streaming truncations, or malformed nesting`() {
        val emptyDoc = RikkaUiParser.parse(null, streaming = false)
        assertTrue(emptyDoc.children.isEmpty())

        val streamingPartial = """
            <state x={10} />
            <card><text>Value: {x * 2</text><MetricRow label="Unfini
        """.trimIndent()
        val sDoc = RikkaUiParser.parse(streamingPartial, streaming = true)
        assertFalse(sDoc.complete)

        // Auto-unwraps ```rikka-ui and ```rikka-iui fences
        val wrapped = "```rikka-ui\n<card><title>OK</title></card>\n```"
        val unwrappedDoc = RikkaUiParser.parse(wrapped, streaming = false)
        assertEquals(1, unwrappedDoc.children.size)
        assertEquals("card", (unwrappedDoc.children[0] as RikkaNode.ElementNode).name)

        // Preserves embedded legacy HTML widget and artifact refs
        val mixed = """
            <card><title>新卡片</title></card>
            <artifact id="art_42" />
            ```rikka-ui
            <div class="w-card">Legacy</div>
            ```
        """.trimIndent()
        val mDoc = RikkaUiParser.parse(mixed, streaming = false)
        assertTrue(mDoc.children.any { it is RikkaNode.ElementNode && it.name == "card" })
        assertTrue(mDoc.children.any { it is RikkaNode.ArtifactRef && it.id == "art_42" })
        assertTrue(mDoc.children.any { it is RikkaNode.LegacyHtmlWidget })
    }

    @Test
    fun `sandboxed expression engine evaluates reactive formulas, blocks escapes and recursion DoS`() {
        val surface = RikkaUiSurface()
        val doc = RikkaUiParser.parse(
            """
            <state servings={4} items={[1, 2, 3]} />
            <derive flour={round(servings * 75)} total={sum(items.map((x) => x * 10))} />
            """.trimIndent()
        )
        surface.update(doc)
        assertEquals(300.0, surface.get("flour"))
        assertEquals(60.0, surface.get("total"))

        // Action mutation triggers reactive recompute
        surface.runHandler(RikkaUiExpr.parseProgram("servings = 6; items.push(4)"))
        assertEquals(450.0, surface.get("flour"))
        assertEquals(100.0, surface.get("total"))

        // Sandbox escape blocked
        val escapeVal = surface.evalExpr(RikkaUiExpr.parseExpression("({}).constructor"))
        assertNull(escapeVal)

        // Infinite recursion safely caught without crashing JVM
        val recDoc = RikkaUiParser.parse("""<derive f={(n) => f(n + 1)} />""")
        surface.update(recDoc)
        assertNull(surface.evalExpr(RikkaUiExpr.parseExpression("f(1)")))

        // NaN and Infinity hidden by displayValue
        assertNull(RikkaUiExpr.displayValue(Double.NaN))
        assertNull(RikkaUiExpr.displayValue(Double.POSITIVE_INFINITY))
        assertEquals("42", RikkaUiExpr.displayValue(42.0))
    }

    @Test
    fun `static checker catches raw html, svg style, circular derive, and segmented state mismatch`() {
        val valid = """
            <state unit="C" />
            <derive t={unit === "C" ? 20 : 68} />
            <card padding={3}>
              <Segmented options={[{ value: "C", label: "°C" }, { value: "F", label: "°F" }]} bind:value={unit} block />
              <MetricRow label="温度" value="{t}°" icon="thermometer" />
            </card>
        """.trimIndent()
        val okRes = RikkaUiChecker.check(valid)
        assertTrue("Expected valid declarative UI, got: ${okRes.issues}", okRes.ok)

        val badHtml = """<div class="box"><span>raw</span></div>"""
        val htmlRes = RikkaUiChecker.check(badHtml)
        assertFalse(htmlRes.ok)
        assertTrue(htmlRes.issues.any { it.code == "blocked-html" })

        val badSvgStyle = """<svg viewBox="0 0 100 100"><style>rect{fill:red}</style><rect width="10" height="10" /></svg>"""
        val svgStyleRes = RikkaUiChecker.check(badSvgStyle)
        assertFalse(svgStyleRes.ok)
        assertTrue(svgStyleRes.issues.any { it.code == "blocked-style" })

        val badCycle = """<derive a={b + 1} b={a + 1} /><text>{a}</text>"""
        val cycleRes = RikkaUiChecker.check(badCycle)
        assertFalse(cycleRes.ok)
        assertTrue(cycleRes.issues.any { it.message.contains("circular dependency") })

        val badSeg = """<state unit="K" /><Segmented options={[{ value: "C", label: "°C" }, { value: "F", label: "°F" }]} bind:value={unit} />"""
        val segRes = RikkaUiChecker.check(badSeg)
        assertFalse(segRes.ok)
        assertTrue(segRes.issues.any { it.code == "unknown-value" })
    }

    @Test
    fun `icon registry provides 50 multi-color icons and normalizes prefixes, aliases, and fallback`() {
        assertEquals(50, RikkaUiColorIcons.SUPPORTED_NAMES.size)
        assertTrue(RikkaUiColorIcons.hasColorIcon("cloud-sun"))
        assertTrue(RikkaUiColorIcons.hasColorIcon("trophy"))
        assertTrue(RikkaUiColorIcons.hasColorIcon("coins"))
        assertTrue(RikkaUiColorIcons.hasColorIcon("rocket"))
        assertTrue(RikkaUiColorIcons.hasColorIcon("shield-check"))

        assertEquals("cloud-sun", RikkaUiIcons.normalizeName("partly-cloudy"))
        assertEquals("sun", RikkaUiIcons.normalizeName("lucide:SunIcon"))
        assertEquals("cloud-rain", RikkaUiIcons.normalizeName("rainy"))
        assertNotNull(RikkaUiIcons.resolveLucideVector("weather-rain-heavy"))
        assertNotNull(RikkaUiIcons.resolveLucideVector("lucide:sun"))
        assertNotNull(RikkaUiIcons.resolveLucideVector("house"))
    }

    @Test
    fun `plain text projector converts declarative rikka-ui cleanly for Telegram fallback`() {
        val ui = """
            <state temp={22} />
            <card>
              <title>杭州天气</title>
              <MetricRow label="温度" value="22°C" />
              <Callout title="建议">适合出行</Callout>
            </card>
        """.trimIndent()
        val projected = RikkaUiChecker.projectToPlainText(ui)
        assertTrue(projected.contains("杭州天气"))
        assertTrue(projected.contains("温度: 22°C"))
        assertTrue(projected.contains("适合出行"))
        assertFalse(projected.contains("<card>"))
    }

    @Test
    fun `format detector does not hijack plain technical markdown mentioning html title or link`() {
        val plainHtmlExplanation = "In HTML, use <title> inside <head> and <link rel=\"stylesheet\"> for CSS, or <svg> elements."
        assertFalse(RikkaUiFormatDetector.isDeclarativeRikkaUi(plainHtmlExplanation))
    }

    @Test
    fun `complex interactive circuit game state, derive, svg, chart, and bindings work end-to-end`() {
        val circuitUi = """
            <state level={0} inputs="0101" moves={0} tab="board" />
            <derive
              a={Number(inputs[0])}
              b={Number(inputs[1])}
              c={Number(inputs[2])}
              d={Number(inputs[3])}
              g1={a && b ? 1 : 0}
              g2={c || d ? 1 : 0}
              out={g1 !== g2 ? 1 : 0}
              solved={out === 1}
              chartRows={[
                { name: "Gate 1", value: g1 * 100 },
                { name: "Gate 2", value: g2 * 100 },
                { name: "Output", value: out * 100 }
              ]}
            />
            <card padding={3} gap={2}>
              <row justify="between" align="center">
                <title level={3} size="md">CVP Circuit Solver</title>
                <badge color={solved ? "success" : "warning"} icon={solved ? "circle-check" : "zap"}>
                  {solved ? "Solved" : "Unsolved"}
                </badge>
              </row>
              <Segmented
                options={[{ value: "board", label: "电路图" }, { value: "stats", label: "统计" }]}
                bind:value={tab}
                block
              />
              {#if tab === "board"}
                <svg viewBox="0 0 320 140">
                  <defs>
                    <linearGradient id="wireOn" x1="0" y1="0" x2="1" y2="0">
                      <stop offset="0%" stop-color="accent" />
                      <stop offset="100%" stop-color="success" />
                    </linearGradient>
                  </defs>
                  <line x1="40" y1="40" x2="140" y2="70" stroke={a === 1 ? "url(#wireOn)" : "border"} stroke-width="3" />
                  <g on:click={inputs = (a === 1 ? "0" : "1") + inputs.slice(1); moves = moves + 1}>
                    <circle cx="40" cy="40" r="16" fill={a === 1 ? "accent" : "surface"} />
                    <text x="40" y="45" text-anchor="middle">{a}</text>
                  </g>
                </svg>
                <Button on:click={inputs = "1" + inputs.slice(1); moves = moves + 1}>Toggle A</Button>
              {:else}
                <Chart type="bar" data={chartRows} x="name" y="value" height={160} unit="%" />
              {/if}
            </card>
        """.trimIndent()

        val check = RikkaUiChecker.check(circuitUi)
        assertTrue("Expected valid circuit UI, got: ${check.issues}", check.ok)

        val doc = RikkaUiParser.parse(circuitUi, streaming = false)
        assertTrue(doc.complete)

        val surface = RikkaUiSurface()
        surface.update(doc)
        // Initial inputs = "0101" -> a=0, b=1 -> g1=0; c=0, d=1 -> g2=1; out = (0 !== 1) = 1
        assertEquals(0.0, surface.get("g1"))
        assertEquals(1.0, surface.get("g2"))
        assertEquals(1.0, surface.get("out"))
        assertEquals(true, surface.get("solved"))

        // Simulate clicking Toggle A: inputs becomes "1101" -> g1=1, g2=1 -> out=0
        surface.runHandler(RikkaUiExpr.parseProgram("""inputs = "1" + inputs.slice(1); moves = moves + 1"""))
        assertEquals("1101", surface.get("inputs"))
        assertEquals(1.0, surface.get("moves"))
        assertEquals(1.0, surface.get("g1"))
        assertEquals(0.0, surface.get("out"))
        assertEquals(false, surface.get("solved"))
    }

    @Test
    fun `streaming partial updates preserve existing user state while appending new chunks`() {
        val surface = RikkaUiSurface()
        val chunk1 = """
            <state speed={120} />
            <derive doubled={speed * 2} />
            <card><text>Speed: {speed}</text>
        """.trimIndent()
        surface.update(RikkaUiParser.parse(chunk1, streaming = true))
        assertEquals(120.0, surface.get("speed"))
        assertEquals(240.0, surface.get("doubled"))

        // User drags slider to 300 while model is still streaming
        surface.writeBinding(RikkaUiExpr.parseExpression("speed"), 300.0)
        assertEquals(300.0, surface.get("speed"))
        assertEquals(600.0, surface.get("doubled"))

        // Next streaming chunk arrives — user's interactive state MUST NOT be reset back to 120
        val chunk2 = """
            <state speed={120} />
            <derive doubled={speed * 2} />
            <card><text>Speed: {speed}</text><MetricRow label="Doubled" value="{doubled}" /></card>
        """.trimIndent()
        surface.update(RikkaUiParser.parse(chunk2, streaming = false))
        assertEquals(300.0, surface.get("speed"))
        assertEquals(600.0, surface.get("doubled"))
    }

    @Test
    fun `BotPrompts degrades declarative RIKKA_UI artifact to plain text when description is empty`() {
        val artifact = me.rerere.rikkahub.data.bot.TaskArtifact(
            id = "art_ui_1",
            taskConversationId = kotlin.uuid.Uuid.random(),
            type = me.rerere.rikkahub.data.bot.ArtifactType.RIKKA_UI,
            title = "旅行速度对比",
            description = "",
            content = """<card><title>下界蓝冰船</title><MetricRow label="等效速度" value="582 格/秒" /></card>""",
            mimeType = "text/x-rikka-ui",
        )
        val degraded = me.rerere.rikkahub.data.bot.degradeArtifactTagsForPlainText(
            text = "结果如下：<artifact id=\"art_ui_1\" />",
            resolver = { if (it == "art_ui_1") artifact else null },
        )
        assertTrue(degraded.contains("[旅行速度对比]"))
        assertTrue(degraded.contains("下界蓝冰船"))
        assertTrue(degraded.contains("等效速度: 582 格/秒"))
        assertFalse(degraded.contains("<card>"))
    }

    @Test
    fun `stageAndSanitizeArtifactsStrict accepts legacy HTML and valid declarative RIKKA_UI, rejects invalid declarative UI`() =
        kotlinx.coroutines.runBlocking {
            val taskId = kotlin.uuid.Uuid.random()
            val legacyHtml = me.rerere.rikkahub.data.bot.TaskArtifact(
                id = "legacy_1",
                taskConversationId = taskId,
                type = me.rerere.rikkahub.data.bot.ArtifactType.RIKKA_UI,
                title = "Legacy Widget",
                description = "Old HTML card",
                content = """<div class="w-card">Legacy</div><script>1</script>""",
                mimeType = "text/html",
            )
            val validDecl = me.rerere.rikkahub.data.bot.TaskArtifact(
                id = "decl_1",
                taskConversationId = taskId,
                type = me.rerere.rikkahub.data.bot.ArtifactType.RIKKA_UI,
                title = "Declarative Card",
                description = "New native card",
                content = """<card padding={3}><MetricRow label="Score" value="98" icon="trophy" /></card>""",
            )
            val invalidDecl = me.rerere.rikkahub.data.bot.TaskArtifact(
                id = "bad_decl_1",
                taskConversationId = taskId,
                type = me.rerere.rikkahub.data.bot.ArtifactType.RIKKA_UI,
                title = "Broken Mixed Card",
                description = "Leaked div inside card",
                content = """<card><div>forbidden raw html</div></card>""",
            )

            val result = me.rerere.rikkahub.data.bot.stageAndSanitizeArtifactsStrict(
                artifacts = listOf(legacyHtml, validDecl, invalidDecl),
                taskConversationId = taskId,
            )
            assertEquals(2, result.staged.size)
            assertEquals("text/html", result.staged.first { it.id == "legacy_1" }.mimeType)
            assertEquals("text/x-rikka-ui", result.staged.first { it.id == "decl_1" }.mimeType)
            assertEquals(1, result.rejectedReasons.size)
            assertTrue(result.rejectedReasons[0].contains("invalid_rikka_ui"))
        }

    @Test
    fun `adaptive row planner prevents nested row and long title from crushing trailing badge or short text into vertical column`() {
        // Simulates <row justify="between"><row><icon/><title>超长标题...</title></row><badge>推荐方案</badge></row>
        // inside a 300px card with 8px gap.
        val plan = RikkaUiLayoutPlanner.computeAdaptiveRowPlan(
            items = listOf(
                RowItemMeasure(index = 0, kind = RowItemKind.FLEX_FLOW, naturalWidthPx = 300),
                RowItemMeasure(index = 1, kind = RowItemKind.COMPACT_ATOM, naturalWidthPx = 68),
            ),
            availWidthPx = 300,
            gapPx = 8,
            explicitWrap = false,
            minTextColPx = 84,
            minBlockColPx = 124,
            minButtonColPx = 68,
        )
        assertEquals(1, plan.lines.size)
        val line = plan.lines.single()
        // Badge keeps its full 68px natural width; title wraps cleanly in remaining 224px (>= 84px floor)
        assertEquals(224, line[0].allocatedWidthPx)
        assertEquals(68, line[1].allocatedWidthPx)
        assertFalse(line[1].needsRemeasure)

        // Short trailing <text>2026-12</text> (54px < 84px floor) also stays intact on 1 line
        val titleAndDate = RikkaUiLayoutPlanner.computeAdaptiveRowPlan(
            items = listOf(
                RowItemMeasure(index = 0, kind = RowItemKind.FLEX_FLOW, naturalWidthPx = 290),
                RowItemMeasure(index = 1, kind = RowItemKind.FLEX_FLOW, naturalWidthPx = 54),
            ),
            availWidthPx = 300,
            gapPx = 8,
            explicitWrap = false,
            minTextColPx = 84,
            minBlockColPx = 124,
            minButtonColPx = 68,
        )
        assertEquals(1, titleAndDate.lines.size)
        assertEquals(238, titleAndDate.lines.single()[0].allocatedWidthPx)
        assertEquals(54, titleAndDate.lines.single()[1].allocatedWidthPx)
    }

    @Test
    fun `adaptive row planner stops unweighted long text from starving sibling box and wraps cramped 3-box rows`() {
        // <row><box>Left</box><text>Very long right description...</text></row> in 300px card:
        // Previously unweighted <text> took ~290px and crushed <box> into a 10px vertical column.
        val boxAndText = RikkaUiLayoutPlanner.computeAdaptiveRowPlan(
            items = listOf(
                RowItemMeasure(index = 0, kind = RowItemKind.CONTAINER_BLOCK, naturalWidthPx = 260),
                RowItemMeasure(index = 1, kind = RowItemKind.FLEX_FLOW, naturalWidthPx = 290),
            ),
            availWidthPx = 300,
            gapPx = 8,
            explicitWrap = false,
            minTextColPx = 84,
            minBlockColPx = 124,
            minButtonColPx = 68,
        )
        assertEquals(1, boxAndText.lines.size)
        val cells = boxAndText.lines.single()
        assertTrue("Box must keep >= 124px readable floor, got ${cells[0].allocatedWidthPx}", cells[0].allocatedWidthPx >= 124)
        assertTrue("Text must keep >= 84px readable floor, got ${cells[1].allocatedWidthPx}", cells[1].allocatedWidthPx >= 84)
        assertEquals(292, cells[0].allocatedWidthPx + cells[1].allocatedWidthPx)

        // 3 prose <box> columns in a 296px mobile card cannot each keep 124px -> wraps to 2 equal boxes + 1 full-width box
        val threeBoxes = RikkaUiLayoutPlanner.computeAdaptiveRowPlan(
            items = listOf(
                RowItemMeasure(index = 0, kind = RowItemKind.CONTAINER_BLOCK, naturalWidthPx = 220),
                RowItemMeasure(index = 1, kind = RowItemKind.CONTAINER_BLOCK, naturalWidthPx = 220),
                RowItemMeasure(index = 2, kind = RowItemKind.CONTAINER_BLOCK, naturalWidthPx = 220),
            ),
            availWidthPx = 296,
            gapPx = 8,
            explicitWrap = false,
            minTextColPx = 84,
            minBlockColPx = 124,
            minButtonColPx = 68,
        )
        assertEquals(2, threeBoxes.lines.size)
        assertEquals(listOf(144, 144), threeBoxes.lines[0].map { it.allocatedWidthPx })
        assertEquals(listOf(296), threeBoxes.lines[1].map { it.allocatedWidthPx })
    }

    @Test
    fun `key-value row planner stacks cleanly inside narrow 2-column grid cards instead of vertical-wrapping labels`() {
        // Inside a 144px-wide 2-column <grid> card:
        // <MetricRow label="月均综合算力成本" value="¥12,480 / 月" icon="coins" />
        val narrowMetric = RikkaUiLayoutPlanner.computeKeyValueRowPlan(
            availWidthPx = 144,
            gapPx = 10,
            leadNaturalPx = 132,
            trailNaturalPx = 98,
            minLeadReadablePx = 102,
            minTrailReadablePx = 64,
        )
        assertTrue("Narrow card with wide value must stack instead of squeezing label to 36px", narrowMetric.stacked)
        assertEquals(144, narrowMetric.leadWidthPx)

        // Short value ("60%", 34px) in the same 144px card still fits side-by-side without stacking!
        val shortValueMetric = RikkaUiLayoutPlanner.computeKeyValueRowPlan(
            availWidthPx = 144,
            gapPx = 10,
            leadNaturalPx = 132,
            trailNaturalPx = 32,
            minLeadReadablePx = 102,
            minTrailReadablePx = 64,
        )
        assertFalse(shortValueMetric.stacked)
        assertEquals(102, shortValueMetric.leadWidthPx)
        assertEquals(32, shortValueMetric.trailWidthPx)

        // <Stepper> (fixed 114px pill, trailCanWrap = false) inside 144px card stacks label above stepper
        val narrowStepper = RikkaUiLayoutPlanner.computeKeyValueRowPlan(
            availWidthPx = 144,
            gapPx = 8,
            leadNaturalPx = 110,
            trailNaturalPx = 114,
            minLeadReadablePx = 78,
            minTrailReadablePx = 108,
            trailCanWrap = false,
        )
        assertTrue(narrowStepper.stacked)
        assertEquals(144, narrowStepper.leadWidthPx)
        assertEquals(114, narrowStepper.trailWidthPx)
    }

    @Test
    fun `R-3 expression engine fixes percent, parseInt, compound assignments, and destructured each Alias`() {
        val surface = RikkaUiSurface()
        val doc = RikkaUiParser.parse(
            """
            <state
              a={null}
              b={0}
              c={3}
              p={2}
              items={[{ title: "Task 1", done: false }, { title: "Task 2", done: true }]}
              pairs={[[10, 20]]}
            />
            {#each items as { title, done }}
              <Toggle label={title} bind:checked={done} />
            {/each}
            {#each pairs as [x, y]}
              <Stepper label="X" bind:value={x} />
            {/each}
            """.trimIndent(),
            streaming = false,
        )
        surface.update(doc)

        // percent(ratio, d) unified ratio semantics
        assertEquals("65%", surface.evalExpr(RikkaUiExpr.parseExpression("percent(0.65)")))
        assertEquals("65.4%", surface.evalExpr(RikkaUiExpr.parseExpression("percent(0.654, 1)")))
        assertEquals("125%", surface.evalExpr(RikkaUiExpr.parseExpression("percent(1.25)")))

        // JS-compatible parseInt
        assertEquals(3.0, surface.evalExpr(RikkaUiExpr.parseExpression("parseInt(\"3.5\")")))
        assertEquals(42.0, surface.evalExpr(RikkaUiExpr.parseExpression("parseInt(\"42px\")")))
        assertEquals(-16.0, surface.evalExpr(RikkaUiExpr.parseExpression("parseInt(\"-0x10\")")))
        assertTrue((surface.evalExpr(RikkaUiExpr.parseExpression("parseInt(\"abc\")")) as Double).isNaN())

        // Compound assignments: ??=, ||=, &&=, **=
        surface.runHandler(RikkaUiExpr.parseProgram("a ??= 7; b ||= 9; c &&= 5; p **= 3"))
        assertEquals(7.0, surface.get("a"))
        assertEquals(9.0, surface.get("b"))
        assertEquals(5.0, surface.get("c"))
        assertEquals(8.0, surface.get("p"))

        // Short-circuit check: a is already non-null, so ??= does not overwrite
        surface.runHandler(RikkaUiExpr.parseProgram("a ??= 99"))
        assertEquals(7.0, surface.get("a"))

        // Destructured {#each} preserves Alias for two-way bindings
        val expanded = RikkaUiExpansion(surface).expand(doc.children)!!
        val toggles = mutableListOf<Pair<RikkaNode.ElementNode, RikkaUiExpr.RikkaScope>>()
        val steppers = mutableListOf<Pair<RikkaNode.ElementNode, RikkaUiExpr.RikkaScope>>()
        fun collect(nodes: List<RikkaNode>, scope: RikkaUiExpr.RikkaScope) {
            for (n in nodes) {
                when (n) {
                    is RikkaNode.Scoped -> collect(n.children, n.scope)
                    is RikkaNode.ElementNode -> {
                        if (n.name == "Toggle") toggles.add(n to scope)
                        if (n.name == "Stepper") steppers.add(n to scope)
                        collect(n.children, scope)
                    }
                    else -> {}
                }
            }
        }
        collect(expanded, surface.rootScope)
        assertEquals(2, toggles.size)
        val firstBind = (toggles[0].first.attrs.first { it.name == "bind:checked" }.value as RikkaAttrValue.ExprVal).expr
        surface.writeBinding(firstBind, true, toggles[0].second)
        @Suppress("UNCHECKED_CAST")
        val updatedItems = surface.get("items") as List<Map<String, Any?>>
        assertEquals(true, updatedItems[0]["done"])

        assertEquals(1, steppers.size)
        val xBind = (steppers[0].first.attrs.first { it.name == "bind:value" }.value as RikkaAttrValue.ExprVal).expr
        surface.writeBinding(xBind, 99.0, steppers[0].second)
        @Suppress("UNCHECKED_CAST")
        val updatedPairs = surface.get("pairs") as List<List<Any?>>
        assertEquals(99.0, updatedPairs[0][0])
    }

    @Test
    fun `R-5 line and spark charts auto-fit narrow non-zero ranges while bar keeps zero baseline`() {
        val (lineMin, lineMax) = computeChartYRange("line", listOf(36.5, 37.2, 38.0))
        assertTrue("Line chart should not force 0 baseline on body temp, got $lineMin", lineMin > 36.0 && lineMin < 36.5)
        assertTrue("Line chart should pad above max, got $lineMax", lineMax > 38.0 && lineMax < 38.5)

        val (sparkMin, sparkMax) = computeChartYRange("spark", listOf(98.0, 99.0, 100.0))
        assertTrue(sparkMin > 97.0 && sparkMin < 98.0)
        assertTrue(sparkMax > 100.0 && sparkMax < 101.0)

        val (barMin, barMax) = computeChartYRange("bar", listOf(36.5, 38.0))
        assertEquals(0.0, barMin, 1e-6)
        assertEquals(38.0, barMax, 1e-6)
    }

    @Test
    fun `R-6 parser and checker fix streaming currency, unclosed artifact, markers, and dynamic blocked URLs`() {
        // 1. Streaming `$19 and {tax}` must not swallow `{tax}` as unclosed math
        val currencyDoc = RikkaUiParser.parse("<state tax={2} /><text>Price is \$19 and {tax} USD</text>", streaming = true)
        val textEl = currencyDoc.children.filterIsInstance<RikkaNode.ElementNode>().first { it.name == "text" }
        assertTrue(
            "Streaming currency prefix must preserve trailing {tax} ExprNode",
            textEl.children.any { it is RikkaNode.ExprNode },
        )

        // 2. Unclosed `<artifact id="a">` must NOT delete intermediate prose up to a later `</artifact>`
        val artDoc = RikkaUiParser.parse(
            """<artifact id="a">Important prose in between<artifact id="b" /></artifact>""",
            streaming = false,
        )
        val hasProse = artDoc.children.any { it is RikkaNode.Markdown && it.text.contains("Important prose") }
        assertTrue("Unclosed <artifact> must preserve following prose", hasProse)

        // 3. Attribute-less declarative markers detected while keeping plain HTML doc explanation false
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi("结论：<badge>推荐</badge>"))
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi("<list><list-item>第一项</list-item></list>"))
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi("<title>月度汇总</title>"))
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi("<Collapsible title=\"详情\">内容</Collapsible>"))
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi("<Gauge value={75} max={100} />"))
        assertFalse(
            RikkaUiFormatDetector.isDeclarativeRikkaUi(
                "In HTML, use <title> inside <head> and <link rel=\"stylesheet\"> for CSS, or <svg> elements."
            )
        )

        // 4. Dynamic template URL & xlink:href blocked schemes caught
        val badUrlCheck = RikkaUiChecker.check(
            """
            <state x="alert(1)" />
            <card>
              <link href="javascript:{x}">Bad 1</link>
              <link xlink:href="data:text/html,<script>1</script>">Bad 2</link>
              <link href={`vbscript:${'$'}{x}`}>Bad 3</link>
            </card>
            """.trimIndent()
        )
        val blockedCount = badUrlCheck.issues.count { it.code == "blocked-url" }
        assertEquals(3, blockedCount)
    }

    @Test
    fun `v2 data bridge parses json and csv artifacts, builds csv export, and enforces 64KB persist quota`() {
        val csv = listOf(
            "region,month,rev,note",
            "APAC,2026-01,120.5,\"Growth, strong\"",
            "EMEA,2026-01,95,\"Steady \"\"Q1\"\"\"",
        ).joinToString("\n")
        @Suppress("UNCHECKED_CAST")
        val rows = RikkaUiDataBridge.parseArtifactPayload(csv, format = "csv") as List<Map<String, Any?>>
        assertEquals(2, rows.size)
        assertEquals("APAC", rows[0]["region"])
        assertEquals("2026-01", rows[0]["month"])
        assertEquals(120.5, rows[0]["rev"])
        assertEquals("Growth, strong", rows[0]["note"])
        assertEquals("Steady \"Q1\"", rows[1]["note"])

        val jsonArr = """[{"k":"a","v":42,"ok":true}]"""
        @Suppress("UNCHECKED_CAST")
        val parsedJson = RikkaUiDataBridge.parseArtifactPayload(jsonArr, format = "auto") as List<Map<String, Any?>>
        assertEquals(1, parsedJson.size)
        assertEquals(42.0, parsedJson[0]["v"])
        assertEquals(true, parsedJson[0]["ok"])

        // CSV export roundtrip with BOM and RFC-4180 escaping
        val exported = RikkaUiDataBridge.toCsv(rows, listOf("region" to "地区", "note" to "备注"))
        assertTrue(exported.startsWith("\uFEFF"))
        assertTrue(exported.contains("\"Growth, strong\""))
        assertTrue(exported.contains("\"Steady \"\"Q1\"\"\""))

        // Persist codec roundtrip & 64 KB quota cap
        val small = mapOf("count" to 5.0, "entries" to listOf(mapOf("mood" to "happy")))
        val encoded = RikkaUiDataBridge.encodeStateMap(small)
        assertNotNull(encoded)
        val decoded = RikkaUiDataBridge.decodeStateMap(encoded)
        assertEquals(5.0, decoded?.get("count"))

        val oversized = mapOf("blob" to "x".repeat(RikkaUiDataBridge.MAX_PERSIST_BYTES + 1024))
        assertNull("Payloads exceeding 64 KB must be rejected by persist codec", RikkaUiDataBridge.encodeStateMap(oversized))
    }

    @Test
    fun `v2 surface handles state persist, query, timer, and enforces Agentic reply and intent security boundaries`() {
        val persisted = linkedMapOf<String, Map<String, Any?>>(
            "mood_log" to mapOf("streak" to 12.0),
        )
        val replies = mutableListOf<Pair<String, Boolean>>()
        val intents = mutableListOf<RikkaUiIntentSpec>()

        val surface = RikkaUiSurface(
            onReply = { text, imm -> replies.add(text to imm) },
            onIntent = { intents.add(it) },
            onLoadPersisted = { persisted[it.name] },
            onSavePersisted = { k, v -> persisted[k.name] = v },
        )
        val doc = RikkaUiParser.parse(
            """
            <state persist="mood_log" streak={0} playing={true} />
            <query artifact="art_q4_metrics" format="csv" into="rows" />
            <timer interval={250} running={playing} maxTicks={100} on:tick={streak += 1; reply("auto", { immediate: true }); intent("timer", { seconds: 60 })} />
            <card>
              <Button on:click={reply("Go!", { immediate: true })}>Send</Button>
              <Button on:click={intent("timer", { seconds: 2700, title: "面团一次醒发" })}>Timer</Button>
            </card>
            """.trimIndent(),
            streaming = false,
        )
        surface.update(doc)

        // Persisted value restored over default
        assertEquals(12.0, surface.get("streak"))
        assertEquals("mood_log", surface.primaryPersistKey)

        // Query & Timer declarations collected and default-seeded
        assertEquals(1, surface.queries.size)
        assertEquals("art_q4_metrics", surface.queries[0].artifactId)
        assertEquals("rows", surface.queries[0].into)
        assertEquals(emptyList<Any?>(), surface.get("rows"))
        assertEquals(1, surface.timers.size)

        // Timer tick mutates state (and persists!), but CANNOT invoke reply() or intent()
        surface.runHandler(surface.timers[0].onTickExpr, origin = RikkaHandlerOrigin.TIMER_SYSTEM)
        assertEquals(13.0, surface.get("streak"))
        assertEquals(13.0, persisted["mood_log"]?.get("streak"))
        assertTrue("Timer must never trigger reply()", replies.isEmpty())
        assertTrue("Timer must never trigger intent()", intents.isEmpty())

        // Non-button user gesture downgrades immediate=true to draft (immediate=false)
        surface.runHandler(RikkaUiExpr.parseProgram("""reply("Draft me", { immediate: true })"""), origin = RikkaHandlerOrigin.USER_GESTURE)
        assertEquals(listOf("Draft me" to false), replies)

        // Explicit USER_BUTTON click allows immediate=true & intent()
        surface.runHandler(RikkaUiExpr.parseProgram("""reply("Go!", { immediate: true })"""), origin = RikkaHandlerOrigin.USER_BUTTON)
        assertEquals("Go!" to true, replies.last())

        surface.runHandler(
            RikkaUiExpr.parseProgram("""intent("timer", { seconds: 2700, title: "面团一次醒发" })"""),
            origin = RikkaHandlerOrigin.USER_BUTTON,
        )
        assertEquals(1, intents.size)
        val timerIntent = intents.single() as RikkaUiIntentSpec.Timer
        assertEquals(2700, timerIntent.seconds)
        assertEquals("面团一次醒发", timerIntent.title)
    }

    @Test
    fun `v2 checker validates all new components and prompt advertises v2 capabilities and Craft Floor guardrails`() {
        val v2Doc = """
            <state day="d1" loan={372.5} aqi={42} />
            <card exportable>
              <Tabs bind:value={day}>
                <Tab value="d1" label="Day 1" icon="plane">抵达上海</Tab>
                <Tab value="d2" label="Day 2" icon="compass">外滩漫步</Tab>
              </Tabs>
              <TextInput label="贷款总额" type="number" prefix="¥" suffix="万" bind:value={loan} />
              <Collapsible title="详细推导" badge="2 项" defaultOpen={false}>
                <Steps>
                  <Step title="探测环境" status="done" time="0.4s">完成</Step>
                  <Step title="生成报表" status="active">进行中</Step>
                </Steps>
              </Collapsible>
              <Flashcard front="什么是 KV-Cache？" back="缓存历史注意力的 Key/Value 张量。" hint="提示：前缀冻结" />
              <Quiz question="1+1=?" options={["1", "2", "3"]} answer={1} explanation="基础加法。" />
              <Gauge value={aqi} min={0} max={300} label="AQI" animate />
              <Chart type="radar" data={[{ k: "速度", a: 90 }, { k: "精度", a: 85 }, { k: "成本", a: 80 }]} x="k" y="a" animate />
              <Chart type="stacked-bar" data={[{ m: "Q1", a: 30, b: 20 }]} x="m" y={["a", "b"]} goal={60} animate />
              <QRCode value="https://example.com" label="扫码预览" size={160} />
            </card>
        """.trimIndent()
        val res = RikkaUiChecker.check(v2Doc)
        assertTrue("Expected zero checker errors for valid v2 markup, got: ${res.issues}", res.ok)

        val prompt = me.rerere.rikkahub.data.ai.IntelligentUi.buildPrompt(webSearchEnabled = true)
        assertFalse(prompt.contains("very top"))
        listOf(
            "before first use", "scope=\"local\"", "scope=\"conversation\"", "LaTeX", "editable chat draft",
            "reset(", "copy(", "toast(", "open(", "reply(", "intent(", "exportCard(",
            "<query ", "persist=", "<timer ", "<define ", "show={",
            "<Collapsible ", "<Tabs ", "<TextInput ", "<Steps>", "<Flashcard ", "<Quiz ", "<QRCode ", "<Gauge ",
            "radar", "stacked-bar", "goal={", "Avoid nesting `<card>` inside `<card>`", "percent(ratio, d)",
        ).forEach { token ->
            assertTrue("IntelligentUi prompt missing expected capability token: $token", prompt.contains(token))
        }
    }
}
