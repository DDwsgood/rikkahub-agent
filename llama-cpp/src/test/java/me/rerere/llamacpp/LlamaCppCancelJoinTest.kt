package me.rerere.llamacpp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LlamaCppCancelJoinTest {

    @Test
    fun `zero native handles are rejected and context failure frees the model`() = runBlocking {
        val freed = AtomicBoolean(false)
        val zeroModel = object : LlamaCppNative by NoopNative() {
            override fun loadModel(path: String): Long = 0L
            override fun freeModel(handle: Long) { freed.set(true) }
        }
        val error1 = runCatching {
            LlamaCppRuntime(zeroModel).load("/tmp/x.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue(error1 is IllegalStateException)

        val zeroCtx = object : LlamaCppNative by NoopNative() {
            override fun modelInfo(handle: Long): String = """
                {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
                 "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":4096,
                 "sliding_window":0,"weights_bytes":2600000000}
            """.trimIndent()
            override fun createContext(
                modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
                cacheTypeK: String, cacheTypeV: String, nThreads: Int,
            ): Long = 0L
            override fun freeModel(handle: Long) { freed.set(true) }
        }
        val error2 = runCatching {
            LlamaCppRuntime(zeroCtx).load("/tmp/x.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue(error2 is IllegalStateException)
        assertTrue("model handle must be freed when context creation returns 0", freed.get())
    }

    @Test
    fun `cancelling a stream waits for the native worker before runtime mutex is released`() = runBlocking {
        val generateStarted = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val native = object : LlamaCppNative by NoopNative() {
            override fun loadModel(path: String): Long = 1L
            override fun modelInfo(handle: Long): String = """
                {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
                 "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":4096,
                 "sliding_window":0,"weights_bytes":2600000000}
            """.trimIndent()
            override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
            override fun generate(
                ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
                maxTokens: Int, onPiece: (String) -> Boolean,
            ) {
                generateStarted.countDown()
                while (!cancelled.get()) Thread.sleep(5)
            }
            override fun cancelGeneration(handle: Long) { cancelled.set(true) }
            override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
                """{"role":"assistant","content":"","reasoning_content":"","tool_calls":[]}"""
        }
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val job = launch(Dispatchers.IO) {
            LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 16),
            ).toList()
        }
        assertTrue(generateStarted.await(5, TimeUnit.SECONDS))
        withTimeout(5_000) {
            job.cancelAndJoin()
        }
        // The worker joined before the streaming flow completed, so the runtime mutex is free again.
        assertEquals("{}", runtime.applyTemplate("{}"))
        runtime.unload()
    }

    @Test
    fun `native generation failure closes the stream with the error and keeps the runtime reusable`() = runBlocking {
        val failFirst = AtomicBoolean(true)
        val native = object : LlamaCppNative by NoopNative() {
            override fun modelInfo(handle: Long): String = """
                {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
                 "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":4096,
                 "sliding_window":0,"weights_bytes":2600000000}
            """.trimIndent()
            override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
            override fun generate(
                ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
                maxTokens: Int, onPiece: (String) -> Boolean,
            ) {
                if (failFirst.getAndSet(false)) {
                    throw IllegalStateException("native decode exploded")
                }
                onPiece("ok")
            }
            override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
                """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
        }
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val error = runCatching {
            LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 16),
            ).toList()
        }.exceptionOrNull()
        assertTrue("expected native failure to propagate, got $error", error is IllegalStateException)
        assertEquals("failed generation must release runtime mutex", "{}", runtime.applyTemplate("{}"))

        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi again")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 16),
        ).toList()
        val text = chunks.filterIsInstance<me.rerere.ai.ui.StreamChunk.TextDelta>().joinToString("") { it.text }
        assertTrue("next generation must succeed after a failed one, got '$text'", text.contains("ok"))
        runtime.unload()
    }
}
