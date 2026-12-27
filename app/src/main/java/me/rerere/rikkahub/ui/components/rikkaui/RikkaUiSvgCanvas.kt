package me.rerere.rikkahub.ui.components.rikkaui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/**
 * Pure Jetpack Compose native `<svg>` vector renderer for declarative `rikka-ui` diagrams & games.
 *
 * Zero WebView: renders `<rect>`, `<circle>`, `<ellipse>`, `<line>`, `<polyline>`, `<polygon>`,
 * `<path>`, `<g>`, `<text>`/`<tspan>`, `<defs>` (`<linearGradient>` / `<radialGradient>`),
 * transforms (`translate`, `rotate`, `scale`), semantic color tokens, dashed strokes, and
 * tap hit-testing (`on:click`) directly onto Compose [Canvas].
 */
internal data class SvgPalette(
    val background: Color,
    val surface: Color,
    val foreground: Color,
    val muted: Color,
    val mutedForeground: Color,
    val border: Color,
    val primary: Color,
    val accent: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val info: Color,
    val chartColors: List<Color>,
)

private data class SvgGradDef(
    val isRadial: Boolean,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val stops: List<Pair<Float, Color>>,
)

private data class SvgStyleState(
    val fill: String? = "foreground",
    val fillExplicit: Boolean = false,
    val stroke: String? = null,
    val strokeWidth: Float = 1f,
    val opacity: Float = 1f,
    val fillOpacity: Float = 1f,
    val strokeOpacity: Float = 1f,
    val fontSize: Float = 12f,
    val fontWeight: String = "normal",
    val textAnchor: String = "start",
    val strokeLinecap: StrokeCap = StrokeCap.Butt,
    val strokeLinejoin: StrokeJoin = StrokeJoin.Miter,
    val dashArray: FloatArray? = null,
)

private data class SvgHitRegion(
    val rect: Rect,
    val onClick: () -> Unit,
)

private val ANIMATABLE_SVG_NUM_ATTRS = setOf(
    "cx", "cy", "x", "y", "width", "height", "r", "rx", "ry", "x1", "y1", "x2", "y2", "opacity",
)

private val TRANSFORM_NUM_REGEX = Regex("""-?\d+(?:\.\d+)?""")

private fun collectNumericAttrSnapshot(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    prefix: String,
    outNums: MutableMap<String, Float>,
    outTransforms: MutableMap<String, String>,
) {
    var curScope = scope
    nodes.forEachIndexed { idx, n ->
        val path = "$prefix/$idx"
        when (n) {
            is RikkaNode.ConstNode -> {
                if (curScope === scope) curScope = scope.child()
                RikkaUiExpr.declarePattern(curScope, n.pattern, surface.evalExpr(n.expr, curScope))
            }
            is RikkaNode.Scoped -> collectNumericAttrSnapshot(n.children, surface, n.scope, path, outNums, outTransforms)
            is RikkaNode.ElementNode -> {
                val keyBase = "$path:${n.name}"
                for (a in n.attrs) {
                    if (a.name in ANIMATABLE_SVG_NUM_ATTRS) {
                        val v = surface.evalAttr(a.value, curScope)
                        val f = parseFloat(v, Float.NaN)
                        if (f.isFinite()) outNums["$keyBase@${a.name}"] = f
                    } else if (a.name == "transform") {
                        val raw = surface.evalAttr(a.value, curScope)?.toString()
                        if (!raw.isNullOrBlank()) outTransforms[keyBase] = raw
                    }
                }
                collectNumericAttrSnapshot(n.children, surface, curScope, keyBase, outNums, outTransforms)
            }
            else -> {}
        }
    }
}

private fun interpolateTransform(from: String?, to: String?, t: Float): String? {
    if (to == null) return null
    if (from == null || from == to || t >= 0.999f) return to
    val fromNums = TRANSFORM_NUM_REGEX.findAll(from).mapNotNull { it.value.toFloatOrNull() }.toList()
    val toMatches = TRANSFORM_NUM_REGEX.findAll(to).toList()
    if (fromNums.size != toMatches.size || fromNums.isEmpty()) return to
    val fromSkeleton = TRANSFORM_NUM_REGEX.replace(from, "#")
    val toSkeleton = TRANSFORM_NUM_REGEX.replace(to, "#")
    if (fromSkeleton != toSkeleton) return to
    val sb = StringBuilder(to.length)
    var cursor = 0
    toMatches.forEachIndexed { i, match ->
        sb.append(to, cursor, match.range.first)
        val a = fromNums[i]
        val b = match.value.toFloatOrNull() ?: a
        val interp = a + (b - a) * t
        sb.append(interp)
        cursor = match.range.last + 1
    }
    sb.append(to, cursor, to.length)
    return sb.toString()
}

private data class SvgAnimState(
    val prevNums: Map<String, Float>,
    val prevTransforms: Map<String, String>,
    val t: Float,
)

