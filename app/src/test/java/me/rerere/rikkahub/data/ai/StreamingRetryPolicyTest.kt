package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class StreamingRetryPolicyTest {
    @Test
    fun `deterministic 4xx streaming failures are not retried interactively`() {
        for (statusCode in listOf(400, 401, 403, 404)) {
            assertFalse(
                "status $statusCode should fail fast",
                shouldRetryInteractiveGenerationFailure(
                    HttpException("client error", statusCode = statusCode),
                    retryAttempt = 0,
                ),
            )
            assertFalse(
                "wrapped status $statusCode should fail fast",
                shouldRetryInteractiveGenerationFailure(
                    IOException("Response stream failed", HttpException("client error", statusCode = statusCode)),
                    retryAttempt = 0,
                ),
            )
        }
        for (statusCode in listOf(408, 409, 425, 429, 500, 503)) {
            assertTrue(
                "status $statusCode should retry",
                shouldRetryInteractiveGenerationFailure(
                    HttpException("transient", statusCode = statusCode),
                    retryAttempt = 0,
                ),
            )
        }
    }

    @Test
    fun `interactive retry honors server retry after within the window`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var attempts = 0
        var clock = 0L
        val scheduledDelays = mutableListOf<Long>()
        val sleeps = mutableListOf<Long>()
        val result = runTaskRetryableModelStep(
            initialMessages = baseline,
            isTaskSession = false,
            drainSteer = { emptyList() },
            onSteerInjected = {},
            onRollback = { _, _ -> },
            onRetryScheduled = { _, delayMs, _ -> scheduledDelays += delayMs },
            onRecovered = {},
            monotonicClockMs = { clock },
            sleepMs = {
                sleeps += it
                clock += it
            },
            attemptExecution = { _, _ ->
                attempts++
                if (attempts == 1) {
                    throw HttpException("rate limited", statusCode = 429, retryAfterMs = 5_000L)
                }
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
        )

        assertEquals(2, attempts)
        assertEquals(result, baseline)
        assertEquals(1, scheduledDelays.size)
        assertTrue("delay ${scheduledDelays.single()} should honor Retry-After", scheduledDelays.single() >= 5_000L)
        assertEquals(scheduledDelays, sleeps)
    }

    @Test
    fun `interactive retry aborts instead of violating retry after beyond the window`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var attempts = 0
        var scheduled = 0
        var sleeps = 0
        val failure = HttpException("rate limited", statusCode = 429, retryAfterMs = 61_000L)
        val thrown = runCatching {
            runTaskRetryableModelStep(
                initialMessages = baseline,
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> },
                onRetryScheduled = { _, _, _ -> scheduled++ },
                onRecovered = {},
                monotonicClockMs = { 0L },
                sleepMs = { sleeps++ },
                attemptExecution = { _, _ ->
                    attempts++
                    throw failure
                },
                currentAttemptMessages = { baseline },
                maxRetries = 12,
                retryWindowMs = 60_000L,
            )
        }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(1, attempts)
        assertEquals(0, scheduled)
        assertEquals(0, sleeps)
    }

    @Test
    fun `interactive retry rechecks budget and retry after after onBeforeRetry wait`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
        var waits = 0
        var scheduled = 0
        var sleeps = 0
        val failure = HttpException("rate limited", statusCode = 429, retryAfterMs = 30_000L)
        val thrown = runCatching {
            runTaskRetryableModelStep(
                initialMessages = baseline,
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> },
                onRetryScheduled = { _, _, _ -> scheduled++ },
                onRecovered = {},
                monotonicClockMs = { nowMs },
                sleepMs = {
                    sleeps++
                    nowMs += it
                },
                attemptExecution = { _, _ ->
                    attempts++
                    throw failure
                },
                currentAttemptMessages = { baseline },
                maxRetries = 12,
                retryWindowMs = 60_000L,
                onBeforeRetry = {
                    waits++
                    // Simulates a 15s+ network recovery wait consuming most of the window.
                    nowMs += 40_000L
                },
            )
        }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(1, attempts)
        assertEquals(1, waits)
        assertEquals(0, scheduled)
        assertEquals(0, sleeps)
    }

    @Test
    fun `interactive retry sleep overshooting the window keeps the original failure`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
        var scheduled = 0
        var sleeps = 0
        val failure = HttpException("server error", statusCode = 503)
        val thrown = runCatching {
            runTaskRetryableModelStep(
                initialMessages = baseline,
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> },
                onRetryScheduled = { _, _, _ -> scheduled++ },
                onRecovered = {},
                monotonicClockMs = { nowMs },
                sleepMs = {
                    sleeps++
                    // The wall/monotonic clock can jump past the deadline during sleep.
                    nowMs += 61_000L
                },
                attemptExecution = { _, _ ->
                    attempts++
                    throw failure
                },
                currentAttemptMessages = { baseline },
                maxRetries = 12,
                retryWindowMs = 60_000L,
            )
        }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(1, attempts)
        assertEquals(1, scheduled)
        assertEquals(1, sleeps)
    }

    @Test
    fun `retryAfterMsFromFailure finds HttpException through cause chain`() {
        val http = HttpException("rate limited", statusCode = 429, retryAfterMs = 1_500L)
        assertEquals(1_500L, retryAfterMsFromFailure(RuntimeException("wrap", http)))
        assertEquals(null, retryAfterMsFromFailure(IOException("reset")))
    }
}
