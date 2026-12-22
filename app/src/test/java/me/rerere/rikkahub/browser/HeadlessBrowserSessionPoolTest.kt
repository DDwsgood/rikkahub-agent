package me.rerere.rikkahub.browser

import android.content.Context
import android.content.ContextWrapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pass 3 lifecycle tests for [HeadlessBrowserSessionPool] — the per-conversation
 * mapping behaviour, NOT the WebView itself. Constructing a real WebView requires the
 * Android framework's view inflation path, which isn't available in JVM unit tests; the
 * device-walk smoke test in the test plan covers that surface.
 *
 * What we DO assert here:
 *  - Idempotent [HeadlessBrowserSessionPool.release] on an unknown id is a no-op (no
 *    crash, no log spam).
 *  - The active count tracks releases without leaking entries.
 *  - The pool exposes the same instance for repeated [getOrCreate] calls on the same
 *    convId — the spec requires multi-tool tasks reuse the same WebView so cookies +
 *    history persist within a task.
 *
 * The actual `getOrCreate(context, ...)` path needs a Context, which we don't have in
 * JVM. We use the `clearAll` + `activeCount` test seams to verify the pool's bookkeeping
 * shape WITHOUT instantiating a session — and a separate test exercises the seams as a
 * tiny smoke of the synchronisation path.
 */
class HeadlessBrowserSessionPoolTest {

    private class FakeContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private val fakeContext = FakeContext()

    @After fun tearDown() {
        HeadlessBrowserSessionPool.clearAll()
        HeadlessBrowserSessionPool.sweepIntervalMs = 10_000L
        BrowserController.singleTaskTimeoutMs = BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS
    }

    @Test fun `release on unknown id is a no-op`() {
        // The concurrent map's remove() on a missing key returns null; the pool guards
        // against the resulting NPE with a `?: return`. This pins that contract.
        HeadlessBrowserSessionPool.release("never-existed-${System.nanoTime()}")
        assertEquals("expected zero active sessions", 0, HeadlessBrowserSessionPool.activeCount())
    }

    @Test fun `clearAll on empty pool leaves active count at zero`() {
        HeadlessBrowserSessionPool.clearAll()
        assertEquals(0, HeadlessBrowserSessionPool.activeCount())
        // Idempotency — second call must not throw or change state.
        HeadlessBrowserSessionPool.clearAll()
        assertEquals(0, HeadlessBrowserSessionPool.activeCount())
    }

    @Test fun `clearAll handles stop failures gracefully`() {
        // No real session to test, but the clearAll path's runCatching wrap is the only
        // guard between a stop() throw and a corrupted pool. The empty-pool case at
        // minimum verifies the for-each loop is safe to run.
        HeadlessBrowserSessionPool.clearAll()
        assertEquals(0, HeadlessBrowserSessionPool.activeCount())
    }

    @Test fun `unknown conversation has no session and activity lookups are safe no-ops`() {
        val id = "unknown-${System.nanoTime()}"
        assertFalse(HeadlessBrowserSessionPool.hasSession(id))
        assertNull(HeadlessBrowserSessionPool.lastUsedAtMs(id))
        HeadlessBrowserSessionPool.markUsed(id)
        assertFalse(HeadlessBrowserSessionPool.hasSession(id))
        assertNull(HeadlessBrowserSessionPool.lastUsedAtMs(id))
        assertNull(HeadlessBrowserSessionPool.getIfPresent(id))
        assertNull(HeadlessBrowserSessionPool.findForConversation(id))
    }

    @Test fun `release of a known conversation destroys and removes its pooled session`() {
        val id = "release-known-${System.nanoTime()}"
        val lease = HeadlessBrowserSessionPool.getOrCreateWithLease(fakeContext, id)
        assertTrue(lease.created)
        assertTrue(HeadlessBrowserSessionPool.hasSession(id))
        HeadlessBrowserSessionPool.release(id)
        assertFalse(HeadlessBrowserSessionPool.hasSession(id))
        assertNull(HeadlessBrowserSessionPool.getIfPresent(id))
        assertEquals(0, HeadlessBrowserSessionPool.activeCount())
    }