@Composable
internal fun RikkaSvgCanvas(
    node: RikkaNode.ElementNode,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    palette: SvgPalette,
    animate: Boolean = false,
    isDragging: Boolean = false,
    unclosedStreaming: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // Subscribe to reactive state version so SVG re-draws at 0ms when sliders/buttons change state.
    val tick = surface.version.intValue

    val viewBoxRaw = surface.evalAttr(node.attrs.firstOrNull { it.name.equals("viewBox", ignoreCase = true) }?.value, scope)?.toString()
    val widthAttr = surface.evalAttr(node.attrs.firstOrNull { it.name == "width" }?.value, scope)
    val heightAttr = surface.evalAttr(node.attrs.firstOrNull { it.name == "height" }?.value, scope)

    val (vbX, vbY, vbW, vbH) = parseViewBox(viewBoxRaw, widthAttr, heightAttr)
    val aspect = (vbW / vbH).coerceIn(0.25f, 6f)

    // Smooth 200ms interpolation for `<svg animate>` (automatically 0ms instant follow during slider drag)
    val targetNums = remember(node, tick, animate) {
        if (!animate) emptyMap()
        else LinkedHashMap<String, Float>().also { n ->
            val tr = LinkedHashMap<String, String>()
            collectNumericAttrSnapshot(node.children, surface, scope, "", n, tr)
        }
    }
    val targetTransforms = remember(node, tick, animate) {
        if (!animate) emptyMap()
        else LinkedHashMap<String, String>().also { tr ->
            val n = LinkedHashMap<String, Float>()
            collectNumericAttrSnapshot(node.children, surface, scope, "", n, tr)
        }
    }
    var prevNums by remember { mutableStateOf(targetNums) }
    var prevTransforms by remember { mutableStateOf(targetTransforms) }
    val animProgress = remember { Animatable(1f) }

    LaunchedEffect(targetNums, targetTransforms, animate, isDragging) {
        if (!animate || isDragging || (prevNums == targetNums && prevTransforms == targetTransforms)) {
            prevNums = targetNums
            prevTransforms = targetTransforms
            animProgress.snapTo(1f)
        } else {
            animProgress.snapTo(0f)
            animProgress.animateTo(1f, animationSpec = tween(200, easing = FastOutSlowInEasing))
            prevNums = targetNums
            prevTransforms = targetTransforms
        }
    }
    val animState = if (animate && !isDragging && animProgress.value < 0.999f) {
        SvgAnimState(prevNums, prevTransforms, animProgress.value)
    } else null

    // Collect <defs> gradients + interactive click targets on every recomposition.
    val defs = remember(node, tick) { collectGradients(node.children, surface, scope, palette) }
    val hitRegions = mutableListOf<SvgHitRegion>()

    // Pre-collect hit regions from current evaluated tree so taps work immediately.
    collectHitRegions(node.children, surface, scope, 0f, 0f, hitRegions)

    val tapMod = if (hitRegions.isNotEmpty()) {
        Modifier.pointerInput(hitRegions.size, tick) {
            detectTapGestures { tap ->
                val scaleX = vbW / size.width.coerceAtLeast(1)
                val scaleY = vbH / size.height.coerceAtLeast(1)
                val vx = vbX + tap.x * scaleX
                val vy = vbY + tap.y * scaleY
                for (region in hitRegions.asReversed()) {
                    if (region.rect.contains(Offset(vx, vy))) {
                        region.onClick()
                        break
                    }
                }
            }
        }
    } else Modifier

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspect)
                .then(tapMod),
        ) {
            val sx = size.width / vbW
            val sy = size.height / vbH
            withTransform({
                scale(sx, sy, pivot = Offset.Zero)
                translate(-vbX, -vbY)
            }) {
                drawSvgChildren(node.children, surface, scope, palette, defs, SvgStyleState(), "", animState)
            }
        }
        if (unclosedStreaming) {
            StreamingAutoShimmerBar()
        }
    }
}

private fun parseViewBox(raw: String?, widthAttr: Any?, heightAttr: Any?): FloatArray {
    if (!raw.isNullOrBlank()) {
        val nums = raw.trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }
        if (nums.size == 4 && nums[2] > 0f && nums[3] > 0f && nums.all { it.isFinite() }) {
            return floatArrayOf(nums[0], nums[1], nums[2], nums[3])
        }
    }
    val w = widthAttr?.toString()?.removeSuffix("px")?.toFloatOrNull()?.takeIf { it > 0f && it.isFinite() } ?: 320f
    val h = heightAttr?.toString()?.removeSuffix("px")?.toFloatOrNull()?.takeIf { it > 0f && it.isFinite() } ?: 180f
    return floatArrayOf(0f, 0f, w, h)
}

