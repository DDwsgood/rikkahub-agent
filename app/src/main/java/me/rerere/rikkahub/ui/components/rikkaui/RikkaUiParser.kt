package me.rerere.rikkahub.ui.components.rikkaui

/**
 * Format detector and streaming-safe scanner for native declarative `rikka-ui`.
 *
 * - Never throws on malformed or partial input.
 * - Preserves standard Markdown (including LaTeX, citations, regular code fences, and tables)
 *   outside declarative elements so RikkaHub's native Markdown renderer draws them verbatim.
 * - Detects legacy HTML/CSS/JS `rikka-ui` payloads so historical conversations keep rendering
 *   seamlessly through the sandboxed WebView fallback.
 */
internal object RikkaUiFormatDetector {
    private val LEGACY_HTML_REGEX = Regex(
        """<!doctype\b|<(?:html|body|head|style|script|figure|figcaption|main|${RikkaUiTags.HTML_TAGS.joinToString("|")})(?=[\s/>])|class\s*=\s*["']w-|document\.getElementById|querySelector\s*\(""",
        RegexOption.IGNORE_CASE,
    )

    // A plain HTML button/progress is ambiguous. Only promote it with native syntax or
    // inside a surface already identified by another marker.
    private val unambiguous = (RikkaUiTags.ALL_COMPONENTS - setOf("Button", "Progress")).joinToString("|")
    private val STRONG_MARKER_REGEX = Regex(
        """<(?i:state|derive|define|query|timer|card|grid|grid-item|row|box|$unambiguous)(?=[\s/>])|<(?:Button|Progress)(?=[\s/>])|<(?i:button|progress)\s[^<>]*?(?:on:click|onClick|(?:bind:)?value)\s*=\s*\{|\{#(?:if|each)\b""",
    )
    private val OTHER_MARKER_REGEX = Regex(
        """<(?:divider|spacer|list-item)\b|\{@const\b|<badge(?:\s[^>]*)?>[\s\S]*?</badge>|<badge\b[^>]*\b(?:icon|color|variant|tone)\s*=|<list(?:\s[^>]*)?>[\s\S]*?</list>|<list\b[^>]*\bmarker\s*=|<title(?:\s[^>]*)?>[^<\n]{1,120}</title>|<icon\b[^>]*\bname\s*=|<svg\b[^>]*\bviewBox\s*=|<text(?:\s[^>]*)?>[^<]+</text>|<image\b[^>]*\b(?:src|ref)\s*=""",
        RegexOption.IGNORE_CASE,
    )

    private val HTML_DOCUMENT_GUARD_REGEX = Regex(
        """<!doctype\b|<(?:html|head|body)(?=[\s/>])""",
        RegexOption.IGNORE_CASE,
    )

