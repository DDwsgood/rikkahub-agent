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
}
