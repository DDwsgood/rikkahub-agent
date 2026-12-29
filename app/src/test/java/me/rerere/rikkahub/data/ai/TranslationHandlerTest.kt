package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.STREAM_CHUNK_RESET_METADATA_KEY
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Locale

class TranslationHandlerTest {
    @Test
    fun `repeated newlines after an incremental body cannot switch to snapshots`() {
        val accumulator = TranslationTextAccumulator()
        val parts = listOf("已有完整正文。", "\n", "\n", "\n\n", "最后一行")
        parts.forEach { accumulator.append(it) }
        assertEquals(parts.joinToString(""), accumulator.text)
    }

    @Test
    fun `reset discards only the corrected segment`() = runBlocking {
        val reset = JsonObject(mapOf(STREAM_CHUNK_RESET_METADATA_KEY to JsonPrimitive(true)))
        val chunks = flowOf(
            StreamChunk.TextDelta("a", "first "),
            StreamChunk.TextDelta("b", "old"),
            StreamChunk.TextStart("b", reset),
            StreamChunk.TextDelta("b", "new"),
        )
        assertEquals("first new", chunks.collectTranslatedText(TranslationAccumulationMode.INCREMENTAL).toList().last())
    }

    @Test
    fun `qwen mt plus cumulative snapshots replace instead of appending duplicates`() {
        val accumulator = TranslationTextAccumulator(snapshotMode = true)
        assertEquals("你", accumulator.append("你"))
        assertEquals("你好", accumulator.append("你好"))
        assertEquals("你好世界", accumulator.append("你好世界"))
        assertEquals("你好世界", accumulator.append("你好世界"))
    }

    @Test
    fun `qwen mt flash incremental deltas append`() {
        val accumulator = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("你", accumulator.append("你"))
        assertEquals("你好", accumulator.append("好"))
        assertEquals("你好世界", accumulator.append("世界"))
    }

    @Test
    fun `incremental mode tolerates a gateway returning cumulative snapshots`() {
        // Until cumulative mode is confirmed the provisional text stays lossless (appended);
        // collectors suppress emitting it, and confirmation switches to snapshot replacement.
        val accumulator = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("你", accumulator.append("你"))
        assertEquals("你你好", accumulator.append("你好"))
        assertTrue(accumulator.isProvisional)
        assertEquals("你好世界", accumulator.append("你好世界"))
        assertFalse(accumulator.isProvisional)
    }

    @Test
    fun `incremental mode dedups repeated final cumulative frame once cumulative mode is confirmed`() {
        val accumulator = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("你", accumulator.append("你"))
        assertEquals("你你好", accumulator.append("你好"))
        assertEquals("你好", accumulator.append("你好"))
        assertEquals("你好", accumulator.append("你好"))
    }

    @Test
    fun `ordinary incremental translation keeps a delta that starts with the accumulated prefix`() {
        val incremental = TranslationTextAccumulator(TranslationAccumulationMode.INCREMENTAL)
        assertEquals("的", incremental.append("的"))
        assertEquals("的的确", incremental.append("的确"))

        // AUTO mode must not treat one prefix overlap as proof of cumulative snapshots either.
        val auto = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("的", auto.append("的"))
        assertEquals("的的确", auto.append("的确"))
    }

    @Test
    fun `incremental deltas repeated across chunks are never dropped`() {
        val incremental = TranslationTextAccumulator(TranslationAccumulationMode.INCREMENTAL)
        assertEquals("哈", incremental.append("哈"))
        assertEquals("哈哈", incremental.append("哈"))
        // This is why two identical AUTO frames cannot be assumed to be cumulative snapshots.
        val auto = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("哈", auto.append("哈"))
        assertEquals("哈哈", auto.append("哈"))
        assertEquals("哈哈哈", auto.append("哈"))
    }

