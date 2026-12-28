package me.rerere.rikkahub.workflow.execution

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.automationActionFailure
import me.rerere.rikkahub.service.RunStoppedByUserException
import me.rerere.rikkahub.service.runStoppableByUser
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.workflow.condition.ConditionEvaluator
import me.rerere.rikkahub.workflow.condition.ContextProvider
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import me.rerere.rikkahub.workflow.trigger.TriggerFireCallback
import org.koin.core.context.GlobalContext
import java.time.LocalDate
import java.time.ZoneId
import kotlin.uuid.Uuid

/**
 * Phase 12 — workflow execution engine. The single entry point for any workflow fire.
 *
 * Lifecycle of a fire (matches `headless = true` semantics from cron jobs):
 *  1. Lookup workflow + verify enabled.
 *  2. Cooldown check — `lastRunAtMs + cooldownSeconds` against now.
 *  3. Daily-cap check — counted fires (SUCCESS+FAILED) for today's local date.
 *  4. Build [WorkflowContext] — lazy on location for sunset/sunrise conditions.
 *  5. Evaluate conditions; AND-combined.
 *  6. Resolve assistant + tool list. Workflows are app-global, but actions still need a
 *     tool surface to execute against — we use the first assistant with the Workflows
 *     toggle on (the toggle gates *authoring*; runtime fallback is reasonable).
 *  7. Execute action sequence via [DirectModeActionRunner] — every action HARDLINE-checked.
 *  8. Persist run row, projected last-run state, daily counter, trim history.
 *
 * Concurrency: per-workflow mutex so two near-simultaneous fires (e.g. WiFi flicker) can't
 * race on the daily counter. Cross-workflow execution stays parallel.
 *
 * Approval semantics: HARDLINE applies in workflow context. Workflows have no interactive
 * prompt, so [me.rerere.rikkahub.data.ai.tools.LocalTools.automationTools] wraps each action
 * with the shared fail-closed approval decision: FULL_ACCESS allows, MANUAL allows only
 * explicitly safe read-only tools, and AUTO_REVIEW may consult the decision model for
 * non-NO_ALWAYS_ALLOW tools. This matches scheduled-jobs direct-mode behavior.
 *
 * The `Workflows` per-assistant toggle gates the seven `workflow_*` LLM tools, NOT the
 * trigger pipeline. A workflow that's been authored stays armed regardless of which
 * assistant the user is currently chatting with. Trigger dispatch is gated by the
 * workflow's own `enabled` flag.
 */
