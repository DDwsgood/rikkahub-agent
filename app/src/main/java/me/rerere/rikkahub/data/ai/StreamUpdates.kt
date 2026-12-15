package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import me.rerere.ai.ui.StreamChunk

/** Keep every provider event in order. Only publishing an already merged snapshot is optional.
 * A deadline (not debounce) also publishes the last fragment when the socket goes quiet. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun Flow<StreamChunk>.collectStreamUpdates(
    merge: (StreamChunk) -> Unit,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    publish: suspend () -> Unit,
) = supervisorScope {
    // Do not add a second backlog of unmerged provider events when the user presses Stop.
    val events = this@collectStreamUpdates.buffer(0).produceIn(this)
    var deadline = 0L
    var pending = false
    var previous: StreamChunk? = null
    while (true) {
        currentCoroutineContext().ensureActive()
        val result = if (!pending) events.receiveCatching() else select<ChannelResult<StreamChunk>?> {
            onTimeout((deadline - nowMs()).coerceAtLeast(0L)) { null }
            events.onReceiveCatching { it }
        }
        // A timer is a wake-up, not the clock. Only the monotonic deadline permits a timed flush.
        if (result == null && nowMs() < deadline) continue
        if (result == null || result.isClosed) {
            if (pending) publish()
            pending = false
            if (result == null) {
                deadline = nowMs() + 50L
                continue
            }
            result.exceptionOrNull()?.let { throw it }
            break
        }
        val chunk = result.getOrThrow()
        merge(chunk)
        val last = previous
        previous = chunk
        val continuation = when (chunk) {
            is StreamChunk.TextDelta -> last is StreamChunk.TextDelta && last.id == chunk.id
            is StreamChunk.ReasoningDelta -> last is StreamChunk.ReasoningDelta && last.id == chunk.id &&
                last.reasoningType == chunk.reasoningType
            is StreamChunk.ToolCallDelta -> last is StreamChunk.ToolCallDelta && last.id == chunk.id
            is StreamChunk.ServerToolInputDelta -> last is StreamChunk.ServerToolInputDelta && last.id == chunk.id
            else -> false
        }
        pending = continuation && nowMs() < deadline
        if (!pending) {
            publish()
            deadline = nowMs() + 50L
        }
    }
}
