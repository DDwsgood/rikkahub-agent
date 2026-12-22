package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.isMcpControlUnattended
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Pins the separation between browser-headless and strict unattended sessions for MCP
 * egress/stdio policy:
 *  - Telegram and user-dispatched Task sessions keep an approval channel -> interactive MCP
 *    (controlled loopback/stdio allowed);
 *  - Cron LLM, Workflow, External automation tasks and mark() flows (sub-agents, skill tests,
 *    memory curation) have no guaranteed human approval channel -> strict unattended.
 */
class ChatSessionUnattendedPolicyTest {

    private fun task(triggerSource: TaskTriggerSource) = TaskSession(
        conversationId = Uuid.random(),
        parentConversationId = MAIN_BOT_CONVERSATION_ID,
        agentRunId = null,
        sessionKind = SessionKind.TASK,
        triggerSource = triggerSource,
        title = "task",
        modelTier = ModelTier.BALANCED,
        resolvedModelId = null,
        grantedPacks = emptySet(),
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = TaskSessionStatus.RUNNING,
        createdAtMs = 1L,
        updatedAtMs = 1L,
    )

    @Test
    fun `telegram and interactive task browser headless sessions are not unattended`() {
        val telegramConv = Uuid.random()
        val taskConv = Uuid.random()
        try {
            HeadlessConversations.acquireBrowserHeadless(telegramConv, "telegram:test")
            HeadlessConversations.acquireBrowserHeadless(taskConv, "task:test")

            assertFalse(
                "Telegram browser-headless turn keeps its approval channel",
                resolveSessionUnattended(telegramConv, null),
            )
            assertFalse(
                "User-dispatched task keeps its approval channel",
                resolveSessionUnattended(taskConv, task(TaskTriggerSource.USER_DISPATCH)),
            )
            assertFalse(
                "Telegram-scoped scratchpad is not unattended",
                resolveSessionUnattended(taskConv, task(TaskTriggerSource.TELEGRAM)),
            )

            val telegramCtx = ToolInvocationContext(
                callerConversationId = telegramConv.toString(),
                isHeadless = true,
                isUnattended = resolveSessionUnattended(telegramConv, null),
            )
            val taskCtx = ToolInvocationContext(
                callerConversationId = taskConv.toString(),
                isHeadless = true,
                isTaskSession = true,
                isUnattended = resolveSessionUnattended(taskConv, task(TaskTriggerSource.USER_DISPATCH)),
            )
            assertFalse(isMcpControlUnattended(telegramCtx))
            assertFalse(isMcpControlUnattended(taskCtx))
        } finally {
            HeadlessConversations.unmark(telegramConv)
            HeadlessConversations.unmark(taskConv)
        }
    }

    @Test
    fun `cron workflow and external automation task sessions are unattended`() {
        val cronConv = Uuid.random()
        val workflowConv = Uuid.random()
        val externalConv = Uuid.random()
        try {
            // Cron LLM uses markBrowserHeadless (shouldAutoApprove=false), so strictness must
            // come from the task trigger source rather than headless marker alone.
            HeadlessConversations.markBrowserHeadless(cronConv)
            assertFalse(HeadlessConversations.shouldAutoApprove(cronConv))
            assertTrue(
                "Cron LLM task run must stay strictly unattended",
                resolveSessionUnattended(cronConv, task(TaskTriggerSource.CRON)),
            )
            assertTrue(
                "Workflow task run must stay strictly unattended",
                resolveSessionUnattended(workflowConv, task(TaskTriggerSource.WORKFLOW)),
            )
            assertTrue(
                "External automation task run must stay strictly unattended",
                resolveSessionUnattended(externalConv, task(TaskTriggerSource.EXTERNAL)),
            )
            val cronCtx = ToolInvocationContext(
                callerConversationId = cronConv.toString(),
                isHeadless = true,
                isTaskSession = true,
                isUnattended = resolveSessionUnattended(cronConv, task(TaskTriggerSource.CRON)),
            )
            assertTrue(isMcpControlUnattended(cronCtx))
        } finally {
            HeadlessConversations.unmark(cronConv)
            HeadlessConversations.unmark(workflowConv)
            HeadlessConversations.unmark(externalConv)
        }
    }

    @Test
    fun `mark registered autonomous conversations are unattended`() {
        val conv = Uuid.random()
        try {
            HeadlessConversations.mark(conv)
            assertTrue(resolveSessionUnattended(conv, null))
            assertTrue(
                isMcpControlUnattended(
                    ToolInvocationContext(
                        callerConversationId = conv.toString(),
                        isHeadless = true,
                        isUnattended = resolveSessionUnattended(conv, null),
                    )
                )
            )
        } finally {
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `plain interactive conversation is not unattended`() {
        val conv = Uuid.random()
        assertFalse(resolveSessionUnattended(conv, null))
    }
}
