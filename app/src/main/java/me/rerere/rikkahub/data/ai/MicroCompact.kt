package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.redactSecrets
import me.rerere.rikkahub.data.model.MessageNode
import kotlin.uuid.Uuid

data class MicroCompactConfig(
    val triggerPercent: Int = 50,
    val keepRecentMessages: Int = 6,
    val keepRecentToolCalls: Int = 4,
    val minPruneToolOutputTokens: Int = 400,
    val epochAdvanceMinMessages: Int = 8,
)

/** Lightweight telemetry stored per conversation (never retains [UIMessage] references). */
data class MicroCompactMetrics(
    val watermarkNodeId: Uuid?,
    val watermarkAdvanced: Boolean,
    val prunedToolCount: Int,
    val strippedReasoningCount: Int = 0,
    val savedTokensEstimate: Int,
)

data class MicroCompactResult(
    val messages: List<UIMessage>,
    val watermarkNodeId: Uuid?,
    val watermarkAdvanced: Boolean,
    val prunedToolCount: Int,
    val savedTokensEstimate: Int,
    val strippedReasoningCount: Int = 0,
    val modifiedMessageIds: Set<Uuid> = emptySet(),
) {
    fun toMetrics(): MicroCompactMetrics = MicroCompactMetrics(
        watermarkNodeId = watermarkNodeId,
        watermarkAdvanced = watermarkAdvanced,
        prunedToolCount = prunedToolCount,
        strippedReasoningCount = strippedReasoningCount,
        savedTokensEstimate = savedTokensEstimate,
    )
}

/**
 * Tier 0 & Tier 1 deterministic, request-view-only context compaction.
 *
 * - Tier 0: guards runaway task reports (>40,000 chars) and strips stale reasoning traces.
 * - Tier 1: epoch-watermarked pruning of verbose historical tool outputs. Advancing the
 *   watermark only on coarse epoch steps preserves byte-identical prompt prefixes between
 *   watermarks for provider prompt caching while never mutating stored [MessageNode]s.
 */
object MicroCompact {
    const val TASK_REPORT_RUNAWAY_GUARD_CHARS = 40_000

    private const val RUNAWAY_HEAD_CHARS = 6_000
    private const val RUNAWAY_TAIL_CHARS = 2_000
    private const val MAX_ARGS_PREVIEW_CHARS = 120
    private const val MAX_SINGLE_ARG_VALUE_CHARS = 60
    private const val CHARS_PER_TOKEN = 3
    private const val MEDIA_PART_TOKENS = 1_024L
    private const val STUB_PREFIX = "[MicroCompacted"
    private const val RECORD_ID_PREFIX = "mc:"

    /** Builds a deterministic recall ID pointing to the authoritative original tool record in Room. */
    fun buildMicroCompactRecordId(nodeId: Uuid, toolCallId: String): String =
        "$RECORD_ID_PREFIX$nodeId:$toolCallId"

    /** Parses `mc:<nodeId>:<toolCallId>` back into `(nodeId, toolCallId)`, or null if invalid. */
    fun parseMicroCompactRecordId(recordId: String): Pair<Uuid, String>? {
        val trimmed = recordId.trim()
        if (!trimmed.startsWith(RECORD_ID_PREFIX)) return null
        val rest = trimmed.removePrefix(RECORD_ID_PREFIX)
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        val nodeUuid = runCatching { Uuid.parse(rest.substring(0, sep)) }.getOrNull() ?: return null
        val callId = rest.substring(sep + 1).trim()
        if (callId.isEmpty()) return null
        return nodeUuid to callId
    }

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val PRIORITY_ARG_KEYS = listOf(
        "id",
        "task_id",
        "path",
        "file_path",
        "filepath",
        "file",
        "query",
        "q",
        "url",
        "uri",
        "action",
        "command",
        "cmd",
        "name",
        "title",
        "target",
        "pattern",
        "symbol",
    )

    private val WHITESPACE_REGEX = Regex("\\s+")

