package me.rerere.rikkahub.data.ai

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.bot.ConversationRedactor
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.model.ContextArchiveSettings
import me.rerere.rikkahub.data.model.ConversationCompaction
import me.rerere.rikkahub.data.model.MessageNode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.uuid.Uuid

enum class ArchiveKind(val wire: String) {
    IDLE("idle"),
    OVERNIGHT("overnight"),
    MANUAL("manual"),
}

data class ArchivePlan(
    val kind: ArchiveKind,
    /** Nodes before this index are replaced by the archive. */
    val boundary: Int,
)

/** The task facts needed to protect unfinished work and to list recent outcomes. */
data class ArchiveTask(
    val id: String,
    val title: String,
    val status: String,
    val summary: String?,
    val active: Boolean,
    val scheduled: Boolean,
    val updatedAtMs: Long,
    val finishedAtMs: Long?,
)

/**
 * Folds finished turns of the never-ending Main Bot conversation into one deterministic log.
 *
 * The log is a single user-role message, stored as an ordinary [ConversationCompaction]. Keeping
 * trimmed assistant messages instead would break providers that require every assistant message
 * to be replayed with its original reasoning whenever tools are declared.
 */
object ContextArchiver {
    private const val OPEN_TAG = "<context_archive"
    private const val CLOSE_TAG = "</context_archive>"

    /** Turns closer together than this belong to one working session and share its day. */
    private const val SESSION_GAP_MS = 60 * 60_000L
    private const val DAY_MS = 24 * 60 * 60_000L

    /** An active task untouched for this long (e.g. an unanswered question) stops pinning context. */
    private const val ACTIVE_TASK_STALE_MS = DAY_MS

    private const val LOG_MAX_TOKENS = 15_000
    private const val LOG_INDEX_MAX_TOKENS = 1_000
    private const val TASK_SECTION_MAX_TOKENS = 2_000
    private const val USER_TEXT_MAX_CHARS = 2_000
    private const val REPLY_MAX_CHARS = 2_400
    private const val EVENT_MAX_CHARS = 600
    private const val ANSWER_MAX_CHARS = 600
    private const val INDEX_MAX_CHARS = 80
    private const val TASK_SUMMARY_MAX_CHARS = 200
    private const val CHECKPOINT_MAX_CHARS = 9_000

    private val EVENT_PREFIXES = listOf("[Task Completed]", "[系统事件", "[定时任务")
    private val SCHEDULED_BRIEFING_PREFIXES = listOf("[定时任务")

