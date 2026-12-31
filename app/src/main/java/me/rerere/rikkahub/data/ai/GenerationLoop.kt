package me.rerere.rikkahub.data.ai

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import me.rerere.rikkahub.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.rikkahub.data.ai.tools.ToolExecutionApprovalContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.service.AgentOverlay
import me.rerere.rikkahub.service.ChatGenerationForegroundService
import me.rerere.rikkahub.service.RikkaAccessibilityService
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.generateTextFromStream
import me.rerere.ai.provider.providers.openai.ResponseStreamErrorException
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.core.accumulated
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.limitContext
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.redactSecrets
import me.rerere.ai.util.sanitizeCustomHeaders
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.ai.approval.ToolApprovalDecision
import me.rerere.rikkahub.data.ai.approval.ToolReviewAction
import me.rerere.rikkahub.data.ai.approval.ToolReviewResult
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.buildAssistantMemoryTools
import me.rerere.rikkahub.data.ai.tools.resolveEffectiveBuiltInTools
import me.rerere.rikkahub.data.ai.tools.toolsForSearchRequest
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.utils.AndroidNetworkReadinessProbe
import me.rerere.rikkahub.utils.GenerationNetworkRecovery
import me.rerere.rikkahub.utils.NetworkChangeMonitor
import me.rerere.rikkahub.utils.applyPlaceholders
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.ClosedChannelException
import java.nio.channels.UnresolvedAddressException
import java.time.LocalDate
import java.util.Locale
import java.io.File
import java.io.IOException
import javax.net.ssl.SSLException
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GenerationHandler"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024

/** Merges assistant and model custom headers; model entries win on duplicate names. */
internal fun mergeCustomHeaders(
    assistantHeaders: List<CustomHeader>,
    modelHeaders: List<CustomHeader>,
): List<CustomHeader> = (assistantHeaders + modelHeaders).sanitizeCustomHeaders()

private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
private const val GENERATION_STREAM_RETRY_INITIAL_DELAY_MS = 750L
private const val GENERATION_STREAM_RETRY_MAX_DELAY_MS = 4_000L
private const val NETWORK_RECOVERY_PER_ATTEMPT_MAX_WAIT_MS = 15_000L

private val USER_CANCELLATION_MARKERS = listOf(
    "canceled by user",
    "cancelled by user",
    "user_canceled",
    "user_cancelled",
)

// A deterministic 4xx will not succeed on retry, so retrying it just burns quota and delay for
// an outcome that was never going to change. These four are the exceptions: they signal a
// transient condition (timeout, conflict, precondition, rate limit) rather than a request that
// is permanently invalid.
private val RETRYABLE_4XX_STATUS_CODES = setOf(408, 409, 425, 429)

private fun isCancellationFailure(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }
        .take(8)
        .any { cause ->
            cause is CancellationException ||
                USER_CANCELLATION_MARKERS.any { marker ->
                    cause.message?.contains(marker, ignoreCase = true) == true
                }
        }

internal fun Throwable.causeChain(): Sequence<Throwable> =
    generateSequence(this) { it.cause }.take(8)

private fun Throwable.httpExceptionsInChain(): List<HttpException> =
    causeChain().filterIsInstance<HttpException>().toList()

internal fun retryAfterMsFromFailure(failure: Throwable): Long? =
    failure.httpExceptionsInChain()
        .mapNotNull { it.retryAfterMs }
        .firstOrNull()

internal const val OPENROUTER_ADMISSION_CONTROL_LIMIT_SOURCE = "openrouter_admission_control"
internal val ADMISSION_RETRY_DELAYS_MS = listOf(5_000L, 15_000L, 30_000L)
internal const val MAX_ADMISSION_RETRY_AFTER_MS = 60_000L
/** Retries allowed after the initial request (initial + 3 retries = 4 total requests). */
internal const val OPENROUTER_ADMISSION_MAX_RETRIES = 3

/**
 * Minimum request budget reserved for an admission retry after its wait. Without it the default
 * 60s network window left the final attempt only ~10s (or 1s after Retry-After: 59).
 */
internal const val MIN_ADMISSION_ATTEMPT_BUDGET_MS = 30_000L

/**
 * Independent bounded budget for OpenRouter admission retries: three waits of up to 60s plus a
 * final attempt budget of at least 30s (3 * 60s + 30s = 210s). This keeps admission retries
 * compatible with the default 60s window for other failures without ever hanging indefinitely.
 */
internal const val ADMISSION_RETRY_TOTAL_BUDGET_MS = 210_000L

internal fun effectiveRetryWindowMs(retryWindowMs: Long, admissionTimeout: Boolean): Long =
    if (admissionTimeout) maxOf(retryWindowMs, ADMISSION_RETRY_TOTAL_BUDGET_MS) else retryWindowMs

private fun admissionHttpException(failure: Throwable): HttpException? =
    failure.httpExceptionsInChain().firstOrNull {
        it.statusCode == 429 && it.limitSource == OPENROUTER_ADMISSION_CONTROL_LIMIT_SOURCE
    }

/** OpenRouter could not verify balance before forwarding the request; retry is safe. */
internal fun isOpenRouterAdmissionTimeout(failure: Throwable): Boolean =
    admissionHttpException(failure) != null

/**
 * Other explicit 429 limit sources (rate limit, quota, etc.) are deterministic and fail fast.
 * Plain 429s without a limit source keep the fork's legacy retry behavior for other providers.
 */
private fun isNonAdmissionLimitSourceRateLimit(failure: Throwable): Boolean =
    failure.httpExceptionsInChain().any {
        it.statusCode == 429 &&
            it.limitSource != null &&
            it.limitSource != OPENROUTER_ADMISSION_CONTROL_LIMIT_SOURCE
    }

/**
 * Delay before admission retry [retryNumber] (1-based): honor Retry-After (capped at 60s), else
 * 5s / 15s / 30s. Returns null for non-admission failures.
 */
internal fun admissionRetryDelayMs(failure: Throwable, retryNumber: Int): Long? {
    val admission = admissionHttpException(failure) ?: return null
    val retryAfter = admission.retryAfterMs
        ?.takeIf { it >= 0L }
        ?.coerceAtMost(MAX_ADMISSION_RETRY_AFTER_MS)
    return retryAfter ?: ADMISSION_RETRY_DELAYS_MS[
        (retryNumber - 1).coerceIn(0, ADMISSION_RETRY_DELAYS_MS.lastIndex)
    ]
}

/**
 * Remaining server-mandated Retry-After delay after time already spent waiting (rollback,
 * network-recovery wait). [HttpException.retryAfterMs] is relative to when the failed response
 * was observed, so a retry must not restart the full delay after waiting. A backwards clock
 * (negative elapsed) clamps to the full delay so we never wait longer than requested, and an
 * overflowing monotonic subtraction saturates to zero because the delay has long elapsed.
 */
internal fun remainingRetryAfterMs(
    retryAfterMs: Long,
    failureObservedMonotonicMs: Long,
    nowMonotonicMs: Long,
): Long {
    if (retryAfterMs <= 0L) return 0L
    if (nowMonotonicMs <= failureObservedMonotonicMs) return retryAfterMs
    val elapsedMs = nowMonotonicMs - failureObservedMonotonicMs
    if (elapsedMs < 0L) return 0L
    return (retryAfterMs - elapsedMs).coerceAtLeast(0L)
}

/**
 * A clean stream close only signals a transport failure worth retrying when NOTHING was ever
 * received. If at least one chunk arrived but none of them yielded parseable parts (e.g. every
 * part shape was unrecognized), that is a permanent condition - retrying the whole generation
 * cannot help, so the caller should log it and let the generation end normally instead of
 * synthesizing a retryable failure.
 */
internal fun shouldReportEmptyGenerationStream(receivedAnyChunk: Boolean): Boolean =
    !receivedAnyChunk

/**
 * Outcome of a clean (exception-free) stream completion:
 * - [RETRYABLE_EMPTY]: no chunk arrived at all, likely a transport close that retries can recover.
 * - [PERMANENT_EMPTY]: chunks arrived but none parsed to meaningful output; retrying cannot help.
 * - [CONTINUE]: at least one meaningful chunk arrived; keep the normal result.
 */
internal enum class CleanStreamCompletionOutcome {
    CONTINUE,
    RETRYABLE_EMPTY,
    PERMANENT_EMPTY,
}

internal fun classifyCleanStreamCompletion(
    receivedAnyChunk: Boolean,
    receivedMeaningfulOutput: Boolean,
): CleanStreamCompletionOutcome = when {
    shouldReportEmptyGenerationStream(receivedAnyChunk) -> CleanStreamCompletionOutcome.RETRYABLE_EMPTY
    !receivedMeaningfulOutput -> CleanStreamCompletionOutcome.PERMANENT_EMPTY
    else -> CleanStreamCompletionOutcome.CONTINUE
}

internal const val TASK_GENERATION_MAX_RETRIES = 12
internal const val TASK_GENERATION_RETRY_WINDOW_MS = 60_000L

/**
 * Tasks must tolerate transient network/endpoint/stream failures: retry up to 12 times evenly
 * within a 60-second monotonic window before declaring task failure.
 *
 * Distinguishes true coroutine/user cancellation (`!coroutineIsActive` or non-timeout
 * [CancellationException]) from transient request [TimeoutCancellationException] (which IS
 * retryable while the caller coroutine remains active).
 */
internal fun shouldRetryTaskGenerationFailure(
    failure: Throwable,
    retryAttempt: Int,
    maxRetries: Int = TASK_GENERATION_MAX_RETRIES,
    coroutineIsActive: Boolean = true,
): Boolean {
    if (!coroutineIsActive || failure is Error) return false
    if (retryAttempt >= maxRetries.coerceAtLeast(0)) return false
    val cancellation = generateSequence(failure) { it.cause }
        .take(8)
        .firstOrNull { it is CancellationException }
    if (cancellation != null) return cancellation is TimeoutCancellationException
    if (isOpenRouterAdmissionTimeout(failure)) {
        return retryAttempt < OPENROUTER_ADMISSION_MAX_RETRIES
    }
    if (isNonAdmissionLimitSourceRateLimit(failure)) return false
    if (isNonRetryableClientError(failure)) return false
    if (isQuotaExhaustedFailure(failure)) return false
    return !isCancellationFailure(failure)
}

/**
 * Explicit 3-state execution budget for [runTaskRetryableModelStep]:
 * - [Initial]: first normal attempt (no retry window active yet).
 * - [Bounded]: retry attempt strictly capped to [remainingMs] inside the 60s retry window.
 * - [Expired]: 60s retry window already elapsed — caller MUST NOT start another attempt or
 *   silently fall back to an unbounded request.
 */
internal sealed interface RetryWindowBudget {
    data object Initial : RetryWindowBudget
    data class Bounded(val remainingMs: Long) : RetryWindowBudget
    data object Expired : RetryWindowBudget
}

/**
 * Computes the monotonic-clock sleep before retry [nextRetryNumber] (1..[maxRetries]), spacing
 * all 12 retries evenly inside [windowMs] (`k * windowMs / (maxRetries + 1)`, ~4,615 ms apart)
 * so EVERY retry — including retry #12 — starts strictly before the 60s deadline and retains
 * a real response budget inside the 60s window. Returns `null` when retries are exhausted or
 * the 60s window has elapsed.
 */
internal fun computeTaskRetryDelayMs(
    firstFailureMonotonicMs: Long,
    nowMonotonicMs: Long,
    nextRetryNumber: Int,
    maxRetries: Int = TASK_GENERATION_MAX_RETRIES,
    windowMs: Long = TASK_GENERATION_RETRY_WINDOW_MS,
): Long? {
    if (nextRetryNumber < 1 || nextRetryNumber > maxRetries) return null
    val deadlineMs = firstFailureMonotonicMs + windowMs
    if (nowMonotonicMs >= deadlineMs) return null
    val targetSlotMs = firstFailureMonotonicMs + (nextRetryNumber.toLong() * windowMs) / (maxRetries + 1L)
    return (targetSlotMs - nowMonotonicMs).coerceAtLeast(0L)
}

/**
 * Resolves the 3-state [RetryWindowBudget] so the attempt executor never confuses "initial
 * request" with "window expired".
 */
internal fun resolveRetryWindowBudget(
    firstFailureMonotonicMs: Long?,
    nowMonotonicMs: Long,
    windowMs: Long = TASK_GENERATION_RETRY_WINDOW_MS,
): RetryWindowBudget {
    val anchor = firstFailureMonotonicMs ?: return RetryWindowBudget.Initial
    val remaining = (anchor + windowMs) - nowMonotonicMs
    return if (remaining > 0L) RetryWindowBudget.Bounded(remaining) else RetryWindowBudget.Expired
}

/**
 * Pure recovery for a failed model step: only tools that never executed may be moved to Denied.
 * Already-executed tools (notably `task_wait`, whose output is the completed task snapshot) keep
 * their approval state and output so a later transport error cannot rewrite them as "Denied".
 */
internal fun markUnexecutedToolsFailedAfterGenerationError(
    messages: List<UIMessage>,
    failure: Throwable,
): List<UIMessage> {
    val lastMsg = messages.lastOrNull() ?: return messages
    if (lastMsg.role != MessageRole.ASSISTANT) return messages
    var changed = false
    val newParts = lastMsg.parts.map { part ->
        if (part is UIMessagePart.Tool &&
            !part.isExecuted &&
            (part.approvalState is ToolApprovalState.Auto ||
                part.approvalState is ToolApprovalState.Pending)
        ) {
            changed = true
            part.copy(
                approvalState = ToolApprovalState.Denied(
                    "generation_failed_before_execution: ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}"
                )
            )
        } else {
            part
        }
    }
    if (!changed) return messages
    return messages.dropLast(1) + lastMsg.copy(parts = newParts)
}