    /**
     * Tier 0 runaway report guardrail.
     *
     * Leaves reports at or below [TASK_REPORT_RUNAWAY_GUARD_CHARS] completely untouched.
     * Only when exceeding 40,000 characters does it replace the middle with a bounded
     * head (6,000 chars) + tail (2,000 chars) view and an explicit pointer to [dumpFilePath].
     */
    fun guardRunawayTaskReport(
        rawReport: String,
        dumpFilePath: String? = null,
    ): Pair<String, Boolean> {
        if (rawReport.length <= TASK_REPORT_RUNAWAY_GUARD_CHARS) {
            return rawReport to false
        }
        val head = rawReport.substring(0, RUNAWAY_HEAD_CHARS)
        val tail = rawReport.substring(rawReport.length - RUNAWAY_TAIL_CHARS)
        val omittedChars = rawReport.length - RUNAWAY_HEAD_CHARS - RUNAWAY_TAIL_CHARS
        val pointer = if (!dumpFilePath.isNullOrBlank()) {
            "Full report saved at: $dumpFilePath — inspect that file if complete output is needed."
        } else {
            "Full report dump path unavailable."
        }
        val truncated = buildString {
            append(head)
            append("\n\n[RunawayTaskReportGuard: truncated ")
            append(omittedChars)
            append(" middle chars (total=")
            append(rawReport.length)
            append(" chars; limit=")
            append(TASK_REPORT_RUNAWAY_GUARD_CHARS)
            append("). ")
            append(pointer)
            append("]\n\n")
            append(tail)
        }
        return truncated to true
    }

    /**
     * Tier 0 reasoning stripper.
     *
     * Removes [UIMessagePart.Reasoning] parts from assistant messages older than the latest
     * [keepRecentTurns] messages while preserving all other parts and message metadata verbatim.
     */
    fun stripOldReasoning(
        messages: List<UIMessage>,
        keepRecentTurns: Int = 2,
    ): List<UIMessage> {
        if (messages.isEmpty()) return messages
        val protectedStart = (messages.size - keepRecentTurns.coerceAtLeast(0)).coerceAtLeast(0)
        if (protectedStart == 0) return messages

        var changed = false
        val stripped = messages.mapIndexed { index, message ->
            if (index >= protectedStart || message.role != MessageRole.ASSISTANT) {
                message
            } else if (message.parts.none { it is UIMessagePart.Reasoning }) {
                message
            } else {
                changed = true
                message.copy(parts = message.parts.filterNot { it is UIMessagePart.Reasoning })
            }
        }
        return if (changed) stripped else messages
    }

