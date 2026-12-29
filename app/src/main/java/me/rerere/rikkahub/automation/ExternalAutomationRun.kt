package me.rerere.rikkahub.automation

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.service.SendMessageResult
import me.rerere.rikkahub.service.SendMessageTurn

/**
 * Time budget for one external-automation RUN_TASK generation. Kept in one place so the
 * timeout path, terminal message, and tests agree.
 */
internal const val EXTERNAL_GENERATION_TIMEOUT_MS = 15L * 60_000L
internal const val EXTERNAL_CLEANUP_TIMEOUT_MS = 2_000L

/**
 * The single terminal view of an external automation run, shared by the agent_runs ledger
 * and the callback broadcast protocol.
 */
internal data class ExternalAutomationTerminal(
    val ledgerStatus: AgentRunStatus,
    val callbackStatus: String,
    val message: String?,
)

internal sealed interface ExternalGenerationOutcome {
    data class Completed(val result: SendMessageResult) : ExternalGenerationOutcome

    data object TimedOut : ExternalGenerationOutcome
}

internal fun externalTimeoutMessage(timeoutMs: Long): String {
    val minutes = timeoutMs / 60_000L
    return if (minutes > 0L) {
        "exceeded $minutes-minute generation cap"
    } else {
        "exceeded ${timeoutMs}ms generation cap"
    }
}

internal fun externalErrorMessage(t: Throwable): String =
    "${t::class.simpleName}: ${t.message.orEmpty()}"

private fun SendMessageResult.looksLikeCancellation(): Boolean {
    if (cancelled) return true
    val msg = errorMessage ?: return false
    // Defensive compatibility with cancellation handles produced before the structured flag.
    return msg.startsWith("cancelled:") || msg.startsWith("generation cancelled:")
}

internal fun externalTerminalForSendResult(result: SendMessageResult): ExternalAutomationTerminal =
    if (result.success) {
        ExternalAutomationTerminal(
            ledgerStatus = AgentRunStatus.succeeded,
            callbackStatus = "completed",
            message = null,
        )
    } else {
        val message = result.errorMessage?.trim()?.takeIf { it.isNotEmpty() } ?: "generation failed"
        if (result.looksLikeCancellation()) {
            ExternalAutomationTerminal(
                ledgerStatus = AgentRunStatus.cancelled,
                callbackStatus = "cancelled",
                message = message,
            )
        } else {
            ExternalAutomationTerminal(
                ledgerStatus = AgentRunStatus.failed,
                callbackStatus = "failed",
                message = message,
            )
        }
    }

internal fun externalTimeoutTerminal(timeoutMs: Long): ExternalAutomationTerminal =
    ExternalAutomationTerminal(
        ledgerStatus = AgentRunStatus.failed,
        callbackStatus = "failed",
        message = externalTimeoutMessage(timeoutMs),
    )

internal fun externalTerminalForException(t: Throwable): ExternalAutomationTerminal {
    val message = externalErrorMessage(t)
    return if (t is CancellationException) {
        ExternalAutomationTerminal(
            ledgerStatus = AgentRunStatus.cancelled,
            callbackStatus = "cancelled",
            message = message,
        )
    } else {
        ExternalAutomationTerminal(
            ledgerStatus = AgentRunStatus.failed,
            callbackStatus = "failed",
            message = message,
        )
    }
}

/**
 * Give stop and job cleanup independent budgets. A detached job retains its resources
 * until its completion callback runs.
 */
internal suspend fun stopExternalGeneration(
    turnJob: Job?,
    stopGeneration: suspend () -> Unit,
) {
    withContext(NonCancellable) {
        runCatching { withTimeoutOrNull(EXTERNAL_CLEANUP_TIMEOUT_MS) { stopGeneration() } }
        val job = turnJob ?: return@withContext
        job.cancel(CancellationException("External automation generation stopped"))
        withTimeoutOrNull(EXTERNAL_CLEANUP_TIMEOUT_MS) { job.join() }
    }
}

/**
 * Awaits the REAL [SendMessageResult] instead of inferring completion from the generation
 * job turning null (a swallowed provider error also turns the job null). On timeout the
 * owned generation is cancelled and given a bounded grace period. A result that completed
 * concurrently with the deadline wins instead of being misreported as a timeout.
 */
