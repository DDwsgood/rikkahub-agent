package me.rerere.rikkahub.data.bot

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunDao
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.CompactedMessageView
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.LoopGuard
import me.rerere.rikkahub.data.ai.PriorToolCall
import me.rerere.rikkahub.data.ai.RetryWindowBudget
import me.rerere.rikkahub.data.ai.SystemPromptBuilder
import me.rerere.rikkahub.data.ai.TASK_GENERATION_MAX_RETRIES
import me.rerere.rikkahub.data.ai.TASK_GENERATION_RETRY_WINDOW_MS
import me.rerere.rikkahub.data.ai.approval.AutoApprovalPolicy
import me.rerere.rikkahub.data.ai.approval.ToolReviewAction
import me.rerere.rikkahub.data.ai.approval.ToolReviewResult
import me.rerere.rikkahub.data.ai.computeTaskRetryDelayMs
import me.rerere.rikkahub.data.ai.hasMeaningfulAssistantOutput
import me.rerere.rikkahub.data.ai.isMeaningfulStreamChunk
import me.rerere.rikkahub.data.ai.resolveRetryWindowBudget
import me.rerere.rikkahub.data.ai.runTaskRetryableModelStep
import me.rerere.rikkahub.data.ai.shouldRetryTaskGenerationFailure
import me.rerere.rikkahub.data.ai.tools.rankRagMemories
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolTargetPaths
import me.rerere.rikkahub.data.ai.transformers.appendVolatileSystemText
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANTS
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.TaskArtifactDao
import me.rerere.rikkahub.data.db.dao.TaskArtifactMetaRow
import me.rerere.rikkahub.data.db.dao.TaskSessionDao
import me.rerere.rikkahub.data.db.entity.TaskArtifactEntity
import me.rerere.rikkahub.data.db.entity.TaskSessionEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.preferences.ChatPermissionMode
import me.rerere.rikkahub.data.preferences.TermuxDefaults
import me.rerere.rikkahub.data.repository.TaskArtifactRepository
import me.rerere.rikkahub.data.repository.TaskSessionRepository
import me.rerere.rikkahub.service.CatchupPlanner
import me.rerere.rikkahub.service.CronExpressionParser
import me.rerere.rikkahub.service.CronJobScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

class BotRefactorVerificationTest {

    // --- 1. Core Memory & Redaction & RAG ---

    @Test
    fun `core memory validator enforces 2000-token hard cap and English prose`() {
        val validEnglish = "User is a senior Android engineer who prefers concise answers and uses Linux WSL2."
        val ok = validateCoreMemoryCandidate(validEnglish)
        assertTrue(ok is CoreMemoryWriteResult.Written)
        assertTrue((ok as CoreMemoryWriteResult.Written).snapshot.estimatedTokens <= CORE_MEMORY_MAX_TOKENS)

        // Generate > 2000 tokens of English text -> MUST refuse to write
        val oversized = (1..2500).joinToString(" ") { "preference$it" }
        val rejectedSize = validateCoreMemoryCandidate(oversized)
        assertTrue(rejectedSize is CoreMemoryWriteResult.Rejected)
        assertEquals("token_limit_exceeded", (rejectedSize as CoreMemoryWriteResult.Rejected).error)
        assertTrue(rejectedSize.estimatedTokens > CORE_MEMORY_MAX_TOKENS)

        // Exact audit counterexample #1: punctuation-heavy English (~2325 cl100k tokens) MUST be rejected
        val punctuationHeavy = "Prefers XML, JSON, YAML; uses C++, C#, JS. ".repeat(155).trim()
        val rejectedPunct = validateCoreMemoryCandidate(punctuationHeavy)
        assertTrue(rejectedPunct is CoreMemoryWriteResult.Rejected)
        assertEquals("token_limit_exceeded", (rejectedPunct as CoreMemoryWriteResult.Rejected).error)
        assertTrue(rejectedPunct.estimatedTokens > CORE_MEMORY_MAX_TOKENS)

        // Exact round-2 audit counterexample #3: tech-term dense English (cl100k=2420 / 2002) MUST be rejected
        val techHeavy = "Uses Neovim, tmux and Zsh. ".repeat(220).trim()
        val rejectedTech = validateCoreMemoryCandidate(techHeavy)
        assertTrue(rejectedTech is CoreMemoryWriteResult.Rejected)
        assertEquals("token_limit_exceeded", (rejectedTech as CoreMemoryWriteResult.Rejected).error)
        assertTrue(rejectedTech.estimatedTokens > CORE_MEMORY_MAX_TOKENS)

        val techBoundary = "Uses Neovim, tmux and Zsh. ".repeat(182).trim()
        assertTrue(validateCoreMemoryCandidate(techBoundary) is CoreMemoryWriteResult.Rejected)

        val cliList = "kubectl, helm, k8s, nvim, zsh, tmux, jq, rg, fd, uv. ".repeat(100).trim()
        assertTrue(validateCoreMemoryCandidate(cliList) is CoreMemoryWriteResult.Rejected)

        // Mostly Chinese -> MUST refuse to write
        val chineseText = "用户是一名资深软件工程师，平时喜欢使用安卓手机开发与自动化脚本，偏好简洁高效的沟通方式。"
        val rejectedLang = validateCoreMemoryCandidate(chineseText)
        assertTrue(rejectedLang is CoreMemoryWriteResult.Rejected)
        assertEquals("non_english_content", (rejectedLang as CoreMemoryWriteResult.Rejected).error)

        // Pure Russian (non-CJK non-English) -> MUST also refuse to write
        val russianText = "Пользователь — старший инженер Android, предпочитает краткие технические ответы."
        val rejectedRussian = validateCoreMemoryCandidate(russianText)
        assertTrue(rejectedRussian is CoreMemoryWriteResult.Rejected)
        assertEquals("non_english_content", (rejectedRussian as CoreMemoryWriteResult.Rejected).error)
    }

