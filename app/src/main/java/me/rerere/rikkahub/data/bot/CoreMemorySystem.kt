package me.rerere.rikkahub.data.bot

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.uuid.Uuid

private val Context.coreMemoryDataStore by preferencesDataStore(name = "core_memory")

/**
 * Well-known ID of the built-in system scheduled job that periodically revises the fixed
 * English Core Profile Memory. Users can adjust its interval or prompt, run it manually, or
 * disable it, but it can NEVER be deleted.
 */
const val SYSTEM_MEMORY_CURATION_JOB_ID = "system_memory_curation"

/** Default interval: every 5 days (within the 3–7 day recommended cadence). */
const val DEFAULT_MEMORY_CURATION_INTERVAL_DAYS = 5
const val DEFAULT_MEMORY_CURATION_INTERVAL_SECONDS = DEFAULT_MEMORY_CURATION_INTERVAL_DAYS * 24 * 3600 // 432,000s
const val DEFAULT_MEMORY_CURATION_CRON = "@every ${DEFAULT_MEMORY_CURATION_INTERVAL_DAYS}d"

/** Hard upper token cap for the fixed English Core Profile Memory appended to system prompt. */
const val CORE_MEMORY_MAX_TOKENS = 2_000

/** Max Task Sessions included in one recent-task digest read, newest first. */
internal const val RECENT_TASK_DIGEST_MAX_TASKS = 100

/** Max characters of a task summary passed to the recent-task digest. */
internal const val RECENT_TASK_DIGEST_SUMMARY_MAX_CHARS = 600

/** Exclusive tool names granted ONLY to the periodic Memory Curation session. */
val MEMORY_CURATION_TOOL_NAMES: Set<String> = setOf(
    "memory_curation_read_all_memories",
    "memory_curation_read_conversations",
    "memory_curation_write_core_memory",
    "memory_curation_manage_rag",
    "memory_curation_read_tasks",
    "memory_curation_write_task_digest",
)

fun isMemoryCurationToolAuthorized(toolName: String): Boolean =
    toolName in MEMORY_CURATION_TOOL_NAMES

private val LEGACY_UNITLESS_EVERY_REGEX = Regex("""^@every\s+(\d+)$""")

/**
 * Repairs legacy malformed `@every <seconds>` expressions (without unit suffix) written by
 * earlier builds into canonical `@every <N>d` expressions. Returns `null` if [expr] is not a
 * legacy unitless expression.
 */
fun repairLegacyMemoryCurationCronExpression(expr: String?): String? {
    val trimmed = expr?.trim() ?: return null
    val match = LEGACY_UNITLESS_EVERY_REGEX.matchEntire(trimmed) ?: return null
    val secs = match.groupValues[1].toLongOrNull() ?: return DEFAULT_MEMORY_CURATION_CRON
    val days = (secs / 86_400L).coerceIn(1L, 365L)
    return "@every ${days}d"
}

fun isSystemProtectedScheduledJob(jobId: String): Boolean =
    jobId == SYSTEM_MEMORY_CURATION_JOB_ID

data class CoreMemorySnapshot(
    val content: String = "",
    val estimatedTokens: Int = 0,
    val updatedAtMs: Long = 0L,
)

sealed interface CoreMemoryWriteResult {
    data class Written(val snapshot: CoreMemorySnapshot) : CoreMemoryWriteResult
    data class Rejected(
        val error: String,
        val detail: String,
        val estimatedTokens: Int,
        val maxTokens: Int,
    ) : CoreMemoryWriteResult
}

private val BPE_PRETOKEN_REGEX = Regex("""[A-Za-z]+|[0-9]+|\n|[^\sA-Za-z0-9]""")

private val COMMON_SINGLE_TOKEN_WORDS = setOf(
    "a", "an", "the", "and", "or", "but", "in", "on", "at", "to", "for", "of",
    "with", "by", "from", "as", "is", "are", "was", "were", "be", "been",
    "has", "have", "had", "do", "does", "did", "not", "no", "can", "will",
    "who", "that", "this", "uses", "use", "like", "likes", "work", "works",
    "runs", "run", "user", "more", "most", "very", "also", "into", "over", "only",
)

private fun hasAsciiVowel(word: String): Boolean =
    word.any { ch ->
        when (ch.lowercaseChar()) {
            'a', 'e', 'i', 'o', 'u', 'y' -> true
            else -> false
        }
    }

/**
 * Conservative BPE-upper-bound token estimator for Core Profile Memory.
 *
 * Designed so real English + technical/proper-noun/punctuation text (`cl100k_base` / `o200k_base`)
 * is never underestimated:
 * - Short common English function words (<=5 chars in [COMMON_SINGLE_TOKEN_WORDS]) = 1 token.
 * - Technical/capitalized/vowelless/short non-common words (e.g. `Neovim`, `tmux`, `Zsh`, `YAML`)
 *   = `ceil(len / 2.0)`.
 * - Ordinary lowercase English words (>=5 chars) = `ceil(len / 3.0)`.
 * - Digit runs = `ceil(len / 2.0)`; each ASCII punctuation/symbol = 1 token; newline = 1 token;
 *   each non-ASCII char = 2 tokens; overall floored by `ceil(chars / 2.4)`.
 */
