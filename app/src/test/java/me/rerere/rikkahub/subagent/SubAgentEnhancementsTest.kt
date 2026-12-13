package me.rerere.rikkahub.subagent

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class SubAgentEnhancementsTest {

    @Test
    fun `resolveEffectiveSubAgentAssistantId uses bound assistant when present`() {
        val parentId = Uuid.random()
        val specialistId = Uuid.random()
        val assistants = listOf(
            Assistant(id = parentId, name = "Parent"),
            Assistant(id = specialistId, name = "Coder"),
        )
        val profile = SubAgentProfile(name = "coder", assistantId = specialistId)

        assertEquals(
            specialistId,
            resolveEffectiveSubAgentAssistantId(parentId, profile, assistants),
        )
    }

    @Test
    fun `resolveEffectiveSubAgentAssistantId falls back to parent when bound assistant deleted or null`() {
        val parentId = Uuid.random()
        val missingId = Uuid.random()
        val assistants = listOf(Assistant(id = parentId, name = "Parent"))

        assertEquals(
            parentId,
            resolveEffectiveSubAgentAssistantId(parentId, SubAgentProfile(name = "a", assistantId = null), assistants),
        )
        assertEquals(
            parentId,
            resolveEffectiveSubAgentAssistantId(parentId, SubAgentProfile(name = "b", assistantId = missingId), assistants),
        )
    }
}
