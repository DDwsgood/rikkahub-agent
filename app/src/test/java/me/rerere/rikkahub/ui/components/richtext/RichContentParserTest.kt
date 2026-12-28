package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RichContentParserTest {
    @Test
    fun `parses mixed markdown, kpi-grid, media-card, gallery, link-card, video-card and rikka-ui`() {
        val input = """
            先看结论 [citation,example.com](abc123)。

            <kpi-grid>
              <kpi label="2024众筹" value="127.5万美元" sub="8,224人" />
              <kpi label="2026特别版" value="210.5万美元" sub="6,501人" />
            </kpi-grid>

            <media-card img="https://covers.openlibrary.org/b/id/1-L.jpg" ratio="2:3" title="Cradle" subtitle="Will Wight" href="https://willwight.com" source="willwight.com">
            东方修炼体系改编代表作 <badge tone="ok">神作</badge>。
            </media-card>

            <link-card url="https://www.royalroad.com" title="Royal Road" desc="西方网文平台" />
            <video-card url="https://www.youtube.com/watch?v=dQw4w9WgXcQ" title="Intro Video" source="YouTube" />

            ```rikka-ui
            <div class="w-card">Hello</div>
            <script>console.log(1)</script>
            ```
        """.trimIndent()

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(6, blocks.size)
        assertTrue(blocks[0] is RichBlock.Markdown)
        val kpi = blocks[1] as RichBlock.KpiGrid
        assertEquals(2, kpi.items.size)
        assertEquals("127.5万美元", kpi.items[0].value)

        val media = blocks[2] as RichBlock.MediaCard
        assertEquals("Cradle", media.title)
        assertEquals("2:3", media.ratio)
        assertTrue(media.body.contains("<badge tone=\"ok\">"))

        val link = blocks[3] as RichBlock.LinkCard
        assertEquals("https://www.royalroad.com", link.url)

        val video = blocks[4] as RichBlock.VideoCard
        assertEquals("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", video.thumb)

        val widget = blocks[5] as RichBlock.Widget
        assertTrue(widget.complete)
        assertTrue(widget.html.contains("w-card"))
    }

    @Test
    fun `handles unclosed streaming rikka-ui and hides incomplete media-card`() {
        val streaming = """
            正在生成：
            ```rikka-ui
            <div class="w-card">partial
        """.trimIndent()
        val blocks = RichContentParser.parse(streaming, streaming = true)
        assertEquals(2, blocks.size)
        val widget = blocks[1] as RichBlock.Widget
        assertFalse(widget.complete)
    }

    @Test
    fun `unwraps accidental citation tags and rejects non-http urls`() {
        val unwrapped = RichContentParser.unwrapCitationWrappers("结果<citation>([citation,exa.ai](a1b2c3))</citation>完成")
        assertEquals("结果[citation,exa.ai](a1b2c3)完成", unwrapped)
        assertEquals("", RichContentParser.normalizeExternalUrl("javascript:alert(1)"))
        assertEquals(
            "https://i0.hdslb.com/bfs/archive/abc.jpg@672w_378h_1c.webp",
            RichContentParser.normalizeExternalUrl("https://i0.hdslb.com/bfs/archive/abc.jpg@100w_100h_1c.png"),
        )
    }

    @Test
    fun `tolerates embedded quotes inside CJK attribute values`() {
        val attrs = RichContentParser.parseAttrs("""src="https://a.com/x.jpg" caption="证明"经营"也能火" source="a.com"""")
        assertEquals("https://a.com/x.jpg", attrs["src"])
        assertEquals("证明\"经营\"也能火", attrs["caption"])
        assertEquals("a.com", attrs["source"])
    }

    @Test
    fun `preserves trailing text after self-closing cards and same-line container close`() {
        val input = """
            前文
            <link-card url="https://example.com/a" title="A" />后文一
            <video-card url="https://www.youtube.com/watch?v=dQw4w9WgXcQ" title="V" />后文二
            <kpi-grid><kpi label="指标" value="1" /></kpi-grid>后文三
            <media-card title="M">正文</media-card>后文四
            <gallery><photo src="https://example.com/p.jpg" caption="p" /></gallery>后文五
        """.trimIndent()

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(11, blocks.size)
        assertEquals(RichBlock.Markdown("前文"), blocks[0])
        assertTrue(blocks[1] is RichBlock.LinkCard)
        assertEquals(RichBlock.Markdown("后文一"), blocks[2])
        assertTrue(blocks[3] is RichBlock.VideoCard)
        assertEquals(RichBlock.Markdown("后文二"), blocks[4])
        assertTrue(blocks[5] is RichBlock.KpiGrid)
        assertEquals(RichBlock.Markdown("后文三"), blocks[6])
        val media = blocks[7] as RichBlock.MediaCard
        assertEquals("M", media.title)
        assertEquals("正文", media.body)
        assertEquals(RichBlock.Markdown("后文四"), blocks[8])
        assertTrue(blocks[9] is RichBlock.Gallery)
        assertEquals(RichBlock.Markdown("后文五"), blocks[10])
    }

    @Test
    fun `preserves suffix after closing tag on following line including artifacts`() {
        val input = """
            <link-card url="https://example.com/a" title="A">
            </link-card>卡片后
            <artifact id="art_pair">
            </artifact>工件后
            <kpi-grid>
              <kpi label="g" value="2" />
            </kpi-grid>表格后
        """.trimIndent()

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(6, blocks.size)
        assertTrue(blocks[0] is RichBlock.LinkCard)
        assertEquals(RichBlock.Markdown("卡片后"), blocks[1])
        assertEquals(RichBlock.ArtifactRef("art_pair"), blocks[2])
        assertEquals(RichBlock.Markdown("工件后"), blocks[3])
        assertTrue(blocks[4] is RichBlock.KpiGrid)
        assertEquals(RichBlock.Markdown("表格后"), blocks[5])
    }

    @Test
    fun `keeps markdown and inline artifacts after block tails`() {
        val input = """<link-card url="https://example.com/a" title="A" />说明文字 <artifact id="art_1" /> 结束文字"""

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(4, blocks.size)
        assertTrue(blocks[0] is RichBlock.LinkCard)
        assertEquals(RichBlock.Markdown("说明文字"), blocks[1])
        assertEquals(RichBlock.ArtifactRef("art_1"), blocks[2])
        assertEquals(RichBlock.Markdown("结束文字"), blocks[3])
    }

    @Test
    fun `parses adjacent block tags on same line after close`() {
        val input = """<kpi-grid><kpi label="a" value="1" /></kpi-grid><link-card url="https://example.com" title="E" />尾"""

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(3, blocks.size)
        assertTrue(blocks[0] is RichBlock.KpiGrid)
        assertTrue(blocks[1] is RichBlock.LinkCard)
        assertEquals(RichBlock.Markdown("尾"), blocks[2])
    }

    @Test
    fun `preserves suffix indentation and markdown hard-break spaces`() {
        val input =
            "<link-card url=\"https://example.com/a\" title=\"A\" />    缩进代码\n" +
                "<kpi-grid><kpi label=\"a\" value=\"1\" /></kpi-grid>第一行  \n" +
                "第二行\n" +
                "<link-card url=\"https://example.com/b\" title=\"B\">\n" +
                "</link-card>下一行  \n" +
                "尾行"

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(6, blocks.size)
        assertTrue(blocks[0] is RichBlock.LinkCard)
        assertEquals(RichBlock.Markdown("    缩进代码"), blocks[1])
        assertTrue(blocks[2] is RichBlock.KpiGrid)
        assertEquals(RichBlock.Markdown("第一行  \n第二行"), blocks[3])
        assertTrue(blocks[4] is RichBlock.LinkCard)
        assertEquals(RichBlock.Markdown("下一行  \n尾行"), blocks[5])
    }

    @Test
    fun `streaming keeps suffix after closed block and hides incomplete container`() {
        val closed = RichContentParser.parse(
            """<kpi-grid><kpi label="a" value="1"/></kpi-grid>后文""",
            streaming = true,
        )
        assertEquals(2, closed.size)
        assertTrue(closed[0] is RichBlock.KpiGrid)
        assertEquals(RichBlock.Markdown("后文"), closed[1])

        val open = RichContentParser.parse(
            """<media-card title="M">未闭合正文""",
            streaming = true,
        )
        assertTrue(open.isEmpty())
    }
}
