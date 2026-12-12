package me.rerere.rikkahub.ui.components.message

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.util.LruCache
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import org.json.JSONObject
import java.io.ByteArrayInputStream

private const val PAGE = "https://rikka-ui.invalid/index.html"
private const val RESOURCE = "/static/intelligent-ui/index.html"

/**
 * Lightweight zero-recomposition scroll state provider supplied by [me.rerere.rikkahub.ui.pages.chat.ChatList].
 * Allows mounted `rikka-ui` widgets to pause idle `requestAnimationFrame` loops while the chat list scrolls.
 */
internal val LocalChatListIsScrolling = staticCompositionLocalOf<() -> Boolean> { { false } }

internal enum class TouchZoneAxis { X, Y, BOTH }

internal data class TouchZone(
    val leftDp: Float,
    val topDp: Float,
    val rightDp: Float,
    val bottomDp: Float,
    val axis: TouchZoneAxis,
)

internal fun parseTouchZones(rawJson: String): List<TouchZone> {
    if (rawJson.isBlank()) return emptyList()
    return runCatching {
        val arr = Json.parseToJsonElement(rawJson).jsonArray
        buildList(arr.size) {
            for (elem in arr) {
                val obj = runCatching { elem.jsonObject }.getOrNull() ?: continue
                fun coord(key: String) = (obj[key] as? JsonPrimitive)?.doubleOrNull?.toFloat()
                val l = coord("l") ?: continue
                val t = coord("t") ?: continue
                val r = coord("r") ?: continue
                val b = coord("b") ?: continue
                if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite() || r <= l || b <= t) continue
                val axis = when ((obj["a"] as? JsonPrimitive)?.contentOrNull?.lowercase()) {
                    "x" -> TouchZoneAxis.X
                    "y" -> TouchZoneAxis.Y
                    "both" -> TouchZoneAxis.BOTH
                    else -> continue
                }
                add(TouchZone(leftDp = l, topDp = t, rightDp = r, bottomDp = b, axis = axis))
            }
        }
    }.getOrDefault(emptyList())
}

/**
 * Synchronously resolves whether a touch point `(xDp, yDp)` lands inside a scrollable or
 * interactive-drag zone inside the widget. When nested zones overlap, prefers the most
 * exclusive axis (`BOTH` > `Y` > `X`).
 */
internal fun hitTestTouchZones(
    xDp: Float,
    yDp: Float,
    zones: List<TouchZone>,
): TouchZoneAxis? {
    var best: TouchZoneAxis? = null
    for (zone in zones) {
        if (xDp >= zone.leftDp && xDp <= zone.rightDp && yDp >= zone.topDp && yDp <= zone.bottomDp) {
            best = when {
                best == TouchZoneAxis.BOTH || zone.axis == TouchZoneAxis.BOTH -> TouchZoneAxis.BOTH
                best == TouchZoneAxis.Y || zone.axis == TouchZoneAxis.Y -> TouchZoneAxis.Y
                else -> TouchZoneAxis.X
            }
            if (best == TouchZoneAxis.BOTH) return best
        }
    }
    return best
}

private object WidgetHeightCache {
    private val heights = object : LruCache<Int, Int>(64) {}

    @Synchronized
    fun get(key: Int): Int? = heights.get(key)

    @Synchronized
    fun put(key: Int, heightDp: Int) {
        heights.put(key, heightDp)
    }
}

internal enum class InlineGestureMode {
    HOST_SCROLL,
    WIDGET_EXCLUSIVE,
    WIDGET_HORIZONTAL_PENDING,
}

internal fun InlineGestureMode.afterMove(dx: Float, dy: Float, slop: Int): InlineGestureMode = when {
    this != InlineGestureMode.WIDGET_HORIZONTAL_PENDING || maxOf(dx, dy) <= slop -> this
    dx > dy -> InlineGestureMode.WIDGET_EXCLUSIVE
    else -> InlineGestureMode.HOST_SCROLL
}

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
private class InlineUiView(context: Context) : WebView(context) {
    private var downX = 0f
    private var downY = 0f
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = context.resources.displayMetrics.density
    private var gestureMode = InlineGestureMode.HOST_SCROLL
    private var webViewCancelled = false
    private var lastActiveState: Boolean? = null

    var touchZones: List<TouchZone> = emptyList()
    private var listScrolling: Boolean? = null

    fun setListScrolling(scrolling: Boolean) {
        listScrolling = scrolling
        syncActivity(windowVisibility)
    }

    private fun syncActivity(visibility: Int) {
        val scrolling = listScrolling ?: return
        val active = visibility == View.VISIBLE && !scrolling
        if (lastActiveState == active) return
        lastActiveState = active
        evaluateJavascript("window.rikkaSetActive && window.rikkaSetActive($active)", null)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncActivity(visibility)
    }

