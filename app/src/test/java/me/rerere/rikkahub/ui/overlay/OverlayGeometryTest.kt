package me.rerere.rikkahub.ui.overlay

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayGeometryTest {

    @Test
    fun `draggable overlay clamps physical offsets in ltr`() {
        val space = IntSize(1000, 2000)
        val content = IntSize(120, 80)
        val base = Alignment.BottomStart.align(content, space, LayoutDirection.Ltr)
        assertEquals(IntOffset(0, 1920), base)

        val bounds = draggableBounds(
            baseX = base.x,
            baseY = base.y,
            spaceWidth = space.width,
            spaceHeight = space.height,
            contentWidth = content.width,
            contentHeight = content.height,
        )
        assertEquals(0f, bounds.minX, 0f)
        assertEquals(880f, bounds.maxX, 0f)
        assertEquals(-1920f, bounds.minY, 0f)
        assertEquals(0f, bounds.maxY, 0f)

        assertEquals(Offset(0f, 0f), clampDraggableOffset(Offset(0f, 0f), bounds))
        assertEquals(Offset(400f, -100f), clampDraggableOffset(Offset(400f, -100f), bounds))
        assertEquals(Offset(880f, 0f), clampDraggableOffset(Offset(999f, 100f), bounds))
        assertEquals(Offset(0f, -1920f), clampDraggableOffset(Offset(-50f, -2500f), bounds))
    }

    @Test
    fun `draggable overlay uses physical absolute offsets in rtl`() {
        val space = IntSize(1000, 2000)
        val content = IntSize(120, 80)
        val base = Alignment.BottomStart.align(content, space, LayoutDirection.Rtl)
        assertEquals(IntOffset(880, 1920), base)

        val bounds = draggableBounds(
            baseX = base.x,
            baseY = base.y,
            spaceWidth = space.width,
            spaceHeight = space.height,
            contentWidth = content.width,
            contentHeight = content.height,
        )
        assertEquals(-880f, bounds.minX, 0f)
        assertEquals(0f, bounds.maxX, 0f)
        assertEquals(-1920f, bounds.minY, 0f)
        assertEquals(0f, bounds.maxY, 0f)

        // Dragging right from the start (right) edge must stay there instead of moving left.
        assertEquals(Offset(0f, 0f), clampDraggableOffset(Offset(500f, 0f), bounds))
        // Dragging left/up moves in the same physical direction as the finger.
        assertEquals(Offset(-300f, -200f), clampDraggableOffset(Offset(-300f, -200f), bounds))
        // Left/top container edges are hard stops.
        assertEquals(Offset(-880f, -1920f), clampDraggableOffset(Offset(-1000f, -2500f), bounds))

        // Physical position is base + offset, so the start edge stays on the right.
        val physicalX = base.x.toFloat() + clampDraggableOffset(Offset(-300f, 0f), bounds).x
        assertEquals(580f, physicalX, 0f)
    }

    @Test
    fun `draggable overlay clamps again after content expands`() {
        val space = IntSize(1000, 2000)
        val expanded = IntSize(500, 300)

        val ltrBase = Alignment.BottomStart.align(expanded, space, LayoutDirection.Ltr)
        assertEquals(IntOffset(0, 1700), ltrBase)
        val ltrBounds = draggableBounds(
            ltrBase.x, ltrBase.y, space.width, space.height, expanded.width, expanded.height,
        )
        assertEquals(Offset(500f, -1700f), clampDraggableOffset(Offset(880f, -1920f), ltrBounds))

        val rtlBase = Alignment.BottomStart.align(expanded, space, LayoutDirection.Rtl)
        assertEquals(IntOffset(500, 1700), rtlBase)
        val rtlBounds = draggableBounds(
            rtlBase.x, rtlBase.y, space.width, space.height, expanded.width, expanded.height,
        )
        assertEquals(Offset(-500f, -1700f), clampDraggableOffset(Offset(-880f, -1920f), rtlBounds))
    }

    @Test
    fun `docked edge and vertical bias respect safe area margins`() {
        assertEquals(24, dockedX(OverlayEdge.Left, marginPx = 24, safeLeft = 0, safeRight = 1080, windowWidth = 120))
        assertEquals(936, dockedX(OverlayEdge.Right, marginPx = 24, safeLeft = 0, safeRight = 1080, windowWidth = 120))

        // Safe area inset by system bars/cutout.
        assertEquals(56, dockedX(OverlayEdge.Left, marginPx = 24, safeLeft = 32, safeRight = 1048, windowWidth = 120))
        assertEquals(904, dockedX(OverlayEdge.Right, marginPx = 24, safeLeft = 32, safeRight = 1048, windowWidth = 120))

        assertEquals(1140, dockedY(verticalBias = 0.5f, safeTop = 100, safeBottom = 2300, windowHeight = 120))
        // Bias 0/1 would put half the window outside the safe area; clamp to the edges.
        assertEquals(100, dockedY(verticalBias = 0f, safeTop = 100, safeBottom = 2300, windowHeight = 120))
        assertEquals(2180, dockedY(verticalBias = 1f, safeTop = 100, safeBottom = 2300, windowHeight = 120))
    }

    @Test
    fun `window clamp pins oversized content to safe area origin`() {
        assertEquals(100, clampWindowY(y = 50, windowHeight = 120, safeTop = 100, safeBottom = 2300))
        assertEquals(2180, clampWindowY(y = 3000, windowHeight = 120, safeTop = 100, safeBottom = 2300))
        assertEquals(100, clampWindowY(y = 300, windowHeight = 120, safeTop = 100, safeBottom = 200))

        assertEquals(0, clampWindowX(x = -100, windowWidth = 120, safeLeft = 0, safeRight = 1080))
        assertEquals(960, clampWindowX(x = 2000, windowWidth = 120, safeLeft = 0, safeRight = 1080))
        assertEquals(50, clampWindowX(x = -100, windowWidth = 1400, safeLeft = 50, safeRight = 1030))
    }

    @Test
    fun `window drag clamps to physical safe area bounds`() {
        assertEquals(0, dragWindowX(startX = 500, deltaX = -900f, windowWidth = 120, safeLeft = 0, safeRight = 1080))
        assertEquals(960, dragWindowX(startX = 500, deltaX = 1000f, windowWidth = 120, safeLeft = 0, safeRight = 1080))
        assertEquals(100, dragWindowY(startY = 1140, deltaY = -5000f, windowHeight = 120, safeTop = 100, safeBottom = 2300))
        assertEquals(2180, dragWindowY(startY = 1140, deltaY = 5000f, windowHeight = 120, safeTop = 100, safeBottom = 2300))
    }

    @Test
    fun `settling picks nearest edge and preserves normalized vertical position`() {
        val left = resolveDock(
            x = 0, y = 1140, windowWidth = 120, windowHeight = 120,
            safeLeft = 0, safeTop = 100, safeRight = 1080, safeBottom = 2300,
        )
        assertEquals(OverlayEdge.Left, left.edge)
        assertEquals(0.5f, left.verticalBias, 1e-6f)
        // Re-docking at the same bias restores the original Y position.
        assertEquals(1140, dockedY(left.verticalBias, 100, 2300, 120))

        val right = resolveDock(
            x = 960, y = 100, windowWidth = 120, windowHeight = 120,
            safeLeft = 0, safeTop = 100, safeRight = 1080, safeBottom = 2300,
        )
        assertEquals(OverlayEdge.Right, right.edge)
        assertEquals(60f / 2200f, right.verticalBias, 1e-6f)

        // Exact center tie breaks to the right, matching the snap implementation.
        val tie = resolveDock(
            x = 480, y = 1140, windowWidth = 120, windowHeight = 120,
            safeLeft = 0, safeTop = 100, safeRight = 1080, safeBottom = 2300,
        )
        assertEquals(OverlayEdge.Right, tie.edge)

        // Out-of-range Y is normalized into [0, 1].
        assertEquals(
            0f,
            resolveDock(
                x = 0, y = -500, windowWidth = 120, windowHeight = 120,
                safeLeft = 0, safeTop = 100, safeRight = 1080, safeBottom = 2300,
            ).verticalBias,
            1e-6f,
        )
        assertEquals(
            1f,
            resolveDock(
                x = 0, y = 5000, windowWidth = 120, windowHeight = 120,
                safeLeft = 0, safeTop = 100, safeRight = 1080, safeBottom = 2300,
            ).verticalBias,
            1e-6f,
        )

        // Degenerate zero-height safe area falls back to the center bias.
        val flat = resolveDock(
            x = 0, y = 100, windowWidth = 120, windowHeight = 120,
            safeLeft = 0, safeTop = 100, safeRight = 1080, safeBottom = 100,
        )
        assertEquals(OverlayEdge.Left, flat.edge)
        assertEquals(0.5f, flat.verticalBias, 1e-6f)
    }

    @Test
    fun `system overlay stays transparent and untouchable until positioned`() {
        assertEquals(0f, overlayWindowAlpha(positioned = false, alpha = 1f), 0f)
        assertFalse(overlayWindowTouchable(positioned = false, touchable = true))
        assertEquals(0.4f, overlayWindowAlpha(positioned = true, alpha = 0.4f), 0f)
        assertTrue(overlayWindowTouchable(positioned = true, touchable = true))
        assertEquals(0f, overlayWindowAlpha(positioned = true, alpha = 0f), 0f)
        assertFalse(overlayWindowTouchable(positioned = true, touchable = false))
    }
}
