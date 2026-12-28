package me.rerere.asr.providers

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class RealtimeStopTransportTest {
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
    fun `stop sends commit waits for commit and final transcript then closes`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        var timedOut = false
        val transport = RecordingTransport { text ->
            pending.update { it.committed("item-1").finished("item-1") }
            true
        }

        finishRealtimeStop(
            transport = transport,
            pending = pending,
            recorder = null,
            timeoutMs = 1_000L,
            onTimeout = { timedOut = true },
        )

        assertEquals(listOf(COMMIT_EVENT_JSON), transport.sent)
        assertEquals(1000, transport.closedCode ?: -1)
        assertEquals("stop", transport.closedReason)
        assertFalse(timedOut)
        assertTrue(pending.value.isSettled)
    }

    @Test
    fun `stop waits for cancelled recorder before sending commit`() = runBlocking {
        val pending = MutableStateFlow(PendingTranscription())
        val recorderFinished = AtomicBoolean(false)
        val recorderScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val recorder = recorderScope.launch {
            try {
                awaitCancellation()
            } finally {
                recorderFinished.set(true)
            }
        }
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
}
