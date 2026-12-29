package me.rerere.rikkahub.ui.components.rikkaui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.graphics.SolidColor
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
import kotlin.math.cos
import kotlin.math.sin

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

internal data class SvgGradDef(
    val isRadial: Boolean,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val stops: List<Pair<Float, Color>>,
)

internal data class SvgStyleState(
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

internal data class SvgAffine(
    val a: Float = 1f,
    val b: Float = 0f,
    val c: Float = 0f,
    val d: Float = 1f,
    val e: Float = 0f,
    val f: Float = 0f,
) {
    fun map(x: Float, y: Float): Offset = Offset(a * x + c * y + e, b * x + d * y + f)
    fun map(point: Offset): Offset = map(point.x, point.y)

    operator fun times(other: SvgAffine): SvgAffine = SvgAffine(
        a = a * other.a + c * other.b,
        b = b * other.a + d * other.b,
        c = a * other.c + c * other.d,
        d = b * other.c + d * other.d,
        e = a * other.e + c * other.f + e,
        f = b * other.e + d * other.f + f,
    )

    fun inverse(): SvgAffine? {
        val det = a * d - b * c
        if (!det.isFinite() || abs(det) < 1e-6f) return null
        val inv = 1f / det
        return SvgAffine(
            a = d * inv,
            b = -b * inv,
            c = -c * inv,
            d = a * inv,
            e = (c * f - d * e) * inv,
            f = (b * e - a * f) * inv,
        )
    }

    fun mapRect(rect: Rect): Rect {
        val p1 = map(rect.left, rect.top)
        val p2 = map(rect.right, rect.top)
        val p3 = map(rect.right, rect.bottom)
        val p4 = map(rect.left, rect.bottom)
        return Rect(
            left = minOf(p1.x, p2.x, p3.x, p4.x),
            top = minOf(p1.y, p2.y, p3.y, p4.y),
            right = maxOf(p1.x, p2.x, p3.x, p4.x),
            bottom = maxOf(p1.y, p2.y, p3.y, p4.y),
        )
    }

    companion object {
        val Identity = SvgAffine()
    }
}

internal data class SvgTransformOp(val kind: String, val args: List<Float>)

private val SVG_TRANSFORM_REGEX = Regex("""(translate|rotate|scale)\s*\(([^)]*)\)""", RegexOption.IGNORE_CASE)

internal fun parseSvgTransformOps(raw: String?): List<SvgTransformOp> {
    if (raw.isNullOrBlank()) return emptyList()
    return SVG_TRANSFORM_REGEX.findAll(raw).map { match ->
        val numbers = match.groupValues[2].trim()
            .split(Regex("""[\s,]+"""))
            .mapNotNull { it.toFloatOrNull() }
        SvgTransformOp(match.groupValues[1].lowercase(), numbers)
    }.toList()
}

internal fun SvgTransformOp.toAffine(): SvgAffine? = when (kind) {
    "translate" -> {
        val tx = args.getOrNull(0) ?: 0f
        val ty = args.getOrNull(1) ?: 0f
        if (tx.isFinite() && ty.isFinite()) SvgAffine(e = tx, f = ty) else null
    }
    "rotate" -> {
        val deg = args.getOrNull(0) ?: 0f
        val cx = args.getOrNull(1) ?: 0f
        val cy = args.getOrNull(2) ?: 0f
        if (!deg.isFinite() || !cx.isFinite() || !cy.isFinite()) {
            null
        } else {
            val rad = deg * (Math.PI / 180.0)
            val cosValue = cos(rad).toFloat()
            val sinValue = sin(rad).toFloat()
            val rotation = SvgAffine(a = cosValue, b = sinValue, c = -sinValue, d = cosValue)
            SvgAffine(e = cx, f = cy) * rotation * SvgAffine(e = -cx, f = -cy)
        }
    }
    "scale" -> {
        val sx = args.getOrNull(0) ?: 1f
        val sy = args.getOrNull(1) ?: sx
        if (sx.isFinite() && sy.isFinite() && abs(sx) > 1e-4f && abs(sy) > 1e-4f) {
            SvgAffine(a = sx, d = sy)
        } else null
    }
    else -> null
}

internal fun parseSvgTransformAffine(raw: String?): SvgAffine {
    var matrix = SvgAffine.Identity
    for (op in parseSvgTransformOps(raw)) {
        val local = op.toAffine() ?: continue
        matrix = matrix * local
    }
    return matrix
}

internal data class SvgViewport(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

internal fun svgPointFromTap(
    tapX: Float,
    tapY: Float,
    viewBoxX: Float,
    viewBoxY: Float,
    viewBoxWidth: Float,
    viewBoxHeight: Float,
    canvasWidth: Float,
    canvasHeight: Float,
): Offset = Offset(
    viewBoxX + tapX * viewBoxWidth / canvasWidth.coerceAtLeast(1f),
    viewBoxY + tapY * viewBoxHeight / canvasHeight.coerceAtLeast(1f),
)

internal data class SvgHitRegion(
    val bounds: Rect,
    val matrix: SvgAffine,
    val inverse: SvgAffine,
    val onClick: () -> Unit = {},
    val hasClick: Boolean = true,
    val onDrag: ((Map<String, Any>) -> Unit)? = null,
) {
    val rect: Rect get() = matrix.mapRect(bounds)

    constructor(rect: Rect, onClick: () -> Unit) : this(rect, SvgAffine.Identity, SvgAffine.Identity, onClick, true, null)

    fun contains(point: Offset): Boolean = bounds.contains(inverse.map(point))
}

private val ANIMATABLE_SVG_NUM_ATTRS = setOf(
    "cx", "cy", "x", "y", "width", "height", "r", "rx", "ry", "x1", "y1", "x2", "y2", "opacity",
)

private val TRANSFORM_NUM_REGEX = Regex("""-?\d+(?:\.\d+)?""")

private val SVG_PAINT_URL_REGEX = Regex("""^url\(\s*['"]?#([^)'"]+)['"]?\s*\)$""", RegexOption.IGNORE_CASE)

private val SVG_NON_RENDERED_SUBTREES = setOf(
    "defs", "style", "desc", "title", "linearGradient", "radialGradient", "stop",
    "clipPath", "mask", "pattern", "marker", "symbol", "filter",
)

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
            is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(n, surface)) {
                collectNumericAttrSnapshot(n.children, surface, n.scope, path, outNums, outTransforms)
            }
            is RikkaNode.ElementNode -> {
                if (!RikkaUiVisibility.isElementVisible(n, surface, curScope)) return@forEachIndexed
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

internal data class SvgAnimState(
    val numbers: Map<String, Float>,
    val transforms: Map<String, String>,
)

internal fun interpolateSvg(from: SvgAnimState, to: SvgAnimState, t: Float) = SvgAnimState(
    to.numbers.mapValues { (key, end) ->
        val start = from.numbers[key] ?: end
        start + (end - start) * t
    },
    to.transforms.mapValues { (key, end) ->
        interpolateTransform(from.transforms[key], end, t) ?: end
    },
)

@Composable
internal fun RikkaSvgCanvas(
    node: RikkaNode.ElementNode,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    palette: SvgPalette,
    animate: Boolean = false,
    isDragging: Boolean = false,
    onDraggingChange: (Boolean) -> Unit = {},
    unclosedStreaming: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // Subscribe to reactive state + clock revisions so SVG redraws and cached geometry/defs stay fresh.
    val tick = surface.version.intValue
    val clockTick = surface.clockRevision

    val viewBoxRaw = surface.evalAttr(node.attrs.firstOrNull { it.name.equals("viewBox", ignoreCase = true) }?.value, scope)?.toString()
    val widthAttr = surface.evalAttr(node.attrs.firstOrNull { it.name == "width" }?.value, scope)
    val heightAttr = surface.evalAttr(node.attrs.firstOrNull { it.name == "height" }?.value, scope)

    val (vbX, vbY, vbW, vbH) = parseViewBox(viewBoxRaw, widthAttr, heightAttr)
    val aspect = (vbW / vbH).coerceIn(0.25f, 6f)

    val animation = if (animate && !isDragging) {
        val target = remember(node, surface, scope, tick, clockTick) {
            val n = LinkedHashMap<String, Float>()
            val tr = LinkedHashMap<String, String>()
            collectNumericAttrSnapshot(node.children, surface, scope, "", n, tr)
            SvgAnimState(n, tr)
        }
        rikkaAnimatedValue(target, true, ::interpolateSvg)
    } else null

    // Collect <defs> gradients + interactive click/drag targets; rebuild only on state/clock/theme changes.
    val defs = remember(node, surface, scope, tick, clockTick, palette) {
        collectSvgGradients(node.children, surface, scope, palette)
    }
    val hitRegions = remember(node, surface, scope, tick, clockTick) {
        mutableListOf<SvgHitRegion>().also { out ->
            collectSvgHitRegions(node.children, surface, scope, out)
        }
    }
    val rootClickExpr = (node.attrs.firstOrNull { it.name == "on:click" || it.name == "onClick" }?.value as? RikkaAttrValue.ExprVal)?.expr
    val rootDragExpr = (node.attrs.firstOrNull { it.name == "on:drag" || it.name == "onDrag" }?.value as? RikkaAttrValue.ExprVal)?.expr
    val latestHitRegions = rememberUpdatedState(hitRegions)
    val latestViewport = rememberUpdatedState(SvgViewport(vbX, vbY, vbW, vbH))
    val latestOnDragging = rememberUpdatedState(onDraggingChange)

    val hasClicks = rootClickExpr != null || hitRegions.any { it.hasClick }
    val hasDrags = rootDragExpr != null || hitRegions.any { it.onDrag != null }

    val tapMod = if (hasClicks) {
        Modifier.pointerInput(rootClickExpr, surface, scope) {
            detectTapGestures { tap ->
                val viewport = latestViewport.value
                val point = svgPointFromTap(
                    tapX = tap.x,
                    tapY = tap.y,
                    viewBoxX = viewport.x,
                    viewBoxY = viewport.y,
                    viewBoxWidth = viewport.width,
                    viewBoxHeight = viewport.height,
                    canvasWidth = size.width.toFloat(),
                    canvasHeight = size.height.toFloat(),
                )
                var handled = false
                for (region in latestHitRegions.value.asReversed()) {
                    if (!region.hasClick) continue
                    if (region.contains(point)) {
                        region.onClick()
                        handled = true
                        break
                    }
                }
                if (!handled && rootClickExpr != null) {
                    surface.runHandler(rootClickExpr, scope)
                }
            }
        }
    } else Modifier

    val dragMod = if (hasDrags) {
        Modifier.pointerInput(rootDragExpr, surface, scope) {
            var activeHandler: ((Map<String, Any>) -> Unit)? = null
            var startPt = Offset.Zero
            var lastPt = Offset.Zero
            fun toSvg(offset: Offset): Offset {
                val viewport = latestViewport.value
                val pt = svgPointFromTap(
                    tapX = offset.x,
                    tapY = offset.y,
                    viewBoxX = viewport.x,
                    viewBoxY = viewport.y,
                    viewBoxWidth = viewport.width,
                    viewBoxHeight = viewport.height,
                    canvasWidth = size.width.toFloat(),
                    canvasHeight = size.height.toFloat(),
                )
                return Offset(
                    pt.x.coerceIn(viewport.x, viewport.x + viewport.width),
                    pt.y.coerceIn(viewport.y, viewport.y + viewport.height),
                )
            }
            fun payload(pt: Offset, phase: String): Map<String, Any> = mapOf(
                "x" to kotlin.math.round(pt.x.toDouble() * 1000.0) / 1000.0,
                "y" to kotlin.math.round(pt.y.toDouble() * 1000.0) / 1000.0,
                "dx" to kotlin.math.round((pt.x - lastPt.x).toDouble() * 1000.0) / 1000.0,
                "dy" to kotlin.math.round((pt.y - lastPt.y).toDouble() * 1000.0) / 1000.0,
                "startX" to kotlin.math.round(startPt.x.toDouble() * 1000.0) / 1000.0,
                "startY" to kotlin.math.round(startPt.y.toDouble() * 1000.0) / 1000.0,
                "phase" to phase,
            )
            detectDragGestures(
                onDragStart = { startOffset ->
                    val pt = toSvg(startOffset)
                    startPt = pt
                    lastPt = pt
                    val matched = latestHitRegions.value.asReversed().firstOrNull { it.onDrag != null && it.contains(pt) }?.onDrag
                    activeHandler = matched ?: rootDragExpr?.let { expr ->
                        { p -> surface.runHandler(expr, scope, p) }
                    }
                    if (activeHandler != null) {
                        latestOnDragging.value(true)
                        activeHandler?.invoke(payload(pt, "start"))
                    }
                },
                onDrag = { change, _ ->
                    val h = activeHandler ?: return@detectDragGestures
                    change.consume()
                    val pt = toSvg(change.position)
                    val p = payload(pt, "move")
                    lastPt = pt
                    h(p)
                },
                onDragEnd = {
                    activeHandler?.invoke(payload(lastPt, "end"))
                    activeHandler = null
                    latestOnDragging.value(false)
                },
                onDragCancel = {
                    activeHandler?.invoke(payload(lastPt, "end"))
                    activeHandler = null
                    latestOnDragging.value(false)
                },
            )
        }
    } else Modifier

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspect)
                .then(tapMod)
                .then(dragMod),
        ) {
            val sx = size.width / vbW
            val sy = size.height / vbH
            withTransform({
                scale(sx, sy, pivot = Offset.Zero)
                translate(-vbX, -vbY)
            }) {
                drawSvgChildren(node.children, surface, scope, palette, defs, SvgStyleState(), "", animation?.value)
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

private fun walkSvgElements(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    parentScope: RikkaUiExpr.RikkaScope,
    visit: (RikkaNode.ElementNode, RikkaUiExpr.RikkaScope) -> Unit,
) {
    var scope = parentScope
    for (n in nodes) {
        when (n) {
            is RikkaNode.ConstNode -> {
                if (scope === parentScope) scope = parentScope.child()
                RikkaUiExpr.declarePattern(scope, n.pattern, surface.evalExpr(n.expr, scope))
            }
            is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(n, surface)) {
                walkSvgElements(n.children, surface, n.scope, visit)
            }
            is RikkaNode.ElementNode -> if (RikkaUiVisibility.isElementVisible(n, surface, scope)) {
                visit(n, scope)
                walkSvgElements(n.children, surface, scope, visit)
            }
            else -> {}
        }
    }
}

private fun collectGradientStops(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    palette: SvgPalette,
): List<Pair<Float, Color>> {
    val stops = mutableListOf<Pair<Float, Color>>()
    walkSvgElements(nodes, surface, scope) { stop, stopScope ->
        if (stop.name != "stop") return@walkSvgElements
        val offset = parsePercentOrFloat(
            surface.evalAttr(stop.attrs.firstOrNull { it.name.equals("offset", ignoreCase = true) }?.value, stopScope),
            0f,
        ).coerceIn(0f, 1f)
        val colorRaw = surface.evalAttr(
            stop.attrs.firstOrNull {
                it.name.equals("stop-color", ignoreCase = true) || it.name.equals("stopColor", ignoreCase = true)
            }?.value,
            stopScope,
        )?.toString()
        val opacity = parseFloat(
            surface.evalAttr(
                stop.attrs.firstOrNull {
                    it.name.equals("stop-opacity", ignoreCase = true) || it.name.equals("stopOpacity", ignoreCase = true)
                }?.value,
                stopScope,
            ),
            1f,
        ).coerceIn(0f, 1f)
        val color = (resolveSvgColor(colorRaw, palette) ?: palette.accent).let {
            it.copy(alpha = (it.alpha * opacity).coerceIn(0f, 1f))
        }
        stops.add(offset to color)
    }
    return stops
}

internal fun collectSvgGradients(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    palette: SvgPalette,
): Map<String, SvgGradDef> {
    val map = LinkedHashMap<String, SvgGradDef>()
    walkSvgElements(nodes, surface, scope) { n, elementScope ->
        if (n.name != "linearGradient" && n.name != "radialGradient") return@walkSvgElements
        val id = surface.evalAttr(n.attrs.firstOrNull { it.name.equals("id", ignoreCase = true) }?.value, elementScope)
            ?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@walkSvgElements
        // Duplicate ids resolve to the first valid definition in document order, matching SVG/DOM lookup.
        if (id in map) return@walkSvgElements
        val stops = collectGradientStops(n.children, surface, elementScope, palette)
        if (stops.size < 2) return@walkSvgElements
        val x1 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name.equals("x1", ignoreCase = true) }?.value, elementScope), 0f)
        val y1 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name.equals("y1", ignoreCase = true) }?.value, elementScope), 0f)
        val x2 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name.equals("x2", ignoreCase = true) }?.value, elementScope), 1f)
        val y2 = parsePercentOrFloat(surface.evalAttr(n.attrs.firstOrNull { it.name.equals("y2", ignoreCase = true) }?.value, elementScope), 0f)
        map[id] = SvgGradDef(n.name == "radialGradient", x1, y1, x2, y2, stops)
    }
    return map
}

