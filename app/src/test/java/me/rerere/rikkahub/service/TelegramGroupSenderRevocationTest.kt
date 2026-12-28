package me.rerere.rikkahub.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.telegram.TelegramActiveSenderTracker
import me.rerere.rikkahub.data.telegram.TelegramAuthGate
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.planTelegramWhitelistRevocations
import me.rerere.rikkahub.data.telegram.shouldDeleteTelegramMappingOnWhitelistChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * P1-3 group active-sender revocation: multiple whitelisted senders in a group must all be
 * tracked, so removing an earlier sender (even after another sender sent a message) bumps the
 * chat generation and cancels the Telegram-owned turn/approval wait.
 */
class TelegramGroupSenderRevocationTest {

    private val token = "123456789:TEST_TOKEN_abcdef123456"
    private val groupId = -100123L

    private class FakeOwnedTurnChatService {
        val stopCalls = mutableListOf<Triple<Long, Uuid, Job?>>()

        fun stopGenerationForOwnedTurn(
            conversationId: Uuid,
            ownedJob: Job?,
            requestingTelegramChatId: Long,
        ): Boolean {
            stopCalls += Triple(requestingTelegramChatId, conversationId, ownedJob)
            return true
        }
    }

    private fun simulateWhitelistChange(
        chatId: Long,
        tracker: TelegramActiveSenderTracker,
        gate: TelegramAuthGate,
        newWhitelist: Set<Long>,
        activeJobs: ConcurrentHashMap<Long, Job>,
        turnJobs: ConcurrentHashMap<Long, Job>,
        ownedConversations: ConcurrentHashMap<Long, Uuid>,
        mappings: ConcurrentHashMap<Long, Uuid>,
        chatService: FakeOwnedTurnChatService,
    ): Set<Long> {
        val revoked = planTelegramWhitelistRevocations(setOf(chatId), newWhitelist) { id ->
            tracker.sendersFor(id)
        }
        runBlocking {
            for (id in revoked) {
                gate.bumpGeneration(id)
                if (id >= 0L) tracker.clearChat(id) else tracker.pruneToWhitelist(id, newWhitelist)
                val entries = captureTelegramTurnShutdownEntries(
                    activeGenerationJobsByChat = activeJobs,
                    turnJobs = turnJobs,
                    ownedTurnConversationByChat = ownedConversations,
                )
                stopTelegramTurnShutdownEntries(
                    entries = entries,
                    stopOwnedTurn = { chat, conv, job ->
                        chatService.stopGenerationForOwnedTurn(conv, job, chat)
                    },
                )
                if (shouldDeleteTelegramMappingOnWhitelistChange(id, newWhitelist)) {
                    mappings.remove(id)
                }
            }
        }
        return revoked
    }

    private fun runGroupScenario(removeSender: Long, remainingSender: Long) {
        val tracker = TelegramActiveSenderTracker()
        val senderA = 101L
        val senderB = 202L
        tracker.record(groupId, senderA)
        tracker.record(groupId, senderB)

        var config = TelegramBotConfig(
            token = token,
            enabled = true,
            whitelist = setOf(groupId, senderA, senderB),
        )
        val gate = TelegramAuthGate { config }
        val convId = Uuid.random()
        val activeJob = Job()
        val turnJob = Job()
        val activeJobs = ConcurrentHashMap<Long, Job>().apply { put(groupId, activeJob) }
        val turnJobs = ConcurrentHashMap<Long, Job>().apply { put(groupId, turnJob) }
        val ownedConversations = ConcurrentHashMap<Long, Uuid>().apply { put(groupId, convId) }
        val mappings = ConcurrentHashMap<Long, Uuid>().apply { put(groupId, convId) }
        val fakeChatService = FakeOwnedTurnChatService()
        val generationBefore = gate.generationFor(groupId)

        val newWhitelist = config.whitelist - removeSender
        config = config.copy(whitelist = newWhitelist)
        val revoked = simulateWhitelistChange(
            chatId = groupId,
            tracker = tracker,
            gate = gate,
            newWhitelist = newWhitelist,
            activeJobs = activeJobs,
            turnJobs = turnJobs,
            ownedConversations = ownedConversations,
            mappings = mappings,
            chatService = fakeChatService,
        )

        assertTrue("removing $removeSender must revoke active group chat", groupId in revoked)
        assertEquals(generationBefore + 1, gate.generationFor(groupId))
        assertTrue("owned generation job must be cancelled", activeJob.isCancelled)
        assertTrue("handler turn job must be cancelled", turnJob.isCancelled)
        assertEquals(1, fakeChatService.stopCalls.size)
        assertEquals(groupId, fakeChatService.stopCalls.single().first)
        assertEquals(convId, fakeChatService.stopCalls.single().second)
        assertEquals(activeJob, fakeChatService.stopCalls.single().third)
        assertTrue("group mapping survives while whitelist is non-empty", mappings.containsKey(groupId))
        assertEquals(setOf(remainingSender), tracker.sendersFor(groupId))
    }

