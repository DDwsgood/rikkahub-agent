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

private fun continuesDeltaFrom(last: StreamChunk?, chunk: StreamChunk): Boolean = when (chunk) {
    is StreamChunk.TextDelta -> last is StreamChunk.TextDelta && last.id == chunk.id
    is StreamChunk.ReasoningDelta -> last is StreamChunk.ReasoningDelta && last.id == chunk.id &&
        last.reasoningType == chunk.reasoningType
    is StreamChunk.ToolCallDelta -> last is StreamChunk.ToolCallDelta && last.id == chunk.id
    is StreamChunk.ServerToolInputDelta -> last is StreamChunk.ServerToolInputDelta && last.id == chunk.id
    else -> false
}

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
        pending = continuesDeltaFrom(last, chunk) && nowMs() < deadline
        if (!pending) {
            publish()
            deadline = nowMs() + 50L
        }
    }
}

/**
 * Same ordering/tick contract as [collectStreamUpdates], but delivers every provider chunk
 * received during one frame window to [mergeBatch] together. This lets the caller coalesce
 * adjacent deltas and copy the updated message once per tick instead of once per wire delta,
 * while still flushing received-but-unpublished fragments before a provider error or cancellation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun Flow<StreamChunk>.collectStreamBatchedUpdates(
    mergeBatch: (List<StreamChunk>) -> Unit,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    epoch: () -> Long = { 0L },
    publish: suspend () -> Unit,
) = supervisorScope {
    val events = this@collectStreamBatchedUpdates.buffer(0).produceIn(this)
    var deadline = 0L
    var pending = false
    var previous: StreamChunk? = null
    val pendingChunks = ArrayList<StreamChunk>()
    var pendingEpoch = epoch()

    fun applyPending() {
        if (pendingChunks.isEmpty()) return
        // An upstream retry reset the stream handler/messages: chunks buffered from the failed
        // attempt must not leak into the retry attempt.
        if (pendingEpoch != epoch()) {
            pendingChunks.clear()
            return
        }
        val batch = ArrayList(pendingChunks)
        pendingChunks.clear()
        mergeBatch(batch)
    }

    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            val result = if (!pending) events.receiveCatching() else select<ChannelResult<StreamChunk>?> {
                onTimeout((deadline - nowMs()).coerceAtLeast(0L)) { null }
                events.onReceiveCatching { it }
            }
            if (result == null && nowMs() < deadline) continue
            if (result == null || result.isClosed) {
                if (pending) {
                    applyPending()
                    publish()
                }
                pending = false
                if (result == null) {
                    deadline = nowMs() + 50L
                    continue
                }
                result.exceptionOrNull()?.let { throw it }
                break
            }
            val chunk = result.getOrThrow()
            val currentEpoch = epoch()
            if (pendingChunks.isNotEmpty() && pendingEpoch != currentEpoch) {
                pendingChunks.clear()
            }
            pendingEpoch = currentEpoch
            pendingChunks.add(chunk)
            val last = previous
            previous = chunk
            pending = continuesDeltaFrom(last, chunk) && nowMs() < deadline
            if (!pending) {
                applyPending()
                publish()
                deadline = nowMs() + 50L
            }
        }
    } finally {
        // Stop/cancellation still retains every chunk received before the coroutine ended.
        applyPending()
    }
}
