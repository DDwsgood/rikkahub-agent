package me.rerere.rikkahub.data.ai.tools

import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

/** The same device snapshot for get_time_info and the read-only widget clock. */
internal fun deviceTime(now: ZonedDateTime = ZonedDateTime.now()): Map<String, Any> {
    val time = now.toLocalTime().withNano(0)
    return mapOf(
        "year" to now.year, "month" to now.monthValue, "day" to now.dayOfMonth,
        "weekday" to now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault()),
        "weekday_en" to now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH),
        "weekday_index" to now.dayOfWeek.value,
        "date" to now.toLocalDate().toString(), "time" to time.toString(),
        "datetime" to now.withNano(0).toString(), "timezone" to now.zone.id,
        "utc_offset" to now.offset.id, "timestamp_ms" to now.toInstant().toEpochMilli(),
    )
}