/**
 * Provider/model output occasionally carries duplicate or blank tool-call ids. The previous
 * `check(callIds.size == callIds.toSet().size)` crashed the whole turn. Repair ids deterministically
 * while preserving every tool call and its output so both calls can execute independently.
 */
internal fun repairDuplicateToolCallIds(messages: List<UIMessage>): List<UIMessage> {
    var messagesChanged = false
    val repaired = messages.map { msg ->
        val tools = msg.parts.filterIsInstance<UIMessagePart.Tool>()
        if (tools.isEmpty()) return@map msg
        val reserved = tools.mapNotNull { it.toolCallId.takeIf(String::isNotBlank) }.toMutableSet()
        val seen = HashSet<String>()
        var duplicateCounter = 0
        var msgChanged = false
        val newParts = msg.parts.map { part ->
            if (part !is UIMessagePart.Tool) {
                part
            } else {
                val id = part.toolCallId
                if (id.isNotBlank() && seen.add(id)) {
                    part
                } else {
                    msgChanged = true
                    duplicateCounter += 1
                    val base = id.takeIf(String::isNotBlank)?.let { "$it-dup" } ?: "call"
                    var candidate = "$base-$duplicateCounter"
                    while (!reserved.add(candidate)) {
                        duplicateCounter += 1
                        candidate = "$base-$duplicateCounter"
                    }
                    seen.add(candidate)
                    part.copy(toolCallId = candidate)
                }
            }
        }
        if (msgChanged) {
            messagesChanged = true
            msg.copy(parts = newParts)
        } else {
            msg
        }
    }
    return if (messagesChanged) repaired else messages
}

/** Input/output tokens [after] gained over [before]; a different message counts in full. */
internal fun usageAddedSince(before: UIMessage?, after: UIMessage): Pair<Long, Long> {
    val total = after.usage?.accumulated() ?: return 0L to 0L
    val base = before?.takeIf { it.id == after.id }?.usage?.accumulated()
    return (total.promptTokens.toLong() - (base?.promptTokens ?: 0)).coerceAtLeast(0L) to
        (total.completionTokens.toLong() - (base?.completionTokens ?: 0)).coerceAtLeast(0L)
}

internal fun canonicalToolInput(input: String): String {
    val trimmed = input.trim().ifEmpty { "{}" }
    return runCatching {
        canonicalJsonElement(Json.parseToJsonElement(trimmed))
    }.getOrElse {
        trimmed.replace(Regex("\\s+"), " ")
    }
}

private fun canonicalJsonElement(element: JsonElement): String = when (element) {
    is JsonObject -> element.keys.sorted().joinToString(prefix = "{", postfix = "}") { key ->
        "${JsonPrimitive(key)}:${canonicalJsonElement(element.getValue(key))}"
    }
    is JsonArray -> element.joinToString(prefix = "[", postfix = "]") { canonicalJsonElement(it) }
    else -> element.toString()
}

internal fun toolCallSignature(toolName: String, input: String): String =
    "$toolName::${canonicalToolInput(input)}"

/** Request-only: never persist a synthetic user turn or count it towards the next streak. */
internal fun dispatchReminder(messages: List<UIMessage>): UIMessage? {
    var consecutive = 0
    for (message in messages.asReversed()) {
        if (message.role == MessageRole.USER && !message.isSynthetic) break
        if (message.role != MessageRole.ASSISTANT) continue
        for (tool in message.getTools().asReversed()) {
            if (!tool.isExecuted) continue
            if (tool.toolName.startsWith("task_") &&
                tool.toolName in me.rerere.rikkahub.data.bot.CapabilityPackCatalog.MAIN_BOT_ORCHESTRATION_TOOLS
            ) return null
            if (++consecutive > 4) {
                return UIMessage(
                    role = MessageRole.USER,
                    isSynthetic = true,
                    parts = listOf(UIMessagePart.Text(
                        "<system_reminder>You are the dispatcher. Stop doing the work yourself. " +
                            "Use task_dispatch now for remaining work, pass along what you already learned, " +
                            "and coordinate existing workers instead of duplicating their work. " +
                            "Respect any user restriction on delegation.</system_reminder>"
                    )),
                )
            }
        }
    }
    return null
}

/** Counts loop_detected envelopes already injected earlier in the current user turn. */
internal fun countLoopGuardTripsInTurn(messages: List<UIMessage>): Int {
    val turnStart = messages.indexOfLast { it.role == MessageRole.USER }.coerceAtLeast(0)
    return messages.subList(turnStart, messages.size).sumOf { msg ->
        msg.parts.filterIsInstance<UIMessagePart.Tool>().count { tool ->
            tool.isExecuted && tool.output.filterIsInstance<UIMessagePart.Text>().any { text ->
                val obj = runCatching { Json.parseToJsonElement(text.text) as? JsonObject }.getOrNull()
                (obj?.get("error") as? JsonPrimitive)?.content == "loop_detected"
            }
        }
    }
}

internal enum class GenerationFailureKind {
    UNKNOWN_HOST,
    TIMEOUT,
    UNREACHABLE,
    DISCONNECTED,
    OTHER,
}

internal fun classifyGenerationFailure(failure: Throwable): GenerationFailureKind {
    val chain = generateSequence(failure) { it.cause }.take(8).toList()
    if (chain.any { it is UnknownHostException }) return GenerationFailureKind.UNKNOWN_HOST
    if (chain.any { it is SocketTimeoutException || it is TimeoutCancellationException }) {
        return GenerationFailureKind.TIMEOUT
    }
    for (cause in chain) {
        val text = (cause.message.orEmpty() + " " + cause.javaClass.simpleName).lowercase()
        when {
            "timed out" in text || "timeout" in text -> return GenerationFailureKind.TIMEOUT
            "unreachable" in text || "no route" in text || "refused" in text ||
                "failed to connect" in text || "econnrefused" in text || "enetunreach" in text ->
                return GenerationFailureKind.UNREACHABLE
            "abort" in text || "reset" in text || "broken pipe" in text ||
                "socket closed" in text || "connection closed" in text || "stream closed" in text ||
                "unexpected end of stream" in text || "shutdown" in text ||
                "econnaborted" in text || "econnreset" in text ->
                return GenerationFailureKind.DISCONNECTED
            cause is ConnectException -> return GenerationFailureKind.UNREACHABLE
            cause is SocketException -> return GenerationFailureKind.DISCONNECTED
        }
    }
    return GenerationFailureKind.OTHER
}

internal fun generationNetworkErrorRes(kind: GenerationFailureKind): Int? = when (kind) {
    GenerationFailureKind.UNKNOWN_HOST -> me.rerere.rikkahub.R.string.chat_generation_network_unknown_host
    GenerationFailureKind.TIMEOUT -> me.rerere.rikkahub.R.string.chat_generation_network_timeout
    GenerationFailureKind.UNREACHABLE -> me.rerere.rikkahub.R.string.chat_generation_network_unreachable
    GenerationFailureKind.DISCONNECTED -> me.rerere.rikkahub.R.string.chat_generation_network_disconnected
    GenerationFailureKind.OTHER -> null
}

internal class GenerationNetworkException(
    message: String,
    cause: Throwable,
) : IOException(message, cause)

internal fun localizedGenerationFailure(context: Context, failure: Throwable): Throwable {
    if (failure is GenerationNetworkException) return failure
    val resId = generationNetworkErrorRes(classifyGenerationFailure(failure)) ?: return failure
    return GenerationNetworkException(context.getString(resId), failure)
}

/**
 * Pure retryable step driver used by [GenerationLoop.generateText] and directly testable in JVM
 * unit tests. Re-drains [drainSteer] before every attempt (including retries after rollback) so
 * concurrent user steer messages arriving during a failed attempt or retry backoff are included
 * in the retry request itself rather than dropped or overwritten.
 *
 * Interactive (main Bot / task_wait continuation) steps also get the bounded outer retry window,
 * but unlike task workers they never replay an attempt once meaningful output has been emitted.
 * [onBeforeRetry] receives the remaining window budget so callers can wait (bounded) for Doze /
 * network recovery while keeping FGS/WakeLock alive.
 */
internal suspend fun runTaskRetryableModelStep(
    initialMessages: List<UIMessage>,
    isTaskSession: Boolean,
    drainSteer: () -> List<UIMessage>,
    onSteerInjected: suspend (List<UIMessage>) -> Unit,
    onRollback: suspend (baselineMessages: List<UIMessage>, rollbackIds: Set<Uuid>) -> Unit,
    onRetryScheduled: (retryNumber: Int, delayMs: Long, failure: Throwable) -> Unit,
    onRecovered: () -> Unit,
    monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    sleepMs: suspend (Long) -> Unit = { delay(it) },
    attemptExecution: suspend (requestMessages: List<UIMessage>, budget: RetryWindowBudget) -> List<UIMessage>,
    currentAttemptMessages: () -> List<UIMessage>,
    maxRetries: Int = TASK_GENERATION_MAX_RETRIES,
    retryWindowMs: Long = TASK_GENERATION_RETRY_WINDOW_MS,
    attemptProducedMeaningfulOutput: () -> Boolean = { false },
    onBeforeRetry: suspend (remainingMs: Long) -> Unit = {},
): List<UIMessage> {
    var stepBaselineMessages = initialMessages
    val stepBaselineIds = stepBaselineMessages.mapTo(HashSet()) { it.id }
    var taskRetryAttempt = 0
    var firstFailureMonotonicMs: Long? = null
    var activeRetryWindowMs = retryWindowMs
    var lastFailure: Throwable? = null

    while (true) {
        currentCoroutineContext().ensureActive()
        val steered = drainSteer()
        if (steered.isNotEmpty()) {
            stepBaselineMessages = mergeSteeredMessages(stepBaselineMessages, steered)
            steered.forEach { stepBaselineIds.add(it.id) }
            onSteerInjected(stepBaselineMessages)
        }
        val budget = resolveRetryWindowBudget(
            firstFailureMonotonicMs,
            monotonicClockMs(),
            activeRetryWindowMs,
        )
        val produced = try {
            // Budget the entire attempt, including preparation. A deadline is a request
            // failure, not a cancellation of the parent generation or approval turn.
            when (budget) {
                RetryWindowBudget.Initial -> attemptExecution(stepBaselineMessages, budget)
                is RetryWindowBudget.Bounded -> withTimeoutOrNull(budget.remainingMs) {
                    attemptExecution(stepBaselineMessages, budget)
                }
                RetryWindowBudget.Expired -> null
            }
        } catch (attemptError: Throwable) {
            // Retry-After is relative to when the failed response was observed, not to when the
            // retry loop reaches its scheduling point. Record monotonic observation time before
            // rollback or onBeforeRetry waits so that elapsed time is deducted from Retry-After.
            val failureObservedAtMs = monotonicClockMs()
            currentCoroutineContext().ensureActive()
            val failure = if (attemptError is TimeoutCancellationException) {
                IOException("Model request timed out", attemptError)
            } else attemptError
            val retryable = if (isTaskSession) {
                shouldRetryTaskGenerationFailure(attemptError, taskRetryAttempt, maxRetries = maxRetries)
            } else {
                shouldRetryInteractiveGenerationFailure(
                    failure = attemptError,
                    retryAttempt = taskRetryAttempt,
                    maxRetries = maxRetries,
                    receivedMeaningfulOutput = attemptProducedMeaningfulOutput(),
                )
            }
            if (!retryable) {
                throw failure
            }
            lastFailure = failure
            val anchor = firstFailureMonotonicMs ?: failureObservedAtMs.also { firstFailureMonotonicMs = it }
            val rollbackIds = currentAttemptMessages().map { it.id }
                .filterTo(LinkedHashSet()) { it !in stepBaselineIds }
            // Steers are already in the transcript. Drain them at the next attempt so
            // onSteerInjected also clears stale authorization evidence.
            onRollback(stepBaselineMessages, rollbackIds)
            taskRetryAttempt++

            val admissionTimeout = isOpenRouterAdmissionTimeout(failure)
            val effectiveWindowMs = effectiveRetryWindowMs(retryWindowMs, admissionTimeout)
            val reservedAttemptBudgetMs = if (admissionTimeout) MIN_ADMISSION_ATTEMPT_BUDGET_MS else 0L
            val deadlineMs = anchor + effectiveWindowMs
            fun remainingBudgetMs(): Long = deadlineMs - monotonicClockMs()

            val serverRetryAfterMs = retryAfterMsFromFailure(failure)?.let { retryAfter ->
                if (admissionTimeout) {
                    retryAfter.coerceAtMost(MAX_ADMISSION_RETRY_AFTER_MS)
                } else {
                    retryAfter
                }
            }
            fun delayLeavesAttemptBudget(delayMs: Long, remainingWindowMs: Long): Boolean =
                if (admissionTimeout) {
                    delayMs <= remainingWindowMs - reservedAttemptBudgetMs
                } else {
                    delayMs < remainingWindowMs
                }
            val initialNowMs = monotonicClockMs()
            val initialRemainingWindowMs = deadlineMs - initialNowMs
            if (initialRemainingWindowMs <= 0L) throw failure
            val initialRetryAfterRemainingMs = serverRetryAfterMs?.let {
                remainingRetryAfterMs(it, failureObservedAtMs, initialNowMs)
            }
            // Cannot honor the server's Retry-After delay inside the bounded retry budget while
            // leaving the attempt a real response budget; surface the original failure instead
            // of violating Retry-After or starting a doomed tiny attempt.
            if (initialRetryAfterRemainingMs != null &&
                !delayLeavesAttemptBudget(initialRetryAfterRemainingMs, initialRemainingWindowMs)
            ) {
                throw failure
            }
            onBeforeRetry(initialRemainingWindowMs)
            currentCoroutineContext().ensureActive()
            // onBeforeRetry can wait for network recovery (up to 15s) and onRollback may have
            // waited too. Use a single clock snapshot to recompute both the window budget and
            // the Retry-After remainder after deducting everything already waited.
            val nowMs = monotonicClockMs()
            val remainingWindowMs = deadlineMs - nowMs
            if (remainingWindowMs <= 0L) throw failure
            val retryAfterRemainingMs = serverRetryAfterMs?.let {
                remainingRetryAfterMs(it, failureObservedAtMs, nowMs)
            }
            if (retryAfterRemainingMs != null &&
                !delayLeavesAttemptBudget(retryAfterRemainingMs, remainingWindowMs)
            ) {
                throw failure
            }
            val retryDelayMs = if (admissionTimeout) {
                retryAfterRemainingMs ?: ADMISSION_RETRY_DELAYS_MS[
                    (taskRetryAttempt - 1).coerceIn(0, ADMISSION_RETRY_DELAYS_MS.lastIndex)
                ]
            } else {
                val baseRetryDelayMs = computeTaskRetryDelayMs(
                    anchor,
                    nowMs,
                    taskRetryAttempt,
                    maxRetries = maxRetries,
                    windowMs = retryWindowMs,
                ) ?: throw failure
                maxOf(baseRetryDelayMs, retryAfterRemainingMs ?: 0L)
            }
            // The sleep must leave time for the next attempt inside the budget. If it cannot,
            // propagate the original failure rather than sleeping past the budget and later
            // replacing it with a generic "retry window exhausted" error.
            if (!delayLeavesAttemptBudget(retryDelayMs, remainingWindowMs)) throw failure
            onRetryScheduled(taskRetryAttempt, retryDelayMs, failure)
            if (retryDelayMs > 0L) sleepMs(retryDelayMs)
            currentCoroutineContext().ensureActive()
            if (remainingBudgetMs() <= 0L) throw failure
            activeRetryWindowMs = effectiveWindowMs
            continue
        }
        currentCoroutineContext().ensureActive()
        if (produced == null) throw lastFailure ?: IOException("Model retry window exhausted")
        onRecovered()
        return produced
    }
}

