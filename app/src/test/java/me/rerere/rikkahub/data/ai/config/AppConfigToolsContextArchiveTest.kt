package me.rerere.rikkahub.data.ai.config

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.model.ContextArchiveSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `app_config_get`/`app_config_patch` expose Settings.contextArchive as a nested
 * `compaction.context_archive` object with an `HH:mm` day cutoff.
 */
class AppConfigToolsContextArchiveTest {

    @Test
    fun `day cutoff is rendered and parsed as HH mm within one day`() {
        assertEquals("04:00", formatDayCutoff(4 * 60))
        assertEquals("23:59", formatDayCutoff(1_439))
        assertEquals("00:00", formatDayCutoff(-30))
        assertEquals("23:59", formatDayCutoff(5_000))

        assertEquals(4 * 60, parseDayCutoffMinutes("04:00"))
        assertEquals(23 * 60 + 30, parseDayCutoffMinutes(" 23:30 "))
        assertNull(parseDayCutoffMinutes("24:00"))
        assertNull(parseDayCutoffMinutes("12:60"))
        assertNull(parseDayCutoffMinutes("1230"))
        assertNull(parseDayCutoffMinutes("noon"))
    }

    @Test
    fun `context_archive patch is partial, normalized, and reports each changed key`() {
        val changed = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val patched = applyContextArchivePatch(
            current = ContextArchiveSettings(),
            obj = buildJsonObject {
                put("idle_minutes", 5)
                put("idle_min_tokens_k", 5_000)
                put("day_cutoff", "23:30")
                put("log_days", 99)
                put("task_summary_days", 0)
            },
            changed = changed,
            warnings = warnings,
        )

        assertEquals(ContextArchiveSettings.IDLE_MINUTES_RANGE.first, patched.idleMinutes)
        assertEquals(ContextArchiveSettings.IDLE_MIN_TOKENS_K_RANGE.last, patched.idleMinTokensK)
        assertEquals(23 * 60 + 30, patched.dayCutoffMinutes)
        assertEquals(ContextArchiveSettings.LOG_DAYS_RANGE.last, patched.logDays)
        assertEquals(ContextArchiveSettings.TASK_SUMMARY_DAYS_RANGE.first, patched.taskSummaryDays)
        // Untouched fields keep their previous values.
        assertEquals(true, patched.idleEnabled)
        assertEquals(true, patched.overnightEnabled)
        assertEquals(ContextArchiveSettings().idleKeepTurns, patched.idleKeepTurns)
        assertTrue(warnings.isEmpty())
        assertTrue(changed.contains("compaction.context_archive.day_cutoff=23:30"))
        assertTrue(changed.contains("compaction.context_archive.idle_minutes=10"))
        assertEquals(5, changed.size)
    }

    @Test
    fun `invalid day cutoff is ignored while other keys still apply`() {
        val changed = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val patched = applyContextArchivePatch(
            current = ContextArchiveSettings(),
            obj = buildJsonObject {
                put("day_cutoff", "25:00")
                put("idle_keep_turns", 7)
                put("overnight_enabled", false)
            },
            changed = changed,
            warnings = warnings,
        )

        assertEquals(ContextArchiveSettings().dayCutoffMinutes, patched.dayCutoffMinutes)
        assertEquals(7, patched.idleKeepTurns)
        assertEquals(false, patched.overnightEnabled)
        assertEquals(1, warnings.size)
        assertTrue(changed.none { it.contains("day_cutoff") })
        assertEquals(2, changed.size)
    }

    @Test
    fun `read payload exposes every snake_case context archive key`() {
        val json = buildContextArchiveJson(ContextArchiveSettings())
        assertEquals(true, json["idle_enabled"]!!.jsonPrimitive.boolean)
        assertEquals(120, json["idle_minutes"]!!.jsonPrimitive.int)
        assertEquals(40, json["idle_min_tokens_k"]!!.jsonPrimitive.int)
        assertEquals(2, json["idle_keep_turns"]!!.jsonPrimitive.int)
        assertEquals(true, json["overnight_enabled"]!!.jsonPrimitive.boolean)
        assertEquals("04:00", json["day_cutoff"]!!.jsonPrimitive.content)
        assertEquals(3, json["log_days"]!!.jsonPrimitive.int)
        assertEquals(14, json["task_summary_days"]!!.jsonPrimitive.int)
    }
}
