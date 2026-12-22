package me.rerere.rikkahub.ui.pages.extensions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.QuickMessage
import kotlin.uuid.Uuid

class QuickMessagesVM(
    private val settingsStore: SettingsStore
) : ViewModel() {
    val settings = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, Settings.dummy())

    fun addQuickMessage(title: String, content: String) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(
                    quickMessages = settings.quickMessages + QuickMessage(
                        title = title,
                        content = content,
                    )
                )
            }
        }
    }

    fun updateQuickMessage(updated: QuickMessage) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                settings.copy(
                    quickMessages = settings.quickMessages.map { quickMessage ->
                        if (quickMessage.id == updated.id) updated else quickMessage
                    }
                )
            }
        }
    }

    fun deleteQuickMessage(id: Uuid) {
        viewModelScope.launch {
            settingsStore.update { settings ->
                val remaining = settings.quickMessages.filterNot { it.id == id }
                val validIds = remaining.map { it.id }.toSet()
                settings.copy(
                    quickMessages = remaining,
                    assistants = settings.assistants.map { assistant ->
                        assistant.copy(
                            quickMessageIds = assistant.quickMessageIds.filter { it in validIds }.toSet()
                        )
                    }
                )
            }
        }
    }

}
