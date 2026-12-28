package me.rerere.ai.ui

import kotlinx.serialization.json.JsonObject

/**
 * Coalesces adjacent delta chunks that target the same streamed part.
 *
 * The provider event stream is append-only per id. Publishing/merging a burst of wire deltas
 * through [StreamChunkHandler] one by one copies the whole assistant message parts list and
 * re-concatenates the growing string for every delta. Coalescing only adjacent compatible deltas
 * preserves the exact event order and metadata override semantics while letting one frame-batched
 * update perform one message copy per contiguous run.
 */
internal fun coalesceStreamChunks(chunks: List<StreamChunk>): List<StreamChunk> {
    if (chunks.size < 2) return chunks
    val result = ArrayList<StreamChunk>(chunks.size)
    for (chunk in chunks) {
        val last = result.lastOrNull()
        val merged = when {
            last is StreamChunk.TextDelta && chunk is StreamChunk.TextDelta && last.id == chunk.id ->
                StreamChunk.TextDelta(
                    id = last.id,
                    text = last.text + chunk.text,
                    metadata = chunk.metadata ?: last.metadata,
                )

            last is StreamChunk.ReasoningDelta && chunk is StreamChunk.ReasoningDelta &&
                last.id == chunk.id && last.reasoningType == chunk.reasoningType ->
                StreamChunk.ReasoningDelta(
                    id = last.id,
                    text = last.text + chunk.text,
                    metadata = chunk.metadata ?: last.metadata,
                    reasoningType = last.reasoningType,
                )

            last is StreamChunk.ToolCallDelta && chunk is StreamChunk.ToolCallDelta && last.id == chunk.id ->
                StreamChunk.ToolCallDelta(
                    id = last.id,
                    toolNameDelta = last.toolNameDelta + chunk.toolNameDelta,
                    inputDelta = last.inputDelta + chunk.inputDelta,
                    metadata = chunk.metadata ?: last.metadata,
                )

            last is StreamChunk.ServerToolInputDelta && chunk is StreamChunk.ServerToolInputDelta &&
                last.id == chunk.id ->
                StreamChunk.ServerToolInputDelta(
                    id = last.id,
                    inputDelta = last.inputDelta + chunk.inputDelta,
                    metadata = mergeChunkMetadata(last.metadata, chunk.metadata),
                )

            last is StreamChunk.ImageDelta && chunk is StreamChunk.ImageDelta && last.id == chunk.id ->
                StreamChunk.ImageDelta(
                    id = last.id,
                    data = last.data + chunk.data,
                    metadata = chunk.metadata ?: last.metadata,
                )

            else -> null
        }
        if (merged != null) {
            result[result.lastIndex] = merged
        } else {
            result.add(chunk)
        }
    }
    return result
}

private fun mergeChunkMetadata(old: JsonObject?, new: JsonObject?): JsonObject? = when {
    old == null -> new
    new == null -> old
    else -> JsonObject(old + new)
}
