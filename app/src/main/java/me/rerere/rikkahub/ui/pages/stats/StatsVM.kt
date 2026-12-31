package me.rerere.rikkahub.ui.pages.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.UsageBucket
import me.rerere.rikkahub.data.db.dao.UsageRecordDao
import me.rerere.rikkahub.data.db.dao.getMessageCountPerDay
import me.rerere.rikkahub.data.db.dao.getTokenStats
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

data class AppStats(
    val isLoading: Boolean = true,
    val totalConversations: Int = 0,
    val totalMessages: Int = 0,
    val totalPromptTokens: Long = 0L,
    val totalCompletionTokens: Long = 0L,
    val totalCachedTokens: Long = 0L,
    val conversationsPerDay: Map<LocalDate, Int> = emptyMap(),
    val launchCount: Int = 0,
)

class StatsVM(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val settingsStore: SettingsStore,
    private val usageDao: UsageRecordDao,
) : ViewModel() {

    private val _stats = MutableStateFlow(AppStats())
    val stats = _stats.asStateFlow()
    private val period = MutableStateFlow(30)
    val days = period.asStateFlow()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val usage = period.flatMapLatest { days ->
        val start = LocalDate.now().minusDays(days - 1L)
        usageDao.observeUsage(start.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
            .map { rows -> UsagePeriod(start, days, rows) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setDays(value: Int) { period.value = value }
    fun clearUsage() { viewModelScope.launch { usageDao.clear() } }

    init {
        viewModelScope.launch { loadStats() }
    }

    private suspend fun loadStats() {
        delay(50)

        val today = LocalDate.now()

        // 热力图起始日期（52 周前的周日），格式 "yyyy-MM-dd" 直接与 JSON 中的 LocalDateTime 前缀比较
        val startDate = today
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY))
            .minusWeeks(52)
            .toString()

        // 基于用户消息的 createdAt 统计每日活跃消息数，SQLite 侧 GROUP BY，返回 ≤371 行
        val conversationsPerDay = withContext(Dispatchers.IO) {
            messageNodeDAO
                .getMessageCountPerDay(startDate)
                .mapNotNull { entry ->
                    runCatching { LocalDate.parse(entry.day) to entry.count }.getOrNull()
                }
                .toMap()
        }

        val totalConversations = conversationDAO.countVisibleConversations()

        // json_each() + json_extract() 在 SQLite 侧聚合，不再加载完整 JSON 到 Kotlin
        val tokenStats = messageNodeDAO.getTokenStats()

        val launchCount = settingsStore.settingsFlow.value.launchCount

        _stats.value = AppStats(
            isLoading = false,
            totalConversations = totalConversations,
            totalMessages = tokenStats.totalMessages,
            totalPromptTokens = tokenStats.promptTokens,
            totalCompletionTokens = tokenStats.completionTokens,
            totalCachedTokens = tokenStats.cachedTokens,
            conversationsPerDay = conversationsPerDay,
            launchCount = launchCount,
        )
    }
}

data class UsagePeriod(val start: LocalDate, val days: Int, val rows: List<UsageBucket>) {
    val input = rows.sumOf { it.input }
    val output = rows.sumOf { it.output }
    val cached = rows.sumOf { it.cached }
    val total = input + output
    val requests = rows.sumOf { it.requests }
    val reported = rows.sumOf { it.reported }
    val unreportedDays = rows.groupBy { it.day }.filterValues { group -> group.none { it.reported > 0 } }.keys
    private fun List<UsageBucket>.tokens() = sumOf { it.input + it.output }
    private fun breakdown(key: (UsageBucket) -> String) =
        rows.filter { it.reported > 0 }.groupBy(key).mapValues { it.value.tokens() }
            .toList().sortedByDescending { it.second }
    val sources = breakdown { it.source }
    val channels = breakdown { it.channel }
    val models = breakdown { it.modelId }
    val worker = sources.firstOrNull { it.first == "WORKER" }?.second ?: 0
    val daily = rows.groupBy { it.day }.let { grouped ->
        List(days) { i -> grouped[start.plusDays(i.toLong()).toString()].orEmpty().tokens() }
    }
}
