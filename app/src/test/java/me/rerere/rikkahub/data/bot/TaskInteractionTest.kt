package me.rerere.rikkahub.data.bot

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class TaskInteractionTest {
    private fun decide(
        source: TaskTriggerSource,
        status: TaskSessionStatus,
        runsInEngine: Boolean = false,
        pending: String? = null,
        hasMessages: Boolean = true,
        kind: SessionKind = SessionKind.TASK,
    ): String {
        val session = TaskSession(
            conversationId = Uuid.random(),
            parentConversationId = null,
            agentRunId = null,
            sessionKind = kind,
            triggerSource = source,
            title = "t",
            modelTier = ModelTier.BALANCED,
            resolvedModelId = null,
            grantedPacks = emptySet(),
            presentationMode = TaskPresentationMode.INTERNAL_REPORT,
            status = status,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )
        return when (val result = decideTaskInteraction(session, runsInEngine, pending, hasMessages)) {
            TaskInteraction.Steer -> "steer"
            TaskInteraction.Resume -> "resume"
            is TaskInteraction.Unavailable -> result.error
        }
    }

    @Test
    fun `ordinary tasks are steerable while running and resumable afterwards`() {
        val source = TaskTriggerSource.USER_DISPATCH
        assertEquals("steer", decide(source, TaskSessionStatus.RUNNING, runsInEngine = true))
        assertEquals("resume", decide(source, TaskSessionStatus.SUCCEEDED))
        assertEquals("a task that failed before its first message", "resume",
            decide(source, TaskSessionStatus.FAILED, hasMessages = false))
        assertEquals("pending_escalation",
            decide(source, TaskSessionStatus.RUNNING, runsInEngine = true, pending = "tool_approval"))
        assertEquals("pending_escalation",
            decide(source, TaskSessionStatus.AWAITING_USER, runsInEngine = true))
        assertEquals("task_already_terminal", decide(source, TaskSessionStatus.SUCCEEDED, runsInEngine = true))
    }

    @Test
    fun `scheduled runs accept a follow-up only after a model conversation ended`() {
        val source = TaskTriggerSource.CRON
        assertEquals("task_not_terminal", decide(source, TaskSessionStatus.RUNNING))
        assertEquals("resume", decide(source, TaskSessionStatus.SUCCEEDED))
        assertEquals("steer", decide(source, TaskSessionStatus.RUNNING, runsInEngine = true))
        assertEquals("direct_run_not_resumable", decide(source, TaskSessionStatus.SUCCEEDED, hasMessages = false))
        assertEquals("direct_run_not_resumable", decide(source, TaskSessionStatus.FAILED, hasMessages = false))
    }

    @Test
    fun `workflows and non-task sessions never accept input`() {
        for (status in listOf(TaskSessionStatus.RUNNING, TaskSessionStatus.SUCCEEDED)) {
            assertEquals("workflow_session_not_steerable", decide(TaskTriggerSource.WORKFLOW, status))
        }
        assertEquals("not_a_task_session",
            decide(TaskTriggerSource.USER_DISPATCH, TaskSessionStatus.SUCCEEDED, kind = SessionKind.MAIN_BOT))
    }
}
