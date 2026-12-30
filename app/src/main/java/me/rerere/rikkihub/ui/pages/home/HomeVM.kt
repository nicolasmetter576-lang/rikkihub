package me.rerere.rikkihub.ui.pages.home

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.character.CharacterListing
import me.rerere.rikkihub.data.character.observeListing
import me.rerere.rikkihub.data.character.setFavorite
import me.rerere.rikkihub.data.datastore.ConversationSortOrder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.CharacterSummary
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.mutation.ConversationDirtyException
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.data.sync.restoreGeneration
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.pages.chat.ConversationListItem
import me.rerere.rikkihub.ui.pages.chat.conversationListSeparator
import me.rerere.rikkihub.utils.toLocalString
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

private const val TAG = "HomeVM"
private const val PREVIEW_CACHE_MAX_SIZE = 512
private const val PREVIEW_DEBOUNCE_MS = 80L

internal enum class HomeDeleteFailureReason {
    BUSY_OR_CHANGED,
    FAILED,
}

internal data class HomeDeleteOutcome(
    val serial: Long,
    val conversation: Conversation,
    val succeeded: Boolean,
    val reason: HomeDeleteFailureReason?,
    val wasActiveDetail: Boolean,
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class HomeVM(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val characterRepo: CharacterRepository,
    private val chatService: ChatService,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    var selectedAssistantTagIds by mutableStateOf<Set<Uuid>>(emptySet())
        private set

    var conversationScrollIndex: Int = 0
    var conversationScrollOffset: Int = 0
    var assistantScrollIndex: Int = 0
    var assistantScrollOffset: Int = 0

    private val sortOrderFlow = settingsStore.settingsFlow
        .map { it.displaySetting.conversationSortOrder }
        .distinctUntilChanged()

    private val effectiveQueryFlow = _searchQuery
        .map { it.trim() }
        .debounce(150L)
        .distinctUntilChanged()

    val conversations: Flow<PagingData<ConversationListItem>> =
        combine(effectiveQueryFlow, sortOrderFlow, ::Pair)
            .flatMapLatest { (query, sortOrder) ->
                conversationRepo.getHomeConversationsPaging(query, sortOrder).map { pagingData ->
                    pagingData
                        .map { ConversationListItem.Item(it) }
                        .insertSeparators<ConversationListItem.Item, ConversationListItem> { before, after ->
                            conversationListSeparator(
                                before = before?.conversation,
                                after = after?.conversation,
                                sortOrder = sortOrder,
                                zone = ZoneId.systemDefault(),
                                label = ::dateLabel,
                            )
                        }
                }
            }
            .cachedIn(viewModelScope)

    // 一次订阅活动生成任务，按活动 Job 展示状态，不逐 token 重排列表
    val generatingIds: StateFlow<Set<Uuid>> = chatService.getConversationJobs()
        .map { jobs -> jobs.filterValues { it != null }.keys }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    // 有任意启用助手正在后台整理记忆时显示入口
    val memoryDreamingAssistantId: StateFlow<Uuid?> = settingsStore.settingsFlow
        .map { settings ->
            settings.assistants
                .filter { it.enabled && it.enableMemory }
                .map { it.id to it.memoryId }
        }
        .distinctUntilChanged()
        .flatMapLatest { entries ->
            if (entries.isEmpty()) {
                flowOf(null)
            } else {
                combine(entries.map { (assistantId, memId) ->
                    memoryConsolidationScheduler.statusOf(memId).map { status ->
                        if (status.running) assistantId else null
                    }
                }) { results ->
                    results.firstOrNull { it != null }
                }
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val favouriteCharacters: StateFlow<List<CharacterSummary>> = characterRepo.observeSummaries()
        .map { CharacterListing.favourites(it) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val hasAnyCharacters: StateFlow<Boolean> = characterRepo.observeSummaries()
        .map { it.isNotEmpty() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val characterQuery = MutableStateFlow("")
    val characters: StateFlow<List<CharacterSummary>?> = characterRepo.observeListing(characterQuery)
        .map<_, List<CharacterSummary>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, replayExpirationMillis = 0), null)

    private val _previews = MutableStateFlow<Map<Uuid, String>>(emptyMap())
    val previews: StateFlow<Map<Uuid, String>> = _previews.asStateFlow()

    private val previewCache = object : LinkedHashMap<PreviewVersion, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PreviewVersion, String>?): Boolean =
            size > PREVIEW_CACHE_MAX_SIZE
    }
    private val previewCacheLock = Any()
    @Volatile
    private var latestVisibleVersions: Map<Uuid, Pair<Long, Long>> = emptyMap()
    private var previewJob: Job? = null

    private val deleteSerial = AtomicLong(0L)
    private val _deletingIds = MutableStateFlow<Set<Uuid>>(emptySet())
    val deletingIds: StateFlow<Set<Uuid>> = _deletingIds.asStateFlow()

    private val _pendingDeleteOutcome = MutableStateFlow<HomeDeleteOutcome?>(null)
    internal val pendingDeleteOutcome: StateFlow<HomeDeleteOutcome?> = _pendingDeleteOutcome.asStateFlow()

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun updateSelectedAssistantTags(tags: Set<Uuid>) {
        selectedAssistantTagIds = tags
    }

    fun updateSortOrder(sortOrder: ConversationSortOrder) {
        viewModelScope.launch {
            settingsStore.tryUpdate { latest ->
                if (latest.displaySetting.conversationSortOrder == sortOrder) latest
                else latest.copy(displaySetting = latest.displaySetting.copy(conversationSortOrder = sortOrder))
            }
        }
    }

    fun setCharacterFavourite(id: Uuid, fav: Boolean) {
        viewModelScope.launch {
            runCatching { characterRepo.setFavorite(id, fav) }
                .onFailure { Log.w(TAG, "setCharacterFavourite failed: ${it.javaClass.simpleName}") }
        }
    }

    fun togglePinned(conversation: Conversation) {
        viewModelScope.launch {
            runCatching { chatService.toggleConversationPin(conversation.id) }
                .onFailure { Log.w(TAG, "togglePinned failed for ${conversation.id}: ${it.javaClass.simpleName}") }
        }
    }

    fun regenerateTitle(conversation: Conversation, onMissing: () -> Unit = {}) {
        viewModelScope.launch {
            val full = conversationRepo.getConversationById(conversation.id, seedBaseline = false)
            if (full == null) {
                onMissing()
                return@launch
            }
            chatService.generateTitle(conversation.id, full, force = true)
        }
    }

    suspend fun conversationExists(id: Uuid): Boolean =
        runCatching { conversationRepo.existsConversationById(id) }.getOrDefault(false)

    fun deleteConversation(
        selected: Conversation,
        discardDocuments: Boolean,
        wasActiveDetail: Boolean,
    ) {
        if (selected.id in _deletingIds.value) return
        _deletingIds.update { it + selected.id }
        viewModelScope.launch {
            var succeeded = false
            var reason: HomeDeleteFailureReason? = null
            try {
                succeeded = chatService.deleteHomeConversation(selected, discardDocuments)
                if (!succeeded) reason = HomeDeleteFailureReason.BUSY_OR_CHANGED
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reason = when (e) {
                    is MutationConflictException, is ConversationBusyException, is ConversationDirtyException ->
                        HomeDeleteFailureReason.BUSY_OR_CHANGED
                    else -> {
                        Log.w(TAG, "deleteConversation failed for ${selected.id}: ${e.javaClass.simpleName}")
                        HomeDeleteFailureReason.FAILED
                    }
                }
            } finally {
                _deletingIds.update { it - selected.id }
            }
            _pendingDeleteOutcome.value = HomeDeleteOutcome(
                serial = deleteSerial.incrementAndGet(),
                conversation = selected,
                succeeded = succeeded,
                reason = reason,
                wasActiveDetail = wasActiveDetail,
            )
        }
    }

    internal fun consumeDeleteOutcome(serial: Long): Boolean {
        val current = _pendingDeleteOutcome.value ?: return false
        if (current.serial != serial) return false
        return _pendingDeleteOutcome.compareAndSet(current, null)
    }

    fun undoDelete(conversation: Conversation, onResult: (restored: Boolean) -> Unit) {
        viewModelScope.launch {
            val restored = try {
                chatService.restoreConversation(conversation.id, expectedGeneration = conversation.generation + 1)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "undoDelete failed for ${conversation.id}: ${e.javaClass.simpleName}")
                false
            }
            onResult(restored)
        }
    }

    fun updateVisibleConversations(visible: List<Conversation>) {
        previewJob?.cancel()
        if (visible.isEmpty()) {
            latestVisibleVersions = emptyMap()
            return
        }
        val versions = LinkedHashMap<Uuid, Pair<Long, Long>>(visible.size)
        for (item in visible) {
            versions[item.id] = item.generation to item.revision
        }
        latestVisibleVersions = versions

        previewJob = viewModelScope.launch {
            delay(PREVIEW_DEBOUNCE_MS)
            val labels = PreviewAttachmentLabels(
                image = context.getString(R.string.photo),
                video = context.getString(R.string.video),
                audio = context.getString(R.string.audio),
                document = context.getString(R.string.upload_file),
            )
            val computed = withContext(Dispatchers.IO) {
                val restoreGen = restoreGeneration(context.noBackupFilesDir)
                val cachedHits = mutableMapOf<Uuid, String>()
                val missing = mutableListOf<PreviewVersion>()
                synchronized(previewCacheLock) {
                    for ((id, ver) in versions) {
                        val key = PreviewVersion(restoreGen, id, ver.first, ver.second)
                        val hit = previewCache[key]
                        if (hit != null) {
                            cachedHits[id] = hit
                        } else {
                            missing += key
                        }
                    }
                }
                if (missing.isEmpty()) return@withContext cachedHits

                val fetchedRows = runCatching {
                    conversationRepo.getLatestActivePreviewRows(
                        conversationIds = missing.map { it.id },
                        limitPerConversation = HOME_PREVIEW_LOOKBACK_NODES,
                    )
                }.onFailure {
                    Log.w(TAG, "Preview batch query failed: ${it.javaClass.simpleName}")
                }.getOrElse { return@withContext cachedHits }

                val decoded = LinkedHashMap<PreviewVersion, String>(missing.size)
                for (key in missing) {
                    val rows = fetchedRows[key.id].orEmpty()
                    val preview = extractPreviewFromRows(rows, labels)
                    decoded[key] = preview
                    cachedHits[key.id] = preview
                }
                synchronized(previewCacheLock) {
                    val latest = latestVisibleVersions
                    for ((key, text) in decoded) {
                        if (latest[key.id] == (key.generation to key.revision)) {
                            previewCache[key] = text
                        }
                    }
                }
                cachedHits
            }
            val latest = latestVisibleVersions
            val verified = computed.filter { (id, _) ->
                val expected = versions[id]
                expected != null && latest[id] == expected
            }
            if (verified.isNotEmpty()) {
                _previews.update { existing ->
                    val merged = LinkedHashMap(existing)
                    merged.putAll(verified)
                    if (merged.size > PREVIEW_CACHE_MAX_SIZE) {
                        val keep = latest.keys
                        val iter = merged.entries.iterator()
                        while (merged.size > PREVIEW_CACHE_MAX_SIZE && iter.hasNext()) {
                            val entry = iter.next()
                            if (entry.key !in keep) iter.remove()
                        }
                    }
                    merged
                }
            }
        }
    }

    private fun dateLabel(date: LocalDate): String {
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        return when (date) {
            today -> context.getString(R.string.chat_page_today)
            yesterday -> context.getString(R.string.chat_page_yesterday)
            else -> date.toLocalString(date.year != today.year)
        }
    }
}