class WorkflowEngine(
    private val repository: WorkflowRepository,
    private val settingsStore: SettingsStore,
    private val contextProvider: ContextProvider,
    private val actionRunner: WorkflowActionRunner,
) {

    /**
     * [LocalTools] is resolved lazily via Koin to break the construction cycle:
     *   - [LocalTools] constructor takes a [WorkflowEngine] (so workflow_run can fire)
     *   - [WorkflowEngine] needs [LocalTools] only at fire time (to build the action's tool surface)
     * Eager constructor injection would loop the DI graph at startup — observed as a
     * StackOverflowError on first install of Phase 12. Lazy lookup is safe because the
     * graph is fully resolved by the time `fire()` is called.
     */
    private val localTools: LocalTools by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get<LocalTools>()
    }

    /**
     * Phase 24 — unified AgentRun ledger writer. Resolved lazily via Koin (same pattern as
     * [localTools] above) to keep the engine's constructor DI surface minimal — the engine
     * is shared across cron / sub-agent surfaces and a tiny lookup on the rare-fire path is
     * cheaper than threading another constructor arg through the factory. No cycle risk:
     * AgentRunRepository depends only on its DAO.
     */
    private val agentRunRepo: me.rerere.rikkahub.data.agentrun.AgentRunRepository by lazy {
        org.koin.java.KoinJavaComponent.getKoin().get<me.rerere.rikkahub.data.agentrun.AgentRunRepository>()
    }

    /**
     * Phase 4 Bot Architecture — best-effort unified task-feed tracking for workflow fires.
     * Resolved lazily via [GlobalContext.getOrNull] so unit tests that instantiate
     * [WorkflowEngine] without Koin keep passing with zero breakage.
     */
    private val taskSessionRepo: TaskSessionRepository? by lazy {
        resolveTaskSessionRepoFromKoinOrNull()
    }

    /**
     * P1-11: Live executing coroutine per workflow task-session conversation ID, enabling
     * real cancellation from `task_cancel` and the Task Detail / Drawer Stop button.
     */
    private val activeWorkflowJobs = java.util.concurrent.ConcurrentHashMap<Uuid, kotlinx.coroutines.Job>()
    private val cancelledTaskSessionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Uuid>()

    fun cancelWorkflowRun(taskConversationId: Uuid): Boolean {
        val job = activeWorkflowJobs.remove(taskConversationId) ?: return false
        cancelledTaskSessionIds.add(taskConversationId)
        job.cancel(RunStoppedByUserException())
        return true
    }

    private val perWorkflowLocks = mutableMapOf<String, Mutex>()
    private val locksMutex = Mutex()

    private suspend fun lockFor(id: String): Mutex = locksMutex.withLock {
        perWorkflowLocks.getOrPut(id) { Mutex() }
    }

    /**
     * Drop the lock entry for a deleted workflow. Wired from
     * [me.rerere.rikkahub.workflow.repository.WorkflowRepository.deleteCascading] so the
     * lock map can't grow unbounded across heavy LLM-driven create/delete churn.
     */
    suspend fun forgetWorkflow(id: String) {
        locksMutex.withLock { perWorkflowLocks.remove(id) }
    }

    /**
     * Trigger callback target. The registry hands every fire here. [matchSpec] is the
     * variant that fired — used for diagnostics; the workflow's own [WorkflowDefinition.trigger]
     * is the source of truth for its semantics.
     */
    val triggerCallback: TriggerFireCallback = object : TriggerFireCallback {
        override suspend fun onFire(workflowId: String, matchSpec: TriggerSpec) {
            fire(workflowId)
        }

        override suspend fun onScheduledFire(
            workflowId: String,
            matchSpec: TriggerSpec.TimeCron,
            beforeActions: suspend () -> Unit,
        ) {
            fire(workflowId, matchSpec, beforeActions)
        }
    }

    /**
     * Fire a workflow. Resolves cooldown / daily cap / conditions, then runs the action
     * sequence. Returns the resulting status — useful for `workflow_run` synchronous tool
     * call, ignored by the trigger callback path.
     */
    suspend fun fire(workflowId: String): FireOutcome = fire(workflowId, null, null)

    private suspend fun fire(
        workflowId: String,
        scheduledTrigger: TriggerSpec.TimeCron?,
        beforeActions: (suspend () -> Unit)?,
    ): FireOutcome = runStoppableByUser(
        // Stopping one run is a finished fire for the caller, so a scheduled trigger still
        // arms its next slot.
        onStopped = { FireOutcome(WorkflowRunStatus.FAILED, "cancelled_by_user", "") },
    ) {
        withContext(Dispatchers.IO) {
            val lock = lockFor(workflowId)
            lock.withLock { fireLocked(workflowId, scheduledTrigger, beforeActions) }
        }
    }

    private suspend fun fireLocked(
        workflowId: String,
        scheduledTrigger: TriggerSpec.TimeCron?,
        beforeActions: (suspend () -> Unit)?,
    ): FireOutcome {
        val firedAtMs = System.currentTimeMillis()
        val started = System.nanoTime()
        val loaded = repository.getById(workflowId)
            ?: return FireOutcome(WorkflowRunStatus.FAILED, "workflow_not_found", "")
        val def = loaded.definition
        val entity = loaded.entity
        if (scheduledTrigger != null && def.trigger != scheduledTrigger) {
            return FireOutcome(WorkflowRunStatus.SKIPPED_CONDITIONS, "schedule_changed", "")
        }
        // A background fire can arrive before SettingsStore has published its first real value.
        // A DataStore read error must reach the worker as a retry, not a missing-assistant outcome.
        val settings = settingsStore.awaitLoadedSettings()
        check(!settings.init) { "Workflow settings are unavailable" }

        // Skipped/disabled/preflight/cooldown/daily-cap/condition failures are recorded only in
        // workflow_runs history; they must NOT create AgentRun/TaskSession feed rows. Open the
        // cross-pillar ledger and task feed row only once this fire will actually execute actions.
        if (!entity.enabled) {
            return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_DISABLED, null, "", null, null)
        }

        // Trigger runtime pre-flight — surface "this trigger needs setup" as an explicit
        // FAILED row in history so the user sees WHY the workflow doesn't fire instead of
        // just "Never run".
        triggerRuntimeCheck(def.trigger)?.let { reason ->
            return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.FAILED, reason, "", null, null)
        }

        // Cooldown gate. NOTE: must use `lastActualFireAtMs` (most-recent SUCCESS/FAILED
        // from history) — NOT `entity.lastRunAtMs`, which gets overwritten on every
        // attempt INCLUDING skips.
        val lastActualFireMs = if (def.cooldownSeconds > 0) repository.lastActualFireAtMs(workflowId) else null
        if (CooldownGate.isWithinCooldown(def.cooldownSeconds, lastActualFireMs, firedAtMs)) {
            return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_COOLDOWN, null, "", null, null)
        }

        // Daily-cap gate: count real SUCCESS/FAILED runs since local midnight (immune to
        // cross-midnight projected column drift and concurrent-fire races). Fail closed on DB
        // errors instead of treating an unreadable counter as 0 and bypassing the cap.
        if (def.maxRunsPerDay != null) {
            when (
                val cap = checkDailyCap(
                    maxRunsPerDay = def.maxRunsPerDay,
                    nowMs = firedAtMs,
                    zoneId = ZoneId.systemDefault(),
                    countCountedFiresSince = { id, sinceMs ->
                        repository.countCountedFiresSince(id, sinceMs)
                    },
                    workflowId = workflowId,
                )
            ) {
                DailyCapDecision.Allowed -> Unit
                DailyCapDecision.Blocked -> return persistAndReturn(
                    workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_DAILY_CAP, null, "", null, null,
                )
                is DailyCapDecision.DatabaseError -> return persistAndReturn(
                    workflowId,
                    firedAtMs,
                    started,
                    WorkflowRunStatus.FAILED,
                    "daily_cap_check_failed:${cap.cause::class.simpleName}",
                    "",
                    null,
                    null,
                )
            }
        }

        // Conditions
        if (def.conditions.isNotEmpty()) {
            val ctx = contextProvider.snapshot(needsLocation = ConditionEvaluator.needsLocation(def.conditions))
            val cr = ConditionEvaluator.evaluateAll(def.conditions, ctx)
            if (cr is ConditionEvaluator.Result.FailedAt) {
                return persistAndReturn(
                    workflowId, firedAtMs, started, WorkflowRunStatus.SKIPPED_CONDITIONS,
                    "condition[${cr.index}] failed: ${cr.reason}", "", null, null,
                )
            }
        }

        val authorId = resolveWorkflowAuthoringAssistantId(def, settings)
        val authoringAssistant = settings.assistants.firstOrNull { it.id.toString() == authorId }
        if (authoringAssistant == null) {
            return persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.FAILED,
                "no_workflows_assistant", "", null, null)
        }

        val ledgerId = agentRunRepo.open(
            kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Workflow,
            domainId = workflowId,
            metadata = buildJsonObject {
                put("name", entity.name)
                put("trigger", def.trigger::class.simpleName ?: "unknown")
            },
        )
        val taskSession = buildWorkflowTaskSession(
            conversationId = Uuid.random(),
            workflowName = def.name,
            ledgerId = ledgerId,
            startedAtMs = firedAtMs,
        )
        upsertWorkflowTaskSessionBestEffort(taskSessionRepo, taskSession)
        val currentJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        if (taskSession != null && currentJob != null) {
            activeWorkflowJobs[taskSession.conversationId] = currentJob
        }
        return try {
            coroutineScope {
                // Long-running action sequences (up to per-action timeouts) must keep the unified
                // agent_runs ledger heartbeat fresh while they execute.
                val heartbeatJob = launch(Dispatchers.IO) {
                    me.rerere.rikkahub.data.agentrun.runPeriodicHeartbeat(
                        intervalMs = me.rerere.rikkahub.data.agentrun.AgentRunDefaults.HEARTBEAT_INTERVAL_MS,
                        ledgerIdProvider = { ledgerId },
                        beat = { id ->
                            runCatching { agentRunRepo.heartbeat(id) }
                        },
                    )
                }
                try {
                    beforeActions?.invoke()
                    val tools = localTools.automationTools(
                        context = me.rerere.rikkahub.data.ai.tools.ToolInvocationContext(
                            callerAssistantId = authoringAssistant.id.toString(),
                            callerConversationId = taskSession?.conversationId?.toString(),
                            callerWorkspaceId = authoringAssistant.workspaceId?.toString(),
                            isHeadless = true,
                        ),
                        intent = def.name,
                    )
                    val result = actionRunner.run(def.actions, tools)
                    val status = if (result.success) WorkflowRunStatus.SUCCESS else WorkflowRunStatus.FAILED
                    persistAndReturn(workflowId, firedAtMs, started, status, result.error, result.summary, ledgerId, taskSession)
                } finally {
                    withContext(NonCancellable) { heartbeatJob.cancelAndJoin() }
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            val wasUserCancelled = taskSession != null && cancelledTaskSessionIds.remove(taskSession.conversationId)
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                persistAndReturn(
                    workflowId = workflowId,
                    firedAtMs = firedAtMs,
                    startedNanos = started,
                    status = WorkflowRunStatus.FAILED,
                    error = if (wasUserCancelled) "cancelled_by_user" else "cancelled",
                    summary = if (wasUserCancelled) "工作流已手动取消" else "工作流已中断",
                    ledgerId = ledgerId,
                    taskSession = taskSession,
                    overrideTaskStatus = TaskSessionStatus.CANCELLED,
                )
            }
            throw ce
        } catch (e: Exception) {
            persistAndReturn(workflowId, firedAtMs, started, WorkflowRunStatus.FAILED,
                "action_failed:${e::class.simpleName}", "", ledgerId, taskSession)
        } finally {
            if (taskSession != null && currentJob != null) {
                activeWorkflowJobs.remove(taskSession.conversationId, currentJob)
                cancelledTaskSessionIds.remove(taskSession.conversationId)
            }
        }
    }

    /**
     * Pre-flight check for trigger types that depend on runtime state (a permission, a
     * service binding, Play Services availability). Returns null if the trigger can fire,
     * or a stable error code otherwise — the engine then records the fire as FAILED with
     * that reason and the user sees a clear "missing setup" message in workflow_get history.
     */
    private fun triggerRuntimeCheck(trigger: me.rerere.rikkahub.workflow.model.TriggerSpec): String? {
        val ctx = (this as Any).let {
            // Static context lookup via Koin so we don't need to take it as a constructor arg
            // (engine is shared across cron / sub-agent surfaces; minimising its DI surface
            // is worth a tiny lookup cost on the rare-fire path).
            org.koin.java.KoinJavaComponent.getKoin().get<android.content.Context>()
        }
        return when (trigger) {
            is me.rerere.rikkahub.workflow.model.TriggerSpec.GeofenceEnter,
            is me.rerere.rikkahub.workflow.model.TriggerSpec.GeofenceExit -> {
                val fineGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, android.Manifest.permission.ACCESS_FINE_LOCATION
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val bgGranted = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        ctx, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                } else true
                when {
                    !fineGranted -> "geofence_unavailable: ACCESS_FINE_LOCATION not granted — open Settings → Apps → RikkaHub → Permissions → Location and pick Allow all the time"
                    !bgGranted -> "geofence_unavailable: ACCESS_BACKGROUND_LOCATION not granted — open Settings → Apps → RikkaHub → Permissions → Location and pick Allow all the time"
                    else -> null
                }
            }
            is me.rerere.rikkahub.workflow.model.TriggerSpec.NotificationReceived -> {
                if (!me.rerere.rikkahub.data.ai.tools.local.NotificationListenerHandle.isBound()) {
                    "notification_listener_not_enabled: enable the RikkaHub notification listener in Settings → Apps → Special access → Notification access"
                } else null
            }
            is me.rerere.rikkahub.workflow.model.TriggerSpec.AppLaunched,
            is me.rerere.rikkahub.workflow.model.TriggerSpec.AppClosed -> {
                if (!me.rerere.rikkahub.data.ai.tools.local.AccessibilityServiceHandle.isRunning()) {
                    "accessibility_not_enabled: enable the RikkaHub accessibility service in Settings → Accessibility (required for app_launched / app_closed triggers)"
                } else null
            }
            is me.rerere.rikkahub.workflow.model.TriggerSpec.BluetoothDeviceConnected,
            is me.rerere.rikkahub.workflow.model.TriggerSpec.BluetoothDeviceDisconnected -> {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                        ctx, android.Manifest.permission.BLUETOOTH_CONNECT
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!granted) "bluetooth_connect_not_granted: BLUETOOTH_CONNECT runtime permission not granted — required on Android 12+ to read paired-device addresses"
                    else null
                } else null
            }
            else -> null
        }
    }

    private suspend fun persistAndReturn(
        workflowId: String,
        firedAtMs: Long,
        startedNanos: Long,
        status: WorkflowRunStatus,
        error: String?,
        summary: String,
        ledgerId: String?,
        taskSession: TaskSession? = null,
        overrideTaskStatus: TaskSessionStatus? = null,
    ): FireOutcome {
        val durationMs = (System.nanoTime() - startedNanos) / 1_000_000L
        runCatching {
            repository.recordFire(
                workflowId = workflowId,
                firedAtMs = firedAtMs,
                status = status,
                durationMs = durationMs,
                errorMessage = error,
            )
        }.onFailure { Log.w(TAG, "recordFire failed for $workflowId", it) }
        val ledgerStatus = when {
            overrideTaskStatus == TaskSessionStatus.CANCELLED -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled
            status == WorkflowRunStatus.SUCCESS -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.succeeded
            status == WorkflowRunStatus.FAILED -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.failed
            else -> me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled
        }
        ledgerId?.let { id ->
            agentRunRepo.markTerminal(
                id = id,
                status = ledgerStatus,
                lastError = error ?: if (ledgerStatus == me.rerere.rikkahub.data.agentrun.AgentRunStatus.cancelled) status.name else null,
            )
        }
        if (taskSession != null) {
            val baseTerminal = completeWorkflowTaskSession(
                session = taskSession,
                status = status,
                error = error,
                summary = summary,
                finishedAtMs = System.currentTimeMillis(),
            )
            val terminalSession = if (overrideTaskStatus != null) {
                baseTerminal.copy(status = overrideTaskStatus)
            } else {
                baseTerminal
            }
            upsertWorkflowTaskSessionBestEffort(taskSessionRepo, terminalSession)
            runCatching {
                GlobalContext.getOrNull()
                    ?.getOrNull<me.rerere.rikkahub.data.bot.TaskSessionEngine>()
                    ?.notifyTaskStateChanged(terminalSession.conversationId)
            }
        }
        return FireOutcome(status, error, summary)
    }

    companion object { private const val TAG = "WorkflowEngine" }

    data class FireOutcome(
        val status: WorkflowRunStatus,
        val error: String?,
        val summary: String,
    )
}

