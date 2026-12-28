package me.rerere.rikkahub.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import kotlin.uuid.Uuid

class TelegramEscalationPickRegistryTest {

    @Before
    fun setUp() {
        EscalationPickRegistry.clear()
    }

    @After
    fun tearDown() {
        EscalationPickRegistry.clear()
    }

    @Test
    fun `resolve returns target once and consumes the token`() {
        val taskId = Uuid.random()
        val token = EscalationPickRegistry.register(taskId, "esc-1", "tool_approval", nowMs = 1_000L)

        val resolved = EscalationPickRegistry.resolve(token, nowMs = 1_000L)
        assertNotNull(resolved)
        assertEquals(taskId, resolved!!.taskConversationId)
        assertEquals("esc-1", resolved.escalationId)
        assertEquals("tool_approval", resolved.kind)

        assertNull("A handled prompt token must not resolve again", EscalationPickRegistry.resolve(token, nowMs = 1_000L))
        assertEquals(0, EscalationPickRegistry.count())
    }

    @Test
    fun `peek does not consume a token before authorization checks`() {
        val taskId = Uuid.random()
        val token = EscalationPickRegistry.register(taskId, "esc-peek", "tool_approval", nowMs = 1_000L)

        val first = EscalationPickRegistry.peek(token, nowMs = 1_000L)
        assertNotNull(first)
        val second = EscalationPickRegistry.peek(token, nowMs = 1_001L)
        assertNotNull("peek must be non-consuming", second)
        assertEquals("esc-peek", second!!.escalationId)

        val resolved = EscalationPickRegistry.resolve(token, nowMs = 1_002L)
        assertNotNull(resolved)
        assertEquals(taskId, resolved!!.taskConversationId)
        assertNull("resolve still consumes after peek", EscalationPickRegistry.peek(token, nowMs = 1_003L))
        assertEquals(0, EscalationPickRegistry.count())
    }

    @Test
    fun `expired tokens are rejected and evicted`() {
        val now = 1_000L
        val stillValid = EscalationPickRegistry.register(Uuid.random(), "esc-valid", "clarification", nowMs = now)
        val expired = EscalationPickRegistry.register(Uuid.random(), "esc-old", "clarification", nowMs = now - EscalationPickRegistry.TOKEN_TTL_MS - 1L)

        assertNull(EscalationPickRegistry.resolve(expired, nowMs = now))
        assertNotNull(EscalationPickRegistry.resolve(stillValid, nowMs = now + EscalationPickRegistry.TOKEN_TTL_MS))

        val oldToken = EscalationPickRegistry.register(Uuid.random(), "esc-prune", "clarification", nowMs = now)
        EscalationPickRegistry.pruneExpired(nowMs = now + EscalationPickRegistry.TOKEN_TTL_MS + 1L)
        assertEquals(0, EscalationPickRegistry.count())
        assertNull(EscalationPickRegistry.resolve(oldToken, nowMs = now))
    }

    @Test
    fun `registry is bounded and evicts the oldest entries`() {
        val tokens = (0 until EscalationPickRegistry.MAX_ENTRIES + 50).map { index ->
            EscalationPickRegistry.register(
                taskConversationId = Uuid.random(),
                escalationId = "esc-$index",
                kind = "clarification",
                nowMs = 10_000L + index,
            )
        }

        assertEquals(EscalationPickRegistry.MAX_ENTRIES, EscalationPickRegistry.count())
        assertNull("Oldest entries should have been evicted", EscalationPickRegistry.resolve(tokens.first(), nowMs = 20_000L))
        val newest = EscalationPickRegistry.resolve(tokens.last(), nowMs = 20_000L)
        assertNotNull(newest)
        assertEquals("esc-${EscalationPickRegistry.MAX_ENTRIES + 49}", newest!!.escalationId)
        assertEquals(EscalationPickRegistry.MAX_ENTRIES - 1, EscalationPickRegistry.count())
    }

    @Test
    fun `removeForTask clears only that task's pending tokens`() {
        val taskA = Uuid.random()
        val taskB = Uuid.random()
        val tokenA1 = EscalationPickRegistry.register(taskA, "esc-a1", "tool_approval", nowMs = 1_000L)
        val tokenA2 = EscalationPickRegistry.register(taskA, "esc-a2", "clarification", nowMs = 1_000L)
        val tokenB = EscalationPickRegistry.register(taskB, "esc-b", "capability_request", nowMs = 1_000L)

        EscalationPickRegistry.removeForTask(taskA)
        assertEquals(1, EscalationPickRegistry.count())
        assertNull(EscalationPickRegistry.resolve(tokenA1, nowMs = 1_000L))
        assertNull(EscalationPickRegistry.resolve(tokenA2, nowMs = 1_000L))
        assertNotNull(EscalationPickRegistry.resolve(tokenB, nowMs = 1_000L))
    }

    @Test
    fun `remove clears a single stale token without touching others`() {
        val tokenA = EscalationPickRegistry.register(Uuid.random(), "esc-a", "clarification", nowMs = 1_000L)
        val tokenB = EscalationPickRegistry.register(Uuid.random(), "esc-b", "clarification", nowMs = 1_000L)

        EscalationPickRegistry.remove(tokenA)
        assertNull(EscalationPickRegistry.resolve(tokenA, nowMs = 1_000L))
        assertNotNull(EscalationPickRegistry.resolve(tokenB, nowMs = 1_000L))
    }
}
