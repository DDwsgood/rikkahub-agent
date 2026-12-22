package me.rerere.locallm.litert

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Capabilities
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ToolProvider
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.locallm.AcceleratorProbe
import me.rerere.locallm.BuildConfig
import me.rerere.locallm.MemoryGuard
import me.rerere.locallm.ModelInstall
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/** Role labels used in [Turn] signatures. Kept as plain strings so [turnSignature] is a
 *  pure function the provider and the runtime can both call without sharing an enum. */
const val ROLE_USER = "user"
const val ROLE_ASSISTANT = "assistant"

/**
 * Stable, content-derived signature for one conversation turn. Used to decide whether the
 * warm [Conversation]'s KV cache can be reused (see [planTurns]). Length + hashCode keeps
 * the collision rate negligible; a collision would only cause a (correct) cold reload, never
 * wrong output.
 */
fun turnSignature(role: String, text: String): String = "$role|${text.length}|${text.hashCode()}"

/**
 * One rendered conversation turn handed from [LiteRtProvider] to [LiteRtRuntime].
 *
 * [rawText] is the turn's content WITHOUT any "User:/Assistant:" markers — when this turn is
 * the single new turn appended to a warm Conversation, [rawText] is sent as-is and the SDK's
 * chat template applies the role wrapping (the same path Gallery uses). The marker-prefixed
 * cold blob is built separately by the provider for the rebuild-from-scratch path.
 */
data class Turn(val role: String, val rawText: String) {
    val signature: String get() = turnSignature(role, rawText)
}

/**
 * One tool call the model asked for, lifted out of the SDK's `ToolCall` so callers do not
 * have to depend on litertlm types. [argumentsJson] is the arguments object serialised back
 * to a JSON string, matching the `input` field of `UIMessagePart.Tool`.
 */
data class RuntimeToolCall(val name: String, val argumentsJson: String)

/**
 * What [LiteRtRuntime.streamTurns] emits.
 *
 * The runtime disables the SDK's automatic tool calling, so a turn can end either with
 * generated text, with tool calls the host must execute, or with both. Tool calls are
 * surfaced rather than run here so the host can apply approval and the HARDLINE floor.
 */
sealed interface StreamEvent {
    /** The **cumulative** response so far, not a delta, same contract the SDK's
     *  `MessageCallback` uses. Downstream computes deltas itself. */
    data class Delta(val cumulative: String) : StreamEvent

    /** Cumulative content of the model's `thought` channel (reasoning / thinking). */
    data class Thinking(val cumulative: String) : StreamEvent

    /** Tool calls the model emitted this turn, in the order the model produced them. */
    data class ToolCalls(val calls: List<RuntimeToolCall>) : StreamEvent
}

/**
 * Outcome of [planTurns]: whether the live [Conversation]'s KV cache can be reused.
 */
sealed interface TurnPlan {
    /** Reuse the warm Conversation; send only `history[sendFromIndex]` (guaranteed exactly
     *  one new turn). The KV cache already holds every turn before [sendFromIndex]. */
    data class Warm(val sendFromIndex: Int) : TurnPlan

    /** Recreate the Conversation (clearing the KV cache) and send the full cold blob. */
    data object Cold : TurnPlan
}

/**
 * Thrown when a `.litertlm` model file is structurally broken in a way that retrying
 * with a different accelerator won't fix (e.g. corrupt tokenizer data, invalid magic
 * number, schema mismatch). Callers should treat [modelPath] as permanently unloadable,
 * report the load failure without deleting the model or its configuration.
 */
class LiteRtModelCorruptException(
    val modelPath: String,
    cause: Throwable,
) : RuntimeException(
    "LiteRT model file appears corrupt or incompatible: ${cause.message}",
    cause,
)

/**
 * Thrown when engine init fails specifically inside the vision executor — the model file
 * itself is fine, but this device's GPU vision pipeline cannot be initialised. The
 * canonical signature is an error message containing `vision_litert_compiled_model_executor`
 * (the SDK's per-modality executor that fails when `CreateSharedMemoryManager` is
 * unimplemented in the OpenGL fallback path — upstream LiteRT-LM #2292, hitting Adreno
 * 7xx + OEM ROMs that block `libvndksupport.so` discovery).
 *
 * The runtime self-recovers by retrying with `supportImage=false` (text-only) once. The
 * provider catches this and persists the per-model decision so subsequent loads skip
 * the doomed GPU vision attempt entirely. Multimodal models still load — they just
 * cannot accept images on this device.
 */
class LiteRtVisionUnavailableException(
    val modelPath: String,
    cause: Throwable,
) : RuntimeException(
    "LiteRT vision encoder failed to initialise on this device's GPU: ${cause.message}",
    cause,
)

internal enum class EngineReusePlan {
    REUSE_WARM_CONVERSATION,
    RECREATE_CONVERSATION,
    COLD_LOAD,
}

/**
 * Pure reuse decision used by [LiteRtRuntime.ensureLoaded]. Keeping this separate makes the
 * MemoryGuard ordering testable: only [EngineReusePlan.COLD_LOAD] allocates a new native
 * engine; warm reuse and conversation-only rebuilds keep the existing engine.
 */
internal fun planEngineReuse(
    hasLoadedModel: Boolean,
    engineKeyMatches: Boolean,
    conversationKeyMatches: Boolean,
): EngineReusePlan = when {
    hasLoadedModel && engineKeyMatches && conversationKeyMatches -> EngineReusePlan.REUSE_WARM_CONVERSATION
    hasLoadedModel && engineKeyMatches -> EngineReusePlan.RECREATE_CONVERSATION
    else -> EngineReusePlan.COLD_LOAD
}

/**
 * Applies [MemoryGuard] only to cold loads. Loading a model consumes memory, so after the
 * first load the device's remaining available RAM often falls below the guard threshold;
 * re-checking it on warm reuse (or a conversation-only rebuild on the same engine) would
 * falsely refuse to continue an already-loaded conversation.
 */
internal fun memoryDecisionForLoad(
    plan: EngineReusePlan,
    modelFileBytes: Long,
    availMemBytes: Long,
): MemoryGuard.Decision =
    if (plan == EngineReusePlan.COLD_LOAD) {
        MemoryGuard.decide(modelFileBytes, availMemBytes)
    } else {
        MemoryGuard.Decision.Ok
    }

/**
 * Small seam over the LiteRT-LM SDK's final [Engine]/[Conversation] classes. The runtime's
 * load / swap / rebuild state machine stays in Kotlin, so wrapping only the native handle
 * operations lets JVM unit tests exercise failure and rollback paths without loading the
 * native library.
 */
internal interface LiteRtNativeSdk {
    fun supportsSpeculativeDecoding(modelPath: String): Boolean
    fun createEngine(config: EngineConfig): LiteRtEngineHandle
}

internal interface LiteRtEngineHandle {
    fun initialize()
    fun createConversation(config: ConversationConfig): LiteRtConversationHandle
    fun close()
}

internal interface LiteRtConversationHandle {
    fun sendMessageAsync(
        contents: Contents,
        callback: MessageCallback,
        extra: Map<String, Any>,
    )

    fun cancelProcess()
    fun close()
}

private object RealLiteRtSdk : LiteRtNativeSdk {
    override fun supportsSpeculativeDecoding(modelPath: String): Boolean =
        Capabilities(modelPath).use { it.hasSpeculativeDecodingSupport() }

    override fun createEngine(config: EngineConfig): LiteRtEngineHandle =
        SdkLiteRtEngine(Engine(config))
}

private class SdkLiteRtEngine(private val engine: Engine) : LiteRtEngineHandle {
    override fun initialize() = engine.initialize()
    override fun createConversation(config: ConversationConfig): LiteRtConversationHandle =
        SdkLiteRtConversation(engine.createConversation(config))
    override fun close() = engine.close()
}