private fun collectGradients(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    palette: SvgPalette,
): Map<String, SvgGradDef> {
    val map = LinkedHashMap<String, SvgGradDef>()
    fun walk(list: List<RikkaNode>) {
        for (n in list) {
            if (n !is RikkaNode.ElementNode) continue
            when (n.name) {
                "defs", "g" -> walk(n.children)
                "linearGradient", "radialGradient" -> {
                    val id = surface.evalAttr(n.attrs.firstOrNull { it.name == "id" }?.value, scope)?.toString()
                        ?.takeIf { it.isNotBlank() } ?: continue
                    val x1 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name == "x1" }?.value, scope), 0f)
                    val y1 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name == "y1" }?.value, scope), 0f)
                    val x2 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name == "x2" }?.value, scope), 1f)
                    val y2 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name == "y2" }?.value, scope), 0f)
                    val stops = n.children.filterIsInstance<RikkaNode.ElementNode>()
                        .filter { it.name == "stop" }
                        .map { stop ->
                            val off = parsePercentOrFloat(
                                surface.evalAttr(stop.attrs.firstOrNull { it.name == "offset" }?.value, scope),
                                0f,
                            ).coerceIn(0f, 1f)
                            val colStr = surface.evalAttr(
                                stop.attrs.firstOrNull { it.name.equals("stop-color", ignoreCase = true) || it.name == "stopColor" }?.value,
                                scope,
                            )?.toString()
                            val op = parseFloat(
                                surface.evalAttr(
                                    stop.attrs.firstOrNull { it.name.equals("stop-opacity", ignoreCase = true) || it.name == "stopOpacity" }?.value,
                                    scope,
                                ),
                                1f,
                            ).coerceIn(0f, 1f)
                            val color = (resolveSvgColor(colStr, palette) ?: palette.accent).let {
                                it.copy(alpha = it.alpha * op)
                            }
                            off to color
                        }
                    if (stops.size >= 2) {
                        map[id] = SvgGradDef(n.name == "radialGradient", x1, y1, x2, y2, stops)
                    }
                }
            }
        }
    }
    walk(nodes)
    return map
}

private fun collectHitRegions(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    ox: Float,
    oy: Float,
    out: MutableList<SvgHitRegion>,
) {
    var curScope = scope
    for (n in nodes) {
        when (n) {
            is RikkaNode.ConstNode -> {
                if (curScope === scope) curScope = scope.child()
                RikkaUiExpr.declarePattern(curScope, n.pattern, surface.evalExpr(n.expr, curScope))
            }
            is RikkaNode.Scoped -> collectHitRegions(n.children, surface, n.scope, ox, oy, out)
            is RikkaNode.ElementNode -> {
                val clickAttr = n.attrs.firstOrNull { it.name == "on:click" || it.name == "onClick" }?.value as? RikkaAttrValue.ExprVal
                val tRaw = surface.evalAttr(n.attrs.firstOrNull { it.name == "transform" }?.value, curScope)?.toString()
                val (tx, ty) = extractTranslate(tRaw)
                val nx = ox + tx
                val ny = oy + ty
                if (clickAttr != null) {
                    val bbox = computeApproxBounds(n, surface, curScope, nx, ny)
                    if (bbox != null) {
                        val capturedScope = curScope
                        out.add(SvgHitRegion(bbox) { surface.runHandler(clickAttr.expr, capturedScope) })
                    }
                }
                collectHitRegions(n.children, surface, curScope, nx, ny, out)
            }
            else -> {}
        }
    }
}