    private fun dispatchCancelToWebView(source: MotionEvent) {
        if (webViewCancelled) return
        webViewCancelled = true
        val cancel = MotionEvent.obtain(source)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.onTouchEvent(cancel)
        cancel.recycle()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                webViewCancelled = false
                val hitAxis = hitTestTouchZones(event.x / density, event.y / density, touchZones)
                gestureMode = when (hitAxis) {
                    TouchZoneAxis.Y, TouchZoneAxis.BOTH -> InlineGestureMode.WIDGET_EXCLUSIVE
                    TouchZoneAxis.X -> InlineGestureMode.WIDGET_HORIZONTAL_PENDING
                    null -> InlineGestureMode.HOST_SCROLL
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = kotlin.math.abs(event.x - downX)
                val dy = kotlin.math.abs(event.y - downY)
                gestureMode = gestureMode.afterMove(dx, dy, slop)
                if (gestureMode == InlineGestureMode.HOST_SCROLL && dy > slop && dy >= dx) {
                    dispatchCancelToWebView(event)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return false
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                gestureMode = InlineGestureMode.HOST_SCROLL
            }
        }
        if (webViewCancelled) return false
        // Consuming pending moves in AndroidView cancels Compose's vertical drag detector.
        val exclusive = gestureMode == InlineGestureMode.WIDGET_EXCLUSIVE
        parent?.requestDisallowInterceptTouchEvent(exclusive)
        val handled = super.onTouchEvent(event)
        // Chromium may have changed interception while handling this event.
        parent?.requestDisallowInterceptTouchEvent(exclusive)
        return handled
    }
}

@Keep
private class HeightBridge(
    private val onStatus: (String, Int) -> Unit,
    private val onZones: (String) -> Unit,
) {
    @JavascriptInterface
    fun status(type: String, value: Int) = onStatus(type, value)

    @JavascriptInterface
    fun zones(json: String) = onZones(json)
}