fun estimateCoreMemoryTokens(text: String): Int {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return 0
    var upperBound = 0
    for (match in BPE_PRETOKEN_REGEX.findAll(trimmed)) {
        val tok = match.value
        val first = tok[0]
        upperBound += when {
            tok == "\n" -> 1
            first in 'A'..'Z' || first in 'a'..'z' -> {
                val lower = tok.lowercase()
                when {
                    tok.length <= 5 && lower in COMMON_SINGLE_TOKEN_WORDS -> 1
                    tok.any { it in 'A'..'Z' } || tok.length <= 4 || !hasAsciiVowel(tok) ->
                        ((tok.length + 1) / 2).coerceAtLeast(1)
                    else -> ((tok.length + 2) / 3).coerceAtLeast(1)
                }
            }
            first in '0'..'9' -> ((tok.length + 1) / 2).coerceAtLeast(1)
            first.code < 128 -> 1 // ASCII punctuation / symbol
            else -> 2 * tok.length // Multi-byte UTF-8 non-ASCII upper bound
        }
    }
    val charFloor = ceil(trimmed.length / 2.4).toInt()
    return maxOf(upperBound, charFloor, 1)
}

/**
 * Checks whether [text] is predominantly English by requiring ASCII Latin letters (`A-Z`/`a-z`)
 * to account for at least 85% of all Unicode letter characters (rejecting Cyrillic/Russian,
 * Arabic, Greek, CJK, etc., while allowing occasional proper nouns).
 */
internal fun isPredominantlyEnglish(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    var asciiEnglishLetters = 0
    var totalLetters = 0
    for (ch in trimmed) {
        if (Character.isLetter(ch)) {
            totalLetters++
            if (ch in 'A'..'Z' || ch in 'a'..'z') {
                asciiEnglishLetters++
            }
        }
    }
    if (totalLetters == 0) return true
    return (asciiEnglishLetters.toDouble() / totalLetters.toDouble()) >= 0.85
}

/**
 * Pure validator for Core Profile Memory writes. Enforces:
 * 1. Strict hard token cap ([maxTokens], default 2000). Oversized writes are refused.
 * 2. Concise English prose requirement.
 */
fun validateCoreMemoryCandidate(
    rawContent: String,
    maxTokens: Int = CORE_MEMORY_MAX_TOKENS,
): CoreMemoryWriteResult {
    val normalized = rawContent.trim()
    val tokens = estimateCoreMemoryTokens(normalized)
    if (tokens > maxTokens) {
        return CoreMemoryWriteResult.Rejected(
            error = "token_limit_exceeded",
            detail = "Refused to write core memory: estimated $tokens tokens exceeds hard limit of $maxTokens tokens. Compress and retry.",
            estimatedTokens = tokens,
            maxTokens = maxTokens,
        )
    }
    if (normalized.isNotEmpty() && !isPredominantlyEnglish(normalized)) {
        return CoreMemoryWriteResult.Rejected(
            error = "non_english_content",
            detail = "Refused to write core memory: content must be concise English.",
            estimatedTokens = tokens,
            maxTokens = maxTokens,
        )
    }
    return CoreMemoryWriteResult.Written(
        CoreMemorySnapshot(
            content = normalized,
            estimatedTokens = tokens,
            updatedAtMs = System.currentTimeMillis(),
        )
    )
}

/**
 * Persistent store for the single fixed-size English Core Profile Memory.
 * Active sessions are strictly read-only; ONLY the periodic Memory Curation session writes here.
 */
class CoreMemoryStore(private val context: Context) {
    private val store = context.coreMemoryDataStore
    private val versionCounter = AtomicLong(0L)

    private val keyContent = stringPreferencesKey("core_memory_content")
    private val keyUpdatedAtMs = longPreferencesKey("core_memory_updated_at_ms")
    private val keyEstimatedTokens = intPreferencesKey("core_memory_estimated_tokens")

    fun currentVersion(): Long = versionCounter.get()

    val flow: Flow<CoreMemorySnapshot> = store.data.map { prefs ->
        val text = prefs[keyContent].orEmpty()
        CoreMemorySnapshot(
            content = text,
            estimatedTokens = prefs[keyEstimatedTokens] ?: estimateCoreMemoryTokens(text),
            updatedAtMs = prefs[keyUpdatedAtMs] ?: 0L,
        )
    }

    suspend fun snapshot(): CoreMemorySnapshot = flow.first()

    suspend fun writeValidated(
        content: String,
        maxTokens: Int = CORE_MEMORY_MAX_TOKENS,
    ): CoreMemoryWriteResult {
        val validation = validateCoreMemoryCandidate(content, maxTokens)
        if (validation !is CoreMemoryWriteResult.Written) {
            return validation
        }
        val snap = validation.snapshot
        store.edit { prefs ->
            prefs[keyContent] = snap.content
            prefs[keyEstimatedTokens] = snap.estimatedTokens
            prefs[keyUpdatedAtMs] = snap.updatedAtMs
        }
        versionCounter.incrementAndGet()
        return validation
    }
}

enum class CoreMemoryWriteAttemptStatus {
    NONE,
    WRITTEN,
    REJECTED,
}

data class MemoryCurationSessionStats(
    val readMemoriesSucceeded: Boolean = false,
    val readConversationsSucceeded: Boolean = false,
    val readConversationsError: String? = null,
    val coreMemoryWritten: Boolean = false,
    val coreMemoryWriteRejected: Boolean = false,
    val lastWriteOutcome: CoreMemoryWriteAttemptStatus = CoreMemoryWriteAttemptStatus.NONE,
    val lastWriteRejectReason: String? = null,
    val ragOperations: Int = 0,
    /** True once the recent-task digest (kept apart from core memory) was replaced successfully. */
    val taskDigestWritten: Boolean = false,
) {
    val anyReadSucceeded: Boolean
        get() = readMemoriesSucceeded || readConversationsSucceeded
}

