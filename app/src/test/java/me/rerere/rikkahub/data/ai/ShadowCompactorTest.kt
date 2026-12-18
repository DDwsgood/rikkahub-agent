package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

class ShadowCompactorTest {
    @Test
    fun `buildStructuredSessionMemoryPrompt enforces all 5 sections and optional memory candidates`() {
        val prompt = ShadowCompactor.buildStructuredSessionMemoryPrompt(
            existingSummary = "Prior checkpoint summary",
            transcript = "[USER]: Build tier 2 compaction",
            targetTokens = 1_200,
        )

        assertTrue(prompt.contains("1. Active Commitments & Open Todos"))
        assertTrue(prompt.contains("2. Running / Recent Key Task IDs & Outcomes"))
        assertTrue(prompt.contains("3. Explicit User Constraints & Boundaries"))
        assertTrue(prompt.contains("4. Active Entities, Paths & Workspace State"))
        assertTrue(prompt.contains("5. Recent Topic Narrative"))
        assertTrue(prompt.contains("<memory_candidates>"))
        assertTrue(prompt.contains("preferences|routines"))
        assertTrue(prompt.contains("NEVER include what a specific task did"))
        assertTrue(prompt.contains("Prior checkpoint summary"))
        assertTrue(prompt.contains("Build tier 2 compaction"))
    }

    @Test
    fun `parseStructuredOutput cleanly separates summary and valid memory candidates`() {
        val raw = """
            ## 1. Active Commitments & Open Todos
            - Ship Milestone 2

            ## 2. Running / Recent Key Task IDs & Outcomes
            - task-101 completed

            ## 3. Explicit User Constraints & Boundaries
            - Do not run Gradle in parallel subagents

            ## 4. Active Entities, Paths & Workspace State
            - /home/ddwsgood/src/rikkahub-bot

            ## 5. Recent Topic Narrative
            - Implementing 4-tier context compaction.

            <memory_candidates>
            [
              {"category": "preferences", "content": "Prefer concise engineering reports"},
              {"category": "projects", "content": "Building rikkahub-bot 4-tier compaction"},
              {"category": "decision", "content": "Use 40k runaway task report guard"}
            ]
            </memory_candidates>
        """.trimIndent()

        val (summary, candidates) = ShadowCompactor.parseStructuredOutput(raw)

        assertFalse(summary.contains("<memory_candidates>"))
        assertTrue(summary.contains("## 1. Active Commitments & Open Todos"))
        assertTrue(summary.contains("## 5. Recent Topic Narrative"))
        assertEquals(
            listOf(
                "preferences" to "Prefer concise engineering reports",
                "projects" to "Building rikkahub-bot 4-tier compaction",
                "decisions" to "Use 40k runaway task report guard",
            ),
            candidates,
        )
    }

    @Test
    fun `parseStructuredOutput handles absence of memory block and markdown fenced json`() {
        val withoutBlock = "## 1. Active Commitments & Open Todos\n- None"
        val (summaryNoBlock, emptyCandidates) = ShadowCompactor.parseStructuredOutput(withoutBlock)
        assertEquals(withoutBlock, summaryNoBlock)
        assertTrue(emptyCandidates.isEmpty())

        val fenced = """
            ## 1. Active Commitments & Open Todos
            - Follow up

            <memory_candidates>
            ```json
            [{"category":"routines","content":"Run tests before PR"}]
            ```
            </memory_candidates>
        """.trimIndent()
        val (summaryFenced, fencedCandidates) = ShadowCompactor.parseStructuredOutput(fenced)
        assertFalse(summaryFenced.contains("<memory_candidates>"))
        assertEquals(listOf("routines" to "Run tests before PR"), fencedCandidates)
    }

    @Test
    fun `parseStructuredOutput never throws on malformed or truncated memory json`() {
        val malformed = """
            ## 1. Active Commitments & Open Todos
            - Keep moving

            <memory_candidates>
            [{"category": "projects", "content": broken json,,,
            </memory_candidates>
        """.trimIndent()

        val (summaryMalformed, candidatesMalformed) = ShadowCompactor.parseStructuredOutput(malformed)
        assertEquals("## 1. Active Commitments & Open Todos\n- Keep moving", summaryMalformed)
        assertTrue(candidatesMalformed.isEmpty())

        val unclosed = "## 1. Active Commitments & Open Todos\n- OK\n\n<memory_candidates>\n[{\"category\":\"projects\""
        val (summaryUnclosed, candidatesUnclosed) = ShadowCompactor.parseStructuredOutput(unclosed)
        assertEquals("## 1. Active Commitments & Open Todos\n- OK", summaryUnclosed)
        assertTrue(candidatesUnclosed.isEmpty())

        val wrongTypes = """
            ## 1. Active Commitments & Open Todos
            - Keep going

            <memory_candidates>
            [
              {"category": ["bad"], "content": {"nested": true}},
              {"category": "projects", "content": "Valid entry survives malformed sibling"}
            ]
            </memory_candidates>
        """.trimIndent()
        val (summaryWrongTypes, candidatesWrongTypes) = ShadowCompactor.parseStructuredOutput(wrongTypes)
        assertEquals("## 1. Active Commitments & Open Todos\n- Keep going", summaryWrongTypes)
        assertEquals(listOf("projects" to "Valid entry survives malformed sibling"), candidatesWrongTypes)
    }

