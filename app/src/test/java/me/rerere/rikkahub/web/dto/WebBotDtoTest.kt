package me.rerere.rikkahub.web.dto

import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.CapabilityPack
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class WebBotDtoTest {
    @Test
    fun `task session dto exposes task kind granted packs and pending escalation summary`() {
        val id = Uuid.random()
        val session = TaskSession(
            conversationId = id,
            parentConversationId = null,
            agentRunId = "run-1",
            sessionKind = SessionKind.TASK,
            triggerSource = TaskTriggerSource.USER_DISPATCH,
            title = "Analyze logs",
            modelTier = ModelTier.BALANCED,
            resolvedModelId = null,
            grantedPacks = setOf(CapabilityPack.WORKSPACE, CapabilityPack.PHONE_DAILY),
            presentationMode = TaskPresentationMode.INTERNAL_REPORT,
            status = TaskSessionStatus.AWAITING_APPROVAL,
            summary = null,
            createdAtMs = 100L,
            updatedAtMs = 200L,
        )
        val dto = session.toWebDto()
        assertEquals(id.toString(), dto.conversationId)
        assertEquals("task", dto.sessionKind)
        assertEquals(listOf("phone_daily", "workspace"), dto.grantedPacks)
        assertEquals("awaiting_approval", dto.status)
        assertTrue(dto.title.isNotBlank())
    }

    @Test
    fun `task artifact dto omits content in list responses and includes it on detail`() {
        val artifact = TaskArtifact(
            id = "artifact-1",
            taskConversationId = Uuid.random(),
            type = ArtifactType.TEXT,
            title = "Report",
            description = "desc",
            uriOrPath = "file:///x",
            content = "secret-large-body",
            createdAtMs = 42L,
        )
        assertNull(artifact.toWebDto(includeContent = false).content)
        assertEquals("secret-large-body", artifact.toWebDto(includeContent = true).content)
    }
}
