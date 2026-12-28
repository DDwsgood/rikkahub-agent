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
        private val activeTurnOwnerToken: String? = null,
    ) {
        val stopCalls = mutableListOf<Triple<Long, Uuid, Job?>>()
        var ownedStops = 0
        var cancelledPhoneJob: Job? = null

        fun stopGenerationForOwnedTurn(
            conversationId: Uuid,
            ownedJob: Job?,
            requestingTelegramChatId: Long,
        ): Boolean {
            stopCalls += Triple(requestingTelegramChatId, conversationId, ownedJob)
            if (!shouldStopOwnedConversation(
                    conversationId = conversationId,
                    ownedJob = ownedJob,
                    currentJob = currentJob,
                    activeTurnOrigin = activeTurnOrigin,
                    activeTurnTelegramChatId = activeTelegramChatId,
                    requestingTelegramChatId = requestingTelegramChatId,
                    activeTurnOwnerToken = activeTurnOwnerToken,
                )
            ) {
                return false
            }
            ownedStops++
            currentJob?.cancel()
            ownedJob?.cancel()
            return true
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
    fun `telegram owner token marks MAIN_BOT turn owned before activeTurnOrigin is set`() {
        val chatId = 101L
        val ownerToken = telegramTurnOwnerToken(chatId)
        assertTrue(
            "matching Telegram owner token must own the turn even while origin is still APP",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = Job(),
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = chatId,
                activeTurnOwnerToken = ownerToken,
            ),
        )
        assertFalse(
            "another Telegram chat's token must not own this turn",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = Job(),
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = chatId,
                activeTurnOwnerToken = telegramTurnOwnerToken(202L),
            ),
        )
        assertFalse(
            "a phone turn without Telegram token must remain protected",
            shouldStopOwnedConversation(
                conversationId = MAIN_BOT_CONVERSATION_ID,
                ownedJob = null,
                currentJob = Job(),
                activeTurnOrigin = ChatService.TurnOrigin.APP,
                activeTurnTelegramChatId = null,
                requestingTelegramChatId = chatId,
                activeTurnOwnerToken = null,
            ),
        )
    }

    @Test
    fun `shutdown stops a freshly launched MAIN_BOT generation before activeTurnOrigin is set`() = runBlocking {
        val chatId = 101L
        val resumedJob = Job()
        val ownerToken = telegramTurnOwnerToken(chatId)
        val fake = FakeChatService(
            activeTurnOrigin = ChatService.TurnOrigin.APP,
            activeTelegramChatId = null,
            currentJob = resumedJob,
            activeTurnOwnerToken = ownerToken,
        )
        val entries = listOf(TelegramTurnShutdownEntry(chatId, MAIN_BOT_CONVERSATION_ID, null))

        val stopped = stopTelegramTurnShutdownEntries(
            entries = entries,
            stopOwnedTurn = { chat, conv, job ->
                fake.stopGenerationForOwnedTurn(conv, job, chat)
            },
        )

        assertEquals(1, stopped)
        assertTrue("fresh generation must be cancelled by owner token", resumedJob.isCancelled)
    }

    @Test
    fun `owned-turn stop helper stops approval-resumed generation and preserves phone turn`() = runBlocking {
        val chatId = 101L
        val initialCompletedJob = Job().apply { complete() }
        val resumedJob = Job()
        val activeJobs = ConcurrentHashMap<Long, Job>().apply { put(chatId, initialCompletedJob) }
        val ownedConversations = ConcurrentHashMap<Long, Uuid>().apply {
            put(chatId, MAIN_BOT_CONVERSATION_ID)
        }
        val fake = FakeChatService(
            activeTurnOrigin = ChatService.TurnOrigin.TELEGRAM,
            activeTelegramChatId = chatId,
            currentJob = resumedJob,
            activeTurnOwnerToken = telegramTurnOwnerToken(chatId),
        )

        val stopped = stopTelegramOwnedTurnForChat(
            chatId = chatId,
            fallbackConversationId = MAIN_BOT_CONVERSATION_ID,
            activeGenerationJobsByChat = activeJobs,
            ownedTurnConversationByChat = ownedConversations,
        ) { chat, conv, job ->
            fake.stopGenerationForOwnedTurn(conv, job, chat)
        }

        assertTrue(stopped)
        assertTrue("approval-resumed appScope generation must be cancelled", resumedJob.isCancelled)
        assertTrue("active job map must be cleared", activeJobs.isEmpty())
        assertTrue("owned conversation map must be cleared", ownedConversations.isEmpty())
        assertEquals(1, fake.stopCalls.size)
    }

    @Test
    fun `owned-turn stop helper does not stop phone generation sharing MAIN_BOT`() = runBlocking {
        val chatId = 101L
        val phoneJob = Job()
        val activeJobs = ConcurrentHashMap<Long, Job>()
        val ownedConversations = ConcurrentHashMap<Long, Uuid>().apply {
            put(chatId, MAIN_BOT_CONVERSATION_ID)
        }
        val fake = FakeChatService(
            activeTurnOrigin = ChatService.TurnOrigin.APP,
            activeTelegramChatId = null,
            currentJob = phoneJob,
            activeTurnOwnerToken = null,
        )

        val stopped = stopTelegramOwnedTurnForChat(
            chatId = chatId,
            fallbackConversationId = MAIN_BOT_CONVERSATION_ID,
            activeGenerationJobsByChat = activeJobs,
            ownedTurnConversationByChat = ownedConversations,
        ) { chat, conv, job ->
            fake.stopGenerationForOwnedTurn(conv, job, chat)
        }

        assertFalse(stopped)
        assertTrue("phone turn must stay active", phoneJob.isActive)
        assertEquals(0, fake.ownedStops)
    }

    @Test
    fun `started Telegram turn aborts and cancels fresh job when shutdown or coroutine cancelled`() {
        val shutdownJob = Job()
        assertTrue(
            cancelStartedTelegramTurnIfAborted(
                shuttingDown = true,
                coroutineActive = true,
                job = shutdownJob,
            ),
        )
        assertTrue(shutdownJob.isCancelled)

        val cancelledJob = Job()
        assertTrue(
            cancelStartedTelegramTurnIfAborted(
                shuttingDown = false,
                coroutineActive = false,
                job = cancelledJob,
            ),
        )
        assertTrue(cancelledJob.isCancelled)

        val liveJob = Job()
        assertFalse(
            cancelStartedTelegramTurnIfAborted(
                shuttingDown = false,
                coroutineActive = true,
                job = liveJob,
            ),
        )
        assertTrue(liveJob.isActive)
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
    fun `shutdown re-checks and stops a job that appeared after the first stop`() = runBlocking {
        val chatId = 101L
        val convId = MAIN_BOT_CONVERSATION_ID
        val initialJob = Job()
        val lateJob = Job()
        var stopCalls = 0
        var activeAfterFirstStop = false
        val stopped = stopTelegramTurnShutdownEntries(
            entries = listOf(TelegramTurnShutdownEntry(chatId, convId, initialJob)),
            stopOwnedTurn = { _, _, _ ->
                stopCalls++
                if (stopCalls == 1) {
                    initialJob.cancel()
                    activeAfterFirstStop = true
                    true
                } else {
                    lateJob.cancel()
                    activeAfterFirstStop = false
                    true
                }
            },
            hasActiveOwnedTurn = { _, _ -> activeAfterFirstStop },
        )

        assertEquals("one chat stopped", 1, stopped)
        assertEquals("second check must issue a second owner-scoped stop", 2, stopCalls)
        assertTrue(initialJob.isCancelled)
        assertTrue("late approval-resume job must be cancelled by the re-check", lateJob.isCancelled)
    }

    @Test
    fun `shutdown second check does not stop a phone turn`() = runBlocking {
        val chatId = 101L
        val convId = MAIN_BOT_CONVERSATION_ID
        val phoneJob = Job()
        val fake = FakeChatService(
            activeTurnOrigin = ChatService.TurnOrigin.APP,
            activeTelegramChatId = null,
            currentJob = phoneJob,
            activeTurnOwnerToken = null,
        )
        val stopped = stopTelegramTurnShutdownEntries(
            entries = listOf(TelegramTurnShutdownEntry(chatId, convId, null)),
            stopOwnedTurn = { chat, conv, job ->
                fake.stopGenerationForOwnedTurn(conv, job, chat)
            },
            hasActiveOwnedTurn = { _, _ -> false },
        )

        assertEquals(0, stopped)
        assertEquals(1, fake.stopCalls.size)
        assertTrue(phoneJob.isActive)
    }

    @Test
    fun `interrupted handler cleanup stops owned turn without active job and skips when not interrupted`() = runBlocking {
        val chatId = 101L
        val convId = Uuid.random()
        val calls = mutableListOf<Pair<Long, Uuid>>()
        assertFalse(
            stopOwnedTelegramTurnOnHandlerInterrupt(
                interrupted = false,
                chatId = chatId,
                conversationId = convId,
            ) { chat, conv ->
                calls += chat to conv
                true
            },
        )
        assertTrue("not-interrupted handler must not stop", calls.isEmpty())
        assertTrue(
            stopOwnedTelegramTurnOnHandlerInterrupt(
                interrupted = true,
                chatId = chatId,
                conversationId = convId,
            ) { chat, conv ->
                calls += chat to conv
                true
            },
        )
        assertEquals(listOf(chatId to convId), calls)
        assertFalse(
            stopOwnedTelegramTurnOnHandlerInterrupt(
                interrupted = true,
                chatId = chatId,
                conversationId = convId,
            ) { _, _ -> false },
        )
    }

    @Test
    fun `callback resume guard rejects shutdown or auth epoch change`() {
        assertTrue(isTelegramCallbackResumeAllowed(shuttingDown = false, entryEpoch = 3L, currentEpoch = 3L))
        assertFalse(isTelegramCallbackResumeAllowed(shuttingDown = true, entryEpoch = 3L, currentEpoch = 3L))
        assertFalse(isTelegramCallbackResumeAllowed(shuttingDown = false, entryEpoch = 3L, currentEpoch = 4L))
        assertFalse(
            "epoch captured before/after bump must never resume",
            isTelegramCallbackResumeAllowed(shuttingDown = false, entryEpoch = 0L, currentEpoch = 1L),
        )
    }

    @Test
    fun `new reset and scratchpad commands stop owned turns instead of stale active job only`() {
        val commandSource = repoFile("src/main/java/me/rerere/rikkahub/service/TelegramCommandHandlers.kt").readText()
        val resetStart = commandSource.indexOf("internal suspend fun TelegramBotService.handleResetCommand(")
        val resetEnd = commandSource.indexOf("internal fun Settings.telegramActiveAssistant", resetStart)
        assertTrue("could not locate handleResetCommand", resetStart >= 0 && resetEnd > resetStart)
        val resetBody = commandSource.substring(resetStart, resetEnd)
        assertTrue("handleResetCommand must stop the owned turn", resetBody.contains("stopOwnedTelegramTurnForChat("))
        assertFalse(
            "handleResetCommand must not rely on stale activeGenerationJobsByChat.remove(...).cancel()",
            resetBody.contains("activeGenerationJobsByChat.remove(chatId)?.cancel()"),
        )

        val serviceSource = repoFile("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt").readText()
        val scratchStart = serviceSource.indexOf("private suspend fun handleNewScratchpadCommand(")
        val scratchEnd = serviceSource.indexOf("private suspend fun handleReconnectMainCommand(", scratchStart)
        assertTrue("could not locate handleNewScratchpadCommand", scratchStart >= 0 && scratchEnd > scratchStart)
        val scratchBody = serviceSource.substring(scratchStart, scratchEnd)
        assertTrue("handleNewScratchpadCommand must stop the owned turn", scratchBody.contains("stopOwnedTelegramTurnForChat("))
        assertFalse(
            "handleNewScratchpadCommand must not directly cancel only activeGenerationJobsByChat",
            scratchBody.contains("activeGenerationJobsByChat.remove(chatId)?.cancel()"),
        )
        val lockedStart = serviceSource.indexOf("private suspend fun handleLlmTurnLocked(")
        val lockedEnd = serviceSource.indexOf("private fun buildAgentContextPreamble", lockedStart)
        assertTrue("could not locate handleLlmTurnLocked", lockedStart >= 0 && lockedEnd > lockedStart)
        val lockedBody = serviceSource.substring(lockedStart, lockedEnd)
        assertTrue(
            "loop authorization revocation must stop owned turn",
            Regex("""this\.stopOwnedTelegramTurnForChat\(m\.chatId, convId\)""").findAll(lockedBody).count() >= 2,
        )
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
        val shutdownStart = source.indexOf("internal fun beginShutdownActiveTurns(")
        val shutdownEnd = source.indexOf("private suspend fun watchPendingEscalationsForTelegram(", shutdownStart)
        assertTrue(shutdownStart >= 0 && shutdownEnd > shutdownStart)
        val shutdownBody = source.substring(shutdownStart, shutdownEnd)
        assertTrue(
            "shutdown stop must run on an independent scope",
            shutdownBody.contains("telegramTurnShutdownScope.launch") ||
                body.contains("telegramTurnShutdownScope.launch"),
        )
        assertTrue(
            "shutdown stop must pass the owned-turn second check",
            shutdownBody.contains("hasActiveOwnedTurn") && shutdownBody.contains("hasActiveOwnedTelegramTurn"),
        )
        val lockedStart = source.indexOf("private suspend fun handleLlmTurnLocked(")
        val lockedEnd = source.indexOf("private fun buildAgentContextPreamble", lockedStart)
        val lockedBody = source.substring(lockedStart, lockedEnd)
        assertTrue(lockedBody.contains("ownedTurnConversationByChat[m.chatId] = convId"))
        assertTrue("headless mark must be released in finally", lockedBody.contains("finally") &&
            lockedBody.contains("HeadlessConversations.releaseBrowserHeadless(convId, browserHeadlessToken)"))
    }

    private fun repoFile(path: String) = listOf(java.io.File(path), java.io.File("app/$path"))
        .firstOrNull { it.isFile }
        ?: error("could not find $path")
}
