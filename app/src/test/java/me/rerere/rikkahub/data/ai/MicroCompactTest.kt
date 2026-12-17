package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.tools.buildMemoryRecallTool
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

class MicroCompactTest {
    @Test
    fun `guardRunawayTaskReport leaves reports at or under 40k chars completely untouched`() {
        val report39k = "A".repeat(39_000)
        val (out39k, truncated39k) = MicroCompact.guardRunawayTaskReport(
            rawReport = report39k,
            dumpFilePath = "/tmp/report39k.txt",
        )
        assertFalse(truncated39k)
        assertEquals(report39k, out39k)

        val reportExact40k = "B".repeat(MicroCompact.TASK_REPORT_RUNAWAY_GUARD_CHARS)
        val (out40k, truncated40k) = MicroCompact.guardRunawayTaskReport(
            rawReport = reportExact40k,
            dumpFilePath = "/tmp/report40k.txt",
        )
        assertFalse(truncated40k)
        assertEquals(reportExact40k, out40k)
    }

    @Test
    fun `guardRunawayTaskReport truncates 45k report to head plus tail plus dump pointer`() {
        val headMarker = "HEAD_START_" + "h".repeat(5_989)
        val middle = "m".repeat(37_000)
        val tailMarker = "t".repeat(1_990) + "_TAIL_END!"
        val raw = headMarker + middle + tailMarker
        assertEquals(45_000, raw.length)

        val dumpPath = "/workspace/artifacts/task-99-report.txt"
        val (guarded, truncated) = MicroCompact.guardRunawayTaskReport(raw, dumpPath)

        assertTrue(truncated)
        assertTrue(guarded.startsWith(headMarker))
        assertTrue(guarded.endsWith(tailMarker))
        assertTrue(guarded.contains(dumpPath))
        assertTrue(guarded.length < 9_000)
    }

