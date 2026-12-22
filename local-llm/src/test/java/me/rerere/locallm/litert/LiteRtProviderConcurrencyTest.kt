package me.rerere.locallm.litert

import android.content.ContextWrapper
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.MessageCallback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.locallm.LocalRuntimePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression tests for LiteRtProvider request serialization (review R1):
 * [LiteRtRuntime.ensureLoaded] and [LiteRtRuntime.streamTurns] are each individually locked,
 * but without an outer provider-level mutex another request can swap the model/config in the
 * gap between those two calls. These tests exercise the real provider + runtime state machine
 * with a fake native SDK.
 */
class LiteRtProviderConcurrencyTest {

    private class FakePrefs(
        val installed: MutableMap<String, String>,
        initialAccel: String? = "GPU",
    ) : LiteRtProviderPreferences {
        @Volatile var cachedAccel: String? = initialAccel
        @Volatile var pauseFirstSetAccelerator: CompletableDeferred<Unit>? = null
        val releaseFirstSetAccelerator = CompletableDeferred<Unit>()
        @Volatile var setAcceleratorCalls = 0
        private val acceleratorReads = AtomicInteger(0)
        val secondAcceleratorRead = CompletableDeferred<Unit>()

        override suspend fun installedModels(): Map<String, String> = installed.toMap()
        override suspend fun hiddenModels(): Set<String> = emptySet()
        override suspend fun accelerator(): String? {
            if (acceleratorReads.incrementAndGet() == 2) {
                secondAcceleratorRead.complete(Unit)
            }
            return cachedAccel
        }
        override suspend fun forceCpu(): Boolean = true
        override suspend fun maxNumTokensOverride(): Int? = null
        override suspend fun isVisionUnavailable(fileName: String): Boolean = false
        override suspend fun setAccelerator(accel: String) {
            cachedAccel = accel
            val call = synchronized(this) { ++setAcceleratorCalls }
            if (call == 1) {
                pauseFirstSetAccelerator?.complete(Unit)
                releaseFirstSetAccelerator.await()
            }
        }
        override suspend fun setVisionUnavailable(fileName: String) = Unit
        override suspend fun setPerfTelemetry(sample: LocalRuntimePreferences.PerfSample) = Unit
    }

    private class FakeSdk : LiteRtNativeSdk {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())
        val failInitializePaths = mutableSetOf<String>()
        @Volatile var holdModelName: String? = null
        val heldSendStarted = CompletableDeferred<Unit>()

        fun snapshotEvents(): List<String> = synchronized(events) { events.toList() }

        override fun supportsSpeculativeDecoding(modelPath: String): Boolean = false

