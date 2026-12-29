package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.service.TelegramBotService.Companion.ApprovalPromptRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-09 failure cleanup: a prompt send that Telegram rejects (or that returns no
 * message_id) must revoke its short callback token and cancel the pending tool / notify
 * the user instead of leaving the turn parked forever. Unauthorized actors get no message.
 */
class TelegramInteractivePromptTest {

    @After
    fun tearDown() {
        TelegramCallbackTokenRegistry.clear()
    }

    @Test
    fun `delivered message id is parsed from response`() = runBlocking {
        val delivery = deliverTelegramPromptMessage {
            buildJsonObject { put("message_id", 1234L) }
        }
        assertTrue(delivery is TelegramPromptDelivery.Delivered)
        assertEquals(1234L, (delivery as TelegramPromptDelivery.Delivered).messageId)
    }

    @Test
    fun `missing or non-numeric message id is a failure`() = runBlocking {
        val missing = deliverTelegramPromptMessage { buildJsonObject { } }
        assertTrue(missing is TelegramPromptDelivery.Failed)

        val wrongType = deliverTelegramPromptMessage {
            buildJsonObject { put("message_id", buildJsonObject { put("nested", 1) }) }
        }
        assertTrue(wrongType is TelegramPromptDelivery.Failed)
        assertNull((wrongType as TelegramPromptDelivery.Failed).error)
    }

    @Test
    fun `send exception is captured as failure`() = runBlocking {
        val delivery = deliverTelegramPromptMessage {
            throw IllegalStateException("telegram rejected keyboard")
        }
        assertTrue(delivery is TelegramPromptDelivery.Failed)
        assertEquals(
            "telegram rejected keyboard",
            (delivery as TelegramPromptDelivery.Failed).error?.message,
        )
    }

    @Test
    fun `cleanup removes token notifies user and cancels pending tool`() = runBlocking {
        var tokenRemoved = false
        var notified = false
        var cancelled = false
        val result = cleanupFailedInteractivePrompt(
            authorized = { true },
            cleanupToken = { tokenRemoved = true },
            notifyUser = {
                notified = true
                assertTrue(APPROVAL_PROMPT_DELIVERY_FAILED_TEXT.contains("cancelled"))
            },
            cancelPendingTool = { cancelled = true },
        )
        assertTrue(result)
        assertTrue(tokenRemoved)
        assertTrue(notified)
        assertTrue(cancelled)
    }

    @Test
    fun `failed follow up cannot clear a replacement prompt or cancel its tool`() = runBlocking {
        val claimed = cleanupFailedInteractivePrompt(
            authorized = { true },
            claimPending = { false },
            cleanupToken = { error("replacement token") },
            notifyUser = { error("replacement notification") },
            cancelPendingTool = { error("replacement tool") },
        )
        assertFalse(claimed)
    }

    @Test
    fun `cleanup revokes token but does not notify unauthorized actor`() = runBlocking {
        var tokenRemoved = false
        var notified = false
        var cancelled = false
        val result = cleanupFailedInteractivePrompt(
            authorized = { false },
            cleanupToken = { tokenRemoved = true },
            notifyUser = { notified = true },
            cancelPendingTool = { cancelled = true },
        )
        assertFalse(result)
        assertTrue(tokenRemoved)
        assertFalse("unauthorized/revoked chat must not receive a new message", notified)
        assertFalse("unauthorized cleanup must not resume/mutate pending approval", cancelled)
    }

    @Test
    fun `cleanup still cancels pending tool when user notice fails`() = runBlocking {
        var cancelled = false
        val result = cleanupFailedInteractivePrompt(
            authorized = { true },
            cleanupToken = {},
            notifyUser = { throw IllegalStateException("send failed too") },
            cancelPendingTool = { cancelled = true },
        )
        assertTrue(result)
        assertTrue(cancelled)
    }

    @Test
    fun `failed prompt flow clears short token so stale button is expired`() = runBlocking {
        val longId = "call_" + "z".repeat(90)
        val keyboard = buildApprovalKeyboard(longId, "workspace_shell")
        val callback = keyboard.toString()
        val tokenRef = Regex("""apv:1:(~t:[A-Za-z0-9_-]+)""").find(callback)?.groupValues?.get(1)
        assertNotNull("expected short token in keyboard: $callback", tokenRef)
        assertEquals(longId, TelegramCallbackTokenRegistry.resolve(tokenRef!!))
        // Simulate send failure cleanup.
        val result = cleanupFailedInteractivePrompt(
            authorized = { true },
            cleanupToken = {
                TelegramCallbackTokenRegistry.removeForToolCall(longId)
                ApprovalPromptRegistry.clear(longId)
            },
            notifyUser = {},
            cancelPendingTool = {},
        )
        assertTrue(result)
        assertEquals(0, TelegramCallbackTokenRegistry.count())
        assertNull(TelegramCallbackTokenRegistry.resolve(tokenRef))
        assertNull("stale button must resolve as expired", parseApprovalCallbackData("apv:1:$tokenRef"))
    }