    @Test
    fun `pressure and watermark preserve all non-tool messages including historical reasoning`() {
        val oldAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("deep internal thoughts from earlier turn"),
                UIMessagePart.Text("old visible answer"),
            ),
        )
        val midUser = UIMessage.user("follow up")
        val recentAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("recent internal thoughts"),
                UIMessagePart.Text("recent visible answer"),
            ),
        )
        val latestUser = UIMessage.user("latest prompt")
        val messages = listOf(UIMessage.user("first"), oldAssistant, midUser, recentAssistant, latestUser)

        val nodes = messages.map { MessageNode.of(it) }
        val view = CompactedMessageView(messages, null, 0)
        for (watermark in listOf(null, nodes[2].id)) {
            val result = MicroCompact.apply(nodes, view, 1, watermark, MicroCompactConfig(keepRecentMessages = 0))
            assertSame(messages, result.messages)
            assertTrue(result.modifiedMessageIds.isEmpty())
            assertEquals(0, result.savedTokensEstimate)
        }
    }

    @Test
    fun `DeepSeek tool requests contain every reasoning field even above watermark`() {
        val messages = (0 until 6).flatMap { i ->
            listOf(UIMessage.user("sample $i"), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Reasoning("marker-$i"), UIMessagePart.Text("answer $i"),
            )))
        } + UIMessage.user("next")
        val nodes = messages.map { MessageNode.of(it) }
        val compact = MicroCompact.apply(nodes, CompactedMessageView(messages, null, 0), 1, nodes[5].id)
        val model = Model(modelId = "deepseek-flash", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            supportedReasoningLevels = listOf(ReasoningLevel.HIGH))
        val params = TextGenerationParams(model = model, reasoningLevel = ReasoningLevel.HIGH,
            tools = listOf(buildMemoryRecallTool { emptyList() }))
        val provider = ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com", includeHistoryReasoning = false)
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val builder = api.javaClass.getDeclaredMethod("buildChatCompletionRequest", List::class.java,
            TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType)
        builder.isAccessible = true
        val json = builder.invoke(api, compact.messages, params, provider, false) as JsonObject
        assertTrue("tools" in json)
        assertEquals((0 until 6).map { "marker-$it" }, json.getValue("messages").jsonArray
            .mapNotNull { it.jsonObject["reasoning_content"]?.jsonPrimitive?.content })
    }

    @Test
    fun `repeated outputs only change tool output and preserve reasoning and arguments`() {
        val original = buildVerboseToolConversationNodes(10, 900).map { node ->
            val msg = node.currentMessage
            if (msg.role != MessageRole.ASSISTANT) node else MessageNode.of(msg.copy(
                parts = listOf(UIMessagePart.Reasoning("r".repeat(2000))) + msg.parts,
            ))
        }
        val view = CompactedMessageView(original.map { it.currentMessage }, null, 0)
        val result = MicroCompact.apply(original, view, 1, null)
        assertTrue(result.prunedToolCount > 0)
        assertEquals(view.messages.take(4), result.messages.take(4))
        result.messages.forEachIndexed { index, msg ->
            val old = view.messages[index]
            val restored = msg.parts.mapIndexed { i, p ->
                if (p is UIMessagePart.Tool) p.copy(output = (old.parts[i] as UIMessagePart.Tool).output) else p
            }
            assertEquals(old, msg.copy(parts = restored))
        }
    }

    @Test
    fun `epoch watermark stays fixed below advance gap guaranteeing byte identical prefix`() {
        // 16 initial messages: 8 turns, each assistant turn has 1 verbose tool call (600 tokens).
        val initialNodes = buildVerboseToolConversationNodes(turnCount = 8, outputChars = 1_800)
        val conversation1 = Conversation(assistantId = Uuid.random(), messageNodes = initialNodes)
        val view1 = ContextCompactionView.build(conversation1, compaction = null)

        val config = MicroCompactConfig(
            triggerPercent = 50,
            keepRecentMessages = 6,
            keepRecentToolCalls = 4,
            minPruneToolOutputTokens = 400,
            epochAdvanceMinMessages = 8,
        )

        // Context length 5_000 -> 50% trigger is 2_500 tokens, so every turn stays above trigger
        // and proves epochAdvanceMinMessages = 8 alone holds the watermark fixed between epochs.
        val first = MicroCompact.apply(
            nodes = initialNodes,
            view = view1,
            contextLength = 5_000,
            existingWatermarkNodeId = null,
            config = config,
        )

        assertTrue(first.watermarkAdvanced)
        assertNotNull(first.watermarkNodeId)
        assertTrue(first.prunedToolCount > 0)
        assertTrue(first.savedTokensEstimate > 0)

        // Subsequent turns adding 2 and 6 messages (still below epochAdvanceMinMessages = 8).
        val turn2Nodes = initialNodes + buildVerboseToolTurnNodes(turnIndex = 8, outputChars = 1_800)
        val conversation2 = conversation1.copy(messageNodes = turn2Nodes)
        val view2 = ContextCompactionView.build(conversation2, compaction = null)

        val second = MicroCompact.apply(
            nodes = turn2Nodes,
            view = view2,
            contextLength = 5_000,
            existingWatermarkNodeId = first.watermarkNodeId,
            config = config,
        )

        assertFalse(second.watermarkAdvanced)
        assertEquals(first.watermarkNodeId, second.watermarkNodeId)
        assertEquals(first.prunedToolCount, second.prunedToolCount)

        val watermarkIndex = initialNodes.indexOfFirst { it.id == first.watermarkNodeId }
        assertTrue(watermarkIndex >= 0)
        // Exact byte-identical prefix up to and including the watermark (and all original turns).
        assertEquals(
            first.messages.subList(0, watermarkIndex + 1),
            second.messages.subList(0, watermarkIndex + 1),
        )
        assertEquals(first.messages, second.messages.take(first.messages.size))

        // Even at +6 messages (still < 8), watermark stays frozen and prefix stays byte-identical.
        val turn4Nodes = initialNodes + (8 until 11).flatMap { idx ->
            buildVerboseToolTurnNodes(turnIndex = idx, outputChars = 1_800)
        }
        val conversation4 = conversation1.copy(messageNodes = turn4Nodes)
        val view4 = ContextCompactionView.build(conversation4, compaction = null)
        val fourth = MicroCompact.apply(
            nodes = turn4Nodes,
            view = view4,
            contextLength = 5_000,
            existingWatermarkNodeId = second.watermarkNodeId,
            config = config,
        )
        assertFalse(fourth.watermarkAdvanced)
        assertEquals(first.watermarkNodeId, fourth.watermarkNodeId)
        assertEquals(first.messages, fourth.messages.take(first.messages.size))

        // Original DB nodes must remain completely unmutated.
        val firstAssistantTool = initialNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals(1_800, (firstAssistantTool.output.single() as UIMessagePart.Text).text.length)

        // Adding 8 new messages past the watermark advances the epoch cleanly.
        val turn5Nodes = initialNodes + (8 until 12).flatMap { idx ->
            buildVerboseToolTurnNodes(turnIndex = idx, outputChars = 1_800)
        }
        val conversation5 = conversation1.copy(messageNodes = turn5Nodes)
        val view5 = ContextCompactionView.build(conversation5, compaction = null)

        val advanced = MicroCompact.apply(
            nodes = turn5Nodes,
            view = view5,
            contextLength = 5_000,
            existingWatermarkNodeId = fourth.watermarkNodeId,
            config = config,
        )

        assertTrue(advanced.watermarkAdvanced)
        assertTrue(advanced.watermarkNodeId != fourth.watermarkNodeId)
        assertTrue(advanced.prunedToolCount > fourth.prunedToolCount)
    }

    @Test
    fun `verbose tool outputs over 400 tokens become deterministic stubs while recent tool calls stay untouched`() {
        val nodes = mutableListOf<MessageNode>()
        // Old turn 0: verbose read_file (>400 tokens) with JSON args -> MUST be pruned.
        nodes += MessageNode.of(UIMessage.user("inspect main file"))
        val verbosePayload = "{\"status\":\"ok\",\"content\":\"" + "x".repeat(2_400) + "\"}"
        nodes += MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-verbose-old",
                        toolName = "read_file",
                        input = """{"path":"/workspace/src/Main.kt","api_key":"super-secret","action":"read"}""",
                        output = listOf(UIMessagePart.Text(verbosePayload)),
                    ),
                    UIMessagePart.Text("Read Main.kt."),
                ),
            ),
        )
        // Old turn 1: small tool (<400 tokens) -> MUST NOT be pruned.
        nodes += MessageNode.of(UIMessage.user("check small file"))
        nodes += MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-small-old",
                        toolName = "read_file",
                        input = """{"path":"/workspace/README.md"}""",
                        output = listOf(UIMessagePart.Text("short output under 400 tokens")),
                    ),
                ),
            ),
        )
        // Old turn 2: display-only compaction card -> MUST NOT be pruned even if huge.
        val dummyCompaction = ConversationCompaction(
            conversationId = Uuid.random(),
            summary = "y".repeat(3_000),
            tailStartNodeId = null,
            sourceEndNodeId = nodes.first().id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 1_000,
            createdAt = Instant.now(),
        )
        val displayCard = ContextCompactionPresentation.createTool(dummyCompaction)
        nodes += MessageNode.of(UIMessage.user("continue"))
        nodes += MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(displayCard, UIMessagePart.Text("continuing")),
            ),
        )
        // Recent 4 turns with 4 verbose tool calls (protected by keepRecentToolCalls = 4 and keepRecentMessages = 6).
        for (idx in 1..4) {
            nodes += MessageNode.of(UIMessage.user("recent request $idx"))
            nodes += MessageNode.of(
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Tool(
                            toolCallId = "call-recent-$idx",
                            toolName = "search_code",
                            input = """{"query":"symbol_$idx"}""",
                            output = listOf(UIMessagePart.Text("z".repeat(2_400))),
                        ),
                    ),
                ),
            )
        }

        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val view = ContextCompactionView.build(conversation, compaction = null)

        val result = MicroCompact.apply(
            nodes = nodes,
            view = view,
            contextLength = 4_000,
            existingWatermarkNodeId = null,
            config = MicroCompactConfig(
                triggerPercent = 50,
                keepRecentMessages = 6,
                keepRecentToolCalls = 4,
                minPruneToolOutputTokens = 400,
                epochAdvanceMinMessages = 8,
            ),
        )

        assertTrue(result.watermarkAdvanced)
        assertEquals(1, result.prunedToolCount)
        assertTrue(result.savedTokensEstimate >= 700)

        // Old verbose tool was replaced with deterministic stub containing tool name, key args, and status.
        val prunedTool = result.messages[1].parts.filterIsInstance<UIMessagePart.Tool>().single()
        val stubText = (prunedTool.output.single() as UIMessagePart.Text).text
        assertTrue(stubText.startsWith("[MicroCompacted: pruned "))
        assertTrue(stubText.contains("tool=read_file("))
        assertTrue(stubText.contains("path=/workspace/src/Main.kt"))
        assertTrue(stubText.contains("action=read"))
        assertFalse(stubText.contains("super-secret"))
        assertTrue(stubText.contains("status=ok"))
        assertTrue(stubText.contains("ref=\"mc:"))
        assertTrue(stubText.contains("conversation_history(record_id=\"mc:"))

        // Old small tool (<400 tokens) was left untouched.
        val smallTool = result.messages[3].parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("short output under 400 tokens", (smallTool.output.single() as UIMessagePart.Text).text)

        // All 4 recent tool calls stayed completely untouched.
        val recentToolOutputs = result.messages
            .drop(6)
            .flatMap { it.parts }
            .filterIsInstance<UIMessagePart.Tool>()
            .map { (it.output.single() as UIMessagePart.Text).text }
        assertEquals(4, recentToolOutputs.size)
        assertTrue(recentToolOutputs.all { it == "z".repeat(2_400) })
    }

    @Test
    fun `extractCompactArgsPreview respects 120 char ceiling and redacts secrets`() {
        val longPath = "/workspace/" + "segment/".repeat(30) + "file.kt"
        val preview = MicroCompact.extractCompactArgsPreview(
            """{"path":"$longPath","token":"secret-abc","task_id":"task-42"}""",
        )

        assertTrue(preview.length <= 120)
        assertTrue(preview.contains("task_id=task-42"))
        assertTrue(preview.contains("path=/workspace/"))
        assertFalse(preview.contains("secret-abc"))
    }

    @Test
    fun `apply works cleanly on a compacted view with synthetic summary prefix`() {
        val nodes = buildVerboseToolConversationNodes(turnCount = 10, outputChars = 1_800)
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val compaction = ConversationCompaction(
            conversationId = conversation.id,
            summary = "Summary of turns 0 and 1",
            tailStartNodeId = nodes[4].id,
            sourceEndNodeId = nodes[3].id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 2_000,
            createdAt = Instant.now(),
        )
        val view = ContextCompactionView.build(conversation, compaction)

        val result = MicroCompact.apply(
            nodes = nodes,
            view = view,
            contextLength = 6_000,
            existingWatermarkNodeId = nodes[1].id, // Stale watermark inside already-compacted prefix
        )

        assertTrue(result.watermarkAdvanced)
        assertNotNull(result.watermarkNodeId)
        val newWatermarkIndex = nodes.indexOfFirst { it.id == result.watermarkNodeId }
        assertTrue(newWatermarkIndex >= view.rawTailStartIndex)
        // Index 0 synthetic summary must stay completely intact (plus recall hint footer).
        assertTrue(result.messages.first().toText().startsWith("Summary of turns 0 and 1"))
        assertTrue(result.prunedToolCount > 0)
    }

    @Test
    fun `apply below trigger threshold preserves reasoning and does not advance watermark`() {
        val nodes = mutableListOf<MessageNode>()
        nodes += MessageNode.of(UIMessage.user("q0"))
        nodes += MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning("r".repeat(600)),
                    UIMessagePart.Text("a0"),
                ),
            ),
        )
        for (idx in 1..6) {
            nodes += MessageNode.of(UIMessage.user("q$idx"))
        }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val view = ContextCompactionView.build(conversation, compaction = null)

        val result = MicroCompact.apply(
            nodes = nodes,
            view = view,
            contextLength = 100_000,
            existingWatermarkNodeId = null,
        )

        assertNull(result.watermarkNodeId)
        assertFalse(result.watermarkAdvanced)
        assertEquals(0, result.prunedToolCount)
        // Below context pressure trigger, old reasoning stays intact so short chats keep exact prefix cache.
        assertTrue(result.messages[1].parts.any { it is UIMessagePart.Reasoning })
    }

    @Test
    fun `apply never prunes display only context compaction tools even if present in view`() {
        val nodes = mutableListOf<MessageNode>()
        nodes += MessageNode.of(UIMessage.user("start"))
        val cardCompaction = ConversationCompaction(
            conversationId = Uuid.random(),
            summary = "s".repeat(3_000),
            tailStartNodeId = null,
            sourceEndNodeId = nodes.first().id,
            summaryModelId = Uuid.random(),
            isAuto = true,
            sourceTokenEstimate = 1_000,
            createdAt = Instant.now(),
        )
        val displayCard = ContextCompactionPresentation.createTool(cardCompaction)
        nodes += MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(displayCard, UIMessagePart.Text("after compaction")),
            ),
        )
        for (idx in 1..6) {
            nodes += MessageNode.of(UIMessage.user("tail-$idx"))
        }
        val rawViewWithCard = CompactedMessageView(
            messages = nodes.map { it.currentMessage },
            compaction = null,
            rawTailStartIndex = 0,
        )

        val result = MicroCompact.apply(
            nodes = nodes,
            view = rawViewWithCard,
            contextLength = 1_500,
            existingWatermarkNodeId = null,
        )

        assertEquals(0, result.prunedToolCount)
        val keptCard = result.messages[1].parts.filterIsInstance<UIMessagePart.Tool>().single()
        assertEquals("s".repeat(3_000), (keptCard.output.single() as UIMessagePart.Text).text)
    }

    private fun buildVerboseToolConversationNodes(
        turnCount: Int,
        outputChars: Int,
    ): List<MessageNode> = (0 until turnCount).flatMap { turnIndex ->
        buildVerboseToolTurnNodes(turnIndex, outputChars)
    }

    private fun buildVerboseToolTurnNodes(
        turnIndex: Int,
        outputChars: Int,
    ): List<MessageNode> = listOf(
        MessageNode.of(UIMessage.user("turn $turnIndex prompt")),
        MessageNode.of(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-$turnIndex",
                        toolName = "workspace_read",
                        input = """{"path":"/workspace/file_$turnIndex.kt"}""",
                        output = listOf(UIMessagePart.Text("x".repeat(outputChars))),
                    ),
                    UIMessagePart.Text("done turn $turnIndex"),
                ),
            ),
        ),
    )
}
