package me.rerere.ai.core

import kotlinx.serialization.Serializable

/**
 * Usage of the most recent model request that contributed to a message. One assistant message
 * can span several requests (a tool-calling turn); the `prior*` fields hold the sum of the
 * earlier ones. Context-size decisions read the plain fields, spending reads [accumulated].
 */
@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val totalTokens: Int = 0,
    // Provider-reported generation cost in USD (OpenRouter `usage.cost`). Null when the
    // provider doesn't report it. Nullable + defaulted so older persisted messages decode fine.
    val cost: Double? = null,
    val priorPromptTokens: Long = 0,
    val priorCompletionTokens: Long = 0,
    val priorCachedTokens: Long = 0,
    val priorCost: Double? = null,
)

/** Total usage of every request behind a message, expressed as a single request. */
fun TokenUsage.accumulated(): TokenUsage {
    if (priorPromptTokens == 0L && priorCompletionTokens == 0L && priorCachedTokens == 0L && priorCost == null) {
        return this
    }
    val prompt = (priorPromptTokens + promptTokens).toIntSaturated()
    val completion = (priorCompletionTokens + completionTokens).toIntSaturated()
    return TokenUsage(
        promptTokens = prompt,
        completionTokens = completion,
        cachedTokens = (priorCachedTokens + cachedTokens).toIntSaturated(),
        totalTokens = (prompt.toLong() + completion).toIntSaturated(),
        cost = sumCost(priorCost, cost),
    )
}

/**
 * Records the first usage report of a new request on a message that may already carry usage.
 * Later reports of the same request go through [merge], because providers restate running
 * totals within one request.
 */
fun TokenUsage?.startRequest(first: TokenUsage): TokenUsage {
    val current = (null as TokenUsage?).merge(first)
    if (this == null) return current
    return current.copy(
        priorPromptTokens = priorPromptTokens + promptTokens + first.priorPromptTokens,
        priorCompletionTokens = priorCompletionTokens + completionTokens + first.priorCompletionTokens,
        priorCachedTokens = priorCachedTokens + cachedTokens + first.priorCachedTokens,
        priorCost = sumCost(sumCost(priorCost, cost), first.priorCost),
    )
}

internal fun TokenUsage.hasReportedValues(): Boolean =
    promptTokens > 0 || completionTokens > 0 || cachedTokens > 0 || cost != null

private fun sumCost(a: Double?, b: Double?): Double? = if (a == null) b else a + (b ?: 0.0)

private fun Long.toIntSaturated(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val promptTokens = if (other.promptTokens > 0) {
        other.promptTokens
    } else {
        this?.promptTokens ?: 0
    }
    val completionTokens = if (other.completionTokens > 0) {
        other.completionTokens
    } else {
        this?.completionTokens ?: 0
    }
    val totalTokens = promptTokens + completionTokens
    val cachedTokens = if (other.cachedTokens > 0) {
        other.cachedTokens
    } else {
        this?.cachedTokens ?: 0
    }
    val cost = other.cost ?: this?.cost
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = totalTokens,
        cachedTokens = cachedTokens,
        cost = cost,
        priorPromptTokens = this?.priorPromptTokens ?: other.priorPromptTokens,
        priorCompletionTokens = this?.priorCompletionTokens ?: other.priorCompletionTokens,
        priorCachedTokens = this?.priorCachedTokens ?: other.priorCachedTokens,
        priorCost = if (this != null) this.priorCost else other.priorCost,
    )
}
