package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [groupMessageParts] — the pure helper that splits a message's
 * part list into renderable blocks (consecutive Reasoning/Tool parts collapse
 * into a single ThinkingBlock, everything else becomes a ContentBlock).
 */
class GroupMessagePartsTest {

    private fun text(s: String) = UIMessagePart.Text(s)
    private fun reasoning(s: String) = UIMessagePart.Reasoning(reasoning = s)
    private fun tool(id: String) = UIMessagePart.Tool(toolCallId = id, toolName = "t", input = "{}")

    @Test
    fun `collapsing tool transcript preserves the original widget part index`() {
        val parts = listOf(text("before"), tool("t"), text("after"))
        val split = parts.splitAssistantProcess()
        val final = split.finalParts.groupMessageParts(indexOffset = split.processParts.size)
        assertEquals(parts.groupMessageParts().last(), final.single())
        assertEquals(2, (final.single() as MessagePartBlock.ContentBlock).index)
    }

    @Test
    fun `empty list produces no blocks`() {
        assertTrue(emptyList<UIMessagePart>().groupMessageParts().isEmpty())
    }

    @Test
    fun `single text part becomes one content block preserving index`() {
        val result = listOf(text("hello")).groupMessageParts()
        assertEquals(1, result.size)
        val block = result[0] as MessagePartBlock.ContentBlock
        assertEquals(0, block.index)
        assertEquals(text("hello"), block.part)
    }

    @Test
    fun `consecutive reasoning and tool parts collapse into one thinking block`() {
        val result = listOf(
            reasoning("think a"),
            tool("call-1"),
            reasoning("think b"),
        ).groupMessageParts()

        assertEquals(1, result.size)
        val block = result[0] as MessagePartBlock.ThinkingBlock
        assertEquals(3, block.steps.size)
        assertTrue(block.steps[0] is ThinkingStep.ReasoningStep)
        assertTrue(block.steps[1] is ThinkingStep.ToolStep)
        assertTrue(block.steps[2] is ThinkingStep.ReasoningStep)
    }

    @Test
    fun `content part flushes pending thinking steps before it`() {
        val result = listOf(
            reasoning("think"),
            tool("call-1"),
            text("answer"),
        ).groupMessageParts()

        assertEquals(2, result.size)
        val thinking = result[0] as MessagePartBlock.ThinkingBlock
        assertEquals(2, thinking.steps.size)
        val content = result[1] as MessagePartBlock.ContentBlock
        assertEquals(text("answer"), content.part)
        // index is the original position in the source list
        assertEquals(2, content.index)
    }

    @Test
    fun `thinking blocks separated by content do not merge`() {
        val result = listOf(
            reasoning("first"),
            text("middle"),
            reasoning("second"),
        ).groupMessageParts()

        assertEquals(3, result.size)
        assertTrue(result[0] is MessagePartBlock.ThinkingBlock)
        assertTrue(result[1] is MessagePartBlock.ContentBlock)
        assertTrue(result[2] is MessagePartBlock.ThinkingBlock)
        assertEquals(1, (result[0] as MessagePartBlock.ThinkingBlock).steps.size)
        assertEquals(1, (result[2] as MessagePartBlock.ThinkingBlock).steps.size)
    }

    @Test
    fun `content block indices reflect original positions across mixed parts`() {
        val result = listOf(
            text("a"),       // index 0
            reasoning("r"),  // grouped
            text("b"),       // index 2
            text("c"),       // index 3
        ).groupMessageParts()

        assertEquals(4, result.size)
        assertEquals(0, (result[0] as MessagePartBlock.ContentBlock).index)
        assertTrue(result[1] is MessagePartBlock.ThinkingBlock)
        assertEquals(2, (result[2] as MessagePartBlock.ContentBlock).index)
        assertEquals(3, (result[3] as MessagePartBlock.ContentBlock).index)
    }

    @Test
    fun `trailing thinking steps are flushed at end of list`() {
        val result = listOf(
            text("intro"),
            reasoning("tail thought"),
        ).groupMessageParts()

        assertEquals(2, result.size)
        assertTrue(result[0] is MessagePartBlock.ContentBlock)
        assertTrue(result[1] is MessagePartBlock.ThinkingBlock)
    }

    @Test
    fun `splitAssistantProcess separates intermediate reports and process from final answer`() {
        val parts = listOf(
            reasoning("plan"),
            text("Reading files now..."),
            tool("call-1"),
            text("Applying edits..."),
            tool("call-2"),
            reasoning("done"),
            text("Final answer for user"),
        )
        val split = parts.splitAssistantProcess()

        assertEquals(6, split.processParts.size)
        assertEquals(1, split.finalParts.size)
        assertEquals(text("Final answer for user"), split.finalParts.single())
    }

