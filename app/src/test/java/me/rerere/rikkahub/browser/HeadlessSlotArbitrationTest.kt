package me.rerere.rikkahub.browser

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM coverage for the browser single-headless-slot policy. A real bind needs a live
 * Android WebView (no Robolectric in this module), so the decision rule, dispatch tracking,
 * and task-window / envelope contracts are tested directly.
 */
class HeadlessSlotArbitrationTest {

    private val idleTimeoutMs = BrowserToolDefaults.MIN_SINGLE_TASK_TIMEOUT_MS
    private val now = 10_000_000L

    @Before
    fun setUp() {
        BrowserController.clearTaskWindow()
        BrowserController.currentTaskStartedAt = null
        BrowserController.singleTaskTimeoutMs = BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS
    }

    @After
    fun tearDown() {
        BrowserController.clearTaskWindow()
        BrowserController.currentTaskStartedAt = null
        BrowserController.singleTaskTimeoutMs = BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS
        BrowserController.perToolTimeoutMs = BrowserToolDefaults.DEFAULT_PER_TOOL_TIMEOUT_MS
    }

    @Test
    fun `another conversation is blocked while the owner task is active`() {
        assertTrue(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = now - 5_000L,
                ownerLastActivityAtMs = now - 1_000L,
                ownerSessionExists = true,
                ownerDispatchInFlight = false,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `same conversation is always allowed to rebind`() {
        assertFalse(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "owner",
                ownerTaskStartedAtMs = now,
                ownerLastActivityAtMs = now,
                ownerSessionExists = true,
                ownerDispatchInFlight = true,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `task window cleared by browser_done allows immediate takeover`() {
        assertFalse(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = null,
                ownerLastActivityAtMs = now,
                ownerSessionExists = true,
                ownerDispatchInFlight = false,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `released or evicted owner session allows takeover`() {
        assertFalse(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = now,
                ownerLastActivityAtMs = now,
                ownerSessionExists = false,
                ownerDispatchInFlight = false,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `owner becomes takeable only strictly after idle timeout`() {
        // At the exact boundary the owner still holds the slot.
        assertTrue(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = now - idleTimeoutMs,
                ownerLastActivityAtMs = now - idleTimeoutMs,
                ownerSessionExists = true,
                ownerDispatchInFlight = false,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
        assertFalse(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = now - idleTimeoutMs - 1L,
                ownerLastActivityAtMs = now - idleTimeoutMs - 1L,
                ownerSessionExists = true,
                ownerDispatchInFlight = false,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `long running task is not preempted when it keeps producing activity`() {
        // Task started far longer ago than the idle timeout, but activity is recent: no total cap.
        assertTrue(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = now - idleTimeoutMs * 20,
                ownerLastActivityAtMs = now - 500L,
                ownerSessionExists = true,
                ownerDispatchInFlight = false,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `in flight dispatch keeps an active tool call from being preempted mid call`() {
        assertTrue(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = now - idleTimeoutMs * 2,
                ownerLastActivityAtMs = now - idleTimeoutMs * 2,
                ownerSessionExists = true,
                ownerDispatchInFlight = true,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `in flight dispatch still blocks takeover while stop clears the task window`() {
        assertTrue(
            isHeadlessSlotBlockedByOwner(
                ownerConvId = "owner",
                callerConvId = "other",
                ownerTaskStartedAtMs = null,
                ownerLastActivityAtMs = now,
                ownerSessionExists = true,
                ownerDispatchInFlight = true,
                nowMs = now,
                idleTimeoutMs = idleTimeoutMs,
            )
        )
    }

    @Test
    fun `refreshing activity after idling re-protects the slot`() {
        fun blocked(lastActivity: Long) = isHeadlessSlotBlockedByOwner(
            ownerConvId = "owner",
            callerConvId = "other",
            ownerTaskStartedAtMs = now - idleTimeoutMs * 2,
            ownerLastActivityAtMs = lastActivity,
            ownerSessionExists = true,
            ownerDispatchInFlight = false,
            nowMs = now,
            idleTimeoutMs = idleTimeoutMs,
        )
        assertFalse(blocked(now - idleTimeoutMs - 1L))
        assertTrue(blocked(now - 100L))
    }

    @Test
    fun `task window remains unbounded regardless of task age`() {
        BrowserController.currentTaskStartedAt = 0L
        assertTrue(BrowserController.isWithinTaskWindow())
    }

    @Test
    fun `bind busy envelope explains idle timeout takeover`() {
        val busy = BrowserController.bindBusyEnvelope().toString()
        assertTrue(busy.contains("browser_busy"))
        assertTrue(
            "recovery must describe browser_done or idle timeout takeover, got: $busy",
            busy.contains("browser_done") && busy.contains("idle", ignoreCase = true),
        )
    }

    @Test
    fun `task timeout envelope no longer claims a fixed five minute cap`() {
        val env = BrowserController.taskTimeoutEnvelope().toString()
        assertTrue(env.contains("browser_task_timeout"))
        assertFalse(env.contains("5-minute", ignoreCase = true))
        assertFalse(env.contains("5 minute", ignoreCase = true))
    }

    @Test
    fun `dispatch tracker handles nested and concurrent dispatches`() {
        val tracker = HeadlessDispatchTracker()
        tracker.begin("owner")
        tracker.begin("owner")
        assertTrue(tracker.isInFlight("owner"))
        tracker.end("owner")
        assertTrue("one nested dispatch still in flight", tracker.isInFlight("owner"))
        tracker.end("owner")
        assertFalse(tracker.isInFlight("owner"))
        // Extra end is a safe no-op.
        tracker.end("owner")
        assertFalse(tracker.isInFlight("owner"))

        tracker.begin("owner")
        tracker.clear("owner")
        assertFalse(tracker.isInFlight("owner"))

        val threads = 8
        val iterations = 200
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val futures = (1..threads).map {
                pool.submit(Callable {
                    start.await()
                    var alwaysActive = true
                    repeat(iterations) {
                        tracker.begin("shared")
                        if (!tracker.isInFlight("shared")) alwaysActive = false
                        tracker.end("shared")
                    }
                    alwaysActive
                })
            }
            start.countDown()
            futures.forEach { assertTrue(it.get(15, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertFalse(tracker.isInFlight("shared"))
    }
}
