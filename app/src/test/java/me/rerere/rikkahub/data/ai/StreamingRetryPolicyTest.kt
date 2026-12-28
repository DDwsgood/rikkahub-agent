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
    fun `openrouter admission 429 classification and delays`() {
        val admission = HttpException(
            "busy",
            statusCode = 429,
            retryAfterMs = 12_000L,
            limitSource = "openrouter_admission_control",
        )
        assertTrue(isOpenRouterAdmissionTimeout(admission))
        assertTrue(isOpenRouterAdmissionTimeout(IOException("wrapped", admission)))
        assertFalse(isOpenRouterAdmissionTimeout(HttpException("rate", statusCode = 429)))
        assertFalse(
            isOpenRouterAdmissionTimeout(
                HttpException("rate", statusCode = 429, limitSource = "openrouter_rate_limit"),
            )
        )
        assertEquals(12_000L, admissionRetryDelayMs(admission, 1))
        assertEquals(
            60_000L,
            admissionRetryDelayMs(
                HttpException(
                    "busy",
                    statusCode = 429,
                    retryAfterMs = 600_000L,
                    limitSource = "openrouter_admission_control",
                ),
                1,
            ),
        )
        val noRetryAfter = HttpException(
            "busy",
            statusCode = 429,
            limitSource = "openrouter_admission_control",
        )
        assertEquals(
            listOf(5_000L, 15_000L, 30_000L, 30_000L),
            (1..4).map { admissionRetryDelayMs(noRetryAfter, it) },
        )
        assertEquals(null, admissionRetryDelayMs(HttpException("plain", statusCode = 429), 1))
        assertEquals(
            ADMISSION_RETRY_TOTAL_BUDGET_MS,
            3 * MAX_ADMISSION_RETRY_AFTER_MS + MIN_ADMISSION_ATTEMPT_BUDGET_MS,
        )
        assertEquals(ADMISSION_RETRY_TOTAL_BUDGET_MS, effectiveRetryWindowMs(60_000L, admissionTimeout = true))
        assertEquals(60_000L, effectiveRetryWindowMs(60_000L, admissionTimeout = false))

        // An outer no-status or wrapped HttpException must not hide an inner admission 429.
        val outerNoStatus = HttpException("outer", statusCode = null, cause = admission)
        assertTrue(isOpenRouterAdmissionTimeout(outerNoStatus))
        assertEquals(12_000L, admissionRetryDelayMs(outerNoStatus, 1))
        val outerServerError = HttpException("outer 503", statusCode = 503, cause = admission)
        assertTrue(isOpenRouterAdmissionTimeout(outerServerError))
        assertTrue(admissionRetryDelayMs(outerServerError, 1) == 12_000L)
    }

    @Test
    fun `interactive admission retries use 5 15 30 seconds and preserve final failure`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        val failure = HttpException(
            "could not verify available credits",
            statusCode = 429,
            limitSource = "openrouter_admission_control",
        )
        var nowMs = 0L
        var attempts = 0
        val budgets = mutableListOf<RetryWindowBudget>()
        val scheduledDelays = mutableListOf<Long>()
        val sleeps = mutableListOf<Long>()
        val thrown = runCatching {
            runTaskRetryableModelStep(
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
                attemptExecution = { _, budget ->
                    attempts++
                    budgets += budget
                    throw failure
                },
                currentAttemptMessages = { baseline },
                maxRetries = 12,
                retryWindowMs = 60_000L,
            )
        }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals(4, attempts)
        assertEquals(listOf(5_000L, 15_000L, 30_000L), scheduledDelays)
        assertEquals(scheduledDelays, sleeps)
        assertTrue(budgets.first() is RetryWindowBudget.Initial)
        val retryBudgets = budgets.drop(1).map { it as RetryWindowBudget.Bounded }
        // The default 60s window would leave only 10s for the final attempt; admission uses its
        // independent bounded budget and keeps a real request window.
        assertEquals(listOf(205_000L, 190_000L, 160_000L), retryBudgets.map { it.remainingMs })
        assertTrue(retryBudgets.all { it.remainingMs >= MIN_ADMISSION_ATTEMPT_BUDGET_MS })
        assertTrue(sleeps.sum() <= ADMISSION_RETRY_TOTAL_BUDGET_MS)
    }

    @Test
    fun `interactive admission retry honors capped retry after on the default window`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        val failure = HttpException(
            "busy",
            statusCode = 429,
            retryAfterMs = 90_000L,
            limitSource = "openrouter_admission_control",
        )
        var nowMs = 0L
        var attempts = 0
        val budgets = mutableListOf<RetryWindowBudget>()
        val scheduledDelays = mutableListOf<Long>()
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
                nowMs += it
            },
            attemptExecution = { _, budget ->
                attempts++
                budgets += budget
                if (attempts == 1) throw failure
                assertEquals(60_000L, nowMs)
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            // Default TASK_GENERATION_RETRY_WINDOW_MS (60s) is intentionally used here.
        )

        assertEquals(baseline, result)
        assertEquals(2, attempts)
        assertEquals(listOf(60_000L), scheduledDelays)
        assertEquals(
            RetryWindowBudget.Bounded(ADMISSION_RETRY_TOTAL_BUDGET_MS - 60_000L),
            budgets.last(),
        )
    }

    @Test
    fun `task admission retry honors exact 60s retry after on the default window`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        val failure = HttpException(
            "busy",
            statusCode = 429,
            retryAfterMs = 60_000L,
            limitSource = "openrouter_admission_control",
        )
        var nowMs = 0L
        var attempts = 0
        val budgets = mutableListOf<RetryWindowBudget>()
        val scheduledDelays = mutableListOf<Long>()
        val result = runTaskRetryableModelStep(
            initialMessages = baseline,
            isTaskSession = true,
            drainSteer = { emptyList() },
            onSteerInjected = {},
            onRollback = { _, _ -> },
            onRetryScheduled = { _, delayMs, _ -> scheduledDelays += delayMs },
            onRecovered = {},
            monotonicClockMs = { nowMs },
            sleepMs = {
                nowMs += it
            },
            attemptExecution = { _, budget ->
                attempts++
                budgets += budget
                if (attempts == 1) throw failure
                assertEquals(60_000L, nowMs)
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
        )

        assertEquals(baseline, result)
        assertEquals(2, attempts)
        assertEquals(listOf(60_000L), scheduledDelays)
        assertTrue(budgets.last() is RetryWindowBudget.Bounded)
        assertTrue((budgets.last() as RetryWindowBudget.Bounded).remainingMs >= MIN_ADMISSION_ATTEMPT_BUDGET_MS)
    }

    @Test
    fun `known non admission 429 limit source fails fast while plain 429 remains compatible`() {
        val knownLimit = HttpException(
            "rate limited",
            statusCode = 429,
            limitSource = "openrouter_rate_limit",
        )
        assertFalse(shouldRetryInteractiveGenerationFailure(knownLimit, 0))
        assertFalse(
            shouldRetryGenerationStreamFailure(knownLimit, 0, maxRetries = 5, receivedMeaningfulOutput = false),
        )
        assertFalse(shouldRetryTaskGenerationFailure(knownLimit, 0))

        val plainRateLimit = HttpException("rate limited", statusCode = 429)
        assertTrue(shouldRetryInteractiveGenerationFailure(plainRateLimit, 0))
        assertTrue(
            shouldRetryGenerationStreamFailure(plainRateLimit, 0, maxRetries = 5, receivedMeaningfulOutput = false),
        )
        assertTrue(shouldRetryTaskGenerationFailure(plainRateLimit, 0))
        assertFalse(
            shouldRetryTaskGenerationFailure(
                HttpException("RESOURCE_EXHAUSTED: quota", statusCode = 429),
                0,
            ),
        )
    }

    @Test
    fun `admission 429 permits three retries after the initial request in all paths`() {
        assertEquals(3, OPENROUTER_ADMISSION_MAX_RETRIES)
        val admission = HttpException(
            "busy",
            statusCode = 429,
            limitSource = "openrouter_admission_control",
        )
        // retryAttempt counts retries already performed: 0, 1, 2 allow three retries after the
        // initial request (four total requests); retryAttempt == 3 stops.
        for (retryAttempt in 0..2) {
            assertTrue(shouldRetryInteractiveGenerationFailure(admission, retryAttempt))
            assertTrue(
                shouldRetryGenerationStreamFailure(admission, retryAttempt.toLong(), 5, false),
            )
            assertTrue(shouldRetryTaskGenerationFailure(admission, retryAttempt))
        }
        assertFalse(shouldRetryInteractiveGenerationFailure(admission, 3))
        assertFalse(shouldRetryGenerationStreamFailure(admission, 3L, 5, false))
        assertFalse(shouldRetryTaskGenerationFailure(admission, 3))
    }

    @Test
    fun `admission retry then non admission failure returns to the normal retry window budget`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        val admission = HttpException(
            "busy",
            statusCode = 429,
            limitSource = "openrouter_admission_control",
        )
        val serverError = HttpException("server", statusCode = 503)
        var nowMs = 0L
        var attempts = 0
        val budgets = mutableListOf<RetryWindowBudget>()
        val scheduledDelays = mutableListOf<Long>()
        val result = runTaskRetryableModelStep(
            initialMessages = baseline,
            isTaskSession = false,
            drainSteer = { emptyList() },
            onSteerInjected = {},
            onRollback = { _, _ -> },
            onRetryScheduled = { _, delayMs, _ -> scheduledDelays += delayMs },
            onRecovered = {},
            monotonicClockMs = { nowMs },
            sleepMs = { nowMs += it },
            attemptExecution = { _, budget ->
                attempts++
                budgets += budget
                when (attempts) {
                    1 -> throw admission
                    2 -> throw serverError
                    else -> baseline
                }
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
        )

        assertEquals(baseline, result)
        assertEquals(3, attempts)
        assertEquals(listOf(5_000L, 4_230L), scheduledDelays)
        assertEquals(
            RetryWindowBudget.Bounded(ADMISSION_RETRY_TOTAL_BUDGET_MS - 5_000L),
            budgets[1],
        )
        // After the non-admission 503, the normal 60s window applies again to the retry attempt.
        assertEquals(RetryWindowBudget.Bounded(50_770L), budgets.last())
    }

    @Test
    fun `admission retry after deducts onBeforeRetry wait across attempts`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        val failure = HttpException(
            "busy",
            statusCode = 429,
            retryAfterMs = 60_000L,
            limitSource = "openrouter_admission_control",
        )
        var nowMs = 0L
        var attempts = 0
        val budgets = mutableListOf<RetryWindowBudget>()
        val scheduledDelays = mutableListOf<Long>()
        val result = runTaskRetryableModelStep(
            initialMessages = baseline,
            isTaskSession = false,
            drainSteer = { emptyList() },
            onSteerInjected = {},
            onRollback = { _, _ -> },
            onRetryScheduled = { _, delayMs, _ -> scheduledDelays += delayMs },
            onRecovered = {},
            monotonicClockMs = { nowMs },
            sleepMs = { nowMs += it },
            attemptExecution = { _, budget ->
                attempts++
                budgets += budget
                if (attempts == 1) throw failure
                assertEquals(60_000L, nowMs)
                baseline
            },
            currentAttemptMessages = { baseline },
            maxRetries = 12,
            retryWindowMs = 60_000L,
            onBeforeRetry = {
                if (attempts == 1) nowMs += 20_000L
            },
        )

        assertEquals(baseline, result)
        assertEquals(2, attempts)
        // 60s Retry-After minus the 20s onBeforeRetry wait already spent.
        assertEquals(listOf(40_000L), scheduledDelays)
        assertEquals(
            RetryWindowBudget.Bounded(ADMISSION_RETRY_TOTAL_BUDGET_MS - 60_000L),
            budgets.last(),
        )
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