    @Test
    fun `clarify question delivery deletes orphan when revoked after send`() = runBlocking {
        var deleted: Long? = null
        var delivered = false
        var revoked = false
        var failed = false
        val accepted = handleTelegramClarifyQuestionDelivery(
            delivery = TelegramPromptDelivery.Delivered(55L),
            authorized = { false },
            deleteOrphanMessage = { deleted = it },
            onDelivered = { delivered = true },
            onFailed = { failed = true },
            onRevoked = { revoked = true },
        )
        assertFalse(accepted)
        assertTrue("orphan message must be deleted", deleted == 55L)
        assertTrue(revoked)
        assertFalse(delivered)
        assertFalse(failed)
    }

    @Test
    fun `clarify question delivery records message only when still authorized`() = runBlocking {
        var deleted: Long? = null
        var deliveredId: Long? = null
        val accepted = handleTelegramClarifyQuestionDelivery(
            delivery = TelegramPromptDelivery.Delivered(66L),
            authorized = { true },
            deleteOrphanMessage = { deleted = it },
            onDelivered = { deliveredId = it },
            onFailed = {},
        )
        assertTrue(accepted)
        assertTrue("message id must be recorded", deliveredId == 66L)
        assertNull(deleted)
    }

    @Test
    fun `clarify text prompt rolls back awaiting text and cancels pending tool on send failure`() = runBlocking {
        var awaiting: Boolean? = null
        var removed = false
        var tokenCleaned = false
        var notified = false
        var cancelled = false
        val awaitingResult = applyTelegramClarifyTextPromptResult(
            delivery = TelegramPromptDelivery.Failed(IllegalStateException("send failed")),
            authorized = { !removed },
            deleteMessage = {},
            setAwaitingText = { awaiting = it },
            removePending = { removed = true; true },
            cleanupToken = { tokenCleaned = true },
            notifyUser = { notified = true },
            cancelPendingTool = { cancelled = true },
        )
        assertFalse(awaitingResult)
        assertTrue("awaitingText must be false", awaiting == false)
        assertTrue(removed)
        assertTrue(tokenCleaned)
        assertTrue(notified)
        assertTrue(cancelled)
    }

    @Test
    fun `clarify text prompt deletes orphan and drops pending when revoked after send`() = runBlocking {
        var awaiting: Boolean? = null
        var deleted: Long? = null
        var removed = false
        var tokenCleaned = false
        var cancelled = false
        val awaitingResult = applyTelegramClarifyTextPromptResult(
            delivery = TelegramPromptDelivery.Delivered(77L),
            authorized = { false },
            deleteMessage = { deleted = it },
            setAwaitingText = { awaiting = it },
            removePending = { removed = true; true },
            cleanupToken = { tokenCleaned = true },
            notifyUser = {},
            cancelPendingTool = { cancelled = true },
        )
        assertFalse(awaitingResult)
        assertTrue("orphan prompt must be deleted", deleted == 77L)
        assertTrue("awaitingText must be false", awaiting == false)
        assertTrue(removed)
        assertTrue(tokenCleaned)
        assertFalse("revoked text prompt must not cancel/resume pending tool", cancelled)
    }

    @Test
    fun `clarify text prompt enables text capture only for authorized delivery`() = runBlocking {
        var awaiting: Boolean? = null
        var removed = false
        val awaitingResult = applyTelegramClarifyTextPromptResult(
            delivery = TelegramPromptDelivery.Delivered(88L),
            authorized = { true },
            deleteMessage = {},
            setAwaitingText = { awaiting = it },
            removePending = { removed = true; true },
            cleanupToken = {},
            notifyUser = {},
            cancelPendingTool = {},
        )
        assertTrue(awaitingResult)
        assertTrue("awaitingText must be true", awaiting == true)
        assertFalse(removed)
    }