/**
 * Cooldown decision in isolation so the (load-bearing) gate logic can be unit-tested
 * without spinning up Room + the engine. The rule: use the most-recent SUCCESS/FAILED
 * fire time, not the workflow row's projected lastRunAtMs (the projected column is
 * bumped on every attempt — including skips — so it can't be the cooldown anchor).
 */
/**
 * Single-Bot invariant: in Bot mode (after migration) workflows always run against the pinned
 * Main Bot regardless of a legacy/model-supplied `authoringAssistantId`. Pre-migration rows
 * keep their historical binding until migrated.
 */
internal fun resolveWorkflowAuthoringAssistantId(
    definition: WorkflowDefinition,
    settings: me.rerere.rikkahub.data.datastore.Settings,
): String {
    if (settings.botModeMigrated) {
        return me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID.toString()
    }
    return definition.authoringAssistantId?.takeIf { it.isNotBlank() }
        ?: me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID.toString()
}

internal object CooldownGate {
    fun isWithinCooldown(cooldownSeconds: Int, lastActualFireMs: Long?, nowMs: Long): Boolean {
        if (cooldownSeconds <= 0) return false
        if (lastActualFireMs == null) return false
        return nowMs < lastActualFireMs + cooldownSeconds * 1000L
    }
}

internal sealed interface DailyCapDecision {
    data object Allowed : DailyCapDecision
    data object Blocked : DailyCapDecision
    data class DatabaseError(val cause: Throwable) : DailyCapDecision
}

