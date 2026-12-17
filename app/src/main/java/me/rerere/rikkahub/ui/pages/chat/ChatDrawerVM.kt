package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.PendingTaskEscalation
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskEscalationCoordinator
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionEngine
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.mainMemoryOwner
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import java.time.LocalDate
import java.time.ZoneId
import kotlin.uuid.Uuid

class ChatDrawerVM(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val folderRepo: FolderRepository,
    private val chatService: ChatService,
    private val taskSessionRepo: TaskSessionRepository,
    private val escalationCoordinator: TaskEscalationCoordinator,
    private val taskSessionEngine: TaskSessionEngine,
    private val memoryRepo: MemoryRepository,
    private val scheduledJobRepo: ScheduledJobRepository,
    private val cronJobScheduler: CronJobScheduler,
    private val workflowRepo: WorkflowRepository,
    private val workspaceRepo: WorkspaceRepository,
    private val toolApprovalPrefs: ToolApprovalPreferences,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val assistantIdFlow = settingsStore.settingsFlow
        .map { it.assistantId }
        .distinctUntilChanged()

    private val _selectedFolderId = MutableStateFlow<Uuid?>(null)
    val selectedFolderId: StateFlow<Uuid?> = _selectedFolderId.asStateFlow()

    private val _conversationToRename = MutableStateFlow<Conversation?>(null)
    val conversationToRename: StateFlow<Conversation?> = _conversationToRename.asStateFlow()

    // --- Bot Command Center live flows ---

    val activeTasks: StateFlow<List<TaskSession>> = taskSessionRepo.observeActiveTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allTasks: StateFlow<List<TaskSession>> = taskSessionRepo.observeTasks(limit = 120)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val scratchpads: StateFlow<List<TaskSession>> = taskSessionRepo.observeScratchpads(limit = 40)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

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

    // --- Legacy folder & conversation flows (retained for Scratchpad & rename compatibility) ---

    val folders: StateFlow<List<Folder>> = assistantIdFlow
        .flatMapLatest { folderRepo.getFoldersOfAssistant(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val conversations: Flow<PagingData<ConversationListItem>> =
        combine(assistantIdFlow, _selectedFolderId) { assistantId, folderId ->
            assistantId to folderId
        }
            .flatMapLatest { (assistantId, folderId) ->
                if (folderId == null) {
                    conversationRepo.getUnfiledConversationsOfAssistantPaging(assistantId)
                } else {
                    conversationRepo.getConversationsOfFolderPaging(folderId)
                }
            }
            .map { pagingData ->
                pagingData
                    .map { ConversationListItem.Item(it) }
                    .insertSeparators<ConversationListItem.Item, ConversationListItem> { before, after ->
                        when {
                            before == null && after is ConversationListItem.Item -> {
                                if (after.conversation.isPinned) {
                                    ConversationListItem.PinnedHeader
                                } else {
                                    val afterDate = after.conversation.updateAt
                                        .atZone(ZoneId.systemDefault())
                                        .toLocalDate()
                                    ConversationListItem.DateHeader(
                                        date = afterDate,
                                        label = getDateLabel(afterDate),
                                    )
                                }
                            }

                            before is ConversationListItem.Item && after is ConversationListItem.Item -> {
                                if (before.conversation.isPinned && !after.conversation.isPinned) {
                                    val afterDate = after.conversation.updateAt
                                        .atZone(ZoneId.systemDefault())
                                        .toLocalDate()
                                    ConversationListItem.DateHeader(
                                        date = afterDate,
                                        label = getDateLabel(afterDate),
                                    )
                                } else if (!after.conversation.isPinned) {
                                    val beforeDate = before.conversation.updateAt
                                        .atZone(ZoneId.systemDefault())
                                        .toLocalDate()
                                    val afterDate = after.conversation.updateAt
                                        .atZone(ZoneId.systemDefault())
                                        .toLocalDate()

                                    if (beforeDate != afterDate) {
                                        ConversationListItem.DateHeader(
                                            date = afterDate,
                                            label = getDateLabel(afterDate),
                                        )
                                    } else {
                                        null
                                    }
                                } else {
                                    null
                                }
                            }

                            else -> null
                        }
                    }
            }
            .cachedIn(viewModelScope)

    val scrollIndex: Int get() = savedStateHandle["scrollIndex"] ?: 0
    val scrollOffset: Int get() = savedStateHandle["scrollOffset"] ?: 0

    init {
        viewModelScope.launch {
            assistantIdFlow.collect {
                _selectedFolderId.value = null
            }
        }
    }

    fun createScratchpad(
        defaultTitle: String = "Temporary Chat",
        onCreated: (Uuid) -> Unit,
    ) {
        viewModelScope.launch {
            val assistantId = assistantIdFlow.first()
            val newId = Uuid.random()
            val now = System.currentTimeMillis()
            val conv = Conversation.ofId(
                id = newId,
                assistantId = assistantId,
                newConversation = true,
            ).copy(title = defaultTitle)
            conversationRepo.insertConversation(conv)
            taskSessionRepo.upsert(
                TaskSession(
                    conversationId = newId,
                    parentConversationId = MAIN_BOT_CONVERSATION_ID,
                    agentRunId = null,
                    sessionKind = SessionKind.SCRATCHPAD,
                    triggerSource = TaskTriggerSource.USER_DISPATCH,
                    title = defaultTitle,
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
            conversationRepo.getConversationById(conversationId)?.let {
                conversationRepo.deleteConversation(it)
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

    fun saveScrollPosition(index: Int, offset: Int) {
        savedStateHandle["scrollIndex"] = index
        savedStateHandle["scrollOffset"] = offset
    }

    fun selectFolder(folderId: Uuid?) {
        _selectedFolderId.value = folderId
    }

    fun createFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val assistantId = assistantIdFlow.first()
            folderRepo.createFolder(assistantId, trimmed)
        }
    }

    fun renameFolder(folderId: Uuid, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            folderRepo.renameFolder(folderId, trimmed)
        }
    }

    fun deleteFolder(folderId: Uuid): Boolean {
        if (chatService.hasGeneratingConversationInFolder(folderId)) {
            return false
        }
        viewModelScope.launch {
            chatService.deleteFolder(folderId)
            if (_selectedFolderId.value == folderId) {
                _selectedFolderId.value = null
            }
        }
        return true
    }

    fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        viewModelScope.launch {
            chatService.moveConversationToFolder(conversationId, folderId)
        }
    }

    fun requestRenameConversation(conversation: Conversation) {
        _conversationToRename.value = conversation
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

    private fun getDateLabel(date: LocalDate): String {
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        return when (date) {
            today -> context.getString(R.string.chat_page_today)
            yesterday -> context.getString(R.string.chat_page_yesterday)
            else -> date.toLocalString(date.year != today.year)
        }
    }
}