    @Test
    fun `shouldScheduleShadow triggers at 68 percent and skips when a fresh pending checkpoint exists`() {
        val nodes = (0 until 14).map { idx -> MessageNode.of(UIMessage.user("msg-$idx")) }
        val config = ShadowCompactionConfig(
            shadowTriggerPercent = 68,
            swapTriggerPercent = 78,
            keepRecentMessages = 6,
        )

        // Below 68% -> false
        assertFalse(
            ShadowCompactor.shouldScheduleShadow(
                estimatedTokens = 6_799,
                contextLength = 10_000,
                existing = null,
                latestNodes = nodes,
                config = config,
            ),
        )

        // At 68% with no pending checkpoint -> true
        assertTrue(
            ShadowCompactor.shouldScheduleShadow(
                estimatedTokens = 6_800,
                contextLength = 10_000,
                existing = null,
                latestNodes = nodes,
                config = config,
            ),
        )

        // Fresh pending checkpoint covering nodes[0..7] (tail starts at nodes[8]) -> false
        val freshPending = ShadowCompactor.attachPending(
            existing = null,
            conversationId = Uuid.random(),
            candidate = ShadowCompactionCandidate(
                summary = "shadow summary",
                memoryCandidates = emptyList(),
                sourceEndNodeId = nodes[7].id,
                tailStartNodeId = nodes[8].id,
                sourceTokenEstimate = 6_800,
            ),
            summaryModelId = Uuid.random(),
        )
        assertFalse(
            ShadowCompactor.shouldScheduleShadow(
                estimatedTokens = 7_200,
                contextLength = 10_000,
                existing = freshPending,
                latestNodes = nodes,
                config = config,
            ),
        )

        // Even after 2 more messages, the pending checkpoint is still fresh (lag < keepRecentMessages).
        val plusTwoNodes = nodes + listOf(
            MessageNode.of(UIMessage.user("msg-14")),
            MessageNode.of(UIMessage.assistant("msg-15")),
        )
        assertFalse(
            ShadowCompactor.shouldScheduleShadow(
                estimatedTokens = 7_400,
                contextLength = 10_000,
                existing = freshPending,
                latestNodes = plusTwoNodes,
                config = config,
            ),
        )

        // After a full keepRecentMessages (6) new messages accumulate, pending becomes stale -> true
        val plusSixNodes = nodes + (14 until 20).map { idx -> MessageNode.of(UIMessage.user("msg-$idx")) }
        assertTrue(
            ShadowCompactor.shouldScheduleShadow(
                estimatedTokens = 7_600,
                contextLength = 10_000,
                existing = freshPending,
                latestNodes = plusSixNodes,
                config = config,
            ),
        )
    }

