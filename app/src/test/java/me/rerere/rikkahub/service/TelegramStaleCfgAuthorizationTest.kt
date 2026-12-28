package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.telegram.TelegramAuthGate
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramCallbackQuery
import me.rerere.rikkahub.data.telegram.TelegramChatType
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Simulates the poll-loop stale-config race with a fake prefs flow, fake Telegram client and
 * fake chat mapping store around the production [TelegramAuthGate]. The gate always reads the
 * live prefs flow and enforces per-chat revocation generations; the fake client/chat service
 * assert that unauthorized dispatches send no message and create no conversation mapping.
 */
class TelegramStaleCfgAuthorizationTest {

    private val token = "123456789:TEST_TOKEN_abcdef123456"

    private class FakeTelegramClient {
        val sentMessages = mutableListOf<Pair<Long, String>>()
        val answeredCallbacks = mutableListOf<String>()
        suspend fun sendMessage(chatId: Long, text: String) {
            sentMessages += chatId to text
        }
        suspend fun answerCallbackQuery(id: String) {
            answeredCallbacks += id
        }
    }

    private class FakeChatService {
        val mappings = mutableMapOf<Long, String>()
        var stopOwnedTurnCalls = 0
        suspend fun stopGenerationForOwnedTurn(chatId: Long, epoch: Long? = null) {
            stopOwnedTurnCalls++
            mappings.remove(chatId)
        }
    }

    private fun privateMessage(
        text: String = "hello",
        chatId: Long = 42L,
        senderId: Long = 42L,
    ) = TelegramIncomingMessage(
        updateId = 1L,
        messageId = 10L,
        chatId = chatId,
        senderId = senderId,
        text = text,
        chatType = TelegramChatType.PRIVATE,
    )

    private fun callback(
        chatType: TelegramChatType = TelegramChatType.SUPERGROUP,
        chatId: Long = -100123L,
        senderId: Long = 7L,
        data: String = "apv:1:call-1",
    ) = TelegramCallbackQuery(
        updateId = 2L,
        callbackQueryId = "cb-1",
        chatId = chatId,
        messageId = 20L,
        senderId = senderId,
        data = data,
        chatType = chatType,
    )

    private fun config(enabled: Boolean = true, whitelist: Set<Long>) = TelegramBotConfig(
        token = token,
        enabled = enabled,
        whitelist = whitelist,
    )

    @Test
    fun `old cfg snapshot before revoke dispatches nothing and creates no mapping`() = runBlocking {
        val prefsFlow = MutableStateFlow(config(whitelist = setOf(42L)))
        val gate = TelegramAuthGate { prefsFlow.value }
        val client = FakeTelegramClient()
        val chatService = FakeChatService()
        val staleCfg = prefsFlow.value
        val m = privateMessage()

        // Poll cycle fetched staleCfg while 42 was still allowed, then the whitelist is revoked
        // before the async handler runs.
        prefsFlow.value = prefsFlow.value.copy(whitelist = emptySet())

        // Service-style entry dispatch uses live gate, not staleCfg.
        val liveCfg = gate.currentAuthorizedConfig(m.chatType, m.chatId, m.senderId)
        assertNull(liveCfg)
        assertTrue("stale cfg snapshot still looks allowed", 42L in staleCfg.whitelist)
        if (liveCfg != null) {
            // Would be the only path allowed to create mapping / send placeholder.
            gate.authorizeAndMutate(m.chatType, m.chatId, m.senderId) {
                chatService.mappings[m.chatId] = "conv-1"
            }
            client.sendMessage(m.chatId, "placeholder")
        }

        assertEquals(0, chatService.mappings.size)
        assertNull(chatService.mappings[42L])
        assertTrue(client.sentMessages.isEmpty())
    }

    @Test
    fun `slash command recheck rejects after revocation before dispatch`() = runBlocking {
        val prefsFlow = MutableStateFlow(config(whitelist = setOf(42L)))
        val gate = TelegramAuthGate { prefsFlow.value }
        val client = FakeTelegramClient()
        val m = privateMessage(text = "/model")
        var commandDispatches = 0

        // Entry check passes under the old config.
        assertNotNull(gate.currentAuthorizedConfig(m.chatType, m.chatId, m.senderId))

        // Revoke before the pre-command re-read.
        prefsFlow.value = prefsFlow.value.copy(whitelist = setOf(99L))
        val commandCfg = gate.currentAuthorizedConfig(m.chatType, m.chatId, m.senderId)
        assertNull(commandCfg)
        if (commandCfg != null) {
            commandDispatches++
            client.sendMessage(m.chatId, "switched model")
        }

        assertEquals(0, commandDispatches)
        assertTrue(client.sentMessages.isEmpty())
    }

