package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.pages.setting.bot.mainBotAssistant

enum class WorkspaceMutationAction { Create, Rename, Delete }

data class WorkspaceMutationError(
    val action: WorkspaceMutationAction,
    val message: String?,
)

class WorkspaceVM(
    private val repository: WorkspaceRepository,
    private val terminalSessionManager: WorkspaceTerminalSessionManager,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    val workspaces = repository.listFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Workspace id currently bound to the Main Bot, for delete warnings. */
    val boundMainBotWorkspaceId: StateFlow<String?> = settingsStore.settingsFlow
        .map { it.mainBotAssistant().workspaceId?.toString() }
        .stateIn(viewModelScope, SharingStarted.Lazily, null)

    private val _error = MutableStateFlow<WorkspaceMutationError?>(null)
    val error: StateFlow<WorkspaceMutationError?> = _error.asStateFlow()

    fun dismissError() {
        _error.value = null
    }

    fun hasActiveTerminals(workspace: WorkspaceEntity): Boolean =
        terminalSessionManager.hasActiveTabs(workspace.root)

    fun create(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.create(trimmed) }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    _error.value = WorkspaceMutationError(
                        action = WorkspaceMutationAction.Create,
                        message = err.message,
                    )
                }
        }
    }

    fun rename(workspace: WorkspaceEntity, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.rename(workspace.id, trimmed) }
                .onSuccess { renamed ->
                    if (!renamed) {
                        _error.value = WorkspaceMutationError(
                            action = WorkspaceMutationAction.Rename,
                            message = null,
                        )
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    _error.value = WorkspaceMutationError(
                        action = WorkspaceMutationAction.Rename,
                        message = err.message,
                    )
                }
        }
    }

    fun delete(workspace: WorkspaceEntity) {
        viewModelScope.launch {
            try {
                terminalSessionManager.closeWorkspace(workspace.root)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = WorkspaceMutationError(
                    action = WorkspaceMutationAction.Delete,
                    message = e.message,
                )
                return@launch
            }
            runCatching { repository.delete(workspace.id) }
                .onSuccess { deleted ->
                    if (!deleted) {
                        _error.value = WorkspaceMutationError(
                            action = WorkspaceMutationAction.Delete,
                            message = null,
                        )
                    }
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    _error.value = WorkspaceMutationError(
                        action = WorkspaceMutationAction.Delete,
                        message = err.message,
                    )
                }
        }
    }
}
