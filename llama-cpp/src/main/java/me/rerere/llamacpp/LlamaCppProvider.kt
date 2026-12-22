package me.rerere.llamacpp

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.STREAM_CHUNK_RESET_METADATA_KEY
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.ModelInstall
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "LlamaCppProvider"
private const val WORKER_JOIN_TIMEOUT_MS = 5_000L
private const val STREAMING_PARSE_ALWAYS_CHARS = 256
private const val PARTIAL_PARSE_MIN_CHARS = 32
private const val PARTIAL_PARSE_MIN_INTERVAL_NS = 60_000_000L

private val RESET_METADATA: JsonObject = buildJsonObject {
    put(STREAM_CHUNK_RESET_METADATA_KEY, JsonPrimitive(true))
}

/** Result of advancing one channel's watermark for a parse. */
private data class ChannelEmission(val reset: Boolean, val text: String)

/**
 * Maps [ChatDeltaTracker] deltas onto the append-only chunk protocol. When the tracker reports
 * a reset (re-parse reclassified or corrected text), we emit a reset-marked Start event so
 * [StreamChunkHandler] clears the existing part before appending the corrected full value.
 * That removes the stale-text/duplicate artefacts the old watermark had to trade off.
 */
private class ChannelWatermark {
    private var shown = ""

    fun advance(deltaValue: String, reset: Boolean): ChannelEmission {
        if (reset) {
            shown = deltaValue
            return ChannelEmission(reset = true, text = deltaValue)
        }
        shown += deltaValue
        return ChannelEmission(reset = false, text = deltaValue)
    }
}

