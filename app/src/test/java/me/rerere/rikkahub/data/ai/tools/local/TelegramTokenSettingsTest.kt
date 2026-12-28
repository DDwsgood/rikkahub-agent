package me.rerere.rikkahub.data.ai.tools.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.telegram.TelegramApiException
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.data.telegram.telegramTokenFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * JVM tests for the telegram_set_token persistence contract: verify first with an explicit
 * token override, never clear the previous token on failure, classify 401/404/malformed as
 * token_invalid, and reset token-bound poll progress only after success.
 */
class TelegramTokenSettingsTest {

    private val oldToken = "111111111:OLD_TOKEN_SECRET_1234567890"
    private val newToken = "222222222:NEW_TOKEN_SECRET_1234567890"

    private fun withTempPrefs(
        block: suspend (TelegramBotPreferences, DataStore<Preferences>) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("telegram-token-settings-test").toFile()
        val store = PreferenceDataStoreFactory.create(
            produceFile = { File(dir, "telegram_token_settings_test.preferences_pb") },
        )
        try {
            block(TelegramBotPreferences(store), store)
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun seedOldToken(prefs: TelegramBotPreferences) {
        prefs.update { it.copy(token = oldToken, whitelist = setOf(42L), defaultChatId = 7L) }
        val fp = telegramTokenFingerprint(oldToken)!!
        assertTrue(prefs.commitPollProgress(fp, 42L, listOf(5L, 6L)))
    }

    @Test
    fun `401 rejection keeps previous token offset and dedup state`() = withTempPrefs { prefs, _ ->
        seedOldToken(prefs)
        val calls = mutableListOf<String>()

        val env = verifyAndPersistTelegramToken(prefs, "  $newToken  ") { candidate ->
            calls += candidate
            throw TelegramApiException(401, "Unauthorized")
        }

        assertEquals("token_invalid", env["error"]?.jsonPrimitive?.content)
        assertTrue(env["detail"]!!.jsonPrimitive.content.contains("401"))
        assertTrue(env["recovery"]!!.jsonPrimitive.content.contains("do NOT retry", ignoreCase = true))
        assertEquals(listOf(newToken), calls)
        assertEquals(oldToken, prefs.current().token)
        assertEquals(setOf(42L), prefs.current().whitelist)
        val state = prefs.pollResumeState()
        assertEquals(42L, state.offset)
        assertEquals(listOf(5L, 6L), state.recentUpdateIds)
        assertEquals(telegramTokenFingerprint(oldToken), state.tokenFingerprint)
    }

    @Test
    fun `404 rejection maps to token_invalid and preserves previous token`() = withTempPrefs { prefs, _ ->
        seedOldToken(prefs)

        val env = verifyAndPersistTelegramToken(prefs, newToken) {
            throw TelegramApiException(404, "Not Found")
        }

        assertEquals("token_invalid", env["error"]?.jsonPrimitive?.content)
        assertTrue(env["detail"]!!.jsonPrimitive.content.contains("404"))
        assertEquals(oldToken, prefs.current().token)
        assertEquals(42L, prefs.lastOffset())
    }

    @Test
    fun `network failure is retryable network_error and preserves previous token`() = withTempPrefs { prefs, _ ->
        seedOldToken(prefs)

        val env = verifyAndPersistTelegramToken(prefs, newToken) {
            throw IOException("connect failed for https://api.telegram.org/bot$oldToken/getMe")
        }

        assertEquals("network_error", env["error"]?.jsonPrimitive?.content)
        assertTrue(env["recovery"]!!.jsonPrimitive.content.contains("retry", ignoreCase = true))
        assertFalse(env.toString().contains(oldToken))
        assertEquals(oldToken, prefs.current().token)
        assertEquals(42L, prefs.lastOffset())
        assertEquals(listOf(5L, 6L), prefs.pollResumeState().recentUpdateIds)
    }

    @Test
    fun `5xx server error is retryable network_error and preserves previous token`() = withTempPrefs { prefs, _ ->
        seedOldToken(prefs)

        val env = verifyAndPersistTelegramToken(prefs, newToken) {
            throw TelegramApiException(502, "Bad Gateway")
        }

        assertEquals("network_error", env["error"]?.jsonPrimitive?.content)
        assertTrue(env["detail"]!!.jsonPrimitive.content.contains("502"))
        assertEquals(oldToken, prefs.current().token)
    }

    @Test
    fun `malformed token is rejected before verify and preserves previous token`() = withTempPrefs { prefs, _ ->
        seedOldToken(prefs)
        var verifyCalled = false
        val malformed = "222222222:bad token\nwith space"

        val env = verifyAndPersistTelegramToken(prefs, malformed) {
            verifyCalled = true
            buildJsonObject { put("ok", true) }
        }

        assertFalse(verifyCalled)
        assertEquals("token_invalid", env["error"]?.jsonPrimitive?.content)
        assertFalse(env.toString().contains(malformed))
        assertFalse(env.toString().contains("bad token"))
        assertEquals(oldToken, prefs.current().token)
        assertEquals(42L, prefs.lastOffset())
        assertEquals(listOf(5L, 6L), prefs.pollResumeState().recentUpdateIds)
    }

    @Test
    fun `verify failure passes trimmed candidate secret into error redaction`() = withTempPrefs { prefs, _ ->
        seedOldToken(prefs)
        val shortCandidate = "777:shortcand"

        // A custom/legacy client throwing a non-token-shaped candidate exception must not
        // leak the short candidate token through the classified envelope.
        val env = verifyAndPersistTelegramToken(prefs, "  $shortCandidate  ") {
            throw IOException("verification failed for $shortCandidate")
        }

        assertEquals("network_error", env["error"]?.jsonPrimitive?.content)
        assertFalse(env.toString().contains(shortCandidate))
        assertEquals(oldToken, prefs.current().token)
    }

    @Test
    fun `successful verification trims persists token and resets bound poll progress`() =
        withTempPrefs { prefs, _ ->
            seedOldToken(prefs)
            val calls = mutableListOf<String>()

            val env = verifyAndPersistTelegramToken(prefs, "  $newToken  ") { candidate ->
                calls += candidate
                buildJsonObject {
                    put("id", 222222222L)
                    put("username", "new_bot")
                }
            }

            assertEquals(listOf(newToken), calls)
            assertEquals("true", env["success"]?.jsonPrimitive?.content)
            assertEquals("new_bot", env["bot"]?.jsonObject?.get("username")?.jsonPrimitive?.content)
            assertFalse(env.containsKey("error"))
            val cfg = prefs.current()
            assertEquals(newToken, cfg.token)
            assertEquals(setOf(42L), cfg.whitelist)
            assertEquals(7L, cfg.defaultChatId)
            val state = prefs.pollResumeState()
            assertEquals(0L, state.offset)
            assertEquals(emptyList<Long>(), state.recentUpdateIds)
            assertEquals(telegramTokenFingerprint(newToken), state.tokenFingerprint)
        }

    @Test
    fun `successful verification resets offset even when the token value is unchanged`() =
        withTempPrefs { prefs, _ ->
            seedOldToken(prefs)

            val env = verifyAndPersistTelegramToken(prefs, oldToken) {
                buildJsonObject { put("username", "same_bot") }
            }

            assertEquals("true", env["success"]?.jsonPrimitive?.content)
            val state = prefs.pollResumeState()
            assertEquals(0L, state.offset)
            assertEquals(emptyList<Long>(), state.recentUpdateIds)
            assertEquals(telegramTokenFingerprint(oldToken), state.tokenFingerprint)
        }
}
