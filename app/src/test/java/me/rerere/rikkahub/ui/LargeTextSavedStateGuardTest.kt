package me.rerere.rikkahub.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static guard for R-21: large editable text must not go back into Compose saved state (the
 * Activity saved-state Bundle), which can trigger TransactionTooLargeException on rotation or
 * backgrounding. Content reloads from settings/disk instead.
 */
class LargeTextSavedStateGuardTest {
    private fun repoFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile }
            ?: error("could not find $path, tried $candidates")
    }

    private fun source(path: String): String =
        repoFile("src/main/java/me/rerere/rikkahub/ui/pages/$path").readText()

    @Test
    fun `large editable text fields do not use saved state or rememberTextFieldState`() {
        val forbiddenByFile = mapOf(
            "chat/ConversationSystemPromptCard.kt" to listOf(
                "editText by rememberSaveable",
                "rememberSaveable(customSystemPrompt)",
            ),
            "extensions/workspace/WorkspaceFileEditorPage.kt" to listOf(
                "rememberTextFieldState(",
            ),
            "extensions/skills/SkillDetailPage.kt" to listOf(
                "prompt by rememberSaveable",
                "content by rememberSaveable",
            ),
            "extensions/skills/SkillsPage.kt" to listOf(
                "AddSkillDialogStateSaver",
                "rememberSaveable(stateSaver",
            ),
            "extensions/QuickMessagesPage.kt" to listOf(
                "quickMessageContent by rememberSaveable",
            ),
            "bot/TaskSessionDetailPage.kt" to listOf(
                "inputText by rememberSaveable",
            ),
        )

        for ((path, patterns) in forbiddenByFile) {
            val text = source(path)
            for (pattern in patterns) {
                assertFalse(
                    "$path must not persist large text via $pattern",
                    text.contains(pattern),
                )
            }
        }
    }

    @Test
    fun `workspace editor reloads content from disk and uses non-saveable TextFieldState`() {
        val text = source("extensions/workspace/WorkspaceFileEditorPage.kt")
        assertFalse(text.contains("rememberTextFieldState("))
        assertFalse(text.contains("val textState = rememberTextFieldState"))
        assertTrue(text.contains("val textState = remember(id, area, path) { TextFieldState() }"))
        assertTrue(text.contains("readTextForPreview(id, area, path)"))
    }
}