/**
 * Classifies the final outcome of a Memory Curation run strictly from recorded tool execution
 * facts so failed exclusion checks, unrecovered rejected writes (including a rejected final write
 * after an earlier write), partial reads, or missing read calls are accurately distinguished.
 */
internal fun evaluateMemoryCurationOutcome(
    stats: MemoryCurationSessionStats?,
    llmSucceeded: Boolean,
    reportedFailed: Boolean,
    fallbackError: String?,
): Pair<Boolean, String> {
    if (stats == null) {
        return false to "记忆整理会话状态缺失，未确认执行结果"
    }
    if (!stats.readConversationsError.isNullOrBlank()) {
        return false to "记忆整理读取会话失败：${stats.readConversationsError}"
    }
    if (stats.lastWriteOutcome == CoreMemoryWriteAttemptStatus.REJECTED ||
        (stats.coreMemoryWriteRejected && !stats.coreMemoryWritten)
    ) {
        val detail = stats.lastWriteRejectReason?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        return if (stats.coreMemoryWritten) {
            false to "主记忆虽已保存较早版本，但最后一次修订被拒绝且未恢复$detail"
        } else {
            false to "主记忆写入被拒绝且未重试成功$detail"
        }
    }
    if (!stats.anyReadSucceeded) {
        return false to "记忆整理会话未成功调用专用读取工具，未执行检查或更新"
    }
    if (reportedFailed || !llmSucceeded) {
        return false to (fallbackError ?: "记忆整理执行失败")
    }
    val prefix = when {
        stats.coreMemoryWritten || stats.ragOperations > 0 || stats.taskDigestWritten -> "[已更新记忆]"
        stats.readMemoriesSucceeded && stats.readConversationsSucceeded -> "[已完成检查，无需更新]"
        else -> "[仅完成部分检查（未同时读取记忆与近期会话）]"
    }
    return true to prefix
}

/**
 * Tracks active Memory Curation cron conversations so [me.rerere.rikkahub.service.ChatService]
 * equips them exclusively with the curation system prompt and redacted inspection + write tools,
 * and [me.rerere.rikkahub.service.CronJobWorker] can verify actual tool execution.
 */
object MemoryCurationSessionRegistry {
    private val activeSessions = ConcurrentHashMap.newKeySet<Uuid>()
    private val sessionStats = ConcurrentHashMap<Uuid, MemoryCurationSessionStats>()

    fun register(conversationId: Uuid) {
        activeSessions.add(conversationId)
        sessionStats[conversationId] = MemoryCurationSessionStats()
    }

    fun unregister(conversationId: Uuid) {
        activeSessions.remove(conversationId)
        // Prevent stats leaks on cancellation/exception paths that never call consumeStats.
        sessionStats.remove(conversationId)
    }

    fun isCurationSession(conversationId: Uuid): Boolean =
        conversationId in activeSessions

    fun recordReadMemoriesSucceeded(conversationId: Uuid?) {
        val id = conversationId ?: return
        sessionStats.compute(id) { _, cur ->
            (cur ?: MemoryCurationSessionStats()).copy(readMemoriesSucceeded = true)
        }
    }

    fun recordReadConversationsSucceeded(conversationId: Uuid?) {
        val id = conversationId ?: return
        sessionStats.compute(id) { _, cur ->
            (cur ?: MemoryCurationSessionStats()).copy(
                readConversationsSucceeded = true,
                readConversationsError = null,
            )
        }
    }

    fun recordReadConversationsError(conversationId: Uuid?, reason: String) {
        val id = conversationId ?: return
        sessionStats.compute(id) { _, cur ->
            (cur ?: MemoryCurationSessionStats()).copy(readConversationsError = reason)
        }
    }

    fun recordCoreMemoryWritten(conversationId: Uuid?) {
        val id = conversationId ?: return
        sessionStats.compute(id) { _, cur ->
            (cur ?: MemoryCurationSessionStats()).copy(
                coreMemoryWritten = true,
                coreMemoryWriteRejected = false,
                lastWriteOutcome = CoreMemoryWriteAttemptStatus.WRITTEN,
                lastWriteRejectReason = null,
            )
        }
    }

    fun recordCoreMemoryWriteRejected(conversationId: Uuid?, reason: String) {
        val id = conversationId ?: return
        sessionStats.compute(id) { _, cur ->
            (cur ?: MemoryCurationSessionStats()).copy(
                coreMemoryWriteRejected = true,
                lastWriteOutcome = CoreMemoryWriteAttemptStatus.REJECTED,
                lastWriteRejectReason = reason,
            )
        }
    }

    fun recordRagOperations(conversationId: Uuid?, count: Int) {
        val id = conversationId ?: return
        if (count <= 0) return
        sessionStats.compute(id) { _, cur ->
            val base = cur ?: MemoryCurationSessionStats()
            base.copy(ragOperations = base.ragOperations + count)
        }
    }

    fun recordTaskDigestWritten(conversationId: Uuid?) {
        val id = conversationId ?: return
        sessionStats.compute(id) { _, cur ->
            (cur ?: MemoryCurationSessionStats()).copy(taskDigestWritten = true)
        }
    }

    fun consumeStats(conversationId: Uuid): MemoryCurationSessionStats =
        sessionStats.remove(conversationId) ?: MemoryCurationSessionStats()
}

/**
 * Redacts credentials, tokens, private keys, and sensitive personal identifiers before
 * exposing conversation transcripts to the periodic Memory Curation session.
 */
