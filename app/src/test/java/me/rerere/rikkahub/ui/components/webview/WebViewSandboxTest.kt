package me.rerere.rikkahub.ui.components.webview

import me.rerere.rikkahub.ui.pages.webview.isSandboxedPreviewRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebViewSandboxTest {

    @Test
    fun `preview sandbox flags block network file access content access and dom storage`() {
        val defaults = previewWebViewSandboxFlags()
        assertTrue(defaults.javaScriptEnabled)
        assertTrue(defaults.blockNetworkLoads)
        assertFalse(defaults.allowFileAccess)
        assertFalse(defaults.allowContentAccess)
        assertFalse(defaults.allowFileAccessFromFileURLs)
        assertFalse(defaults.allowUniversalAccessFromFileURLs)
        assertFalse(defaults.domStorageEnabled)
        assertFalse(defaults.javaScriptCanOpenWindowsAutomatically)
        assertFalse(defaults.supportMultipleWindows)

        val noJs = previewWebViewSandboxFlags(javaScriptEnabled = false)
        assertFalse(noJs.javaScriptEnabled)
        assertEquals(defaults.copy(javaScriptEnabled = false), noJs)
    }

    @Test
    fun `sandbox policy only allows local virtual assets and blocks all navigation`() {
        assertFalse(WebViewSandboxPolicy.shouldBlockRequest("https://rikkahub.local/assets/html/mermaid.min.js"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest("https://example.com/api"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest("http://127.0.0.1:8080/api"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest("https://rikkahub.local.evil.com/assets/html/mermaid.min.js"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest("https://rikkahub.local/assets/../datastore/settings.preferences_pb"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest("file:///data/user/0/excp.rikkahub.bot/files/datastore/settings.preferences_pb"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest("content://me.rerere.rikkahub.provider/file"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest("data:text/html,<script>alert(1)</script>"))
        assertTrue(WebViewSandboxPolicy.shouldBlockRequest(null))

        assertTrue(WebViewSandboxPolicy.shouldBlockNavigation("https://example.com/"))
        assertTrue(WebViewSandboxPolicy.shouldBlockNavigation("https://rikkahub.local/assets/html/mermaid.min.js"))
        assertTrue(WebViewSandboxPolicy.shouldBlockNavigation("https://rikkahub.local"))
        assertTrue(WebViewSandboxPolicy.shouldBlockNavigation(null))
    }

    @Test
    fun `all cached content previews force sandbox mode`() {
        assertTrue(isSandboxedPreviewRequest(url = "", contentId = "sha256-cache-id", sandboxed = false))
        assertTrue(isSandboxedPreviewRequest(url = "", contentId = "sha256-cache-id", sandboxed = true))
        assertTrue(isSandboxedPreviewRequest(url = "https://example.com", contentId = "", sandboxed = true))
        assertFalse(isSandboxedPreviewRequest(url = "https://example.com", contentId = "", sandboxed = false))
    }
}
