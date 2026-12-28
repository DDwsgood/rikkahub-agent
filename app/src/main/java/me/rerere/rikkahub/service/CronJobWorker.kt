package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import me.rerere.rikkahub.data.bot.TaskExecutionRegistry
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.CronJobWakeActivity
import me.rerere.rikkahub.R
import me.rerere.rikkahub.awaitBackgroundStartupReady
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.CapabilityPackCatalog
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findAssistantById
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.preferences.WebhookDeliveryState
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

private const val TAG = "CronJobWorker"

/** Outer bound on how long after [startedAtMs] a WorkManager replay can plausibly arrive. */
internal const val REPLAY_WINDOW_MS = 10L * 60_000L

/** Wait for the generation flow to go idle within the caller's deadline (external automation). */
internal suspend fun awaitGenerationTerminal(
    flow: Flow<Job?>,
    timeoutMs: Long,
): Boolean {
    val completed: Unit? = withTimeoutOrNull(timeoutMs) {
        flow.first { it == null }
        Unit // Without this sentinel, both natural completion and timeout return null.
    }
    return completed != null
}

/**
 * Await the actual turn result without a Cron deadline. The generation runs in
 * ChatService's scope, so a stopped worker must explicitly cancel its own turn.
 */
internal suspend fun awaitLlmTurn(turn: SendMessageTurn): SendMessageResult {
    var finished = false
    try {
        val result = turn.result.await()
        finished = true
        return result
    } finally {
        withContext(NonCancellable) {
            turn.job?.let { job ->
                if (finished) job.join() else job.cancelAndJoin()
            }
        }
    }
}

/** Outcome of awaiting a Cron LLM turn with a paused-only approval budget. */
internal sealed interface CronTurnWaitOutcome {
    data class Completed(
        val result: SendMessageResult,
        /** Cumulative paused time already charged against the approval budget. */
        val pausedUsedMs: Long,
    ) : CronTurnWaitOutcome

    data class ApprovalTimedOut(
        val pausedUsedMs: Long,
    ) : CronTurnWaitOutcome
}

/**
 * Awaits [turn]'s result while charging ONLY time spent paused on a pending clarification,
 * capability request, or tool approval escalation against [approvalTimeoutMs]. Active generation
 * never consumes the budget, while a tool that suspends inside the generation job awaiting
 * `TaskEscalationCoordinator` (result never completes, job stays active) still times out
 * fail-closed. The caller is responsible for cancelling [turn] and writing the terminal state
 * when [CronTurnWaitOutcome.ApprovalTimedOut] is returned.
 */
internal suspend fun awaitCronTurnResultWithPausedTimeout(
    turn: SendMessageTurn,
    isPausedFlow: Flow<Boolean>,
    approvalTimeoutMs: Long,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
): CronTurnWaitOutcome {
    if (approvalTimeoutMs <= 0L) return CronTurnWaitOutcome.ApprovalTimedOut(0L)
    if (turn.result.isCompleted) {
        return CronTurnWaitOutcome.Completed(turn.result.await(), 0L)
    }
    return coroutineScope {
        val resultDone = MutableStateFlow(false)
        val states = MutableStateFlow<Pair<Boolean, Boolean>?>(null) // paused to completed
        val resultWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            turn.result.join()
            resultDone.value = true
        }
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            combine(isPausedFlow, resultDone) { paused, done -> paused to done }
                .collect { states.value = it }
        }
        try {
            var usedPausedMs = 0L
            var pausedAtMs: Long? = null
            while (true) {
                val (paused, done) = states.first { it != null }!!
                if (done) {
                    pausedAtMs?.let { startedAt ->
                        usedPausedMs += (nowMs() - startedAt).coerceAtLeast(0L)
                        pausedAtMs = null
                    }
                    return@coroutineScope CronTurnWaitOutcome.Completed(turn.result.await(), usedPausedMs)
                }
                if (paused) {
                    if (pausedAtMs == null) pausedAtMs = nowMs()
                    val elapsedPausedMs = (nowMs() - pausedAtMs!!).coerceAtLeast(0L)
                    val remaining = approvalTimeoutMs - usedPausedMs - elapsedPausedMs
                    if (remaining <= 0L) {
                        val total = (usedPausedMs + elapsedPausedMs).coerceAtLeast(0L)
                        return@coroutineScope CronTurnWaitOutcome.ApprovalTimedOut(total)
                    }
                    val next = withTimeoutOrNull(remaining) {
                        states.first { it != null && (it.second || !it.first) }
                    }
                    if (next == null) {
                        if (states.value?.second == true) {
                            val elapsed = (nowMs() - pausedAtMs!!).coerceAtLeast(0L)
                            val total = (usedPausedMs + elapsed).coerceAtLeast(0L)
                            return@coroutineScope CronTurnWaitOutcome.Completed(turn.result.await(), total)
                        }
                        if (states.value?.first == true) {
                            val elapsed = (nowMs() - pausedAtMs!!).coerceAtLeast(0L)
                            val total = (usedPausedMs + elapsed).coerceAtLeast(0L)
                            return@coroutineScope CronTurnWaitOutcome.ApprovalTimedOut(total)
                        }
                    }
                } else {
                    pausedAtMs?.let { startedAt ->
                        usedPausedMs += (nowMs() - startedAt).coerceAtLeast(0L)
                        pausedAtMs = null
                    }
                    // Active generation: wake on completion or a newly pending escalation.
                    states.first { it != null && (it.second || it.first) }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            CronTurnWaitOutcome.ApprovalTimedOut(usedPausedMs)
        } finally {
            collector.cancel()
            resultWatcher.cancel()
        }
    }
}

/**
 * Fail-closed Cron approval-timeout finalization shared by the in-generation escalation timeout
 * and the post-turn approval idle timeout. Runs under [NonCancellable] so cancellation of the
 * worker cannot leave the turn/job/escalation or TaskSession half-finalized. Callers must invoke
 * this exactly once and return immediately afterwards so no duplicate terminal state is written.
 */
internal suspend fun finalizeCronApprovalTimeout(
    conversationId: Uuid,
    turnJob: Job?,
    errorMessage: String,
    cancelAllForTask: (Uuid, String) -> Unit,
    stopGeneration: suspend (Uuid) -> Unit,
    markTaskFailed: suspend (Uuid, String) -> Unit,
    notifyTaskStateChanged: (Uuid) -> Unit,
) {
    withContext(NonCancellable) {
        cancelAllForTask(conversationId, "approval_timeout")
        runCatching { stopGeneration(conversationId) }
        if (turnJob != null) {
            runCatching {
                turnJob.cancel(CancellationException("Cron approval timeout"))
                turnJob.join()
            }
        }
        runCatching { markTaskFailed(conversationId, errorMessage) }
        notifyTaskStateChanged(conversationId)
    }
}

/**
 * Resolves the assistant a scheduled job executes as. In Bot mode every job runs as the Main
 * Bot regardless of the legacy `assistantId` column (migrated rows are also rewritten to
 * DEFAULT_ASSISTANT_ID, but the runtime pin protects restored/old backups too). Pre-migration
 * installs keep the legacy per-job assistant.
 */
internal fun resolveScheduledJobAssistantId(
    job: ScheduledJobEntity,
    settings: Settings?,
): Uuid? {
    if (settings?.botModeMigrated == true) return DEFAULT_ASSISTANT_ID
    return runCatching { Uuid.parse(job.assistantId) }.getOrNull()
}

internal fun resolveScheduledJobAssistant(
    job: ScheduledJobEntity,
    settings: Settings,
): Assistant? {
    if (settings.botModeMigrated) {
        return settings.findAssistantById(DEFAULT_ASSISTANT_ID) ?: settings.assistants.firstOrNull()
    }
    val id = runCatching { Uuid.parse(job.assistantId) }.getOrNull() ?: return null
    return settings.findAssistantById(id)
}

/**
 * The slot to stamp into the run row. Manual fires (trigger_job_now) happen at nowMs and
 * are NOT bound to any scheduled slot — stamping them with [jobNextRunAtMs] would poison
 * the next regular fire's replay guard. Natural fires stamp the slot they were enqueued
 * for so a true WorkManager replay still matches.
 */
internal fun computeRunSlot(isManual: Boolean, jobNextRunAtMs: Long?, nowMs: Long): Long =
    if (isManual) nowMs else (jobNextRunAtMs ?: nowMs)

/**
 * A WorkManager replay re-fires the SAME enqueued work request, so a true replay's
 * [slotMs] matches the prior row's exactly. The age/source decision is delegated to the
 * unified [shouldSuppressSameSlotFire] rule.
 */
internal fun shouldSuppressAsReplay(
    priorRow: ScheduledJobRunEntity?,
    slotMs: Long,
    nowMs: Long,
    windowMs: Long = REPLAY_WINDOW_MS,
): Boolean {
    if (priorRow == null) return false
    if (priorRow.scheduledAtMs != slotMs) return false
    return shouldSuppressSameSlotFire(priorRow, nowMs, windowMs)
}