object ConversationRedactor {
    private val PEM_PRIVATE_KEY_REGEX = Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
    )
    private val AUTH_HEADER_REGEX = Regex(
        """(?i)(authorization\s*[:=]\s*(?:bearer|basic|token)\s+)[^\s"',;]+""",
    )
    private val BEARER_REGEX = Regex(
        """(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{12,}""",
    )
    private val KNOWN_TOKEN_REGEX = Regex(
        """\b(?:sk-[A-Za-z0-9_-]{16,}|sk-proj-[A-Za-z0-9_-]{16,}|sk-ant-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AIza[0-9A-Za-z_-]{30,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9-]{10,}|\d{8,10}:[A-Za-z0-9_-]{30,})\b""",
    )
    private val COOKIE_HEADER_REGEX = Regex(
        """(?im)^(\s*(?:set-)?cookie\s*[:=]\s*)(.+)$""",
    )
    private val INLINE_COOKIE_REGEX = Regex(
        """(?i)(\b(?:set-)?cookie\s*[:=]\s*)([^\r\n]+)""",
    )
    private val QUOTED_SENSITIVE_KV_REGEX = Regex(
        """(?i)(["']?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|bot[_-]?token|session[_-]?token|csrf[_-]?token|token|secret[_-]?key|client[_-]?secret|webhook[_-]?secret|secret|password|passwd|pwd|private[_-]?key|x-api-key)["']?\s*[:=]\s*)(?:"([^"\r\n]+)"|'([^'\r\n]+)')""",
    )
    private val SENSITIVE_KV_REGEX = Regex(
        """(?i)(["']?(?:api[_-]?key|apikey|access[_-]?token|refresh[_-]?token|auth[_-]?token|bot[_-]?token|session[_-]?token|csrf[_-]?token|token|secret[_-]?key|client[_-]?secret|webhook[_-]?secret|secret|password|passwd|pwd|private[_-]?key|x-api-key)["']?\s*[:=]\s*)([^"'\s,;}{\r\n]{4,})""",
    )
    private val URL_USERINFO_REGEX = Regex(
        """(https?://)([^:@/\s]+):([^@/\s]+)@""",
    )
    private val CN_ID_CARD_REGEX = Regex(
        """(?<!\d)[1-9]\d{5}(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])\d{3}[\dXx](?!\d)""",
    )
    private val CN_PHONE_REGEX = Regex(
        """(?<!\d)(?:\+?86[- ]?)?1[3-9]\d{9}(?!\d)""",
    )
    private val BANK_CARD_REGEX = Regex(
        """(?<!\d)(?:\d[ -]?){16,19}(?!\d)""",
    )

    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        var out = raw
        out = PEM_PRIVATE_KEY_REGEX.replace(out, "[REDACTED_PRIVATE_KEY]")
        out = URL_USERINFO_REGEX.replace(out, "$1[REDACTED]:[REDACTED]@")
        out = AUTH_HEADER_REGEX.replace(out, "$1[REDACTED]")
        out = COOKIE_HEADER_REGEX.replace(out, "$1[REDACTED]")
        out = INLINE_COOKIE_REGEX.replace(out, "$1[REDACTED]")
        out = BEARER_REGEX.replace(out, "Bearer [REDACTED]")
        out = KNOWN_TOKEN_REGEX.replace(out, "[REDACTED_TOKEN]")
        out = QUOTED_SENSITIVE_KV_REGEX.replace(out) { m ->
            val quote = if (m.groupValues[2].isNotEmpty()) "\"" else "'"
            "${m.groupValues[1]}$quote[REDACTED]$quote"
        }
        out = SENSITIVE_KV_REGEX.replace(out) { m ->
            "${m.groupValues[1]}[REDACTED]"
        }
        out = CN_ID_CARD_REGEX.replace(out, "[REDACTED_ID]")
        out = CN_PHONE_REGEX.replace(out, "[REDACTED_PHONE]")
        out = BANK_CARD_REGEX.replace(out) { m ->
            val digits = m.value.count { it.isDigit() }
            if (digits in 16..19) "[REDACTED_CARD]" else m.value
        }
        return out
    }
}

object MemoryCurationPrompts {
    const val DEFAULT_JOB_NAME = "定期记忆整理"

    val DEFAULT_JOB_PROMPT: String = """
        Review recent redacted conversations, recent tasks, and all existing memories (Core Profile Memory, recent-task digest, and RAG memories).
        Update the English Core Profile Memory so it accurately, concisely reflects the human user's identity, life, environment, preferences, habits, recurring usage scenarios, and current focus — strictly under $CORE_MEMORY_MAX_TOKENS tokens.
        Refresh the recent-task digest in the user's language with 1-2 lines per task (date, goal, outcome, key artifacts, open follow-ups, task_id); merge trivial or repeated tasks and drop entries outside the window. Keep task details out of the core profile.
        Also clean up any noisy, duplicate, or task-specific entries in the RAG memory library.
    """.trimIndent()

