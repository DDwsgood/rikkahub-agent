package me.rerere.rikkahub.service

import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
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
    fun `cancelling a suspended session user releases only its own reference`() = runBlocking {
        val id = Uuid.random()
        val idle = CompletableDeferred<Uuid>()
        val session = ConversationSession(id, Conversation.ofId(id), this, { idle.complete(it) }, idleTimeoutMs = 0)
        try {
            assertEquals(1, session.acquire())
            val turn = launch(start = CoroutineStart.UNDISPATCHED) {
                session.withRefSuspend { awaitCancellation() }
            }
            turn.cancelAndJoin()
            assertTrue(session.isInUse)
            assertFalse(idle.isCompleted)
            assertEquals(0, session.release())
            assertFalse(session.isInUse)
            assertEquals(id, withTimeout(2_000) { idle.await() })
        } finally {
            session.cleanup()
        }
    }

    // Structural checks complement the session test; the task test executor bypasses this wrapper.
    private fun assertPinWiring(source: String, id: String, turn: String) {
        val lines = source.replace(Regex("""(?s)/\*.*?\*/"""), "").lines().map { it.substringBefore("//").trim() }
        val acquire = lines.indexOf("chatService.addConversationReference($id)")
        val release = lines.indexOf("chatService.removeConversationReference($id)")
        assertTrue("Missing reference acquisition or release", acquire >= 0 && release > acquire)
        assertEquals("try {", lines[acquire + 1])
        assertEquals("} finally {", lines[release - 1])
        assertTrue("Turn must run inside the pinned region", lines.subList(acquire + 1, release).any { it.contains(turn) })
    }

    @Test
    fun `TaskSessionEngine wrapper releases the task reference in finally`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/data/bot/TaskSessionEngine.kt").readText()
        val wrapperStart = source.indexOf("private suspend fun runTaskTurn(")
        val internalStart = source.indexOf("private suspend fun runTaskTurnInternal(", wrapperStart)
        assertTrue("could not locate runTaskTurn wrapper", wrapperStart >= 0 && internalStart > wrapperStart)
        val wrapper = source.substring(wrapperStart, internalStart)
        assertPinWiring(wrapper, "convId", "runTaskTurnInternal(")
    }

    @Test
    fun `CronJobWorker pins the conversation session and uses approval-wait-only timeout`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText()
        assertPinWiring(source, "conv.id", "awaitGenerationAndApprovalsIdleWithApprovalTimeout(")
        assertFalse(
            "Cron must not wrap the whole generation+approval wait in a fixed timeout",
            source.contains("withTimeoutOrNull(CRON_APPROVAL_TOTAL_TIMEOUT_MS)"),
        )
    }
}
