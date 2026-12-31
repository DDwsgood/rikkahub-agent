package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.TaskPresentationMode
import me.rerere.rikkahub.data.bot.TaskSession
import me.rerere.rikkahub.data.bot.TaskSessionStatus
import me.rerere.rikkahub.data.bot.TaskTriggerSource
import me.rerere.rikkahub.data.db.dao.UsageBucket
import me.rerere.rikkahub.data.db.entity.UsageRecordEntity
import me.rerere.rikkahub.ui.pages.stats.UsagePeriod
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import kotlin.uuid.Uuid

class UsageRecorderTest {
    private val setting = ProviderSetting.OpenAI()
    private val params = TextGenerationParams(model = Model(modelId = "team-alpha"))
    private val task = TaskSession(
        conversationId = Uuid.random(), parentConversationId = Uuid.random(), agentRunId = "run",
        sessionKind = SessionKind.TASK, triggerSource = TaskTriggerSource.USER_DISPATCH,
        title = "secret", modelTier = ModelTier.BALANCED,
        resolvedModelId = null, grantedPacks = emptySet(),
        presentationMode = TaskPresentationMode.INTERNAL_REPORT,
        status = TaskSessionStatus.RUNNING, createdAtMs = 1, updatedAtMs = 1,
    )

    @Test fun `retry cancellation and unknown reports count once per attempt and exclude scratchpad`() = runTest {
        val rows = mutableListOf<UsageRecordEntity>()
        val recorder = UsageRecorder(this) { rows += it }
        var attempts = 0
        val fake = object : Provider<ProviderSetting.OpenAI> {
            override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()
            override suspend fun generateImage(providerSetting: ProviderSetting, params: ImageGenerationParams): Nothing =
                error("Unexpected image request")
            override suspend fun generateText(
                providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams,
            ) = TextGenerationResult(id = "1", model = params.model.modelId, message = UIMessage.assistant("secret"), usage = null)

            override suspend fun streamText(
                providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams,
            ) = flow<StreamChunk> {
                if (attempts++ == 0) error("retry")
                emit(StreamChunk.Usage(TokenUsage(promptTokens = 40)))
                emit(StreamChunk.Usage(TokenUsage(promptTokens = 100, completionTokens = 7, cachedTokens = 4)))
            }
        }
        val provider = recorder.wrap(fake, usageTag(UsageSource.CHAT, task, "TELEGRAM"))
        val stream = provider.streamText(setting, emptyList(), params)
        stream.retry(1).toList()
        stream.take(1).toList()
        provider.generateText(setting, emptyList(), params)
        val privateTag = usageTag(UsageSource.CHAT, task.copy(sessionKind = SessionKind.SCRATCHPAD), "APP")
        assertNull(privateTag)
        assertSame(fake, recorder.wrap(fake, privateTag))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(null, 100, 40, null), rows.map { it.promptTokens })
        assertEquals(7, rows[1].completionTokens)
        assertEquals(4, rows[1].cachedTokens)
        assertTrue(rows.all { it.source == "WORKER" && it.channel == "TELEGRAM" && it.taskId == task.conversationId.toString() })
        assertFalse(rows.toString().contains("secret"))
    }

    @Test fun `daily totals include worker once and do not add cache hits or unknown requests`() {
        val day = LocalDate.of(2026, 12, 30)
        val row = UsageBucket(day.toString(), "1", "alias", "CHAT", "APP", 1, 1, 100, 0, 40)
        val usage = UsagePeriod(day, 3, listOf(row,
            row.copy(day = day.plusDays(1).toString(), source = "WORKER", channel = "CRON", input = 700),
            row.copy(input = 0, cached = 0, reported = 0)))
        assertEquals(800L, usage.total)
        assertEquals(700L, usage.worker)
        assertEquals(3L, usage.requests)
        assertEquals(2L, usage.reported)
        assertEquals(listOf(100L, 700L, 0L), usage.daily)
        assertEquals(800L, usage.models.single().second)
    }
}
