package me.rerere.rikkahub.service

/**
 * Split [s] into pieces no longer than [n] code units, preferring natural break
 * points and never slicing through a UTF-16 surrogate pair.
 *
 * Cut preference (highest to lowest):
 *  1. Last "\n\n" paragraph break inside the trailing window of [n].
 *  2. Last single "\n" newline inside the trailing window.
 *  3. Hard `n`, walked back by 1 if it would land between a high surrogate at
 *     `n - 1` and its low surrogate at `n` — without this, multi-byte emoji get
 *     sliced (current chunk ends with an orphaned high surrogate, next chunk
 *     starts with a dangling low surrogate, both render as tofu boxes).
 *
 * Fenced code blocks (``` or ~~~) that cross a chunk boundary are split into
 * independently-valid markdown chunks: the current chunk is closed with the fence
 * marker and the next chunk is prefixed with the original opening fence line (including
 * its language info string). When an opening line/marker is too long to fit inside [n],
 * the reopened fence degrades to the marker alone or plain chunks rather than exceeding
 * the requested cap.
 *
 * Internal so the unit test in `:app`'s test source set can exercise it directly
 * — the production caller is `TelegramBotService.chunk`, which is a thin wrapper.
 */
internal fun chunkForTelegram(s: String, n: Int): List<String> {
    if (n <= 0) return listOf(s)
    if (s.length <= n) return listOf(s)
    val out = mutableListOf<String>()
    var rem = s
    var openFence: MarkdownFenceSpec? = null
    var atLineStart = true
    val decorateFences = n >= MIN_FENCE_DECORATION_WIDTH
    while (rem.isNotEmpty()) {
        var prefix = ""
        var activeOpenFence = if (decorateFences) openFence else null
        if (decorateFences && activeOpenFence != null) {
            val minCut = minimalSafeCut(rem)
            val fullPrefix = activeOpenFence.openLine + "\n"
            val markerPrefix = activeOpenFence.marker + "\n"
            val maxClose = activeOpenFence.marker.length + 1
            when {
                canFitOverhead(fullPrefix.length, maxClose, minCut, n) -> prefix = fullPrefix
                canFitOverhead(markerPrefix.length, maxClose, minCut, n) -> prefix = markerPrefix
                else -> {
                    // Decoration cannot fit inside n: degrade to plain chunks.
                    activeOpenFence = null
                    openFence = null
                }
            }
        }
        if (!decorateFences) {
            activeOpenFence = null
            openFence = null
        }

        val budget = (n - prefix.length).coerceAtLeast(1)
        var rawCut = chooseChunkCut(rem, budget)
        var nextState = if (decorateFences) {
            scanFenceState(activeOpenFence, atLineStart, rem.substring(0, rawCut))
        } else {
            FenceScanState(open = null, atLineStart = false)
        }
        var closeSuffix = if (decorateFences) {
            fenceClosingSuffixForBudget(nextState.open, rem.substring(0, rawCut), n)
        } else {
            ""
        }
        if (decorateFences && nextState.open != null && !canDecorateFence(nextState.open, n)) {
            nextState = FenceScanState(open = null, atLineStart = nextState.atLineStart)
            closeSuffix = ""
        }

        // Enforce the cap using the actual prefix/closer that will be emitted. The loop
        // always makes progress by shrinking rawCut, dropping the closer, or dropping the
        // prefix; the only permitted over-cap chunk is a single surrogate pair when n == 1.
        while (prefix.length + rawCut + closeSuffix.length > n) {
            val excess = prefix.length + rawCut + closeSuffix.length - n
            val targetBudget = (rawCut - excess).coerceAtLeast(1)
            val newCut = chooseChunkCut(rem, targetBudget)
            if (newCut < rawCut) {
                rawCut = newCut
                if (decorateFences) {
                    nextState = scanFenceState(activeOpenFence, atLineStart, rem.substring(0, rawCut))
                    closeSuffix = fenceClosingSuffixForBudget(
                        nextState.open,
                        rem.substring(0, rawCut),
                        n,
                    )
                    if (nextState.open != null && !canDecorateFence(nextState.open, n)) {
                        nextState = FenceScanState(open = null, atLineStart = nextState.atLineStart)
                        closeSuffix = ""
                    }
                }
                continue
            }
            if (closeSuffix.isNotEmpty()) {
                closeSuffix = ""
                nextState = FenceScanState(open = null, atLineStart = nextState.atLineStart)
                continue
            }
            if (prefix.isNotEmpty()) {
                prefix = ""
                if (decorateFences) {
                    nextState = scanFenceState(null, atLineStart, rem.substring(0, rawCut))
                    closeSuffix = ""
                }
                continue
            }
            // A surrogate pair cannot be split, so n == 1 yields a 2-code-unit pair chunk.
            break
        }

        val rawSegment = rem.substring(0, rawCut)
        out.add(prefix + rawSegment + closeSuffix)
        openFence = if (decorateFences) nextState.open else null
        var nextRem = rem.substring(rawCut)
        if (nextRem.isNotEmpty()) {
            if (openFence == null) {
                // n == 1 must not discard a newline when the single-character cut stopped
                // just before it; keep it as its own chunk so concatenation is lossless.
                val trimmed = if (n == 1) nextRem else nextRem.trimStart('\n')
                atLineStart = if (trimmed.length != nextRem.length) true else nextState.atLineStart
                nextRem = trimmed
            } else {
                // Inside a code fence only consume the single newline that separated the
                // split lines; preserving additional blank lines keeps code content intact.
                if (nextRem.startsWith("\n")) {
                    nextRem = nextRem.substring(1)
                    atLineStart = true
                } else {
                    atLineStart = nextState.atLineStart
                }
            }
        }
        rem = nextRem
    }
    return out
}

