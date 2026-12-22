package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression for Settings.autoEnabledDefaultSkills round-trip through the real DataStore
 * encoder/decoder and whole-settings restore path.
 */
class SettingsAutoEnabledDefaultSkillsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `autoEnabledDefaultSkills round-trips non-empty set and restore`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds"), "auto_skills.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }

        try {
            val skills = setOf("openclaw-converter", "code-agent")
            store.update { it.copy(autoEnabledDefaultSkills = skills) }
            assertEquals(skills, store.settingsFlowRaw.first().autoEnabledDefaultSkills)
            assertTrue(dataStore.data.first().contains(SettingsStore.AUTO_ENABLED_DEFAULT_SKILLS))

            store.replaceAllForRestore(Settings(autoEnabledDefaultSkills = setOf("restored-skill")))
            assertEquals(
                setOf("restored-skill"),
                store.settingsFlowRaw.first().autoEnabledDefaultSkills,
            )

            store.update { it.copy(autoEnabledDefaultSkills = emptySet()) }
            assertEquals(emptySet<String>(), store.settingsFlowRaw.first().autoEnabledDefaultSkills)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `corrupted autoEnabledDefaultSkills key degrades safely and can be overwritten`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds_corrupt"), "auto_skills_corrupt.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }

        try {
            store.update { it.copy(autoEnabledDefaultSkills = setOf("before")) }
            dataStore.edit { preferences ->
                preferences[SettingsStore.AUTO_ENABLED_DEFAULT_SKILLS] = "{not valid json"
            }
            assertEquals(emptySet<String>(), store.settingsFlowRaw.first().autoEnabledDefaultSkills)

            store.update { it.copy(autoEnabledDefaultSkills = setOf("recovered")) }
            assertEquals(
                setOf("recovered"),
                store.settingsFlowRaw.first().autoEnabledDefaultSkills,
            )
        } finally {
            scope.cancel()
        }
    }
}