/**
 * Unified same-slot at-most-once rule for BOTH the natural replay guard
 * ([shouldSuppressAsReplay]) and the exact-backend safety backup
 * ([CronJobScheduler.enqueueBackup]). The caller has already selected the most-recent
 * same-slot non-skip row ([ScheduledJobRunRepository.getMostRecentNonSkipForSlot]).
 *
 * The decision is source-aware via the row's own timestamps, so both racing directions
 * (backup-first-then-primary, and primary-first-then-backup) are idempotent:
 *
 *  - `startedAtMs >= scheduledAtMs` → a REAL natural execution of that slot. Natural fires
 *    always start at/after their stamped slot (exact alarm, WorkManager delay, or a late
 *    retry with backoff beyond any window). Any such row suppresses a duplicate at ANY age:
 *    there is deliberately no execution window, because a duplicate (late primary, late
 *    retry, or the backup) must never re-execute a slot whose side effects already happened.
 *  - `startedAtMs < scheduledAtMs` → a legacy manual fire: old versions stamped the FUTURE
 *    scheduled slot into manual runs, whose [ScheduledJobRunEntity.startedAtMs] precedes
 *    that slot. Only suppress within the original [REPLAY_WINDOW_MS]; a 16-hour-old legacy
 *    row must never suppress today's real fire.
 */
internal fun shouldSuppressSameSlotFire(
    priorRow: ScheduledJobRunEntity?,
    nowMs: Long,
    windowMs: Long = REPLAY_WINDOW_MS,
): Boolean {
    if (priorRow == null) return false
    if (priorRow.outcome == "concurrent_skip" || priorRow.outcome == "skipped_catchup") return false
    return if (priorRow.startedAtMs >= priorRow.scheduledAtMs) {
        true
    } else {
        priorRow.startedAtMs >= nowMs - windowMs
    }
}

/**
 * At-most-once rule for the exact-backend safety backup ([CronJobScheduler.enqueueBackup]):
 * the backup is a KNOWN duplicate of the same natural slot, so a real same-slot execution
 * suppresses it regardless of age. Shared with the natural replay guard via
 * [shouldSuppressSameSlotFire] so both directions of the backup/primary race are idempotent.
 */
internal fun shouldSuppressBackupFire(
    priorNonSkipRow: ScheduledJobRunEntity?,
    nowMs: Long,
): Boolean = shouldSuppressSameSlotFire(priorNonSkipRow, nowMs)

/**
 * What a worker that lost the concurrency race to an already-running fire of the same job
 * should do. Manual fires are bonus — skipping them is fine (the running natural fire keeps
 * the regular chain alive). A natural fire MUST NOT consume its slot: it returns RETRY so
 * WorkManager re-attempts it (with backoff) after the running fire finishes, preserving the
 * next scheduled execution. `concurrent_skip` is still recorded for history, and the replay
 * guard explicitly ignores it ([shouldSuppressAsReplay] excludes the outcome).
 */
internal enum class ConcurrentSkipDecision { SUCCESS, RETRY }

internal fun decideConcurrentSkip(isManual: Boolean): ConcurrentSkipDecision =
    if (isManual) ConcurrentSkipDecision.SUCCESS else ConcurrentSkipDecision.RETRY

/** Best-effort terminal write for a Cron worker's agent_runs ledger row on cancellation. */
internal suspend fun markCronLedgerTerminal(
    agentRunRepo: AgentRunRepository,
    ledgerId: String?,
    status: AgentRunStatus,
    errorMessage: String? = null,
) {
    ledgerId ?: return
    runCatching { agentRunRepo.markTerminal(ledgerId, status, errorMessage) }
}

/**
 * Tracks which jobs currently have a worker actively running. Prevents two
 * concurrent fires from racing on the same job — the second one writes a
 * 'concurrent_skip' history row and returns immediately.
 */
private object CronJobRunningTracker {
    private val running = ConcurrentHashMap.newKeySet<String>()
    private val activeRuns = ConcurrentHashMap.newKeySet<String>()
    fun start(jobId: String): Boolean = running.add(jobId)
    fun stop(jobId: String) { running.remove(jobId) }
    fun registerRun(runId: String) { activeRuns.add(runId) }
    fun unregisterRun(runId: String) { activeRuns.remove(runId) }
    fun isRunActive(runId: String): Boolean = activeRuns.contains(runId)
}

internal fun isCronRunActiveInCurrentProcess(runId: String): Boolean =
    CronJobRunningTracker.isRunActive(runId)

/**
 * P1-08: Process-scoped live cancellation registry for active CronJobWorker runs (both LLM-mode
 * and direct-mode) keyed by their `task_sessions.conversation_id`. Registered with
 * [me.rerere.rikkahub.data.bot.TaskExecutionRegistry.registerCronCanceller] so Stop controls in
 * Main Bot / Task Detail genuinely terminate running scheduled executions.
 */
object ActiveCronRunRegistry {
    private data class Handle(
        val job: Job?,
        val onCancel: () -> Unit,
    )

    private val active = ConcurrentHashMap<Uuid, Handle>()

    fun register(taskId: Uuid, job: Job?, onCancel: () -> Unit = {}) {
        active[taskId] = Handle(job = job, onCancel = onCancel)
    }

    fun unregister(taskId: Uuid) {
        active.remove(taskId)
    }

    fun isControllable(taskId: Uuid): Boolean = active.containsKey(taskId)

    fun cancel(taskId: Uuid): Boolean {
        val handle = active.remove(taskId) ?: return false
        // Cancel the run first: once the turn or approval is torn down, a run that is still
        // active would report that as its own failure.
        handle.job?.cancel(RunStoppedByUserException())
        runCatching { handle.onCancel() }
        return true
    }
}

/**
 * Decides whether a completed scheduled LLM run should post a proactive briefing note
 * into [MAIN_BOT_CONVERSATION_ID].
 *
 * When [cronProactiveBriefingOnly] is `true` (default), routine successful runs archive
 * silently in the drawer's `task_sessions` feed; only failures or replies carrying an
 * explicit `[BRIEFING]` / `[重要]` marker interrupt the Main Bot thread.
 */
internal fun shouldPostCronBriefingToMainBot(
    cronProactiveBriefingOnly: Boolean,
    outcome: String,
    summary: String,
): Boolean {
    if (!cronProactiveBriefingOnly) return true
    if (!outcome.trim().equals("success", ignoreCase = true)) return true
    return summary.contains("[BRIEFING]", ignoreCase = true) ||
        summary.contains("[重要]")
}

internal fun formatCronMainBotBriefing(
    jobName: String,
    outcome: String,
    summary: String,
): String {
    val isSuccess = outcome.trim().equals("success", ignoreCase = true)
    val header = if (isSuccess) {
        "[定时任务简报] $jobName"
    } else {
        "[定时任务失败] $jobName ($outcome)"
    }
    val cleanedBody = summary.trim()
        .replace(Regex("""^(\[BRIEFING\]|\[重要\])\s*""", RegexOption.IGNORE_CASE), "")
        .take(1500)
    return if (cleanedBody.isNotEmpty()) "$header\n\n$cleanedBody" else header
}

internal fun buildCronTaskSession(
    conversationId: Uuid,
    jobName: String,
    ledgerId: String?,
    resolvedModelId: Uuid?,
    grantedPacks: Set<CapabilityPack>,
    nowMs: Long,
): TaskSession = TaskSession(
    conversationId = conversationId,
    parentConversationId = MAIN_BOT_CONVERSATION_ID,
    agentRunId = ledgerId,
    sessionKind = SessionKind.TASK,
    triggerSource = TaskTriggerSource.CRON,
    title = jobName,
    modelTier = ModelTier.BALANCED,
    resolvedModelId = resolvedModelId,
    grantedPacks = grantedPacks,
    presentationMode = TaskPresentationMode.INTERNAL_REPORT,
    status = TaskSessionStatus.RUNNING,
    createdAtMs = nowMs,
    updatedAtMs = nowMs,
)

internal const val OUTCOME_CANCELLED = "cancelled"

/** Outcomes the user asked for; they are neither a success nor worth a failure alert. */
internal fun isIntentionalNonRun(outcome: String): Boolean =
    outcome == "skipped" || outcome == OUTCOME_CANCELLED

class CronJobWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val repo: ScheduledJobRepository by inject()
    private val runRepo: ScheduledJobRunRepository by inject()
    private val scheduler: CronJobScheduler by inject()
    private val chatService: ChatService by inject()
    private val conversationRepo: ConversationRepository by inject()
    private val taskSessionRepo: TaskSessionRepository by inject()
    private val taskSessionEngine: me.rerere.rikkahub.data.bot.TaskSessionEngine by inject()
    private val escalationCoordinator: me.rerere.rikkahub.data.bot.TaskEscalationCoordinator by inject()
    private val toolApprovalPreferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences by inject()
    private val settingsStore: SettingsStore by inject()
    private val localTools: LocalTools by inject()
    private val directRunner: DirectModeActionRunner by inject()
    private val agentRunRepo: AgentRunRepository by inject()
    private val diagnosticsStore: ScheduleRunDiagnosticsStore by inject()
    private val deliveryPrefs: me.rerere.rikkahub.data.preferences.ScheduleDeliveryPreferences by inject()
    private val telegramPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences by inject()

    /** Required for expedited exact-alarm work on Android 11 and lower. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val jobId = inputData.getString(KEY_JOB_ID)
        // The display name rides along in inputData (armed via alarm extras), so the
        // foreground notification never depends on Room being ready in a cold-started
        // process.
        return createExecutionForegroundInfo(
            jobId = jobId,
            jobName = inputData.getString(KEY_JOB_NAME),
        )
    }

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        // Never read/execute scheduled-job business data until restore/recovery/migration/orphan
        // sweep has finished (AppStartupGate). Otherwise a startup-window run could create a
        // [Scheduled] headless conversation before the orphan sweep and get swept while active.
        if (!awaitBackgroundStartupReady()) {
            Log.w(TAG, "doWork: app startup not ready for $jobId; retrying")
            return Result.retry()
        }
        val isManual = inputData.getBoolean(KEY_MANUAL, false)
        val isBackup = inputData.getBoolean(KEY_IS_BACKUP, false)
        val requestedSlotMs = inputData.getLong(KEY_SCHEDULED_AT_MS, Long.MIN_VALUE)
            .takeUnless { it == Long.MIN_VALUE }
        val alarmReceivedAtMs = inputData.getLong(KEY_ALARM_RECEIVED_AT_MS, Long.MIN_VALUE)
            .takeUnless { it == Long.MIN_VALUE }
        val triggerSource = inputData.getString(KEY_TRIGGER_SOURCE) ?: when {
            isManual -> "manual"
            isBackup -> "wm_backup"
            else -> "wm_fallback"
        }

        if (!CronJobRunningTracker.start(jobId)) {
            val skipNowMs = System.currentTimeMillis()
            val skipRunId = Uuid.random().toString()
            recordRun(skipRunId, jobId, scheduledAtMs = requestedSlotMs ?: skipNowMs,
                outcome = "concurrent_skip", mode = inputData.getString(KEY_JOB_MODE) ?: "?", convId = null, errorMessage = null)
            runCatching {
                diagnosticsStore.record(
                    ScheduleRunTrace(
                        runId = skipRunId,
                        jobId = jobId,
                        jobName = inputData.getString(KEY_JOB_NAME) ?: jobId,
                        mode = inputData.getString(KEY_JOB_MODE) ?: "?",
                        triggerSource = triggerSource,
                        scheduledAtMs = requestedSlotMs ?: skipNowMs,
                        alarmReceivedAtMs = alarmReceivedAtMs,
                        workerStartedAtMs = skipNowMs,
                        foregroundResult = "skipped_concurrent",
                        finishedAtMs = skipNowMs,
                        executionDurationMs = 0L,
                        outcome = "concurrent_skip",
                    )
                )
            }
            // A natural fire that loses the concurrency race must NOT consume and drop its
            // slot — returning RETRY lets WorkManager re-attempt it once the running fire
            // completes (its own completion keeps the chain alive either way).
            return when (decideConcurrentSkip(isManual)) {
                ConcurrentSkipDecision.SUCCESS -> Result.success()
                ConcurrentSkipDecision.RETRY -> Result.retry()
            }
        }

        val nowMs = System.currentTimeMillis()
        val workerStartElapsedMs = android.os.SystemClock.elapsedRealtime()
        val runRowId = Uuid.random().toString()
        CronJobRunningTracker.registerRun(runRowId)
        var ledgerId: String? = null
        var runRowInserted = false
        var runRowTerminal = false
        var stagedWebhookDeliveryId: String? = null
        var recoverOutboxAfterCancellation = false
        var jobMode: String? = inputData.getString(KEY_JOB_MODE)
        var jobName: String? = inputData.getString(KEY_JOB_NAME)
        var executedOutcome: String? = null
        var executedErrorMessage: String? = null
        var slotMs: Long = requestedSlotMs ?: nowMs
        var foregroundResult = "skipped"
        var foregroundAtMs: Long? = null

        try {
            val job = repo.getById(jobId) ?: return Result.success()
            if (!job.enabled) return Result.success()
            jobMode = job.mode
            jobName = job.name

            // WorkManager otherwise imposes a roughly ten-minute execution limit. Promote
            // only while this user-requested job is active; there is no always-on service.
            try {
                setForeground(createExecutionForegroundInfo(jobId, job.name))
                foregroundResult = "promoted"
                foregroundAtMs = System.currentTimeMillis()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                // Short jobs can still complete under normal WorkManager limits when an OEM
                // rejects foreground promotion. Keep the run alive and retain diagnostics.
                foregroundResult = "denied:${t::class.simpleName}"
                foregroundAtMs = System.currentTimeMillis()
                Log.w(TAG, "Unable to promote scheduled job $jobId to foreground", t)
            }

            // Bounds re-check (defends against a stale enqueue surviving a job edit). The
            // disable goes through the scheduler's linearized fresh-read transition so the
            // startup snapshot never overwrites the user's latest mode/config.
            if (boundsExpired(job, nowMs)) {
                scheduler.disableExpired(jobId)
                return Result.success()
            }

            // Slot stamp: manual fires use nowMs (they aren't bound to a scheduled slot);
            // natural fires use job.nextRunAtMs so a true WorkManager replay can be detected.
            val scheduledAtMs = computeRunSlot(
                isManual = isManual,
                jobNextRunAtMs = requestedSlotMs ?: job.nextRunAtMs,
                nowMs = nowMs,
            )
            slotMs = scheduledAtMs

            if (!isManual) {
                val priorRow = runRepo.getMostRecentNonSkipForSlot(jobId, scheduledAtMs)
                val suppress = if (isBackup) shouldSuppressBackupFire(priorRow, nowMs)
                               else shouldSuppressAsReplay(priorRow, scheduledAtMs, nowMs)
                if (suppress) {
                    Log.w(TAG, "doWork: suppressing duplicate fire for $jobId " +
                            "(prior row ${priorRow!!.id} same scheduledAtMs=$scheduledAtMs outcome=${priorRow.outcome} backup=$isBackup)")
                    val replayDoneMs = System.currentTimeMillis()
                    runRepo.insert(ScheduledJobRunEntity(
                        id = runRowId,
                        jobId = jobId,
                        mode = job.mode,
                        scheduledAtMs = scheduledAtMs,
                        startedAtMs = nowMs,
                        finishedAtMs = replayDoneMs,
                        outcome = "process_killed_replay",
                        conversationId = null,
                        errorMessage = "duplicate fire suppressed (prior run ${priorRow.id})",
                    ))
                    runCatching {
                        diagnosticsStore.record(
                            ScheduleRunTrace(
                                runId = runRowId,
                                jobId = jobId,
                                jobName = job.name,
                                mode = job.mode,
                                triggerSource = "$triggerSource:replay_suppressed",
                                scheduledAtMs = scheduledAtMs,
                                alarmReceivedAtMs = alarmReceivedAtMs,
                                workerStartedAtMs = nowMs,
                                foregroundResult = foregroundResult,
                                foregroundAtMs = foregroundAtMs,
                                finishedAtMs = replayDoneMs,
                                executionDurationMs = (android.os.SystemClock.elapsedRealtime() - workerStartElapsedMs).coerceAtLeast(0L),
                                outcome = "process_killed_replay",
                                deliveryResult = "suppressed_duplicate",
                            )
                        )
                    }
                    scheduler.advanceAfterSuppressedReplay(
                        jobId, priorRow.startedAtMs, duplicateSlotMs = scheduledAtMs,
                        skipBackupSlotMs = if (isBackup) scheduledAtMs else null,
                    )
                    return Result.success()
                }
            }

            // the optimistic row is NEVER stamped 'success' — an unfinished run must
            // not count towards runsSoFar/max_runs. Terminal state is written on
            // completion (or by the crash handler below / the boot stranded-row sweep).
            runRepo.insert(ScheduledJobRunEntity(
                id = runRowId,
                jobId = jobId,
                mode = job.mode,
                scheduledAtMs = scheduledAtMs,
                startedAtMs = nowMs,
                finishedAtMs = null,
                outcome = "running",                         // in-flight, not success
                conversationId = null,
                errorMessage = null,
            ))
            runRowInserted = true

            // Incremental checkpoint #1 (in-flight): persisted BEFORE execution so if the OS
            // kills the process mid-run, boot recovery patches this trace with terminal outcome
            // while preserving alarm receipt, worker start, and FGS promotion evidence.
            runCatching {
                diagnosticsStore.record(
                    ScheduleRunTrace(
                        runId = runRowId,
                        jobId = jobId,
                        jobName = job.name,
                        mode = job.mode,
                        triggerSource = triggerSource,
                        scheduledAtMs = scheduledAtMs,
                        alarmReceivedAtMs = alarmReceivedAtMs,
                        workerStartedAtMs = nowMs,
                        foregroundResult = foregroundResult,
                        foregroundAtMs = foregroundAtMs,
                        outcome = "running",
                    )
                )
            }

            // Phase 24 — open the cross-pillar ledger row alongside the domain detail row.
            // domain_id is keyed per-fire (jobId:slot) so a replay or a later fire of the
            // same job is a distinct ledger row. Best-effort: ledger failures never break the
            // cron run.
            ledgerId = agentRunRepo.open(
                kind = AgentRunKind.Cron,
                domainId = "$jobId:$scheduledAtMs",
                metadata = buildJsonObject {
                    put("job_name", job.name)
                    put("mode", job.mode)
                    put("manual", isManual)
                },
            )

            // Optional lock-screen wake (opt-in setting, default off): a full-screen
            // intent alert over the keyguard when a scheduled job fires — the alarm-app
            // pattern. Manual fires never wake the screen.
            val wakeOnLockScreen = try {
                settingsStore.awaitLoadedSettings().scheduledJobWakeOnLockScreen
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "wake-on-lockscreen settings read failed for $jobId", t)
                false
            }
            if (!isManual && wakeOnLockScreen) {
                runCatching { postWakeNotification(job.name) }
                    .onFailure { Log.w(TAG, "wake notification failed for $jobId", it) }
            }

            var directStepSummaries: List<String> = emptyList()
            // Stopping one run must not stop the schedule: it ends here as a normal terminal
            // outcome, so completeNaturalRun below still arms the next slot.
            val (outcome, errorMessage, convIdMaybe) = runStoppableByUser(
                onStopped = { Triple(OUTCOME_CANCELLED, "cancelled_by_user", null) },
            ) {
                when (job.mode) {
                    "llm"    -> runLlm(job, ledgerId)
                    "direct" -> {
                        val (o, e, summaries) = runDirectWithSummaries(job, ledgerId)
                        directStepSummaries = summaries
                        Triple(o, e, null)
                    }
                    else     -> Triple("failed", "unknown_mode:${job.mode}", null)
                }
            }
            executedOutcome = outcome
            executedErrorMessage = errorMessage
            val finishedAtMs = System.currentTimeMillis()
            val executionDurationMs = (android.os.SystemClock.elapsedRealtime() - workerStartElapsedMs).coerceAtLeast(0L)
            val expectedConversationId = convIdMaybe?.toString()
            val expectedErrorMessage = errorMessage?.take(500)

            // Phase 1 of 2-phase write-ahead Webhook outbox: stage the pending outbox entry
            // BEFORE committing the terminal Room run row, capturing exact expected commit fields
            // plus process/boot ownership + monotonic uptime so reconciliation:
            // - NEVER promotes a STAGED payload if Room committed a different crash `failed` row (P1-3).
            // - Reclaims orphaned STAGED rows on periodic passes without device reboot when the
            //   owner process dies, without misclassifying live running jobs (P1-4).
            // - Promotes STAGED -> COMMITTED right after normal Room commit, decoupling delivery
            //   from trimmable run history rows.
            var pendingWebhook: me.rerere.rikkahub.data.preferences.PendingWebhookDelivery? = null
            var outboxStageErrorCode: String? = null
            withContext(NonCancellable) {
                try {
                    val cfg = deliveryPrefs.current()
                    val isMemoryCurationJob = jobId == me.rerere.rikkahub.data.bot.SYSTEM_MEMORY_CURATION_JOB_ID
                    val isSuccess = outcome == "success"
                    val isSkipped = isIntentionalNonRun(outcome)
                    // Never send private memory curation summaries to external webhooks, and never
                    // emit failure webhooks for an intentional skip (e.g. user disabled memory).
                    val wantsWebhook = !isMemoryCurationJob &&
                        !isSkipped &&
                        cfg.isWebhookUsable &&
                        ((isSuccess && cfg.webhookNotifyOnSuccess) || (!isSuccess && cfg.webhookNotifyOnFailure))
                    if (wantsWebhook) {
                        val resultText = extractDeliverySummary(jobId, outcome, errorMessage, convIdMaybe, directStepSummaries)
                        val entry = me.rerere.rikkahub.data.preferences.PendingWebhookDelivery(
                            deliveryId = "$jobId-$scheduledAtMs",
                            runId = runRowId,
                            jobId = jobId,
                            jobName = job.name,
                            mode = job.mode,
                            outcome = outcome,
                            summary = resultText,
                            timestampMs = finishedAtMs,
                            destinationBinding = cfg.destinationBinding(),
                            createdAtMs = finishedAtMs,
                            commitVerificationEnabled = true,
                            expectedConversationId = expectedConversationId,
                            expectedErrorMessage = expectedErrorMessage,
                            ownerProcessId = ProcessRuntimeIdentity.processInstanceId,
                            ownerBootId = ProcessRuntimeIdentity.currentBootId(applicationContext),
                            stagedElapsedMs = ProcessRuntimeIdentity.monotonicNowMs(),
                        )
                        when (deliveryPrefs.stagePendingWebhook(entry)) {
                            me.rerere.rikkahub.data.preferences.OutboxStageResult.STAGED -> {
                                pendingWebhook = entry
                                stagedWebhookDeliveryId = entry.deliveryId
                            }
                            me.rerere.rikkahub.data.preferences.OutboxStageResult.ALREADY_PRESENT -> Unit
                            me.rerere.rikkahub.data.preferences.OutboxStageResult.CAPACITY_EXCEEDED -> {
                                Log.w(TAG, "webhook outbox full for $jobId; rejecting enqueue")
                                outboxStageErrorCode = "webhook:outbox_full"
                            }
                        }
                    }
                } catch (err: Throwable) {
                    Log.w(TAG, "webhook outbox persist error for $jobId: ${err::class.simpleName}")
                    outboxStageErrorCode = "webhook:outbox_error"
                }
            }

            // Keep the Room commit, its in-memory acknowledgement, and outbox promotion
            // together so coroutine cancellation cannot interrupt the acknowledgement.
            val committedRun = withContext(NonCancellable) {
                val updatedRows = runRepo.updateCountingSuccess(ScheduledJobRunEntity(
                    id = runRowId,
                    jobId = jobId,
                    mode = job.mode,
                    scheduledAtMs = scheduledAtMs,
                    startedAtMs = nowMs,
                    finishedAtMs = finishedAtMs,
                    outcome = outcome,
                    conversationId = expectedConversationId,
                    errorMessage = expectedErrorMessage,
                ), isManual = isManual)
                if (updatedRows != 1) {
                    // The row may have been removed by task deletion while this worker ran.
                    pendingWebhook?.let { entry ->
                        runCatching {
                            deliveryPrefs.markOutboxTerminal(
                                deliveryId = entry.deliveryId,
                                summary = "webhook:uncommitted_discarded",
                                nowMs = finishedAtMs,
                                onlyIfStateIn = setOf(WebhookDeliveryState.STAGED),
                                expectedRunId = entry.runId,
                            )
                        }.onFailure {
                            CronReconcileWorker.enqueueWebhookOutboxRecovery(applicationContext)
                        }
                    }
                    ledgerId?.let { id ->
                        runCatching { agentRunRepo.markTerminal(id, AgentRunStatus.cancelled, "run_row_removed") }
                            .onFailure { Log.w(TAG, "Unable to close deleted run ledger for $jobId", it) }
                    }
                    return@withContext false
                }
                runRowTerminal = true
                pendingWebhook?.let { entry ->
                    val committed = runCatching {
                        deliveryPrefs.markOutboxCommitted(entry.deliveryId, finishedAtMs, expectedRunId = entry.runId)
                    }.onFailure {
                        Log.w(TAG, "webhook outbox markCommitted failed for $jobId: ${it::class.simpleName}")
                    }.getOrDefault(false)
                    if (!committed) {
                        CronReconcileWorker.enqueueWebhookOutboxRecovery(applicationContext)
                    }
                }
                true
            }
            if (!committedRun) return Result.success()

            ledgerId?.let { id ->
                val ledgerStatus = when (outcome) {
                    "success" -> AgentRunStatus.succeeded
                    "skipped", OUTCOME_CANCELLED -> AgentRunStatus.cancelled
                    else -> AgentRunStatus.failed
                }
                agentRunRepo.markTerminal(
                    id = id,
                    status = ledgerStatus,
                    lastError = if (outcome == "success") null else "$outcome: ${errorMessage.orEmpty()}",
                )
            }

            // Persist failure notification, completion diagnostics, and durable Webhook enqueue
            // BEFORE calling completeNaturalRun(). In WorkManager fallback mode (no exact-alarm
            // grant), completeNaturalRun() re-enqueues the next slot with ExistingWorkPolicy.REPLACE
            // under this worker's own unique work name, which immediately cancels this worker's
            // coroutine. Furthermore, completion diagnostics are written BEFORE ScheduleWebhookWorker
            // is enqueued so a fast delivery can never race ahead and get overwritten to `queued`.
            val deliveryParts = mutableListOf<String>()
            if (outcome != "success" && !isIntentionalNonRun(outcome)) {
                postFailureNotification(job.name, "$outcome: ${errorMessage.orEmpty()}", job.id)
                deliveryParts += "local_failure_notif"
            }
            if (pendingWebhook != null) {
                deliveryParts += "webhook:queued"
            } else if (outboxStageErrorCode != null) {
                deliveryParts += outboxStageErrorCode
            }

            withContext(NonCancellable) {
                // Checkpoint #2 (execution complete + delivery queued) persisted BEFORE enqueuing
                // ScheduleWebhookWorker and BEFORE schedule advancement.
                val finishedTrace = ScheduleRunTrace(
                    runId = runRowId,
                    jobId = jobId,
                    jobName = job.name,
                    mode = job.mode,
                    triggerSource = triggerSource,
                    scheduledAtMs = scheduledAtMs,
                    alarmReceivedAtMs = alarmReceivedAtMs,
                    workerStartedAtMs = nowMs,
                    foregroundResult = foregroundResult,
                    foregroundAtMs = foregroundAtMs,
                    finishedAtMs = finishedAtMs,
                    executionDurationMs = executionDurationMs,
                    outcome = outcome,
                    deliveryResult = deliveryParts.takeIf { it.isNotEmpty() }?.joinToString(", "),
                )
                runCatching { diagnosticsStore.record(finishedTrace) }
                    .onFailure { Log.w(TAG, "diagnosticsStore.record (finished) failed for $jobId", it) }

                pendingWebhook?.let { entry ->
                    try {
                        ScheduleWebhookWorker.enqueueAwait(
                            context = applicationContext,
                            runId = entry.runId,
                            payload = ScheduleWebhookPayload(
                                deliveryId = entry.deliveryId,
                                jobId = entry.jobId,
                                jobName = entry.jobName,
                                mode = entry.mode,
                                outcome = entry.outcome,
                                summary = entry.summary,
                                timestampMs = entry.timestampMs,
                            ),
                            destinationBinding = entry.destinationBinding,
                        )
                    } catch (err: Throwable) {
                        // Keep the committed outbox record intact, mark interim retry status
                        // (deliveryFinishedAtMs remains null), and trigger an independent backed-off
                        // recovery worker so even the last enabled job recovers without waiting for
                        // a new app launch.
                        Log.w(TAG, "webhook outbox enqueue deferred for $jobId: ${err::class.simpleName}")
                        runCatching {
                            diagnosticsStore.updateDelivery(
                                runId = runRowId,
                                webhookSummary = "webhook:enqueue_retry_pending",
                                attemptAtMs = System.currentTimeMillis(),
                                attemptDurationMs = 0L,
                                isFinal = false,
                            )
                        }
                        CronReconcileWorker.enqueueWebhookOutboxRecovery(applicationContext)
                    }
                }

                // LAST STEP: advance schedule chain & trim old history. Even if fallback mode
                // cancels this worker right here via ExistingWorkPolicy.REPLACE, every terminal
                // artifact (outbox, Room row, ledger, failure notif, trace, Webhook work) is durable.
                if (!isManual) {
                    scheduler.completeNaturalRun(
                        jobId, nowMs,
                        skipBackupSlotMs = if (isBackup) scheduledAtMs else null,
                    )
                }
                runRepo.trim(jobId, keep = 100)
            }

            return Result.success()
        } catch (c: CancellationException) {
            // A cancelled suspend call is not proof that Room did not commit. Leave STAGED
            // intact so reconciliation can inspect the actual row; COMMITTED can be enqueued.
            recoverOutboxAfterCancellation = stagedWebhookDeliveryId != null
            withContext(NonCancellable) {
                val cancelledAtMs = System.currentTimeMillis()
                val ledgerStatus = when (executedOutcome) {
                    "success" -> AgentRunStatus.succeeded
                    "skipped", OUTCOME_CANCELLED -> AgentRunStatus.cancelled
                    null -> AgentRunStatus.cancelled
                    else -> AgentRunStatus.failed
                }
                val ledgerError = when (executedOutcome) {
                    null -> "worker_cancelled"
                    "success", "skipped" -> null
                    else -> "$executedOutcome: ${executedErrorMessage.orEmpty()}"
                }
                markCronLedgerTerminal(agentRunRepo, ledgerId, ledgerStatus, ledgerError)
                if (!runRowTerminal) {
                    if (runRowInserted) {
                        runCatching {
                            runRepo.update(
                                ScheduledJobRunEntity(
                                    id = runRowId,
                                    jobId = jobId,
                                    mode = jobMode ?: "?",
                                    scheduledAtMs = slotMs,
                                    startedAtMs = nowMs,
                                    finishedAtMs = cancelledAtMs,
                                    outcome = OUTCOME_CANCELLED,
                                    conversationId = null,
                                    errorMessage = "worker_cancelled",
                                )
                            )
                        }.onFailure { Log.w(TAG, "doWork: failed to record cancelled row for $jobId", it) }
                    }
                    runCatching {
                        diagnosticsStore.record(
                            ScheduleRunTrace(
                                runId = runRowId,
                                jobId = jobId,
                                jobName = jobName ?: jobId,
                                mode = jobMode ?: "?",
                                triggerSource = triggerSource,
                                scheduledAtMs = slotMs,
                                alarmReceivedAtMs = alarmReceivedAtMs,
                                workerStartedAtMs = nowMs,
                                foregroundResult = foregroundResult,
                                foregroundAtMs = foregroundAtMs,
                                finishedAtMs = cancelledAtMs,
                                executionDurationMs = (android.os.SystemClock.elapsedRealtime() - workerStartElapsedMs).coerceAtLeast(0L),
                                outcome = OUTCOME_CANCELLED,
                                deliveryResult = "worker_cancelled",
                            )
                        )
                    }
                }
            }
            throw c
        } catch (t: Throwable) {
            // an unexpected non-cancellation failure must not silently break the
            // schedule chain. Record the REAL failure (never 'success'), close the ledger
            // if it was opened, then re-schedule the next fire via the scheduler. If even
            // the recovery scheduling fails, let WorkManager retry this worker — the chain
            // is then re-armed by the replay path instead.
            Log.e(TAG, "doWork: unexpected failure for $jobId", t)
            // Only mark the run row failed if it hasn't already reached its terminal
            // outcome — a crash AFTER the terminal update (e.g. inside completeNaturalRun
            // or trim) must never overwrite a success row with 'failed'.
            if (!runRowTerminal) {
                val crashedAtMs = System.currentTimeMillis()
                // Cancel any STAGED pre-commit webhook entry immediately so a failed Room
                // commit followed by this crash handler's `failed` row can never promote or send
                // a contradictory STAGED success payload (P1-3).
                stagedWebhookDeliveryId?.let { delId ->
                    withContext(NonCancellable) {
                        runCatching {
                            deliveryPrefs.markOutboxTerminal(
                                deliveryId = delId,
                                summary = "webhook:aborted_before_commit",
                                nowMs = crashedAtMs,
                                onlyIfStateIn = setOf(WebhookDeliveryState.STAGED),
                                expectedRunId = runRowId,
                            )
                        }
                    }
                }
                runCatching {
                    val failedRow = ScheduledJobRunEntity(
                        id = runRowId,
                        jobId = jobId,
                        mode = jobMode ?: "?",
                        scheduledAtMs = slotMs,
                        startedAtMs = nowMs,
                        finishedAtMs = crashedAtMs,
                        outcome = "failed",
                        conversationId = null,
                        errorMessage = ("worker crashed: ${t::class.simpleName}: ${t.message.orEmpty()}")
                            .take(500),
                    )
                    if (runRowInserted) runRepo.update(failedRow) else runRepo.insert(failedRow)
                }.onFailure { Log.w(TAG, "doWork: failed to record crash row for $jobId", it) }
                runCatching {
                    diagnosticsStore.record(
                        ScheduleRunTrace(
                            runId = runRowId,
                            jobId = jobId,
                            jobName = jobName ?: jobId,
                            mode = jobMode ?: "?",
                            triggerSource = triggerSource,
                            scheduledAtMs = slotMs,
                            alarmReceivedAtMs = alarmReceivedAtMs,
                            workerStartedAtMs = nowMs,
                            foregroundResult = foregroundResult,
                            foregroundAtMs = foregroundAtMs,
                            finishedAtMs = crashedAtMs,
                            executionDurationMs = (android.os.SystemClock.elapsedRealtime() - workerStartElapsedMs).coerceAtLeast(0L),
                            outcome = "failed",
                            deliveryResult = "worker_crashed:${t::class.simpleName}",
                        )
                    )
                }.onFailure { Log.w(TAG, "doWork: failed to record crash diagnostic for $jobId", it) }
            }
            runCatching {
                ledgerId?.let { id ->
                    agentRunRepo.markTerminal(id, AgentRunStatus.failed, t.message)
                }
            }
            // Surface the crash — a silent failure leaves the user unaware that the fire
            // was lost. Falls back to the inputData name (armed via alarm extras) when the
            // Room read itself failed in a cold-started process.
            runCatching {
                postFailureNotification(
                    jobName ?: jobId,
                    "worker crashed: ${t::class.simpleName}: ${t.message.orEmpty()}",
                    jobId,
                )
            }
            // A manual fire is bonus — its crash must not bump lastRunAtMs/runsSoFar or
            // touch the regular schedule (spec Decision 13). Only natural fires reschedule.
            if (!isManual) {
                return try {
                    scheduler.completeNaturalRun(
                        jobId, System.currentTimeMillis(),
                        skipBackupSlotMs = if (isBackup) slotMs else null,
                    )
                    Result.success()
                } catch (resched: CancellationException) {
                    throw resched
                } catch (resched: Throwable) {
                    Log.e(TAG, "doWork: unable to reschedule after failure for $jobId", resched)
                    Result.retry()
                }
            }
            return Result.success()
        } finally {
            CronJobRunningTracker.unregisterRun(runRowId)
            CronJobRunningTracker.stop(jobId)
            if (recoverOutboxAfterCancellation) {
                CronReconcileWorker.enqueueWebhookOutboxRecovery(applicationContext)
            }
        }
    }

    /**
     * Checks whether a job has expired before executing.
     *
     * runsSoFar is committed together with the successful run row, so it is already up to date
     * when the process was killed before the schedule advanced.
     */
    private fun boundsExpired(job: ScheduledJobEntity, nowMs: Long): Boolean =
        (job.endAtUnixMs != null && nowMs > job.endAtUnixMs) || CronJobScheduler.isMaxRunsReached(job)

    private suspend fun runLlm(
        job: ScheduledJobEntity,
        ledgerId: String? = null,
    ): Triple<String, String?, Uuid?> {
        val prompt = job.prompt ?: return Triple("failed", "missing_prompt_for_llm_mode", null)
        val loadedSettings = try {
            settingsStore.awaitLoadedSettings()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "runLlm: settings unavailable for ${job.id}", t)
            null
        }?.takeIf { !it.init }
        val isMemoryCuration = job.id == me.rerere.rikkahub.data.bot.SYSTEM_MEMORY_CURATION_JOB_ID
        if (loadedSettings == null) {
            // Fail closed BEFORE creating any Conversation/TaskSession: scheduling must never
            // run against dummy/default or corrupted settings.
            return if (isMemoryCuration) {
                Triple("skipped", "无法确认记忆授权状态，已跳过后台定期记忆整理", null)
            } else {
                Triple("failed", "settings_unavailable", null)
            }
        }
        val assistantUuid = resolveScheduledJobAssistantId(job, loadedSettings)
            ?: return Triple("failed", "bad_assistant_id:${job.assistantId}", null)
        val jobAssistant = resolveScheduledJobAssistant(job, loadedSettings)
        if (isMemoryCuration && (jobAssistant == null || !jobAssistant.enableMemory)) {
            // Fail closed BEFORE creating any Conversation or TaskSession when memory is disabled
            // or assistant authorization cannot be confirmed.
            val reason = if (jobAssistant != null && !jobAssistant.enableMemory) {
                "记忆功能已关闭，已跳过后台定期记忆整理"
            } else {
                "无法确认记忆授权状态，已跳过后台定期记忆整理"
            }
            return Triple("skipped", reason, null)
        }

        val conv = Conversation.ofId(
            id = Uuid.random(),
            assistantId = assistantUuid,
            newConversation = true,
        ).copy(title = "[Scheduled] ${job.name}")
        conversationRepo.insertConversation(conv)

        // In Bot mode the global capability packs are the single authorization layer for all
        // scheduled LLM runs (legacy per-assistant localTools are retired UI and must not
        // silently strip user-enabled high-risk packs from migrated jobs).
        val conservativePacks = when {
            jobAssistant == null || isMemoryCuration -> emptySet()
            loadedSettings.botModeMigrated -> loadedSettings.enabledCapabilityPacks
            else -> CapabilityPackCatalog.migrateLegacyLocalTools(jobAssistant.localTools) intersect loadedSettings.enabledCapabilityPacks
        }
        val telegramChatId = resolveCronTelegramChatId()
        val now = System.currentTimeMillis()
        val runningSession = buildCronTaskSession(
            conversationId = conv.id,
            jobName = job.name,
            ledgerId = ledgerId,
            resolvedModelId = CapabilityPackCatalog.resolveModelId(loadedSettings, ModelTier.BALANCED),
            grantedPacks = conservativePacks,
            nowMs = now,
        )
        runCatching { taskSessionRepo.upsert(runningSession) }
            .onFailure { Log.w(TAG, "runLlm: failed to insert running TaskSession for ${job.id}", it) }

        chatService.initializeConversation(conv.id, updateGlobalAssistant = false)
        if (isMemoryCuration) {
            me.rerere.rikkahub.data.bot.MemoryCurationSessionRegistry.register(conv.id)
            HeadlessConversations.mark(conv.id)
        } else {
            // Browser routing must not implicitly grant all nested calls in AUTO_REVIEW.
            HeadlessConversations.markBrowserHeadless(conv.id)
        }
        var activeTurnJob: Job? = null
        taskSessionEngine.registerExternalSession(
            runningSession,
            globalEnabledPacks = loadedSettings.enabledCapabilityPacks,
        )
        TaskExecutionRegistry.registerTaskLimits(conv.id, runningSession.maxTrips) { _, _, _ -> }
        ActiveCronRunRegistry.register(
            taskId = conv.id,
            job = kotlinx.coroutines.currentCoroutineContext()[Job],
            onCancel = {
                escalationCoordinator.cancelAllForTask(conv.id, "cron_cancelled")
                activeTurnJob?.cancel(CancellationException("Cron task cancelled by user"))
            },
        )
        // Pin the session for the entire run (approval wait + resumed generation) so the
        // 5s idle reaper cannot evict it mid-turn.
        chatService.addConversationReference(conv.id)
        try {
            val turn = chatService.startMessageTurn(
                conversationId = conv.id,
                content = listOf(UIMessagePart.Text(prompt)),
                origin = ChatService.TurnOrigin.CRON,
                telegramChatId = telegramChatId,
            )
            activeTurnJob = turn.job
            val approvalTimeoutErrMsg =
                "approval_timeout: pending approval was not resolved within ${CRON_APPROVAL_TOTAL_TIMEOUT_MS / 1000}s"
            // Monitor the ENTIRE LLM turn: clarification/capability tools suspend inside the
            // GenerationLoop execute block, keeping the generation job active and the result
            // handle incomplete forever unless the paused-time budget is enforced here.
            val turnOutcome = awaitCronTurnResultWithPausedTimeout(
                turn = turn,
                isPausedFlow = escalationCoordinator.isPausedFlow(conv.id),
                approvalTimeoutMs = CRON_APPROVAL_TOTAL_TIMEOUT_MS,
            )
            if (turnOutcome is CronTurnWaitOutcome.ApprovalTimedOut) {
                return finishCronApprovalTimeout(
                    job = job,
                    convId = conv.id,
                    turnJob = turn.job,
                    errMsg = approvalTimeoutErrMsg,
                    telegramChatId = telegramChatId,
                )
            }
            val result = awaitLlmTurn(turn)
            // AUTO_REVIEW / MANUAL can pause on approval (the generation job exits while the
            // resumed generation job takes over). Wait until generation and all pending
            // approvals settle, carrying over the paused budget already consumed during the
            // turn so the 30-minute cap is never double-counted or reset by the phase boundary.
            val remainingApprovalMs = (
                CRON_APPROVAL_TOTAL_TIMEOUT_MS -
                    (turnOutcome as CronTurnWaitOutcome.Completed).pausedUsedMs
                ).coerceAtLeast(0L)
            val idle = remainingApprovalMs > 0L &&
                me.rerere.rikkahub.data.bot.awaitGenerationAndApprovalsIdleWithApprovalTimeout(
                    generationJobFlow = chatService.getGenerationJobStateFlow(conv.id),
                    isPausedFlow = escalationCoordinator.isPausedFlow(conv.id),
                    approvalTimeoutMs = remainingApprovalMs,
                )
            if (!idle) {
                return finishCronApprovalTimeout(
                    job = job,
                    convId = conv.id,
                    turnJob = turn.job,
                    errMsg = approvalTimeoutErrMsg,
                    telegramChatId = telegramChatId,
                )
            }
            TaskExecutionRegistry.consumeExecutionError(conv.id)?.let { error(it) }
            // P1-09: Consume structured `task_report` from TaskSessionEngine (avoiding memory leaks
            // AND honoring explicit `task_report(status="failed")` even when LLM generation itself succeeded).
            val submittedReport = taskSessionEngine.consumeTaskReport(conv.id)
            val latestSession = runCatching { taskSessionRepo.getById(conv.id) }.getOrNull() ?: runningSession
            val reportedFailed = submittedReport?.status == TaskSessionStatus.FAILED ||
                latestSession.status == TaskSessionStatus.FAILED
            val curationStats = if (isMemoryCuration) {
                me.rerere.rikkahub.data.bot.MemoryCurationSessionRegistry.consumeStats(conv.id)
            } else null
            val fallbackFailureMsg = if (reportedFailed) {
                submittedReport?.summary?.takeIf { it.isNotBlank() }
                    ?: latestSession.summary?.takeIf { it.isNotBlank() }
                    ?: "任务主动报告失败"
            } else {
                result.errorMessage ?: "llm send failed"
            }
            val curationEval = if (isMemoryCuration) {
                me.rerere.rikkahub.data.bot.evaluateMemoryCurationOutcome(
                    stats = curationStats,
                    llmSucceeded = result.success,
                    reportedFailed = reportedFailed,
                    fallbackError = fallbackFailureMsg,
                )
            } else null
            val overallSucceeded = if (curationEval != null) {
                curationEval.first
            } else {
                result.success && !reportedFailed
            }
            return if (overallSucceeded) {
                val replyText = extractLlmAssistantReply(conv.id)
                val curationPrefix = curationEval?.second?.let { "$it " }.orEmpty()
                val conciseSummary = submittedReport?.summary?.takeIf { it.isNotBlank() }
                    ?: latestSession.summary?.takeIf { it.isNotBlank() }
                    ?: (curationPrefix + replyText.ifBlank { "定时任务已完成" }).take(1000)
                runCatching {
                    taskSessionRepo.markFinished(conv.id, TaskSessionStatus.SUCCEEDED, conciseSummary.take(1000))
                }.onFailure { Log.w(TAG, "runLlm: failed to finalize succeeded TaskSession for ${job.id}", it) }
                if (!isMemoryCuration) {
                    maybePostCronBriefingToMainBot(
                        jobName = job.name,
                        outcome = "success",
                        summary = conciseSummary,
                        sourceTaskId = conv.id,
                        telegramChatId = telegramChatId,
                    )
                }
                Triple("success", null, conv.id)
            } else {
                val errMsg = curationEval?.second ?: fallbackFailureMsg
                runCatching {
                    taskSessionRepo.markFinished(conv.id, TaskSessionStatus.FAILED, errMsg.take(1000))
                }.onFailure { Log.w(TAG, "runLlm: failed to finalize failed TaskSession for ${job.id}", it) }
                maybePostCronBriefingToMainBot(
                    jobName = job.name,
                    outcome = "failed",
                    summary = errMsg,
                    sourceTaskId = conv.id,
                    telegramChatId = telegramChatId,
                )
                Triple("failed", errMsg, conv.id)
            }
        } catch (c: CancellationException) {
            withContext(NonCancellable) {
                escalationCoordinator.cancelAllForTask(conv.id, "cron_cancelled")
                runCatching { chatService.stopGeneration(conv.id) }
                runCatching {
                    taskSessionRepo.markFinished(conv.id, TaskSessionStatus.CANCELLED, "定时任务已取消")
                }.onFailure { Log.w(TAG, "runLlm: failed to finalize cancelled TaskSession for ${job.id}", it) }
            }
            throw c
        } catch (t: Throwable) {
            val errMsg = "${t::class.simpleName}: ${t.message.orEmpty()}"
            runCatching {
                taskSessionRepo.markFinished(conv.id, TaskSessionStatus.FAILED, errMsg.take(1000))
            }.onFailure { Log.w(TAG, "runLlm: failed to finalize exception TaskSession for ${job.id}", it) }
            maybePostCronBriefingToMainBot(
                jobName = job.name,
                outcome = "failed",
                summary = errMsg,
                sourceTaskId = conv.id,
                telegramChatId = telegramChatId,
            )
            return Triple("failed", errMsg, conv.id)
        } finally {
            try {
                if (isMemoryCuration) {
                    me.rerere.rikkahub.data.bot.MemoryCurationSessionRegistry.unregister(conv.id)
                    me.rerere.rikkahub.data.bot.MemoryCurationSessionRegistry.consumeStats(conv.id)
                }
                ActiveCronRunRegistry.unregister(conv.id)
                taskSessionEngine.finishExternalSession(conv.id)
                taskSessionEngine.consumeTaskReport(conv.id)
                HeadlessConversations.unmark(conv.id)
            } finally {
                chatService.removeConversationReference(conv.id)
            }
        }
    }

    /**
     * Single fail-closed timeout finalizer for both phases of the Cron LLM turn. Cancels the
     * suspended escalation/generation/turn job, marks the TaskSession FAILED in
     * [NonCancellable], posts the briefing, and returns the failed Cron outcome. Callers return
     * this value immediately so no later catch/finally can write a second terminal status.
     */
    private suspend fun finishCronApprovalTimeout(
        job: ScheduledJobEntity,
        convId: Uuid,
        turnJob: Job?,
        errMsg: String,
        telegramChatId: Long?,
    ): Triple<String, String?, Uuid?> {
        finalizeCronApprovalTimeout(
            conversationId = convId,
            turnJob = turnJob,
            errorMessage = errMsg,
            cancelAllForTask = { id, reason -> escalationCoordinator.cancelAllForTask(id, reason) },
            stopGeneration = { id -> chatService.stopGeneration(id) },
            markTaskFailed = { id, message ->
                taskSessionRepo.markFinished(id, TaskSessionStatus.FAILED, message)
            },
            notifyTaskStateChanged = { id -> taskSessionEngine.notifyTaskStateChanged(id) },
        )
        maybePostCronBriefingToMainBot(
            jobName = job.name,
            outcome = "failed",
            summary = errMsg,
            sourceTaskId = convId,
            telegramChatId = telegramChatId,
        )
        return Triple("failed", errMsg, convId)
    }

    private suspend fun extractLlmAssistantReply(convId: Uuid): String = runCatching {
        val liveText = chatService.getConversationFlow(convId).value.messageNodes
            .mapNotNull { it.messages.getOrNull(it.selectIndex) }
            .lastOrNull { it.role == MessageRole.ASSISTANT }
            ?.toText()
            ?.trim()
            .orEmpty()
        if (liveText.isNotBlank()) return@runCatching liveText
        val persisted = conversationRepo.getConversationById(convId) ?: return@runCatching ""
        persisted.messageNodes
            .mapNotNull { it.messages.getOrNull(it.selectIndex) }
            .lastOrNull { it.role == MessageRole.ASSISTANT }
            ?.toText()
            ?.trim()
            .orEmpty()
    }.getOrDefault("")

    private suspend fun resolveCronTelegramChatId(): Long? {
        val cfg = runCatching { telegramPreferences.current() }.getOrNull() ?: return null
        if (!cfg.isUsable || cfg.whitelist.isEmpty()) return null
        return cfg.defaultChatId?.takeIf { it in cfg.whitelist } ?: cfg.whitelist.singleOrNull()
    }

    private suspend fun maybePostCronBriefingToMainBot(
        jobName: String,
        outcome: String,
        summary: String,
        sourceTaskId: Uuid? = null,
        telegramChatId: Long? = null,
    ) {
        val settings = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.awaitLoadedSettings() }
            .getOrNull()
            ?.takeIf { !it.init }
            ?: return
        val proactiveOnly = settings.cronProactiveBriefingOnly
        if (!shouldPostCronBriefingToMainBot(proactiveOnly, outcome, summary)) return

        runCatching {
            if (!conversationRepo.existsConversationById(MAIN_BOT_CONVERSATION_ID)) {
                conversationRepo.insertConversation(
                    Conversation.ofId(
                        id = MAIN_BOT_CONVERSATION_ID,
                        assistantId = me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID,
                        newConversation = false,
                    ).copy(
                        title = settings.botName.trim().ifBlank { "Rikka Bot" },
                        isPinned = true,
                    ),
                    updateSearchIndex = false,
                )
            }
            val briefingText = formatCronMainBotBriefing(jobName, outcome, summary)
            // Route via the same queue/turn pipeline as task events (never mutate messageNodes
            // directly after a blind timeout). Preserves origin/routing metadata and emits the
            // standard completion event so Telegram forwards only to explicitly allowed chats.
            chatService.enqueueTaskEvent(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                text = briefingText,
                origin = ChatService.TurnOrigin.CRON,
                telegramChatId = telegramChatId ?: resolveCronTelegramChatId(),
                sourceTaskId = sourceTaskId,
            )
        }.onFailure { err ->
            Log.w(TAG, "maybePostCronBriefingToMainBot failed for $jobName", err)
        }
    }

    private suspend fun runDirectWithSummaries(
        job: ScheduledJobEntity,
        ledgerId: String? = null,
    ): Triple<String, String?, List<String>> {
        val actionsJson = job.actionsJson ?: return Triple("failed", "missing_actions_for_direct_mode", emptyList())
        val parsed = DirectModeActionRunner.parse(actionsJson).getOrElse {
            return Triple("failed", "actions_parse:${(it as? DirectModeActionRunner.ParseError)?.code ?: it.message}", emptyList())
        }
        val settings = try {
            settingsStore.awaitLoadedSettings().takeIf { !it.init }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "runDirect: settings unavailable for ${job.id}", t)
            null
        } ?: return Triple("failed", "settings_unavailable", emptyList())
        val assistantUuid = resolveScheduledJobAssistantId(job, settings)
            ?: return Triple("failed", "bad_assistant_id:${job.assistantId}", emptyList())
        val assistant = resolveScheduledJobAssistant(job, settings)
            ?: return Triple("failed", "assistant_not_found", emptyList())
        // P1-11: Track direct-mode scheduled job runs in `task_sessions` too so they appear in the feed.
        val directTaskId = Uuid.random()
        runCatching {
            conversationRepo.insertConversation(
                Conversation.ofId(
                    id = directTaskId,
                    assistantId = assistantUuid,
                    newConversation = true,
                ).copy(title = "[Scheduled] ${job.name}"),
                updateSearchIndex = false,
            )
        }.onFailure { err ->
            Log.w(TAG, "runDirect: failed to insert Conversation for ${job.id}", err)
        }
        val directTaskSession = buildCronTaskSession(
            conversationId = directTaskId,
            jobName = job.name,
            ledgerId = ledgerId,
            resolvedModelId = null,
            grantedPacks = settings.enabledCapabilityPacks,
            nowMs = System.currentTimeMillis(),
        )
        runCatching { taskSessionRepo.upsert(directTaskSession) }
        taskSessionEngine.registerExternalSession(directTaskSession, settings.enabledCapabilityPacks)
        return try {
            val tools = localTools.automationTools(
                context = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                    callerAssistantId = assistantUuid.toString(),
                    callerConversationId = directTaskId.toString(),
                    callerWorkspaceId = assistant.workspaceId?.toString(),
                    isHeadless = true,
                    isUnattended = true,
                ),
                intent = job.name,
            )
            ActiveCronRunRegistry.register(
                taskId = directTaskId,
                job = kotlinx.coroutines.currentCoroutineContext()[Job],
            )
            val seq = directRunner.run(parsed, tools)
            val finalStatus = if (seq.finalOutcome == "success") TaskSessionStatus.SUCCEEDED else TaskSessionStatus.FAILED
            val directSummary = (listOfNotNull(seq.errorMessage) + seq.stepSummaries)
                .joinToString("\n").ifBlank { "直接模式执行完成" }.take(1000)
            runCatching { taskSessionRepo.markFinished(directTaskId, finalStatus, directSummary) }
            taskSessionEngine.notifyTaskStateChanged(directTaskId)
            maybePostCronBriefingToMainBot(
                jobName = job.name,
                outcome = seq.finalOutcome,
                summary = directSummary,
                sourceTaskId = directTaskId,
                telegramChatId = resolveCronTelegramChatId(),
            )
            Triple(seq.finalOutcome, seq.errorMessage, seq.stepSummaries)
        } catch (c: CancellationException) {
            withContext(NonCancellable) {
                runCatching { taskSessionRepo.markFinished(directTaskId, TaskSessionStatus.CANCELLED, "定时任务已取消") }
                taskSessionEngine.notifyTaskStateChanged(directTaskId)
            }
            throw c
        } finally {
            ActiveCronRunRegistry.unregister(directTaskId)
            taskSessionEngine.finishExternalSession(directTaskId)
            taskSessionEngine.notifyTaskStateChanged(directTaskId)
        }
    }

    private suspend fun recordRun(
        runId: String,
        jobId: String,
        scheduledAtMs: Long,
        outcome: String,
        mode: String,
        convId: Uuid?,
        errorMessage: String?,
    ) {
        // Used for the concurrent_skip early return only. doWork() is already a suspend
        // function on the worker's dispatcher, so this insert runs inline. No runBlocking
        // bridge needed (which would have blocked the worker thread).
        runCatching {
            runRepo.insert(ScheduledJobRunEntity(
                id = runId,
                jobId = jobId,
                mode = mode,
                scheduledAtMs = scheduledAtMs,
                startedAtMs = scheduledAtMs,
                finishedAtMs = scheduledAtMs,
                outcome = outcome,
                conversationId = convId?.toString(),
                errorMessage = errorMessage?.take(500),
            ))
        }.onFailure { Log.w(TAG, "recordRun failed", it) }
    }

    private suspend fun extractDeliverySummary(
        jobId: String,
        outcome: String,
        errorMessage: String?,
        convId: Uuid?,
        directStepSummaries: List<String>,
    ): String {
        if (jobId == me.rerere.rikkahub.data.bot.SYSTEM_MEMORY_CURATION_JOB_ID) {
            // Defense-in-depth: never exfiltrate personal memory curation prose externally.
            return if (outcome == "success") "定期记忆整理已完成" else "定期记忆整理状态：$outcome"
        }
        if (outcome != "success") {
            // Send sanitized high-level reason to external webhooks (never leak raw internal
            // exception traces/paths/credentials from errorMessage).
            val sanitizedReason = when {
                outcome == "timed_out" -> "Execution timed out"
                errorMessage?.startsWith("action ") == true -> errorMessage.substringBefore(':').trim() + " failed"
                errorMessage?.startsWith("missing_") == true || errorMessage?.startsWith("bad_") == true ||
                    errorMessage?.startsWith("assistant_not_found") == true || errorMessage?.startsWith("unknown_mode") == true ->
                    errorMessage.substringBefore(':').trim()
                else -> "Execution failed ($outcome). Open RikkaHub Scheduled Jobs for details."
            }
            return sanitizedReason
        }
        if (convId != null) {
            val text = runCatching {
                val conv = conversationRepo.getConversationById(convId) ?: return@runCatching ""
                conv.messageNodes
                    .mapNotNull { it.messages.getOrNull(it.selectIndex) }
                    .lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }
                    ?.toText()
                    ?.trim()
                    .orEmpty()
            }.getOrDefault("")
            if (text.isNotBlank()) return text.take(3000)
        }
        if (directStepSummaries.isNotEmpty()) {
            return directStepSummaries.joinToString("\n").take(3000)
        }
        return "Completed ($outcome)"
    }

    private fun postFailureNotification(jobName: String, errorMessage: String, jobKey: String = jobName) {
        val ctx = applicationContext
        ensureScheduledJobsHighChannel(ctx)
        val builder = NotificationCompat.Builder(ctx, SCHEDULED_JOBS_HIGH_CHANNEL_ID)
            .setContentTitle(ctx.getString(R.string.scheduled_job_failure_notification_title))
            .setContentText("$jobName: $errorMessage")
            .setStyle(NotificationCompat.BigTextStyle().bigText("$jobName: $errorMessage"))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVibrate(SCHEDULED_JOB_VIBRATE_PATTERN)
            .setAutoCancel(true)
        try {
            val notificationId = failureNotificationIdFor(jobKey)
            applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)?.let { launch ->
                launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                builder.setContentIntent(
                    PendingIntent.getActivity(
                        ctx,
                        notificationId,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                )
            }
            NotificationManagerCompat.from(ctx).notify(notificationId, builder.build())
        } catch (_: SecurityException) { /* POST_NOTIFICATIONS not granted — fine */ }
    }

    /**
     * Opt-in lock-screen wake: a heads-up notification carrying a full-screen intent to
     * [CronJobWakeActivity], so a firing job can surface over the keyguard — the alarm-app
     * pattern (Etar/AOSP DeskClock). Only posted when the user enabled the "wake screen
     * on fire" setting (default off).
     */
    private fun postWakeNotification(jobName: String) {
        val ctx = applicationContext
        ensureScheduledJobsHighChannel(ctx)
        val wakeIntent = Intent(ctx, CronJobWakeActivity::class.java)
            .putExtra(CronJobWakeActivity.EXTRA_JOB_NAME, jobName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val wakePi = PendingIntent.getActivity(
            ctx,
            0,
            wakeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(ctx, SCHEDULED_JOBS_HIGH_CHANNEL_ID)
            .setContentTitle(ctx.getString(R.string.cron_job_wake_notification_title))
            .setContentText(jobName)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVibrate(SCHEDULED_JOB_VIBRATE_PATTERN)
            .setContentIntent(wakePi)
            .setFullScreenIntent(wakePi, true)
            .setAutoCancel(true)
        try {
            NotificationManagerCompat.from(ctx).notify(wakeNotificationIdFor(jobName), builder.build())
        } catch (_: SecurityException) { /* POST_NOTIFICATIONS not granted — fine */ }
    }

    private fun createExecutionForegroundInfo(jobId: String?, jobName: String?): ForegroundInfo {
        val ctx = applicationContext
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(EXECUTION_CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(
                EXECUTION_CHANNEL_ID,
                "Scheduled job execution",
                NotificationManager.IMPORTANCE_LOW,
            ))
        }
        val notification = NotificationCompat.Builder(ctx, EXECUTION_CHANNEL_ID)
            .setContentTitle(ctx.getString(R.string.scheduled_job_execution_notification_title))
            .setContentText(
                jobName ?: ctx.getString(R.string.scheduled_job_execution_notification_preparing)
            )
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .build()
        val notificationId = executionNotificationIdFor(jobId ?: id.toString())
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(
                notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    /**
     * Allocate a stable, collision-free FGS notification id for one active job. The old
     * `jobId.hashCode() and MASK` scheme could map two different UUIDs to the same id,
     * letting one execution notification clobber another. Sequence-based allocation is
     * the same pattern [ChatService] uses for per-conversation notifications: stable for
     * repeated [getForegroundInfo] calls on the same job, unique across different jobs.
     */
    private fun executionNotificationIdFor(jobId: String): Int =
        executionNotificationIds.computeIfAbsent(jobId) {
            nextExecutionNotificationId.incrementAndGet()
        }

    private fun failureNotificationIdFor(jobKey: String): Int =
        failureNotificationIds.computeIfAbsent(jobKey) {
            nextFailureNotificationId.incrementAndGet()
        }

    private fun wakeNotificationIdFor(jobKey: String): Int =
        wakeNotificationIds.computeIfAbsent(jobKey) {
            nextWakeNotificationId.incrementAndGet()
        }

    companion object {
        const val KEY_JOB_ID = "cron_job_id"
        const val KEY_JOB_NAME = "cron_job_name"
        const val KEY_JOB_MODE = "cron_job_mode"
        const val KEY_MANUAL = "cron_job_manual"
        const val KEY_SCHEDULED_AT_MS = "cron_job_scheduled_at_ms"
        const val KEY_ALARM_RECEIVED_AT_MS = "cron_job_alarm_received_at_ms"
        const val KEY_TRIGGER_SOURCE = "cron_job_trigger_source"
        const val KEY_IS_BACKUP = "cron_job_is_backup"
        const val CHANNEL_ID = "rikkahub_cron_jobs"
        /** Total wait budget for MANUAL/AUTO_REVIEW approvals during an unattended Cron run. */
        const val CRON_APPROVAL_TOTAL_TIMEOUT_MS = 30L * 60_000L
        private const val WAKE_NOTIFICATION_ID = Int.MAX_VALUE - 102
        private const val EXECUTION_CHANNEL_ID = "rikkahub_cron_execution"
        private const val FOREGROUND_NOTIFICATION_ID_PREFIX = 0x50000000
        private val executionNotificationIds = ConcurrentHashMap<String, Int>()
        private val nextExecutionNotificationId = AtomicInteger(FOREGROUND_NOTIFICATION_ID_PREFIX)
        private val failureNotificationIds = ConcurrentHashMap<String, Int>()
        private val nextFailureNotificationId = AtomicInteger(0x51000000)
        private val wakeNotificationIds = ConcurrentHashMap<String, Int>()
        private val nextWakeNotificationId = AtomicInteger(0x52000000)
    }
}