private fun computeApproxBounds(
    n: RikkaNode.ElementNode,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    ox: Float,
    oy: Float,
): Rect? {
    fun attrF(name: String, def: Float = 0f) = parseFloat(surface.evalAttr(n.attrs.firstOrNull { it.name == name }?.value, scope), def)
    return when (n.name) {
        "rect" -> {
            val x = ox + attrF("x")
            val y = oy + attrF("y")
            val w = attrF("width")
            val h = attrF("height")
            if (w > 0f && h > 0f) Rect(x, y, x + w, y + h) else null
        }
        "circle" -> {
            val cx = ox + attrF("cx")
            val cy = oy + attrF("cy")
            val r = attrF("r").coerceAtLeast(10f)
            Rect(cx - r, cy - r, cx + r, cy + r)
        }
        "ellipse" -> {
            val cx = ox + attrF("cx")
            val cy = oy + attrF("cy")
            val rx = attrF("rx").coerceAtLeast(8f)
            val ry = attrF("ry").coerceAtLeast(8f)
            Rect(cx - rx, cy - ry, cx + rx, cy + ry)
        }
        "line" -> {
            val x1 = ox + attrF("x1")
            val y1 = oy + attrF("y1")
            val x2 = ox + attrF("x2")
            val y2 = oy + attrF("y2")
            Rect(minOf(x1, x2) - 6f, minOf(y1, y2) - 6f, maxOf(x1, x2) + 6f, maxOf(y1, y2) + 6f)
        }
        "polygon", "polyline" -> {
            val pts = parsePoints(surface.evalAttr(n.attrs.firstOrNull { it.name == "points" }?.value, scope)?.toString())
            if (pts.isEmpty()) null else {
                var minX = Float.POSITIVE_INFINITY
                var minY = Float.POSITIVE_INFINITY
                var maxX = Float.NEGATIVE_INFINITY
                var maxY = Float.NEGATIVE_INFINITY
                for (p in pts) {
                    val px = ox + p.x
                    val py = oy + p.y
                    if (px < minX) minX = px
                    if (py < minY) minY = py
                    if (px > maxX) maxX = px
                    if (py > maxY) maxY = py
                }
                val padX = if (maxX - minX < 12f) 6f else 0f
                val padY = if (maxY - minY < 12f) 6f else 0f
                Rect(minX - padX, minY - padY, maxX + padX, maxY + padY)
            }
        }
        "path" -> {
            val d = surface.evalAttr(n.attrs.firstOrNull { it.name == "d" }?.value, scope)?.toString()?.trim().orEmpty()
            if (d.isEmpty()) null else {
                val b = runCatching { PathParser().parsePathString(d).toPath().getBounds() }.getOrNull()
                if (b == null || !b.left.isFinite() || !b.top.isFinite()) null else {
                    val padX = if (b.width < 12f) 6f else 0f
                    val padY = if (b.height < 12f) 6f else 0f
                    Rect(ox + b.left - padX, oy + b.top - padY, ox + b.right + padX, oy + b.bottom + padY)
                }
            }
        }
        "text" -> {
            val x = ox + attrF("x")
            val y = oy + attrF("y")
            val fs = parseFloat(surface.evalAttr(n.attrs.firstOrNull { it.name == "font-size" || it.name == "fontSize" }?.value, scope), 12f)
            val txt = collectSvgText(n.children, surface, scope).trim()
            val estW = (txt.length * fs * 0.65f).coerceAtLeast(20f)
            Rect(x - estW * 0.5f, y - fs, x + estW * 0.5f, y + fs * 0.4f)
        }
        "g", "a" -> {
            var union: Rect? = null
            fun mergeRect(r: Rect?) {
                if (r == null) return
                union = if (union == null) r else Rect(
                    minOf(union!!.left, r.left),
                    minOf(union!!.top, r.top),
                    maxOf(union!!.right, r.right),
                    maxOf(union!!.bottom, r.bottom),
                )
            }
            fun collectGroupBounds(children: List<RikkaNode>, childScope: RikkaUiExpr.RikkaScope, gx: Float, gy: Float) {
                var curScope = childScope
                for (c in children) {
                    when (c) {
                        is RikkaNode.ConstNode -> {
                            if (curScope === childScope) curScope = childScope.child()
                            RikkaUiExpr.declarePattern(curScope, c.pattern, surface.evalExpr(c.expr, curScope))
                        }
                        is RikkaNode.Scoped -> collectGroupBounds(c.children, c.scope, gx, gy)
                        is RikkaNode.ElementNode -> {
                            val tRaw = surface.evalAttr(c.attrs.firstOrNull { it.name == "transform" }?.value, curScope)?.toString()
                            val (tx, ty) = extractTranslate(tRaw)
                            mergeRect(computeApproxBounds(c, surface, curScope, gx + tx, gy + ty))
                        }
                        else -> {}
                    }
                }
            }
            collectGroupBounds(n.children, scope, ox, oy)
            union
        }
        else -> null
    }
}

private fun DrawScope.drawSvgChildren(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    palette: SvgPalette,
    defs: Map<String, SvgGradDef>,
    parentStyle: SvgStyleState,
    prefix: String = "",
    animState: SvgAnimState? = null,
) {
    var curScope = scope
    nodes.forEachIndexed { idx, node ->
        val path = "$prefix/$idx"
        when (node) {
            is RikkaNode.ConstNode -> {
                if (curScope === scope) curScope = scope.child()
                RikkaUiExpr.declarePattern(curScope, node.pattern, surface.evalExpr(node.expr, curScope))
            }
            is RikkaNode.Scoped -> drawSvgChildren(node.children, surface, node.scope, palette, defs, parentStyle, path, animState)
            is RikkaNode.ElementNode -> {
                if (node.name == "defs" || node.name == "style" || node.name == "desc" || node.name == "title") return@forEachIndexed
                drawSvgElement(node, surface, curScope, palette, defs, parentStyle, "$path:${node.name}", animState)
            }
            else -> {}
        }
    }
}