    @Test
    fun `removing sender A after sender B messaged still cancels turn and bumps generation`() {
        runGroupScenario(removeSender = 101L, remainingSender = 202L)
    }

    @Test
    fun `removing sender B while sender A remains also cancels turn and bumps generation`() {
        runGroupScenario(removeSender = 202L, remainingSender = 101L)
    }

    @Test
    fun `group mapping is deleted when whitelist becomes empty`() {
        val tracker = TelegramActiveSenderTracker()
        tracker.record(groupId, 101L)
        val gate = TelegramAuthGate {
            TelegramBotConfig(token = token, enabled = true, whitelist = setOf(groupId, 101L))
        }
        val activeJob = Job()
        val activeJobs = ConcurrentHashMap<Long, Job>().apply { put(groupId, activeJob) }
        val turnJobs = ConcurrentHashMap<Long, Job>()
        val convId = Uuid.random()
        val ownedConversations = ConcurrentHashMap<Long, Uuid>().apply { put(groupId, convId) }
        val mappings = ConcurrentHashMap<Long, Uuid>().apply { put(groupId, convId) }
        val fakeChatService = FakeOwnedTurnChatService()

        val revoked = simulateWhitelistChange(
            chatId = groupId,
            tracker = tracker,
            gate = gate,
            newWhitelist = emptySet(),
            activeJobs = activeJobs,
            turnJobs = turnJobs,
            ownedConversations = ownedConversations,
            mappings = mappings,
            chatService = fakeChatService,
        )

        assertTrue(groupId in revoked)
        assertTrue(activeJob.isCancelled)
        assertTrue("empty whitelist drops group mapping", !mappings.containsKey(groupId))
        assertEquals(1, fakeChatService.stopCalls.size)
        assertTrue(tracker.sendersFor(groupId).isEmpty())
    }

    @Test
    fun `private chat revocation behavior is preserved`() {
        val tracker = TelegramActiveSenderTracker()
        tracker.record(42L, 42L)
        val gate = TelegramAuthGate {
            TelegramBotConfig(token = token, enabled = true, whitelist = setOf(42L))
        }
        assertTrue(planTelegramWhitelistRevocations(setOf(42L), setOf(99L)) { tracker.sendersFor(it) }.contains(42L))
        assertFalse(planTelegramWhitelistRevocations(setOf(42L), setOf(42L)) { tracker.sendersFor(it) }.contains(42L))
        gate.bumpGeneration(42L)
        assertEquals(1L, gate.generationFor(42L))
        assertTrue(shouldDeleteTelegramMappingOnWhitelistChange(42L, setOf(99L)))
    }

    @Test
    fun `TelegramAuthGate generation changes are independent per chat`() {
        val gate = TelegramAuthGate {
            TelegramBotConfig(token = token, enabled = true, whitelist = setOf(42L, 7L))
        }
        val beforeGroup = gate.generationFor(groupId)
        gate.bumpGeneration(groupId)
        assertEquals(beforeGroup + 1, gate.generationFor(groupId))
        assertEquals(0L, gate.generationFor(42L))
    }
}
