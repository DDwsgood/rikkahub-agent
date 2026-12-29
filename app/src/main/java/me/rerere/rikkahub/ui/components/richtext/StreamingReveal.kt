package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.text.TextLayoutResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal val LocalStreamingReveal = compositionLocalOf { false }
internal val LocalRevealColumn = compositionLocalOf<Int?> { null }

private const val FADE_MS = 170f
private const val STAGGER_MS = 25f
private val easeOut = CubicBezierEasing(0f, 0f, .58f, 1f)

internal enum class RevealUnit { Phrase, Line, Cell }
internal data class RevealRange(val start: Int, val end: Int, val at: Float)

// Work in rendered UTF-16 offsets, never in Markdown source offsets. A token arriving in
// several deltas keeps its original start time. Bound the queue even for a whole pasted page.
internal class RevealTimeline(private val unit: RevealUnit) {
    private var previous = ""
    private val active = mutableListOf<RevealRange>()

    fun update(text: String, now: Float): List<RevealRange> {
        active.removeAll { now - it.at >= FADE_MS }
        if (text == previous) return active.toList()
        val old = previous
        previous = text
        var offset = if (text.startsWith(old)) old.length else old.commonPrefixWith(text).length
        // A sliding reasoning preview discards its oldest characters.
        if (offset == 0 && old.isNotEmpty() && text.length == old.length) {
            val shift = old.indexOf(text.take(32), startIndex = 1)
            if (shift > 0 && old.regionMatches(shift, text, 0, old.length - shift)) {
                offset = old.length - shift
                active.clear()
            }
        }
        active.removeAll { it.end > offset }
        if (offset == text.length) return active.toList()
        val last = active.lastOrNull()
        if (last != null && last.end == offset && now - last.at < STAGGER_MS &&
            (unit == RevealUnit.Cell || unit == RevealUnit.Line && text[offset - 1] != '\n' ||
                unit == RevealUnit.Phrase && last.end - last.start < 4)
        ) {
            active.removeAt(active.lastIndex)
            offset = last.start
        }
        var at = if (last != null && offset == last.start) last.at else maxOf(now, (last?.at ?: -STAGGER_MS) + STAGGER_MS)
        while (offset < text.length) {
            val end = when {
                at >= now + 175f || unit == RevealUnit.Cell -> text.length
                unit == RevealUnit.Line -> text.indexOf('\n', offset).let { if (it < 0) text.length else it + 1 }
                else -> phraseEnd(text, offset)
            }
            val tail = active.lastOrNull()
            if (tail != null && tail.at >= now + 175f) {
                active[active.lastIndex] = tail.copy(end = text.length)
                break
            }
            active += RevealRange(offset, end, at)
            offset = end
            at += STAGGER_MS
        }
        return active.toList()
    }

    private fun phraseEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i].isWhitespace()) i++
        if (i == text.length) return i
        val word = i
        val cjk = text[i] in '\u3040'..'\u9fff' || text[i] in '\uac00'..'\ud7af'
        while (i < text.length && !text[i].isWhitespace()) {
            if (cjk && i - word >= 3 || !cjk && i > word && text[i] in '\u3040'..'\u9fff') break
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp < 0x10000 && cp.toChar() in "，。！？；：、,!?;") break
        }
        return i
    }
}

/** Only redraw the active text block. The original styled text, links and layout stay intact. */
internal class StreamingReveal(private val scope: CoroutineScope, unit: RevealUnit, column: Int?) {
    private val timeline = RevealTimeline(unit)
    // Stagger cells that arrive together. A later edit to an existing cell has no extra delay.
    private var clock = -(column ?: 0).coerceIn(0, 7) * STAGGER_MS
    private var animation: Job? = null
    private val paint = Paint()
    private var masks by mutableStateOf(emptyList<Pair<RevealRange, androidx.compose.ui.graphics.Path>>())
    private var frame by mutableStateOf(clock)

    val onLayout: (TextLayoutResult) -> Unit = { layout ->
        val scale = scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
        if (scale > 0f) {
            val ranges = timeline.update(layout.layoutInput.text.text, clock.coerceAtLeast(0f))
            masks = ranges.map { it to layout.getPathForRange(it.start, it.end) }
            if (ranges.isNotEmpty() && animation?.isActive != true) {
                animation = scope.launch {
                    var last = withFrameNanos { it }
                    while (masks.isNotEmpty()) {
                        val next = withFrameNanos { it }
                        clock += (next - last) / 1_000_000f / scale
                        last = next
                        frame = clock
                        if (masks.all { (range, _) -> clock >= range.at + FADE_MS }) masks = emptyList()
                    }
                }
            }
        } else masks = emptyList()
    }

    val modifier = Modifier.drawWithContent {
        val pending = masks
        if (pending.isEmpty()) {
            drawContent()
        } else {
            val canvas = drawContext.canvas
            canvas.saveLayer(Rect(Offset.Zero, size), paint)
            try {
                drawContent()
                for ((range, path) in pending) {
                    val progress = ((frame - range.at) / FADE_MS).coerceIn(0f, 1f)
                    if (progress < 1f) {
                        drawPath(path, Color.Black, alpha = 1f - easeOut.transform(progress), blendMode = BlendMode.DstOut)
                    }
                }
            } finally {
                canvas.restore()
            }
        }
    }
}

@Composable
internal fun rememberStreamingReveal(
    unit: RevealUnit = if (LocalRevealColumn.current != null) RevealUnit.Cell else RevealUnit.Phrase,
    enabled: Boolean = LocalStreamingReveal.current,
): StreamingReveal? {
    if (!enabled) return null
    val scope = rememberCoroutineScope()
    val column = LocalRevealColumn.current
    return remember(scope, unit, column) { StreamingReveal(scope, unit, column) }
}