    @Test
    fun `expired approval cleanup ownership protects another chat entry and token`() {
        val toolCallId = "toolu_cross_chat_" + "c".repeat(80)
        val token = TelegramCallbackTokenRegistry.register(
            toolCallId,
            protectActive = true,
            chatId = 101L,
        )
        ApprovalPromptRegistry.register(toolCallId, chatId = 101L, messageId = 55L)
        val approvalChatId = ApprovalPromptRegistry.get(toolCallId)?.chatId
        val tokenChatId = TelegramCallbackTokenRegistry.ownerChatIdForToken(token)
        assertEquals(101L, approvalChatId)
        assertEquals(101L, tokenChatId)

        assertFalse(
            "a foreign chat tap must not clean another chat's approval",
            shouldCleanupExpiredApprovalForChat(
                callbackChatId = 202L,
                approvalChatId = approvalChatId,
                tokenChatId = tokenChatId,
                hasChatMapping = true,
            ),
        )
        assertEquals(
            "cross-chat rejection must leave the live approval entry intact",
            toolCallId,
            ApprovalPromptRegistry.get(toolCallId)?.let { toolCallId },
        )
        assertNotNull(ApprovalPromptRegistry.get(toolCallId))
        assertEquals(toolCallId, TelegramCallbackTokenRegistry.resolve(token))
        assertTrue(
            shouldCleanupExpiredApprovalForChat(
                callbackChatId = 101L,
                approvalChatId = approvalChatId,
                tokenChatId = tokenChatId,
                hasChatMapping = true,
            ),
        )
        ApprovalPromptRegistry.clear(toolCallId)

        TelegramCallbackTokenRegistry.clear()
        val tokenOnlyId = "toolu_cross_token_" + "t".repeat(80)
        val tokenOnly = TelegramCallbackTokenRegistry.register(
            tokenOnlyId,
            protectActive = true,
            chatId = 303L,
        )
        assertFalse(
            shouldCleanupExpiredApprovalForChat(
                callbackChatId = 101L,
                approvalChatId = null,
                tokenChatId = TelegramCallbackTokenRegistry.ownerChatIdForToken(tokenOnly),
                hasChatMapping = true,
            ),
        )
        assertTrue(
            shouldCleanupExpiredApprovalForChat(
                callbackChatId = 303L,
                approvalChatId = null,
                tokenChatId = TelegramCallbackTokenRegistry.ownerChatIdForToken(tokenOnly),
                hasChatMapping = false,
            ),
        )
        assertFalse(
            "no approval/token owner and no chat mapping cannot validate ownership",
            shouldCleanupExpiredApprovalForChat(
                callbackChatId = 101L,
                approvalChatId = null,
                tokenChatId = null,
                hasChatMapping = false,
            ),
        )
        assertTrue(
            "legacy raw id fallback uses the live chat mapping",
            shouldCleanupExpiredApprovalForChat(
                callbackChatId = 101L,
                approvalChatId = null,
                tokenChatId = null,
                hasChatMapping = true,
            ),
        )
        TelegramCallbackTokenRegistry.clear()
    }

