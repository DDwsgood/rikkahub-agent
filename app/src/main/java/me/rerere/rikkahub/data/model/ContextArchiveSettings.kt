package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable

/**
 * Main Bot context housekeeping. These settings only decide when finished turns stop being sent
 * verbatim; the size-based compaction ceilings used during long tasks are configured separately.
 */
@Serializable
data class ContextArchiveSettings(
    val idleEnabled: Boolean = true,
    val idleMinutes: Int = 120,
    val idleMinTokensK: Int = 40,
    val idleKeepTurns: Int = 2,
    val overnightEnabled: Boolean = true,
    /** Local time of day, in minutes after midnight, at which a new day starts. */
    val dayCutoffMinutes: Int = 4 * 60,
    val logDays: Int = 3,
    val taskSummaryDays: Int = 14,
) {
    fun normalized(): ContextArchiveSettings = copy(
        idleMinutes = idleMinutes.coerceIn(IDLE_MINUTES_RANGE),
        idleMinTokensK = idleMinTokensK.coerceIn(IDLE_MIN_TOKENS_K_RANGE),
        idleKeepTurns = idleKeepTurns.coerceIn(IDLE_KEEP_TURNS_RANGE),
        dayCutoffMinutes = dayCutoffMinutes.coerceIn(DAY_CUTOFF_MINUTES_RANGE),
        logDays = logDays.coerceIn(LOG_DAYS_RANGE),
        taskSummaryDays = taskSummaryDays.coerceIn(TASK_SUMMARY_DAYS_RANGE),
    )

    companion object {
        val IDLE_MINUTES_RANGE = 10..1_440
        val IDLE_MIN_TOKENS_K_RANGE = 0..1_000
        val IDLE_KEEP_TURNS_RANGE = 0..20
        val DAY_CUTOFF_MINUTES_RANGE = 0..1_439
        val LOG_DAYS_RANGE = 1..30
        val TASK_SUMMARY_DAYS_RANGE = 1..90
    }
}
