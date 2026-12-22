package me.rerere.rikkahub.data.ai.transformers

import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.time.toJavaInstant

/**
 * 时间提醒注入转换器
 *
 * 在时间间隔较大的消息之前自动注入 <time_reminder>，帮助 AI 了解对话的时间间隔。
 * 输出使用固定的 UTC 解释 + Locale.US，避免设备时区/语言变化导致提示词前缀抖动。
 */
object TimeReminderTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!ctx.assistant.enableTimeReminder) return messages
        return applyTimeReminder(messages, ctx.assistant.timeReminderIntervalMinutes)
    }
}

internal fun applyTimeReminder(
    messages: List<UIMessage>,
    intervalMinutes: Int = 60,
): List<UIMessage> {
    val thresholdSeconds = intervalMinutes.coerceAtLeast(1).toLong() * 60
    val result = mutableListOf<UIMessage>()
    // createdAt is stored as a wall-clock LocalDateTime; interpreting it in UTC and
    // formatting in UTC preserves those clock fields exactly while staying independent of
    // the device's current timezone/locale.
    val tz = TimeZone.UTC

    var firstUserFound = false
    var lastNonSyntheticInstant: Instant? = null
    for (i in messages.indices) {
        val current = messages[i]
        if (current.isSynthetic) {
            result.add(current)
            continue
        }
        val currInstant = current.createdAt.toInstant(tz)
        if (current.role == MessageRole.USER) {
            if (!firstUserFound) {
                firstUserFound = true
                result.add(buildTimeReminderMessage(null, currInstant))
            } else {
                val prevInstant = lastNonSyntheticInstant
                if (prevInstant != null) {
                    val gapSeconds = (currInstant - prevInstant).inWholeSeconds
                    if (gapSeconds > thresholdSeconds) {
                        result.add(buildTimeReminderMessage(gapSeconds, currInstant))
                    }
                }
            }
        }
        result.add(current)
        lastNonSyntheticInstant = currInstant
    }

    return result
}

private val REMINDER_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

private fun buildTimeReminderMessage(gapSeconds: Long?, instant: Instant): UIMessage {
    val javaInstant = instant.toJavaInstant()
    val zoned = javaInstant.atZone(ZoneOffset.UTC)
    val dayOfWeek = zoned.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US)
    val timeStr = REMINDER_TIME_FORMATTER.format(zoned)
    val content = if (gapSeconds != null) {
        val gapText = formatGap(gapSeconds)
        "<time_reminder>Current time: $dayOfWeek, $timeStr ($gapText since last message)</time_reminder>"
    } else {
        "<time_reminder>Current time: $dayOfWeek, $timeStr</time_reminder>"
    }
    return UIMessage.user(content).copy(isSynthetic = true)
}

private fun formatGap(seconds: Long): String {
    return when {
        seconds < 3600 -> "${seconds / 60} min"
        seconds < 86400 -> "${seconds / 3600} h"
        else -> "${seconds / 86400} d"
    }
}
