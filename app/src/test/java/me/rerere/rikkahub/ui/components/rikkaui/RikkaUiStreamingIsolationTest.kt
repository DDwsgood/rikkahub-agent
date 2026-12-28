package me.rerere.rikkahub.ui.components.rikkaui

import me.rerere.rikkahub.ui.components.richtext.RichBlock
import me.rerere.rikkahub.ui.components.richtext.RichContentParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards that streaming text updates around a rikka-ui surface stay on the existing declarative
 * parser/state path and are not swallowed by the plain-text/Markdown streaming fast paths.
 */
class RikkaUiStreamingIsolationTest {
    private val widget = """<state n={1}/><card><title>Demo</title><Stepper bind:value={n}/></card>"""

    @Test
    fun `growing markdown text around a declarative widget keeps detector and parser intact`() {
        val prefixes = listOf("", "Result:\n\n", "Let me check...\n\n")
        val suffixes = listOf("", "\n\nMore streaming text", "\n\nMore **bold** text and `code`")

        for (prefix in prefixes) {
            for (suffix in suffixes) {
                val source = prefix + widget + suffix
                assertTrue("detector must keep accepting widget: $source", RikkaUiFormatDetector.isDeclarativeRikkaUi(source))
                assertFalse(RikkaUiFormatDetector.isLegacyHtmlWidget(source))

                val streamingDoc = RikkaUiParser.parse(source, streaming = true)
                val card = streamingDoc.children.filterIsInstance<RikkaNode.ElementNode>()
                    .firstOrNull { it.name == "card" }
                assertNotNull("widget node must survive streaming parse", card)
                assertEquals(
                    listOf("title", "Stepper"),
                    card!!.children.filterIsInstance<RikkaNode.ElementNode>().map { it.name },
                )

                val finalDoc = RikkaUiParser.parse(source, streaming = false)
                val finalCard = finalDoc.children.filterIsInstance<RikkaNode.ElementNode>()
                    .firstOrNull { it.name == "card" }
                assertNotNull(finalCard)
                assertTrue(finalCard!!.closed)
                assertEquals(
                    card.children.filterIsInstance<RikkaNode.ElementNode>().map { it.name },
                    finalCard.children.filterIsInstance<RikkaNode.ElementNode>().map { it.name },
                )
            }
        }
    }

    @Test
    fun `streaming text updates do not reset rikka-ui component state`() {
        val surface = RikkaUiSurface()
        surface.update(RikkaUiParser.parse("intro\n$widget", streaming = true))
        assertEquals(1.0, surface.get("n"))

        surface.set("n", 4.0)
        assertEquals(4.0, surface.get("n"))

        // More surrounding markdown arrives on later stream ticks; user/component state survives.
        surface.update(RikkaUiParser.parse("intro\nmore markdown arriving\n$widget\ntail...", streaming = true))
        assertEquals(4.0, surface.get("n"))

        val doc = RikkaUiParser.parse("intro\nmore markdown arriving\n$widget\ntail...", streaming = false)
        surface.update(doc)
        assertEquals(4.0, surface.get("n"))
        val expanded = RikkaUiExpansion(surface).expand(doc.children)
        assertNotNull(expanded)
        assertTrue(expanded!!.flatMap { it.flattenNodes() }.any { it is RikkaNode.ElementNode && it.name == "card" })
    }

    @Test
    fun `streaming markdown fast path still routes fenced rikka-ui to rich content blocks`() {
        val fenced = "```rikka-ui\n$widget\n```"
        val completeSource = "Streaming intro...\n\n$fenced\n\nStreaming tail **bold**"
        // Mirrors LegacyRichContent's fast-path predicate: it must not classify this as plain text.
        assertTrue(RichContentParser.hasRichBlocks(completeSource))
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi(completeSource))

        val blocks = RichContentParser.parse(completeSource, streaming = true)
        val completeWidget = blocks.filterIsInstance<RichBlock.Widget>().single()
        assertTrue(completeWidget.html.contains("<card>"))
        assertTrue(completeWidget.complete)
        val completeDoc = RikkaUiParser.parse(completeWidget.html, streaming = !completeWidget.complete)
        assertTrue(completeDoc.children.filterIsInstance<RikkaNode.ElementNode>().any { it.name == "card" })

        val unclosedSource = "Streaming intro...\n\n```rikka-ui\n$widget"
        assertTrue(RichContentParser.hasRichBlocks(unclosedSource))
        assertTrue(RikkaUiFormatDetector.isDeclarativeRikkaUi(unclosedSource))
        val unclosedBlocks = RichContentParser.parse(unclosedSource, streaming = true)
        val unclosedWidget = unclosedBlocks.filterIsInstance<RichBlock.Widget>().single()
        assertFalse(unclosedWidget.complete)
        val unclosedDoc = RikkaUiParser.parse(unclosedWidget.html, streaming = true)
        assertTrue(unclosedDoc.children.filterIsInstance<RikkaNode.ElementNode>().any { it.name == "card" })
    }
}

private fun RikkaNode.flattenNodes(): List<RikkaNode> = when (this) {
    is RikkaNode.Scoped -> children.flatMap { it.flattenNodes() }
    is RikkaNode.ElementNode -> listOf(this) + children.flatMap { it.flattenNodes() }
    is RikkaNode.IfNode -> branches.flatMap { branch -> branch.children.flatMap { it.flattenNodes() } }
    is RikkaNode.EachNode -> children.flatMap { it.flattenNodes() } +
        empty.orEmpty().flatMap { it.flattenNodes() }
    else -> listOf(this)
}
