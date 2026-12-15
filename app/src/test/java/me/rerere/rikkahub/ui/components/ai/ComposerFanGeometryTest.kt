package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class ComposerFanGeometryTest {
    @Test
    fun `every visible target selects its own action from any prior sector`() {
        val fans = (1..5).map { ComposerFanGeometry(false, it) } + ComposerFanGeometry(true, 3)
        for (fan in fans) for (index in 0 until fan.count) {
            val angle = Math.toRadians(fan.angle(index).toDouble())
            val x = fan.radius * cos(angle).toFloat()
            val y = -fan.radius * sin(angle).toFloat()
            for (previous in -1 until fan.count) assertEquals(index, fan.hit(x, y, previous))
        }
    }

    @Test
    fun `center retreat downward drag and overshoot cancel even after selection`() {
        val fan = ComposerFanGeometry(true, 3)
        assertEquals(0, fan.hit(0f, -94f, -1))
        assertEquals(1, fan.hit(60f, -70f, 0))
        assertEquals(2, fan.hit(94f, -15f, 1))
        assertEquals(-1, fan.hit(14f, -15f, 2))
        assertEquals(-1, fan.hit(90f, 15f, 2))
        assertEquals(-1, fan.hit(0f, -300f, 0))
    }

    @Test
    fun `leftmost model sector remains selected slightly below horizontal`() {
        val fan = ComposerFanGeometry(attachments = false, count = 5)
        assertEquals(0, fan.hit(-114f, -1f, -1))
        assertEquals(0, fan.hit(-114f, 5f, -1))
        assertEquals(0, fan.hit(-114f, 5f, 0))
        assertEquals(-1, fan.hit(-114f, 10f, 0))
    }

    @Test
    fun `short model labels drop date noise and redundant brand prefixes`() {
        assertEquals("gpt-5.4", fanModelShortLabel("openai/gpt-5.4-preview"))
        assertEquals("2.5-pro", fanModelShortLabel("gemini-2.5-pro-preview-06-05"))
        assertEquals("opus-4", fanModelShortLabel("claude-opus-4-20250929"))
        assertEquals("r1", fanModelShortLabel("deepseek-r1"))
        assertEquals("glm-5.4", fanModelShortLabel("glm-5.4"))
    }
}
