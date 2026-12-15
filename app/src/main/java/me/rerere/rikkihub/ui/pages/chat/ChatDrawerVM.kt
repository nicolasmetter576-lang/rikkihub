package me.rerere.rikkihub.ui.pages.chat

import android.app.Application
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.insertSeparators
import androidx.paging.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.character.CharacterListing
import me.rerere.rikkihub.data.character.observeListing
import me.rerere.rikkihub.data.character.setFavorite
import me.rerere.rikkihub.data.datastore.ConversationSortOrder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.CharacterSummary
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.Folder
import me.rerere.rikkihub.data.mutation.ConversationBusyException
import me.rerere.rikkihub.data.mutation.ConversationDirtyException
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FolderRepository
import me.rerere.rikkihub.data.repository.matchesDrawerSelection
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.utils.toLocalString
import java.time.LocalDate
import java.time.ZoneId
import kotlin.uuid.Uuid

private const val TAG = "ChatDrawerVM"

internal sealed interface DrawerFilter {
    data object All : DrawerFilter
    data class Folder(val id: Uuid?) : DrawerFilter

    fun accepts(item: Conversation): Boolean = when (this) {
        All -> true
        is Folder -> item.folderId == id
    }
}

internal sealed interface DrawerBatchAction {
    data object Delete : DrawerBatchAction
    data object RegenerateTitles : DrawerBatchAction
    data class MoveToFolder(val folderId: Uuid?) : DrawerBatchAction
    data class CreateFolder(val name: String) : DrawerBatchAction
    data class MoveToAssistant(val assistantId: Uuid) : DrawerBatchAction
}

internal data class DrawerBatchState(
    val action: DrawerBatchAction,
    val items: List<Conversation>,
    val completed: Int = 0,
    val succeeded: Set<Uuid> = emptySet(),
    val skipped: Set<Uuid> = emptySet(),
    val failed: Set<Uuid> = emptySet(),
    val running: Boolean = true,
) {
    val total get() = items.size
}

