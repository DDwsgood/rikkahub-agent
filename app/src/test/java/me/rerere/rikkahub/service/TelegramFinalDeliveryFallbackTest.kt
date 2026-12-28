package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.telegram.TelegramApiException
import me.rerere.rikkahub.data.telegram.TelegramEditOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-10: final reply delivery must fall back to delete + chunked resend when placeholder
 * editing fails, while treating "message is not modified" as already delivered (no duplicate).
 */
class TelegramFinalDeliveryFallbackTest {

    private data class EditCall(val messageId: Long, val text: String, val parseMode: String?)

    private class FakeDeliveryClient(
        private val deleteResult: Boolean = true,
        private val sendResult: Boolean = true,
        private val editHandler: suspend (EditCall) -> TelegramEditOutcome?,
    ) {
        val edits = mutableListOf<EditCall>()
        val deleted = mutableListOf<Long>()
        val sendChunkedCalls = mutableListOf<String>()
        val deliveredChunks = mutableListOf<String>()

        suspend fun deliver(placeholderId: Long, finalReply: String): TelegramFinalDeliveryOutcome =
            deliverFinalReplyWithPlaceholderFallback(
                placeholderId = placeholderId,
                finalReply = finalReply,
                editMessage = { messageId, text, parseMode ->
                    val call = EditCall(messageId, text, parseMode)
                    edits += call
                    editHandler(call)
                },
                deleteMessage = { messageId ->
                    deleted += messageId
                    deleteResult
                },
                sendChunked = { text ->
                    sendChunkedCalls += text
                    if (!sendResult) {
                        false
                    } else {
                        deliveredChunks += chunkForTelegram(text, 3500)
                        true
                    }
                },
            )
    }

    private fun edited() = TelegramEditOutcome.Edited(JsonObject(emptyMap()))

    @Test
    fun `successful html edit sends once`() = runBlocking {
        val fake = FakeDeliveryClient(editHandler = { edited() })
        val outcome = fake.deliver(77L, "hello **world**")
        assertEquals(TelegramFinalDeliveryOutcome.EDITED, outcome)
        assertEquals(1, fake.edits.size)
        assertEquals(77L, fake.edits.single().messageId)
        assertEquals("HTML", fake.edits.single().parseMode)
        assertTrue(fake.deleted.isEmpty())
        assertTrue(fake.sendChunkedCalls.isEmpty())
    }

    @Test
    fun `message is not modified counts as success and does not resend`() = runBlocking {
        val fake = FakeDeliveryClient(editHandler = { TelegramEditOutcome.NotModified })
        val outcome = fake.deliver(77L, "already shown")
        assertEquals(TelegramFinalDeliveryOutcome.NOT_MODIFIED, outcome)
        assertEquals(1, fake.edits.size)
        assertEquals("HTML", fake.edits.single().parseMode)
        assertTrue("must not try plain edit", fake.edits.size == 1)
        assertTrue("must not delete placeholder", fake.deleted.isEmpty())
        assertTrue("must not resend duplicate", fake.sendChunkedCalls.isEmpty())
    }

    @Test
    fun `null edits delete placeholder and resend final reply`() = runBlocking {
        val fake = FakeDeliveryClient(editHandler = { null })
        val finalReply = "line1\nline2"
        val outcome = fake.deliver(77L, finalReply)
        assertEquals(TelegramFinalDeliveryOutcome.RESENT, outcome)
        assertEquals(2, fake.edits.size)
        assertEquals("HTML", fake.edits[0].parseMode)
        assertNull(fake.edits[1].parseMode)
        assertEquals("plain fallback must preserve newline", "line1\nline2", fake.edits[1].text)
        assertEquals(listOf(77L), fake.deleted)
        assertEquals(listOf(finalReply), fake.sendChunkedCalls)
        assertEquals(listOf(finalReply), fake.deliveredChunks)
    }

