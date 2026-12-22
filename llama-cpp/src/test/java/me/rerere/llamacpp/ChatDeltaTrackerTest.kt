package me.rerere.llamacpp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDeltaTrackerTest {

    private fun parsed(content: String, reasoning: String = "", toolCalls: String = "[]") = """
        {"role":"assistant","content":"$content","reasoning_content":"$reasoning",
         "tool_calls":$toolCalls}
    """.trimIndent()

    /**
     * Applies deltas the way a real consumer must: appending unless a reset flag says to
     * discard what is buffered so far and start over from this delta's value. Used to
     * assert on the text a user would actually end up seeing, not just on individual
     * deltas in isolation.
     */
    private class DeltaBuffer {
        var text = ""
            private set
        var reasoning = ""
            private set

        fun apply(delta: ChatDelta) {
            text = if (delta.textReset) delta.textDelta else text + delta.textDelta
            reasoning = if (delta.reasoningReset) delta.reasoningDelta else reasoning + delta.reasoningDelta
        }
    }

    @Test
    fun `emits only the newly added text`() {
        val tracker = ChatDeltaTracker()
        assertEquals("Hel", tracker.consume(parsed("Hel")).textDelta)
        assertEquals("lo", tracker.consume(parsed("Hello")).textDelta)
        assertEquals(" there", tracker.consume(parsed("Hello there")).textDelta)
    }

    @Test
    fun `emits nothing when the parse is unchanged`() {
        val tracker = ChatDeltaTracker()
        tracker.consume(parsed("Hello"))
        val delta = tracker.consume(parsed("Hello"))
        assertEquals("", delta.textDelta)
        assertTrue(delta.completedToolCalls.isEmpty())
    }

    @Test
    fun `separates reasoning from content`() {
        val tracker = ChatDeltaTracker()
        val delta = tracker.consume(parsed(content = "answer", reasoning = "thinking"))
        assertEquals("answer", delta.textDelta)
        assertEquals("thinking", delta.reasoningDelta)
    }

    @Test
    fun `a tool call is emitted once, not on every subsequent parse`() {
        val tracker = ChatDeltaTracker()
        val call = """[{"id":"c1","type":"function",
            "function":{"name":"get_time","arguments":"{}"}}]"""
        val first = tracker.consume(parsed("", toolCalls = call))
        assertEquals(1, first.completedToolCalls.size)
        assertEquals("get_time", first.completedToolCalls[0].name)

        val second = tracker.consume(parsed("", toolCalls = call))
        assertTrue("the same call must not be emitted twice", second.completedToolCalls.isEmpty())
    }

    @Test
    fun `a growing partial arguments string is not emitted until it settles`() {
        // Partial parses can show a tool call whose arguments are still being written.
        // Emitting early would run a tool with truncated arguments.
        val tracker = ChatDeltaTracker()
        val growing = """[{"id":"c1","type":"function",
            "function":{"name":"write","arguments":"{\"text\":\"par"}}]"""
        val settled = """[{"id":"c1","type":"function",
            "function":{"name":"write","arguments":"{\"text\":\"partial\"}"}}]"""

        assertTrue(tracker.consume(parsed("", toolCalls = growing)).completedToolCalls.isEmpty())
        val done = tracker.consume(parsed("", toolCalls = settled)).completedToolCalls
        assertEquals(1, done.size)
        assertEquals("""{"text":"partial"}""", done[0].arguments)
    }

    // Defect 1: org.json's optString(key, fallback) only falls back when the key is
    // absent or JSON null, not when it is present but blank. A model that emits
    // `"id": ""` for every call must not collapse every call onto the same id.
    @Test
    fun `two tool calls with a blank id in the same parse both get distinct generated ids`() {
        val tracker = ChatDeltaTracker()
        val calls = """[
            {"id":"","type":"function","function":{"name":"a","arguments":"{}"}},
            {"id":"","type":"function","function":{"name":"b","arguments":"{}"}}
        ]"""

        val completed = tracker.consume(parsed("", toolCalls = calls)).completedToolCalls

        assertEquals(2, completed.size)
        val ids = completed.map { it.id }.toSet()
        assertEquals("both calls must get distinct generated ids", 2, ids.size)
        assertEquals(setOf("a", "b"), completed.map { it.name }.toSet())
    }

    // Defect 3: a re-parse that shrinks the content (or otherwise diverges from what was
    // already emitted) must reset the channel rather than either duplicating the old
    // text or, worse, freezing and silently dropping everything that follows.
    @Test
    fun `a shrinking then regrowing content delivers exactly the final text without duplication`() {
        val tracker = ChatDeltaTracker()
        val buffer = DeltaBuffer()
        buffer.apply(tracker.consume(parsed("Hello world")))
        buffer.apply(tracker.consume(parsed("Hello")))
        buffer.apply(tracker.consume(parsed("Hello there")))

        assertEquals("Hello there", buffer.text)
    }

    // A non-extending parse must reset and still deliver the new content in full, not
    // just avoid duplicating the old content. A watermark that freezes instead of
    // resetting would pass a "no duplication" check while silently losing everything
    // generated after the divergence, which is a worse failure than the duplication.
    @Test
    fun `content that diverges instead of extending resets and still delivers the full new value`() {
        val tracker = ChatDeltaTracker()
        val buffer = DeltaBuffer()
        buffer.apply(tracker.consume(parsed("abc")))
        buffer.apply(tracker.consume(parsed("xyz")))
        buffer.apply(tracker.consume(parsed("xyzdef")))

        assertEquals("xyzdef", buffer.text)
    }

    // A reasoning model reports its <think> block as content until the closing tag
    // arrives, at which point content is reclassified as reasoning and content restarts
    // from the real answer. The text channel must reset without corrupting reasoning.
    @Test
    fun `reasoning reclassification resets content without corrupting reasoning`() {
        val tracker = ChatDeltaTracker()
        val buffer = DeltaBuffer()
        buffer.apply(tracker.consume(parsed(content = "abc")))
        buffer.apply(tracker.consume(parsed(content = "", reasoning = "abc")))
        buffer.apply(tracker.consume(parsed(content = "xyz", reasoning = "abc")))

        assertEquals("xyz", buffer.text)
        assertEquals("abc", buffer.reasoning)
    }

    @Test
    fun `a pure extension never sets a reset flag`() {
        val tracker = ChatDeltaTracker()
        tracker.consume(parsed(content = "Hel", reasoning = "thinking"))
        val delta = tracker.consume(parsed(content = "Hello", reasoning = "thinking more"))

        assertFalse(delta.textReset)
        assertFalse(delta.reasoningReset)
    }

    // Ruling 2: generation can be cut off mid-tool-call (e.g. by max_tokens). A call
    // whose arguments never became valid JSON must not be emitted while streaming, but
    // must be flushed with its raw arguments on the final, isPartial = false parse
    // rather than silently dropped.
    @Test
    fun `a call whose arguments never complete is withheld while streaming and flushed on the final parse`() {
        val tracker = ChatDeltaTracker()
        val truncated = """[{"id":"c1","type":"function",
            "function":{"name":"write","arguments":"{\"text\":\"cut off"}}]"""

        val whileStreaming = tracker.consume(parsed("", toolCalls = truncated))
        assertTrue(
            "incomplete arguments must not be emitted while still partial",
            whileStreaming.completedToolCalls.isEmpty(),
        )

        val flushed = tracker.consume(parsed("", toolCalls = truncated), isPartial = false).completedToolCalls
        assertEquals(1, flushed.size)
        assertEquals("c1", flushed[0].id)
        assertEquals("""{"text":"cut off""", flushed[0].arguments)
    }

    @Test
    fun `a zero-argument call with blank arguments is flushed as empty object on the final parse`() {
        val tracker = ChatDeltaTracker()
        val blank = """[{"id":"c1","type":"function","function":{"name":"get_time","arguments":""}}]"""

        val partial = tracker.consume(parsed("", toolCalls = blank), isPartial = true)
        assertTrue("while streaming, wait for arguments to settle", partial.completedToolCalls.isEmpty())

        val flushed = tracker.consume(parsed("", toolCalls = blank), isPartial = false).completedToolCalls
        assertEquals(1, flushed.size)
        assertEquals("get_time", flushed[0].name)
        assertEquals("{}", flushed[0].arguments)
    }

    @Test
    fun `malformed json returns an empty delta instead of throwing`() {
        val tracker = ChatDeltaTracker()
        val delta = tracker.consume("{not-json")
        assertEquals("", delta.textDelta)
        assertEquals("", delta.reasoningDelta)
        assertTrue(delta.completedToolCalls.isEmpty())
    }

    @Test
    fun `generated call id avoids colliding with an explicit id in the same parse`() {
        val tracker = ChatDeltaTracker()
        val calls = """[
            {"id":"","type":"function","function":{"name":"blank","arguments":"{}"}},
            {"id":"call_0","type":"function","function":{"name":"explicit","arguments":"{}"}}
        ]"""
        val completed = tracker.consume(parsed("", toolCalls = calls)).completedToolCalls
        assertEquals(2, completed.size)
        assertEquals(2, completed.map { it.id }.toSet().size)
        assertEquals(setOf("blank", "explicit"), completed.map { it.name }.toSet())
    }

    private fun call(id: String?, name: String, arguments: String) =
        """{${id?.let { "\"id\":\"$it\"," }.orEmpty()}"type":"function",
            "function":{"name":"$name","arguments":"${arguments.replace("\"", "\\\"")}"}}"""

    @Test
    fun `a call without an id is emitted once across repeated parses`() {
        for (id in listOf(null, "")) {
            val tracker = ChatDeltaTracker()
            val calls = "[${call(id, "send", """{"to":"a"}""")}]"
            val emitted = listOf(true, true, false).flatMap { partial ->
                tracker.consume(parsed("", toolCalls = calls), isPartial = partial).completedToolCalls
            }
            assertEquals(listOf("call_0"), emitted.map { it.id })
        }
    }

    @Test
    fun `identical calls at different positions are both emitted`() {
        val tracker = ChatDeltaTracker()
        val one = call(null, "send", """{"to":"a"}""")
        val emitted = tracker.consume(parsed("", toolCalls = "[$one]")).completedToolCalls +
            tracker.consume(parsed("", toolCalls = "[$one,$one]")).completedToolCalls +
            tracker.consume(parsed("", toolCalls = "[$one,$one]"), isPartial = false).completedToolCalls
        assertEquals(listOf("call_0", "call_1"), emitted.map { it.id })
    }

    @Test
    fun `a call without an id that completes only on the final parse is emitted once`() {
        val tracker = ChatDeltaTracker()
        assertTrue(
            tracker.consume(parsed("", toolCalls = "[${call(null, "send", """{"to":""")}]"))
                .completedToolCalls.isEmpty()
        )
        val done = tracker.consume(
            parsed("", toolCalls = "[${call(null, "send", """{"to":"a"}""")}]"), isPartial = false,
        ).completedToolCalls
        assertEquals(listOf("""{"to":"a"}"""), done.map { it.arguments })
    }

    @Test
    fun `a generated id avoids ids from earlier requests`() {
        val tracker = ChatDeltaTracker(reservedCallIds = setOf("call_0", "call_0_1"))
        val emitted = tracker.consume(parsed("", toolCalls = "[${call(null, "send", "{}")}]")).completedToolCalls
        assertEquals(listOf("call_0_2"), emitted.map { it.id })
    }

    @Test
    fun `an explicit id equal to an already generated one does not drop the later call`() {
        val tracker = ChatDeltaTracker()
        val first = call(null, "a", "{}")
        val emitted = tracker.consume(parsed("", toolCalls = "[$first]")).completedToolCalls +
            tracker.consume(parsed("", toolCalls = "[$first,${call("call_0", "b", "{}")}]"), isPartial = false)
                .completedToolCalls
        assertEquals(listOf("a", "b"), emitted.map { it.name })
        assertEquals(2, emitted.map { it.id }.toSet().size)
    }

    @Test
    fun `a call already emitted while streaming is not re-emitted on the final parse`() {
        val tracker = ChatDeltaTracker()
        val call = """[{"id":"c1","type":"function",
            "function":{"name":"get_time","arguments":"{}"}}]"""

        val whileStreaming = tracker.consume(parsed("", toolCalls = call)).completedToolCalls
        assertEquals(1, whileStreaming.size)

        val final = tracker.consume(parsed("", toolCalls = call), isPartial = false).completedToolCalls
        assertTrue("a call already emitted must not be re-emitted on the final parse", final.isEmpty())
    }
}
