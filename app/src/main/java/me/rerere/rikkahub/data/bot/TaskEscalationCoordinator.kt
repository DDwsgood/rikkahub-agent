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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * Like [awaitGenerationAndApprovalsIdle], but enforces [approvalTimeoutMs] over cumulative time
 * spent paused waiting for clarification/approval — NOT over active generation. An unattended
 * Cron run that nobody approves still fails closed by returning `false`, while an approved
 * continuation that legitimately generates for longer than the timeout is never killed.
 *
 * Returns `true` once generation is idle and not paused; `false` when the approval-wait budget
 * is exhausted. Cancellation propagates normally.
 */
suspend fun awaitGenerationAndApprovalsIdleWithApprovalTimeout(
    generationJobFlow: Flow<Job?>,
    isPausedFlow: Flow<Boolean>,
    approvalTimeoutMs: Long,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
): Boolean {
    if (approvalTimeoutMs <= 0L) return false
    return coroutineScope {
        // (idle, paused) snapshot collected from the production flows.
        val states = MutableStateFlow<Pair<Boolean, Boolean>?>(null)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            combine(generationJobFlow, isPausedFlow) { job, isPaused ->
                (job == null) to isPaused
            }.collect { states.value = it }
        }
        try {
            var usedPausedMs = 0L
            var pausedAtMs: Long? = null
            while (true) {
                val (idle, paused) = states.first { it != null }!!
                if (paused) {
                    if (pausedAtMs == null) pausedAtMs = nowMs()
                    val elapsedPausedMs = (nowMs() - pausedAtMs!!).coerceAtLeast(0L)
                    val remaining = approvalTimeoutMs - usedPausedMs - elapsedPausedMs
                    if (remaining <= 0L) return@coroutineScope false
                    val resumed = withTimeoutOrNull(remaining) {
                        states.first { it != null && !it.second }
                        true
                    }
                    if (resumed == null && states.value?.second == true) {
                        return@coroutineScope false
                    }
                } else {
                    pausedAtMs?.let { startedAt ->
                        usedPausedMs += (nowMs() - startedAt).coerceAtLeast(0L)
                    }
                    pausedAtMs = null
                    if (idle) return@coroutineScope true
                    // Active generation: wait for a pause or completion without consuming budget.
                    states.first { it != null && (it.first || it.second) }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } finally {
            collector.cancel()
        }
    }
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
    /**
     * Serialises read-check-write of task_sessions.pending_request_json across register/clear/
     * finally-cleanup paths so a superseded escalation's cleanup can never interleave between a
     * new escalation's read and write.
     */
    private val dbMutex = Mutex()

    /** Live map of suspended tasks awaiting user or Main Bot resolution. */
    val pendingEscalations: StateFlow<Map<Uuid, PendingTaskEscalation>> = _pendingEscalations.asStateFlow()

    /** Emits `true` while [taskConversationId] is suspended awaiting clarification or approval. */
    fun isPausedFlow(taskConversationId: Uuid): Flow<Boolean> =
        pendingEscalations.map { taskConversationId in it }.distinctUntilChanged()

    fun isPaused(taskConversationId: Uuid): Boolean = taskConversationId in _pendingEscalations.value

    fun getPending(taskConversationId: Uuid): PendingTaskEscalation? =
        _pendingEscalations.value[taskConversationId]

    /**
     * Startup reconciliation for escalation rows persisted by a previous process. In-memory
     * [CompletableDeferred]s never survive process death, so any AWAITING_USER /
     * AWAITING_APPROVAL row with no live waiter can never be resolved again. Close those rows
     * safely as FAILED with an explanatory summary instead of leaving them stuck forever.
     *
     * Rows with a live deferred / pending entry in THIS process are skipped so normal
     * in-flight suspension semantics are preserved.
     */
    suspend fun recoverOrphanedEscalations(
        reason: String = "应用重启时任务正在等待用户确认，已安全终止；请重新发起任务。",
        /** Only rows created before this process/engine timestamp are considered restart leftovers. */
        createdBeforeMs: Long = Long.MAX_VALUE,
        /**
         * Invoked for each row actually transitioned to FAILED, so callers can clear the
         * conversation's persisted Pending tool/approval state and other turn-scoped residue.
         */
        onRecovered: suspend (Uuid) -> Unit = {},
    ): Int {
        val rows = runCatching { taskSessionRepo.listAwaitingTasks() }.getOrNull() ?: return 0
        var recovered = 0
        for (row in rows) {
            if (row.createdAtMs >= createdBeforeMs) continue
            if (deferreds.containsKey(row.conversationId)) continue
            if (_pendingEscalations.value.containsKey(row.conversationId)) continue
            // Re-check status immediately before closing; a live task could have advanced.
            val latest = runCatching { taskSessionRepo.getById(row.conversationId) }.getOrNull()
                ?: continue
            if (latest.createdAtMs >= createdBeforeMs) continue
            if (!latest.status.isAwaiting) continue
            if (deferreds.containsKey(latest.conversationId)) continue
            val closed = try {
                taskSessionRepo.markFinished(
                    conversationId = latest.conversationId,
                    status = TaskSessionStatus.FAILED,
                    summary = reason,
                )
                true
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                logSafe { Log.w(ESCALATION_TAG, "recoverOrphanedEscalations failed for ${latest.conversationId}", err) }
                false
            }
            if (!closed) continue
            recovered++
            try {
                onRecovered(latest.conversationId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                logSafe { Log.w(ESCALATION_TAG, "recoverOrphanedEscalations cleanup failed for ${latest.conversationId}", err) }
            }
        }
        return recovered
    }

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
            dbMutex.withLock {
                taskSessionRepo.setPendingEscalation(
                    conversationId = taskConversationId,
                    status = TaskSessionStatus.AWAITING_APPROVAL,
                    escalation = escalation,
                )
            }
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
            if (active != null && active.id == expectedId) {
                current - taskConversationId
            } else {
                current
            }
        }
        runCatching {
            dbMutex.withLock {
                val existing = taskSessionRepo.getById(taskConversationId)
                if (existing != null && existing.status == TaskSessionStatus.AWAITING_APPROVAL &&
                    existing.pendingEscalation?.id == expectedId
                ) {
                    taskSessionRepo.setPendingEscalation(
                        conversationId = taskConversationId,
                        status = TaskSessionStatus.RUNNING,
                        escalation = null,
                    )
                }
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
            dbMutex.withLock {
                taskSessionRepo.setPendingEscalation(
                    conversationId = taskConversationId,
                    status = awaitingStatus,
                    escalation = normalized,
                )
            }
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
                    dbMutex.withLock {
                        val existing = taskSessionRepo.getById(taskConversationId)
                        // Only clean up the DB row still owned by THIS escalation. If a newer
                        // escalation replaced it (supersede race), leave the new pending row and
                        // its status untouched so memory and DB stay consistent.
                        if (existing != null && !existing.status.isTerminal &&
                            existing.pendingEscalation?.id == normalized.id
                        ) {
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
