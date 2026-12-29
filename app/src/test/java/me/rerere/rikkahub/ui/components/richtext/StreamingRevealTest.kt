package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingRevealTest {
    @Test
    fun `only new phrases fade and fast deltas do not reset the start time`() {
        val timeline = RevealTimeline(RevealUnit.Phrase)
        timeline.update("你", 0f)
        assertEquals(listOf(RevealRange(0, 3, 0f)), timeline.update("你好，", 10f))
        assertTrue(timeline.update("你好，", 180f).isEmpty())
        val added = timeline.update("你好，世界 hello!", 220f)
        assertEquals(listOf(RevealRange(3, 5, 220f), RevealRange(5, 12, 245f)), added)
        assertTrue(timeline.update("你好，", 230f).isEmpty())
        assertEquals(3, timeline.update("你好，朋友", 240f).single().start)
    }

    @Test
    fun `code advances by line and cells fade together`() {
        val code = "one\ntwo words\nthree"
        val ranges = RevealTimeline(RevealUnit.Line).update(code, 0f)
        assertEquals(listOf("one\n", "two words\n", "three"), ranges.map { code.substring(it.start, it.end) })
        assertEquals(listOf(0f, 25f, 50f), ranges.map { it.at })
        assertEquals(1, RevealTimeline(RevealUnit.Cell).update(code, 0f).size)
    }

    @Test
    fun `a burst is bounded and never splits a surrogate pair`() {
        val text = "中文🙂一次输入 many words ".repeat(250)
        val timeline = RevealTimeline(RevealUnit.Phrase)
        val ranges = timeline.update(text, 0f)
        assertEquals(text, ranges.joinToString("") { text.substring(it.start, it.end) })
        assertTrue(ranges.none { text[it.start].isLowSurrogate() })
        assertTrue(ranges.last().at <= 175f)
        assertTrue(timeline.update(text, 350f).isEmpty())
    }
}
