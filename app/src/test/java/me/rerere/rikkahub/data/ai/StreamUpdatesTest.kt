package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class StreamUpdatesTest {
    @Test
    fun `fast stream coalesces same-tick chunks and emits first chunk and complete tail`() = runBlocking {
        val chunks = List(2400) { StreamChunk.TextDelta("answer", "$it,") }
        val text = StringBuilder()
        val snapshots = flow {
            chunks.asFlow().collectStreamUpdates(merge = {
                text.append((it as StreamChunk.TextDelta).text)
            }, nowMs = { 0L }) { emit(text.toString()) }
        }.toList()
        assertEquals("0,", snapshots.first())
        assertEquals(chunks.joinToString("") { it.text }, snapshots.last())
        assertEquals(listOf("0,", chunks.joinToString("") { it.text }), snapshots)
    }

    @Test
    fun `fake clock flushes on deadline boundary and coalesces within the window`() = runBlocking {
        val chunks = List(5) { StreamChunk.TextDelta("answer", "$it,") }
        val text = StringBuilder()
        val clock = AtomicLong(0L)
        val snapshots = flow {
            chunks.asFlow().collectStreamUpdates(
                merge = {
                    text.append((it as StreamChunk.TextDelta).text)
                    clock.addAndGet(25L)
                },
                nowMs = { clock.get() },
            ) { emit(text.toString()) }
        }.toList()

        // Merges land at 25/50/75/100/125ms; the 50ms deadline flushes on chunk 3 and 5.
        assertEquals(
            listOf("0,", "0,1,2,", "0,1,2,3,4,"),
            snapshots,
        )
    }

    @Test
    fun `reasoning text and parallel tool boundaries are immediate`() = runBlocking {
        val events = listOf(
            StreamChunk.ReasoningDelta("r", "a"), StreamChunk.ReasoningDelta("r", "b"),
            StreamChunk.ReasoningEnd("r"), StreamChunk.TextDelta("t", "c"),
            StreamChunk.ToolCallStart("1"), StreamChunk.ToolCallDelta("1", inputDelta = "{"),
            StreamChunk.ToolCallDelta("1", inputDelta = "}"), StreamChunk.ToolCallDelta("2", inputDelta = "{}"),
            StreamChunk.ToolCallEnd("1"), StreamChunk.ToolCallEnd("2"),
        )
        val merged = mutableListOf<StreamChunk>()
        val published = mutableListOf<Int>()
        events.asFlow().collectStreamUpdates(merge = { merged += it }, nowMs = { 0L }) { published += merged.size }
        assertEquals(events, merged)
        assertEquals(listOf(1, 3, 4, 5, 6, 8, 9, 10), published)
    }

    @Test
    fun `quiet connection flushes its last fragment without waiting for another event`() = runBlocking {
        val flushed = CompletableDeferred<Unit>()
        var count = 0
        withTimeout(3_000) {
            flow {
                emit(StreamChunk.TextDelta("t", "a"))
                emit(StreamChunk.TextDelta("t", "b"))
                flushed.await()
            }.collectStreamUpdates({ count++ }) { if (count == 2) flushed.complete(Unit) }
        }
        assertTrue(flushed.isCompleted)
    }

    @Test
    fun `provider error publishes pending text and preserves the exception`() = runBlocking {
        val failure = IOException("disconnected")
        val published = mutableListOf<String>()
        val text = StringBuilder()
        val caught = runCatching {
            flow {
                emit(StreamChunk.TextDelta("t", "a"))
                emit(StreamChunk.TextDelta("t", "b"))
                throw failure
            }.collectStreamUpdates({ text.append((it as StreamChunk.TextDelta).text) }) { published += text.toString() }
        }.exceptionOrNull()
        // Debug stack-trace recovery may copy the exception at a coroutine boundary.
        assertTrue(caught is IOException)
        assertEquals(failure.message, caught?.message)
        assertTrue(generateSequence(caught) { it.cause }.any { it === failure })
        assertEquals(listOf("a", "ab"), published)
    }

    @Test
    fun `stop retains pending merge for finalization and closes the producer`() = runBlocking {
        val merged = CompletableDeferred<Unit>()
        var count = 0
        var closed = false
        val job = launch {
            flow {
                try {
                    emit(StreamChunk.TextDelta("t", "a"))
                    emit(StreamChunk.TextDelta("t", "b"))
                    awaitCancellation()
                } finally {
                    closed = true
                }
            }.collectStreamUpdates({ if (++count == 2) merged.complete(Unit) }) {}
        }
        withTimeout(3_000) { merged.await() }
        job.cancelAndJoin()
        assertTrue(closed)
        assertEquals(2, count)
    }

    @Test
    fun `batched fast stream applies every chunk in order with far fewer handler calls`() = runBlocking {
        val chunks = List(2400) { StreamChunk.TextDelta("answer", "$it,") }
        val applied = mutableListOf<StreamChunk>()
        val batchSizes = mutableListOf<Int>()
        val snapshots = mutableListOf<String>()
        chunks.asFlow().collectStreamBatchedUpdates(
            mergeBatch = { batch ->
                batchSizes += batch.size
                applied += batch
                snapshots += applied.joinToString("") { (it as StreamChunk.TextDelta).text }
            },
            nowMs = { 0L },
        ) {}

        assertEquals(chunks, applied)
        assertEquals(chunks.first().text, snapshots.first())
        assertEquals(chunks.joinToString("") { it.text }, snapshots.last())
        assertEquals(2400, batchSizes.sum())
        assertTrue("every batch must be non-empty: $batchSizes", batchSizes.all { it > 0 })
        assertTrue("expected frame batching, got ${batchSizes.size} calls", batchSizes.size <= 4)
        assertTrue("bounded snapshot count, got ${snapshots.size}", snapshots.size <= 4)
    }

    @Test
    fun `batched provider error applies pending chunks publishes tail and preserves exception`() = runBlocking {
        val failure = IOException("disconnected")
        val applied = mutableListOf<String>()
        val published = mutableListOf<String>()
        val caught = runCatching {
            flow {
                emit(StreamChunk.TextDelta("t", "a"))
                emit(StreamChunk.TextDelta("t", "b"))
                throw failure
            }.collectStreamBatchedUpdates(
                mergeBatch = { batch ->
                    batch.forEach { applied += (it as StreamChunk.TextDelta).text }
                },
                nowMs = { 0L },
            ) {
                published += applied.joinToString("")
            }
        }.exceptionOrNull()

        assertTrue(caught is IOException)
        assertEquals(failure.message, caught?.message)
        assertTrue(generateSequence(caught) { it.cause }.any { it === failure })
        assertEquals(listOf("a", "b"), applied)
        assertEquals(listOf("a", "ab"), published)
    }

    @Test
    fun `batched quiet connection flushes its pending tail without another event`() = runBlocking {
        val flushed = CompletableDeferred<Unit>()
        val applied = mutableListOf<String>()
        withTimeout(3_000) {
            flow {
                emit(StreamChunk.TextDelta("t", "a"))
                emit(StreamChunk.TextDelta("t", "b"))
                flushed.await()
            }.collectStreamBatchedUpdates(
                mergeBatch = { batch ->
                    batch.forEach { applied += (it as StreamChunk.TextDelta).text }
                },
            ) {
                if (applied.size == 2) flushed.complete(Unit)
            }
        }
        assertTrue(flushed.isCompleted)
        assertEquals(listOf("a", "b"), applied)
    }

    @Test
    fun `batched stop retains chunks received before cancellation`() = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val applied = mutableListOf<StreamChunk>()
        var closed = false
        val job = launch {
            flow {
                try {
                    emit(StreamChunk.TextDelta("t", "a"))
                    emit(StreamChunk.TextDelta("t", "b"))
                    sent.complete(Unit)
                    awaitCancellation()
                } finally {
                    closed = true
                }
            }.collectStreamBatchedUpdates(
                mergeBatch = { batch -> applied += batch },
                nowMs = { 0L },
            ) {}
        }
        withTimeout(3_000) { sent.await() }
        job.cancelAndJoin()
        assertTrue(closed)
        assertEquals(
            listOf("a", "b"),
            applied.filterIsInstance<StreamChunk.TextDelta>().map { it.text },
        )
    }

    @Test
    fun `batched stream drops pending chunks when the attempt epoch resets`() = runBlocking {
        val epoch = AtomicLong(0L)
        val applied = mutableListOf<String>()
        val published = mutableListOf<String>()
        flow {
            emit(StreamChunk.TextDelta("t", "a"))
            emit(StreamChunk.TextDelta("t", "stale"))
            epoch.incrementAndGet()
            emit(StreamChunk.TextDelta("t", "b"))
        }.collectStreamBatchedUpdates(
            mergeBatch = { batch ->
                batch.forEach { applied += (it as StreamChunk.TextDelta).text }
            },
            nowMs = { 0L },
            epoch = { epoch.get() },
        ) {
            published += applied.joinToString("")
        }

        assertEquals(listOf("a", "b"), applied)
        assertEquals("ab", published.last())
    }
}