/**
 * Daily-cap check in isolation. A DB failure returns [DailyCapDecision.DatabaseError] (never
 * Allowed) so callers fail closed and the workflow engine records a failed fire without running
 * any actions. Cancellation is rethrown.
 */
internal suspend fun checkDailyCap(
    maxRunsPerDay: Int,
    nowMs: Long,
    zoneId: ZoneId,
    workflowId: String,
    countCountedFiresSince: suspend (String, Long) -> Int,
): DailyCapDecision {
    val startOfDayMs = java.time.Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
        .atStartOfDay(zoneId).toInstant().toEpochMilli()
    return try {
        val countedToday = countCountedFiresSince(workflowId, startOfDayMs)
        if (countedToday >= maxRunsPerDay) DailyCapDecision.Blocked else DailyCapDecision.Allowed
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        DailyCapDecision.DatabaseError(t)
    }
}

/**
 * Sequential action runner — wraps [me.rerere.rikkahub.service.DirectModeActionRunner]'s
 * core logic but on the workflow side, since direct-mode's own runner takes a slightly
 * different action shape. Same HARDLINE-then-execute semantics.
 *
 * Per-action timeout is the action's [WorkflowAction.timeoutSeconds] field; default 60s.
 */
class WorkflowActionRunner {

    data class RunResult(val success: Boolean, val error: String?, val summary: String)