class ChatDrawerVM(
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val folderRepo: FolderRepository,
    private val characterRepo: CharacterRepository,
    private val chatService: ChatService,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val assistantIdFlow = settingsStore.settingsFlow
        .map { it.assistantId }
        .distinctUntilChanged()

    private val _filter = MutableStateFlow<DrawerFilter>(DrawerFilter.Folder(null))
    internal val filter = _filter.asStateFlow()

    private val _batch = MutableStateFlow<DrawerBatchState?>(null)
    internal val batch = _batch.asStateFlow()

    internal fun clearBatchResult() {
        val current = _batch.value ?: return
        if (!current.running) _batch.compareAndSet(current, null)
    }

    internal suspend fun isBatchNavigationCurrent(result: DrawerBatchState, id: Uuid): Boolean {
        if (id !in result.succeeded) return false
        val selected = result.items.first { it.id == id }
        return try {
            when (val action = result.action) {
                DrawerBatchAction.Delete -> {
                    val current = conversationRepo.managedRow(id)
                    current == null || current.deletedAt != null && current.generation == selected.generation + 1
                }
                is DrawerBatchAction.MoveToAssistant -> conversationRepo.managedRow(id)?.let {
                    it.deletedAt == null && it.generation == selected.generation && it.assistantId == action.assistantId &&
                        it.createAt.toEpochMilli() == selected.createAt.toEpochMilli()
                } == true
                else -> false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Cannot confirm batch navigation for $id: ${e.javaClass.simpleName}")
            false
        }
    }

    internal fun runBatch(items: List<Conversation>, action: DrawerBatchAction, discardDocuments: Boolean = false): Boolean {
        if (items.isEmpty() || action is DrawerBatchAction.CreateFolder && action.name.isBlank()) return false
        val initial = DrawerBatchState(action, items.distinctBy { it.id })
        if (!_batch.compareAndSet(null, initial)) return false
        val sourceAssistant = settingsStore.settingsFlow.value.assistantId
        val sourceFilter = filter.value
        viewModelScope.launch(Dispatchers.Default) {
            val succeeded = mutableSetOf<Uuid>()
            val skipped = mutableSetOf<Uuid>()
            val failed = mutableSetOf<Uuid>()
            val folder = (action as? DrawerBatchAction.CreateFolder)?.let {
                Folder(assistantId = sourceAssistant, name = it.name.trim())
            }
            // Only the lightweight selection survives a page refresh. Read one full tree at a time.
            initial.items.forEachIndexed { index, selected ->
                currentCoroutineContext().ensureActive()
                try {
                    val outcome = if (selected.assistantId != sourceAssistant || !sourceFilter.accepts(selected) ||
                        settingsStore.settingsFlow.value.getAssistantById(sourceAssistant)?.enabled != true ||
                        chatService.drawerConversationBusy(selected.id)
                    ) BatchOutcome.SKIPPED else applyBatchAction(selected, action, folder, succeeded.isEmpty(), discardDocuments)
                    when (outcome) {
                        BatchOutcome.SUCCEEDED -> succeeded += selected.id
                        BatchOutcome.SKIPPED -> skipped += selected.id
                        BatchOutcome.FAILED -> failed += selected.id
                    }
                } catch (e: CancellationException) {
                    // An individual title job may be superseded while this batch remains active.
                    currentCoroutineContext().ensureActive()
                    skipped += selected.id
                } catch (e: Exception) {
                    when (e) {
                        is MutationConflictException, is ConversationBusyException, is ConversationDirtyException ->
                            skipped += selected.id
                        else -> {
                            failed += selected.id
                            Log.w(TAG, "Batch operation failed for ${selected.id}: ${e.javaClass.simpleName}")
                        }
                    }
                }
                if (index < initial.items.lastIndex) _batch.value = initial.copy(completed = index + 1)
            }
            _batch.value = initial.copy(
                completed = initial.total,
                succeeded = succeeded,
                skipped = skipped,
                failed = failed,
                running = false,
            )
        }
        return true
    }

    private enum class BatchOutcome { SUCCEEDED, SKIPPED, FAILED }

    private suspend fun applyBatchAction(
        selected: Conversation,
        action: DrawerBatchAction,
        folder: Folder?,
        firstMove: Boolean,
        discardDocuments: Boolean,
    ): BatchOutcome {
        val applied = when (action) {
            DrawerBatchAction.Delete -> chatService.deleteDrawerConversation(selected, discardDocuments)
            DrawerBatchAction.RegenerateTitles -> return regenerateTitle(selected)
            is DrawerBatchAction.MoveToFolder -> chatService.moveDrawerConversation(
                selected, selected.assistantId, action.folderId,
            )
            is DrawerBatchAction.CreateFolder -> chatService.moveDrawerConversation(
                selected, selected.assistantId, checkNotNull(folder).id, create = folder.takeIf { firstMove },
            )
            is DrawerBatchAction.MoveToAssistant -> action.assistantId != selected.assistantId &&
                chatService.moveDrawerConversation(selected, action.assistantId, folderId = null)
        }
        return if (applied) BatchOutcome.SUCCEEDED else BatchOutcome.SKIPPED
    }

    private suspend fun regenerateTitle(selected: Conversation): BatchOutcome {
        val current = conversationRepo.getConversationById(selected.id, seedBaseline = false) ?: return BatchOutcome.SKIPPED
        if (!current.matchesDrawerSelection(selected) || current.messageNodes.isEmpty() ||
            chatService.drawerConversationBusy(selected.id) || current.messageNodes.any { node ->
                node.messages.any { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }
            }
        ) return BatchOutcome.SKIPPED
        if (chatService.generateTitle(selected.id, current, force = true, batch = true)) return BatchOutcome.SUCCEEDED
        return if (chatService.drawerConversationBusy(selected.id) ||
            conversationRepo.managedRow(selected.id)?.matchesDrawerSelection(selected) != true
        ) BatchOutcome.SKIPPED else BatchOutcome.FAILED
    }

    // 当前助手的文件夹列表（Room Flow，增删改自动刷新）
    val folders: StateFlow<List<Folder>> = assistantIdFlow
        .flatMapLatest { folderRepo.getFoldersOfAssistant(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // 当前助手的记忆库是否正在后台整理；没开记忆的助手即使共用的全局记忆库在整理也不显示
    val memoryDreaming: StateFlow<Boolean> = settingsStore.settingsFlow
        .map { settings -> settings.getCurrentAssistant().takeIf { it.enableMemory }?.memoryId }
        .distinctUntilChanged()
        .flatMapLatest { memoryId ->
            if (memoryId == null) flowOf(false) else memoryConsolidationScheduler.statusOf(memoryId).map { it.running }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val sortOrderFlow = settingsStore.settingsFlow
        .map { it.displaySetting.conversationSortOrder }
        .distinctUntilChanged()

    val conversations: Flow<PagingData<ConversationListItem>> =
        combine(assistantIdFlow, filter, sortOrderFlow, ::Triple)
            .flatMapLatest { (assistantId, filter, sortOrder) ->
                val paging = when (filter) {
                    DrawerFilter.All -> conversationRepo.getConversationsOfAssistantPaging(assistantId, sortOrder)
                    is DrawerFilter.Folder -> if (filter.id == null) {
                        conversationRepo.getUnfiledConversationsOfAssistantPaging(assistantId, sortOrder)
                    } else {
                        conversationRepo.getConversationsOfFolderPaging(filter.id, sortOrder)
                    }
                }
                paging.map { pagingData ->
                    pagingData
                        .map { ConversationListItem.Item(it) }
                        .insertSeparators<ConversationListItem.Item, ConversationListItem> { before, after ->
                            conversationListSeparator(
                                before = before?.conversation,
                                after = after?.conversation,
                                sortOrder = sortOrder,
                                zone = ZoneId.systemDefault(),
                                label = ::getDateLabel,
                            )
                        }
                }
            }
            .cachedIn(viewModelScope)

    // 头像条：收藏的角色（最多 CharacterListing.QUICK_LIMIT 个），没有收藏就是空，条也不显示
    val favouriteCharacters: StateFlow<List<CharacterSummary>> = characterRepo.observeSummaries()
        .map { CharacterListing.favourites(it) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // 角色选择层：搜索词和结果。选择层关着时没人订阅，就不查；停掉后旧结果不留（replayExpirationMillis = 0），
    // 重开时从最新的数据排一次顺序，不会拿着关闭前的旧列表排
    val characterQuery = MutableStateFlow("")
    val characters: StateFlow<List<CharacterSummary>?> = characterRepo.observeListing(characterQuery)
        .map<_, List<CharacterSummary>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000, replayExpirationMillis = 0), null)

    fun setCharacterFavourite(id: Uuid, fav: Boolean) {
        viewModelScope.launch {
            // 角色被别处删掉了就算了，列表会自己刷新
            runCatching { characterRepo.setFavorite(id, fav) }
                .onFailure { Log.w(TAG, "setCharacterFavourite failed", it) }
        }
    }

    val scrollIndex: Int get() = savedStateHandle["scrollIndex"] ?: 0
    val scrollOffset: Int get() = savedStateHandle["scrollOffset"] ?: 0

    init {
        // 助手切换时重置文件夹筛选，回到「聊天」视图，
        // 避免继续显示上一个助手文件夹内的会话（文件夹是助手内分组）
        viewModelScope.launch {
            assistantIdFlow.collect {
                _filter.value = DrawerFilter.Folder(null)
            }
        }
    }

    fun saveScrollPosition(index: Int, offset: Int) {
        savedStateHandle["scrollIndex"] = index
        savedStateHandle["scrollOffset"] = offset
    }

    internal fun selectFilter(filter: DrawerFilter) {
        _filter.value = filter
    }

    internal fun undoDelete(result: DrawerBatchState, onFailure: (Int) -> Unit) {
        viewModelScope.launch {
            var failed = 0
            for (item in result.items) {
                if (item.id !in result.succeeded) continue
                try {
                    chatService.restoreConversation(item.id, expectedGeneration = item.generation + 1)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot restore ${item.id}: ${e.javaClass.simpleName}")
                    failed++
                }
            }
            if (failed > 0) onFailure(failed)
        }
    }

    fun createFolder(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val assistantId = assistantIdFlow.first()
            folderRepo.createFolder(assistantId, trimmed)
        }
    }

    fun renameFolder(folderId: Uuid, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            folderRepo.renameFolder(folderId, trimmed)
        }
    }

    /**
     * 删除文件夹。若文件夹内有正在生成回复的会话，拒绝删除并返回 false（UI 层据此提示用户）。
     */
    fun deleteFolder(folderId: Uuid): Boolean {
        if (chatService.hasGeneratingConversationInFolder(folderId)) {
            return false
        }
        viewModelScope.launch {
            // 经 ChatService 删除：会同步清空活跃 session 内存态的 folderId，避免整对象保存写回已删文件夹
            chatService.deleteFolder(folderId)
            if (_filter.value == DrawerFilter.Folder(folderId)) {
                _filter.value = DrawerFilter.Folder(null)
            }
        }
        return true
    }

    fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) {
        viewModelScope.launch {
            // 经 ChatService 移动：活跃会话会先同步内存态，避免后续整对象保存覆盖 folder_id
            chatService.moveConversationToFolder(conversationId, folderId)
        }
    }

    private fun getDateLabel(date: LocalDate): String {
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        return when (date) {
            today -> context.getString(R.string.chat_page_today)
            yesterday -> context.getString(R.string.chat_page_yesterday)
            else -> date.toLocalString(date.year != today.year)
        }
    }
}

/**
 * 会话列表里两项之间的分隔：置顶区开头放置顶标题，其余按日期分组。
 * 日期跟随排序依据，按创建时间排序时以创建日期分组。
 */
internal fun conversationListSeparator(
    before: Conversation?,
    after: Conversation?,
    sortOrder: ConversationSortOrder,
    zone: ZoneId,
    label: (LocalDate) -> String,
): ConversationListItem? {
    if (after == null) return null
    if (after.isPinned) return if (before == null) ConversationListItem.PinnedHeader else null
    val afterDate = after.sortDate(sortOrder, zone)
    val sameGroup = before != null && !before.isPinned && before.sortDate(sortOrder, zone) == afterDate
    return if (sameGroup) {
        null
    } else {
        ConversationListItem.DateHeader(date = afterDate, label = label(afterDate), sortOrder = sortOrder)
    }
}

private fun Conversation.sortDate(sortOrder: ConversationSortOrder, zone: ZoneId): LocalDate {
    val instant = when (sortOrder) {
        ConversationSortOrder.UPDATE_TIME -> updateAt
        ConversationSortOrder.CREATE_TIME -> createAt
    }
    return instant.atZone(zone).toLocalDate()
}
