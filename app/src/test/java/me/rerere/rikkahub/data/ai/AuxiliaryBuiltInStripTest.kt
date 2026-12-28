package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AuxiliaryBuiltInStripTest {

    @Test
    fun `translation auxiliary request strips provider built in tools`() {
        val model = Model(
            modelId = "gpt-4o-mini",
            tools = setOf(BuiltInTools.Search, BuiltInTools.UrlContext, BuiltInTools.ImageGeneration),
        )
        val plan = buildTranslationRequestPlan(
            model = model,
            sourceText = "hello",
            targetLanguage = Locale.ENGLISH,
            translatePrompt = "T:{source_text}|{target_lang}",
            translateThinkingBudget = 0,
        )
        assertTrue(plan.params.model.tools.isEmpty())
    }

    @Test
    fun `qwen mt auxiliary request strips provider built in tools`() {
        val model = Model(
            modelId = "qwen-mt-flash",
            tools = setOf(BuiltInTools.Search),
        )
        val plan = buildTranslationRequestPlan(
            model = model,
            sourceText = "hello",
            targetLanguage = Locale.ENGLISH,
            translatePrompt = "ignore",
            translateThinkingBudget = 0,
        )
        assertTrue(plan.params.model.tools.isEmpty())
    }
}
