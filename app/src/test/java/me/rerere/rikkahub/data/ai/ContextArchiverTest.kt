package me.rerere.rikkahub.data.ai

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.ArchiveState
import me.rerere.rikkahub.data.bot.ArchiveTransition
import me.rerere.rikkahub.data.bot.ArchiveUndoRecord
import me.rerere.rikkahub.data.model.ContextArchiveSettings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.uuid.Uuid

class ContextArchiverTest {
    private val zone: ZoneId = ZoneOffset.UTC
    private val defaults = ContextArchiveSettings()
    private val taskId = "11111111-2222-3333-4444-555555555555"

    @Test
    fun `first message after the cutoff folds all of yesterday regardless of size`() {
        val nodes = turn("12-22T21:00", "old question", "old answer") + user("12-23T09:00", "new task")

        val plan = plan(nodes, tokens = 100)

        assertEquals(ArchivePlan(ArchiveKind.OVERNIGHT, 2), plan)
    }

    @Test
    fun `a session worked through the cutoff is never cut`() {
        val nodes = turn("12-23T03:40", "late work", "partial") + user("12-23T04:10", "go on")

        assertNull(plan(nodes, tokens = 900_000))
    }

    @Test
    fun `same day burst of any size stays verbatim`() {
        val nodes = (0 until 12).flatMap { turn("12-23T%02d:%02d".format(9 + it / 2, it % 2 * 30), "step $it", "done") } +
            user("12-23T15:00", "next step")

        assertNull(plan(nodes, tokens = 700_000))
    }

    @Test
    fun `task finished after the cutoff keeps its dispatch turn for the whole day`() {
        val nodes = turn("12-22T20:00", "unrelated", "ok") +
            dispatchTurn("12-22T23:00") +
            turn("12-23T05:00", "[Task Completed]\ntask_id: $taskId", "report") +
            user("12-23T09:00", "how did it go")

        val finished = task(active = false, finished = "12-23T05:00")
        assertEquals(2, plan(nodes, tasks = listOf(finished))?.boundary)

        val nextDay = nodes + assistant("12-23T09:01", "fine") + user("12-24T09:00", "new task")
        assertEquals(nextDay.size - 1, plan(nextDay, tasks = listOf(finished))?.boundary)
    }

    @Test
    fun `an abandoned question stops pinning old context`() {
        val nodes = dispatchTurn("12-18T23:00") + user("12-23T09:00", "new task")

        assertEquals(2, plan(nodes, tasks = listOf(task(active = true, updated = "12-18T23:05")))?.boundary)
        assertNull(plan(nodes, tasks = listOf(task(active = true, updated = "12-23T08:59"))))
    }

    @Test
    fun `frequent scheduled briefings neither hide the day boundary nor count as activity`() {
        val briefings = (0 until 20).flatMap { i ->
            turn("12-23T%02d:%02d".format(i / 2, i % 2 * 30), "[定时任务简报] feed", "noted")
        }
        val nodes = turn("12-22T23:50", "old question", "old answer") + briefings + user("12-23T10:00", "new task")

        val boundary = plan(nodes)!!.boundary

        // 00:00-03:30 belongs to yesterday; the briefing at 04:00 opens today.
        assertEquals(2 + 8 * 2, boundary)
    }

    @Test
    fun `idle archive needs both the pause and the size and keeps the latest human turns`() {
        val nodes = turn("12-23T08:00", "a", "1") + turn("12-23T08:30", "b", "2") + turn("12-23T09:00", "c", "3")
        val afterPause = nodes + user("12-23T11:30", "d")
        val withoutPause = nodes + user("12-23T10:00", "d")

        assertEquals(ArchivePlan(ArchiveKind.IDLE, 2), plan(afterPause, tokens = 40_000))
        assertNull(plan(afterPause, tokens = 39_999))
        assertNull(plan(withoutPause, tokens = 400_000))
        assertNull(plan(afterPause, tokens = 400_000, settings = defaults.copy(idleEnabled = false)))
    }

    @Test
    fun `idle archive waits while a dispatched task is running`() {
        val nodes = turn("12-23T07:00", "a", "1") + turn("12-23T07:10", "b", "2") +
            dispatchTurn("12-23T08:00") + user("12-23T12:00", "status?")

        assertNull(plan(nodes, tokens = 400_000, tasks = listOf(task(active = true, updated = "12-23T11:59"))))
        assertEquals(
            2,
            plan(nodes, tokens = 400_000, tasks = listOf(task(active = false, finished = "12-23T08:30")))?.boundary,
        )
    }