private fun unionRect(a: Rect?, b: Rect?): Rect? = when {
    a == null -> b
    b == null -> a
    else -> Rect(
        left = minOf(a.left, b.left),
        top = minOf(a.top, b.top),
        right = maxOf(a.right, b.right),
        bottom = maxOf(a.bottom, b.bottom),
    )
}

internal fun collectSvgHitRegions(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    out: MutableList<SvgHitRegion>,
) {
    SvgHitCollector(surface, SvgAffine.Identity).collect(nodes, scope, out)
}

internal fun collectHitRegions(
    nodes: List<RikkaNode>,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
    ox: Float,
    oy: Float,
    out: MutableList<SvgHitRegion>,
) {
    SvgHitCollector(surface, SvgAffine(e = ox, f = oy)).collect(nodes, scope, out)
}

private class SvgHitCollector(
    private val surface: RikkaUiSurface,
    private val initialMatrix: SvgAffine,
) {
    fun collect(
        nodes: List<RikkaNode>,
        scope: RikkaUiExpr.RikkaScope,
        out: MutableList<SvgHitRegion>,
    ) {
        collectNodes(nodes, scope, initialMatrix, SvgStyleState(), out)
    }

    private fun collectNodes(
        list: List<RikkaNode>,
        parentScope: RikkaUiExpr.RikkaScope,
        baseMatrix: SvgAffine,
        parentStyle: SvgStyleState,
        sink: MutableList<SvgHitRegion>,
    ): Rect? {
        var curScope = parentScope
        var union: Rect? = null
        for (n in list) {
            when (n) {
                is RikkaNode.ConstNode -> {
                    if (curScope === parentScope) curScope = parentScope.child()
                    RikkaUiExpr.declarePattern(curScope, n.pattern, surface.evalExpr(n.expr, curScope))
                }
                is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(n, surface)) {
                    union = unionRect(
                        union,
                        collectNodes(n.children, n.scope, baseMatrix, parentStyle, sink),
                    )
                }
                is RikkaNode.ElementNode -> {
                    union = unionRect(union, collectElement(n, curScope, baseMatrix, parentStyle, sink))
                }
                else -> {}
            }
        }
        return union
    }

    private fun collectElement(
        node: RikkaNode.ElementNode,
        elementScope: RikkaUiExpr.RikkaScope,
        baseMatrix: SvgAffine,
        parentStyle: SvgStyleState,
        sink: MutableList<SvgHitRegion>,
    ): Rect? {
        if (node.name in SVG_NON_RENDERED_SUBTREES) return null
        if (!RikkaUiVisibility.isElementVisible(node, surface, elementScope)) return null
        val attrs = HashMap<String, Any?>()
        for (a in node.attrs) {
            if (a.name.startsWith("on:") || a.name == "onClick" || a.name == "class" || a.name == "style") continue
            attrs[a.name] = surface.evalAttr(a.value, elementScope)
        }
        val style = mergeStyle(parentStyle, attrs)
        val localTransform = parseSvgTransformAffine(attrs["transform"]?.toString())
        val fullMatrix = baseMatrix * localTransform
        val clickAttr = node.attrs.firstOrNull { it.name == "on:click" || it.name == "onClick" }?.value
            as? RikkaAttrValue.ExprVal
        val dragAttr = node.attrs.firstOrNull { it.name == "on:drag" || it.name == "onDrag" }?.value
            as? RikkaAttrValue.ExprVal
        val clickCb: (() -> Unit)? = clickAttr?.let { attr -> { surface.runHandler(attr.expr, elementScope) } }
        val dragCb: ((Map<String, Any>) -> Unit)? = dragAttr?.let { attr -> { p -> surface.runHandler(attr.expr, elementScope, p) } }
        return when (node.name) {
            "g", "a" -> {
                val childSink = if (clickCb != null || dragCb != null) mutableListOf<SvgHitRegion>() else sink
                val localUnion = collectNodes(node.children, elementScope, fullMatrix, style, childSink)
                if (clickCb != null || dragCb != null) {
                    if (localUnion != null) {
                        fullMatrix.inverse()?.let { inverse ->
                            sink.add(SvgHitRegion(localUnion, fullMatrix, inverse, clickCb ?: {}, clickCb != null, dragCb))
                        }
                    }
                    sink.addAll(childSink)
                }
                localUnion?.let { localTransform.mapRect(it) }
            }
            "rect", "circle", "ellipse", "line", "polyline", "polygon", "path", "text" -> {
                val localBounds = computeLocalBounds(node, attrs, style, surface, elementScope)
                if (localBounds == null) {
                    null
                } else {
                    if (clickCb != null || dragCb != null) {
                        fullMatrix.inverse()?.let { inverse ->
                            sink.add(SvgHitRegion(localBounds, fullMatrix, inverse, clickCb ?: {}, clickCb != null, dragCb))
                        }
                    }
                    localTransform.mapRect(localBounds)
                }
            }
            else -> null
        }
    }
}