    @Test
    fun `conversation redactor strips generic tokens, multi-pair cookies, and quoted passwords with spaces`() {
        val raw = """
            token=plain_secret_token_999
            Cookie: sid=first123; auth_session=second_secret_cookie; theme=dark
            password="my multi word secret 2026"
        """.trimIndent()
        val redacted = ConversationRedactor.redact(raw)
        assertFalse(redacted.contains("plain_secret_token_999"))
        assertFalse(redacted.contains("first123"))
        assertFalse(redacted.contains("second_secret_cookie"))
        assertFalse(redacted.contains("multi word secret"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun `conversation redactor strips API keys, bearer tokens, passwords, private keys, and PII`() {
        val raw = """
            My OpenAI key is sk-proj-abcdefghijklmnopqrstuvwxyz123456 and GitHub is ghp_1234567890abcdefghij1234567890
            Header: Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig
            Config: api_key=my_super_secret_value_123 password="MyPassword!99"
            URL: https://alice:secretpass@example.com/repo
            Phone: 13812345678 ID: 11010519900101123X
            -----BEGIN RSA PRIVATE KEY-----
            MIIEpAIBAAKCAQEAt0...
            -----END RSA PRIVATE KEY-----
        """.trimIndent()

        val redacted = ConversationRedactor.redact(raw)
        assertFalse(redacted.contains("sk-proj-"))
        assertFalse(redacted.contains("ghp_1234567890"))
        assertFalse(redacted.contains("eyJhbGciOi"))
        assertFalse(redacted.contains("my_super_secret_value_123"))
        assertFalse(redacted.contains("MyPassword!99"))
        assertFalse(redacted.contains("secretpass"))
        assertFalse(redacted.contains("13812345678"))
        assertFalse(redacted.contains("11010519900101123X"))
        assertFalse(redacted.contains("MIIEpAIBAAKCAQEAt0"))
        assertTrue(redacted.contains("[REDACTED"))
    }

    @Test
    fun `RAG memory search ranks Chinese and English queries accurately`() {
        val memories = listOf(
            AssistantMemory(id = 1, content = "Prefers dark mode in all editors", updatedAtMs = 100L),
            AssistantMemory(id = 2, content = "常用开发机是 Windows 11 + WSL2 Ubuntu，主力语言 Kotlin", updatedAtMs = 200L),
            AssistantMemory(id = 3, content = "Allergic to peanuts", updatedAtMs = 300L),
        )
        val zhHits = rankRagMemories(memories, "开发机 WSL2", limit = 5)
        assertEquals(listOf(2), zhHits.map { it.id })

        val enHits = rankRagMemories(memories, "dark mode", limit = 5)
        assertEquals(listOf(1), enHits.map { it.id })
    }

    @Test
    fun `SystemPromptBuilder appends core memory to the tail of stable section`() {
        val builder = SystemPromptBuilder()
        val (stable, volatile) = builder.buildSections(
            assistantPrompt = "MAIN BOT PROMPT",
            toolPrompts = listOf("TOOL HINT"),
            coreMemoryPrompt = "<core_memory>\nUser is an engineer.\n</core_memory>",
            systemAddendum = "<bot_state>dynamic</bot_state>",
        )
        assertTrue(stable.startsWith("MAIN BOT PROMPT"))
        assertTrue(stable.endsWith("</core_memory>"))
        assertFalse(volatile.contains("<core_memory>"))
        assertTrue(volatile.contains("<bot_state>"))
    }

    @Test
    fun `system memory curation scheduled job parses, advances strictly across month boundaries, and repairs legacy expr`() {
        assertTrue(isSystemProtectedScheduledJob(SYSTEM_MEMORY_CURATION_JOB_ID))
        assertFalse(isSystemProtectedScheduledJob("user-custom-job-123"))

        val baseMs = ZonedDateTime.of(2026, 1, 28, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val defaultJob = MemoryCurationPrompts.buildDefaultScheduledJob(nowMs = baseMs)
        assertEquals(SYSTEM_MEMORY_CURATION_JOB_ID, defaultJob.id)
        assertTrue(defaultJob.enabled)
        assertEquals("@every 5d", defaultJob.cronExpression)

        // Real CronJobScheduler.nextRunMs + CronExpressionParser validation for 3d / 5d / 7d
        for (days in listOf(3, 5, 7)) {
            val expr = "@every ${days}d"
            assertTrue("CronExpressionParser must parse $expr", CronExpressionParser.parse(expr).isSuccess)
            val job = defaultJob.copy(cronExpression = expr, nextRunAtMs = null)
            val firstNext = CronJobScheduler.nextRunMs(job, nowMs = baseMs)
            assertNotNull("nextRunMs must be non-null for $expr", firstNext)
            assertEquals(baseMs + days * 86_400_000L, firstNext)
        }

        // Cross-month strict 5-day recurrence: Jan 28 -> Feb 2 -> Feb 7 -> ... -> Feb 27 -> Mar 4 (no drift!)
        val dayMs = 86_400_000L
        var slot = CronJobScheduler.nextRunMs(defaultJob.copy(nextRunAtMs = null), nowMs = baseMs)!!
        assertEquals(ZonedDateTime.of(2026, 2, 2, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli(), slot)
        repeat(6) {
            val prevSlot = slot
            val jobAfterRun = defaultJob.copy(lastRunAtMs = prevSlot, nextRunAtMs = prevSlot)
            slot = CronJobScheduler.nextRunMs(jobAfterRun, nowMs = prevSlot + 1_000L)!!
            assertEquals("Strict 5-day interval across month boundary", prevSlot + 5 * dayMs, slot)
        }

        // Legacy unitless expressions from earlier builds repair cleanly
        assertEquals("@every 3d", repairLegacyMemoryCurationCronExpression("@every 259200"))
        assertEquals("@every 5d", repairLegacyMemoryCurationCronExpression("@every 432000"))
        assertEquals("@every 7d", repairLegacyMemoryCurationCronExpression("@every 604800"))
        assertNull(repairLegacyMemoryCurationCronExpression("@every 5d"))

        // Round-2 audit #4: delayed prior run (planned 02-02 00:00, ran late at 02-02 00:30,
        // DB nextRunAtMs = 02-07 00:00, device recovers at 02-07 00:10) -> catchup MUST fire 02-07 00:00!
        val feb02_0000 = ZonedDateTime.of(2026, 2, 2, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        val feb02_0030 = feb02_0000 + 30 * 60_000L
        val feb07_0000 = feb02_0000 + 5 * dayMs
        val feb07_0010 = feb07_0000 + 10 * 60_000L
        val feb12_0000 = feb07_0000 + 5 * dayMs

        val delayedJob = defaultJob.copy(
            createdAtMs = baseMs,
            lastRunAtMs = feb02_0030,
            nextRunAtMs = feb07_0000,
        )
        val catchupPlan = CatchupPlanner.plan(delayedJob, lastRunMs = feb02_0030, nowMs = feb07_0010)
        assertEquals(listOf(feb07_0000), catchupPlan.fireSlotsMs)
        assertEquals(0, catchupPlan.skippedCatchupCount)

        // After catchup runs at 02-07 00:10, normal scheduler advances strictly to 02-12 00:00
        val nextAfterCatchup = CronJobScheduler.nextRunMs(
            delayedJob.copy(lastRunAtMs = feb07_0010, nextRunAtMs = feb07_0000),
            nowMs = feb07_0010,
        )
        assertEquals(feb12_0000, nextAfterCatchup)

        // Round-3 audit #4: when boot recovery already pre-scheduled 02-12 00:00 BEFORE the
        // delayed 02-07 00:00 catchup executes at 02-07 00:10, post-run reschedule MUST preserve
        // 02-12 00:00 instead of drifting to 02-12 00:10!
        val nextWhenAlreadyPreScheduled = CronJobScheduler.nextRunMs(
            delayedJob.copy(lastRunAtMs = feb07_0010, nextRunAtMs = feb12_0000),
            nowMs = feb07_0010,
        )
        assertEquals(feb12_0000, nextWhenAlreadyPreScheduled)

        // Repeated reboot at 02-07 00:20 after nextRunAtMs advanced to 02-12 -> ZERO duplicate catchup
        val repeatPlan = CatchupPlanner.plan(
            delayedJob.copy(lastRunAtMs = feb07_0010, nextRunAtMs = feb12_0000),
            lastRunMs = feb07_0010,
            nowMs = feb07_0000 + 20 * 60_000L,
        )
        assertTrue("Repeated recovery must not duplicate catchup", repeatPlan.fireSlotsMs.isEmpty())

        // Cross-month delayed prior run (01-28 00:30 -> planned 02-02 00:00 -> recover 02-02 00:10)
        val jan28_0030 = baseMs + 30 * 60_000L
        val crossMonthPlan = CatchupPlanner.plan(
            defaultJob.copy(createdAtMs = baseMs - 5 * dayMs, lastRunAtMs = jan28_0030, nextRunAtMs = feb02_0000),
            lastRunMs = jan28_0030,
            nowMs = feb02_0000 + 10 * 60_000L,
        )
        assertEquals(listOf(feb02_0000), crossMonthPlan.fireSlotsMs)
        assertEquals(0, crossMonthPlan.skippedCatchupCount)

        // Multi-slot outage within 7-day lookback (recover 02-12 00:10 -> misses 02-07 and 02-12)
        val outagePlan = CatchupPlanner.plan(
            defaultJob.copy(createdAtMs = baseMs - 5 * dayMs, lastRunAtMs = jan28_0030, nextRunAtMs = feb02_0000),
            lastRunMs = jan28_0030,
            nowMs = feb12_0000 + 10 * 60_000L,
        )
        assertEquals(listOf(feb12_0000), outagePlan.fireSlotsMs)
        assertEquals(1, outagePlan.skippedCatchupCount)
    }

    @Test
    fun `evaluateMemoryCurationOutcome distinguishes read errors, unrecovered rejected writes, no-ops, and updates`() {
        // Exclusion check failed -> MUST fail, never "无需更新"
        val readErr = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(readConversationsError = "exclusion_filter_unavailable"),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertFalse(readErr.first)

        // Write rejected and not retried -> MUST fail
        val writeRejected = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(
                readMemoriesSucceeded = true,
                coreMemoryWriteRejected = true,
                lastWriteRejectReason = "token_limit_exceeded",
            ),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertFalse(writeRejected.first)

        // Zero reads succeeded -> MUST fail
        val noTools = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertFalse(noTools.first)

        // Round-3 audit #5: only memories read (conversations not read) -> distinguish partial check
        val partialCheck = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(readMemoriesSucceeded = true, readConversationsSucceeded = false),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertTrue(partialCheck.first)
        assertEquals("[仅完成部分检查（未同时读取记忆与近期会话）]", partialCheck.second)

        // Round-3 audit #5: earlier write succeeded, final revision rejected -> MUST fail!
        val finalWriteRejected = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(
                readMemoriesSucceeded = true,
                readConversationsSucceeded = true,
                coreMemoryWritten = true,
                coreMemoryWriteRejected = true,
                lastWriteOutcome = CoreMemoryWriteAttemptStatus.REJECTED,
                lastWriteRejectReason = "token_limit_exceeded",
            ),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertFalse(finalWriteRejected.first)
        assertTrue(finalWriteRejected.second.contains("最后一次修订被拒绝"))

        // Read succeeded and no changes needed -> success with "[已完成检查，无需更新]"
        val noChange = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(readMemoriesSucceeded = true, readConversationsSucceeded = true),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertTrue(noChange.first)
        assertEquals("[已完成检查，无需更新]", noChange.second)

        // Write succeeded -> success with "[已更新记忆]"
        val updated = evaluateMemoryCurationOutcome(
            stats = MemoryCurationSessionStats(
                readMemoriesSucceeded = true,
                readConversationsSucceeded = true,
                coreMemoryWritten = true,
                lastWriteOutcome = CoreMemoryWriteAttemptStatus.WRITTEN,
            ),
            llmSucceeded = true,
            reportedFailed = false,
            fallbackError = null,
        )
        assertTrue(updated.first)
        assertEquals("[已更新记忆]", updated.second)
    }

    @Test
    fun `memory curation tools are exclusively authorized for curation sessions and denied to normal capability packs`() {
        assertEquals(6, MEMORY_CURATION_TOOL_NAMES.size)
        MEMORY_CURATION_TOOL_NAMES.forEach { name ->
            assertTrue("Curation session must allow $name", isMemoryCurationToolAuthorized(name))
            assertFalse(
                "Ordinary tasks must NEVER be granted $name even with all packs enabled",
                CapabilityPackCatalog.isToolAllowedForPacks(name, CapabilityPack.entries.toSet()),
            )
        }
        assertFalse(isMemoryCurationToolAuthorized("workspace_shell"))
        assertFalse(isMemoryCurationToolAuthorized("memory_recall"))
        assertFalse(isMemoryCurationToolAuthorized("task_dispatch"))
    }

    @Test
    fun `WorkspaceReminderTransformer appends into volatile part preserving stable core_memory tail`() {
        val stable = "MAIN BOT PROMPT\n\n<core_memory>\nUser is an engineer.\n</core_memory>"
        val sys = UIMessage(
            role = MessageRole.SYSTEM,
            parts = listOf(UIMessagePart.Text(stable), UIMessagePart.Text("<bot_state>ok</bot_state>")),
            isSynthetic = true,
        )
        val updated = sys.appendVolatileSystemText("<workspace>demo</workspace>")
        assertEquals(2, updated.parts.size)
        assertEquals(stable, (updated.parts[0] as UIMessagePart.Text).text)
        assertTrue((updated.parts[1] as UIMessagePart.Text).text.contains("<workspace>demo</workspace>"))
    }

    // --- 2. Defaults & Legacy Cleanup & Prompts ---

    @Test
    fun `memory is enabled by default and legacy agent-core skill is removed`() {
        val fresh = Assistant()
        assertTrue(fresh.enableMemory)
        assertTrue(fresh.useGlobalMemory)
        DEFAULT_ASSISTANTS.forEach { assistant ->
            assertTrue(assistant.enableMemory)
            assertTrue(assistant.useGlobalMemory)
            assertFalse("agent-core" in assistant.enabledSkills)
        }
        assertEquals(0, TermuxDefaults.DEFAULT_MAX_TOOL_STEPS)
    }

    @Test
    fun `prompts enforce immediate task dispatch, task_wait, and strict memory-task separation`() {
        val mainPrompt = BotPrompts.buildMainBotStablePrompt()
        assertTrue(mainPrompt.startsWith("You are Rikkahub Bot"))
        assertTrue(mainPrompt.contains("Prefer answering directly"))
        assertTrue(mainPrompt.contains("Avoid pre-task reconnaissance"))
        assertTrue(mainPrompt.contains("task_dispatch"))
        assertTrue(mainPrompt.contains("<core_memory>"))
        assertTrue(mainPrompt.contains("<recent_tasks>"))

        val workerPrompt = BotPrompts.buildTaskWorkerStablePrompt(
            presentationMode = TaskPresentationMode.INTERNAL_REPORT,
            webSearchEnabled = true,
        )
        assertFalse(workerPrompt.contains("Rikkahub Bot"))
        assertTrue(workerPrompt.contains("autonomous, isolated Task Session Worker"))
        assertFalse(workerPrompt.contains("max_trips"))

        val recentPrompt = BotPrompts.buildRecentTasksPrompt(
            listOf(
                TaskSession(
                    conversationId = Uuid.random(),
                    parentConversationId = MAIN_BOT_CONVERSATION_ID,
                    agentRunId = null,
                    sessionKind = SessionKind.TASK,
                    triggerSource = TaskTriggerSource.USER_DISPATCH,
                    title = "Analyze Gradle build times",
                    modelTier = ModelTier.BALANCED,
                    resolvedModelId = null,
                    grantedPacks = setOf(CapabilityPack.WORKSPACE),
                    presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                    status = TaskSessionStatus.SUCCEEDED,
                    summary = "SECRET_LONG_SUMMARY_MUST_NOT_APPEAR",
                    createdAtMs = 1L,
                    updatedAtMs = 2L,
                )
            )
        )
        assertTrue(recentPrompt.contains("Analyze Gradle build times"))
        assertFalse(recentPrompt.contains("SECRET_LONG_SUMMARY_MUST_NOT_APPEAR"))
    }

    // --- 3. Task Retry Policy (12 retries across 60s) ---

    @Test
    fun `task generation retry policy fits 12 retries in 60 seconds and stops on cancellation`() {
        assertEquals(12, TASK_GENERATION_MAX_RETRIES)
        assertEquals(60_000L, TASK_GENERATION_RETRY_WINDOW_MS)

        for (attempt in 0 until 12) {
            assertTrue(shouldRetryTaskGenerationFailure(IOException("network blip"), attempt))
            assertTrue(shouldRetryTaskGenerationFailure(RuntimeException("HTTP 502 Bad Gateway"), attempt))
        }
        assertFalse(shouldRetryTaskGenerationFailure(IOException("network blip"), 12))
        assertFalse(shouldRetryTaskGenerationFailure(CancellationException("user stopped"), 0))
        assertFalse(shouldRetryTaskGenerationFailure(AssertionError("not a request failure"), 0))
        assertFalse(shouldRetryTaskGenerationFailure(IOException("network blip"), 0, coroutineIsActive = false))

        // Request TimeoutCancellationException IS retryable while caller coroutine stays active
        val timeoutEx = runCatching {
            runBlocking { withTimeout(1) { delay(50) } }
        }.exceptionOrNull()
        assertTrue(timeoutEx is TimeoutCancellationException)
        assertTrue(shouldRetryTaskGenerationFailure(timeoutEx!!, 0, coroutineIsActive = true))
        assertFalse(shouldRetryTaskGenerationFailure(timeoutEx, 0, coroutineIsActive = false))

        // Monotonic 60s window spacing: k * 60_000 / 13 so all 12 retries (including #12 at 55,384ms)
        // start strictly inside 60s with a positive Bounded execution budget.
        val t0 = 100_000L
        assertEquals(4_615L, computeTaskRetryDelayMs(t0, t0, nextRetryNumber = 1))
        assertEquals(2_615L, computeTaskRetryDelayMs(t0, t0 + 2_000L, nextRetryNumber = 1))
        assertEquals(0L, computeTaskRetryDelayMs(t0, t0 + 7_000L, nextRetryNumber = 1))
        assertEquals(0L, computeTaskRetryDelayMs(t0, t0 + 59_000L, nextRetryNumber = 11))
        assertEquals(55_384L, computeTaskRetryDelayMs(t0, t0, nextRetryNumber = 12))
        assertEquals(0L, computeTaskRetryDelayMs(t0, t0 + TASK_GENERATION_RETRY_WINDOW_MS - 1L, nextRetryNumber = 12))
        assertNull(computeTaskRetryDelayMs(t0, t0 + TASK_GENERATION_RETRY_WINDOW_MS, nextRetryNumber = 12))
        assertEquals(RetryWindowBudget.Initial, resolveRetryWindowBudget(null, t0))
        assertEquals(RetryWindowBudget.Bounded(5_000L), resolveRetryWindowBudget(t0, t0 + 55_000L))
        assertEquals(RetryWindowBudget.Bounded(4_616L), resolveRetryWindowBudget(t0, t0 + 55_384L))
        assertEquals(RetryWindowBudget.Expired, resolveRetryWindowBudget(t0, t0 + 60_000L))
        assertEquals(RetryWindowBudget.Expired, resolveRetryWindowBudget(t0, t0 + 62_500L))
        assertFalse(hasMeaningfulAssistantOutput(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("   ")))))
        assertTrue(hasMeaningfulAssistantOutput(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok")))))
    }

    @Test
    fun `blank streaming output is empty but a named argumentless tool is meaningful`() {
        assertFalse(isMeaningfulStreamChunk(StreamChunk.TextDelta("t", " \r\n")))
        assertFalse(isMeaningfulStreamChunk(StreamChunk.ReasoningDelta("r", "\t")))
        assertFalse(isMeaningfulStreamChunk(StreamChunk.ToolCallStart("c")))
        assertFalse(isMeaningfulStreamChunk(StreamChunk.ToolCallDelta("c", inputDelta = " ")))
        assertFalse(isMeaningfulStreamChunk(StreamChunk.Annotations(emptyList())))
        assertTrue(isMeaningfulStreamChunk(StreamChunk.TextDelta("t", " OK")))
        assertTrue(isMeaningfulStreamChunk(StreamChunk.ToolCallStart("c", "workspace_status")))
    }

    @Test
    fun `task retry window and request timeouts fail normally while cancellation escapes unchanged`() = runBlocking {
        var attempts = 0
        suspend fun runAttempts(attempt: suspend (RetryWindowBudget) -> Unit): Throwable? {
            attempts = 0
            var nowMs = 0L
            return runCatching {
                runTaskRetryableModelStep(
                    initialMessages = emptyList(), isTaskSession = true,
                    drainSteer = { emptyList() }, onSteerInjected = {}, onRollback = { _, _ -> },
                    onRetryScheduled = { _, _, _ -> }, onRecovered = {},
                    monotonicClockMs = { nowMs }, sleepMs = { nowMs = TASK_GENERATION_RETRY_WINDOW_MS - 10L },
                    attemptExecution = { messages, budget ->
                        attempts++
                        attempt(budget)
                        messages
                    },
                    currentAttemptMessages = { emptyList() },
                )
            }.exceptionOrNull()
        }

        val exhausted = runAttempts { budget ->
            if (budget == RetryWindowBudget.Initial) throw IOException("retry")
            delay(1_000L)
        }
        assertTrue(exhausted is IOException)
        assertEquals(2, attempts)

        val requestTimeout = runCatching { withTimeout(1L) { delay(1_000L) } }.exceptionOrNull()!!
        val timedOut = runAttempts { throw requestTimeout }
        assertTrue(timedOut is IOException && timedOut.cause is TimeoutCancellationException)
        assertEquals(13, attempts)

        val stopped = CancellationException("user stopped")
        assertTrue(runAttempts { throw stopped } === stopped)
        assertEquals(1, attempts)
        val parentTimeout = runCatching {
            withTimeout(10L) { runAttempts { delay(1_000L) } }
        }.exceptionOrNull()
        assertTrue(parentTimeout is TimeoutCancellationException)
        assertEquals(1, attempts)
    }

    @Test
    fun `virtual-clock 12-retry simulation bounds every retry including #12 and aborts on late wakeup without unbounded fallback`() = runBlocking {
        val userMsg = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Run long task")))

        // Part A: Full 12 retries on virtual clock — every retry including #12 gets Bounded(rem > 0)
        var nowMs = 10_000L
        val seenBudgets = mutableListOf<RetryWindowBudget>()
        var attempts = 0
        val failure = runCatching {
            runTaskRetryableModelStep(
                initialMessages = listOf(userMsg),
                isTaskSession = true,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> },
                onRetryScheduled = { _, _, _ -> },
                onRecovered = {},
                monotonicClockMs = { nowMs },
                sleepMs = { delayMs -> nowMs += delayMs },
                attemptExecution = { _, budget ->
                    attempts++
                    seenBudgets += budget
                    nowMs += 500L // simulate slow network failure
                    throw IOException("transient failure #$attempts")
                },
                currentAttemptMessages = { listOf(userMsg) },
            )
        }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals(13, attempts) // 1 initial + 12 retries
        assertEquals(RetryWindowBudget.Initial, seenBudgets.first())
        val retryBudgets = seenBudgets.drop(1)
        assertEquals(12, retryBudgets.size)
        assertTrue(retryBudgets.all { it is RetryWindowBudget.Bounded && it.remainingMs > 0L })
        assertEquals(RetryWindowBudget.Bounded(4_616L), retryBudgets.last())
        assertTrue("All 12 retries must complete inside 60s window", nowMs - 10_500L <= TASK_GENERATION_RETRY_WINDOW_MS)

        // Part B: Late wakeup / OS oversleep past 60s must throw immediately without unbounded fallback
        var lateClockMs = 50_000L
        var lateAttempts = 0
        val lateFailure = runCatching {
            runTaskRetryableModelStep(
                initialMessages = listOf(userMsg),
                isTaskSession = true,
                drainSteer = { emptyList() },
                onSteerInjected = {},
                onRollback = { _, _ -> },
                onRetryScheduled = { _, _, _ -> },
                onRecovered = {},
                monotonicClockMs = { lateClockMs },
                sleepMs = { lateClockMs += TASK_GENERATION_RETRY_WINDOW_MS + 5_000L },
                attemptExecution = { _, _ ->
                    lateAttempts++
                    throw IOException("first failure before Doze oversleep")
                },
                currentAttemptMessages = { listOf(userMsg) },
            )
        }.exceptionOrNull()
        assertNotNull(lateFailure)
        assertEquals("Must abort immediately on Expired budget instead of running unbounded fallback", 1, lateAttempts)
    }

    @Test
    fun `non-streaming empty reply after executed tool is caught before merging and recovers without re-running prior tool`() = runBlocking {
        val userMsg = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Read config")))
        val executedTool = UIMessagePart.Tool(
            toolCallId = "call_1",
            toolName = "workspace_read_file",
            input = """{"path":"/workspace/config.toml"}""",
            output = listOf(UIMessagePart.Text("port=8080")),
        )
        val assistantAfterTool = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(executedTool))
        val baseline = listOf(userMsg, assistantAfterTool)

        val emptyIncoming = TextGenerationResult(
            id = "resp_empty",
            model = "test-model",
            message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("   "))),
        )
        // Prove the Round-3 bug condition: checking AFTER merging would falsely see the prior tool!
        assertFalse(hasMeaningfulAssistantOutput(emptyIncoming.message))
        val falselyMerged = baseline.handleTextGenerationResult(emptyIncoming)
        assertTrue(hasMeaningfulAssistantOutput(falselyMerged.lastOrNull()))

        // Production pre-merge check catches the empty response, retries, and preserves the prior tool once
        val validIncoming = TextGenerationResult(
            id = "resp_ok",
            model = "test-model",
            message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Port is 8080."))),
        )
        var callCount = 0
        var liveMessages = baseline
        val finalMessages = runTaskRetryableModelStep(
            initialMessages = baseline,
            isTaskSession = true,
            drainSteer = { emptyList() },
            onSteerInjected = {},
            onRollback = { rolledBack, _ -> liveMessages = rolledBack },
            onRetryScheduled = { _, _, _ -> },
            onRecovered = {},
            sleepMs = {},
            attemptExecution = { reqMessages, _ ->
                callCount++
                val res = if (callCount == 1) emptyIncoming else validIncoming
                if (!hasMeaningfulAssistantOutput(res.message)) {
                    throw IOException("Empty non-streaming model response")
                }
                liveMessages = reqMessages.handleTextGenerationResult(res)
                liveMessages
            },
            currentAttemptMessages = { liveMessages },
        )
        assertEquals(2, callCount)
        assertEquals(2, finalMessages.size)
        val finalAssistant = finalMessages.last()
        val toolParts = finalAssistant.parts.filterIsInstance<UIMessagePart.Tool>()
        val textParts = finalAssistant.parts.filterIsInstance<UIMessagePart.Text>()
        assertEquals(1, toolParts.size)
        assertEquals("call_1", toolParts.single().toolCallId)
        assertTrue(textParts.any { it.text.contains("Port is 8080.") })
    }

    @Test
    fun `actual retry loop drains concurrent user steer, includes it in retry request, and preserves single-version nodes`() = runBlocking {
        // Reproduces round-2 audit #1 end-to-end using the real runTaskRetryableModelStep AND
        // original CompactedMessageView (never hand-crafting a replacement view).
        val userMsg = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Run task")))
        val partialAttempt = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("partial...")))
        val steerMsg = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("actually change X")))
        val retrySuccess = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("final answer with X")))

        var conv = Conversation.ofId(Uuid.random(), Uuid.random()).copy(
            messageNodes = listOf(userMsg.toMessageNode()),
        )
        // Original view snapshotted BEFORE the first attempt — kept unchanged across retry!
        val originalView = CompactedMessageView(messages = listOf(userMsg), compaction = null, rawTailStartIndex = 0)
        val steerQueue = ArrayDeque<UIMessage>()
        var liveMessages = listOf(userMsg)
        val capturedRequests = mutableListOf<List<UIMessage>>()
        var steerInjections = 0
        var attemptNum = 0

        fun applyToConversation(msgs: List<UIMessage>, rollbackIds: Set<Uuid> = emptySet()) {
            val base = if (rollbackIds.isNotEmpty()) {
                ContextCompactionView.rollbackMessageIds(conv, rollbackIds)
            } else conv
            conv = ContextCompactionView.mergeGeneratedMessages(base, originalView, msgs)
        }

        val finalMessages = runTaskRetryableModelStep(
            initialMessages = liveMessages,
            isTaskSession = true,
            drainSteer = {
                buildList {
                    while (steerQueue.isNotEmpty()) add(steerQueue.removeFirst())
                }
            },
            onSteerInjected = { steered ->
                steerInjections++
                liveMessages = steered
                applyToConversation(steered)
            },
            onRollback = { baseline, rollbackIds ->
                liveMessages = baseline
                applyToConversation(baseline, rollbackIds)
            },
            onRetryScheduled = { _, _, _ -> },
            onRecovered = {},
            sleepMs = { /* instant in unit test */ },
            attemptExecution = { reqMessages, _ ->
                attemptNum++
                capturedRequests += reqMessages
                if (attemptNum == 1) {
                    // Stream partial assistant reply into persistent conversation
                    liveMessages = reqMessages + partialAttempt
                    applyToConversation(liveMessages)
                    // Concurrent user steer arrives mid-stream (ChatService appends to transcript + steerQueue)
                    conv = conv.copy(messageNodes = conv.messageNodes + steerMsg.toMessageNode())
                    steerQueue.addLast(steerMsg)
                    throw IOException("transient stream drop")
                } else {
                    liveMessages = reqMessages + retrySuccess
                    applyToConversation(liveMessages)
                    liveMessages
                }
            },
            currentAttemptMessages = { liveMessages },
        )

        // 1) Retry request MUST include the concurrent steer message
        assertEquals(2, capturedRequests.size)
        assertEquals(1, steerInjections)
        assertEquals(listOf(userMsg.id), capturedRequests[0].map { it.id })
        assertEquals(listOf(userMsg.id, steerMsg.id), capturedRequests[1].map { it.id })

        // 2) Final persistent conversation MUST be [USER, STEER, RETRY_ASSISTANT], each once, 1 version per node
        assertEquals(listOf(userMsg.id, steerMsg.id, retrySuccess.id), finalMessages.map { it.id })
        assertEquals(3, conv.messageNodes.size)
        assertEquals(listOf(1, 1, 1), conv.messageNodes.map { it.messages.size })
        assertEquals(
            listOf(userMsg.id, steerMsg.id, retrySuccess.id),
            conv.currentMessages.map { it.id },
        )
    }

    @Test
    fun `AutoApprovalPolicy rejects conflicting singular and batch workspace parameters and inspects edit overrides`() = runBlocking {
        var reviewerCalls = 0
        val policy = AutoApprovalPolicy {
            reviewerCalls++
            ToolReviewResult.askUser("conflict_or_outside")
        }

        // Conflict: safe singular `path` + unsafe batch `paths` must NOT fast-path
        val readConflict = buildJsonObject {
            put("path", "/workspace/safe.txt")
            put("paths", buildJsonArray { add(JsonPrimitive("/etc/passwd")) })
        }
        assertNull(resolveWorkspaceToolTargetPaths("workspace_read_file", readConflict))
        assertEquals(
            ToolReviewAction.ASK_USER,
            policy.review("workspace_read_file", readConflict, needsApproval = false, userIntent = "read").action,
        )

        // Conflict: safe singular `path` + unsafe batch `files` must NOT fast-path
        val writeConflict = buildJsonObject {
            put("path", "/workspace/safe.txt")
            put("files", buildJsonArray {
                add(buildJsonObject { put("path", "/sdcard/hijack.txt"); put("text", "x") })
            })
        }
        assertNull(resolveWorkspaceToolTargetPaths("workspace_write_file", writeConflict))
        assertEquals(
            ToolReviewAction.ASK_USER,
            policy.review("workspace_write_file", writeConflict, needsApproval = false, userIntent = "write").action,
        )

        // Edit batch: top-level default path safe, second edit overrides to /sdcard -> must review!
        val editOverride = buildJsonObject {
            put("path", "/workspace/safe.txt")
            put("edits", buildJsonArray {
                add(buildJsonObject { put("old_text", "a"); put("new_text", "b") })
                add(buildJsonObject { put("path", "/sdcard/personal.txt"); put("old_text", "a"); put("new_text", "b") })
            })
        }
        assertEquals(
            ToolReviewAction.ASK_USER,
            policy.review("workspace_edit_file", editOverride, needsApproval = false, userIntent = "edit").action,
        )
        assertEquals(3, reviewerCalls)
    }

    // --- 4. Unified Workspace 3-Tier AutoApprovalPolicy ---

    @Test
    fun `AutoApprovalPolicy allows batched workspace file calls inside workspace root`() = runBlocking {
        var modelCalled = false
        val policy = AutoApprovalPolicy {
            modelCalled = true
            ToolReviewResult.askUser("should_not_be_called")
        }
        val batchArgs = buildJsonObject {
            put("paths", buildJsonArray {
                add(JsonPrimitive("/workspace/a.kt"))
                add(JsonPrimitive("/workspace/b.kt"))
            })
        }
        val res = policy.review("workspace_read_file", batchArgs, needsApproval = false, userIntent = "read files")
        assertEquals(ToolReviewAction.ALLOW, res.action)
        assertFalse(modelCalled)

        // Sensitive path in batch still triggers model review
        val secretBatch = buildJsonObject {
            put("paths", buildJsonArray {
                add(JsonPrimitive("/workspace/a.kt"))
                add(JsonPrimitive("/workspace/.env"))
            })
        }
        val resSecret = policy.review("workspace_read_file", secretBatch, needsApproval = false, userIntent = "read")
        assertEquals(ToolReviewAction.ASK_USER, resSecret.action)
        assertTrue(modelCalled)
    }

    // --- 5. TaskWait interrupt & idle state ---

    @Test
    fun `task_wait enters idle state and wakes immediately on new user message`() = runBlocking {
        val fakeSessionDao = InMemoryTaskSessionDao()
        val fakeArtifactDao = InMemoryTaskArtifactDao()
        val taskRepo = TaskSessionRepository(fakeSessionDao)
        val artifactRepo = TaskArtifactRepository(fakeArtifactDao)
        val coordinator = TaskEscalationCoordinator(taskRepo)
        val engine = TaskSessionEngine(
            taskSessionRepo = taskRepo,
            taskArtifactRepo = artifactRepo,
            insertConversation = {},
            getConversationById = { null },
            readSettings = { Settings() },
            updateSettings = {},
            agentRunRepo = AgentRunRepository(NoOpAgentRunDao()),
            escalationCoordinator = coordinator,
            scope = this,
            permissionModeProvider = { ChatPermissionMode.AUTO_REVIEW },
        )

        val taskId = Uuid.random()
        taskRepo.upsert(
            TaskSession(
                conversationId = taskId,
                parentConversationId = MAIN_BOT_CONVERSATION_ID,
                agentRunId = null,
                sessionKind = SessionKind.TASK,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = "Long Running Research",
                modelTier = ModelTier.BALANCED,
                resolvedModelId = null,
                grantedPacks = emptySet(),
                presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                status = TaskSessionStatus.RUNNING,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        )

        val waitFlow = engine.observeWaitingTasks(MAIN_BOT_CONVERSATION_ID)
        assertNull(waitFlow.value)

        val waitDeferred = async {
            engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(taskId))
        }
        var waited = 0
        while (waitFlow.value == null && waited < 50) {
            delay(10)
            waited++
        }
        assertNotNull(waitFlow.value)
        assertEquals(listOf(taskId), waitFlow.value?.taskIds)

        // Simulate new user message arriving -> wakes task_wait immediately
        assertTrue(engine.interruptWaitForUserMessage(MAIN_BOT_CONVERSATION_ID))
        val outcome = waitDeferred.await()
        assertEquals("interrupted_by_user", outcome.reason)
        assertEquals(1, outcome.tasks.size)
        assertEquals(TaskSessionStatus.RUNNING, outcome.tasks.first().status)
        assertNull(waitFlow.value)
    }

    @Test
    fun `task_wait wakes reliably on external Cron finish, ordinary task cancel, parallel A+B, pre-queued steer, and rejects invalid IDs`() = runBlocking {
        val fakeSessionDao = InMemoryTaskSessionDao()
        val fakeArtifactDao = InMemoryTaskArtifactDao()
        val taskRepo = TaskSessionRepository(fakeSessionDao)
        val artifactRepo = TaskArtifactRepository(fakeArtifactDao)
        val coordinator = TaskEscalationCoordinator(taskRepo)
        var hasPendingSteer = false
        val engine = TaskSessionEngine(
            taskSessionRepo = taskRepo,
            taskArtifactRepo = artifactRepo,
            insertConversation = {},
            getConversationById = { null },
            readSettings = { Settings() },
            updateSettings = {},
            agentRunRepo = AgentRunRepository(NoOpAgentRunDao()),
            escalationCoordinator = coordinator,
            scope = this,
            permissionModeProvider = { ChatPermissionMode.AUTO_REVIEW },
        ).apply {
            hasPendingSteerProvider = { hasPendingSteer }
        }

        fun makeTask(id: Uuid, title: String, status: TaskSessionStatus, kind: SessionKind = SessionKind.TASK) =
            TaskSession(
                conversationId = id,
                parentConversationId = MAIN_BOT_CONVERSATION_ID,
                agentRunId = null,
                sessionKind = kind,
                triggerSource = TaskTriggerSource.USER_DISPATCH,
                title = title,
                modelTier = ModelTier.BALANCED,
                resolvedModelId = null,
                grantedPacks = emptySet(),
                presentationMode = TaskPresentationMode.INTERNAL_REPORT,
                status = status,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

        // 1) Unknown ID & non-TASK session must error explicitly (never treated as completed)
        val unknownRes = engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(Uuid.random()))
        assertEquals("error", unknownRes.reason)
        assertEquals("unknown_task_id", unknownRes.error)

        val mainRowId = Uuid.random()
        taskRepo.upsert(makeTask(mainRowId, "Main", TaskSessionStatus.RUNNING, SessionKind.MAIN_BOT))
        val nonTaskRes = engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(mainRowId))
        assertEquals("error", nonTaskRes.reason)
        assertEquals("not_a_task_session", nonTaskRes.error)

        // 2) External Cron task finishes via markFinished + finishExternalSession -> wakes automatically
        val cronId = Uuid.random()
        val cronTask = makeTask(cronId, "Nightly Cron", TaskSessionStatus.RUNNING)
        taskRepo.upsert(cronTask)
        engine.registerExternalSession(cronTask)
        val cronWait = async { engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(cronId)) }
        delay(30)
        taskRepo.markFinished(cronId, TaskSessionStatus.SUCCEEDED, "cron ok")
        engine.finishExternalSession(cronId)
        val cronResult = withTimeout(1_000L) { cronWait.await() }
        assertEquals("all_completed", cronResult.reason)
        assertEquals(TaskSessionStatus.SUCCEEDED, cronResult.tasks.single().status)

        // 3) Queued ordinary task cancelled via cancelTask -> wakes automatically
        val cancelId = Uuid.random()
        taskRepo.upsert(makeTask(cancelId, "Queued Job", TaskSessionStatus.QUEUED))
        val cancelWait = async { engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(cancelId)) }
        delay(30)
        assertTrue(engine.cancelTask(cancelId))
        val cancelResult = withTimeout(1_000L) { cancelWait.await() }
        assertEquals("all_completed", cancelResult.reason)
        assertEquals(TaskSessionStatus.CANCELLED, cancelResult.tasks.single().status)

        // 4) Parallel A + B: A completes via DB-only write (ZERO engine notify!), B completes via DB-only write
        val idA = Uuid.random()
        val idB = Uuid.random()
        taskRepo.upsert(makeTask(idA, "Task A", TaskSessionStatus.RUNNING))
        taskRepo.upsert(makeTask(idB, "Task B", TaskSessionStatus.RUNNING))
        val abWait = async { engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(idA, idB)) }
        delay(30)
        taskRepo.markFinished(idA, TaskSessionStatus.SUCCEEDED, "A done")
        delay(60)
        assertFalse("Must stay waiting while Task B is still running", abWait.isCompleted)
        taskRepo.markFinished(idB, TaskSessionStatus.SUCCEEDED, "B done")
        val abResult = withTimeout(1_000L) { abWait.await() }
        assertEquals("all_completed", abResult.reason)
        assertEquals(listOf(TaskSessionStatus.SUCCEEDED, TaskSessionStatus.SUCCEEDED), abResult.tasks.map { it.status })

        // 4b) Round-2 audit #2 exact race: DB-only markFinished runs AFTER the 2nd getById reads
        // RUNNING and BEFORE observeById subscribes — with ZERO engine notifyTaskStateChanged call!
        val raceId = Uuid.random()
        taskRepo.upsert(makeTask(raceId, "DB-Only Race Task", TaskSessionStatus.RUNNING))
        var getByIdCalls = 0
        fakeSessionDao.onAfterGetById = { queriedId ->
            if (queriedId == raceId.toString()) {
                getByIdCalls++
                if (getByIdCalls == 2) {
                    // Mutate DAO row directly between evaluateCondition's getById and observeById subscription!
                    fakeSessionDao.markFinishedSync(raceId.toString(), TaskSessionStatus.SUCCEEDED.wire, "db-only done")
                }
            }
        }
        val raceResult = withTimeout(1_000L) {
            engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(raceId))
        }
        fakeSessionDao.onAfterGetById = null
        assertEquals("all_completed", raceResult.reason)
        assertEquals(TaskSessionStatus.SUCCEEDED, raceResult.tasks.single().status)
        assertEquals("db-only done", raceResult.tasks.single().summary)
        assertEquals("No stale post-completion lookup", 3, getByIdCalls)

        val watchId = Uuid.random()
        taskRepo.upsert(makeTask(watchId, "watch failure", TaskSessionStatus.RUNNING))
        fakeSessionDao.observationError = IOException("Room watcher failed")
        val watchFailure = withTimeout(1_000L) {
            engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(watchId))
        }
        fakeSessionDao.observationError = null
        assertEquals("task_lookup_failed", watchFailure.error)
        assertFalse(engine.isWaitingForTasks(MAIN_BOT_CONVERSATION_ID))

        // 5) Steer arrived BEFORE awaitTasks registered -> returns interrupted_by_user immediately
        val steerTaskId = Uuid.random()
        taskRepo.upsert(makeTask(steerTaskId, "Still Running", TaskSessionStatus.RUNNING))
        hasPendingSteer = true
        val preSteerResult = withTimeout(1_000L) {
            engine.awaitTasks(MAIN_BOT_CONVERSATION_ID, listOf(steerTaskId))
        }
        assertEquals("interrupted_by_user", preSteerResult.reason)
        hasPendingSteer = false

        // 6) LoopGuard allows multi-round task_wait when interleaved with actions like task_answer
        val priorCalls = listOf(
            PriorToolCall("task_wait", "task_wait::{\"task_ids\":[\"a\"]}", 1000L),
            PriorToolCall("task_answer", "task_answer::{\"task_id\":\"a\"}", 2000L),
            PriorToolCall("task_wait", "task_wait::{\"task_ids\":[\"a\"]}", 3000L),
            PriorToolCall("task_answer", "task_answer::{\"task_id\":\"a\"}", 4000L),
            PriorToolCall("task_wait", "task_wait::{\"task_ids\":[\"a\"]}", 5000L),
            PriorToolCall("task_answer", "task_answer::{\"task_id\":\"a\"}", 6000L),
        )
        val decision = LoopGuard.evaluate(
            priorCalls = priorCalls,
            toolName = "task_wait",
            signature = "task_wait::{\"task_ids\":[\"a\"]}",
            nowMs = 7000L,
        )
        assertFalse("Intervening task_answer must reset task_wait loop count", decision.block)
    }

    private class InMemoryTaskSessionDao : TaskSessionDao {
        private val map = ConcurrentHashMap<String, TaskSessionEntity>()
        private val state = MutableStateFlow<List<TaskSessionEntity>>(emptyList())
        @Volatile var onAfterGetById: ((String) -> Unit)? = null
        var observationError: IOException? = null
        private fun publish() { state.value = map.values.sortedByDescending { it.updatedAtMs } }

        fun markFinishedSync(conversationId: String, status: String, summary: String?) {
            val now = System.currentTimeMillis()
            map[conversationId]?.let {
                map[conversationId] = it.copy(status = status, summary = summary, updatedAtMs = now, finishedAtMs = now)
            }
            publish()
        }

        override suspend fun upsert(entity: TaskSessionEntity) { map[entity.conversationId] = entity; publish() }
        override suspend fun getById(conversationId: String): TaskSessionEntity? {
            val result = map[conversationId]
            onAfterGetById?.invoke(conversationId)
            return result
        }
        override fun observeById(conversationId: String): Flow<TaskSessionEntity?> = state.map {
            observationError?.let { throw it }
            map[conversationId]
        }
        override fun observeTasksFlow(limit: Int): Flow<List<TaskSessionEntity>> = state.map { it.take(limit) }
        override suspend fun listTasksSince(sinceMs: Long) =
            listTasks(Int.MAX_VALUE).filter { it.sessionKind == "task" && (it.finishedAtMs ?: it.updatedAtMs) >= sinceMs }
        override suspend fun listTasks(limit: Int): List<TaskSessionEntity> = state.value.take(limit)
        override fun observeActiveTasksFlow(): Flow<List<TaskSessionEntity>> = state
        override fun observeAwaitingTasksFlow(): Flow<List<TaskSessionEntity>> = state
        override fun observeScratchpadsFlow(limit: Int): Flow<List<TaskSessionEntity>> = state
        override suspend fun listScratchpadIds(): List<String> = emptyList()
        override suspend fun markStaleActiveTasksInterrupted(reason: String, nowMs: Long, createdBeforeMs: Long): Int = 0
        override suspend fun updateTitle(conversationId: String, title: String, updatedAtMs: Long) {}
        override suspend fun updateStatus(conversationId: String, status: String, updatedAtMs: Long, finishedAtMs: Long?) {
            map[conversationId]?.let { map[conversationId] = it.copy(status = status, updatedAtMs = updatedAtMs, finishedAtMs = finishedAtMs) }
            publish()
        }
        override suspend fun updatePendingRequest(conversationId: String, status: String, pendingRequestJson: String?, updatedAtMs: Long) {}
        override suspend fun updateGrantedPacks(conversationId: String, grantedPacksJson: String, updatedAtMs: Long) {}
        override suspend fun updatePackGrants(conversationId: String, grantedPacksJson: String, oneTimePacksJson: String, updatedAtMs: Long) {
            map[conversationId]?.let { map[conversationId] = it.copy(grantedPacksJson = grantedPacksJson, oneTimePacksJson = oneTimePacksJson, updatedAtMs = updatedAtMs) }
            publish()
        }
        override suspend fun listAwaitingTasks(): List<TaskSessionEntity> =
            map.values.filter { it.sessionKind == "task" && it.status in setOf("awaiting_user", "awaiting_approval") }
        override suspend fun updateProgress(conversationId: String, tripCount: Int, tokensIn: Long, tokensOut: Long, updatedAtMs: Long, runId: String?) {}
        override suspend fun markFinished(conversationId: String, status: String, summary: String?, updatedAtMs: Long, finishedAtMs: Long) {
            map[conversationId]?.let { map[conversationId] = it.copy(status = status, summary = summary, updatedAtMs = updatedAtMs, finishedAtMs = finishedAtMs) }
            publish()
        }
        override suspend fun deleteById(conversationId: String) { map.remove(conversationId); publish() }
    }

    private class InMemoryTaskArtifactDao : TaskArtifactDao {
        override suspend fun upsert(artifact: TaskArtifactEntity) {}
        override suspend fun upsertAll(artifacts: List<TaskArtifactEntity>) {}
        override suspend fun getById(id: String): TaskArtifactEntity? = null
        override fun observeById(id: String): Flow<TaskArtifactEntity?> = MutableStateFlow(null)
        override suspend fun listForTask(taskConversationId: String): List<TaskArtifactEntity> = emptyList()
        override fun observeForTask(taskConversationId: String): Flow<List<TaskArtifactEntity>> = MutableStateFlow(emptyList())
        override fun observeRecentMeta(limit: Int): Flow<List<TaskArtifactMetaRow>> = MutableStateFlow(emptyList())
        override fun observeCountsByTask(): Flow<List<me.rerere.rikkahub.data.db.dao.TaskArtifactCountRow>> = MutableStateFlow(emptyList())
        override suspend fun deleteById(id: String) {}
        override suspend fun deleteForTask(taskConversationId: String) {}
    }

    private class NoOpAgentRunDao : AgentRunDao {
        override suspend fun insert(row: AgentRun) {}
        override suspend fun update(row: AgentRun) {}
        override suspend fun getById(id: String): AgentRun? = null
        override suspend fun findStranded(beforeMs: Long): List<AgentRun> = emptyList()
        override suspend fun touchHeartbeat(id: String, nowMs: Long): Int = 0
        override suspend fun findInFlight(): List<AgentRun> = emptyList()
        override fun observeRecent(limit: Int): Flow<List<AgentRun>> = MutableStateFlow(emptyList())
        override suspend fun getRecent(limit: Int): List<AgentRun> = emptyList()
        override suspend fun getByDomainId(kind: String, domainId: String, limit: Int): List<AgentRun> = emptyList()
        override suspend fun getChildren(parentRunId: String): List<AgentRun> = emptyList()
        override suspend fun count(): Int = 0
        override suspend fun countByStatusSince(status: String, sinceMs: Long): Int = 0
        override suspend fun purgeOldest(cap: Int) {}
    }
}
