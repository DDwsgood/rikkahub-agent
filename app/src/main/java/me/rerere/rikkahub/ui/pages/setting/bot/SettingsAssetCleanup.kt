package me.rerere.rikkahub.ui.pages.setting.bot

import android.util.Log
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Avatar

/** Every local asset URL currently referenced by user/profile or assistant avatars/backgrounds. */
internal fun Settings.allReferencedAssetUrls(): Set<String> = buildSet {
    (displaySetting.userAvatar as? Avatar.Image)?.url?.let(::add)
    assistants.forEach { assistant ->
        (assistant.avatar as? Avatar.Image)?.url?.let(::add)
        assistant.background?.let(::add)
    }
}

internal fun isLocalAssetUrl(url: String): Boolean {
    val scheme = url.substringBefore(":", missingDelimiterValue = "").lowercase()
    return scheme == "file" || scheme == "content"
}

/** Old local user avatar URL, only when it actually changed. */
internal fun replacedUserAvatarUrls(old: Settings, new: Settings): List<String> {
    val oldAvatar = old.displaySetting.userAvatar
    if (oldAvatar !is Avatar.Image || oldAvatar == new.displaySetting.userAvatar) return emptyList()
    return if (isLocalAssetUrl(oldAvatar.url)) listOf(oldAvatar.url) else emptyList()
}

/**
 * Applies [transform] transactionally and deletes replaced asset URLs only AFTER the settings
 * write commits. Re-reads the committed settings and keeps any URL still referenced by the
 * user avatar, any assistant avatar, or any assistant background. A failed transform or write
 * propagates before cleanup, so live references stay intact.
 */
internal suspend fun updateSettingsWithAssetCleanup(
    settingsStore: SettingsStore,
    transform: (Settings) -> Settings,
    replacedAssetUrls: (old: Settings, new: Settings) -> List<String>,
    deleteAssetUrls: (List<String>) -> Unit,
    tag: String,
) {
    var staleUrls: List<String> = emptyList()
    settingsStore.update { current ->
        staleUrls = emptyList()
        val next = transform(current)
        if (next == current) return@update current
        staleUrls = replacedAssetUrls(current, next)
        next
    }
    if (staleUrls.isEmpty()) return

    // SettingsStore.update returns normally only after the DataStore transaction commits.
    val latest = me.rerere.rikkahub.utils.runSuspendCatching { settingsStore.settingsFlowRaw.first() }.getOrNull() ?: return
    val stillReferenced = latest.allReferencedAssetUrls()
    val urlsToDelete = staleUrls.filterNot { it in stillReferenced }.distinct()
    if (urlsToDelete.isEmpty()) return

    runCatching { deleteAssetUrls(urlsToDelete) }
        .onFailure { error ->
            runCatching { Log.w(tag, "Failed to delete replaced settings asset files", error) }
        }
}

internal suspend fun performUserAvatarUpdate(
    settingsStore: SettingsStore,
    deleteAssetUrls: (List<String>) -> Unit,
    transform: (Settings) -> Settings,
) = updateSettingsWithAssetCleanup(
    settingsStore = settingsStore,
    transform = transform,
    replacedAssetUrls = ::replacedUserAvatarUrls,
    deleteAssetUrls = deleteAssetUrls,
    tag = "SettingsAssetCleanup",
)
