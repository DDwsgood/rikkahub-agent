package me.rerere.rikkahub.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ScreenSafetyPreferencesTest {

    @get:Rule
    val temp = TemporaryFolder()

    private class FailingDataStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow {
            throw IOException("simulated DataStore read failure")
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            throw IOException("simulated DataStore write failure")
        }
    }

    private fun withRealStore(block: suspend (ScreenSafetyPreferences, CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(temp.newFolder(), "screen_safety.preferences_pb")
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            block(ScreenSafetyPreferences.fromDataStore(store), scope)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `defaults enable protection with no custom packages`() = withRealStore { prefs, _ ->
        val config = prefs.current()
        assertTrue(config.enabled)
        assertTrue(config.customProtectedPackages.isEmpty())
        val state = prefs.configStateFlow.first()
        assertFalse(state.loadFailed)
        assertTrue(state.config.enabled)
        assertTrue(prefs.configFlow.first().enabled)
    }

    @Test
    fun `toggle and custom package round trip through real DataStore`() = withRealStore { prefs, _ ->
        assertTrue(prefs.setProtectionEnabled(false))
        assertFalse(prefs.current().enabled)
        assertTrue(prefs.setProtectionEnabled(true))
        assertTrue(prefs.current().enabled)

        assertFalse("invalid package must be rejected", prefs.addCustomProtectedPackage("not a package"))
        assertFalse("single segment must be rejected", prefs.addCustomProtectedPackage("single"))
        assertTrue(prefs.addCustomProtectedPackage(" Com.Tencent.MM "))
        assertTrue(prefs.addCustomProtectedPackage("com.example.bank"))
        val withCustom = prefs.configStateFlow.first()
        assertFalse(withCustom.loadFailed)
        assertEquals(setOf("com.tencent.mm", "com.example.bank"), withCustom.config.customProtectedPackages)

        assertTrue(prefs.removeCustomProtectedPackage("COM.TENCENT.MM"))
        assertEquals(setOf("com.example.bank"), prefs.current().customProtectedPackages)
    }

    @Test
    fun `failing DataStore emits fail-closed fallback and write failures return false without throwing`() = runBlocking {
        val prefs = ScreenSafetyPreferences.fromDataStore(FailingDataStore())

        val state = prefs.configStateFlow.first()
        assertTrue("fallback must keep protection enabled", state.config.enabled)
        assertTrue("state must surface load failure for UI warning", state.loadFailed)
        assertTrue(state.config.customProtectedPackages.isEmpty())

        val config = prefs.configFlow.first()
        assertTrue(config.enabled)

        val readFailure = runCatching { prefs.current() }.exceptionOrNull()
        assertTrue("one-shot read surfaces the DataStore failure to callers", readFailure is IOException)
        assertFalse(prefs.setProtectionEnabled(false))
        assertFalse(prefs.addCustomProtectedPackage("com.example.bank"))
        assertFalse(prefs.removeCustomProtectedPackage("com.example.bank"))
    }

    @Test
    fun `corrupted preferences file falls back to enabled config instead of throwing`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val file = File(temp.newFolder(), "screen_safety.preferences_pb")
        file.writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x7f, 0x55))
        val store = PreferenceDataStoreFactory.create(scope = scope) { file }
        try {
            val prefs = ScreenSafetyPreferences.fromDataStore(store)
            val state = prefs.configStateFlow.first()
            assertTrue(state.config.enabled)
            assertTrue(state.loadFailed)
            assertTrue("direct read should surface failure for fail-closed callers", runCatching { prefs.current() }.isFailure)
        } finally {
            scope.cancel()
        }
    }
}