    private val RIKKA_FENCE_REGEX = Regex(
        """^[ \t]*(`{3,}|~{3,})(rikka-ui|rikka-iui|iui)[ \t]*\n([\s\S]*?)(?:\n[ \t]*\1[ \t]*(?=\n|$)|$)""",
        setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE),
    )

    /** True when [body] is a legacy HTML/CSS/JS `rikka-ui` widget rather than declarative `rikka-ui`. */
    fun isLegacyHtmlWidget(body: String?): Boolean {
        val trimmed = body?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val hasHtml = LEGACY_HTML_REGEX.containsMatchIn(trimmed)
        if (!hasHtml) return false
        return HTML_DOCUMENT_GUARD_REGEX.containsMatchIn(trimmed) || !STRONG_MARKER_REGEX.containsMatchIn(trimmed)
    }

    /**
     * Fast check: whether an assistant message contains new declarative `rikka-ui` markup
     * (ignoring regular non-rikka-ui code fences and inline code spans).
     */
    fun isDeclarativeRikkaUi(source: String?): Boolean {
        val text = source.orEmpty()
        if (text.isEmpty()) return false
        // Check fenced rikka-ui / rikka-iui / iui blocks first.
        for (m in RIKKA_FENCE_REGEX.findAll(text)) {
            val body = m.groupValues[3]
            if (!isLegacyHtmlWidget(body) && body.isNotBlank()) return true
        }
        // Strip all fenced code blocks & inline code spans before scanning for bare declarative tags.
        val stripped = stripCodeRegions(text)
        if (!STRONG_MARKER_REGEX.containsMatchIn(stripped) && !OTHER_MARKER_REGEX.containsMatchIn(stripped)) return false
        if (HTML_DOCUMENT_GUARD_REGEX.containsMatchIn(stripped) && isLegacyHtmlWidget(stripped)) return false
        return true
    }

    private fun stripCodeRegions(src: String): String {
        val sb = StringBuilder(src.length)
        var i = 0
        val n = src.length
        while (i < n) {
            val ch = src[i]
            if ((ch == '`' || ch == '~') && atLineStart(src, i)) {
                var run = i
                while (run < n && src[run] == ch) run++
                val len = run - i
                if (len >= 3) {
                    val closePattern = Regex("""\n[ \t]*${Regex.escape(ch.toString())}{$len,}[ \t]*(?=\n|$)""")
                    val m = closePattern.find(src, run)
                    i = if (m != null) m.range.last + 1 else n
                    sb.append('\n')
                    continue
                }
            }
            if (ch == '`') {
                var run = i
                while (run < n && src[run] == '`') run++
                val len = run - i
                var j = run
                var closed = -1
                while (j < n) {
                    val next = src.indexOf('`', j)
                    if (next < 0) break
                    var c = next
                    while (c < n && src[c] == '`') c++
                    if (src.substring(run, next).contains("\n\n")) break
                    if (c - next == len) {
                        closed = c
                        break
                    }
                    j = c
                }
                if (closed >= 0) {
                    i = closed
                    sb.append(' ')
                    continue
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun atLineStart(src: String, pos: Int): Boolean {
        var i = pos - 1
        while (i >= 0) {
            val c = src[i]
            if (c == '\n') return true
            if (c != ' ' && c != '\t') return false
            i--
        }
        return true
    }
}

internal object RikkaUiParser {
    private val WRAPPING_FENCE = Regex("""^\s*```([a-z0-9_-]*)[ \t]*\n""", RegexOption.IGNORE_CASE)
    private val DIRECT_UNWRAP_LANGS = setOf("iui", "rikka-iui", "rikka-ui")
    private val WRAPPER_LANGS = setOf("mdx", "markdown", "md")
    private val TAG_NAME_RE = Regex("""[A-Za-z][A-Za-z0-9-]*""")
    private val CLOSE_TAG_RE = Regex("""</([A-Za-z][A-Za-z0-9-]*)\s*>""")
    private val PARTIAL_CLOSE_RE = Regex("""</[A-Za-z0-9-]*\s*$""")
    private val ATTR_NAME_RE = Regex("""[^\s=/>{}"'<]+""")
    private val UNQUOTED_VAL_RE = Regex("""[^\s>"'{}=]+""")
    private val JSX_COMMENT_RE = Regex("""\{\s*/\*[\s\S]*?\*/\s*\}""")
    private val TAG_IN_EXPR_RE = Regex("""<[A-Za-z][\w-]*[\s/>]""")
    private val CODE_IN_BRACES_RE = Regex("""=>|&&|\|\||\?\?|\bnew\s+[A-Z]|[A-Za-z_$][\w$]*\s*\(|[A-Za-z_$][\w$]*\.[A-Za-z_$]""")
    private const val MAX_HELD_EXPR = 1200

    data class PreparedSource(val text: String, val lineOffset: Int)

    fun prepare(source: String?): PreparedSource {
        val safe = source.orEmpty()
        val clean = safe.replace("\r\n", "\n").replace("\r", "\n").replace("\uE000", "").replace("\uE001", "")
        val unwrapped = unwrapOuterFence(clean)
        val opening = if (unwrapped == clean) "" else WRAPPING_FENCE.find(clean)?.value.orEmpty()
        val offset = opening.count { it == '\n' }
        return PreparedSource(unwrapped, offset)
    }

    private fun unwrapOuterFence(src: String): String {
        val m = WRAPPING_FENCE.find(src) ?: return src
        val lang = m.groupValues[1].lowercase()
        val body = src.substring(m.range.last + 1)
        if (lang in DIRECT_UNWRAP_LANGS) {
            // Only unwrap a fence surrounding the entire message.
            val close = Regex("""(?m)^[ \t]*`{3,}[ \t]*$""").find(body)
            if (close != null && body.substring(close.range.last + 1).isNotBlank()) return src
            val candidate = body.replace(Regex("""\n```\s*$"""), "\n")
            if (!RikkaUiFormatDetector.isLegacyHtmlWidget(candidate)) return candidate
            return src
        }
        if (lang !in WRAPPER_LANGS) return src
        val fences = Regex("""^[ \t]*```""", RegexOption.MULTILINE).findAll(body).count()
        if (fences == 1 && Regex("""\n```\s*$""").containsMatchIn(body)) {
            return body.replace(Regex("""\n```\s*$"""), "\n")
        }
        return src
    }

    fun parse(source: String?, streaming: Boolean = false): RikkaDoc {
        val prepared = prepare(source)
        return Scanner(prepared.text, streaming).parse()
    }

    fun locate(source: String, pos: Int): Pair<Int, Int> {
        var line = 1
        var col = 1
        val end = pos.coerceIn(0, source.length)
        for (i in 0 until end) {
            if (source[i] == '\n') {
                line++
                col = 1
            } else {
                col++
            }
        }
        return line to col
    }

    private enum class FrameKind { ROOT, ELEMENT, IF, EACH }

    private data class Frame(val kind: FrameKind, val name: String, val inSvg: Boolean)

    private sealed interface ContentEnd {
        data object Eof : ContentEnd
        data object Close : ContentEnd
        data object Outer : ContentEnd
        data class Else(val header: String, val pos: Int) : ContentEnd
    }

    private class Scanner(
        private val src: String,
        private val streaming: Boolean,
        private val sourceOffset: Int = 0,
        private val templates: MutableSet<String> = mutableSetOf(),
    ) {
        private var pos = 0
        private var end = src.length
        private var complete = true
        private var svgDepth = 0
        private val frames = ArrayDeque<Frame>()
        private val normalizedComponents = mutableSetOf<String>()
        val diagnostics = mutableListOf<RikkaDiagnostic>()

        fun parse(): RikkaDoc {
            val root = Frame(FrameKind.ROOT, "#root", inSvg = false)
            frames.addLast(root)
            val (items, _) = parseContent(root)
            frames.removeLast()
            // A forward definition can disambiguate <Card> (or even a void <Icon>) after use.
            if (normalizedComponents.any { it in templates }) {
                return Scanner(src, streaming, sourceOffset, templates).parse()
            }
            return RikkaDoc(
                children = coalesceNodes(items, isRoot = true),
                diagnostics = diagnostics.toList(),
                complete = complete,
                streaming = streaming,
            )
        }

        private fun report(sev: DiagnosticSeverity, code: String, msg: String, at: Int) {
            diagnostics.add(RikkaDiagnostic(sev, code, msg, at))
        }

        private fun hold(at: Int) {
            end = at
            pos = at
            complete = false
        }

        private fun hasOuter(kind: FrameKind, name: String? = null): Boolean {
            for (i in frames.size - 2 downTo 0) {
                val f = frames[i]
                if (f.kind == kind && (name == null || f.name == name)) return true
            }
            return false
        }

        private fun tagName(raw: String): String {
            if (svgDepth > 0) return if (raw.equals("svg", ignoreCase = true)) "svg" else raw
            if (raw in templates) return raw
            val name = RikkaUiTags.canonicalName(raw)
            if (name != raw && RikkaUiTags.isComponentName(raw)) normalizedComponents.add(raw)
            return name
        }

        private fun isTagName(name: String): Boolean {
            if (svgDepth > 0) {
                return name in RikkaUiTags.SVG_TAGS ||
                    name in RikkaUiTags.SVG_ONLY_NAMES ||
                    RikkaUiTags.isComponentName(name) ||
                    name in RikkaUiTags.BLOCKED_TAGS
            }
            return RikkaUiTags.isKnownTag(name)
        }

        private fun looksLikeTag(name: String, after: Int): Boolean {
            if (!Regex("""^[a-z][a-z0-9-]*$""").matches(name)) return false
            val rest = src.substring(after, minOf(end, after + 400))
            if (Regex("""^\s*/?>|^\s+[A-Za-z_:][\w:.-]*=[^<\n]*>""").containsMatchIn(rest)) return true
            return Regex("""^(?:\s+[A-Za-z_:][\w:.-]*)+\s*>""").containsMatchIn(rest) &&
                src.indexOf("</$name>", after) >= 0
        }

        private fun atLineStart(at: Int): Boolean {
            var i = at - 1
            while (i >= 0) {
                val c = src[i]
                if (c == '\n') return true
                if (c != ' ' && c != '\t') return false
                i--
            }
            return true
        }

        private fun parseContent(frame: Frame): Pair<List<RikkaNode>, ContentEnd> {
            val items = mutableListOf<RikkaNode>()
            if (frames.size > 80) {
                report(DiagnosticSeverity.ERROR, "nesting-limit", "Too many nested elements", pos)
                hold(pos)
                return items to ContentEnd.Eof
            }
            val textBuf = StringBuilder()
            var textStart = pos

            fun flushText() {
                if (textBuf.isNotEmpty()) {
                    val s = textBuf.toString()
                    if (frame.inSvg) {
                        items.add(RikkaNode.Text(decodeEntities(s)))
                    } else {
                        items.add(RikkaNode.Markdown(s, textStart))
                    }
                    textBuf.clear()
                }
                textStart = pos
            }

            while (pos < end) {
                val ch = src[pos]
                if (!frame.inSvg && (ch == '$' || ch == '\\')) {
                    val mathEnd = mathEndAt(pos)
                    if (mathEnd != null) {
                        if (textBuf.isEmpty()) textStart = pos
                        textBuf.append(src, pos, mathEnd)
                        pos = mathEnd
                        continue
                    }
                }
                if (ch == '\\') {
                    val next = if (pos + 1 < end) src[pos + 1] else '\u0000'
                    if (next == '{' || next == '}' || next == '<') {
                        if (textBuf.isEmpty()) textStart = pos
                        textBuf.append(next)
                        pos += 2
                    } else {
                        if (textBuf.isEmpty()) textStart = pos
                        textBuf.append(ch)
                        pos++
                    }
                    continue
                }

                if ((ch == '`' || ch == '~') && !frame.inSvg) {
                    val handled = readCodeOrEmbeddedRikkaFence(ch, ::flushText, items, textBuf, { textStart = pos })
                    if (handled) continue
                }

                if (ch == '<') {
                    // HTML comment
                    if (src.startsWith("<!--", pos)) {
                        val close = src.indexOf("-->", pos + 4)
                        if (close < 0 || close >= end) {
                            if (streaming) hold(pos) else pos = end
                        } else {
                            pos = close + 3
                        }
                        continue
                    }

                    // Closing tag
                    if (pos + 1 < end && src[pos + 1] == '/') {
                        val closing = CLOSE_TAG_RE.matchAt(src, pos)
                        if (closing != null && closing.range.last + 1 <= end) {
                            val name = tagName(closing.groupValues[1])
                            if (!isTagName(name) && !RikkaUiTags.isKnownTag(name)) {
                                if (textBuf.isEmpty()) textStart = pos
                                textBuf.append('<')
                                pos++
                                continue
                            }
                            if (frame.kind == FrameKind.ELEMENT && frame.name == name) {
                                pos = closing.range.last + 1
                                flushText()
                                return items to ContentEnd.Close
                            }
                            if (hasOuter(FrameKind.ELEMENT, name)) {
                                flushText()
                                return items to ContentEnd.Outer
                            }
                            if (name !in RikkaUiTags.VOID_TAGS) {
                                report(DiagnosticSeverity.WARNING, "stray-close", "</$name> has no matching opening tag", pos)
                            }
                            pos = closing.range.last + 1
                            continue
                        }
                        if (streaming && PARTIAL_CLOSE_RE.matchesAt(src, pos)) {
                            hold(pos)
                            continue
                        }
                        if (textBuf.isEmpty()) textStart = pos
                        textBuf.append('<')
                        pos++
                        continue
                    }

                    // Opening tag
                    val named = TAG_NAME_RE.matchAt(src, pos + 1)
                    if (named == null) {
                        if (streaming && pos == end - 1) hold(pos)
                        else {
                            if (textBuf.isEmpty()) textStart = pos
                            textBuf.append('<')
                            pos++
                        }
                        continue
                    }
                    val name = tagName(named.value)
                    val after = named.range.last + 1
                    if (after >= end) {
                        if (streaming) hold(pos)
                        else {
                            if (textBuf.isEmpty()) textStart = pos
                            textBuf.append('<')
                            pos++
                        }
                        continue
                    }
                    val next = src[after]
                    if (!frame.inSvg && name.lowercase() in RikkaUiTags.LEGACY_LAYER1_TAGS &&
                        (next.isWhitespace() || next == '/' || next == '>')
                    ) {
                        val blockEnd = legacyBlockEnd(name, after)
                        if (blockEnd != null) {
                            flushText()
                            items.add(RikkaNode.LegacyBlock(src.substring(pos, blockEnd)))
                            pos = blockEnd
                            continue
                        }
                        if (streaming) {
                            hold(pos)
                            continue
                        }
                    }
                    if (!isTagName(name) || !(next.isWhitespace() || next == '/' || next == '>')) {
                        if ((next.isWhitespace() || next == '/' || next == '>') && looksLikeTag(name, after)) {
                            report(
                                DiagnosticSeverity.WARNING,
                                "unknown-tag",
                                "<$name> is not a tag the language has, so it is shown as text",
                                pos,
                            )
                        }
                        if (textBuf.isEmpty()) textStart = pos
                        textBuf.append('<')
                        pos++
                        continue
                    }
                    val tagStart = pos
                    pos = after
                    val node = parseElement(name, tagStart)
                    if (node != null) {
                        flushText()
                        items.add(node)
                    }
                    continue
                }

                if (ch == '{') {
                    val jsxComment = JSX_COMMENT_RE.matchAt(src, pos)
                    if (jsxComment != null && jsxComment.range.last + 1 <= end) {
                        pos = jsxComment.range.last + 1
                        continue
                    }
                    val close = RikkaUiExpr.findClosingBrace(src, pos)
                    if (close < 0 || close >= end) {
                        val rest = src.substring(pos, end)
                        if (streaming && rest.length < MAX_HELD_EXPR && !rest.contains("\n\n")) {
                            hold(pos)
                        } else {
                            if (textBuf.isEmpty()) textStart = pos
                            textBuf.append('{')
                            pos++
                        }
                        continue
                    }
                    val inner = src.substring(pos + 1, close).trim()
                    val head = Regex("""^[#:/@][a-z]*""").find(inner)?.value
                    when (head) {
                        "#if", "#each" -> {
                            val at = pos
                            pos = close + 1
                            val node = if (head == "#if") parseIf(inner.substring(3), at) else parseEach(inner.substring(5), at)
                            if (node != null) {
                                flushText()
                                items.add(node)
                            }
                            continue
                        }
                        ":else" -> {
                            if (frame.kind == FrameKind.IF || frame.kind == FrameKind.EACH) {
                                val at = pos
                                pos = close + 1
                                flushText()
                                return items to ContentEnd.Else(inner.substring(5).trim(), at)
                            }
                            if (hasOuter(FrameKind.IF) || hasOuter(FrameKind.EACH)) {
                                flushText()
                                return items to ContentEnd.Outer
                            }
                            report(DiagnosticSeverity.WARNING, "stray-close", "{:else} outside of {#if} or {#each}", pos)
                            pos = close + 1
                            continue
                        }
                        "/if", "/each" -> {
                            val targetKind = if (head == "/if") FrameKind.IF else FrameKind.EACH
                            if (frame.kind == targetKind) {
                                pos = close + 1
                                flushText()
                                return items to ContentEnd.Close
                            }
                            if (hasOuter(targetKind)) {
                                flushText()
                                return items to ContentEnd.Outer
                            }
                            report(DiagnosticSeverity.WARNING, "stray-close", "{$head} has no matching {#${head.drop(1)}}", pos)
                            pos = close + 1
                            continue
                        }
                        "@const" -> {
                            val at = pos
                            pos = close + 1
                            val node = parseConst(inner.substring(6), at)
                            if (node != null) {
                                flushText()
                                items.add(node)
                            }
                            continue
                        }
                        else -> {
                            if (head != null && (head.startsWith("@") || head.startsWith("#"))) {
                                report(DiagnosticSeverity.ERROR, "unknown-block", "{$head} is not supported", pos)
                                pos = close + 1
                                continue
                            }
                        }
                    }

                    // Regular interpolation `{expr}`
                    try {
                        val expr = RikkaUiExpr.parseExpression(inner)
                        flushText()
                        items.add(RikkaNode.ExprNode(expr, inner, pos))
                        pos = close + 1
                    } catch (e: ExprSyntaxError) {
                        if (TAG_IN_EXPR_RE.containsMatchIn(inner)) {
                            report(
                                DiagnosticSeverity.ERROR,
                                "tags-in-expression",
                                "Tags can't be written inside {…}: use {#if}…{/if} or {#each}…{/each}",
                                pos,
                            )
                        } else if (CODE_IN_BRACES_RE.containsMatchIn(inner)) {
                            report(DiagnosticSeverity.ERROR, "bad-expression", "${e.message} in {${clip(inner)}}", pos)
                        }
                        if (textBuf.isEmpty()) textStart = pos
                        textBuf.append('{')
                        pos++
                    }
                    continue
                }

                if (textBuf.isEmpty()) textStart = pos
                textBuf.append(ch)
                pos++
            }

            flushText()
            return items to ContentEnd.Eof
        }

        /** Preserve TeX groups verbatim, including a partial formula at the end of a stream. */
        private fun mathEndAt(start: Int): Int? {
            val close = when {
                src.startsWith("\\(", start) -> "\\)"
                src.startsWith("\\[", start) -> "\\]"
                src[start] != '$' || (start > 0 && src[start - 1] == '\\') -> return null
                src.startsWith("$$", start) -> "$$"
                start + 1 >= end || src[start + 1].isWhitespace() -> return null
                else -> "$"
            }
            var i = start + close.length
            var hasBackslash = false
            while (i < end) {
                // A currency prefix such as <text>${price}</text> must not absorb a sibling.
                if (src.startsWith("</", i)) return null
                if (src.startsWith(close, i) && i + close.length <= end) {
                    if (close == "$" && (src[i - 1].isWhitespace() || src.getOrNull(i + 1)?.isDigit() == true)) {
                        return null
                    }
                    return i + close.length
                }
                if (close == "$" && src[i] == '\n') break
                if (src[i] == '\\') {
                    hasBackslash = true
                    i++
                }
                i++
            }
            if (streaming && i >= end) {
                // Streaming currency like `$19 and {tax}` (digit right after `$`, no TeX command)
                // must not swallow the trailing interpolation on the same line.
                if (close == "$" && src.getOrNull(start + 1)?.isDigit() == true && !hasBackslash) {
                    return null
                }
                return end
            }
            return null
        }

        private fun legacyBlockEnd(name: String, after: Int): Int? {
            val openEnd = src.indexOf('>', after).takeIf { it in after until end } ?: return null
            if (src[openEnd - 1] == '/') return openEnd + 1
            val close = "</$name>"
            val closeAt = src.indexOf(close, openEnd + 1, ignoreCase = true)
            if (name.equals("link-card", true) || name.equals("video-card", true)) {
                if (closeAt < 0 || src.substring(openEnd + 1, closeAt).isNotBlank()) return openEnd + 1
            }
            return (closeAt + close.length).takeIf { closeAt >= 0 && it <= end }
        }

        private fun readCodeOrEmbeddedRikkaFence(
            ch: Char,
            flushText: () -> Unit,
            items: MutableList<RikkaNode>,
            textBuf: StringBuilder,
            markStart: () -> Unit,
        ): Boolean {
            val start = pos
            var run = start
            while (run < end && src[run] == ch) run++
            val len = run - start
            if (len >= 3 && atLineStart(start)) {
                val nl = src.indexOf('\n', run)
                val info = if (nl in run until end) src.substring(run, nl).trim().lowercase() else ""
                val closeRe = Regex("""\n[ \t]*${Regex.escape(ch.toString())}{$len,}[ \t]*(?=\n|$)""")
                val closeMatch = closeRe.find(src, run)
                val validClose = closeMatch?.takeIf { it.range.last + 1 <= end }
                val fenceClosed = validClose != null
                val bodyStart = if (nl in run until end) nl + 1 else end
                val bodyEnd = validClose?.range?.first ?: end
                val body = if (bodyEnd > bodyStart) src.substring(bodyStart, bodyEnd) else ""
                pos = if (validClose != null) validClose.range.last + 1 else end

                val langWord = info.substringBefore(' ')
                if (langWord == "rikka-ui" || langWord == "rikka-iui" || langWord == "iui") {
                    flushText()
                    if (RikkaUiFormatDetector.isLegacyHtmlWidget(body)) {
                        items.add(RikkaNode.LegacyHtmlWidget(body, complete = fenceClosed || !streaming))
                    } else if (body.isNotBlank()) {
                        val sub = Scanner(body, streaming && !fenceClosed, sourceOffset + bodyStart, templates).parse()
                        items.addAll(sub.children)
                        diagnostics.addAll(sub.diagnostics)
                    }
                    return true
                }
                if (textBuf.isEmpty()) markStart()
                textBuf.append(src.substring(start, pos))
                return true
            }
            if (ch == '`') {
                var i = run
                while (i < end) {
                    val next = src.indexOf('`', i)
                    if (next < 0 || next >= end) break
                    var close = next
                    while (close < end && src[close] == '`') close++
                    if (src.substring(run, next).contains("\n\n")) break
                    if (close - next == len) {
                        if (textBuf.isEmpty()) markStart()
                        textBuf.append(src.substring(start, close))
                        pos = close
                        return true
                    }
                    i = close
                }
            }
            if (textBuf.isEmpty()) markStart()
            textBuf.append(src.substring(start, run))
            pos = run
            return true
        }

        private fun parseElement(name: String, start: Int): RikkaNode? {
            val parsed = parseAttrs(start)
            if (parsed == null) {
                if (streaming) hold(start)
                else {
                    report(DiagnosticSeverity.ERROR, "unclosed-tag", "<$name> is never closed with \">\"", start)
                    pos = end
                }
                return null
            }
            val (attrs, selfClosing) = parsed
            if (name == "define" && svgDepth == 0) {
                val template = (attrs.firstOrNull { it.name == "name" }?.value as? RikkaAttrValue.Static)?.value as? String
                if (template != null && RikkaUiTags.isComponentName(template)) templates.add(template)
            }

            if (name in RikkaUiTags.BLOCKED_TAGS) {
                report(DiagnosticSeverity.WARNING, "blocked-tag", "<$name> is not allowed and was removed", start)
                if (!selfClosing) {
                    val close = src.indexOf("</$name", pos, ignoreCase = true)
                    val finish = if (close < 0) -1 else src.indexOf('>', close)
                    if (finish < 0 || finish >= end) {
                        if (streaming) complete = false
                        pos = end
                    } else {
                        pos = finish + 1
                    }
                }
                return null
            }

            // Artifact reference bridge `<artifact id="art_xxx" />`
            if (name == "artifact" && svgDepth == 0) {
                val idAttr = attrs.firstOrNull { it.name.equals("id", ignoreCase = true) }?.value
                val id = (idAttr as? RikkaAttrValue.Static)?.value?.toString()?.trim().orEmpty()
                if (!selfClosing) {
                    var p = pos
                    while (p < end && src[p].isWhitespace()) p++
                    if (src.startsWith("</artifact>", p, ignoreCase = true)) {
                        pos = p + "</artifact>".length
                    }
                }
                if (id.isNotEmpty()) return RikkaNode.ArtifactRef(id)
                return null
            }

            val inSvg = name == "svg" || svgDepth > 0
            if (selfClosing || (name in RikkaUiTags.VOID_TAGS && !inSvg)) {
                return RikkaNode.ElementNode(
                    name = name,
                    attrs = attrs,
                    children = emptyList(),
                    origin = NodeOrigin.TAG,
                    svg = inSvg,
                    pos = sourceOffset + start,
                    closed = true,
                    endExclusive = sourceOffset + pos,
                )
            }

            if (name == "style" || (name == "pre" && !inSvg)) {
                val close = src.indexOf("</$name", pos, ignoreCase = true)
                val finish = if (close < 0) -1 else src.indexOf('>', close)
                val closed: Boolean
                val rawBody: String
                if (finish < 0 || finish >= end) {
                    rawBody = src.substring(pos, end)
                    closed = false
                    pos = end
                    if (!streaming) report(DiagnosticSeverity.WARNING, "unclosed-element", "<$name> is never closed", start)
                } else {
                    rawBody = src.substring(pos, close)
                    closed = true
                    pos = finish + 1
                }
                return RikkaNode.ElementNode(
                    name = name,
                    attrs = attrs,
                    children = listOf(RikkaNode.Text(rawBody)),
                    origin = NodeOrigin.TAG,
                    svg = inSvg,
                    pos = sourceOffset + start,
                    closed = closed,
                    endExclusive = sourceOffset + pos,
                )
            }

            if (name == "svg") svgDepth++
            val frame = Frame(FrameKind.ELEMENT, name, inSvg = svgDepth > 0)
            frames.addLast(frame)
            val (items, endType) = parseContent(frame)
            frames.removeLast()
            if (name == "svg") svgDepth--
            val closed = endType == ContentEnd.Close
            if (!closed && !streaming) {
                report(DiagnosticSeverity.WARNING, "unclosed-element", "<$name> is never closed", start)
            }
            return RikkaNode.ElementNode(
                name = name,
                attrs = attrs,
                children = coalesceNodes(items, isRoot = false),
                origin = NodeOrigin.TAG,
                svg = inSvg,
                pos = sourceOffset + start,
                closed = closed,
                endExclusive = sourceOffset + pos,
            )
        }

        private fun parseAttrs(tagStart: Int): Pair<List<RikkaAttr>, Boolean>? {
            val attrs = mutableListOf<RikkaAttr>()
            while (true) {
                while (pos < end && src[pos].isWhitespace()) pos++
                if (pos >= end) return null
                val ch = src[pos]
                if (ch == '>') {
                    pos++
                    return attrs to false
                }
                if (ch == '/') {
                    if (pos + 1 < end && src[pos + 1] == '>') {
                        pos += 2
                        return attrs to true
                    }
                    if (pos + 1 >= end) return null
                    pos++
                    continue
                }
                if (ch == '{') {
                    val close = RikkaUiExpr.findClosingBrace(src, pos)
                    if (close < 0 || close >= end) return null
                    val inner = src.substring(pos + 1, close).trim()
                    val at = pos
                    pos = close + 1
                    val isSpread = inner.startsWith("...")
                    val expr = parseAttrExpr(if (isSpread) inner.substring(3) else inner, at) ?: continue
                    if (isSpread) {
                        attrs.add(RikkaAttr("...", RikkaAttrValue.ExprVal(expr, inner)))
                    } else if (expr is RikkaExpr.Ident) {
                        attrs.add(RikkaAttr(expr.name, RikkaAttrValue.ExprVal(expr, inner)))
                    } else {
                        report(DiagnosticSeverity.ERROR, "bad-expression", "{$inner} needs an attribute name", at)
                    }
                    continue
                }
                val named = ATTR_NAME_RE.matchAt(src, pos)
                if (named == null || named.range.last + 1 > end) {
                    if (ch == '<') {
                        report(DiagnosticSeverity.ERROR, "unclosed-tag", "Tag is missing its closing \">\"", tagStart)
                        return attrs to false
                    }
                    pos++
                    continue
                }
                val attrName = named.value
                pos += attrName.length
                if (pos >= end) return null
                if (src[pos] != '=') {
                    attrs.add(RikkaAttr(attrName, RikkaAttrValue.Static(true)))
                    continue
                }
                pos++
                if (pos >= end) return null
                val first = src[pos]
                when (first) {
                    '"', '\'' -> {
                        val v = parseQuoted(first) ?: return null
                        attrs.add(RikkaAttr(attrName, v))
                    }
                    '{' -> {
                        val close = RikkaUiExpr.findClosingBrace(src, pos)
                        if (close < 0 || close >= end) return null
                        val inner = src.substring(pos + 1, close)
                        val at = pos
                        pos = close + 1
                        val expr = parseAttrExpr(inner, at)
                        if (expr != null) attrs.add(RikkaAttr(attrName, RikkaAttrValue.ExprVal(expr, inner.trim())))
                    }
                    else -> {
                        val bare = UNQUOTED_VAL_RE.matchAt(src, pos) ?: continue
                        if (bare.range.last + 1 >= end) return null
                        var value = bare.value
                        pos += value.length
                        if (value.endsWith("/") && pos < end && src[pos] == '>') {
                            value = value.dropLast(1)
                            pos--
                        }
                        attrs.add(RikkaAttr(attrName, RikkaAttrValue.Static(decodeEntities(value))))
                    }
                }
            }
        }

        private fun parseAttrExpr(inner: String, at: Int): RikkaExpr? = try {
            RikkaUiExpr.parseProgram(inner)
        } catch (e: ExprSyntaxError) {
            report(DiagnosticSeverity.ERROR, "bad-expression", "${e.message} in {${inner.trim()}}", at)
            null
        }

        /**
         * Detect a closed LaTeX math span (`$...$`, `$$...$$`, `\(...\)`, `\[...\]`) inside a
         * quoted attribute value, stopping before an unescaped closing [quote] and preserving
         * normal currency/template expressions (`"$50 and {name}"`, `"${a}/${b}"`).
         */
        private fun quotedMathEndAt(start: Int, quote: Char): Int? {
            val close = when {
                src.startsWith("\\(", start) -> "\\)"
                src.startsWith("\\[", start) -> "\\]"
                src[start] != '$' || (start > 0 && src[start - 1] == '\\') -> return null
                src.startsWith("$$", start) -> "$$"
                start + 1 >= end || src[start + 1].isWhitespace() || src[start + 1] == quote -> return null
                else -> "$"
            }
            var i = start + close.length
            while (i < end) {
                val ch = src[i]
                if (ch == quote) return null
                if (ch == '\\') {
                    if ((close == "\\)" || close == "\\]") && src.startsWith(close, i) && i + close.length <= end) {
                        return if (src.substring(start + close.length, i).isNotBlank()) i + close.length else null
                    }
                    i += 2
                    continue
                }
                if (src.startsWith(close, i) && i + close.length <= end) {
                    if (close == "$") {
                        val next = src.getOrNull(i + 1)
                        if (src[i - 1].isWhitespace() || next?.isDigit() == true || next == '{') {
                            return null
                        }
                    }
                    return if (src.substring(start + close.length, i).isNotBlank()) i + close.length else null
                }
                if (close == "$" && ch == '\n') return null
                i++
            }
            return null
        }

        private fun parseQuoted(quote: Char): RikkaAttrValue? {
            val parts = mutableListOf<TemplatePart>()
            val sb = StringBuilder()
            var i = pos + 1
            while (i < end) {
                val ch = src[i]
                if (ch == quote) {
                    pos = i + 1
                    if (parts.isEmpty()) return RikkaAttrValue.Static(decodeEntities(sb.toString()))
                    if (sb.isNotEmpty()) parts.add(TemplatePart.Lit(decodeEntities(sb.toString())))
                    return RikkaAttrValue.TemplateVal(parts)
                }
                if (ch == '$' || (ch == '\\' && i + 1 < end && (src[i + 1] == '(' || src[i + 1] == '['))) {
                    val mathEnd = quotedMathEndAt(i, quote)
                    if (mathEnd != null) {
                        // Preserve TeX `{...}` and `\{` verbatim inside math delimiters; only unescape `\"`/`\'`.
                        var k = i
                        while (k < mathEnd) {
                            if (src[k] == '\\' && k + 1 < mathEnd && src[k + 1] == quote) {
                                sb.append(quote)
                                k += 2
                            } else {
                                sb.append(src[k])
                                k++
                            }
                        }
                        i = mathEnd
                        continue
                    }
                }
                if (ch == '\\' && i + 1 < end && (src[i + 1] == '{' || src[i + 1] == quote)) {
                    sb.append(src[i + 1])
                    i += 2
                    continue
                }
                if (ch == '{') {
                    val close = RikkaUiExpr.findClosingBrace(src, i)
                    if (close in (i + 1) until end) {
                        try {
                            val expr = RikkaUiExpr.parseExpression(src.substring(i + 1, close))
                            if (sb.isNotEmpty()) {
                                parts.add(TemplatePart.Lit(decodeEntities(sb.toString())))
                                sb.clear()
                            }
                            parts.add(TemplatePart.Dyn(expr))
                            i = close + 1
                            continue
                        } catch (_: ExprSyntaxError) {
                            // keep literal brace
                        }
                    }
                }
                sb.append(ch)
                i++
            }
            return null
        }

        private fun parseIf(header: String, start: Int): RikkaNode.IfNode? {
            val branches = mutableListOf<RikkaNode.IfBranch>()
            var test: RikkaExpr? = parseCondExpr(header, start)
            var valid = test != null
            while (true) {
                val frame = Frame(FrameKind.IF, "#if", inSvg = svgDepth > 0)
                frames.addLast(frame)
                val (items, endType) = parseContent(frame)
                frames.removeLast()
                if (valid) branches.add(RikkaNode.IfBranch(test, coalesceNodes(items, isRoot = false)))
                if (endType !is ContentEnd.Else) {
                    if (endType != ContentEnd.Close && !streaming) {
                        report(DiagnosticSeverity.WARNING, "unclosed-element", "{#if} is never closed with {/if}", start)
                    }
                    break
                }
                if (endType.header.isEmpty()) {
                    test = null
                    valid = true
                } else if (endType.header.startsWith("if")) {
                    test = parseCondExpr(endType.header.substring(2), endType.pos)
                    valid = test != null
                } else {
                    report(DiagnosticSeverity.ERROR, "unknown-block", "Unknown block {:else ${endType.header}}", endType.pos)
                    valid = false
                }
            }
            return if (branches.isNotEmpty()) RikkaNode.IfNode(branches, start) else null
        }

        private fun parseCondExpr(raw: String, at: Int): RikkaExpr? = try {
            RikkaUiExpr.parseExpression(raw)
        } catch (e: ExprSyntaxError) {
            report(DiagnosticSeverity.ERROR, "bad-expression", "${e.message} in {#if ${raw.trim()}}", at)
            null
        }

        private fun parseEach(header: String, start: Int): RikkaNode.EachNode? {
            var parsed: RikkaUiExpr.EachHeader? = null
            try {
                parsed = RikkaUiExpr.parseEachHeader(header)
            } catch (e: ExprSyntaxError) {
                report(DiagnosticSeverity.ERROR, "bad-expression", "${e.message} in {#each ${header.trim()}}", start)
            }
            var bodyChildren: List<RikkaNode> = emptyList()
            var emptyChildren: List<RikkaNode>? = null
            var first = true
            while (true) {
                val frame = Frame(FrameKind.EACH, "#each", inSvg = svgDepth > 0)
                frames.addLast(frame)
                val (items, endType) = parseContent(frame)
                frames.removeLast()
                val coalesced = coalesceNodes(items, isRoot = false)
                if (first) bodyChildren = coalesced else emptyChildren = coalesced
                if (endType !is ContentEnd.Else) {
                    if (endType != ContentEnd.Close && !streaming) {
                        report(DiagnosticSeverity.WARNING, "unclosed-element", "{#each} is never closed with {/each}", start)
                    }
                    break
                }
                first = false
            }
            return parsed?.let {
                RikkaNode.EachNode(
                    list = it.list,
                    pattern = it.pattern,
                    index = it.index,
                    key = it.key,
                    children = bodyChildren,
                    empty = emptyChildren,
                    pos = start,
                )
            }
        }

        private fun parseConst(body: String, start: Int): RikkaNode.ConstNode? = try {
            val parsed = RikkaUiExpr.parseProgram("const $body")
            if (parsed is RikkaExpr.LetStmt && parsed.init != null) {
                RikkaNode.ConstNode(parsed.pattern, parsed.init, start)
            } else {
                report(DiagnosticSeverity.ERROR, "bad-expression", "{@const} needs a name and a value", start)
                null
            }
        } catch (e: ExprSyntaxError) {
            report(DiagnosticSeverity.ERROR, "bad-expression", "${e.message} in {@const ${body.trim()}}", start)
            null
        }

        private fun coalesceNodes(items: List<RikkaNode>, isRoot: Boolean): List<RikkaNode> {
            val out = mutableListOf<RikkaNode>()
            for (item in items) {
                if (item is RikkaNode.Markdown) {
                    if (item.text.isBlank()) {
                        // Preserve single inline space between inline nodes (e.g. `{a} {b}` or `<badge>A</badge> <badge>B</badge>`).
                        if (!isRoot && !item.text.contains('\n') && out.isNotEmpty()) {
                            out.add(RikkaNode.Text(" "))
                        }
                        continue
                    }
                    out.add(item)
                } else {
                    out.add(item)
                }
            }
            return out
        }

        private fun clip(s: String): String {
            val flat = s.replace(Regex("""\s+"""), " ").trim()
            return if (flat.length > 80) flat.take(77) + "…" else flat
        }

        private fun decodeEntities(s: String): String {
            if (!s.contains('&')) return s
            return s
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
        }
    }
}