    /**
     * Tier 1 Epoch-Watermarked Deterministic MicroCompact.
     *
     * Operates strictly on the request view ([view.messages]) and never mutates [nodes].
     */
    fun apply(
        nodes: List<MessageNode>,
        view: CompactedMessageView,
        contextLength: Int,
        existingWatermarkNodeId: Uuid?,
        config: MicroCompactConfig = MicroCompactConfig(),
    ): MicroCompactResult {
        if (view.messages.isEmpty()) {
            return MicroCompactResult(
                messages = view.messages,
                watermarkNodeId = null,
                watermarkAdvanced = false,
                prunedToolCount = 0,
                savedTokensEstimate = 0,
            )
        }

        val summaryOffset = if (view.hasActiveSummary) 1 else 0
        val activeTailMessageCount = (view.messages.size - summaryOffset).coerceAtLeast(0)
        val activeEndNodeExclusive = (view.rawTailStartIndex + activeTailMessageCount)
            .coerceIn(view.rawTailStartIndex.coerceAtMost(nodes.size), nodes.size)

        // Resolve existing watermark relative to view.rawTailStartIndex before deciding pressure.
        val existingWatermarkNodeIndex = existingWatermarkNodeId?.let { watermarkId ->
            nodes.indexOfFirst { it.id == watermarkId }
                .takeIf { it in view.rawTailStartIndex until activeEndNodeExclusive }
        }

        val tokensBeforeStrip = ContextBudgetPlanner.estimateContextTokens(view.messages)
        val triggerPercent = config.triggerPercent.coerceIn(1, 100)
        val triggerTokens = if (contextLength > 0) {
            (contextLength.toLong() * triggerPercent / 100L).coerceAtLeast(1L)
        } else {
            Long.MAX_VALUE
        }

        // Step 1 (Tier 0): strip reasoning from older messages ONLY once context pressure crosses
        // triggerPercent or an epoch watermark is already active — short conversations stay untouched.
        val modifiedIds = LinkedHashSet<Uuid>()
        var strippedReasoningCount = 0
        val afterReasoningStrip = if (existingWatermarkNodeIndex != null || tokensBeforeStrip.toLong() >= triggerTokens) {
            val stripped = stripOldReasoning(
                messages = view.messages,
                keepRecentTurns = config.keepRecentMessages,
            )
            if (stripped !== view.messages) {
                stripped.forEachIndexed { idx, msg ->
                    if (msg !== view.messages[idx]) {
                        modifiedIds += msg.id
                        strippedReasoningCount += view.messages[idx].parts.count { it is UIMessagePart.Reasoning }
                    }
                }
            }
            stripped
        } else {
            view.messages
        }
        val tokensAfterStrip = if (modifiedIds.isNotEmpty()) {
            ContextBudgetPlanner.estimateContextTokens(afterReasoningStrip)
        } else {
            tokensBeforeStrip
        }
        val reasoningSavedTokens = (tokensBeforeStrip - tokensAfterStrip).coerceAtLeast(0)

        val protectedToolLocations = findProtectedToolLocations(
            messages = afterReasoningStrip,
            summaryOffset = summaryOffset,
            keepRecentToolCalls = config.keepRecentToolCalls,
        )

        val maxByRecency = afterReasoningStrip.size - config.keepRecentMessages.coerceAtLeast(0) - 1

        // Apply deterministic pruning at the existing watermark (if active) before checking
        // whether the actual post-watermark request still needs to advance the epoch.
        val existingPrune = if (existingWatermarkNodeIndex != null) {
            val existingWatermarkMsgIndex =
                summaryOffset + (existingWatermarkNodeIndex - view.rawTailStartIndex)
            val effectiveExistingEnd = minOf(existingWatermarkMsgIndex, maxByRecency)
            pruneToolsUpTo(
                nodes = nodes,
                rawTailStartIndex = view.rawTailStartIndex,
                messages = afterReasoningStrip,
                summaryOffset = summaryOffset,
                endInclusiveMsgIndex = effectiveExistingEnd,
                protectedToolLocations = protectedToolLocations,
                config = config,
            )
        } else {
            PruneOutcome(afterReasoningStrip, prunedToolCount = 0, savedTokensEstimate = 0, modifiedMessageIds = emptySet())
        }

        // Step 3: determine whether to advance the epoch watermark.
        val estimatedTokens = ContextBudgetPlanner.estimateInputTokens(existingPrune.messages)
        val candidateWatermarkMsgIndex = computeCandidateWatermarkMsgIndex(
            messages = afterReasoningStrip,
            summaryOffset = summaryOffset,
            config = config,
            protectedToolLocations = protectedToolLocations,
        )
        val candidateWatermarkNodeIndex = candidateWatermarkMsgIndex?.let { msgIndex ->
            val nodeIndex = view.rawTailStartIndex + (msgIndex - summaryOffset)
            nodeIndex.takeIf { it in view.rawTailStartIndex until activeEndNodeExclusive }
        }

        val shouldAdvance = if (contextLength > 0 && candidateWatermarkNodeIndex != null) {
            val minAdvance = config.epochAdvanceMinMessages.coerceAtLeast(1)
            estimatedTokens.toLong() >= triggerTokens &&
                (existingWatermarkNodeIndex == null ||
                    candidateWatermarkNodeIndex - existingWatermarkNodeIndex >= minAdvance)
        } else {
            false
        }

        if (shouldAdvance && candidateWatermarkMsgIndex != null && candidateWatermarkNodeIndex != null) {
            val advancedPrune = pruneToolsUpTo(
                nodes = nodes,
                rawTailStartIndex = view.rawTailStartIndex,
                messages = afterReasoningStrip,
                summaryOffset = summaryOffset,
                endInclusiveMsgIndex = candidateWatermarkMsgIndex,
                protectedToolLocations = protectedToolLocations,
                config = config,
            )
            return MicroCompactResult(
                messages = advancedPrune.messages,
                watermarkNodeId = nodes[candidateWatermarkNodeIndex].id,
                watermarkAdvanced = true,
                prunedToolCount = advancedPrune.prunedToolCount,
                savedTokensEstimate = reasoningSavedTokens + advancedPrune.savedTokensEstimate,
                strippedReasoningCount = strippedReasoningCount,
                modifiedMessageIds = modifiedIds + advancedPrune.modifiedMessageIds,
            )
        }

        if (existingWatermarkNodeIndex != null) {
            return MicroCompactResult(
                messages = existingPrune.messages,
                watermarkNodeId = existingWatermarkNodeId,
                watermarkAdvanced = false,
                prunedToolCount = existingPrune.prunedToolCount,
                savedTokensEstimate = reasoningSavedTokens + existingPrune.savedTokensEstimate,
                strippedReasoningCount = strippedReasoningCount,
                modifiedMessageIds = modifiedIds + existingPrune.modifiedMessageIds,
            )
        }

        return MicroCompactResult(
            messages = afterReasoningStrip,
            watermarkNodeId = null,
            watermarkAdvanced = false,
            prunedToolCount = 0,
            savedTokensEstimate = reasoningSavedTokens,
            strippedReasoningCount = strippedReasoningCount,
            modifiedMessageIds = modifiedIds,
        )
    }