private class SdkLiteRtConversation(
    private val conversation: Conversation,
) : LiteRtConversationHandle {
    override fun sendMessageAsync(
        contents: Contents,
        callback: MessageCallback,
        extra: Map<String, Any>,
    ) {
        conversation.sendMessageAsync(contents, callback, extra)
    }

    override fun cancelProcess() = conversation.cancelProcess()
    override fun close() = conversation.close()
}

/**
 * Wraps Google's LiteRT-LM runtime (`com.google.ai.edge.litertlm:litertlm-android`, version
 * pinned in the version catalog) for on-device inference of `.litertlm` model files.
 *
 * # Why this rewrite (vs. the simpler v22A original)
 *
 * The original implementation made three SDK-misuse mistakes Gallery's
 * `LlmChatModelHelper` does NOT make. Each was silently broken on production devices:
 *
 *   1. **Skipped `engine.initialize()`.** `Engine(config)` returns a partially-constructed
 *      handle; only `initialize()` actually loads tokenizer, KV cache, and weights into the
 *      backend.
 *   2. **Did not pass `EngineConfig.maxNumTokens`.** The SDK falls back to an internal default
 *      (~16) when `maxNumTokens` is null, so users saw "I" then nothing.
 *   3. **Inlined the system prompt as `User: …\nAssistant: …` plain text.** The LiteRT-LM
 *      runtime ships per-model chat templates; without `systemInstruction` going through the
 *      template engine, Qwen2.5 (and any chat-tuned model) emits gibberish.
 *
 * # KV-cache reuse across turns (the perf rewrite)
 *
 * The original recreated the [Conversation] on every [ensureLoaded] call, so every turn
 * re-prefilled the ENTIRE conversation history from a cold KV cache — turn N paid for
 * turns 1..N every time. Gallery instead keeps ONE Conversation alive and sends only the
 * new user message each turn, so the KV cache stays warm and each turn prefills only its
 * own new tokens.
 *
 * This runtime now does the same. The Conversation is kept across turns when the
 * (model, accelerator, sampler, system instruction) tuple is unchanged. [streamTurns]
 * compares the caller's full turn list against [LoadedModel.processed] (the signatures the
 * live Conversation has already consumed): a clean single-turn append reuses the warm KV
 * cache; anything else (a new chat, an edited/regenerated turn, a tool round-trip, a config
 * change) falls back to recreating the Conversation and re-sending the full history. The
 * cold path is always correct — the warm path is purely an optimisation, and a signature
 * mismatch can only cost a cold reload, never produce wrong output.
 *
 * # Concurrency
 *
 * A single [mutex] serialises all access. The mutex is held for the full duration of each
 * inference, so [LoadedModel.processed] is only ever touched by one coroutine at a time.
 */
