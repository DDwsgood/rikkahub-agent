package me.rerere.rikkahub.data.telegram

import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * Convert markdown produced by the LLM into the tiny HTML subset Telegram's Bot API
 * accepts with parse_mode=HTML. Anything outside the allowed tag set is unwrapped (its
 * children are kept as inline text). The output is safe to pass directly to sendMessage
 * / editMessageText with parseMode = "HTML".
 *
 * Telegram-supported tags (per https://core.telegram.org/bots/api#html-style):
 *   <b> <i> <u> <s>
 *   <a href="...">
 *   <code> <pre>
 *   <pre><code class="language-X">…</code></pre>
 *   <tg-spoiler>
 *   <blockquote>
 *
 * Headings render as bold + paragraph break. Lists render as "- item\n" or "N. item\n".
 * Tables are flattened to "cell | cell\n" rows. Images become "[image: alt]" since we
 * can't inline them through editMessageText.
 */
object TelegramHtmlRenderer {

    private val flavour by lazy {
        GFMFlavourDescriptor(makeHttpsAutoLinks = true, useSafeLinks = true)
    }
    private val parser by lazy { MarkdownParser(flavour) }
    private val MULTI_NEWLINE_REGEX = Regex("\n{3,}")
    private val ALLOWED_LINK_SCHEMES = setOf("http", "https", "tg", "mailto")

    /** Render markdown to Telegram-flavoured HTML. Never throws; degrades to escaped text. */
    fun render(markdown: String): String {
        if (markdown.isBlank()) return ""
        return runCatching {
            val tree = parser.buildMarkdownTreeFromString(markdown)
            val generated = HtmlGenerator(markdown, tree, flavour).generateHtml()
            // jsoup wraps fragment input in <html><body>…</body></html>; strip back to body.
            val body = Jsoup.parseBodyFragment(generated).body()
            val out = StringBuilder()
            for (child in body.childNodes()) {
                renderNode(child, out)
            }
            collapseBlankLinesOutsidePre(out.toString()).trim()
        }.getOrElse {
            // If parsing/rendering blows up, degrade to escaped plain text.
            escape(markdown)
        }
    }

    /**
     * Best-effort fallback: strip every HTML tag and return readable text while PRESERVING
     * line breaks (DOM traversal keeps text nodes, maps <br> to newline and separates block
     * elements). Used by callers that retry the message as plain text after a Telegram HTML
     * parse error, so the fallback must not collapse the whole reply into one line.
     */
    fun stripHtml(html: String): String {
        if (html.isBlank()) return html
        return runCatching {
            val body = Jsoup.parseBodyFragment(html).body()
            val out = StringBuilder()
            appendStrippedNode(body, out)
            out.toString()
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .trim('\n')
        }.getOrElse { html }
    }

    /** Telegram accepts only a small set of link schemes; anything else degrades to text. */
    internal fun isAllowedHref(raw: String): Boolean {
        val href = raw.trim()
        if (href.isEmpty()) return false
        if (href.any { it.code < 0x20 || it.code == 0x7F }) return false
        val colon = href.indexOf(':')
        if (colon <= 0) return false
        val scheme = href.substring(0, colon).lowercase()
        return scheme in ALLOWED_LINK_SCHEMES
    }

    private fun renderNode(node: Node, out: StringBuilder) {
        when (node) {
            is TextNode -> out.append(escape(node.wholeText))
            is Element -> renderElement(node, out)
            else -> for (c in node.childNodes()) renderNode(c, out)
        }
    }

    private fun renderElement(el: Element, out: StringBuilder) {
        when (el.tagName().lowercase()) {
            // ---- Telegram-supported wrappers: emit as-is, recurse children. ----
            "b", "strong" -> wrap(el, out, "b")
            "i", "em" -> wrap(el, out, "i")
            "u", "ins" -> wrap(el, out, "u")
            "s", "del", "strike" -> wrap(el, out, "s")
            // intellij-markdown's GFM HTML generator emits strikethrough as
            // <span class="user-del">…</span>; Telegram only accepts <s>. Do not treat
            // arbitrary "del"/"strike" classes as deletion markup.
            "span" -> {
                val classes = el.classNames().map { it.lowercase() }
                if ("user-del" in classes) {
                    wrap(el, out, "s")
                } else {
                    for (c in el.childNodes()) renderNode(c, out)
                }
            }
            "tg-spoiler" -> wrap(el, out, "tg-spoiler")
            "code" -> {
                // Inline <code>: just escape, no nested tags. Also handle the
                // "this <code> is inside a <pre>" case so we don't double-wrap.
                val parent = el.parent()?.tagName()?.lowercase()
                if (parent == "pre") {
                    out.append(escape(el.wholeText()))
                } else {
                    out.append("<code>").append(escape(el.wholeText())).append("</code>")
                }
            }
            "pre" -> {
                // Code block. If a child <code class="language-xyz"> is present, hoist
                // the language so Telegram syntax-highlights it.
                val code = el.selectFirst("code")
                val lang = code?.classNames()
                    ?.firstOrNull { it.startsWith("language-") }
                    ?.removePrefix("language-")
                val body = (code ?: el).wholeText()
                out.append("<pre>")
                if (!lang.isNullOrBlank()) {
                    out.append("<code class=\"language-").append(escapeAttr(lang)).append("\">")
                    out.append(escape(body))
                    out.append("</code>")
                } else {
                    out.append(escape(body))
                }
                out.append("</pre>")
                ensureBlankLine(out)
            }
            "a" -> {
                val href = el.attr("href").trim()
                if (href.isEmpty() || !isAllowedHref(href)) {
                    // Missing/unsafe scheme: keep the visible text, drop the link wrapper.
                    for (c in el.childNodes()) renderNode(c, out)
                } else {
                    out.append("<a href=\"").append(escapeAttr(href)).append("\">")
                    for (c in el.childNodes()) renderNode(c, out)
                    out.append("</a>")
                }
            }
            "blockquote" -> {
                out.append("<blockquote>")
                for (c in el.childNodes()) renderNode(c, out)
                out.append("</blockquote>")
                ensureBlankLine(out)
            }
            // ---- Block elements: render children, then a paragraph break. ----
            "p" -> {
                for (c in el.childNodes()) renderNode(c, out)
                ensureBlankLine(out)
            }
            "br" -> out.append('\n')
            "hr" -> {
                ensureBlankLine(out)
                out.append("───")
                ensureBlankLine(out)
            }
            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                ensureBlankLine(out)
                out.append("<b>")
                for (c in el.childNodes()) renderNode(c, out)
                out.append("</b>")
                ensureBlankLine(out)
            }
            "ul" -> renderList(el, out, ordered = false)
            "ol" -> renderList(el, out, ordered = true)
            "li" -> {
                // <li> outside a list (rare) — render children with a leading bullet.
                out.append("• ")
                for (c in el.childNodes()) renderNode(c, out)
                if (!out.endsWith('\n')) out.append('\n')
            }
            "table" -> renderTable(el, out)
            "img" -> {
                val alt = el.attr("alt").ifBlank { el.attr("title") }.ifBlank { "image" }
                out.append("[image: ").append(escape(alt)).append("]")
            }
            // ---- Anything else: drop the wrapper, keep the content. ----
            else -> for (c in el.childNodes()) renderNode(c, out)
        }
    }

    private fun wrap(el: Element, out: StringBuilder, tag: String) {
        out.append("<").append(tag).append(">")
        for (c in el.childNodes()) renderNode(c, out)
        out.append("</").append(tag).append(">")
    }

    private fun renderList(listEl: Element, out: StringBuilder, ordered: Boolean) {
        val items = listEl.children().filter { it.tagName().equals("li", ignoreCase = true) }
        if (items.isEmpty()) return
        // Make sure there's a clean line before the list.
        if (out.isNotEmpty() && !out.endsWith('\n')) out.append('\n')
        items.forEachIndexed { idx, li ->
            val prefix = if (ordered) "${idx + 1}. " else "• "
            out.append(prefix)
            for (c in li.childNodes()) renderNode(c, out)
            if (!out.endsWith('\n')) out.append('\n')
        }
        ensureBlankLine(out)
    }

    private fun renderTable(table: Element, out: StringBuilder) {
        // Telegram has no table support — flatten to "cell | cell\n" rows so the data is
        // at least readable. Header rows get bolded.
        ensureBlankLine(out)
        for (row in table.select("tr")) {
            val cells = row.children().filter {
                val t = it.tagName().lowercase()
                t == "td" || t == "th"
            }
            if (cells.isEmpty()) continue
            val isHeader = cells.any { it.tagName().equals("th", ignoreCase = true) }
            cells.forEachIndexed { i, cell ->
                if (i > 0) out.append(" | ")
                if (isHeader) out.append("<b>")
                for (c in cell.childNodes()) renderNode(c, out)
                if (isHeader) out.append("</b>")
            }
            out.append('\n')
        }
        ensureBlankLine(out)
    }

    private fun ensureBlankLine(out: StringBuilder) {
        if (out.isEmpty()) return
        if (out.endsWith("\n\n")) return
        if (out.endsWith('\n')) out.append('\n') else out.append("\n\n")
    }

    /**
     * Collapse runs of >2 newlines only in segments outside <pre>…</pre>. A global regex over
     * the final HTML would also destroy intentional blank lines inside code blocks.
     */
    private fun collapseBlankLinesOutsidePre(html: String): String {
        if (html.length < 3 || !html.contains("\n\n\n")) return html
        val out = StringBuilder(html.length)
        var index = 0
        while (index < html.length) {
            val preStart = html.indexOf("<pre", index, ignoreCase = true)
            if (preStart < 0) {
                out.append(collapseNewlines(html.substring(index)))
                break
            }
            out.append(collapseNewlines(html.substring(index, preStart)))
            val openEnd = html.indexOf('>', preStart)
            if (openEnd < 0) {
                out.append(html.substring(preStart))
                break
            }
            val closeStart = html.indexOf("</pre>", openEnd, ignoreCase = true)
            val preEnd = if (closeStart < 0) html.length else closeStart + "</pre>".length
            out.append(html.substring(preStart, preEnd))
            index = preEnd
        }
        return out.toString()
    }

    private fun collapseNewlines(segment: String): String =
        if (segment.contains("\n\n\n")) MULTI_NEWLINE_REGEX.replace(segment, "\n\n") else segment

    private val STRIPPED_BLOCK_TAGS = setOf(
        "p", "div", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6",
        "blockquote", "pre", "ul", "ol", "table", "section", "article", "header", "footer",
    )

    private fun appendStrippedNode(node: Node, out: StringBuilder) {
        when (node) {
            is TextNode -> out.append(node.wholeText)
            is Element -> appendStrippedElement(node, out)
            else -> for (c in node.childNodes()) appendStrippedNode(c, out)
        }
    }

    private fun appendStrippedElement(el: Element, out: StringBuilder) {
        when (val tag = el.tagName().lowercase()) {
            "br" -> out.append('\n')
            "hr" -> {
                ensureStrippedNewline(out)
                out.append("───")
                ensureStrippedNewline(out)
            }
            "img" -> {
                val alt = el.attr("alt").ifBlank { el.attr("title") }.ifBlank { "image" }
                out.append("[image: ").append(alt).append("]")
            }
            "tr" -> {
                ensureStrippedNewline(out)
                val cells = el.children().filter {
                    val t = it.tagName().lowercase()
                    t == "td" || t == "th"
                }
                cells.forEachIndexed { idx, cell ->
                    if (idx > 0) out.append(" | ")
                    for (c in cell.childNodes()) appendStrippedNode(c, out)
                }
                ensureStrippedNewline(out)
            }
            in STRIPPED_BLOCK_TAGS -> {
                val isPre = tag == "pre"
                if (!isPre) ensureStrippedNewline(out)
                for (c in el.childNodes()) appendStrippedNode(c, out)
                ensureStrippedNewline(out)
            }
            else -> for (c in el.childNodes()) appendStrippedNode(c, out)
        }
    }

    private fun ensureStrippedNewline(out: StringBuilder) {
        if (out.isNotEmpty() && !out.endsWith('\n')) out.append('\n')
    }

    /** HTML-escape text content for Telegram (only the three chars that matter). */
    fun escape(s: String): String {
        if (s.isEmpty()) return s
        val sb = StringBuilder(s.length)
        for (ch in s) when (ch) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            else -> sb.append(ch)
        }
        return sb.toString()
    }

    /** Stricter escape for attribute values (adds quote escaping). */
    private fun escapeAttr(s: String): String {
        if (s.isEmpty()) return s
        val sb = StringBuilder(s.length)
        for (ch in s) when (ch) {
            '&' -> sb.append("&amp;")
            '<' -> sb.append("&lt;")
            '>' -> sb.append("&gt;")
            '"' -> sb.append("&quot;")
            else -> sb.append(ch)
        }
        return sb.toString()
    }
}
