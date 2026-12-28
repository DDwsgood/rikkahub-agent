package me.rerere.ai.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.finishReasoning
import kotlin.time.Clock

/**
 * Run a generation request over the provider's streaming API and collect it into the same
 * aggregate shape as [Provider.generateText].
 *
 * Auxiliary tasks (title/suggestion/compaction/OCR/translation), the buffered non-UI chat
 * mode, and Codex's compatibility `generateText` path only need the final message, but the
 * transport should still be streaming: streaming is the common denominator across providers
 * (some endpoints, such as the Codex Responses backend, only speak SSE) and shares the
 * streaming decoders' error/cancellation handling.
 */
suspend fun <T : ProviderSetting> Provider<T>.generateTextFromStream(
    providerSetting: T,
    messages: List<UIMessage>,
    params: TextGenerationParams,
): TextGenerationResult = streamText(providerSetting, messages, params)
    .collectTextGenerationResult(params.model)

/**
 * Collect a provider stream into a finalized [TextGenerationResult]: text/reasoning/tool/image
 * deltas are merged by [StreamChunkHandler], usage chunks are folded onto the message, and the
 * terminal [StreamChunk.Finish] supplies id/model/finishReason. Exceptions and cancellation
 * from the flow propagate unchanged so callers keep their existing retry/timeout semantics.
 *
 * If a provider closes the flow without a Finish chunk (or with an empty stream), the partial
 * message is still finalized with a timestamp so callers never see an unterminated thinking
 * block.
 */
suspend fun Flow<StreamChunk>.collectTextGenerationResult(model: Model): TextGenerationResult {
    var collected = listOf(
        UIMessage(
            modelId = model.id,
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
        )
    )
    val handler = StreamChunkHandler(model)
    var finish: StreamChunk.Finish? = null

    collect { chunk ->
        if (chunk is StreamChunk.Finish) finish = chunk
        collected = handler.handle(collected, chunk)
    }

    val rawMessage = collected.last()
    val finalized = if (rawMessage.finishedAt == null) {
        rawMessage.copy(
            finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        )
    } else {
        rawMessage
    }.finishReasoning()

    return TextGenerationResult(
        id = finish?.responseId ?: "",
        model = finish?.model ?: model.modelId,
        message = finalized,
        finishReason = finish?.finishReason,
        usage = finalized.usage,
    )
}
