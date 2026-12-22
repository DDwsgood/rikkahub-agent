package me.rerere.rikkahub.data.ai.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class McpHeadlessContextTrackerTest {

    @Test
    fun `pending headless context is consumed once and survives reconnect via active context`() {
        val tracker = McpHeadlessContextTracker()
        val serverId = Uuid.random()

        assertFalse("default interactive context", tracker.headlessFor(serverId))

        // A headless mcp_add/update marks pending before persisting settings so reconcile
        // cannot connect with the interactive client.
        tracker.markPending(serverId, true)
        val firstConnection = tracker.consumePending(serverId) ?: tracker.headlessFor(serverId)
        assertTrue(firstConnection)
        assertNull("pending intent must be consumed once", tracker.consumePending(serverId))

        // connectSession records the context used by the connection.
        tracker.setActive(serverId, firstConnection)

        // Transport failure / reconnect resolves the stored context, not hardcoded false.
        assertEquals(true, tracker.headlessFor(serverId))

        // An explicit interactive operation overrides the stored context for the next connect.
        tracker.markPending(serverId, false)
        val nextConnection = tracker.consumePending(serverId) ?: tracker.headlessFor(serverId)
        assertFalse(nextConnection)
        tracker.setActive(serverId, nextConnection)
        assertFalse(tracker.headlessFor(serverId))
    }

    @Test
    fun `clear and retainOnly drop stale active contexts but keep pending intents`() {
        val tracker = McpHeadlessContextTracker()
        val a = Uuid.random()
        val b = Uuid.random()
        tracker.markPending(a, true)
        tracker.markPending(b, false)
        tracker.setActive(a, true)
        tracker.setActive(b, true)

        tracker.retainOnly(setOf(a))
        assertTrue(tracker.headlessFor(a))
        assertFalse("removed server's active context is forgotten", tracker.headlessFor(b))
        assertEquals(
            "pending intent for a server missing from a stale settings snapshot must survive",
            false,
            tracker.consumePending(b),
        )
        // Still pending for active server until consumed.
        assertEquals(true, tracker.consumePending(a))

        tracker.setActive(a, true)
        tracker.clear(a)
        assertFalse(tracker.headlessFor(a))
        assertNull(tracker.consumePending(a))
    }

    @Test
    fun `clearActive drops the connection context but keeps a pending re-enable intent`() {
        val tracker = McpHeadlessContextTracker()
        val id = Uuid.random()
        tracker.setActive(id, true)
        tracker.markPending(id, false)

        tracker.clearActive(id)
        assertFalse("old active connection context is cleared", tracker.headlessFor(id))
        assertEquals(
            "pending intent for a concurrent re-enable is preserved",
            false,
            tracker.consumePending(id),
        )
        assertNull(tracker.consumePending(id))
    }
}
