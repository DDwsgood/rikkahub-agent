package me.rerere.llamacpp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class LlamaCppRuntimeLoadSwapTest {

    private class TrackingNative : LlamaCppNative {
        private var nextModelHandle = 10L
        private var nextContextHandle = 100L
        private val modelPaths = mutableMapOf<Long, String>()
        private val weightsByPath = mutableMapOf<String, Long>()
        private val loadHandlesByPath = mutableMapOf<String, Long>()
        private val infoFailurePaths = mutableSetOf<String>()
        private val zeroContextPaths = mutableSetOf<String>()

        val loadCalls = mutableListOf<String>()
        val freedModels = mutableListOf<Long>()
        val freedContexts = mutableListOf<Long>()
        val events = mutableListOf<String>()
        var appliedModel: Long? = null
        var generatedContext: Long? = null
        var generatedModel: Long? = null

        fun setWeights(path: String, weightsBytes: Long) {
            weightsByPath[path] = weightsBytes
        }

        fun setLoadHandle(path: String, handle: Long) {
            loadHandlesByPath[path] = handle
        }

        fun failModelInfo(path: String) {
            infoFailurePaths += path
        }

        fun failContextCreation(path: String) {
            zeroContextPaths += path
        }

        override fun loadModel(path: String): Long {
            loadCalls += path
            val handle = loadHandlesByPath[path] ?: nextModelHandle++
            if (handle != 0L) {
                modelPaths[handle] = path
                nextModelHandle = maxOf(nextModelHandle, handle + 1)
            }
            return handle
        }

        override fun freeModel(handle: Long) {
            freedModels += handle
            events += "freeModel:$handle"
        }

        override fun modelInfo(handle: Long): String {
            val path = modelPaths[handle]
            if (path != null && path in infoFailurePaths) {
                throw IllegalStateException("corrupt GGUF metadata for $path")
            }
            val weightsBytes = weightsByPath[path] ?: 2_600_000_000L
            return """
                {"n_layers":26,"n_embd":2048,"n_head_kv":4,"n_embd_head_k":256,
                 "n_embd_head_v":256,"n_vocab":262144,"n_ctx_train":32768,
                 "sliding_window":0,"weights_bytes":$weightsBytes}
            """.trimIndent()
        }

        override fun createContext(
            modelHandle: Long,
            nCtx: Int,
            nBatch: Int,
            nUBatch: Int,
            cacheTypeK: String,
            cacheTypeV: String,
            nThreads: Int,
        ): Long {
            val path = modelPaths[modelHandle]
            if (path != null && path in zeroContextPaths) return 0L
            return nextContextHandle++
        }

        override fun freeContext(handle: Long) {
            freedContexts += handle
            events += "freeContext:$handle"
        }

        override fun cancelGeneration(handle: Long) = Unit

        override fun applyTemplate(modelHandle: Long, requestJson: String): String {
            appliedModel = modelHandle
            return "{}"
        }

        override fun generate(
            ctxHandle: Long,
            modelHandle: Long,
            appliedTemplateJson: String,
            maxTokens: Int,
            onPiece: (String) -> Boolean,
        ) {
            generatedContext = ctxHandle
            generatedModel = modelHandle
            onPiece("ok")
        }

        override fun parseChat(text: String, isPartial: Boolean, appliedTemplateJson: String): String = "{}"
    }

    @Test
    fun `switching models prepares the replacement before freeing the old pair`() = runBlocking {
        val native = TrackingNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)

        runtime.load("/tmp/next.gguf", emptyList(), 0, 12_000_000_000L)

        assertEquals("/tmp/next.gguf", runtime.loadedModelPath())
        assertEquals("{}", runtime.applyTemplate("{}"))
        assertEquals(11L, native.appliedModel)
        runtime.generate("{}", 8) { true }
        assertEquals(101L, native.generatedContext)
        assertEquals(11L, native.generatedModel)
        assertEquals("old context must be freed before old model", listOf("freeContext:100", "freeModel:10"), native.events)
        assertFalse("replacement model must remain allocated", 11L in native.freedModels)
        assertFalse("replacement context must remain allocated", 101L in native.freedContexts)

        runtime.unload()
    }

    @Test
    fun `metadata oversized switch is rejected without unloading the warm model`() = runBlocking {
        val native = TrackingNative()
        native.setWeights("/tmp/big.gguf", 9_000_000_000L)
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)

        val error = runCatching {
            runtime.load("/tmp/big.gguf", emptyList(), 0, availableRamBytes = 2_000_000_000L)
        }.exceptionOrNull()

        assertTrue("expected ModelTooLargeException, got $error", error is ModelTooLargeException)
        assertTrue("previous model must stay loaded", runtime.isLoaded())
        assertEquals("/tmp/small.gguf", runtime.loadedModelPath())
        assertTrue("previous plan must stay intact", runtime.currentPlan() != null)
        assertEquals("{}", runtime.applyTemplate("{}"))
        assertEquals(10L, native.appliedModel)
        assertEquals("only the rejected model handle is freed", listOf(11L), native.freedModels)
        assertTrue("previous context must stay allocated", native.freedContexts.isEmpty())

        runtime.unload()
    }

    @Test
    fun `file oversized switch is rejected before native load or unload`() = runBlocking {
        val native = TrackingNative()
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)
        val oversizedFile = Files.createTempFile("llama-oversized", ".gguf").toFile()
        try {
            oversizedFile.writeBytes(ByteArray(1024))
            val error = runCatching {
                runtime.load(oversizedFile.path, emptyList(), 0, availableRamBytes = 1000L)
            }.exceptionOrNull()

            assertTrue("expected ModelTooLargeException, got $error", error is ModelTooLargeException)
            assertEquals(listOf("/tmp/small.gguf"), native.loadCalls)
            assertTrue(runtime.isLoaded())
            assertEquals("/tmp/small.gguf", runtime.loadedModelPath())
            assertTrue("old handles must not be freed", native.freedModels.isEmpty() && native.freedContexts.isEmpty())
        } finally {
            oversizedFile.delete()
        }
        runtime.unload()
    }

    @Test
    fun `failed load preserves the resident model for every failure stage`() = runBlocking {
        val native = TrackingNative()
        native.setLoadHandle("/tmp/zero.gguf", 0L)
        native.setWeights("/tmp/bad-info.gguf", 2_600_000_000L)
        native.failModelInfo("/tmp/bad-info.gguf")
        native.setWeights("/tmp/bad-ctx.gguf", 2_600_000_000L)
        native.failContextCreation("/tmp/bad-ctx.gguf")
        val runtime = LlamaCppRuntime(native)
        runtime.load("/tmp/small.gguf", emptyList(), 0, 12_000_000_000L)

        val zeroError = runCatching {
            runtime.load("/tmp/zero.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue("null model handle must fail loudly", zeroError is IllegalStateException)
        assertTrue(runtime.isLoaded())
        assertEquals("/tmp/small.gguf", runtime.loadedModelPath())

        val infoError = runCatching {
            runtime.load("/tmp/bad-info.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue("metadata exception must propagate", infoError is IllegalStateException)
        assertTrue("failed metadata load must free only the new model handle", 11L in native.freedModels)
        assertFalse("old model must stay allocated", 10L in native.freedModels)
        assertTrue(runtime.isLoaded())
        assertEquals("/tmp/small.gguf", runtime.loadedModelPath())

        val ctxError = runCatching {
            runtime.load("/tmp/bad-ctx.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()
        assertTrue("zero context handle must fail loudly", ctxError is IllegalStateException)
        assertTrue("failed context creation must free the new model handle", 12L in native.freedModels)
        assertTrue("old context must stay allocated", native.freedContexts.isEmpty())
        assertTrue(runtime.isLoaded())
        assertEquals("/tmp/small.gguf", runtime.loadedModelPath())
        assertEquals("{}", runtime.applyTemplate("{}"))
        assertEquals(10L, native.appliedModel)

        runtime.unload()
    }

    @Test
    fun `failed initial load leaves the runtime explicitly unloaded and frees partial handles`() = runBlocking {
        val native = TrackingNative()
        native.setWeights("/tmp/bad-info.gguf", 2_600_000_000L)
        native.failModelInfo("/tmp/bad-info.gguf")
        val runtime = LlamaCppRuntime(native)

        val error = runCatching {
            runtime.load("/tmp/bad-info.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertFalse(runtime.isLoaded())
        assertEquals(null, runtime.loadedModelPath())
        assertEquals(null, runtime.currentPlan())
        assertTrue("partial model handle must be freed", 10L in native.freedModels)
        val applyError = runCatching { runtime.applyTemplate("{}") }.exceptionOrNull()
        assertTrue("no handles may be published after a failed load", applyError is IllegalStateException)
    }

    @Test
    fun `failed replacement context creation on empty runtime stays empty`() = runBlocking {
        val native = TrackingNative()
        native.setWeights("/tmp/bad-ctx.gguf", 2_600_000_000L)
        native.failContextCreation("/tmp/bad-ctx.gguf")
        val runtime = LlamaCppRuntime(native)

        val error = runCatching {
            runtime.load("/tmp/bad-ctx.gguf", emptyList(), 0, 12_000_000_000L)
        }.exceptionOrNull()

        assertTrue(error is IllegalStateException)
        assertFalse(runtime.isLoaded())
        assertEquals(null, runtime.loadedModelPath())
        assertTrue("model handle must be freed when context creation fails", 10L in native.freedModels)
        assertTrue("no context handle was created", native.freedContexts.isEmpty())
    }
}