private fun DrawScope.drawSvgElement(
    node: RikkaNode.ElementNode,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    palette: SvgPalette,
    defs: Map<String, SvgGradDef>,
    parentStyle: SvgStyleState,
    elemKey: String = "",
    animState: SvgAnimState? = null,
) {
    val attrs = HashMap<String, Any?>()
    for (a in node.attrs) {
        if (a.name.startsWith("on:") || a.name == "onClick" || a.name == "class" || a.name == "style") continue
        val evaluated = surface.evalAttr(a.value, scope)
        if (animState != null && a.name in ANIMATABLE_SVG_NUM_ATTRS) {
            val prev = animState.prevNums["$elemKey@${a.name}"]
            val cur = parseFloat(evaluated, Float.NaN)
            if (prev != null && cur.isFinite()) {
                attrs[a.name] = prev + (cur - prev) * animState.t
            } else {
                attrs[a.name] = evaluated
            }
        } else {
            attrs[a.name] = evaluated
        }
    }

    val style = mergeStyle(parentStyle, attrs)
    val rawTransform = attrs["transform"]?.toString()
    val transformRaw = if (animState != null) {
        interpolateTransform(animState.prevTransforms[elemKey], rawTransform, animState.t)
    } else rawTransform

    val drawBody: DrawScope.() -> Unit = {
        when (node.name) {
            "g", "a" -> drawSvgChildren(node.children, surface, scope, palette, defs, style, elemKey, animState)
            "rect" -> {
                val x = parseFloat(attrs["x"], 0f)
                val y = parseFloat(attrs["y"], 0f)
                val w = parseFloat(attrs["width"], 0f)
                val h = parseFloat(attrs["height"], 0f)
                val rx = parseFloat(attrs["rx"], parseFloat(attrs["ry"], 0f))
                val ry = parseFloat(attrs["ry"], rx)
                if (w > 0f && h > 0f) {
                    val rect = Rect(x, y, x + w, y + h)
                    val cr = CornerRadius(rx, ry)
                    resolveFillBrush(style.fill, rect, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                        drawRoundRect(brush, Offset(x, y), Size(w, h), cr, style = Fill)
                    }
                    resolveStroke(style, palette)?.let { (color, stroke) ->
                        drawRoundRect(color, Offset(x, y), Size(w, h), cr, style = stroke)
                    }
                }
            }
            "circle" -> {
                val cx = parseFloat(attrs["cx"], 0f)
                val cy = parseFloat(attrs["cy"], 0f)
                val r = parseFloat(attrs["r"], 0f)
                if (r > 0f) {
                    val rect = Rect(cx - r, cy - r, cx + r, cy + r)
                    resolveFillBrush(style.fill, rect, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                        drawCircle(brush, r, Offset(cx, cy), style = Fill)
                    }
                    resolveStroke(style, palette)?.let { (color, stroke) ->
                        drawCircle(color, r, Offset(cx, cy), style = stroke)
                    }
                }
            }
            "ellipse" -> {
                val cx = parseFloat(attrs["cx"], 0f)
                val cy = parseFloat(attrs["cy"], 0f)
                val rx = parseFloat(attrs["rx"], 0f)
                val ry = parseFloat(attrs["ry"], 0f)
                if (rx > 0f && ry > 0f) {
                    val topLeft = Offset(cx - rx, cy - ry)
                    val sz = Size(rx * 2f, ry * 2f)
                    val rect = Rect(topLeft, sz)
                    resolveFillBrush(style.fill, rect, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                        drawOval(brush, topLeft, sz, style = Fill)
                    }
                    resolveStroke(style, palette)?.let { (color, stroke) ->
                        drawOval(color, topLeft, sz, style = stroke)
                    }
                }
            }
            "line" -> {
                val x1 = parseFloat(attrs["x1"], 0f)
                val y1 = parseFloat(attrs["y1"], 0f)
                val x2 = parseFloat(attrs["x2"], 0f)
                val y2 = parseFloat(attrs["y2"], 0f)
                resolveStroke(style, palette)?.let { (color, stroke) ->
                    drawLine(
                        color = color,
                        start = Offset(x1, y1),
                        end = Offset(x2, y2),
                        strokeWidth = stroke.width,
                        cap = stroke.cap,
                        pathEffect = stroke.pathEffect,
                    )
                }
            }
            "polyline", "polygon" -> {
                val pts = parsePoints(attrs["points"]?.toString())
                if (pts.size >= 2) {
                    val path = Path().apply {
                        moveTo(pts[0].x, pts[0].y)
                        for (i in 1 until pts.size) lineTo(pts[i].x, pts[i].y)
                        if (node.name == "polygon") close()
                    }
                    val bounds = path.getBounds()
                    val shouldFill = if (node.name == "polygon") {
                        true
                    } else {
                        // `<polyline>` defaults to unfilled so line/arrow traces aren't filled solid
                        // unless an explicit fill attribute (not "none") was specified.
                        attrs.containsKey("fill") && !style.fill.isNullOrBlank() && !style.fill.equals("none", ignoreCase = true)
                    }
                    if (shouldFill) {
                        resolveFillBrush(style.fill, bounds, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                            drawPath(path, brush, style = Fill)
                        }
                    }
                    resolveStroke(style, palette)?.let { (color, stroke) ->
                        drawPath(path, color, style = stroke)
                    }
                }
            }
            "path" -> {
                val d = attrs["d"]?.toString()?.trim().orEmpty()
                if (d.isNotEmpty()) {
                    val path = runCatching { PathParser().parsePathString(d).toPath() }.getOrNull()
                    if (path != null) {
                        val bounds = path.getBounds()
                        val hasStroke = !style.stroke.isNullOrBlank() && !style.stroke.equals("none", ignoreCase = true)
                        val isClosedPath = d.contains('Z', ignoreCase = true)
                        val shouldFill = style.fillExplicit || !hasStroke || isClosedPath
                        if (shouldFill) {
                            resolveFillBrush(style.fill, bounds, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                                drawPath(path, brush, style = Fill)
                            }
                        }
                        resolveStroke(style, palette)?.let { (color, stroke) ->
                            drawPath(path, color, style = stroke)
                        }
                    }
                }
            }
            "text" -> {
                val x = parseFloat(attrs["x"], 0f)
                val y = parseFloat(attrs["y"], 0f)
                val textContent = collectSvgText(node.children, surface, scope).trim()
                if (textContent.isNotEmpty()) {
                    val baseColor = resolveSvgColor(style.fill ?: "foreground", palette) ?: palette.foreground
                    val finalColor = baseColor.copy(alpha = (baseColor.alpha * style.opacity * style.fillOpacity).coerceIn(0f, 1f))
                    val dominantBaseline = attrs["dominant-baseline"]?.toString()?.lowercase()
                        ?: attrs["dominantBaseline"]?.toString()?.lowercase()
                    drawIntoCanvas { canvas ->
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = finalColor.toArgb()
                            textSize = style.fontSize.coerceIn(6f, 72f)
                            textAlign = when (style.textAnchor.lowercase()) {
                                "middle" -> Paint.Align.CENTER
                                "end" -> Paint.Align.RIGHT
                                else -> Paint.Align.LEFT
                            }
                            typeface = when (style.fontWeight.lowercase()) {
                                "bold", "700", "800", "900", "semibold", "600" -> Typeface.DEFAULT_BOLD
                                else -> Typeface.DEFAULT
                            }
                        }
                        val yAdjusted = when (dominantBaseline) {
                            "middle", "central" -> y - (paint.ascent() + paint.descent()) / 2f
                            "hanging", "text-before-edge" -> y - paint.ascent()
                            else -> y
                        }
                        canvas.nativeCanvas.drawText(textContent, x, yAdjusted, paint)
                    }
                }
            }
        }
    }

    if (transformRaw.isNullOrBlank()) {
        drawBody()
    } else {
        applyTransformsAndDraw(transformRaw, drawBody)
    }
}

