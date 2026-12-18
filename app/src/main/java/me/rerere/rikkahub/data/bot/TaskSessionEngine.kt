package me.rerere.rikkahub.data.bot

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.SendMessageResult
import me.rerere.rikkahub.subagent.SubAgentModelResolver
import me.rerere.rikkahub.subagent.SubAgentProfileResolver
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val ENGINE_TAG = "TaskSessionEngine"

/**
 * Lightweight process-scoped execution bridge connecting [TaskSessionEngine], [ChatService],
 * [me.rerere.rikkahub.data.ai.GenerationLoop], [me.rerere.rikkahub.workflow.execution.WorkflowEngine],
 * and [me.rerere.rikkahub.service.CronJobWorker] without circular Koin dependencies.
 */
object TaskExecutionRegistry {
    private val trackedTasks = ConcurrentHashMap.newKeySet<Uuid>()
    private val maxStepsByConv = ConcurrentHashMap<Uuid, Int>()
    private val usedStepsByConv = ConcurrentHashMap<Uuid, Int>()
    private val tokensInByConv = ConcurrentHashMap<Uuid, Long>()
    private val tokensOutByConv = ConcurrentHashMap<Uuid, Long>()
    private val lastErrorByConv = ConcurrentHashMap<Uuid, String>()
    private val progressListeners = ConcurrentHashMap<Uuid, (Int, Long, Long) -> Unit>()
    @Volatile private var workflowCanceller: ((Uuid) -> Boolean)? = null
    @Volatile private var cronCanceller: ((Uuid) -> Boolean)? = null

    fun registerTaskLimits(
        conversationId: Uuid,
        maxSteps: Int = 0,
        onStepProgress: (steps: Int, tokensIn: Long, tokensOut: Long) -> Unit,
    ) {
        trackedTasks.add(conversationId)
        maxStepsByConv[conversationId] = maxSteps.coerceAtLeast(0)
        usedStepsByConv[conversationId] = 0
        tokensInByConv[conversationId] = 0L
        tokensOutByConv[conversationId] = 0L
        lastErrorByConv.remove(conversationId)
        progressListeners[conversationId] = onStepProgress
    }

    fun unregisterTaskLimits(conversationId: Uuid) {
        trackedTasks.remove(conversationId)
        maxStepsByConv.remove(conversationId)
        usedStepsByConv.remove(conversationId)
        tokensInByConv.remove(conversationId)
        tokensOutByConv.remove(conversationId)
        lastErrorByConv.remove(conversationId)
        progressListeners.remove(conversationId)
    }

    fun maxStepsFor(conversationId: Uuid): Int? = maxStepsByConv[conversationId]

    fun usedStepsFor(conversationId: Uuid): Int = usedStepsByConv[conversationId] ?: 0

    fun tokensInFor(conversationId: Uuid): Long = tokensInByConv[conversationId] ?: 0L

    fun tokensOutFor(conversationId: Uuid): Long = tokensOutByConv[conversationId] ?: 0L

    fun reportStepProgress(conversationId: Uuid, steps: Int, tokensIn: Long, tokensOut: Long) {
        if (conversationId !in trackedTasks) return
        usedStepsByConv[conversationId] = steps.coerceAtLeast(0)
        tokensInByConv[conversationId] = tokensIn.coerceAtLeast(0L)
        tokensOutByConv[conversationId] = tokensOut.coerceAtLeast(0L)
        progressListeners[conversationId]?.invoke(steps, tokensIn, tokensOut)
    }

    fun recordExecutionError(conversationId: Uuid, errorMessage: String) {
        if (errorMessage.isNotBlank() && conversationId in trackedTasks) {
            lastErrorByConv[conversationId] = errorMessage
        }
    }

    fun consumeExecutionError(conversationId: Uuid): String? = lastErrorByConv.remove(conversationId)

    fun registerWorkflowCanceller(canceller: (Uuid) -> Boolean) {
        workflowCanceller = canceller
    }

    fun registerCronCanceller(canceller: (Uuid) -> Boolean) {
        cronCanceller = canceller
    }

    fun cancelExternalRun(conversationId: Uuid): Boolean {
        if (workflowCanceller?.invoke(conversationId) == true) return true
        if (cronCanceller?.invoke(conversationId) == true) return true
        return false
    }
}

data class TaskDispatchRequest(
    val title: String,
    val task: String,
    val capabilityPacks: Set<CapabilityPack> = emptySet(),
    val modelTier: ModelTier = ModelTier.BALANCED,
    val modelOverride: String? = null,
    val templateName: String? = null,
    val presentationMode: TaskPresentationMode = TaskPresentationMode.INTERNAL_REPORT,
    val workspaceCwd: String? = null,
    val runInBackground: Boolean = true,
    val triggerSource: TaskTriggerSource = TaskTriggerSource.USER_DISPATCH,
    val maxTrips: Int? = null,
    val timeoutSeconds: Int? = null,
    val notifyParentOnFinish: Boolean = true,
    val contextSlice: String? = null,
    val targetTelegramChatId: Long? = null,
    val replyToTelegramMessageId: Long? = null,
)

sealed interface DispatchOutcome {
    data class Dispatched(
        val session: TaskSession,
        val report: TaskReportPayload? = null,
    ) : DispatchOutcome

    data class Rejected(
        val error: String,
        val detail: String,
    ) : DispatchOutcome
}

@Serializable
data class SuggestedMemory(
    val content: String,
    val category: MemoryCategory = MemoryCategory.PREFERENCES,
    val pinned: Boolean = false,
)

data class WaitingTasksState(
    val taskIds: List<Uuid>,
    val taskTitles: List<String> = emptyList(),
    val startedAtMs: Long = System.currentTimeMillis(),
)

data class TaskWaitSnapshot(
    val taskId: Uuid,
    val title: String,
    val status: TaskSessionStatus,
    val summary: String?,
    val artifacts: List<TaskArtifact> = emptyList(),
    val pendingEscalation: PendingTaskEscalation? = null,
)

data class TaskWaitResult(
    /** "all_completed" | "interrupted_by_user" | "task_needs_parent_action" | "error" */
    val reason: String,
    val tasks: List<TaskWaitSnapshot>,
    val error: String? = null,
    val detail: String? = null,
)

