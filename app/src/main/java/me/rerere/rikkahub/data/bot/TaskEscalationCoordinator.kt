package me.rerere.rikkahub.data.bot

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

private const val ESCALATION_TAG = "TaskEscalationCoord"

/**
 * Resolution returned to a suspended Task Session worker when its escalation
 * (`task_ask_clarification` or `task_request_capability`) is answered, decided, or cancelled.
 */
sealed interface EscalationResolution {
    data class Answered(
        val answer: String,
        val answeredByParent: Boolean,
    ) : EscalationResolution

    data class CapabilityDecision(
        val approved: Boolean,
        val grantGlobally: Boolean = false,
        val note: String? = null,
    ) : EscalationResolution

    data class Cancelled(
        val reason: String,
    ) : EscalationResolution
}

/**
 * Monotonic active-time clock that stops accumulating while paused (e.g. while a task is
 * suspended in [TaskSessionStatus.AWAITING_USER] or [TaskSessionStatus.AWAITING_APPROVAL]).
 */
class PauseAwareClock(
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    initiallyPaused: Boolean = false,
) {
    private val lock = Any()
    private var accumulatedActiveMs: Long = 0L
    private var paused: Boolean = initiallyPaused
    private var lastResumedAtMs: Long = nowMs()

    val isPaused: Boolean
        get() = synchronized(lock) { paused }

    fun pause() {
        synchronized(lock) {
            if (!paused) {
                val now = nowMs()
                accumulatedActiveMs += (now - lastResumedAtMs).coerceAtLeast(0L)
                paused = true
            }
        }
    }

    fun resume() {
        synchronized(lock) {
            if (paused) {
                lastResumedAtMs = nowMs()
                paused = false
            }
        }
    }

    fun setPaused(shouldPause: Boolean) {
        if (shouldPause) pause() else resume()
    }

    fun elapsedActiveMs(): Long = synchronized(lock) {
        if (paused) {
            accumulatedActiveMs
        } else {
            accumulatedActiveMs + (nowMs() - lastResumedAtMs).coerceAtLeast(0L)
        }
    }

    fun remainingMs(timeoutMs: Long): Long = (timeoutMs - elapsedActiveMs()).coerceAtLeast(0L)
}

/**
 * Runs [block] with an execution timeout of [timeoutMs] milliseconds whose clock is PAUSED
 * whenever [isPausedFlow] emits `true`. Waiting for human clarification or approval therefore
 * never consumes a task's execution timeout budget.
 *
 * Returns [block]'s result if it finishes before active execution time reaches [timeoutMs],
 * or `null` if the active timeout budget is exhausted (cancelling [block]'s child coroutine).
 */
suspend fun <T> awaitWithPausableTimeout(
    timeoutMs: Long,
    isPausedFlow: Flow<Boolean>,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    block: suspend CoroutineScope.() -> T,
): T? {
    if (timeoutMs <= 0L) return null

    val initialPaused = (isPausedFlow as? StateFlow<Boolean>)?.value ?: false
    val clock = PauseAwareClock(nowMs = nowMs, initiallyPaused = initialPaused)
    val pausedState = MutableStateFlow(initialPaused)
    val timedOut = AtomicBoolean(false)

    return coroutineScope {
        val stateCollector = launch(start = CoroutineStart.UNDISPATCHED) {
            isPausedFlow.collect { isPaused ->
                clock.setPaused(isPaused)
                pausedState.value = isPaused
            }
        }
        val work = async { block() }
        val watchdog = launch {
            while (work.isActive) {
                if (pausedState.value) {
                    pausedState.first { !it }
                    continue
                }
                val remaining = clock.remainingMs(timeoutMs)
                if (remaining <= 0L) {
                    if (work.isActive && !pausedState.value) {
                        timedOut.set(true)
                        work.cancel(
                            CancellationException("Pause-aware execution timeout exceeded (${timeoutMs}ms)")
                        )
                    }
                    break
                }
                withTimeoutOrNull(remaining) {
                    pausedState.first { it }
                }
            }
        }
        try {
            work.await()
        } catch (ce: CancellationException) {
            if (timedOut.get() && currentCoroutineContext().isActive) {
                null
            } else {
                throw ce
            }
        } finally {
            watchdog.cancel()
            stateCollector.cancel()
        }
    }
}