    @Test
    fun `auto mode keeps unconfirmed equal cumulative frames lossless until stream end`() = runBlocking {
        val accumulator = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("你好", accumulator.append("你好"))
        assertEquals("你好你好", accumulator.append("你好"))
        assertTrue(accumulator.isProvisional)

        // Two equal frames are indistinguishable from repeated delta tokens such as ["哈", "哈"],
        // so AUTO prefers the lossless interpretation and flushes the concatenation at stream end.
        val chunks = flowOf(
            StreamChunk.TextDelta("t", "你好"),
            StreamChunk.TextDelta("t", "你好"),
        )
        val emitted = chunks.collectTranslatedText(snapshotMode = false).toList()
        assertEquals(listOf("你好", "你好你好"), emitted)
    }

    @Test
    fun `auto mode treats double prefix-chain deltas as cumulative snapshots`() = runBlocking {
        // Documented ambiguity: from chunk text alone ["的", "的确", "的确好"] is identical to a
        // cumulative snapshot stream, so AUTO converges to the latest snapshot and drops prefixes.
        val accumulator = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("的", accumulator.append("的"))
        assertEquals("的" + "的确", accumulator.append("的确"))
        assertEquals("的确好", accumulator.append("的确好"))
        assertFalse(accumulator.isProvisional)

        val repeated = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("哈", repeated.append("哈"))
        assertEquals("哈哈", repeated.append("哈"))
        assertEquals("哈哈", repeated.append("哈哈"))
        assertFalse(repeated.isProvisional)

        val chunks = flowOf(
            StreamChunk.TextDelta("t", "的"),
            StreamChunk.TextDelta("t", "的确"),
            StreamChunk.TextDelta("t", "的确好"),
        )
        val emitted = chunks.collectTranslatedText(snapshotMode = false).toList()
        assertEquals(listOf("的", "的确好"), emitted)
    }

    @Test
    fun `snapshot mode accepts a revised full translation that does not extend the old prefix`() {
        val accumulator = TranslationTextAccumulator(snapshotMode = true)
        assertEquals("Hello world", accumulator.append("Hello world"))
        assertEquals("Hello, world", accumulator.append("Hello, world"))
    }