    val SYSTEM_PROMPT: String = """
        You are the Periodic Memory Curator maintaining the user's long-term memory system.

        - **Core Profile Memory (`memory_curation_write_core_memory`)**: concise, telegraphic **English**, strictly under $CORE_MEMORY_MAX_TOKENS tokens (hard limit enforced; oversized writes are refused; never pad). Capture ONLY durable facts about the human user: identity (occupation, focus, age if stated), life & interaction (communication style, tech vs. daily focus, interests, recurring AI uses), environment (devices, usage habits), preferences/habits, and current ongoing focus (prune finished items). Also capture recurring usage scenarios — when and for what the user usually calls the bot — as habits. Exclude workspace tools/projects, per-task details/decisions, timestamps, meta commentary, and secrets/PII.
        - **Recent Task Digest (`memory_curation_write_task_digest`)**: a short digest of recent tasks, stored separately from core memory because tasks expire while habits do not. Read tasks with `memory_curation_read_tasks` first. Write in the user's language, 1-2 lines per task: date, goal, outcome, key artifacts, open follow-ups, and `task_id`. Merge trivial or repeated tasks, drop entries outside the window, and stay under $RECENT_TASK_DIGEST_MAX_TOKENS tokens (hard limit enforced; blank content clears it). Never put task details into core memory.
        - **RAG Memory Library (`memory_curation_manage_rag`)**: keep only ultra-brief, durable facts that do not belong in the core profile; prune task logs, obsolete entries, and duplicates.
        - Inspect existing memories (`memory_curation_read_all_memories`) and redacted recent conversations (`memory_curation_read_conversations`), update only what genuinely changed, and conclude with a brief summary.
    """.trimIndent()

    fun buildDefaultScheduledJob(
        assistantId: String = DEFAULT_ASSISTANT_ID.toString(),
        nowMs: Long = System.currentTimeMillis(),
    ): ScheduledJobEntity = ScheduledJobEntity(
        id = SYSTEM_MEMORY_CURATION_JOB_ID,
        name = DEFAULT_JOB_NAME,
        prompt = DEFAULT_JOB_PROMPT,
        assistantId = assistantId,
        scheduleType = "cron",
        cronExpression = DEFAULT_MEMORY_CURATION_CRON,
        enabled = true,
        createdAtMs = nowMs,
        nextRunAtMs = nowMs + DEFAULT_MEMORY_CURATION_INTERVAL_SECONDS * 1_000L,
        mode = "llm",
        catchup = "fire_once",
        description = "定期审阅去敏会话与全部记忆，修订英文固定主记忆（≤2000 tokens）并清理 RAG 记忆库。可调整间隔、提示词或禁用，不可删除。",
        tags = "system,memory",
        schedulePrecision = "flexible",
    )
}

/** Local calendar date (`yyyy-MM-dd`) used for task dates in the recent-task digest. */
internal fun recentTaskLocalDate(epochMs: Long): String =
    java.time.Instant.ofEpochMilli(epochMs)
        .atZone(java.time.ZoneId.systemDefault())
        .toLocalDate()
        .toString()

/**
 * Validated candidate for a recent-task digest write. The digest is stored apart from core memory
 * and may be written in any language, but obeys the same hard token cap and redaction rules.
 */
internal data class RecentTaskDigestCandidate(
    val content: String,
    val estimatedTokens: Int,
    val error: String? = null,
) {
    val accepted: Boolean get() = error == null
}

internal fun validateRecentTaskDigestCandidate(rawContent: String): RecentTaskDigestCandidate {
    val redacted = ConversationRedactor.redact(rawContent).trim()
    val tokens = estimateCoreMemoryTokens(redacted)
    return RecentTaskDigestCandidate(
        content = redacted,
        estimatedTokens = tokens,
        error = if (tokens > RECENT_TASK_DIGEST_MAX_TOKENS) "token_limit_exceeded" else null,
    )
}

/**
 * Renders the recent-task digest read payload: the current digest (when readable) plus the redacted
 * task rows inside the window, newest first, capped at [RECENT_TASK_DIGEST_MAX_TASKS].
 */
internal fun buildRecentTaskDigestPayload(
    digest: RecentTaskDigest?,
    tasks: List<TaskSession>,
    windowDays: Int,
    nowMs: Long = System.currentTimeMillis(),
): JsonObject {
    val sinceMs = nowMs - windowDays * 24L * 3600L * 1_000L
    val rows = tasks.asSequence()
        .filter { it.sessionKind == SessionKind.TASK }
        .map { it to (it.finishedAtMs ?: it.updatedAtMs) }
        .filter { (_, timestampMs) -> timestampMs >= sinceMs }
        .sortedByDescending { (_, timestampMs) -> timestampMs }
        .toList()
    val page = rows.take(RECENT_TASK_DIGEST_MAX_TASKS)
    return buildJsonObject {
        put("ok", true)
        put("window_days", windowDays)
        put("max_tokens", RECENT_TASK_DIGEST_MAX_TOKENS)
        if (digest != null) {
            put("digest", buildJsonObject {
                put("content", ConversationRedactor.redact(digest.content))
                put("estimated_tokens", estimateCoreMemoryTokens(digest.content))
                put("updated_at_ms", digest.updatedAtMs)
            })
        }
        put("total_tasks", rows.size)
        put("returned", page.size)
        put("truncated", rows.size > page.size)
        put("dropped_count", rows.size - page.size)
        put("tasks", buildJsonArray {
            page.forEach { (task, timestampMs) ->
                addJsonObject {
                    put("task_id", task.conversationId.toString())
                    put("title", ConversationRedactor.redact(task.title))
                    put("status", task.status.wire)
                    put("trigger_source", task.triggerSource.wire)
                    put("date", recentTaskLocalDate(timestampMs))
                    put(
                        "summary",
                        ConversationRedactor.redact(task.summary.orEmpty())
                            .take(RECENT_TASK_DIGEST_SUMMARY_MAX_CHARS),
                    )
                }
            }
        })
    }
}

/**
 * Task-side curation tools. Each is registered only when its data source is wired, so call sites
 * that pass no task lambdas keep exactly the previous toolset.
 */
