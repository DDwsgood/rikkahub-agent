package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Structural regression pins for the aux-task race fix: every main-turn/message-mutation entry
 * point cancels the conversation's aux jobs, and aux generators / Web metadata routes never
 * use whole-object saveConversation.
 */
class AuxTaskRaceWiringTest {
    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    private fun region(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        val end = source.indexOf(endMarker, start + 1)
        assertTrue("could not locate $startMarker", start >= 0 && end > start)
        return source.substring(start, end)
    }

    @Test
    fun `main turn and message mutation entry points cancel aux jobs`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText()
        val regions = listOf(
            "internal fun startMessageTurn(" to "// ---- 消息队列",
            "fun steerMessage(" to "private fun launchSteerContinuation",
            "fun handleToolApproval(" to "sealed class RerunToolResult",
            "fun editMessage(" to "suspend fun forkConversationAtMessage",
            "suspend fun selectMessageNode(" to "suspend fun deleteMessage(",
        )
        regions.forEach { (start, end) ->
            val body = region(source, start, end)
            assertTrue("$start must cancel aux jobs", body.contains("auxJobs.cancelAll(conversationId)"))
        }
    }

    @Test
    fun `title and suggestion jobs never whole-save conversation snapshots`() {
        val source = repoFile("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText()
        val titleBody = region(source, "suspend fun generateTitle(", "suspend fun updateConversationTitle(")
        val suggestionBody = region(source, "suspend fun generateSuggestion(", "// ---- 压缩对话历史 ----")
        assertFalse("generateTitle must not call saveConversation", titleBody.contains("saveConversation("))
        assertFalse("generateSuggestion must not call saveConversation", suggestionBody.contains("saveConversation("))
        assertTrue(titleBody.contains("updateConversationTitle("))
        assertTrue(suggestionBody.contains("setConversationSuggestions("))
    }

    @Test
    fun `web conversation routes use field-level metadata updates`() {
        val routes = repoFile("src/main/java/me/rerere/rikkahub/web/routes/ConversationRoutes.kt").readText()
        assertFalse(routes.contains("saveConversation("))
        assertTrue(routes.contains("toggleConversationPin("))
        assertTrue(routes.contains("updateConversationInjections("))
        assertTrue(routes.contains("moveConversationToFolder("))
    }
}