    @Test
    fun `callback recheck requires whitelisted sender and live enabled config`() = runBlocking {
        val prefsFlow = MutableStateFlow(config(whitelist = setOf(-100123L)))
        val gate = TelegramAuthGate { prefsFlow.value }
        val client = FakeTelegramClient()
        var callbackActions = 0
        val cq = callback(chatType = TelegramChatType.SUPERGROUP, chatId = -100123L, senderId = 7L)

        val groupDenied = gate.currentAuthorizedConfig(cq.chatType, cq.chatId, cq.senderId)
        assertNull("group chat id alone must not authorize a non-whitelisted member", groupDenied)
        if (groupDenied != null) {
            callbackActions++
            client.answeredCallbacks += cq.callbackQueryId
        }

        // Whitelisted sender is allowed.
        prefsFlow.value = prefsFlow.value.copy(whitelist = setOf(-100123L, 7L))
        val senderAllowed = gate.currentAuthorizedConfig(cq.chatType, cq.chatId, cq.senderId)
        assertNotNull(senderAllowed)
        if (senderAllowed != null) callbackActions++

        // Disabling the bot revokes in-flight callback before action.
        prefsFlow.value = prefsFlow.value.copy(enabled = false)
        val disabledDenied = gate.currentAuthorizedConfig(cq.chatType, cq.chatId, cq.senderId)
        assertNull(disabledDenied)

        assertEquals(1, callbackActions)
        assertTrue(client.answeredCallbacks.isEmpty())
    }

    @Test
    fun `dangerous model command in group requires whitelisted sender not just group chat id`() = runBlocking {
        val prefsFlow = MutableStateFlow(config(whitelist = setOf(-100123L)))
        val gate = TelegramAuthGate { prefsFlow.value }
        val command = TelegramIncomingMessage(
            updateId = 3L,
            messageId = 30L,
            chatId = -100123L,
            senderId = 7L,
            text = "/model",
            chatType = TelegramChatType.SUPERGROUP,
        )

        assertNull(
            "non-whitelisted group member cannot run /model",
            gate.currentAuthorizedConfig(command.chatType, command.chatId, command.senderId),
        )

        prefsFlow.value = prefsFlow.value.copy(whitelist = setOf(-100123L, 7L))
        assertNotNull(
            "whitelisted sender can run /model in group",
            gate.currentAuthorizedConfig(command.chatType, command.chatId, command.senderId),
        )
    }

    @Test
    fun `watcher revoke invalidates old handler generation and mapping cannot resurrect`() = runBlocking {
        val prefsFlow = MutableStateFlow(config(whitelist = setOf(42L)))
        val gate = TelegramAuthGate { prefsFlow.value }
        val client = FakeTelegramClient()
        val chatService = FakeChatService()
        val m = privateMessage()
        val epochAtTurnStart = gate.generationFor(m.chatId)

        // Turn creates its mapping while authorized.
        assertTrue(
            gate.authorizeAndMutate(m.chatType, m.chatId, m.senderId, expectedGeneration = epochAtTurnStart) {
                chatService.mappings[m.chatId] = "conv-1"
            }
        )
        assertNotNull(chatService.mappings[m.chatId])

        // Watcher reacts to whitelist revocation: bump generation, cancel owned turn, drop mapping.
        prefsFlow.value = prefsFlow.value.copy(whitelist = emptySet())
        gate.bumpGeneration(m.chatId)
        chatService.stopGenerationForOwnedTurn(m.chatId)
        assertEquals(1, chatService.stopOwnedTurnCalls)
        assertNull(chatService.mappings[m.chatId])

        // Old in-flight handler tries to write back with its stale generation/cfg.
        val revived = gate.authorizeAndMutate(
            chatType = m.chatType,
            chatId = m.chatId,
            senderId = m.senderId,
            expectedGeneration = epochAtTurnStart,
        ) {
            chatService.mappings[m.chatId] = "conv-resurrected"
        }
        if (revived) client.sendMessage(m.chatId, "reply")
        assertFalse(revived)
        assertNull(chatService.mappings[m.chatId])
        assertTrue(client.sentMessages.isEmpty())
    }
}
