package me.rerere.rikkihub.ui.pages.search

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.db.fts.IndexRebuildState
import me.rerere.rikkihub.data.db.fts.MessageSearchResult
import me.rerere.rikkihub.data.db.fts.MessageSearchSort
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.ui.hooks.readStringPreference
import me.rerere.rikkihub.ui.hooks.writeStringPreference
import kotlin.uuid.Uuid

private const val SORT_ORDER_PREF_KEY = "search_page_sort_order"
private const val SEARCH_PAGE_SIZE = 50

enum class MessageSearchScope {
    CURRENT_ASSISTANT,
    ALL_ASSISTANTS,
}

private fun MessageSearchResult.tripleKey(): String = "$conversationId:$nodeId:$messageId"

class SearchVM(
    private val context: Application,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
) : ViewModel() {
    private var currentAssistantId: Uuid? = null
    private var requestSerial = 0L
    private var nextOffset = 0
    private var activeJob: Job? = null

    val indexRebuild: StateFlow<IndexRebuildState> = conversationRepo.indexRebuild

    var searchQuery by mutableStateOf("")
        private set
    var searchScope by mutableStateOf(MessageSearchScope.CURRENT_ASSISTANT)
        private set
    var sortOrder by mutableStateOf(
        runCatching {
            MessageSearchSort.valueOf(
                context.readStringPreference(SORT_ORDER_PREF_KEY, MessageSearchSort.RELEVANCE.name)!!
            )
        }.getOrDefault(MessageSearchSort.RELEVANCE)
    )
        private set
    var results by mutableStateOf<List<MessageSearchResult>>(emptyList())
        private set
    var isLoading by mutableStateOf(false)
        private set
    var isLoadingMore by mutableStateOf(false)
        private set
    var hasMore by mutableStateOf(false)
        private set
    var hasSearched by mutableStateOf(false)
        private set
    var searchFailed by mutableStateOf(false)
        private set
    var loadMoreFailed by mutableStateOf(false)
        private set
    var rebuildFailed by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            try {
                conversationRepo.loadIndexRebuildState()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Keep search usable if reading persisted rebuild state fails.
            }
        }
        viewModelScope.launch {
            var wasRunning = conversationRepo.indexRebuild.value.running
            conversationRepo.indexRebuild.collect { state ->
                if (state.running) {
                    rebuildFailed = false
                } else if (wasRunning && searchQuery.isNotBlank()) {
                    search()
                }
                wasRunning = state.running
            }
        }
        viewModelScope.launch {
            settingsStore.settingsFlow
                .map { it.getCurrentAssistant().id }
                .distinctUntilChanged()
                .collect { assistantId ->
                    if (searchQuery.isNotEmpty() && currentAssistantId != null) return@collect
                    currentAssistantId = assistantId
                    if (searchScope == MessageSearchScope.CURRENT_ASSISTANT && searchQuery.isNotBlank()) {
                        search()
                    }
                }
        }
    }

    fun onQueryChange(query: String) {
        searchQuery = query
        startFirstPage(debounce = true)
    }

    fun onScopeChange(scope: MessageSearchScope) {
        if (searchScope == scope) return
        searchScope = scope
        startFirstPage(debounce = false)
    }

    fun onSortChange(sort: MessageSearchSort) {
        if (sortOrder == sort) return
        sortOrder = sort
        context.writeStringPreference(SORT_ORDER_PREF_KEY, sort.name)
        startFirstPage(debounce = false)
    }

    fun search() {
        startFirstPage(debounce = false)
    }

    fun loadMore() {
        if (isLoading || isLoadingMore || !hasMore) return
        val trimmed = searchQuery.trim()
        val scope = searchScope
        val sort = sortOrder
        val assistantId = when (scope) {
            MessageSearchScope.CURRENT_ASSISTANT -> currentAssistantId
            MessageSearchScope.ALL_ASSISTANTS -> null
        }
        if (trimmed.isEmpty() || (scope == MessageSearchScope.CURRENT_ASSISTANT && assistantId == null)) {
            return
        }
        val serial = requestSerial
        val offset = nextOffset
        isLoadingMore = true
        loadMoreFailed = false
        activeJob = viewModelScope.launch {
            try {
                val fetched = conversationRepo.searchMessages(
                    keyword = trimmed,
                    sort = sort,
                    assistantId = assistantId,
                    offset = offset,
                    limit = SEARCH_PAGE_SIZE + 1,
                )
                if (serial != requestSerial) return@launch
                val page = fetched.take(SEARCH_PAGE_SIZE)
                val seen = results.mapTo(HashSet(results.size + page.size)) { it.tripleKey() }
                val appended = page.filter { seen.add(it.tripleKey()) }
                results = results + appended
                nextOffset = offset + page.size
                hasMore = fetched.size > SEARCH_PAGE_SIZE
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (serial == requestSerial) {
                    loadMoreFailed = true
                }
            } finally {
                if (serial == requestSerial) {
                    isLoadingMore = false
                }
            }
        }
    }

    fun rebuildIndex() {
        if (conversationRepo.indexRebuild.value.running) return
        rebuildFailed = false
        appScope.launch {
            try {
                conversationRepo.rebuildAllIndexes()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                rebuildFailed = true
            }
        }
    }

    private fun startFirstPage(debounce: Boolean) {
        val serial = ++requestSerial
        activeJob?.cancel()
        activeJob = null
        results = emptyList()
        nextOffset = 0
        hasMore = false
        hasSearched = false
        searchFailed = false
        loadMoreFailed = false
        isLoadingMore = false

        val trimmed = searchQuery.trim()
        val scope = searchScope
        val sort = sortOrder
        val assistantId = when (scope) {
            MessageSearchScope.CURRENT_ASSISTANT -> currentAssistantId
            MessageSearchScope.ALL_ASSISTANTS -> null
        }
        if (trimmed.isEmpty() || (scope == MessageSearchScope.CURRENT_ASSISTANT && assistantId == null)) {
            isLoading = false
            return
        }
        isLoading = true
        activeJob = viewModelScope.launch {
            try {
                if (debounce) delay(300L)
                if (serial != requestSerial) return@launch
                val fetched = conversationRepo.searchMessages(
                    keyword = trimmed,
                    sort = sort,
                    assistantId = assistantId,
                    offset = 0,
                    limit = SEARCH_PAGE_SIZE + 1,
                )
                if (serial != requestSerial) return@launch
                val page = fetched.take(SEARCH_PAGE_SIZE)
                val seen = HashSet<String>(page.size)
                results = page.filter { seen.add(it.tripleKey()) }
                nextOffset = page.size
                hasMore = fetched.size > SEARCH_PAGE_SIZE
                hasSearched = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (serial == requestSerial) {
                    searchFailed = true
                    hasSearched = true
                }
            } finally {
                if (serial == requestSerial) {
                    isLoading = false
                }
            }
        }
    }
}
