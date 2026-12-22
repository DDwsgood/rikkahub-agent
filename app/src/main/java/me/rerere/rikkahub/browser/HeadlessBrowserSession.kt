package me.rerere.rikkahub.browser

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private const val TAG = "HeadlessBrowserSession"
private const val ANONYMOUS_WEBVIEW_PROFILE = "rikka_anon_readonly"
private const val MAX_TABS = 12
private const val MAX_CONSOLE_ENTRIES = 100
private const val MAX_NETWORK_ENTRIES = 100

internal enum class BrowserIsolationStrategy {
    /** Interactive authenticated browsing on the Default WebView profile. */
    DEFAULT_AUTHENTICATED,

    /** Anonymous read-only browsing on a dedicated AndroidX WebKit multi-profile jar (zero Default cookie access). */
    ISOLATED_MULTI_PROFILE,

    /** Fallback when WebView lacks MULTI_PROFILE: intercept HTTP(S) via cookieless OkHttp without touching global CookieManager. */
    COOKIELESS_INTERCEPT_FALLBACK,
}

internal fun determineBrowserIsolationStrategy(
    allowCookies: Boolean,
    multiProfileSupported: Boolean,
): BrowserIsolationStrategy = when {
    allowCookies -> BrowserIsolationStrategy.DEFAULT_AUTHENTICATED
    multiProfileSupported -> BrowserIsolationStrategy.ISOLATED_MULTI_PROFILE
    else -> BrowserIsolationStrategy.COOKIELESS_INTERCEPT_FALLBACK
}

private val cookielessFallbackClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
}

data class BrowserTabInfo(
    val id: String,
    val index: Int,
    val url: String,
    val title: String,
    val isActive: Boolean,
    val userAgent: String?,
)

data class BrowserConsoleEntry(
    val level: String,
    val message: String,
    val source: String,
    val line: Int,
    val timestampMs: Long,
)

data class BrowserNetworkEntry(
    val url: String,
    val method: String,
    val status: Int,
    val durationMs: Long,
    val resourceType: String,
    val timestampMs: Long,
)

data class BrowserScreenshotResult(
    val file: File,
    val width: Int,
    val height: Int,
    val url: String,
    val title: String,
)

object BrowserUserAgentPresets {
    const val DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
    const val MOBILE =
        "Mozilla/5.0 (Linux; Android 15; Pixel 9 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Mobile Safari/537.36"
    const val IPHONE =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 18_4 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.4 Mobile/15E148 Safari/604.1"

    fun resolve(presetOrCustom: String?, defaultUa: String): String {
        val trimmed = presetOrCustom?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.equals("default", ignoreCase = true)) return defaultUa
        return when (trimmed.lowercase()) {
            "desktop", "pc", "chrome" -> DESKTOP
            "mobile", "android" -> MOBILE
            "iphone", "ios", "safari" -> IPHONE
            else -> trimmed
        }
    }

    fun isDesktopUa(ua: String?): Boolean {
        val u = ua.orEmpty()
        return u.contains("Windows NT", ignoreCase = true) ||
            u.contains("Macintosh", ignoreCase = true) ||
            (u.contains("X11; Linux", ignoreCase = true) && !u.contains("Android", ignoreCase = true))
    }
}

/**
 * Live multi-tab Chromium WebView session owned per conversation.
 *
 * Each tab keeps its own offscreen [LinearLayout] host when running in the background so AI
 * browser tools can inspect, click, type, and screenshot without interrupting the user.
 * When the user opens the in-chat browser viewer, the active tab's EXACT SAME [WebView]
 * instance is re-parented directly into the visible container (zero reload, zero lost form
 * or login state) and re-parented back offscreen when the viewer closes.
 */
class HeadlessBrowserSession(private val context: Context) {

    private class BrowserTab(
        val id: String,
        val webView: WebView,
        val contextWrapper: MutableContextWrapper,
        val offscreenHost: LinearLayout,
        val defaultUserAgent: String,
        @Volatile var customUserAgent: String? = null,
        @Volatile var currentUrl: String = "about:blank",
        @Volatile var currentTitle: String = "",
        @Volatile var loadProgress: Int = 100,
        @Volatile var isAttachedToViewer: Boolean = false,
        val consoleLogs: ArrayDeque<BrowserConsoleEntry> = ArrayDeque(),
    )

    private val tabs = mutableListOf<BrowserTab>()
    private val tabsLock = Any()
    @Volatile
    private var activeTabId: String? = null
    @Volatile
    private var ownerConvId: String? = null
    private var tabSeq = 0

    @Volatile
    private var acceptCookiesForSession: Boolean = false

    @Volatile
    private var currentIsolationStrategy: BrowserIsolationStrategy =
        BrowserIsolationStrategy.DEFAULT_AUTHENTICATED

    /** True when starting with [allowCookies] would tear down existing tabs due to isolation change. */
    fun willResetTabsForCookies(allowCookies: Boolean): Boolean =
        acceptCookiesForSession != allowCookies

