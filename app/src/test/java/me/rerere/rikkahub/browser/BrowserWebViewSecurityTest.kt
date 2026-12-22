package me.rerere.rikkahub.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserWebViewSecurityTest {

    @Test
    fun `browser webview file and content access flags are all disabled`() {
        val flags = BROWSER_WEBVIEW_SECURITY_FLAGS

        assertFalse("allowFileAccess must stay off", flags.allowFileAccess)
        assertFalse("allowFileAccessFromFileURLs must stay off", flags.allowFileAccessFromFileURLs)
        assertFalse("allowUniversalAccessFromFileURLs must stay off", flags.allowUniversalAccessFromFileURLs)
        assertFalse("allowContentAccess must stay off", flags.allowContentAccess)
    }

    @Test
    fun `browser navigation policy blocks file urls unconditionally`() {
        assertTrue(shouldBlockBrowserNavigation("file", "file:///app/home.html"))
        assertTrue(shouldBlockBrowserNavigation("file:///data/user/0/excp.rikkahub.bot/files/datastore/settings.preferences_pb", "https://example.com"))
        assertTrue(shouldBlockBrowserNavigation("file:///etc/hosts", "file:///app/home.html"))
        assertTrue(shouldBlockBrowserNavigation("file:///android_asset/card.html", null))
        assertFalse(shouldBlockBrowserNavigation("https://example.com", "https://example.com"))
        assertFalse(shouldBlockBrowserNavigation("http://localhost:8080/", "about:blank"))
        assertFalse(shouldBlockBrowserNavigation("data:text/html,hi", null))
        assertTrue(shouldBlockBrowserNavigation("content://provider/file", "https://example.com"))
        assertTrue(shouldBlockBrowserNavigation("javascript:alert(1)", "https://example.com"))
    }
}
