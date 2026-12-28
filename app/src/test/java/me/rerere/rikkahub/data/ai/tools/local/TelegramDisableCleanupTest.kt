package me.rerere.rikkahub.data.ai.tools.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** P1-1 disable path: update prefs, trigger owned-turn shutdown, then stop the service. */
class TelegramDisableCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun withPrefs(block: suspend (TelegramBotPreferences) -> Unit) = runBlocking {
        val prefsDir = tempFolder.newFolder("prefs")
        val store = PreferenceDataStoreFactory.create(
            produceFile = { File(prefsDir, "telegram_disable_test.preferences_pb") },
        )
        block(TelegramBotPreferences(store))
    }

    @Test
    fun `disable clears enabled and triggers shutdown cleanup before stopping service`() = withPrefs { prefs ->
        prefs.update {
            it.copy(token = "123456789:TEST_TOKEN_SECRET_abcdef", enabled = true, whitelist = setOf(42L))
        }
        val events = mutableListOf<String>()
        val tool = telegramDisableTool(
            context = NULL_CONTEXT,
            prefs = prefs,
            onDisable = { events += "shutdown" },
            stopService = { events += "stop" },
        )

        val result = execTool(tool, "{}")

        assertTrue("tool should report success: $result", result.contains("\"success\":true"))
        assertFalse("enabled flag must be cleared", prefs.current().enabled)
        assertEquals(listOf("shutdown", "stop"), events)
    }

    @Test
    fun `shutdown cleanup failure still stops service and reports success`() = withPrefs { prefs ->
        prefs.update { it.copy(token = "123456789:TEST_TOKEN_SECRET_abcdef", enabled = true) }
        val events = mutableListOf<String>()
        val tool = telegramDisableTool(
            context = NULL_CONTEXT,
            prefs = prefs,
            onDisable = { error("cleanup failed") },
            stopService = { events += "stop" },
        )

        val result = execTool(tool, "{}")

        assertTrue(result.contains("\"success\":true"))
        assertEquals(listOf("stop"), events)
        assertFalse(prefs.current().enabled)
    }
}