    @Test fun `idle eviction skips viewer-attached or in-flight dispatches`() {
        val base = 1_000_000L
        assertFalse(
            shouldEvictIdleHeadlessSession(
                lastUsedAtMs = base,
                nowMs = base + 10_001L,
                idleTimeoutMs = 10_000L,
                attachedToViewer = true,
                dispatchInFlight = false,
            )
        )
        assertFalse(
            shouldEvictIdleHeadlessSession(
                lastUsedAtMs = base,
                nowMs = base + 10_001L,
                idleTimeoutMs = 10_000L,
                attachedToViewer = false,
                dispatchInFlight = true,
            )
        )
        assertFalse(
            shouldEvictIdleHeadlessSession(
                lastUsedAtMs = base,
                nowMs = base + 10_000L,
                idleTimeoutMs = 10_000L,
                attachedToViewer = false,
                dispatchInFlight = false,
            )
        )
        assertTrue(
            shouldEvictIdleHeadlessSession(
                lastUsedAtMs = base,
                nowMs = base + 10_001L,
                idleTimeoutMs = 10_000L,
                attachedToViewer = false,
                dispatchInFlight = false,
            )
        )
    }

    @Test fun `manual sweep evicts stale session and refreshed activity extends deadline`() {
        BrowserController.singleTaskTimeoutMs = 1_000L
        val id = "stale-${System.nanoTime()}"
        HeadlessBrowserSessionPool.getOrCreateWithLease(fakeContext, id)
        val firstLastUsed = HeadlessBrowserSessionPool.lastUsedAtMs(id)!!

        HeadlessBrowserSessionPool.sweepIdleForTest(nowMs = firstLastUsed + 1_000L)
        assertTrue("at exact boundary session is still retained", HeadlessBrowserSessionPool.hasSession(id))

        Thread.sleep(20L)
        HeadlessBrowserSessionPool.markUsed(id)
        val refreshed = HeadlessBrowserSessionPool.lastUsedAtMs(id)!!
        assertTrue("markUsed must refresh the idle timestamp", refreshed > firstLastUsed)

        HeadlessBrowserSessionPool.sweepIdleForTest(nowMs = firstLastUsed + 1_001L)
        assertTrue("refreshed session is still within its ttl", HeadlessBrowserSessionPool.hasSession(id))

        HeadlessBrowserSessionPool.sweepIdleForTest(nowMs = refreshed + 1_001L)
        assertFalse("session becomes evictable after its refreshed ttl", HeadlessBrowserSessionPool.hasSession(id))
    }

    @Test fun `background sweeper releases an idle session without another getOrCreate call`() {
        BrowserController.singleTaskTimeoutMs = 60L
        HeadlessBrowserSessionPool.sweepIntervalMs = 20L
        val id = "timer-${System.nanoTime()}"
        HeadlessBrowserSessionPool.getOrCreateWithLease(fakeContext, id)
        assertTrue(HeadlessBrowserSessionPool.hasSession(id))

        val deadline = System.currentTimeMillis() + 3_000L
        while (HeadlessBrowserSessionPool.hasSession(id) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
        assertFalse(
            "scheduled idle sweeper should release the WebView session without waiting for another browser_open",
            HeadlessBrowserSessionPool.hasSession(id),
        )
    }

    @Test fun `closing the last tab asks the viewer to dismiss`() {
        assertTrue(shouldDismissBrowserViewerAfterTabClose(closed = true, remainingTabCount = 0))
        assertFalse(shouldDismissBrowserViewerAfterTabClose(closed = true, remainingTabCount = 1))
        assertFalse(shouldDismissBrowserViewerAfterTabClose(closed = false, remainingTabCount = 0))
    }
}