/**
 * Sandboxed offline interactive widget surface (`rikka-ui` & HTML interactive card preview).
 * Has no network access, file access, browser profile, or privileged JS bridges.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun RikkaWidgetCard(
    html: String,
    complete: Boolean,
    modifier: Modifier = Modifier,
    showFullscreenButton: Boolean = true,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val lang = LocalConfiguration.current.locales[0].toLanguageTag()
    val zh = lang.startsWith("zh", ignoreCase = true)
    val context = LocalContext.current
    val navController = LocalNavController.current
    val fontScale = LocalSettings.current.displaySetting.fontSizeRatio.coerceIn(0.5f, 2f)
    val isScrollingProvider = LocalChatListIsScrolling.current
    val sequence = remember { java.util.concurrent.atomic.AtomicInteger() }
    val revision = remember(html, complete, dark, lang, fontScale) { sequence.incrementAndGet() }
    val payload = remember(revision) {
        JSONObject()
            .put("source", html.take(65536))
            .put("done", complete)
            .put("dark", dark)
            .put("lang", lang)
            .put("host", "android")
            .put("fontScale", fontScale.toDouble())
            .put("revision", revision)
            .toString()
    }

    val cacheKey by rememberUpdatedState(31 * html.hashCode() + fontScale.hashCode())
    var ready by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var acknowledged by remember { mutableIntStateOf(0) }
    var partial by remember { mutableStateOf(false) }
    var showSource by remember { mutableStateOf(false) }
    // The bridge outlives individual streaming revisions, including updates with unchanged height.
    var height by remember {
        mutableIntStateOf(WidgetHeightCache.get(cacheKey) ?: 64)
    }
    var webViewRef by remember { mutableStateOf<InlineUiView?>(null) }
    val density = LocalDensity.current.density

    LaunchedEffect(webViewRef, ready, isScrollingProvider) {
        val view = webViewRef ?: return@LaunchedEffect
        if (!ready) return@LaunchedEffect
        snapshotFlow { isScrollingProvider() }.collect { view.setListScrolling(it) }
    }

    LaunchedEffect(ready, failed) {
        if (!ready && !failed) {
            delay(10000)
            failed = true
        }
    }
    LaunchedEffect(ready, revision, acknowledged, complete, failed) {
        if (ready && complete && acknowledged != revision && !failed) {
            delay(10000)
            partial = true
        }
    }

    if (failed || showSource) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(
                    if (dark) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.055f)
                    else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
                )
                .border(
                    1.dp,
                    if (dark) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.13f)
                    else MaterialTheme.colorScheme.outlineVariant,
                    RoundedCornerShape(14.dp),
                )
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (zh) "交互卡片源码" else "Widget Source",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!failed) {
                    GlassActionChip(
                        label = if (zh) "返回卡片" else "Back to card",
                        dark = dark,
                        onClick = { showSource = false },
                    )
                }
            }
            Text(
                text = html.take(4096),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        return
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val cardShape = RoundedCornerShape(16.dp)
        val cornerRadiusPx = 16f * density

        Box(
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (!ready) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(height.dp)
                        .clip(cardShape)
                        .background(
                            if (dark) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.065f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f)
                        )
                        .border(
                            1.dp,
                            if (dark) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.13f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                            cardShape,
                        )
                )
            }
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(height.dp),
                factory = { ctx ->
                    var created: InlineUiView? = null
                    try {
                        InlineUiView(ctx).also {
                            created = it
                            webViewRef = it
                        }.apply {
                            setBackgroundColor(Color.TRANSPARENT)
                            setLayerType(View.LAYER_TYPE_NONE, null)
                            outlineProvider = object : ViewOutlineProvider() {
                                override fun getOutline(view: View, outline: Outline) {
                                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                                }
                            }
                            clipToOutline = true
                            visibility = View.INVISIBLE
                            isVerticalScrollBarEnabled = false
                            isHorizontalScrollBarEnabled = false
                            overScrollMode = View.OVER_SCROLL_NEVER
                            settings.javaScriptEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.blockNetworkLoads = true
                            addJavascriptInterface(
                                HeightBridge(
                                    onStatus = { type, value ->
                                        post {
                                            when (type) {
                                                "height" -> {
                                                    val maxDp = (22000f / density).toInt().coerceAtLeast(1600)
                                                    val clamped = value.coerceIn(36, maxDp)
                                                    height = clamped
                                                    WidgetHeightCache.put(cacheKey, clamped)
                                                }
                                                "final" -> acknowledged = value
                                                "partial" -> partial = true
                                                "failed" -> failed = true
                                            }
                                        }
                                    },
                                    onZones = { json ->
                                        val parsed = parseTouchZones(json)
                                        post { touchZones = parsed }
                                    },
                                ),
                                "RikkaSize",
                            )
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ) = true

                                override fun onRenderProcessGone(
                                    view: WebView,
                                    detail: RenderProcessGoneDetail,
                                ): Boolean {
                                    failed = true
                                    return true
                                }

                                override fun shouldInterceptRequest(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): WebResourceResponse {
                                    if (request.url.toString() == PAGE && request.isForMainFrame) {
                                        val page = HeightBridge::class.java.getResourceAsStream(RESOURCE)
                                        if (page != null) {
                                            return WebResourceResponse("text/html", "UTF-8", page)
                                        }
                                    }
                                    return WebResourceResponse(
                                        "text/plain",
                                        "UTF-8",
                                        404,
                                        "Not found",
                                        emptyMap(),
                                        ByteArrayInputStream(byteArrayOf()),
                                    )
                                }

                                override fun onPageFinished(view: WebView, url: String) {
                                    view.evaluateJavascript("typeof window.rikkaUpdate === 'function'") { available ->
                                        if (available == "true") ready = true else failed = true
                                    }
                                }
                            }
                            loadUrl(PAGE)
                        }
                    } catch (_: Exception) {
                        created?.destroy()
                        webViewRef = null
                        failed = true
                        View(ctx)
                    }
                },
                update = { view ->
                    if (view is InlineUiView) {
                        val desiredVisibility = if (ready) View.VISIBLE else View.INVISIBLE
                        if (view.visibility != desiredVisibility) {
                            view.visibility = desiredVisibility
                        }
                        if (ready && view.tag != payload) {
                            view.tag = payload
                            view.evaluateJavascript("window.rikkaUpdate($payload)") {
                                if (it != "true") failed = true
                            }
                        }
                    }
                },
                onRelease = { view ->
                    if (webViewRef === view) webViewRef = null
                    (view as? WebView)?.destroy()
                },
            )
        }

        if (complete && (showFullscreenButton || partial)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (partial) {
                    GlassActionChip(
                        label = if (zh) "查看源码" else "Source",
                        dark = dark,
                        onClick = { showSource = true },
                    )
                }
                if (showFullscreenButton) {
                    GlassActionChip(
                        label = if (zh) "全屏交互" else "Fullscreen",
                        dark = dark,
                        onClick = {
                            val standalone = buildStandaloneFullscreenHtml(html, dark, lang, fontScale)
                            val contentId = WebViewContentCache.store(context.cacheDir, standalone)
                            navController.navigate(Screen.WebView(contentId = contentId))
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassActionChip(
    label: String,
    dark: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (dark) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.07f)
    else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f)
    val border = if (dark) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.14f)
    else MaterialTheme.colorScheme.outlineVariant
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun buildStandaloneFullscreenHtml(html: String, dark: Boolean, lang: String, fontScale: Float): String {
    val shell = HeightBridge::class.java.getResourceAsStream(RESOURCE)
        ?.bufferedReader()
        ?.use { it.readText() }
        ?: return html
    val payload = JSONObject()
        .put("source", html.take(65536))
        .put("done", true)
        .put("dark", dark)
        .put("lang", lang)
        .put("host", "android")
        .put("fontScale", fontScale.toDouble())
        .put("revision", 1)
        .toString()
        .replace("</", "<\\/")
    val bgStyle = if (dark) {
        "html,body{min-height:100vh;padding:12px;overflow:auto!important;background:radial-gradient(circle at 20% 10%,#17324f,#09101d 70%)!important;}"
    } else {
        "html,body{min-height:100vh;padding:12px;overflow:auto!important;background:#f4f7fb!important;}"
    }
    val boot = "<style>$bgStyle</style><script>window.rikkaUpdate($payload);</script></body>"
    return shell.replace("</body>", boot)
}