private fun DrawScope.applyTransformsAndDraw(transformRaw: String, drawBody: DrawScope.() -> Unit) {
    val ops = Regex("""(translate|rotate|scale)\s*\(([^)]*)\)""").findAll(transformRaw).toList()
    if (ops.isEmpty()) {
        drawBody()
        return
    }
    withTransform({
        for (op in ops) {
            val kind = op.groupValues[1]
            val nums = op.groupValues[2].trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }
            when (kind) {
                "translate" -> {
                    val tx = nums.getOrNull(0) ?: 0f
                    val ty = nums.getOrNull(1) ?: 0f
                    if (tx.isFinite() && ty.isFinite()) translate(tx, ty)
                }
                "rotate" -> {
                    val deg = nums.getOrNull(0) ?: 0f
                    val cx = nums.getOrNull(1) ?: 0f
                    val cy = nums.getOrNull(2) ?: 0f
                    if (deg.isFinite() && cx.isFinite() && cy.isFinite()) rotate(deg, Offset(cx, cy))
                }
                "scale" -> {
                    val sx = nums.getOrNull(0) ?: 1f
                    val sy = nums.getOrNull(1) ?: sx
                    if (sx.isFinite() && sy.isFinite() && abs(sx) > 1e-4f && abs(sy) > 1e-4f) {
                        scale(sx, sy, Offset.Zero)
                    }
                }
            }
        }
    }) {
        drawBody()
    }
}

private fun extractTranslate(transformRaw: String?): Pair<Float, Float> {
    if (transformRaw.isNullOrBlank()) return 0f to 0f
    val m = Regex("""translate\s*\(([^)]*)\)""").find(transformRaw) ?: return 0f to 0f
    val nums = m.groupValues[1].trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }
    return (nums.getOrNull(0) ?: 0f) to (nums.getOrNull(1) ?: 0f)
}

