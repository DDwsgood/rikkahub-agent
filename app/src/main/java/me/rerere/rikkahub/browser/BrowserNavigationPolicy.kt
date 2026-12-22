package me.rerere.rikkahub.browser

/**
 * Navigation policy shared by [BrowserView] and [HeadlessBrowserSession].
 *
 * Returns `true` to block the WebView navigation:
 * 1. `file://` is always blocked. Skill local pages are served from a per-skill virtual
 *    https origin via WebViewAssetLoader, and browser file access is disabled; file
 *    navigation (including file → file) would only expose local/private files.
 * 2. Non-web custom URL schemes (such as `zhihu://`, `weibo://`, `intent://`, `taobao://`,
 *    `baiduboxapp://`) are blocked so JS-triggered app-launch redirects do not replace the
 *    loaded page with Android WebView's `ERR_UNKNOWN_URL_SCHEME` error page (ExTV #118).
 */
internal fun shouldBlockBrowserNavigation(
    targetSchemeOrUrl: String?,
    @Suppress("UNUSED_PARAMETER") currentUrl: String?,
): Boolean {
    val raw = targetSchemeOrUrl?.trim()?.takeIf { it.isNotBlank() } ?: return false
    val colonIdx = raw.indexOf(':')
    val scheme = (if (colonIdx > 0) raw.substring(0, colonIdx) else raw).lowercase()
    if (scheme == "file") return true
    return scheme !in ALLOWED_BROWSER_SCHEMES
}

private val ALLOWED_BROWSER_SCHEMES = setOf(
    "http",
    "https",
    "about",
    "blob",
    "data",
)
