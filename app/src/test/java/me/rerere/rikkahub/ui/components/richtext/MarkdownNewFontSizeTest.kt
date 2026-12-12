package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownNewFontSizeTest {
    private val highDpi = Density(density = 3.5f, fontScale = 1.0f)

    @Test
    fun `spacing and line height use logical units including rem before em`() {
        assertEquals(2.5.sp, parseSpacing("2px", highDpi, 20.sp))
        assertEquals(30.sp, parseLineHeight("24px", highDpi, 20.sp))
        assertEquals(20.sp, parseFontSize("1rem", highDpi, 20.sp))
        assertEquals(2.sp, parseSpacing("0.1rem", highDpi, 20.sp))
        assertEquals(30.sp, parseLineHeight("1.5rem", highDpi, 20.sp))
    }

    @Test
    fun `css px is mapped as logical sp rather than divided by screen density`() {
        val parsed = parseFontSize("13px", highDpi, baseFontSize = 16.sp)
        assertNotNull(parsed)
        assertEquals(13f, parsed!!.value, 0.01f)
    }

    @Test
    fun `css px scales proportionally with user base font size`() {
        val parsed = parseFontSize("13px", highDpi, baseFontSize = 20.sp)
        assertNotNull(parsed)
        assertEquals(16.25f, parsed!!.value, 0.01f)
    }

    @Test
    fun `tiny inline html font sizes are clamped to readable minimum`() {
        val tinyPx = parseFontSize("8px", highDpi, baseFontSize = 16.sp)
        assertNotNull(tinyPx)
        assertTrue("Expected >= 12.8sp, got $tinyPx", tinyPx!!.value >= 12.8f - 0.01f)

        val tinyEm = parseFontSize("0.3em", highDpi, baseFontSize = 16.sp)
        assertEquals(0.8.em, tinyEm)
    }

    @Test
    fun `oversized inline html font sizes are clamped to safe maximum`() {
        val hugePx = parseFontSize("96px", highDpi, baseFontSize = 16.sp)
        assertNotNull(hugePx)
        assertEquals(32f, hugePx!!.value, 0.01f)
    }
}