    @Test
    fun `splitAssistantProcess keeps plain text messages uncollapsed`() {
        val parts = listOf(text("Just a normal answer"))
        val split = parts.splitAssistantProcess()

        assertTrue(split.processParts.isEmpty())
        assertEquals(parts, split.finalParts)
    }

    @Test
    fun `formatProcessedDuration formats sub-second, seconds, and minutes cleanly`() {
        assertEquals("0.4s", formatProcessedDuration(400L))
        assertEquals("12.3s", formatProcessedDuration(12_340L))
        assertEquals("1m 5s", formatProcessedDuration(65_000L))
        assertEquals("2m", formatProcessedDuration(120_000L))
    }

    @Test
    fun `batched workspace_read_file splits into independent UI tool steps`() {
        val batchRead = UIMessagePart.Tool(
            toolCallId = "call-read-batch",
            toolName = "workspace_read_file",
            input = """{"paths":["/workspace/file1.md","/workspace/file2.md"]}""",
            output = listOf(
                UIMessagePart.Text(
                    """{"files":[{"path":"/workspace/file1.md","text":"hello 1"},{"path":"/workspace/file2.md","text":"hello 2"}]}"""
                )
            ),
        )
        val blocks = listOf<UIMessagePart>(batchRead).groupMessageParts()
        assertEquals(1, blocks.size)
        val steps = (blocks.single() as MessagePartBlock.ThinkingBlock).steps
        assertEquals(2, steps.size)

        val step1 = (steps[0] as ThinkingStep.ToolStep).tool
        val step2 = (steps[1] as ThinkingStep.ToolStep).tool
        assertEquals("/workspace/file1.md", step1.inputAsJson().jsonObject["path"]?.jsonPrimitive?.content)
        assertEquals("/workspace/file2.md", step2.inputAsJson().jsonObject["path"]?.jsonPrimitive?.content)
        assertTrue((step1.output.single() as UIMessagePart.Text).text.contains("hello 1"))
        assertTrue((step2.output.single() as UIMessagePart.Text).text.contains("hello 2"))
    }

    @Test
    fun `batched workspace_edit_file splits per-file diff metadata and stays unsplit while pending`() {
        val meta = buildJsonObject {
            put("batch_diffs", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("path", "/workspace/a.kt")
                    put("diff", "--- a\n+++ b\n-old1\n+new1")
                })
                add(buildJsonObject {
                    put("index", 1)
                    put("path", "/workspace/b.kt")
                    put("diff", "--- a\n+++ b\n-old2\n+new2")
                })
            })
        }
        val batchEdit = UIMessagePart.Tool(
            toolCallId = "call-edit-batch",
            toolName = "workspace_edit_file",
            input = """{"edits":[{"path":"/workspace/a.kt","old_text":"old1","new_text":"new1"},{"path":"/workspace/b.kt","old_text":"old2","new_text":"new2"}]}""",
            output = listOf(
                UIMessagePart.Text(
                    text = """{"edits":[{"path":"/workspace/a.kt","replacements":1},{"path":"/workspace/b.kt","replacements":1}]}""",
                    metadata = meta,
                )
            ),
        )
        val expanded = batchEdit.expandBatchToolForDisplay()
        assertEquals(2, expanded.size)
        assertEquals("--- a\n+++ b\n-old1\n+new1", expanded[0].output.single().metadataAs<DiffMetadata>()?.diff)
        assertEquals("--- a\n+++ b\n-old2\n+new2", expanded[1].output.single().metadataAs<DiffMetadata>()?.diff)

        // Pending batch edit stays unsplit so one approval bar approves the single toolCallId.
        val pendingEdit = batchEdit.copy(output = emptyList(), approvalState = ToolApprovalState.Pending)
        assertEquals(1, pendingEdit.expandBatchToolForDisplay().size)
    }

    @Test
    fun `batched search_web splits into independent search steps`() {
        val batchSearch = UIMessagePart.Tool(
            toolCallId = "call-search-batch",
            toolName = "search_web",
            input = """{"queries":["kotlin quickjs","opencode codemode"]}""",
            output = listOf(
                UIMessagePart.Text(
                    """{"searches":[{"query":"kotlin quickjs","items":[{"id":"aaa111","title":"QJS","url":"https://a.test"}]},{"query":"opencode codemode","items":[{"id":"bbb222","title":"OC","url":"https://b.test"}]}]}"""
                )
            ),
        )
        val expanded = batchSearch.expandBatchToolForDisplay()
        assertEquals(2, expanded.size)
        assertEquals("kotlin quickjs", expanded[0].inputAsJson().jsonObject["query"]?.jsonPrimitive?.content)
        assertEquals("opencode codemode", expanded[1].inputAsJson().jsonObject["query"]?.jsonPrimitive?.content)
    }
}