private const val MIN_FENCE_DECORATION_WIDTH = 9

private data class MarkdownFenceSpec(
    val marker: String,
    val openLine: String,
)

private data class FenceScanState(
    val open: MarkdownFenceSpec?,
    val atLineStart: Boolean,
)

private fun minimalSafeCut(rem: String): Int =
    if (rem.length >= 2 && rem[0].isHighSurrogate() && rem[1].isLowSurrogate()) 2 else 1

private fun canFitOverhead(prefixLength: Int, maxCloseLength: Int, minCut: Int, n: Int): Boolean =
    prefixLength + maxCloseLength + minCut <= n

private fun canDecorateFence(open: MarkdownFenceSpec?, n: Int): Boolean {
    if (open == null) return true
    // Marker-only reopen + newline, at least one content code unit, newline + close marker.
    return open.marker.length * 2 + 3 <= n
}

private fun fenceClosingSuffixForBudget(
    open: MarkdownFenceSpec?,
    rawSegment: String,
    n: Int,
): String {
    if (open == null || !canDecorateFence(open, n)) return ""
    val suffix = if (rawSegment.endsWith('\n')) open.marker else "\n" + open.marker
    return if (suffix.length <= n) suffix else ""
}

private fun parseOpeningFenceLine(line: String): MarkdownFenceSpec? {
    var indent = 0
    while (indent < line.length && indent <= 3 && line[indent] == ' ') indent++
    if (indent > 3 || indent >= line.length) return null
    val rest = line.substring(indent)
    val ch = rest[0]
    if (ch != '`' && ch != '~') return null
    val count = rest.takeWhile { it == ch }.length
    if (count < 3) return null
    if (ch == '`' && rest.substring(count).contains('`')) return null
    return MarkdownFenceSpec(
        marker = ch.toString().repeat(count),
        openLine = line.trimEnd(),
    )
}

private fun isClosingFenceLine(line: String, open: MarkdownFenceSpec): Boolean {
    var indent = 0
    while (indent < line.length && line[indent] == ' ') indent++
    if (indent > 3 || indent >= line.length) return false
    val ch = open.marker[0]
    val rest = line.substring(indent)
    val count = rest.takeWhile { it == ch }.length
    if (count < open.marker.length) return false
    // CommonMark: a closing fence may only be followed by spaces/tabs (or CR).
    return rest.substring(count).all { it == ' ' || it == '\t' || it == '\r' }
}