    @Test
    fun `collectTranslatedText emits cumulative updates without duplicated prefixes`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextStart("t"),
            StreamChunk.TextDelta("t", "你"),
            StreamChunk.TextDelta("t", "你好"),
            StreamChunk.TextDelta("t", "你好世界"),
            StreamChunk.TextEnd("t"),
        )
        val updates = mutableListOf<String>()
        val emitted = chunks.collectTranslatedText(snapshotMode = true) { updates += it }.toList()
        assertEquals(listOf("你", "你好", "你好世界"), emitted)
        assertEquals(emitted, updates)
    }

    @Test
    fun `collectTranslatedText snapshot mode suppresses repeated final cumulative frame`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextDelta("t", "你"),
            StreamChunk.TextDelta("t", "你好"),
            StreamChunk.TextDelta("t", "你好"),
            StreamChunk.TextDelta("t", "你好世界"),
        )
        val emitted = chunks.collectTranslatedText(snapshotMode = true).toList()
        assertEquals(listOf("你", "你好", "你好世界"), emitted)
    }

    @Test
    fun `collectTranslatedText appends incremental deltas`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextDelta("t", "你"),
            StreamChunk.TextDelta("t", "好"),
            StreamChunk.TextDelta("t", "世界"),
        )
        val updates = mutableListOf<String>()
        val emitted = chunks.collectTranslatedText(snapshotMode = false) { updates += it }.toList()
        assertEquals(listOf("你", "你好", "你好世界"), emitted)
        assertEquals(listOf("你", "你好", "你好世界"), updates)
    }

    @Test
    fun `collectTranslatedText resolves cumulative gateway stream to latest snapshot`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextDelta("t", "你"),
            StreamChunk.TextDelta("t", "你好"),
            StreamChunk.TextDelta("t", "你好世界"),
            StreamChunk.TextDelta("t", "你好世界"),
        )
        val emitted = chunks.collectTranslatedText(snapshotMode = false).toList()
        assertEquals("你好世界", emitted.last())
        assertEquals(listOf("你", "你好世界"), emitted)
    }

    @Test
    fun `collectTranslatedText flushes a lone prefix-overlap delta at stream end`() = runBlocking {
        val chunks = flowOf(
            StreamChunk.TextDelta("t", "的"),
            StreamChunk.TextDelta("t", "的确"),
        )
        val emitted = chunks.collectTranslatedText(snapshotMode = false).toList()
        assertEquals(listOf("的", "的的确"), emitted)
    }

    @Test
    fun `qwen mt compatible request only sends translation options and chooses safe stream mode`() {
        for (modelId in listOf("qwen-mt-flash", "qwen-mt-lite", "qwen/qwen-mt-flash-2025-01-01")) {
            val plan = buildTranslationRequestPlan(
                model = Model(modelId = modelId),
                sourceText = "hello",
                targetLanguage = Locale.ENGLISH,
                translatePrompt = "ignore",
                translateThinkingBudget = 0,
            )
            assertFalse(modelId, plan.snapshotMode)
            assertEquals(modelId, TranslationAccumulationMode.AUTO, plan.accumulationMode)
            val bodyByKey = plan.params.customBody.associateBy { it.key }
            assertTrue(modelId, "translation_options" in bodyByKey)
            assertNull(
                "$modelId: incremental_output is not part of the OpenAI-compatible schema",
                bodyByKey["incremental_output"],
            )
            assertEquals("hello", plan.messages.single().toText())
        }

        for (modelId in listOf("qwen-mt-plus", "qwen-mt-turbo")) {
            val snapshotPlan = buildTranslationRequestPlan(
                model = Model(modelId = modelId),
                sourceText = "hello",
                targetLanguage = Locale.ENGLISH,
                translatePrompt = "ignore",
                translateThinkingBudget = 0,
            )
            assertTrue(modelId, snapshotPlan.snapshotMode)
            assertEquals(modelId, TranslationAccumulationMode.SNAPSHOT, snapshotPlan.accumulationMode)
            val body = snapshotPlan.params.customBody.associateBy { it.key }
            assertTrue(modelId, "translation_options" in body)
            assertNull(modelId, body["incremental_output"])
            val targetLang = (body["translation_options"]?.value as? JsonObject)
                ?.get("target_lang")?.jsonPrimitive?.content
            assertEquals("English", targetLang)
        }
    }

    @Test
    fun `regular translation uses prompt and incremental mode`() {
        val plan = buildTranslationRequestPlan(
            model = Model(modelId = "gpt-4o-mini"),
            sourceText = "hello",
            targetLanguage = Locale.ENGLISH,
            translatePrompt = "T:{source_text}|{target_lang}",
            translateThinkingBudget = 0,
        )
        assertFalse(plan.snapshotMode)
        assertEquals(TranslationAccumulationMode.INCREMENTAL, plan.accumulationMode)
        assertTrue(plan.params.customBody.isEmpty())
        assertEquals("T:hello|English", plan.messages.single().toText())
    }

    @Test
    fun `regular translation uses English language names instead of locale codes`() {
        val cases = listOf(
            Locale.ITALIAN to "Italian",
            Locale.FRANCE to "French",
            Locale.SIMPLIFIED_CHINESE to "Simplified Chinese",
            Locale.TRADITIONAL_CHINESE to "Traditional Chinese",
            Locale.forLanguageTag("pt-BR") to "Portuguese",
        )
        for ((locale, expectedName) in cases) {
            val plan = buildTranslationRequestPlan(
                model = Model(modelId = "gpt-4o-mini"),
                sourceText = "hello",
                targetLanguage = locale,
                translatePrompt = "T:{source_text}|{target_lang}",
                translateThinkingBudget = 0,
            )
            val prompt = plan.messages.single().toText()
            assertEquals(locale.toString(), "T:hello|$expectedName", prompt)
            assertFalse(locale.toString(), prompt.endsWith("|${locale.toString()}"))
        }
    }

    @Test
    fun `qwen mt translation options use the same English language names`() {
        val plan = buildTranslationRequestPlan(
            model = Model(modelId = "qwen-mt-flash"),
            sourceText = "ciao",
            targetLanguage = Locale.ITALIAN,
            translatePrompt = "ignore",
            translateThinkingBudget = 0,
        )
        val body = plan.params.customBody.associateBy { it.key }
        val targetLang = (body["translation_options"]?.value as? JsonObject)
            ?.get("target_lang")?.jsonPrimitive?.content
        assertEquals("Italian", targetLang)
    }

    @Test
    fun `unknown or empty target locale still produces a non blank language name`() {
        assertTrue(targetLanguageEnglishName(Locale.ROOT).isNotBlank())
        assertTrue(targetLanguageEnglishName(Locale.forLanguageTag("xx")).isNotBlank())

        val plan = buildTranslationRequestPlan(
            model = Model(modelId = "gpt-4o-mini"),
            sourceText = "hello",
            targetLanguage = Locale.ROOT,
            translatePrompt = "T:{source_text}|{target_lang}",
            translateThinkingBudget = 0,
        )
        assertTrue(plan.messages.single().toText().substringAfter('|').isNotBlank())
    }

    @Test
    fun `explicit incremental and snapshot modes do not use the auto ambiguity heuristic`() = runBlocking {
        val chunks = listOf(
            StreamChunk.TextDelta("t", "的"),
            StreamChunk.TextDelta("t", "的确"),
            StreamChunk.TextDelta("t", "的确好"),
        )
        val incremental = chunks.asFlow()
            .collectTranslatedText(TranslationAccumulationMode.INCREMENTAL)
            .toList()
        assertEquals(listOf("的", "的的确", "的的确的确好"), incremental)

        val snapshot = chunks.asFlow()
            .collectTranslatedText(TranslationAccumulationMode.SNAPSHOT)
            .toList()
        assertEquals(listOf("的", "的确", "的确好"), snapshot)
    }

    @Test
    fun `collectTranslatedText ignores empty and non text streams`() = runBlocking {
        val updates = mutableListOf<String>()
        val empty = emptyList<StreamChunk>().asFlow()
            .collectTranslatedText(TranslationAccumulationMode.INCREMENTAL) { updates += it }
            .toList()
        assertTrue(empty.isEmpty())
        assertTrue(updates.isEmpty())

        val emitted = flowOf(
            StreamChunk.TextStart("t"),
            StreamChunk.ReasoningDelta("r", "hidden reasoning"),
            StreamChunk.TextDelta("t", ""),
            StreamChunk.TextEnd("t"),
        ).collectTranslatedText(TranslationAccumulationMode.INCREMENTAL) { updates += it }
            .toList()
        assertTrue(emitted.isEmpty())
        assertTrue(updates.isEmpty())
    }

    @Test
    fun `collectTranslatedText preserves provider failure after prior updates`() = runBlocking {
        val failure = IOException("stream interrupted")
        val updates = mutableListOf<String>()
        val caught = runCatching {
            flow {
                emit(StreamChunk.TextDelta("t", "你"))
                throw failure
            }.collectTranslatedText(snapshotMode = false) { updates += it }.toList()
        }.exceptionOrNull()

        assertTrue("expected IOException, got $caught", caught is IOException)
        assertEquals(failure.message, caught?.message)
        assertEquals(listOf("你"), updates)
    }

    @Test
    fun `collectTranslatedText propagates cancellation and closes the upstream flow`() = runBlocking {
        val firstUpdate = CompletableDeferred<Unit>()
        val updates = mutableListOf<String>()
        var caughtCancellation = false
        var upstreamClosed = false
        val job = launch {
            try {
                flow {
                    try {
                        emit(StreamChunk.TextDelta("t", "你"))
                        awaitCancellation()
                    } finally {
                        upstreamClosed = true
                    }
                }.collectTranslatedText(snapshotMode = false) {
                    updates += it
                    firstUpdate.complete(Unit)
                }.toList()
            } catch (e: CancellationException) {
                caughtCancellation = true
                throw e
            }
        }
        withTimeout(3_000) { firstUpdate.await() }
        job.cancelAndJoin()

        assertTrue("cancellation must propagate", caughtCancellation)
        assertTrue("upstream flow must be closed", upstreamClosed)
        assertEquals(listOf("你"), updates)
    }
}