    @Test
    fun `expired clarify cleanup never removes another chat token`() {
        val pending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()
        val entry = ClarifyPending(
            chatId = 101L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-other-chat",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A"))),
        )
        pending[entry.toolCallId] = entry

        assertEquals(
            ExpiredClarifyCleanupPlan.CrossChat,
            planExpiredClarifyCleanup(entry.toolCallId, callbackChatId = 202L, clarifyPending = pending),
        )
        assertTrue("cross-chat cleanup must leave the live entry intact", pending.containsKey(entry.toolCallId))

        val cancelPlan = planExpiredClarifyCleanup(entry.toolCallId, callbackChatId = 101L, clarifyPending = pending)
        assertEquals(entry, (cancelPlan as ExpiredClarifyCleanupPlan.Cancel).entry)
        assertEquals(
            ExpiredClarifyCleanupPlan.MissingEntry("call-missing"),
            planExpiredClarifyCleanup("call-missing", 101L, pending),
        )
        assertEquals(ExpiredClarifyCleanupPlan.UnknownToken, planExpiredClarifyCleanup(null, 101L, pending))
    }

    @Test
    fun `abandon clarify for chat removes only chat entries and notifies cancellation hook`() = runBlocking {
        val pending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()
        val entry = ClarifyPending(
            chatId = 101L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-abandoned",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A"))),
        )
        entry.awaitingText = true
        pending[entry.toolCallId] = entry
        val other = ClarifyPending(
            chatId = 202L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-other",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A"))),
        )
        other.awaitingText = true
        pending[other.toolCallId] = other

        val abandoned = mutableListOf<ClarifyPending>()
        val removed = abandonClarifyForChat(101L, pending) { abandoned += it }
        assertEquals(1, removed)
        assertEquals(listOf(entry), abandoned)
        assertFalse(entry.awaitingText)
        assertFalse("abandoned entry must be removed", pending.containsKey(entry.toolCallId))
        assertTrue("other chat entry must stay", pending.containsKey(other.toolCallId))
        assertTrue("other chat awaitingText untouched", other.awaitingText)

        assertEquals("second call is idempotent", 0, abandonClarifyForChat(101L, pending) { abandoned += it })
        assertEquals(1, abandoned.size)
    }

    @Test
    fun `multi option clarify plus plain text abandons prompt and asks resend`() {
        val pending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()
        val entry = ClarifyPending(
            chatId = 101L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-multi",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A", "B"))),
        )
        pending[entry.toolCallId] = entry
        assertEquals(
            TelegramIncomingClarifyAction.AbandonPendingClarify,
            decideTelegramIncomingClarifyAction(101L, "hello new topic", pending),
        )
        assertEquals(
            TelegramIncomingClarifyAction.ContinueNewTurn,
            decideTelegramIncomingClarifyAction(202L, "hello", pending),
        )
        entry.awaitingText = true
        assertEquals(
            TelegramIncomingClarifyAction.ResolveTextAnswer,
            decideTelegramIncomingClarifyAction(101L, "my answer", pending),
        )
        assertEquals(
            TelegramIncomingClarifyAction.AbandonPendingClarify,
            decideTelegramIncomingClarifyAction(101L, "   ", pending),
        )
        assertTrue(CLARIFY_ABANDONED_BY_NEW_MESSAGE_TEXT.contains("resend"))
    }

    @Test
    fun `new message abandons multi option clarify by stopping owned turn before clearing`() = runBlocking {
        val pending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()
        val entry = ClarifyPending(
            chatId = 101L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-abandon-flow",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A", "B"))),
        )
        pending[entry.toolCallId] = entry
        val events = mutableListOf<String>()
        val handled = stopAndClearAbandonedClarify(
            chatId = 101L,
            pending = pending,
            conversationId = entry.convId,
            stopOwnedTurn = { chat, conv ->
                events += "stop:$chat:$conv"
                true
            },
            cancelTurnJob = { events += "cancel" },
            clearClarify = {
                events += "clear"
                pending.remove(entry.toolCallId, entry)
            },
        )
        assertTrue(handled)
        assertEquals(
            listOf("stop:101:${entry.convId}", "cancel", "clear"),
            events,
        )
        assertTrue(pending.isEmpty())

        assertFalse(
            stopAndClearAbandonedClarify(
                chatId = 202L,
                pending = pending,
                conversationId = entry.convId,
                stopOwnedTurn = { _, _ ->
                    events += "unexpected-stop"
                    true
                },
                cancelTurnJob = { events += "unexpected-cancel" },
                clearClarify = { events += "unexpected-clear" },
            ),
        )
        assertEquals(3, events.size)

        // If share MAIN_BOT belongs to the phone, stopOwnedTurn returns false; the Telegram
        // handler/clarify prompt are still cleaned without touching the phone turn.
        val phoneProtected = ClarifyPending(
            chatId = 303L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-abandon-phone",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A"))),
        )
        pending[phoneProtected.toolCallId] = phoneProtected
        val phoneEvents = mutableListOf<String>()
        assertTrue(
            stopAndClearAbandonedClarify(
                chatId = 303L,
                pending = pending,
                conversationId = phoneProtected.convId,
                stopOwnedTurn = { _, _ ->
                    phoneEvents += "stop-denied"
                    false
                },
                cancelTurnJob = { phoneEvents += "cancel" },
                clearClarify = {
                    phoneEvents += "clear"
                    pending.remove(phoneProtected.toolCallId, phoneProtected)
                },
            ),
        )
        assertEquals(listOf("stop-denied", "cancel", "clear"), phoneEvents)
        assertTrue(pending.isEmpty())
    }

    @Test
    fun `clarify pending cancellation decision protects phone turns and shutdown`() {
        assertTrue(
            shouldCancelClarifyPendingTool(
                cancelPendingTools = true,
                shuttingDown = false,
                isPending = true,
            ),
        )
        assertFalse(
            shouldCancelClarifyPendingTool(
                cancelPendingTools = false,
                shuttingDown = false,
                isPending = true,
            ),
        )
        assertFalse(
            shouldCancelClarifyPendingTool(
                cancelPendingTools = true,
                shuttingDown = true,
                isPending = true,
            ),
        )
        assertFalse(
            shouldCancelClarifyPendingTool(
                cancelPendingTools = true,
                shuttingDown = false,
                isPending = false,
            ),
        )
    }

    @Test
    fun `clarify callback revalidation rejects stale entry after new command`() = runBlocking {
        val pending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()
        val convId = kotlin.uuid.Uuid.random()
        val entry = ClarifyPending(
            chatId = 101L,
            convId = convId,
            toolCallId = "call-race",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A"))),
        )
        pending[entry.toolCallId] = entry
        val convText = convId.toString()
        assertTrue(isClarifyEntryStillCurrent(entry, pending, 101L, convText, resumeAllowed = true))
        assertFalse(
            "other chat must fail",
            isClarifyEntryStillCurrent(entry, pending, 202L, convText, resumeAllowed = true),
        )
        assertFalse(
            "changed mapping must fail",
            isClarifyEntryStillCurrent(entry, pending, 101L, null, resumeAllowed = true),
        )
        assertFalse(
            "epoch bump must fail",
            isClarifyEntryStillCurrent(entry, pending, 101L, convText, resumeAllowed = false),
        )

        val replacement = ClarifyPending(101L, convId, entry.toolCallId, entry.questions)
        pending[entry.toolCallId] = replacement
        assertFalse(
            "different entry object for same id must fail",
            isClarifyEntryStillCurrent(entry, pending, 101L, convText, resumeAllowed = true),
        )

        // Simulate /new clearing the entry, deleting the mapping and bumping the epoch while the
        // callback was suspended after sending: the orphan prompt must be deleted, not kept.
        pending.remove(entry.toolCallId)
        val deleted = mutableListOf<Long>()
        var delivered = false
        var awaiting: Boolean? = null
        val accepted = handleTelegramClarifyQuestionDelivery(
            delivery = TelegramPromptDelivery.Delivered(901L),
            authorized = {
                isClarifyEntryStillCurrent(entry, pending, 101L, null, resumeAllowed = false)
            },
            deleteOrphanMessage = { deleted += it },
            onDelivered = { delivered = true },
            onFailed = {},
        )
        assertFalse(accepted)
        assertFalse(delivered)
        assertEquals(listOf(901L), deleted)

        val awaitingText = applyTelegramClarifyTextPromptResult(
            delivery = TelegramPromptDelivery.Delivered(902L),
            authorized = { isClarifyEntryStillCurrent(entry, pending, 101L, null, false) },
            deleteMessage = { deleted += it },
            setAwaitingText = { awaiting = it },
            removePending = { pending.remove(entry.toolCallId, entry) },
            cleanupToken = {},
            notifyUser = {},
            cancelPendingTool = {},
        )
        assertFalse(awaitingText)
        assertTrue("awaitingText must be rolled back", awaiting == false)
        assertEquals(listOf(901L, 902L), deleted)
    }

    @Test
    fun `clear clarify for chat cleans token cancels pending ask_user and edits keyboard`() = runBlocking {
        val pending = java.util.concurrent.ConcurrentHashMap<String, ClarifyPending>()
        val entry = ClarifyPending(
            chatId = 101L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-clarify-abandoned",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A", "B"))),
        )
        entry.awaitingText = true
        entry.questionMessageId = 999L
        pending[entry.toolCallId] = entry
        val other = ClarifyPending(
            chatId = 202L,
            convId = kotlin.uuid.Uuid.random(),
            toolCallId = "call-clarify-other",
            questions = listOf(ClarifyQuestion("q0", "Pick", listOf("A"))),
        )
        pending[other.toolCallId] = other

        val cleanedTokens = mutableListOf<String>()
        val cancelledTools = mutableListOf<String>()
        val editedMessages = mutableListOf<Long>()
        val cleared = clearTelegramClarifyForChat(
            chatId = 101L,
            pending = pending,
            cleanupToken = { cleanedTokens += it },
            cancelPendingTool = { cancelledTools += it.toolCallId },
            editQuestionCancelled = { it.questionMessageId?.let(editedMessages::add) },
        )

        assertEquals(1, cleared)
        assertEquals(listOf("call-clarify-abandoned"), cleanedTokens)
        assertEquals(listOf("call-clarify-abandoned"), cancelledTools)
        assertEquals(listOf(999L), editedMessages)
        assertFalse(entry.awaitingText)
        assertTrue(pending.containsKey(other.toolCallId))
        assertFalse(pending.containsKey(entry.toolCallId))
    }
}
