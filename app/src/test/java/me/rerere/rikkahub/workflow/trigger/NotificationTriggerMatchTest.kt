package me.rerere.rikkahub.workflow.trigger

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Item 10.5 — regex notification filter matching. Covers [NotificationTriggerFamily.regexFind]:
 * valid patterns match via find(), and an uncompilable pattern fails safe (no match, no throw).
 * Also covers bounded-input/timeout/off-main-thread dispatch and concurrent notifications.
 */
class NotificationTriggerMatchTest {

    private fun workflow(id: String, trigger: TriggerSpec.NotificationReceived) =
        WorkflowDefinition(
            id = id,
            name = "test-$id",
            trigger = trigger,
            actions = emptyList(),
        )

    @Test fun `regex matches anywhere in input via find`() {
        assertTrue(NotificationTriggerFamily.regexFind("order #\\d+", "Your order #4271 shipped"))
        assertTrue(NotificationTriggerFamily.regexFind("(?i)alarm", "ALARM going off"))
    }

    @Test fun `regex that does not match returns false`() {
        assertFalse(NotificationTriggerFamily.regexFind("^Alarm", "Reminder: Alarm later"))
        assertFalse(NotificationTriggerFamily.regexFind("\\d{5}", "no digits here"))
    }

    @Test fun `invalid regex fails safe as no match instead of throwing`() {
        // Unbalanced bracket / paren would throw PatternSyntaxException if not guarded.
        assertFalse(NotificationTriggerFamily.regexFind("[unclosed", "anything"))
        assertFalse(NotificationTriggerFamily.regexFind("a(b", "anything"))
    }

    @Test fun `oversized notification input is bounded before regex evaluation`() {
        val large = "needle" + "x".repeat(NotificationTriggerFamily.MAX_NOTIFICATION_FIELD_CHARS * 4)
        assertTrue("prefix anchor works on bounded input", NotificationTriggerFamily.regexFind("^needle", large))
        assertFalse(
            "pattern matching beyond the cap must not scan the unbounded tail",
            NotificationTriggerFamily.regexFind("x{20000}", large),
        )
    }

    @Test fun `matching and firing are dispatched off the caller thread`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val family = NotificationTriggerFamily(scope, regexTimeoutMs = 500L)
        try {
            val fired = CompletableDeferred<Pair<String, TriggerSpec>>()
            val callbackThread = CompletableDeferred<String>()
            val wf = workflow(
                "wf-1",
                TriggerSpec.NotificationReceived(
                    packageName = "com.example",
                    titleContains = "alarm",
                    titleMatches = "^Alarm",
                    textMatches = "order #\\d+",
                ),
            )
            family.sync(listOf(wf)) { id, spec ->
                callbackThread.complete(Thread.currentThread().name)
                fired.complete(id to spec)
            }
            val callerThread = Thread.currentThread().name
            val started = System.nanoTime()
            family.onPosted("com.example", "Alarm: order", "Your order #4271 shipped")
            val dispatchElapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("onPosted must return promptly, took ${dispatchElapsedMs}ms", dispatchElapsedMs < 200L)

            val (workflowId, matchedSpec) = withTimeout(3_000L) { fired.await() }
            assertEquals("wf-1", workflowId)
            assertEquals(wf.trigger, matchedSpec)
            assertNotEquals(callerThread, withTimeout(1_000L) { callbackThread.await() })
        } finally {
            family.shutdown()
            scope.cancel()
        }
    }

    @Test fun `pathological regex does not block caller and times out as no-match`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val family = NotificationTriggerFamily(scope, regexTimeoutMs = 1L)
        try {
            val pathological = "a+a+a+a+a+a+a+a+a+a+a+b(?:)"
            val input = "a".repeat(21) + "!"
            val fireCount = AtomicInteger(0)
            val fired = CompletableDeferred<Unit>()
            family.sync(
                listOf(workflow("wf-redos", TriggerSpec.NotificationReceived(textMatches = pathological))),
            ) { _, _ ->
                fireCount.incrementAndGet()
                fired.complete(Unit)
            }

            val started = System.nanoTime()
            family.onPosted("com.example", "title", input)
            val dispatchElapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("onPosted must not block on regex, took ${dispatchElapsedMs}ms", dispatchElapsedMs < 200L)

            val firedWithinWindow = withTimeoutOrNull(300L) { fired.await() }
            assertNull("timed-out pathological regex must fail safe as no-match", firedWithinWindow)
            assertEquals(0, fireCount.get())
        } finally {
            family.shutdown()
            scope.cancel()
        }
    }

    @Test fun `concurrent notifications all fire without blocking or exhausting workers`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val family = NotificationTriggerFamily(scope, regexTimeoutMs = 1_000L)
        try {
            val total = 24
            val remaining = AtomicInteger(total)
            val allFired = CompletableDeferred<Unit>()
            family.sync(
                listOf(
                    workflow(
                        "wf-concurrent",
                        TriggerSpec.NotificationReceived(textMatches = "(?i)ping-\\d+"),
                    )
                ),
            ) { _, _ ->
                if (remaining.decrementAndGet() == 0) allFired.complete(Unit)
            }

            val started = System.nanoTime()
            withContext(Dispatchers.Default) {
                (0 until total).map { i ->
                    async { family.onPosted("com.example", "title", "ping-$i") }
                }.awaitAll()
            }
            val dispatchElapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("dispatch must not block, took ${dispatchElapsedMs}ms", dispatchElapsedMs < 500L)

            withTimeout(5_000L) { allFired.await() }
            assertEquals(0, remaining.get())
        } finally {
            family.shutdown()
            scope.cancel()
        }
    }
}
