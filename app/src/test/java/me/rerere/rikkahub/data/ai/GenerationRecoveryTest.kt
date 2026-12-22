package me.rerere.rikkahub.data.ai

import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.ResponseStreamErrorException
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import java.io.EOFException
import java.net.ProtocolException
import javax.net.ssl.SSLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationRecoveryTest {

    private fun text(value: String) = UIMessagePart.Text(value)

    private fun tool(
        id: String,
        name: String = "task_wait",
        input: String = "{}",
        approvalState: ToolApprovalState = ToolApprovalState.Auto,
        output: List<UIMessagePart> = listOf(text("""{"reason":"all_completed"}""")),
        executionStartedAt: Long? = null,
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = input,
        output = output,
        approvalState = approvalState,
        executionStartedAt = executionStartedAt,
    )

    // ---------------------------------------------------------------------
    // 1. Failure recovery must never rewrite already-executed tools
    // ---------------------------------------------------------------------

    @Test
    fun `generation failure preserves executed task_wait and only denies unexecuted tools`() {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(text("run task")))
        val executedAuto = tool(
            id = "wait-1",
            name = "task_wait",
            approvalState = ToolApprovalState.Auto,
            output = listOf(text("""{"reason":"all_completed","tasks":[]}""")),
            executionStartedAt = 100L,
        )
        // Malformed legacy shape: output exists (isExecuted == true) while approvalState is Pending.
        val executedPending = tool(
            id = "legacy-1",
            name = "legacy_tool",
            approvalState = ToolApprovalState.Pending,
            output = listOf(text("already done")),
            executionStartedAt = 101L,
        )
        val unexecutedAuto = tool(
            id = "auto-1",
            name = "workspace_status",
            approvalState = ToolApprovalState.Auto,
            output = emptyList(),
        )
        val unexecutedPending = tool(
            id = "pending-1",
            name = "workspace_shell",
            approvalState = ToolApprovalState.Pending,
            output = emptyList(),
        )
        val assistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                text("working"),
                executedAuto,
                executedPending,
                unexecutedAuto,
                unexecutedPending,
            ),
        )
        val failure = SocketException("Software caused connection abort")

        val updated = markUnexecutedToolsFailedAfterGenerationError(listOf(user, assistant), failure)

        val last = updated.last()
        assertEquals(MessageRole.ASSISTANT, last.role)
        assertEquals(user, updated.first())
        assertEquals(text("working"), last.parts[0])
        // Executed tool parts are returned untouched (same instances, original state + output).
        assertSame(executedAuto, last.parts[1])
        assertSame(executedPending, last.parts[2])
        val savedWait = last.parts[1] as UIMessagePart.Tool
        assertTrue(savedWait.isExecuted)
        assertTrue(savedWait.approvalState is ToolApprovalState.Auto)
        assertEquals(executedAuto.output, savedWait.output)
        assertEquals(100L, savedWait.executionStartedAt)

        val deniedAuto = last.parts[3] as UIMessagePart.Tool
        val deniedPending = last.parts[4] as UIMessagePart.Tool
        assertFalse(deniedAuto.isExecuted)
        assertFalse(deniedPending.isExecuted)
        assertTrue(deniedAuto.approvalState is ToolApprovalState.Denied)
        assertTrue(deniedPending.approvalState is ToolApprovalState.Denied)
        val autoReason = (deniedAuto.approvalState as ToolApprovalState.Denied).reason
        assertTrue(autoReason.contains("generation_failed_before_execution"))
        assertTrue(autoReason.contains("SocketException"))
        assertTrue(autoReason.contains("Software caused connection abort"))
    }

    @Test
    fun `failure recovery leaves non-assistant last message unchanged`() {
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(text("hello"))),
            UIMessage(role = MessageRole.USER, parts = listOf(text("again"))),
        )
        val updated = markUnexecutedToolsFailedAfterGenerationError(
            messages,
            SocketException("Software caused connection abort"),
        )
        assertSame(messages, updated)
    }

    // ---------------------------------------------------------------------
    // 2. Duplicate/blank toolCallId repair and canonical LoopGuard signatures
    // ---------------------------------------------------------------------

    @Test
    fun `duplicate and blank tool call ids are repaired without losing outputs`() {
        val first = tool(id = "dup", name = "a", output = listOf(text("first result")))
        val second = tool(id = "dup", name = "b", output = listOf(text("second result")))
        val blank = tool(id = "", name = "c", output = listOf(text("third result")))
        val existing = tool(id = "dup-dup-1", name = "d", output = listOf(text("fourth result")))
        val assistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(first, second, blank, existing),
        )
        val messages = listOf(UIMessage.user("go"), assistant)

        val repaired = repairDuplicateToolCallIds(messages)
        val repairedTools = repaired.last().parts.filterIsInstance<UIMessagePart.Tool>()
        val ids = repairedTools.map { it.toolCallId }

        assertEquals(4, ids.size)
        assertEquals(4, ids.toSet().size)
        assertEquals("dup", ids[0])
        assertTrue(ids[1].isNotBlank() && ids[1] != "dup")
        assertTrue(ids[2].isNotBlank())
        assertEquals("dup-dup-1", ids[3])
        assertTrue(ids[1] != ids[3])
        assertEquals(listOf("first result", "second result", "third result", "fourth result"), repairedTools.map {
            (it.output.single() as UIMessagePart.Text).text
        })
        assertEquals(listOf("a", "b", "c", "d"), repairedTools.map { it.toolName })
    }

    @Test
    fun `already unique tool call ids are returned untouched`() {
        val messages = listOf(
            UIMessage.user("go"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(tool(id = "a"), tool(id = "b")),
            ),
        )
        assertSame(messages, repairDuplicateToolCallIds(messages))
    }

    @Test
    fun `canonical signature ignores JSON key order and whitespace`() {
        val a = toolCallSignature("workspace_read_file", """ { "b" : 2, "a" : { "y": 1, "x": 0 } } """)
        val b = toolCallSignature("workspace_read_file", """{"a":{"x":0,"y":1},"b":2}""")
        assertEquals(a, b)
        assertTrue(a != toolCallSignature("workspace_read_file", """{"a":{"x":0,"y":2},"b":2}"""))
        // Arrays keep their ordered semantics.
        assertTrue(
            toolCallSignature("t", """{"a":[1,2]}""") !=
                toolCallSignature("t", """{"a":[2,1]}""")
        )
        // Non-JSON input falls back to whitespace-normalized text.
        assertEquals(toolCallSignature("shell", "  echo   hi "), toolCallSignature("shell", "echo hi"))
    }

    @Test
    fun `loop guard trip count is recovered from prior transcript envelopes in the current turn`() {
        val loopDetected = tool(
            id = "loop-1",
            name = "read_window_tree",
            output = listOf(text("""{"error":"loop_detected"}""")),
        )
        val earlierTurnLoop = tool(
            id = "loop-old",
            name = "read_window_tree",
            output = listOf(text("""{"error":"loop_detected"}""")),
        )
        val messages = listOf(
            UIMessage.user("old turn"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(earlierTurnLoop)),
            UIMessage.user("current turn"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(loopDetected)),
        )
        assertEquals(1, countLoopGuardTripsInTurn(messages))
    }

    // ---------------------------------------------------------------------
    // 3. Failure classification and interactive retry policy
    // ---------------------------------------------------------------------

    @Test
    fun `network failures are classified with specific localized-resource categories`() {
        assertEquals(
            GenerationFailureKind.DISCONNECTED,
            classifyGenerationFailure(SocketException("Software caused connection abort")),
        )
        assertEquals(
            GenerationFailureKind.DISCONNECTED,
            classifyGenerationFailure(RuntimeException("wrap", SocketException("connection reset"))),
        )
        assertEquals(
            GenerationFailureKind.DISCONNECTED,
            classifyGenerationFailure(IOException("Broken pipe")),
        )
        assertEquals(
            GenerationFailureKind.UNKNOWN_HOST,
            classifyGenerationFailure(UnknownHostException("api.example.com")),
        )
        assertEquals(
            GenerationFailureKind.TIMEOUT,
            classifyGenerationFailure(SocketTimeoutException("Read timed out")),
        )
        assertEquals(
            GenerationFailureKind.UNREACHABLE,
            classifyGenerationFailure(ConnectException("Failed to connect to api.example.com/1.2.3.4:443")),
        )
        assertEquals(GenerationFailureKind.OTHER, classifyGenerationFailure(IllegalStateException("bad json")))
        assertNotNull(generationNetworkErrorRes(GenerationFailureKind.DISCONNECTED))
        assertNotNull(generationNetworkErrorRes(GenerationFailureKind.UNKNOWN_HOST))
        assertNotNull(generationNetworkErrorRes(GenerationFailureKind.TIMEOUT))
        assertNotNull(generationNetworkErrorRes(GenerationFailureKind.UNREACHABLE))
        assertEquals(null, generationNetworkErrorRes(GenerationFailureKind.OTHER))

        val timeoutEx = runCatching { runBlocking { withTimeout(1L) { delay(50L) } } }.exceptionOrNull()
        assertEquals(GenerationFailureKind.TIMEOUT, classifyGenerationFailure(timeoutEx!!))
    }

    @Test
    fun `interactive retry allows transient failures only before meaningful output`() {
        assertTrue(shouldRetryInteractiveGenerationFailure(IOException("Software caused connection abort"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(SocketException("Software caused connection abort"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(SocketTimeoutException("timeout"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(HttpException("server", statusCode = 503), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(HttpException("rate limit", statusCode = 429), 0))

        assertFalse(
            "partial output must never be replayed",
            shouldRetryInteractiveGenerationFailure(IOException("connection reset"), 0, receivedMeaningfulOutput = true),
        )
        assertFalse(
            "retry budget exhausted",
            shouldRetryInteractiveGenerationFailure(IOException("connection reset"), 12, maxRetries = 12),
        )
        assertFalse(
            "user cancellation",
            shouldRetryInteractiveGenerationFailure(CancellationException("stopped"), 0),
        )
        assertFalse(
            "Error is not retryable",
            shouldRetryInteractiveGenerationFailure(AssertionError("bug"), 0),
        )
        assertFalse(
            "deterministic 4xx",
            shouldRetryInteractiveGenerationFailure(HttpException("bad request", statusCode = 400), 0),
        )
        assertFalse(
            "provider business error",
            shouldRetryInteractiveGenerationFailure(
                ResponseStreamErrorException("context_length_exceeded", "maximum context length"),
                0,
            ),
        )
        assertFalse(
            "wrapped provider business error",
            shouldRetryInteractiveGenerationFailure(
                RuntimeException(
                    "wrap",
                    ResponseStreamErrorException("context_length_exceeded", "maximum context length"),
                ),
                0,
            ),
        )
        assertFalse(
            "quota exhausted 429",
            shouldRetryInteractiveGenerationFailure(
                HttpException("RESOURCE_EXHAUSTED: quota", statusCode = 429),
                0,
            ),
        )
        assertFalse(
            "zero retry budget (auto retry disabled)",
            shouldRetryInteractiveGenerationFailure(IOException("abort"), 0, maxRetries = 0),
        )
    }

    @Test
    fun `interactive retry only accepts network and transport failures`() {
        // Network/transport failures (including wrapped ones) remain retryable.
        assertTrue(shouldRetryInteractiveGenerationFailure(UnknownHostException("api.example.com"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(ConnectException("Failed to connect"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(SocketException("Connection reset"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(SocketTimeoutException("Read timed out"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(IOException("Broken pipe"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(EOFException("unexpected end of stream"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(ProtocolException("Unexpected status line"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(SSLException("handshake reset"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(IOException("Model returned empty response without meaningful output"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(IOException("Response stream failed (HTTP 503)"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(IOException("Response stream closed unexpectedly"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(Exception("Failed to get response: 503 Service Unavailable"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(Exception("Failed to get response: 429 slow down"), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(Exception("Stream failed"), 0))
        assertFalse(shouldRetryInteractiveGenerationFailure(IOException("Response stream failed (HTTP 400)"), 0))
        assertFalse(shouldRetryInteractiveGenerationFailure(Exception("Failed to get response: 401 invalid key"), 0))
        assertTrue(
            "wrapped transport cause should stay retryable",
            shouldRetryInteractiveGenerationFailure(
                RuntimeException("wrapper", SocketException("Software caused connection abort")),
                0,
            ),
        )
        // Provider status errors retain their existing 5xx/retryable-4xx/unknown-status handling.
        assertTrue(shouldRetryInteractiveGenerationFailure(HttpException("no status known", statusCode = null), 0))
        assertTrue(shouldRetryInteractiveGenerationFailure(HttpException("server", statusCode = 502), 0))
        for (statusCode in listOf(408, 409, 425, 429)) {
            assertTrue(
                "status $statusCode should retry",
                shouldRetryInteractiveGenerationFailure(HttpException("transient", statusCode = statusCode), 0),
            )
        }

        // Deterministic programming/parsing/state failures must fail immediately.
        val parseFailure = runCatching { Json.parseToJsonElement("{\"incomplete\":") }.exceptionOrNull()
        assertNotNull("expected a real JSON parse failure", parseFailure)
        val deterministicFailures = listOf(
            NullPointerException("bug"),
            IllegalStateException("response body could not be decoded"),
            IllegalArgumentException("invalid argument"),
            ClassCastException("wrong type"),
            IndexOutOfBoundsException("bad index"),
            parseFailure!!,
            RuntimeException("wrapper", NullPointerException("inner bug")),
            IOException("disk full"),
        )
        deterministicFailures.forEachIndexed { index, failure ->
            assertFalse(
                "deterministic failure #$index (${failure.javaClass.name}) must not consume retry budget",
                shouldRetryInteractiveGenerationFailure(failure, 0),
            )
        }
    }

    @Test
    fun `interactive retry preserves cancellation timeout and retry budget semantics`() = runBlocking {
        val timeoutEx = runCatching {
            withTimeout(1L) { delay(50L) }
        }.exceptionOrNull()
        assertNotNull(timeoutEx)
        assertTrue(
            "coroutine timeout from the request budget is retryable while parent is active",
            shouldRetryInteractiveGenerationFailure(timeoutEx!!, 0),
        )
        assertFalse(
            "timeout must still respect retry budget",
            shouldRetryInteractiveGenerationFailure(timeoutEx, 12, maxRetries = 12),
        )
        assertFalse(
            "user cancellation marker must not retry",
            shouldRetryInteractiveGenerationFailure(IOException("Generation cancelled by user"), 0),
        )
        assertFalse(
            "wrapped user cancellation stays non-retryable",
            shouldRetryInteractiveGenerationFailure(RuntimeException("wrap", CancellationException("stop")), 0),
        )
        assertTrue(
            "last retry slot inside budget is allowed",
            shouldRetryInteractiveGenerationFailure(SocketException("connection reset"), 11, maxRetries = 12),
        )
        assertFalse(
            "retry slot at budget is rejected",
            shouldRetryInteractiveGenerationFailure(SocketException("connection reset"), 12, maxRetries = 12),
        )
    }

    @Test
    fun `interactive model step fails immediately on deterministic exception without rollback or wait`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var attempts = 0
        var rollbacks = 0
        var scheduled = 0
        var waits = 0
        val failure = IllegalStateException("response body could not be decoded")
        val thrown = runCatching {
            runTaskRetryableModelStep(
                initialMessages = baseline,
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> rollbacks++ },
                onRetryScheduled = { _, _, _ -> scheduled++ },
                onRecovered = {},
                sleepMs = {},
                maxRetries = 12,
                attemptProducedMeaningfulOutput = { false },
                onBeforeRetry = { waits++ },
                attemptExecution = { _, _ ->
                    attempts++
                    throw failure
                },
                currentAttemptMessages = { baseline },
            )
        }.exceptionOrNull()

        assertSame(failure, thrown)
        assertEquals("deterministic failure must run exactly once", 1, attempts)
        assertEquals(0, rollbacks)
        assertEquals(0, scheduled)
        assertEquals(0, waits)
    }

    // ---------------------------------------------------------------------
    // 4. Bounded outer retry driver for main Bot / task_wait continuation
    // ---------------------------------------------------------------------

    @Test
    fun `main bot retries transport abort before output with rollback and recovers`() = runBlocking {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(text("run task")))
        val baselineAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(tool(id = "wait-1", approvalState = ToolApprovalState.Auto, executionStartedAt = 100L)),
        )
        val baseline = listOf(user, baselineAssistant)
        var current = baseline
        var attempts = 0
        var rollbacks = 0
        var rollbackIdCount = 0
        var waits = 0
        var scheduled = 0
        var nowMs = 0L

        val finalMessages = runTaskRetryableModelStep(
            initialMessages = baseline,
            isTaskSession = false,
            drainSteer = { emptyList() },
            onSteerInjected = {},
            onRollback = { baselineMessages, rollbackIds ->
                rollbacks++
                rollbackIdCount += rollbackIds.size
                current = baselineMessages
            },
            onRetryScheduled = { _, delayMs, _ ->
                scheduled++
                assertTrue(delayMs >= 0L)
            },
            onRecovered = {},
            monotonicClockMs = { nowMs },
            sleepMs = { nowMs += it },
            maxRetries = 3,
            retryWindowMs = 60_000L,
            attemptProducedMeaningfulOutput = { false },
            onBeforeRetry = { remainingMs ->
                waits++
                assertTrue("remaining retry window must be positive", remainingMs > 0L)
                nowMs += 500L
            },
            attemptExecution = { requestMessages, _ ->
                attempts++
                if (attempts <= 2) {
                    current = requestMessages + UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
                    throw SocketException("Software caused connection abort")
                }
                current = requestMessages + UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(text("recovered")),
                )
                current
            },
            currentAttemptMessages = { current },
        )

        assertEquals(3, attempts)
        assertEquals(2, rollbacks)
        assertEquals(2, rollbackIdCount)
        assertEquals(2, waits)
        assertEquals(2, scheduled)
        assertEquals(MessageRole.ASSISTANT, finalMessages.last().role)
        assertEquals("recovered", finalMessages.last().toText())
        // The baseline assistant message with the completed task_wait call is preserved.
        assertTrue(finalMessages.any { it.id == baselineAssistant.id })
        val preservedWait = finalMessages.first { it.id == baselineAssistant.id }.getTools().single()
        assertTrue(preservedWait.isExecuted)
        assertTrue(preservedWait.approvalState is ToolApprovalState.Auto)
    }

    @Test
    fun `main bot never replays a partial stream failure`() = runBlocking {
        val baseline = listOf(UIMessage.user("go"))
        var attempts = 0
        var rollbacks = 0
        var waits = 0
        val failure = runCatching {
            runTaskRetryableModelStep(
                initialMessages = baseline,
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> rollbacks++ },
                onRetryScheduled = { _, _, _ -> },
                onRecovered = {},
                sleepMs = {},
                maxRetries = 12,
                attemptProducedMeaningfulOutput = { true },
                onBeforeRetry = { waits++ },
                attemptExecution = { _, _ ->
                    attempts++
                    throw SocketException("Software caused connection abort")
                },
                currentAttemptMessages = { baseline },
            )
        }.exceptionOrNull()

        assertTrue(failure is SocketException)
        assertEquals(1, attempts)
        assertEquals(0, rollbacks)
        assertEquals(0, waits)
    }

    @Test
    fun `exhausted main bot retry keeps completed task_wait output and state intact`() = runBlocking {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(text("wait for task")))
        val taskWait = tool(
            id = "wait-1",
            name = "task_wait",
            approvalState = ToolApprovalState.Auto,
            output = listOf(text("""{"reason":"all_completed","tasks":[]}""")),
            executionStartedAt = 555L,
        )
        val baseline = listOf(user, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(taskWait)))
        var current = baseline
        val failure = runCatching {
            runTaskRetryableModelStep(
                initialMessages = baseline,
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { baselineMessages, _ -> current = baselineMessages },
                onRetryScheduled = { _, _, _ -> },
                onRecovered = {},
                sleepMs = {},
                maxRetries = 2,
                attemptProducedMeaningfulOutput = { false },
                attemptExecution = { requestMessages, _ ->
                    current = requestMessages
                    throw SocketException("Software caused connection abort")
                },
                currentAttemptMessages = { current },
            )
        }.exceptionOrNull()

        assertTrue(failure is SocketException)
        val afterFailure = markUnexecutedToolsFailedAfterGenerationError(current, failure!!)
        val savedWait = afterFailure.last().getTools().single()
        assertTrue(savedWait.isExecuted)
        assertTrue(savedWait.approvalState is ToolApprovalState.Auto)
        assertEquals(taskWait.output, savedWait.output)
        assertEquals(555L, savedWait.executionStartedAt)
    }

    @Test
    fun `retry stops before another attempt when onBeforeRetry consumes the remaining window`() = runBlocking {
        var nowMs = 0L
        var attempts = 0
        val failure = runCatching {
            runTaskRetryableModelStep(
                initialMessages = emptyList(),
                isTaskSession = false,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> },
                onRetryScheduled = { _, _, _ -> },
                onRecovered = {},
                monotonicClockMs = { nowMs },
                sleepMs = {},
                maxRetries = 12,
                retryWindowMs = 1_000L,
                attemptProducedMeaningfulOutput = { false },
                onBeforeRetry = { nowMs += 2_000L },
                attemptExecution = { _, _ ->
                    attempts++
                    throw SocketException("Software caused connection abort")
                },
                currentAttemptMessages = { emptyList() },
            )
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals(1, attempts)
    }
}
