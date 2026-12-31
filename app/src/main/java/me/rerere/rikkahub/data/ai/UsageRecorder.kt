package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity

enum class UsageSource { CHAT, WORKER, COMPRESSION, TITLE, SUGGESTION, TRANSLATION, MEMORY, OCR, CONNECTION_TEST }

data class UsageTag(
    val source: UsageSource,
    val channel: String = "APP",
    val taskId: String? = null,
    val runId: String? = null,
)

internal fun usageTag(source: UsageSource, session: TaskSession?, origin: String): UsageTag? {
    if (session?.sessionKind == SessionKind.SCRATCHPAD) return null
    val task = session?.takeIf { it.sessionKind == SessionKind.TASK }
    val channel = task?.triggerSource?.takeUnless { it == TaskTriggerSource.USER_DISPATCH }?.name ?: origin
    return UsageTag(
        if (task != null && source == UsageSource.CHAT) UsageSource.WORKER else source,
        channel, task?.conversationId?.toString(), task?.agentRunId,
    )
}

/** One row per provider attempt. A missing usage frame is unknown, not zero. */
class UsageRecorder(
    private val scope: CoroutineScope,
    private val insert: suspend (UsageRecordEntity) -> Unit,
) {
    fun <T : ProviderSetting> wrap(provider: Provider<T>, tag: UsageTag?): Provider<T> {
        if (tag == null) return provider
        return object : Provider<T> by provider {
            private fun record(params: TextGenerationParams, usage: TokenUsage?) {
                val row = UsageRecordEntity(
                    createdAt = System.currentTimeMillis(), source = tag.source.name, channel = tag.channel,
                    modelId = params.model.id.toString(), modelName = params.model.modelId,
                    taskId = tag.taskId, runId = tag.runId, promptTokens = usage?.promptTokens,
                    completionTokens = usage?.completionTokens, cachedTokens = usage?.cachedTokens,
                )
                scope.launch {
                    try {
                        insert(row)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        android.util.Log.w("UsageRecorder", "Could not save usage")
                    }
                }
            }

            override suspend fun generateText(
                providerSetting: T, messages: List<UIMessage>, params: TextGenerationParams,
            ): TextGenerationResult {
                var usage: TokenUsage? = null
                try {
                    return provider.generateText(providerSetting, messages, params).also { usage = it.usage }
                } finally {
                    record(params, usage)
                }
            }

            override suspend fun streamText(
                providerSetting: T, messages: List<UIMessage>, params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                var usage: TokenUsage? = null
                try {
                    provider.streamText(providerSetting, messages, params).collect { chunk ->
                        if (chunk is StreamChunk.Usage) usage = usage.merge(chunk.usage)
                        emit(chunk)
                    }
                } finally {
                    record(params, usage)
                }
            }
        }
    }
}
