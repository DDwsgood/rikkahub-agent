package me.rerere.rikkahub.web.routes

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.web.NotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * `/api/bot/tasks*` must share the Web Main Bot scoping boundary: only Task sessions parented
 * to a visible Main Bot conversation are exposed; other-assistant/private-parent/orphan tasks
 * behave like missing.
 */
class WebTaskVisibilityTest {

    private fun task(
        parentId: Uuid?,
        kind: SessionKind = SessionKind.TASK,
        id: Uuid = Uuid.random(),
    ) = TaskSession(
        conversationId = id,
        parentConversationId = parentId,
        agentRunId = null,
        sessionKind = kind,
        triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = "task",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = emptySet(),
        presentationMode = TaskPresentationMode.DIRECT_DELIVERABLE,
        status = TaskSessionStatus.QUEUED,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    @Test
    fun `task is visible only when its parent is a visible main bot conversation`() = runBlocking {
        val visibleParent = Uuid.random()
        val hiddenParent = Uuid.random()
        val visible: suspend (Uuid) -> Boolean = { it == visibleParent }

        assertTrue(isWebVisibleTask(task(parentId = visibleParent), visible))
        assertFalse(isWebVisibleTask(task(parentId = hiddenParent), visible))
        assertFalse(isWebVisibleTask(task(parentId = null), visible))
    }

    @Test
    fun `main bot and scratchpad sessions and tasks without parent are never visible`() = runBlocking {
        val parent = Uuid.random()
        val visible: suspend (Uuid) -> Boolean = { true }

        assertFalse(isWebVisibleTask(task(parentId = parent, kind = SessionKind.MAIN_BOT), visible))
        assertFalse(isWebVisibleTask(task(parentId = parent, kind = SessionKind.SCRATCHPAD), visible))
        assertFalse(isWebVisibleTask(task(parentId = null, kind = SessionKind.TASK), visible))
    }

    @Test
    fun `filter drops hidden tasks preserves order and does not query non-task parents`() = runBlocking {
        val visibleParent = Uuid.random()
        val hiddenParent = Uuid.random()
        val hiddenId = Uuid.random()
        val visibleId = Uuid.random()
        val nonTaskId = Uuid.random()
        val queried = mutableListOf<Uuid>()
        val visible: suspend (Uuid) -> Boolean = { parent ->
            queried += parent
            parent == visibleParent
        }

        val result = filterWebVisibleTasks(
            listOf(
                task(parentId = hiddenParent, id = hiddenId),
                task(parentId = visibleParent, id = visibleId),
                task(parentId = visibleParent, kind = SessionKind.SCRATCHPAD, id = nonTaskId),
                task(parentId = null, id = Uuid.random()),
            ),
            visible,
        )

        assertEquals(listOf(visibleId), result.map { it.conversationId })
        assertEquals(listOf(hiddenParent, visibleParent), queried)
    }

    @Test
    fun `artifact ownership helper accepts only artifacts belonging to the visible task`() {
        val taskId = Uuid.random()
        val otherTaskId = Uuid.random()
        val visibleTask = task(parentId = Uuid.random(), id = taskId)
        val artifact = TaskArtifact(
            id = "artifact-1",
            taskConversationId = taskId,
            type = ArtifactType.TEXT,
            title = "Report",
            description = "",
            createdAtMs = 1,
        )

        assertSame(artifact, requireArtifactBelongsToTask(visibleTask, artifact))
        val error = runCatching {
            requireArtifactBelongsToTask(visibleTask, artifact.copy(taskConversationId = otherTaskId))
        }.exceptionOrNull()
        assertTrue(error is NotFoundException)
        assertEquals("Task artifact not found", error?.message)
    }
}
