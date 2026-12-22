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
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

class BotAssistantEditorTest {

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
        for (assistant in settings.assistants) {
            assertTrue(
                "Seed write must be visible before exercising the editor (missing ${assistant.id})",
                seeded.assistants.any { it.id == assistant.id },
            )
        }
        return store to dataStore
    }

    private fun oldMain() = Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "Main Bot",
        avatar = Avatar.Image("file:///upload/old-avatar.png"),
        background = "content://upload/old-background.png",
    )

    @Test
    fun `replacedBotAssetUrls extracts changed avatar and local backgrounds only`() {
        val old = oldMain()
        assertEquals(
            listOf("file:///upload/old-avatar.png", "content://upload/old-background.png"),
            replacedBotAssetUrls(
                old,
                old.copy(
                    avatar = Avatar.Image("file:///upload/new-avatar.png"),
                    background = "https://example.com/new-bg.png",
                ),
            ),
        )
        assertEquals(
            "Unchanged assets are not deleted",
            emptyList<String>(),
            replacedBotAssetUrls(old, old.copy(background = old.background)),
        )
        assertEquals(
            "Remote backgrounds are never sent to local file deletion",
            listOf("file:///upload/old-avatar.png"),
            replacedBotAssetUrls(
                old.copy(background = "https://example.com/old-bg.png"),
                old.copy(
                    avatar = Avatar.Image("file:///upload/new-avatar.png"),
                    background = null,
                ),
            ),
        )
    }

    @Test
    fun `old asset files are deleted only after settings commit new references`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val initial = Settings(assistants = listOf(oldMain(), Assistant(id = Uuid.random(), name = "Other")))
            val (store, _) = seedStore(scope, initial)
            val deleted = mutableListOf<List<String>>()
            val editor = BotAssistantEditor(
                settingsStore = store,
                deleteAssetUrls = { deleted += it },
                appScope = scope,
            )

            editor.performUpdate { assistant ->
                assistant.copy(
                    avatar = Avatar.Image("file:///upload/new-avatar.png"),
                    background = "file:///upload/new-background.png",
                )
            }

            val persisted = store.settingsFlowRaw.first()
            val main = persisted.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
            assertEquals(Avatar.Image("file:///upload/new-avatar.png"), main.avatar)
            assertEquals("file:///upload/new-background.png", main.background)
            assertEquals(
                listOf(
                    listOf("file:///upload/old-avatar.png", "content://upload/old-background.png"),
                ),
                deleted,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `old asset still referenced by another assistant is kept`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val other = Assistant(
                id = Uuid.random(),
                name = "Other",
                avatar = Avatar.Image("file:///upload/old-avatar.png"),
                background = "content://upload/old-background.png",
            )
            val initial = Settings(assistants = listOf(oldMain(), other))
            val (store, _) = seedStore(scope, initial)
            val deleted = mutableListOf<List<String>>()
            val editor = BotAssistantEditor(
                settingsStore = store,
                deleteAssetUrls = { deleted += it },
                appScope = scope,
            )

            editor.performUpdate { assistant ->
                assistant.copy(
                    avatar = Avatar.Image("file:///upload/new-avatar.png"),
                    background = "file:///upload/new-background.png",
                )
            }

            assertTrue("Assets still referenced by another assistant must not be deleted", deleted.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `profile avatar-only update deletes old avatar after commit and keeps background`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val initial = Settings(assistants = listOf(oldMain()))
            val (store, _) = seedStore(scope, initial)
            val deleted = mutableListOf<List<String>>()
            val editor = BotAssistantEditor(
                settingsStore = store,
                deleteAssetUrls = { deleted += it },
                appScope = scope,
            )

            // Mirrors SettingBotProfilePage's avatar update transform.
            editor.performUpdate { assistant ->
                assistant.copy(
                    avatar = Avatar.Image("file:///upload/new-avatar.png"),
                    useAssistantAvatar = true,
                )
            }

            val main = store.settingsFlowRaw.first().assistants.first { it.id == DEFAULT_ASSISTANT_ID }
            assertEquals(Avatar.Image("file:///upload/new-avatar.png"), main.avatar)
            assertTrue(main.useAssistantAvatar)
            assertEquals("content://upload/old-background.png", main.background)
            assertEquals(listOf(listOf("file:///upload/old-avatar.png")), deleted)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `noop update does not delete any files`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val initial = Settings(assistants = listOf(oldMain()))
            val (store, _) = seedStore(scope, initial)
            val deleted = mutableListOf<List<String>>()
            val editor = BotAssistantEditor(
                settingsStore = store,
                deleteAssetUrls = { deleted += it },
                appScope = scope,
            )

            editor.performUpdate { it }

            assertTrue("No asset should be deleted when transform is a no-op", deleted.isEmpty())
            assertEquals(
                oldMain().avatar,
                store.settingsFlowRaw.first().assistants.first { it.id == DEFAULT_ASSISTANT_ID }.avatar,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `transform failure keeps old settings and does not delete referenced files`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val initial = Settings(assistants = listOf(oldMain()))
            val (store, _) = seedStore(scope, initial)
            var deletes = 0
            val editor = BotAssistantEditor(
                settingsStore = store,
                deleteAssetUrls = { deletes++ },
                appScope = scope,
            )

            val result = runCatching {
                editor.performUpdate { error("simulated transform failure") }
            }
            assertTrue(result.isFailure)
            assertEquals(0, deletes)
            val persisted = store.settingsFlowRaw.first()
            val main = persisted.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
            assertEquals("file:///upload/old-avatar.png", (main.avatar as Avatar.Image).url)
            assertEquals("content://upload/old-background.png", main.background)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `settings write failure keeps old references and does not delete replaced files`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val initial = Settings(assistants = listOf(oldMain()))
            val (store, dataStore) = seedStore(scope, initial)
            val failingStore = SettingsStore(
                dataStore = FailingUpdateDataStore(dataStore),
                scope = scope,
                settingsFlowRawOverride = null,
            ).apply { onSettingsEmitted = {} }
            var deletes = 0
            val editor = BotAssistantEditor(
                settingsStore = failingStore,
                deleteAssetUrls = { deletes++ },
                appScope = scope,
            )

            val result = runCatching {
                editor.performUpdate { it.copy(avatar = Avatar.Image("file:///upload/new-avatar.png")) }
            }
            assertTrue("DataStore write failure must fail the update", result.isFailure)
            assertEquals("Old files must not be deleted when the transaction rolls back", 0, deletes)

            val persisted = store.settingsFlowRaw.first()
            val main = persisted.assistants.first { it.id == DEFAULT_ASSISTANT_ID }
            assertEquals("file:///upload/old-avatar.png", (main.avatar as Avatar.Image).url)
            assertFalse(persisted.assistants.any { it.avatar == Avatar.Image("file:///upload/new-avatar.png") })
        } finally {
            scope.cancel()
        }
    }

    /** Runs the settings transform on current data but throws instead of committing, simulating
     *  an I/O failure after the transaction callback has produced a new settings snapshot. */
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
