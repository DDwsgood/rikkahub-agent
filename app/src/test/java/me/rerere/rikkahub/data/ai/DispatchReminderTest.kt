package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchReminderTest {
    private fun calls(vararg names: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = names.mapIndexed { index, name ->
            UIMessagePart.Tool("$index", name, "{}", output = listOf(UIMessagePart.Text("ok")))
        },
    )

    @Test
    fun `fifth non-task call adds one synthetic user reminder across batches`() {
        val four = listOf(calls("search_web", "code_mode"), calls("memory_search", "workspace_status"))
        assertNull(dispatchReminder(four))
        val five = four + calls("get_time_info")
        val reminder = requireNotNull(dispatchReminder(five))
        assertEquals(MessageRole.USER, reminder.role)
        assertTrue(reminder.isSynthetic)
        assertTrue(reminder.toText().startsWith("<system_reminder>"))
        assertTrue(reminder.toText().endsWith("</system_reminder>"))
        assertTrue(reminder.toText().contains("task_dispatch"))
        assertNull(dispatchReminder(five + UIMessage.user("new turn")))
        assertNull(dispatchReminder(five + calls("task_wait", "search_web")))
        assertNull(dispatchReminder(four + calls("task_dispatch", "web_fetch")))
    }
}
