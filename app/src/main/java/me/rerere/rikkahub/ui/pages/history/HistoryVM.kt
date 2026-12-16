package me.rerere.rikkahub.ui.pages.history

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "HistoryVM"

enum class HistoryFilter(val wire: String) {
    ALL("all"),
    CURRENT_ASSISTANT("current"),
    SCRATCHPADS("scratchpad"),
    TASKS("task");

    companion object {
        fun fromWire(value: String?): HistoryFilter =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) } ?: ALL
    }
}

class HistoryVM(
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val taskSessionRepo: TaskSessionRepository,
    private val folderRepo: FolderRepository,
    private val appScope: AppScope,
) : ViewModel() {
    val assistant = settingsStore.settingsFlow
        .map { it.getCurrentAssistant() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _filter = MutableStateFlow(HistoryFilter.ALL)
    val filter: StateFlow<HistoryFilter> = _filter.asStateFlow()

    private val _selectedFolderId = MutableStateFlow<Uuid?>(null)
    val selectedFolderId: StateFlow<Uuid?> = _selectedFolderId.asStateFlow()

    /** Soft-delete buffer during the Snackbar Undo window so DB rows, SCRATCHPAD privacy tags,
     *  TaskArtifacts, and staged files are NEVER destroyed until Undo expires. */
    private val _pendingDeleteIds = MutableStateFlow<Set<Uuid>>(emptySet())
    private val stagedDeletes = ConcurrentHashMap<Uuid, Conversation>()

    val sessionKindByConvId: StateFlow<Map<Uuid, SessionKind>> = combine(
        taskSessionRepo.observeTasks(limit = 500),
        taskSessionRepo.observeScratchpads(limit = 500),
    ) { tasks, scratchpads ->
        buildMap {
            put(MAIN_BOT_CONVERSATION_ID, SessionKind.MAIN_BOT)
            tasks.forEach { put(it.conversationId, SessionKind.TASK) }
            scratchpads.forEach { put(it.conversationId, SessionKind.SCRATCHPAD) }
        }
    }.catch {
        Log.e(TAG, "Error observing session kinds: ${it.message}")
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val folders: StateFlow<List<Folder>> = folderRepo.getAllFolders()
        .catch { Log.e(TAG, "Error observing folders: ${it.message}") }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun setFilter(filter: HistoryFilter) {
        _filter.value = filter
        if (filter == HistoryFilter.SCRATCHPADS || filter == HistoryFilter.TASKS) {
            _selectedFolderId.value = null
        }
    }

    fun selectFolder(folderId: Uuid?) {
        _selectedFolderId.value = folderId
        if (folderId != null && (_filter.value == HistoryFilter.SCRATCHPADS || _filter.value == HistoryFilter.TASKS)) {
            _filter.value = HistoryFilter.ALL
        }
    }

    private val baseConversations = combine(assistant, _filter) { currentAssistant, activeFilter ->
        currentAssistant to activeFilter
    }.flatMapLatest { (currentAssistant, activeFilter) ->
        if (activeFilter == HistoryFilter.CURRENT_ASSISTANT) {
            conversationRepo.getConversationsOfAssistant(currentAssistant?.id ?: Uuid.random())
        } else {
            conversationRepo.getAllConversationsLight()
        }
    }.catch {
        Log.e(TAG, "Error: ${it.message}")
    }

    val conversations: StateFlow<List<Conversation>> = combine(
        baseConversations,
        _filter,
        _selectedFolderId,
        sessionKindByConvId,
        _pendingDeleteIds,
    ) { all, activeFilter, folderId, kindMap, pendingDeletes ->
        all.asSequence()
            .filterNot { it.id in pendingDeletes }
            .filter { conv ->
                when (activeFilter) {
                    HistoryFilter.ALL, HistoryFilter.CURRENT_ASSISTANT -> true
                    HistoryFilter.SCRATCHPADS -> kindMap[conv.id] == SessionKind.SCRATCHPAD
                    HistoryFilter.TASKS -> kindMap[conv.id] == SessionKind.TASK
                }
            }
            .filter { conv ->
                folderId == null || conv.folderId == folderId
            }
            .toList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Stage a conversation for deletion without touching DB or files until the Undo window closes. */
    fun stageDeleteConversation(conversation: Conversation) {
        stagedDeletes[conversation.id] = conversation
        _pendingDeleteIds.update { it + conversation.id }
    }

    /** Cancel a staged deletion cleanly: zero DB or file state was mutated. */
    fun undoStagedDelete(conversationId: Uuid) {
        stagedDeletes.remove(conversationId)
        _pendingDeleteIds.update { it - conversationId }
    }

    /** Commit physical deletion after the Undo window dismisses or times out. */
    fun commitStagedDelete(conversationId: Uuid) {
        val target = stagedDeletes.remove(conversationId) ?: return
        appScope.launch {
            runCatching {
                conversationRepo.deleteConversation(target)
            }.onFailure {
                Log.e(TAG, "Failed to commit staged delete for $conversationId", it)
            }
            _pendingDeleteIds.update { it - conversationId }
        }
    }

    /** Delete the exact visible filtered conversations (protecting the persistent Main Bot thread). */
    fun deleteVisibleConversations() {
        val targets = conversations.value.filter { it.id != MAIN_BOT_CONVERSATION_ID }
        if (targets.isEmpty()) return
        appScope.launch {
            targets.forEach { conv ->
                runCatching { conversationRepo.deleteConversation(conv) }
                    .onFailure { Log.e(TAG, "Failed to delete conversation ${conv.id}", it) }
            }
        }
    }

    fun createFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val targetAssistant = assistant.value ?: return
        viewModelScope.launch {
            runCatching { folderRepo.createFolder(targetAssistant.id, trimmed) }
        }
    }

    fun renameFolder(folderId: Uuid, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            runCatching { folderRepo.renameFolder(folderId, trimmed) }
        }
    }

    fun deleteFolder(folderId: Uuid) {
        if (_selectedFolderId.value == folderId) {
            _selectedFolderId.value = null
        }
        viewModelScope.launch {
            runCatching { folderRepo.deleteFolder(folderId) }
        }
    }

    fun togglePinStatus(conversationId: Uuid) {
        viewModelScope.launch {
            conversationRepo.togglePinStatus(conversationId)
        }
    }

    fun getPinnedConversations(): Flow<List<Conversation>> =
        conversationRepo.getPinnedConversations()

    override fun onCleared() {
        super.onCleared()
        // Flush any remaining staged deletions when leaving HistoryPage before Snackbar timeout.
        val remaining = stagedDeletes.keys.toList()
        remaining.forEach { id ->
            val target = stagedDeletes.remove(id) ?: return@forEach
            appScope.launch {
                runCatching { conversationRepo.deleteConversation(target) }
            }
        }
    }
}
