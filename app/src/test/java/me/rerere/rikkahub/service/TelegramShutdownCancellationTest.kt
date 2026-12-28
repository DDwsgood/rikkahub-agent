package me.rerere.rikkahub.service

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * P1-1 stop/disable path: the service scope cancellation must not strand appScope ChatService
 * generations. Capture cancels Telegram-owned jobs synchronously; the suspend owned-turn stop
 * runs through NonCancellable and preserves shared MAIN_BOT phone-turn ownership semantics.
 */
class TelegramShutdownCancellationTest {

    private class FakeChatService(
        private val activeTurnOrigin: ChatService.TurnOrigin,
        private val activeTelegramChatId: Long?,
        private val currentJob: Job?,
    ) {
        val stopCalls = mutableListOf<Triple<Long, Uuid, Job?>>()
        var ownedStops = 0

        fun stopGenerationForOwnedTurn(
            conversationId: Uuid,
            ownedJob: Job?,
            requestingTelegramChatId: Long,
        ) {
            stopCalls += Triple(requestingTelegramChatId, conversationId, ownedJob)
            if (shouldStopOwnedConversation(
                    conversationId = conversationId,
                    ownedJob = ownedJob,
                    currentJob = currentJob,
                    activeTurnOrigin = activeTurnOrigin,
                    activeTurnTelegramChatId = activeTelegramChatId,
                    requestingTelegramChatId = requestingTelegramChatId,
                )
            ) {
                ownedStops++
                currentJob?.cancel()
                ownedJob?.cancel()
            }
        }
    }

    @Test
    fun `capture cancels generation and turn jobs and clears tracking maps`() {
        val chatId = 42L
        val convId = Uuid.random()
        val activeJob = Job()
        val turnJob = Job()
        val activeJobs = ConcurrentHashMap<Long, Job>().apply { put(chatId, activeJob) }
        val turnJobs = ConcurrentHashMap<Long, Job>().apply { put(chatId, turnJob) }
        val ownedConversations = ConcurrentHashMap<Long, Uuid>().apply { put(chatId, convId) }

        val entries = captureTelegramTurnShutdownEntries(
            activeGenerationJobsByChat = activeJobs,
            turnJobs = turnJobs,
            ownedTurnConversationByChat = ownedConversations,
        )

        assertEquals(1, entries.size)
        assertEquals(chatId, entries.single().chatId)
        assertEquals(convId, entries.single().conversationId)
        assertEquals(activeJob, entries.single().ownedJob)
        assertTrue("generation job must be cancelled", activeJob.isCancelled)
        assertTrue("handler turn job must be cancelled", turnJob.isCancelled)
        assertTrue(activeJobs.isEmpty())
        assertTrue(turnJobs.isEmpty())
        assertTrue(ownedConversations.isEmpty())
    }

    @Test
    fun `shutdown stop delegates owned turn cancellation to ChatService with requesting chat id`() = runBlocking {
        val chatId = 42L
        val convId = Uuid.random()
        val ownedJob = Job()
        val fake = FakeChatService(
            activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
            activeTelegramChatId = chatId,
            currentJob = ownedJob,
        )
        val entries = listOf(TelegramTurnShutdownEntry(chatId, convId, ownedJob))

        val stopped = stopTelegramTurnShutdownEntries(
            entries = entries,
            stopOwnedTurn = { chat, conv, job ->
                fake.stopGenerationForOwnedTurn(conv, job, chat)
            },
        )

        assertEquals(1, stopped)
        assertEquals(1, fake.stopCalls.size)
        assertEquals(chatId, fake.stopCalls.single().first)
        assertEquals(convId, fake.stopCalls.single().second)
        assertEquals(ownedJob, fake.stopCalls.single().third)
        assertEquals(1, fake.ownedStops)
        assertTrue(ownedJob.isCancelled)
    }

    @Test
    fun `shutdown does not stop a phone-owned turn sharing MAIN_BOT`() = runBlocking {
        val telegramChatId = 101L
        val telegramOwnedJob = Job()
        val phoneJob = Job()
        val fake = FakeChatService(
            activeTurnOrigin = ChatService.TurnOrigin.APP,
            activeTelegramChatId = null,
            currentJob = phoneJob,
        )
        val entries = listOf(
            TelegramTurnShutdownEntry(telegramChatId, MAIN_BOT_CONVERSATION_ID, telegramOwnedJob),
        )

        val stopped = stopTelegramTurnShutdownEntries(
            entries = entries,
            stopOwnedTurn = { chat, conv, job ->
                fake.stopGenerationForOwnedTurn(conv, job, chat)
            },
        )

        assertEquals(0, stopped)
        assertEquals(1, fake.stopCalls.size)
        assertTrue("phone turn must stay alive", phoneJob.isActive)
        assertEquals("ChatService ownership decision keeps phone turn running", 0, fake.ownedStops)
        // The Telegram-owned handle itself may be cancelled, but the phone job is untouched.
        assertFalse(phoneJob.isCancelled)
    }

    @Test
    fun `shutdown resolves conversation id via mapping fallback when owned map was missing`() = runBlocking {
        val chatId = 77L
        val convId = Uuid.random()
        val fake = FakeChatService(
            activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
            activeTelegramChatId = chatId,
            currentJob = Job(),
        )
        val entries = listOf(TelegramTurnShutdownEntry(chatId, null, null))

        val stopped = stopTelegramTurnShutdownEntries(
            entries = entries,
            resolveConversationId = { id -> if (id == chatId) convId else null },
            stopOwnedTurn = { chat, conv, job ->
                fake.stopGenerationForOwnedTurn(conv, job, chat)
            },
        )

        assertEquals(1, stopped)
        assertEquals(convId, fake.stopCalls.single().second)
    }

    @Test
    fun `TelegramBotService onDestroy captures Telegram turns before cancelling service scope`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt").readText()
        val onDestroyStart = source.indexOf("override fun onDestroy()")
        val onDestroyEnd = source.indexOf("internal fun beginShutdownActiveTurns", onDestroyStart)
        assertTrue(onDestroyStart >= 0 && onDestroyEnd > onDestroyStart)
        val body = source.substring(onDestroyStart, onDestroyEnd)
        val captureIndex = body.indexOf("beginShutdownActiveTurns(\"onDestroy\")")
        val cancelIndex = body.indexOf("scope.cancel()")
        assertTrue("onDestroy must start shutdown cleanup", captureIndex >= 0)
        assertTrue("onDestroy must cancel service scope", cancelIndex >= 0)
        assertTrue("shutdown capture must run before scope cancellation", captureIndex < cancelIndex)
        assertTrue(
            "shutdown stop must run on an independent scope",
            body.contains("telegramTurnShutdownScope.launch") ||
                source.substring(onDestroyStart).contains("telegramTurnShutdownScope.launch {"),
        )
        assertTrue(source.contains("ownedTurnConversationByChat[m.chatId] = convId"))
    }

    private fun repoFile(path: String) = listOf(java.io.File(path), java.io.File("app/$path"))
        .firstOrNull { it.isFile }
        ?: error("could not find $path")
}