private fun scanFenceState(
    initialOpen: MarkdownFenceSpec?,
    initialAtLineStart: Boolean,
    text: String,
): FenceScanState {
    var open = initialOpen
    var atLineStart = initialAtLineStart
    var i = 0
    while (i < text.length) {
        if (!atLineStart) {
            val nl = text.indexOf('\n', i)
            if (nl < 0) return FenceScanState(open, false)
            atLineStart = true
            i = nl + 1
            continue
        }
        val nl = text.indexOf('\n', i)
        val lineEnd = if (nl < 0) text.length else nl
        val line = text.substring(i, lineEnd)
        if (open == null) {
            val spec = parseOpeningFenceLine(line)
            if (spec != null) open = spec
        } else if (isClosingFenceLine(line, open)) {
            open = null
        }
        if (nl < 0) return FenceScanState(open, false)
        atLineStart = true
        i = nl + 1
    }
    return FenceScanState(open, atLineStart)
}

private fun chooseChunkCut(rem: String, maxChars: Int): Int {
    if (maxChars <= 0) return 1.coerceAtMost(rem.length)
    if (rem.length <= maxChars) return rem.length
    val window = maxChars / 2
    val paraCut = if (maxChars >= 2) {
        rem.lastIndexOf("\n\n", maxChars).let { if (it > window && it + 2 <= maxChars) it + 2 else -1 }
    } else -1
    val nlCut = if (paraCut < 0) {
        rem.lastIndexOf('\n', maxChars).let { if (it > window) it else -1 }
    } else -1
    var cut = when {
        paraCut > 0 -> paraCut
        nlCut > 0 -> nlCut
        else -> maxChars
    }
    if (cut in 1 until rem.length &&
        rem[cut - 1].isHighSurrogate() &&
        rem[cut].isLowSurrogate()
    ) {
        cut -= 1
    }
    if (cut <= 0) {
        // n == 1 (or a tiny budget) and the boundary splits a surrogate pair:
        // include the whole pair rather than looping on cut=0.
        cut = if (maxChars + 1 <= rem.length &&
            rem[maxChars - 1].isHighSurrogate() &&
            rem[maxChars].isLowSurrogate()
        ) {
            maxChars + 1
        } else {
            maxChars.coerceAtLeast(1)
        }
    }
    return cut.coerceIn(1, rem.length)
}

/**
 * Truncate a streaming live-edit render to [max] code units while keeping markdown safe:
 *  - prefer a newline in the trailing window,
 *  - never cut a surrogate pair in half,
 *  - close an open code fence using line-aware detection,
 *  - append an ellipsis.
 */
internal fun truncateForTelegramLiveEdit(s: String, max: Int): String {
    if (max <= 0) return ""
    if (s.length <= max) return s
    if (max <= 6) return truncatePreservingSurrogates(s, max)
    val window = 400
    val hardCut = (max - 6).coerceAtLeast(1)
    val searchFrom = (hardCut - window).coerceAtLeast(0)
    val newlineIndex = s.lastIndexOf('\n', hardCut)
    var cut = if (newlineIndex >= searchFrom && newlineIndex > 0) newlineIndex else hardCut
    if (cut <= 0) cut = hardCut
    if (cut in 1 until s.length &&
        s[cut - 1].isHighSurrogate() &&
        s[cut].isLowSurrogate()
    ) {
        cut -= 1
    }
    if (cut <= 0) {
        cut = if (s.length >= 2 && s[0].isHighSurrogate() && s[1].isLowSurrogate()) 2 else 1
    }
    var sub = s.substring(0, cut)
    val fenceState = scanFenceState(null, true, sub)
    val open = fenceState.open
    if (open != null) {
        val closing = if (sub.endsWith('\n')) open.marker else "\n" + open.marker
        if (sub.length + closing.length + 2 <= max) {
            sub += closing
        }
    }
    val ellipsis = "\n…"
    if (sub.length + ellipsis.length > max) {
        sub = truncatePreservingSurrogates(s, (max - ellipsis.length).coerceAtLeast(1))
    }
    return sub + ellipsis
}

private fun truncatePreservingSurrogates(s: String, maxLength: Int): String {
    if (maxLength <= 0 || s.isEmpty()) return ""
    if (s.length <= maxLength) return s
    var end = maxLength
    if (end > 0 && s[end - 1].isHighSurrogate() && end < s.length && s[end].isLowSurrogate()) {
        end -= 1
    }
    return s.substring(0, end)
}
