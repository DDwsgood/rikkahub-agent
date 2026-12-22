package me.rerere.rikkahub.ui.pages.setting.bot

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

class SettingsAssetCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private suspend fun seedStore(
        scope: CoroutineScope,
        settings: Settings,
    ): Pair<SettingsStore, DataStore<Preferences>> {
        val file = File(tempFolder.newFolder(), "settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { file }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }
        store.update { settings }
        val seeded = store.settingsFlowRaw.first()
        assertTrue(seeded.displaySetting.userAvatar == settings.displaySetting.userAvatar)
        return store to dataStore
    }

    @Test
    fun `replacedUserAvatarUrls only reports changed local user avatars`() {
        val old = Settings(displaySetting = DisplaySetting(userAvatar = Avatar.Image("file:///upload/old-user.png")))
        val changed = old.copy(displaySetting = old.displaySetting.copy(userAvatar = Avatar.Image("file:///upload/new-user.png")))
        assertEquals(listOf("file:///upload/old-user.png"), replacedUserAvatarUrls(old, changed))
        assertEquals(emptyList<String>(), replacedUserAvatarUrls(old, old))
        assertEquals(
            "remote user avatar URLs are never sent to local file deletion",
            emptyList<String>(),
            replacedUserAvatarUrls(
                old.copy(displaySetting = DisplaySetting(userAvatar = Avatar.Image("https://example.com/a.png"))),
                changed,
            ),
        )
        assertEquals(
            "resetting to Dummy still removes the replaced local file",
            listOf("file:///upload/old-user.png"),
            replacedUserAvatarUrls(
                old,
                old.copy(displaySetting = old.displaySetting.copy(userAvatar = Avatar.Dummy)),
            ),
        )
    }

    @Test
    fun `user avatar replacement deletes old local file after commit when unreferenced`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val initial = Settings(
                displaySetting = DisplaySetting(userAvatar = Avatar.Image("file:///upload/old-user.png")),
            )
            val (store, _) = seedStore(scope, initial)
            val deleted = mutableListOf<List<String>>()

            performUserAvatarUpdate(
                settingsStore = store,
                deleteAssetUrls = { deleted += it },
                transform = { latest ->
                    latest.copy(
                        displaySetting = latest.displaySetting.copy(
                            userAvatar = Avatar.Image("file:///upload/new-user.png"),
                        ),
                    )
                },
            )

            assertEquals(
                Avatar.Image("file:///upload/new-user.png"),
                store.settingsFlowRaw.first().displaySetting.userAvatar,
            )
            assertEquals(listOf(listOf("file:///upload/old-user.png")), deleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `old user avatar still referenced by assistant avatar background or same commit is kept`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val oldUrl = "file:///upload/shared.png"
            val initial = Settings(
                displaySetting = DisplaySetting(userAvatar = Avatar.Image(oldUrl)),
                assistants = listOf(
                    Assistant(id = Uuid.random(), name = "Avatar owner", avatar = Avatar.Image(oldUrl)),
                    Assistant(id = Uuid.random(), name = "Background owner", background = oldUrl),
                ),
            )
            val (store, _) = seedStore(scope, initial)
            val deleted = mutableListOf<List<String>>()

            performUserAvatarUpdate(
                settingsStore = store,
                deleteAssetUrls = { deleted += it },
                transform = { latest ->
                    latest.copy(
                        displaySetting = latest.displaySetting.copy(
                            userAvatar = Avatar.Image("file:///upload/new-user.png"),
                        ),
                    )
                },
            )
            assertTrue("URL referenced by assistants must not be deleted", deleted.isEmpty())

            // Even if no assistant held it beforehand, a reference introduced by the same
            // committed settings update must protect it.
            val newOldUrl = "file:///upload/reused.png"
            val (store2, _) = seedStore(
                scope,
                Settings(displaySetting = DisplaySetting(userAvatar = Avatar.Image(newOldUrl))),
            )
            val deleted2 = mutableListOf<List<String>>()
            performUserAvatarUpdate(
                settingsStore = store2,
                deleteAssetUrls = { deleted2 += it },
                transform = { latest ->
                    latest.copy(
                        displaySetting = latest.displaySetting.copy(
                            userAvatar = Avatar.Image("file:///upload/newer.png"),
                        ),
                        assistants = latest.assistants + Assistant(
                            id = Uuid.random(),
                            name = "Now uses old avatar",
                            avatar = Avatar.Image(newOldUrl),
                        ),
                    )
                },
            )
            assertTrue("URL reused by the same commit must not be deleted", deleted2.isEmpty())
            assertTrue(newOldUrl in store2.settingsFlowRaw.first().allReferencedAssetUrls())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `failed settings write keeps old avatar file and references unchanged`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val oldUrl = "file:///upload/old-user.png"
            val initial = Settings(displaySetting = DisplaySetting(userAvatar = Avatar.Image(oldUrl)))
            val (store, dataStore) = seedStore(scope, initial)
            val failingStore = SettingsStore(
                dataStore = FailingUpdateDataStore(dataStore),
                scope = scope,
                settingsFlowRawOverride = null,
            ).apply { onSettingsEmitted = {} }
            val deleted = mutableListOf<List<String>>()

            val result = runCatching {
                performUserAvatarUpdate(
                    settingsStore = failingStore,
                    deleteAssetUrls = { deleted += it },
                    transform = { latest ->
                        latest.copy(
                            displaySetting = latest.displaySetting.copy(
                                userAvatar = Avatar.Image("file:///upload/new-user.png"),
                            ),
                        )
                    },
                )
            }
            assertTrue("DataStore write failure must propagate", result.isFailure)
            assertTrue("old file must not be deleted before the transaction commits", deleted.isEmpty())
            assertEquals(oldUrl, (store.settingsFlowRaw.first().displaySetting.userAvatar as Avatar.Image).url)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `failed transform keeps old avatar file and references unchanged`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val oldUrl = "file:///upload/old-user.png"
            val initial = Settings(displaySetting = DisplaySetting(userAvatar = Avatar.Image(oldUrl)))
            val (store, _) = seedStore(scope, initial)
            val deleted = mutableListOf<List<String>>()

            val result = runCatching {
                performUserAvatarUpdate(
                    settingsStore = store,
                    deleteAssetUrls = { deleted += it },
                    transform = { error("simulated transform failure") },
                )
            }
            assertTrue(result.isFailure)
            assertTrue(deleted.isEmpty())
            assertEquals(oldUrl, (store.settingsFlowRaw.first().displaySetting.userAvatar as Avatar.Image).url)
        } finally {
            scope.cancel()
        }
    }

    /** Runs the settings transform on current data but throws instead of committing. */
    private class FailingUpdateDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences>
            get() = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val current = delegate.data.first()
            transform(current.toMutablePreferences())
            throw IOException("simulated DataStore write failure")
        }
    }
}
