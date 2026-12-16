package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createConversationHistoryToolWithLoader
import me.rerere.rikkahub.data.bot.BotPrompts
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

/**
 * Cross-layer regression suite covering:
 * - P0-01: MicroCompact NEVER mutates or overwrites authoritative persisted Room message nodes.
 * - Unified `conversation_history` tool recalling BOTH micro-compacted original DB tool records
 *   (`mc:<nodeId>:<toolCallId>` + slicing) AND pre-full-compaction history (`mode="compacted"`),
 *   while strictly blocking cross-conversation SCRATCHPAD access (P0-04).
 * - P0-02: Pending-only shadow compaction rows (`summary=""`, `pendingSummary="..."`) never blank
 *   out the live prompt before 78% atomic swap.
 * - Perf #3: Categorized memory prompt respects hard 4,500-char ceiling prioritizing pinned notes,
 *   and `MemoryRepository.currentVersion()` bumps on every mutation.
 */
class MicroCompactAndHistoryRecallTest {

    @Test
    fun `P0-01 MicroCompact plus mergeGeneratedMessages leaves original tool payload and reasoning 100 percent intact`() {
        val originalPayload = "ORIGINAL_SECRET_LINE_" + "a".repeat(2_200) + "_END_MARKER"
        val originalReasoning = "Deep chain of thought that must stay persisted in DB"
        val nodes = mutableListOf<MessageNode>()
        nodes += MessageNode.of(UIMessage.user("inspect logs"))
        nodes += MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning(originalReasoning),
                    UIMessagePart.Tool(
                        toolCallId = "tc_logs_01",
                        toolName = "workspace_read",
                        input = """{"path":"/workspace/app.log"}""",
                        output = listOf(UIMessagePart.Text(originalPayload)),
                    ),
                    UIMessagePart.Text("Inspected app.log."),
                ),
            ),
        )
        for (i in 1..6) {
            nodes += MessageNode.of(UIMessage.user("follow up $i"))
            nodes += MessageNode.of(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "tc_recent_$i",
                            toolName = "workspace_read",
                            input = """{"path":"/workspace/f$i.txt"}""",
                            output = listOf(UIMessagePart.Text("y".repeat(2_000))),
                        ),
                    ),
                ),
            )
        }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val baseView = ContextCompactionView.build(conversation, compaction = null)
        val mc = MicroCompact.apply(
            nodes = nodes,
            view = baseView,
            contextLength = 4_000,
            existingWatermarkNodeId = null,
        )
        assertTrue("Expected at least 1 pruned tool", mc.prunedToolCount > 0)
        assertTrue("Expected modifiedMessageIds to include pruned assistant message", nodes[1].currentMessage.id in mc.modifiedMessageIds)

        val requestView = baseView.copy(
            messages = mc.messages,
            microCompactedMessageIds = mc.modifiedMessageIds,
        )
        // Simulate GenerationLoop returning the micro-compacted request messages + a new assistant reply
        val generated = requestView.messages + UIMessage.assistant("New reply after microcompact")
        val merged = ContextCompactionView.mergeGeneratedMessages(
            conversation = conversation,
            view = requestView,
            generatedMessages = generated,
        )

        // Authoritative message node 1 MUST still contain the full 2,200+ char payload and original reasoning!
        val persistedAssistant = merged.messageNodes[1].currentMessage
        assertTrue(persistedAssistant.parts.any { it is UIMessagePart.Reasoning && it.reasoning == originalReasoning })
        val persistedTool = persistedAssistant.parts.filterIsInstance<UIMessagePart.Tool>().single()
        val persistedText = (persistedTool.output.single() as UIMessagePart.Text).text
        assertEquals(originalPayload, persistedText)
        // New reply was appended cleanly at the end.
        assertEquals("New reply after microcompact", merged.messageNodes.last().currentMessage.toText())
    }

    @Test
    fun `unified conversation_history recalls micro-compacted original records AND pre-compaction messages while blocking scratchpads`() = runBlocking {
        val fullPayload = "BEGIN_HEADER:" + "0123456789".repeat(250) + ":END_FOOTER"
        val nodes = mutableListOf<MessageNode>()
        nodes += MessageNode.of(UIMessage.user("early alpha requirement about billing"))
        nodes += MessageNode.of(UIMessage.assistant("acknowledged billing requirement"))
        nodes += MessageNode.of(UIMessage.user("read huge output"))
        nodes += MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "tc_big_99",
                        toolName = "workspace_read",
                        input = """{"path":"/workspace/huge.json"}""",
                        output = listOf(UIMessagePart.Text(fullPayload)),
                    ),
                    UIMessagePart.Text("Read huge.json."),
                ),
            ),
        )
        for (i in 1..5) {
            nodes += MessageNode.of(UIMessage.user("tail turn $i"))
            nodes += MessageNode.of(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "tc_tail_$i",
                            toolName = "workspace_read",
                            input = """{"path":"/workspace/t$i.txt"}""",
                            output = listOf(UIMessagePart.Text("z".repeat(2_000))),
                        ),
                    ),
                ),
            )
        }

        val mainConv = Conversation(assistantId = Uuid.random(), title = "Main Bot", messageNodes = nodes)
        val scratchpadConv = Conversation(
            assistantId = mainConv.assistantId,
            title = "Private Scratchpad",
            messageNodes = listOf(MessageNode.of(UIMessage.user("secret scratchpad note"))),
        )
        val activeCompaction = ConversationCompaction(
            conversationId = mainConv.id,
            summary = "Earlier discussion covered billing.",
            tailStartNodeId = nodes[2].id,
            sourceEndNodeId = nodes[1].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 500,
            createdAt = Instant.now(),
        )

        // Run MicroCompact to produce the real recall ID inside the stub
        val compactedView = ContextCompactionView.build(mainConv, activeCompaction)
        val mc = MicroCompact.apply(
            nodes = nodes,
            view = compactedView,
            contextLength = 3_500,
            existingWatermarkNodeId = null,
        )
        val expectedRecordId = MicroCompact.buildMicroCompactRecordId(nodes[3].id, "tc_big_99")
        val prunedStub = mc.messages[2].parts.filterIsInstance<UIMessagePart.Tool>().single()
            .output.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue("Stub must embed recall record ID: $prunedStub", prunedStub.contains(expectedRecordId))

        val convMap = mapOf(mainConv.id to mainConv, scratchpadConv.id to scratchpadConv)
        val compMap = mapOf(mainConv.id to activeCompaction)
        val historyTool = createConversationHistoryToolWithLoader(
            loadConversation = { id -> convMap[id] },
            loadCompaction = { id -> compMap[id] },
            currentConversationId = mainConv.id,
            excludedConversationIdsProvider = { setOf(scratchpadConv.id) },
            allowOtherConversations = true,
        )

        // 1. Recall exact original MicroCompacted tool output (with slicing)
        val slice1Text = historyTool.execute(buildJsonObject {
            put("record_id", expectedRecordId)
            put("offset_chars", 0)
            put("max_chars", 300)
        }).filterIsInstance<UIMessagePart.Text>().single().text
        val slice1 = Json.parseToJsonElement(slice1Text).jsonObject
        assertEquals("ok", slice1["status"]?.jsonPrimitive?.content)
        assertEquals("microcompact_record", slice1["mode"]?.jsonPrimitive?.content)
        assertEquals(fullPayload.length, slice1["total_chars"]?.jsonPrimitive?.content?.toInt())
        assertEquals("true", slice1["has_more"]?.jsonPrimitive?.content)
        assertEquals(fullPayload.substring(0, 300), slice1["output"]?.jsonPrimitive?.content)

        // Second page retrieves the rest including END_FOOTER
        val slice2Text = historyTool.execute(buildJsonObject {
            put("record_id", expectedRecordId)
            put("offset_chars", 300)
            put("max_chars", 4_000)
        }).filterIsInstance<UIMessagePart.Text>().single().text
        val slice2 = Json.parseToJsonElement(slice2Text).jsonObject
        assertEquals("false", slice2["has_more"]?.jsonPrimitive?.content)
        assertEquals(fullPayload.substring(300), slice2["output"]?.jsonPrimitive?.content)

        // 2. Recall pre-full-compaction original messages using the SAME unified tool
        val compactedText = historyTool.execute(buildJsonObject {
            put("mode", "compacted")
            put("query", "billing")
        }).filterIsInstance<UIMessagePart.Text>().single().text
        val compactedJson = Json.parseToJsonElement(compactedText).jsonObject
        assertEquals("ok", compactedJson["status"]?.jsonPrimitive?.content)
        val items = compactedJson["messages"]!!.jsonArray
        assertEquals(2, items.size)
        assertTrue(items[0].jsonObject["content"]!!.jsonPrimitive.content.contains("early alpha requirement"))

        // 3. P0-04: Attempt to read excluded SCRATCHPAD must be denied
        val deniedText = historyTool.execute(buildJsonObject {
            put("mode", "recent")
            put("conversation_id", scratchpadConv.id.toString())
        }).filterIsInstance<UIMessagePart.Text>().single().text
        val deniedJson = Json.parseToJsonElement(deniedText).jsonObject
        assertEquals("access_denied_scratchpad", deniedJson["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `P0-02 pending-only shadow compaction keeps all raw messages intact until atomic 78 percent swap`() {
        val nodes = (0 until 12).map { i -> MessageNode.of(UIMessage.user("message-$i")) }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)

        // First shadow compaction before 78%: summary is blank, only pendingSummary is populated.
        val pendingOnly = ConversationCompaction(
            conversationId = conversation.id,
            summary = "",
            tailStartNodeId = null,
            sourceEndNodeId = nodes[0].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 0,
            createdAt = Instant.now(),
            pendingSummary = "Shadow checkpoint covering 0..5",
            pendingSourceEndNodeId = nodes[5].id,
            pendingTailStartNodeId = nodes[6].id,
            pendingSourceTokenEstimate = 3_000,
        )

        assertFalse(pendingOnly.hasActiveSummary)
        assertTrue(pendingOnly.hasPendingSummary)

        val view = ContextCompactionView.build(conversation, pendingOnly)
        assertFalse(view.hasActiveSummary)
        // Must retain ALL 12 raw messages (NOT collapse into an empty summary message!).
        assertEquals(12, view.messages.size)
        assertEquals("message-0", view.messages.first().toText())
        assertEquals("message-11", view.messages.last().toText())

        // Atomic swap at 78% promotes pendingSummary -> active summary.
        val promoted = ShadowCompactor.tryAtomicSwap(
            conversation = conversation,
            compaction = pendingOnly,
            estimatedTokens = 8_000,
            contextLength = 10_000,
            summaryModelId = pendingOnly.summaryModelId,
            config = ShadowCompactionConfig(swapTriggerPercent = 78),
        )
        assertNotNull(promoted)
        assertTrue(promoted!!.hasActiveSummary)
        assertFalse(promoted.hasPendingSummary)
        val swappedView = ContextCompactionView.build(conversation, promoted)
        assertTrue(swappedView.hasActiveSummary)
        assertTrue(swappedView.messages.first().toText().startsWith("Shadow checkpoint covering 0..5"))
        assertEquals("message-6", swappedView.messages[1].toText())
    }

    @Test
    fun `Perf3 memory prompt enforces 4500 char budget prioritizing pinned notes and MemoryRepository bumps version`() = runBlocking {
        val pinned = AssistantMemory(id = 1, content = "PINNED_CRITICAL_RULE", category = "preferences", pinned = true)
        val manyUnpinned = (2..60).map { i ->
            AssistantMemory(id = i, content = "Note #$i " + "x".repeat(160), category = "projects", pinned = false)
        }
        val prompt = BotPrompts.buildCategorizedMemoryPrompt(manyUnpinned + pinned)
        assertTrue("Pinned note must survive budget truncation", prompt.contains("PINNED_CRITICAL_RULE"))
        assertTrue("Memory prompt must stay within budget cap (<= 4600 chars), actual=${prompt.length}", prompt.length <= 4_600)

        val repo = MemoryRepository(InMemoryDao())
        val v0 = repo.currentVersion()
        val added = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "hello")
        val v1 = repo.currentVersion()
        assertTrue(v1 > v0)
        repo.updateContent(added.id, "hello updated")
        val v2 = repo.currentVersion()
        assertTrue(v2 > v1)
        repo.deleteMemory(added.id)
        val v3 = repo.currentVersion()
        assertTrue(v3 > v2)
    }

    private class InMemoryDao : MemoryDAO {
        private val idGen = AtomicInteger(0)
        private val rows = ConcurrentHashMap<Int, MemoryEntity>()
        private val flow = MutableStateFlow<List<MemoryEntity>>(emptyList())
        override fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<MemoryEntity>> = flow
        override suspend fun getMemoriesOfAssistant(assistantId: String): List<MemoryEntity> = rows.values.toList()
        override fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = flow
        override suspend fun getAllMemories(): List<MemoryEntity> = rows.values.toList()
        override suspend fun getMemoryById(id: Int): MemoryEntity? = rows[id]
        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val id = idGen.incrementAndGet()
            rows[id] = memory.copy(id = id)
            return id.toLong()
        }
        override suspend fun updateMemory(memory: MemoryEntity) { rows[memory.id] = memory }
        override suspend fun deleteMemory(id: Int) { rows.remove(id) }
        override suspend fun deleteMemoriesOfAssistant(assistantId: String) { rows.clear() }
    }
}