    @Test
    fun `edit exception falls back to delete and resend`() = runBlocking {
        val fake = FakeDeliveryClient(editHandler = {
            throw TelegramApiException(403, "Forbidden: message can't be edited")
        })
        val outcome = fake.deliver(77L, "final answer")
        assertEquals(TelegramFinalDeliveryOutcome.RESENT, outcome)
        assertEquals(2, fake.edits.size)
        assertEquals(listOf(77L), fake.deleted)
        assertEquals(listOf("final answer"), fake.deliveredChunks)
    }

    @Test
    fun `html rejection retries plain edit and succeeds without resend`() = runBlocking {
        val fake = FakeDeliveryClient(editHandler = { call ->
            if (call.parseMode == "HTML") TelegramEditOutcome.SoftFailed else edited()
        })
        val outcome = fake.deliver(77L, "**bold** text")
        assertEquals(TelegramFinalDeliveryOutcome.EDITED, outcome)
        assertEquals(2, fake.edits.size)
        assertEquals("bold text", fake.edits[1].text)
        assertTrue(fake.deleted.isEmpty())
        assertTrue(fake.sendChunkedCalls.isEmpty())
    }

    @Test
    fun `message_too_long then not modified plain edit is treated as success`() = runBlocking {
        val fake = FakeDeliveryClient(editHandler = { call ->
            if (call.parseMode == "HTML") TelegramEditOutcome.SoftFailed else TelegramEditOutcome.NotModified
        })
        val outcome = fake.deliver(77L, "same text")
        assertEquals(TelegramFinalDeliveryOutcome.NOT_MODIFIED, outcome)
        assertEquals(2, fake.edits.size)
        assertTrue(fake.deleted.isEmpty())
        assertTrue(fake.sendChunkedCalls.isEmpty())
    }

    @Test
    fun `long reply is resent in bounded chunks without duplication`() = runBlocking {
        // Use non-repeating content so distinct chunks are byte-identical only if delivery
        // actually duplicates a chunk (the old all-'x' input had naturally identical 3500-char
        // chunks, which are not duplicate deliveries).
        val finalReply = buildString(8000) {
            for (index in 0 until 8000) {
                append(('a'.code + (index % 26)).toChar())
            }
        }
        val fake = FakeDeliveryClient(editHandler = { null })
        val outcome = fake.deliver(77L, finalReply)
        assertEquals(TelegramFinalDeliveryOutcome.RESENT, outcome)
        assertEquals(listOf(finalReply), fake.sendChunkedCalls)
        assertEquals("8000 chars at 3500/chunk must be exactly 3 chunks", 3, fake.deliveredChunks.size)
        assertEquals(listOf(3500, 3500, 1000), fake.deliveredChunks.map { it.length })
        assertTrue(fake.deliveredChunks.all { it.isNotBlank() && it.length <= 3500 })
        assertEquals(finalReply, fake.deliveredChunks.joinToString(""))
        assertEquals("no chunk content may be duplicated", fake.deliveredChunks.size, fake.deliveredChunks.toSet().size)
        assertEquals(listOf(77L), fake.deleted)
    }

    @Test
    fun `delete failure still resends`() = runBlocking {
        val fake = FakeDeliveryClient(deleteResult = false, editHandler = { null })
        val outcome = fake.deliver(77L, "reply")
        assertEquals(TelegramFinalDeliveryOutcome.RESENT, outcome)
        assertEquals(listOf(77L), fake.deleted)
        assertEquals(listOf("reply"), fake.deliveredChunks)
    }

    @Test
    fun `send failure after edit failure returns FAILED`() = runBlocking {
        val fake = FakeDeliveryClient(sendResult = false, editHandler = { null })
        val outcome = fake.deliver(77L, "reply")
        assertEquals(TelegramFinalDeliveryOutcome.FAILED, outcome)
        assertEquals(1, fake.sendChunkedCalls.size)
        assertTrue(fake.deliveredChunks.isEmpty())
    }
}