private fun computeLocalBounds(
    node: RikkaNode.ElementNode,
    attrs: Map<String, Any?>,
    style: SvgStyleState,
    surface: RikkaUiSurface,
    scope: RikkaUiExpr.RikkaScope,
): Rect? {
    fun attrF(name: String, alias: String? = null, default: Float = 0f): Float {
        val raw = attrs[name] ?: alias?.let { attrs[it] }
        return parseFloat(raw, default)
    }
    return when (node.name) {
        "rect" -> {
            val x = attrF("x")
            val y = attrF("y")
            val w = attrF("width")
            val h = attrF("height")
            if (w > 0f && h > 0f) Rect(x, y, x + w, y + h) else null
        }
        "circle" -> {
            val cx = attrF("cx")
            val cy = attrF("cy")
            val r = attrF("r")
            if (r <= 0f) null else {
                val hitR = r.coerceAtLeast(10f)
                Rect(cx - hitR, cy - hitR, cx + hitR, cy + hitR)
            }
        }
        "ellipse" -> {
            val cx = attrF("cx")
            val cy = attrF("cy")
            val rx = attrF("rx")
            val ry = attrF("ry")
            if (rx <= 0f || ry <= 0f) null else {
                val hitRx = rx.coerceAtLeast(8f)
                val hitRy = ry.coerceAtLeast(8f)
                Rect(cx - hitRx, cy - hitRy, cx + hitRx, cy + hitRy)
            }
        }
        "line" -> {
            val x1 = attrF("x1")
            val y1 = attrF("y1")
            val x2 = attrF("x2")
            val y2 = attrF("y2")
            Rect(minOf(x1, x2) - 6f, minOf(y1, y2) - 6f, maxOf(x1, x2) + 6f, maxOf(y1, y2) + 6f)
        }
        "polygon", "polyline" -> {
            val pts = parsePoints(attrs["points"]?.toString())
            if (pts.isEmpty()) null else {
                var minX = Float.POSITIVE_INFINITY
                var minY = Float.POSITIVE_INFINITY
                var maxX = Float.NEGATIVE_INFINITY
                var maxY = Float.NEGATIVE_INFINITY
                for (p in pts) {
                    if (p.x < minX) minX = p.x
                    if (p.y < minY) minY = p.y
                    if (p.x > maxX) maxX = p.x
                    if (p.y > maxY) maxY = p.y
                }
                val padX = if (maxX - minX < 12f) 6f else 0f
                val padY = if (maxY - minY < 12f) 6f else 0f
                Rect(minX - padX, minY - padY, maxX + padX, maxY + padY)
            }
        }
        "path" -> {
            val d = attrs["d"]?.toString()?.trim().orEmpty()
            if (d.isEmpty()) null else {
                val parsedBounds = runCatching { PathParser().parsePathString(d).toPath().getBounds() }.getOrNull()
                    ?.takeIf { it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() }
                val bounds = parsedBounds ?: parseSvgPathBoundsFallback(d)
                if (bounds == null) null else {
                    val padX = if (bounds.width < 12f) 6f else 0f
                    val padY = if (bounds.height < 12f) 6f else 0f
                    Rect(
                        bounds.left - padX,
                        bounds.top - padY,
                        bounds.right + padX,
                        bounds.bottom + padY,
                    )
                }
            }
        }
        "text" -> {
            val text = collectSvgText(node.children, surface, scope).trim()
            if (text.isEmpty()) {
                null
            } else {
                val x = attrF("x")
                val y = attrF("y")
                val fontSize = style.fontSize.coerceIn(6f, 72f)
                val estimatedWidth = (text.length * fontSize * 0.65f).coerceAtLeast(20f)
                val left = when (style.textAnchor.lowercase()) {
                    "middle" -> x - estimatedWidth * 0.5f
                    "end" -> x - estimatedWidth
                    else -> x
                }
                Rect(left, y - fontSize, left + estimatedWidth, y + fontSize * 0.4f)
            }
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
            is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(node, surface)) {
                drawSvgChildren(node.children, surface, node.scope, palette, defs, parentStyle, path, animState)
            }
            is RikkaNode.ElementNode -> {
                if (!RikkaUiVisibility.isElementVisible(node, surface, curScope)) return@forEachIndexed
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
    if (!RikkaUiVisibility.isElementVisible(node, surface, scope)) return
    val attrs = HashMap<String, Any?>()
    for (a in node.attrs) {
        if (a.name.startsWith("on:") || a.name == "onClick" || a.name == "class" || a.name == "style") continue
        val animated = when {
            animState == null -> null
            a.name == "transform" -> animState.transforms[elemKey]
            a.name in ANIMATABLE_SVG_NUM_ATTRS -> animState.numbers["$elemKey@${a.name}"]
            else -> null
        }
        attrs[a.name] = animated ?: surface.evalAttr(a.value, scope)
    }

    val style = mergeStyle(parentStyle, attrs)
    val transformRaw = attrs["transform"]?.toString()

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
                    resolveSvgPaintBrush(style.fill, rect, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                        drawRoundRect(brush, Offset(x, y), Size(w, h), cr, style = Fill)
                    }
                    resolveSvgStrokePaint(style, rect, palette, defs)?.let { (brush, stroke) ->
                        drawRoundRect(brush, Offset(x, y), Size(w, h), cr, style = stroke)
                    }
                }
            }
            "circle" -> {
                val cx = parseFloat(attrs["cx"], 0f)
                val cy = parseFloat(attrs["cy"], 0f)
                val r = parseFloat(attrs["r"], 0f)
                if (r > 0f) {
                    val rect = Rect(cx - r, cy - r, cx + r, cy + r)
                    resolveSvgPaintBrush(style.fill, rect, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                        drawCircle(brush, r, Offset(cx, cy), style = Fill)
                    }
                    resolveSvgStrokePaint(style, rect, palette, defs)?.let { (brush, stroke) ->
                        drawCircle(brush, r, Offset(cx, cy), style = stroke)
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
                    resolveSvgPaintBrush(style.fill, rect, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                        drawOval(brush, topLeft, sz, style = Fill)
                    }
                    resolveSvgStrokePaint(style, rect, palette, defs)?.let { (brush, stroke) ->
                        drawOval(brush, topLeft, sz, style = stroke)
                    }
                }
            }
            "line" -> {
                val x1 = parseFloat(attrs["x1"], 0f)
                val y1 = parseFloat(attrs["y1"], 0f)
                val x2 = parseFloat(attrs["x2"], 0f)
                val y2 = parseFloat(attrs["y2"], 0f)
                val lineBounds = Rect(
                    left = minOf(x1, x2),
                    top = minOf(y1, y2),
                    right = maxOf(x1, x2),
                    bottom = maxOf(y1, y2),
                )
                resolveSvgStrokePaint(style, lineBounds, palette, defs)?.let { (brush, stroke) ->
                    drawLine(
                        brush = brush,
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
                        resolveSvgPaintBrush(style.fill, bounds, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                            drawPath(path, brush, style = Fill)
                        }
                    }
                    resolveSvgStrokePaint(style, bounds, palette, defs)?.let { (brush, stroke) ->
                        drawPath(path, brush, style = stroke)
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
                            resolveSvgPaintBrush(style.fill, bounds, style.opacity * style.fillOpacity, palette, defs)?.let { brush ->
                                drawPath(path, brush, style = Fill)
                            }
                        }
                        resolveSvgStrokePaint(style, bounds, palette, defs)?.let { (brush, stroke) ->
                            drawPath(path, brush, style = stroke)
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
    val ops = parseSvgTransformOps(transformRaw)
    if (ops.isEmpty()) {
        drawBody()
        return
    }
    withTransform({
        for (op in ops) {
            val affine = op.toAffine() ?: continue
            when (op.kind) {
                "translate" -> translate(affine.e, affine.f)
                "rotate" -> {
                    val deg = op.args.getOrNull(0) ?: 0f
                    val cx = op.args.getOrNull(1) ?: 0f
                    val cy = op.args.getOrNull(2) ?: 0f
                    rotate(deg, Offset(cx, cy))
                }
                "scale" -> scale(affine.a, affine.d, Offset.Zero)
            }
        }
    }) {
        drawBody()
    }
}

internal fun collectSvgText(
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
            is RikkaNode.Scoped -> if (RikkaUiVisibility.isScopedVisible(n, surface)) {
                sb.append(collectSvgText(n.children, surface, n.scope))
            }
            is RikkaNode.ElementNode -> if (RikkaUiVisibility.isElementVisible(n, surface, curScope)) {
                sb.append(collectSvgText(n.children, surface, curScope))
            }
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

internal fun resolveSvgPaintBrush(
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
    val urlMatch = SVG_PAINT_URL_REGEX.matchEntire(trimmed)
    if (urlMatch != null) {
        val grad = defs[urlMatch.groupValues[1].trim()] ?: return null
        val finalAlpha = alpha.coerceIn(0f, 1f)
        val stops = grad.stops.map { (off, col) ->
            off to col.copy(alpha = (col.alpha * finalAlpha).coerceIn(0f, 1f))
        }.toTypedArray()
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
    return SolidColor(finalColor)
}

internal fun resolveSvgStrokePaint(
    style: SvgStyleState,
    bounds: Rect,
    palette: SvgPalette,
    defs: Map<String, SvgGradDef>,
): Pair<Brush, Stroke>? {
    val raw = style.stroke?.trim() ?: return null
    if (raw.isEmpty() || raw.equals("none", ignoreCase = true) || raw.equals("transparent", ignoreCase = true)) return null
    val brush = resolveSvgPaintBrush(raw, bounds, style.opacity * style.strokeOpacity, palette, defs) ?: return null
    val effect = style.dashArray?.let { PathEffect.dashPathEffect(it, 0f) }
    val stroke = Stroke(
        width = style.strokeWidth.coerceIn(0.25f, 32f),
        cap = style.strokeLinecap,
        join = style.strokeLinejoin,
        pathEffect = effect,
    )
    return brush to stroke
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

private val SVG_PATH_TOKEN_REGEX = Regex(
    """[MmZzLlHhVvCcSsQqTtAa]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""",
)

private fun parseSvgPathBoundsFallback(d: String): Rect? {
    val tokens = SVG_PATH_TOKEN_REGEX.findAll(d).map { it.value }.toList()
    if (tokens.isEmpty()) return null
    var index = 0
    var cmd = ' '
    var cx = 0f
    var cy = 0f
    var startX = 0f
    var startY = 0f
    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY
    var hasPoint = false
    fun include(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        hasPoint = true
        if (x < minX) minX = x
        if (y < minY) minY = y
        if (x > maxX) maxX = x
        if (y > maxY) maxY = y
    }
    fun nextNumber(): Float? {
        if (index >= tokens.size) return null
        val token = tokens[index]
        if (token.length == 1 && token[0].isLetter()) return null
        val value = token.toFloatOrNull() ?: return null
        index++
        return value
    }
    while (index < tokens.size) {
        val token = tokens[index]
        if (token.length == 1 && token[0].isLetter()) {
            cmd = token[0]
            index++
            if (cmd == 'Z' || cmd == 'z') {
                cx = startX
                cy = startY
                include(cx, cy)
                continue
            }
        }
        val before = index
        val relative = cmd.isLowerCase()
        when (cmd.uppercaseChar()) {
            'M' -> {
                val x = nextNumber() ?: break
                val y = nextNumber() ?: break
                val px = if (relative) cx + x else x
                val py = if (relative) cy + y else y
                include(px, py)
                cx = px
                cy = py
                startX = px
                startY = py
                cmd = if (relative) 'l' else 'L'
            }
            'L' -> {
                val x = nextNumber() ?: break
                val y = nextNumber() ?: break
                val px = if (relative) cx + x else x
                val py = if (relative) cy + y else y
                include(px, py)
                cx = px
                cy = py
            }
            'H' -> {
                val x = nextNumber() ?: break
                val px = if (relative) cx + x else x
                include(px, cy)
                cx = px
            }
            'V' -> {
                val y = nextNumber() ?: break
                val py = if (relative) cy + y else y
                include(cx, py)
                cy = py
            }
            'C' -> {
                val x1 = nextNumber() ?: break
                val y1 = nextNumber() ?: break
                val x2 = nextNumber() ?: break
                val y2 = nextNumber() ?: break
                val x = nextNumber() ?: break
                val y = nextNumber() ?: break
                val c1x = if (relative) cx + x1 else x1
                val c1y = if (relative) cy + y1 else y1
                val c2x = if (relative) cx + x2 else x2
                val c2y = if (relative) cy + y2 else y2
                val px = if (relative) cx + x else x
                val py = if (relative) cy + y else y
                include(c1x, c1y)
                include(c2x, c2y)
                include(px, py)
                cx = px
                cy = py
            }
            'S', 'Q' -> {
                val x1 = nextNumber() ?: break
                val y1 = nextNumber() ?: break
                val x = nextNumber() ?: break
                val y = nextNumber() ?: break
                val c1x = if (relative) cx + x1 else x1
                val c1y = if (relative) cy + y1 else y1
                val px = if (relative) cx + x else x
                val py = if (relative) cy + y else y
                include(c1x, c1y)
                include(px, py)
                cx = px
                cy = py
            }
            'T' -> {
                val x = nextNumber() ?: break
                val y = nextNumber() ?: break
                val px = if (relative) cx + x else x
                val py = if (relative) cy + y else y
                include(px, py)
                cx = px
                cy = py
            }
            'A' -> {
                val rx = nextNumber() ?: break
                val ry = nextNumber() ?: break
                if (nextNumber() == null) break
                if (nextNumber() == null) break
                if (nextNumber() == null) break
                val x = nextNumber() ?: break
                val y = nextNumber() ?: break
                val px = if (relative) cx + x else x
                val py = if (relative) cy + y else y
                val radius = maxOf(abs(rx), abs(ry))
                include(minOf(cx, px) - radius, minOf(cy, py) - radius)
                include(maxOf(cx, px) + radius, maxOf(cy, py) + radius)
                cx = px
                cy = py
            }
            else -> break
        }
        if (index == before) break
    }
    if (!hasPoint) return null
    return Rect(minX, minY, maxX, maxY)
}