internal suspend fun awaitExternalGeneration(
    turn: SendMessageTurn,
    timeoutMs: Long,
    stopGeneration: suspend () -> Unit,
): ExternalGenerationOutcome {
    val result = if (turn.result.isCompleted) {
        turn.result.await()
    } else {
        withTimeoutOrNull(timeoutMs) { turn.result.await() }
    }
    val completed = result ?: if (turn.result.isCompleted) turn.result.await() else null
    if (completed != null) {
        turn.job?.let { job ->
            if (withTimeoutOrNull(EXTERNAL_CLEANUP_TIMEOUT_MS) { job.join() } == null) {
                job.cancel(CancellationException("External automation cleanup timed out"))
            }
        }
        return ExternalGenerationOutcome.Completed(completed)
    }
    stopExternalGeneration(turn.job, stopGeneration)
    return ExternalGenerationOutcome.TimedOut
}

/**
 * Owns the permission + generation lifecycle for one accepted external run:
 *  1. mark the conversation headless/auto-approve before starting the turn;
 *  2. await the real result, stopping and joining the generation on timeout/cancellation;
 *  3. report exactly one terminal outcome;
 *  4. release the headless mark only after the generation job can no longer issue tools.
 *
 * The unmark must not happen before the backend job is stopped: HeadlessConversations is
 * process-global permission state, so an early unmark would change auto-approval/browser
 * routing/recursion-guard semantics for the still-running turn's later tool calls.
 */
internal suspend fun executeExternalAutomationTurn(
    conversationId: Uuid,
    timeoutMs: Long,
    startTurn: () -> SendMessageTurn,
    stopGeneration: suspend () -> Unit,
    reportTerminal: suspend (ExternalAutomationTerminal) -> Unit,
    markHeadless: (Uuid) -> Unit = { HeadlessConversations.mark(it) },
    unmarkHeadless: (Uuid) -> Unit = { HeadlessConversations.unmark(it) },
) {
    markHeadless(conversationId)
    var turn: SendMessageTurn? = null
    try {
        val started = startTurn()
        turn = started
        val outcome = awaitExternalGeneration(started, timeoutMs, stopGeneration)
        val terminal = when (outcome) {
            is ExternalGenerationOutcome.Completed -> externalTerminalForSendResult(outcome.result)
            ExternalGenerationOutcome.TimedOut -> externalTimeoutTerminal(timeoutMs)
        }
        withContext(NonCancellable) { reportTerminal(terminal) }
    } catch (c: CancellationException) {
        withContext(NonCancellable) {
            turn?.let { stopExternalGeneration(it.job, stopGeneration) }
            reportTerminal(externalTerminalForException(c))
        }
        throw c
    } catch (t: Throwable) {
        withContext(NonCancellable) {
            turn?.let { stopExternalGeneration(it.job, stopGeneration) }
            reportTerminal(externalTerminalForException(t))
        }
    } finally {
        val job = turn?.job
        if (job != null && !job.isCompleted) {
            job.invokeOnCompletion { unmarkHeadless(conversationId) }
        } else {
            unmarkHeadless(conversationId)
        }
    }
}

/**
 * Single-shot terminal reporter: the first terminal outcome wins and any late/duplicate
 * completion (timeout race, repeated completion, cancellation after result) is ignored, so
 * the ledger row and callback broadcast are written at most once per run.
 */
internal class ExternalAutomationTerminalReporter(
    private val markLedger: suspend (AgentRunStatus, String?) -> Unit,
    private val callback: (String, String?) -> Unit,
) {
    private val reported = AtomicBoolean(false)

    val isReported: Boolean get() = reported.get()

    /** Returns true only for the call that actually emitted the terminal outcome. */
    suspend fun report(terminal: ExternalAutomationTerminal): Boolean {
        if (!reported.compareAndSet(false, true)) return false
        withContext(NonCancellable) {
            runCatching { markLedger(terminal.ledgerStatus, terminal.message) }
            runCatching { callback(terminal.callbackStatus, terminal.message) }
        }
        return true
    }
}

/**
 * Atomic per-(callerPackage, requestId) dedup gate for RUN_TASK retries. Claiming uses
 * ConcurrentHashMap.compute so two concurrent intents with the same request id can never
 * both pass the check and launch duplicate generations. Blank ids opt out of dedup.
 */
internal class ExternalAutomationRequestDeduplicator(
    private val windowMs: Long = 60_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val recent = ConcurrentHashMap<String, Long>()

    fun claim(callerPackage: String, requestId: String?): Boolean {
        if (requestId.isNullOrBlank()) return true
        val now = nowMs()
        prune(now)
        val key = callerPackage + "\u0000" + requestId
        var claimed = false
        recent.compute(key) { _, seenAt ->
            if (seenAt != null && now - seenAt < windowMs) {
                claimed = false
                seenAt
            } else {
                claimed = true
                now
            }
        }
        return claimed
    }

    private fun prune(now: Long) {
        if (recent.isEmpty()) return
        val cutoff = now - windowMs
        val iterator = recent.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value < cutoff) iterator.remove()
        }
    }
}
