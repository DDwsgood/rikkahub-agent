package me.rerere.rikkahub.ui.pages.search

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.bot.MAIN_BOT_CONVERSATION_ID
import me.rerere.rikkahub.data.bot.SessionKind
import me.rerere.rikkahub.data.db.fts.MessageSearchResult
import me.rerere.rikkahub.data.db.fts.MessageSearchScope
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import kotlin.uuid.Uuid

private const val SORT_ORDER_PREF_KEY = "search_page_sort_order"
private const val RECENT_QUERIES_PREF_KEY = "search_page_recent_queries"
private const val MAX_RECENT_QUERIES = 8
internal const val GLOBAL_SEARCH_RESULT_LIMIT = 80
private const val TAG = "SearchVM"

private data class SearchRequest(
    val query: String,
    val sort: MessageSearchSort,
    val scope: MessageSearchScope,
    val debounce: Boolean,
)

class SearchVM(
    private val context: Application,
    private val conversationRepo: ConversationRepository,
) : ViewModel() {
    private val searchRequests = Channel<SearchRequest>(Channel.CONFLATED)

    /** Session kind per conversation, used to badge results and route task sessions correctly. */
    val sessionKindByConvId: StateFlow<Map<Uuid, SessionKind>> = conversationRepo.historyKinds()
        .map { it + (MAIN_BOT_CONVERSATION_ID to SessionKind.MAIN_BOT) }
        .catch { Log.e(TAG, "Error observing session kinds: ${it.message}") }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            mapOf(MAIN_BOT_CONVERSATION_ID to SessionKind.MAIN_BOT),
        )

    var searchQuery by mutableStateOf("")
        private set
    var sortOrder by mutableStateOf(
        runCatching {
            MessageSearchSort.valueOf(
                context.readStringPreference(SORT_ORDER_PREF_KEY, MessageSearchSort.RELEVANCE.name)!!
            )
        }.getOrDefault(MessageSearchSort.RELEVANCE)
    )
        private set
    var selectedScope by mutableStateOf(MessageSearchScope.ALL)
        private set
    var recentQueries by mutableStateOf(loadRecentQueries())
        private set
    var results by mutableStateOf<List<MessageSearchResult>>(emptyList())
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isRebuilding by mutableStateOf(false)
        private set
    var rebuildProgress by mutableStateOf(0 to 0)
        private set
    var rebuildError by mutableStateOf<String?>(null)
        private set

    val reachedLimit: Boolean
        get() = results.size >= GLOBAL_SEARCH_RESULT_LIMIT

    init {
        viewModelScope.launch {
            searchRequests.receiveAsFlow().collectLatest { request -> performSearch(request) }
        }
    }

    fun onQueryChange(query: String) {
        searchQuery = query
        requestSearch(debounce = true)
    }

    fun clearQuery() {
        searchQuery = ""
        results = emptyList()
        isLoading = false
        requestSearch(debounce = false)
    }

    fun onScopeChange(scope: MessageSearchScope) {
        if (selectedScope == scope) return
        selectedScope = scope
        if (searchQuery.isNotBlank()) {
            requestSearch(debounce = false)
        }
    }

    fun onSortChange(sort: MessageSearchSort) {
        if (sortOrder == sort) return
        sortOrder = sort
        context.writeStringPreference(SORT_ORDER_PREF_KEY, sort.name)
        search()
    }

    fun selectRecentQuery(query: String) {
        searchQuery = query
        recordRecentQuery(query)
        requestSearch(debounce = false)
    }

    fun clearRecentQueries() {
        recentQueries = emptyList()
        context.writeStringPreference(RECENT_QUERIES_PREF_KEY, "")
    }

    fun recordCurrentQuery() {
        recordRecentQuery(searchQuery)
    }

    fun search() {
        recordRecentQuery(searchQuery)
        requestSearch()
    }

    private fun recordRecentQuery(raw: String) {
        val cleaned = raw.trim().replace("\n", " ")
        if (cleaned.length < 2) return
        val updated = (listOf(cleaned) + recentQueries.filterNot { it.equals(cleaned, ignoreCase = true) })
            .take(MAX_RECENT_QUERIES)
        recentQueries = updated
        context.writeStringPreference(RECENT_QUERIES_PREF_KEY, updated.joinToString("\n"))
    }

    private fun loadRecentQueries(): List<String> =
        context.readStringPreference(RECENT_QUERIES_PREF_KEY, "")
            .orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_RECENT_QUERIES)
            .toList()

    private fun requestSearch(debounce: Boolean = false) {
        searchRequests.trySend(
            SearchRequest(
                query = searchQuery,
                sort = sortOrder,
                scope = selectedScope,
                debounce = debounce,
            )
        )
    }

    fun clearRebuildError() {
        rebuildError = null
    }

    fun rebuildIndex() {
        if (isRebuilding) return
        viewModelScope.launch {
            isRebuilding = true
            rebuildProgress = 0 to 0
            rebuildError = null
            try {
                conversationRepo.rebuildAllIndexes { current, total ->
                    rebuildProgress = current to total
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "Error rebuilding search index", t)
                rebuildError = context.getString(
                    R.string.search_page_rebuild_failed,
                    t.message?.takeIf { it.isNotBlank() } ?: (t::class.simpleName ?: "?"),
                )
            } finally {
                isRebuilding = false
                if (searchQuery.isNotBlank()) {
                    requestSearch(debounce = false)
                }
            }
        }
    }

    private suspend fun performSearch(request: SearchRequest) {
        if (request.query.isBlank()) {
            results = emptyList()
            isLoading = false
            return
        }
        isLoading = true
        try {
            if (request.debounce) delay(280L)
            // Global search covers Main Bot messages, task sessions/messages, artifacts, and memories.
            // Scratchpads remain private and excluded in MessageFtsManager.
            results = conversationRepo.searchMessagesScoped(
                keyword = request.query,
                sort = request.sort,
                scope = request.scope,
                limit = GLOBAL_SEARCH_RESULT_LIMIT,
            )
        } finally {
            isLoading = false
        }
    }
}