    @Test
    fun `tryAtomicSwap promotes pendingSummary in 0ms and preserves newer tail messages added mid shadow`() {
        val initialNodes = (0 until 12).map { idx -> MessageNode.of(UIMessage.user("msg-$idx")) }
        val conversationId = Uuid.random()
        val summaryModelId = Uuid.random()
        val oldModelId = Uuid.random()

        // Existing active compaction covered nodes[0..2]; shadow computed nodes[0..5] while at 12 nodes.
        val existing = ConversationCompaction(
            conversationId = conversationId,
            summary = "older active summary",
            tailStartNodeId = initialNodes[3].id,
            sourceEndNodeId = initialNodes[2].id,
            summaryModelId = oldModelId,
            isAuto = true,
            sourceTokenEstimate = 3_000,
            createdAt = Instant.now().minusSeconds(60),
            microCompactWatermarkNodeId = initialNodes[4].id,
            pendingSummary = "fresh 5-section shadow summary covering 0..5",
            pendingSourceEndNodeId = initialNodes[5].id,
            pendingTailStartNodeId = initialNodes[6].id,
            pendingSourceTokenEstimate = 6_900,
        )

        // While async shadow compaction ran, 3 brand-new messages were appended to the conversation!
        val appendedNodes = listOf(
            MessageNode.of(UIMessage.user("msg-12-new")),
            MessageNode.of(UIMessage.assistant("msg-13-new")),
            MessageNode.of(UIMessage.user("msg-14-new")),
        )
        val updatedConversation = Conversation(
            id = conversationId,
            assistantId = Uuid.random(),
            messageNodes = initialNodes + appendedNodes,
        )

        // Below 78% swap threshold -> returns null (does not swap early).
        assertNull(
            ShadowCompactor.tryAtomicSwap(
                conversation = updatedConversation,
                compaction = existing,
                estimatedTokens = 7_799,
                contextLength = 10_000,
                summaryModelId = summaryModelId,
            ),
        )

        // At >= 78% -> atomically promotes pendingSummary and clears pending* fields.
        val promoted = ShadowCompactor.tryAtomicSwap(
            conversation = updatedConversation,
            compaction = existing,
            estimatedTokens = 7_800,
            contextLength = 10_000,
            summaryModelId = summaryModelId,
        )
        assertNotNull(promoted)
        promoted!!
        assertEquals("fresh 5-section shadow summary covering 0..5", promoted.summary)
        assertEquals(initialNodes[5].id, promoted.sourceEndNodeId)
        assertEquals(initialNodes[6].id, promoted.tailStartNodeId)
        assertEquals(summaryModelId, promoted.summaryModelId)
        assertEquals(6_900, promoted.sourceTokenEstimate)
        assertTrue(promoted.isAuto)
        assertNull(promoted.microCompactWatermarkNodeId)
        assertNull(promoted.pendingSummary)
        assertNull(promoted.pendingSourceEndNodeId)
        assertNull(promoted.pendingTailStartNodeId)
        assertEquals(0, promoted.pendingSourceTokenEstimate)

        // Building ContextCompactionView from the promoted compaction preserves ALL newer tail messages!
        val view = ContextCompactionView.build(updatedConversation, promoted)
        assertEquals(6, view.rawTailStartIndex)
        assertTrue(view.messages.first().toText().startsWith("fresh 5-section shadow summary covering 0..5"))
        assertTrue(view.messages.first().toText().contains("conversation_history"))
        assertEquals(
            listOf(
                "msg-6",
                "msg-7",
                "msg-8",
                "msg-9",
                "msg-10",
                "msg-11",
                "msg-12-new",
                "msg-13-new",
                "msg-14-new",
            ),
            view.messages.drop(1).map { it.toText() },
        )
    }

    @Test
    fun `tryAtomicSwap returns null when pendingSourceEndNodeId no longer exists in conversation`() {
        val nodes = (0 until 10).map { idx -> MessageNode.of(UIMessage.user("msg-$idx")) }
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val stalePending = ShadowCompactor.attachPending(
            existing = null,
            conversationId = conversation.id,
            candidate = ShadowCompactionCandidate(
                summary = "stale shadow summary",
                memoryCandidates = emptyList(),
                sourceEndNodeId = Uuid.random(), // deleted / non-existent node
                tailStartNodeId = nodes[6].id,
                sourceTokenEstimate = 7_000,
            ),
            summaryModelId = Uuid.random(),
        )

        val result = ShadowCompactor.tryAtomicSwap(
            conversation = conversation,
            compaction = stalePending,
            estimatedTokens = 8_500,
            contextLength = 10_000,
            summaryModelId = Uuid.random(),
        )

        assertNull(result)
    }

    @Test
    fun `tryAtomicSwap promotes first shadow checkpoint with null pendingTailStartNodeId when new tail arrives`() {
        val initialNodes = (0 until 8).map { idx -> MessageNode.of(UIMessage.user("msg-$idx")) }
        val conversationId = Uuid.random()
        val summaryModelId = Uuid.random()
        val pendingOnly = ShadowCompactor.attachPending(
            existing = null,
            conversationId = conversationId,
            candidate = ShadowCompactionCandidate(
                summary = "first shadow checkpoint covering 0..7",
                memoryCandidates = emptyList(),
                sourceEndNodeId = initialNodes[7].id,
                tailStartNodeId = null,
                sourceTokenEstimate = 7_100,
            ),
            summaryModelId = summaryModelId,
        )

        val newerNodes = listOf(
            MessageNode.of(UIMessage.user("msg-8-new")),
            MessageNode.of(UIMessage.assistant("msg-9-new")),
        )
        val conversation = Conversation(
            id = conversationId,
            assistantId = Uuid.random(),
            messageNodes = initialNodes + newerNodes,
        )

        val promoted = ShadowCompactor.tryAtomicSwap(
            conversation = conversation,
            compaction = pendingOnly,
            estimatedTokens = 8_000,
            contextLength = 10_000,
            summaryModelId = summaryModelId,
        )

        assertNotNull(promoted)
        promoted!!
        assertEquals("first shadow checkpoint covering 0..7", promoted.summary)
        assertEquals(initialNodes[7].id, promoted.sourceEndNodeId)
        assertEquals(newerNodes[0].id, promoted.tailStartNodeId)
        assertNull(promoted.pendingSummary)

        val view = ContextCompactionView.build(conversation, promoted)
        assertTrue(view.messages.first().toText().startsWith("first shadow checkpoint covering 0..7"))
        assertEquals(
            listOf("msg-8-new", "msg-9-new"),
            view.messages.drop(1).map { it.toText() },
        )
    }
}
