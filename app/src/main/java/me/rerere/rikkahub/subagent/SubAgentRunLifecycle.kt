package me.rerere.rikkahub.subagent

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

internal const val SUB_AGENT_EMPTY_RESULT_ERROR =
    "empty result: sub-agent produced no final assistant text"

/** Bounded cleanup waits so a non-cooperative generation can never hang timeout/cancel cleanup. */
internal const val SUB_AGENT_STOP_TIMEOUT_MS = 2_000L
internal const val SUB_AGENT_JOIN_TIMEOUT_MS = 2_000L

/** The single terminal outcome written to both [SubAgentRun] and the agent_runs ledger. */
internal data class SubAgentTerminal(
    val status: SubAgentStatus,
    val result: String? = null,
    val error: String? = null,
)

internal sealed interface SubAgentTurnWaitOutcome {
    data class Completed(val result: SendMessageResult) : SubAgentTurnWaitOutcome
    data object TimedOut : SubAgentTurnWaitOutcome
}

internal fun subAgentErrorMessage(t: Throwable): String =
    "${t::class.simpleName}: ${t.message.orEmpty()}"

private fun SendMessageResult.looksLikeCancellation(): Boolean {
    if (cancelled) return true
    val message = errorMessage ?: return false
    // Defensive compatibility with cancellation handles produced before the structured flag.
    return message.startsWith("cancelled:") || message.startsWith("generation cancelled:")
}

/**
 * Maps the REAL [SendMessageResult] plus the harvested final assistant text to the one
 * terminal status shared by the registry and ledger. A success whose harvest is blank is
 * NOT a success: the wrap-up prompt guarantees a final text paragraph, and marking an empty
 * run SUCCEEDED loses the failure signal the parent needs.
 */
internal fun subAgentTerminalForSendResult(
    result: SendMessageResult,
    finalText: String,
): SubAgentTerminal {
    if (result.success) {
        val text = finalText.trim()
        return if (text.isNotEmpty()) {
            SubAgentTerminal(
                status = SubAgentStatus.SUCCEEDED,
                result = text,
            )
        } else {
            SubAgentTerminal(
                status = SubAgentStatus.FAILED,
                error = SUB_AGENT_EMPTY_RESULT_ERROR,
            )
        }
    }
    val message = result.errorMessage?.trim()?.takeIf { it.isNotEmpty() } ?: "generation failed"
    return if (result.looksLikeCancellation()) {
        SubAgentTerminal(status = SubAgentStatus.CANCELLED, error = message)
    } else {
        SubAgentTerminal(status = SubAgentStatus.FAILED, error = message)
    }
}

internal fun subAgentTerminalForException(t: Throwable): SubAgentTerminal =
    if (t is CancellationException) {
        SubAgentTerminal(status = SubAgentStatus.CANCELLED, error = subAgentErrorMessage(t))
    } else {
        SubAgentTerminal(status = SubAgentStatus.FAILED, error = subAgentErrorMessage(t))
    }

internal fun subAgentTimeoutTerminal(timeoutSeconds: Int): SubAgentTerminal =
    SubAgentTerminal(
        status = SubAgentStatus.TIMED_OUT,
        error = "exceeded $timeoutSeconds-second cap",
    )

internal fun subAgentLedgerStatus(status: SubAgentStatus): AgentRunStatus = when (status) {
    SubAgentStatus.CANCELLED -> AgentRunStatus.cancelled
    SubAgentStatus.SUCCEEDED -> AgentRunStatus.succeeded
    // TIMED_OUT and FAILED both map to failed in the shared agent_runs vocabulary.
    SubAgentStatus.TIMED_OUT, SubAgentStatus.FAILED -> AgentRunStatus.failed
    // Non-terminal states have no legal terminal ledger mapping; fail closed rather than
    // letting an early/buggy caller accidentally write a non-terminal row through markTerminal.
    SubAgentStatus.PENDING, SubAgentStatus.RUNNING -> AgentRunStatus.failed
}

/**
 * Stops the owned generation and waits (bounded) until the ChatService job exits. Runs under
 * [NonCancellable] so timeout cleanup or cancellation of the sub-agent coroutine cannot be
 * aborted half-way, but both the best-effort stop call and the job join are bounded: a
 * non-cooperative network/native/tool job must never hang cleanup forever. When the job is
 * still alive after the join budget it is detached; callers keep the headless mark until the
 * job actually completes instead of releasing it while it could still issue tools.
 *
 * @return true when the owned generation job is complete (or there was none), false when it
 * was detached after the bounded join timed out.
 */
internal suspend fun stopSubAgentGeneration(
    turnJob: Job?,
    stopGeneration: suspend () -> Unit,
    stopTimeoutMs: Long = SUB_AGENT_STOP_TIMEOUT_MS,
    joinTimeoutMs: Long = SUB_AGENT_JOIN_TIMEOUT_MS,
): Boolean = withContext(NonCancellable) {
    try {
        if (stopTimeoutMs > 0L) {
            withTimeoutOrNull(stopTimeoutMs) { stopGeneration() }
        } else {
            stopGeneration()
        }
    } catch (_: Throwable) {
        // A stop failure/timeout must not skip cancelling and bounded-joining the owned job.
    }
    turnJob?.cancel(CancellationException("Sub-agent generation stopped"))
    if (turnJob == null) {
        true
    } else {
        val joined = if (joinTimeoutMs > 0L) {
            withTimeoutOrNull(joinTimeoutMs) { turnJob.join() } != null
        } else {
            turnJob.join()
            true
        }
        joined && turnJob.isCompleted
    }
}

