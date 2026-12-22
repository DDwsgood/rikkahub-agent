package me.rerere.locallm.litert

import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.MessageCallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression tests for the LiteRT engine/conversation replacement transaction (review C A9):
 * a failed Conversation rebuild must keep the old Conversation alive and retryable, a failed
 * cold model switch must keep the previously loaded model warm, and a failed initial load
 * must leave the runtime cleanly unloaded with partial native handles closed.
 */
class LiteRtRuntimeReloadTest {

    private class FakeLiteRtSdk : LiteRtNativeSdk {
        val createdEngines = mutableListOf<FakeEngine>()
        val events = mutableListOf<String>()
        val failInitializePaths = mutableSetOf<String>()
        val failConversationCreatePaths = mutableSetOf<String>()
        var failNextConversationCreates = 0
        var speculativeSupport = false
        @Volatile var initializeEntered: CountDownLatch? = null
        @Volatile var initializeRelease: CountDownLatch? = null

        override fun supportsSpeculativeDecoding(modelPath: String): Boolean = speculativeSupport

        override fun createEngine(config: EngineConfig): LiteRtEngineHandle {
            events += "createEngine:${config.modelPath}"
            return FakeEngine(config.modelPath, this).also { createdEngines += it }
        }
    }

    private class FakeEngine(
        val modelPath: String,
        private val sdk: FakeLiteRtSdk,
    ) : LiteRtEngineHandle {
        val conversations = mutableListOf<FakeConversation>()
        var initialized = false
        var closed = false
        var closeCount = 0
        var createConversationAttempts = 0

        override fun initialize() {
            sdk.events += "initialize:$modelPath"
            sdk.initializeEntered?.countDown()
            sdk.initializeRelease?.await(5, TimeUnit.SECONDS)
            if (modelPath in sdk.failInitializePaths) {
                throw IllegalStateException("initialize failed for $modelPath")
            }
            initialized = true
        }

        override fun createConversation(config: ConversationConfig): LiteRtConversationHandle {
            createConversationAttempts += 1
            sdk.events += "createConversation:$modelPath#attempt$createConversationAttempts"
            if (modelPath in sdk.failConversationCreatePaths) {
                throw IllegalStateException("createConversation failed for $modelPath")
            }
            if (sdk.failNextConversationCreates > 0) {
                sdk.failNextConversationCreates -= 1
                throw IllegalStateException("injected createConversation failure for $modelPath")
            }
            return FakeConversation(modelPath, conversations.size, sdk).also { conversations += it }
        }

        override fun close() {
            closeCount += 1
            closed = true
            sdk.events += "closeEngine:$modelPath"
        }
    }

    private class FakeConversation(
        val modelPath: String,
        val index: Int,
        private val sdk: FakeLiteRtSdk,
    ) : LiteRtConversationHandle {
        var closed = false
        var closeCount = 0
        var cancelCalls = 0
        var sentCount = 0

        override fun sendMessageAsync(
            contents: Contents,
            callback: MessageCallback,
            extra: Map<String, Any>,
        ) {
            sentCount += 1
            sdk.events += "send:$modelPath#$index"
            callback.onDone()
        }

        override fun cancelProcess() {
            cancelCalls += 1
        }

        override fun close() {
            closed = true
            closeCount += 1
            sdk.events += "closeConversation:$modelPath#$index"
        }
    }

    private fun tempModel(bytes: Int = 64): File =
        Files.createTempFile("litert-reload-", ".litertlm").toFile().apply {
            writeBytes(ByteArray(bytes))
        }