internal fun buildMemoryCurationTaskTools(
    loadRecentTasks: (suspend (sinceMs: Long) -> List<TaskSession>)?,
    readTaskDigest: (suspend () -> RecentTaskDigest)?,
    writeTaskDigest: (suspend (String) -> Unit)?,
    taskSummaryDays: Int,
    sessionId: Uuid?,
): List<Tool> = buildList {
    val windowDays = taskSummaryDays.coerceIn(1, 90)
    val loadTasks = loadRecentTasks
    if (loadTasks != null) {
        add(
            Tool(
                name = "memory_curation_read_tasks",
                description = "Read the current recent-task digest (kept apart from core memory because tasks expire) and the redacted Task Sessions from the last $windowDays days, newest first.",
                parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
                execute = {
                    val sinceMs = System.currentTimeMillis() - windowDays * 24L * 3600L * 1_000L
                    val tasks = loadTasks(sinceMs)
                    val digest = readTaskDigest?.invoke()
                    listOf(
                        UIMessagePart.Text(
                            buildRecentTaskDigestPayload(
                                digest = digest,
                                tasks = tasks,
                                windowDays = windowDays,
                            ).toString()
                        )
                    )
                },
            )
        )
    }
    val writeDigest = writeTaskDigest
    if (writeDigest != null) {
        add(
            Tool(
                name = "memory_curation_write_task_digest",
                description = "Replace the recent-task digest written in the user's language. Strictly enforces a hard cap of $RECENT_TASK_DIGEST_MAX_TOKENS tokens; blank content clears the digest. Core memory is never touched.",
                parameters = {
                    InputSchema.Obj(
                        properties = buildJsonObject {
                            put("content", buildJsonObject {
                                put("type", "string")
                                put("description", "Full revised recent-task digest (strictly <= $RECENT_TASK_DIGEST_MAX_TOKENS tokens); empty clears it.")
                            })
                        },
                        required = listOf("content"),
                    )
                },
                execute = { input ->
                    val content = input.jsonObject["content"]?.jsonPrimitive?.contentOrNull
                        ?: error("content is required")
                    val candidate = validateRecentTaskDigestCandidate(content)
                    val payload = if (candidate.accepted) {
                        writeDigest(candidate.content)
                        MemoryCurationSessionRegistry.recordTaskDigestWritten(sessionId)
                        buildJsonObject {
                            put("ok", true)
                            put("estimated_tokens", candidate.estimatedTokens)
                            put("max_tokens", RECENT_TASK_DIGEST_MAX_TOKENS)
                        }
                    } else {
                        buildJsonObject {
                            put("ok", false)
                            put("error", candidate.error ?: "token_limit_exceeded")
                            put(
                                "detail",
                                "Refused to write recent-task digest: estimated ${candidate.estimatedTokens} tokens exceeds hard limit of $RECENT_TASK_DIGEST_MAX_TOKENS tokens. Compress and retry.",
                            )
                            put("estimated_tokens", candidate.estimatedTokens)
                            put("max_tokens", RECENT_TASK_DIGEST_MAX_TOKENS)
                        }
                    }
                    listOf(UIMessagePart.Text(payload.toString()))
                },
            )
        )
    }
}

/**
 * Specialized toolset exposed EXCLUSIVELY to the periodic Memory Curation session.
 */