private fun collectSvgText(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
): String {
    val sb = StringBuilder()
    var curScope = scope
    for (n in nodes) {
        when (n) {
            is RikkaNode.Text -> sb.append(n.value)
            is RikkaNode.Markdown -> sb.append(n.text)
            is RikkaNode.ExprNode -> sb.append(RikkaUiExpr.displayValue(surface.evalExpr(n.expr, curScope)).orEmpty())
            is RikkaNode.ConstNode -> {
                if (curScope === scope) curScope = scope.child()
                RikkaUiExpr.declarePattern(curScope, n.pattern, surface.evalExpr(n.expr, curScope))
            }
            is RikkaNode.Scoped -> sb.append(collectSvgText(n.children, surface, n.scope))
            is RikkaNode.ElementNode -> sb.append(collectSvgText(n.children, surface, curScope))
            else -> {}
        }
    }
    return sb.toString()
}

private fun mergeStyle(parent: SvgStyleState, attrs: Map<String, Any?>): SvgStyleState {
    val hasFillAttr = attrs.containsKey("fill")
    val fill = if (hasFillAttr) attrs["fill"]?.toString()?.trim() else parent.fill
    val fillExplicit = hasFillAttr || parent.fillExplicit
    val stroke = if (attrs.containsKey("stroke")) attrs["stroke"]?.toString()?.trim() else parent.stroke
    val strokeWidth = parseFloat(attrs["stroke-width"] ?: attrs["strokeWidth"], parent.strokeWidth)
    val opacity = parent.opacity * parseFloat(attrs["opacity"], 1f).coerceIn(0f, 1f)
    val fillOpacity = parseFloat(attrs["fill-opacity"] ?: attrs["fillOpacity"], parent.fillOpacity).coerceIn(0f, 1f)
    val strokeOpacity = parseFloat(attrs["stroke-opacity"] ?: attrs["strokeOpacity"], parent.strokeOpacity).coerceIn(0f, 1f)
    val fontSize = parseFloat(attrs["font-size"] ?: attrs["fontSize"], parent.fontSize)
    val fontWeight = (attrs["font-weight"] ?: attrs["fontWeight"])?.toString() ?: parent.fontWeight
    val textAnchor = (attrs["text-anchor"] ?: attrs["textAnchor"])?.toString() ?: parent.textAnchor
    val cap = when ((attrs["stroke-linecap"] ?: attrs["strokeLinecap"])?.toString()?.lowercase()) {
        "round" -> StrokeCap.Round
        "square" -> StrokeCap.Square
        "butt" -> StrokeCap.Butt
        else -> parent.strokeLinecap
    }
    val join = when ((attrs["stroke-linejoin"] ?: attrs["strokeLinejoin"])?.toString()?.lowercase()) {
        "round" -> StrokeJoin.Round
        "bevel" -> StrokeJoin.Bevel
        "miter" -> StrokeJoin.Miter
        else -> parent.strokeLinejoin
    }
    val dashRaw = (attrs["stroke-dasharray"] ?: attrs["strokeDasharray"])?.toString()
    val dashArray = if (dashRaw != null) {
        val parts = dashRaw.trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }.filter { it > 0f }
        if (parts.isEmpty()) null else if (parts.size == 1) floatArrayOf(parts[0], parts[0]) else parts.toFloatArray()
    } else parent.dashArray

    return SvgStyleState(fill, fillExplicit, stroke, strokeWidth, opacity, fillOpacity, strokeOpacity, fontSize, fontWeight, textAnchor, cap, join, dashArray)
}

private fun resolveFillBrush(
    raw: String?,
    bounds: Rect,
    alpha: Float,
    palette: SvgPalette,
    defs: Map<String, SvgGradDef>,
): Brush? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true) || trimmed.equals("transparent", ignoreCase = true)) {
        return null
    }
    val urlMatch = Regex("""^url\(#([^)]+)\)$""").matchEntire(trimmed)
    if (urlMatch != null) {
        val grad = defs[urlMatch.groupValues[1]] ?: return null
        val stops = grad.stops.map { (off, col) -> off to col.copy(alpha = (col.alpha * alpha).coerceIn(0f, 1f)) }.toTypedArray()
        val w = bounds.width.coerceAtLeast(1f)
        val h = bounds.height.coerceAtLeast(1f)
        return if (grad.isRadial) {
            Brush.radialGradient(
                colorStops = stops,
                center = bounds.center,
                radius = maxOf(w, h) * 0.65f,
            )
        } else {
            Brush.linearGradient(
                colorStops = stops,
                start = Offset(bounds.left + grad.x1 * w, bounds.top + grad.y1 * h),
                end = Offset(bounds.left + grad.x2 * w, bounds.top + grad.y2 * h),
            )
        }
    }
    val color = resolveSvgColor(trimmed, palette) ?: return null
    val finalColor = color.copy(alpha = (color.alpha * alpha).coerceIn(0f, 1f))
    return Brush.linearGradient(listOf(finalColor, finalColor))
}