    @Test
    fun `only a new user message can trigger and nothing is archived twice`() {
        val nodes = turn("12-22T21:00", "q", "a") + user("12-23T09:00", "new")

        assertNull(plan(nodes.dropLast(1), tokens = 900_000))
        val archive = compaction("<context_archive kind=\"overnight\">", nodes[1].id, "12-23T09:00")
        assertNull(plan(nodes, rawTailStart = 2, existing = archive))
        assertEquals(2, plan(nodes, rawTailStart = 2, existing = archive.copy(createdAt = at("12-22T22:00")))?.boundary)
    }

    @Test
    fun `log keeps the words of both sides and drops reasoning and tool output`() {
        val nodes = listOf(
            user("12-22T21:00", "compare the two phones"),
            message(
                "12-22T21:01", MessageRole.ASSISTANT,
                UIMessagePart.Reasoning("SECRET-REASONING"),
                UIMessagePart.Text("let me look"),
                tool("search_web", """{"query":"x"}""", "HUGE-OUTPUT"),
                tool("search_web", """{"query":"y"}""", "Error: timeout"),
                tool("ask_user", """{"questions":[{"id":"q","question":"budget?"}]}""", "ignored",
                    ToolApprovalState.Answered("""{"q":"under 3000"}""")),
                UIMessagePart.Text("Buy the first one."),
            ),
        )

        val text = render(nodes, ArchivePlan(ArchiveKind.MANUAL, 2))

        assertTrue(text.contains("[12-22 21:00] User: compare the two phones"))
        assertTrue(text.contains("search_web×2 (1 failed)"))
        assertTrue(text.contains("under 3000"))
        assertTrue(text.contains("Reply (id=${nodes[1].id}): Buy the first one."))
        listOf("SECRET-REASONING", "HUGE-OUTPUT", "let me look").forEach { assertFalse(it, text.contains(it)) }
    }

    @Test
    fun `log covers the configured days but never loses the newest turn`() {
        val nodes = turn("12-10T10:00", "ancient", "x") + turn("12-21T10:00", "recent", "y")
        val withinWindow = render(nodes, ArchivePlan(ArchiveKind.OVERNIGHT, 4), now = "12-23T09:00")
        assertTrue(withinWindow.contains("recent"))
        assertFalse(withinWindow.contains("ancient"))
        assertTrue(withinWindow.contains("(1 older turns not shown)"))

        val afterHoliday = render(nodes, ArchivePlan(ArchiveKind.OVERNIGHT, 4), now = "12-31T09:00")
        assertTrue(afterHoliday.contains("recent"))
    }