internal fun hasMeaningfulAssistantOutput(message: UIMessage?): Boolean {
    if (message == null || message.role != MessageRole.ASSISTANT) return false
    return message.parts.any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            is UIMessagePart.Tool -> true
            is UIMessagePart.Image -> part.url.isNotBlank()
            is UIMessagePart.Video -> part.url.isNotBlank()
            is UIMessagePart.Audio -> part.url.isNotBlank()
            is UIMessagePart.Document -> part.url.isNotBlank()
            else -> false
        }
    }
}

internal fun shouldRetryGenerationStreamFailure(
    failure: Throwable,
    retryAttempt: Long,
    maxRetries: Int,
    receivedMeaningfulOutput: Boolean,
): Boolean {
    if (receivedMeaningfulOutput || retryAttempt >= maxRetries.coerceAtLeast(0).toLong()) {
        return false
    }
    if (generateSequence(failure) { it.cause }.take(8).any { it is ResponseStreamErrorException } ||
        isContextLimitFailure(failure)
    ) {
        return false
    }
    if (isNonRetryableClientError(failure)) {
        return false
    }
    if (isQuotaExhaustedFailure(failure)) {
        return false
    }
    if (isOpenRouterAdmissionTimeout(failure)) {
        return retryAttempt < OPENROUTER_ADMISSION_MAX_RETRIES
    }
    if (isNonAdmissionLimitSourceRateLimit(failure)) {
        return false
    }
    // Retry provider, parsing, and local processing failures alike. Cancellation is kept
    // out of the retry loop so stop-generation and parent-scope cancellation propagate.
    return !isCancellationFailure(failure)
}

/**
 * Outer retry policy for interactive (main Bot / task_wait continuation) model steps.
 * Never replays once meaningful output has already been emitted. Unlike the cheaper inner
 * stream retry guard, this policy spends up to a 12-attempt / 60-second budget, so it only
 * retries transient network/transport failures and retryable provider HTTP statuses.
 * Deterministic programming, parsing, and state failures (NPE, IllegalStateException,
 * serialization/JSON decoding errors, ...) fail immediately instead of burning quota/time.
 */
internal fun shouldRetryInteractiveGenerationFailure(
    failure: Throwable,
    retryAttempt: Int,
    maxRetries: Int = TASK_GENERATION_MAX_RETRIES,
    receivedMeaningfulOutput: Boolean = false,
): Boolean {
    if (failure is Error) return false
    if (receivedMeaningfulOutput || retryAttempt >= maxRetries.coerceAtLeast(0)) return false
    val chain = generateSequence(failure) { it.cause }.take(8).toList()
    val cancellation = chain.firstOrNull { it is CancellationException }
    if (cancellation != null) return cancellation is TimeoutCancellationException
    if (isCancellationFailure(failure)) return false
    if (chain.any { it is ResponseStreamErrorException } || isContextLimitFailure(failure)) return false
    if (isNonRetryableClientError(failure)) return false
    if (isQuotaExhaustedFailure(failure)) return false
    if (isOpenRouterAdmissionTimeout(failure)) {
        return retryAttempt < OPENROUTER_ADMISSION_MAX_RETRIES
    }
    if (isNonAdmissionLimitSourceRateLimit(failure)) return false
    return isRetryableInteractiveTransportFailure(failure, chain)
}

private fun isRetryableInteractiveTransportFailure(
    failure: Throwable,
    chain: List<Throwable>,
): Boolean {
    if (chain.any { it is GenerationNetworkException }) return true
    if (chain.any { cause ->
            cause is UnknownHostException ||
                cause is SocketTimeoutException ||
                cause is ConnectException ||
                cause is SocketException ||
                cause is ProtocolException ||
                cause is InterruptedIOException ||
                cause is EOFException ||
                cause is SSLException ||
                cause is ClosedChannelException ||
                cause is UnresolvedAddressException
        }
    ) {
        return true
    }
    // HttpException is already filtered for deterministic 4xx / context-limit / quota above;
    // 5xx, the retryable 4xx codes, and unknown-status provider errors keep their retry budget.
    if (chain.any { it is HttpException }) return true
    // Generic IOExceptions are usually OkHttp/network transport failures. Only retry them when
    // the shared classifier recognizes a transport reason (connection reset/abort, timeout,
    // stream closed, ...) or they are our own empty-generation sentinel. Other IOException
    // subtypes (SerializationException is not IOException, but local file/system IO can be)
    // remain deterministic and fail fast.
    if (chain.any { it is IOException }) {
        if (classifyGenerationFailure(failure) != GenerationFailureKind.OTHER) return true
        if (chain.any { it is IOException && it.message.orEmpty().contains("without meaningful output", ignoreCase = true) }) {
            return true
        }
        if (chain.any { it is IOException && isRetryableProviderTransportMessage(it.message.orEmpty()) }) {
            return true
        }
    }
    // Several providers report non-streaming HTTP failures as a raw Exception/RuntimeException
    // ("Failed to get response: 503 ..."), and Response API reports stream failures the same way
    // through IOException. Recognize only those provider transport shapes and only for retryable
    // HTTP statuses; subclasses (NPE, IllegalStateException, serialization errors) stay fail-fast.
    if (chain.any {
            it.javaClass == Exception::class.java || it.javaClass == RuntimeException::class.java
        } &&
        chain.any { isRetryableProviderTransportMessage(it.message.orEmpty()) }
    ) {
        return true
    }
    return false
}

private val HTTP_STATUS_IN_MESSAGE = Regex("""\(HTTP (\d{3})\)""")

private fun isRetryableProviderTransportMessage(message: String): Boolean {
    val trimmed = message.trim()
    if (trimmed.startsWith("Failed to get response:", ignoreCase = true)) {
        val status = trimmed.substringAfter(':').trim().takeWhile { it.isDigit() }.toIntOrNull()
        return status == null || status >= 500 || status in RETRYABLE_4XX_STATUS_CODES
    }
    if (trimmed.startsWith("Response stream failed", ignoreCase = true)) {
        val status = HTTP_STATUS_IN_MESSAGE.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return status == null || status >= 500 || status in RETRYABLE_4XX_STATUS_CODES
    }
    return trimmed.equals("Stream failed", ignoreCase = true)
}

// A 4xx other than the RETRYABLE_4XX_STATUS_CODES exceptions is deterministic: the same
// request will fail the same way on every retry. 5xx and failures with no known status code
// (most providers don't attach one) keep the existing retry behaviour.
private fun isNonRetryableClientError(failure: Throwable): Boolean =
    failure.httpExceptionsInChain()
        .mapNotNull { it.statusCode }
        .any { it in 400..499 && it !in RETRYABLE_4XX_STATUS_CODES }

// 429 is normally in RETRYABLE_4XX_STATUS_CODES because it usually signals ordinary rate
// limiting, which is worth retrying. But a 429 that also carries a RESOURCE_EXHAUSTED marker
// means the account is quota-blocked server-side (CCA returns this instantly): the same
// request will fail the same way on every retry, so retrying just burns time and requests.
private val QUOTA_EXHAUSTED_MARKERS = listOf(
    "resource exhausted",
    "resource has been exhausted",
)

private fun isQuotaExhaustedFailure(failure: Throwable): Boolean {
    val chain = failure.causeChain().toList()
    if (chain.filterIsInstance<HttpException>().none { it.statusCode == 429 }) {
        return false
    }
    return chain.any { cause ->
        val text = (cause.message.orEmpty() + " " + cause.toString())
            .lowercase()
            .replace('_', ' ')
        QUOTA_EXHAUSTED_MARKERS.any { marker -> marker in text }
    }
}

private fun isContextLimitFailure(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }
        .take(8)
        .any { cause ->
            val text = (cause.message.orEmpty() + " " + cause.toString())
                .lowercase()
                .replace('_', ' ')
            "context length exceeded" in text ||
                "maximum context length" in text ||
                "maximum context window" in text
        }

private fun generationStreamRetryDelayMs(retryAttempt: Long, failure: Throwable? = null): Long {
    if (failure != null) {
        admissionRetryDelayMs(failure, (retryAttempt + 1).toInt())?.let { return it }
    }
    return ((retryAttempt + 1) * GENERATION_STREAM_RETRY_INITIAL_DELAY_MS)
        .coerceAtMost(GENERATION_STREAM_RETRY_MAX_DELAY_MS)
}

private fun retryFailureReason(failure: Throwable): String =
    generateSequence(failure) { it.cause }
        .mapNotNull { it.message?.trim()?.takeIf(String::isNotBlank) }
        .firstOrNull()
        ?.replace(Regex("\\s+"), " ")
        ?.take(240)
        ?: failure.javaClass.simpleName

private fun generationFailureNetworkLabel(context: Context, failure: Throwable): String? {
    val resId = generationNetworkErrorRes(classifyGenerationFailure(failure)) ?: return null
    return context.getString(resId)
}

private fun retryStatusText(
    context: Context,
    retryNumber: Long,
    maxRetries: Int,
    failure: Throwable,
): String {
    val networkLabel = generationFailureNetworkLabel(context, failure)
    return if (networkLabel != null) {
        context.getString(
            me.rerere.rikkahub.R.string.chat_generation_network_retrying,
            networkLabel,
            retryNumber,
            maxRetries,
        )
    } else {
        context.getString(
            me.rerere.rikkahub.R.string.chat_page_retrying,
            retryNumber,
            maxRetries,
            retryFailureReason(failure),
        )
    }
}

private fun clearRetryStatus(processingStatus: MutableStateFlow<String?>) {
    processingStatus.value = null
}

// Marks the retry loop's "meaningful output already arrived" flag. Only chunks that carry
// actual model output (text/reasoning/tool/image content, or annotations) count - the bare
// Start/End markers and Usage/Finish bookkeeping chunks don't, mirroring the old
// choice.delta/message.parts.isNotEmpty() check against the pre-refactor chunk shape.
internal fun isMeaningfulStreamChunk(chunk: StreamChunk): Boolean = when (chunk) {
    is StreamChunk.TextDelta -> chunk.text.isNotBlank()
    is StreamChunk.ReasoningDelta -> chunk.text.isNotBlank()
    // Some providers emit no argument deltas at all for a zero-argument tool.
    is StreamChunk.ToolCallStart -> chunk.toolName.isNotBlank()
    is StreamChunk.ToolCallDelta -> chunk.toolNameDelta.isNotBlank() || chunk.inputDelta.isNotBlank()
    is StreamChunk.ImageDelta -> chunk.data.isNotBlank()
    is StreamChunk.ImageSnapshot -> chunk.data.isNotBlank()
    is StreamChunk.ServerToolStart,
    is StreamChunk.ServerToolInputDelta,
    is StreamChunk.ServerToolEnd -> true
    is StreamChunk.Annotations -> chunk.annotations.isNotEmpty()
    else -> false
}

private suspend fun <T> retryGenerationTransportRequest(
    maxRetries: Int,
    onRetry: (retryNumber: Long, failure: Throwable) -> Unit = { _, _ -> },
    request: suspend () -> T,
): T {
    var retryAttempt = 0L
    while (true) {
        try {
            return request()
        } catch (failure: Throwable) {
            if (!shouldRetryGenerationStreamFailure(
                    failure = failure,
                    retryAttempt = retryAttempt,
                    maxRetries = maxRetries,
                    receivedMeaningfulOutput = false,
                )) {
                throw failure
            }
            val delayMs = generationStreamRetryDelayMs(retryAttempt, failure)
            Log.w(
                TAG,
                "buffered stream generation: retrying after failure " +
                    "(${retryAttempt + 1}/$maxRetries) in ${delayMs}ms",
                failure,
            )
            onRetry(retryAttempt + 1, failure)
            delay(delayMs)
            retryAttempt++
        }
    }
}