    private data class PruneOutcome(
        val messages: List<UIMessage>,
        val prunedToolCount: Int,
        val savedTokensEstimate: Int,
        val modifiedMessageIds: Set<Uuid>,
    )

    private fun findProtectedToolLocations(
        messages: List<UIMessage>,
        summaryOffset: Int,
        keepRecentToolCalls: Int,
    ): Set<Pair<Int, Int>> {
        val limit = keepRecentToolCalls.coerceAtLeast(0)
        if (limit == 0 || messages.size <= summaryOffset) return emptySet()

        val protected = LinkedHashSet<Pair<Int, Int>>(limit)
        for (msgIndex in messages.lastIndex downTo summaryOffset) {
            val parts = messages[msgIndex].parts
            for (partIndex in parts.lastIndex downTo 0) {
                if (isCompletedPrunableTool(parts[partIndex])) {
                    protected += msgIndex to partIndex
                    if (protected.size >= limit) return protected
                }
            }
        }
        return protected
    }

    private fun computeCandidateWatermarkMsgIndex(
        messages: List<UIMessage>,
        summaryOffset: Int,
        config: MicroCompactConfig,
        protectedToolLocations: Set<Pair<Int, Int>>,
    ): Int? {
        val keepRecentMessages = config.keepRecentMessages.coerceAtLeast(0)
        val maxByRecency = messages.size - keepRecentMessages - 1
        if (maxByRecency < summaryOffset) return null

        val oldestProtectedToolMsg = protectedToolLocations.minOfOrNull { it.first }
        if (oldestProtectedToolMsg == null || oldestProtectedToolMsg > maxByRecency) {
            return maxByRecency
        }

        // Prefer stopping the epoch watermark strictly before the message containing the oldest
        // protected tool call so messages <= watermark remain byte-identical across subsequent
        // turns even when new tool calls are appended to the tail.
        val beforeProtectedTool = oldestProtectedToolMsg - 1
        if (beforeProtectedTool >= summaryOffset) {
            val hasCompletedToolBefore = (summaryOffset..beforeProtectedTool).any { msgIndex ->
                messages[msgIndex].parts.any(::isCompletedPrunableTool)
            }
            if (hasCompletedToolBefore) {
                return beforeProtectedTool
            }
        }

        // Single multi-tool assistant message fallback: if that message itself holds older
        // unprotected calls ahead of the protected calls, allow the watermark to reach it while
        // protectedToolLocations still shields the latest calls at prune time.
        val hasUnprotectedToolInOldest = messages[oldestProtectedToolMsg].parts.indices.any { partIndex ->
            isCompletedPrunableTool(messages[oldestProtectedToolMsg].parts[partIndex]) &&
                (oldestProtectedToolMsg to partIndex) !in protectedToolLocations
        }
        return when {
            hasUnprotectedToolInOldest -> oldestProtectedToolMsg
            beforeProtectedTool >= summaryOffset -> beforeProtectedTool
            else -> null
        }
    }

