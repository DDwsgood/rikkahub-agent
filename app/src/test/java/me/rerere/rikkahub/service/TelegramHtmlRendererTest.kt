package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.telegram.TelegramHtmlRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramHtmlRendererTest {

    @Test
    fun `blank markdown renders empty`() {
        assertEquals("", TelegramHtmlRenderer.render("   \n\t"))
    }

    @Test
    fun `renders bold italic strikethrough and inline code`() {
        val out = TelegramHtmlRenderer.render("**bold** *italic* ~~strike~~ `code`")
        assertTrue(out.contains("<b>bold</b>"))
        assertTrue(out.contains("<i>italic</i>"))
        assertTrue(out.contains("<s>strike</s>"))
        assertTrue(out.contains("<code>code</code>"))
    }

    @Test
    fun `renders headings as bold`() {
        val out = TelegramHtmlRenderer.render("# Title")
        assertTrue(out.contains("<b>Title</b>"))
    }

    @Test
    fun `renders allowed http link with escaped attribute`() {
        val out = TelegramHtmlRenderer.render("[site](https://example.com/a?b=1&c=2)")
        assertTrue(out.contains("<a href=\"https://example.com/a?b=1&amp;c=2\">site</a>"))
    }

    @Test
    fun `link scheme whitelist allows http https tg mailto only`() {
        assertTrue(TelegramHtmlRenderer.isAllowedHref("http://example.com"))
        assertTrue(TelegramHtmlRenderer.isAllowedHref("HTTPS://example.com"))
        assertTrue(TelegramHtmlRenderer.isAllowedHref("tg://resolve?domain=bot"))
        assertTrue(TelegramHtmlRenderer.isAllowedHref("mailto:user@example.com"))
        assertFalse(TelegramHtmlRenderer.isAllowedHref("javascript:alert(1)"))
        assertFalse(TelegramHtmlRenderer.isAllowedHref("data:text/html,<b>x</b>"))
        assertFalse(TelegramHtmlRenderer.isAllowedHref("file:///etc/passwd"))
        assertFalse(TelegramHtmlRenderer.isAllowedHref("ftp://example.com/file"))
        assertFalse(TelegramHtmlRenderer.isAllowedHref("/relative/path"))
        assertFalse(TelegramHtmlRenderer.isAllowedHref("https://example.com\nx"))
        assertFalse(TelegramHtmlRenderer.isAllowedHref(""))
    }

    @Test
    fun `unsafe link scheme degrades to visible text without anchor`() {
        val out = TelegramHtmlRenderer.render("[click](ftp://example.com/file)")
        assertTrue(out.contains("click"))
        assertFalse(out.contains("<a href=\"ftp://"))
    }

    @Test
    fun `escapes html special characters in text`() {
        val out = TelegramHtmlRenderer.render("a < b & c > d")
        assertTrue(out.contains("&lt;"))
        assertTrue(out.contains("&amp;"))
        assertTrue(out.contains("&gt;"))
        assertFalse(out.contains("< b"))
    }

    @Test
    fun `drops unsupported html tags but keeps text`() {
        val script = TelegramHtmlRenderer.render("<script>alert(1)</script>")
        assertFalse(script.contains("<script"))
        assertFalse(script.contains("</script>"))
        val span = TelegramHtmlRenderer.render("<span>keep me</span>")
        assertTrue(span.contains("keep me"))
        assertFalse(span.contains("<span"))
    }

    @Test
    fun `user-del span renders strikethrough and unrelated span classes do not`() {
        val deleted = TelegramHtmlRenderer.render("""<span class="user-del">gone</span>""")
        assertTrue("user-del span must render as <s>: $deleted", deleted.contains("<s>gone</s>"))

        val unrelated = TelegramHtmlRenderer.render("""<span class="del">keep</span>""")
        assertFalse("plain span with class del must not become strikethrough: $unrelated", unrelated.contains("<s>"))
        assertTrue(unrelated.contains("keep"))

        val strikeClass = TelegramHtmlRenderer.render("""<span class="strike">keep</span>""")
        assertFalse("plain span with class strike must not become strikethrough: $strikeClass", strikeClass.contains("<s>"))
    }

    @Test
    fun `user-del span handles multiple classes uppercase attributes escaping and child markup`() {
        val out = TelegramHtmlRenderer.render(
            """<span data-x="1" class="foo USER-DEL bar">a &lt; b &amp; <b>bold</b></span>""",
        )
        assertTrue("multi-class/case-insensitive span should wrap children in <s>: $out", out.contains("<s>"))
        assertTrue(out.contains("&lt;"))
        assertTrue(out.contains("&amp;"))
        assertTrue(out.contains("<b>bold</b>"))
        assertFalse(out.contains("<span"))
        assertFalse(out.contains("data-x"))
    }

    @Test
    fun `preserves blank lines inside fenced code block`() {
        val md = "```kotlin\nline1\n\n\n\nline2\n```"
        val out = TelegramHtmlRenderer.render(md)
        assertTrue(out.contains("<pre><code class=\"language-kotlin\">"))
        assertTrue("code blank lines must not be collapsed: $out", out.contains("line1\n\n\n\nline2"))
    }

    @Test
    fun `renders fenced code without language`() {
        val out = TelegramHtmlRenderer.render("```\nplain\n\ncode\n```")
        assertTrue(out.contains("<pre>plain\n\ncode"))
        assertFalse(out.contains("language-"))
    }

    @Test
    fun `renders unordered list with bullets and lines`() {
        val out = TelegramHtmlRenderer.render("- one\n- two")
        assertTrue(out.contains("• one"))
        assertTrue(out.contains("• two"))
        assertTrue(out.contains("\n"))
    }

    @Test
    fun `renders ordered list with numbers`() {
        val out = TelegramHtmlRenderer.render("1. first\n2. second")
        assertTrue(out.contains("1. first"))
        assertTrue(out.contains("2. second"))
    }

    @Test
    fun `renders table flattened with bold header`() {
        val md = "| Name | Value |\n| --- | --- |\n| a | b |"
        val out = TelegramHtmlRenderer.render(md)
        assertTrue(out.contains("<b>Name</b>"))
        assertTrue(out.contains("<b>Value</b>"))
        assertTrue(out.contains(" | "))
        assertTrue(out.contains("a"))
        assertTrue(out.contains("b"))
    }

    @Test
    fun `renders blockquote`() {
        val out = TelegramHtmlRenderer.render("> quoted text")
        assertTrue(out.contains("<blockquote>"))
        assertTrue(out.contains("quoted text"))
    }

    @Test
    fun `renders image as alt placeholder without img tag`() {
        val out = TelegramHtmlRenderer.render("![diagram](https://example.com/a.png)")
        assertTrue(out.contains("[image: diagram]"))
        assertFalse(out.contains("<img"))
    }

    @Test
    fun `stripHtml preserves br and block line breaks`() {
        val plain = TelegramHtmlRenderer.stripHtml("<b>hello</b><br>world\n<p>second</p>")
        assertEquals("hello\nworld\nsecond", plain)
    }

    @Test
    fun `stripHtml preserves blank lines inside pre`() {
        val plain = TelegramHtmlRenderer.stripHtml("<pre>line1\n\n\nline2</pre>")
        assertEquals("line1\n\n\nline2", plain)
    }

    @Test
    fun `stripHtml separates table rows and cells`() {
        val plain = TelegramHtmlRenderer.stripHtml(
            "<table><tr><th>H1</th><th>H2</th></tr><tr><td>A</td><td>B</td></tr></table>",
        )
        assertEquals("H1 | H2\nA | B", plain)
    }

    @Test
    fun `stripHtml degrades malformed html without throwing`() {
        val plain = TelegramHtmlRenderer.stripHtml("<b>unclosed <i>text")
        assertTrue(plain.contains("unclosed"))
        assertTrue(plain.contains("text"))
        assertFalse(plain.contains("<b"))
        assertEquals("", TelegramHtmlRenderer.stripHtml(""))
    }

    @Test
    fun `render degrades malformed markdown without throwing`() {
        val out = TelegramHtmlRenderer.render("text \u0000 with lone surrogate \uD83D")
        assertTrue(out.contains("text"))
        val unclosed = TelegramHtmlRenderer.render("```kotlin\nunclosed code")
        assertTrue(unclosed.isNotEmpty())
    }

    @Test
    fun `escape escapes only ampersand and angle brackets`() {
        assertEquals("a&lt;b&gt;&amp;c", TelegramHtmlRenderer.escape("a<b>&c"))
    }

    @Test
    fun `paragraphs stay compact outside code blocks`() {
        val out = TelegramHtmlRenderer.render("a\n\n\n\nb")
        assertEquals("a\n\nb", out)
    }
}
