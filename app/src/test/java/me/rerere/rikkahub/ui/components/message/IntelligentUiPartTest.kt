package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.data.ai.IntelligentUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntelligentUiPartTest {

    @Test
    fun `horizontal zones wait for direction and never switch owners mid gesture`() {
        val pending = InlineGestureMode.WIDGET_HORIZONTAL_PENDING
        assertEquals(pending, pending.afterMove(4f, 6f, 8))
        val horizontal = pending.afterMove(18f, 5f, 8)
        val vertical = pending.afterMove(4f, 15f, 8)
        assertEquals(InlineGestureMode.WIDGET_EXCLUSIVE, horizontal)
        assertEquals(InlineGestureMode.HOST_SCROLL, vertical)
        assertEquals(horizontal, horizontal.afterMove(18f, 70f, 8))
        assertEquals(vertical, vertical.afterMove(70f, 15f, 8))
    }

    @Test
    fun `parseTouchZones parses valid scroll and drag rects and skips malformed entries`() {
        val raw = """
            [
              {"l": 10, "t": 20, "r": 300, "b": 180, "a": "y"},
              {"l": [], "t": 0, "r": 1, "b": 2, "a": "x"},
              {"l": 0, "t": 200, "r": 360, "b": 240, "a": "x"},
              {"l": 50, "t": 60, "r": 200, "b": 160, "a": "both"},
              {"l": 100, "t": 100, "r": 50, "b": 120, "a": "y"},
              {"l": 0, "t": 0, "r": 10, "b": 10, "a": "unknown"}
            ]
        """.trimIndent()

        val zones = parseTouchZones(raw)
        assertEquals(3, zones.size)
        assertEquals(TouchZoneAxis.Y, zones[0].axis)
        assertEquals(TouchZoneAxis.X, zones[1].axis)
        assertEquals(TouchZoneAxis.BOTH, zones[2].axis)
    }

    @Test
    fun `hitTestTouchZones isolates non-scrollable areas and prefers most exclusive nested axis`() {
        val zones = listOf(
            TouchZone(leftDp = 10f, topDp = 20f, rightDp = 300f, bottomDp = 180f, axis = TouchZoneAxis.Y),
            TouchZone(leftDp = 0f, topDp = 200f, rightDp = 360f, bottomDp = 240f, axis = TouchZoneAxis.X),
            TouchZone(leftDp = 50f, topDp = 60f, rightDp = 200f, bottomDp = 160f, axis = TouchZoneAxis.BOTH),
        )

        // Outside all zones -> host list scrolls
        assertNull(hitTestTouchZones(xDp = 5f, yDp = 5f, zones = zones))
        assertNull(hitTestTouchZones(xDp = 100f, yDp = 100f, zones = emptyList()))

        // Vertical scroll zone only -> widget exclusive
        assertEquals(TouchZoneAxis.Y, hitTestTouchZones(xDp = 25f, yDp = 40f, zones = zones))

        // Horizontal-only zone -> horizontal pending
        assertEquals(TouchZoneAxis.X, hitTestTouchZones(xDp = 120f, yDp = 220f, zones = zones))

        // Nested BOTH zone inside Y zone -> BOTH wins
        assertEquals(TouchZoneAxis.BOTH, hitTestTouchZones(xDp = 100f, yDp = 100f, zones = zones))
    }

    @Test
    fun `IntelligentUi prompt includes web search media rules only when web search enabled`() {
        val online = IntelligentUi.buildPrompt(webSearchEnabled = true)
        assertTrue(online.contains("Visual & Interactive Output (`rikka-ui`)"))
        assertTrue(online.contains("STRICT ZERO-HTML / ZERO-CSS / ZERO-JS BOUNDARY"))
        assertTrue(online.contains("50 built-in multi-color vector icons"))
        assertTrue(online.contains("<SearchImage"))
        assertTrue(online.contains("[citation,domain.com](id)"))

        val offline = IntelligentUi.buildPrompt(webSearchEnabled = false)
        for (tag in listOf("<Flow ", "<Tree ", "<Plot ", "<Sequence ", "<Media ", """<query source="clock"""")) {
            assertTrue(offline.contains(tag))
        }
        assertTrue(online.contains("search_media"))
        assertFalse(offline.contains("search_media"))
        assertFalse(offline.contains("<SearchImage"))
        assertFalse(offline.contains("[citation,domain.com](id)"))
        assertTrue(offline.contains("Never fabricate external URLs"))
        assertTrue(offline.contains("50 built-in multi-color vector icons"))

        // Built-in native search exposes no search_media tool; prompt must not instruct calling it.
        val nativeSearch = IntelligentUi.buildPrompt(webSearchEnabled = true, hasMediaSearchTool = false)
        assertFalse(nativeSearch.contains("search_media"))
        assertTrue(nativeSearch.contains("<SearchImage"))
        for (tag in listOf("<Flow>", "<Tree>", "<Sequence>", "<Plot>", "<Media>")) {
            assertTrue("$tag missing from casing list", online.contains(tag))
        }
    }
}