    /**
     * Ensure at least one tab exists and return the active tab's WebView. Must be called on Main.
     *
     * P0-05: NEVER mutates process-global `CookieManager.getInstance().setAcceptCookie(false)`,
     * which would break concurrent logged-in interactive sessions / BrowserActivity. Instead,
     * anonymous (`allowCookies == false`) sessions run in a dedicated AndroidX WebKit
     * [ANONYMOUS_WEBVIEW_PROFILE] (separate cookie jar & WebStorage) with a cookieless OkHttp
     * intercept fallback on older WebViews. Switching isolation modes tears down existing tabs
     * so an authenticated page is never reused for an anonymous task.
     */
    fun start(
        callerConvId: String,
        initialUrl: String? = null,
        userAgent: String? = null,
        allowCookies: Boolean = false,
    ): WebView {
        ownerConvId = callerConvId
        val modeChanged = acceptCookiesForSession != allowCookies
        acceptCookiesForSession = allowCookies
        if (modeChanged) {
            val staleTabs = synchronized(tabsLock) {
                val copy = tabs.toList()
                tabs.clear()
                activeTabId = null
                copy
            }
            staleTabs.forEach { destroyTabOnMain(it) }
        }
        synchronized(tabsLock) {
            activeTabLocked()?.let { return it.webView }
        }
        val created = createTabOnMain(initialUrl = initialUrl, userAgent = userAgent, select = true)
        publishState()
        return created.webView
    }

    /** Create a new tab (up to [MAX_TABS]). Must be called on Main. */
    fun newTab(
        url: String? = null,
        select: Boolean = true,
        userAgent: String? = null,
    ): BrowserTabInfo? {
        synchronized(tabsLock) {
            if (tabs.size >= MAX_TABS) return null
        }
        val tab = createTabOnMain(initialUrl = url, userAgent = userAgent, select = select)
        publishState()
        return snapshotInfo(tab)
    }

    /** Return immutable metadata for every open tab. Safe from any thread. */
    fun listTabs(): List<BrowserTabInfo> = synchronized(tabsLock) {
        val activeId = activeTabId
        tabs.mapIndexed { idx, tab ->
            BrowserTabInfo(
                id = tab.id,
                index = idx,
                url = tab.currentUrl,
                title = tab.currentTitle,
                isActive = tab.id == activeId,
                userAgent = tab.customUserAgent ?: tab.defaultUserAgent,
            )
        }
    }

    /** Select an existing tab by id (e.g. "tab-1") or 0-based index string. Must run on Main. */
    fun selectTab(tabIdOrIndex: String): BrowserTabInfo? {
        val target = synchronized(tabsLock) {
            val found = findTabLocked(tabIdOrIndex) ?: return null
            activeTabId = found.id
            found
        }
        ownerConvId?.let { BrowserController.switchActiveHeadlessWebView(it, target.webView) }
        publishState()
        return snapshotInfo(target)
    }

    /** Close a tab by id or index. Must run on Main. Returns remaining active tab info (if any). */
    fun closeTab(tabIdOrIndex: String): Pair<Boolean, BrowserTabInfo?> {
        val (removed, nextActive) = synchronized(tabsLock) {
            val idx = findTabIndexLocked(tabIdOrIndex)
            if (idx < 0) return false to activeTabLocked()?.let { snapshotInfo(it) }
            val removedTab = tabs.removeAt(idx)
            val next = if (activeTabId == removedTab.id) {
                val fallback = tabs.getOrNull(idx.coerceAtMost(tabs.lastIndex))
                activeTabId = fallback?.id
                fallback
            } else {
                activeTabLocked()
            }
            removedTab to next
        }
        destroyTabOnMain(removed)
        if (nextActive != null) {
            ownerConvId?.let { BrowserController.switchActiveHeadlessWebView(it, nextActive.webView) }
        } else {
            ownerConvId?.let { convId ->
                BrowserController.clearModeIfHeadless(convId)
                // Closing the last tab (tool or in-chat viewer) releases the pooled session so
                // the WebView is destroyed promptly instead of lingering until idle expiry.
                HeadlessBrowserSessionPool.release(convId)
            }
        }
        publishState()
        return true to nextActive?.let { snapshotInfo(it) }
    }

    /** Set custom User-Agent (or preset: desktop/mobile/iphone/default) on active tab or all tabs. Must run on Main. */
    fun setUserAgent(
        uaOrPreset: String?,
        applyToAllTabs: Boolean = false,
        reload: Boolean = false,
    ): String? {
        val targets = synchronized(tabsLock) {
            if (applyToAllTabs) tabs.toList() else listOfNotNull(activeTabLocked())
        }
        if (targets.isEmpty()) return null
        var appliedUa: String? = null
        targets.forEach { tab ->
            val resolved = BrowserUserAgentPresets.resolve(uaOrPreset, tab.defaultUserAgent)
            tab.customUserAgent = if (resolved == tab.defaultUserAgent) null else resolved
            tab.webView.settings.userAgentString = resolved
            if (reload && tab.currentUrl.isNotBlank() && tab.currentUrl != "about:blank") {
                tab.webView.reload()
            }
            if (tab.id == activeTabId || appliedUa == null) appliedUa = resolved
        }
        publishState()
        return appliedUa
    }

    fun activeTabId(): String? = activeTabId

