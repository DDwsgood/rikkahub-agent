package me.rerere.rikkahub.ui.components.richtext

import java.io.File
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownPreviewSecurityTest {

    @Test
    fun `renderSanitizedMarkdownHtml strips raw html scripts event handlers and dangerous urls`() {
        val markdown = """
            # Title

            <script>alert('xss')</script>

            <img src=x onerror=alert(1)>

            <img src="javascript:alert(5)" onerror=alert(6)>

            <div style="background:url(javascript:alert(7))">styled</div>

            <iframe srcdoc="<script>alert(2)</script>"></iframe>

            <svg onload=alert(3)></svg>

            <a href="javascript:alert(4)">click</a>

            **bold** and `inline` and [safe](https://example.com/path)
        """.trimIndent()

        val html = renderSanitizedMarkdownHtml(markdown)

        assertFalse("raw script tag must be removed", html.contains("<script", ignoreCase = true))
        assertFalse("script payload must be removed", html.contains("alert('xss')"))
        assertFalse("event handler attribute must be removed", html.contains("onerror", ignoreCase = true))
        assertFalse("event handler attribute must be removed", html.contains("onload", ignoreCase = true))
        assertFalse("iframe must be removed", html.contains("<iframe", ignoreCase = true))
        assertFalse("srcdoc must be removed", html.contains("srcdoc", ignoreCase = true))
        assertFalse("svg must be removed", html.contains("<svg", ignoreCase = true))
        assertFalse("javascript url must be removed", html.contains("javascript:", ignoreCase = true))
        assertFalse("inline style attribute must be removed", html.contains("style=", ignoreCase = true))
        assertTrue("heading should still render", html.contains("<h1>Title</h1>"))
        assertTrue("emphasis should still render", html.contains("<strong>bold</strong>"))
        assertTrue("inline code should still render", html.contains("<code>inline</code>"))
        assertTrue("safe https link should be preserved", html.contains("href=\"https://example.com/path\""))
    }

    @Test
    fun `renderSanitizedMarkdownHtml preserves mermaid diagrams and code fences`() {
        val markdown = """
            ```mermaid
            graph TD; A-->B
            ```

            ```kotlin
            val answer = 42
            ```
        """.trimIndent()

        val html = renderSanitizedMarkdownHtml(markdown)

        assertTrue("mermaid fence should become a mermaid div", html.contains("class=\"mermaid\""))
        assertTrue("mermaid source must be html-escaped in the div", html.contains("A--&gt;B"))
        assertFalse("mermaid fence must not remain a raw code block", html.contains("language-mermaid"))
        assertTrue("regular code fence should still render", html.contains("class=\"language-kotlin\""))
        assertTrue(html.contains("val answer = 42"))
    }

    @Test
    fun `buildMarkdownPreviewHtml embeds sanitized html and replaces all placeholders`() {
        val template = """
            <html><head><meta charset="utf-8"></head>
            <body style="background:{{BACKGROUND_COLOR}};color:{{ON_BACKGROUND_COLOR}}">
            <div id="content"></div>
            <script>const html = '{{RENDERED_HTML_BASE64}}';</script>
            </body></html>
        """.trimIndent()
        val colors = MarkdownPreviewColors(
            background = "#111111ff",
            onBackground = "#eeeeeeff",
            surface = "#222222ff",
            onSurface = "#ddddddff",
            surfaceVariant = "#333333ff",
            onSurfaceVariant = "#ccccccff",
            primary = "#445566ff",
            outline = "#777777ff",
            outlineVariant = "#888888ff",
        )

        val document = buildMarkdownPreviewHtml(
            template = template,
            markdown = "<script>alert(1)</script>\n\n**ok**",
            colors = colors,
        )

        assertFalse(document.contains("{{RENDERED_HTML_BASE64}}"))
        assertFalse(document.contains("{{BACKGROUND_COLOR}}"))
        assertTrue(document.contains("background:#111111ff"))
        val encoded = Regex("const html = '([^']+)'").find(document)?.groupValues?.get(1)
            ?: error("missing encoded preview html")
        val decoded = String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        assertFalse("dangerous tags must not reach the webview", decoded.contains("<script", ignoreCase = true))
        assertFalse(decoded.contains("alert(1)"))
        assertTrue(decoded.contains("<strong>ok</strong>"))
    }

    @Test
    fun `mark html template has no remote cdn or unsafe renderer config`() {
        val template = loadMarkHtmlTemplate()

        assertFalse(template.contains("esm.sh", ignoreCase = true))
        assertFalse(template.contains("cdn.jsdelivr", ignoreCase = true))
        assertFalse("markdown-it raw html mode must not be enabled", template.contains("html: true"))
        assertFalse(
            "mermaid loose security level must not be used",
            Regex("securityLevel\\s*:\\s*['\"]loose['\"]", RegexOption.IGNORE_CASE).containsMatchIn(template),
        )
        assertFalse(
            "KaTeX trust mode must not be enabled",
            Regex("trust\\s*:\\s*true", RegexOption.IGNORE_CASE).containsMatchIn(template),
        )
        assertFalse("KaTeX is not locally bundled and must not be referenced", template.contains("katex", ignoreCase = true))
        assertTrue(
            "template must ship a restrictive CSP",
            template.contains("http-equiv=\"Content-Security-Policy\"") &&
                template.contains("default-src 'none'") &&
                template.contains("connect-src 'none'"),
        )
        assertTrue("local mermaid asset must be used", template.contains("src=\"/assets/html/mermaid.min.js\""))
        assertTrue("mermaid must use strict security level", template.contains("securityLevel: 'strict'"))
        assertTrue(template.contains("{{RENDERED_HTML_BASE64}}"))
    }

    private fun loadMarkHtmlTemplate(): String {
        val candidates = listOf(
            File("src/main/assets/html/mark.html"),
            File("app/src/main/assets/html/mark.html"),
            File("../app/src/main/assets/html/mark.html"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("mark.html not found in ${candidates.map { it.absolutePath }}")
        return file.readText()
    }
}