    suspend fun run(actions: List<WorkflowAction>, availableTools: List<Tool>): RunResult {
        val outputs = mutableListOf<String>()
        for ((idx, action) in actions.withIndex()) {
            val argsJson = action.args.toString()
            val hardlineReason = HardlineCommandGuard.checkTool(action.tool, argsJson)
            if (hardlineReason != null) {
                logSafe("workflow hardline-blocked action $idx tool=${action.tool}: $hardlineReason")
                return RunResult(success = false,
                    error = "action $idx: hardline:$hardlineReason",
                    summary = outputs.joinToString("\n"))
            }
            val tool = availableTools.find { it.name == action.tool }
                ?: return RunResult(false, "action $idx: unknown_tool:${action.tool}", outputs.joinToString("\n"))
            val out = try {
                withTimeoutOrNull(action.timeoutSeconds * 1000L) { tool.execute(action.args) }
            } catch (c: kotlinx.coroutines.CancellationException) {
                // Don't swallow cancellation — re-throw so structured concurrency can
                // unwind the fire (e.g. the engine scope is cancelled on shutdown). The
                // generic catch below would otherwise turn it into a spurious FAILED row.
                throw c
            } catch (t: Throwable) {
                logSafe("workflow action $idx tool=${action.tool} threw: ${t.message}")
                return RunResult(false,
                    "action $idx: ${t::class.simpleName}: ${t.message.orEmpty()}".take(500),
                    outputs.joinToString("\n"))
            }
            if (out == null) {
                return RunResult(false,
                    "action $idx: ${action.tool} exceeded ${action.timeoutSeconds}s",
                    outputs.joinToString("\n"))
            }
            automationActionFailure(out)?.let { failure ->
                return RunResult(false,
                    "action $idx: ${action.tool}: $failure".take(500),
                    outputs.joinToString("\n"))
            }
            // Surface the first ~200 chars of the tool's text output for the run history.
            val text = out.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                .joinToString("\n") { it.text }
            outputs += "[$idx] ${action.tool}: ${text.take(200)}"
        }
        return RunResult(true, null, outputs.joinToString("\n").take(2000))
    }

