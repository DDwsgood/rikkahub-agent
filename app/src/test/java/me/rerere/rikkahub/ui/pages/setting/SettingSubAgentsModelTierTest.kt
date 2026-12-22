package me.rerere.rikkahub.ui.pages.setting

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.subagent.SubAgentProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingSubAgentsModelTierTest {

    @Test
    fun `legacy profile with modelId reports CUSTOM consistently`() {
        val modelId = Uuid.random()
        val legacy = SubAgentProfile(modelId = modelId, modelTier = null)

        assertEquals(ModelTier.CUSTOM, effectiveSubAgentModelTier(legacy))
        assertEquals(ModelTier.CUSTOM, effectiveSubAgentModelTier(legacy.copy(modelTier = ModelTier.FAST)))
    }

    @Test
    fun `profile without modelId uses explicit tier or BALANCED fallback`() {
        assertEquals(ModelTier.BALANCED, effectiveSubAgentModelTier(SubAgentProfile()))
        assertEquals(ModelTier.FAST, effectiveSubAgentModelTier(SubAgentProfile(modelTier = ModelTier.FAST)))
        assertEquals(ModelTier.DEEP, effectiveSubAgentModelTier(SubAgentProfile(modelTier = ModelTier.DEEP)))
        assertEquals(ModelTier.CUSTOM, effectiveSubAgentModelTier(SubAgentProfile(modelTier = ModelTier.CUSTOM)))
    }

    @Test
    fun `selecting non-custom tier clears modelId so runtime uses the chosen tier`() {
        val modelId = Uuid.random()
        val legacy = SubAgentProfile(modelId = modelId, modelTier = null)

        for (tier in listOf(ModelTier.FAST, ModelTier.BALANCED, ModelTier.DEEP)) {
            val next = selectSubAgentModelTier(legacy, tier)
            assertEquals(tier, next.modelTier)
            assertNull("modelId must be cleared when selecting $tier", next.modelId)
            assertEquals(tier, effectiveSubAgentModelTier(next))
        }

        val custom = selectSubAgentModelTier(legacy, ModelTier.CUSTOM)
        assertEquals(ModelTier.CUSTOM, custom.modelTier)
        assertEquals(modelId, custom.modelId)
        assertEquals(ModelTier.CUSTOM, effectiveSubAgentModelTier(custom))
    }

    @Test
    fun `selecting a specific model overrides tier and clearing restores it`() {
        val modelId = Uuid.random()
        val fast = SubAgentProfile(modelTier = ModelTier.FAST)

        val chosen = selectSubAgentModel(fast, modelId)
        assertEquals(modelId, chosen.modelId)
        assertEquals(ModelTier.FAST, chosen.modelTier)
        assertEquals(ModelTier.CUSTOM, effectiveSubAgentModelTier(chosen))

        val cleared = selectSubAgentModel(chosen, null)
        assertNull(cleared.modelId)
        assertEquals(ModelTier.FAST, effectiveSubAgentModelTier(cleared))
    }
}