        override fun createEngine(config: EngineConfig): LiteRtEngineHandle {
            val name = File(config.modelPath).name
            events += "createEngine:$name"
            return FakeEngine(name, config.modelPath, this)
        }
    }

    private class FakeEngine(
        val name: String,
        private val modelPath: String,
        private val sdk: FakeSdk,
    ) : LiteRtEngineHandle {
        val conversations = mutableListOf<FakeConversation>()

        override fun initialize() {
            sdk.events += "initialize:$name"
            if (modelPath in sdk.failInitializePaths) {
                throw IllegalStateException("initialize failed for $name")
            }
        }

        override fun createConversation(config: ConversationConfig): LiteRtConversationHandle {
            sdk.events += "createConversation:$name#${conversations.size}"
            return FakeConversation(name, sdk).also { conversations += it }
        }

        override fun close() {
            sdk.events += "closeEngine:$name"
        }
    }

    private class FakeConversation(
        private val modelName: String,
        private val sdk: FakeSdk,
    ) : LiteRtConversationHandle {
        @Volatile private var pendingCallback: MessageCallback? = null

        override fun sendMessageAsync(
            contents: Contents,
            callback: MessageCallback,
            extra: Map<String, Any>,
        ) {
            sdk.events += "send:$modelName"
            pendingCallback = callback
            if (sdk.holdModelName == modelName) {
                sdk.heldSendStarted.complete(Unit)
            } else {
                callback.onDone()
            }
        }

        override fun cancelProcess() {
            val cb = pendingCallback
            pendingCallback = null
            cb?.onError(CancellationException("native cancelled"))
        }

        override fun close() {
            sdk.events += "closeConversation:$modelName"
        }
    }

    private fun tempModel(name: String): File =
        Files.createTempFile("litert-$name-", ".litertlm").toFile().apply {
            writeBytes(ByteArray(64))
        }

    private fun params(modelId: String) = TextGenerationParams(
        model = Model(modelId = modelId, displayName = modelId),
    )

    private fun setting(): ProviderSetting.LiteRtLocal =
        Json.decodeFromString<ProviderSetting>("""{"type":"local_litert"}""") as ProviderSetting.LiteRtLocal

    @Test
    fun `concurrent streamText requests serialize ensureLoaded and streaming without swapping models`() = runBlocking {
        val sdk = FakeSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        runtime.setIdleTeardownDelayMs(0)
        val fileA = tempModel("a")
        val fileB = tempModel("b")
        val modelA = "model-a.litertlm"
        val modelB = "model-b.litertlm"
        val prefs = FakePrefs(mutableMapOf(modelA to fileA.path, modelB to fileB.path))
        val aPausedAfterLoad = CompletableDeferred<Unit>()
        prefs.pauseFirstSetAccelerator = aPausedAfterLoad
        val provider = LiteRtProvider(ContextWrapper(null), runtime, prefs) { _ -> }
        try {
            val flowA = async(Dispatchers.Default) {
                provider.streamText(setting(), listOf(UIMessage.user("hello A")), params(modelA)).collect { }
            }
            withTimeout(3_000) { aPausedAfterLoad.await() }

            val flowB = async(Dispatchers.Default) {
                provider.streamText(setting(), listOf(UIMessage.user("hello B")), params(modelB)).collect { }
            }
            withTimeout(3_000) { prefs.secondAcceleratorRead.await() }
            // Without provider-level serialization, B would load model B while A is paused
            // between ensureLoaded and streamTurns.
            delay(150)
            assertFalse(
                "B must not start loading while A is between ensureLoaded and streamTurns: " +
                    sdk.snapshotEvents(),
                sdk.snapshotEvents().any { it.contains(modelB) },
            )
            assertFalse("B must still be waiting for A's request lock", flowB.isCompleted)

            prefs.releaseFirstSetAccelerator.complete(Unit)
            withTimeout(3_000) { flowA.await() }
            withTimeout(3_000) { flowB.await() }

            val events = sdk.snapshotEvents()
            val nameA = fileA.name
            val nameB = fileB.name
            val sendA = events.indexOf("send:$nameA")
            val sendB = events.indexOf("send:$nameB")
            assertTrue("A must stream on model A: $events", sendA >= 0)
            assertTrue("B must stream on model B after A: $events", sendB > sendA)
            assertTrue(
                "B's engine must be created only after A finished streaming: $events",
                events.indexOf("createEngine:$nameB") > sendA,
            )
            assertEquals(
                listOf("send:$nameA", "send:$nameB"),
                events.filter { it.startsWith("send:") },
            )
        } finally {
            fileA.delete()
            fileB.delete()
        }
    }

    @Test
    fun `failed ensureLoaded releases the request mutex for the next request`() = runBlocking {
        val sdk = FakeSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        runtime.setIdleTeardownDelayMs(0)
        val fileA = tempModel("fail")
        val fileB = tempModel("ok")
        val modelA = "fail-a.litertlm"
        val modelB = "ok-b.litertlm"
        sdk.failInitializePaths += fileA.path
        val prefs = FakePrefs(
            mutableMapOf(modelA to fileA.path, modelB to fileB.path),
            initialAccel = "CPU",
        )
        val provider = LiteRtProvider(ContextWrapper(null), runtime, prefs) { _ -> }
        try {
            val failed = runCatching {
                provider.streamText(setting(), listOf(UIMessage.user("hello A")), params(modelA)).collect { }
            }
            assertTrue("failed load must propagate: ${failed.exceptionOrNull()}", failed.isFailure)
            withTimeout(3_000) {
                provider.streamText(setting(), listOf(UIMessage.user("hello B")), params(modelB)).collect { }
            }
            assertTrue(sdk.snapshotEvents().contains("send:${fileB.name}"))
        } finally {
            fileA.delete()
            fileB.delete()
        }
    }

    @Test
    fun `cancelling a streaming request releases the request mutex`() = runBlocking {
        val sdk = FakeSdk()
        val runtime = LiteRtRuntime(sdk) { Long.MAX_VALUE }
        runtime.setIdleTeardownDelayMs(0)
        val fileA = tempModel("cancel")
        val fileB = tempModel("after")
        val modelA = "cancel-a.litertlm"
        val modelB = "after-b.litertlm"
        sdk.holdModelName = fileA.name
        val prefs = FakePrefs(
            mutableMapOf(modelA to fileA.path, modelB to fileB.path),
            initialAccel = "CPU",
        )
        val provider = LiteRtProvider(ContextWrapper(null), runtime, prefs) { _ -> }
        try {
            val first = launch(Dispatchers.Default) {
                provider.streamText(setting(), listOf(UIMessage.user("hello A")), params(modelA)).collect { }
            }
            withTimeout(3_000) { sdk.heldSendStarted.await() }
            withTimeout(3_000) { first.cancelAndJoin() }

            // The cancellation handshake must release the outer request lock so another
            // request can proceed instead of hanging forever.
            withTimeout(3_000) {
                provider.streamText(setting(), listOf(UIMessage.user("hello B")), params(modelB)).collect { }
            }
            assertTrue(sdk.snapshotEvents().contains("send:${fileB.name}"))
        } finally {
            fileA.delete()
            fileB.delete()
        }
    }
}