    /**
     * Wrap [Log.w] in a guard so JVM unit tests (where android.util.Log is unmocked)
     * don't crash before the runner can return its actual result.
     */
    private fun logSafe(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    companion object { private const val TAG = "WorkflowActionRunner" }
}

internal fun resolveTaskSessionRepoFromKoinOrNull(): TaskSessionRepository? =
    runCatching { GlobalContext.getOrNull()?.get<TaskSessionRepository>() }.getOrNull()

internal suspend fun upsertWorkflowTaskSessionBestEffort(
    repo: TaskSessionRepository?,
    session: TaskSession,
): Boolean {
    if (repo == null) return false
    return runCatching {
        repo.upsert(session)
        true
    }.onFailure { err ->
        runCatching { Log.w("WorkflowEngine", "taskSessionRepo.upsert failed for ${session.conversationId}", err) }
    }.getOrDefault(false)
}

internal fun buildWorkflowTaskSession(
    conversationId: Uuid,
    workflowName: String,
    ledgerId: String,
    startedAtMs: Long,
): TaskSession = TaskSession(
    conversationId = conversationId,
    parentConversationId = MAIN_BOT_CONVERSATION_ID,
    agentRunId = ledgerId,
    sessionKind = SessionKind.TASK,
    triggerSource = TaskTriggerSource.WORKFLOW,
    title = workflowName,
    modelTier = ModelTier.BALANCED,
    resolvedModelId = null,
    grantedPacks = emptySet(),
    presentationMode = TaskPresentationMode.INTERNAL_REPORT,
    status = TaskSessionStatus.RUNNING,
    createdAtMs = startedAtMs,
    updatedAtMs = startedAtMs,
)

internal fun workflowStatusToTaskSessionStatus(status: WorkflowRunStatus): TaskSessionStatus =
    when (status) {
        WorkflowRunStatus.SUCCESS -> TaskSessionStatus.SUCCEEDED
        WorkflowRunStatus.FAILED -> TaskSessionStatus.FAILED
        WorkflowRunStatus.SKIPPED_CONDITIONS,
        WorkflowRunStatus.SKIPPED_COOLDOWN,
        WorkflowRunStatus.SKIPPED_DAILY_CAP,
        WorkflowRunStatus.SKIPPED_DISABLED -> TaskSessionStatus.CANCELLED
    }

internal fun completeWorkflowTaskSession(
    session: TaskSession,
    status: WorkflowRunStatus,
    error: String?,
    summary: String,
    finishedAtMs: Long,
): TaskSession {
    val taskStatus = workflowStatusToTaskSessionStatus(status)
    val conciseSummary = when {
        !error.isNullOrBlank() -> error.trim().take(1000)
        summary.isNotBlank() -> summary.trim().take(1000)
        taskStatus == TaskSessionStatus.CANCELLED -> status.name
        else -> null
    }
    return session.copy(
        status = taskStatus,
        summary = conciseSummary,
        updatedAtMs = finishedAtMs,
        finishedAtMs = finishedAtMs,
    )
}
