package me.rerere.rikkahub.ui.overlay

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.round

/**
 * 页面内的浮层：[content] 按 [alignment] 摆在这个容器里，可以拖动，始终留在容器范围内。
 * 容器本身不拦截触摸，一般铺满页面（比如 `Modifier.matchParentSize()`），只有 [content] 接收拖动。
 * 系统级悬浮窗用 [OverlayWindow]。
 *
 * 逻辑移植自上游 ui 模块的 `me.rerere.ui.overlay.DraggableOverlay`
 * （dd4325200 + f635764d4），放在 app 模块内以避免为这个小功能新增 Gradle 模块。
 */
@Composable
fun DraggableOverlay(
    modifier: Modifier = Modifier,
    alignment: Alignment = Alignment.BottomStart,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = modifier) {
        val layoutDirection = LocalLayoutDirection.current
        var offset by remember { mutableStateOf(Offset.Zero) }
        var size by remember { mutableStateOf(IntSize.Zero) }
        val space = IntSize(constraints.maxWidth, constraints.maxHeight)
        // 偏移量和边界都按物理坐标算（align 已经按布局方向换算过），所以用 absoluteOffset，RTL 下不能再翻转一次。
        // 偏移量相对对齐位置；内容尺寸或容器大小变了（展开、旋转）也不会被推出容器
        val base = alignment.align(size, space, layoutDirection)
        val bounds = draggableBounds(
            baseX = base.x,
            baseY = base.y,
            spaceWidth = space.width,
            spaceHeight = space.height,
            contentWidth = size.width,
            contentHeight = size.height,
        )
        val clamp by rememberUpdatedState<(Offset) -> Offset>({ value -> clampDraggableOffset(value, bounds) })
        Box(
            modifier = Modifier
                .align(alignment)
                .absoluteOffset { clamp(offset).round() }
                .onSizeChanged { size = it }
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        offset = clamp(clamp(offset) + dragAmount)
                    }
                },
        ) {
            content()
        }
    }
}
