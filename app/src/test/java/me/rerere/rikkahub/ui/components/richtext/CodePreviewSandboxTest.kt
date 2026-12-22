package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodePreviewSandboxTest {

    @Test
    fun `code preview sandbox flags block network file and dom storage`() {
        val htmlFlags = codePreviewSandboxFlags("html")
        assertTrue("HTML interactive preview needs JS", htmlFlags.javaScriptEnabled)
        assertSandboxInvariant(htmlFlags.blockNetworkLoads, htmlFlags.allowFileAccess, htmlFlags.allowContentAccess,
            htmlFlags.allowFileAccessFromFileURLs, htmlFlags.allowUniversalAccessFromFileURLs,
            htmlFlags.domStorageEnabled, htmlFlags.javaScriptCanOpenWindowsAutomatically)

        val svgFlags = codePreviewSandboxFlags("SVG")
        assertFalse("SVG preview must not execute scripts", svgFlags.javaScriptEnabled)
        assertTrue(svgFlags.blockNetworkLoads)
        assertFalse(svgFlags.allowFileAccess)
        assertFalse(svgFlags.allowContentAccess)
        assertFalse(svgFlags.allowFileAccessFromFileURLs)
        assertFalse(svgFlags.allowUniversalAccessFromFileURLs)
        assertFalse(svgFlags.domStorageEnabled)
        assertFalse(svgFlags.javaScriptCanOpenWindowsAutomatically)
        assertFalse(svgFlags.supportMultipleWindows)
    }

    @Test
    fun `buildCodePreviewHtml injects restrictive CSP into html fragments full docs and svg`() {
        val fragment = buildCodePreviewHtml("<div onclick=\"x()\">hi</div>", "html")
        assertTrue(fragment.contains("Content-Security-Policy"))
        assertTrue(fragment.contains("default-src 'none'"))
        assertTrue(fragment.contains("connect-src 'none'"))
        assertTrue(fragment.contains("frame-src 'none'"))
        assertTrue(fragment.contains("script-src 'unsafe-inline'"))
        assertTrue(fragment.contains("<body><div onclick=\"x()\">hi</div></body>"))

        val fullDoc = buildCodePreviewHtml(
            "<!DOCTYPE html><html><head><title>x</title></head><body><script>run()</script></body></html>",
            "html",
        )
        val cspIndex = fullDoc.indexOf("Content-Security-Policy")
        val scriptIndex = fullDoc.indexOf("<script>")
        assertTrue("CSP meta must exist", cspIndex > 0)
        assertTrue("CSP must precede page scripts", cspIndex < scriptIndex)
        assertTrue(fullDoc.contains("<head><meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(fullDoc.contains("<title>x</title>"))

        val htmlNoHead = buildCodePreviewHtml("<html><body>hi</body></html>", "html")
        assertTrue(htmlNoHead.contains("<html><head><meta http-equiv=\"Content-Security-Policy\""))

        val svg = buildCodePreviewHtml("<svg onload=\"alert(1)\"></svg>", "svg")
        assertTrue(svg.contains("Content-Security-Policy"))
        assertTrue("SVG preview must block scripts", svg.contains("script-src 'none'"))
        assertTrue(svg.contains("connect-src 'none'"))
        assertTrue(svg.contains("<svg onload=\"alert(1)\"></svg>"))
    }

    private fun assertSandboxInvariant(
        blockNetworkLoads: Boolean,
        allowFileAccess: Boolean,
        allowContentAccess: Boolean,
        allowFileAccessFromFileURLs: Boolean,
        allowUniversalAccessFromFileURLs: Boolean,
        domStorageEnabled: Boolean,
        javaScriptCanOpenWindowsAutomatically: Boolean,
    ) {
        assertTrue("network loads must be blocked", blockNetworkLoads)
        assertFalse("file access must be disabled", allowFileAccess)
        assertFalse("content access must be disabled", allowContentAccess)
        assertFalse("file URL cross access must be disabled", allowFileAccessFromFileURLs)
        assertFalse("universal file URL access must be disabled", allowUniversalAccessFromFileURLs)
        assertFalse("DOM storage must be disabled", domStorageEnabled)
        assertFalse("JS popups must be disabled", javaScriptCanOpenWindowsAutomatically)
    }
}