    private fun pruneToolsUpTo(
        nodes: List<MessageNode>,
        rawTailStartIndex: Int,
        messages: List<UIMessage>,
        summaryOffset: Int,
        endInclusiveMsgIndex: Int,
        protectedToolLocations: Set<Pair<Int, Int>>,
        config: MicroCompactConfig,
    ): PruneOutcome {
        if (endInclusiveMsgIndex < summaryOffset || messages.size <= summaryOffset) {
            return PruneOutcome(messages, prunedToolCount = 0, savedTokensEstimate = 0, modifiedMessageIds = emptySet())
        }
        val clampedEnd = endInclusiveMsgIndex.coerceAtMost(messages.lastIndex)
        val minTokens = config.minPruneToolOutputTokens.coerceAtLeast(1)

        var prunedCount = 0
        var savedTokens = 0L
        var anyMessageChanged = false
        val modifiedIds = LinkedHashSet<Uuid>()

        val updatedMessages = messages.mapIndexed { msgIndex, message ->
            if (msgIndex !in summaryOffset..clampedEnd) {
                return@mapIndexed message
            }
            val nodeId = nodes.getOrNull(rawTailStartIndex + (msgIndex - summaryOffset))?.id
            var partsChanged = false
            val updatedParts = message.parts.mapIndexed { partIndex, part ->
                if (part !is UIMessagePart.Tool) return@mapIndexed part
                if (!isCompletedPrunableTool(part)) return@mapIndexed part
                if ((msgIndex to partIndex) in protectedToolLocations) return@mapIndexed part
                if (isAlreadyMicroCompacted(part)) return@mapIndexed part

                val outputTokens = estimatePartsTokens(part.output)
                if (outputTokens < minTokens) return@mapIndexed part

                val recallId = nodeId?.let { buildMicroCompactRecordId(it, part.toolCallId) }
                val stubPart = buildToolStub(part, outputTokens, recallId)
                val stubTokens = estimatePartTokens(stubPart).toInt()
                if (outputTokens <= stubTokens) return@mapIndexed part

                partsChanged = true
                prunedCount++
                savedTokens += (outputTokens - stubTokens).toLong()
                part.copy(output = listOf(stubPart))
            }
            if (partsChanged) {
                anyMessageChanged = true
                modifiedIds += message.id
                message.copy(parts = updatedParts)
            } else {
                message
            }
        }

        return PruneOutcome(
            messages = if (anyMessageChanged) updatedMessages else messages,
            prunedToolCount = prunedCount,
            savedTokensEstimate = savedTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            modifiedMessageIds = modifiedIds,
        )
    }

    private fun buildToolStub(
        part: UIMessagePart.Tool,
        outputTokens: Int,
        recallId: String? = null,
    ): UIMessagePart.Text {
        val compactArgsPreview = extractCompactArgsPreview(part.input)
        val statusHint = inferStatusHint(part)
        val recallSuffix = if (!recallId.isNullOrBlank()) {
            "ref=\"$recallId\"; call conversation_history(record_id=\"$recallId\") to read the original output from history"
        } else {
            "call ${part.toolName} again if full detail is needed"
        }
        val stub = "[MicroCompacted: pruned $outputTokens tokens; " +
            "tool=${part.toolName}($compactArgsPreview); " +
            "status=$statusHint; " +
            "$recallSuffix]"
        return UIMessagePart.Text(stub)
    }

