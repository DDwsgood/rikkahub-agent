package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import java.time.Instant
import kotlin.uuid.Uuid

data class ShadowCompactionConfig(
    val shadowTriggerPercent: Int = 68,
    val swapTriggerPercent: Int = 78,
    val keepRecentMessages: Int = 6,
)

data class ShadowCompactionCandidate(
    val summary: String,
    val memoryCandidates: List<Pair<String, String>>,
    val sourceEndNodeId: Uuid,
    val tailStartNodeId: Uuid?,
    val sourceTokenEstimate: Int,
    val sourceFingerprint: String? = null,
)

/**
 * Tier 2 Background Pre-Computed Structured Checkpoint ("Shadow Compactor").
 *
 * Schedules a structured 5-section session summary in the background once context crosses
 * [ShadowCompactionConfig.shadowTriggerPercent] (default 68%) and promotes it atomically
 * in 0ms once context reaches [ShadowCompactionConfig.swapTriggerPercent] (default 78%),
 * preserving any newer tail messages appended during async summarization.
 */
object ShadowCompactor {
    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val MEMORY_CANDIDATES_BLOCK_REGEX = Regex(
        "<memory_candidates>\\s*(.*?)\\s*</memory_candidates>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    private val UNCLOSED_MEMORY_CANDIDATES_REGEX = Regex(
        "<memory_candidates>.*",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    private val CODE_FENCE_REGEX = Regex(
        "^```(?:json)?\\s*(.*?)\\s*```$",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )

    private val SHADOW_FP_HEADER_REGEX = Regex("^<!--shadow_fp:([0-9a-f]{16,64})-->\\n?")

    /**
     * Deterministic fingerprint over every `(node.id, currentMessage.id)` from index 0 through
     * [sourceEndIndex] inclusive. Used to reject stale shadow checkpoints after any mid-prefix
     * deletion, edit, or branch switch (P1-06).
     */
    fun computePrefixFingerprint(nodes: List<MessageNode>, sourceEndIndex: Int): String? {
        if (sourceEndIndex !in nodes.indices) return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (i in 0..sourceEndIndex) {
            val node = nodes[i]
            digest.update(node.id.toString().toByteArray(Charsets.UTF_8))
            digest.update(':'.code.toByte())
            digest.update(node.currentMessage.id.toString().toByteArray(Charsets.UTF_8))
            digest.update('\n'.code.toByte())
        }
        return digest.digest().take(12).joinToString("") { "%02x".format(it) }
    }

    private fun encodeSummaryWithFingerprint(summary: String, fingerprint: String?): String =
        if (!fingerprint.isNullOrBlank()) "<!--shadow_fp:$fingerprint-->\n$summary" else summary

    private fun extractFingerprintAndSummary(rawPendingSummary: String): Pair<String?, String> {
        val match = SHADOW_FP_HEADER_REGEX.find(rawPendingSummary) ?: return null to rawPendingSummary
        val fp = match.groupValues[1]
        val body = rawPendingSummary.removeRange(match.range).trimStart('\n')
        return fp to body
    }

    /**
     * Builds the structured 5-section session memory compaction prompt plus optional
     * `<memory_candidates>` extraction instructions.
     */
    fun buildStructuredSessionMemoryPrompt(
        existingSummary: String?,
        transcript: String,
        targetTokens: Int,
    ): String {
        val normalizedTarget = targetTokens.coerceAtLeast(256)
        return buildString {
            appendLine("You are maintaining a structured session checkpoint summary so the conversation")
            appendLine("can continue seamlessly with zero loss of commitments, task state, or constraints.")
            appendLine("Keep the complete summary within roughly $normalizedTarget tokens.")
            appendLine()
            appendLine("Produce the summary using EXACTLY these 5 numbered markdown sections:")
            appendLine("## 1. Active Commitments & Open Todos")
            appendLine("- Pending promises, unresolved user asks, next steps, and acceptance criteria.")
            appendLine("## 2. Running / Recent Key Task IDs & Outcomes")
            appendLine("- Exact task/job/tool IDs, execution status, concrete returned values, and errors.")
            appendLine("## 3. Explicit User Constraints & Boundaries")
            appendLine("- Hard rules, prohibitions, style/format preferences, scope limits, and approvals/denials.")
            appendLine("## 4. Active Entities, Paths & Workspace State")
            appendLine("- Key file paths, URLs, branches, identifiers, artifacts, and modified state.")
            appendLine("## 5. Recent Topic Narrative")
            appendLine("- Concise chronological synthesis of what was discussed, decided, and resolved.")
            appendLine()
            appendLine("Rules:")
            appendLine("- Preserve concrete IDs, file paths, numbers, errors, and tool outcomes verbatim.")
            appendLine("- If an existing summary is provided, merge and update it rather than dropping prior facts")
            appendLine("  unless they were explicitly superseded or completed.")
            appendLine("- At the very end, ONLY if durable, long-term facts about the human user were revealed, optionally append:")
            appendLine("  <memory_candidates>")
            appendLine("  [{\"category\":\"preferences|routines\",\"content\":\"...\"}]")
            appendLine("  </memory_candidates>")
            appendLine("  Keep each entry ultra-short (key fact only; no timestamps, no filler).")
            appendLine("  NEVER include what a specific task did, task decisions, debugging logs, or workspace/project inventories.")
            appendLine("  Omit the block or output [] when there are no durable long-term user facts.")
            if (!existingSummary.isNullOrBlank()) {
                appendLine()
                appendLine("<existing_summary>")
                appendLine(existingSummary.trim())
                appendLine("</existing_summary>")
            }
            appendLine()
            appendLine("<transcript>")
            appendLine(transcript.trim())
            appendLine("</transcript>")
        }.trim()
    }

    /**
     * Separates the structured session summary from an optional `<memory_candidates>` JSON block.
     *
     * Lenient by design: never throws on malformed, truncated, or markdown-fenced JSON.
     */
    fun parseStructuredOutput(rawModelOutput: String): Pair<String, List<Pair<String, String>>> {
        val matches = MEMORY_CANDIDATES_BLOCK_REGEX.findAll(rawModelOutput).toList()
        if (matches.isEmpty()) {
            // Strip a truncated unclosed <memory_candidates> tag if the model ran out of tokens.
            val cleaned = UNCLOSED_MEMORY_CANDIDATES_REGEX.replace(rawModelOutput, "").trim()
            return cleaned to emptyList()
        }

        val candidates = linkedSetOf<Pair<String, String>>()
        for (match in matches) {
            val innerRaw = match.groupValues[1].trim()
            if (innerRaw.isEmpty()) continue
            val innerJson = CODE_FENCE_REGEX.matchEntire(innerRaw)?.groupValues?.get(1)?.trim()
                ?: innerRaw
            val parsed = runCatching { lenientJson.parseToJsonElement(innerJson) }.getOrNull()
                ?: continue
            when (parsed) {
                is JsonArray -> parsed.forEach { element ->
                    (element as? JsonObject)?.let(::extractMemoryCandidate)?.let(candidates::add)
                }
                is JsonObject -> extractMemoryCandidate(parsed)?.let(candidates::add)
                else -> Unit
            }
        }

        val cleanedSummary = MEMORY_CANDIDATES_BLOCK_REGEX.replace(rawModelOutput, "").trim()
        return cleanedSummary to candidates.toList()
    }

    /**
     * Returns true when context usage has crossed [ShadowCompactionConfig.shadowTriggerPercent]
     * and there is not already a fresh pending shadow checkpoint covering the tail.
     */
    fun shouldScheduleShadow(
        estimatedTokens: Int,
        contextLength: Int,
        existing: ConversationCompaction?,
        latestNodes: List<MessageNode>,
        config: ShadowCompactionConfig = ShadowCompactionConfig(),
    ): Boolean {
        if (contextLength <= 0 || estimatedTokens <= 0 || latestNodes.isEmpty()) return false

        val shadowPercent = config.shadowTriggerPercent.coerceIn(1, 100)
        val shadowTriggerTokens = (contextLength.toLong() * shadowPercent / 100L).coerceAtLeast(1L)
        if (estimatedTokens.toLong() < shadowTriggerTokens) return false

        val keepRecent = config.keepRecentMessages.coerceAtLeast(0)
        val targetSourceEndIndex = latestNodes.size - keepRecent - 1
        if (targetSourceEndIndex < 0) return false

        val activeSourceEndIndex = if (existing != null && existing.hasActiveSummary) {
            latestNodes.indexOfFirst { it.id == existing.sourceEndNodeId }
        } else {
            -1
        }
        if (activeSourceEndIndex >= targetSourceEndIndex) return false

        // Check whether an already-computed pending checkpoint is still valid and fresh.
        if (
            existing != null &&
            !existing.pendingSummary.isNullOrBlank() &&
            existing.pendingSourceEndNodeId != null
        ) {
            val pendingEndIndex = latestNodes.indexOfFirst { it.id == existing.pendingSourceEndNodeId }
            val advancesActive = activeSourceEndIndex < 0 || pendingEndIndex > activeSourceEndIndex
            val maxAllowedLag = keepRecent.coerceAtLeast(1)
            val isFresh = pendingEndIndex >= 0 &&
                advancesActive &&
                (targetSourceEndIndex - pendingEndIndex) < maxAllowedLag
            if (isFresh) return false
        }

        return true
    }

    /**
     * Performs a 0ms atomic swap promoting [ConversationCompaction.pendingSummary] to the active
     * summary once context reaches [ShadowCompactionConfig.swapTriggerPercent].
     *
     * Validates that `pendingSourceEndNodeId` still exists in [conversation.messageNodes] and
     * preserves every newer tail message appended while shadow summarization ran asynchronously.
     * Returns `null` when swap criteria are not met or the pending checkpoint is stale.
     */
    fun tryAtomicSwap(
        conversation: Conversation,
        compaction: ConversationCompaction?,
        estimatedTokens: Int,
        contextLength: Int,
        summaryModelId: Uuid,
        config: ShadowCompactionConfig = ShadowCompactionConfig(),
    ): ConversationCompaction? {
        if (compaction == null || contextLength <= 0) return null
        if (compaction.conversationId != conversation.id) return null

        val swapPercent = config.swapTriggerPercent.coerceIn(1, 100)
        val swapTriggerTokens = (contextLength.toLong() * swapPercent / 100L).coerceAtLeast(1L)
        if (estimatedTokens.toLong() < swapTriggerTokens) return null

        val rawPendingSummary = compaction.pendingSummary?.takeIf { it.isNotBlank() } ?: return null
        val (expectedFingerprint, pendingSummary) = extractFingerprintAndSummary(rawPendingSummary)
        if (pendingSummary.isBlank()) return null
        val pendingSourceEndNodeId = compaction.pendingSourceEndNodeId ?: return null

        val nodes = conversation.messageNodes
        val sourceEndIndex = nodes.indexOfFirst { it.id == pendingSourceEndNodeId }
        if (sourceEndIndex < 0) return null

        // P1-06: Reject stale shadow candidates if ANY node in 0..sourceEndIndex was edited,
        // deleted, or branch-switched after the shadow summary was computed.
        if (expectedFingerprint != null) {
            val currentFingerprint = computePrefixFingerprint(nodes, sourceEndIndex)
            if (currentFingerprint != expectedFingerprint) return null
        }

        // Refuse to regress behind an already-active compaction that covers a longer prefix.
        if (compaction.hasActiveSummary) {
            val activeSourceEndIndex = nodes.indexOfFirst { it.id == compaction.sourceEndNodeId }
            if (activeSourceEndIndex >= 0 && sourceEndIndex <= activeSourceEndIndex) {
                return null
            }
        }

        val pendingTailStartNodeId = compaction.pendingTailStartNodeId
        val resolvedTailStartNodeId = if (pendingTailStartNodeId != null) {
            val pendingTailIndex = nodes.indexOfFirst { it.id == pendingTailStartNodeId }
            when {
                pendingTailIndex == sourceEndIndex + 1 -> pendingTailStartNodeId
                pendingTailIndex >= 0 -> return null
                // Original tail-start node was deleted; fall back cleanly to sourceEndIndex + 1.
                else -> nodes.getOrNull(sourceEndIndex + 1)?.id
            }
        } else {
            nodes.getOrNull(sourceEndIndex + 1)?.id
        }

        return ConversationCompaction(
            conversationId = conversation.id,
            summary = pendingSummary,
            tailStartNodeId = resolvedTailStartNodeId,
            sourceEndNodeId = pendingSourceEndNodeId,
            summaryModelId = summaryModelId,
            isAuto = true,
            sourceTokenEstimate = compaction.pendingSourceTokenEstimate.takeIf { it > 0 }
                ?: estimatedTokens,
            createdAt = Instant.now(),
            microCompactWatermarkNodeId = null,
            pendingSummary = null,
            pendingSourceEndNodeId = null,
            pendingTailStartNodeId = null,
            pendingSourceTokenEstimate = 0,
        )
    }

    /**
     * Attaches a freshly computed [ShadowCompactionCandidate] onto [existing] (or constructs a
     * pending-only holder when no prior active compaction exists) without altering any active
     * summary until [tryAtomicSwap] promotes it.
     */
    fun attachPending(
        existing: ConversationCompaction?,
        conversationId: Uuid,
        candidate: ShadowCompactionCandidate,
        summaryModelId: Uuid,
    ): ConversationCompaction {
        val encodedPendingSummary = encodeSummaryWithFingerprint(
            summary = candidate.summary,
            fingerprint = candidate.sourceFingerprint,
        )
        if (existing != null) {
            return existing.copy(
                pendingSummary = encodedPendingSummary,
                pendingSourceEndNodeId = candidate.sourceEndNodeId,
                pendingTailStartNodeId = candidate.tailStartNodeId,
                pendingSourceTokenEstimate = candidate.sourceTokenEstimate,
            )
        }
        return ConversationCompaction(
            conversationId = conversationId,
            summary = "",
            tailStartNodeId = candidate.tailStartNodeId,
            sourceEndNodeId = candidate.sourceEndNodeId,
            summaryModelId = summaryModelId,
            isAuto = true,
            sourceTokenEstimate = 0,
            createdAt = Instant.now(),
            microCompactWatermarkNodeId = null,
            pendingSummary = encodedPendingSummary,
            pendingSourceEndNodeId = candidate.sourceEndNodeId,
            pendingTailStartNodeId = candidate.tailStartNodeId,
            pendingSourceTokenEstimate = candidate.sourceTokenEstimate,
        )
    }

    private fun extractMemoryCandidate(obj: JsonObject): Pair<String, String>? {
        val content = (obj["content"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (content.isEmpty()) return null

        val rawCategory = (obj["category"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
        val category = when (rawCategory) {
            "preference", "preferences" -> "preferences"
            "project", "projects" -> "projects"
            "routine", "routines" -> "routines"
            "decision", "decisions" -> "decisions"
            else -> "preferences"
        }
        return category to content
    }
}
