package me.rerere.rikkahub.data.telegram

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pure Telegram authorization/revocation core:
 *  - private chats keep sender-or-chat whitelist matching
 *  - groups/supergroups require the sender's user id in the whitelist (a group chat id
 *    alone must never authorize arbitrary members)
 *  - stale poll-cycle config snapshots cannot authorize after a live revocation/disable
 *  - in-flight handlers cannot resurrect mappings after a revocation generation bump
 */
class TelegramAuthorizationTest {

    private val token = "123456789:TEST_TOKEN_abcdef123456"

    private data class AuthorizedCase(
        val label: String,
        val chatType: TelegramChatType,
        val chatId: Long,
        val senderId: Long?,
        val whitelist: Set<Long>,
        val expected: Boolean,
    )

    @Test
    fun `parseTelegramChatType maps Bot API types and fails closed for missing or unknown`() {
        assertEquals(TelegramChatType.PRIVATE, parseTelegramChatType("private"))
        assertEquals(TelegramChatType.GROUP, parseTelegramChatType("GROUP"))
        assertEquals(TelegramChatType.SUPERGROUP, parseTelegramChatType(" supergroup "))
        assertEquals(TelegramChatType.CHANNEL, parseTelegramChatType("channel"))
        assertEquals(TelegramChatType.UNKNOWN, parseTelegramChatType(null))
        assertEquals(TelegramChatType.UNKNOWN, parseTelegramChatType(""))
        assertEquals(TelegramChatType.UNKNOWN, parseTelegramChatType("group_super"))
    }

    @Test
    fun `isTelegramAuthorized table covers private group supergroup channel and whitelist edges`() {
        val cases = listOf(
            AuthorizedCase("private sender whitelisted", TelegramChatType.PRIVATE, 42L, 42L, setOf(42L), true),
            AuthorizedCase("private chat id whitelisted", TelegramChatType.PRIVATE, 42L, 99L, setOf(42L), true),
            AuthorizedCase("private sender whitelisted separately", TelegramChatType.PRIVATE, 42L, 7L, setOf(7L), true),
            AuthorizedCase("private neither whitelisted", TelegramChatType.PRIVATE, 42L, 99L, setOf(7L), false),
            AuthorizedCase("private empty whitelist", TelegramChatType.PRIVATE, 42L, 42L, emptySet(), false),
            AuthorizedCase("private missing sender", TelegramChatType.PRIVATE, 42L, null, setOf(42L), false),
            AuthorizedCase("group whitelisted sender without chat id", TelegramChatType.GROUP, -100L, 7L, setOf(7L), true),
            AuthorizedCase("group whitelisted sender with chat id", TelegramChatType.GROUP, -100L, 7L, setOf(-100L, 7L), true),
            AuthorizedCase("group chat id only denies arbitrary member", TelegramChatType.GROUP, -100L, 7L, setOf(-100L), false),
            AuthorizedCase("group non-whitelisted sender denied", TelegramChatType.GROUP, -100L, 9L, setOf(-100L, 7L), false),
            AuthorizedCase("group missing sender", TelegramChatType.GROUP, -100L, null, setOf(7L), false),
            AuthorizedCase("supergroup whitelisted sender", TelegramChatType.SUPERGROUP, -100L, 7L, setOf(7L), true),
            AuthorizedCase("supergroup chat id only denied", TelegramChatType.SUPERGROUP, -100L, 7L, setOf(-100L), false),
            AuthorizedCase("channel denied even if whitelisted", TelegramChatType.CHANNEL, -100L, 7L, setOf(-100L, 7L), false),
            AuthorizedCase("unknown chat type denied", TelegramChatType.UNKNOWN, 42L, 42L, setOf(42L), false),
            AuthorizedCase("empty whitelist denies group", TelegramChatType.GROUP, -100L, 7L, emptySet(), false),
        )

        for (case in cases) {
            assertEquals(
                case.label,
                case.expected,
                isTelegramAuthorized(case.chatType, case.chatId, case.senderId, case.whitelist),
            )
        }
    }

    @Test
    fun `isTelegramActorAuthorized requires usable enabled config and non-blank token`() {
        val base = TelegramBotConfig(token = token, enabled = true, whitelist = setOf(42L))
        assertTrue(isTelegramActorAuthorized(base, TelegramChatType.PRIVATE, 42L, 42L))
        assertFalse(isTelegramActorAuthorized(base.copy(enabled = false), TelegramChatType.PRIVATE, 42L, 42L))
        assertFalse(isTelegramActorAuthorized(base.copy(token = "  "), TelegramChatType.PRIVATE, 42L, 42L))
        assertFalse(isTelegramActorAuthorized(null, TelegramChatType.PRIVATE, 42L, 42L))
        assertFalse(isTelegramActorAuthorized(base, TelegramChatType.GROUP, -100L, 7L))
    }

