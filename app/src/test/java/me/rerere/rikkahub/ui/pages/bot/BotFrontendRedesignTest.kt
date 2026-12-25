package me.rerere.rikkahub.ui.pages.bot

import androidx.compose.ui.graphics.Color
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.ArtifactType
import me.rerere.rikkahub.data.bot.BotPrompts
import me.rerere.rikkahub.data.bot.ModelTier
import me.rerere.rikkahub.data.bot.TaskArtifact
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.taskReasoning
import me.rerere.rikkahub.data.db.fts.FTS_HIGHLIGHT_END
import me.rerere.rikkahub.data.db.fts.FTS_HIGHLIGHT_START
import me.rerere.rikkahub.service.isUnsetScratchpadTitle
import me.rerere.rikkahub.service.scratchpadTitleFromParts
import me.rerere.rikkahub.ui.components.message.extractTaskEventId
import me.rerere.rikkahub.ui.components.message.isBackgroundTaskEventText
import me.rerere.rikkahub.ui.pages.search.buildHighlightedSnippet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class BotFrontendRedesignTest {

    @Test
    fun `scratchpadTitleFromParts derives concise zero-LLM title from first user line`() {
        val shortTitle = scratchpadTitleFromParts(listOf(UIMessagePart.Text("  帮我写个周报  \n第二行")))
        assertEquals("帮我写个周报", shortTitle)

        val longText = "请帮我对比今年移动端所有主流 AI Agent 产品的交互差异和架构设计"
        val capped = scratchpadTitleFromParts(listOf(UIMessagePart.Text(longText)), maxChars = 12)
        assertEquals("请帮我对比今年移动端所有…", capped)

        val docFallback = scratchpadTitleFromParts(
            listOf(UIMessagePart.Document(url = "file:///tmp/q4.pdf", fileName = "Q4_Report.pdf", mime = "application/pdf"))
        )
        assertEquals("Q4_Report.pdf", docFallback)

        assertNull(scratchpadTitleFromParts(listOf(UIMessagePart.Text("   \n  "))))
        assertTrue(isUnsetScratchpadTitle(""))
        assertTrue(isUnsetScratchpadTitle("临时对话"))
        assertTrue(isUnsetScratchpadTitle("Temporary Chat"))
        assertFalse(isUnsetScratchpadTitle("帮我写个周报"))
    }

    @Test
    fun `isBackgroundTaskEventText matches all five system event prefixes and extracts task id`() {
        val sampleId = Uuid.parse("11111111-2222-4333-8444-555555555555")
        val completion = "[Task Completed]\ntask_id: $sampleId\ntitle: Research\nstatus: succeeded"
        val clarification = "[系统事件 · 子任务请求澄清]\n任务：订票（ID: $sampleId）\n问题：要哪天？"
        val capability = "[系统事件 · 子任务申请能力授权]\n任务：发邮件（ID: $sampleId）\n申请能力包：privacy_external"
        val cronBrief = "[定时任务简报] 每日新闻\n\n今日要闻"
        val cronFail = "[定时任务失败] 每日新闻 (timeout)"

        assertTrue(isBackgroundTaskEventText(completion))
        assertTrue(isBackgroundTaskEventText(clarification))
        assertTrue(isBackgroundTaskEventText(capability))
        assertTrue(isBackgroundTaskEventText(cronBrief))
        assertTrue(isBackgroundTaskEventText(cronFail))
        assertFalse(isBackgroundTaskEventText("普通用户提问：[括号内容]"))

        assertEquals(sampleId, extractTaskEventId(completion))
        assertEquals(sampleId, extractTaskEventId(clarification))
        assertEquals(sampleId, extractTaskEventId(capability))
        assertNull(extractTaskEventId(cronBrief))
    }

    @Test
    fun `buildHighlightedSnippet preserves literal brackets when control delimiters are present`() {
        val raw = "code arr[0] hits ${FTS_HIGHLIGHT_START}target${FTS_HIGHLIGHT_END} cleanly"
        val annotated = buildHighlightedSnippet(
            snippet = raw,
            highlightBackground = Color.Yellow,
            highlightContent = Color.Black,
        )
        assertEquals("code arr[0] hits target cleanly", annotated.text)
        assertEquals(1, annotated.spanStyles.size)
        val span = annotated.spanStyles.single()
        assertEquals("target", annotated.text.substring(span.start, span.end))

        // Legacy fallback when snippet comes from non-control-char callers
        val legacy = buildHighlightedSnippet(
            snippet = "legacy [match] text",
            highlightBackground = Color.Yellow,
            highlightContent = Color.Black,
        )
        assertEquals("legacy match text", legacy.text)
        assertNotNull(legacy.spanStyles.singleOrNull())
    }

    @Test
    fun `taskReasoning applies deep and fast tier reasoning budgets and falls back safely`() {
        val levels = listOf(ReasoningLevel.OFF, ReasoningLevel.LOW, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH)
        val mainModel = Model(
            modelId = "gpt-main",
            displayName = "Main",
            abilities = listOf(ModelAbility.REASONING),
            supportedReasoningLevels = levels,
        )
        val deepModel = Model(
            modelId = "gpt-deep",
            displayName = "Deep",
            abilities = listOf(ModelAbility.REASONING),
            supportedReasoningLevels = levels,
        )
        val fastModel = Model(
            modelId = "gpt-fast",
            displayName = "Fast",
            abilities = listOf(ModelAbility.REASONING),
            supportedReasoningLevels = levels,
        )
        val overrideModel = Model(
            modelId = "gpt-override",
            displayName = "Override",
            abilities = listOf(ModelAbility.REASONING),
            supportedReasoningLevels = listOf(ReasoningLevel.LOW, ReasoningLevel.MEDIUM),
        )
        val provider = ProviderSetting.OpenAI(
            enabled = true,
            name = "TestProvider",
            models = listOf(mainModel, deepModel, fastModel, overrideModel),
        )
        val settings = Settings(
            providers = listOf(provider),
            chatModelId = mainModel.id,
            fastModelId = fastModel.id,
            deepModelId = deepModel.id,
            defaultChatReasoning = ReasoningLevel.LOW,
            modelReasoningLevels = mapOf(
                mainModel.id to ReasoningLevel.LOW,
                deepModel.id to ReasoningLevel.LOW,
                overrideModel.id to ReasoningLevel.MEDIUM,
            ),
            fastModelReasoningLevel = ReasoningLevel.OFF,
            deepModelReasoningLevel = ReasoningLevel.HIGH,
        )

        // Deep tier task uses deepModelReasoningLevel instead of main/per-model chat level
        assertEquals(ReasoningLevel.HIGH, settings.taskReasoning(deepModel, ModelTier.DEEP))
        // Fast tier task uses fastModelReasoningLevel
        assertEquals(ReasoningLevel.OFF, settings.taskReasoning(fastModel, ModelTier.FAST))
        // Main chat / balanced task keeps chatReasoning
        assertEquals(ReasoningLevel.LOW, settings.taskReasoning(mainModel, ModelTier.BALANCED))
        assertEquals(ReasoningLevel.LOW, settings.taskReasoning(deepModel, null))
        // Explicit override model on a DEEP task uses its own chatReasoning, not deepModelReasoningLevel
        assertEquals(ReasoningLevel.MEDIUM, settings.taskReasoning(overrideModel, ModelTier.DEEP))
        // When deepModelId is unset (follow main), DEEP tier falls back to main model reasoning
        val followMain = settings.copy(deepModelId = null)
        assertEquals(ReasoningLevel.LOW, followMain.taskReasoning(mainModel, ModelTier.DEEP))
    }

    @Test
    fun `formatContextUsage renders compact token count and percentage`() {
        assertEquals("100.0K (10%)", formatContextUsage(100_000L, 1_000_000))
        assertEquals("12.8K (10%)", formatContextUsage(12_800L, 128_000))
        assertEquals("1.5M (75%)", formatContextUsage(1_500_000L, 2_000_000))
        assertEquals("640 (1%)", formatContextUsage(640L, 100_000))
        assertEquals("0 (0%)", formatContextUsage(0L, 128_000))
    }

    @Test
    fun `detectHighlightLanguage and artifact classification identify code markdown and html`() {
        assertEquals("python", detectHighlightLanguage("/workspace/analyze.py", null))
        assertEquals("markdown", detectHighlightLanguage("/tmp/report.md", null))
        assertEquals("xml", detectHighlightLanguage("/workspace/index.html", "text/html"))
        assertEquals("kotlin", detectHighlightLanguage("MainActivity.kt", null))
        assertEquals("dockerfile", detectHighlightLanguage("/workspace/Dockerfile", null))
        assertEquals("json", detectHighlightLanguage("/tmp/out.bin", "application/json"))

        val taskId = Uuid.parse("22222222-3333-4444-8555-666666666666")
        val htmlArt = TaskArtifact(
            id = "art_html",
            taskConversationId = taskId,
            type = ArtifactType.FILE,
            title = "Dashboard",
            description = "",
            uriOrPath = "/workspace/dashboard.html",
        )
        val mdReportArt = TaskArtifact(
            id = "art_md",
            taskConversationId = taskId,
            type = ArtifactType.TEXT,
            title = "Q4 Analysis",
            description = "",
            content = "# Heading",
            mimeType = "text/markdown",
        )
        val pyArt = TaskArtifact(
            id = "art_py",
            taskConversationId = taskId,
            type = ArtifactType.FILE,
            title = "script.py",
            description = "",
            uriOrPath = "/workspace/script.py",
        )
        assertTrue(isHtmlArtifact(htmlArt))
        assertFalse(isMarkdownArtifact(htmlArt))
        assertTrue(isMarkdownArtifact(mdReportArt))
        assertFalse(isHtmlArtifact(mdReportArt))
        assertFalse(isMarkdownArtifact(pyArt))
        assertFalse(isHtmlArtifact(pyArt))

        val workerPrompt = BotPrompts.buildTaskWorkerStablePrompt()
        assertTrue(workerPrompt.contains("report-style Markdown"))
        assertTrue(workerPrompt.contains("type=\"text\""))
    }
}
