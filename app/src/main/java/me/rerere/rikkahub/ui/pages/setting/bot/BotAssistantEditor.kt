package me.rerere.rikkahub.ui.pages.setting.bot

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import org.koin.compose.koinInject

private const val TAG = "BotAssistantEditor"

/** Returns old avatar/background URLs that are no longer referenced after [old] -> [new]. */
internal fun replacedBotAssetUrls(old: Assistant, new: Assistant): List<String> = buildList {
    if (old.avatar is Avatar.Image && old.avatar != new.avatar) {
        add((old.avatar as Avatar.Image).url)
    }
    val oldBackground = old.background
    if (oldBackground != null && oldBackground != new.background) {
        val scheme = oldBackground.substringBefore(":", missingDelimiterValue = "").lowercase()
        if (scheme == "content" || scheme == "file") {
            add(oldBackground)
        }
    }
}

@Stable
class BotAssistantEditor internal constructor(
    private val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    private val deleteAssetUrls: (List<String>) -> Unit,
    private val appScope: CoroutineScope,
) {
    internal constructor(
        settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
        filesManager: FilesManager,
        appScope: AppScope,
    ) : this(
        settingsStore = settingsStore,
        deleteAssetUrls = { urls -> filesManager.deleteChatFiles(urls.map { it.toUri() }) },
        appScope = appScope,
    )

    /**
     * Applies [transform] to the latest Main Bot assistant inside the settings mutex, so rapid
     * consecutive edits never overwrite each other with a stale snapshot. Runs on the app scope
     * so leaving the page mid-write cannot drop the edit.
     *
     * Replaced avatar/background files are deleted only AFTER the settings transaction commits;
     * a failed write keeps the old settings and the files they still reference intact.
     */
    fun update(transform: (Assistant) -> Assistant) {
        appScope.launch {
            runCatching { performUpdate(transform) }
                .onFailure { err -> runCatching { Log.e(TAG, "Failed to update Main Bot assistant", err) } }
        }
    }

    internal suspend fun performUpdate(transform: (Assistant) -> Assistant) {
        var staleAssetUrls: List<String> = emptyList()
        settingsStore.update { current ->
            staleAssetUrls = emptyList()
            val targetId = current.mainBotAssistant().id
            val prior = current.assistants.firstOrNull { it.id == targetId } ?: return@update current
            val next = transform(prior)
            if (next == prior) return@update current
            staleAssetUrls = replacedBotAssetUrls(prior, next)
            current.copy(assistants = current.assistants.map { if (it.id == targetId) next else it })
        }
        // SettingsStore.update only returns normally after the DataStore transaction commits.
        if (staleAssetUrls.isNotEmpty()) {
            // Re-check the committed settings so a rapid toggle back to an old asset (or another
            // assistant still referencing it) cannot be deleted while live settings need it.
            val latest = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.settingsFlowRaw.first() }.getOrNull() ?: return
            val stillReferenced = latest.allReferencedAssetUrls()
            val urlsToDelete = staleAssetUrls.filterNot { it in stillReferenced }
            if (urlsToDelete.isNotEmpty()) {
                runCatching { deleteAssetUrls(urlsToDelete) }
                    .onFailure { err ->
                        runCatching { Log.w(TAG, "Failed to delete replaced bot asset files", err) }
                    }
            }
        }
    }
}

@Composable
fun rememberBotAssistantEditor(): BotAssistantEditor {
    val settingsStore = koinInject<me.rerere.rikkahub.data.datastore.SettingsStore>()
    val filesManager = koinInject<FilesManager>()
    val appScope = koinInject<AppScope>()
    return remember(settingsStore, filesManager, appScope) {
        BotAssistantEditor(settingsStore, filesManager, appScope)
    }
}