    @Test
    fun `stale cfg snapshot cannot authorize after live whitelist revocation or disable`() = runBlocking {
        val configFlow = MutableStateFlow(
            TelegramBotConfig(token = token, enabled = true, whitelist = setOf(42L))
        )
        val gate = TelegramAuthGate { configFlow.value }
        val staleCfgSnapshot = configFlow.value
        val privateActor = Triple(TelegramChatType.PRIVATE, 42L, 42L)

        assertNotNull(gate.currentAuthorizedConfig(privateActor.first, privateActor.second, privateActor.third))
        assertTrue(staleCfgSnapshot.whitelist.contains(42L))

        // Revoke the whitelist; the stale snapshot still says allowed, but the gate must re-read.
        configFlow.value = configFlow.value.copy(whitelist = emptySet())
        assertNull(gate.currentAuthorizedConfig(privateActor.first, privateActor.second, privateActor.third))

        // Re-enable whitelist then disable the bot entirely.
        configFlow.value = tokenConfig(enabled = true, whitelist = setOf(42L))
        assertNotNull(gate.currentAuthorizedConfig(privateActor.first, privateActor.second, privateActor.third))
        configFlow.value = tokenConfig(enabled = false, whitelist = setOf(42L))
        assertNull(gate.currentAuthorizedConfig(privateActor.first, privateActor.second, privateActor.third))

        // Blank token is unusable even with enabled=true and whitelist populated.
        configFlow.value = TelegramBotConfig(token = "", enabled = true, whitelist = setOf(42L))
        assertNull(gate.currentAuthorizedConfig(privateActor.first, privateActor.second, privateActor.third))
    }

    @Test
    fun `revoked old handler cannot recreate mapping after watcher generation bump`() = runBlocking {
        val configFlow = MutableStateFlow(tokenConfig(enabled = true, whitelist = setOf(42L)))
        val gate = TelegramAuthGate { configFlow.value }
        val mappings = mutableMapOf<Long, String>()
        val epochAtTurnStart = gate.generationFor(42L)

        val initialAllowed = gate.authorizeAndMutate(
            chatType = TelegramChatType.PRIVATE,
            chatId = 42L,
            senderId = 42L,
            expectedGeneration = epochAtTurnStart,
        ) {
            mappings[42L] = "conv-1"
        }
        assertTrue(initialAllowed)
        assertEquals("conv-1", mappings[42L])

        // Watcher: revoke whitelist, bump this chat's generation, delete mapping.
        configFlow.value = configFlow.value.copy(whitelist = emptySet())
        gate.bumpGeneration(42L)
        mappings.remove(42L)

        // Old handler tries to upsert with its stale epoch: must fail and leave no mapping.
        val resurrected = gate.authorizeAndMutate(
            chatType = TelegramChatType.PRIVATE,
            chatId = 42L,
            senderId = 42L,
            expectedGeneration = epochAtTurnStart,
        ) {
            mappings[42L] = "conv-resurrected"
        }
        assertFalse(resurrected)
        assertNull(mappings[42L])

        // Even without an epoch bump, live authorization re-read blocks the old handler.
        configFlow.value = tokenConfig(enabled = true, whitelist = setOf(99L))
        val stillRevoked = gate.authorizeAndMutate(
            chatType = TelegramChatType.PRIVATE,
            chatId = 42L,
            senderId = 42L,
            expectedGeneration = gate.generationFor(42L),
        ) {
            mappings[42L] = "conv-resurrected-2"
        }
        assertFalse(stillRevoked)
        assertNull(mappings[42L])
    }

    @Test
    fun `group callback from non-whitelisted member is rejected even when group id is whitelisted`() = runBlocking {
        val configFlow = MutableStateFlow(tokenConfig(enabled = true, whitelist = setOf(-100123L)))
        val gate = TelegramAuthGate { configFlow.value }

        assertNull(
            gate.currentAuthorizedConfig(
                chatType = TelegramChatType.SUPERGROUP,
                chatId = -100123L,
                senderId = 7L,
            )
        )

        configFlow.value = configFlow.value.copy(whitelist = setOf(-100123L, 7L))
        assertNotNull(
            gate.currentAuthorizedConfig(
                chatType = TelegramChatType.SUPERGROUP,
                chatId = -100123L,
                senderId = 7L,
            )
        )

        // Disabling the bot revokes in-flight callback authorization immediately.
        configFlow.value = configFlow.value.copy(enabled = false)
        assertNull(
            gate.currentAuthorizedConfig(
                chatType = TelegramChatType.SUPERGROUP,
                chatId = -100123L,
                senderId = 7L,
            )
        )
    }

    @Test
    fun `whitelist change revocation decisions protect phone turns and group mappings`() {
        assertTrue(isTelegramChatRevokedOnWhitelistChange(42L, emptySet(), 42L))
        assertTrue(isTelegramChatRevokedOnWhitelistChange(42L, setOf(99L), 42L))
        assertFalse(isTelegramChatRevokedOnWhitelistChange(42L, setOf(42L), 42L))
        assertTrue("last authorized sender removed from group", isTelegramChatRevokedOnWhitelistChange(-100L, setOf(7L), 42L))
        assertFalse(isTelegramChatRevokedOnWhitelistChange(-100L, setOf(7L), 7L))
        assertFalse(isTelegramChatRevokedOnWhitelistChange(-100L, setOf(7L), null))

        assertTrue(shouldDeleteTelegramMappingOnWhitelistChange(42L, emptySet()))
        assertTrue(shouldDeleteTelegramMappingOnWhitelistChange(42L, setOf(99L)))
        assertFalse(shouldDeleteTelegramMappingOnWhitelistChange(42L, setOf(42L)))
        assertFalse("group mapping survives a chat-id whitelist change while senders remain", shouldDeleteTelegramMappingOnWhitelistChange(-100L, setOf(7L)))
        assertTrue(shouldDeleteTelegramMappingOnWhitelistChange(-100L, emptySet()))
    }

    private fun tokenConfig(enabled: Boolean, whitelist: Set<Long>) = TelegramBotConfig(
        token = token,
        enabled = enabled,
        whitelist = whitelist,
    )
}
