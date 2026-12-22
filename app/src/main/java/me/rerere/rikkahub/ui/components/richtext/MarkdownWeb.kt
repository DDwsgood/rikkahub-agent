package me.rerere.rikkahub.ui.components.richtext

import android.content.Context
import androidx.compose.material3.ColorScheme
import me.rerere.rikkahub.utils.base64Encode
import me.rerere.rikkahub.utils.toCssHex
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.safety.Safelist

/**
 * Build HTML page for the fullscreen Markdown preview.
 *
 * The Markdown body is parsed and sanitized on the Kotlin side (GFM parser + Jsoup strict
 * safelist) and only the sanitized HTML is handed to the WebView. The template itself has
 * no remote CDN dependencies: Mermaid is loaded from the app's local assets through the
 * virtual asset origin, and math/syntax-highlighting degrade to plain text because no
 * local KaTeX/highlight.js bundle is shipped.
 */
fun buildMarkdownPreviewHtml(context: Context, markdown: String, colorScheme: ColorScheme): String {
    val htmlTemplate = context.assets.open("html/mark.html").bufferedReader().use { it.readText() }
    return buildMarkdownPreviewHtml(
        template = htmlTemplate,
        markdown = markdown,
        colors = MarkdownPreviewColors(
            background = colorScheme.background.toCssHex(),
            onBackground = colorScheme.onBackground.toCssHex(),
            surface = colorScheme.surface.toCssHex(),
            onSurface = colorScheme.onSurface.toCssHex(),
            surfaceVariant = colorScheme.surfaceVariant.toCssHex(),
            onSurfaceVariant = colorScheme.onSurfaceVariant.toCssHex(),
            primary = colorScheme.primary.toCssHex(),
            outline = colorScheme.outline.toCssHex(),
            outlineVariant = colorScheme.outlineVariant.toCssHex(),
        ),
    )
}

internal data class MarkdownPreviewColors(
    val background: String,
    val onBackground: String,
    val surface: String,
    val onSurface: String,
    val surfaceVariant: String,
    val onSurfaceVariant: String,
    val primary: String,
    val outline: String,
    val outlineVariant: String,
)

internal fun buildMarkdownPreviewHtml(
    template: String,
    markdown: String,
    colors: MarkdownPreviewColors,
): String {
    val renderedHtml = renderSanitizedMarkdownHtml(markdown)
    return template
        .replace("{{RENDERED_HTML_BASE64}}", renderedHtml.base64Encode())
        .replace("{{BACKGROUND_COLOR}}", colors.background)
        .replace("{{ON_BACKGROUND_COLOR}}", colors.onBackground)
        .replace("{{SURFACE_COLOR}}", colors.surface)
        .replace("{{ON_SURFACE_COLOR}}", colors.onSurface)
        .replace("{{SURFACE_VARIANT_COLOR}}", colors.surfaceVariant)
        .replace("{{ON_SURFACE_VARIANT_COLOR}}", colors.onSurfaceVariant)
        .replace("{{PRIMARY_COLOR}}", colors.primary)
        .replace("{{OUTLINE_COLOR}}", colors.outline)
        .replace("{{OUTLINE_VARIANT_COLOR}}", colors.outlineVariant)
}

private val markdownPreviewFlavour by lazy {
    GFMFlavourDescriptor(makeHttpsAutoLinks = true, useSafeLinks = true)
}

private val markdownPreviewParser by lazy { MarkdownParser(markdownPreviewFlavour) }

private val INLINE_LATEX_REGEX = Regex("""\\\((.+?)\\\)""")
private val BLOCK_LATEX_REGEX = Regex("""\\\[(.+?)\\\]""", RegexOption.DOT_MATCHES_ALL)
private val CODE_BLOCK_REGEX = Regex("```[\\s\\S]*?```|`[^`\n]*`", RegexOption.DOT_MATCHES_ALL)

private fun preprocessMarkdownPreview(content: String): String {
    val codeRanges = CODE_BLOCK_REGEX.findAll(content).map { it.range }.toList()
    fun isInCodeBlock(pos: Int) = codeRanges.any { pos in it }

    var result = INLINE_LATEX_REGEX.replace(content) { match ->
        if (isInCodeBlock(match.range.first)) match.value else "$" + match.groupValues[1] + "$"
    }
    result = BLOCK_LATEX_REGEX.replace(result) { match ->
        if (isInCodeBlock(match.range.first)) match.value else "$$" + match.groupValues[1] + "$$"
    }
    return result
}

private val markdownPreviewSafelist: Safelist = Safelist()
    .addTags(
        "h1", "h2", "h3", "h4", "h5", "h6",
        "p", "br", "hr", "blockquote", "pre", "code",
        "ul", "ol", "li",
        "strong", "em", "b", "i", "del", "s", "strike", "u",
        "a", "img",
        "table", "thead", "tbody", "tr", "th", "td",
        "span", "div", "input", "sup", "sub",
    )
    .addAttributes("a", "href", "title")
    .addAttributes("img", "src", "alt", "title")
    .addAttributes("code", "class")
    .addAttributes("pre", "class")
    .addAttributes("span", "class")
    .addAttributes("div", "class")
    .addAttributes("input", "type", "checked", "disabled")
    .preserveRelativeLinks(true)

private val SAFE_LINK_SCHEMES = setOf("http", "https", "mailto")

private fun isSafeLinkHref(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty()) return false
    val colon = value.indexOf(':')
    if (colon <= 0) return true // relative path, fragment, query
    val slash = value.indexOf('/')
    if (slash in 0 until colon) return true // path containing ':' before any scheme
    return value.substring(0, colon).lowercase() in SAFE_LINK_SCHEMES
}

private fun isSafeImageSrc(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty()) return false
    val colon = value.indexOf(':')
    if (colon <= 0) return true // relative image path
    val scheme = value.substring(0, colon).lowercase()
    return scheme == "http" || scheme == "https"
}

private val MERMAID_CODE_SELECTOR = "pre > code.language-mermaid"

internal fun renderSanitizedMarkdownHtml(markdown: String): String {
    val preprocessed = preprocessMarkdownPreview(markdown)
    val tree = markdownPreviewParser.buildMarkdownTreeFromString(preprocessed)
    val rawHtml = HtmlGenerator(preprocessed, tree, markdownPreviewFlavour).generateHtml()
    val outputSettings = Document.OutputSettings().prettyPrint(false)
    val cleaned = Jsoup.clean(rawHtml, "", markdownPreviewSafelist, outputSettings)

    val document = Jsoup.parseBodyFragment(cleaned)
    document.outputSettings().prettyPrint(false)

    document.select("a[href]").forEach { element ->
        if (!isSafeLinkHref(element.attr("href"))) {
            element.removeAttr("href")
        }
    }
    document.select("img[src]").forEach { element ->
        if (!isSafeImageSrc(element.attr("src"))) {
            element.removeAttr("src")
        }
    }
    document.select(MERMAID_CODE_SELECTOR).forEach { codeElement ->
        val pre = codeElement.parent() ?: return@forEach
        val mermaidDiv: Element = Element("div")
            .addClass("mermaid")
            .text(codeElement.wholeText().trim())
        pre.replaceWith(mermaidDiv)
    }

    return document.body().html()
}
