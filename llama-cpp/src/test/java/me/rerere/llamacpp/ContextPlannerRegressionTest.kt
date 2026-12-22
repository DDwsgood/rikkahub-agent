package me.rerere.llamacpp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextPlannerRegressionTest {
    private fun model() = GgufModelInfo(
        nLayers = 26,
        nEmbd = 2048,
        nHeadKv = 4,
        nEmbdHeadK = 256,
        nEmbdHeadV = 256,
        nVocab = 262144,
        nCtxTrain = 32768,
        slidingWindow = null,
        weightsBytes = 2_600_000_000L,
    )

    @Test
    fun `tiny contexts never return a negative input budget`() {
        assertEquals(0, ContextPlanner.inputByteBudget(0))
        assertEquals(0, ContextPlanner.inputByteBudget(1000))
        assertEquals(0, ContextPlanner.inputByteBudget(1280))
        assertTrue(ContextPlanner.inputByteBudget(3000) > 0)
    }

    @Test
    fun `negative prompt or tool sizes cannot expand the input budget`() {
        val budget = ContextPlanner.inputByteBudget(4096)
        val request = ContextPlanner.replanForRequest(
            nCtx = 4096,
            tools = listOf(ToolDeclaration("negative", -1000), ToolDeclaration("fits", 100)),
            systemPromptBytes = -500,
        )
        assertEquals(100, request.reservedInputBytes)
        assertTrue(request.droppedToolNames.isEmpty())
        assertTrue(request.reservedInputBytes <= budget)
    }

    @Test
    fun `input budget rounds up fractional tokens and fits the planned context`() {
        // 8193 * 0.5 = 4096.5 -> ceil 4097 tokens, minus 750 headroom = 3347 tokens.
        assertEquals(3347 * ContextPlanner.BYTES_PER_TOKEN, ContextPlanner.inputByteBudget(8193))
        val plan = ContextPlanner.plan(model(), 12_000_000_000L, tools(40), 500)
        val keptBytes = tools(40)
            .filterNot { plan.droppedToolNames.contains(it.name) }
            .sumOf { it.jsonBytes }
        assertTrue(keptBytes + 500 <= ContextPlanner.inputByteBudget(plan.nCtx))
    }

    private fun tools(count: Int) = (1..count).map { ToolDeclaration("tool_$it", 700) }
}
