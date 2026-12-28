package me.rerere.rikkahub.ui.overlay

import androidx.compose.ui.geometry.Offset
import kotlin.math.roundToInt

/**
 * Pure geometry helpers for [OverlayWindow] and [DraggableOverlay].
 *
 * All coordinates are physical pixels with the origin at the top-left of the screen
 * (or the container for [DraggableOverlay]). Keeping the math free of Android/Compose
 * framework objects makes the edge-docking, clamping and RTL behaviour JVM-testable.
 */

/** Relative drag bounds for a draggable overlay, in physical pixels from its aligned origin. */
internal data class DraggableBounds(
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float,
)

/**
 * Bounds for a draggable overlay given its aligned origin [baseX]/[baseY] inside the
 * container [spaceWidth] x [spaceHeight] and the content size [contentWidth] x [contentHeight].
 * The aligned origin already accounts for layout direction; offsets from it stay physical.
 */
internal fun draggableBounds(
    baseX: Int,
    baseY: Int,
    spaceWidth: Int,
    spaceHeight: Int,
    contentWidth: Int,
    contentHeight: Int,
): DraggableBounds {
    // Negate as Int first so a zero base yields +0f rather than -0f (Offset equality is bitwise).
    val minX = (-baseX).toFloat()
    val maxX = (spaceWidth - contentWidth - baseX).coerceAtLeast(-baseX).toFloat()
    val minY = (-baseY).toFloat()
    val maxY = (spaceHeight - contentHeight - baseY).coerceAtLeast(-baseY).toFloat()
    return DraggableBounds(minX = minX, maxX = maxX, minY = minY, maxY = maxY)
}

internal fun clampDraggableOffset(offset: Offset, bounds: DraggableBounds): Offset =
    Offset(
        x = offset.x.coerceIn(bounds.minX, bounds.maxX),
        y = offset.y.coerceIn(bounds.minY, bounds.maxY),
    )

/** System overlay alpha: zero until the window has been positioned, then the requested alpha. */
internal fun overlayWindowAlpha(positioned: Boolean, alpha: Float): Float =
    if (positioned) alpha else 0f

/** System overlay touchability: only interactive after it has been positioned and enabled. */
internal fun overlayWindowTouchable(positioned: Boolean, touchable: Boolean): Boolean =
    positioned && touchable

/** Left/right edge-docked X position for a window of [windowWidth] inside the safe area. */
internal fun dockedX(
    edge: OverlayEdge,
    marginPx: Int,
    safeLeft: Int,
    safeRight: Int,
    windowWidth: Int,
): Int = when (edge) {
    OverlayEdge.Left -> safeLeft + marginPx
    OverlayEdge.Right -> safeRight - marginPx - windowWidth
}

/** Clamp a window's top Y position so it cannot leave the vertical safe area. */
internal fun clampWindowY(
    y: Int,
    windowHeight: Int,
    safeTop: Int,
    safeBottom: Int,
): Int = if (safeBottom - safeTop <= windowHeight) {
    safeTop
} else {
    y.coerceIn(safeTop, safeBottom - windowHeight)
}

/** Clamp a window's left X position; an oversized window is pinned to the safe left edge. */
internal fun clampWindowX(
    x: Int,
    windowWidth: Int,
    safeLeft: Int,
    safeRight: Int,
): Int = x.coerceIn(safeLeft, (safeRight - windowWidth).coerceAtLeast(safeLeft))

/** Y position for an edge-docked window at [verticalBias] (0 = top, 1 = bottom). */
internal fun dockedY(
    verticalBias: Float,
    safeTop: Int,
    safeBottom: Int,
    windowHeight: Int,
): Int {
    val centerY = safeTop + verticalBias * (safeBottom - safeTop)
    return clampWindowY((centerY - windowHeight / 2f).roundToInt(), windowHeight, safeTop, safeBottom)
}

/** Convert a dragged window position back into the nearest horizontal edge and vertical bias. */
internal fun resolveDock(
    x: Int,
    y: Int,
    windowWidth: Int,
    windowHeight: Int,
    safeLeft: Int,
    safeTop: Int,
    safeRight: Int,
    safeBottom: Int,
): OverlayDock {
    val centerX = x + windowWidth / 2f
    val safeCenterX = (safeLeft + safeRight) / 2f
    val edge = if (centerX < safeCenterX) OverlayEdge.Left else OverlayEdge.Right
    val safeHeight = safeBottom - safeTop
    val bias = if (safeHeight > 0) {
        ((y + windowHeight / 2f - safeTop) / safeHeight).coerceIn(0f, 1f)
    } else {
        0.5f
    }
    return OverlayDock(edge = edge, verticalBias = bias)
}

internal fun dragWindowX(
    startX: Int,
    deltaX: Float,
    windowWidth: Int,
    safeLeft: Int,
    safeRight: Int,
): Int = clampWindowX((startX + deltaX).roundToInt(), windowWidth, safeLeft, safeRight)

internal fun dragWindowY(
    startY: Int,
    deltaY: Float,
    windowHeight: Int,
    safeTop: Int,
    safeBottom: Int,
): Int = clampWindowY((startY + deltaY).roundToInt(), windowHeight, safeTop, safeBottom)
