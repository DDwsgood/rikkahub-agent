package me.rerere.rikkahub.browser

import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView

/**
 * Security-sensitive file/local-content switches shared by the foreground browser,
 * headless browser and skill preview WebViews. Pure data so JVM tests can assert the
 * "no cross-file access" invariant without constructing an Android WebView.
 *
 * Normal http(s) browsing never needs `file://` access, and skill local pages are served
 * from a per-skill virtual https origin through [androidx.webkit.WebViewAssetLoader]
 * instead of `file://`. Android deprecated `setAllowFileAccessFromFileURLs` in API 30 and
 * recommends disabling all file-access flags in favor of WebViewAssetLoader.
 */
internal data class BrowserWebViewSecurityFlags(
    val allowFileAccess: Boolean = false,
    val allowFileAccessFromFileURLs: Boolean = false,
    val allowUniversalAccessFromFileURLs: Boolean = false,
    val allowContentAccess: Boolean = false,
)

internal val BROWSER_WEBVIEW_SECURITY_FLAGS = BrowserWebViewSecurityFlags()

internal fun applyBrowserWebViewSecurity(
    settings: WebSettings,
    flags: BrowserWebViewSecurityFlags = BROWSER_WEBVIEW_SECURITY_FLAGS,
) {
    settings.allowFileAccess = flags.allowFileAccess
    @Suppress("DEPRECATION")
    settings.allowFileAccessFromFileURLs = flags.allowFileAccessFromFileURLs
    @Suppress("DEPRECATION")
    settings.allowUniversalAccessFromFileURLs = flags.allowUniversalAccessFromFileURLs
    settings.allowContentAccess = flags.allowContentAccess
}

/**
 * Single source of truth for WebView settings shared by the foreground browser
 * ([BrowserView]) and the headless browser ([HeadlessBrowserSession]).
 *
 * Why this exists. The foreground BrowserView accumulated four white-page render
 * fixes between commits `1ac54c4b`, `3ac3b4b4`, and `a1db859c`:
 *  - `mixedContentMode = MIXED_CONTENT_COMPATIBILITY_MODE` (HTTPS pages with HTTP
 *    analytics / fonts render blank under the default NEVER_ALLOW)
 *  - `setLayerType(LAYER_TYPE_HARDWARE, null)` (Compose `AndroidView` interop loses
 *    the hardware layer inside a `Box` and the page renders all-white)
 *  - `mediaPlaybackRequiresUserGesture = false` (sites whose player JS errors out
 *    before layout settle render blank)
 *  - `userAgentString.replace("; wv)", ")")` (Hugo / Cloudflare / bot-sniff CMSes
 *    serve stripped-down content to a `wv`-marked embedded WebView)
 *
 * Those fixes lived in `BrowserView.WebViewHost` only. The headless WebView created
 * by `HeadlessBrowserSession.start` had NONE of them, so a Telegram-bot-driven
 * browse on the same site that the user just verified loads in foreground would
 * silently render an all-white PNG and stream it back to the user's chat.
 *
 * Pulling the configuration into one shared function means future fixes for either
 * mode automatically benefit the other.
 */
internal fun configureWebViewForRikka(webView: WebView) {
    webView.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        // Removed in API 35 but still compile-time present and load-bearing for some
        // sites that store IndexedDB shadow data via the old WebSQL fallback.
        @Suppress("DEPRECATION")
        databaseEnabled = true
        // No file:// or content:// access for any browser WebView. Skill pages are
        // served from their own virtual https origin by WebViewAssetLoader so sibling
        // assets still load while app-private files stay unreachable.
        applyBrowserWebViewSecurity(this)
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
        mediaPlaybackRequiresUserGesture = false
        builtInZoomControls = true
        displayZoomControls = false
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        userAgentString = userAgentString.replace("; wv)", ")")
    }
    // Hardware layer hint. For the foreground Activity's WebView this fixes a Compose
    // AndroidView interop quirk that produces all-white pages. For headless capture via
    // `webView.draw(canvas)` onto a software bitmap the framework falls back to the
    // software path automatically — calling this is harmless either way and keeps the
    // two code paths identical.
    webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
}