private fun resolveStroke(style: SvgStyleState, palette: SvgPalette): Pair<Color, Stroke>? {
    val raw = style.stroke?.trim() ?: return null
    if (raw.isEmpty() || raw.equals("none", ignoreCase = true) || raw.equals("transparent", ignoreCase = true)) return null
    val base = resolveSvgColor(raw, palette) ?: return null
    val color = base.copy(alpha = (base.alpha * style.opacity * style.strokeOpacity).coerceIn(0f, 1f))
    val effect = style.dashArray?.let { PathEffect.dashPathEffect(it, 0f) }
    val stroke = Stroke(
        width = style.strokeWidth.coerceIn(0.25f, 32f),
        cap = style.strokeLinecap,
        join = style.strokeLinejoin,
        pathEffect = effect,
    )
    return color to stroke
}

internal fun resolveSvgColor(raw: String?, palette: SvgPalette): Color? {
    val s = raw?.trim()?.lowercase() ?: return null
    if (s.isEmpty() || s == "none") return null
    if (s == "transparent") return Color.Transparent
    when (s) {
        "background" -> return palette.background
        "surface" -> return palette.surface
        "foreground", "ink", "currentcolor" -> return palette.foreground
        "muted" -> return palette.muted
        "muted-foreground", "subtle" -> return palette.mutedForeground
        "border" -> return palette.border
        "primary" -> return palette.primary
        "accent" -> return palette.accent
        "success", "ok" -> return palette.success
        "warning", "warn" -> return palette.warning
        "danger", "err", "error" -> return palette.danger
        "info" -> return palette.info
        "chart-1", "chart1" -> return palette.chartColors.getOrElse(0) { palette.accent }
        "chart-2", "chart2" -> return palette.chartColors.getOrElse(1) { palette.success }
        "chart-3", "chart3" -> return palette.chartColors.getOrElse(2) { palette.warning }
        "chart-4", "chart4" -> return palette.chartColors.getOrElse(3) { palette.info }
        "chart-5", "chart5" -> return palette.chartColors.getOrElse(4) { palette.danger }
        "chart-6", "chart6" -> return palette.chartColors.getOrElse(5) { palette.primary }
        "white" -> return Color.White
        "black" -> return Color.Black
        "red" -> return Color(0xFFEF4444)
        "green" -> return Color(0xFF22C55E)
        "blue" -> return Color(0xFF3B82F6)
        "yellow", "gold" -> return Color(0xFFFACC15)
        "orange" -> return Color(0xFFF97316)
        "amber" -> return Color(0xFFF59E0B)
        "cyan" -> return Color(0xFF06B6D4)
        "teal" -> return Color(0xFF14B8A6)
        "purple", "violet" -> return Color(0xFF8B5CF6)
        "pink" -> return Color(0xFFEC4899)
        "gray", "grey" -> return Color(0xFF94A3B8)
    }
    if (s.startsWith("#")) {
        val hex = s.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToIntOrNull(16) ?: return null
                val g = hex[1].digitToIntOrNull(16) ?: return null
                val b = hex[2].digitToIntOrNull(16) ?: return null
                Color(r * 17, g * 17, b * 17)
            }
            6 -> hex.toLongOrNull(16)?.let { Color((0xFF000000L or it).toInt()) }
            8 -> {
                val rgb = hex.substring(0, 6).toLongOrNull(16) ?: return null
                val a = hex.substring(6, 8).toIntOrNull(16) ?: return null
                Color(((a.toLong() shl 24) or rgb).toInt())
            }
            else -> null
        }
    }
    val rgb = Regex("""^rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)(?:\s*,\s*([0-9.]+))?\s*\)$""").matchEntire(s)
    if (rgb != null) {
        val r = rgb.groupValues[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val g = rgb.groupValues[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val b = rgb.groupValues[3].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val a = rgb.groupValues[4].toFloatOrNull()?.coerceIn(0f, 1f) ?: 1f
        return Color(r / 255f, g / 255f, b / 255f, a)
    }
    return null
}

private fun parseFloat(v: Any?, default: Float): Float {
    val f = when (v) {
        is Number -> v.toFloat()
        is String -> v.trim().removeSuffix("px").toFloatOrNull()
        else -> null
    }
    return if (f != null && f.isFinite()) f else default
}

private fun parsePercentOrFloat(v: Any?, default: Float): Float {
    val s = v?.toString()?.trim() ?: return default
    if (s.endsWith("%")) {
        val p = s.dropLast(1).toFloatOrNull()
        if (p != null && p.isFinite()) return p / 100f
    }
    return parseFloat(v, default)
}

private fun parsePoints(raw: String?): List<Offset> {
    if (raw.isNullOrBlank()) return emptyList()
    val nums = raw.trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }.filter { it.isFinite() }
    val out = mutableListOf<Offset>()
    var i = 0
    while (i + 1 < nums.size) {
        out.add(Offset(nums[i], nums[i + 1]))
        i += 2
    }
    return out
}
