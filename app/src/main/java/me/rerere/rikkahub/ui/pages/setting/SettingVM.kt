package me.rerere.rikkahub.ui.pages.setting

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.pages.setting.bot.performUserAvatarUpdate

class SettingVM(
    private val settingsStore: SettingsStore,
    private val mcpManager: McpManager,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
) :
    ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, Settings(init = true, providers = emptyList()))

    /**
     * Snapshot-based overload kept for upstream (2.5.1) call sites that hand over a whole
     * [Settings] object. Prefer the transform overload: it applies the edit to the latest value
     * instead of writing a possibly stale screen snapshot back.
     */
    fun updateSettings(settings: Settings) {
        updateSettings { settings }
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        appScope.launch {
            performUserAvatarUpdate(
                settingsStore = settingsStore,
                deleteAssetUrls = { urls -> filesManager.deleteChatFiles(urls.map { it.toUri() }) },
                transform = transform,
            )
        }
    }
}
