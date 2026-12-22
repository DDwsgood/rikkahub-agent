package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class CronJobWorkerAssistantPinningTest {
    private fun job(assistantId: String) = ScheduledJobEntity(
        id = "job-1",
        name = "Daily report",
        prompt = "summarize",
        assistantId = assistantId,
        scheduleType = "cron",
        cronExpression = "0 9 * * *",
        createdAtMs = 1L,
    )

    @Test
    fun `bot mode pins legacy job to Main Bot regardless of stored assistantId`() {
        val legacyId = Uuid.random()
        val legacy = Assistant(id = legacyId, name = "Legacy")
        val main = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")
        val settings = Settings(
            botModeMigrated = true,
            assistantId = legacyId,
            assistants = listOf(legacy, main),
        )
        val legacyJob = job(legacyId.toString())
        assertEquals(
            "Bot-mode cron jobs must run as the Main Bot",
            DEFAULT_ASSISTANT_ID,
            resolveScheduledJobAssistantId(legacyJob, settings),
        )
        assertEquals(main, resolveScheduledJobAssistant(legacyJob, settings))
    }

    @Test
    fun `pre-migration jobs keep their per-job assistant`() {
        val legacyId = Uuid.random()
        val legacy = Assistant(id = legacyId, name = "Legacy")
        val main = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")
        val settings = Settings(
            botModeMigrated = false,
            assistantId = main.id,
            assistants = listOf(main, legacy),
        )
        val legacyJob = job(legacyId.toString())
        assertEquals(legacyId, resolveScheduledJobAssistantId(legacyJob, settings))
        assertEquals(legacy, resolveScheduledJobAssistant(legacyJob, settings))
    }

    @Test
    fun `malformed legacy assistant id fails safely but bot mode still pins to Main Bot`() {
        val main = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Main Bot")
        val malformed = job("not-a-uuid")
        val legacySettings = Settings(botModeMigrated = false, assistants = listOf(main))
        assertNull(resolveScheduledJobAssistantId(malformed, legacySettings))
        assertNull(resolveScheduledJobAssistant(malformed, legacySettings))

        val botSettings = Settings(botModeMigrated = true, assistants = listOf(main))
        assertEquals(DEFAULT_ASSISTANT_ID, resolveScheduledJobAssistantId(malformed, botSettings))
        assertEquals(main, resolveScheduledJobAssistant(malformed, botSettings))
    }
}
