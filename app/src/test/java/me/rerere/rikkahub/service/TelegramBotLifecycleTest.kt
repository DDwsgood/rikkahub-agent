package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure lifecycle wiring tests: manual bot enable/disable keeps the periodic health worker in sync. */
class TelegramBotLifecycleTest {

    @Test
    fun `starting the bot starts service then schedules health worker`() {
        val events = mutableListOf<String>()
        runTelegramBotStartActions(
            context = "ctx",
            startService = { ctx -> events += "start:$ctx" },
            scheduleHealthWorker = { ctx -> events += "schedule:$ctx" },
        )
        assertEquals(listOf("start:ctx", "schedule:ctx"), events)
    }

    @Test
    fun `repeated manual enable invokes idempotent schedule each time`() {
        val events = mutableListOf<String>()
        repeat(2) {
            runTelegramBotStartActions(
                context = Unit,
                startService = { events += "start" },
                scheduleHealthWorker = { events += "schedule" },
            )
        }
        assertEquals(listOf("start", "schedule", "start", "schedule"), events)
    }

    @Test
    fun `stopping the bot stops service then cancels health worker`() {
        val events = mutableListOf<String>()
        runTelegramBotStopActions(
            context = "ctx",
            stopService = { ctx -> events += "stop:$ctx" },
            cancelHealthWorker = { ctx -> events += "cancel:$ctx" },
        )
        assertEquals(listOf("stop:ctx", "cancel:ctx"), events)
    }

    @Test
    fun `start failure does not schedule health worker`() {
        val events = mutableListOf<String>()
        val thrown = runCatching {
            runTelegramBotStartActions(
                context = Unit,
                startService = { throw IllegalStateException("no foreground ticket") },
                scheduleHealthWorker = { events += "schedule" },
            )
        }.exceptionOrNull()
        assertEquals("no foreground ticket", thrown?.message)
        assertEquals(emptyList<String>(), events)
    }
}