    @Test
    fun `conversation rebuild failure keeps old conversation alive and retry succeeds`() = runBlocking {
        val sdk = FakeLiteRtSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        val file = tempModel()
        try {
            runtime.ensureLoaded(
                modelPath = file.path,
                forceCpu = true,
                maxNumTokens = 2048,
                systemInstructionText = "old system",
            )
            val engine = sdk.createdEngines.single()
            val oldConversation = engine.conversations.single()
            assertTrue(engine.initialized)
            assertFalse(oldConversation.closed)

            sdk.failNextConversationCreates = 1
            val error = runCatching {
                runtime.ensureLoaded(
                    modelPath = file.path,
                    forceCpu = true,
                    maxNumTokens = 2048,
                    systemInstructionText = "new system",
                )
            }.exceptionOrNull()

            assertTrue("rebuild failure must propagate, got $error", error is IllegalStateException)
            assertEquals("conversation-only rebuild must not create a new engine", 1, sdk.createdEngines.size)
            assertFalse("engine must stay alive", engine.closed)
            assertFalse("old conversation must stay alive after failed rebuild", oldConversation.closed)
            assertEquals(0, oldConversation.closeCount)
            assertEquals(file.path, runtime.loadedModelPath())

            val outcome = runtime.ensureLoaded(
                modelPath = file.path,
                forceCpu = true,
                maxNumTokens = 2048,
                systemInstructionText = "new system",
            )
            assertEquals("CPU", outcome.accelerator)
            assertEquals("retry must reuse the same engine", 1, sdk.createdEngines.size)
            assertEquals(2, engine.conversations.size)
            assertTrue("old conversation must be closed only after replacement succeeds", oldConversation.closed)
            assertEquals("old conversation must be closed exactly once", 1, oldConversation.closeCount)
            assertFalse("replacement conversation must stay open", engine.conversations[1].closed)
            assertEquals(3, engine.createConversationAttempts)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `stream cold conversation rebuild failure keeps old conversation and retries`() = runBlocking {
        val sdk = FakeLiteRtSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        runtime.setIdleTeardownDelayMs(0)
        val file = tempModel()
        try {
            runtime.ensureLoaded(
                modelPath = file.path,
                forceCpu = true,
                maxNumTokens = 2048,
                systemInstructionText = "system",
            )
            val engine = sdk.createdEngines.single()
            val oldConversation = engine.conversations.single()

            sdk.failNextConversationCreates = 1
            val firstError = runCatching {
                runtime.streamTurns(
                    history = listOf(Turn(ROLE_USER, "hello")),
                    coldBlob = "hello",
                ).toList()
            }.exceptionOrNull()
            assertTrue("rebuild failure must propagate, got $firstError", firstError is IllegalStateException)
            assertFalse("old conversation must not be closed by failed cold rebuild", oldConversation.closed)
            assertEquals(0, oldConversation.closeCount)
            assertEquals("failed rebuild must not send on any conversation", 0, oldConversation.sentCount)

            val events = runtime.streamTurns(
                history = listOf(Turn(ROLE_USER, "hello")),
                coldBlob = "hello",
            ).toList()
            assertTrue(events.isEmpty())
            assertEquals(2, engine.conversations.size)
            assertTrue("old conversation closes only after replacement is ready", oldConversation.closed)
            assertEquals(1, oldConversation.closeCount)
            val replacement = engine.conversations[1]
            assertFalse(replacement.closed)
            assertEquals("retry must send on the new conversation", 1, replacement.sentCount)
            assertEquals(0, oldConversation.sentCount)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `failed cold switch keeps old model warm and closes partial replacement handles`() = runBlocking {
        val sdk = FakeLiteRtSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        val modelA = tempModel()
        val modelB = tempModel()
        val modelC = tempModel()
        try {
            runtime.ensureLoaded(
                modelPath = modelA.path,
                forceCpu = true,
                maxNumTokens = 2048,
            )
            val engineA = sdk.createdEngines.single()
            val conversationA = engineA.conversations.single()

            // Failure during Engine.initialize().
            sdk.failInitializePaths += modelB.path
            val initError = runCatching {
                runtime.ensureLoaded(
                    modelPath = modelB.path,
                    forceCpu = true,
                    maxNumTokens = 2048,
                )
            }.exceptionOrNull()
            assertTrue("cold switch init failure must propagate", initError is RuntimeException)
            assertFalse("old engine must stay alive", engineA.closed)
            assertFalse("old conversation must stay alive", conversationA.closed)
            assertEquals(modelA.path, runtime.loadedModelPath())
            val engineB = sdk.createdEngines[1]
            assertTrue("partially initialized replacement engine must be closed", engineB.closed)
            assertEquals(1, engineB.closeCount)

            // Failure during Conversation creation after Engine.initialize().
            sdk.failConversationCreatePaths += modelC.path
            val conversationError = runCatching {
                runtime.ensureLoaded(
                    modelPath = modelC.path,
                    forceCpu = true,
                    maxNumTokens = 2048,
                )
            }.exceptionOrNull()
            assertTrue("cold switch conversation failure must propagate", conversationError is RuntimeException)
            assertFalse("old engine must survive a later failed switch too", engineA.closed)
            assertFalse("old conversation must survive a later failed switch too", conversationA.closed)
            assertEquals(modelA.path, runtime.loadedModelPath())
            val engineC = sdk.createdEngines[2]
            assertTrue("replacement engine must be closed when conversation creation fails", engineC.closed)
            assertEquals(0, engineC.conversations.size)

            // The old model is still warm: same config must reuse it without a new engine.
            val warm = runtime.ensureLoaded(
                modelPath = modelA.path,
                forceCpu = true,
                maxNumTokens = 2048,
            )
            assertEquals("CPU", warm.accelerator)
            assertEquals(3, sdk.createdEngines.size)
            assertEquals(1, engineA.conversations.size)
            assertFalse(conversationA.closed)
        } finally {
            modelA.delete()
            modelB.delete()
            modelC.delete()
        }
    }

    @Test
    fun `cold switch rejected by memory guard keeps old model without creating replacement`() = runBlocking {
        val sdk = FakeLiteRtSdk()
        var availableMemoryBytes = Long.MAX_VALUE
        val runtime = LiteRtRuntime(sdk) { availableMemoryBytes }
        val modelA = tempModel(64)
        val oversizedB = tempModel(4 * 1024)
        try {
            runtime.ensureLoaded(
                modelPath = modelA.path,
                forceCpu = true,
                maxNumTokens = 2048,
            )
            val engineA = sdk.createdEngines.single()
            val conversationA = engineA.conversations.single()

            availableMemoryBytes = 1000L
            val error = runCatching {
                runtime.ensureLoaded(
                    modelPath = oversizedB.path,
                    forceCpu = true,
                    maxNumTokens = 2048,
                )
            }.exceptionOrNull()
            assertTrue("memory guard rejection must propagate, got $error", error is IllegalStateException)
            assertTrue(error?.message.orEmpty().contains("MB"))
            assertEquals("rejected switch must not create a replacement engine", 1, sdk.createdEngines.size)
            assertFalse(engineA.closed)
            assertFalse(conversationA.closed)
            assertEquals(modelA.path, runtime.loadedModelPath())
        } finally {
            modelA.delete()
            oversizedB.delete()
        }
    }

    @Test
    fun `cancellation during engine initialize closes unclaimed engine without returning a LoadResult`() = runBlocking {
        val sdk = FakeLiteRtSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        val file = tempModel()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        sdk.initializeEntered = entered
        sdk.initializeRelease = release
        try {
            var returned: LiteRtRuntime.LoadOutcome? = null
            val load = async(Dispatchers.Default) {
                returned = runtime.ensureLoaded(
                    modelPath = file.path,
                    forceCpu = true,
                    maxNumTokens = 2048,
                )
            }
            assertTrue("engine initialize must start", entered.await(5, TimeUnit.SECONDS))
            val engine = sdk.createdEngines.single()
            assertFalse("engine is still initializing", engine.closed)

            load.cancel()
            release.countDown()
            withTimeout(5_000L) { load.cancelAndJoin() }

            assertTrue("cancelled load must not complete normally", load.isCancelled)
            assertNull("cancelled load must not return a LoadOutcome", returned)
            assertTrue("unclaimed native engine must be closed", engine.closed)
            assertEquals("engine must be closed exactly once", 1, engine.closeCount)
            assertTrue("no conversation should be created", engine.conversations.isEmpty())
            assertNull("runtime must stay unloaded", runtime.loadedModelPath())
            assertNull(runtime.lastTelemetry)
        } finally {
            release.countDown()
            file.delete()
        }
    }

    @Test
    fun `failed initial load leaves runtime unloaded and closes partial resources`() = runBlocking {
        val sdk = FakeLiteRtSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        val initFailure = tempModel()
        val convFailure = tempModel()
        val good = tempModel()
        try {
            sdk.failInitializePaths += initFailure.path
            val firstError = runCatching {
                runtime.ensureLoaded(
                    modelPath = initFailure.path,
                    forceCpu = true,
                    maxNumTokens = 2048,
                )
            }.exceptionOrNull()
            assertTrue(firstError is RuntimeException)
            val failedInitEngine = sdk.createdEngines.single()
            assertTrue("failed engine must be closed", failedInitEngine.closed)
            assertEquals(1, failedInitEngine.closeCount)
            assertTrue(failedInitEngine.conversations.isEmpty())
            assertNull(runtime.loadedModelPath())
            assertNull(runtime.lastTelemetry)

            sdk.failConversationCreatePaths += convFailure.path
            val secondError = runCatching {
                runtime.ensureLoaded(
                    modelPath = convFailure.path,
                    forceCpu = true,
                    maxNumTokens = 2048,
                )
            }.exceptionOrNull()
            assertTrue(secondError is RuntimeException)
            val failedConvEngine = sdk.createdEngines[1]
            assertTrue("engine must be closed when conversation creation fails", failedConvEngine.closed)
            assertEquals(1, failedConvEngine.closeCount)
            assertTrue(failedConvEngine.conversations.isEmpty())
            assertNull(runtime.loadedModelPath())
            assertNull(runtime.lastTelemetry)

            // A later successful load starts from a clean state.
            val outcome = runtime.ensureLoaded(
                modelPath = good.path,
                forceCpu = true,
                maxNumTokens = 2048,
            )
            assertEquals("CPU", outcome.accelerator)
            assertEquals(good.path, runtime.loadedModelPath())
            val goodEngine = sdk.createdEngines.last()
            assertTrue(goodEngine.initialized)
            assertFalse(goodEngine.closed)
            assertNotNull(goodEngine.conversations.singleOrNull())
            assertFalse(goodEngine.conversations.single().closed)
        } finally {
            initFailure.delete()
            convFailure.delete()
            good.delete()
        }
    }
}