/**
 * Suspends until BOTH the conversation's active generation job has become `null` AND no
 * escalation / per-tool approval wait is currently paused for the task.
 *
 * This prevents premature task finalization when a background tool pauses for human approval:
 * the initial generation job exits while `isPausedFlow` is `true`, stays paused across multiple
 * sequential tool approvals, and only satisfies `job == null && !isPaused` once the final
 * approval continuation job finishes with zero remaining pending approvals.
 */
suspend fun awaitGenerationAndApprovalsIdle(
    generationJobFlow: Flow<Job?>,
    isPausedFlow: Flow<Boolean>,
) {
    combine(generationJobFlow, isPausedFlow) { job, isPaused ->
        job == null && !isPaused
    }.first { it }
}

/**
 * Coordinates Suspend-Route-Resume escalations for isolated Task Sessions.
 *
 * When a running worker invokes `task_ask_clarification` or `task_request_capability`, the
 * tool coroutine suspends on an in-memory [CompletableDeferred] keyed by `taskConversationId`
 * while preserving the worker's live execution context. Simultaneously:
 * - [pendingEscalations] emits the active escalation for reactive Main Bot UI cards.
 * - [isPausedFlow] emits `true` so [awaitWithPausableTimeout] pauses the task's timeout clock.
 * - [TaskSessionRepository.setPendingEscalation] persists the awaiting status and payload in Room.
 */