    fun activeWebView(): WebView? = synchronized(tabsLock) { activeTabLocked()?.webView }

    fun activeLoadProgress(): Int = synchronized(tabsLock) { activeTabLocked()?.loadProgress ?: 100 }

    fun activeUserAgent(): String? = synchronized(tabsLock) {
        activeTabLocked()?.let { it.customUserAgent ?: it.defaultUserAgent }
    }

    /**
     * Read cookies for the active tab's URL from this session's own cookie jar only.
     * Anonymous sessions (`allowCookies == false`) always return an empty string; isolated
     * multi-profile sessions use the AndroidX WebKit profile CookieManager (verified
     * `Profile.getCookieManager()` requires MULTI_PROFILE and is `@AnyThread`, while
     * `ProfileStore` itself is `@UiThread`, so both are resolved on Main).
     */
    suspend fun getCookies(url: String = ""): String = withContext(Dispatchers.Main) {
        if (!acceptCookiesForSession) return@withContext ""
        val active = synchronized(tabsLock) { activeTabLocked() }
        val targetUrl = url.ifBlank { active?.currentUrl.orEmpty() }
        if (targetUrl.isBlank() || targetUrl == "about:blank") return@withContext ""
        runCatching {
            val multiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            if (currentIsolationStrategy == BrowserIsolationStrategy.ISOLATED_MULTI_PROFILE && multiProfile) {
                ProfileStore.getInstance()
                    .getOrCreateProfile(ANONYMOUS_WEBVIEW_PROFILE)
                    .cookieManager
                    .getCookie(targetUrl)
                    .orEmpty()
            } else {
                CookieManager.getInstance().getCookie(targetUrl).orEmpty()
            }
        }.getOrDefault("")
    }

    fun consoleMessages(levelFilter: String? = null, limit: Int = 50): List<BrowserConsoleEntry> =
        synchronized(tabsLock) {
            val tab = activeTabLocked() ?: return emptyList()
            val normalizedFilter = levelFilter?.lowercase()?.takeIf { it.isNotBlank() && it != "all" }
            tab.consoleLogs
                .filter { normalizedFilter == null || it.level == normalizedFilter }
                .takeLast(limit.coerceIn(1, MAX_CONSOLE_ENTRIES))
        }