    /** Tools whose payload names a task this turn started or resumed. */
    private val TASK_STARTING_TOOLS = setOf("task_dispatch", "task_steer", "code_mode")
    private val TASK_ID_REGEX = Regex("""\\?"task_id\\?"\s*:\s*\\?"([0-9a-fA-F-]{36})""")
    private val EVENT_TASK_ID_REGEX = Regex("""(?m)^task_id: ([0-9a-fA-F-]{36})""")
    private val CHECKPOINT_REGEX =
        Regex("<checkpoint>\\n(.*?)\\n</checkpoint>", RegexOption.DOT_MATCHES_ALL)
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val TIME_FORMAT = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.US)
    private val DATE_FORMAT = DateTimeFormatter.ofPattern("MM-dd", Locale.US)

    internal data class Turn(
        val start: Int,
        val endExclusive: Int,
        val startMs: Long,
        val endMs: Long,
        val isEvent: Boolean,
        val isScheduledBriefing: Boolean,
        val startedTaskIds: Set<String>,
    )

    /** Branches can have the MAIN_BOT session kind but never share the pinned chat's undo state. */
    fun ownsArchive(conversationId: Uuid): Boolean = conversationId == MAIN_BOT_CONVERSATION_ID

    fun isArchive(compaction: ConversationCompaction?): Boolean =
        compaction?.summary?.startsWith(OPEN_TAG) == true

    /** The most recent day boundary at or before [nowMs]. */
    fun latestCutoffMs(nowMs: Long, cutoffMinutes: Int, zone: ZoneId): Long {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val time = java.time.LocalTime.of(cutoffMinutes / 60, cutoffMinutes % 60)
        val today = now.toLocalDate().atTime(time).atZone(zone)
        val cutoff = if (today.isAfter(now)) now.toLocalDate().minusDays(1).atTime(time).atZone(zone) else today
        return cutoff.toInstant().toEpochMilli()
    }

    fun nextCutoffMs(nowMs: Long, cutoffMinutes: Int, zone: ZoneId): Long =
        Instant.ofEpochMilli(latestCutoffMs(nowMs, cutoffMinutes, zone)).atZone(zone)
            .plusDays(1).toInstant().toEpochMilli()

    /**
     * Decides whether the user message that ends [nodes] should first fold older turns.
     *
     * [estimatedTokens] is the size of the request as it would be sent without archiving.
     */
    fun planAutomatic(
        nodes: List<MessageNode>,
        rawTailStart: Int,
        existing: ConversationCompaction?,
        estimatedTokens: Int,
        settings: ContextArchiveSettings,
        tasks: List<ArchiveTask>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): ArchivePlan? {
        if (nodes.lastOrNull()?.currentMessage?.role != MessageRole.USER) return null
        if (hasPendingTool(nodes, rawTailStart)) return null
        val turns = splitTurns(nodes, zone)
        if (turns.size < 2) return null
        val nowMs = turns.last().startMs
        val cutoffMs = latestCutoffMs(nowMs, settings.dayCutoffMinutes, zone)

        // A task completed since the cutoff must also survive idle folding later the same day.
        val pinnedIds = tasks.filter { task ->
            if (task.active) {
                task.updatedAtMs >= cutoffMs - ACTIVE_TASK_STALE_MS
            } else {
                (task.finishedAtMs ?: 0L) >= cutoffMs
            }
        }.mapTo(HashSet()) { it.id }
        val pinnedStart = if (settings.overnightEnabled) {
            turns.firstOrNull { turn ->
                turn.endExclusive > rawTailStart && turn.startedTaskIds.any(pinnedIds::contains)
            }?.start ?: nodes.size
        } else nodes.size
        val overnight = if (settings.overnightEnabled) {
            planOvernight(turns, rawTailStart, existing, pinnedStart, cutoffMs)
        } else {
            null
        }
        val idle = if (settings.idleEnabled) {
            val remainingTokens = overnight?.let {
                ContextBudgetPlanner.estimateContextTokens(nodes.drop(it).map(MessageNode::currentMessage))
            } ?: estimatedTokens
            planIdle(turns, overnight ?: rawTailStart, remainingTokens, settings, tasks, nowMs)
                ?.coerceAtMost(pinnedStart)?.takeIf { it > rawTailStart }
        } else {
            null
        }
        return when {
            overnight != null -> ArchivePlan(ArchiveKind.OVERNIGHT, maxOf(overnight, idle ?: 0))
            idle != null -> ArchivePlan(ArchiveKind.IDLE, idle)
            else -> null
        }
    }

    fun planManual(
        nodes: List<MessageNode>,
        rawTailStart: Int,
        existing: ConversationCompaction?,
    ): ArchivePlan? {
        if (nodes.isEmpty() || hasPendingTool(nodes, rawTailStart)) return null
        if (rawTailStart >= nodes.size && isArchive(existing)) return null
        return ArchivePlan(ArchiveKind.MANUAL, nodes.size)
    }

    fun hasPendingTool(nodes: List<MessageNode>, fromIndex: Int = 0): Boolean =
        nodes.drop(fromIndex).any { node -> node.currentMessage.getTools().any { it.isPending } }

    private fun planOvernight(
        turns: List<Turn>,
        rawTailStart: Int,
        existing: ConversationCompaction?,
        pinnedStart: Int,
        cutoffMs: Long,
    ): Int? {
        // Frequent scheduled briefings would otherwise chain separate days into one session.
        val conversational = turns.indices.filterNot { turns[it].isScheduledBriefing }
        var keepFrom = conversational.firstOrNull() ?: return null
        var sessionEndMs = turns[keepFrom].endMs
        for (index in conversational.drop(1)) {
            val turn = turns[index]
            if (turn.startMs - sessionEndMs >= SESSION_GAP_MS) {
                if (sessionEndMs >= cutoffMs) break
                keepFrom = index
                sessionEndMs = turn.endMs
            } else {
                sessionEndMs = maxOf(sessionEndMs, turn.endMs)
            }
        }
        while (keepFrom > 0 && turns[keepFrom - 1].let { it.isScheduledBriefing && it.startMs >= cutoffMs }) keepFrom--

        val boundary = minOf(turns[keepFrom].start, pinnedStart)
        val replacesYesterdaysSummary = boundary == rawTailStart && boundary > 0 &&
            existing?.hasActiveSummary == true && existing.createdAt.toEpochMilli() < cutoffMs
        return boundary.takeIf { it > rawTailStart || replacesYesterdaysSummary }
    }

    private fun planIdle(
        turns: List<Turn>,
        rawTailStart: Int,
        estimatedTokens: Int,
        settings: ContextArchiveSettings,
        tasks: List<ArchiveTask>,
        nowMs: Long,
    ): Int? {
        if (estimatedTokens < settings.idleMinTokensK * 1_000L) return null
        // A periodic briefing is not a sign that anyone is still working on the conversation.
        val lastActivityMs = turns.dropLast(1).filterNot { it.isScheduledBriefing }.maxOfOrNull { it.endMs }
            ?: return null
        if (nowMs - lastActivityMs < settings.idleMinutes * 60_000L) return null

        val activeIds = tasks.filter { it.active && it.updatedAtMs >= nowMs - ACTIVE_TASK_STALE_MS }
            .mapTo(HashSet()) { it.id }
        if (turns.any { it.endExclusive > rawTailStart && it.startedTaskIds.any(activeIds::contains) }) return null

        var keepFrom = turns.lastIndex
        var remaining = settings.idleKeepTurns
        while (remaining > 0 && keepFrom > 0) {
            keepFrom--
            if (!turns[keepFrom].isEvent) remaining--
        }
        return turns[keepFrom].start.takeIf { it > rawTailStart }
    }

    internal fun splitTurns(nodes: List<MessageNode>, zone: ZoneId): List<Turn> {
        val starts = nodes.indices.filter { index ->
            index == 0 || nodes[index].currentMessage.role == MessageRole.USER
        }
        return starts.mapIndexed { position, start ->
            val end = starts.getOrNull(position + 1) ?: nodes.size
            val messages = nodes.subList(start, end).map(MessageNode::currentMessage)
            val opening = messages.first().takeIf { it.role == MessageRole.USER }?.toText()?.trimStart().orEmpty()
            Turn(
                start = start,
                endExclusive = end,
                startMs = messages.first().createdAt.toEpochMs(zone),
                endMs = messages.maxOf { (it.finishedAt ?: it.createdAt).toEpochMs(zone) },
                isEvent = EVENT_PREFIXES.any(opening::startsWith),
                isScheduledBriefing = SCHEDULED_BRIEFING_PREFIXES.any(opening::startsWith),
                startedTaskIds = messages.flatMapTo(LinkedHashSet(), ::startedTaskIds),
            )
        }
    }

    private fun startedTaskIds(message: UIMessage): List<String> = message.getTools()
        .filter { it.toolName in TASK_STARTING_TOOLS }
        .flatMap { tool ->
            val payload = tool.input + "\n" + tool.output.filterIsInstance<UIMessagePart.Text>()
                .joinToString("\n") { it.text }
            TASK_ID_REGEX.findAll(payload).map { it.groupValues[1] }.toList()
        }

    /**
     * Renders the archive from the original messages, so repeated archiving never summarizes a
     * previous summary. Only an [ArchiveKind.IDLE] archive carries over a checkpoint: it covers
     * work from the same day, which may well continue.
     */
    fun render(
        nodes: List<MessageNode>,
        plan: ArchivePlan,
        existing: ConversationCompaction?,
        nowMs: Long,
        settings: ContextArchiveSettings,
        tasks: List<ArchiveTask>,
        taskDigest: String,
        taskDigestUpdatedAtMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val cutoffMs = latestCutoffMs(nowMs, settings.dayCutoffMinutes, zone)
        val archived = splitTurns(nodes.take(plan.boundary), zone)
        val windowStartMs = cutoffMs - settings.logDays * DAY_MS
        // Always keep the newest turn so a long absence does not erase what was last discussed.
        val inWindow = archived.filterIndexed { index, turn ->
            index == archived.lastIndex || turn.endMs >= windowStartMs
        }

        val detailed = ArrayDeque<String>()
        val detailedTurns = mutableListOf<Turn>()
        var usedTokens = 0
        for (turn in inWindow.asReversed()) {
            val text = renderTurn(nodes, turn)
            val cost = tokensOf(text)
            if (detailed.isNotEmpty() && usedTokens + cost > LOG_MAX_TOKENS) break
            usedTokens += cost
            detailed.addFirst(text)
            detailedTurns += turn
        }

        val indexed = ArrayDeque<String>()
        var indexTokens = 0
        for (turn in inWindow.dropLast(detailed.size).asReversed()) {
            val line = renderIndexLine(nodes, turn)
            val cost = tokensOf(line)
            if (indexTokens + cost > LOG_INDEX_MAX_TOKENS) break
            indexTokens += cost
            indexed.addFirst(line)
        }
        val omitted = archived.size - detailed.size - indexed.size

        val taskSection = renderTasks(
            nowMs = nowMs,
            windowDays = settings.taskSummaryDays,
            tasks = tasks,
            digest = taskDigest,
            digestUpdatedAtMs = taskDigestUpdatedAtMs,
            shownTaskIds = detailedTurns.flatMapTo(HashSet()) { mentionedTaskIds(nodes, it) },
            zone = zone,
        )
        val checkpoint = if (plan.kind == ArchiveKind.IDLE) carriedCheckpoint(existing, cutoffMs) else null

        return buildString {
            appendLine("$OPEN_TAG kind=\"${plan.kind.wire}\" at=\"${formatTime(nowMs, zone)}\">")
            appendLine(
                "Record of earlier, finished turns. It is background, not a new request. Tool calls, reasoning " +
                    "and long text were removed; read any original with conversation_history(record_id=\"<id>\"). " +
                    "Look up anything older with conversation_search.",
            )
            if (taskSection.isNotEmpty()) {
                appendLine()
                appendLine("<recent_task_summary>")
                appendLine(taskSection)
                appendLine("</recent_task_summary>")
            }
            if (!checkpoint.isNullOrBlank()) {
                appendLine()
                appendLine("<checkpoint>")
                appendLine(checkpoint)
                appendLine("</checkpoint>")
            }
            appendLine()
            appendLine("<session_log>")
            if (omitted > 0) appendLine("($omitted older turns not shown)")
            indexed.forEach(::appendLine)
            detailed.forEach { turn ->
                appendLine()
                appendLine(turn)
            }
            appendLine("</session_log>")
            append(CLOSE_TAG)
        }
    }

    private fun carriedCheckpoint(existing: ConversationCompaction?, cutoffMs: Long): String? {
        val summary = existing?.summary?.takeIf { it.isNotBlank() } ?: return null
        if (existing.createdAt.toEpochMilli() < cutoffMs) return null
        if (isArchive(existing)) return CHECKPOINT_REGEX.find(summary)?.groupValues?.get(1)
        return clip(summary.trim(), CHECKPOINT_MAX_CHARS, recordId = null)
    }

    private fun renderTurn(nodes: List<MessageNode>, turn: Turn): String = buildString {
        val turnNodes = nodes.subList(turn.start, turn.endExclusive)
        val opening = turnNodes.first()
        val time = opening.currentMessage.createdAt.toJavaLocalDateTime().format(TIME_FORMAT)
        val replyNodes = if (opening.currentMessage.role == MessageRole.USER) {
            val text = messageText(opening.currentMessage)
            val limit = if (turn.isEvent) EVENT_MAX_CHARS else USER_TEXT_MAX_CHARS
            appendLine("[$time] ${if (turn.isEvent) "Event" else "User"}: ${clip(text, limit, opening.id.toString())}")
            turnNodes.drop(1)
        } else {
            appendLine("[$time]")
            turnNodes
        }
        val tools = replyNodes.flatMap { it.currentMessage.getTools() }
            .filterNot(ContextCompactionPresentation::isDisplayTool)
        if (tools.isNotEmpty()) {
            appendLine("Steps: ${describeTools(tools)}")
            tools.forEach { tool -> userAnswer(tool)?.let { appendLine("Asked user: $it") } }
        }
        // The process lives in the last node that has any; that is the record worth reopening.
        val recordNode = replyNodes.lastOrNull { it.currentMessage.getTools().isNotEmpty() } ?: replyNodes.lastOrNull()
        val reply = replyNodes.asReversed().firstNotNullOfOrNull { node -> finalText(node.currentMessage) }
        append("Reply")
        recordNode?.let { append(" (id=${it.id})") }
        append(": ")
        append(reply?.let { clip(it, REPLY_MAX_CHARS, recordId = null) } ?: "(none; the turn ended without an answer)")
    }

    private fun renderIndexLine(nodes: List<MessageNode>, turn: Turn): String {
        val opening = nodes[turn.start]
        val time = opening.currentMessage.createdAt.toJavaLocalDateTime().format(TIME_FORMAT)
        val record = nodes[turn.endExclusive - 1]
        return "- [$time] ${singleLine(messageText(opening.currentMessage), INDEX_MAX_CHARS)} (id=${record.id})"
    }

    private fun describeTools(tools: List<UIMessagePart.Tool>): String {
        val counts = tools.groupBy { it.toolName }.entries.joinToString(", ") { (name, calls) ->
            val failed = calls.count { call -> MicroCompact.inferStatusHint(call) !in SUCCESS_HINTS }
            val base = if (calls.size == 1) name else "$name×${calls.size}"
            if (failed > 0) "$base ($failed failed)" else base
        }
        val taskIds = tools.filter { it.toolName in TASK_STARTING_TOOLS }.flatMapTo(LinkedHashSet()) { tool ->
            startedTaskIds(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool)))
        }
        return if (taskIds.isEmpty()) counts else "$counts; task_id=${taskIds.joinToString(", ")}"
    }

    /** The user's own words can live inside a tool call; they must outlive the call. */
    private fun userAnswer(tool: UIMessagePart.Tool): String? {
        val answer = (tool.approvalState as? ToolApprovalState.Answered)?.answer
            ?: tool.takeIf { it.toolName == "ask_user" }?.output?.filterIsInstance<UIMessagePart.Text>()
                ?.joinToString("\n") { it.text }
            ?: return null
        if (answer.isBlank()) return null
        return "${singleLine(tool.input, ANSWER_MAX_CHARS)} -> ${singleLine(answer, ANSWER_MAX_CHARS)}"
    }

    private fun finalText(message: UIMessage): String? {
        val lastToolIndex = message.parts.indexOfLast { it is UIMessagePart.Tool }
        val closing = textOf(message.parts.drop(lastToolIndex + 1))
        if (closing.isNotBlank()) return closing
        return message.parts.filterIsInstance<UIMessagePart.Text>().lastOrNull { it.text.isNotBlank() }?.text?.trim()
    }

    private fun mentionedTaskIds(nodes: List<MessageNode>, turn: Turn): Set<String> =
        turn.startedTaskIds + EVENT_TASK_ID_REGEX.findAll(nodes[turn.start].currentMessage.toText())
            .map { it.groupValues[1] }

    private fun renderTasks(
        nowMs: Long,
        windowDays: Int,
        tasks: List<ArchiveTask>,
        digest: String,
        digestUpdatedAtMs: Long,
        shownTaskIds: Set<String>,
        zone: ZoneId,
    ): String {
        val windowStartMs = nowMs - windowDays * DAY_MS
        val currentDigest = digest.trim().takeIf { it.isNotEmpty() && digestUpdatedAtMs >= windowStartMs }
        val sinceMs = if (currentDigest != null) digestUpdatedAtMs else windowStartMs
        val lines = mutableListOf<String>()
        var used = currentDigest?.let(::tokensOf) ?: 0
        // Tasks finished after the digest was written are listed as-is until the next curation run.
        tasks.asSequence()
            .filter { !it.scheduled && it.id !in shownTaskIds && (it.finishedAtMs ?: it.updatedAtMs) > sinceMs }
            .sortedByDescending { it.finishedAtMs ?: it.updatedAtMs }
            .forEach { task ->
                val date = Instant.ofEpochMilli(task.finishedAtMs ?: task.updatedAtMs).atZone(zone).format(DATE_FORMAT)
                val outcome = task.summary?.takeIf { it.isNotBlank() }
                    ?.let { ": " + singleLine(ConversationRedactor.redact(it), TASK_SUMMARY_MAX_CHARS) }.orEmpty()
                val title = singleLine(ConversationRedactor.redact(task.title), INDEX_MAX_CHARS)
                val line = "- [$date] $title (${task.status}, task_id=${task.id})$outcome"
                val cost = tokensOf(line)
                if (used + cost > TASK_SECTION_MAX_TOKENS) return@forEach
                used += cost
                lines += line
            }
        return (listOfNotNull(currentDigest) + lines).joinToString("\n")
    }

    private fun messageText(message: UIMessage): String {
        val attachments = message.parts.mapNotNull { part ->
            when (part) {
                is UIMessagePart.Image -> "[image]"
                is UIMessagePart.Video -> "[video]"
                is UIMessagePart.Audio -> "[audio]"
                is UIMessagePart.Document -> "[file: ${part.fileName}]"
                else -> null
            }
        }
        return (listOf(textOf(message.parts)) + attachments).filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun textOf(parts: List<UIMessagePart>): String =
        parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()

    private fun clip(text: String, maxChars: Int, recordId: String?): String {
        if (text.length <= maxChars) return text
        val head = maxChars * 2 / 3
        val pointer = recordId?.let { "; id=$it" }.orEmpty()
        return text.take(head).trimEnd() + "\n[... ${text.length - maxChars} chars omitted$pointer ...]\n" +
            text.takeLast(maxChars - head).trimStart()
    }

    private fun singleLine(text: String, maxChars: Int): String {
        val flat = WHITESPACE_REGEX.replace(text.trim(), " ")
        return if (flat.length <= maxChars) flat else flat.take(maxChars).trimEnd() + "…"
    }

    private fun tokensOf(text: String): Int =
        ContextBudgetPlanner.estimateContextTokens(listOf(UIMessage.user(text)))

    private fun formatTime(ms: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(ms).atZone(zone).format(TIME_FORMAT)

    private fun LocalDateTime.toEpochMs(zone: ZoneId): Long =
        toJavaLocalDateTime().atZone(zone).toInstant().toEpochMilli()

    private val SUCCESS_HINTS = setOf("ok", "success", "completed", "queued", "running", "answered")
}
