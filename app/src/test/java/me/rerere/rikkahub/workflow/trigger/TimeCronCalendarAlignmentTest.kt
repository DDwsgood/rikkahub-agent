package me.rerere.rikkahub.workflow.trigger

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicLong

/**
 * Pins calendar-boundary semantics for time_cron:
 *  - @hourly / @daily / @midnight / @weekly initial fires align to :00 / 00:00 / Sunday 00:00
 *    instead of now+period;
 *  - standard nicknames take the calendar one-shot renewal path (same as 5-field cron) so
 *    subsequent fires re-align across DST wall-clock boundaries;
 *  - @every duration aliases retain interval-from-now semantics.
 */
class TimeCronCalendarAlignmentTest {

    private fun ms(zdt: ZonedDateTime): Long = zdt.toInstant().toEpochMilli()

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int, zone: ZoneId): Long =
        ms(ZonedDateTime.of(year, month, day, hour, minute, second, 0, zone))

    @Test
    fun `hourly first fire aligns to next top of hour`() {
        val utc = ZoneId.of("UTC")
        val now = at(2026, 6, 1, 10, 15, 30, utc)
        val next = TimeCronTriggerFamily.computeNextFireMs(
            TriggerSpec.TimeCron(cron = "@hourly"),
            utc,
            now,
        )
        assertEquals(at(2026, 6, 1, 11, 0, 0, utc), next)
    }

    @Test
    fun `daily and midnight first fire align to next local midnight`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = at(2026, 6, 1, 15, 30, 0, zone)
        val expected = at(2026, 6, 2, 0, 0, 0, zone)
        for (expr in listOf("@daily", "@midnight")) {
            val next = TimeCronTriggerFamily.computeNextFireMs(
                TriggerSpec.TimeCron(cron = expr),
                zone,
                now,
            )
            assertEquals("$expr must align to local midnight", expected, next)
        }
    }

    @Test
    fun `weekly first fire aligns to Sunday midnight`() {
        val utc = ZoneId.of("UTC")
        // 2026-06-01 is Monday.
        val now = at(2026, 6, 1, 12, 0, 0, utc)
        val next = TimeCronTriggerFamily.computeNextFireMs(
            TriggerSpec.TimeCron(cron = "@weekly"),
            utc,
            now,
        )
        val nextZdt = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(next), utc)
        assertEquals(java.time.DayOfWeek.SUNDAY, nextZdt.dayOfWeek)
        assertEquals(0, nextZdt.hour)
        assertEquals(0, nextZdt.minute)
        assertEquals(at(2026, 6, 7, 0, 0, 0, utc), next)
    }

    @Test
    fun `daily and weekly consecutive calendar fires respect DST transitions`() {
        val ny = ZoneId.of("America/New_York")
        // 2026-03-08 02:00 is the US spring-forward transition (day is 23h long).
        val beforeTransition = at(2026, 3, 7, 15, 30, 0, ny)
        val firstDaily = TimeCronTriggerFamily.computeNextFireMs(
            TriggerSpec.TimeCron(cron = "@daily", timezone = "America/New_York"),
            ny,
            beforeTransition,
        )
        val mar8MidnightEst = at(2026, 3, 8, 0, 0, 0, ny)
        assertEquals(mar8MidnightEst, firstDaily)
        val secondDaily = TimeCronTriggerFamily.computeNextFireMs(
            TriggerSpec.TimeCron(cron = "@daily", timezone = "America/New_York"),
            ny,
            firstDaily,
        )
        val mar9MidnightEdt = at(2026, 3, 9, 0, 0, 0, ny)
        assertEquals(mar9MidnightEdt, secondDaily)
        assertEquals("DST day is 23h, not 24h", 23L * 60 * 60 * 1000, secondDaily - firstDaily)

        val firstWeekly = TimeCronTriggerFamily.computeNextFireMs(
            TriggerSpec.TimeCron(cron = "@weekly", timezone = "America/New_York"),
            ny,
            beforeTransition,
        )
        assertEquals(mar8MidnightEst, firstWeekly)
        val secondWeekly = TimeCronTriggerFamily.computeNextFireMs(
            TriggerSpec.TimeCron(cron = "@weekly", timezone = "America/New_York"),
            ny,
            firstWeekly,
        )
        val mar15MidnightEdt = at(2026, 3, 15, 0, 0, 0, ny)
        assertEquals(mar15MidnightEdt, secondWeekly)
        assertEquals("DST week is 167h, not 168h", 167L * 60 * 60 * 1000, secondWeekly - firstWeekly)
    }

    @Test
    fun `every duration aliases keep interval-from-now semantics`() {
        val utc = ZoneId.of("UTC")
        val now = at(2026, 6, 1, 10, 17, 30, utc)
        val spec = TriggerSpec.TimeCron(cron = "@every 30m")
        assertEquals(30L * 60 * 1000, TimeCronTriggerFamily.derivePeriodMs(spec))
        assertEquals(now + 30L * 60 * 1000, TimeCronTriggerFamily.computeNextFireMs(spec, utc, now))
    }

    @Test
    fun `standard nicknames use one-shot calendar renewal path`() {
        for (expr in listOf("@hourly", "@daily", "@midnight", "@weekly")) {
            val spec = TriggerSpec.TimeCron(cron = expr)
            assertNull(
                "$expr must use the calendar one-shot renewal path, not periodic fixed period",
                TimeCronTriggerFamily.derivePeriodMs(spec),
            )
        }
    }

    private class RecordingWorkAdapter : TimeCronWorkAdapter {
        val oneShotDelaysMs = mutableListOf<Long>()
        var periodicEnqueues = 0
        val activeRenewalTags = mutableSetOf<String>()

        override suspend fun queryLegacyEntries(workflowId: String) = emptyList<TimeCronPolicy.LegacyWorkEntry>()
        override suspend fun cancelLegacyWork(workflowId: String) = Unit
        override suspend fun cancelOneShotWork(workflowId: String) = Unit
        override suspend fun enqueuePeriodic(
            workflowId: String,
            periodMs: Long,
            delayMs: Long,
            policy: ExistingPeriodicWorkPolicy,
        ) {
            periodicEnqueues++
        }

        override suspend fun enqueueOneShot(
            workflowId: String,
            delayMs: Long,
            policy: ExistingWorkPolicy,
            renewalTag: String?,
        ) {
            oneShotDelaysMs += delayMs
            if (!renewalTag.isNullOrBlank()) activeRenewalTags += renewalTag
        }

        override suspend fun hasActiveRenewal(workflowId: String, renewalTag: String): Boolean =
            renewalTag in activeRenewalTags

        override suspend fun isWorkRequestFinished(workId: String): Boolean = true
    }

    private class InMemorySlotStore : TimeCronFiredSlotStore {
        private val map = linkedMapOf<String, TimeCronSlotCheckpoint>()
        override suspend fun get(slotKey: String): TimeCronSlotCheckpoint? = map[slotKey]
        override suspend fun allCheckpoints(): List<TimeCronSlotCheckpoint> = map.values.toList()
        override suspend fun upsert(checkpoint: TimeCronSlotCheckpoint) {
            map[checkpoint.slotKey] = checkpoint
        }
        override suspend fun removeConfirmedFinished(finishedSlotKeys: Set<String>) {
            finishedSlotKeys.forEach { map.remove(it) }
        }
    }

    @Test
    fun `scheduled nickname one-shot initial and renewal delays align across DST`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val adapter = RecordingWorkAdapter()
        val store = InMemorySlotStore()
        val ny = ZoneId.of("America/New_York")
        val now = AtomicLong(at(2026, 3, 7, 15, 30, 0, ny))
        val wf = WorkflowDefinition(
            id = "wf-daily-dst",
            name = "daily dst",
            trigger = TriggerSpec.TimeCron(cron = "@daily", timezone = "America/New_York"),
            actions = emptyList(),
            enabled = true,
            updatedAtMs = 1000L,
        )
        val family = TimeCronTriggerFamily(
            scope = scope,
            workAdapter = adapter,
            firedSlotStore = store,
            syncRetryDelaysMs = longArrayOf(),
            repoFallbackLookup = { if (it == wf.id) wf else null },
            nowMs = { now.get() },
        )
        var fireCount = 0
        try {
            family.sync(listOf(wf), TriggerFireCallback { _, _ -> fireCount++ })
            val mar8MidnightEst = at(2026, 3, 8, 0, 0, 0, ny)
            assertEquals(0, adapter.periodicEnqueues)
            assertEquals(listOf(mar8MidnightEst - now.get()), adapter.oneShotDelaysMs)

            // Fire the Mar 8 midnight slot 5s late; renewal must target Mar 9 midnight EDT
            // (23h after Mar 8 midnight), not now+24h.
            now.set(mar8MidnightEst + 5_000L)
            family.onWorkerFired(wf.id, workerExecutionId = "slot-mar8", requestIsPeriodic = false)
            val mar9MidnightEdt = at(2026, 3, 9, 0, 0, 0, ny)
            assertEquals(1, fireCount)
            assertEquals(0, adapter.periodicEnqueues)
            assertEquals(2, adapter.oneShotDelaysMs.size)
            assertEquals(mar9MidnightEdt - now.get(), adapter.oneShotDelaysMs.last())
            assertTrue(
                "renewal delay after spring-forward must be < 24h",
                adapter.oneShotDelaysMs.last() < 24L * 60 * 60 * 1000,
            )
        } finally {
            family.shutdown()
            scope.cancel()
        }
    }

    @Test
    fun `scheduled hourly and weekly initial enqueue delays align to calendar boundaries`() = runBlocking {
        val utc = ZoneId.of("UTC")
        val cases = listOf(
            TriggerSpec.TimeCron(cron = "@hourly", timezone = "UTC") to
                (at(2026, 6, 1, 10, 15, 30, utc) to at(2026, 6, 1, 11, 0, 0, utc)),
            TriggerSpec.TimeCron(cron = "@weekly", timezone = "UTC") to
                (at(2026, 6, 1, 12, 0, 0, utc) to at(2026, 6, 7, 0, 0, 0, utc)),
        )
        for ((idx, pair) in cases.withIndex()) {
            val spec = pair.first
            val (nowValue, expectedFire) = pair.second
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val adapter = RecordingWorkAdapter()
            val now = AtomicLong(nowValue)
            val wf = WorkflowDefinition(
                id = "wf-align-$idx",
                name = "align $idx",
                trigger = spec,
                actions = emptyList(),
                enabled = true,
                updatedAtMs = 1000L,
            )
            val family = TimeCronTriggerFamily(
                scope = scope,
                workAdapter = adapter,
                firedSlotStore = InMemorySlotStore(),
                syncRetryDelaysMs = longArrayOf(),
                repoFallbackLookup = { if (it == wf.id) wf else null },
                nowMs = { now.get() },
            )
            try {
                family.sync(listOf(wf), TriggerFireCallback { _, _ -> })
                assertEquals("periodic must not be used for ${spec.cron}", 0, adapter.periodicEnqueues)
                assertEquals(
                    "initial delay for ${spec.cron} must align to calendar boundary",
                    expectedFire - nowValue,
                    adapter.oneShotDelaysMs.single(),
                )
            } finally {
                family.shutdown()
                scope.cancel()
            }
        }
    }
}
