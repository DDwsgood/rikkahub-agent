package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import me.rerere.rikkahub.data.preferences.TermuxPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GenerationHandlerToolExecutionTest {

    @Test
    fun maxSteps_defaultIsZeroUnlimited() {
        assertEquals(0, TermuxDefaults.DEFAULT_MAX_TOOL_STEPS)
        assertEquals(0, ToolRuntimeLimits.maxToolSteps)
        // The dead writable setting was removed: no setter or flow remains exposed.
        assertTrue(
            "TermuxPreferences must not expose the removed maxToolSteps configuration API",
            TermuxPreferences::class.java.methods.none {
                it.name == "setMaxToolSteps" || it.name == "maxToolStepsFlow"
            },
        )
    }

    @Test
    fun maxSteps_zeroMeansUnlimited() {
        assertTrue(hasToolStepBudgetRemaining(stepIndex = 0, maxSteps = 0))
        assertTrue(hasToolStepBudgetRemaining(stepIndex = Int.MAX_VALUE, maxSteps = 0))
    }

    @Test
    fun maxSteps_positiveValueStillBoundsTheTurn() {
        assertTrue(hasToolStepBudgetRemaining(stepIndex = 499, maxSteps = 500))
        assertFalse(hasToolStepBudgetRemaining(stepIndex = 500, maxSteps = 500))
    }
}