fun buildMemoryCurationTools(
    coreMemoryStore: CoreMemoryStore,
    memoryRepository: MemoryRepository,
    conversationRepository: ConversationRepository,
    memoryOwnerId: String,
    isConversationExcluded: suspend (Uuid) -> Boolean = { false },
    sessionId: Uuid? = null,
    loadRecentTasks: (suspend (sinceMs: Long) -> List<TaskSession>)? = null,
    readTaskDigest: (suspend () -> RecentTaskDigest)? = null,
    writeTaskDigest: (suspend (String) -> Unit)? = null,
    taskSummaryDays: Int = 14,
): List<Tool> = listOf(
    Tool(
        name = "memory_curation_read_all_memories",
        description = "Read the current English Core Profile Memory (with token usage vs hard cap) and all RAG memory library entries.",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}, required = emptyList()) },
        execute = {
            val core = coreMemoryStore.snapshot()
            val ragMemories = memoryRepository.getMemoriesOfAssistant(memoryOwnerId)
            MemoryCurationSessionRegistry.recordReadMemoriesSucceeded(sessionId)
            val payload = buildJsonObject {
                put("core_memory", buildJsonObject {
                    put("content", core.content)
                    put("estimated_tokens", core.estimatedTokens)
                    put("max_tokens", CORE_MEMORY_MAX_TOKENS)
                    put("updated_at_ms", core.updatedAtMs)
                })
                put("rag_memories_count", ragMemories.size)
                put("rag_memories", buildJsonArray {
                    ragMemories.forEach { m ->
                        addJsonObject {
                            put("id", m.id)
                            put("content", m.content)
                        }
                    }
                })
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    ),
    Tool(
        name = "memory_curation_read_conversations",
        description = "Read redacted recent conversation transcripts (sensitive credentials/PII stripped) for memory curation.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("since_days", buildJsonObject {
                        put("type", "integer")
                        put("description", "How many days back to inspect (default 7, range 1..30).")
                    })
                    put("limit_messages", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max messages to return per page (default 80, range 10..200).")
                    })
                    put("offset", buildJsonObject {
                        put("type", "integer")
                        put("description", "Pagination offset into chronological messages (default 0).")
                    })
                },
                required = emptyList(),
            )
        },
        execute = { input ->
            val obj = input.jsonObject
            val sinceDays = (obj["since_days"]?.jsonPrimitive?.intOrNull ?: 7).coerceIn(1, 30)
            val limit = (obj["limit_messages"]?.jsonPrimitive?.intOrNull ?: 80).coerceIn(10, 200)
            val offset = (obj["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
            val cutoffMs = System.currentTimeMillis() - sinceDays * 24L * 3600L * 1_000L

            // Fail closed: check every candidate conversation directly by SessionKind (independent
            // of any recent-task row limit). If the exclusion check fails, refuse to read transcripts.
            val candidates = mutableListOf<Conversation>()
            try {
                conversationRepository.getConversationById(MAIN_BOT_CONVERSATION_ID)
                    ?.takeIf { !isConversationExcluded(it.id) }
                    ?.let { candidates += it }
                val recent = conversationRepository.getConversationsUpdatedSince(cutoffMs, limit = 200)
                for (conv in recent) {
                    if (conv.id != MAIN_BOT_CONVERSATION_ID &&
                        !conv.title.startsWith("[Scheduled]") &&
                        conv.updateAt.toEpochMilli() >= cutoffMs &&
                        !isConversationExcluded(conv.id)
                    ) {
                        candidates += conv
                    }
                }
            } catch (e: Exception) {
                val reason = "exclusion_filter_unavailable: ${e.message ?: e::class.simpleName}"
                MemoryCurationSessionRegistry.recordReadConversationsError(sessionId, reason)
                val errPayload = buildJsonObject {
                    put("ok", false)
                    put("error", "exclusion_filter_unavailable")
                    put("detail", reason)
                }
                return@Tool listOf(UIMessagePart.Text(errPayload.toString()))
            }

            data class RedactedTurn(
                val timestampMs: Long,
                val orderIndex: Int,
                val conversationTitle: String,
                val role: String,
                val text: String,
            )

            val tz = TimeZone.currentSystemDefault()
            val allTurns = mutableListOf<RedactedTurn>()
            var seq = 0
            for (conv in candidates.distinctBy { it.id }) {
                val rawTitle = conv.title.ifBlank { conv.id.toString().take(8) }
                val redactedTitle = ConversationRedactor.redact(rawTitle).take(120)
                for (node in conv.messageNodes) {
                    val msg = node.messages.getOrNull(node.selectIndex) ?: continue
                    val msgTsMs = runCatching { msg.createdAt.toInstant(tz).toEpochMilliseconds() }
                        .getOrDefault(conv.updateAt.toEpochMilli())
                    if (msgTsMs < cutoffMs) continue
                    val rawText = msg.parts
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n") { it.text }
                        .trim()
                    if (rawText.isEmpty()) continue
                    // Skip synthetic internal task completion/event dumps so curation focuses on human dialogue.
                    if (rawText.startsWith("[Task Completed]") || rawText.startsWith("[系统事件")) continue
                    val redacted = ConversationRedactor.redact(rawText).take(1_500)
                    allTurns += RedactedTurn(
                        timestampMs = msgTsMs,
                        orderIndex = seq++,
                        conversationTitle = redactedTitle,
                        role = msg.role.name.lowercase(),
                        text = redacted,
                    )
                }
            }

            // Sort globally by message timestamp so offset=0 always yields the newest messages
            // across all included conversations regardless of candidate iteration order.
            allTurns.sortWith(compareBy<RedactedTurn> { it.timestampMs }.thenBy { it.orderIndex })

            val total = allTurns.size
            val endExclusive = (total - offset).coerceIn(0, total)
            val startInclusive = (endExclusive - limit).coerceIn(0, endExclusive)
            val page = allTurns.subList(startInclusive, endExclusive)

            MemoryCurationSessionRegistry.recordReadConversationsSucceeded(sessionId)
            val payload = buildJsonObject {
                put("ok", true)
                put("total_messages", total)
                put("returned", page.size)
                put("offset", offset)
                put("has_more", startInclusive > 0)
                put("next_offset", if (startInclusive > 0) offset + page.size else -1)
                put("messages", buildJsonArray {
                    page.forEach { t ->
                        addJsonObject {
                            put("conversation", t.conversationTitle)
                            put("role", t.role)
                            put("text", t.text)
                        }
                    }
                })
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    ),
    Tool(
        name = "memory_curation_write_core_memory",
        description = "Replace the fixed English Core Profile Memory. Strictly enforces a hard cap of $CORE_MEMORY_MAX_TOKENS tokens and concise English; refuses to write if exceeded.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("content", buildJsonObject {
                        put("type", "string")
                        put("description", "Full revised English Core Profile Memory (strictly <= $CORE_MEMORY_MAX_TOKENS tokens).")
                    })
                },
                required = listOf("content"),
            )
        },
        execute = { input ->
            val content = input.jsonObject["content"]?.jsonPrimitive?.contentOrNull
                ?: error("content is required")
            val result = coreMemoryStore.writeValidated(content, CORE_MEMORY_MAX_TOKENS)
            val payload = when (result) {
                is CoreMemoryWriteResult.Written -> {
                    MemoryCurationSessionRegistry.recordCoreMemoryWritten(sessionId)
                    buildJsonObject {
                        put("ok", true)
                        put("estimated_tokens", result.snapshot.estimatedTokens)
                        put("max_tokens", CORE_MEMORY_MAX_TOKENS)
                    }
                }
                is CoreMemoryWriteResult.Rejected -> {
                    MemoryCurationSessionRegistry.recordCoreMemoryWriteRejected(sessionId, result.error)
                    buildJsonObject {
                        put("ok", false)
                        put("error", result.error)
                        put("detail", result.detail)
                        put("estimated_tokens", result.estimatedTokens)
                        put("max_tokens", result.maxTokens)
                    }
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        },
    ),
    Tool(
        name = "memory_curation_manage_rag",
        description = "Clean, merge, edit, or delete entries in the on-demand RAG memory library.",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("operations", buildJsonObject {
                        put("type", "array")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("action", buildJsonObject {
                                    put("type", "string")
                                    put("enum", buildJsonArray { add("create"); add("edit"); add("delete") })
                                })
                                put("id", buildJsonObject { put("type", "integer") })
                                put("content", buildJsonObject { put("type", "string") })
                            })
                            put("required", buildJsonArray { add("action") })
                        })
                    })
                },
                required = listOf("operations"),
            )
        },
        execute = { input ->
            val ops = input.jsonObject["operations"] as? JsonArray
                ?: error("operations array is required")
            val appliedResults = applyRagCurationOperations(
                memoryRepository = memoryRepository,
                memoryOwnerId = memoryOwnerId,
                ops = ops,
            )
            MemoryCurationSessionRegistry.recordRagOperations(sessionId, appliedResults.size)
            listOf(UIMessagePart.Text(buildJsonObject { put("results", appliedResults) }.toString()))
        },
    ),
) + buildMemoryCurationTaskTools(
    loadRecentTasks = loadRecentTasks,
    readTaskDigest = readTaskDigest,
    writeTaskDigest = writeTaskDigest,
    taskSummaryDays = taskSummaryDays,
    sessionId = sessionId,
)

