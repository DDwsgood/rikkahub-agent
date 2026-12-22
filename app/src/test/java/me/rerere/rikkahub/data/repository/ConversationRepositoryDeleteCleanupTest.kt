package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConversationRepositoryDeleteCleanupTest {

    @Test
    fun `post commit cleanup continues after a failure and reports the first error`() = runBlocking {
        val ran = mutableListOf<String>()
        val first = IllegalStateException("fts cleanup failed")
        val second = IOException("file cleanup failed")
        val failures = runAllCleanupSteps(listOf(
            { ran += "fts"; throw first },
            { ran += "files"; throw second },
            { ran += "draft" },
            { ran += "artifacts" },
        ))

        assertEquals("all cleanup steps must run despite an earlier failure", listOf("fts", "files", "draft", "artifacts"), ran)
        assertEquals(listOf(first, second), failures)
        assertSame(first, failures.first())
    }

    @Test
    fun `post commit cleanup rethrows cancellation instead of swallowing it`() = runBlocking {
        val ran = mutableListOf<String>()
        val thrown = runCatching {
            runAllCleanupSteps(listOf(
                { ran += "fts" },
                { ran += "cancelled"; throw CancellationException("cancelled") },
                { ran += "must-not-run" },
            ))
        }.exceptionOrNull()

        assertTrue("cancellation must propagate", thrown is CancellationException)
        assertEquals(listOf("fts", "cancelled"), ran)
    }
}