// Search results are bounded by the configured result count; citations and model input need the full JSON.
internal fun shouldTruncateToolOutput(toolName: String, totalChars: Int, hasShellAccess: Boolean): Boolean =
    toolName != "search_web" && hasShellAccess && totalChars > MAX_TOOL_OUTPUT_CHARS

/**
 * Replace older tool-result `Image` parts with a small text elision so the same JPEGs
 * aren't re-encoded into base64 on every subsequent step. We keep the
 * [IMAGE_KEEP_LAST_N_TOOL_RESULTS] most-recent tool-result-bearing assistant messages
 * verbatim and elide everything older. User uploads (`role=USER`) are NEVER elided —
 * those are real input the model needs to reason over. Assistant-generated images
 * (model image-gen output) are also kept verbatim as those are visible product, not
 * intermediate reasoning state.
 */
private fun List<UIMessage>.ageOldToolImages(): List<UIMessage> {
    var toolResultsWithImagesSeen = 0
    return this.asReversed().map { msg ->
        if (msg.role == MessageRole.USER) return@map msg
        val hasImageInTool = msg.parts.any { p ->
            p is UIMessagePart.Tool && p.output.any { it is UIMessagePart.Image }
        }
        if (!hasImageInTool) return@map msg
        toolResultsWithImagesSeen++
        if (toolResultsWithImagesSeen <= IMAGE_KEEP_LAST_N_TOOL_RESULTS) return@map msg
        val newParts = msg.parts.map { part ->
            if (part is UIMessagePart.Tool) {
                val newOutput = part.output.map { o ->
                    if (o is UIMessagePart.Image) {
                        UIMessagePart.Text(
                            "[image elided — original at ${o.url}; superseded by newer screenshots]"
                        )
                    } else o
                }
                part.copy(output = newOutput)
            } else part
        }
        msg.copy(parts = newParts)
    }.asReversed()
}

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>,
        // The collector must acknowledge this snapshot only after it is durable.
        @kotlinx.serialization.Transient val toolExecutionPersistenceAck: CompletableDeferred<Unit>? = null,
        // Message IDs created by a failed streaming attempt that must be pruned from persistent
        // conversation nodes before retrying (preserving any concurrent user steer messages).
        @kotlinx.serialization.Transient val rollbackMessageIds: Set<Uuid> = emptySet(),
    ) : GenerationChunk
}

internal suspend fun reviewForPermissionMode(
    mode: ChatPermissionMode?,
    currentMode: suspend () -> ChatPermissionMode?,
    review: suspend () -> ToolReviewResult,
): ToolReviewResult? = when (mode) {
    null, ChatPermissionMode.MANUAL -> null
    ChatPermissionMode.FULL_ACCESS -> ToolReviewResult.allow("full_access")
    ChatPermissionMode.AUTO_REVIEW -> {
        val result = review()
        if (currentMode() != mode) {
            ToolReviewResult.askUser("permission_mode_changed")
        } else {
            result
        }
    }
}

/**
 * Pure auto-execution decision shared by GenerationLoop and unit tests. Delegates to the
 * single unified decision core ([ToolApprovalDecision]) which is fail-closed for unknown /
 * sensitive tools and keeps the NO_ALWAYS_ALLOW guarantee even if a review callback ever
 * returns ALLOW: in interactive non-FULL_ACCESS modes such tools must still pause for explicit
 * user approval. Headless callers (mode == null with shouldAutoApprove) keep their existing
 * auto-approval path.
 */
internal fun isAutoCallAllowed(
    toolName: String,
    mode: ChatPermissionMode?,
    review: ToolReviewResult?,
    effectiveNeedsApproval: Boolean,
    autoApproved: Boolean,
    args: JsonObject? = null,
): Boolean = ToolApprovalDecision.evaluateInteractive(
    mode = mode,
    toolName = toolName,
    args = args,
    review = review,
    effectiveNeedsApproval = effectiveNeedsApproval,
    autoApproved = autoApproved,
).action == ToolReviewAction.ALLOW

internal suspend fun persistToolExecutionState(
    messages: List<UIMessage>,
    emit: suspend (GenerationChunk.Messages) -> Unit,
) {
    val acknowledged = CompletableDeferred<Unit>()
    emit(GenerationChunk.Messages(messages, acknowledged))
    acknowledged.await()
}

internal fun UIMessagePart.Tool.awaitApprovalBeforeExecution(): UIMessagePart.Tool = copy(
    approvalState = ToolApprovalState.Pending,
    executionStartedAt = null,
)

private fun List<UIMessage>.withUpdatedTools(tools: List<UIMessagePart.Tool>): List<UIMessage> {
    val replacements = tools.associateBy { it.toolCallId }
    val message = last()
    return dropLast(1) + message.copy(parts = message.parts.map { part ->
        if (part is UIMessagePart.Tool) replacements[part.toolCallId] ?: part else part
    })
}

private const val TAG_GH_LOOP = "GenHandlerLoop"

/**
 * If the model calls the same tool with the same exact JSON args this many times within a
 * single user turn, we refuse the next execution and inject a "loop_detected" envelope. The
 * threshold is INCLUSIVE of the prior occurrences, so a value of 3 means: first call runs,
 * second call runs, third call runs — fourth identical call is blocked. Picked low enough
 * that runaway loops can't drain the user's API tokens but high enough to allow legitimate
 * retries (a notification key going stale between read and dismiss, etc.).
 */
private const val LOOP_GUARD_REPEAT_THRESHOLD = 3

// There is no generation-loop wall-clock budget or shared per-tool execution timeout.
// Individual tools may enforce operation-specific timeouts. A single user turn terminates
// when the model finishes or one of the bounded guards fires: the loop guard
// (identical-call detection), hardline guard, or user Stop / coroutine cancellation. The
// legacy maxToolSteps cap is fixed at 0 (unlimited) so long tasks are not truncated.

/** A configured value of zero removes the per-turn tool-step limit. */
internal fun hasToolStepBudgetRemaining(stepIndex: Int, maxSteps: Int): Boolean =
    maxSteps == 0 || stepIndex < maxSteps

/**
 * Max number of times the loop guard can trip in a single turn before we force-end the
 * turn entirely. Prevents the "model keeps trying different tools, each gets loop-detected"
 * pattern that produced the 27-step / 141K-token disaster: one trip means the model is
 * confused; six trips means it's not coming back.
 */
private const val MAX_LOOP_GUARD_TRIPS_PER_TURN = 6

/**
 * Number of most-recent tool-result-bearing messages whose `Image` parts are kept
 * verbatim in the prompt. Older tool-result images are replaced with a small text
 * elision so the same JPEG isn't re-encoded into base64 on every step. Without this
 * a screen-automation turn that takes 5 screenshots makes the provider re-pay
 * ~1–2MB × 5 base64 encode + upload on every subsequent step.
 *
 * 2 is the smallest value that lets the model do "look at this screenshot, decide
 * action; take new screenshot, compare" — needs both the previous and the current
 * screenshot in context. Anything older has been superseded.
 */
private const val IMAGE_KEEP_LAST_N_TOOL_RESULTS = 2

/**
 * Some read-only tools measure a real-time signal where re-calling after a TTL is
 * legitimate (battery drains, screens change, sensors update). For these, the loop guard
 * lets identical calls through if the most recent identical call is older than the TTL.
 * Without this, asking the model "what's the battery now?" after a previous reading just
 * regurgitates the stale value and the user has no idea.
 *
 * Tools NOT in this map are treated as side-effecting / idempotent-input: re-calling with
 * identical args is a loop, not a refresh. Add new freshness-sensitive tools here.
 */
private val FRESHNESS_TTL_MS_BY_TOOL: Map<String, Long> = mapOf(
    "get_battery_status" to 30_000L,
    "get_audio_info" to 30_000L,
    "get_telephony_info" to 30_000L,
    "get_wifi_info" to 30_000L,
    "get_storage_info" to 60_000L,
    "get_brightness" to 10_000L,
    "get_volume" to 10_000L,
    "get_location" to 30_000L,
    "get_time_info" to 5_000L,
    "read_sensor" to 5_000L,
    "read_window_tree" to 5_000L,
    "list_active_notifications" to 5_000L,
    "list_jobs" to 60_000L,
)

/**
 * UI-observation tools that read screen/device state without changing it. Used by the loop
 * guard's reset rule below: when the model drives a UI it runs an act-observe cycle and
 * naturally repeats the same observation call (read_window_tree with
 * identical args) after every action. Those repeats are progress, NOT a loop, so an
 * intervening ACTION (any executed tool NOT in this set) resets the observation repeat count.
 * Tools that ARE in this set do not reset each other, so a model that merely alternates
 * observers on a frozen screen still trips the guard (the token-drain case we must catch).
 *
 * This is the freshness-sensitive realtime readers plus find_node (the other pure screen
 * reader). Keep it to genuine read-only observers: wrongly adding an ACTION tool here would
 * stop it from resetting the counter and reintroduce the false-positive loop_detected.
 */
private val READ_ONLY_OBSERVATION_TOOLS: Set<String> =
    FRESHNESS_TTL_MS_BY_TOOL.keys + setOf("find_node", "task_wait", "task_list", "task_inspect")

/** One prior executed tool call in the current turn, in chronological order. */
internal data class PriorToolCall(
    val toolName: String,
    val signature: String,
    val epochMs: Long,
)

internal data class LoopGuardDecision(
    val block: Boolean,
    val priorOccurrences: Int,
)

/**
 * Pure, testable loop-detection decision, extracted from [GenerationLoop.generateText] so
 * the act-observe reset and freshness-TTL rules can be unit-tested without an Android Context.
 */
internal object LoopGuard {
    fun evaluate(
        priorCalls: List<PriorToolCall>,
        toolName: String,
        signature: String,
        nowMs: Long,
        threshold: Int = LOOP_GUARD_REPEAT_THRESHOLD,
        readOnlyTools: Set<String> = READ_ONLY_OBSERVATION_TOOLS,
        freshnessTtlMs: Map<String, Long> = FRESHNESS_TTL_MS_BY_TOOL,
    ): LoopGuardDecision {
        // For observation tools, only repeats since the most recent ACTION count: acting on
        // the world is progress, so identical observations taken before it are stale for
        // loop-detection purposes. Side-effecting tools count every identical call in the
        // turn (re-sending the same message 3x is a loop regardless of what ran between).
        val relevant = if (toolName in readOnlyTools) {
            val lastActionIdx = priorCalls.indexOfLast { it.toolName !in readOnlyTools }
            if (lastActionIdx >= 0) priorCalls.subList(lastActionIdx + 1, priorCalls.size)
            else priorCalls
        } else {
            priorCalls
        }
        val matching = relevant.filter { it.signature == signature }
        val priorOccurrences = matching.size
        if (priorOccurrences < threshold) return LoopGuardDecision(false, priorOccurrences)
        // Freshness-TTL bypass: a real-time reader re-called after its TTL is a refresh, not
        // a loop; let it through so the model gets a fresh reading instead of a stale one.
        val ttl = freshnessTtlMs[toolName]
        if (ttl != null && nowMs - matching.maxOf { it.epochMs } >= ttl) {
            return LoopGuardDecision(false, priorOccurrences)
        }
        return LoopGuardDecision(true, priorOccurrences)
    }
}

/**
 * On resume after a tool-approval decision, picks every tool from the same model step that
 * should execute now: the ones the user acted on ([UIMessagePart.Tool.canResumeExecution] -
 * Approved/Denied/Answered) plus any sibling that was classified `Auto` but never got to run
 * because the step broke early on a *different*, Pending sibling (#107 - otherwise those Auto
 * tools are orphaned forever and the model never learns their results). Order matches [tools],
 * i.e. the original call order. A tool still Pending is never included. This does not change
 * [canResumeToolExecution] itself - Auto stays false there ([ToolApprovalStateTest] and the
 * top-of-loop Pending-detection both rely on that); the inclusion happens only at this resume
 * call site.
 *
 * An Auto tool with [UIMessagePart.Tool.executionStartedAt] set is excluded from the "never
 * got to run" clause even though it isn't executed: that shape means a previous attempt was
 * interrupted mid-execute (see [UIMessagePart.Tool.isInterruptedAttempt]), not that it's
 * still waiting its turn. In production the top-of-generateText replay-safety pass already
 * flips that tool to Denied before this function runs, but this pure function must not rely
 * on that ordering to avoid re-running it.
 */
internal fun resumableToolsIncludingUnexecutedAuto(
    tools: List<UIMessagePart.Tool>,
): List<UIMessagePart.Tool> = tools.filter { tool ->
    tool.canResumeExecution ||
        (tool.approvalState is ToolApprovalState.Auto && !tool.isExecuted && tool.executionStartedAt == null)
}

/**
 * Merge steered user messages into the running turn's working message list. A steered
 * message is appended to the transcript before it is enqueued, so a message enqueued
 * into the tiny gap between "next generation snapshot read" and "steer queue cleared"
 * can appear in BOTH — deduplicate by message id so it is never injected twice.
 */
internal fun mergeSteeredMessages(
    messages: List<UIMessage>,
    steered: List<UIMessage>,
): List<UIMessage> {
    val existingIds = messages.mapTo(HashSet()) { it.id }
    return messages + steered.filter { it.id !in existingIds }
}

