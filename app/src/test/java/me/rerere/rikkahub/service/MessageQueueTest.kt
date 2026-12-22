package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MessageQueueTest {
    private fun text(value: String) = listOf(UIMessagePart.Text(value))

    @Test
    fun `editing a voice message preserves its reply observer and queue position`() {
        val queue = MessageQueue()
        val reply = CompletableDeferred<String?>()
        queue.enqueue(text("original"), reply = reply)
        queue.enqueue(text("later"))
        val id = queue.state.value.messages.first().id
        queue.beginEdit(id)
        assertNull(queue.takeNext())
        queue.finishEdit(id, text("edited"))
        val dispatched = queue.takeNext()!!
        assertEquals(text("edited"), dispatched.parts)
        assertTrue(dispatched.reply === reply)
        assertFalse(reply.isCompleted)
        assertEquals(text("later"), queue.takeNext()!!.parts)
    }

    @Test
    fun `pausing resolves voice observers but retains queued content for manual resume`() = runBlocking {
        val queue = MessageQueue()
        val reply = CompletableDeferred<String?>()
        queue.enqueue(text("keep me"), reply = reply)
        queue.pause()
        assertTrue(reply.isCompleted)
        assertTrue(runCatching { reply.await() }.exceptionOrNull() is IllegalStateException)
        assertEquals(text("keep me"), queue.state.value.messages.single().parts)
        queue.resume()
        assertEquals(text("keep me"), queue.takeNext()!!.parts)
    }

    @Test
    fun `tool approval can release reply observers without removing or resuming messages`() = runBlocking {
        val queue = MessageQueue()
        val reply = CompletableDeferred<String?>()
        queue.enqueue(text("pending"), reply = reply)
        queue.failReplyWaiters("approval required")
        assertEquals("approval required", runCatching { reply.await() }.exceptionOrNull()?.message)
        assertEquals(1, queue.state.value.messages.size)
        assertFalse(queue.state.value.paused)
    }

    @Test
    fun `dispatches in submission order and preserves send without answer`() {
        val queue = MessageQueue()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"), answer = false)

        assertEquals(text("first"), queue.takeNext()!!.parts)
        val second = queue.takeNext()!!
        assertEquals(text("second"), second.parts)
        assertFalse(second.answer)
        assertNull(queue.takeNext())
    }

    @Test
    fun `editing the head blocks later messages and keeps its position`() {
        val queue = MessageQueue()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"))
        val id = queue.state.value.messages.first().id

        queue.beginEdit(id)
        assertNull(queue.takeNext())
        queue.finishEdit(id, text("edited"))

        val first = queue.takeNext()!!
        assertEquals(id, first.id)
        assertEquals(text("edited"), first.parts)
        assertEquals(text("second"), queue.takeNext()!!.parts)
    }

    @Test
    fun `editing a later message does not block earlier messages`() {
        val queue = MessageQueue()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"))
        queue.beginEdit(queue.state.value.messages.last().id)

        assertEquals(text("first"), queue.takeNext()!!.parts)
        assertNull(queue.takeNext())
    }

    @Test
    fun `cancelling an edit restores the original input and attachments`() {
        val queue = MessageQueue()
        val parts = text("question") + UIMessagePart.Image("file:///test.png")
        queue.enqueue(parts)
        val id = queue.state.value.messages.single().id
        queue.beginEdit(id)
        queue.finishEdit(id)

        assertEquals(parts, queue.takeNext()!!.parts)
    }

    @Test
    fun `removing a message skips it without changing following input`() {
        val queue = MessageQueue()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"))
        queue.remove(queue.state.value.messages.first().id)

        assertEquals(text("second"), queue.takeNext()!!.parts)
        assertNull(queue.takeNext())
    }

    @Test
    fun `new input and edits cannot silently resume a paused queue`() {
        val queue = MessageQueue()
        queue.enqueue(text("first"))
        queue.pause()
        queue.enqueue(text("second"))
        val id = queue.state.value.messages.first().id
        queue.beginEdit(id)
        queue.finishEdit(id, text("edited"))

        assertTrue(queue.state.value.paused)
        assertNull(queue.takeNext())
        queue.resume()
        assertEquals(text("edited"), queue.takeNext()!!.parts)
        assertEquals(text("second"), queue.takeNext()!!.parts)
    }

    @Test
    fun `late edit cannot recreate a removed or dispatched message`() {
        val queue = MessageQueue()
        queue.enqueue(text("first"))
        val id = queue.takeNext()!!.id

        assertNull(queue.beginEdit(id))
        queue.finishEdit(id, text("late"))
        assertTrue(queue.state.value.messages.isEmpty())
    }

    @Test
    fun `rejects empty input but accepts attachment only input`() {
        val queue = MessageQueue()
        queue.enqueue(text("  "))
        queue.enqueue(emptyList())
        assertNull(queue.takeNext())

        val parts = listOf(UIMessagePart.Image("file:///test.png"))
        queue.enqueue(parts)
        assertEquals(parts, queue.takeNext()!!.parts)
    }

    @Test
    fun `submission snapshots caller owned list`() {
        val queue = MessageQueue()
        val parts = mutableListOf<UIMessagePart>(UIMessagePart.Text("original"))
        queue.enqueue(parts)
        parts.clear()

        assertEquals(text("original"), queue.takeNext()!!.parts)
    }

    @Test
    fun `queues are isolated per conversation`() {
        val first = MessageQueue()
        val second = MessageQueue()
        first.enqueue(text("first"))
        second.enqueue(text("second"))
        first.pause()

        assertNull(first.takeNext())
        assertEquals(text("second"), second.takeNext()!!.parts)
    }

    @Test
    fun `non-critical input is backpressured when the queue reaches capacity`() = runBlocking {
        val queue = MessageQueue(maxCapacity = 2)
        val rejectedReply = CompletableDeferred<String?>()
        queue.enqueue(text("first"))
        queue.enqueue(text("second"))
        queue.enqueue(text("third"), reply = rejectedReply)

        assertEquals(2, queue.state.value.messages.size)
        assertEquals(text("first"), queue.takeNext()!!.parts)
        assertEquals(text("second"), queue.takeNext()!!.parts)
        assertNull(queue.takeNext())
        assertTrue(runCatching { rejectedReply.await() }.exceptionOrNull() is MessageQueueFullException)
    }

    @Test
    fun `critical task events evict oldest ordinary input instead of being dropped`() {
        val queue = MessageQueue(maxCapacity = 2)
        val taskId = Uuid.random()
        queue.enqueue(text("ordinary-1"))
        queue.enqueue(text("ordinary-2"))
        queue.enqueue(
            parts = text("[Task Completed]"),
            origin = ChatService.TurnOrigin.TASK,
            sourceTaskId = taskId,
        )

        assertEquals(2, queue.state.value.messages.size)
        val first = queue.takeNext()!!
        val second = queue.takeNext()!!
        assertEquals(text("ordinary-2"), first.parts)
        assertEquals(text("[Task Completed]"), second.parts)
        assertEquals(ChatService.TurnOrigin.TASK, second.origin)
        assertEquals(taskId, second.sourceTaskId)
    }

    @Test
    fun `critical events stay bounded by retaining newest and evicting oldest`() {
        val queue = MessageQueue(maxCapacity = 2)
        repeat(5) { index ->
            queue.enqueue(
                parts = text("event-$index"),
                origin = ChatService.TurnOrigin.TASK,
                sourceTaskId = Uuid.random(),
            )
        }
        assertEquals(2, queue.state.value.messages.size)
        assertEquals(text("event-3"), queue.takeNext()!!.parts)
        assertEquals(text("event-4"), queue.takeNext()!!.parts)
        assertNull(queue.takeNext())
    }

    @Test
    fun `paused queue with repeated task briefings remains bounded`() {
        val queue = MessageQueue(maxCapacity = 3)
        queue.pause()
        repeat(20) { index ->
            queue.enqueue(
                parts = text("briefing-$index"),
                origin = ChatService.TurnOrigin.TASK,
                sourceTaskId = Uuid.random(),
            )
        }
        assertEquals(3, queue.state.value.messages.size)
        assertTrue(queue.state.value.paused)
        queue.resume()
        assertEquals(text("briefing-17"), queue.takeNext()!!.parts)
        assertEquals(text("briefing-18"), queue.takeNext()!!.parts)
        assertEquals(text("briefing-19"), queue.takeNext()!!.parts)
        assertNull(queue.takeNext())
    }

    @Test
    fun `paused queue still dispatches queued critical task event without resuming ordinary input`() {
        val queue = MessageQueue()
        val taskId = Uuid.random()
        queue.enqueue(text("ordinary"))
        queue.pause()
        queue.enqueue(
            parts = text("[Task Completed]"),
            origin = ChatService.TurnOrigin.TASK,
            sourceTaskId = taskId,
        )

        val critical = queue.takeNext()
        assertEquals(text("[Task Completed]"), critical?.parts)
        assertEquals(taskId, critical?.sourceTaskId)
        assertTrue("pausing must remain in effect for ordinary input", queue.state.value.paused)
        assertEquals(listOf(text("ordinary")), queue.state.value.messages.map { it.parts })
        assertNull(queue.takeNext())

        queue.resume()
        assertEquals(text("ordinary"), queue.takeNext()!!.parts)
        assertNull(queue.takeNext())
    }

    @Test
    fun `critical event already queued before pause is not stranded`() {
        val queue = MessageQueue()
        queue.enqueue(
            parts = text("[Cron Briefing]"),
            origin = ChatService.TurnOrigin.CRON,
            sourceTaskId = Uuid.random(),
        )
        queue.pause()

        val event = queue.takeNext()
        assertEquals(text("[Cron Briefing]"), event?.parts)
        assertEquals(ChatService.TurnOrigin.CRON, event?.origin)
        assertTrue(queue.state.value.messages.isEmpty())
    }

    @Test
    fun `paused queue dispatches critical cron event even when ordinary entry is being edited`() {
        val queue = MessageQueue()
        queue.enqueue(text("editing"))
        val editingId = queue.state.value.messages.single().id
        queue.beginEdit(editingId)
        queue.pause()
        queue.enqueue(
            parts = text("[Cron Briefing]"),
            origin = ChatService.TurnOrigin.CRON,
        )

        val event = queue.takeNext()
        assertEquals(text("[Cron Briefing]"), event?.parts)
        assertTrue("edited ordinary entry remains queued for manual resume", queue.state.value.messages.any { it.id == editingId })
        assertNull(queue.takeNext())
        queue.finishEdit(editingId, text("edited"))
        queue.resume()
        assertEquals(text("edited"), queue.takeNext()!!.parts)
    }

    @Test
    fun `paused queue drains critical events repeatedly and remains bounded`() {
        val queue = MessageQueue(maxCapacity = 3)
        queue.pause()
        repeat(10) { index ->
            queue.enqueue(
                parts = text("event-$index"),
                origin = ChatService.TurnOrigin.TASK,
                sourceTaskId = Uuid.random(),
            )
            assertEquals(1, queue.state.value.messages.size)
            assertEquals(text("event-$index"), queue.takeNext()!!.parts)
        }
        assertTrue(queue.state.value.messages.isEmpty())
        assertTrue(queue.state.value.paused)
    }
}
