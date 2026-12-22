package me.rerere.rikkahub.ui.pages.setting.bot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.utils.UiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class BotMessageProcessingPreviewTest {

    @Test
    fun `preview compute runs on the supplied background dispatcher`() = runBlocking {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "template-preview-worker").apply { isDaemon = true }
        }
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            var computeThread = ""
            val state = renderMessageTemplatePreview(
                debounceMs = 0L,
                dispatcher = dispatcher,
            ) {
                computeThread = Thread.currentThread().name
                emptyList()
            }
            assertTrue(state is UiState.Success<*>)
            assertTrue(
                "template compute must run on the background dispatcher, was $computeThread",
                computeThread.contains("template-preview-worker"),
            )
            assertFalse(Thread.currentThread().name.contains("template-preview-worker"))
        } finally {
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `cancellation during debounce prevents compute from starting`() = runBlocking {
        var invoked = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            renderMessageTemplatePreview(
                debounceMs = 10_000L,
                dispatcher = Dispatchers.Default,
            ) {
                invoked = true
                emptyList()
            }
        }
        job.cancelAndJoin()
        assertFalse("debounced-out preview must not invoke template evaluation", invoked)
    }

    @Test
    fun `compute failure is reported as UiState Error`() = runBlocking {
        val failure = IllegalStateException("bad template")
        val state = renderMessageTemplatePreview(
            debounceMs = 0L,
            dispatcher = Dispatchers.Default,
        ) {
            throw failure
        }
        assertTrue(state is UiState.Error)
        val error = (state as UiState.Error).error
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertEquals("bad template", error.message)
    }

    @Test
    fun `compute cancellation is rethrown instead of becoming an error state`() = runBlocking {
        val cancellation = CancellationException("superseded preview")
        var caught: Throwable? = null
        try {
            renderMessageTemplatePreview(
                debounceMs = 0L,
                dispatcher = Dispatchers.Default,
            ) {
                throw cancellation
            }
        } catch (t: Throwable) {
            caught = t
        }
        assertTrue("expected CancellationException, got $caught", caught is CancellationException)
        assertEquals("superseded preview", caught?.message)
    }

    @Test
    fun `preview helper returns computed messages on success`() = runBlocking {
        val messages = listOf(UIMessage.user("hello"))
        val state = renderMessageTemplatePreview(
            debounceMs = 0L,
            dispatcher = Dispatchers.Default,
        ) {
            messages
        }
        assertTrue(state is UiState.Success<*>)
        assertSame(messages, (state as UiState.Success<List<UIMessage>>).data)
    }
}
