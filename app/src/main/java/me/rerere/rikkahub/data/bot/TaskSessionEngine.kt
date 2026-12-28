package me.rerere.rikkahub.data.bot

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunDefaults
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.agentrun.HeartbeatThrottle
import me.rerere.rikkahub.data.agentrun.runPeriodicHeartbeat
import me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.SendMessageResult
import me.rerere.rikkahub.service.cancelPendingToolsByUser
import me.rerere.rikkahub.subagent.SubAgentModelResolver
import me.rerere.rikkahub.subagent.SubAgentProfileResolver
import me.rerere.workspace.WorkspaceSdcardMode
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

private const val ENGINE_TAG = "TaskSessionEngine"

/** Bounded waits so a non-cooperative generation/worker cannot hang cancellation forever. */
private const val TASK_GENERATION_STOP_TIMEOUT_MS = 2_000L
private const val TASK_JOB_JOIN_TIMEOUT_MS = 2_000L

private data class ActiveTaskTurn(
    val job: Job,
    val turnToken: String,
)

/**
 * The assistant the Bot runs as. Concurrency limits live on this row (the task-template page
 * pins its slider to it), so the engine reads the same one even when a legacy `assistantId`
 * points at some other profile.
 */
private fun mainBotAssistant(settings: Settings): Assistant =
    settings.assistants.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
        ?: settings.assistants.firstOrNull()
        ?: Assistant(id = DEFAULT_ASSISTANT_ID)

private fun agentRunKindFor(triggerSource: TaskTriggerSource): AgentRunKind = when (triggerSource) {
    TaskTriggerSource.CRON -> AgentRunKind.Cron
    TaskTriggerSource.WORKFLOW -> AgentRunKind.Workflow
    TaskTriggerSource.TELEGRAM -> AgentRunKind.Telegram
    TaskTriggerSource.EXTERNAL -> AgentRunKind.ExternalAutomation
    TaskTriggerSource.USER_DISPATCH -> AgentRunKind.SubAgent
}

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
    private val contextTokensByConv = ConcurrentHashMap<Uuid, Long>()
    private val _liveContextTokens = MutableStateFlow<Map<Uuid, Long>>(emptyMap())
    val liveContextTokens: StateFlow<Map<Uuid, Long>> = _liveContextTokens.asStateFlow()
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

    fun contextTokensFor(conversationId: Uuid): Long = contextTokensByConv[conversationId] ?: 0L

    fun reportContextTokens(conversationId: Uuid, contextTokens: Long) {
        val safe = contextTokens.coerceAtLeast(0L)
        if (safe <= 0L) return
        contextTokensByConv[conversationId] = safe
        if (contextTokensByConv.size > 200) {
            val staleKeys = contextTokensByConv.keys.filter { it !in trackedTasks && it != conversationId }
            staleKeys.take(contextTokensByConv.size - 160).forEach { contextTokensByConv.remove(it) }
        }
        _liveContextTokens.value = contextTokensByConv.toMap()
    }

    fun reportStepProgress(conversationId: Uuid, steps: Int, tokensIn: Long, tokensOut: Long) {
        if (conversationId !in trackedTasks) return
        usedStepsByConv[conversationId] = steps.coerceAtLeast(0)
        tokensInByConv[conversationId] = tokensIn.coerceAtLeast(0L)
        tokensOutByConv[conversationId] = tokensOut.coerceAtLeast(0L)
        progressListeners[conversationId]?.invoke(steps, tokensIn, tokensOut)
    }

    /** Steps, input tokens and output tokens of the current run, or null when it is not tracked. */
    fun progressFor(conversationId: Uuid): Triple<Int, Long, Long>? =
        if (conversationId !in trackedTasks) null
        else Triple(usedStepsFor(conversationId), tokensInFor(conversationId), tokensOutFor(conversationId))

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
    val modelTier: ModelTier? = null,
    val modelOverride: String? = null,
    val templateName: String? = null,
    val presentationMode: TaskPresentationMode? = null,
    val workspaceCwd: String? = null,
    val triggerSource: TaskTriggerSource = TaskTriggerSource.USER_DISPATCH,
    val notifyParentOnFinish: Boolean = true,
    val contextSlice: String? = null,
    val contextTurns: Int = TaskSessionEngine.DEFAULT_CONTEXT_TURNS,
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

/** What a user or parent bot may currently send to a task session. */
sealed interface TaskInteraction {
    /** A turn owned by the engine is running and takes mid-run guidance. */
    data object Steer : TaskInteraction

    /** The session ended and a follow-up starts a new turn. */
    data object Resume : TaskInteraction

    data class Unavailable(val error: String, val detail: String) : TaskInteraction
}

/**
 * Single rule behind the task cards, the detail page and `task_steer`.
 *
 * [runsInEngine] is false for scheduled runs, whose job lives in their worker: they cannot be
 * steered while running, but a finished one that held a conversation can be continued. A
 * scheduled run in direct mode only has an empty placeholder conversation ([hasMessages]).
 */
internal fun decideTaskInteraction(
    session: TaskSession,
    runsInEngine: Boolean,
    pendingEscalationKind: String?,
    hasMessages: Boolean,
): TaskInteraction = when {
    session.sessionKind != SessionKind.TASK -> TaskInteraction.Unavailable(
        "not_a_task_session",
        "Conversation ${session.conversationId} is '${session.sessionKind.wire}', not a task session",
    )
    session.triggerSource == TaskTriggerSource.WORKFLOW -> TaskInteraction.Unavailable(
        "workflow_session_not_steerable",
        "Workflow-driven task sessions cannot be steered or resumed through task_steer",
    )
    runsInEngine && session.status.isTerminal ->
        TaskInteraction.Unavailable("task_already_terminal", "Task is already terminal")
    // Never steer a task suspended on a pending escalation: with a tool-approval wait there is
    // no active ChatService job, so steering would either fall back to a new turn (cancelling
    // the Pending tool) or queue behind a suspended tool.
    runsInEngine && (pendingEscalationKind != null || session.status.isAwaiting) -> TaskInteraction.Unavailable(
        "pending_escalation",
        "Task is awaiting ${pendingEscalationKind ?: session.status.wire}; " +
            "resolve the pending approval or clarification instead of steering.",
    )
    runsInEngine -> TaskInteraction.Steer
    // P1-08: Never launch a parallel resume turn over a non-terminal externally-driven run.
    !session.status.isTerminal -> TaskInteraction.Unavailable(
        "task_not_terminal",
        "Task is still ${session.status.wire} outside this engine; wait for it or cancel it first",
    )
    session.triggerSource == TaskTriggerSource.CRON && !hasMessages -> TaskInteraction.Unavailable(
        "direct_run_not_resumable",
        "This scheduled run executed a fixed action list without a model conversation, so there is nothing to continue",
    )
    else -> TaskInteraction.Resume
}