class GenerationLoop(
    private val usageRecorder: UsageRecorder,
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val memoryRepo: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val aiLoggingManager: AILoggingManager,
    private val systemPromptBuilder: SystemPromptBuilder,
    private val coreMemoryStore: me.rerere.rikkahub.data.bot.CoreMemoryStore? = null,
) {
    private val networkRecovery = GenerationNetworkRecovery(AndroidNetworkReadinessProbe(context))

    fun generateText(
        usageTag: UsageTag?,
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<AssistantMemory>? = null,
        tools: List<Tool> = emptyList(),
        // Fixed app-wide default (0 = no per-turn step limit). Kept as a parameter so callers
        // with an explicit bounded budget (e.g. task/turn overrides) can still pass one.
        maxSteps: Int = ToolRuntimeLimits.maxToolSteps,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        // Called after a tool result has been emitted and persisted, before the next model
        // request is built. The callback may return a compacted request history; the returned
        // list is request-only and does not replace the conversation's original messages.
        onAfterToolExecution: suspend (List<UIMessage>) -> List<UIMessage>? = { null },
        // P0-03: Invoked when a background Task Session tool pauses in ToolApprovalState.Pending
        // so the coordinator can pause the task's timeout clock and surface a Main Bot approval card.
        onBackgroundToolPending: (suspend (UIMessagePart.Tool) -> Unit)? = null,
        // Called immediately before every model request, including the request after a tool
        // result. ChatService uses this to reassert the foreground service before a background
        // continuation opens a new socket.
        onBeforeModelRequest: suspend () -> Unit = {},
        onCancelledSnapshot: (List<UIMessage>) -> Unit = {},
        // Returns true when the user has pre-approved [toolName] for this turn (e.g.
        // "Allow for this chat" or "Always Allow" granted earlier). When true, the loop
        // below skips the Pending flip and lets the tool execute. ChatService injects the
        // closure that reads ToolApprovalAllowList + ToolApprovalPreferences. Default
        // returns false so callers that don't care still get vanilla approval gating.
        isToolAutoApproved: suspend (toolName: String) -> Boolean = { false },
        // AUTO_REVIEW receives the parsed arguments as well as the tool name. It runs before
        // the ordinary needsApproval gate so privacy-sensitive, nominally-free tools are seen.
        reviewToolForAutoApproval: (suspend (
            toolName: String,
            args: JsonObject,
            needsApproval: Boolean,
            userIntent: String,
        ) -> ToolReviewResult)? = null,
        currentPermissionMode: suspend () -> ChatPermissionMode? = { null },
        // Explicit user consent required before provider-executed server tools are sent in
        // MANUAL approval mode. Default false keeps manual mode fail-closed.
        allowRemoteBuiltInToolsInManual: suspend () -> Boolean = { false },
        trustedUserIntent: String = "",
        persistToolState: Boolean = false,
        // Optional per-call addendum appended to the system prompt. Used by surfaces that
        // need the model to know runtime context (e.g. "you're talking via Telegram, the
        // chat_id is 12345") without polluting the user message body — without this the
        // preamble is replayed in user history every turn, burning ~80 tokens × N turns.
        systemAddendum: String? = null,
        fallbackSearchTools: Collection<Tool> = emptyList(),
        stablePromptForRequest: ((webSearch: Boolean, mediaSearch: Boolean) -> String?)? = null,
        includeProcessReporting: Boolean = true,
        allowMemoryWriteTool: Boolean = assistant.enableMemory,
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        prefixSnapshot: ConversationPrefixCache.Snapshot? = null,
        // ToolSearch hybrid: the context supplies tools discovered during earlier steps so
        // they are declared in the next provider request. Null for callers without ToolSearch.
        invocationContext: ToolInvocationContext? = null,
        // Steer hook: called just before every model call. Returns user messages sent
        // while this turn was running; they are injected into the working message list
        // so the model sees them at the NEXT step boundary (never mid-tool-call). The
        // provider drains a per-conversation queue — calling it claims the entries, so
        // callers must not invoke it more than once per boundary.
        pendingSteerProvider: (() -> List<UIMessage>)? = null,
    ): Flow<GenerationChunk> = flow {
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = usageRecorder.wrap(providerManager.getProviderByType(provider), usageTag)

        // Replay safety: scan the input messages for tools that were Approved + began
        // execution but never produced output (process killed mid-execute). Without this
        // pass, the loop below would treat them as "Approved, ready to run" and execute
        // them AGAIN on replay — could double-charge a remote, duplicate a message send,
        // re-overwrite a file. Flip them to Denied so the model sees a deterministic
        // envelope and decides whether to retry deliberately.
        var messages: List<UIMessage> = messages.map { msg ->
            val newParts = msg.parts.map { part ->
                if (part is UIMessagePart.Tool && part.isInterruptedAttempt) {
                    Log.w(TAG, "replay: ${part.toolName} (${part.toolCallId}) had executionStartedAt set with empty output → Denied(interrupted_unknown_outcome)")
                    part.copy(approvalState = ToolApprovalState.Denied(
                        "interrupted_unknown_outcome: a previous attempt to execute this tool started " +
                            "but did not complete (process killed mid-execute). The side effect MAY OR " +
                            "MAY NOT have happened. Verify the target state before retrying — do not " +
                            "blindly re-run the same call."
                    ))
                } else part
            }
            if (newParts == msg.parts) msg else msg.copy(parts = newParts)
        }

        var loopGuardTripCount = countLoopGuardTripsInTurn(messages)
        var userIntent = trustedUserIntent

        val convUuidForLimits = invocationContext?.callerConversationId?.let {
            runCatching { Uuid.parse(it) }.getOrNull()
        }
        val isTaskSession = invocationContext?.isTaskSession == true
        val allowLegacyPromptInjections = conversationId?.let { id ->
            id != me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID &&
                !isTaskSession &&
                !me.rerere.rikkahub.data.bot.MemoryCurationSessionRegistry.isCurationSession(id)
        } ?: true
        val effectiveMaxSteps = invocationContext?.maxToolStepsOverride ?: maxSteps
        var cumulativePromptTokens = convUuidForLimits?.let {
            me.rerere.rikkahub.data.bot.TaskExecutionRegistry.tokensInFor(it)
        } ?: 0L
        var cumulativeCompletionTokens = convUuidForLimits?.let {
            me.rerere.rikkahub.data.bot.TaskExecutionRegistry.tokensOutFor(it)
        } ?: 0L

        var stepIndex = convUuidForLimits?.let {
            me.rerere.rikkahub.data.bot.TaskExecutionRegistry.usedStepsFor(it)
        } ?: 0
        fun reportProgress() {
            // Live task progress telemetry (step count & cumulative tokens persisted across
            // approval pauses so resuming retains the exact remaining step budget).
            if (convUuidForLimits != null) {
                me.rerere.rikkahub.data.bot.TaskExecutionRegistry.reportStepProgress(
                    conversationId = convUuidForLimits,
                    steps = stepIndex,
                    tokensIn = cumulativePromptTokens,
                    tokensOut = cumulativeCompletionTokens,
                )
            }
        }
        fun recordCompletedStep() {
            stepIndex += 1
            reportProgress()
        }
        // Turn-scoped identifier shared across retries and tool-calling continuations within
        // this single turn (used by Codex for `x-codex-turn-state` sticky routing, which must
        // stay constant within a turn and reset on the next user turn).
        val turnId = Uuid.random().toString()
        while (hasToolStepBudgetRemaining(stepIndex, effectiveMaxSteps)) {
            val repairedMessages = repairDuplicateToolCallIds(messages)
            if (repairedMessages !== messages) {
                messages = repairedMessages
                emit(GenerationChunk.Messages(messages))
            }
            val messageBeforeRequest = messages.lastOrNull()
            // Repeated loop-guard trips mean the model is flailing: it bumps into the
            // guard, picks a different tool, that one also gets guarded, and so on. After
            // N trips we just stop — the model is not going to recover, and every extra
            // step is paid for in tokens.
            if (loopGuardTripCount >= MAX_LOOP_GUARD_TRIPS_PER_TURN) {
                Log.w(TAG, "generateText: loop-guard tripped $loopGuardTripCount times this turn; force-ending")
                break
            }

            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            val authCheck = invocationContext?.isToolAuthorized
            val baseTools = buildList {
                Log.i(TAG, "generateInternal: build tools($assistant)")
                if (allowMemoryWriteTool) {
                    buildAssistantMemoryTools(
                        json = json,
                        assistant = assistant,
                        repository = memoryRepo,
                        isTaskWorker = isTaskSession,
                        today = prefixSnapshot?.pinnedDate ?: LocalDate.now(),
                    ).let(this::addAll)
                }
                tools.forEach { declared ->
                    if (authCheck == null || authCheck(declared.name)) add(declared)
                }
                invocationContext?.dynamicToolsProvider?.invoke()?.forEach { dynamicTool ->
                    if ((authCheck == null || authCheck(dynamicTool.name)) && none { it.name == dynamicTool.name }) {
                        add(dynamicTool)
                    }
                }
            }
            // Pending local calls may resume without issuing a new model request.
            var toolsInternal = toolsForSearchRequest(baseTools, fallbackSearchTools, emptySet(), authCheck)
            fun resolveTool(name: String): Tool? {
                if (authCheck != null && !authCheck(name)) return null
                return toolsInternal.find { it.name == name }
                    ?: invocationContext?.resolvableToolsProvider?.invoke()
                        ?.find { it.name == name }
                    ?: invocationContext?.dynamicToolsProvider?.invoke()
                        ?.find { it.name == name }
            }

            // Check if we have tool calls ready to continue after user interaction.
            val pendingTools = messages.lastOrNull()?.getTools()?.filter {
                it.canResumeExecution
            } ?: emptyList()

            // Mixed-state guard: if the last message has tools STILL in Pending (waiting
            // on user approval keyboard) but nothing canResumeExecution, the existing
            // path would call generateInternal and start a brand-new assistant turn,
            // orphaning the Pending tool. Bail out instead and let handleToolApproval
            // re-enter when the user taps the keyboard.
            if (pendingTools.isEmpty()) {
                val firstPending = messages.lastOrNull()?.getTools()?.firstOrNull { it.isPending }
                if (firstPending != null) {
                    onBackgroundToolPending?.invoke(firstPending)
                    Log.i(TAG, "generateText: last message has Pending tools; waiting for approval, not regenerating")
                    break
                }
            }

            val toolsToProcess: List<UIMessagePart.Tool>

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                if (convUuidForLimits != null) {
                    val estimatedCtx = ContextBudgetPlanner.estimateContextTokens(messages).toLong()
                    if (estimatedCtx > 0L) {
                        me.rerere.rikkahub.data.bot.TaskExecutionRegistry.reportContextTokens(
                            convUuidForLimits,
                            estimatedCtx,
                        )
                    }
                }
                var mergedThisRound = false
                val attemptHadMeaningfulOutput = java.util.concurrent.atomic.AtomicBoolean(false)
                val maxRetriesForStep = if (isTaskSession) {
                    TASK_GENERATION_MAX_RETRIES
                } else if (settings.networkSetting.enableAutoRetry) {
                    TASK_GENERATION_MAX_RETRIES
                } else {
                    0
                }
                try {
                    messages = runTaskRetryableModelStep(
                        initialMessages = messages,
                        isTaskSession = isTaskSession,
                        drainSteer = { pendingSteerProvider?.invoke().orEmpty() },
                        onSteerInjected = { steeredMessages ->
                            // The steering queue carries messages, not authorization evidence.
                            userIntent = ""
                            messages = steeredMessages
                            emit(GenerationChunk.Messages(messages))
                        },
                        onRollback = { baselineMessages, rollbackIds ->
                            messages = baselineMessages
                            emit(
                                GenerationChunk.Messages(
                                    messages = messages,
                                    rollbackMessageIds = rollbackIds,
                                )
                            )
                        },
                        onRetryScheduled = { retryNumber, delayMs, failure ->
                            processingStatus.value = retryStatusText(
                                context = context,
                                retryNumber = retryNumber.toLong(),
                                maxRetries = maxRetriesForStep.coerceAtLeast(1),
                                failure = failure,
                            )
                            Log.w(
                                TAG,
                                "Model generation failed (attempt $retryNumber/$maxRetriesForStep); " +
                                    "retrying in ${delayMs}ms (window=${TASK_GENERATION_RETRY_WINDOW_MS}ms)",
                                failure,
                            )
                        },
                        onRecovered = { clearRetryStatus(processingStatus) },
                        maxRetries = maxRetriesForStep,
                        retryWindowMs = TASK_GENERATION_RETRY_WINDOW_MS,
                        attemptProducedMeaningfulOutput = { attemptHadMeaningfulOutput.get() },
                        onBeforeRetry = { remainingMs ->
                            NetworkChangeMonitor.evictIdleConnections("generation_retry_after_failure")
                            val waitMs = minOf(remainingMs, NETWORK_RECOVERY_PER_ATTEMPT_MAX_WAIT_MS)
                            if (waitMs > 0L && !networkRecovery.isReady()) {
                                Log.w(
                                    TAG,
                                    "model request retry waiting for network recovery " +
                                        "(${networkRecovery.describeUnavailable()}) up to ${waitMs}ms",
                                )
                                val recovered = networkRecovery.awaitReady(
                                    maxWaitMs = waitMs,
                                    onWaiting = {
                                        processingStatus.value = context.getString(
                                            me.rerere.rikkahub.R.string.chat_generation_network_disconnected
                                        )
                                    },
                                )
                                if (recovered) {
                                    Log.i(TAG, "network recovered; continuing bounded model retry")
                                } else {
                                    Log.w(
                                        TAG,
                                        "network still unavailable after ${waitMs}ms; " +
                                            "retrying within bounded window",
                                    )
                                }
                            }
                        },
                        attemptExecution = { requestMessages, _ ->
                            mergedThisRound = false
                            attemptHadMeaningfulOutput.set(false)
                            messages = requestMessages
                            val requestMode = currentPermissionMode()
                            val effectiveBuiltInTools = resolveEffectiveBuiltInTools(
                                model = model,
                                provider = provider,
                                mode = requestMode,
                                allowRemoteBuiltInToolsInManual = if (requestMode == ChatPermissionMode.MANUAL) {
                                    allowRemoteBuiltInToolsInManual()
                                } else {
                                    false
                                },
                            )
                            val requestModel = if (effectiveBuiltInTools == model.tools) {
                                model
                            } else {
                                model.copy(tools = effectiveBuiltInTools)
                            }
                            toolsInternal = toolsForSearchRequest(
                                baseTools, fallbackSearchTools, effectiveBuiltInTools, authCheck,
                            )
                            onBeforeModelRequest()
                            generateInternal(
                                usageTag = usageTag,
                                assistant = assistant,
                                settings = settings,
                                systemAddendum = systemAddendum,
                                stablePromptForRequest = stablePromptForRequest,
                                includeProcessReporting = includeProcessReporting,
                                messages = messages,
                                onMerged = {
                                    mergedThisRound = true
                                    messages = it
                                },
                                onUpdateMessages = {
                                    messages = it.transforms(
                                        transformers = outputTransformers,
                                        context = context,
                                        model = model,
                                        assistant = assistant,
                                        settings = settings,
                                        conversationModeInjectionIds = conversationModeInjectionIds,
                                        conversationLorebookIds = conversationLorebookIds,
                                        processingStatus = processingStatus,
                                        workspaceCwd = workspaceCwd,
                                        pinnedDate = prefixSnapshot?.pinnedDate,
                                        pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
                                    )
                                    emit(
                                        GenerationChunk.Messages(
                                            messages.visualTransforms(
                                                transformers = outputTransformers,
                                                context = context,
                                                model = model,
                                                assistant = assistant,
                                                settings = settings,
                                                conversationModeInjectionIds = conversationModeInjectionIds,
                                                conversationLorebookIds = conversationLorebookIds,
                                                processingStatus = processingStatus,
                                                workspaceCwd = workspaceCwd,
                                                pinnedDate = prefixSnapshot?.pinnedDate,
                                                pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
                                            )
                                        )
                                    )
                                },
                                onMeaningfulOutput = { attemptHadMeaningfulOutput.set(true) },
                                transformers = inputTransformers,
                                model = requestModel,
                                providerImpl = providerImpl,
                                provider = provider,
                                tools = toolsInternal,
                                memories = memories ?: emptyList(),
                                stream = assistant.streamOutput,
                                processingStatus = processingStatus,
                                conversationSystemPrompt = conversationSystemPrompt,
                                conversationId = conversationId,
                                turnId = turnId,
                                conversationModeInjectionIds = conversationModeInjectionIds,
                                conversationLorebookIds = conversationLorebookIds,
                                workspaceCwd = workspaceCwd,
                                prefixSnapshot = prefixSnapshot,
                                disableInnerStreamRetry = true,
                                allowLegacyPromptInjections = allowLegacyPromptInjections,
                            )
                            messages
                        },
                        currentAttemptMessages = { messages },
                    )
                } catch (t: Throwable) {
                    // CancellationException is honoured verbatim — stopGeneration has its
                    // own cancelToolByUser path that marks tools cancelled. We only need
                    // to handle non-cancel failures here.
                    if (t !is CancellationException) {
                        // Server 5xx, transport abort, JSON parse failure, etc. Only tools
                        // that never executed may be transitioned to Denied; already-executed
                        // tools (notably task_wait) keep their output and original state.
                        val failedMessages = markUnexecutedToolsFailedAfterGenerationError(messages, t)
                        if (failedMessages !== messages) {
                            messages = failedMessages
                            emit(GenerationChunk.Messages(messages))
                        }
                    } else if (mergedThisRound) {
                        // A stop mid-turn must leave the assistant message finalized the same
                        // way a normal completion does below (e.g. ThinkTagTransformer closing
                        // an unclosed <think> block) — otherwise stopGeneration persists a shape
                        // the rest of the app never produces on its own. Reuse the exact same
                        // transformer chain calls the success path runs, just before rethrowing.
                        // The coroutine's Job is already cancelled here, so a plain suspend call
                        // (transformer I/O, or emit reaching ChatService's collector and its own
                        // suspend writes) would immediately re-throw — run under NonCancellable,
                        // same as ChatService's own onCompletion persist for this exact reason.
                        //
                        // The flowOn channel can already be closed. Hand the final snapshot to
                        // the collector's completion hook rather than emitting into a cancelled flow.
                        onCancelledSnapshot(messages) // Fallback if a finish transformer fails.
                        try {
                            withContext(NonCancellable) {
                                messages = messages.visualTransforms(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings,
                                    conversationModeInjectionIds = conversationModeInjectionIds,
                                    conversationLorebookIds = conversationLorebookIds,
                                    processingStatus = processingStatus,
                                    workspaceCwd = workspaceCwd,
                                    pinnedDate = prefixSnapshot?.pinnedDate,
                                    pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
                                )
                                messages = messages.onGenerationFinish(
                                    transformers = outputTransformers,
                                    context = context,
                                    model = model,
                                    assistant = assistant,
                                    settings = settings,
                                    conversationModeInjectionIds = conversationModeInjectionIds,
                                    conversationLorebookIds = conversationLorebookIds,
                                    processingStatus = processingStatus,
                                    workspaceCwd = workspaceCwd,
                                    pinnedDate = prefixSnapshot?.pinnedDate,
                                    pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
                                )
                                if (messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                                    messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                                        finishedAt = Clock.System.now()
                                            .toLocalDateTime(TimeZone.currentSystemDefault())
                                    )
                                    onCancelledSnapshot(messages)
                                }
                            }
                        } catch (finalizeError: Throwable) {
                            Log.w(TAG, "generateText: cancellation finalize failed, stop proceeds without it", finalizeError)
                        }
                    }
                    throw t
                }
                messages = messages.visualTransforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    processingStatus = processingStatus,
                    workspaceCwd = workspaceCwd,
                    pinnedDate = prefixSnapshot?.pinnedDate,
                    pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
                )
                messages = messages.onGenerationFinish(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    processingStatus = processingStatus,
                    workspaceCwd = workspaceCwd,
                    pinnedDate = prefixSnapshot?.pinnedDate,
                    pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
                )
                if (messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                    messages = messages.slice(0 until messages.lastIndex) + messages.last().copy(
                        finishedAt = Clock.System.now()
                            .toLocalDateTime(TimeZone.currentSystemDefault())
                    )
                }
                val repairedAfterGeneration = repairDuplicateToolCallIds(messages)
                if (repairedAfterGeneration !== messages) {
                    messages = repairedAfterGeneration
                }
                emit(GenerationChunk.Messages(messages))

                // Counted per request, not per completed step: a step that pauses for approval
                // has already spent these tokens and resumes without another request.
                val requestUsage = usageAddedSince(messageBeforeRequest, messages.last())
                cumulativePromptTokens += requestUsage.first
                cumulativeCompletionTokens += requestUsage.second
                if (convUuidForLimits != null) {
                    val activeContextTokens = if (requestUsage.first > 0L) {
                        requestUsage.first
                    } else {
                        ContextBudgetPlanner.estimateContextTokens(messages).toLong()
                    }
                    if (activeContextTokens > 0L) {
                        me.rerere.rikkahub.data.bot.TaskExecutionRegistry.reportContextTokens(
                            convUuidForLimits,
                            activeContextTokens,
                        )
                    }
                }
                reportProgress()

                val toolCalls = messages.last().getTools().filter { !it.isExecuted }
                if (toolCalls.isEmpty()) {
                    recordCompletedStep()
                    break
                }

                toolsToProcess = toolCalls
            } else {
                // Resuming after user interaction - use the resumable tools, plus any Auto
                // sibling from the same step that never executed because the step broke early
                // on a Pending tool (#107).
                toolsToProcess = resumableToolsIncludingUnexecutedAuto(messages.last().getTools())
                Log.i(TAG, "generateText: resuming with ${toolsToProcess.size} resumable tools")
            }

            val callIds = messages.last().getTools().map { it.toolCallId }
            check(callIds.size == callIds.toSet().size) { "Duplicate tool call IDs in a single tool batch" }
            val parsedInputs = toolsToProcess.associate { tool ->
                tool.toolCallId to runCatching {
                    json.parseToJsonElement(tool.input.ifBlank { "{}" }) as? JsonObject
                        ?: error("Tool arguments must be a JSON object")
                }
            }
            val approvedModes = mutableMapOf<String, ChatPermissionMode?>()
            suspend fun authorizeAutoCall(tool: UIMessagePart.Tool, mode: ChatPermissionMode?): UIMessagePart.Tool {
                if (tool.approvalState !is ToolApprovalState.Auto) return tool
                val hardlineReason = HardlineCommandGuard.checkTool(tool.toolName, tool.input)
                if (hardlineReason != null) {
                    return tool.copy(approvalState = ToolApprovalState.Denied(
                        "blocked by safety floor (hardline): $hardlineReason"
                    ))
                }
                // Invalid input or a missing tool is handled by the executor without running it.
                val args = parsedInputs[tool.toolCallId]?.getOrNull() ?: return tool
                val toolDef = resolveTool(tool.toolName) ?: return tool
                val needsApproval = toolDef.needsApproval(args)
                val classificationNeedsApproval = ToolApprovalDefaults.requiresApproval(tool.toolName, args)
                val policyNeedsApproval = needsApproval || classificationNeedsApproval
                val review = if (tool.toolName != "ask_user" && reviewToolForAutoApproval != null) {
                    reviewForPermissionMode(mode, currentPermissionMode) {
                        reviewToolForAutoApproval(tool.toolName, args, policyNeedsApproval, userIntent)
                    }
                } else {
                    null
                }
                val effectiveNeedsApproval = if (mode == ChatPermissionMode.MANUAL) {
                    ToolApprovalDefaults.requiresHumanApprovalInManual(tool.toolName, args, needsApproval)
                } else {
                    policyNeedsApproval
                }
                val autoApproved = isToolAutoApproved(tool.toolName)
                val allowed = isAutoCallAllowed(
                    toolName = tool.toolName,
                    mode = mode,
                    review = review,
                    effectiveNeedsApproval = effectiveNeedsApproval,
                    autoApproved = autoApproved,
                    args = args,
                )
                if (!allowed) return tool.awaitApprovalBeforeExecution()
                approvedModes[tool.toolCallId] = mode
                return tool
            }

            val authorizedTools = toolsToProcess.map { tool ->
                if (tool.approvalState is ToolApprovalState.Auto) {
                    authorizeAutoCall(tool, currentPermissionMode())
                } else {
                    tool
                }
            }
            if (authorizedTools != toolsToProcess) {
                messages = messages.withUpdatedTools(authorizedTools)
                emit(GenerationChunk.Messages(messages))
            }
            val newlyPendingTool = messages.last().getTools().firstOrNull { it.isPending }
            if (newlyPendingTool != null) {
                onBackgroundToolPending?.invoke(newlyPendingTool)
                break
            }

            // Handle tools (execute approved tools, handle denied tools)
            val executedTools = arrayListOf<UIMessagePart.Tool>()
            var pendingTool: UIMessagePart.Tool? = null
            var persistStartRollback = false
            authorizedTools.forEach { candidate ->
                if (pendingTool != null) return@forEach
                val tool = if (approvedModes.containsKey(candidate.toolCallId)) {
                    val mode = currentPermissionMode()
                    if (mode != approvedModes[candidate.toolCallId]) authorizeAutoCall(candidate, mode) else candidate
                } else {
                    candidate
                }
                if (tool.isPending) {
                    pendingTool = tool
                    return@forEach
                }
                when (tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        // Tool was denied by user
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    json.encodeToString(
                                        buildJsonObject {
                                            put(
                                                "error",
                                                JsonPrimitive("Tool execution denied by user. Reason: ${reason.ifBlank { "No reason provided" }}")
                                            )
                                        }
                                    )
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        // Tool was answered by user (e.g., ask_user tool)
                        val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(answer)
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> {
                        // Should not reach here, but just in case
                    }

                    else -> {
                        // Auto or Approved - execute the tool.
                        //
                        // Defence-in-depth HARDLINE re-check: the primary check at line ~442
                        // only runs when approvalState is Auto (the generation step that just
                        // proposed the tool). On the resume path (pendingTools branch above)
                        // tools arrive here with state=Approved and skip that block entirely.
                        // Re-check here so that a hardline-matched tool persisted in Approved
                        // state from an old DB row (pre-hardline schema, direct DB edit) can
                        // never execute via the resume path.
                        val resumeHardlineReason = me.rerere.rikkahub.data.ai.tools
                            .HardlineCommandGuard.checkTool(tool.toolName, tool.input)
                        if (resumeHardlineReason != null) {
                            Log.w(TAG, "generateText: resume-path hardline re-check blocked ${tool.toolName}: $resumeHardlineReason")
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive(
                                                "blocked by safety floor (hardline): $resumeHardlineReason. " +
                                                    "This command cannot run via the agent under any circumstances."
                                            ))
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }

                        // P0-05: Live runtime capability re-check immediately before execution
                        // (covers direct tools, MCP, and already-approved/queued tools after a
                        // capability pack is revoked mid-run).
                        if (authCheck != null && !authCheck(tool.toolName)) {
                            Log.w(TAG, "generateText: live capability check revoked ${tool.toolName}")
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive("capability_revoked"))
                                            put(
                                                "detail",
                                                JsonPrimitive(
                                                    "Tool '${tool.toolName}' is no longer authorized because its capability pack was revoked by the user."
                                                ),
                                            )
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }

                        // Loop-guard: check whether the model has already called this exact
                        // tool with the same args multiple times in this turn. Refuse a
                        // repeat run and inject a "loop_detected" envelope so the model has
                        // to pivot to a different approach. Cost safety net.
                        val signature = toolCallSignature(tool.toolName, tool.input)
                        // "This turn" = since the most recent user message. Earlier
                        // identical calls in PREVIOUS turns aren't the model flailing
                        // now — they're history, and counting them produces a confusing
                        // "you already called this 3 times in this turn" envelope after
                        // a single fresh call.
                        val turnStartIndex = messages.indexOfLast { it.role == MessageRole.USER }
                        val turnSlice = messages.subList(
                            (turnStartIndex + 1).coerceAtLeast(0),
                            messages.size
                        )
                        // Flatten this turn's executed tool calls in chronological order. The
                        // epoch ms (for the freshness-TTL bypass) comes from the parent
                        // message's finish/create time, matching the prior inline behaviour.
                        val priorCalls = turnSlice.flatMap { msg ->
                            val epochMs = (msg.finishedAt ?: msg.createdAt)
                                .toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
                            msg.parts.filterIsInstance<UIMessagePart.Tool>()
                                .filter { it.isExecuted }
                                .map { PriorToolCall(it.toolName, toolCallSignature(it.toolName, it.input), epochMs) }
                        }
                        val loopDecision = LoopGuard.evaluate(
                            priorCalls = priorCalls,
                            toolName = tool.toolName,
                            signature = signature,
                            nowMs = System.currentTimeMillis(),
                        )
                        val priorOccurrences = loopDecision.priorOccurrences
                        if (loopDecision.block) {
                            loopGuardTripCount++
                            Log.w(TAG, "generateText: loop-guard tripped on $signature (${priorOccurrences + 1} repeat, trip #$loopGuardTripCount this turn); injecting bail-out envelope")
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                put("error", JsonPrimitive("loop_detected"))
                                                put(
                                                    "recovery", JsonPrimitive(
                                                        "You have already called ${tool.toolName} with identical arguments " +
                                                            "${priorOccurrences} time(s) in this turn without making progress. " +
                                                            "Stop retrying. Either: (a) change the args meaningfully, (b) try a " +
                                                            "different tool that addresses the underlying request, or (c) hand " +
                                                            "back to the user with what you have so far. Examples: for 'search " +
                                                            "X in chrome' use open_url(\"https://www.google.com/search?q=X\") " +
                                                            "instead of fighting Chrome's URL bar via set_text; for terminal " +
                                                            "tasks use termux_run_command instead of typing into Termux."
                                                    )
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                            // Skip the actual execution. The next generation step will see
                            // this envelope and (if the model is well-prompted by the skill
                            // docs) will pivot to a different approach.
                            return@forEach
                        }
                        // Pre-parse args BEFORE the runCatching block so we can surface a
                        // clean structured envelope when the LLM provider truncates the
                        // streaming response mid-string (max_tokens hit, network drop, etc.).
                        // Without this, kotlinx.serialization's raw exception message —
                        // which includes the entire failed input — lands in the LLM-facing
                        // `detail` field, can be thousands of tokens, and the model often
                        // retries the same too-big call.
                        val parsedArgs = parsedInputs.getValue(tool.toolCallId)
                        if (parsedArgs.isFailure) {
                            val cause = parsedArgs.exceptionOrNull()
                            Log.w(TAG, "tool ${tool.toolName} args failed to parse (likely truncated stream)", cause)
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(buildJsonObject {
                                            put("error", JsonPrimitive("invalid_tool_args"))
                                            put(
                                                "detail",
                                                JsonPrimitive(
                                                    (cause?.message ?: cause?.javaClass?.simpleName ?: "json_parse_failed")
                                                        .take(200)
                                                ),
                                            )
                                            put(
                                                "recovery",
                                                JsonPrimitive(
                                                    "Tool args JSON failed to parse — most often the provider's " +
                                                        "stream was cut off mid-string by max_tokens or a network drop. " +
                                                        "Retry with a shorter call. For long payloads (e.g. a 4000-char " +
                                                        "message), split into multiple smaller tool calls or shrink the " +
                                                        "content."
                                                ),
                                            )
                                            put(
                                                "exception",
                                                JsonPrimitive(cause?.javaClass?.simpleName ?: "JsonParseException"),
                                            )
                                        })
                                    )
                                )
                            )
                            return@forEach
                        }
                        val toolDef = resolveTool(tool.toolName)
                        if (toolDef == null) {
                            val availableNames = buildSet {
                                toolsInternal.forEach { add(it.name) }
                                invocationContext?.resolvableToolsProvider?.invoke()?.forEach { add(it.name) }
                                invocationContext?.dynamicToolsProvider?.invoke()?.forEach { add(it.name) }
                            }
                            Log.w(TAG, "tool ${tool.toolName} not found among ${availableNames.size} available tools")
                            executedTools += tool.copy(output = listOf(toolNotFoundResult(tool.toolName, availableNames)))
                            return@forEach
                        }
                        var executionStartedTool: UIMessagePart.Tool? = null
                        runCatching {
                            val args = parsedArgs.getOrThrow()
                            if (BuildConfig.DEBUG) {
                                Log.i(TAG, "generateText: executing tool ${toolDef.name} with args: ${redactSecrets(args)}")
                            }
                            // A buffered flow emission is not a disk acknowledgement. Wait for
                            // the collector to persist both manual and automatic execution marks.
                            val markedTool = tool.copy(executionStartedAt = System.currentTimeMillis())
                            executionStartedTool = markedTool
                            messages = messages.withUpdatedTools(executedTools + markedTool)
                            if (persistToolState) {
                                persistToolExecutionState(messages) { emit(it) }
                            } else {
                                emit(GenerationChunk.Messages(messages))
                            }
                            if (approvedModes.containsKey(tool.toolCallId) &&
                                currentPermissionMode() != approvedModes[tool.toolCallId]
                            ) {
                                // Execution never began. Roll back the durable start mark before
                                // pausing, so the next approval is not treated as an interrupted run.
                                pendingTool = markedTool.awaitApprovalBeforeExecution()
                                persistStartRollback = persistToolState
                                return@runCatching
                            }
                            currentCoroutineContext().ensureActive()
                            // Execute without a generation-loop wall-clock cap. Tools may
                            // enforce their own operation-specific timeout. User Stop and
                            // coroutine cancellation still interrupt execution mid-tool.
                            val effectiveMode = approvedModes[tool.toolCallId] ?: currentPermissionMode()
                            val allowCodeModeInnerTools =
                                effectiveMode == ChatPermissionMode.FULL_ACCESS
                            val result = withContext(
                                Dispatchers.IO + ToolExecutionApprovalContext(
                                    approvedByUser = tool.approvalState is ToolApprovalState.Approved,
                                    allowCodeModeInnerTools = allowCodeModeInnerTools,
                                )
                            ) {
                                toolDef.execute(args)
                            }
                            currentCoroutineContext().ensureActive()
                            // Upstream tool-output truncation: when the workspace shell is
                            // available, oversized text output is spilled to /tool_outputs/
                            // and replaced with a preview + read/grep instructions so the
                            // model can pull the full payload on demand instead of burning
                            // the context window.
                            val hasShellAccess = toolsInternal.any { it.name == "workspace_shell" }
                            executedTools += markedTool.copy(
                                output = maybeTruncateToolOutput(markedTool, result, hasShellAccess)
                            )
                        }.onFailure {
                            // Honour cancellation verbatim: runCatching catches Throwable
                            // including CancellationException (user Stop / turn teardown),
                            // and rethrowing it here keeps the coroutine's cancellation
                            // semantics intact instead of turning Stop into a "tool_failed"
                            // envelope the model would retry against.
                            // runCatching also captures CancellationException (e.g. the user
                            // pressed stop mid tool execution). That must propagate, not turn
                            // into a tool_failed envelope: a swallowed cancellation leaves a
                            // misleading tool_failed result instead of the clean
                            // cancelled-by-user one from cancelToolByUser, and the loop may
                            // wrongly continue to the next sibling tool. Same pattern as the
                            // catch above this runCatching block.
                            if (it is CancellationException) throw it
                            // Stack trace stays in logcat for debugging; the JSON envelope
                            // sent BACK to the LLM gets just the exception's message and a
                            // short class hint. Stuffing the full multi-frame R8-obfuscated
                            // trace into `error` (the prior behaviour) burned hundreds of
                            // tokens per failure, confused the model, and surfaced
                            // user-visible "java.lang.IllegalStateException at ..." walls
                            // for what was usually a one-line "name is required" problem.
                            Log.w(TAG, "tool ${tool.toolName} threw", it)
                            executedTools += (executionStartedTool ?: tool).copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(
                                            buildJsonObject {
                                                put("error", JsonPrimitive("tool_failed"))
                                                put(
                                                    "detail",
                                                    // Cap at 500 chars so a tool that throws with
                                                    // a giant message (e.g. an OkHttp body dump or
                                                    // an echoed input arg) doesn't ship 8000+
                                                    // tokens back to the LLM on every failure.
                                                    JsonPrimitive((it.message ?: it.javaClass.simpleName).take(500)),
                                                )
                                                // Class name as a separate hint so the LLM can
                                                // distinguish validation (IllegalStateException /
                                                // IllegalArgumentException) from runtime issues.
                                                put(
                                                    "exception",
                                                    JsonPrimitive(it.javaClass.simpleName),
                                                )
                                            }
                                        )
                                    )
                                )
                            )
                        }
                    }
                }
            }

            val pausedTool = pendingTool
            if (executedTools.isEmpty() && pausedTool == null) {
                // No results to add (all tools were pending)
                break
            }

            // Keep a paused call out of the execution results and replace its marked snapshot.
            messages = messages.withUpdatedTools(executedTools + listOfNotNull(pausedTool))
            val updatedMessages = messages.transforms(
                transformers = outputTransformers,
                context = context,
                model = model,
                assistant = assistant,
                settings = settings,
                conversationModeInjectionIds = conversationModeInjectionIds,
                conversationLorebookIds = conversationLorebookIds,
                processingStatus = processingStatus,
                workspaceCwd = workspaceCwd,
                pinnedDate = prefixSnapshot?.pinnedDate,
                pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
            )
            if (persistStartRollback) {
                persistToolExecutionState(updatedMessages) { emit(it) }
            } else {
                emit(GenerationChunk.Messages(updatedMessages))
            }

            // Upstream 2.4.10+: after a tool result has been emitted and persisted, let the
            // caller swap in a compacted request history before the next model request. The
            // returned list is request-only; it never replaces the conversation's own messages.
            onAfterToolExecution(messages)?.let { compactedMessages ->
                Log.i(TAG, "generateText: replacing request history after tool execution")
                messages = compactedMessages
            }

            if (pausedTool != null) {
                onBackgroundToolPending?.invoke(pausedTool)
                break
            }
            recordCompletedStep()
        }

    }
        .onStart {
            // Reset per-turn navigation tracking and surface the overlay so the user
            // sees that automation is happening even when the agent runs from Telegram.
            AgentTurnTracker.reset()
            // Key the overlay reference by conversation so concurrent turns in different
            // conversations (main chat + task worker + Telegram) are reference-counted per
            // owner and the first finishing turn cannot hide an overlay another turn still
            // needs. Callers without a conversation keep the legacy per-flow reference.
            if (conversationId != null) {
                AgentOverlay.showWithToken(context, conversationId.toString())
            } else {
                AgentOverlay.show(context)
            }
            conversationId?.let { ChatGenerationForegroundService.attachConversation(it.toString()) }
        }
        .onCompletion {
            if (conversationId != null) {
                AgentOverlay.hideWithToken(context, conversationId.toString())
            } else {
                AgentOverlay.hide(context)
            }
            conversationId?.let { ChatGenerationForegroundService.detachConversation(it.toString()) }
            handleAutoReturnAfterTurn()
        }
        .flowOn(Dispatchers.IO)

    /**
     * If the agent navigated away from RikkaHub during this turn (launch_app / open_url) and
     * the user is still on that destination, bring RikkaHub back to the foreground so the
     * user is not stranded inside Chrome / Termux / etc. If the user manually switched apps
     * mid-turn, we skip the auto-return and surface a Toast explaining the safety behavior.
     */
    private fun handleAutoReturnAfterTurn() {
        if (!AgentTurnTracker.didNavigateAway()) return
        // Only auto-return when the agent actually drove the destination app via screen
        // automation (tap, click_node, set_text, swipe, scroll, global_action). A pure
        // "open Chrome and stay there" request is just launch_app + a text reply — yanking
        // the user back to RikkaHub in that case defeats the purpose of the request.
        if (!AgentTurnTracker.didAutomate()) return
        val destination = AgentTurnTracker.lastDestination()
        val currentForeground = RikkaAccessibilityService.instance
            ?.rootInActiveWindow?.packageName?.toString()

        val userSwitchedAway = destination != null
            && currentForeground != null
            && currentForeground != destination
            && currentForeground != context.packageName

        if (userSwitchedAway) {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    context.applicationContext,
                    "RikkaHub: skipped auto-return because you switched apps. (Safety feature)",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            // startActivity throws ActivityNotFoundException / SecurityException —
            // both Exception. Catching Throwable here would also swallow JVM errors
            // (OOM, StackOverflowError); let those propagate.
            Log.w(TAG, "auto-return launch failed", e)
        }
    }

    private suspend fun generateInternal(
        usageTag: UsageTag?,
        assistant: Assistant,
        settings: Settings,
        systemAddendum: String? = null,
        stablePromptForRequest: ((webSearch: Boolean, mediaSearch: Boolean) -> String?)? = null,
        includeProcessReporting: Boolean = true,
        messages: List<UIMessage>,
        onMerged: (List<UIMessage>) -> Unit,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        memories: List<AssistantMemory>,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        turnId: String? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        prefixSnapshot: ConversationPrefixCache.Snapshot? = null,
        disableInnerStreamRetry: Boolean = false,
        allowLegacyPromptInjections: Boolean = true,
        onMeaningfulOutput: () -> Unit = {},
    ) {
        val internalMessages = buildList {
            // Stable system prompt: when a session provides a canonical stable blueprint
            // (Main Bot / Task Worker / Memory Curator), use it directly as the stable prefix
            // instead of burying it inside volatile systemAddendum.
            val search = ConversationPrefixCache.SearchCapabilities(
                builtIn = BuiltInTools.Search in model.tools,
                local = tools.any { it.name == "search_web" },
                media = tools.any { it.name == "search_media" },
            )
            val overrideStableSystemPrompt = stablePromptForRequest?.invoke(search.builtIn || search.local, search.media)
            val effectiveSystemPrompt = when {
                !overrideStableSystemPrompt.isNullOrBlank() -> overrideStableSystemPrompt
                assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank() ->
                    conversationSystemPrompt
                else -> assistant.systemPrompt
            }
            // Fixed English Core Profile Memory sits at the tail of the STABLE system prompt.
            // On-demand RAG memories are NEVER injected into the system prompt so prompt caching
            // remains intact when the Main Bot writes or queries RAG memories.
            val coreMemoryPrompt = if (assistant.enableMemory) {
                prefixSnapshot?.pinnedMemoryPrompt ?: run {
                    val rawCore = runCatching { coreMemoryStore?.snapshot()?.content }.getOrNull()
                        ?.trim()
                        .orEmpty()
                    if (rawCore.isNotEmpty()) {
                        "<core_memory>\n$rawCore\n</core_memory>"
                    } else {
                        ""
                    }
                }.also {
                    prefixSnapshot?.pinnedMemoryPrompt = it
                }
            } else ""
            val recentChatsPrompt = if (assistant.enableRecentChatsReference) {
                prefixSnapshot?.pinnedRecentChatsPrompt ?: buildRecentChatsPrompt(assistant, conversationRepo).also {
                    prefixSnapshot?.pinnedRecentChatsPrompt = it
                }
            } else ""
            val toolPrompts = tools.map { tool -> tool.systemPrompt(model, messages) }.filter { it.isNotBlank() }
            val limitedMessages = messages.limitContext(assistant.contextMessageLimit).ageOldToolImages()

            // Freeze the entire system message (stable + volatile) inside `prefixSnapshot` on the
            // first model request of a cache epoch so continuous turns/steps NEVER mutate
            // `MessageRole.SYSTEM`. Subsequent volatile changes are emitted as compact anchored
            // `<system_reminder>` messages (OpenCode style) instead of busting provider KV-cache.
            val (stableSystem, volatileSystem) = if (prefixSnapshot != null) {
                val wasFrozen = prefixSnapshot.pinnedSystemPromptFrozen
                val frozen = prefixSnapshot.freezeOrGetSystemPrompt(
                    search = search,
                    stableBuilder = {
                        systemPromptBuilder.buildSections(
                            assistantPrompt = effectiveSystemPrompt,
                            memoryPrompt = "",
                            recentChatsPrompt = recentChatsPrompt,
                            toolPrompts = toolPrompts,
                            systemAddendum = systemAddendum,
                            coreMemoryPrompt = coreMemoryPrompt,
                            includeProcessReporting = includeProcessReporting,
                        ).first
                    },
                    volatileBuilder = {
                        systemPromptBuilder.buildSections(
                            assistantPrompt = effectiveSystemPrompt,
                            memoryPrompt = "",
                            recentChatsPrompt = recentChatsPrompt,
                            toolPrompts = toolPrompts,
                            systemAddendum = systemAddendum,
                            coreMemoryPrompt = coreMemoryPrompt,
                            includeProcessReporting = includeProcessReporting,
                        ).second
                    },
                )
                if (wasFrozen) {
                    val liveVolatile = systemPromptBuilder.buildSections(
                        assistantPrompt = "",
                        memoryPrompt = "",
                        recentChatsPrompt = recentChatsPrompt,
                        toolPrompts = emptyList(),
                        systemAddendum = systemAddendum,
                        coreMemoryPrompt = "",
                        includeProcessReporting = false,
                    ).second
                    prefixSnapshot.recordVolatileChangeIfFrozen(
                        currentVolatile = liveVolatile,
                        anchorMessageId = limitedMessages.lastOrNull()?.id,
                        visibleMessageIds = limitedMessages.mapTo(hashSetOf()) { it.id },
                    )
                }
                frozen
            } else {
                systemPromptBuilder.buildSections(
                    assistantPrompt = effectiveSystemPrompt,
                    memoryPrompt = "",
                    recentChatsPrompt = recentChatsPrompt,
                    toolPrompts = toolPrompts,
                    systemAddendum = systemAddendum,
                    coreMemoryPrompt = coreMemoryPrompt,
                    includeProcessReporting = includeProcessReporting,
                )
            }
            val systemParts = buildList {
                if (stableSystem.isNotBlank()) add(UIMessagePart.Text(stableSystem))
                if (volatileSystem.isNotBlank()) add(UIMessagePart.Text(volatileSystem))
            }
            if (systemParts.isNotEmpty()) {
                add(UIMessage(role = MessageRole.SYSTEM, parts = systemParts, isSynthetic = true))
            }
            // Keeps the fork's multi-part system assembly and tool-image ageing, on top of
            // upstream's isSynthetic marker (keeps this built-up system prompt out of
            // TemplateTransformer) and its stepped truncation (which now preserves
            // prompt caching instead of trimming one message at a time).
            for (msg in limitedMessages) {
                val reminders = prefixSnapshot?.remindersForAnchor(msg.id).orEmpty()
                if (reminders.isEmpty()) {
                    add(msg)
                } else {
                    val joinedReminders = reminders.joinToString("\n\n")
                    if (msg.role == MessageRole.USER) {
                        add(msg.copy(parts = msg.parts + UIMessagePart.Text("\n\n$joinedReminders")))
                    } else {
                        add(msg)
                        add(
                            UIMessage(
                                role = MessageRole.USER,
                                isSynthetic = true,
                                parts = listOf(UIMessagePart.Text(joinedReminders)),
                            )
                        )
                    }
                }
            }
            if (tools.any { it.name == "task_dispatch" }) {
                dispatchReminder(messages)?.let { add(it) }
            }
        }.transforms(
            transformers = transformers,
            usageTag = usageTag,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
            pinnedDate = prefixSnapshot?.pinnedDate,
            pinnedBatteryLevel = prefixSnapshot?.pinnedBatteryLevel,
            allowLegacyPromptInjections = allowLegacyPromptInjections,
        )

        var messages: List<UIMessage> = messages
        val params = TextGenerationParams(
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            maxStreamRetries = if (!disableInnerStreamRetry && settings.networkSetting.enableAutoRetry) {
                settings.responseStreamMaxRetries
            } else {
                0
            },
            tools = tools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = mergeCustomHeaders(assistant.customHeaders, model.customHeaders),
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            },
            sessionId = conversationId?.toString(),
            turnId = turnId,
        )
        try {
            if (stream) {
                aiLoggingManager.addLog(
                    AILogging.Generation(
                        params = params,
                        messages = messages,
                        providerSetting = provider,
                        stream = true
                    )
                )
                var receivedMeaningfulOutput = false
                var receivedAnyChunk = false
                val streamAttemptBaseline = messages
                var streamChunkHandler = StreamChunkHandler(model)
                val streamAttemptEpoch = java.util.concurrent.atomic.AtomicLong(0L)
                providerImpl.streamText(
                    providerSetting = provider,
                    messages = internalMessages,
                    params = params
                ).onEach { chunk ->
                    // Update retry guards on the producer, before buffered delivery to the UI.
                    receivedAnyChunk = true
                    if (isMeaningfulStreamChunk(chunk)) {
                        if (!receivedMeaningfulOutput) {
                            receivedMeaningfulOutput = true
                            onMeaningfulOutput()
                        }
                        clearRetryStatus(processingStatus)
                    }
                }.onCompletion { cause ->
                    // Some SSE implementations report an abruptly closed socket through onClosed
                    // without an exception. Treat a clean close with no chunks at all as a transport
                    // failure so the retry policy can recover a background continuation. A clean
                    // close after chunks arrived but none produced parseable parts is a permanent
                    // condition (unrecognized part shapes), not a transport hiccup, so it must not
                    // burn retries - log it and let the generation end normally with an empty reply.
                    if (cause == null) {
                        when (classifyCleanStreamCompletion(receivedAnyChunk, receivedMeaningfulOutput)) {
                            CleanStreamCompletionOutcome.RETRYABLE_EMPTY -> {
                                throw IOException("Model stream closed without meaningful output")
                            }
                            CleanStreamCompletionOutcome.PERMANENT_EMPTY -> {
                                Log.w(
                                    TAG,
                                    "streamText: stream closed after chunks arrived but none contained " +
                                        "parseable parts; ending without retry",
                                )
                            }
                            CleanStreamCompletionOutcome.CONTINUE -> Unit
                        }
                    }
                }.retryWhen { cause, retryAttempt ->
                    val shouldRetry = shouldRetryGenerationStreamFailure(
                        failure = cause,
                        retryAttempt = retryAttempt,
                        maxRetries = params.maxStreamRetries,
                        receivedMeaningfulOutput = receivedMeaningfulOutput,
                    )
                    if (shouldRetry) {
                        // A new attempt is about to start collecting from scratch: reset the
                        // per-attempt flags/handler/merged message snapshot so fragments or
                        // usage from this failed attempt can never leak into the retry.
                        receivedAnyChunk = false
                        streamAttemptEpoch.incrementAndGet()
                        streamChunkHandler = StreamChunkHandler(model)
                        messages = streamAttemptBaseline
                        onMerged(messages)
                        val delayMs = generationStreamRetryDelayMs(retryAttempt, cause)
                        processingStatus.value = retryStatusText(
                            context = context,
                            retryNumber = retryAttempt + 1,
                            maxRetries = params.maxStreamRetries,
                            failure = cause,
                        )
                        Log.w(
                            TAG,
                            "streamText: retrying after failure " +
                                "(${retryAttempt + 1}/${params.maxStreamRetries}) in ${delayMs}ms",
                            cause,
                        )
                        delay(delayMs)
                    }
                    shouldRetry
                }.collectStreamBatchedUpdates(
                    mergeBatch = { batch ->
                        messages = streamChunkHandler.handleBatch(messages, batch)
                        onMerged(messages)
                    },
                    epoch = { streamAttemptEpoch.get() },
                ) {
                    onUpdateMessages(messages)
                }
            } else {
                aiLoggingManager.addLog(
                    AILogging.Generation(
                        params = params,
                        messages = messages,
                        providerSetting = provider,
                        stream = true
                    )
                )
                // Assistant "Stream Output" is a presentation preference: keep the final-only
                // UI behavior, but always use the provider's streaming transport and buffer the
                // chunks here. Some endpoints (e.g. Codex) only speak SSE, and collecting via
                // the same stream path keeps retry/cancellation/tool-call handling consistent.
                val result = retryGenerationTransportRequest(
                    maxRetries = params.maxStreamRetries,
                    onRetry = { retryNumber, failure ->
                        processingStatus.value = retryStatusText(
                            context = context,
                            retryNumber = retryNumber,
                            maxRetries = params.maxStreamRetries,
                            failure = failure,
                        )
                    },
                ) {
                    providerImpl.generateTextFromStream(
                        providerSetting = provider,
                        messages = internalMessages,
                        params = params,
                    )
                }
                // Inspect the incoming buffered result BEFORE merging onto historical
                // assistant messages so prior executed tools or progress text cannot mask an
                // empty reply on this step.
                if (disableInnerStreamRetry && !hasMeaningfulAssistantOutput(result.message)) {
                    throw IOException("Model returned empty response without meaningful output")
                }
                if (hasMeaningfulAssistantOutput(result.message)) {
                    onMeaningfulOutput()
                }
                messages = messages.handleTextGenerationResult(result = result, model = model)
                onUpdateMessages(messages)
            }
        } finally {
            processingStatus.value = null
        }
    }

    private fun maybeTruncateToolOutput(
        tool: UIMessagePart.Tool,
        output: List<UIMessagePart>,
        hasShellAccess: Boolean,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }

        if (!shouldTruncateToolOutput(tool.toolName, totalChars, hasShellAccess)) return output

        val toolCallId = tool.toolCallId
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        Log.i(TAG, "maybeTruncateToolOutput: truncating tool $toolCallId output ($totalChars chars)")

        val fullText = textParts.joinToString("\n") { it.text }
        val preview = fullText.take(TOOL_OUTPUT_PREVIEW_CHARS)

        // Tool call IDs come from the provider, not from a trusted filename generator.
        val fileName = "${Uuid.random()}.txt"
        try {
            me.rerere.workspace.WorkspaceSafeFiles.writeBytesNoFollow(
                context.filesDir, "${FileFolders.TOOL_OUTPUTS}/$fileName", fullText.toByteArray(), overwrite = false,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not persist truncated tool output", e)
            return listOf(UIMessagePart.Text("[Tool output truncated; full output unavailable]\n$preview")) + nonTextParts
        }

        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[Tool output truncated: $totalChars characters total]")
                    appendLine("Full output saved to: /tool_outputs/$fileName")
                    appendLine("Use shell to read: `cat /tool_outputs/$fileName`")
                    appendLine("Use shell to search: `grep \"pattern\" /tool_outputs/$fileName`")
                    appendLine()
                    append(preview)
                }
            )
        ) + nonTextParts
    }

}
internal fun toolNotFoundResult(toolName: String, availableNames: Iterable<String>): UIMessagePart.Text =
    UIMessagePart.Text(buildJsonObject {
        put("error", JsonPrimitive("tool_not_found"))
        put("detail", JsonPrimitive("Tool '$toolName' was called but is not among the tools available this turn."))
        put("tools_available_this_turn", JsonPrimitive(availableNames.joinToString(", ").take(1500)))
    }.toString())

/** The fork historically called this class `GenerationHandler`; upstream renamed it to
 *  [GenerationLoop] in the 2.5.1 sync. Both names are kept so fork call sites and upstream
 *  tests compile against the same class. */
typealias GenerationHandler = GenerationLoop