    @Test
    fun `log stays within its budget for very long turns`() {
        val nodes = (0 until 60).flatMap { turn("12-22T%02d:%02d".format(8 + it / 6, it % 6 * 10), "问".repeat(9_000), "答".repeat(9_000)) }

        val text = render(nodes, ArchivePlan(ArchiveKind.OVERNIGHT, nodes.size))

        val tokens = ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user(text)))
        assertTrue("tokens=$tokens", tokens in 10_000..17_000)
    }

    @Test
    fun `task section combines the digest with tasks finished after it`() {
        val nodes = turn("12-22T21:00", "q", "a")
        val tasks = listOf(
            task(active = false, finished = "12-22T10:00").copy(id = "new", title = "Fresh task", summary = "all good"),
            task(active = false, finished = "12-19T10:00").copy(id = "old", title = "Covered by digest"),
            task(active = false, finished = "12-22T11:00").copy(id = "cron", title = "Daily feed", scheduled = true),
        )

        val text = render(nodes, ArchivePlan(ArchiveKind.OVERNIGHT, 2), tasks = tasks, digest = "- digest line", digestAt = "12-20T00:00")

        assertTrue(text.contains("- digest line"))
        assertTrue(text.contains("Fresh task (succeeded, task_id=new): all good"))
        assertFalse(text.contains("Covered by digest"))
        assertFalse(text.contains("Daily feed"))

        val expired = render(nodes, ArchivePlan(ArchiveKind.OVERNIGHT, 2), digest = "- digest line", digestAt = "12-01T00:00")
        assertFalse(expired.contains("- digest line"))
    }

    @Test
    fun `idle archive carries a same day checkpoint through repeated archiving`() {
        val nodes = turn("12-23T08:00", "q", "a")
        val summary = compaction("## 1. Open todos\n- ship it", nodes[0].id, "12-23T08:30")
        val first = render(nodes, ArchivePlan(ArchiveKind.IDLE, 2), existing = summary, now = "12-23T12:00")
        assertTrue(first.contains("- ship it"))

        val archive = compaction(first, nodes[1].id, "12-23T12:00")
        assertTrue(ContextArchiver.isArchive(archive))
        assertTrue(render(nodes, ArchivePlan(ArchiveKind.IDLE, 2), existing = archive, now = "12-23T15:00").contains("- ship it"))
        assertFalse(render(nodes, ArchivePlan(ArchiveKind.OVERNIGHT, 2), existing = archive, now = "12-24T09:00").contains("- ship it"))
        assertFalse(render(nodes, ArchivePlan(ArchiveKind.MANUAL, 2), existing = archive, now = "12-23T15:00").contains("- ship it"))
    }

    @Test
    fun `manual archive folds everything unless a tool is waiting`() {
        val nodes = turn("12-23T08:00", "q", "a")
        assertEquals(2, ContextArchiver.planManual(nodes, 0, null)?.boundary)

        val archive = compaction("<context_archive kind=\"manual\">", nodes[1].id, "12-23T09:00")
        assertNull(ContextArchiver.planManual(nodes, 2, archive))

        val waiting = nodes + message(
            "12-23T09:00", MessageRole.ASSISTANT,
            UIMessagePart.Tool("call", "ask_user", "{}", emptyList(), ToolApprovalState.Pending),
        )
        assertNull(ContextArchiver.planManual(waiting, 0, null))
    }

    @Test
    fun `archived request contains no assistant messages to replay and originals stay untouched`() {
        val nodes = dispatchTurn("12-22T21:00") + user("12-23T09:00", "new task")
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val archive = compaction(render(nodes, plan(nodes)!!), nodes[1].id, "12-23T09:00")
            .copy(conversationId = conversation.id, tailStartNodeId = nodes[2].id)

        val view = ContextCompactionView.build(conversation, archive)

        assertEquals(listOf(MessageRole.USER, MessageRole.USER), view.messages.map { it.role })
        assertEquals("new task", view.messages.last().toText())
        assertEquals(nodes, conversation.messageNodes)
    }

    @Test
    fun `cutoff follows the local clock`() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val beforeCutoff = Instant.parse("2026-12-22T19:59:00Z").toEpochMilli()
        assertEquals(
            Instant.parse("2026-12-21T20:00:00Z").toEpochMilli(),
            ContextArchiver.latestCutoffMs(beforeCutoff, 240, shanghai),
        )
        assertEquals(
            Instant.parse("2026-12-22T20:00:00Z").toEpochMilli(),
            ContextArchiver.nextCutoffMs(beforeCutoff, 240, shanghai),
        )
    }

    @Test
    fun `idle folding cannot cross a dispatch protected by the overnight policy`() {
        val nodes = turn("12-22T20:00", "unrelated", "ok") + dispatchTurn("12-22T23:00") +
            turn("12-23T05:00", "[Task Completed]\ntask_id: $taskId", "report") +
            turn("12-23T06:00", "one", "1") + turn("12-23T06:10", "two", "2") +
            user("12-23T09:00", "status?")
        val tasks = listOf(task(active = false, finished = "12-23T05:00"))
        val settings = defaults.copy(idleMinTokensK = 0)
        assertEquals(2, plan(nodes, settings = settings, tasks = tasks)?.boundary)
        assertNull(plan(nodes, settings = settings, tasks = tasks, rawTailStart = 2))
    }

    @Test
    fun `fresh task titles and summaries are redacted before clipping`() {
        val task = task(active = false, finished = "12-22T21:00")
            .copy(title = "password=private-example", summary = "Cookie: session=private-example")
        val log = render(turn("12-22T20:00", "hello", "ok"), ArchivePlan(ArchiveKind.MANUAL, 2), tasks = listOf(task))
        assertTrue(log.contains("task_id=$taskId"))
        assertFalse(log.contains("private-example"))
    }

    @Test
    fun `interrupted archive and restore use the persisted compaction as the commit point`() {
        val old = compaction("<context_archive>old", Uuid.random(), "12-22T09:00")
        val prior = ArchiveState(ArchiveUndoRecord.of(old, null))
        val new = old.copy(summary = "<context_archive>new", createdAt = at("12-23T09:00"))
        val undo = ArchiveUndoRecord.of(new, old)
        val archive = ArchiveTransition(undo)
        assertEquals(prior, archive.resolve(old, prior))
        assertEquals(ArchiveState(undo), archive.resolve(new, prior))
        val restore = ArchiveTransition(undo, restoreUntilMs = 123L)
        assertEquals(ArchiveState(undo), restore.resolve(new, ArchiveState(undo)))
        assertEquals(ArchiveState(holdUntilMs = 123L), restore.resolve(old, ArchiveState(undo)))
        assertEquals(ArchiveState(holdUntilMs = 123L), restore.resolve(null, ArchiveState(undo)))
    }

    @Test
    fun `undo record restores the replaced compaction exactly`() {
        val previous = compaction("summary", Uuid.random(), "12-22T10:00")
        val archive = previous.copy(summary = "<context_archive>", createdAt = at("12-23T09:00"))

        assertEquals(previous, ArchiveUndoRecord.of(archive, previous).previousCompaction())
        assertNull(ArchiveUndoRecord.of(archive, null).previousCompaction())
    }

    private fun plan(
        nodes: List<MessageNode>,
        tokens: Int = 1_000,
        rawTailStart: Int = 0,
        existing: ConversationCompaction? = null,
        settings: ContextArchiveSettings = defaults,
        tasks: List<ArchiveTask> = emptyList(),
    ) = ContextArchiver.planAutomatic(nodes, rawTailStart, existing, tokens, settings, tasks, zone)

    private fun render(
        nodes: List<MessageNode>,
        plan: ArchivePlan,
        existing: ConversationCompaction? = null,
        now: String = "12-23T09:00",
        tasks: List<ArchiveTask> = emptyList(),
        digest: String = "",
        digestAt: String = "12-20T00:00",
    ) = ContextArchiver.render(
        nodes, plan, existing, at(now).toEpochMilli(), defaults, tasks, digest, at(digestAt).toEpochMilli(), zone,
    )

    private fun at(time: String): Instant = Instant.parse("2026-${time}:00Z")

    private fun message(time: String, role: MessageRole, vararg parts: UIMessagePart) = MessageNode.of(
        UIMessage(role = role, parts = parts.toList(), createdAt = LocalDateTime.parse("2026-$time")),
    )

    private fun user(time: String, text: String) = message(time, MessageRole.USER, UIMessagePart.Text(text))

    private fun assistant(time: String, text: String) = message(time, MessageRole.ASSISTANT, UIMessagePart.Text(text))

    private fun turn(time: String, question: String, answer: String) = listOf(user(time, question), assistant(time, answer))

    private fun tool(
        name: String,
        input: String,
        output: String,
        state: ToolApprovalState = ToolApprovalState.Auto,
    ) = UIMessagePart.Tool(Uuid.random().toString(), name, input, listOf(UIMessagePart.Text(output)), state)

    private fun dispatchTurn(time: String) = listOf(
        user(time, "run the big job"),
        message(
            time, MessageRole.ASSISTANT,
            tool("task_dispatch", """{"title":"job"}""", """{"task_id":"$taskId","status":"queued"}"""),
            UIMessagePart.Text("started"),
        ),
    )

    private fun task(active: Boolean, updated: String = "12-22T23:00", finished: String? = null) = ArchiveTask(
        id = taskId,
        title = "job",
        status = if (active) "running" else "succeeded",
        summary = null,
        active = active,
        scheduled = false,
        updatedAtMs = at(finished ?: updated).toEpochMilli(),
        finishedAtMs = finished?.let { at(it).toEpochMilli() },
    )

    private fun compaction(summary: String, sourceEnd: Uuid, created: String) = ConversationCompaction(
        conversationId = Uuid.random(),
        summary = summary,
        tailStartNodeId = null,
        sourceEndNodeId = sourceEnd,
        summaryModelId = Uuid.random(),
        isAuto = false,
        sourceTokenEstimate = 1,
        createdAt = at(created),
    )
}
