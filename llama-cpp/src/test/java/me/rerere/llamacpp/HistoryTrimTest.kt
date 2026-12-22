package me.rerere.llamacpp

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTrimTest {

    private fun conversation(turns: Int) = (1..turns).map { UIMessage.user("message number $it") }

    private fun serializedMessagesBytes(messages: List<UIMessage>): Int {
        val array = JSONObject(ChatRequestMapper.toRequestJson(messages, emptyList()))
            .getJSONArray("messages")
        return array.toString().toByteArray(Charsets.UTF_8).size
    }

    @Test
    fun `a conversation inside the budget is untouched`() {
        val messages = conversation(3)
        assertEquals(messages, ChatRequestMapper.trimToBudget(messages, budgetBytes = 100_000))
    }

    @Test
    fun `oldest turns are dropped first when the budget is exceeded`() {
        val messages = conversation(50)
        val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = 200)
        assertTrue("must drop something", trimmed.size < messages.size)
        assertTrue("the newest turn must survive", trimmed.last() == messages.last())
        assertTrue("the oldest turn must be gone", !trimmed.contains(messages.first()))
    }

    @Test
    fun `the newest turn alone exceeding the budget fails explicitly instead of oversending`() {
        val messages = conversation(5)
        val error = assertThrows(PromptBudgetExceededException::class.java) {
            ChatRequestMapper.trimToBudget(messages, budgetBytes = 1)
        }
        assertTrue(error.message.orEmpty().contains("budget"))
    }

    @Test
    fun `zero and negative budgets fail clearly when messages are non-empty`() {
        val user = UIMessage.user("hi")
        assertThrows(PromptBudgetExceededException::class.java) {
            ChatRequestMapper.trimToBudget(listOf(user), budgetBytes = 0)
        }
        assertThrows(PromptBudgetExceededException::class.java) {
            ChatRequestMapper.trimToBudget(listOf(user), budgetBytes = -10)
        }
        assertEquals(emptyList<UIMessage>(), ChatRequestMapper.trimToBudget(emptyList(), budgetBytes = 0))
    }

    @Test
    fun `system plus newest turn over budget fails explicitly instead of silently oversending`() {
        val messages = listOf(
            UIMessage.system("s".repeat(10_000)),
            UIMessage.user("hi"),
        )
        assertThrows(PromptBudgetExceededException::class.java) {
            ChatRequestMapper.trimToBudget(messages, budgetBytes = 50)
        }
    }

    @Test
    fun `system prompt is counted once at its exact serialized size`() {
        val system = UIMessage.system("system prompt that is reasonably long")
        val older = UIMessage.user("first older turn")
        val middle = UIMessage.assistant("middle turn")
        val newest = UIMessage.user("third")

        val keepSystemMiddleNewest = listOf(system, middle, newest)
        val exactBytes = serializedMessagesBytes(keepSystemMiddleNewest)
        val trimmed = ChatRequestMapper.trimToBudget(
            listOf(system, older, middle, newest),
            budgetBytes = exactBytes,
        )
        assertEquals(keepSystemMiddleNewest, trimmed)
        assertEquals(exactBytes, serializedMessagesBytes(trimmed))

        // One byte tighter must drop the next oldest droppable group (middle) too, or fail
        // if system+newest still cannot fit. With this payload system+newest fits, so middle
        // is dropped while the newest and system survive.
        val keepSystemNewest = listOf(system, newest)
        val tightest = serializedMessagesBytes(keepSystemNewest)
        assertTrue(exactBytes > tightest)
        val tighterTrimmed = ChatRequestMapper.trimToBudget(
            listOf(system, older, middle, newest),
            budgetBytes = exactBytes - 1,
        )
        assertEquals(keepSystemNewest, tighterTrimmed)
        assertEquals(tightest, serializedMessagesBytes(tighterTrimmed))

        // Below system+newest even the unavoidable payload does not fit -> explicit error.
        assertThrows(PromptBudgetExceededException::class.java) {
            ChatRequestMapper.trimToBudget(
                listOf(system, older, middle, newest),
                budgetBytes = tightest - 1,
            )
        }
    }

    @Test
    fun `newest turn survives when older turns sit behind a system message`() {
        val system = UIMessage.system("system")
        val first = UIMessage.user("first")
        val second = UIMessage.assistant("second")
        val third = UIMessage.user("third")
        val messages = listOf(system, first, second, third)
        val budget = serializedMessagesBytes(listOf(system, third))
        val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = budget)
        assertTrue("a user-role message must survive trimming", trimmed.any { it.role == MessageRole.USER })
        assertEquals(system, trimmed.first())
        assertEquals(third, trimmed.last())
        assertTrue("older turns must be dropped", first !in trimmed && second !in trimmed)
    }
}
