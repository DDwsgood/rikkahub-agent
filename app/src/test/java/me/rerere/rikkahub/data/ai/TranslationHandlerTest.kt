package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.StreamChunk
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TranslationHandlerTest {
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
        val accumulator = TranslationTextAccumulator(snapshotMode = false)
        assertEquals("你", accumulator.append("你"))
        assertEquals("你好", accumulator.append("你好"))
        assertEquals("你好世界", accumulator.append("你好世界"))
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
    fun `qwen mt flash and lite request incremental output while plus uses snapshot mode`() {
        for (modelId in listOf("qwen-mt-flash", "qwen-mt-lite", "qwen/qwen-mt-flash-2025-01-01")) {
            val plan = buildTranslationRequestPlan(
                model = Model(modelId = modelId),
                sourceText = "hello",
                targetLanguage = Locale.ENGLISH,
                translatePrompt = "ignore",
                translateThinkingBudget = 0,
            )
            assertFalse(modelId, plan.snapshotMode)
            val bodyByKey = plan.params.customBody.associateBy { it.key }
            assertTrue(modelId, "translation_options" in bodyByKey)
            val incremental = bodyByKey["incremental_output"]
            assertTrue(modelId, incremental != null)
            assertEquals(true, incremental?.value?.jsonPrimitive?.booleanOrNull)
            assertEquals(JsonPrimitive(true), incremental?.value)
            assertEquals("hello", plan.messages.single().toText())
        }

        val plusPlan = buildTranslationRequestPlan(
            model = Model(modelId = "qwen-mt-plus"),
            sourceText = "hello",
            targetLanguage = Locale.ENGLISH,
            translatePrompt = "ignore",
            translateThinkingBudget = 0,
        )
        assertTrue(plusPlan.snapshotMode)
        val plusBody = plusPlan.params.customBody.associateBy { it.key }
        assertTrue("translation_options" in plusBody)
        assertNull("qwen-mt-plus only supports non-incremental streaming", plusBody["incremental_output"])
        assertEquals("English", plusBody["translation_options"]?.value?.let {
            (it as kotlinx.serialization.json.JsonObject)["target_lang"]?.jsonPrimitive?.content
        })
    }

    @Test
    fun `regular translation uses prompt and delta mode`() {
        val plan = buildTranslationRequestPlan(
            model = Model(modelId = "gpt-4o-mini"),
            sourceText = "hello",
            targetLanguage = Locale.ENGLISH,
            translatePrompt = "T:{source_text}|{target_lang}",
            translateThinkingBudget = 0,
        )
        assertFalse(plan.snapshotMode)
        assertTrue(plan.params.customBody.isEmpty())
        assertEquals("T:hello|en", plan.messages.single().toText())
    }
}
