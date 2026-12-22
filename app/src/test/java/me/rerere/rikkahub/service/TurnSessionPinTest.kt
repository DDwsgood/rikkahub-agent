package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-C1/P2-B2 wiring pins: Task and Cron turns must hold a ConversationSession reference for the
 * whole turn (approval pause + resumed generation), and Cron must use the approval-wait-only
 * timeout helper rather than wrapping the entire generation wait in a fixed timeout.
 */
class TurnSessionPinTest {

    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    @Test
    fun `TaskSessionEngine pins the conversation session for the whole task turn`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/data/bot/TaskSessionEngine.kt").readText()
        val wrapperStart = source.indexOf("private suspend fun runTaskTurn(")
        val internalStart = source.indexOf("private suspend fun runTaskTurnInternal(", wrapperStart)
        assertTrue("could not locate runTaskTurn wrapper", wrapperStart >= 0 && internalStart > wrapperStart)
        val wrapper = source.substring(wrapperStart, internalStart)
        assertTrue(wrapper.contains("chatService.addConversationReference(convId)"))
        assertTrue(wrapper.contains("chatService.removeConversationReference(convId)"))
        assertTrue(wrapper.contains("runTaskTurnInternal("))
    }

    @Test
    fun `CronJobWorker pins the conversation session and uses approval-wait-only timeout`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText()
        val addIndex = source.indexOf("chatService.addConversationReference(conv.id)")
        val removeIndex = source.indexOf("chatService.removeConversationReference(conv.id)")
        assertTrue("Cron LLM turn must pin the conversation session", addIndex >= 0)
        assertTrue("Cron LLM turn must release the session reference", removeIndex > addIndex)
        assertTrue(
            "Cron must bound only cumulative approval wait time",
            source.contains("awaitGenerationAndApprovalsIdleWithApprovalTimeout("),
        )
        assertFalse(
            "Cron must not wrap the whole generation+approval wait in a fixed timeout",
            source.contains("withTimeoutOrNull(CRON_APPROVAL_TOTAL_TIMEOUT_MS)"),
        )
    }
}
