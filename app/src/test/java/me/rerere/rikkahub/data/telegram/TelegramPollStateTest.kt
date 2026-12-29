package me.rerere.rikkahub.data.telegram

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * JVM tests for token-fingerprint-bound poll offset + legacy upgrade + atomic
 * offset/recent-update-id persistence. Uses TelegramBotPreferences' internal
 * DataStore<Preferences> constructor with a real temporary file-backed store.
 */
class TelegramPollStateTest {

    private val keyToken = stringPreferencesKey("token")
    private val keyLastOffset = longPreferencesKey("last_offset")
    private val keyLastOffsetTokenHash = stringPreferencesKey("last_offset_token_hash")
    private val keyRecentUpdateIds = stringPreferencesKey("recent_update_ids")
    private val keyWhitelist = stringPreferencesKey("whitelist")

    private fun withTempPrefs(
        block: suspend (TelegramBotPreferences, DataStore<Preferences>) -> Unit,
    ) = runBlocking {
        val dir = Files.createTempDirectory("telegram-poll-state-test").toFile()
        val store = PreferenceDataStoreFactory.create(
            produceFile = { File(dir, "telegram_poll_state_test.preferences_pb") },
        )
        try {
            block(TelegramBotPreferences(store), store)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `token fingerprint is stable sha256 hex and does not contain plaintext`() {
        val token = "1234567890:ABCdefGHIjklMNOpqrSTUvwxYZ_abc-def"
        val fp1 = telegramTokenFingerprint(token)
        val fp2 = telegramTokenFingerprint(token)
        assertEquals(fp1, fp2)
        val fp = fp1!!
        assertEquals(64, fp.length)
        assertTrue(fp.all { it in "0123456789abcdef" })
        assertFalse(fp.contains(token))
        assertFalse(fp.contains("ABCdef"))
        assertNotEquals(fp1, telegramTokenFingerprint("1234567890:otherSecretToken_123456"))
        assertNull(telegramTokenFingerprint(""))
        assertNull(telegramTokenFingerprint("   "))
    }

    @Test
    fun `resolveResumedOffset matrix covers no token legacy match and mismatch`() {
        val tokenA = "111:TOKEN_A_SECRET_1234567890"
        val tokenB = "222:TOKEN_B_SECRET_1234567890"
        val fpA = telegramTokenFingerprint(tokenA)!!

        // No token -> always 0, even with stale stored metadata.
        assertEquals(0L, resolveResumedOffset(101L, fpA, ""))
        assertEquals(0L, resolveResumedOffset(101L, null, "   "))

        // Legacy data without fingerprint -> keep old offset (upgrade does not lose progress).
        assertEquals(101L, resolveResumedOffset(101L, null, tokenA))
        assertEquals(101L, resolveResumedOffset(101L, "", tokenA))
        assertEquals(0L, resolveResumedOffset(-5L, null, tokenA))

        // Matching fingerprint -> keep offset.
        assertEquals(101L, resolveResumedOffset(101L, fpA, tokenA))

        // Different token -> reset to 0 (update_id space is per bot).
        assertEquals(0L, resolveResumedOffset(101L, fpA, tokenB))
    }

    @Test
    fun `legacy preferences migrate by binding current token fingerprint and keeping offset`() =
        withTempPrefs { prefs, store ->
            val token = "111:LEGACY_TOKEN_SECRET_1234567890"
            store.edit { p ->
                p[keyToken] = token
                p[keyLastOffset] = 101L
            }

            assertEquals(101L, prefs.lastOffset())

            val persisted = store.data.first()
            val storedFp = persisted[keyLastOffsetTokenHash]
            assertEquals(telegramTokenFingerprint(token), storedFp)
            assertFalse(storedFp!!.contains(token))
            assertEquals(101L, persisted[keyLastOffset])
            assertEquals(emptyList<Long>(), parseRecentUpdateIds(persisted[keyRecentUpdateIds]))
        }

    @Test
    fun `lastOffset returns zero without token even if legacy offset row exists`() =
        withTempPrefs { prefs, store ->
            store.edit { p ->
                p[keyLastOffset] = 99L
                p[keyLastOffsetTokenHash] = "stale-hash"
            }
            assertEquals(0L, prefs.lastOffset())
            val persisted = store.data.first()
            // No token means no migration write should bind any fingerprint.
            assertEquals("stale-hash", persisted[keyLastOffsetTokenHash])
        }

    @Test
    fun `mismatched fingerprint resets offset and clears dedup ring`() =
        withTempPrefs { prefs, store ->
            val tokenB = "222:NEW_BOT_TOKEN_SECRET_1234567890"
            val staleFpA = telegramTokenFingerprint("111:OLD_BOT_TOKEN_SECRET_1234567890")!!
            store.edit { p ->
                p[keyToken] = tokenB
                p[keyLastOffset] = 77L
                p[keyLastOffsetTokenHash] = staleFpA
                p[keyRecentUpdateIds] = "1,2,3"
            }

            val state = prefs.pollResumeState()
            assertEquals(0L, state.offset)
            assertEquals(emptyList<Long>(), state.recentUpdateIds)
            assertEquals(telegramTokenFingerprint(tokenB), state.tokenFingerprint)

            val persisted = store.data.first()
            assertEquals(0L, persisted[keyLastOffset])
            assertEquals(telegramTokenFingerprint(tokenB), persisted[keyLastOffsetTokenHash])
            assertNull(persisted[keyRecentUpdateIds])
        }

    @Test
    fun `token change through update resets offset fingerprint and dedup ring preserving config`() =
        withTempPrefs { prefs, store ->
            val tokenA = "111:TOKEN_A_SECRET_1234567890"
            val tokenB = "222:TOKEN_B_SECRET_1234567890"
            prefs.update {
                it.copy(
                    token = tokenA,
                    enabled = true,
                    defaultChatId = 555L,
                    whitelist = setOf(10L, 20L),
                    customCommands = listOf("foo" to "bar"),
                    streamScreenshots = false,
                    proxyEnabled = true,
                    proxyType = "HTTP",
                    proxyHost = "proxy.example.com",
                    proxyPort = 8080,
                    proxyUsername = "alice",
                    proxyPassword = "secret",
                )
            }
            val fpA = telegramTokenFingerprint(tokenA)!!
            assertTrue(prefs.commitPollProgress(fpA, 50L, listOf(10L, 11L, 12L)))
            assertEquals(50L, prefs.lastOffset())
            assertEquals(listOf(10L, 11L, 12L), prefs.pollResumeState().recentUpdateIds)

            prefs.update { it.copy(token = tokenB) }

            val cfg = prefs.current()
            assertEquals(tokenB, cfg.token)
            assertEquals(555L, cfg.defaultChatId)
            assertEquals(setOf(10L, 20L), cfg.whitelist)
            assertEquals(listOf("foo" to "bar"), cfg.customCommands)
            assertEquals(false, cfg.streamScreenshots)
            assertEquals("HTTP", cfg.proxyType)
            assertEquals("proxy.example.com", cfg.proxyHost)
            assertEquals(8080, cfg.proxyPort)
            assertEquals("alice", cfg.proxyUsername)
            assertEquals("secret", cfg.proxyPassword)

            val state = prefs.pollResumeState()
            assertEquals(0L, state.offset)
            assertEquals(emptyList<Long>(), state.recentUpdateIds)
            assertEquals(telegramTokenFingerprint(tokenB), state.tokenFingerprint)
            val persisted = store.data.first()
            assertEquals(0L, persisted[keyLastOffset])
            assertEquals(telegramTokenFingerprint(tokenB), persisted[keyLastOffsetTokenHash])
            assertNull(persisted[keyRecentUpdateIds])
        }

    @Test
    fun `persisted offset and recent update ids reload across a simulated process restart`() =
        withTempPrefs { prefs, store ->
            val token = "111:RESTART_TOKEN_SECRET_1234567890"
            prefs.update { it.copy(token = token) }
            val fp = telegramTokenFingerprint(token)!!
            assertTrue(prefs.commitPollProgress(fp, 250L, listOf(248L, 249L, 250L)))

            // A fresh wrapper over the same file-backed store simulates a cold process start.
            val restarted = TelegramBotPreferences(store)
            val state = restarted.pollResumeState()
            assertEquals(250L, state.offset)
            assertEquals(listOf(248L, 249L, 250L), state.recentUpdateIds)
            assertEquals(fp, state.tokenFingerprint)

            // Replaying the same ids in the restarted process is deduplicated.
            val deduper = TelegramUpdateIdDeduper(state.recentUpdateIds)
            assertFalse(deduper.markSeen(250L))
            assertTrue(deduper.markSeen(251L))
        }

    @Test
    fun `non-token config update preserves offset fingerprint and recent ids`() =
        withTempPrefs { prefs, store ->
            val token = "111:STABLE_TOKEN_SECRET_1234567890"
            prefs.update { it.copy(token = token) }
            val fp = telegramTokenFingerprint(token)!!
            assertTrue(prefs.commitPollProgress(fp, 50L, listOf(1L, 2L, 3L)))

            prefs.update { it.copy(whitelist = setOf(999L)) }

            val state = prefs.pollResumeState()
            assertEquals(50L, state.offset)
            assertEquals(listOf(1L, 2L, 3L), state.recentUpdateIds)
            assertEquals(fp, state.tokenFingerprint)
            val persisted = store.data.first()
            assertEquals("999", persisted[keyWhitelist])
            assertEquals(50L, persisted[keyLastOffset])
        }

    @Test
    fun `setTokenAndResetPollState explicitly resets same-token poll progress`() =
        withTempPrefs { prefs, store ->
            val token = "111:SAME_TOKEN_SECRET_1234567890"
            prefs.update {
                it.copy(token = token, whitelist = setOf(42L), defaultChatId = 7L)
            }
            val fp = telegramTokenFingerprint(token)!!
            assertTrue(prefs.commitPollProgress(fp, 88L, listOf(4L, 5L)))

            prefs.setTokenAndResetPollState(token)

            val state = prefs.pollResumeState()
            assertEquals(0L, state.offset)
            assertEquals(emptyList<Long>(), state.recentUpdateIds)
            assertEquals(fp, state.tokenFingerprint)
            assertEquals(setOf(42L), prefs.current().whitelist)
            assertEquals(7L, prefs.current().defaultChatId)
            val persisted = store.data.first()
            assertEquals(0L, persisted[keyLastOffset])
            assertEquals(fp, persisted[keyLastOffsetTokenHash])
            assertNull(persisted[keyRecentUpdateIds])
        }

    @Test
    fun `late token rejection cannot disable a replacement bot`() = withTempPrefs { prefs, _ ->
        prefs.update { it.copy(token = "new-bot", enabled = true) }
        assertFalse(prefs.disableIfCurrent("old-bot"))
        assertTrue(prefs.current().enabled)
        assertTrue(prefs.disableIfCurrent("new-bot"))
        assertFalse(prefs.current().enabled)
    }

    @Test
    fun `commitPollProgress rejects stale token fingerprint without overwriting new token state`() =
        withTempPrefs { prefs, _ ->
            val tokenA = "111:TOKEN_A_SECRET_1234567890"
            val tokenB = "222:TOKEN_B_SECRET_1234567890"
            prefs.update { it.copy(token = tokenA) }
            val fpA = telegramTokenFingerprint(tokenA)!!
            assertTrue(prefs.commitPollProgress(fpA, 50L, listOf(1L, 2L)))

            prefs.update { it.copy(token = tokenB) }
            val fpB = telegramTokenFingerprint(tokenB)!!

            assertFalse(prefs.commitPollProgress(fpA, 300L, listOf(9L)))
            val state = prefs.pollResumeState()
            assertEquals(0L, state.offset)
            assertEquals(emptyList<Long>(), state.recentUpdateIds)
            assertEquals(fpB, state.tokenFingerprint)
        }

    @Test
    fun `setLastOffset binds fingerprint and clears recent ids when token hash changed`() =
        withTempPrefs { prefs, store ->
            val tokenA = "111:TOKEN_A_SECRET_1234567890"
            val tokenB = "222:TOKEN_B_SECRET_1234567890"
            prefs.update { it.copy(token = tokenA) }
            val fpA = telegramTokenFingerprint(tokenA)!!
            assertTrue(prefs.commitPollProgress(fpA, 50L, listOf(1L, 2L)))

            // Simulate a token write that bypasses update()'s change hook.
            store.edit { p ->
                p[keyToken] = tokenB
                p.remove(keyLastOffsetTokenHash)
            }
            prefs.setLastOffset(5L)

            val state = prefs.pollResumeState()
            assertEquals(5L, state.offset)
            assertEquals(emptyList<Long>(), state.recentUpdateIds)
            assertEquals(telegramTokenFingerprint(tokenB), state.tokenFingerprint)
            val persisted = store.data.first()
            assertEquals(5L, persisted[keyLastOffset])
            assertEquals(telegramTokenFingerprint(tokenB), persisted[keyLastOffsetTokenHash])
            assertNull(persisted[keyRecentUpdateIds])
        }
}
