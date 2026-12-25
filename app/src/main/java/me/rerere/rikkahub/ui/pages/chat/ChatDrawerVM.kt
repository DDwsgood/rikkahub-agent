package me.rerere.rikkahub.ui.pages.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskInteraction
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionEngine
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.mainMemoryOwner
import me.rerere.rikkahub.data.repository.RecentArtifactMeta
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.ui.components.richtext.isRootfsVirtualPath
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import java.io.File
import kotlin.uuid.Uuid

class ChatDrawerVM(
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
    private val taskSessionRepo: TaskSessionRepository,
    private val taskArtifactRepo: TaskArtifactRepository,
    private val escalationCoordinator: TaskEscalationCoordinator,
    private val taskSessionEngine: TaskSessionEngine,
    private val memoryRepo: MemoryRepository,
    private val scheduledJobRepo: ScheduledJobRepository,
    private val cronJobScheduler: CronJobScheduler,
    private val workflowRepo: WorkflowRepository,
    private val workspaceRepo: WorkspaceRepository,
    private val toolApprovalPrefs: ToolApprovalPreferences,
) : ViewModel() {

    private val _conversationToRename = MutableStateFlow<Conversation?>(null)
    val conversationToRename: StateFlow<Conversation?> = _conversationToRename.asStateFlow()

    // --- Bot Command Center live flows ---

    val activeTasks: StateFlow<List<TaskSession>> = taskSessionRepo.observeActiveTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allTasks: StateFlow<List<TaskSession>> = taskSessionRepo.observeTasks(limit = 120)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val scratchpads: StateFlow<List<TaskSession>> = taskSessionRepo.observeScratchpads(limit = 40)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val artifactRefreshTick = MutableStateFlow(0L)

    val recentArtifacts: StateFlow<List<TaskArtifact>> = combine(
        taskArtifactRepo.observeRecentMetaWithContentFlag(limit = 80),
        artifactRefreshTick,
    ) { items, _ -> items }
        .map { items ->
            withContext(Dispatchers.IO) {
                filterExistingArtifacts(items)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun refreshArtifactAvailability() {
        artifactRefreshTick.value += 1L
    }

    fun deleteArtifact(artifact: TaskArtifact) {
        viewModelScope.launch {
            taskArtifactRepo.deleteById(artifact)
        }
    }

    private suspend fun filterExistingArtifacts(items: List<RecentArtifactMeta>): List<TaskArtifact> {
        if (items.isEmpty()) return emptyList()
        var cachedWorkspaceId: String? = null
        var workspaceChecked = false
        suspend fun resolveWorkspaceId(): String? {
            if (workspaceChecked) return cachedWorkspaceId
            workspaceChecked = true
            val configured = runCatching {
                settingsStore.settingsFlow.value.assistants
                    .firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
                    ?.workspaceId
                    ?.toString()
            }.getOrNull()
            cachedWorkspaceId = when {
                !configured.isNullOrBlank() && workspaceRepo.getById(configured) != null -> configured
                else -> {
                    val all = runCatching { workspaceRepo.getAll() }.getOrDefault(emptyList())
                    all.firstOrNull { it.shellStatus == WorkspaceShellStatus.READY.name }?.id
                        ?: all.firstOrNull()?.id
                }
            }
            return cachedWorkspaceId
        }
        return items.mapNotNull { entry ->
            val artifact = entry.artifact
            if (artifact.type == ArtifactType.URL || entry.hasInlineContent) {
                return@mapNotNull artifact
            }
            val rawPath = artifact.uriOrPath?.trim().orEmpty()
            if (rawPath.isEmpty()) return@mapNotNull null
            if (rawPath.startsWith("http://", ignoreCase = true) ||
                rawPath.startsWith("https://", ignoreCase = true) ||
                rawPath.startsWith("content://", ignoreCase = true)
            ) {
                return@mapNotNull artifact
            }
            val exists = if (isRootfsVirtualPath(rawPath)) {
                val wsId = resolveWorkspaceId()
                wsId != null && runCatching { workspaceRepo.rootfsFileSize(wsId, rawPath) >= 0L }.getOrDefault(false)
            } else {
                val hostPath = if (rawPath.startsWith("file://", ignoreCase = true)) {
                    runCatching { android.net.Uri.parse(rawPath).path }.getOrNull().orEmpty()
                } else {
                    rawPath
                }
                hostPath.isNotEmpty() && File(hostPath).isFile
            }
            if (exists) artifact else null
        }
    }

    val artifactCountByTask: StateFlow<Map<Uuid, Int>> = taskArtifactRepo.observeCountsByTask()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val taskChanges: StateFlow<Long> = taskSessionEngine.taskChanges

    val pendingEscalations: StateFlow<Map<Uuid, PendingTaskEscalation>> =
        escalationCoordinator.pendingEscalations

    val scheduledJobs: StateFlow<List<ScheduledJobEntity>> = scheduledJobRepo.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val workflows: StateFlow<List<WorkflowRepository.Loaded>> = workflowRepo.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val globalMemoryCount: StateFlow<Int> = settingsStore.settingsFlow
        .map { it.mainMemoryOwner() }.distinctUntilChanged()
        .flatMapLatest { memoryRepo.getMemoriesOfAssistantFlow(it) }
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val workspaces: StateFlow<List<WorkspaceEntity>> = workspaceRepo.listFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val permissionMode: StateFlow<ChatPermissionMode> = toolApprovalPrefs.permissionModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ChatPermissionMode.AUTO_REVIEW)

    fun isTaskSteerable(task: TaskSession): Boolean =
        taskSessionEngine.interactionFor(task, hasMessages = true) == TaskInteraction.Steer

    fun steerTask(
        conversationId: Uuid,
        message: String,
        onComplete: (Boolean) -> Unit = {},
    ) {
        viewModelScope.launch {
            val sent = taskSessionEngine.steerTask(conversationId, message)
            onComplete(sent)
        }
    }

    fun createScratchpad(
        onCreated: (Uuid) -> Unit,
    ) {
        viewModelScope.launch {
            // Single Bot: scratchpads start with an empty title and derive it directly
            // from the user's first message with zero LLM cost (see ChatService).
            val assistantId = DEFAULT_ASSISTANT_ID
            val newId = Uuid.random()
            val now = System.currentTimeMillis()
            val conv = Conversation.ofId(
                id = newId,
                assistantId = assistantId,
                newConversation = true,
            ).copy(title = "")
            conversationRepo.insertConversation(conv)
            taskSessionRepo.upsert(
                TaskSession(
                    conversationId = newId,
                    parentConversationId = MAIN_BOT_CONVERSATION_ID,
                    agentRunId = null,
                    sessionKind = SessionKind.SCRATCHPAD,
                    triggerSource = TaskTriggerSource.USER_DISPATCH,
                    title = "",
                    modelTier = ModelTier.BALANCED,
                    resolvedModelId = null,
                    grantedPacks = emptySet(),
                    presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
                    status = TaskSessionStatus.RUNNING,
                    createdAtMs = now,
                    updatedAtMs = now,
                ),
            )
            onCreated(newId)
        }
    }

    fun cancelTask(conversationId: Uuid) {
        viewModelScope.launch {
            taskSessionEngine.cancelTask(conversationId)
        }
    }

    fun deleteTaskSession(conversationId: Uuid) {
        viewModelScope.launch {
            taskSessionEngine.cancelTask(conversationId)
            taskSessionRepo.delete(conversationId)
            // Always clean artifacts even when no ConversationEntity row exists
            // (e.g. direct-mode cron tasks), otherwise they become orphans.
            taskArtifactRepo.deleteForTask(conversationId)
            conversationRepo.getConversationById(conversationId)?.let {
                conversationRepo.deleteConversation(it)
            }
        }
    }

    fun clearCancelledTasks(tasks: List<TaskSession>) {
        val targets = tasks.filter { it.status == TaskSessionStatus.CANCELLED }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            targets.forEach { task ->
                taskSessionRepo.delete(task.conversationId)
                taskArtifactRepo.deleteForTask(task.conversationId)
                conversationRepo.getConversationById(task.conversationId)?.let {
                    conversationRepo.deleteConversation(it)
                }
            }
        }
    }

    fun toggleScheduledJob(
        job: ScheduledJobEntity,
        enabled: Boolean,
        onError: ((Throwable) -> Unit)? = null,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                cronJobScheduler.setEnabled(job.id, enabled)
            }.onFailure { err ->
                onError?.invoke(err)
            }
        }
    }

    fun toggleWorkflow(loaded: WorkflowRepository.Loaded, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                workflowRepo.setEnabled(loaded.entity.id, enabled)
            }
        }
    }

    fun requestRenameConversation(conversation: Conversation) {
        _conversationToRename.value = conversation
    }

    fun requestRenameTaskSession(task: TaskSession) {
        viewModelScope.launch {
            val conv = conversationRepo.getConversationById(task.conversationId)
                ?: Conversation.ofId(id = task.conversationId, assistantId = DEFAULT_ASSISTANT_ID)
                    .copy(title = task.title)
            _conversationToRename.value = conv
        }
    }

    fun dismissRenameConversation() {
        _conversationToRename.value = null
    }

    fun renameConversation(conversationId: Uuid, title: String) {
        val trimmed = title.trim()
        _conversationToRename.value = null
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            chatService.renameConversation(conversationId, trimmed)
        }
    }
}