private suspend fun joinTurnJobBounded(
    job: Job?,
    timeoutMs: Long,
    cancelOnTimeout: Boolean,
): Boolean {
    if (job == null || job.isCompleted) return true
    val joined = withContext(NonCancellable) {
        if (timeoutMs > 0L) {
            withTimeoutOrNull(timeoutMs) { job.join() } != null
        } else {
            job.join()
            true
        }
    }
    if (!joined && cancelOnTimeout) {
        job.cancel(CancellationException("Sub-agent turn detached after join timeout"))
    }
    return joined && job.isCompleted
}

/**
 * Awaits the REAL [SendMessageResult] instead of inferring success from the generation job
 * becoming null (a swallowed provider error also turns the job null). On timeout the owned
 * generation is stopped and joined, never detached. A result that completed concurrently
 * with the deadline wins instead of being misreported as a timeout.
 */
internal suspend fun awaitSubAgentTurn(
    turn: SendMessageTurn,
    timeoutMs: Long,
    stopGeneration: suspend () -> Unit,
    stopTimeoutMs: Long = SUB_AGENT_STOP_TIMEOUT_MS,
    joinTimeoutMs: Long = SUB_AGENT_JOIN_TIMEOUT_MS,
): SubAgentTurnWaitOutcome {
    val result = if (turn.result.isCompleted) {
        turn.result.await()
    } else {
        withTimeoutOrNull(timeoutMs) { turn.result.await() }
    }
    if (result != null) {
        joinTurnJobBounded(turn.job, joinTimeoutMs, cancelOnTimeout = true)
        return SubAgentTurnWaitOutcome.Completed(result)
    }
    if (turn.result.isCompleted) {
        val late = turn.result.await()
        joinTurnJobBounded(turn.job, joinTimeoutMs, cancelOnTimeout = true)
        return SubAgentTurnWaitOutcome.Completed(late)
    }
    stopSubAgentGeneration(turn.job, stopGeneration, stopTimeoutMs, joinTimeoutMs)
    return SubAgentTurnWaitOutcome.TimedOut
}

/**
 * Owns one sub-agent generation lifecycle:
 *  1. mark the fresh conversation headless/auto-approve before the turn starts;
 *  2. await the real result, stopping and joining generation on timeout/cancellation;
 *  3. report exactly one terminal outcome under [NonCancellable];
 *  4. release the headless mark only after generation can no longer issue tools.
 */
internal suspend fun executeSubAgentTurn(
    conversationId: Uuid,
    timeoutSeconds: Int,
    startTurn: () -> SendMessageTurn,
    stopGeneration: suspend () -> Unit,
    harvestFinalText: suspend () -> String,
    reportTerminal: suspend (SubAgentTerminal) -> Unit,
    markHeadless: (Uuid) -> Unit = { HeadlessConversations.mark(it) },
    unmarkHeadless: (Uuid) -> Unit = { HeadlessConversations.unmark(it) },
    stopTimeoutMs: Long = SUB_AGENT_STOP_TIMEOUT_MS,
    joinTimeoutMs: Long = SUB_AGENT_JOIN_TIMEOUT_MS,
) {
    markHeadless(conversationId)
    var started: SendMessageTurn? = null
    try {
        val startedTurn = try {
            startTurn()
        } catch (ce: CancellationException) {
            withContext(NonCancellable) { reportTerminal(subAgentTerminalForException(ce)) }
            throw ce
        } catch (t: Throwable) {
            withContext(NonCancellable) { reportTerminal(subAgentTerminalForException(t)) }
            return
        }
        started = startedTurn

        var terminal: SubAgentTerminal? = null
        var cancellation: CancellationException? = null
        try {
            when (val outcome = awaitSubAgentTurn(
                turn = startedTurn,
                timeoutMs = timeoutSeconds.toLong() * 1_000L,
                stopGeneration = stopGeneration,
                stopTimeoutMs = stopTimeoutMs,
                joinTimeoutMs = joinTimeoutMs,
            )) {
                is SubAgentTurnWaitOutcome.Completed -> terminal = subAgentTerminalForSendResult(
                    result = outcome.result,
                    finalText = if (outcome.result.success) harvestFinalText() else "",
                )
                SubAgentTurnWaitOutcome.TimedOut -> terminal = subAgentTimeoutTerminal(timeoutSeconds)
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                stopSubAgentGeneration(startedTurn.job, stopGeneration, stopTimeoutMs, joinTimeoutMs)
            }
            cancellation = ce
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                stopSubAgentGeneration(startedTurn.job, stopGeneration, stopTimeoutMs, joinTimeoutMs)
            }
            terminal = subAgentTerminalForException(t)
        }

        val finalTerminal = terminal ?: subAgentTerminalForException(cancellation!!)
        withContext(NonCancellable) { reportTerminal(finalTerminal) }
        cancellation?.let { throw it }
    } finally {
        val ownedJob = started?.job
        if (ownedJob != null && !ownedJob.isCompleted) {
            // Bounded cleanup detached a non-cooperative generation: keep the headless mark
            // until it really exits so it cannot keep issuing auto-approved tools after the
            // run is reported terminal.
            ownedJob.invokeOnCompletion { unmarkHeadless(conversationId) }
        } else {
            withContext(NonCancellable) { unmarkHeadless(conversationId) }
        }
    }
}
