package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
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
        assertEquals(listOf(5_000L), scheduledDelays)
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
    fun `interactive retry deducts onBeforeRetry wait from retry after and re-evaluates next failure`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
        var waits = 0
        var scheduled = 0
        val scheduledDelays = mutableListOf<Long>()
        var sleeps = 0
        val failure = HttpException("rate limited", statusCode = 429, retryAfterMs = 30_000L)
        val thrown = runCatching {
            runTaskRetryableModelStep(
                initialMessages = baseline,
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> },
                onRetryScheduled = { _, delayMs, _ ->
                    scheduled++
                    scheduledDelays += delayMs
                },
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

        // The 30s Retry-After is already satisfied by the 40s wait, so one immediate retry runs.
        assertEquals(2, attempts)
        assertEquals(1, waits)
        assertEquals(1, scheduled)
        assertEquals(listOf(0L), scheduledDelays)
        assertEquals(0, sleeps)
        // That retry gets a fresh 30s Retry-After, but only 20s of the window remains.
        assertSame(failure, thrown)
    }

    @Test
    fun `interactive retry keeps Retry-After 50s retry available after 15s wait`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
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
            monotonicClockMs = { nowMs },
            sleepMs = {
                sleeps += it
                nowMs += it
            },
            attemptExecution = { _, _ ->
                attempts++
                if (attempts == 1) {
                    throw HttpException("rate limited", statusCode = 429, retryAfterMs = 50_000L)
                }
                assertEquals(50_000L, nowMs)
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
            onBeforeRetry = { nowMs += 15_000L },
        )

        assertEquals(2, attempts)
        assertEquals(baseline, result)
        // Retry-After is relative to the failed response: only 35s remain after the 15s wait.
        assertEquals(listOf(35_000L), scheduledDelays)
        assertEquals(listOf(35_000L), sleeps)
    }

    @Test
    fun `interactive retry sleeps only the Retry-After 20s remainder after 15s wait`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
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
            monotonicClockMs = { nowMs },
            sleepMs = {
                sleeps += it
                nowMs += it
            },
            attemptExecution = { _, _ ->
                attempts++
                if (attempts == 1) {
                    throw HttpException("rate limited", statusCode = 429, retryAfterMs = 20_000L)
                }
                assertEquals(20_000L, nowMs)
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
            onBeforeRetry = { nowMs += 15_000L },
        )

        assertEquals(2, attempts)
        assertEquals(baseline, result)
        assertEquals(listOf(5_000L), scheduledDelays)
        assertEquals(listOf(5_000L), sleeps)
    }

    @Test
    fun `interactive retry counts rollback and onBeforeRetry time toward Retry-After`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
        val scheduledDelays = mutableListOf<Long>()
        val sleeps = mutableListOf<Long>()
        val result = runTaskRetryableModelStep(
            initialMessages = baseline,
            isTaskSession = false,
            drainSteer = { emptyList() },
            onSteerInjected = {},
            onRollback = { _, _ -> nowMs += 10_000L },
            onRetryScheduled = { _, delayMs, _ -> scheduledDelays += delayMs },
            onRecovered = {},
            monotonicClockMs = { nowMs },
            sleepMs = {
                sleeps += it
                nowMs += it
            },
            attemptExecution = { _, _ ->
                attempts++
                if (attempts == 1) {
                    throw HttpException("rate limited", statusCode = 429, retryAfterMs = 20_000L)
                }
                assertEquals(20_000L, nowMs)
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
            onBeforeRetry = { nowMs += 5_000L },
        )

        assertEquals(2, attempts)
        assertEquals(baseline, result)
        assertEquals(listOf(5_000L), scheduledDelays)
        assertEquals(listOf(5_000L), sleeps)
    }

    @Test
    fun `interactive retry treats Retry-After as satisfied when wait equals it`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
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
            monotonicClockMs = { nowMs },
            sleepMs = {
                sleeps += it
                nowMs += it
            },
            attemptExecution = { _, _ ->
                attempts++
                if (attempts == 1) {
                    throw HttpException("rate limited", statusCode = 429, retryAfterMs = 30_000L)
                }
                assertEquals(30_000L, nowMs)
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
            onBeforeRetry = { nowMs += 30_000L },
        )

        assertEquals(2, attempts)
        assertEquals(baseline, result)
        assertEquals(listOf(0L), scheduledDelays)
        assertTrue(sleeps.isEmpty())
    }

    @Test
    fun `interactive retry aborts when Retry-After equals the whole window`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var attempts = 0
        var waits = 0
        var scheduled = 0
        var sleeps = 0
        val failure = HttpException("rate limited", statusCode = 429, retryAfterMs = 60_000L)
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
                onBeforeRetry = { waits++ },
            )
        }.exceptionOrNull()

        // Sleeping the full Retry-After would leave zero budget for the next attempt.
        assertSame(failure, thrown)
        assertEquals(1, attempts)
        assertEquals(0, waits)
        assertEquals(0, scheduled)
        assertEquals(0, sleeps)
    }

    @Test
    fun `interactive retry aborts when onBeforeRetry reaches the deadline exactly`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
        var waits = 0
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
                    nowMs += 60_000L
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
    fun `interactive retry propagates cancellation during onBeforeRetry`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
        var scheduled = 0
        var sleeps = 0
        val failure = HttpException("rate limited", statusCode = 429, retryAfterMs = 5_000L)
        val step = async {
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
                    currentCoroutineContext()[Job]!!.cancel(
                        CancellationException("stopped during retry wait")
                    )
                },
            )
        }
        val thrown = runCatching { step.await() }.exceptionOrNull()

        assertTrue("cancellation must escape", thrown is CancellationException)
        assertEquals(1, attempts)
        assertEquals(0, scheduled)
        assertEquals(0, sleeps)
    }

    @Test
    fun `interactive retry propagates cancellation during sleep`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var nowMs = 0L
        var attempts = 0
        var scheduled = 0
        var sleeps = 0
        val failure = HttpException("server error", statusCode = 503)
        val step = async {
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
                    currentCoroutineContext()[Job]!!.cancel(
                        CancellationException("stopped during retry sleep")
                    )
                },
                attemptExecution = { _, _ ->
                    attempts++
                    throw failure
                },
                currentAttemptMessages = { baseline },
                maxRetries = 12,
                retryWindowMs = 60_000L,
            )
        }
        val thrown = runCatching { step.await() }.exceptionOrNull()

        assertTrue("cancellation must escape", thrown is CancellationException)
        assertEquals(1, attempts)
        assertEquals(1, scheduled)
        assertEquals(1, sleeps)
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

    @Test
    fun `remainingRetryAfterMs deducts elapsed time and handles clock edges`() {
        assertEquals(
            5_000L,
            remainingRetryAfterMs(
                retryAfterMs = 20_000L,
                failureObservedMonotonicMs = 1_000L,
                nowMonotonicMs = 16_000L,
            ),
        )
        assertEquals(0L, remainingRetryAfterMs(20_000L, 1_000L, 21_000L))
        // A backwards clock never extends the server delay.
        assertEquals(20_000L, remainingRetryAfterMs(20_000L, 1_000L, 500L))
        assertEquals(20_000L, remainingRetryAfterMs(20_000L, 1_000L, 1_000L))
        // Overflowed monotonic subtraction means the delay has long elapsed.
        assertEquals(0L, remainingRetryAfterMs(20_000L, Long.MIN_VALUE, Long.MAX_VALUE))
        assertEquals(0L, remainingRetryAfterMs(-1_000L, 0L, 0L))
    }
}