class LiteRtRuntime private constructor(
    private val context: Context?,
    private val sdk: LiteRtNativeSdk,
    private val availableMemoryBytes: () -> Long,
) {
    constructor(context: Context) : this(
        context = context,
        sdk = RealLiteRtSdk,
        availableMemoryBytes = { MemoryGuard.availableMemoryBytes(context.applicationContext) },
    )

    /** JVM-test seam; fake SDK implementations must not require Android framework state. */
    internal constructor(
        sdk: LiteRtNativeSdk,
        availableMemoryBytes: () -> Long,
    ) : this(context = null, sdk = sdk, availableMemoryBytes = availableMemoryBytes)

    private fun requireContext(): Context =
        context ?: error("LiteRtRuntime Android Context is unavailable")

    private val mutex = Mutex()
    /** Serialises conversation/engine pointer access and native cancel/close calls so
     *  stop() cannot race closeIfLoaded()/idle teardown (without blocking on the long mutex). */
    private val conversationGuard = Any()
    @Volatile
    private var loaded: LoadedModel? = null

    /**
     * In-session fallback accelerator. If the preferred/probed accelerator failed and we
     * successfully fell back to CPU, remember that result for the rest of this session so
     * subsequent loads skip the GPU-init attempt. Resets on app restart (acceptable for v1).
     */
    @Volatile private var sessionFallbackAccelerator: String? = null

    // ---- Durable accelerator-crash guard ----
    //
    // A GPU delegate that faults takes the whole process down with it. No exception ever
    // reaches Kotlin, so neither [sessionFallbackAccelerator] nor the CPU retry in
    // [ensureLoaded] gets a chance to run, and the next launch walks straight back into
    // the same crash. The only thing that outlives a SIGSEGV is a file: arm a marker
    // before handing a non-CPU backend to the native engine, disarm it once the model has
    // actually produced a token, and force CPU while a marker is still standing.
    //
    // Keyed on the SDK version so a runtime upgrade that fixes a device re-enables its GPU
    // instead of leaving it blacklisted forever.

    private val crashMarkers by lazy {
        requireContext().getSharedPreferences("litert_accel_crash", Context.MODE_PRIVATE)
    }

    private fun crashMarkerKey(modelPath: String, accel: String): String =
        "${BuildConfig.LITERTLM_SDK_VERSION}|$accel|${File(modelPath).name}"

    private fun armCrashMarker(modelPath: String, accel: String): String? {
        if (accel == "CPU") return null
        val key = crashMarkerKey(modelPath, accel)
        // commit(), not apply(): a native fault can easily beat an async write to disk.
        crashMarkers.edit().putBoolean(key, true).commit()
        return key
    }

    /** Removes exactly [key]; never clears an unrelated (e.g. prior-process GPU) marker
     *  when the current engine is a CPU fallback. */
    private fun disarmCrashMarker(key: String?) {
        if (key == null) return
        crashMarkers.edit().remove(key).commit()
    }

    private fun crashedPreviously(modelPath: String, accel: String): Boolean =
        accel != "CPU" && crashMarkers.getBoolean(crashMarkerKey(modelPath, accel), false)

    /** Last-known telemetry from [streamTurns]. Read by [LiteRtProvider] after each stream
     *  completes so the rolling perf samples can be persisted. Cleared on engine teardown. */
    @Volatile
    var lastTelemetry: StreamTelemetry? = null
        private set

    /**
     * Per-stream timing + token counts. `prefillTps` = input tokens / time from
     * `sendMessageAsync` to first `onMessage`; `decodeTps` = output tokens / time from
     * first onMessage to onDone. Token counts are character-based estimates (cumulative
     * String.length divided by ~4 chars/token) because the SDK does not surface a per-call
     * tokenizer counter — accurate within ~10% for English text, less for CJK.
     */
    data class StreamTelemetry(
        val prefillMs: Long,
        val decodeMs: Long,
        val inputCharCount: Int,
        val outputCharCount: Int,
        val specDecodingEngaged: Boolean,
    ) {
        val prefillTps: Double = if (prefillMs > 0)
            (inputCharCount.toDouble() / CHARS_PER_TOKEN) * 1000.0 / prefillMs else 0.0
        val decodeTps: Double = if (decodeMs > 0)
            (outputCharCount.toDouble() / CHARS_PER_TOKEN) * 1000.0 / decodeMs else 0.0

        companion object {
            /** Conservative estimate. Underestimates speed for English (true rate ~3.5
             *  chars/token) and overestimates for CJK (~1.5 chars/token), but consistent
             *  enough for relative speed comparisons across runs on the same model. */
            const val CHARS_PER_TOKEN: Int = 4
        }
    }

    // ---- Idle teardown ----
    //
    // The Engine + Conversation pin ~2-4 GB of native heap for the loaded model.
    // Keeping them warm is great for response latency on consecutive turns but expensive
    // for an app the user has wandered away from. After [idleTeardownDelayMs] of no
    // [streamTurns] activity, close the engine. Next request re-loads cold (10-60 s on
    // CPU). Configurable per-runtime via [setIdleTeardownDelayMs]; pass 0 to disable.

    @Volatile
    private var idleTeardownDelayMs: Long = TimeUnit.MINUTES.toMillis(15)

    @Volatile
    private var idleTeardownJob: kotlinx.coroutines.Job? = null

    private val idleScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
    )

    /** Set the idle window. 0 disables the watchdog (engine stays warm until manually
     *  closed). Negative values are clamped to 0. Honored on the next idle event. */
    fun setIdleTeardownDelayMs(ms: Long) {
        idleTeardownDelayMs = ms.coerceAtLeast(0L)
        // If a teardown was scheduled with the old delay, re-arm with the new one.
        armIdleTeardown()
    }

    /** Cancel any pending teardown and schedule a fresh one at the current delay. Called
     *  from the streamTurns finally so a new turn always resets the clock. */
    private fun armIdleTeardown() {
        idleTeardownJob?.cancel()
        val delay = idleTeardownDelayMs
        if (delay <= 0L || loaded == null) return
        idleTeardownJob = idleScope.launch {
            kotlinx.coroutines.delay(delay)
            mutex.withLock {
                synchronized(conversationGuard) {
                    val current = loaded ?: return@withLock
                    val sinceLastUseMs = android.os.SystemClock.elapsedRealtime() - current.lastUseAtMs
                    if (sinceLastUseMs >= delay) {
                        android.util.Log.i(
                            "LiteRtRuntime",
                            "armIdleTeardown: idle ${sinceLastUseMs}ms >= ${delay}ms; closing engine",
                        )
                        disarmCrashMarker(current.armedCrashMarkerKey)
                        try { current.conversation.close() } catch (_: Throwable) {}
                        try { current.engine.close() } catch (_: Throwable) {}
                        loaded = null
                        lastTelemetry = null
                    }
                }
            }
        }
    }

    /**
     * Snapshot of every config bit that requires Engine teardown. The Engine is the
     * expensive resource (cold-load 10-60s); changing any of these forces a full reload.
     */
    private data class EngineKey(
        val modelPath: String,
        val accelerator: String,
        val maxNumTokens: Int,
        val supportImage: Boolean,
        val supportAudio: Boolean,
        val speculativeDecoding: Boolean,
        /** Per-model vision-backend choice. Mirrors Gallery's `ConfigKeys.VISION_ACCELERATOR`
         *  field. "gpu" / "cpu" / "npu". Default "gpu" matches Gallery's default; null
         *  is reserved for non-multimodal models where supportImage is also false. */
        val visionAccelerator: String,
    )

    /**
     * Snapshot of every config bit that requires only Conversation recreation (cheap) — NOT
     * an Engine reload. When this is unchanged the warm Conversation (and its KV cache) is
     * kept across [ensureLoaded] calls.
     */
    private data class ConversationKey(
        val systemInstructionText: String?,
        val constrainedDecoding: Boolean,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
        /** Stable fingerprint of the declared tool names + schemas. Changing tools must
         *  rebuild the Conversation (otherwise the warm conversation keeps stale schema). */
        val toolsFingerprint: String,
    )

    /** Everything needed to (re)build a [Conversation] for the cold path without re-deriving
     *  it from scattered call parameters. */
    private data class ConversationSpec(
        val systemInstruction: Contents?,
        val tools: List<ToolProvider>,
        val constrainedDecoding: Boolean,
        val topK: Int,
        val topP: Double,
        val temperature: Double,
    )

    private class LoadedModel(
        val engineKey: EngineKey,
        var conversationKey: ConversationKey,
        var conversationSpec: ConversationSpec,
        val engine: LiteRtEngineHandle,
        var conversation: LiteRtConversationHandle,
        /** Captured from `Capabilities.hasSpeculativeDecodingSupport()` at engine build
         *  time. Persisted so we can surface it on warm-reuse paths too. */
        val fileSupportsSpeculativeDecoding: Boolean,
        /** True iff [engineKey.speculativeDecoding] was true at engine.initialize() time.
         *  Surfaced by [LoadOutcome.speculativeDecodingEngaged]. */
        val speculativeDecodingEngaged: Boolean,
        /** Signatures of the turns the live Conversation's KV cache currently holds, in
         *  order — the caller-supplied history turns plus one synthetic assistant turn for
         *  the response generated last. Cleared whenever the Conversation is recreated. */
        val processed: MutableList<String> = mutableListOf(),
        /** Monotonic timestamp of the last [streamTurns] invocation. The idle-teardown
         *  watchdog ([armIdleTeardown]) uses this to decide whether to close the engine. */
        @Volatile var lastUseAtMs: Long = android.os.SystemClock.elapsedRealtime(),
        /** Crash marker key owned by this engine instance (null for CPU engines). */
        var armedCrashMarkerKey: String? = null,
        /** Identifies the currently active callback generation; stale native callbacks
         *  from a cancelled turn must not mutate processed state or close a newer turn. */
        var activeTurnToken: Any? = null,
        /** Set when a cancelled native generation did not confirm completion before the
         *  bounded wait; the next turn recreates the Conversation before reuse. */
        var needsColdRecreate: Boolean = false,
    )

    /**
     * Inspect a raw engine throwable and re-wrap it as [LiteRtModelCorruptException] if the
     * error message indicates a structural file problem that won't be fixed by switching
     * accelerators or retrying. Returns the original throwable unchanged for transient /
     * hardware errors so the GPU→CPU fallback still works.
     */
    private fun classifyEngineError(modelPath: String, t: Throwable): Throwable {
        // Walk the cause chain — the SDK's native exception is typically the innermost
        // cause; surrounding wrappers add their own (less specific) messages.
        val msg = generateSequence<Throwable>(t) { it.cause }
            .map { it.message.orEmpty() }
            .joinToString("\n")
        if (isVisionExecutorError(msg)) {
            return LiteRtVisionUnavailableException(modelPath, t)
        }
        val isCorrupt =
            msg.contains("Invalid magic number", ignoreCase = true) ||
            msg.contains("Failed to decompress", ignoreCase = true) ||
            msg.contains("No KV cache inputs found", ignoreCase = true) ||
            (msg.contains("INVALID_ARGUMENT", ignoreCase = true) &&
                (msg.contains("tokenizer", ignoreCase = true) ||
                 msg.contains("Section not found", ignoreCase = true) ||
                 msg.contains("Uncompressed size", ignoreCase = true)))
        return if (isCorrupt) LiteRtModelCorruptException(modelPath, t) else t
    }

    /**
     * Map our internal accelerator label → the SDK's [Backend] sealed-class instance.
     *
     * NPU/TPU both map to `Backend.NPU` with the app's native library dir, matching
     * Gallery's `LlmChatModelHelper.kt`: both labels share the QNN delegate loader path.
     */
    private fun acceleratorToBackend(accel: String): Backend = when (accel) {
        "QNN", "NPU", "TPU" -> Backend.NPU(nativeLibraryDir = requireContext().applicationInfo.nativeLibraryDir)
        "GPU" -> Backend.GPU()
        else -> Backend.CPU()
    }

    /**
     * Configure the engine + conversation for the next [streamTurns] call.
     *
     * Engine reuse: when every [EngineKey] field matches, the (expensive) Engine is kept.
     * Conversation reuse: when the [ConversationKey] ALSO matches, the warm Conversation —
     * and its KV cache — is kept untouched, so the next [streamTurns] can warm-continue.
     * When only the ConversationKey changed (system instruction / sampler), the Engine is
     * kept but the Conversation is recreated and [LoadedModel.processed] is cleared.
     *
     * When the preferred/probed accelerator fails (e.g. GPU OpenCL/OpenGL stack absent),
     * automatically retries with CPU. The fallback is remembered in-session.
     *
     * Returns the resolved accelerator label that was actually used.
     */
    @OptIn(ExperimentalApi::class) // ExperimentalFlags.* + Capabilities.hasSpeculativeDecodingSupport
    suspend fun ensureLoaded(
        modelPath: String,
        preferredAccel: String? = null,
        forceCpu: Boolean = false,
        maxNumTokens: Int = 4096,
        supportImage: Boolean = false,
        supportAudio: Boolean = false,
        speculativeDecoding: Boolean = false,
        /** "gpu" | "cpu" | "npu". Defaults to "gpu" matching Gallery's
         *  DEFAULT_VISION_ACCELERATOR. Ignored when supportImage = false. */
        visionAccelerator: String = "gpu",
        systemInstructionText: String? = null,
        tools: List<ToolProvider> = emptyList(),
        toolsFingerprint: String = "",
        constrainedDecoding: Boolean = false,
        topK: Int = 64,
        topP: Double = 0.95,
        temperature: Double = 1.0,
    ): LoadOutcome = mutex.withLock {
        if (maxNumTokens <= 0) {
            throw IllegalArgumentException("maxNumTokens must be positive (got $maxNumTokens)")
        }
        val modelFile = File(modelPath)
        if (!modelFile.exists() || !modelFile.isFile) {
            throw IllegalStateException("Model file is not present: $modelPath")
        }
        val modelBytes = modelFile.length()
        if (modelBytes <= 0L) {
            throw IllegalStateException("Model file is empty: $modelPath")
        }
        // Use in-session fallback if a prior GPU→CPU retry already succeeded this session.
        // forceCpu wins over a non-null preferredAccel.
        val requestedAccel = if (forceCpu) "CPU"
        else sessionFallbackAccelerator
            ?: preferredAccel
            ?: AcceleratorProbe.probeLiteRt(requireContext())
        // A prior run on this accelerator took the process down mid-inference. There is no
        // safe way to retry it, so stay on CPU until the SDK version changes.
        val accel = if (crashedPreviously(modelPath, requestedAccel)) {
            android.util.Log.w(
                "LiteRtRuntime",
                "ensureLoaded: $requestedAccel crashed the process on a previous run for " +
                    "${File(modelPath).name} (SDK ${BuildConfig.LITERTLM_SDK_VERSION}); using CPU",
            )
            sessionFallbackAccelerator = "CPU"
            "CPU"
        } else {
            requestedAccel
        }

        // Probe the file for speculative-decoding support BEFORE building the engine.
        val supportsSpeculativeDecoding = try {
            sdk.supportsSpeculativeDecoding(modelPath)
        } catch (_: Throwable) {
            false
        }
        val effectiveSpeculativeDecoding = speculativeDecoding && supportsSpeculativeDecoding

        val desiredEngineKey = EngineKey(
            modelPath = modelPath,
            accelerator = accel,
            maxNumTokens = maxNumTokens,
            supportImage = supportImage,
            supportAudio = supportAudio,
            speculativeDecoding = effectiveSpeculativeDecoding,
            visionAccelerator = visionAccelerator,
        )
        val systemInstruction: Contents? =
            if (!systemInstructionText.isNullOrBlank()) Contents.of(systemInstructionText) else null
        val desiredConversationKey = ConversationKey(
            systemInstructionText = systemInstructionText?.takeIf { it.isNotBlank() },
            constrainedDecoding = constrainedDecoding,
            topK = topK,
            topP = topP,
            temperature = temperature,
            toolsFingerprint = toolsFingerprint,
        )
        val desiredConversationSpec = ConversationSpec(
            systemInstruction = systemInstruction,
            tools = tools,
            constrainedDecoding = constrainedDecoding,
            topK = topK,
            topP = topP,
            temperature = temperature,
        )

        val current = loaded
        val reusePlan = planEngineReuse(
            hasLoadedModel = current != null,
            engineKeyMatches = current != null && current.engineKey == desiredEngineKey,
            conversationKeyMatches = current != null && current.conversationKey == desiredConversationKey,
        )
        if (reusePlan != EngineReusePlan.COLD_LOAD) {
            val reused = requireNotNull(current)
            if (reusePlan == EngineReusePlan.REUSE_WARM_CONVERSATION) {
                // Full reuse — Engine AND Conversation kept. The KV cache (and therefore
                // [processed]) is left intact so the next streamTurns can warm-continue.
                return@withLock LoadOutcome(
                    accelerator = accel,
                    visionEnabled = reused.engineKey.supportImage,
                    visionFellBackToTextOnly = false,
                    fileSupportsSpeculativeDecoding = reused.fileSupportsSpeculativeDecoding,
                    speculativeDecodingEngaged = reused.speculativeDecodingEngaged,
                )
            }
            // Engine kept, Conversation config changed — recreate just the Conversation.
            // Prepare the replacement BEFORE closing the current conversation: if creation
            // fails, the old conversation stays alive and the unchanged key makes the next
            // ensureLoaded retry the rebuild instead of leaving a closed handle installed.
            // The KV cache is gone after a successful swap, so [processed] is cleared then.
            synchronized(conversationGuard) {
                val replacement = createConversationWithFlags(
                    engine = reused.engine,
                    backend = acceleratorToBackend(reused.engineKey.accelerator),
                    spec = desiredConversationSpec,
                )
                val previous = reused.conversation
                reused.conversation = replacement
                reused.conversationKey = desiredConversationKey
                reused.conversationSpec = desiredConversationSpec
                reused.processed.clear()
                reused.needsColdRecreate = false
                try { previous.close() } catch (_: Throwable) {}
            }
            return@withLock LoadOutcome(
                accelerator = accel,
                visionEnabled = reused.engineKey.supportImage,
                visionFellBackToTextOnly = false,
                fileSupportsSpeculativeDecoding = reused.fileSupportsSpeculativeDecoding,
                speculativeDecodingEngaged = reused.speculativeDecodingEngaged,
            )
        }

        // Cold load only: MemoryGuard gates allocating a new engine. Warm reuse above is
        // deliberately never blocked by RAM consumed by the already-loaded model. Checked
        // before tearing down any prior engine so a refused switch keeps it warm.
        val memory = memoryDecisionForLoad(
            plan = reusePlan,
            modelFileBytes = modelBytes,
            availMemBytes = availableMemoryBytes(),
        )
        if (memory is MemoryGuard.Decision.TooLarge) {
            throw IllegalStateException(
                "This model needs about ${memory.requiredFreeBytes / 1_000_000}MB free " +
                    "but only ${memory.availMemBytes / 1_000_000}MB is available. " +
                    "Close other apps or pick a smaller model."
            )
        }

        // Engine swap path: prepare the replacement Engine + Conversation BEFORE tearing
        // down any prior pair, mirroring LlamaCppRuntime.load. A failed switch therefore
        // keeps the previously loaded model warm and usable instead of leaving the runtime
        // unloaded. MemoryGuard above already accounts for holding both pairs until swap.
        // Try the preferred accelerator first; fall back to CPU if it isn't already CPU.
        val firstAttempt = runCatching {
            tryLoadWithBackend(desiredEngineKey, accel, desiredConversationSpec)
        }
        val loadResult = firstAttempt.getOrElse { firstError ->
            if (firstError is kotlinx.coroutines.CancellationException) throw firstError
            val classified = classifyEngineError(modelPath, firstError)
            // Vision executor failed (typically Adreno 7xx + OEM linker namespace blocking
            // libvndksupport.so → OpenCL discovery fails → OpenGL fallback hits the 0.11
            // `CreateSharedMemoryManager` UNIMPLEMENTED stub; upstream issue #2292). The
            // text path is fine on this device, so retry once with the vision backend off.
            // The provider catches the typed exception we surface after the retry and
            // persists the "vision unavailable" flag so subsequent loads skip the doomed
            // GPU vision attempt entirely.
            if (classified is LiteRtVisionUnavailableException && desiredEngineKey.supportImage) {
                android.util.Log.w(
                    "LiteRtRuntime",
                    "Vision executor failed on $accel (${firstError.message}); " +
                        "retrying without vision backend (text-only)",
                )
                val textOnlyKey = desiredEngineKey.copy(supportImage = false)
                try {
                    tryLoadWithBackend(textOnlyKey, accel, desiredConversationSpec).also {
                        // The retry succeeded text-only — record this on the LoadedModel
                        // so the provider can see it via the resolved engine key and
                        // persist the per-model decision. We still throw a typed signal
                        // up after the LoadedModel is committed, see below.
                    }
                } catch (retryError: Throwable) {
                    // Text-only retry ALSO failed → the model just won't load on this
                    // device. Surface a typed vision-unavailable error carrying BOTH the
                    // original vision failure and the retry failure.
                    val typed = LiteRtVisionUnavailableException(
                        modelPath,
                        RuntimeException(
                            "LiteRT engine could not load this model even with vision " +
                                "disabled. Underlying: ${retryError.message}; " +
                                "original vision error: ${firstError.message}",
                            retryError,
                        ),
                    )
                    runCatching { typed.addSuppressed(firstError) }
                    throw typed
                }
            } else if (accel == "CPU") {
                throw classifyEngineError(
                    modelPath,
                    RuntimeException(
                        "LiteRT engine could not load this model on this device's GPU OR CPU. " +
                        "This usually means the model file is packaged for a different runtime version. " +
                        "Try a different model from the Gallery allowlist (tap Install default, or " +
                        "paste a litert-community/ HuggingFace URL). " +
                        "Underlying: ${firstError.message}",
                        firstError,
                    )
                )
            } else {
                if (classified is LiteRtModelCorruptException) throw classified

                android.util.Log.w(
                    "LiteRtRuntime",
                    "Engine init failed on $accel (${firstError.message}); retrying on CPU",
                )
                try {
                    tryLoadWithBackend(
                        desiredEngineKey.copy(accelerator = "CPU"),
                        "CPU",
                        desiredConversationSpec,
                    )
                } catch (cpuError: Throwable) {
                    val cpuClassified = classifyEngineError(modelPath, cpuError)
                    // Vision-side error even on CPU main backend → text-only retry too.
                    if (cpuClassified is LiteRtVisionUnavailableException &&
                        desiredEngineKey.supportImage
                    ) {
                        android.util.Log.w(
                            "LiteRtRuntime",
                            "Vision executor failed on CPU too; retrying without vision backend",
                        )
                        val textOnlyCpuKey = desiredEngineKey
                            .copy(accelerator = "CPU", supportImage = false)
                        try {
                            tryLoadWithBackend(textOnlyCpuKey, "CPU", desiredConversationSpec)
                        } catch (lastError: Throwable) {
                            val typed = LiteRtVisionUnavailableException(
                                modelPath,
                                RuntimeException(
                                    "LiteRT engine could not load this model on this device " +
                                        "even with vision disabled. Underlying: ${lastError.message}; " +
                                        "original vision error: ${cpuError.message}",
                                    lastError,
                                ),
                            )
                            runCatching { typed.addSuppressed(cpuError) }
                            throw typed
                        }
                    } else {
                        throw classifyEngineError(
                            modelPath,
                            RuntimeException(
                                "LiteRT engine could not load this model on this device's GPU OR CPU. " +
                                "This usually means the model file is packaged for a different runtime version. " +
                                "Try a different model from the Gallery allowlist (tap Install default, or " +
                                "paste a litert-community/ HuggingFace URL). " +
                                "Underlying: ${cpuError.message}",
                                cpuError,
                            )
                        )
                    }
                }
            }
        }

        // If we fell back to CPU from a non-CPU accelerator, cache that decision in-session.
        if (loadResult.accelerator != accel) {
            sessionFallbackAccelerator = loadResult.accelerator
        }

        // The replacement is fully usable now. Publish it and only then release the old
        // pair. Keep the old crash marker if it has the same key as the new engine's marker
        // (same file + accelerator with different engine config): disarming it would
        // erase the marker just armed by the successful replacement.
        synchronized(conversationGuard) {
            val previous = loaded
            val oldMarkerKey = previous?.armedCrashMarkerKey
            if (oldMarkerKey != null && oldMarkerKey != loadResult.armedCrashMarkerKey) {
                disarmCrashMarker(oldMarkerKey)
            }
            loaded = LoadedModel(
                engineKey = desiredEngineKey.copy(
                    accelerator = loadResult.accelerator,
                    supportImage = loadResult.supportImage,
                ),
                conversationKey = desiredConversationKey,
                conversationSpec = desiredConversationSpec,
                engine = loadResult.engine,
                conversation = loadResult.conversation,
                fileSupportsSpeculativeDecoding = supportsSpeculativeDecoding,
                speculativeDecodingEngaged = effectiveSpeculativeDecoding,
                armedCrashMarkerKey = loadResult.armedCrashMarkerKey,
            )
            try { previous?.conversation?.close() } catch (_: Throwable) {}
            try { previous?.engine?.close() } catch (_: Throwable) {}
        }
        android.util.Log.i(
            "LiteRtRuntime",
            "ensureLoaded: accel=${loadResult.accelerator} visionEnabled=${loadResult.supportImage} " +
                "fileSupportsSpecDecoding=$supportsSpeculativeDecoding " +
                "specDecodingEngaged=$effectiveSpeculativeDecoding",
        )
        LoadOutcome(
            accelerator = loadResult.accelerator,
            visionEnabled = loadResult.supportImage,
            visionFellBackToTextOnly = desiredEngineKey.supportImage && !loadResult.supportImage,
            fileSupportsSpeculativeDecoding = supportsSpeculativeDecoding,
            speculativeDecodingEngaged = effectiveSpeculativeDecoding,
        )
    }

    private class LoadResult(
        val engine: LiteRtEngineHandle,
        val conversation: LiteRtConversationHandle,
        val accelerator: String,
        /** The resolved supportImage value (may differ from the requested value when the
         *  runtime had to fall back to text-only after the vision executor failed). */
        val supportImage: Boolean,
        /** Crash marker still armed for this engine (non-CPU only); disarmed by first token. */
        val armedCrashMarkerKey: String?,
    )

    /**
     * Result returned by [ensureLoaded]. Tells the caller (a) which accelerator the engine
     * ended up on, (b) whether the vision encoder is live or had to be dropped to
     * text-only mode to get the model loaded, and (c) whether speculative decoding was
     * available on the file and engaged for this load. The provider persists
     * [visionFellBackToTextOnly] so future loads skip the doomed GPU vision attempt; the
     * Doctor uses the speculative-decoding fields to surface a regression (file capability
     * vanishing after an SDK bump) visibly.
     */
    data class LoadOutcome(
        val accelerator: String,
        val visionEnabled: Boolean,
        val visionFellBackToTextOnly: Boolean,
        /** True iff `Capabilities.hasSpeculativeDecodingSupport()` returned true for the
         *  model file. */
        val fileSupportsSpeculativeDecoding: Boolean,
        /** True iff the caller requested speculative decoding AND the file supports it
         *  AND the SDK's experimental flag was set during engine init. */
        val speculativeDecodingEngaged: Boolean,
    )

    /**
     * Build + initialize an Engine, then open a Conversation. Throws if either step fails.
     *
     * Mirrors Gallery's `LlmChatModelHelper.initialize()`:
     *   - EngineConfig with explicit `maxNumTokens`
     *   - `cacheDir` only when modelPath sits in `/data/local/tmp`
     *   - the `enableSpeculativeDecoding` flag dance around construct + initialize
     */
    @OptIn(ExperimentalApi::class)
    private suspend fun tryLoadWithBackend(
        engineKey: EngineKey,
        accel: String,
        conversationSpec: ConversationSpec,
    ): LoadResult {
        val backend = acceleratorToBackend(accel)
        // Vision backend MUST be GPU for Gemma 3n; audio backend MUST be CPU (Gallery's
        // mandate). Leave each null when the caller didn't request that modality so the
        // engine doesn't allocate the corresponding executor memory.
        // Vision backend mirrors Gallery's `LlmChatModelHelper`: configurable per model
        // via the visionAccelerator label. GPU is default (Gemma 3n / 4 train with GPU
        // vision); CPU and NPU are valid alternates the SDK accepts.
        val visionBackend: Backend? = if (engineKey.supportImage) {
            when (engineKey.visionAccelerator) {
                "cpu" -> Backend.CPU()
                "npu", "tpu" -> Backend.NPU(nativeLibraryDir = requireContext().applicationInfo.nativeLibraryDir)
                else -> Backend.GPU()
            }
        } else null
        val audioBackend: Backend? = if (engineKey.supportAudio) Backend.CPU() else null

        // cacheDir: matches Google AI Edge Gallery's LlmChatModelHelper exactly. Only set
        // when the model path is the ADB push debug location (/data/local/tmp). For
        // installed models (filesDir/local-models/...) the SDK does its own cache
        // management internally; passing a non-null cacheDir for those paths diverges
        // from Gallery's reference build with unknown side effects on vision-backend init.
        val engineConfig = EngineConfig(
            modelPath = engineKey.modelPath,
            backend = backend,
            visionBackend = visionBackend,
            audioBackend = audioBackend,
            maxNumTokens = engineKey.maxNumTokens,
            cacheDir = if (engineKey.modelPath.startsWith("/data/local/tmp"))
                requireContext().getExternalFilesDir(null)?.absolutePath
            else null,
        )

        // Arm the durable crash marker for this attempt. A native SIGSEGV kills the process
        // before Kotlin's finally runs, leaving the marker on disk; a normal exception runs
        // the finally and disarms it so transient init failures do not permanently force CPU.
        val markerKey = armCrashMarker(engineKey.modelPath, accel)
        var success = false
        var engineToCleanup: LiteRtEngineHandle? = null
        try {
            val engine = withContext(Dispatchers.IO) {
                // The flag dance: set BEFORE constructing the Engine, reset AFTER initialize().
                ExperimentalFlags.enableSpeculativeDecoding = engineKey.speculativeDecoding
                val e = try {
                    sdk.createEngine(engineConfig).also { built ->
                        // Publish the handle before blocking in initialize(): if cancellation
                        // lands while initialize() is running, withContext throws on exit and
                        // the outer catch must still be able to close this native engine.
                        engineToCleanup = built
                        try {
                            built.initialize()
                        } catch (t: Throwable) {
                            // Close the partially-constructed engine to release its native
                            // handle before propagating.
                            try { built.close() } catch (_: Throwable) {}
                            engineToCleanup = null
                            throw t
                        }
                    }
                } finally {
                    ExperimentalFlags.enableSpeculativeDecoding = false
                }
                e
            }
            engineToCleanup = engine

            val conv = try {
                createConversationWithFlags(
                    engine = engine,
                    backend = backend,
                    spec = conversationSpec,
                )
            } catch (t: Throwable) {
                runCatching { engine.close() }
                engineToCleanup = null
                throw t
            }
            // Ownership transfers to LoadResult. Clear the cleanup reference BEFORE returning
            // so a later cancellation cannot close an engine the runtime now keeps using.
            engineToCleanup = null
            success = true
            return LoadResult(engine, conv, accel, engineKey.supportImage, markerKey)
        } catch (t: Throwable) {
            val unclaimed = engineToCleanup
            engineToCleanup = null
            if (unclaimed != null) {
                withContext(NonCancellable) {
                    runCatching { unclaimed.close() }
                }
            }
            throw t
        } finally {
            if (!success) {
                // If the still-loaded old engine owns this exact marker key (same model
                // file + accelerator with a different engine config), a failed replacement
                // attempt must not clear the old engine's crash guard.
                val markerStillOwnedByLoaded = markerKey != null && synchronized(conversationGuard) {
                    loaded?.armedCrashMarkerKey == markerKey
                }
                if (!markerStillOwnedByLoaded) {
                    disarmCrashMarker(markerKey)
                }
            }
        }
    }

    /**
     * Build a Conversation with the constrained-decoding flag dance.
     *
     * Sampler choice mirrors Gallery:
     *   - NPU backend → samplerConfig MUST be null.
     *   - GPU/CPU backend → explicit SamplerConfig with the caller's topK/topP/temperature.
     */
    @OptIn(ExperimentalApi::class)
    private fun createConversationWithFlags(
        engine: LiteRtEngineHandle,
        backend: Backend,
        spec: ConversationSpec,
    ): LiteRtConversationHandle {
        ExperimentalFlags.enableConversationConstrainedDecoding = spec.constrainedDecoding
        return try {
            engine.createConversation(
                ConversationConfig(
                    samplerConfig = if (backend is Backend.NPU) {
                        null
                    } else {
                        SamplerConfig(
                            topK = spec.topK,
                            topP = spec.topP,
                            temperature = spec.temperature,
                        )
                    },
                    systemInstruction = spec.systemInstruction,
                    tools = spec.tools,
                    // Surface tool calls instead of dispatching them. The SDK would happily
                    // run them itself, but that path skips the host's approval prompt, the
                    // auto-approve allowlist, the HARDLINE floor, and the per-turn
                    // wall-clock budget. [LiteRtProvider] republishes the calls as ordinary
                    // tool parts so the normal execution path applies.
                    automaticToolCalling = false,
                )
            )
        } finally {
            ExperimentalFlags.enableConversationConstrainedDecoding = false
        }
    }

    /** Rebuild the live Conversation, clearing its KV cache. Caller must hold [mutex] and
     *  must clear [LoadedModel.processed] itself.
     *
     *  The replacement is created before closing the current conversation. If creation
     *  fails, the old conversation remains installed and alive and a later attempt can
     *  retry; the instance never keeps a reference to a closed handle. */
    private fun recreateConversationLocked(instance: LoadedModel) {
        val replacement = createConversationWithFlags(
            engine = instance.engine,
            backend = acceleratorToBackend(instance.engineKey.accelerator),
            spec = instance.conversationSpec,
        )
        val previous = instance.conversation
        instance.conversation = replacement
        try { previous.close() } catch (_: Throwable) {}
    }

    /**
     * Stream one assistant response.
     *
     * [history] is the FULL turn list for the conversation (already trimmed to the model's
     * context budget by the caller). The runtime decides — via [planTurns] — whether the
     * live Conversation's KV cache already holds a prefix of [history]:
     *
     *  - **Warm:** the cache holds everything except exactly one newly-appended turn → send
     *    only that turn's [Turn.rawText]; the SDK's chat template applies role wrapping and
     *    the prior turns are reused from the cache (Gallery's behaviour).
     *  - **Cold:** anything else (first turn, config change, edited/regenerated history,
     *    a tool round-trip, media inputs) → recreate the Conversation and send [coldBlob],
     *    the caller's full marker-formatted render of the history.
     *
     * Each emitted String is the **cumulative** response so far, NOT a delta — same contract
     * as Gallery's `partialResult`. Downstream consumers compute deltas themselves.
     *
     * Caller MUST have called [ensureLoaded] first. The [mutex] is held for the whole
     * inference so two concurrent callers queue up rather than racing the Conversation.
     */
    fun streamTurns(
        history: List<Turn>,
        coldBlob: String,
        images: List<Bitmap> = emptyList(),
        audioClips: List<ByteArray> = emptyList(),
        onThinking: ((String) -> Unit)? = null,
    ): Flow<StreamEvent> = callbackFlow {
        // GPU-boost the inference. Three levers, in order of effectiveness:
        //   1. PerformanceHintManager (API 33+). Opens a hint session for this thread
        //      with a 50ms target — the OS scheduler treats the process as doing
        //      sustained compute and refuses to downclock GPU/CPU like it would for a
        //      productivity app. This is exactly what Android game engines use.
        //   2. THREAD_PRIORITY_URGENT_DISPLAY on the calling thread. LiteRT's native
        //      worker threads inherit nice values from their creator; boosting our
        //      thread propagates a higher scheduling priority into the compute work.
        //   3. (Manifest) game_mode_config.xml declares we accept PERFORMANCE mode,
        //      so OEM game-mode frameworks (Adreno GPP, Mali frame rate control,
        //      Tensor Game Mode) also bump GPU clocks + relax DCVS throttling.
        // All cleaned up in the finally so an idle app doesn't keep the boost.
        val callerTid = Process.myTid()
        val originalPriority = runCatching {
            Process.getThreadPriority(callerTid)
        }.getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
        val hintSession = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val phm = requireContext().getSystemService(PerformanceHintManager::class.java)
                phm?.createHintSession(intArrayOf(callerTid), 50_000_000L)  // 50 ms target
            }.getOrNull()
        } else null
        runCatching {
            Process.setThreadPriority(callerTid, Process.THREAD_PRIORITY_URGENT_DISPLAY)
        }

        try { mutex.withLock {
            val instance = loaded
                ?: throw IllegalStateException("Call ensureLoaded(...) before streamTurns()")

            val hasMedia = images.isNotEmpty() || audioClips.isNotEmpty()
            val historySignatures = history.map { it.signature }
            if (instance.needsColdRecreate) {
                synchronized(conversationGuard) {
                    recreateConversationLocked(instance)
                    instance.processed.clear()
                    instance.needsColdRecreate = false
                }
            }
            val plan = planTurns(instance.processed, historySignatures, hasMedia)

            val inputText: String = when (plan) {
                is TurnPlan.Warm -> history[plan.sendFromIndex].rawText
                TurnPlan.Cold -> {
                    // ensureLoaded may have kept a warm Conversation that this turn cannot
                    // reuse (a /new, an edit, a regeneration, a tool round-trip, or media).
                    // Recreate it to clear the KV cache, then send the full history.
                    synchronized(conversationGuard) {
                        recreateConversationLocked(instance)
                        instance.processed.clear()
                    }
                    coldBlob
                }
            }

            val conv = instance.conversation
            // The other place a broken GPU delegate faults: it can survive engine init and
            // only die once real work is submitted. Arm the marker for THIS engine only; CPU
            // fallbacks never touch a prior-process GPU marker. The first token disarms it.
            instance.armedCrashMarkerKey = armCrashMarker(
                instance.engineKey.modelPath,
                instance.engineKey.accelerator,
            )
            // Build Contents in Gallery's order: images and audio first, text last.
            val contentList = mutableListOf<Content>()
            for (image in images) contentList.add(Content.ImageBytes(image.toPngByteArray()))
            for (clip in audioClips) contentList.add(Content.AudioBytes(clip))
            if (inputText.trim().isNotEmpty()) contentList.add(Content.Text(inputText))

            // Telemetry. We measure character counts as a proxy for token counts (the SDK
            // does not surface a per-call tokenizer counter). The cold-path text input
            // includes the full history + system prompt; the warm path is just the new
            // turn's raw text. Either way `inputText.length` is the prefill character
            // budget for this call.
            val telemetryInputChars = inputText.length
            val callStartedNs = System.nanoTime()
            val turnToken = Any()
            var firstMessageNs: Long = 0L
            var lastCumulative = ""
            // How many of the message's tool calls have already been forwarded. The SDK
            // re-delivers the full list on each callback, so forward only the new tail.
            var emittedToolCalls = 0
            runCallbackTurn(
                cancelWaitTimeoutMs = NATIVE_CANCEL_WAIT_MS,
                onStart = { handle ->
                    instance.activeTurnToken = turnToken
                    try {
                        conv.sendMessageAsync(
                            Contents.of(contentList),
                            object : MessageCallback {
                                override fun onMessage(message: Message) {
                                    if (instance.activeTurnToken !== turnToken) return
                                    if (firstMessageNs == 0L) {
                                        firstMessageNs = System.nanoTime()
                                        // The accelerator got through init and prefill and
                                        // produced a token, so it is not the one that kills the
                                        // process.
                                        val marker = instance.armedCrashMarkerKey
                                        instance.armedCrashMarkerKey = null
                                        disarmCrashMarker(marker)
                                    }
                                    message.channels["thought"]?.let { thinking ->
                                        if (thinking.isNotEmpty()) {
                                            onThinking?.invoke(thinking)
                                            handle.emit(StreamEvent.Thinking(thinking))
                                        }
                                    }
                                    val text = message.toString()
                                    if (text.isNotEmpty()) {
                                        lastCumulative = text
                                        handle.emit(StreamEvent.Delta(text))
                                    }
                                    val calls = message.toolCalls
                                    if (calls.size > emittedToolCalls) {
                                        val fresh = calls.drop(emittedToolCalls).map { call ->
                                            RuntimeToolCall(
                                                name = call.name,
                                                argumentsJson = argumentsToJson(call.arguments),
                                            )
                                        }
                                        emittedToolCalls = calls.size
                                        handle.emit(StreamEvent.ToolCalls(fresh))
                                    }
                                }

                                override fun onDone() {
                                    if (instance.activeTurnToken !== turnToken) return
                                    val marker = instance.armedCrashMarkerKey
                                    instance.armedCrashMarkerKey = null
                                    disarmCrashMarker(marker)
                                    // The Conversation's KV cache now holds [history…] + the
                                    // assistant turn just generated. Record that so the NEXT
                                    // call can warm-continue if it is a clean single-turn append.
                                    instance.processed.clear()
                                    instance.processed.addAll(historySignatures)
                                    instance.processed.add(
                                        turnSignature(ROLE_ASSISTANT, lastCumulative),
                                    )
                                    // Stamp telemetry for the provider to read + persist.
                                    val endNs = System.nanoTime()
                                    val prefillMs = if (firstMessageNs > 0L)
                                        (firstMessageNs - callStartedNs) / 1_000_000L else 0L
                                    val decodeMs = if (firstMessageNs > 0L)
                                        (endNs - firstMessageNs) / 1_000_000L else 0L
                                    lastTelemetry = StreamTelemetry(
                                        prefillMs = prefillMs,
                                        decodeMs = decodeMs,
                                        inputCharCount = telemetryInputChars,
                                        outputCharCount = lastCumulative.length,
                                        specDecodingEngaged = instance.speculativeDecodingEngaged,
                                    )
                                    instance.lastUseAtMs =
                                        android.os.SystemClock.elapsedRealtime()
                                    handle.complete()
                                }

                                override fun onError(throwable: Throwable) {
                                    if (instance.activeTurnToken !== turnToken) return
                                    val marker = instance.armedCrashMarkerKey
                                    instance.armedCrashMarkerKey = null
                                    disarmCrashMarker(marker)
                                    // The KV-cache state is now unknown — force next turn cold.
                                    instance.processed.clear()
                                    instance.lastUseAtMs =
                                        android.os.SystemClock.elapsedRealtime()
                                    handle.fail(throwable)
                                }
                            },
                            emptyMap(),
                        )
                    } catch (t: Throwable) {
                        val marker = instance.armedCrashMarkerKey
                        instance.armedCrashMarkerKey = null
                        disarmCrashMarker(marker)
                        if (instance.activeTurnToken === turnToken) {
                            instance.activeTurnToken = null
                        }
                        throw t
                    }
                },
                onCancel = {
                    android.util.Log.i(
                        "LiteRtRuntime",
                        "stream cancelled before completion; cancelling native generation",
                    )
                    runCatching { conv.cancelProcess() }
                        .onFailure {
                            android.util.Log.w("LiteRtRuntime", "cancelProcess failed", it)
                        }
                },
                onCancelResult = { confirmed ->
                    // Reached because the collector cancelled first (user hit stop, the
                    // surface collecting this flow was torn down, or a timeout cancelled it).
                    // LiteRT-LM's cancelProcess may close or mark the session unusable, so
                    // the next turn must recreate the Conversation.
                    if (instance.activeTurnToken === turnToken) {
                        if (!confirmed) {
                            android.util.Log.w(
                                "LiteRtRuntime",
                                "native cancel did not confirm within ${NATIVE_CANCEL_WAIT_MS}ms; marking conversation for cold recreate",
                            )
                            // Stale callbacks must not touch a newer turn's state.
                            instance.activeTurnToken = null
                        }
                        val marker = instance.armedCrashMarkerKey
                        instance.armedCrashMarkerKey = null
                        disarmCrashMarker(marker)
                        instance.needsColdRecreate = true
                        instance.processed.clear()
                    }
                },
            )
        } } finally {
            runCatching { hintSession?.close() }
            runCatching { Process.setThreadPriority(callerTid, originalPriority) }
            // Arm (or re-arm) the idle teardown. A new turn cancels the prior schedule and
            // starts a fresh window from now; no turn keeps the existing one ticking.
            armIdleTeardown()
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Cancel the currently-running generation, if any. Safe to call when nothing is
     * generating. Does NOT tear down the Engine or Conversation; the runtime stays warm.
     */
    fun stop() {
        synchronized(conversationGuard) {
            try { loaded?.conversation?.cancelProcess() } catch (_: Throwable) {}
        }
    }

    /**
     * Tear down the currently loaded engine + conversation, if any. Cancels any running
     * generation first so the mutex wait cannot be stalled by a long generation.
     */
    suspend fun closeIfLoaded() {
        stop()
        idleTeardownJob?.cancel()
        idleTeardownJob = null
        mutex.withLock {
            synchronized(conversationGuard) {
                disarmCrashMarker(loaded?.armedCrashMarkerKey)
                try { loaded?.conversation?.close() } catch (_: Throwable) {}
                try { loaded?.engine?.close() } catch (_: Throwable) {}
                loaded = null
                lastTelemetry = null
            }
        }
    }

    /** Path of the model backing the currently loaded engine, or null when none is loaded. */
    fun loadedModelPath(): String? = synchronized(conversationGuard) {
        loaded?.engineKey?.modelPath
    }

    /**
     * Closes the loaded engine only when it belongs to [modelPath]; a different loaded model
     * is left warm and untouched. Returns true iff a matching engine was closed.
     */
    suspend fun closeIfModelLoaded(modelPath: String): Boolean {
        val matched = synchronized(conversationGuard) {
            val current = loaded
            if (current == null ||
                !ModelInstall.isSameModelPath(current.engineKey.modelPath, modelPath)
            ) {
                false
            } else {
                try { current.conversation.cancelProcess() } catch (_: Throwable) {}
                true
            }
        }
        if (!matched) return false
        idleTeardownJob?.cancel()
        idleTeardownJob = null
        return mutex.withLock {
            synchronized(conversationGuard) {
                val current = loaded
                if (current == null ||
                    !ModelInstall.isSameModelPath(current.engineKey.modelPath, modelPath)
                ) {
                    return@withLock false
                }
                disarmCrashMarker(current.armedCrashMarkerKey)
                try { current.conversation.close() } catch (_: Throwable) {}
                try { current.engine.close() } catch (_: Throwable) {}
                loaded = null
                lastTelemetry = null
                true
            }
        }
    }

    private fun Bitmap.toPngByteArray(): ByteArray {
        validatePngDimensions(width, height)?.let { reason ->
            throw IllegalArgumentException("Image cannot be sent to the local model: $reason")
        }
        val stream = BoundedByteArrayOutputStream(MAX_PNG_BYTES)
        val ok = this.compress(Bitmap.CompressFormat.PNG, 100, stream)
        if (!ok) {
            throw IllegalStateException("Failed to encode image as PNG")
        }
        return stream.toByteArray()
    }

    private class BoundedByteArrayOutputStream(private val maxBytes: Int) : OutputStream() {
        private val delegate = ByteArrayOutputStream()
        private var written = 0

        override fun write(b: Int) {
            ensureCapacity(1)
            delegate.write(b)
            written += 1
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            ensureCapacity(len)
            delegate.write(b, off, len)
            written += len
        }

        private fun ensureCapacity(extra: Int) {
            if (written + extra > maxBytes) {
                throw java.io.IOException("PNG exceeds ${maxBytes / (1024 * 1024)}MiB limit")
            }
        }

        fun toByteArray(): ByteArray = delegate.toByteArray()
    }

    companion object {
        private const val NATIVE_CANCEL_WAIT_MS = 5_000L
        private const val MAX_PNG_DIMENSION = 4096
        private const val MAX_PNG_PIXELS = 8_000_000L
        private const val MAX_PNG_BYTES = 8 * 1024 * 1024

        /** Returns a user-readable reason if [width] x [height] is too large, else null. */
        internal fun validatePngDimensions(width: Int, height: Int): String? {
            if (width <= 0 || height <= 0) return "invalid image dimensions ${width}x${height}"
            if (width > MAX_PNG_DIMENSION || height > MAX_PNG_DIMENSION) {
                return "image dimensions ${width}x${height} exceed ${MAX_PNG_DIMENSION}px limit"
            }
            val pixels = width.toLong() * height.toLong()
            if (pixels > MAX_PNG_PIXELS) {
                return "image has $pixels pixels, above the $MAX_PNG_PIXELS pixel limit"
            }
            return null
        }

        /**
         * Pure decision function: given the signatures the live Conversation has already
         * consumed ([processed]) and the caller's full [historySignatures], decide whether
         * the warm KV cache can be reused. Extracted for unit testing.
         *
         * Warm reuse requires ALL of:
         *  - no media inputs (the warm path sends one turn's text and has nowhere to attach
         *    per-call images/audio onto a prior turn);
         *  - the runtime has prior warm state ([processed] non-empty);
         *  - [processed] is a strict prefix of [historySignatures];
         *  - exactly one turn was appended (a clean continuation — more than one, or a
         *    rewritten earlier turn, goes cold so the full history is re-sent correctly).
         *
         * Any "no" answer is [TurnPlan.Cold], which is always correct — the warm path is
         * purely an optimisation.
         */
        internal fun planTurns(
            processed: List<String>,
            historySignatures: List<String>,
            hasMedia: Boolean,
        ): TurnPlan {
            if (hasMedia) return TurnPlan.Cold
            if (processed.isEmpty()) return TurnPlan.Cold
            if (processed.size >= historySignatures.size) return TurnPlan.Cold
            if (historySignatures.subList(0, processed.size) != processed) return TurnPlan.Cold
            if (historySignatures.size - processed.size != 1) return TurnPlan.Cold
            return TurnPlan.Warm(sendFromIndex = processed.size)
        }

        /**
         * True if the joined cause-chain message text indicates the SDK's vision-modality
         * executor failed at compile / init time. Extracted as a pure function for unit
         * testing. The canonical signature is `vision_litert_compiled_model_executor` (the
         * source file path in the SDK's native stack), but in practice the error can also
         * surface as `vision_litert` truncated, `CreateSharedMemoryManager is not
         * implemented` (the upstream root cause on Adreno 7xx + One UI / OriginOS), or
         * `gpu_backend_opengl.cc` (the file that hosts the stub). Match any of those.
         */
        /**
         * Serialise a `ToolCall`'s argument map to a JSON object string, matching the
         * `input` field of `UIMessagePart.Tool` so the host can parse it exactly like a
         * cloud provider's arguments payload.
         *
         * The SDK decodes arguments into plain Kotlin values (`String`, `Number`,
         * `Boolean`, `List`, `Map`, null) and its own converter is internal, so we walk the
         * structure ourselves. An unrecognised leaf is stringified rather than dropped: a
         * tool receiving a stringly-typed argument can still fail loudly, whereas a missing
         * key looks like the model never supplied it.
         */
        internal fun argumentsToJson(arguments: Map<String, Any?>): String =
            JsonObject(arguments.mapValues { (_, v) -> toJsonElement(v) }).toString()

        private fun toJsonElement(value: Any?): JsonElement = when (value) {
            null -> JsonNull
            is String -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(
                value.entries.associate { (k, v) -> k.toString() to toJsonElement(v) }
            )

            is Iterable<*> -> JsonArray(value.map { toJsonElement(it) })
            is Array<*> -> JsonArray(value.map { toJsonElement(it) })
            else -> JsonPrimitive(value.toString())
        }

        internal fun isVisionExecutorError(joinedMessage: String): Boolean =
            joinedMessage.contains("vision_litert", ignoreCase = true) ||
                joinedMessage.contains("CreateSharedMemoryManager", ignoreCase = true) ||
                joinedMessage.contains("gpu_backend_opengl", ignoreCase = true)
    }
}