    suspend fun networkRequests(limit: Int = 50): List<BrowserNetworkEntry> {
        val wv = activeWebView() ?: return emptyList()
        val capped = limit.coerceIn(1, MAX_NETWORK_ENTRIES)
        val raw = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<String?> { cont ->
                wv.evaluateJavascript(
                    """(function(){
                        try {
                          var entries = [];
                          if (Array.isArray(window.__rikkaNetLog)) {
                            entries = entries.concat(window.__rikkaNetLog);
                          }
                          if (window.performance && performance.getEntriesByType) {
                            var perf = performance.getEntriesByType('resource') || [];
                            for (var i = Math.max(0, perf.length - 40); i < perf.length; i++) {
                              var r = perf[i];
                              entries.push({
                                url: String(r.name || ''),
                                method: 'GET',
                                status: Number(r.responseStatus || 0),
                                durationMs: Math.round(r.duration || 0),
                                resourceType: String(r.initiatorType || 'resource'),
                                timestampMs: Math.round((performance.timeOrigin || Date.now()) + (r.startTime || 0))
                              });
                            }
                          }
                          return JSON.stringify(entries.slice(-$capped));
                        } catch (e) {
                          return '[]';
                        }
                    })()"""
                ) { value -> if (cont.isActive) cont.resume(value) }
            }
        } ?: return emptyList()
        return parseNetworkEntries(raw)
    }

    /**
     * Re-parent the active tab's live [WebView] into a visible foreground [container] so the
     * user can interact directly (passwords, CAPTCHAs, scrolling) without losing page state.
     * Must be called on Main.
     */
    fun attachActiveTabToContainer(container: ViewGroup): WebView? {
        val tab = synchronized(tabsLock) { activeTabLocked() } ?: return null
        val wv = tab.webView
        // Detach any OTHER tab currently hosted inside this container first.
        synchronized(tabsLock) {
            tabs.filter { it.id != tab.id && it.isAttachedToViewer }.forEach { other ->
                detachTabInternalOnMain(other)
            }
        }
        (wv.parent as? ViewGroup)?.removeView(wv)
        container.removeAllViews()
        // Swap WebView's MutableContextWrapper to the hosting Activity context so interactive
        // HTML <select> spinners and JS dialogs have a valid Window token (no BadTokenException).
        tab.contextWrapper.baseContext = unwrapActivityContext(container.context)
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        container.addView(
            wv,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        )
        wv.onResume()
        wv.requestLayout()
        tab.isAttachedToViewer = true
        ownerConvId?.let { HeadlessBrowserSessionPool.markUsed(it) }
        publishState()
        return wv
    }

    /** True while any tab is re-parented into the visible in-chat viewer. */
    fun isAnyTabAttachedToViewer(): Boolean = synchronized(tabsLock) {
        tabs.any { it.isAttachedToViewer }
    }

    /**
     * Re-parent a tab's [WebView] back to its offscreen host without destroying it.
     * Must be called on Main.
     */
    fun detachTabToOffscreen(tabId: String? = null) {
        val targets = synchronized(tabsLock) {
            if (tabId != null) {
                listOfNotNull(tabs.firstOrNull { it.id == tabId })
            } else {
                tabs.filter { it.isAttachedToViewer }
            }
        }
        targets.forEach { detachTabInternalOnMain(it) }
        if (targets.isNotEmpty()) {
            // Give a session the full idle window after the user closes the interactive viewer.
            ownerConvId?.let { HeadlessBrowserSessionPool.markUsed(it) }
        }
        publishState()
    }

    private fun detachTabInternalOnMain(tab: BrowserTab) {
        val wv = tab.webView
        (wv.parent as? ViewGroup)?.removeView(wv)
        tab.isAttachedToViewer = false
        // Restore application context immediately so we never retain an Activity reference.
        tab.contextWrapper.baseContext = context.applicationContext ?: context
        wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        tab.offscreenHost.removeAllViews()
        tab.offscreenHost.addView(
            wv,
            LinearLayout.LayoutParams(VIEWPORT_WIDTH, VIEWPORT_HEIGHT),
        )
        tab.offscreenHost.measure(
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        tab.offscreenHost.layout(0, 0, VIEWPORT_WIDTH, VIEWPORT_HEIGHT)
    }

    private fun unwrapActivityContext(ctx: Context): Context {
        var cur: Context? = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return ctx
    }

    /**
     * Capture a PNG screenshot of the active tab, compositing any visible `<canvas>` snapshots
     * so canvas/chart content is not lost under software rendering (ExTV #121).
     */
    suspend fun captureActiveScreenshot(appContext: Context): BrowserScreenshotResult? {
        val tab = synchronized(tabsLock) { activeTabLocked() } ?: return null
        val wv = tab.webView
        val canvasSnapshotsJson = withTimeoutOrNull(3_000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<String?> { cont ->
                    wv.evaluateJavascript(CANVAS_SNAPSHOT_JS) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            }
        }

        val bitmap = withContext(Dispatchers.Main) {
            val width = wv.width.takeIf { it > 0 } ?: VIEWPORT_WIDTH
            val height = wv.height.takeIf { it > 0 } ?: VIEWPORT_HEIGHT
            if (!tab.isAttachedToViewer && (wv.width <= 0 || wv.height <= 0)) {
                tab.offscreenHost.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                tab.offscreenHost.layout(0, 0, width, height)
            }
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val prevLayerType = wv.layerType
            if (prevLayerType == View.LAYER_TYPE_HARDWARE) {
                wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            }
            try {
                wv.draw(canvas)
            } finally {
                if (prevLayerType == View.LAYER_TYPE_HARDWARE) {
                    wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                }
            }
            compositeCanvasSnapshots(canvas, canvasSnapshotsJson, width, wv.resources.displayMetrics.density)
            bmp
        }

        return withContext(Dispatchers.IO) {
            try {
                val outDir = File(appContext.cacheDir, "browser_screenshots").apply { mkdirs() }
                // Keep at most the 15 most recent screenshots to bound cache usage.
                outDir.listFiles()
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(14)
                    ?.forEach { it.delete() }
                val outFile = File(outDir, "browser-${System.currentTimeMillis()}.png")
                FileOutputStream(outFile).use { fos ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 90, fos)
                }
                BrowserScreenshotResult(
                    file = outFile,
                    width = bitmap.width,
                    height = bitmap.height,
                    url = tab.currentUrl,
                    title = tab.currentTitle,
                )
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * Tear down every tab and destroy all WebViews. Idempotent.
     */
    fun stop() {
        val toDestroy = synchronized(tabsLock) {
            val snapshot = tabs.toList()
            tabs.clear()
            activeTabId = null
            snapshot
        }
        publishState()
        if (toDestroy.isEmpty()) return
        val teardown = Runnable {
            toDestroy.forEach { destroyTabOnMain(it) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            teardown.run()
        } else {
            Handler(Looper.getMainLooper()).post(teardown)
        }
    }

    private fun createTabOnMain(
        initialUrl: String?,
        userAgent: String?,
        select: Boolean,
    ): BrowserTab {
        val cookiesAllowed = acceptCookiesForSession
        val strategy = determineBrowserIsolationStrategy(
            allowCookies = cookiesAllowed,
            multiProfileSupported = runCatching {
                WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
            }.getOrDefault(false),
        )
        currentIsolationStrategy = strategy
        val tabId = "tab-${++tabSeq}"
        val appCtx = context.applicationContext ?: context
        val ctxWrapper = MutableContextWrapper(appCtx)
        val parent = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(VIEWPORT_WIDTH, VIEWPORT_HEIGHT)
        }
        val wv = WebView(ctxWrapper).apply {
            configureWebViewForRikka(this)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            when (strategy) {
                BrowserIsolationStrategy.DEFAULT_AUTHENTICATED -> {
                    runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) }
                }
                BrowserIsolationStrategy.ISOLATED_MULTI_PROFILE -> {
                    runCatching {
                        WebViewCompat.setProfile(this, ANONYMOUS_WEBVIEW_PROFILE)
                        val anonProfile = ProfileStore.getInstance().getOrCreateProfile(ANONYMOUS_WEBVIEW_PROFILE)
                        anonProfile.cookieManager.setAcceptCookie(false)
                        anonProfile.cookieManager.removeAllCookies(null)
                        anonProfile.cookieManager.setAcceptThirdPartyCookies(this, false)
                        anonProfile.webStorage.deleteAllData()
                    }.getOrElse { err ->
                        Log.w(TAG, "Failed to bind isolated anonymous WebView profile", err)
                        destroy()
                        throw IllegalStateException("Anonymous browser isolation unavailable", err)
                    }
                    settings.domStorageEnabled = false
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.saveFormData = false
                }
                BrowserIsolationStrategy.COOKIELESS_INTERCEPT_FALLBACK -> {
                    runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(this, false) }
                    settings.domStorageEnabled = false
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.saveFormData = false
                }
            }
        }
        val defaultUa = wv.settings.userAgentString.orEmpty()
        val resolvedUa = BrowserUserAgentPresets.resolve(userAgent, defaultUa)
        if (resolvedUa != defaultUa) {
            wv.settings.userAgentString = resolvedUa
        }
        val tabRef = BrowserTab(
            id = tabId,
            webView = wv,
            contextWrapper = ctxWrapper,
            offscreenHost = parent,
            defaultUserAgent = defaultUa,
            customUserAgent = if (resolvedUa == defaultUa) null else resolvedUa,
            currentUrl = initialUrl ?: "about:blank",
        )
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                if (strategy != BrowserIsolationStrategy.COOKIELESS_INTERCEPT_FALLBACK) {
                    return super.shouldInterceptRequest(view, request)
                }
                val reqUrl = request?.url?.toString() ?: return null
                if (!reqUrl.startsWith("http://", ignoreCase = true) &&
                    !reqUrl.startsWith("https://", ignoreCase = true)
                ) {
                    return null
                }
                if (!request.method.equals("GET", ignoreCase = true)) {
                    return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
                return runCatching {
                    val builder = Request.Builder().url(reqUrl).get()
                    request.requestHeaders?.forEach { (k, v) ->
                        if (!k.equals("Cookie", ignoreCase = true) &&
                            !k.equals("Authorization", ignoreCase = true)
                        ) {
                            builder.header(k, v)
                        }
                    }
                    cookielessFallbackClient.newCall(builder.build()).execute().use { resp ->
                        val maxResourceBytes = 8L * 1024 * 1024
                        val bodyBytes = resp.peekBody(maxResourceBytes + 1).bytes()
                        require(bodyBytes.size <= maxResourceBytes) { "Anonymous browser resource too large" }
                        val contentType = resp.body?.contentType()
                        val mime = contentType?.let { "${it.type}/${it.subtype}" } ?: "text/html"
                        val charset = contentType?.charset(Charsets.UTF_8)?.name() ?: "utf-8"
                        val safeHeaders = resp.headers.toMultimap()
                            .filterKeys { !it.equals("Set-Cookie", ignoreCase = true) }
                            .mapValues { (_, values) -> values.joinToString(", ") }
                        WebResourceResponse(
                            mime,
                            charset,
                            resp.code,
                            resp.message.ifBlank { "OK" },
                            safeHeaders,
                            ByteArrayInputStream(bodyBytes),
                        )
                    }
                }.getOrElse {
                    // null delegates to the default WebView network stack, including its cookies.
                    WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean = shouldBlockBrowserNavigation(request?.url?.scheme, view?.url)

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url != null) tabRef.currentUrl = url
                view.evaluateJavascript(PAGE_BOOTSTRAP_JS, null)
                publishState()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null) tabRef.currentUrl = url
                tabRef.currentTitle = view?.title.orEmpty()
                tabRef.loadProgress = 100
                publishState()
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                tabRef.loadProgress = newProgress
                publishState()
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (title != null) {
                    tabRef.currentTitle = title
                    publishState()
                }
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    val entry = BrowserConsoleEntry(
                        level = consoleMessage.messageLevel().name.lowercase(),
                        message = consoleMessage.message().orEmpty().take(1000),
                        source = consoleMessage.sourceId().orEmpty(),
                        line = consoleMessage.lineNumber(),
                        timestampMs = System.currentTimeMillis(),
                    )
                    synchronized(tabsLock) {
                        if (tabRef.consoleLogs.size >= MAX_CONSOLE_ENTRIES) {
                            tabRef.consoleLogs.removeFirst()
                        }
                        tabRef.consoleLogs.addLast(entry)
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
        parent.addView(wv, LinearLayout.LayoutParams(VIEWPORT_WIDTH, VIEWPORT_HEIGHT))
        parent.measure(
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_WIDTH, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(VIEWPORT_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        parent.layout(0, 0, VIEWPORT_WIDTH, VIEWPORT_HEIGHT)

        synchronized(tabsLock) {
            tabs.add(tabRef)
            if (select || activeTabId == null) {
                activeTabId = tabRef.id
            }
        }
        if (select) {
            ownerConvId?.let { BrowserController.switchActiveHeadlessWebView(it, wv) }
        }
        if (!initialUrl.isNullOrBlank()) {
            wv.loadUrl(initialUrl)
        }
        return tabRef
    }

    private fun destroyTabOnMain(tab: BrowserTab) {
        runCatching {
            val wv = tab.webView
            tab.contextWrapper.baseContext = context.applicationContext ?: context
            wv.stopLoading()
            wv.loadUrl("about:blank")
            (wv.parent as? ViewGroup)?.removeView(wv)
            tab.offscreenHost.removeAllViews()
            wv.destroy()
        }.onFailure {
            Log.w(TAG, "destroyTabOnMain: WebView teardown threw", it)
        }
    }

    private fun activeTabLocked(): BrowserTab? =
        tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()

    private fun findTabIndexLocked(tabIdOrIndex: String): Int {
        val byId = tabs.indexOfFirst { it.id == tabIdOrIndex }
        if (byId >= 0) return byId
        val idx = tabIdOrIndex.toIntOrNull() ?: return -1
        return if (idx in tabs.indices) idx else -1
    }

    private fun findTabLocked(tabIdOrIndex: String): BrowserTab? {
        val idx = findTabIndexLocked(tabIdOrIndex)
        return if (idx >= 0) tabs[idx] else null
    }

    private fun snapshotInfo(tab: BrowserTab): BrowserTabInfo = synchronized(tabsLock) {
        val idx = tabs.indexOfFirst { it.id == tab.id }.coerceAtLeast(0)
        BrowserTabInfo(
            id = tab.id,
            index = idx,
            url = tab.currentUrl,
            title = tab.currentTitle,
            isActive = tab.id == activeTabId,
            userAgent = tab.customUserAgent ?: tab.defaultUserAgent,
        )
    }

    private fun publishState() {
        val convId = ownerConvId ?: return
        val tabInfos = listTabs()
        if (tabInfos.isEmpty()) {
            BrowserController.clearSessionState(convId)
            return
        }
        val active = tabInfos.firstOrNull { it.isActive } ?: tabInfos.firstOrNull()
        BrowserController.publishSessionState(
            BrowserSessionUiState(
                conversationId = convId,
                tabs = tabInfos,
                activeTabId = active?.id,
                currentUrl = active?.url.orEmpty(),
                currentTitle = active?.title.orEmpty(),
                loadProgress = activeLoadProgress(),
                isDesktopUa = BrowserUserAgentPresets.isDesktopUa(active?.userAgent),
            )
        )
    }

    private fun parseNetworkEntries(rawEvaluated: String): List<BrowserNetworkEntry> {
        return runCatching {
            val unquoted = Json.decodeFromString<String>(rawEvaluated)
            val arr = Json.parseToJsonElement(unquoted).jsonArray
            arr.mapNotNull { elem ->
                val obj = elem.jsonObject
                val url = obj["url"]?.jsonPrimitive?.content ?: return@mapNotNull null
                BrowserNetworkEntry(
                    url = url.take(500),
                    method = obj["method"]?.jsonPrimitive?.content ?: "GET",
                    status = obj["status"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                    durationMs = obj["durationMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                    resourceType = obj["resourceType"]?.jsonPrimitive?.content ?: "fetch",
                    timestampMs = obj["timestampMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun compositeCanvasSnapshots(
        canvas: Canvas,
        rawEvaluated: String?,
        bitmapWidth: Int,
        fallbackDensity: Float,
    ) {
        if (rawEvaluated.isNullOrBlank() || rawEvaluated == "null") return
        runCatching {
            val unquoted = Json.decodeFromString<String>(rawEvaluated)
            val root = Json.parseToJsonElement(unquoted).jsonObject
            val innerWidth = root["innerWidth"]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: 0f
            val scale = if (innerWidth > 0f && bitmapWidth > 0) {
                bitmapWidth.toFloat() / innerWidth
            } else {
                fallbackDensity
            }
            val arr = root["canvases"]?.jsonArray ?: return
            for (elem in arr) {
                val obj = elem.jsonObject
                val dataUrl = obj["data"]?.jsonPrimitive?.content ?: continue
                val base64 = dataUrl.substringAfter("base64,", "")
                if (base64.isEmpty()) continue
                val x = (obj["x"]?.jsonPrimitive?.doubleOrNull ?: 0.0).toFloat() * scale
                val y = (obj["y"]?.jsonPrimitive?.doubleOrNull ?: 0.0).toFloat() * scale
                val w = (obj["w"]?.jsonPrimitive?.doubleOrNull ?: 0.0).toFloat() * scale
                val h = (obj["h"]?.jsonPrimitive?.doubleOrNull ?: 0.0).toFloat() * scale
                if (w <= 0f || h <= 0f) continue
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                val subBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
                try {
                    canvas.drawBitmap(subBmp, null, RectF(x, y, x + w, y + h), null)
                } finally {
                    subBmp.recycle()
                }
            }
        }.onFailure {
            Log.d(TAG, "compositeCanvasSnapshots skipped: ${it.message}")
        }
    }

    companion object {
        private const val VIEWPORT_WIDTH = 1080
        private const val VIEWPORT_HEIGHT = 1920

        private const val PAGE_BOOTSTRAP_JS = """
            (function(){
                try {
                    Object.defineProperty(document, 'visibilityState', {value: 'visible', configurable: true});
                    Object.defineProperty(document, 'hidden', {value: false, configurable: true});
                } catch (e) {}
                if (window.__rikkaTelemetryInstalled) return;
                window.__rikkaTelemetryInstalled = true;
                window.__rikkaNetLog = [];
                function pushNet(entry) {
                    try {
                        window.__rikkaNetLog.push(entry);
                        if (window.__rikkaNetLog.length > 100) window.__rikkaNetLog.shift();
                    } catch (e) {}
                }
                try {
                    var origFetch = window.fetch;
                    if (typeof origFetch === 'function') {
                        window.fetch = function(input, init) {
                            var url = (typeof input === 'string') ? input : (input && input.url) || '';
                            var method = (init && init.method) || (input && input.method) || 'GET';
                            var t0 = Date.now();
                            return origFetch.apply(this, arguments).then(function(res){
                                pushNet({url:String(url), method:String(method).toUpperCase(), status:res.status||0, durationMs:Date.now()-t0, resourceType:'fetch', timestampMs:t0});
                                return res;
                            }, function(err){
                                pushNet({url:String(url), method:String(method).toUpperCase(), status:-1, durationMs:Date.now()-t0, resourceType:'fetch', timestampMs:t0});
                                throw err;
                            });
                        };
                    }
                } catch (e) {}
                try {
                    var origOpen = XMLHttpRequest.prototype.open;
                    var origSend = XMLHttpRequest.prototype.send;
                    XMLHttpRequest.prototype.open = function(method, url) {
                        this.__rikkaMethod = String(method || 'GET').toUpperCase();
                        this.__rikkaUrl = String(url || '');
                        return origOpen.apply(this, arguments);
                    };
                    XMLHttpRequest.prototype.send = function() {
                        var xhr = this;
                        var t0 = Date.now();
                        xhr.addEventListener('loadend', function(){
                            pushNet({url:xhr.__rikkaUrl||'', method:xhr.__rikkaMethod||'GET', status:xhr.status||0, durationMs:Date.now()-t0, resourceType:'xhr', timestampMs:t0});
                        });
                        return origSend.apply(this, arguments);
                    };
                } catch (e) {}
            })();
        """

        private const val CANVAS_SNAPSHOT_JS = """
            (function(){
                try {
                    var list = [];
                    var canvases = document.querySelectorAll('canvas');
                    for (var i = 0; i < canvases.length && list.length < 8; i++) {
                        var c = canvases[i];
                        var r = c.getBoundingClientRect();
                        if (r.width < 4 || r.height < 4) continue;
                        try {
                            var data = c.toDataURL('image/png');
                            if (data && data.length > 64) {
                                list.push({x:r.left, y:r.top, w:r.width, h:r.height, data:data});
                            }
                        } catch (taint) {}
                    }
                    return JSON.stringify({innerWidth: window.innerWidth || 0, canvases: list});
                } catch (e) {
                    return '{"innerWidth":0,"canvases":[]}';
                }
            })()
        """
    }
}

/**
 * Process-singleton pool keyed on the calling conversation id.
 */
data class HeadlessBrowserSessionLease(
    val session: HeadlessBrowserSession,
    /** True only when this call inserted the pool entry; existing sessions must not be released on bind failure. */
    val created: Boolean,
)

/**
 * Bind failure cleanup policy: a newly allocated session belongs to this rejected call and is
 * released, while an already-existing session (with its tabs/cookies/history) is left intact.
 */
internal fun handleHeadlessBindFailure(createdNow: Boolean, release: () -> Unit): Boolean {
    if (createdNow) release()
    return false
}

/**
 * Pure idle-eviction decision shared by the pool's sweep loop and tests. Active dispatches and
 * tabs attached to the visible in-chat viewer are never evicted, even if their last tool
 * activity is older than the configured idle timeout.
 */
internal fun shouldEvictIdleHeadlessSession(
    lastUsedAtMs: Long,
    nowMs: Long,
    idleTimeoutMs: Long,
    attachedToViewer: Boolean,
    dispatchInFlight: Boolean,
): Boolean {
    if (attachedToViewer || dispatchInFlight) return false
    return (nowMs - lastUsedAtMs) > idleTimeoutMs
}

internal fun shouldDismissBrowserViewerAfterTabClose(closed: Boolean, remainingTabCount: Int): Boolean =
    closed && remainingTabCount == 0

object HeadlessBrowserSessionPool {

    private class Entry(
        val session: HeadlessBrowserSession,
        @Volatile var lastUsedAtMs: Long,
    )

    // Concurrent map + volatile timestamps let BrowserController inspect owner presence and
    // activity while holding its bindLock without ever taking the pool lock (the pool's idle
    // sweep takes the controller lock, so nesting pool -> controller is the only lock order).
    private val sessions = ConcurrentHashMap<String, Entry>()
    private val lock = Any()

    /** Idle TTL for pooled headless sessions / inactive headless slot owners. */
    private val idleTtlMs: Long get() = BrowserController.singleTaskTimeoutMs

    private val schedulerLock = Any()
    private var sweeperFuture: ScheduledFuture<*>? = null

    /**
     * Background sweep cadence. Production sessions have a minimum idle timeout of 60 s, so
     * waking the single daemon sweeper every 10 s is enough to release them promptly.
     * Tests may shrink this to exercise the real timer path deterministically enough.
     */
    internal var sweepIntervalMs: Long = 10_000L

    private val scheduler: ScheduledExecutorService by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "HeadlessBrowserPoolSweeper").apply { isDaemon = true }
        }
    }

    private fun ensureSweeperStarted() {
        synchronized(schedulerLock) {
            val existing = sweeperFuture
            if (existing != null && !existing.isDone) return
            val interval = sweepIntervalMs.coerceAtLeast(1L)
            sweeperFuture = scheduler.scheduleWithFixedDelay(
                { sweeperTick() },
                interval,
                interval,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun sweeperTick() {
        try {
            val now = System.currentTimeMillis()
            synchronized(lock) { sweepIdleLocked(now, keep = null) }
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Headless browser idle sweep failed", t) }
        } finally {
            maybeStopSweeperIfEmpty()
        }
    }

    private fun maybeStopSweeperIfEmpty() {
        synchronized(schedulerLock) {
            if (sessions.isNotEmpty()) return
            sweeperFuture?.cancel(false)
            sweeperFuture = null
        }
    }

    fun getOrCreate(context: Context, callerConvId: String): HeadlessBrowserSession =
        getOrCreateWithLease(context, callerConvId).session

    fun getOrCreateWithLease(context: Context, callerConvId: String): HeadlessBrowserSessionLease {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            sweepIdleLocked(now, keep = callerConvId)
            sessions[callerConvId]?.let {
                it.lastUsedAtMs = now
                ensureSweeperStarted()
                return HeadlessBrowserSessionLease(it.session, created = false)
            }
            val s = HeadlessBrowserSession(context.applicationContext ?: context)
            sessions[callerConvId] = Entry(s, now)
            ensureSweeperStarted()
            return HeadlessBrowserSessionLease(s, created = true)
        }
    }

    /** Non-allocating lookup for the UI viewer or active-session tools. Does not count as activity. */
    fun getIfPresent(callerConvId: String): HeadlessBrowserSession? =
        sessions[callerConvId]?.session

    /**
     * Records browser activity (tool dispatch / bind / task refresh) for [callerConvId]'s
     * pooled session. Callers that do not own a pooled session for this id are a no-op.
     */
    internal fun markUsed(callerConvId: String) {
        sessions[callerConvId]?.lastUsedAtMs = System.currentTimeMillis()
    }

    /** Lock-free existence check used by headless slot arbitration. */
    internal fun hasSession(callerConvId: String): Boolean = sessions.containsKey(callerConvId)

    /** Lock-free last-activity read used by headless slot arbitration. */
    internal fun lastUsedAtMs(callerConvId: String): Long? = sessions[callerConvId]?.lastUsedAtMs

    /**
     * Returns the session belonging to [preferredConvId] only. Strict exact-match lookup so
     * one conversation can never be handed another conversation's live browser session.
     */
    fun findForConversation(preferredConvId: String?): Pair<String, HeadlessBrowserSession>? {
        if (preferredConvId == null) return null
        sessions[preferredConvId]?.let { return preferredConvId to it.session }
        return null
    }

    private fun sweepIdleLocked(now: Long, keep: String?) {
        val ttl = idleTtlMs
        val stale = sessions.entries.filter { (id, entry) ->
            id != keep && shouldEvictIdleHeadlessSession(
                lastUsedAtMs = entry.lastUsedAtMs,
                nowMs = now,
                idleTimeoutMs = ttl,
                attachedToViewer = entry.session.isAnyTabAttachedToViewer(),
                dispatchInFlight = BrowserController.isHeadlessDispatchInFlight(id),
            )
        }
        for ((id, entry) in stale) {
            if (sessions.remove(id, entry)) {
                runCatching { entry.session.stop() }
                runCatching { BrowserController.clearModeIfHeadless(id) }
            }
        }
    }

    /** Deterministic sweep hook for JVM tests (the production path is [sweeperTick]). */
    internal fun sweepIdleForTest(nowMs: Long) {
        synchronized(lock) { sweepIdleLocked(nowMs, keep = null) }
    }

    fun release(callerConvId: String) {
        val e = synchronized(lock) { sessions.remove(callerConvId) } ?: return
        runCatching { e.session.stop() }
        runCatching { BrowserController.clearModeIfHeadless(callerConvId) }
        maybeStopSweeperIfEmpty()
    }

    internal fun clearAll() {
        val removed = synchronized(lock) {
            val snapshot = sessions.entries.map { it.key to it.value }
            sessions.clear()
            snapshot
        }
        removed.forEach { (id, entry) ->
            runCatching { entry.session.stop() }
            runCatching { BrowserController.clearModeIfHeadless(id) }
        }
        maybeStopSweeperIfEmpty()
    }

    internal fun activeCount(): Int = sessions.size
}
