package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactRefParserTest {

    @Test
    fun `hasRichBlocks detects artifact tags`() {
        assertTrue(RichContentParser.hasRichBlocks("""<artifact id="art_1" />"""))
        assertTrue(RichContentParser.hasRichBlocks("""前文 <ARTIFACT id="art_2"></ARTIFACT>"""))
        assertFalse(RichContentParser.hasRichBlocks("plain markdown without rich tags"))
    }

    @Test
    fun `parses self-closing and paired artifact tags`() {
        val input = """
            <artifact id="art_self_1" />
            <artifact id="art_pair_2"></artifact>
            <artifact id='art_single_3' />
            <artifact id="art_multiline_4">
            </artifact>
        """.trimIndent()

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(
            listOf(
                RichBlock.ArtifactRef("art_self_1"),
                RichBlock.ArtifactRef("art_pair_2"),
                RichBlock.ArtifactRef("art_single_3"),
                RichBlock.ArtifactRef("art_multiline_4"),
            ),
            blocks,
        )
    }

    @Test
    fun `parses artifact refs mixed with markdown, kpi-grid, link-card and rikka-ui`() {
        val input = """
            以下是调研结论：

            <kpi-grid>
              <kpi label="吞吐" value="12.4k/s" sub="P99 18ms" />
              <kpi label="内存" value="84 MB" sub="-22%" />
            </kpi-grid>

            <artifact id="art_dashboard_01" />

            <link-card url="https://example.com/report" title="完整报告" desc="原始实验数据" />

            ```rikka-ui
            <div class="w-card">Inline widget</div>
            ```

            补充说明完成。
        """.trimIndent()

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(6, blocks.size)
        assertEquals(RichBlock.Markdown("以下是调研结论："), blocks[0])
        assertTrue(blocks[1] is RichBlock.KpiGrid)
        assertEquals(RichBlock.ArtifactRef("art_dashboard_01"), blocks[2])
        assertTrue(blocks[3] is RichBlock.LinkCard)
        assertTrue(blocks[4] is RichBlock.Widget)
        assertEquals(RichBlock.Markdown("补充说明完成。"), blocks[5])
    }

    @Test
    fun `parses inline and multiple artifact tags on one line while ignoring code spans and fences`() {
        val input = """
            请查看图表：<artifact id="art_inline_1" /> 以及总结。
            <artifact id="art_a" /> <artifact id="art_b"></artifact>
            示例写法：`<artifact id="art_inline_code" />` 不应解析。

            ```xml
            <artifact id="art_fenced_code" />
            ```
        """.trimIndent()

        val blocks = RichContentParser.parse(input, streaming = false)

        val artifactIds = blocks.filterIsInstance<RichBlock.ArtifactRef>().map { it.id }
        assertEquals(listOf("art_inline_1", "art_a", "art_b"), artifactIds)

        val markdownCombined = blocks.filterIsInstance<RichBlock.Markdown>().joinToString("\n") { it.text }
        assertTrue(markdownCombined.contains("请查看图表："))
        assertTrue(markdownCombined.contains("以及总结。"))
        assertTrue(markdownCombined.contains("""`<artifact id="art_inline_code" />`"""))
        assertTrue(markdownCombined.contains("""<artifact id="art_fenced_code" />"""))
    }

    @Test
    fun `preserves malformed artifact tag without id as plain markdown`() {
        val input = """
            <artifact />
            <artifact id="" />
        """.trimIndent()

        val blocks = RichContentParser.parse(input, streaming = false)
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is RichBlock.Markdown)
        assertTrue((blocks[0] as RichBlock.Markdown).text.contains("<artifact />"))
    }
}
