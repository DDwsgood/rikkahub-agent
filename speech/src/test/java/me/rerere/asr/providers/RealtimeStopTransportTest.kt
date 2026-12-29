package me.rerere.asr.providers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class RealtimeStopTransportTest {
    @Test
    fun `failed item cannot settle another item or pending final commit`() {
        val pending = PendingTranscription(awaitingCommit = true, items = setOf("a", "b"), serverVad = true)
        val after = pending.failed("a")
        assertEquals(setOf("b"), after.items)
        assertTrue(after.awaitingCommit)
        assertFalse(after.finished("b").isSettled)
        assertTrue(after.finished("b").committed("c").finished("c").isSettled)
    }

    private class RecordingTransport(
        private val onSend: (String) -> Boolean = { true },
    ) : RealtimeStopTransport {
        val sent = mutableListOf<String>()
        var closedCode: Int? = null
        var closedReason: String? = null

        override fun send(text: String): Boolean {
            sent += text
            return onSend(text)
        }

        override fun close(code: Int, reason: String) {
            closedCode = code
            closedReason = reason
        }
    }

    @Test
    fun `stop sends commit and waits for asynchronous final transcript before closing`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        val commitSent = CompletableDeferred<Unit>()
        var timedOut = false
        val transport = RecordingTransport { _ ->
            commitSent.complete(Unit)
            true
        }
        val stopJob = launch {
            finishRealtimeStop(
                transport = transport,
                pending = pending,
                recorder = null,
                timeoutMs = 1_000L,
                onTimeout = { timedOut = true },
            )
        }

        commitSent.await()
        // Give the stop coroutine a chance to enter the pending wait; it must not close early.
        kotlinx.coroutines.yield()
        assertEquals(listOf(COMMIT_EVENT_JSON), transport.sent)
        assertNull("transport must stay open until final transcript arrives", transport.closedCode)
        assertFalse(timedOut)

        pending.value = pending.value.committed("item-1").finished("item-1")
        stopJob.join()

        assertEquals(1000, transport.closedCode ?: -1)
        assertEquals("stop", transport.closedReason)
        assertFalse(timedOut)
        assertTrue(pending.value.isSettled)
    }

    @Test
    fun `stop waits for cancelled recorder before sending commit`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        val recorderFinished = AtomicBoolean(false)
        val recorderStarted = CompletableDeferred<Unit>()
        val recorderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val recorder = recorderScope.launch {
            try {
                recorderStarted.complete(Unit)
                awaitCancellation()
            } finally {
                recorderFinished.set(true)
            }
        }
        // Wait until the coroutine body actually started before cancelling: cancelling an
        // unstarted Job skips its body/finally entirely and would make this assert meaningless.
        recorderStarted.await()
        recorder.cancel()
        val transport = RecordingTransport { _ ->
            assertTrue("recorder must finish before commit is sent", recorderFinished.get())
            false
        }

        finishRealtimeStop(
            transport = transport,
            pending = pending,
            recorder = recorder,
            timeoutMs = 1_000L,
        )

        assertEquals(1, transport.sent.size)
        assertEquals(1000, transport.closedCode ?: -1)
        assertTrue(pending.value.isSettled)
        recorderScope.cancel()
    }

    @Test
    fun `stop times out and closes when server never finishes transcription`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        var timedOut = false
        val transport = RecordingTransport { true }

        finishRealtimeStop(
            transport = transport,
            pending = pending,
            recorder = null,
            timeoutMs = 25L,
            onTimeout = { timedOut = true },
        )

        assertTrue(timedOut)
        assertTrue(transport.sent.single() == COMMIT_EVENT_JSON)
        assertEquals(1000, transport.closedCode ?: -1)
        assertTrue("pending waits for a final event after timeout", pending.value.awaitingCommit)
    }

    @Test
    fun `failed commit send clears pending and closes without waiting`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        var timedOut = false
        val transport = RecordingTransport { false }

        finishRealtimeStop(
            transport = transport,
            pending = pending,
            recorder = null,
            timeoutMs = 5_000L,
            onTimeout = { timedOut = true },
        )

        assertFalse(timedOut)
        assertTrue(pending.value.isSettled)
        assertEquals(1000, transport.closedCode ?: -1)
    }

    @Test
    fun `stuck recorder join times out and closes without sending a late commit`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        val recorderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stuckStarted = CompletableDeferred<Unit>()
        val stuckRecorder = recorderScope.launch {
            stuckStarted.complete(Unit)
            awaitCancellation()
        }
        stuckStarted.await()
        var joinTimedOut = false
        val transport = RecordingTransport { true }

        try {
            finishRealtimeStop(
                transport = transport,
                pending = pending,
                recorder = stuckRecorder,
                timeoutMs = 5_000L,
                recorderJoinTimeoutMs = 25L,
                onRecorderJoinTimeout = { joinTimedOut = true },
            )
        } finally {
            recorderScope.cancel()
        }

        assertTrue(joinTimedOut)
        assertTrue("must not commit while audio frames may still arrive", transport.sent.isEmpty())
        assertEquals(1000, transport.closedCode ?: -1)
        assertTrue(pending.value.isSettled)
    }

    @Test
    fun `cancelled stop wait still closes transport`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        val commitSent = CompletableDeferred<Unit>()
        val transport = RecordingTransport { _ ->
            commitSent.complete(Unit)
            true
        }
        val stopJob = launch {
            finishRealtimeStop(
                transport = transport,
                pending = pending,
                recorder = null,
                timeoutMs = 10_000L,
            )
        }
        commitSent.await()
        stopJob.cancelAndJoin()

        assertEquals(1000, transport.closedCode ?: -1)
    }

    @Test
    fun `stop handshake only clears Stopping and preserves Error states`() {
        val stopping = ASRState(status = ASRStatus.Stopping, isAvailable = true, transcript = "hi")
        val idle = stopping.afterStopHandshake()
        assertEquals(ASRStatus.Idle, idle.status)
        assertTrue(idle.isAvailable)
        assertEquals("hi", idle.transcript)
        assertNull(idle.errorMessage)

        val error = ASRState(status = ASRStatus.Error, errorMessage = "boom")
        assertEquals(error, error.afterStopHandshake())
    }

    @Test
    fun `socket close settles stopping to idle but preserves Error state`() {
        val stopping = ASRState(status = ASRStatus.Stopping, isAvailable = true, transcript = "hi")
        val idle = stopping.afterSocketClosed()
        assertEquals(ASRStatus.Idle, idle.status)
        assertNull(idle.errorMessage)
        assertEquals("hi", idle.transcript)

        val error = ASRState(status = ASRStatus.Error, errorMessage = "boom")
        assertEquals(error, error.afterSocketClosed())
    }

    @Test
    fun `error transition preserves Stopping and sets Error otherwise`() {
        val stopping = ASRState(
            status = ASRStatus.Stopping,
            isAvailable = true,
            transcript = "partial",
        )
        assertEquals(stopping, stopping.afterError("websocket failed"))

        val listening = ASRState(status = ASRStatus.Listening, isAvailable = true)
        val errored = listening.afterError("websocket failed")
        assertEquals(ASRStatus.Error, errored.status)
        assertEquals("websocket failed", errored.errorMessage)
        assertTrue(errored.isAvailable)
    }
}