    internal fun extractCompactArgsPreview(
        input: String,
        maxChars: Int = MAX_ARGS_PREVIEW_CHARS,
    ): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed == "{}") return ""

        val parsed = runCatching { lenientJson.parseToJsonElement(trimmed) }.getOrNull()
        val obj = parsed?.let { redactSecrets(it) as? JsonObject }
        if (obj == null) {
            return truncateToMaxChars(normalizeSingleLine(trimmed), maxChars)
        }
        if (obj.isEmpty()) return ""

        val selectedEntries = buildList {
            for (key in PRIORITY_ARG_KEYS) {
                val value = obj[key]
                if (value != null && value !is JsonNull) {
                    add(key to value)
                }
            }
            if (isEmpty()) {
                for ((key, value) in obj) {
                    if (value !is JsonNull) {
                        add(key to value)
                        if (size >= 3) break
                    }
                }
            }
        }
        if (selectedEntries.isEmpty()) return ""

        val valueCap = if (selectedEntries.size == 1) {
            maxChars
        } else {
            MAX_SINGLE_ARG_VALUE_CHARS
        }
        val joined = selectedEntries.joinToString(separator = ", ") { (key, value) ->
            "$key=${truncateToMaxChars(formatArgValue(value), valueCap)}"
        }
        return truncateToMaxChars(joined, maxChars)
    }

    private fun formatArgValue(element: JsonElement): String = when (element) {
        is JsonNull -> "null"
        is JsonPrimitive -> normalizeSingleLine(element.content)
        is JsonArray,
        is JsonObject,
            -> normalizeSingleLine(element.toString())
    }

    private fun inferStatusHint(part: UIMessagePart.Tool): String {
        if (part.approvalState is ToolApprovalState.Denied) return "denied"

        val firstText = part.output
            .asSequence()
            .filterIsInstance<UIMessagePart.Text>()
            .map { it.text.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return "ok"

        if (firstText.startsWith("{")) {
            val obj = runCatching { lenientJson.parseToJsonElement(firstText) as? JsonObject }.getOrNull()
            if (obj != null) {
                val statusStr = (obj["status"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                if (!statusStr.isNullOrEmpty() && statusStr.length <= 24) {
                    return normalizeSingleLine(statusStr)
                }
                val okBool = (obj["ok"] as? JsonPrimitive)?.booleanOrNull
                    ?: (obj["success"] as? JsonPrimitive)?.booleanOrNull
                if (okBool != null) {
                    return if (okBool) "ok" else "error"
                }
                val errorElement = obj["error"]
                if (errorElement != null && errorElement !is JsonNull) {
                    val errText = (errorElement as? JsonPrimitive)?.contentOrNull
                    if (errText == null || (errText.isNotBlank() && !errText.equals("false", ignoreCase = true))) {
                        return "error"
                    }
                }
                val exitCode = ((obj["exit_code"] ?: obj["exitCode"]) as? JsonPrimitive)?.intOrNull
                if (exitCode != null) {
                    return if (exitCode == 0) "ok" else "error(exit=$exitCode)"
                }
            }
        }

        val head = firstText.take(200)
        return if (
            head.startsWith("Error", ignoreCase = true) ||
            head.startsWith("Exception", ignoreCase = true) ||
            head.startsWith("Failed", ignoreCase = true) ||
            head.startsWith("[Error", ignoreCase = true)
        ) {
            "error"
        } else {
            "ok"
        }
    }

    private fun isCompletedPrunableTool(part: UIMessagePart): Boolean =
        part is UIMessagePart.Tool &&
            !ContextCompactionPresentation.isDisplayTool(part) &&
            part.isExecuted

    private fun isAlreadyMicroCompacted(part: UIMessagePart.Tool): Boolean {
        val single = part.output.singleOrNull() as? UIMessagePart.Text ?: return false
        return single.text.startsWith(STUB_PREFIX)
    }

    private fun estimatePartsTokens(parts: List<UIMessagePart>): Int =
        parts.sumOf(::estimatePartTokens)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

    @Suppress("DEPRECATION")
    private fun estimatePartTokens(part: UIMessagePart): Long = when (part) {
        is UIMessagePart.Text -> estimateTextTokens(part.text)
        is UIMessagePart.Reasoning -> estimateTextTokens(part.reasoning)
        is UIMessagePart.Tool -> estimateTextTokens(part.toolName) +
            estimateTextTokens(part.input) + part.output.sumOf(::estimatePartTokens)
        is UIMessagePart.ServerTool -> estimateTextTokens(part.toolName) +
            estimateTextTokens(part.input.toString()) + estimateTextTokens(part.output.toString())
        is UIMessagePart.ToolCall -> estimateTextTokens(part.toolName) + estimateTextTokens(part.arguments)
        is UIMessagePart.ToolResult -> estimateTextTokens(part.toolName) +
            estimateTextTokens(part.arguments.toString()) + estimateTextTokens(part.content.toString())
        is UIMessagePart.Document -> MEDIA_PART_TOKENS + estimateTextTokens(part.fileName)
        is UIMessagePart.Image,
        is UIMessagePart.Video,
        is UIMessagePart.Audio,
        UIMessagePart.Search,
            -> MEDIA_PART_TOKENS
    }

    private fun estimateTextTokens(text: String): Long {
        var asciiChars = 0L
        var nonAsciiChars = 0L
        text.forEach { char ->
            if (char.code <= 0x7F) asciiChars++ else nonAsciiChars++
        }
        return nonAsciiChars + (asciiChars + CHARS_PER_TOKEN - 1L) / CHARS_PER_TOKEN
    }

    private fun normalizeSingleLine(text: String): String =
        WHITESPACE_REGEX.replace(text.trim(), " ")

    private fun truncateToMaxChars(text: String, maxChars: Int): String {
        if (maxChars <= 0) return ""
        if (text.length <= maxChars) return text
        if (maxChars <= 3) return text.substring(0, maxChars)
        return text.substring(0, maxChars - 3).trimEnd() + "..."
    }
}