sealed interface SteerTaskOutcome {
    data object Steered : SteerTaskOutcome
    data class Rejected(val error: String, val detail: String) : SteerTaskOutcome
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

internal data class TaskParentEventEnqueueRequest(
    val conversationId: Uuid,
    val text: String,
    val telegramChatId: Long?,
    val replyToMessageId: Long?,
    val sourceTaskId: Uuid?,
    val deliveredArtifactIds: Set<String> = emptySet(),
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
    private val deleteConversation: suspend (Uuid) -> Unit = {},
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
        deleteConversation = { id ->
            conversationRepo.getConversationById(id)?.let { conversationRepo.deleteConversation(it) }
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

    /** Optional hook to resolve the active workspace's `/sdcard` mount mode for `<execution_env>`. */
    internal var workspaceSdcardModeProvider: suspend (Uuid?) -> String? = { workspaceId ->
        runCatching {
            val wsId = workspaceId?.toString() ?: return@runCatching null
            val repo = org.koin.java.KoinJavaComponent.getKoin().get<WorkspaceRepository>()
            val ws = repo.getById(wsId) ?: return@runCatching null
            val mode = repo.effectiveSdcardMode(ws)
            if (mode == WorkspaceSdcardMode.NONE) null else mode.name.lowercase()
        }.getOrNull()
    }

    private val chatService: ChatService
        get() = chatServiceProvider()

    /**
     * Test-only seam replacing the ChatService round-trip inside a task turn so the JVM tests
     * can exercise heartbeat/progress/finalization without constructing ChatService.
     * Production leaves this null.
     */
    internal var taskTurnExecutorForTest: (suspend (TaskSession) -> SendMessageResult?)? = null
    internal var activeTaskSteerForTest: (suspend (Uuid, String) -> SendMessageResult)? = null
    internal var stopGenerationForTest: (suspend (Uuid) -> Unit)? = null
    /** Optional boolean-returning stop seam for cancellation-timeout tests (false = timed out). */
    internal var stopGenerationResultForTest: (suspend (Uuid) -> Boolean)? = null
    internal var closeScratchShellForTest: (suspend (Uuid, String?, List<Job>) -> Unit)? = null
    internal var parentEventEnqueuerForTest: ((TaskParentEventEnqueueRequest) -> Unit)? = null

    private val activeJobs = ConcurrentHashMap<Uuid, ActiveTaskTurn>()
    /** Last turnToken whose generation stop was confirmed by ChatService for each task. */
    private val confirmedGenerationStops = ConcurrentHashMap<Uuid, String>()
    /** Serialises cancel vs resume/steer-transition so a stale stop cannot race a new turn. */
    private val taskLifecycleMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private fun taskLifecycleMutexFor(id: Uuid): Mutex =
        taskLifecycleMutexes.computeIfAbsent(id) { Mutex() }
    private val grantedPacksByTask = ConcurrentHashMap<Uuid, MutableSet<CapabilityPack>>()
    private val oneTimeExceptionPacksByTask = ConcurrentHashMap<Uuid, MutableSet<CapabilityPack>>()
    private val seenGlobalPacksByTask = ConcurrentHashMap<Uuid, Set<CapabilityPack>>()
    private val deliveryTargetsByTask = ConcurrentHashMap<Uuid, Pair<Long?, Long?>>()
    private val taskReports = ConcurrentHashMap<Uuid, TaskReportPayload>()
    private val ledgerIds = ConcurrentHashMap<Uuid, String>()
    private val finalizeMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private val cancelRequestedTasks = ConcurrentHashMap.newKeySet<Uuid>()
    private val dispatchMutex = Mutex()
    private val parentDeliveryMutexes = ConcurrentHashMap<Uuid, Mutex>()
    // Monotonic StateFlow version bumped on every task status/report/cancel/external-finish/escalation
    // change. Snapshotting `taskStateVersion.value` BEFORE reading persistent state guarantees
    // zero lost wakeups even if a task finishes or cancels between DB read and suspension.
    private val taskStateVersion = MutableStateFlow(0L)
    private val waitingStateByParent = ConcurrentHashMap<Uuid, MutableStateFlow<WaitingTasksState?>>()
    private data class WaitRegistration(
        val token: Long,
        val taskIds: List<Uuid>,
        val titles: List<String>,
        val startedAtMs: Long,
    )
    private val waitRegistrationsByParent =
        ConcurrentHashMap<Uuid, ConcurrentHashMap<Long, WaitRegistration>>()
    /** Per-parent lock guarding registration add/remove + waiting-state publication atomically. */
    private val waitLocksByParent = ConcurrentHashMap<Uuid, Any>()
    private fun waitLockFor(parentConversationId: Uuid): Any =
        waitLocksByParent.computeIfAbsent(parentConversationId) { Any() }
    private val nextWaitToken = AtomicLong(0L)
    private val userInterruptVersionByParent = ConcurrentHashMap<Uuid, MutableStateFlow<Long>>()
    private val taskHeadlessTokens = ConcurrentHashMap<Uuid, String>()
    private val packPersistMutex = Mutex()
    private data class PackGrantSnapshot(
        val granted: Set<CapabilityPack>,
        val oneTime: Set<CapabilityPack>,
    )
    private val packPersistLock = Any()
    private val pendingPackPersistJobs = ConcurrentHashMap.newKeySet<Job>()
    /** Guarded by [packPersistLock]. */
    private val pendingPackPersistJobsByTask = mutableMapOf<Uuid, MutableSet<Job>>()
    /**
     * Terminal grant snapshot captured just before live maps are cleared on task completion.
     * Guarded by [packPersistLock]. Keeps queued persistence jobs from mistaking a completed
     * task's cleared maps for an empty grant set and overwriting the DB with empty JSON.
     */
    private val finishedPackSnapshots = mutableMapOf<Uuid, PackGrantSnapshot>()
    private var startupRecoveryJob: Job? = null

    init {
        // Startup safety net: close awaiting task rows created before this process/engine
        // started that have no live in-memory waiter (otherwise UI/DB would stay AWAITING_*
        // forever). Rows created after this timestamp belong to the current process.
        // Runs after all fields are initialized so the callback can safely use the
        // conversation accessors injected into this engine.
        val engineCreatedAtMs = System.currentTimeMillis()
        startupRecoveryJob = scope.launch(Dispatchers.IO) {
            try {
                escalationCoordinator.recoverOrphanedEscalations(
                    createdBeforeMs = engineCreatedAtMs,
                ) { orphanedConversationId ->
                    clearOrphanedAwaitingPendingTools(orphanedConversationId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logSafe { Log.w(ENGINE_TAG, "Orphan escalation startup recovery failed", t) }
            }
        }
    }

    /** Test hook: wait for the constructor-launched orphan escalation safety net to finish. */
    internal suspend fun awaitStartupRecoveryForTest() {
        startupRecoveryJob?.join()
    }

    /**
     * Clears persisted Pending tool/approval state for an awaiting row closed by startup
     * recovery, so it cannot linger as an unanswerable approval card after restart. Uses the
     * conversation repository accessors directly to avoid resolving ChatService during engine
     * construction (prevents the ChatService -> TaskSessionEngine DI cycle at boot).
     */
    private suspend fun clearOrphanedAwaitingPendingTools(conversationId: Uuid) {
        val conversation = try {
            getConversationById(conversationId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return
        val updated = cancelPendingToolsByUser(conversation)
        if (updated === conversation) return
        try {
            insertConversation(updated)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logSafe {
                Log.w(
                    ENGINE_TAG,
                    "Failed to clear pending tools for orphaned awaiting task $conversationId",
                    t,
                )
            }
        }
    }

    fun observeWaitingTasks(parentConversationId: Uuid): StateFlow<WaitingTasksState?> =
        waitingStateByParent.computeIfAbsent(parentConversationId) { MutableStateFlow(null) }.asStateFlow()

    fun isWaitingForTasks(parentConversationId: Uuid): Boolean =
        waitingStateByParent[parentConversationId]?.value != null

    /** Caller must hold [waitLockFor] for [parentConversationId]. */
    private fun publishWaitingStateLocked(parentConversationId: Uuid) {
        val flow = waitingStateByParent.computeIfAbsent(parentConversationId) { MutableStateFlow(null) }
        val registrations = waitRegistrationsByParent[parentConversationId]
            ?.values
            ?.sortedBy { it.token }
            .orEmpty()
        if (registrations.isEmpty()) {
            flow.value = null
            return
        }
        val taskIds = LinkedHashSet<Uuid>()
        val titleByTask = LinkedHashMap<Uuid, String>()
        var earliestStartedAtMs = Long.MAX_VALUE
        for (reg in registrations) {
            earliestStartedAtMs = minOf(earliestStartedAtMs, reg.startedAtMs)
            reg.taskIds.forEachIndexed { idx, id ->
                taskIds += id
                titleByTask.putIfAbsent(id, reg.titles.getOrElse(idx) { id.toString().take(8) })
            }
        }
        flow.value = WaitingTasksState(
            taskIds = taskIds.toList(),
            taskTitles = taskIds.map { titleByTask[it] ?: it.toString().take(8) },
            startedAtMs = if (earliestStartedAtMs == Long.MAX_VALUE) System.currentTimeMillis() else earliestStartedAtMs,
        )
    }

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
        synchronized(waitLockFor(parentConversationId)) {
            waitRegistrationsByParent[parentConversationId]
                ?.values
                ?.any { taskId in it.taskIds } == true
        }

    /** Changes whenever [interactionFor] may answer differently for some task. */
    val taskChanges: StateFlow<Long> = taskStateVersion.asStateFlow()

    fun interactionFor(session: TaskSession, hasMessages: Boolean): TaskInteraction = decideTaskInteraction(
        session = session,
        runsInEngine = isTaskActive(session.conversationId),
        pendingEscalationKind = (
            escalationCoordinator.getPending(session.conversationId)
                ?: session.pendingEscalation?.takeIf { session.status.isAwaiting }
            )?.kind,
        hasMessages = hasMessages,
    )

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

        val interruptFlow = userInterruptFlowFor(parentConversationId)
        val entryInterruptVersion = interruptFlow.value
        val waitToken = nextWaitToken.incrementAndGet()
        val registrations = synchronized(waitLockFor(parentConversationId)) {
            val map = waitRegistrationsByParent.computeIfAbsent(parentConversationId) {
                ConcurrentHashMap()
            }
            map[waitToken] = WaitRegistration(
                token = waitToken,
                taskIds = uniqueIds,
                titles = uniqueIds.map { tid ->
                    initialSessions[tid]?.title?.takeIf { it.isNotBlank() } ?: tid.toString().take(8)
                },
                startedAtMs = System.currentTimeMillis(),
            )
            publishWaitingStateLocked(parentConversationId)
            map
        }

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
                // Any persisted/in-memory escalation (parent-answerable clarification, direct-user
                // clarification, capability approval, or per-tool approval) is a parent-visible
                // action point. Wake the Main Bot instead of blocking until all tasks finish.
                if (liveEscalation != null || session.status.isAwaiting) {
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
                // A wait returns the observed run. The full history stays available via task_inspect.
                val runStart = session.agentRunId?.let { agentRunRepo.getById(it)?.createdAtMs }
                val runEnd = session.finishedAtMs
                TaskWaitSnapshot(
                    taskId = tid,
                    title = session.title,
                    status = session.status,
                    summary = session.summary?.takeIf { it.isNotBlank() },
                    artifacts = taskArtifactRepo.listForTask(tid).filter {
                        (runStart == null || it.createdAtMs >= runStart) &&
                            (runEnd == null || it.createdAtMs <= runEnd)
                    },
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
            // Remove ONLY this wait's token under the per-parent lock so a concurrent new
            // task_wait cannot register into the map between the emptiness check and removal,
            // and its newly published waiting state cannot be overwritten with null.
            synchronized(waitLockFor(parentConversationId)) {
                registrations.remove(waitToken)
                if (registrations.isEmpty()) {
                    waitRegistrationsByParent.remove(parentConversationId, registrations)
                }
                publishWaitingStateLocked(parentConversationId)
            }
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

    fun registerExternalSession(
        session: TaskSession,
        globalEnabledPacks: Set<CapabilityPack>? = null,
    ) {
        grantedPacksByTask[session.conversationId] = ConcurrentHashMap.newKeySet<CapabilityPack>().apply {
            addAll(session.grantedPacks)
        }
        oneTimeExceptionPacksByTask[session.conversationId] =
            ConcurrentHashMap.newKeySet<CapabilityPack>().apply {
                addAll(session.oneTimeExceptionPacks)
            }
        // External Cron/direct sessions own an agent_runs ledger row opened by their worker;
        // register it so escalation suspend/resume and cancelTask keep the ledger in sync.
        session.agentRunId?.takeIf { it.isNotBlank() }?.let { ledgerId ->
            ledgerIds[session.conversationId] = ledgerId
        }
        // Capture the global pack snapshot at registration so a global ON->OFF toggle before
        // the first tool step is still detected as a revocation (null preserves legacy
        // restart semantics where only persisted grants are known).
        if (globalEnabledPacks != null) {
            seenGlobalPacksByTask[session.conversationId] = globalEnabledPacks
        }
        signalTaskStateChanged(session.conversationId)
    }

    fun finishExternalSession(id: Uuid) {
        finishPackGrantsTracking(id)
        seenGlobalPacksByTask.remove(id)
        deliveryTargetsByTask.remove(id)
        taskReports.remove(id)
        ledgerIds.remove(id)
        releaseTaskHeadlessToken(id)
        ConversationSystemAddendum.clear(id)
        TaskExecutionRegistry.unregisterTaskLimits(id)
        escalationCoordinator.cancelAllForTask(id, "task_finished")
        signalTaskStateChanged(id)
    }

    /**
     * Captures the terminal pack-grant snapshot and queues one final persistence write BEFORE
     * clearing the live maps. This serialises cleanup against previously scheduled persistence
     * jobs: those jobs now read this snapshot instead of mistaking the cleared maps for empty
     * sets, so a just-revoked grant is still persisted (as the revoked non-empty remainder)
     * and can never be overwritten with `[]`.
     */
    private fun finishPackGrantsTracking(id: Uuid) {
        val granted = grantedPacksByTask[id]
        val oneTime = oneTimeExceptionPacksByTask[id]
        val hasLiveState = granted != null || oneTime != null
        if (hasLiveState) {
            val snapshot = PackGrantSnapshot(
                granted = granted?.toSet().orEmpty(),
                oneTime = oneTime?.toSet().orEmpty(),
            )
            synchronized(packPersistLock) {
                finishedPackSnapshots[id] = snapshot
            }
            schedulePackGrantsPersistence(id)
        }
        grantedPacksByTask.remove(id)
        oneTimeExceptionPacksByTask.remove(id)
        if (hasLiveState) {
            synchronized(packPersistLock) {
                // If the final job already finished before the maps were cleared, its
                // completion callback saw the maps still present and deliberately kept the
                // snapshot; now that the maps are gone, clear it so it cannot linger.
                if (!pendingPackPersistJobsByTask.containsKey(id)) {
                    finishedPackSnapshots.remove(id)
                }
            }
        }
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
                schedulePackGrantsPersistence(conversationId)
            }
        }
        val taskGranted = grantedPacksByTask[conversationId]?.toSet() ?: emptySet()
        val oneTime = oneTimeExceptionPacksByTask[conversationId]?.toSet() ?: emptySet()
        return (taskGranted intersect currentGlobalEnabledPacks) union oneTime
    }

    /** Explicitly revokes [pack] across all running tasks (including any one-time exceptions). */
    fun revokePackForAllActiveTasks(pack: CapabilityPack) {
        val affected = (grantedPacksByTask.keys + oneTimeExceptionPacksByTask.keys).toSet()
        grantedPacksByTask.values.forEach { it.remove(pack) }
        oneTimeExceptionPacksByTask.values.forEach { it.remove(pack) }
        if (affected.isEmpty()) return
        affected.forEach(::schedulePackGrantsPersistence)
    }

    /**
     * Serialises pack-grant persistence through [packPersistMutex] and re-reads the live sets
     * (or the terminal snapshot captured at cleanup) INSIDE the lock at write time. A delayed
     * older write therefore always persists the current state instead of a stale snapshot, so
     * rapid revoke/approve transitions cannot re-grant a revoked capability pack after restart,
     * and a job queued before task completion still writes the terminal non-empty snapshot.
     */
    private fun schedulePackGrantsPersistence(conversationId: Uuid) {
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            runCatching { persistPackGrantsNow(conversationId) }
        }
        synchronized(packPersistLock) {
            pendingPackPersistJobs.add(job)
            pendingPackPersistJobsByTask
                .getOrPut(conversationId) { mutableSetOf() }
                .add(job)
        }
        job.invokeOnCompletion {
            synchronized(packPersistLock) {
                pendingPackPersistJobs.remove(job)
                val jobs = pendingPackPersistJobsByTask[conversationId]
                if (jobs != null) {
                    jobs.remove(job)
                    if (jobs.isEmpty()) {
                        pendingPackPersistJobsByTask.remove(conversationId)
                        // Drop the terminal snapshot only after every queued writer has
                        // finished AND the live maps are already gone, so no later queued
                        // job can observe "no map" without the terminal snapshot.
                        if (!grantedPacksByTask.containsKey(conversationId) &&
                            !oneTimeExceptionPacksByTask.containsKey(conversationId)
                        ) {
                            finishedPackSnapshots.remove(conversationId)
                        }
                    }
                }
            }
        }
        job.start()
    }

    private suspend fun persistPackGrantsNow(conversationId: Uuid) {
        packPersistMutex.withLock {
            val existing = runCatching { taskSessionRepo.getById(conversationId) }.getOrNull()
            // Only write grants for a task row that still exists; if the task was deleted,
            // an UPDATE would no-op anyway, and re-reading after removal stays consistent.
            if (existing == null) return@withLock
            val snapshot = currentPackSnapshotForPersistence(conversationId) ?: return@withLock
            runCatching {
                taskSessionRepo.updatePackGrants(conversationId, snapshot.granted, snapshot.oneTime)
            }
        }
    }

    /**
     * Returns the live grant sets when the task is still tracked; once cleanup removed them,
     * falls back to the captured terminal snapshot instead of interpreting missing maps as
     * empty sets. Returns null only when no state was ever tracked/captured for this task.
     */
    private fun currentPackSnapshotForPersistence(conversationId: Uuid): PackGrantSnapshot? {
        val granted = grantedPacksByTask[conversationId]
        val oneTime = oneTimeExceptionPacksByTask[conversationId]
        if (granted != null && oneTime != null) {
            return PackGrantSnapshot(
                granted = granted.toSet(),
                oneTime = oneTime.toSet(),
            )
        }
        // Missing one/both live maps can mean cleanup is between removing the two maps, after
        // it already published the terminal snapshot (always published BEFORE map removal).
        synchronized(packPersistLock) {
            finishedPackSnapshots[conversationId]?.let { return it }
        }
        // No terminal snapshot: only use the live snapshot when a map is actually present. If
        // both maps are gone and no snapshot exists, never default to an empty grant write.
        val grantedAfter = grantedPacksByTask[conversationId]
        val oneTimeAfter = oneTimeExceptionPacksByTask[conversationId]
        if (grantedAfter == null && oneTimeAfter == null) return null
        return PackGrantSnapshot(
            granted = grantedAfter?.toSet().orEmpty(),
            oneTime = oneTimeAfter?.toSet().orEmpty(),
        )
    }

    /** Test hook: awaits all fire-and-forget pack persistence writes currently queued. */
    internal suspend fun awaitPackPersistenceForTest() {
        while (true) {
            val jobs = pendingPackPersistJobs.toList()
            if (jobs.isEmpty()) return
            jobs.joinAll()
            if (pendingPackPersistJobs.isEmpty()) return
        }
    }

    /** Test hook exposing the in-memory active ledger id for a task conversation. */
    internal fun ledgerIdForTest(conversationId: Uuid): String? = ledgerIds[conversationId]

    private fun acquireTaskHeadlessToken(id: Uuid) {
        val token = "task:${Uuid.random()}"
        taskHeadlessTokens[id] = token
        HeadlessConversations.acquireBrowserHeadless(id, token)
    }

    private fun releaseTaskHeadlessToken(id: Uuid) {
        // Only release our own token. Legacy `unmark()` would wipe browser-headless tokens owned
        // by other concurrent callers (e.g. Telegram/Cron) on the same conversation id.
        val token = taskHeadlessTokens.remove(id) ?: return
        HeadlessConversations.releaseBrowserHeadless(id, token)
    }

    fun isTaskActive(conversationId: Uuid): Boolean = activeJobs.containsKey(conversationId)

    fun activeTaskCount(): Int = activeJobs.size

    // Called under dispatchMutex. Reserve before starting, and release only after all
    // per-turn cleanup, so a fast completion cannot re-register or erase a resumed job.
    private fun launchTask(id: Uuid, run: suspend (String) -> Unit) {
        val turnToken = "task-turn:${Uuid.random()}"
        confirmedGenerationStops.remove(id)
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { run(turnToken) }
        val active = ActiveTaskTurn(job = job, turnToken = turnToken)
        activeJobs[id] = active
        job.invokeOnCompletion {
            // Only the owning turn may clean up: a timed-out cancellation may have already
            // detached and cleaned this turn, and a fast completion must never erase a newer
            // resumed turn's state. Cleanup stays before removal so a new launch cannot start
            // until it finishes.
            if (activeJobs[id] === active) {
                confirmedGenerationStops.remove(id, active.turnToken)
                releaseTaskHeadlessToken(id)
                TaskExecutionRegistry.unregisterTaskLimits(id)
                finishPackGrantsTracking(id)
                seenGlobalPacksByTask.remove(id)
                deliveryTargetsByTask.remove(id)
                taskReports.remove(id)
                ConversationSystemAddendum.clear(id)
                escalationCoordinator.cancelAllForTask(id, "task_finished")
                activeJobs.remove(id, active)
                signalTaskStateChanged(id)
            }
        }
        signalTaskStateChanged(id)
        job.start()
    }

    /** Cleans per-turn runtime state after a worker exited or cancellation timed it out. */
    private fun cleanupActiveTaskState(id: Uuid, active: ActiveTaskTurn) {
        if (activeJobs.remove(id, active)) {
            if (active.job.isCompleted) {
                confirmedGenerationStops.remove(id, active.turnToken)
            }
            releaseTaskHeadlessToken(id)
            TaskExecutionRegistry.unregisterTaskLimits(id)
            finishPackGrantsTracking(id)
            seenGlobalPacksByTask.remove(id)
            deliveryTargetsByTask.remove(id)
            taskReports.remove(id)
            ConversationSystemAddendum.clear(id)
            escalationCoordinator.cancelAllForTask(id, "task_finished")
            signalTaskStateChanged(id)
        }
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
        val parentVerbatimContext = if (
            request.triggerSource == TaskTriggerSource.USER_DISPATCH &&
            parentConversationId != null &&
            !isHeadlessDispatchParent(parentConversationId)
        ) {
            resolveParentVerbatimContext(parentConversationId, request.contextTurns)
        } else {
            null
        }
        if (cleanedTask.isEmpty() && parentVerbatimContext == null) {
            return DispatchOutcome.Rejected("invalid_task", "task or user conversation context is required")
        }

        if (
            parentConversationId != null &&
            parentConversationId != MAIN_BOT_CONVERSATION_ID &&
            (isHeadlessDispatchParent(parentConversationId) || grantedPacksByTask.containsKey(parentConversationId))
        ) {
            return DispatchOutcome.Rejected(
                error = "no_recursion",
                detail = "task_dispatch cannot be invoked recursively from inside an isolated task session",
            )
        }

        val settings = try {
            readSettings().takeIf { !it.init }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        } ?: return DispatchOutcome.Rejected(
            error = "settings_unavailable",
            detail = "Settings are unavailable; refusing to dispatch a task with fallback/default configuration.",
        )
        val concurrencyLimit = runCatching {
            mainBotAssistant(settings).maxConcurrentSubAgents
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

        val effectiveTier = request.modelTier ?: template?.modelTier ?: ModelTier.BALANCED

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
        ) ?: return DispatchOutcome.Rejected(
            "no_compatible_model",
            "No enabled chat model satisfies task requirements (tool capability and context window). Configure a compatible model first.",
        )

        // Scheme I: workers always return structured Markdown + registered artifacts; Main Bot owns rikka-ui.
        val effectivePresentationMode = TaskPresentationMode.INTERNAL_REPORT

        val effectiveWorkspaceCwd = request.workspaceCwd?.trim()?.takeIf { it.isNotEmpty() }
            ?: template?.workspaceCwd?.trim()?.takeIf { it.isNotEmpty() }

        // Tasks have no artificial step or total-duration cap (0 = unlimited).
        val effectiveMaxTrips = 0

        // Single-Main-Bot invariant: legacy template.assistantId bindings must never swap a
        // task back to a retired assistant's workspace/skills/memory/MCP configuration.
        val effectiveAssistantId = DEFAULT_ASSISTANT_ID

        val normalizedTitle = request.title.trim().ifEmpty {
            cleanedTask.ifEmpty { parentVerbatimContext?.text.orEmpty() }.take(60)
        }
        val taskConvId = Uuid.random()
        val effectiveParentId = parentConversationId ?: MAIN_BOT_CONVERSATION_ID
        val now = System.currentTimeMillis()
        // AgentRun.parent_run_id references an agent_runs.id, NOT a conversation UUID. Resolve
        // the parent task's ledger id when available; Main Bot has no ledger row -> null.
        val parentLedgerId: String? = parentLedgerIdFor(parentConversationId)

        // Atomic concurrency reservation using configured subAgentMaxConcurrent (no race).
        return dispatchMutex.withLock {
            if (activeTaskCount() >= concurrencyLimit) {
                return DispatchOutcome.Rejected(
                    error = "concurrency_cap_reached",
                    detail = "已达并发上限（$concurrencyLimit 个同时运行中的任务），请等待完成或停止旧任务。",
                )
            }
            val agentRunKind = agentRunKindFor(request.triggerSource)
            var agentRunId: String? = null
            var conversationInserted = false
            var sessionUpserted = false
            try {
                val openedLedgerId = agentRunRepo.open(
                    kind = agentRunKind,
                    domainId = taskConvId.toString(),
                    parentRunId = parentLedgerId,
                    status = AgentRunStatus.queued,
                    metadata = buildJsonObject {
                        put("title", normalizedTitle)
                        put("trigger_source", request.triggerSource.wire)
                        put("model_tier", effectiveTier.wire)
                        put("parent_conversation_id", effectiveParentId.toString())
                    },
                )
                agentRunId = openedLedgerId
                ledgerIds[taskConvId] = openedLedgerId

                val initialSession = TaskSession(
                    conversationId = taskConvId,
                    parentConversationId = effectiveParentId,
                    agentRunId = openedLedgerId,
                    sessionKind = SessionKind.TASK,
                    triggerSource = request.triggerSource,
                    title = normalizedTitle,
                    modelTier = effectiveTier,
                    resolvedModelId = resolvedModelId,
                    grantedPacks = effectivePacks,
                    oneTimeExceptionPacks = emptySet(),
                    presentationMode = effectivePresentationMode,
                    status = TaskSessionStatus.QUEUED,
                    workspaceCwd = effectiveWorkspaceCwd,
                    maxTrips = 0,
                    createdAtMs = now,
                    updatedAtMs = now,
                )

                val livePacks = ConcurrentHashMap.newKeySet<CapabilityPack>().apply { addAll(effectivePacks) }
                grantedPacksByTask[taskConvId] = livePacks
                oneTimeExceptionPacksByTask[taskConvId] = ConcurrentHashMap.newKeySet()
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
                conversationInserted = true
                taskSessionRepo.upsert(initialSession)
                sessionUpserted = true

                launchTask(taskConvId) { turnToken ->
                    executeTask(
                        session = initialSession,
                        taskBrief = cleanedTask,
                        contextSlice = request.contextSlice,
                        userContextVerbatim = parentVerbatimContext?.text,
                        continuousSessionNotice = parentVerbatimContext?.let(::buildContinuousSessionNotice),
                        attachments = parentVerbatimContext?.attachments.orEmpty(),
                        runInBackground = true,
                        notifyParentOnFinish = request.notifyParentOnFinish,
                        turnToken = turnToken,
                    )
                }
                DispatchOutcome.Dispatched(initialSession)
            } catch (ce: CancellationException) {
                rollbackDispatch(taskConvId, agentRunId, conversationInserted, sessionUpserted)
                throw ce
            } catch (t: Throwable) {
                rollbackDispatch(taskConvId, agentRunId, conversationInserted, sessionUpserted)
                DispatchOutcome.Rejected(
                    error = "dispatch_failed",
                    detail = "${t::class.simpleName}: ${t.message.orEmpty()}".take(300),
                )
            }
        }
    }

    private suspend fun rollbackDispatch(
        taskConvId: Uuid,
        agentRunId: String?,
        conversationInserted: Boolean,
        sessionUpserted: Boolean,
    ) {
        // A cancelled dispatch coroutine is already in cancelling state: every suspend DB/ledger
        // call below would immediately throw and leave zombie rows unless executed NonCancellable.
        withContext(NonCancellable) {
            runCatching { activeJobs.remove(taskConvId)?.job?.cancel() }
            ledgerIds.remove(taskConvId)
            grantedPacksByTask.remove(taskConvId)
            oneTimeExceptionPacksByTask.remove(taskConvId)
            seenGlobalPacksByTask.remove(taskConvId)
            deliveryTargetsByTask.remove(taskConvId)
            taskReports.remove(taskConvId)
            releaseTaskHeadlessToken(taskConvId)
            ConversationSystemAddendum.clear(taskConvId)
            TaskExecutionRegistry.unregisterTaskLimits(taskConvId)
            val sessionExists = sessionUpserted ||
                runCatching { taskSessionRepo.getById(taskConvId) != null }.getOrDefault(false)
            if (sessionExists) {
                runCatching { taskSessionRepo.delete(taskConvId) }
            }
            val conversationExists = conversationInserted ||
                runCatching { getConversationById(taskConvId) != null }.getOrDefault(false)
            if (conversationExists) {
                runCatching { deleteConversation(taskConvId) }
            }
            agentRunId?.let { id ->
                runCatching { agentRunRepo.markTerminal(id, AgentRunStatus.failed, "dispatch_rollback") }
            }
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
    ): Boolean = steerTaskDetailed(taskConversationId, message) is SteerTaskOutcome.Steered

    private suspend fun deliverActiveTaskSteer(
        taskConversationId: Uuid,
        message: String,
    ): SendMessageResult {
        val testHook = activeTaskSteerForTest
        if (testHook != null) return testHook(taskConversationId, message)
        return chatService.steerMessage(
            conversationId = taskConversationId,
            content = listOf(UIMessagePart.Text(message)),
            fallbackToSend = false,
        ).await()
    }

    suspend fun steerTaskDetailed(
        taskConversationId: Uuid,
        message: String,
    ): SteerTaskOutcome {
        val cleaned = message.trim()
        if (cleaned.isEmpty()) {
            return SteerTaskOutcome.Rejected("invalid_message", "message must not be blank")
        }
        val session = try {
            taskSessionRepo.getById(taskConversationId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return SteerTaskOutcome.Rejected(
                "task_lookup_failed",
                "${t::class.simpleName}: ${t.message.orEmpty()}".take(300),
            )
        } ?: return SteerTaskOutcome.Rejected("unknown_task_id", "No task session found with id $taskConversationId")
        // Read once up front: the conversation only matters for sessions this engine is not running.
        val backingConversation = if (isTaskActive(taskConversationId)) null else {
            try {
                getConversationById(taskConversationId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
        val interaction = interactionFor(session, backingConversation?.messageNodes?.isNotEmpty() == true)
        if (interaction is TaskInteraction.Unavailable) {
            return SteerTaskOutcome.Rejected(interaction.error, interaction.detail)
        }

        if (interaction == TaskInteraction.Steer) {
            if (activeJobs[taskConversationId]?.job?.isActive != true) {
                return SteerTaskOutcome.Rejected("task_not_running", "Task worker is no longer active")
            }
            return runCatching {
                val result = deliverActiveTaskSteer(taskConversationId, cleaned)
                if (result.success) {
                    SteerTaskOutcome.Steered
                } else {
                    val error = if (result.errorMessage == "pending_approval") {
                        "pending_escalation"
                    } else {
                        "steer_failed"
                    }
                    SteerTaskOutcome.Rejected(
                        error,
                        result.errorMessage?.takeIf { it.isNotBlank() } ?: "steer rejected",
                    )
                }
            }.getOrElse { t ->
                if (t is CancellationException) throw t
                SteerTaskOutcome.Rejected(
                    "steer_failed",
                    "${t::class.simpleName}: ${t.message.orEmpty()}".take(300),
                )
            }
        }

        if (backingConversation == null) {
            return SteerTaskOutcome.Rejected(
                "no_conversation",
                "Task has no backing chat conversation to resume",
            )
        }

        val settings = try {
            readSettings().takeIf { !it.init }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return SteerTaskOutcome.Rejected(
                "settings_unavailable",
                "${t::class.simpleName}: ${t.message.orEmpty()}".take(300),
            )
        } ?: return SteerTaskOutcome.Rejected(
            "settings_unavailable",
            "Settings are not loaded; refusing to resume with fallback configuration.",
        )
        val concurrencyLimit = runCatching {
            mainBotAssistant(settings).maxConcurrentSubAgents
        }.getOrDefault(MAX_CONCURRENT_TASKS).coerceIn(1, MAX_CONCURRENT_TASKS)

        // P1-11: Enforce the exact same atomic concurrency cap on resumeTask as on initial dispatch.
        return dispatchMutex.withLock {
            // Serialise resume against cancelTask: an in-flight cancellation finishes stopping
            // generation, joining its worker and cleaning the scratch shell before a resume can
            // claim the task. Without this, a late stop from the old turn could kill the new one.
            taskLifecycleMutexFor(taskConversationId).withLock {
                val latestSession = runCatching { taskSessionRepo.getById(taskConversationId) }.getOrNull()
                    ?: return@withLock SteerTaskOutcome.Rejected(
                        "unknown_task_id",
                        "No task session found with id $taskConversationId",
                    )
                if (isTaskActive(taskConversationId)) {
                    return@withLock SteerTaskOutcome.Rejected("task_already_active", "Task is already running")
                }
                if (!latestSession.status.isTerminal) {
                    return@withLock SteerTaskOutcome.Rejected(
                        "task_not_terminal",
                        "Task is still ${latestSession.status.wire} and cannot be resumed",
                    )
                }
                if (activeTaskCount() >= concurrencyLimit) {
                    return@withLock SteerTaskOutcome.Rejected(
                        "concurrency_cap_reached",
                        "已达并发上限（$concurrencyLimit 个同时运行中的任务），请等待完成或停止旧任务。",
                    )
                }
                val priorGranted = grantedPacksByTask[taskConversationId]
                val priorOneTime = oneTimeExceptionPacksByTask[taskConversationId]
                val priorSeenGlobal = seenGlobalPacksByTask[taskConversationId]
                val priorDelivery = deliveryTargetsByTask[taskConversationId]
                val priorReport = taskReports[taskConversationId]
                val priorLedgerId = ledgerIds[taskConversationId]
                // Restore persisted one-time exceptions so resume/restart never washes them away.
                val restoredOneTime = latestSession.oneTimeExceptionPacks.toMutableSet()
                val livePacks = ConcurrentHashMap.newKeySet<CapabilityPack>().apply {
                    addAll(latestSession.grantedPacks intersect settings.enabledCapabilityPacks)
                    addAll(restoredOneTime)
                }
                val liveOneTime = ConcurrentHashMap.newKeySet<CapabilityPack>().apply {
                    addAll(restoredOneTime)
                }
                grantedPacksByTask[taskConversationId] = livePacks
                oneTimeExceptionPacksByTask[taskConversationId] = liveOneTime
                seenGlobalPacksByTask[taskConversationId] = settings.enabledCapabilityPacks
                // A follow-up is a new, local turn. Never inherit the initial chat's delivery target.
                deliveryTargetsByTask.remove(taskConversationId)
                taskReports.remove(taskConversationId)

                var newAgentRunId: String? = null
                var sessionUpserted = false
                try {
                    // The prior terminal ledger row is immutable history; the resumed turn needs a
                    // fresh in-flight row so heartbeat/status/terminal writes are not no-ops and boot
                    // recovery can find a stranded resumed turn.
                    val previousRunId = latestSession.agentRunId?.takeIf { it.isNotBlank() }
                    if (previousRunId != null) {
                        // Terminal history rows are left untouched (markTerminal is idempotent);
                        // a stray in-flight prior row from a crashed finish is closed as superseded.
                        agentRunRepo.markTerminal(previousRunId, AgentRunStatus.failed, "superseded_by_resume")
                    }
                    val openedLedgerId = agentRunRepo.open(
                        kind = agentRunKindFor(latestSession.triggerSource),
                        domainId = taskConversationId.toString(),
                        parentRunId = parentLedgerIdFor(latestSession.parentConversationId),
                        status = AgentRunStatus.queued,
                        metadata = buildJsonObject {
                            put("title", latestSession.title)
                            put("trigger_source", latestSession.triggerSource.wire)
                            put("model_tier", latestSession.modelTier.wire)
                            put("resumed", true)
                            if (previousRunId != null) put("previous_run_id", previousRunId)
                            latestSession.parentConversationId?.let { put("parent_conversation_id", it.toString()) }
                        },
                    )
                    newAgentRunId = openedLedgerId
                    ledgerIds[taskConversationId] = openedLedgerId

                    val resumedSession = latestSession.copy(
                        agentRunId = openedLedgerId,
                        status = TaskSessionStatus.RUNNING,
                        grantedPacks = livePacks.toSet(),
                        oneTimeExceptionPacks = liveOneTime.toSet(),
                        pendingEscalation = null,
                        finishedAtMs = null,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    // Mark as attempted first: if the write fails after partially persisting,
                    // rollback must still restore the original terminal row.
                    sessionUpserted = true
                    taskSessionRepo.upsert(resumedSession)
                    launchTask(taskConversationId) { turnToken ->
                        executeResumedTurn(
                            session = resumedSession,
                            steerPrompt = cleaned,
                            turnToken = turnToken,
                        )
                    }
                    SteerTaskOutcome.Steered
                } catch (ce: CancellationException) {
                    rollbackSteer(
                        taskConversationId, latestSession, priorGranted, priorOneTime, priorSeenGlobal,
                        priorDelivery, priorReport, priorLedgerId, newAgentRunId, sessionUpserted,
                    )
                    throw ce
                } catch (t: Throwable) {
                    rollbackSteer(
                        taskConversationId, latestSession, priorGranted, priorOneTime, priorSeenGlobal,
                        priorDelivery, priorReport, priorLedgerId, newAgentRunId, sessionUpserted,
                    )
                    SteerTaskOutcome.Rejected(
                        "resume_failed",
                        "${t::class.simpleName}: ${t.message.orEmpty()}".take(300),
                    )
                }
            }
        }
    }

    private suspend fun rollbackSteer(
        taskId: Uuid,
        originalSession: TaskSession,
        priorGranted: MutableSet<CapabilityPack>?,
        priorOneTime: MutableSet<CapabilityPack>?,
        priorSeenGlobal: Set<CapabilityPack>?,
        priorDelivery: Pair<Long?, Long?>?,
        priorReport: TaskReportPayload?,
        priorLedgerId: String?,
        newAgentRunId: String?,
        sessionUpserted: Boolean,
    ) {
        // Restore the original terminal row / ledger mapping even when the caller coroutine was
        // cancelled mid-upsert; otherwise the resumed RUNNING row and new ledger row stay stuck.
        withContext(NonCancellable) {
            runCatching { activeJobs.remove(taskId)?.job?.cancel() }
            if (priorGranted != null) grantedPacksByTask[taskId] = priorGranted else grantedPacksByTask.remove(taskId)
            if (priorOneTime != null) oneTimeExceptionPacksByTask[taskId] = priorOneTime else oneTimeExceptionPacksByTask.remove(taskId)
            if (priorSeenGlobal != null) seenGlobalPacksByTask[taskId] = priorSeenGlobal else seenGlobalPacksByTask.remove(taskId)
            if (priorDelivery != null) deliveryTargetsByTask[taskId] = priorDelivery else deliveryTargetsByTask.remove(taskId)
            if (priorReport != null) taskReports[taskId] = priorReport else taskReports.remove(taskId)
            if (priorLedgerId != null) ledgerIds[taskId] = priorLedgerId else ledgerIds.remove(taskId)
            if (sessionUpserted) {
                runCatching { taskSessionRepo.upsert(originalSession) }
            }
            newAgentRunId?.let { runId ->
                runCatching { agentRunRepo.markTerminal(runId, AgentRunStatus.failed, "steer_rollback") }
            }
        }
    }

    /** Alias for resuming a completed/failed interactive task cleanly through the engine. */
    suspend fun resumeTask(taskConversationId: Uuid, message: String): Boolean =
        steerTask(taskConversationId, message)

    suspend fun cancelTasksForParent(parentConversationId: Uuid): Int {
        val tasks = runCatching { taskSessionRepo.listTasks(limit = 200) }.getOrDefault(emptyList())
        var count = 0
        for (task in tasks) {
            if (task.parentConversationId != parentConversationId) continue
            if (!task.status.isActive && !isTaskActive(task.conversationId)) continue
            if (cancelTask(task.conversationId)) count++
        }
        return count
    }

    private fun finalizeMutexFor(taskConversationId: Uuid): Mutex =
        finalizeMutexes.computeIfAbsent(taskConversationId) { Mutex() }

    private suspend fun stopTaskGeneration(
        taskConversationId: Uuid,
        turnToken: String? = null,
    ): Boolean {
        if (turnToken != null && confirmedGenerationStops[taskConversationId] == turnToken) return true
        val resultHook = stopGenerationResultForTest
        val stopped = when {
            resultHook != null -> resultHook(taskConversationId)
            stopGenerationForTest != null -> {
                stopGenerationForTest!!.invoke(taskConversationId)
                true
            }
            // JVM engine tests use taskTurnExecutorForTest without constructing a real ChatService;
            // their generation stop is simulated through stopGenerationForTest when needed.
            taskTurnExecutorForTest != null -> true
            else -> try {
                if (turnToken != null) {
                    chatService.stopGeneration(
                        conversationId = taskConversationId,
                        expectedTurnOwnerToken = turnToken,
                        timeoutMillis = TASK_GENERATION_STOP_TIMEOUT_MS,
                    )
                } else {
                    chatService.stopGeneration(
                        conversationId = taskConversationId,
                        timeoutMillis = TASK_GENERATION_STOP_TIMEOUT_MS,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logSafe { Log.w(ENGINE_TAG, "stopGeneration failed for task $taskConversationId", t) }
                false
            }
        }
        if (stopped && turnToken != null) confirmedGenerationStops[taskConversationId] = turnToken
        return stopped
    }

    suspend fun cancelTask(taskConversationId: Uuid): Boolean = withContext(NonCancellable) {
        // Serialise with resume/steer transitions so a cancellation can never interleave a
        // fresh resumed turn and then kill it with a stale generation stop.
        taskLifecycleMutexFor(taskConversationId).withLock {
            val session = runCatching { taskSessionRepo.getById(taskConversationId) }.getOrNull()
            val activeTurn = activeJobs[taskConversationId]
            val job = activeTurn?.job
            val turnToken = activeTurn?.turnToken
            val cancelledExternal = TaskExecutionRegistry.cancelExternalRun(taskConversationId)
            // LAZY-start workers are non-completed before job.start(); treat them as live so a
            // cancel in that window cancels the job instead of returning false / racing start.
            val hasLiveEngineJob = job != null && !job.isCompleted
            val hasPendingEscalation = escalationCoordinator.getPending(taskConversationId) != null
            val isAwaitingOrQueued = session?.status == TaskSessionStatus.QUEUED ||
                session?.status == TaskSessionStatus.AWAITING_USER ||
                session?.status == TaskSessionStatus.AWAITING_APPROVAL

            // Do not pretend to cancel a non-existent or already-finished run (P1-11).
            if (!hasLiveEngineJob && !cancelledExternal && !hasPendingEscalation && !isAwaitingOrQueued) {
                return@withLock false
            }

            val finalizeMutex = finalizeMutexFor(taskConversationId)
            // Claim cancellation intent BEFORE touching the escalation or worker job, under the
            // same mutex the worker uses to finalize. A worker that has already entered its
            // terminal block completes naturally and cancelTask observes that terminal status;
            // otherwise the worker can never finalize SUCCEEDED / notify the parent.
            finalizeMutex.withLock { cancelRequestedTasks.add(taskConversationId) }
            try {
                val latestBeforeCancel = runCatching { taskSessionRepo.getById(taskConversationId) }.getOrNull()
                if (latestBeforeCancel != null &&
                    latestBeforeCancel.status.isTerminal &&
                    latestBeforeCancel.status != TaskSessionStatus.CANCELLED
                ) {
                    // The worker completed naturally before this cancellation could claim the
                    // terminal outcome (it may have been finishing while we waited on the lock).
                    return@withLock false
                }

                // 1. Unified cancellation order: stop and await the independent ChatService
                // generation FIRST, while the worker remains alive (so it cannot close the
                // scratch shell yet) and cancelRequested blocks any success finalization.
                // Restart awaiting/queued sessions and externally-driven runs have no live
                // engine job but can still own pending tools/generation, so stop them too.
                val shouldStopGeneration =
                    hasLiveEngineJob || cancelledExternal || hasPendingEscalation || isAwaitingOrQueued
                if (shouldStopGeneration) {
                    val generationStopped = try {
                        stopTaskGeneration(taskConversationId, turnToken)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        logSafe { Log.w(ENGINE_TAG, "stopGeneration failed during cancel for $taskConversationId", t) }
                        false
                    }
                    if (!generationStopped) {
                        logSafe {
                            Log.w(
                                ENGINE_TAG,
                                "Generation stop not confirmed within ${TASK_GENERATION_STOP_TIMEOUT_MS}ms " +
                                    "for task $taskConversationId; scratch cleanup will be deferred",
                            )
                        }
                    }
                }

                // 2. Wake/cancel any escalation waiters, then cancel and join the engine worker.
                // Its own cancellation/finally paths also stop generation before closing the
                // scratch shell; the join is bounded so a stuck worker cannot hang cancellation.
                escalationCoordinator.cancelAllForTask(taskConversationId, "cancelled")
                var workerExited = !hasLiveEngineJob
                if (hasLiveEngineJob && job != null) {
                    job.cancel(CancellationException("Task cancelled"))
                    val joined = withTimeoutOrNull(TASK_JOB_JOIN_TIMEOUT_MS) { job.join() }
                    workerExited = joined != null && job.isCompleted
                    if (!workerExited) {
                        logSafe {
                            Log.w(
                                ENGINE_TAG,
                                "Timed out waiting ${TASK_JOB_JOIN_TIMEOUT_MS}ms for task worker " +
                                    "$taskConversationId to stop during cancel",
                            )
                        }
                    }
                }

                // 3. Finalize the terminal row/ledger only after generation and worker have
                // been stopped (or the bounded wait expired). A timed-out worker is detached
                // by token checks: it can no longer finalize this row/ledger.
                var cancelled = true
                finalizeMutex.withLock {
                    val latest = runCatching { taskSessionRepo.getById(taskConversationId) }.getOrNull()
                    if (latest != null && latest.status.isTerminal && latest.status != TaskSessionStatus.CANCELLED) {
                        // Worker finished naturally before cancellation could take effect: never
                        // overwrite its real terminal row or ledger.
                        cancelled = false
                    } else {
                        if (latest?.status != TaskSessionStatus.CANCELLED) {
                            taskSessionRepo.markFinished(
                                conversationId = taskConversationId,
                                status = TaskSessionStatus.CANCELLED,
                                summary = latest?.summary?.takeIf { it.isNotBlank() } ?: "任务已取消。",
                            )
                        }
                        val ledgerId = ledgerIds.remove(taskConversationId)
                            ?: latest?.agentRunId
                            ?: session?.agentRunId
                        ledgerId?.takeIf { it.isNotBlank() }?.let {
                            agentRunRepo.markTerminal(it, AgentRunStatus.cancelled, "cancelled")
                        }
                    }
                }
                if (cancelled) {
                    // Preserve explicitly submitted report artifacts even if the worker timed
                    // out before its cancellation handler could persist them.
                    runCatching {
                        taskReports[taskConversationId]?.artifacts
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { taskArtifactRepo.saveAll(it) }
                    }
                    if (activeTurn != null) {
                        cleanupActiveTaskState(taskConversationId, activeTurn)
                    } else if (!hasLiveEngineJob) {
                        finishPackGrantsTracking(taskConversationId)
                        seenGlobalPacksByTask.remove(taskConversationId)
                        deliveryTargetsByTask.remove(taskConversationId)
                        taskReports.remove(taskConversationId)
                        releaseTaskHeadlessToken(taskConversationId)
                        ConversationSystemAddendum.clear(taskConversationId)
                        TaskExecutionRegistry.unregisterTaskLimits(taskConversationId)
                    }
                    // 4. Detach the scratch shell now so a resume gets a fresh one, but let
                    // ChatService defer actual deletion until generation jobs and any timed-out
                    // worker have really exited (never delete dirs under a live command/export).
                    val waitForJobs = if (!workerExited && job != null) listOf(job) else emptyList()
                    val closeHook = closeScratchShellForTest
                    if (closeHook != null) {
                        runCatching { closeHook(taskConversationId, turnToken, waitForJobs) }
                            .onFailure { logSafe { Log.w(ENGINE_TAG, "scratch shell test cleanup failed for $taskConversationId", it) } }
                    } else if (taskTurnExecutorForTest == null) {
                        runCatching {
                            chatService.closeTaskScratchShell(
                                id = taskConversationId,
                                expectedTurnOwnerToken = turnToken,
                                waitForJobs = waitForJobs,
                            )
                        }.onFailure { logSafe { Log.w(ENGINE_TAG, "scratch shell cleanup failed during cancel for $taskConversationId", it) } }
                    }
                }
                signalTaskStateChanged(taskConversationId)
                cancelled
            } finally {
                cancelRequestedTasks.remove(taskConversationId)
            }
        }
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

        val settings = try {
            readSettings().takeIf { !it.init }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        } ?: return EscalationResolution.Cancelled("settings_unavailable")
        val permissionMode = permissionModeProvider()
        val eligibleForAutoGrant = requestedPack in settings.enabledCapabilityPacks &&
            requestedPack !in CapabilityPack.HIGH_RISK &&
            permissionMode != ChatPermissionMode.MANUAL

        if (eligibleForAutoGrant) {
            currentPacks.add(requestedPack)
            runCatching { persistPackGrantsNow(taskConversationId) }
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

        val session = runCatching { taskSessionRepo.getById(taskConversationId) }.getOrNull()
        val parentTarget = session?.parentConversationId ?: MAIN_BOT_CONVERSATION_ID
        val decision = escalationCoordinator.awaitCapabilityGrant(
            taskConversationId = taskConversationId,
            escalation = escalation,
            onRegistered = {
                signalTaskStateChanged(taskConversationId)
                if (!isTaskBeingAwaitedByParent(parentTarget, taskConversationId)) {
                    scope.launch(Dispatchers.IO) {
                        notifyParentCapabilityRequest(
                            parentConversationId = parentTarget,
                            taskConversationId = taskConversationId,
                            taskTitle = session?.title.orEmpty().ifBlank { taskConversationId.toString().take(8) },
                            escalation = escalation,
                        )
                    }
                }
            },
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
                // Record an explicit one-time task exception ONLY when this pack is globally OFF
                // at grant time, so dynamicToolsProvider can activate it for THIS task while the
                // global toggle stays OFF (P1-07). If the pack is already globally ON (e.g. a
                // high-risk pack or MANUAL mode bypassed auto-grant), it belongs only in
                // grantedPacks and stays governed by the global switch — recording it as a
                // persisted one-time exception would resurrect it after global ON -> OFF via
                // resume/restart.
                val globallyEnabledAtGrant = try {
                    readSettings()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    settings
                }.enabledCapabilityPacks
                if (requestedPack !in globallyEnabledAtGrant) {
                    oneTimeExceptionPacksByTask
                        .computeIfAbsent(taskConversationId) { ConcurrentHashMap.newKeySet() }
                        .add(requestedPack)
                }
            }
            currentPacks.add(requestedPack)
            runCatching { persistPackGrantsNow(taskConversationId) }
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
                if (!isTaskBeingAwaitedByParent(parentTarget, taskConversationId)) {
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

    internal suspend fun ownsTaskAttachment(taskId: Uuid, canonicalPath: String): Boolean {
        val conversation = getConversationById(taskId) ?: return false
        return conversation.currentMessages.any { message ->
            message.role == MessageRole.USER && message.parts.filter { it.isTaskAttachment() }
                .localFileUrls().any { url ->
                    runCatching { java.io.File(java.net.URI(url)).canonicalPath }.getOrNull() == canonicalPath
                }
        }
    }

    private suspend fun resolveParentVerbatimContext(
        parentConversationId: Uuid,
        contextTurns: Int = DEFAULT_CONTEXT_TURNS,
    ): ParentRequest? {
        val liveConv = runCatching { chatService.getConversationFlow(parentConversationId).value }
            .getOrNull()
            ?.takeIf { it.messageNodes.isNotEmpty() }
        val conv = liveConv ?: runCatching { getConversationById(parentConversationId) }.getOrNull()
            ?: return null
        return extractParentVerbatimContext(conv.currentMessages, turns = contextTurns)
    }

    private suspend fun executeTask(
        session: TaskSession,
        taskBrief: String,
        contextSlice: String?,
        userContextVerbatim: String? = null,
        continuousSessionNotice: String? = null,
        attachments: List<UIMessagePart> = emptyList(),
        runInBackground: Boolean,
        notifyParentOnFinish: Boolean,
        turnToken: String,
    ) {
        val convId = session.conversationId
        taskSessionRepo.updateStatus(convId, TaskSessionStatus.RUNNING)
        ledgerIds[convId]?.let { agentRunRepo.setStatus(it, AgentRunStatus.running) }

        val effectivePacks = effectivePacksFor(convId)
        val sdcardAccessMode = if (CapabilityPack.WORKSPACE in effectivePacks) {
            val wsId = try {
                mainBotAssistant(readSettings()).workspaceId
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            try {
                workspaceSdcardModeProvider(wsId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }

        val initialMessage = BotPrompts.buildTaskWorkerDynamicContext(
            taskBrief = taskBrief,
            contextSlice = contextSlice,
            grantedPacks = effectivePacks,
            workspaceCwd = session.workspaceCwd,
            userContextVerbatim = userContextVerbatim,
            sdcardAccessMode = sdcardAccessMode,
            taskTitle = session.title,
            continuousSessionNotice = continuousSessionNotice,
        )

        runTaskTurn(
            session = session,
            promptText = initialMessage,
            attachments = attachments,
            shouldNotifyParent = shouldNotifyParent(runInBackground, session.triggerSource, notifyParentOnFinish),
            turnToken = turnToken,
        )
    }

    private suspend fun parentLedgerIdFor(parentConversationId: Uuid?): String? =
        parentConversationId?.let { pid ->
            ledgerIds[pid] ?: runCatching { taskSessionRepo.getById(pid)?.agentRunId }.getOrNull()
        }?.takeIf { it.isNotBlank() }

    private suspend fun executeResumedTurn(
        session: TaskSession,
        steerPrompt: String,
        turnToken: String,
    ) {
        val convId = session.conversationId
        // The resumed turn owns a newly opened ledger row; move it from queued to running.
        ledgerIds[convId]?.let { agentRunRepo.setStatus(it, AgentRunStatus.running) }
        runTaskTurn(
            session = session,
            promptText = steerPrompt,
            shouldNotifyParent = true,
            turnToken = turnToken,
        )
    }

    private suspend fun runTaskTurn(
        session: TaskSession,
        promptText: String,
        shouldNotifyParent: Boolean,
        turnToken: String,
        attachments: List<UIMessagePart> = emptyList(),
    ) {
        val convId = session.conversationId
        if (taskTurnExecutorForTest != null) {
            runTaskTurnInternal(
                session = session,
                promptText = promptText,
                shouldNotifyParent = shouldNotifyParent,
                convId = convId,
                attachments = attachments,
                turnToken = turnToken,
                stopGeneration = { true },
            )
            return
        }
        var settled = false
        val stopGeneration: suspend () -> Boolean = {
            try {
                stopTaskGeneration(convId, turnToken)
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                logSafe { Log.w(ENGINE_TAG, "stopGeneration failed for task $convId", err) }
                false
            }
        }
        // Pin the session for the entire turn, including approval pauses and resumed
        // generation, so the 5s idle reaper cannot evict it mid-turn.
        chatService.addConversationReference(convId)
        try {
            runTaskTurnInternal(
                session = session,
                promptText = promptText,
                shouldNotifyParent = shouldNotifyParent,
                convId = convId,
                attachments = attachments,
                turnToken = turnToken,
                stopGeneration = stopGeneration,
            )
            settled = true
        } finally {
            chatService.removeConversationReference(convId)
            withContext(NonCancellable) {
                // Never close/delete the scratch shell while a generation/job could still be
                // executing tools or exporting artifacts from it. Normal completion already
                // waited for generation+approvals idle; cancellation/exceptions force a bounded
                // owner-scoped stop here before cleanup. ChatService detaches the shell now and
                // defers deletion if any generation job is still active after a stop timeout.
                if (!settled) stopGeneration()
                runCatching {
                    chatService.closeTaskScratchShell(
                        id = convId,
                        expectedTurnOwnerToken = turnToken,
                    )
                }.onFailure { err ->
                    logSafe { Log.w(ENGINE_TAG, "closeTaskScratchShell failed for task $convId", err) }
                }
            }
        }
    }

    private suspend fun runTaskTurnInternal(
        session: TaskSession,
        promptText: String,
        shouldNotifyParent: Boolean,
        convId: Uuid,
        attachments: List<UIMessagePart>,
        turnToken: String,
        stopGeneration: suspend () -> Boolean,
    ) {
        val turnExecutor = taskTurnExecutorForTest
        if (turnExecutor == null) {
            runCatching { chatService.initializeConversation(convId, updateGlobalAssistant = false) }
        }
        val baselineMessageCount = runCatching {
            getConversationById(convId)?.messageNodes?.size ?: 0
        }.getOrDefault(0)
        // P0-03: markBrowserHeadless runs without foreground UI popup while STILL enforcing
        // user approval policies (MANUAL / AUTO_REVIEW / CodeMode) — NEVER auto-approves!
        acquireTaskHeadlessToken(convId)
        val pendingProgress = MutableStateFlow<Triple<Int, Long, Long>?>(null)
        val heartbeatThrottle = HeartbeatThrottle(AgentRunDefaults.HEARTBEAT_INTERVAL_MS / 2)
        val progressJob = scope.launch(Dispatchers.IO) {
            pendingProgress.filterNotNull().conflate().collect { value ->
                val (steps, tokensIn, tokensOut) = value
                persistTaskProgressUpdate(
                    taskSessionRepo = taskSessionRepo,
                    agentRunRepo = agentRunRepo,
                    conversationId = convId,
                    ledgerId = ledgerIds[convId],
                    heartbeatThrottle = heartbeatThrottle,
                    steps = steps,
                    tokensIn = tokensIn,
                    tokensOut = tokensOut,
                )
                // Mark this snapshot consumed only if no newer progress arrived while the DB
                // write was in flight; otherwise keep the newer value for the next iteration
                // and/or the NonCancellable final flush.
                pendingProgress.compareAndSet(value, null)
            }
        }
        val heartbeatJob = scope.launch(Dispatchers.IO) {
            runPeriodicHeartbeat(
                intervalMs = AgentRunDefaults.HEARTBEAT_INTERVAL_MS,
                ledgerIdProvider = { ledgerIds[convId] },
                beat = { ledgerId -> runCatching { agentRunRepo.heartbeat(ledgerId) } },
            )
        }
        TaskExecutionRegistry.registerTaskLimits(
            conversationId = convId,
            maxSteps = 0, // No step cap
            onStepProgress = { steps, tokensIn, tokensOut ->
                pendingProgress.value = Triple(steps, tokensIn, tokensOut)
            },
        )
        var priorArtifactIds: Set<String>? = null
        suspend fun currentTurnArtifacts(): List<TaskArtifact> {
            val prior = priorArtifactIds ?: return emptyList()
            return taskArtifactRepo.listForTask(convId).filterNot { it.id in prior }
        }
        try {
            priorArtifactIds = taskArtifactRepo.listForTask(convId).mapTo(hashSetOf()) { it.id }
            val sendResult: SendMessageResult? = if (turnExecutor != null) {
                turnExecutor(session)
            } else {
                if (cancelRequestedTasks.contains(convId)) {
                    throw CancellationException("Task cancelled before generation")
                }
                val content = listOf(UIMessagePart.Text(promptText)) + chatService.copyTaskAttachments(attachments)
                val sendDeferred = chatService.sendMessage(
                    conversationId = convId,
                    content = content,
                    turnOwnerToken = turnToken,
                )
                if (cancelRequestedTasks.contains(convId)) {
                    // Cancellation raced the send: do not leave an orphan generation running
                    // after cancel already performed its owner-scoped stop. The cancellation
                    // catch below stops/wait this generation before marking CANCELLED.
                    throw CancellationException("Task cancelled while starting generation")
                }
                val result = awaitTaskSendResult(sendDeferred)
                awaitGenerationAndApprovalsIdle(
                    generationJobFlow = chatService.getGenerationJobStateFlow(convId),
                    isPausedFlow = escalationCoordinator.isPausedFlow(convId),
                )
                if (cancelRequestedTasks.contains(convId)) {
                    throw CancellationException("Task cancelled")
                }
                result
            }

            val submittedReport = taskReports[convId]
            val persistedArtifacts = currentTurnArtifacts()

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
                finalStatus = if (harvested.isBlank() && persistedArtifacts.isEmpty()) {
                    TaskSessionStatus.FAILED
                } else {
                    TaskSessionStatus.SUCCEEDED
                }
                rawSummary = harvested.ifBlank {
                    if (persistedArtifacts.isNotEmpty()) {
                        "任务已完成，结果已注册为产物。"
                    } else {
                        "任务结束但本轮未产生有效回复。"
                    }
                }
                finalArtifacts = persistedArtifacts
                suggestedMemories = emptyList()
            }

            val guardedSummary = guardRunawaySummary(convId, rawSummary)
            val parentId = session.parentConversationId ?: MAIN_BOT_CONVERSATION_ID

            // Terminal writes, ledger sync, and parent notification are serialized with cancelTask
            // under the per-task finalize mutex and run NonCancellable once the outcome is claimed.
            // If cancellation was requested first, abort into the cancellation catch instead of
            // ever emitting a success notification/ledger.
            withContext(NonCancellable) {
                finalizeMutexFor(convId).withLock {
                    if (cancelRequestedTasks.contains(convId) ||
                        activeJobs[convId]?.turnToken != turnToken
                    ) {
                        throw CancellationException("Task cancelled before finalization")
                    }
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

                    if (shouldNotifyParent && !isTaskBeingAwaitedByParent(parentId, convId)) {
                        notifyParentCompletion(
                            session = session,
                            finalStatus = finalStatus,
                            summary = guardedSummary,
                            artifacts = finalArtifacts,
                            suggestedMemories = suggestedMemories,
                        )
                    }
                }
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                // Stop and await the independent ChatService generation BEFORE marking
                // CANCELLED and before runTaskTurn.finally closes the scratch shell, so no
                // tool/artifact export is interrupted by shell deletion and no generation keeps
                // writing messages after the task row becomes terminal.
                stopGeneration()
                // Preserve any artifacts already submitted in this turn's report before cleanup.
                runCatching {
                    taskReports[convId]?.artifacts
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { taskArtifactRepo.saveAll(it) }
                }
                escalationCoordinator.cancelAllForTask(convId, "cancelled")
                finalizeMutexFor(convId).withLock {
                    // A detached/timed-out old worker or one superseded by a resumed turn must
                    // never overwrite the newer turn's row or ledger.
                    if (activeJobs[convId]?.turnToken != turnToken) return@withLock
                    val existing = runCatching { taskSessionRepo.getById(convId) }.getOrNull()
                    val naturalTerminal = existing?.status?.let { it.isTerminal && it != TaskSessionStatus.CANCELLED } == true
                    if (!naturalTerminal) {
                        if (existing?.status != TaskSessionStatus.CANCELLED) {
                            taskSessionRepo.markFinished(convId, TaskSessionStatus.CANCELLED, "Task cancelled.")
                        }
                        val ledgerId = ledgerIds.remove(convId)
                            ?: existing?.agentRunId
                            ?: session.agentRunId
                        ledgerId?.takeIf { it.isNotBlank() }?.let {
                            agentRunRepo.markTerminal(it, AgentRunStatus.cancelled, "cancelled")
                        }
                    }
                }
            }
            throw ce
        } catch (t: Throwable) {
            logSafe { Log.w(ENGINE_TAG, "Task execution failed for $convId", t) }
            val errorText = "${t::class.simpleName}: ${t.message.orEmpty()}"
            withContext(NonCancellable) {
                stopGeneration()
                finalizeMutexFor(convId).withLock {
                    if (activeJobs[convId]?.turnToken != turnToken) return@withLock
                    if (cancelRequestedTasks.contains(convId)) {
                        val existing = runCatching { taskSessionRepo.getById(convId) }.getOrNull()
                        if (existing == null || !existing.status.isTerminal) {
                            taskSessionRepo.markFinished(convId, TaskSessionStatus.CANCELLED, "Task cancelled.")
                        }
                        ledgerIds.remove(convId)?.let {
                            agentRunRepo.markTerminal(it, AgentRunStatus.cancelled, "cancelled")
                        }
                    } else {
                        taskSessionRepo.markFinished(convId, TaskSessionStatus.FAILED, errorText)
                        ledgerIds.remove(convId)?.let {
                            agentRunRepo.markTerminal(it, AgentRunStatus.failed, errorText)
                        }
                        val parentId = session.parentConversationId ?: MAIN_BOT_CONVERSATION_ID
                        if (shouldNotifyParent && !isTaskBeingAwaitedByParent(parentId, convId)) {
                            notifyParentCompletion(
                                session = session,
                                finalStatus = TaskSessionStatus.FAILED,
                                summary = errorText,
                                artifacts = runCatching { currentTurnArtifacts() }.getOrDefault(emptyList()),
                                suggestedMemories = emptyList(),
                            )
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { heartbeatJob.cancelAndJoin() }
            }
            // Serialize progress writes and persist the newest progress snapshot after the
            // collector has stopped, so concurrent per-step DB writes can neither reorder nor
            // overwrite progress with a stale value. MUST run inside NonCancellable: when the
            // turn was cancelled, a plain cancelAndJoin() would immediately throw and leave the
            // collector running while the final snapshot races it.
            flushTaskProgressOnTurnEnd(progressJob, pendingProgress) { finalProgress ->
                runCatching {
                    taskSessionRepo.updateProgress(
                        convId,
                        finalProgress.first,
                        finalProgress.second,
                        finalProgress.third,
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
                enqueueParentTaskEvent(
                    TaskParentEventEnqueueRequest(
                        conversationId = parentId,
                        text = eventMessage,
                        telegramChatId = deliveryTarget?.first,
                        replyToMessageId = deliveryTarget?.second,
                        sourceTaskId = session.conversationId,
                        deliveredArtifactIds = artifacts.map { it.id }.toSet(),
                    )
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
            if (escalation.canParentAnswer) {
                append(
                    "如果你能根据长期笔记或近期上下文直接确认答案，请调用 " +
                        "`task_answer(task_id=\"$taskConversationId\", escalation_id=\"${escalation.id}\", answer=\"...\")` 立即恢复任务；" +
                        "否则请简明转问用户或等待用户在卡片上回复。"
                )
            } else {
                append(
                    "该澄清要求用户本人直接确认（can_parent_answer=false），主 Bot 不能代为回答；" +
                        "请告知用户点击任务卡片或通过 `task_steer` 提供答案，子任务会保持挂起等待。"
                )
            }
        }
        enqueueTaskEventToParent(
            parentConversationId = parentConversationId,
            taskConversationId = taskConversationId,
            prompt = prompt,
        )
    }

    private suspend fun notifyParentCapabilityRequest(
        parentConversationId: Uuid,
        taskConversationId: Uuid,
        taskTitle: String,
        escalation: PendingTaskEscalation,
    ) {
        if (isHeadlessSafe(parentConversationId)) return
        val packLabel = escalation.requestedPack?.wire ?: "unknown"
        val prompt = buildString {
            appendLine("[系统事件 · 子任务申请能力授权]")
            appendLine("任务：$taskTitle（ID: $taskConversationId）")
            appendLine("申请能力包：$packLabel")
            if (escalation.blockingReason.isNotBlank()) appendLine("原因：${escalation.blockingReason}")
            escalation.targetScope?.takeIf { it.isNotBlank() }?.let { appendLine("作用范围：$it") }
            appendLine()
            append("子任务已挂起，等待用户在任务卡片或 Telegram 审批卡片上授权/拒绝。Main Bot 无法代替用户授权。")
        }
        enqueueTaskEventToParent(
            parentConversationId = parentConversationId,
            taskConversationId = taskConversationId,
            prompt = prompt,
        )
    }

    private suspend fun enqueueTaskEventToParent(
        parentConversationId: Uuid,
        taskConversationId: Uuid,
        prompt: String,
    ) {
        val deliveryTarget = deliveryTargetsByTask[taskConversationId]
        val mutex = parentDeliveryMutexes.computeIfAbsent(parentConversationId) { Mutex() }
        mutex.withLock {
            runCatching {
                if (escalationCoordinator.getPending(taskConversationId) != null) {
                    enqueueParentTaskEvent(
                        TaskParentEventEnqueueRequest(
                            conversationId = parentConversationId,
                            text = prompt,
                            telegramChatId = deliveryTarget?.first,
                            replyToMessageId = deliveryTarget?.second,
                            sourceTaskId = taskConversationId,
                        )
                    )
                }
            }.onFailure { err ->
                logSafe { Log.w(ENGINE_TAG, "Failed to route task event to parent $parentConversationId", err) }
            }
        }
    }

    private fun enqueueParentTaskEvent(request: TaskParentEventEnqueueRequest) {
        val testSink = parentEventEnqueuerForTest
        if (testSink != null) {
            testSink(request)
            return
        }
        chatService.enqueueTaskEvent(
            conversationId = request.conversationId,
            text = request.text,
            origin = ChatService.TurnOrigin.TASK,
            telegramChatId = request.telegramChatId,
            replyToMessageId = request.replyToMessageId,
            sourceTaskId = request.sourceTaskId,
            deliveredArtifactIds = request.deliveredArtifactIds,
        )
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
        shouldSuppressTaskParentEvent(conversationId)

    /** Recursion guard keeps the broader browser-headless definition (any headless parent). */
    private fun isHeadlessDispatchParent(conversationId: Uuid): Boolean =
        runCatching { HeadlessConversations.isHeadless(conversationId) }.getOrDefault(false)

    companion object {
        const val MAX_CONCURRENT_TASKS = 12
        const val MAX_TASK_TRIPS = 0
        const val DEFAULT_TIMEOUT_SECONDS = 0
        const val MIN_TIMEOUT_SECONDS = 0
        const val MAX_TIMEOUT_SECONDS = 0
        const val PARENT_IDLE_WAIT_MS = 5 * 60_000L
        const val DEFAULT_CONTEXT_TURNS = 1
        const val MAX_CONTEXT_TURNS = 8
        const val CONTINUOUS_SESSION_GAP_MS = 20L * 60L * 1000L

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
                    AgentWorkspace.taskReportsDir()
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

        internal data class ParentRequest(
            val text: String,
            val attachments: List<UIMessagePart>,
            val includedTurns: Int = 1,
            val continuousSessionTurns: Int = 1,
            val continuousSessionSpanMinutes: Long = 0L,
            val hasOmittedContinuousHistory: Boolean = false,
        )

        private data class ConversationTurn(
            val userMsg: UIMessage,
            val userText: String,
            val userAttachments: List<UIMessagePart>,
            val assistantMsgs: MutableList<Pair<UIMessage, String>> = mutableListOf(),
        )

        private fun UIMessagePart.isTaskAttachment() =
            this is UIMessagePart.Image || this is UIMessagePart.Document ||
                this is UIMessagePart.Video || this is UIMessagePart.Audio

        private fun isInternalParentEvent(text: String): Boolean =
            text.startsWith("[Task Completed]") ||
                text.startsWith("[系统事件 ·") ||
                text.startsWith("[定时任务")

        /**
         * Extracts the verbatim triggering user conversation window from the parent session:
         * - Defaults to [turns] = 1 (ONLY the current triggering user turn + its attachments).
         * - When [turns] > 1, prepends up to `turns - 1` preceding user/assistant exchanges within
         *   a scaled character budget while never clipping the triggering user request.
         * - Computes whether the parent conversation is an ongoing continuous multi-turn session
         *   using inter-turn time intervals (<= [continuousGapMillis]) so the worker can be advised
         *   to proactively query the parent conversation via `conversation_history` if needed.
         */
        internal fun extractParentVerbatimContext(
            messages: List<UIMessage>,
            maxChars: Int = 4_000,
            turns: Int = DEFAULT_CONTEXT_TURNS,
            continuousGapMillis: Long = CONTINUOUS_SESSION_GAP_MS,
            timeZone: TimeZone = TimeZone.currentSystemDefault(),
        ): ParentRequest? {
            val conversationTurns = mutableListOf<ConversationTurn>()
            for (msg in messages) {
                if (msg.isSynthetic) continue
                val text = msg.parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                    .trim()
                when (msg.role) {
                    MessageRole.USER -> {
                        if (isInternalParentEvent(text)) continue
                        val attachments = msg.parts.filter { it.isTaskAttachment() }
                        if (text.isEmpty() && attachments.isEmpty()) continue
                        conversationTurns += ConversationTurn(
                            userMsg = msg,
                            userText = text,
                            userAttachments = attachments,
                        )
                    }
                    MessageRole.ASSISTANT -> {
                        if (text.isEmpty()) continue
                        conversationTurns.lastOrNull()?.assistantMsgs?.add(msg to text)
                    }
                    else -> Unit
                }
            }
            if (conversationTurns.isEmpty()) return null

            val latestTurn = conversationTurns.last()
            val latestUserMs = latestTurn.userMsg.createdAt.toInstant(timeZone).toEpochMilliseconds()
            var continuousTurns = 1
            var earliestContinuousMs = latestUserMs
            for (i in conversationTurns.lastIndex downTo 1) {
                val currMs = conversationTurns[i].userMsg.createdAt.toInstant(timeZone).toEpochMilliseconds()
                val prevTurn = conversationTurns[i - 1]
                val prevEndTime = prevTurn.assistantMsgs.lastOrNull()?.first?.let { it.finishedAt ?: it.createdAt }
                    ?: prevTurn.userMsg.createdAt
                val prevEndMs = prevEndTime.toInstant(timeZone).toEpochMilliseconds()
                val gapMs = currMs - prevEndMs
                if (gapMs in 0L..continuousGapMillis) {
                    continuousTurns++
                    val prevStartMs = prevTurn.userMsg.createdAt.toInstant(timeZone).toEpochMilliseconds()
                    if (prevStartMs < earliestContinuousMs) {
                        earliestContinuousMs = prevStartMs
                    }
                } else {
                    break
                }
            }
            val spanMinutes = ((latestUserMs - earliestContinuousMs).coerceAtLeast(0L) + 30_000L) / 60_000L

            val requestedTurns = turns.coerceIn(1, MAX_CONTEXT_TURNS)
            val triggerText = latestTurn.userText.ifEmpty { "[User attachments]" }
            val effectiveMaxChars = if (requestedTurns <= 1) {
                maxChars
            } else {
                maxOf(maxChars, (maxChars + (requestedTurns - 1) * 2_000).coerceAtMost(16_000))
            }

            if (requestedTurns == 1 || latestTurn.userText.isEmpty() || latestTurn.userText.length >= effectiveMaxChars) {
                return ParentRequest(
                    text = triggerText,
                    attachments = latestTurn.userAttachments,
                    includedTurns = 1,
                    continuousSessionTurns = continuousTurns,
                    continuousSessionSpanMinutes = spanMinutes,
                    hasOmittedContinuousHistory = continuousTurns > 1,
                )
            }

            val history = ArrayDeque<String>()
            history.addFirst("[User]\n${latestTurn.userText}")
            var includedTurns = 1
            var usedChars = history.first().length

            val minTurnIndex = (conversationTurns.size - requestedTurns).coerceAtLeast(0)
            for (i in conversationTurns.lastIndex - 1 downTo minTurnIndex) {
                val turn = conversationTurns[i]
                val assistantText = turn.assistantMsgs.lastOrNull()?.second.orEmpty()
                val userBlock = turn.userText.takeIf { it.isNotEmpty() }?.let { "[User]\n$it" }
                val assistantBlock = assistantText.takeIf { it.isNotEmpty() }?.let { "[Assistant]\n$it" }

                var addedForTurn = false
                if (assistantBlock != null) {
                    val delta = assistantBlock.length + 2
                    if (usedChars + delta > effectiveMaxChars) break
                    history.addFirst(assistantBlock)
                    usedChars += delta
                }
                if (userBlock != null) {
                    val delta = userBlock.length + 2
                    if (usedChars + delta > effectiveMaxChars) break
                    history.addFirst(userBlock)
                    usedChars += delta
                    addedForTurn = true
                }
                if (addedForTurn) includedTurns++
            }

            return ParentRequest(
                text = if (history.size > 1) history.joinToString("\n\n") else triggerText,
                attachments = latestTurn.userAttachments,
                includedTurns = includedTurns,
                continuousSessionTurns = continuousTurns,
                continuousSessionSpanMinutes = spanMinutes,
                hasOmittedContinuousHistory = continuousTurns > includedTurns,
            )
        }

        internal fun buildContinuousSessionNotice(parentRequest: ParentRequest): String? {
            if (parentRequest.continuousSessionTurns < 2) return null
            val windowText = if (parentRequest.continuousSessionSpanMinutes <= 1L) {
                "the last minute"
            } else {
                "the last ~${parentRequest.continuousSessionSpanMinutes} minutes"
            }
            val turnDetail = if (parentRequest.hasOmittedContinuousHistory) {
                "This task was dispatched during a continuous multi-turn conversation " +
                    "(${parentRequest.continuousSessionTurns} consecutive turns within $windowText; " +
                    "only the latest ${parentRequest.includedTurns} turn(s) were forwarded above)."
            } else {
                "This task was dispatched during a continuous multi-turn conversation " +
                    "(${parentRequest.continuousSessionTurns} consecutive turns within $windowText)."
            }
            return "$turnDetail If context seems incomplete, ambiguous, or potentially mistaken, " +
                "proactively call `conversation_history(conversation_id=\"parent\", mode=\"recent\")` " +
                "to inspect the Main Bot's conversation context before guessing."
        }

        /**
         * Formats the clean completion event sent to the parent conversation.
         * Emits lightweight artifact metadata by default, and directly embeds readable text
         * content ONLY for non-binary artifacts explicitly flagged `exposeToParent = true`.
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
            appendLine()
            appendLine("summary:")
            appendLine(summary.trim())

            if (artifacts.isNotEmpty()) {
                appendLine()
                appendLine("artifacts (embed user-facing deliverables with <artifact id=\"...\" />; exposed readable contents are included below):")
                val budget = ArtifactContentBudget()
                artifacts.forEach { artifact ->
                    val location = artifact.uriOrPath?.takeIf { it.isNotBlank() }?.let { " | location=$it" }.orEmpty()
                    val desc = artifact.description.trim().replace(Regex("""\s+"""), " ")
                    val exposedFlag = if (isExposedReadableArtifact(artifact)) " | exposed_to_parent=true" else ""
                    appendLine("- id=${artifact.id} | type=${artifact.type.wire} | title=${artifact.title} | description=$desc$location$exposedFlag")
                    budget.take(artifact)?.let { body ->
                        appendLine("<artifact_content id=\"${artifact.id}\" title=\"${artifact.title}\">")
                        appendLine(body)
                        appendLine("</artifact_content>")
                    }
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

/**
 * Awaits the send-message handle while preserving coroutine cancellation semantics: a
 * non-cancellation failure maps to `null` (existing best-effort handling), but
 * [CancellationException] must propagate so cancelling a task cannot fall through to the
 * terminal-success harvesting path.
 */
internal suspend fun awaitTaskSendResult(deferred: Deferred<SendMessageResult>): SendMessageResult? =
    try {
        deferred.await()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        logSafe { Log.w(ENGINE_TAG, "Task sendMessage failed before completion", t) }
        null
    }

/**
 * Persists one conflated task progress update while refreshing the linked agent_runs heartbeat
 * at a bounded rate. Failures are best-effort so a ledger hiccup never aborts the task turn.
 */
internal suspend fun persistTaskProgressUpdate(
    taskSessionRepo: TaskSessionRepository,
    agentRunRepo: AgentRunRepository,
    conversationId: Uuid,
    ledgerId: String?,
    heartbeatThrottle: HeartbeatThrottle,
    steps: Int,
    tokensIn: Long,
    tokensOut: Long,
) {
    if (heartbeatThrottle.shouldBeat() && ledgerId != null) {
        runCatching { agentRunRepo.heartbeat(ledgerId) }
    }
    runCatching { taskSessionRepo.updateProgress(conversationId, steps, tokensIn, tokensOut) }
}

/**
 * Cancels the progress collector and awaits its termination inside [NonCancellable] before
 * writing the final snapshot. Without NonCancellable, a cancelled caller's `cancelAndJoin()`
 * throws immediately and the final write races an in-flight stale collector write.
 */
internal suspend fun flushTaskProgressOnTurnEnd(
    progressJob: Job,
    pendingProgress: StateFlow<Triple<Int, Long, Long>?>,
    persistFinal: suspend (Triple<Int, Long, Long>) -> Unit,
) {
    withContext(NonCancellable) {
        runCatching { progressJob.cancelAndJoin() }
        pendingProgress.value?.let { finalProgress ->
            runCatching { persistFinal(finalProgress) }
        }
    }
}

/**
 * Parent-session events (task completion/clarification/capability) are suppressed only for
 * truly no-UI headless sessions (`mark()` / auto-approve). Browser-headless tokens (Telegram or
 * browser routing on a shared MAIN_BOT) still have an approval/chat channel and MUST receive
 * parent events through the normal queue.
 */
internal fun shouldSuppressTaskParentEvent(conversationId: Uuid): Boolean =
    runCatching { HeadlessConversations.shouldAutoApprove(conversationId) }.getOrDefault(false)

private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
