package me.rerere.llamacpp

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class LlamaCppProviderTest {

    /** Streams a fixed reply so the provider's chunking is testable without native code. */
    private class ScriptedNative(private val pieces: List<String>) : LlamaCppNative {
        override fun loadModel(path: String) = 1L
        override fun freeModel(handle: Long) {}
        override fun modelInfo(handle: Long): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int,
        ) = 2L
        override fun freeContext(handle: Long) {}
        override fun cancelGeneration(handle: Long) {}
        override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
            maxTokens: Int, onPiece: (String) -> Boolean,
        ) {
            for (piece in pieces) {
                if (!onPiece(piece)) return
            }
        }
        // Mirrors llama.cpp: each parse restates the whole message so far.
        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    /** Like [ScriptedNative], but counts [loadModel] calls so a test can prove a repeat
     *  [LlamaCppProvider.ensureLoaded] for the same path does not touch native code again. */
    private class CountingNative : LlamaCppNative {
        var loadModelCallCount = 0
            private set

        override fun loadModel(path: String): Long {
            loadModelCallCount++
            return 1L
        }
        override fun freeModel(handle: Long) {}
        override fun modelInfo(handle: Long): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int,
        ) = 2L
        override fun freeContext(handle: Long) {}
        override fun cancelGeneration(handle: Long) {}
        override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
            maxTokens: Int, onPiece: (String) -> Boolean,
        ) {
            onPiece("ok")
        }
        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    @Test
    fun `streams incremental chunks for a plain reply`() = runBlocking {
        val runtime = LlamaCppRuntime(ScriptedNative(listOf("Hel", "lo", " world")))
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()

        val combined = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertTrue("expected the full reply, got '$combined'", combined.contains("Hello world"))

        runtime.unload()
    }

    @Test
    fun `generateText returns the full reply, not just the last streamed chunk`() = runBlocking {
        val runtime = LlamaCppRuntime(ScriptedNative(listOf("Hel", "lo", " world")))
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val result = LlamaCppProvider.generateFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        )

        val text = result.message.toText()
        assertTrue("expected the full reply, got '$text'", text.contains("Hello world"))

        runtime.unload()
    }

    @Test
    fun `streaming without a loaded model fails loudly`() = runBlocking {
        val runtime = LlamaCppRuntime(ScriptedNative(emptyList()))

        val error = runCatching {
            LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf")),
            ).toList()
        }.exceptionOrNull()

        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
    }

    /** Like [ScriptedNative], but records the request JSON handed to [applyTemplate], and
     *  how many times [loadModel] actually ran, so a test can check what the provider sent
     *  and whether it reloaded, without depending on native code. */
    private class CapturingNative(private val nCtxTrain: Int) : LlamaCppNative {
        var capturedRequestJson: String? = null
            private set
        var loadModelCallCount = 0
            private set

        override fun loadModel(path: String): Long {
            loadModelCallCount++
            return 1L
        }
        override fun freeModel(handle: Long) {}
        override fun modelInfo(handle: Long): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":$nCtxTrain,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int,
        ) = 2L
        override fun freeContext(handle: Long) {}
        override fun cancelGeneration(handle: Long) {}
        override fun applyTemplate(modelHandle: Long, requestJson: String): String {
            capturedRequestJson = requestJson
            return "{}"
        }
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
            maxTokens: Int, onPiece: (String) -> Boolean,
        ) {
            onPiece("ok")
        }
        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    @Test
    fun `streamText trims history to the runtime's input budget before templating`() = runBlocking {
        // n_ctx_train pins the plan to the smallest ladder rung (4096), which caps
        // inputBudgetBytes() at (4096 / 2) * 4 = 8192 bytes - too small for the 200-turn
        // history below, so trimming must actually happen for the request to fit.
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val longHistory = (1..200).map {
            UIMessage.user("turn number $it padded with extra text so each message has real weight")
        }
        val untrimmedBytes = ChatRequestMapper.toRequestJson(longHistory, emptyList()).toByteArray().size

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = longHistory,
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()

        val sentJson = native.capturedRequestJson
        assertTrue("applyTemplate must have been called", sentJson != null)
        val sentMessages = JSONObject(sentJson!!).getJSONArray("messages")

        assertTrue(
            "expected the request actually sent (${sentJson.length} bytes) to be smaller " +
                "than the untrimmed request ($untrimmedBytes bytes)",
            sentJson.length < untrimmedBytes,
        )
        assertTrue(
            "expected fewer messages to reach applyTemplate than were passed in",
            sentMessages.length() < longHistory.size,
        )
        assertEquals(
            "the newest turn must survive trimming",
            "turn number 200 padded with extra text so each message has real weight",
            sentMessages.getJSONObject(sentMessages.length() - 1).getString("content"),
        )

        runtime.unload()
    }

    // resolveModelPath -----------------------------------------------------------------

    @Test
    fun `resolveModelPath throws a named error when the model is not installed`() {
        val error = runCatching {
            LlamaCppProvider.resolveModelPath(emptyMap(), "missing.gguf")
        }.exceptionOrNull()

        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(
            "expected the error to name the model, got '${error?.message}'",
            error?.message?.contains("missing.gguf") == true,
        )
        assertFalse(
            "must not be the generic runtime error a raw applyTemplate call would throw",
            error?.message?.contains("no model is loaded") == true,
        )
    }

    @Test
    fun `resolveModelPath throws when the registered file no longer exists on disk`() {
        val goneePath = "/tmp/definitely-not-here-${System.nanoTime()}.gguf"

        val error = runCatching {
            LlamaCppProvider.resolveModelPath(mapOf("gone.gguf" to goneePath), "gone.gguf")
        }.exceptionOrNull()

        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(error?.message?.contains("gone.gguf") == true)
    }

    @Test
    fun `resolveModelPath returns the installed path when the file exists`() {
        val tmp = File.createTempFile("model", ".gguf")
        tmp.deleteOnExit()

        val resolved = LlamaCppProvider.resolveModelPath(mapOf("model.gguf" to tmp.absolutePath), "model.gguf")

        assertEquals(tmp.absolutePath, resolved)
    }

    // ensureLoaded -----------------------------------------------------------------------

    @Test
    fun `ensureLoaded does not reload the same path twice`() = runBlocking {
        val native = CountingNative()
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        assertEquals(
            "reloading the already-loaded path must not touch native code again",
            1,
            native.loadModelCallCount,
        )

        runtime.unload()
    }

    @Test
    fun `ensureLoaded reloads when the resolved path changes`() = runBlocking {
        val native = CountingNative()
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/a.gguf", emptyList(), 0, 12_000_000_000L)
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/b.gguf", emptyList(), 0, 12_000_000_000L)

        assertEquals(2, native.loadModelCallCount)

        runtime.unload()
    }

    @Test
    fun `ensureLoaded reloads same path after an external unload instead of calling replan on an empty runtime`() = runBlocking {
        val native = CountingNative()
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals(1, native.loadModelCallCount)
        assertEquals("/tmp/m.gguf", loadedPath.get())

        // Simulates deleteModel/Settings calling runtime.unload() directly while the
        // provider still remembers loadedPath == path. The next request must detect that
        // the runtime is empty and reload, not throw "no model is loaded" from replan().
        runtime.unload()
        assertTrue(runtime.currentPlan() == null)
        assertEquals("/tmp/m.gguf", loadedPath.get())

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals("stale loadedPath must not suppress the reload", 2, native.loadModelCallCount)
        assertEquals("{}", runtime.applyTemplate("{}"))
        assertEquals("/tmp/m.gguf", loadedPath.get())

        runtime.unload()
    }

    @Test
    fun `delete and reinstall same file path reloads cleanly through unloadIfLoaded`() = runBlocking {
        val native = CountingNative()
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)
        val path = "/tmp/same.gguf"

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, path, emptyList(), 0, 12_000_000_000L)
        assertEquals(1, native.loadModelCallCount)

        // Selecting delete for the currently loaded model unloads only that model.
        assertTrue(runtime.unloadIfLoaded(path))
        assertTrue(runtime.loadedModelPath() == null)
        assertEquals(1, native.loadModelCallCount)

        // Reinstall at the exact same path; provider's cached loadedPath is still `path`.
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, path, emptyList(), 0, 12_000_000_000L)
        assertEquals(2, native.loadModelCallCount)
        assertEquals(path, runtime.loadedModelPath())
        assertEquals("{}", runtime.applyTemplate("{}"))

        runtime.unload()
    }

    /** Like [CountingNative], but reports an oversized weights_bytes for one specific path
     *  so switching to it makes [LlamaCppRuntime.load] throw a real [ModelTooLargeException]
     *  while keeping the previously loaded model warm. */
    private class OneModelTooLargeNative(private val tooLargePath: String) : LlamaCppNative {
        var loadModelCallCount = 0
            private set
        private var lastLoadedPath: String? = null

        override fun loadModel(path: String): Long {
            loadModelCallCount++
            lastLoadedPath = path
            return 1L
        }
        override fun freeModel(handle: Long) {}
        override fun modelInfo(handle: Long): String {
            val weightsBytes = if (lastLoadedPath == tooLargePath) 999_000_000_000L else 2_600_000_000L
            return """
                {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
                 "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
                 "sliding_window":0,"weights_bytes":$weightsBytes}
            """.trimIndent()
        }
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int,
        ) = 2L
        override fun freeContext(handle: Long) {}
        override fun cancelGeneration(handle: Long) {}
        override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
            maxTokens: Int, onPiece: (String) -> Boolean,
        ) {
            onPiece("ok")
        }
        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String =
            """{"role":"assistant","content":"$text","reasoning_content":"","tool_calls":[]}"""
    }

    @Test
    fun `failed oversized switch keeps the previously loaded model warm and resyncs the provider path`() = runBlocking {
        val native = OneModelTooLargeNative(tooLargePath = "/tmp/big.gguf")
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals(1, native.loadModelCallCount)

        // load() prepares the replacement before releasing the resident model, so rejecting
        // the oversized switch leaves the small model loaded and usable.
        val error = runCatching {
            LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/big.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue("expected ModelTooLargeException, got $error", error is ModelTooLargeException)
        assertTrue("previous model must stay loaded", runtime.isLoaded())
        assertEquals("/tmp/small.gguf", runtime.loadedModelPath())
        assertEquals(
            "provider cached path must be resynced to the surviving model",
            "/tmp/small.gguf",
            loadedPath.get(),
        )
        assertEquals("{}", runtime.applyTemplate("{}"))

        // Switching back to the still-warm model must reuse it without another native load.
        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals(
            "the surviving warm model must not be reloaded after a failed switch",
            2,
            native.loadModelCallCount,
        )

        runtime.unload()
    }

    @Test
    fun `failed native model load preserves the warm model and provider path`() = runBlocking {
        var loaded = 0
        val native = object : LlamaCppNative by NoopNative() {
            override fun loadModel(path: String): Long {
                loaded++
                return if (path == "/tmp/broken.gguf") 0L else 1L
            }
            override fun modelInfo(handle: Long): String = """
                {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
                 "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
                 "sliding_window":0,"weights_bytes":2600000000}
            """.trimIndent()
        }
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals(1, loaded)

        val error = runCatching {
            LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/broken.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(runtime.isLoaded())
        assertEquals("/tmp/small.gguf", runtime.loadedModelPath())
        assertEquals("/tmp/small.gguf", loadedPath.get())

        LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals("warm model reuse must not call native load again", 2, loaded)
        runtime.unload()
    }

    @Test
    fun `failed initial load leaves runtime and provider cache consistently unloaded`() = runBlocking {
        val native = object : LlamaCppNative by NoopNative() {
            override fun loadModel(path: String): Long = 0L
        }
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)

        val error = runCatching {
            LlamaCppProvider.ensureLoaded(runtime, loadedPath, "/tmp/broken.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $error", error is IllegalStateException)
        assertEquals(null, loadedPath.get())
        assertEquals(null, runtime.loadedModelPath())
        assertTrue(!runtime.isLoaded())
    }

    // inputBudgetBytes / replan ----------------------------------------------------------

    @Test
    fun `inputBudgetBytes reserves bytes for the system prompt and the tools that survived`() = runBlocking {
        // n_ctx_train pins the plan to nCtx 4096, so ContextPlanner.inputByteBudget(4096) is
        // a fixed, known figure to check the reservation against.
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        val tools = listOf(ToolDeclaration("get_weather", jsonBytes = 300))

        runtime.load("/tmp/m.gguf", tools, systemPromptBytes = 500, availableRamBytes = 12_000_000_000L)

        val expected = ContextPlanner.inputByteBudget(4096) - 500 - 300
        assertEquals(expected, runtime.inputBudgetBytes())
        assertTrue(
            "the old (nCtx / 2) * BYTES_PER_TOKEN formula ignored system+tool bytes and " +
                "must no longer be what this returns",
            runtime.inputBudgetBytes() < (4096 / 2) * ContextPlanner.BYTES_PER_TOKEN,
        )

        runtime.unload()
    }

    @Test
    fun `ensureLoaded re-evaluates the per-request plan on a path match instead of returning early`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        val loadedPath = AtomicReference<String?>(null)
        val manyTools = (1..40).map { ToolDeclaration("tool_$it", jsonBytes = 700) }

        LlamaCppProvider.ensureLoaded(
            runtime, loadedPath, "/tmp/m.gguf", manyTools, systemPromptBytes = 500, availableRamBytes = 12_000_000_000L,
        )
        val budgetWithManyTools = runtime.inputBudgetBytes()

        // Same path - no reload - but a much smaller tool set for this request. Returning
        // early on the path match would leave the first call's dropped-tools/reserved-bytes
        // plan in effect here too.
        LlamaCppProvider.ensureLoaded(
            runtime, loadedPath, "/tmp/m.gguf", emptyList(), systemPromptBytes = 500, availableRamBytes = 12_000_000_000L,
        )
        val budgetWithNoTools = runtime.inputBudgetBytes()

        assertEquals("a path match must not reload the model", 1, native.loadModelCallCount)
        assertTrue(
            "the input budget must grow once the tool set shrinks, proving the per-request " +
                "plan was re-evaluated rather than reused from the first call",
            budgetWithNoTools > budgetWithManyTools,
        )

        runtime.unload()
    }

    @Test
    fun `message budget includes the system prompt once and subtracts only kept tools`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        val tools = listOf(ToolDeclaration("get_weather", jsonBytes = 300))
        runtime.load("/tmp/m.gguf", tools, systemPromptBytes = 500, availableRamBytes = 12_000_000_000L)

        val total = ContextPlanner.inputByteBudget(4096)
        assertEquals("history-only budget still reserves system + tools", total - 500 - 300, runtime.inputBudgetBytes())
        assertEquals("message budget must not double-subtract the system prompt", total - 300, runtime.messageBudgetBytes())

        assertTrue(runtime.replanIfLoaded("/tmp/m.gguf", emptyList(), systemPromptBytes = 500))
        assertEquals("dropping tools frees their reservation", total, runtime.messageBudgetBytes())
        assertEquals("history-only budget still accounts for system", total - 500, runtime.inputBudgetBytes())

        runtime.unload()
    }

    @Test
    fun `large system prompt is not double-subtracted when trimming multi-turn history`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        val systemText = "s".repeat(1500)
        runtime.load("/tmp/m.gguf", emptyList(), systemPromptBytes = systemText.toByteArray().size, availableRamBytes = 12_000_000_000L)

        val system = UIMessage.system(systemText)
        val history = (1..16).map { index ->
            UIMessage.user("turn-$index-" + "x".repeat(250))
        }
        val messages = listOf(system) + history

        fun wireMessagesBytes(list: List<UIMessage>): Int =
            JSONObject(ChatRequestMapper.toRequestJson(list, emptyList()))
                .getJSONArray("messages").toString().toByteArray(Charsets.UTF_8).size

        val oldBudget = runtime.inputBudgetBytes()
        val newBudget = runtime.messageBudgetBytes()
        assertTrue("new message budget must recover the system prompt bytes", newBudget > oldBudget + 1000)
        val oldKept = (history.size downTo 0).first { count ->
            wireMessagesBytes(listOf(system) + history.takeLast(count)) <= oldBudget
        }
        val newKept = (history.size downTo 0).first { count ->
            wireMessagesBytes(listOf(system) + history.takeLast(count)) <= newBudget
        }
        assertTrue("test payload must actually exercise trimming", newKept < history.size)
        assertTrue("new budget must keep strictly more history than double-subtracting did", newKept > oldKept)

        LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = messages,
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 32),
        ).toList()

        val sent = JSONObject(native.capturedRequestJson!!).getJSONArray("messages")
        assertEquals("expected $newKept non-system messages plus one system message", newKept + 1, sent.length())
        val serializedSystemCount = (0 until sent.length()).count { sent.getJSONObject(it).getString("role") == "system" }
        assertEquals("system prompt must be sent exactly once", 1, serializedSystemCount)
        assertTrue(
            "serialized prompt (${sent.toString().toByteArray(Charsets.UTF_8).size}) must fit message budget $newBudget",
            sent.toString().toByteArray(Charsets.UTF_8).size <= newBudget,
        )
        assertEquals(
            "newest turn must survive",
            "turn-16-" + "x".repeat(250),
            sent.getJSONObject(sent.length() - 1).getString("content"),
        )
        runtime.unload()
    }

    @Test
    fun `oversized system prompt plus newest turn fails explicitly before templating`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 4096)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), systemPromptBytes = 100, availableRamBytes = 12_000_000_000L)

        val messages = listOf(
            UIMessage.system("s".repeat(6000)),
            UIMessage.user("hi"),
        )
        val error = runCatching {
            LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = messages,
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 32),
            ).toList()
        }.exceptionOrNull()

        assertTrue("expected PromptBudgetExceededException, got $error", error is PromptBudgetExceededException)
        assertTrue(error?.message.orEmpty().contains("budget"))
        assertNull("template must not be applied to an oversized prompt", native.capturedRequestJson)
        runtime.unload()
    }

    @Test
    fun `zero input budget rejects a non-empty prompt explicitly`() = runBlocking {
        val native = CapturingNative(nCtxTrain = 1280)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)
        assertEquals(0, runtime.messageBudgetBytes())

        val error = runCatching {
            LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 32),
            ).toList()
        }.exceptionOrNull()
        assertTrue("expected PromptBudgetExceededException, got $error", error is PromptBudgetExceededException)
        assertNull(native.capturedRequestJson)
        runtime.unload()
    }

    // sendDelta / textReset / reasoningReset ----------------------------------------------

    /** Reports a fixed sequence of whole-message parses regardless of what [generate] fed
     *  it, so a test can engineer a specific reset scenario deterministically. [generate]
     *  delivers one "piece" per parse before the last - the last is delivered by the
     *  provider's own final (isPartial = false) parse. */
    private class ScriptedParseNative(private val parses: List<Pair<String, String>>) : LlamaCppNative {
        private var call = 0
        override fun loadModel(path: String) = 1L
        override fun freeModel(handle: Long) {}
        override fun modelInfo(handle: Long): String = """
            {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
             "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
             "sliding_window":0,"weights_bytes":2600000000}
        """.trimIndent()
        override fun createContext(
            modelHandle: Long, nCtx: Int, nBatch: Int, nUBatch: Int,
            cacheTypeK: String, cacheTypeV: String, nThreads: Int,
        ) = 2L
        override fun freeContext(handle: Long) {}
        override fun cancelGeneration(handle: Long) {}
        override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
        override fun generate(
            ctxHandle: Long, modelHandle: Long, appliedTemplateJson: String,
            maxTokens: Int, onPiece: (String) -> Boolean,
        ) {
            for (i in 0 until parses.size - 1) if (!onPiece("piece")) return
        }
        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String {
            val (content, reasoning) = parses[call.coerceAtMost(parses.size - 1)]
            call++
            return """{"role":"assistant","content":"$content","reasoning_content":"$reasoning","tool_calls":[]}"""
        }
    }

    @Test
    fun `a mid-stream reset replaces the streamed prefix with the corrected text`() =
        runBlocking {
            // The second (still-partial) parse reformats what was already sent ("Hello") with a
            // leading space, flagged as textReset. The reset-marked TextStart clears the part
            // before the corrected value streams in.
            val native = ScriptedParseNative(
                listOf(
                    "Hello" to "",
                    " Hello!" to "",
                    " Hello! Nice to meet you" to "",
                )
            )
            val runtime = LlamaCppRuntime(native)
            runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

            val chunks = LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            ).toList()

            val message = foldChunks(chunks)
            val combined = message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
                .joinToString("") { it.text }

            // Reset-marked TextStart cleared the stale "Hello" prefix before the corrected
            // text was appended, so the final message has no stale/duplicate text.
            assertEquals(" Hello! Nice to meet you", combined)
            assertTrue(chunks.any { it is StreamChunk.TextStart && it.metadata != null })

            runtime.unload()
        }

    @Test
    fun `a reset on the terminal parse replaces the stale text without duplication`() = runBlocking {
        // The final parse reformats what was already sent ("Hello world") with a leading
        // space. A reset-marked TextStart clears the old part before the corrected value is
        // appended, so the final message is exactly the corrected text.
        val native = ScriptedParseNative(
            listOf(
                "Hello" to "",
                "Hello world" to "",
                " Hello world!" to "",
            )
        )
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

        val chunks = LlamaCppProvider.streamFromLoadedModel(
            runtime = runtime,
            messages = listOf(UIMessage.user("hi")),
            params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
        ).toList()

        val message = foldChunks(chunks)
        val combined = message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>()
            .joinToString("") { it.text }

        assertEquals(" Hello world!", combined)

        runtime.unload()
    }

    @Test
    fun `a mid-stream reasoning reset replaces the streamed reasoning with the corrected text`() =
        runBlocking {
            // The reasoning channel uses the same reset-marked start event as the text channel.
            val native = ScriptedParseNative(
                listOf(
                    "" to "Thinking",
                    "" to " Thinking!",
                    "answer" to " Thinking! Almost there",
                )
            )
            val runtime = LlamaCppRuntime(native)
            runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

            val chunks = LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            ).toList()

            val message = foldChunks(chunks)
            val combinedReasoning = message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Reasoning>()
                .joinToString("") { it.reasoning }

            assertEquals(" Thinking! Almost there", combinedReasoning)

            runtime.unload()
        }

    @Test
    fun `a reasoning reset on the terminal parse forwards the corrected reasoning instead of losing it`() =
        runBlocking {
            // The reasoning channel's terminal reset must not be silently dropped either -
            // reasoning is user-visible content just like the text channel.
            val native = ScriptedParseNative(
                listOf(
                    "" to "Thinking",
                    "" to "Thinking about it",
                    "answer" to " Thinking about it!",
                )
            )
            val runtime = LlamaCppRuntime(native)
            runtime.load("/tmp/m.gguf", emptyList(), 0, 12_000_000_000L)

            val chunks = LlamaCppProvider.streamFromLoadedModel(
                runtime = runtime,
                messages = listOf(UIMessage.user("hi")),
                params = TextGenerationParams(model = Model(modelId = "test.gguf"), maxTokens = 64),
            ).toList()

            val message = foldChunks(chunks)
            val combinedReasoning = message.parts.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Reasoning>()
                .joinToString("") { it.reasoning }

            assertEquals(" Thinking about it!", combinedReasoning)

            runtime.unload()
        }

    private fun foldChunks(chunks: List<StreamChunk>): UIMessage {
        val handler = StreamChunkHandler(Model(modelId = "test.gguf"))
        var messages = listOf(UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT, parts = emptyList()))
        chunks.forEach { chunk -> messages = handler.handle(messages, chunk) }
        return messages.last()
    }
}