class TaskEscalationCoordinator(
    private val taskSessionRepo: TaskSessionRepository,
) {
    private val deferreds = ConcurrentHashMap<Uuid, CompletableDeferred<EscalationResolution>>()
    private val _pendingEscalations = MutableStateFlow<Map<Uuid, PendingTaskEscalation>>(emptyMap())

    /** Live map of suspended tasks awaiting user or Main Bot resolution. */
    val pendingEscalations: StateFlow<Map<Uuid, PendingTaskEscalation>> = _pendingEscalations.asStateFlow()

    /** Emits `true` while [taskConversationId] is suspended awaiting clarification or approval. */
    fun isPausedFlow(taskConversationId: Uuid): Flow<Boolean> =
        pendingEscalations.map { taskConversationId in it }.distinctUntilChanged()

    fun isPaused(taskConversationId: Uuid): Boolean = taskConversationId in _pendingEscalations.value

    fun getPending(taskConversationId: Uuid): PendingTaskEscalation? =
        _pendingEscalations.value[taskConversationId]

    suspend fun awaitClarification(
        taskConversationId: Uuid,
        escalation: PendingTaskEscalation,
        onRegistered: (() -> Unit)? = null,
    ): EscalationResolution = awaitEscalation(
        taskConversationId = taskConversationId,
        awaitingStatus = TaskSessionStatus.AWAITING_USER,
        escalation = escalation.copy(kind = KIND_CLARIFICATION),
        onRegistered = onRegistered,
    )

    suspend fun awaitCapabilityGrant(
        taskConversationId: Uuid,
        escalation: PendingTaskEscalation,
        onRegistered: (() -> Unit)? = null,
    ): EscalationResolution = awaitEscalation(
        taskConversationId = taskConversationId,
        awaitingStatus = TaskSessionStatus.AWAITING_APPROVAL,
        escalation = escalation.copy(kind = KIND_CAPABILITY_REQUEST),
        onRegistered = onRegistered,
    )

    fun resolveAnswer(
        taskConversationId: Uuid,
        answer: String,
        answeredByParent: Boolean,
        expectedEscalationId: String? = null,
    ): Boolean {
        val pending = _pendingEscalations.value[taskConversationId] ?: return false
        if (pending.kind != KIND_CLARIFICATION) return false
        if (expectedEscalationId != null && pending.id != expectedEscalationId) return false
        // Server-side enforcement (P1-08): when the worker explicitly requested a direct user
        // decision (canParentAnswer == false), Main Bot cannot hijack or auto-answer on the user's behalf.
        if (answeredByParent && !pending.canParentAnswer) return false
        val deferred = deferreds[taskConversationId] ?: return false
        val resolution = EscalationResolution.Answered(
            answer = answer,
            answeredByParent = answeredByParent,
        )
        val completed = deferred.complete(resolution)
        if (completed) {
            deferreds.remove(taskConversationId, deferred)
            _pendingEscalations.update { current ->
                if (current[taskConversationId]?.id == pending.id) {
                    current - taskConversationId
                } else {
                    current
                }
            }
        }
        return completed
    }

    /**
     * Registers a real per-tool execution approval wait for a background Task Session.
     * Updates the in-memory [pendingEscalations] state immediately so [isPausedFlow] becomes `true`
     * before the current generation job exits, persists [TaskSessionStatus.AWAITING_APPROVAL] in
     * Room, and exposes an actionable approval card in Main Bot & Task Detail.
     */
    suspend fun registerToolApprovalWait(
        taskConversationId: Uuid,
        toolCallId: String,
        toolName: String,
        argsPreview: String,
        reason: String = "",
    ) {
        val escalation = PendingTaskEscalation(
            id = "tool_$toolCallId",
            kind = KIND_TOOL_APPROVAL,
            question = "允许此任务执行工具「$toolName」吗？",
            blockingReason = reason.ifBlank { "需要确认后再执行具体操作" },
            toolCallId = toolCallId,
            toolName = toolName,
            toolArgsPreview = argsPreview.take(400),
            createdAtMs = System.currentTimeMillis(),
        )
        // Update live state FIRST so isPausedFlow turns true synchronously before the
        // generation job finishes and sets _generationJob = null.
        _pendingEscalations.update { it + (taskConversationId to escalation) }
        runCatching {
            taskSessionRepo.setPendingEscalation(
                conversationId = taskConversationId,
                status = TaskSessionStatus.AWAITING_APPROVAL,
                escalation = escalation,
            )
        }.onFailure { err ->
            logSafe { Log.w(ESCALATION_TAG, "failed to persist tool approval wait for $taskConversationId", err) }
        }
    }

    /**
     * Atomically advances a pending tool-approval wait to the next pending tool in the same turn
     * (keeping [isPausedFlow] continuously `true` with zero gap), or clears it when [nextToolCallId]
     * is null and restores [TaskSessionStatus.RUNNING] in Room.
     */
    suspend fun replaceOrClearToolApprovalWait(
        taskConversationId: Uuid,
        resolvedToolCallId: String,
        nextToolCallId: String? = null,
        nextToolName: String? = null,
        nextArgsPreview: String = "",
        nextReason: String = "",
    ) {
        if (nextToolCallId != null && nextToolName != null) {
            registerToolApprovalWait(
                taskConversationId = taskConversationId,
                toolCallId = nextToolCallId,
                toolName = nextToolName,
                argsPreview = nextArgsPreview,
                reason = nextReason,
            )
            return
        }
        clearToolApprovalWait(taskConversationId, resolvedToolCallId)
    }

    /** Clears a pending per-tool approval wait and restores [TaskSessionStatus.RUNNING] in Room. */
    suspend fun clearToolApprovalWait(
        taskConversationId: Uuid,
        toolCallId: String,
    ) {
        val expectedId = "tool_$toolCallId"
        _pendingEscalations.update { current ->
            val active = current[taskConversationId]
            if (active != null && (active.id == expectedId || active.kind == KIND_TOOL_APPROVAL)) {
                current - taskConversationId
            } else {
                current
            }
        }
        runCatching {
            val existing = taskSessionRepo.getById(taskConversationId)
            if (existing != null && existing.status == TaskSessionStatus.AWAITING_APPROVAL &&
                existing.pendingEscalation?.let { it.id == expectedId || it.kind == KIND_TOOL_APPROVAL } == true
            ) {
                taskSessionRepo.setPendingEscalation(
                    conversationId = taskConversationId,
                    status = TaskSessionStatus.RUNNING,
                    escalation = null,
                )
            }
        }.onFailure { err ->
            logSafe { Log.w(ESCALATION_TAG, "failed to clear tool approval wait for $taskConversationId", err) }
        }
    }

    fun resolveCapability(
        taskConversationId: Uuid,
        approved: Boolean,
        grantGlobally: Boolean = false,
        note: String? = null,
        expectedEscalationId: String? = null,
        expectedPack: CapabilityPack? = null,
    ): Boolean {
        val pending = _pendingEscalations.value[taskConversationId] ?: return false
        if (pending.kind != KIND_CAPABILITY_REQUEST) return false
        if (expectedEscalationId != null && pending.id != expectedEscalationId) return false
        if (expectedPack != null && pending.requestedPack != expectedPack) return false
        val deferred = deferreds[taskConversationId] ?: return false
        val resolution = EscalationResolution.CapabilityDecision(
            approved = approved,
            grantGlobally = grantGlobally,
            note = note,
        )
        val completed = deferred.complete(resolution)
        if (completed) {
            deferreds.remove(taskConversationId, deferred)
            _pendingEscalations.update { current ->
                if (current[taskConversationId]?.id == pending.id) {
                    current - taskConversationId
                } else {
                    current
                }
            }
        }
        return completed
    }

    fun cancelAllForTask(
        taskConversationId: Uuid,
        reason: String = "cancelled",
    ) {
        val deferred = deferreds.remove(taskConversationId)
        _pendingEscalations.update { it - taskConversationId }
        deferred?.complete(EscalationResolution.Cancelled(reason))
    }

    private suspend fun awaitEscalation(
        taskConversationId: Uuid,
        awaitingStatus: TaskSessionStatus,
        escalation: PendingTaskEscalation,
        onRegistered: (() -> Unit)?,
    ): EscalationResolution {
        val normalized = if (escalation.id.isBlank()) {
            escalation.copy(id = "esc_${Uuid.random().toString().replace("-", "").take(8)}")
        } else {
            escalation
        }
        val deferred = CompletableDeferred<EscalationResolution>()
        deferreds.put(taskConversationId, deferred)
            ?.complete(EscalationResolution.Cancelled("superseded"))

        runCatching {
            taskSessionRepo.setPendingEscalation(
                conversationId = taskConversationId,
                status = awaitingStatus,
                escalation = normalized,
            )
        }.onFailure { err ->
            logSafe { Log.w(ESCALATION_TAG, "failed to persist pending escalation for $taskConversationId", err) }
        }

        _pendingEscalations.update { it + (taskConversationId to normalized) }

        onRegistered?.invoke()

        var outcome: EscalationResolution? = null
        return try {
            val resolved = deferred.await()
            outcome = resolved
            resolved
        } finally {
            withContext(NonCancellable) {
                deferreds.remove(taskConversationId, deferred)
                _pendingEscalations.update { current ->
                    if (current[taskConversationId]?.id == normalized.id) {
                        current - taskConversationId
                    } else {
                        current
                    }
                }
                runCatching {
                    val existing = taskSessionRepo.getById(taskConversationId)
                    if (existing != null && !existing.status.isTerminal) {
                        val nextStatus = when (outcome) {
                            is EscalationResolution.Answered,
                            is EscalationResolution.CapabilityDecision,
                            -> TaskSessionStatus.RUNNING

                            is EscalationResolution.Cancelled -> {
                                if (existing.status.isAwaiting) TaskSessionStatus.CANCELLED else existing.status
                            }

                            null -> {
                                if (existing.status.isAwaiting) TaskSessionStatus.CANCELLED else existing.status
                            }
                        }
                        taskSessionRepo.setPendingEscalation(
                            conversationId = taskConversationId,
                            status = nextStatus,
                            escalation = null,
                        )
                    }
                }.onFailure { err ->
                    logSafe { Log.w(ESCALATION_TAG, "failed to clear pending escalation for $taskConversationId", err) }
                }
            }
        }
    }

    companion object {
        const val KIND_CLARIFICATION = "clarification"
        const val KIND_CAPABILITY_REQUEST = "capability_request"
        const val KIND_TOOL_APPROVAL = "tool_approval"
    }
}

private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