class LlamaCppProvider(
    private val context: Context,
    private val runtime: LlamaCppRuntime,
    private val prefs: LocalRuntimePreferences,
) : Provider<ProviderSetting.LlamaCppLocal> {

    private val loadedPath = AtomicReference<String?>(null)
    private val loadMutex = Mutex()

    override suspend fun listModels(providerSetting: ProviderSetting.LlamaCppLocal): List<Model> {
        val hidden = runCatching { prefs.hiddenModels(LocalRuntime.LlamaCpp) }.getOrDefault(emptySet())
        return providerSetting.models.filterNot { it.modelId in hidden }
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.LlamaCppLocal,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = loadMutex.withLock {
        ensureModelReady(messages, params)
        generateFromLoadedModel(runtime, messages, params)
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.LlamaCppLocal,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        loadMutex.withLock {
            ensureModelReady(messages, params)
            emitAll(streamFromLoadedModel(runtime, messages, params))
        }
    }

    private suspend fun ensureModelReady(messages: List<UIMessage>, params: TextGenerationParams) {
        val installed = prefs.installedModels(LocalRuntime.LlamaCpp)
        val modelPath = resolveModelPath(installed, params.model.modelId)
        withContext(Dispatchers.IO) {
            ensureLoaded(
                runtime = runtime,
                loadedPath = loadedPath,
                path = modelPath,
                tools = ChatRequestMapper.toolDeclarations(params.tools),
                systemPromptBytes = systemPromptBytesOf(messages),
                availableRamBytes = readAvailableRamBytes(),
            )
        }
    }

    private fun systemPromptBytesOf(messages: List<UIMessage>): Int =
        messages
            .filter { it.role == MessageRole.SYSTEM }
            .flatMap { it.parts }
            .filterIsInstance<UIMessagePart.Text>()
            .sumOf { it.text.toByteArray(Charsets.UTF_8).size }

    private fun readAvailableRamBytes(): Long {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(info)
        return info.availMem
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = error("llama.cpp does not support image generation")

    companion object {
        private const val DEFAULT_MAX_TOKENS = 2048
        private const val CHARS_PER_TOKEN = 4

        internal fun resolveModelPath(installed: Map<String, String>, modelId: String): String {
            val path = installed[modelId]
                ?: throw IllegalStateException("Model $modelId not installed")
            if (!File(path).exists()) {
                throw IllegalStateException(
                    "Model file for \"$modelId\" is no longer present on disk ($path). " +
                        "Delete the model entry in Settings → Providers → Local · llama.cpp " +
                        "and re-download it."
                )
            }
            return path
        }

        internal suspend fun ensureLoaded(
            runtime: LlamaCppRuntime,
            loadedPath: AtomicReference<String?>,
            path: String,
            tools: List<ToolDeclaration>,
            systemPromptBytes: Int,
            availableRamBytes: Long,
        ) {
            val previousPath = loadedPath.get()
            if (previousPath != null &&
                ModelInstall.isSameModelPath(previousPath, path) &&
                runtime.replanIfLoaded(path, tools, systemPromptBytes)
            ) {
                return
            }
            // The runtime may have been unloaded externally (e.g. Settings deleteModel)
            // while loadedPath still remembered this path. Clear it and reload from disk.
            loadedPath.set(null)
            try {
                runtime.load(path, tools, systemPromptBytes, availableRamBytes)
                loadedPath.set(path)
            } catch (t: Throwable) {
                // load() prepares the replacement before releasing the resident model, so a
                // rejected/failed switch can leave the previous model loaded. Re-sync the
                // provider's cache with the runtime's authoritative state instead of leaving
                // loadedPath stale or null in a way that forces an unnecessary reload.
                loadedPath.set(runtime.loadedModelPath())
                throw t
            }
        }

        internal suspend fun generateFromLoadedModel(
            runtime: LlamaCppRuntime,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult {
            var collected = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
            val handler = StreamChunkHandler(params.model)
            streamFromLoadedModel(runtime, messages, params).collect { chunk ->
                collected = handler.handle(collected, chunk)
            }
            val message = collected.last()
            val finishReason = if (message.getTools().any { !it.isExecuted }) "tool_calls" else "stop"
            return TextGenerationResult(
                id = "llamacpp-${System.currentTimeMillis()}",
                model = params.model.modelId,
                message = message,
                finishReason = finishReason,
                usage = message.usage,
            )
        }

        internal fun streamFromLoadedModel(
            runtime: LlamaCppRuntime,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = callbackFlow {
            val streamId = "llamacpp-${System.currentTimeMillis()}"
            val textId = "$streamId-text"
            val reasoningId = "$streamId-reasoning"

            val droppedTools = runtime.droppedToolNames()
            val effectiveTools = if (droppedTools.isEmpty()) {
                params.tools
            } else {
                params.tools.filterNot { it.name in droppedTools }
            }
            val trimmedMessages = ChatRequestMapper.trimToBudget(messages, runtime.messageBudgetBytes())
            val requestJson = ChatRequestMapper.toRequestJson(
                messages = trimmedMessages,
                tools = effectiveTools,
                temperature = params.temperature,
                topP = params.topP,
                enableThinking = if (params.reasoningLevel == ReasoningLevel.OFF) false else true,
            )
            val appliedTemplateJson = runtime.applyTemplate(requestJson)
            val tracker = ChatDeltaTracker(
                reservedCallIds = messages.flatMapTo(mutableSetOf()) { message ->
                    message.getTools().map { it.toolCallId }
                },
            )
            val accumulated = StringBuilder()
            val finished = AtomicBoolean(false)
            val textWatermark = ChannelWatermark()
            val reasoningWatermark = ChannelWatermark()
            var reasoningOpen = false
            var toolCallCount = 0

            val sendDelta: (ChatDelta, Boolean) -> Boolean = { delta, _ ->
                val textEmission = textWatermark.advance(delta.textDelta, delta.textReset)
                val reasoningEmission = reasoningWatermark.advance(delta.reasoningDelta, delta.reasoningReset)
                var sentAny = false
                var allOk = true
                if (reasoningEmission.reset) {
                    sentAny = true
                    allOk = trySend(StreamChunk.ReasoningStart(reasoningId, metadata = RESET_METADATA)).isSuccess && allOk
                }
                if (reasoningEmission.text.isNotEmpty()) {
                    sentAny = true
                    reasoningOpen = true
                    allOk = trySend(StreamChunk.ReasoningDelta(reasoningId, reasoningEmission.text)).isSuccess && allOk
                } else if (reasoningOpen && textEmission.text.isNotEmpty()) {
                    reasoningOpen = false
                    allOk = trySend(StreamChunk.ReasoningEnd(reasoningId)).isSuccess && allOk
                }
                if (textEmission.reset) {
                    sentAny = true
                    allOk = trySend(StreamChunk.TextStart(textId, metadata = RESET_METADATA)).isSuccess && allOk
                }
                if (textEmission.text.isNotEmpty()) {
                    sentAny = true
                    allOk = trySend(StreamChunk.TextDelta(textId, textEmission.text)).isSuccess && allOk
                }
                delta.completedToolCalls.forEach { call ->
                    sentAny = true
                    toolCallCount += 1
                    allOk = trySend(StreamChunk.ToolCallStart(id = call.id, toolName = call.name)).isSuccess && allOk
                    allOk = trySend(StreamChunk.ToolCallDelta(id = call.id, inputDelta = call.arguments)).isSuccess && allOk
                }
                if (sentAny) allOk else !isClosedForSend
            }

            val worker = launch(Dispatchers.IO) {
                var failure: Throwable? = null
                try {
                    var lastParsedLength = 0
                    var lastParseAtNs = 0L
                    runtime.generate(appliedTemplateJson, params.maxTokens ?: DEFAULT_MAX_TOKENS) { piece ->
                        accumulated.append(piece)
                        val nowNs = System.nanoTime()
                        val shouldParse = accumulated.length < STREAMING_PARSE_ALWAYS_CHARS ||
                            accumulated.length - lastParsedLength >= PARTIAL_PARSE_MIN_CHARS ||
                            nowNs - lastParseAtNs >= PARTIAL_PARSE_MIN_INTERVAL_NS
                        if (!shouldParse) return@generate true
                        lastParsedLength = accumulated.length
                        lastParseAtNs = nowNs
                        val parsed = runtime.parse(accumulated.toString(), true, appliedTemplateJson)
                        sendDelta(tracker.consume(parsed, isPartial = true), false)
                    }

                    val finalParsed = runtime.parse(accumulated.toString(), false, appliedTemplateJson)
                    sendDelta(tracker.consume(finalParsed, isPartial = false), true)
                    val promptTokens = (requestJson.toByteArray(Charsets.UTF_8).size / CHARS_PER_TOKEN).coerceAtLeast(1)
                    val completionTokens = (accumulated.length / CHARS_PER_TOKEN).coerceAtLeast(0)
                    trySend(
                        StreamChunk.Usage(
                            TokenUsage(
                                promptTokens = promptTokens,
                                completionTokens = completionTokens,
                                totalTokens = promptTokens + completionTokens,
                            )
                        )
                    )
                    trySend(StreamChunk.Finish(finishReason = if (toolCallCount > 0) "tool_calls" else "stop"))
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    finished.set(true)
                    if (failure != null) close(failure) else close()
                }
            }

            try {
                worker.join()
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (!finished.get()) {
                    runtime.cancelGeneration()
                }
                worker.cancel()
                // Wait for the blocking native call to return and release runtime.mutex before
                // this flow completes, otherwise the next request can hit "this model is busy".
                withContext(NonCancellable) {
                    val joined = withTimeoutOrNull(WORKER_JOIN_TIMEOUT_MS) {
                        worker.join()
                        true
                    } ?: false
                    if (!joined) {
                        Log.w(TAG, "Timed out waiting for llama.cpp generation worker to stop")
                    }
                }
            }
        }

    }
}