/**
 * Validates and atomically applies a Memory Curation `manage_rag` batch. Validation simulates
 * the batch sequentially against a live copy of the owner's memories (so a later edit/delete of
 * an already-deleted id is rejected, and each op captures its immediate pre-state). Execution
 * runs in a Room transaction when available; otherwise a mid-batch failure compensates applied
 * operations in reverse order, restoring deleted rows with their ORIGINAL ids and content so
 * edit+delete combinations roll back without changing ids.
 */
internal suspend fun applyRagCurationOperations(
    memoryRepository: MemoryRepository,
    memoryOwnerId: String,
    ops: JsonArray,
): JsonArray {
    data class ValidatedRagOp(
        val action: String,
        val id: Int?,
        val content: String?,
        val previous: AssistantMemory? = null,
    )
    val ownedById = memoryRepository.getMemoriesOfAssistant(memoryOwnerId).associateBy { it.id }
    val simulated = ownedById.toMutableMap()

    val validated = ops.map { elem ->
        val op = elem.jsonObject
        val action = op["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
        when (action) {
            "create" -> {
                val content = op["content"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: error("content is required")
                ValidatedRagOp(action, null, content)
            }
            "edit" -> {
                val id = op["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                val content = op["content"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: error("content is required")
                val current = simulated[id] ?: error("Memory record #$id not found")
                simulated[id] = current.copy(content = content)
                ValidatedRagOp(action, id, content, previous = current)
            }
            "delete" -> {
                val id = op["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                val current = simulated.remove(id) ?: error("Memory record #$id not found")
                ValidatedRagOp(action, id, null, previous = current)
            }
            else -> error("Unknown action: $action")
        }
    }

    val undo = mutableListOf<suspend () -> Unit>()
    val affectedIds = mutableSetOf<Int>()
    val resultObjects = mutableListOf<JsonObject>()
    memoryRepository.runAtomicBatch(
        compensate = {
            for (rollback in undo.asReversed()) {
                runCatching { rollback() }
            }
        },
    ) {
        for (op in validated) {
            when (op.action) {
                "create" -> {
                    val saved = memoryRepository.addMemory(
                        assistantId = memoryOwnerId,
                        content = op.content!!,
                        indexSearch = false,
                    )
                    affectedIds += saved.id
                    undo += {
                        memoryRepository.deleteMemory(
                            id = saved.id,
                            expectedOwnerId = memoryOwnerId,
                            indexSearch = false,
                        )
                    }
                    resultObjects += buildJsonObject {
                        put("action", "create")
                        put("id", saved.id)
                        put("ok", true)
                    }
                }
                "edit" -> {
                    val id = op.id!!
                    val old = op.previous!!
                    memoryRepository.updateContent(
                        id = id,
                        content = op.content!!,
                        expectedOwnerId = memoryOwnerId,
                        indexSearch = false,
                    )
                    affectedIds += id
                    undo += {
                        memoryRepository.updateContent(
                            id = id,
                            content = old.content,
                            category = old.category,
                            pinned = old.pinned,
                            expectedOwnerId = memoryOwnerId,
                            indexSearch = false,
                        )
                    }
                    resultObjects += buildJsonObject {
                        put("action", "edit")
                        put("id", id)
                        put("ok", true)
                    }
                }
                "delete" -> {
                    val id = op.id!!
                    val old = op.previous!!
                    memoryRepository.deleteMemory(
                        id = id,
                        expectedOwnerId = memoryOwnerId,
                        indexSearch = false,
                    )
                    affectedIds += id
                    undo += {
                        memoryRepository.restoreMemory(
                            id = old.id,
                            assistantId = memoryOwnerId,
                            content = old.content,
                            category = old.category,
                            pinned = old.pinned,
                            sourceTaskId = old.sourceTaskId,
                            updatedAtMs = old.updatedAtMs,
                            indexSearch = false,
                        )
                    }
                    resultObjects += buildJsonObject {
                        put("action", "delete")
                        put("id", id)
                        put("ok", true)
                    }
                }
            }
        }
        resultObjects.toList()
    }
    memoryRepository.reindexMemories(affectedIds)
    return buildJsonArray { resultObjects.forEach { add(it) } }
}