data class TaskReportPayload(
    val status: TaskSessionStatus,
    val summary: String,
    val artifacts: List<TaskArtifact> = emptyList(),
    val suggestedMemories: List<SuggestedMemory> = emptyList(),
    val submittedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Unified execution engine for isolated [SessionKind.TASK] sessions dispatched by the Main Bot,
 * [me.rerere.rikkahub.service.CronJobWorker], or [me.rerere.rikkahub.workflow.execution.WorkflowEngine].
 *
 * Key responsibilities:
 * - Least-privilege capability pack attenuation (`globalEnabledPacks ∩ requestedPacks`) plus
 *   live hot-reload of newly approved packs via [effectivePacksFor] for `dynamicToolsProvider`.
 * - Pause-aware execution timeouts via [awaitWithPausableTimeout] so awaiting human clarification
 *   or capability approval never times out a task.
 * - Structured `task_report` ingestion with metadata-only artifact handoff to the parent thread
 *   (raw HTML/content is never echoed back into Main Bot context) and a 40,000-char runaway guard.
 * - Mid-turn steering & post-completion resumption via [steerTask], plus clean cancellation.
 */
class TaskSessionEngine internal constructor(
    private val taskSessionRepo: TaskSessionRepository,
    private val taskArtifactRepo: TaskArtifactRepository,
    private val insertConversation: suspend (Conversation) -> Unit,
    private val getConversationById: suspend (Uuid) -> Conversation?,
    private val readSettings: suspend () -> Settings,
    private val updateSettings: suspend ((Settings) -> Settings) -> Unit,
    private val agentRunRepo: AgentRunRepository,
    private val escalationCoordinator: TaskEscalationCoordinator,
    private val scope: CoroutineScope,
    private val permissionModeProvider: suspend () -> ChatPermissionMode,
) {
    constructor(
        taskSessionRepo: TaskSessionRepository,
        taskArtifactRepo: TaskArtifactRepository,
        conversationRepo: ConversationRepository,
        settingsStore: SettingsStore,
        agentRunRepo: AgentRunRepository,
        escalationCoordinator: TaskEscalationCoordinator,
        appScope: AppScope,
        toolApprovalPreferences: ToolApprovalPreferences? = null,
    ) : this(
        taskSessionRepo = taskSessionRepo,
        taskArtifactRepo = taskArtifactRepo,
        insertConversation = { conv -> conversationRepo.insertConversation(conv, updateSearchIndex = false) },
        getConversationById = { id -> conversationRepo.getConversationById(id) },
        readSettings = { settingsStore.awaitLoadedSettings() },
        updateSettings = { fn -> settingsStore.update(fn) },
        agentRunRepo = agentRunRepo,
        escalationCoordinator = escalationCoordinator,
        scope = appScope,
        permissionModeProvider = {
            val prefs = toolApprovalPreferences ?: runCatching {
                org.koin.java.KoinJavaComponent.getKoin().get<ToolApprovalPreferences>()
            }.getOrNull()
            runCatching { prefs?.currentPermissionMode() }.getOrNull() ?: ChatPermissionMode.AUTO_REVIEW
        },
    )
    /**
     * Resolved lazily via Koin (matching [me.rerere.rikkahub.subagent.SubAgentEngine]) to break the
     * `ChatService -> LocalTools -> TaskSessionEngine -> ChatService` construction cycle.
     */
    internal var chatServiceProvider: () -> ChatService = {
        org.koin.java.KoinJavaComponent.getKoin().get<ChatService>()
    }

    /** Optional hook to check whether the parent conversation already has a queued user steer message. */
    internal var hasPendingSteerProvider: (Uuid) -> Boolean = { parentId ->
        runCatching { chatService.hasPendingSteer(parentId) }.getOrDefault(false)
    }

    private val chatService: ChatService
        get() = chatServiceProvider()

    private val activeJobs = ConcurrentHashMap<Uuid, Job>()
    private val grantedPacksByTask = ConcurrentHashMap<Uuid, MutableSet<CapabilityPack>>()
    private val oneTimeExceptionPacksByTask = ConcurrentHashMap<Uuid, MutableSet<CapabilityPack>>()
    private val seenGlobalPacksByTask = ConcurrentHashMap<Uuid, Set<CapabilityPack>>()
    private val deliveryTargetsByTask = ConcurrentHashMap<Uuid, Pair<Long?, Long?>>()
    // Resume hints are process-local; never retain a row for every task ever dispatched.
    private val timeoutSecondsByTask = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<Uuid, Int>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, Int>?) = size > 128
        },
    )
    private val taskReports = ConcurrentHashMap<Uuid, TaskReportPayload>()
    private val ledgerIds = ConcurrentHashMap<Uuid, String>()
    private val dispatchMutex = Mutex()
    private val parentDeliveryMutexes = ConcurrentHashMap<Uuid, Mutex>()
    // Monotonic StateFlow version bumped on every task status/report/cancel/external-finish/escalation
    // change. Snapshotting `taskStateVersion.value` BEFORE reading persistent state guarantees
    // zero lost wakeups even if a task finishes or cancels between DB read and suspension.
    private val taskStateVersion = MutableStateFlow(0L)
    private val waitingStateByParent = ConcurrentHashMap<Uuid, MutableStateFlow<WaitingTasksState?>>()
    private val awaitedTaskIdsByParent = ConcurrentHashMap<Uuid, MutableSet<Uuid>>()
    private val userInterruptVersionByParent = ConcurrentHashMap<Uuid, MutableStateFlow<Long>>()

    fun observeWaitingTasks(parentConversationId: Uuid): StateFlow<WaitingTasksState?> =
        waitingStateByParent.computeIfAbsent(parentConversationId) { MutableStateFlow(null) }.asStateFlow()

    fun isWaitingForTasks(parentConversationId: Uuid): Boolean =
        waitingStateByParent[parentConversationId]?.value != null

    private fun userInterruptFlowFor(parentConversationId: Uuid): MutableStateFlow<Long> =
        userInterruptVersionByParent.computeIfAbsent(parentConversationId) { MutableStateFlow(0L) }

    /**
     * Wakes an active `task_wait` call on [parentConversationId] when a new user message arrives
     * so the Main Bot immediately handles user corrections or new instructions.
     */
    fun interruptWaitForUserMessage(parentConversationId: Uuid): Boolean {
        val wasWaiting = isWaitingForTasks(parentConversationId)
        userInterruptFlowFor(parentConversationId).update { it + 1L }
        return wasWaiting
    }

    internal fun isTaskBeingAwaitedByParent(parentConversationId: Uuid, taskId: Uuid): Boolean =
        awaitedTaskIdsByParent[parentConversationId]?.contains(taskId) == true

    private fun signalTaskStateChanged(@Suppress("UNUSED_PARAMETER") taskConversationId: Uuid) {
        taskStateVersion.update { it + 1L }
    }

    /** Public hook for external task runners (e.g. CronJobWorker) to wake any active `task_wait`. */
    fun notifyTaskStateChanged(taskConversationId: Uuid) {
        signalTaskStateChanged(taskConversationId)
    }

    /**
     * Blocks the calling parent conversation in an idle waiting state until either:
     * 1. All specified [taskIds] reach a terminal status (SUCCEEDED / FAILED / CANCELLED),
     * 2. One of the waited tasks requests parent-answerable clarification (`canParentAnswer=true`), or
     * 3. A new user message arrives on [parentConversationId] (via pending steer queue or [interruptWaitForUserMessage]).
     *
     * Returns explicit errors for unknown IDs, non-TASK sessions, or repository lookup failures
     * rather than mistaking them for completed tasks.
     */
    suspend fun awaitTasks(
        parentConversationId: Uuid,
        taskIds: List<Uuid>,
    ): TaskWaitResult {
        val uniqueIds = taskIds.distinct()
        if (uniqueIds.isEmpty()) {
            return TaskWaitResult(
                reason = "error",
                tasks = emptyList(),
                error = "missing_task_ids",
                detail = "At least one task_id is required.",
            )
        }

        // Validate every requested ID strictly before entering idle wait.
        val initialSessions = LinkedHashMap<Uuid, TaskSession>(uniqueIds.size)
        for (tid in uniqueIds) {
            val session = try {
                taskSessionRepo.getById(tid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return TaskWaitResult(
                    reason = "error",
                    tasks = emptyList(),
                    error = "task_lookup_failed",
                    detail = "Failed to load task $tid: ${e.message ?: e::class.simpleName}",
                )
            }
            if (session == null) {
                return TaskWaitResult(
                    reason = "error",
                    tasks = emptyList(),
                    error = "unknown_task_id",
                    detail = "No task session found with id $tid",
                )
            }
            if (session.sessionKind != SessionKind.TASK) {
                return TaskWaitResult(
                    reason = "error",
                    tasks = emptyList(),
                    error = "not_a_task_session",
                    detail = "Conversation $tid is '${session.sessionKind.wire}', not a task session.",
                )
            }
            initialSessions[tid] = session
        }

        val stateFlow = waitingStateByParent.computeIfAbsent(parentConversationId) { MutableStateFlow(null) }
        val interruptFlow = userInterruptFlowFor(parentConversationId)
        val entryInterruptVersion = interruptFlow.value
        val awaitedSet = ConcurrentHashMap.newKeySet<Uuid>().apply { addAll(uniqueIds) }
        awaitedTaskIdsByParent[parentConversationId] = awaitedSet
        stateFlow.value = WaitingTasksState(
            taskIds = uniqueIds,
            taskTitles = uniqueIds.map { tid ->
                initialSessions[tid]?.title?.takeIf { it.isNotBlank() } ?: tid.toString().take(8)
            },
        )

        val observedSessions = LinkedHashMap<Uuid, TaskSession>(uniqueIds.size)
        suspend fun evaluateCondition(): String? {
            var allDone = true
            var earlyOutcome: String? = null
            for (tid in uniqueIds) {
                val session = taskSessionRepo.getById(tid)
                    ?: error("Task $tid disappeared during wait")
                check(session.sessionKind == SessionKind.TASK) { "Session $tid is not a task session" }
                observedSessions[tid] = session
                val liveEscalation = escalationCoordinator.getPending(tid) ?: session.pendingEscalation
                if (liveEscalation != null &&
                    liveEscalation.kind == TaskEscalationCoordinator.KIND_CLARIFICATION &&
                    liveEscalation.canParentAnswer &&
                    session.status == TaskSessionStatus.AWAITING_USER
                ) {
                    earlyOutcome = "task_needs_parent_action"
                }
                val done = session.status.isTerminal && !isTaskActive(tid)
                if (!done) allDone = false
            }
            return earlyOutcome ?: if (allDone) "all_completed" else null
        }

        try {
            var reason: String
            while (true) {
                // Capture monotonic versions BEFORE inspecting persistent state so any concurrent
                // finish, cancel, escalation, or user message arriving mid-check triggers an
                // immediate wakeup on the next suspension point.
                val observedTaskVersion = taskStateVersion.value
                val observedInterruptVersion = interruptFlow.value

                val outcome = evaluateCondition()
                if (interruptFlow.value != entryInterruptVersion || hasPendingSteerProvider(parentConversationId)) {
                    reason = "interrupted_by_user"
                    break
                }

                if (outcome != null) {
                    reason = outcome
                    break
                }

                // Wait for any state mutation: engine version bump, user interrupt bump, or
                // direct reactive repository row change differing from the snapshot we just read.
                // Comparing against `observed` (instead of dropping the initial emission) guarantees
                // a DB-only terminal write occurring between `getById` and `observeById` subscription
                // wakes immediately on emission #0 without spinning when unchanged.
                val reactiveWatchers = buildList {
                    add(taskStateVersion.filter { it != observedTaskVersion }.map { Unit })
                    add(interruptFlow.filter { it != observedInterruptVersion }.map { Unit })
                    uniqueIds.forEach { tid ->
                        val observed = observedSessions[tid]
                        add(
                            taskSessionRepo.observeById(tid)
                                .filter { latest ->
                                    latest == null ||
                                        observed == null ||
                                        latest.status != observed.status ||
                                        latest.pendingEscalation != observed.pendingEscalation ||
                                        latest.updatedAtMs != observed.updatedAtMs
                                }
                                .map { Unit }
                        )
                    }
                }
                merge(*reactiveWatchers.toTypedArray()).first()
            }

            // Use exactly the rows that satisfied the wait. A fresh read may already
            // belong to a resumed turn, and the initial rows may still say RUNNING.
            val snapshots = uniqueIds.map { tid ->
                val session = observedSessions.getValue(tid)
                TaskWaitSnapshot(
                    taskId = tid,
                    title = session.title,
                    status = session.status,
                    summary = session.summary?.takeIf { it.isNotBlank() },
                    artifacts = taskArtifactRepo.listForTask(tid),
                    pendingEscalation = escalationCoordinator.getPending(tid) ?: session.pendingEscalation,
                )
            }
            snapshots.filter { it.status.isTerminal }.forEach { snapshot ->
                runCatching { chatService.discardQueuedTaskCompletion(parentConversationId, snapshot.taskId) }
            }
            return TaskWaitResult(reason = reason, tasks = snapshots)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return TaskWaitResult("error", emptyList(), "task_lookup_failed", e.message ?: e::class.simpleName)
        } finally {
            awaitedTaskIdsByParent.remove(parentConversationId, awaitedSet)
            stateFlow.value = null
        }
    }

    /**
     * Live granted capability packs for [conversationId]. Read synchronously by
     * `dynamicToolsProvider` on every tool/model step so newly approved packs from
     * `task_request_capability` (both global grants and one-time per-task exceptions)
     * take effect immediately without restarting the task.
     */
    fun effectivePacksFor(conversationId: Uuid): Set<CapabilityPack> =
        grantedPacksByTask[conversationId]?.toSet() ?: emptySet()

    fun registerExternalSession(session: TaskSession) {
        grantedPacksByTask[session.conversationId] = ConcurrentHashMap.newKeySet<CapabilityPack>().apply {
            addAll(session.grantedPacks)
        }
        signalTaskStateChanged(session.conversationId)
    }

    fun finishExternalSession(id: Uuid) {
        grantedPacksByTask.remove(id)
        seenGlobalPacksByTask.remove(id)
        oneTimeExceptionPacksByTask.remove(id)
        TaskExecutionRegistry.unregisterTaskLimits(id)
        escalationCoordinator.cancelAllForTask(id, "task_finished")
        signalTaskStateChanged(id)
    }

    fun tracksAuthorization(id: Uuid): Boolean = grantedPacksByTask.containsKey(id)

    /** Packs explicitly approved by the user as a one-time exception for this task even if globally OFF. */
    fun oneTimeExceptionPacksFor(conversationId: Uuid): Set<CapabilityPack> =
        oneTimeExceptionPacksByTask[conversationId]?.toSet() ?: emptySet()

    /**
     * P0-05: Computes the live authorized capability packs for [conversationId] against
     * [currentGlobalEnabledPacks], enforcing immediate revocation precedence:
     * any pack that transitioned from globally ON -> OFF since the last observation is stripped
     * from BOTH `grantedPacksByTask` and `oneTimeExceptionPacksByTask` immediately.
     */
    fun resolveLiveAuthorizedPacks(
        conversationId: Uuid,
        currentGlobalEnabledPacks: Set<CapabilityPack>,
    ): Set<CapabilityPack> {
        val prevGlobal = seenGlobalPacksByTask.put(conversationId, currentGlobalEnabledPacks)
        if (prevGlobal != null) {
            val revoked = prevGlobal - currentGlobalEnabledPacks
            if (revoked.isNotEmpty()) {
                grantedPacksByTask[conversationId]?.removeAll(revoked)
                oneTimeExceptionPacksByTask[conversationId]?.removeAll(revoked)
            }
        }
        val taskGranted = grantedPacksByTask[conversationId]?.toSet() ?: emptySet()
        val oneTime = oneTimeExceptionPacksByTask[conversationId]?.toSet() ?: emptySet()
        return (taskGranted intersect currentGlobalEnabledPacks) union oneTime
    }

    /** Explicitly revokes [pack] across all running tasks (including any one-time exceptions). */
    fun revokePackForAllActiveTasks(pack: CapabilityPack) {
        grantedPacksByTask.values.forEach { it.remove(pack) }
        oneTimeExceptionPacksByTask.values.forEach { it.remove(pack) }
    }

    fun isTaskActive(conversationId: Uuid): Boolean = activeJobs.containsKey(conversationId)

    fun activeTaskCount(): Int = activeJobs.size

    // Called under dispatchMutex. Reserve before starting, and release only after all
    // per-turn cleanup, so a fast completion cannot re-register or erase a resumed job.
    private fun launchTask(id: Uuid, run: suspend () -> Unit) {
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { run() }
        activeJobs[id] = job
        job.invokeOnCompletion {
            HeadlessConversations.unmark(id)
            TaskExecutionRegistry.unregisterTaskLimits(id)
            grantedPacksByTask.remove(id)
            oneTimeExceptionPacksByTask.remove(id)
            seenGlobalPacksByTask.remove(id)
            deliveryTargetsByTask.remove(id)
            taskReports.remove(id)
            ConversationSystemAddendum.clear(id)
            escalationCoordinator.cancelAllForTask(id, "task_finished")
            activeJobs.remove(id, job)
            signalTaskStateChanged(id)
        }
        job.start()
    }

    fun getRecordedReport(taskConversationId: Uuid): TaskReportPayload? =
        taskReports[taskConversationId]

    /** Atomically reads and removes a task's submitted report (used by CronJobWorker to avoid leaks). */
    fun consumeTaskReport(taskConversationId: Uuid): TaskReportPayload? =
        taskReports.remove(taskConversationId)

    fun recordTaskReport(taskConversationId: Uuid, payload: TaskReportPayload) {
        taskReports[taskConversationId] = payload
    }

    suspend fun dispatch(
        parentConversationId: Uuid?,
        request: TaskDispatchRequest,
    ): DispatchOutcome {
        val cleanedTask = request.task.trim()
        if (cleanedTask.isEmpty()) {
            return DispatchOutcome.Rejected("invalid_task", "task must not be blank")
        }

        if (
            parentConversationId != null &&
            parentConversationId != MAIN_BOT_CONVERSATION_ID &&
            (isHeadlessSafe(parentConversationId) || grantedPacksByTask.containsKey(parentConversationId))
        ) {
            return DispatchOutcome.Rejected(
                error = "no_recursion",
                detail = "task_dispatch cannot be invoked recursively from inside an isolated task session",
            )
        }

        val settings = readSettings()
        val concurrencyLimit = runCatching {
            settings.getCurrentAssistant().maxConcurrentSubAgents
        }.getOrDefault(MAX_CONCURRENT_TASKS).coerceIn(1, MAX_CONCURRENT_TASKS)

        val profileResolution = SubAgentProfileResolver.resolve(request.templateName, settings.subAgents)
        val template = when (profileResolution) {
            is SubAgentProfileResolver.Result.NotRequested -> null
            is SubAgentProfileResolver.Result.Resolved -> profileResolution.profile
            is SubAgentProfileResolver.Result.Failed -> {
                return DispatchOutcome.Rejected("unknown_template", profileResolution.message)
            }
        }

        val requestedPacks = request.capabilityPacks.ifEmpty {
            template?.capabilityPacks.orEmpty()
        }
        // Strict least-privilege attenuation: never grant packs outside user's global capability switches.
        val effectivePacks = settings.enabledCapabilityPacks intersect requestedPacks

        val effectiveTier = if (request.modelTier != ModelTier.BALANCED) {
            request.modelTier
        } else {
            template?.modelTier ?: request.modelTier
        }

        val overrideUuid = if (!request.modelOverride.isNullOrBlank()) {
            when (val res = SubAgentModelResolver.resolve(request.modelOverride, settings.providers)) {
                is SubAgentModelResolver.Result.Resolved -> res.modelId
                is SubAgentModelResolver.Result.Inherit -> template?.modelId
                is SubAgentModelResolver.Result.Failed -> {
                    return DispatchOutcome.Rejected("invalid_model", res.message)
                }
            }
        } else {
            template?.modelId
        }

        val resolvedModelId = CapabilityPackCatalog.resolveModelId(
            settings = settings,
            tier = effectiveTier,
            overrideModelId = overrideUuid,
        )

        val effectivePresentationMode = if (request.presentationMode != TaskPresentationMode.INTERNAL_REPORT) {
            request.presentationMode
        } else {
            template?.presentationMode ?: request.presentationMode
        }

        val effectiveWorkspaceCwd = request.workspaceCwd?.trim()?.takeIf { it.isNotEmpty() }
            ?: template?.workspaceCwd?.trim()?.takeIf { it.isNotEmpty() }

        // Tasks have no artificial step or total-duration cap (0 = unlimited).
        val effectiveMaxTrips = 0

        val effectiveAssistantId = template?.assistantId
            ?.takeIf { id -> settings.assistants.any { it.id == id } }
            ?: DEFAULT_ASSISTANT_ID

        val normalizedTitle = request.title.trim().ifEmpty { cleanedTask.take(60) }
        val taskConvId = Uuid.random()
        val effectiveParentId = parentConversationId ?: MAIN_BOT_CONVERSATION_ID
        val now = System.currentTimeMillis()

        // Atomic concurrency reservation using configured subAgentMaxConcurrent (no race).
        return dispatchMutex.withLock {
            if (activeTaskCount() >= concurrencyLimit) {
                return DispatchOutcome.Rejected(
                    error = "concurrency_cap_reached",
                    detail = "已达并发上限（$concurrencyLimit 个同时运行中的任务），请等待完成或停止旧任务。",
                )
            }
            val agentRunKind = when (request.triggerSource) {
                TaskTriggerSource.CRON -> AgentRunKind.Cron
                TaskTriggerSource.WORKFLOW -> AgentRunKind.Workflow
                TaskTriggerSource.TELEGRAM -> AgentRunKind.Telegram
                TaskTriggerSource.EXTERNAL -> AgentRunKind.ExternalAutomation
                TaskTriggerSource.USER_DISPATCH -> AgentRunKind.SubAgent
            }
            val agentRunId = agentRunRepo.open(
                kind = agentRunKind,
                domainId = taskConvId.toString(),
                parentRunId = effectiveParentId.toString(),
                status = AgentRunStatus.queued,
                metadata = buildJsonObject {
                    put("title", normalizedTitle)
                    put("trigger_source", request.triggerSource.wire)
                    put("model_tier", effectiveTier.wire)
                    put("run_in_background", request.runInBackground)
                },
            )
            ledgerIds[taskConvId] = agentRunId

            val initialSession = TaskSession(
                conversationId = taskConvId,
                parentConversationId = effectiveParentId,
                agentRunId = agentRunId,
                sessionKind = SessionKind.TASK,
                triggerSource = request.triggerSource,
                title = normalizedTitle,
                modelTier = effectiveTier,
                resolvedModelId = resolvedModelId,
                grantedPacks = effectivePacks,
                presentationMode = effectivePresentationMode,
                status = TaskSessionStatus.QUEUED,
                workspaceCwd = effectiveWorkspaceCwd,
                maxTrips = effectiveMaxTrips,
                createdAtMs = now,
                updatedAtMs = now,
            )

            val livePacks = ConcurrentHashMap.newKeySet<CapabilityPack>().apply { addAll(effectivePacks) }
            grantedPacksByTask[taskConvId] = livePacks
            oneTimeExceptionPacksByTask.remove(taskConvId)
            seenGlobalPacksByTask[taskConvId] = settings.enabledCapabilityPacks
            deliveryTargetsByTask[taskConvId] = request.targetTelegramChatId to request.replyToTelegramMessageId
            taskReports.remove(taskConvId)

            val customPrompt = template?.systemPrompt?.trim()?.takeIf { it.isNotEmpty() }
            if (customPrompt != null) {
                // Inject template prompt via ConversationSystemAddendum so it ALWAYS applies
                // regardless of assistant.enableCustomSystemPrompt.
                ConversationSystemAddendum.set(taskConvId, customPrompt)
            }
            val conversation = Conversation.ofId(
                id = taskConvId,
                assistantId = effectiveAssistantId,
                newConversation = true,
            ).copy(
                title = normalizedTitle,
                chatModelId = resolvedModelId,
                workspaceCwd = effectiveWorkspaceCwd,
                customSystemPrompt = customPrompt,
            )
            insertConversation(conversation)
            taskSessionRepo.upsert(initialSession)

            launchTask(taskConvId) {
                executeTask(
                    session = initialSession,
                    taskBrief = cleanedTask,
                    contextSlice = request.contextSlice,
                    runInBackground = true,
                    notifyParentOnFinish = request.notifyParentOnFinish,
                )
            }
            DispatchOutcome.Dispatched(initialSession)
        }
    }

    /**
     * Injects mid-turn guidance into an active interactive task via [ChatService.steerMessage],
     * or resumes a finished interactive task through the unified [TaskSessionEngine] runner.
     * Returns `false` for non-chat runs (e.g., deterministic Workflow action executions).
     */
    suspend fun steerTask(
        taskConversationId: Uuid,
        message: String,
    ): Boolean {
        val cleaned = message.trim()
        if (cleaned.isEmpty()) return false
        val session = taskSessionRepo.getById(taskConversationId) ?: return false
        if (session.sessionKind != SessionKind.TASK || session.triggerSource == TaskTriggerSource.WORKFLOW) return false

        if (isTaskActive(taskConversationId)) {
            if (session.status.isTerminal || activeJobs[taskConversationId]?.isActive != true) return false
            chatService.steerMessage(taskConversationId, listOf(UIMessagePart.Text(cleaned)))
            return true
        }

        // P1-08: Never launch a parallel resume turn over a non-terminal externally-driven run
        // (such as an active Cron execution whose job lives in WorkManager rather than activeJobs).
        if (!session.status.isTerminal) {
            return false
        }

        // Only resume if a real backing Conversation exists in Room (direct-mode cron has no chat).
        if (getConversationById(taskConversationId) == null) return false

        val settings = readSettings()
        val concurrencyLimit = runCatching {
            settings.getCurrentAssistant().maxConcurrentSubAgents
        }.getOrDefault(MAX_CONCURRENT_TASKS).coerceIn(1, MAX_CONCURRENT_TASKS)

        // P1-11: Enforce the exact same atomic concurrency cap on resumeTask as on initial dispatch.
        val resumed = dispatchMutex.withLock {
            if (isTaskActive(taskConversationId) || activeTaskCount() >= concurrencyLimit) {
                return@withLock false
            }
            val livePacks = ConcurrentHashMap.newKeySet<CapabilityPack>().apply {
                addAll(session.grantedPacks intersect settings.enabledCapabilityPacks)
            }
            grantedPacksByTask[taskConversationId] = livePacks
            oneTimeExceptionPacksByTask.remove(taskConversationId)
            seenGlobalPacksByTask[taskConversationId] = settings.enabledCapabilityPacks
            // A follow-up is a new, local turn. Never inherit the initial chat's delivery target.
            deliveryTargetsByTask.remove(taskConversationId)
            taskReports.remove(taskConversationId)

            val resumedSession = session.copy(
                status = TaskSessionStatus.RUNNING,
                grantedPacks = livePacks.toSet(),
                pendingEscalation = null,
                finishedAtMs = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            taskSessionRepo.upsert(resumedSession)

            launchTask(taskConversationId) {
                executeResumedTurn(
                    session = resumedSession,
                    steerPrompt = cleaned,
                )
            }
            true
        }
        return resumed
    }

    /** Alias for resuming a completed/failed interactive task cleanly through the engine. */
    suspend fun resumeTask(taskConversationId: Uuid, message: String): Boolean =
        steerTask(taskConversationId, message)

    suspend fun cancelTask(taskConversationId: Uuid): Boolean {
        val session = taskSessionRepo.getById(taskConversationId)
        val job = activeJobs[taskConversationId]
        val cancelledExternal = TaskExecutionRegistry.cancelExternalRun(taskConversationId)
        val hasLiveEngineJob = job?.isActive == true
        val hasPendingEscalation = escalationCoordinator.getPending(taskConversationId) != null
        val isAwaitingOrQueued = session?.status == TaskSessionStatus.QUEUED ||
            session?.status == TaskSessionStatus.AWAITING_USER ||
            session?.status == TaskSessionStatus.AWAITING_APPROVAL

        // Do not pretend to cancel a non-existent or already-finished run (P1-11).
        if (!hasLiveEngineJob && !cancelledExternal && !hasPendingEscalation && !isAwaitingOrQueued) {
            return false
        }

        escalationCoordinator.cancelAllForTask(taskConversationId, "cancelled")
        if (hasLiveEngineJob) {
            runCatching { chatService.stopGeneration(taskConversationId) }
                .onFailure { logSafe { Log.w(ENGINE_TAG, "stopGeneration failed during cancel for $taskConversationId", it) } }
            job.cancel(CancellationException("Task cancelled"))
        }

        taskSessionRepo.markFinished(
            conversationId = taskConversationId,
            status = TaskSessionStatus.CANCELLED,
            summary = session?.summary?.takeIf { it.isNotBlank() } ?: "任务已取消。",
        )
        ledgerIds.remove(taskConversationId)?.let { ledgerId ->
            agentRunRepo.markTerminal(ledgerId, AgentRunStatus.cancelled, "cancelled")
        }
        if (job == null) {
            grantedPacksByTask.remove(taskConversationId)
            oneTimeExceptionPacksByTask.remove(taskConversationId)
            seenGlobalPacksByTask.remove(taskConversationId)
            TaskExecutionRegistry.unregisterTaskLimits(taskConversationId)
        }
        signalTaskStateChanged(taskConversationId)
        return true
    }

    /**
     * Handles `task_request_capability` from a running worker:
     * - Auto-approves low-risk packs already enabled in global settings when permission mode != MANUAL,
     *   immediately hot-adding the pack so the very next tool step sees it via [effectivePacksFor].
     * - Otherwise suspends via [TaskEscalationCoordinator.awaitCapabilityGrant] so Main Bot renders
     *   an approval card (`[仅本次授权 / 全局开启 / 拒绝]`). If approved with `grantGlobally = true`,
     *   also persists the pack into `settings.enabledCapabilityPacks`.
     */
    suspend fun handleCapabilityEscalation(
        taskConversationId: Uuid,
        requestedPack: CapabilityPack,
        reason: String,
        targetScope: String?,
    ): EscalationResolution {
        val currentPacks = grantedPacksByTask.computeIfAbsent(taskConversationId) {
            ConcurrentHashMap.newKeySet()
        }
        if (requestedPack in currentPacks) {
            return EscalationResolution.CapabilityDecision(
                approved = true,
                grantGlobally = false,
                note = "already_granted",
            )
        }

        val settings = readSettings()
        val permissionMode = permissionModeProvider()
        val eligibleForAutoGrant = requestedPack in settings.enabledCapabilityPacks &&
            requestedPack !in CapabilityPack.HIGH_RISK &&
            permissionMode != ChatPermissionMode.MANUAL

        if (eligibleForAutoGrant) {
            currentPacks.add(requestedPack)
            runCatching {
                taskSessionRepo.updateGrantedPacks(taskConversationId, currentPacks.toSet())
            }
            return EscalationResolution.CapabilityDecision(
                approved = true,
                grantGlobally = false,
                note = "auto_granted_within_global_policy",
            )
        }

        val packDisplayLabel = when (requestedPack) {
            CapabilityPack.WORKSPACE -> "Workspace 沙箱"
            CapabilityPack.BROWSER_INTERACT -> "浏览器互动"
            CapabilityPack.PHONE_DAILY -> "手机日常与 Termux"
            CapabilityPack.SCREEN_AUTO -> "屏幕操控与输入法"
            CapabilityPack.PRIVACY_EXTERNAL -> "隐私数据与外部通道"
        }
        val escalation = PendingTaskEscalation(
            id = "esc_${Uuid.random().toString().replace("-", "").take(8)}",
            kind = TaskEscalationCoordinator.KIND_CAPABILITY_REQUEST,
            question = "允许此任务使用「$packDisplayLabel」吗？",
            blockingReason = reason.trim(),
            requestedPack = requestedPack,
            targetScope = targetScope?.trim()?.takeIf { it.isNotEmpty() },
            createdAtMs = System.currentTimeMillis(),
        )

        ledgerIds[taskConversationId]?.let { ledgerId ->
            agentRunRepo.setStatus(ledgerId, AgentRunStatus.awaiting_approval)
        }

        val decision = escalationCoordinator.awaitCapabilityGrant(
            taskConversationId = taskConversationId,
            escalation = escalation,
        )

        if (decision !is EscalationResolution.Cancelled) {
            ledgerIds[taskConversationId]?.let { ledgerId ->
                agentRunRepo.setStatus(ledgerId, AgentRunStatus.running)
            }
        }

        if (decision is EscalationResolution.CapabilityDecision && decision.approved) {
            if (decision.grantGlobally) {
                updateSettings { current ->
                    current.copy(enabledCapabilityPacks = current.enabledCapabilityPacks + requestedPack)
                }
            } else {
                // Record explicit one-time task exception so dynamicToolsProvider activates this
                // pack for THIS task even while the global toggle stays OFF (P1-07).
                oneTimeExceptionPacksByTask
                    .computeIfAbsent(taskConversationId) { ConcurrentHashMap.newKeySet() }
                    .add(requestedPack)
            }
            currentPacks.add(requestedPack)
            runCatching {
                taskSessionRepo.updateGrantedPacks(taskConversationId, currentPacks.toSet())
            }
        }

        return decision
    }

    /**
     * Handles `task_ask_clarification` from a running worker:
     * - Suspends via [TaskEscalationCoordinator.awaitClarification] (pausing the timeout clock).
     * - When `canParentAnswer == true`, wakes [MAIN_BOT_CONVERSATION_ID] right after the deferred is
     *   registered so Main Bot can inspect L1 memory / context and call `task_answer` silently
     *   (or escalate to the user).
     */
    suspend fun handleClarificationEscalation(
        taskConversationId: Uuid,
        escalation: PendingTaskEscalation,
    ): EscalationResolution {
        val normalized = escalation.copy(
            id = escalation.id.ifBlank { "esc_${Uuid.random().toString().replace("-", "").take(8)}" },
            kind = TaskEscalationCoordinator.KIND_CLARIFICATION,
        )

        ledgerIds[taskConversationId]?.let { ledgerId ->
            agentRunRepo.setStatus(ledgerId, AgentRunStatus.awaiting_approval)
        }

        val session = runCatching { taskSessionRepo.getById(taskConversationId) }.getOrNull()
        val parentTarget = session?.parentConversationId ?: MAIN_BOT_CONVERSATION_ID

        val resolution = escalationCoordinator.awaitClarification(
            taskConversationId = taskConversationId,
            escalation = normalized,
            onRegistered = {
                signalTaskStateChanged(taskConversationId)
                if (normalized.canParentAnswer && !isTaskBeingAwaitedByParent(parentTarget, taskConversationId)) {
                    scope.launch(Dispatchers.IO) {
                        notifyParentClarificationRequest(
                            parentConversationId = parentTarget,
                            taskConversationId = taskConversationId,
                            taskTitle = session?.title.orEmpty().ifBlank { taskConversationId.toString().take(8) },
                            escalation = normalized,
                        )
                    }
                }
            },
        )

        if (resolution !is EscalationResolution.Cancelled) {
            ledgerIds[taskConversationId]?.let { ledgerId ->
                agentRunRepo.setStatus(ledgerId, AgentRunStatus.running)
            }
        }
        return resolution
    }

    private suspend fun executeTask(
        session: TaskSession,
        taskBrief: String,
        contextSlice: String?,
        runInBackground: Boolean,
        notifyParentOnFinish: Boolean,
    ) {
        val convId = session.conversationId
        taskSessionRepo.updateStatus(convId, TaskSessionStatus.RUNNING)
        ledgerIds[convId]?.let { agentRunRepo.setStatus(it, AgentRunStatus.running) }

        val initialMessage = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = taskBrief,
            contextSlice = contextSlice,
            grantedPacks = effectivePacksFor(convId),
            workspaceCwd = session.workspaceCwd,
        )

        runTaskTurn(
            session = session,
            promptText = initialMessage,
            shouldNotifyParent = shouldNotifyParent(runInBackground, session.triggerSource, notifyParentOnFinish),
        )
    }

    private suspend fun executeResumedTurn(
        session: TaskSession,
        steerPrompt: String,
    ) {
        runTaskTurn(
            session = session,
            promptText = steerPrompt,
            shouldNotifyParent = true,
        )
    }

    private suspend fun runTaskTurn(
        session: TaskSession,
        promptText: String,
        shouldNotifyParent: Boolean,
    ) {
        val convId = session.conversationId
        runCatching { chatService.initializeConversation(convId, updateGlobalAssistant = false) }
        val baselineMessageCount = runCatching {
            getConversationById(convId)?.messageNodes?.size ?: 0
        }.getOrDefault(0)
        // P0-03: markBrowserHeadless runs without foreground UI popup while STILL enforcing
        // user approval policies (MANUAL / AUTO_REVIEW / CodeMode) — NEVER auto-approves!
        HeadlessConversations.markBrowserHeadless(convId)
        TaskExecutionRegistry.registerTaskLimits(
            conversationId = convId,
            maxSteps = 0, // No step cap
            onStepProgress = { steps, tokensIn, tokensOut ->
                scope.launch(Dispatchers.IO) {
                    runCatching { taskSessionRepo.updateProgress(convId, steps, tokensIn, tokensOut) }
                }
            },
        )
        try {
            val sendDeferred = chatService.sendMessage(convId, listOf(UIMessagePart.Text(promptText)))
            val sendResult: SendMessageResult? = runCatching { sendDeferred.await() }.getOrNull()
            awaitGenerationAndApprovalsIdle(
                generationJobFlow = chatService.getGenerationJobStateFlow(convId),
                isPausedFlow = escalationCoordinator.isPausedFlow(convId),
            )

            val submittedReport = taskReports[convId]
            val persistedArtifacts = runCatching { taskArtifactRepo.listForTask(convId) }.getOrDefault(emptyList())

            val finalStatus: TaskSessionStatus
            val rawSummary: String
            val finalArtifacts: List<TaskArtifact>
            val suggestedMemories: List<SuggestedMemory>

            // P1-14: strict outcome precedence — execution failure > explicit report > THIS turn's text only.
            val resumedExecutionError = TaskExecutionRegistry.consumeExecutionError(convId)
            if (sendResult?.success == false || resumedExecutionError != null) {
                finalStatus = TaskSessionStatus.FAILED
                rawSummary = resumedExecutionError?.takeIf { it.isNotBlank() }
                    ?: sendResult?.errorMessage?.takeIf { it.isNotBlank() }
                    ?: "任务执行失败。"
                finalArtifacts = persistedArtifacts
                suggestedMemories = emptyList()
            } else if (submittedReport != null) {
                finalStatus = if (submittedReport.status == TaskSessionStatus.FAILED) {
                    TaskSessionStatus.FAILED
                } else {
                    TaskSessionStatus.SUCCEEDED
                }
                rawSummary = submittedReport.summary.ifBlank { "(任务已完成，未附摘要。)" }
                finalArtifacts = if (submittedReport.artifacts.isNotEmpty()) {
                    runCatching { taskArtifactRepo.saveAll(submittedReport.artifacts) }
                    submittedReport.artifacts
                } else {
                    persistedArtifacts
                }
                suggestedMemories = submittedReport.suggestedMemories
            } else {
                val harvested = harvestFinalText(convId, minNodeExclusive = baselineMessageCount)
                finalStatus = if (harvested.isBlank()) TaskSessionStatus.FAILED else TaskSessionStatus.SUCCEEDED
                rawSummary = harvested.ifBlank { "任务结束但本轮未产生有效回复。" }
                finalArtifacts = persistedArtifacts
                suggestedMemories = emptyList()
            }

            val guardedSummary = guardRunawaySummary(convId, rawSummary)

            // The persisted terminal summary is authoritative for task_wait, even after restart.
            taskSessionRepo.markFinished(convId, finalStatus, guardedSummary)
            ledgerIds.remove(convId)?.let { ledgerId ->
                val ledgerStatus = if (finalStatus == TaskSessionStatus.SUCCEEDED) {
                    AgentRunStatus.succeeded
                } else {
                    AgentRunStatus.failed
                }
                agentRunRepo.markTerminal(
                    id = ledgerId,
                    status = ledgerStatus,
                    lastError = if (finalStatus == TaskSessionStatus.FAILED) guardedSummary.take(400) else null,
                )
            }

            val parentId = session.parentConversationId ?: MAIN_BOT_CONVERSATION_ID
            if (shouldNotifyParent && !isTaskBeingAwaitedByParent(parentId, convId)) {
                notifyParentCompletion(
                    session = session,
                    finalStatus = finalStatus,
                    summary = guardedSummary,
                    artifacts = finalArtifacts,
                    suggestedMemories = suggestedMemories,
                )
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                escalationCoordinator.cancelAllForTask(convId, "cancelled")
                val existing = runCatching { taskSessionRepo.getById(convId) }.getOrNull()
                if (existing == null || !existing.status.isTerminal) {
                    taskSessionRepo.markFinished(convId, TaskSessionStatus.CANCELLED, "Task cancelled.")
                }
                ledgerIds.remove(convId)?.let { agentRunRepo.markTerminal(it, AgentRunStatus.cancelled, "cancelled") }
            }
            throw ce
        } catch (t: Throwable) {
            logSafe { Log.w(ENGINE_TAG, "Task execution failed for $convId", t) }
            val errorText = "${t::class.simpleName}: ${t.message.orEmpty()}"
            withContext(NonCancellable) {
                taskSessionRepo.markFinished(convId, TaskSessionStatus.FAILED, errorText)
                ledgerIds.remove(convId)?.let { agentRunRepo.markTerminal(it, AgentRunStatus.failed, errorText) }
                val parentId = session.parentConversationId ?: MAIN_BOT_CONVERSATION_ID
                if (shouldNotifyParent && !isTaskBeingAwaitedByParent(parentId, convId)) {
                    notifyParentCompletion(
                        session = session,
                        finalStatus = TaskSessionStatus.FAILED,
                        summary = errorText,
                        artifacts = runCatching { taskArtifactRepo.listForTask(convId) }.getOrDefault(emptyList()),
                        suggestedMemories = emptyList(),
                    )
                }
            }
        }
    }

    private suspend fun notifyParentCompletion(
        session: TaskSession,
        finalStatus: TaskSessionStatus,
        summary: String,
        artifacts: List<TaskArtifact>,
        suggestedMemories: List<SuggestedMemory>,
    ) {
        val parentId = session.parentConversationId ?: MAIN_BOT_CONVERSATION_ID
        if (isHeadlessSafe(parentId)) return

        val eventMessage = buildParentCompletionEvent(
            session = session,
            finalStatus = finalStatus,
            summary = summary,
            artifacts = artifacts,
            suggestedMemories = suggestedMemories,
        )
        val deliveryTarget = deliveryTargetsByTask[session.conversationId]
        val mutex = parentDeliveryMutexes.computeIfAbsent(parentId) { Mutex() }
        mutex.withLock {
            runCatching {
                // Serialize delivery, preserve explicit Telegram routing target (null => phone-local),
                // bind exact artifact IDs for this delivery, and NEVER interrupt an active user turn.
                chatService.enqueueTaskEvent(
                    conversationId = parentId,
                    text = eventMessage,
                    origin = ChatService.TurnOrigin.TASK,
                    telegramChatId = deliveryTarget?.first,
                    replyToMessageId = deliveryTarget?.second,
                    sourceTaskId = session.conversationId,
                    deliveredArtifactIds = artifacts.map { it.id }.toSet(),
                )
            }.onFailure { err ->
                logSafe { Log.w(ENGINE_TAG, "Failed to notify parent $parentId of task ${session.conversationId}", err) }
            }
        }
    }

    private suspend fun notifyParentClarificationRequest(
        parentConversationId: Uuid,
        taskConversationId: Uuid,
        taskTitle: String,
        escalation: PendingTaskEscalation,
    ) {
        if (isHeadlessSafe(parentConversationId)) return
        val prompt = buildString {
            appendLine("[系统事件 · 子任务请求澄清]")
            appendLine("任务：$taskTitle（ID: $taskConversationId）")
            appendLine("问题：${escalation.question}")
            if (escalation.options.isNotEmpty()) {
                appendLine("可选项：${escalation.options.joinToString(" / ")}")
            }
            if (escalation.blockingReason.isNotBlank()) {
                appendLine("阻塞原因：${escalation.blockingReason}")
            }
            escalation.suggestedDefault?.takeIf { it.isNotBlank() }?.let {
                appendLine("建议默认项：$it")
            }
            appendLine()
            append(
                "如果你能根据长期笔记或近期上下文直接确认答案，请调用 " +
                    "`task_answer(task_id=\"$taskConversationId\", escalation_id=\"${escalation.id}\", answer=\"...\")` 立即恢复任务；" +
                    "否则请简明转问用户或等待用户在卡片上回复。"
            )
        }
        val deliveryTarget = deliveryTargetsByTask[taskConversationId]
        val mutex = parentDeliveryMutexes.computeIfAbsent(parentConversationId) { Mutex() }
        mutex.withLock {
            runCatching {
                if (escalationCoordinator.getPending(taskConversationId)?.id == escalation.id) {
                    chatService.enqueueTaskEvent(
                        conversationId = parentConversationId,
                        text = prompt,
                        origin = ChatService.TurnOrigin.TASK,
                        telegramChatId = deliveryTarget?.first,
                        replyToMessageId = deliveryTarget?.second,
                        sourceTaskId = taskConversationId,
                    )
                }
            }.onFailure { err ->
                logSafe { Log.w(ENGINE_TAG, "Failed to route clarification request to parent $parentConversationId", err) }
            }
        }
    }

    private suspend fun harvestFinalText(conversationId: Uuid, minNodeExclusive: Int = 0): String = runCatching {
        val conv = getConversationById(conversationId) ?: return@runCatching ""
        val selectedMessages = conv.messageNodes
            .drop(minNodeExclusive.coerceIn(0, conv.messageNodes.size))
            .mapNotNull { node ->
                node.messages.getOrNull(node.selectIndex)
            }
        val assistantMessages = selectedMessages.filter { msg ->
            msg.role.name.equals("assistant", ignoreCase = true)
        }
        if (assistantMessages.isEmpty()) return@runCatching ""

        val lastText = assistantMessages.last().parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
            .trim()
        if (lastText.isNotBlank()) return@runCatching lastText

        assistantMessages
            .flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }
            .joinToString("\n") { it.text }
            .trim()
    }.getOrDefault("")

    private fun isHeadlessSafe(conversationId: Uuid): Boolean =
        runCatching { HeadlessConversations.isHeadless(conversationId) }.getOrDefault(false)

    companion object {
        const val MAX_CONCURRENT_TASKS = 12
        const val MAX_TASK_TRIPS = 0
        const val DEFAULT_TIMEOUT_SECONDS = 0
        const val MIN_TIMEOUT_SECONDS = 0
        const val MAX_TIMEOUT_SECONDS = 0
        const val PARENT_IDLE_WAIT_MS = 5 * 60_000L

        const val RUNAWAY_SUMMARY_CHAR_LIMIT = 40_000
        const val RUNAWAY_SUMMARY_HEAD_CHARS = 12_000
        const val RUNAWAY_SUMMARY_TAIL_CHARS = 6_000

        internal fun shouldNotifyParent(
            runInBackground: Boolean,
            triggerSource: TaskTriggerSource,
            notifyParentOnFinish: Boolean,
        ): Boolean {
            if (!notifyParentOnFinish) return false
            return runInBackground ||
                triggerSource == TaskTriggerSource.CRON ||
                triggerSource == TaskTriggerSource.WORKFLOW
        }

        /**
         * Keeps normal concise/medium summaries completely intact. Only engages when a runaway
         * summary exceeds [RUNAWAY_SUMMARY_CHAR_LIMIT] (40,000 chars): dumps the full text to a
         * file and returns head + file path notice + tail.
         */
        internal fun guardRunawaySummary(
            taskConversationId: Uuid,
            rawSummary: String,
            outputDir: File? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): String {
            if (rawSummary.length <= RUNAWAY_SUMMARY_CHAR_LIMIT) return rawSummary

            val savedPath = runCatching {
                val baseDir = outputDir ?: runCatching {
                    File(AgentWorkspace.rootPath(), "task-reports")
                }.getOrElse {
                    File(System.getProperty("java.io.tmpdir"), "rikkahub-task-reports")
                }
                if (!baseDir.exists()) baseDir.mkdirs()
                val target = File(
                    baseDir,
                    "task-${taskConversationId.toString().take(8)}-$nowMs.txt",
                )
                target.writeText(rawSummary, Charsets.UTF_8)
                target.absolutePath
            }.getOrNull()

            val head = rawSummary.take(RUNAWAY_SUMMARY_HEAD_CHARS)
            val tail = rawSummary.takeLast(RUNAWAY_SUMMARY_TAIL_CHARS)
            val notice = if (savedPath != null) {
                "[Runaway report truncated: original ${rawSummary.length} chars exceeded $RUNAWAY_SUMMARY_CHAR_LIMIT-char guard. Full report saved to: $savedPath]"
            } else {
                "[Runaway report truncated: original ${rawSummary.length} chars exceeded $RUNAWAY_SUMMARY_CHAR_LIMIT-char guard.]"
            }
            return "$head\n\n$notice\n\n$tail"
        }

        /**
         * Formats the clean completion event sent to the parent conversation.
         * Deliberately emits ONLY lightweight artifact metadata (`id`, `type`, `title`,
         * `description`, `uri_or_path`) — NEVER raw `artifact.content` (such as HTML/SVG).
         */
        internal fun buildParentCompletionEvent(
            session: TaskSession,
            finalStatus: TaskSessionStatus,
            summary: String,
            artifacts: List<TaskArtifact>,
            suggestedMemories: List<SuggestedMemory>,
        ): String = buildString {
            appendLine("[Task Completed]")
            appendLine("task_id: ${session.conversationId}")
            appendLine("title: ${session.title}")
            appendLine("status: ${finalStatus.wire}")
            appendLine("trigger_source: ${session.triggerSource.wire}")
            appendLine("presentation_mode: ${session.presentationMode.wire}")
            appendLine()
            appendLine("summary:")
            appendLine(summary.trim())

            if (artifacts.isNotEmpty()) {
                appendLine()
                appendLine("artifacts (embed directly with <artifact id=\"...\" />; never copy raw HTML):")
                artifacts.forEach { artifact ->
                    val location = artifact.uriOrPath?.takeIf { it.isNotBlank() }?.let { " | location=$it" }.orEmpty()
                    val desc = artifact.description.trim().replace(Regex("""\s+"""), " ")
                    appendLine("- id=${artifact.id} | type=${artifact.type.wire} | title=${artifact.title} | description=$desc$location")
                }
            }

            if (suggestedMemories.isNotEmpty()) {
                appendLine()
                appendLine("suggested_memories (vet before saving via memory_tool):")
                suggestedMemories.forEach { mem ->
                    val pinTag = if (mem.pinned) " [pinned]" else ""
                    appendLine("- [${mem.category.wire}]$pinTag ${mem.content.trim()}")
                }
            }
        }.trimEnd()
    }
}

private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
