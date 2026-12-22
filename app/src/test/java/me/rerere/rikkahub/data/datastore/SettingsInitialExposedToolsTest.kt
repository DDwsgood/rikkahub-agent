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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression coverage for P2-1: initialExposedTools must round-trip through the real DataStore
 * encoding, distinguish null (default set) from an explicit empty set, survive whole-settings
 * restore, and degrade corrupted values safely to null.
 */
class SettingsInitialExposedToolsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `initialExposedTools round-trips non-empty empty and null through DataStore`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds"), "initial_tools.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }

        try {
            assertNull(store.settingsFlowRaw.first().initialExposedTools)

            val tools = setOf("browser_eval_js", "search_web")
            store.update { it.copy(initialExposedTools = tools) }
            assertEquals(tools, store.settingsFlowRaw.first().initialExposedTools)
            assertTrue(dataStore.data.first().contains(SettingsStore.INITIAL_EXPOSED_TOOLS))

            store.update { it.copy(initialExposedTools = emptySet()) }
            val empty = store.settingsFlowRaw.first().initialExposedTools
            assertEquals(emptySet<String>(), empty)
            assertNotNull("explicit empty set must not decode as null", empty)

            store.update { it.copy(initialExposedTools = null) }
            assertNull(store.settingsFlowRaw.first().initialExposedTools)
            assertFalse(
                "null must remove the persisted key instead of leaving a stale set",
                dataStore.data.first().contains(SettingsStore.INITIAL_EXPOSED_TOOLS),
            )

            // Whole-settings restore (backup path) uses the same writeAllSettings encoder.
            store.replaceAllForRestore(Settings(initialExposedTools = setOf("tool_a")))
            assertEquals(setOf("tool_a"), store.settingsFlowRaw.first().initialExposedTools)

            store.update { it.copy(initialExposedTools = null) }
            assertNull(store.settingsFlowRaw.first().initialExposedTools)
            assertFalse(dataStore.data.first().contains(SettingsStore.INITIAL_EXPOSED_TOOLS))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `corrupted initialExposedTools falls back to null and is overwritten by update`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds_corrupt"), "initial_tools.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { dsFile }
        val store = SettingsStore(
            dataStore = dataStore,
            scope = scope,
            settingsFlowRawOverride = null,
        ).apply { onSettingsEmitted = {} }

        try {
            store.update { it.copy(initialExposedTools = setOf("before")) }
            dataStore.edit { preferences ->
                preferences[SettingsStore.INITIAL_EXPOSED_TOOLS] = "{not valid json"
            }

            assertNull(store.settingsFlowRaw.first().initialExposedTools)

            store.update { it.copy(initialExposedTools = setOf("recovered")) }
            assertEquals(setOf("recovered"), store.settingsFlowRaw.first().initialExposedTools)
        } finally {
            scope.cancel()
        }
    }
}
