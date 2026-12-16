package me.rerere.rikkahub.data.model

import java.time.Instant
import kotlin.uuid.Uuid

data class ConversationCompaction(
    val conversationId: Uuid,
    val summary: String,
    val tailStartNodeId: Uuid?,
    val sourceEndNodeId: Uuid,
    val summaryModelId: Uuid,
    val isAuto: Boolean,
    val sourceTokenEstimate: Int,
    val createdAt: Instant,
    val microCompactWatermarkNodeId: Uuid? = null,
    val pendingSummary: String? = null,
    val pendingSourceEndNodeId: Uuid? = null,
    val pendingTailStartNodeId: Uuid? = null,
    val pendingSourceTokenEstimate: Int = 0,
) {
    /** True when a formal summary has been promoted and is actively replacing the compacted prefix. */
    val hasActiveSummary: Boolean
        get() = summary.isNotBlank()

    /** True when a background shadow summary is staged and awaiting atomic promotion. */
    val hasPendingSummary: Boolean
        get() = !pendingSummary.isNullOrBlank() && pendingSourceEndNodeId != null
}
