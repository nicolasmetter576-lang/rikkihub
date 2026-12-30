package me.rerere.rikkihub.ui.pages.home

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.MaskTheater01
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sorting01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.character.CharacterListing
import me.rerere.rikkihub.data.datastore.ConversationSortOrder
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.model.CharacterSummary
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.ui.components.ai.PickerToolbar
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalDetail
import me.rerere.rikkihub.ui.context.LocalDirectory
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.character.CharacterRow
import me.rerere.rikkihub.ui.pages.character.CharacterVM
import me.rerere.rikkihub.ui.pages.character.NewCharacterDialog
import me.rerere.rikkihub.ui.pages.chat.ChatDraftStore
import me.rerere.rikkihub.ui.pages.chat.ConfirmChatRemoval
import me.rerere.rikkihub.ui.pages.setting.SettingSearchField
import me.rerere.rikkihub.ui.pages.work.WorkShortcut
import me.rerere.rikkihub.ui.theme.AppCompactTopBarHeight
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.ui.theme.composerSurface
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.ui.theme.titleColors
import me.rerere.rikkihub.ui.theme.titleSurface
import me.rerere.rikkihub.utils.chatScreen
import me.rerere.rikkihub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private enum class HomeTab(@StringRes val labelRes: Int, val icon: ImageVector) {
    Conversations(R.string.home_page_tab_conversations, HugeIcons.Message02),
    Assistants(R.string.home_page_tab_assistants, HugeIcons.LookTop),
}

@Composable
fun HomePage(vm: HomeVM = koinViewModel()) {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val navController = LocalNavController.current
    val settings = LocalSettings.current
    val settingsState = rememberUpdatedState(settings)
    val toaster = LocalToaster.current
    val tablet = LocalTablet.current
    val scope = rememberCoroutineScope()
    val drafts: ChatDraftStore = koinViewModel(viewModelStoreOwner = activity)

    var tab by rememberSaveable { mutableStateOf(HomeTab.Conversations) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var showAssistantPicker by rememberSaveable { mutableStateOf(false) }
    var showCharacterSheet by rememberSaveable { mutableStateOf(false) }
    var removingConversation by remember { mutableStateOf<Conversation?>(null) }

    val searchQuery by vm.searchQuery.collectAsStateWithLifecycle()
    val conversations = vm.conversations.collectAsLazyPagingItems()
    val previews by vm.previews.collectAsStateWithLifecycle()
    val generatingIds by vm.generatingIds.collectAsStateWithLifecycle()
    val deletingIds by vm.deletingIds.collectAsStateWithLifecycle()
    val favouriteCharacters by vm.favouriteCharacters.collectAsStateWithLifecycle()
    val hasAnyCharacters by vm.hasAnyCharacters.collectAsStateWithLifecycle()
    val memoryDreamingAssistantId by vm.memoryDreamingAssistantId.collectAsStateWithLifecycle()
    val deleteOutcome by vm.pendingDeleteOutcome.collectAsStateWithLifecycle()
    val unsentDrafts = drafts.unsentAll()

    // 宽屏并排时高亮右侧正在显示的会话
    val directory = LocalDirectory.current
    val detailChatId = (LocalDetail.current as? Screen.Chat)?.id?.let(Uuid::parseOrNull)
    val selectedId = if (directory) detailChatId else null

    val conversationListState = rememberLazyListState(
        initialFirstVisibleItemIndex = vm.conversationScrollIndex,
        initialFirstVisibleItemScrollOffset = vm.conversationScrollOffset,
    )
    val assistantGridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = vm.assistantScrollIndex,
        initialFirstVisibleItemScrollOffset = vm.assistantScrollOffset,
    )

    LaunchedEffect(conversationListState) {
        snapshotFlow {
            conversationListState.firstVisibleItemIndex to conversationListState.firstVisibleItemScrollOffset
        }
            .distinctUntilChanged()
            .collectLatest { (index, offset) ->
                vm.conversationScrollIndex = index
                vm.conversationScrollOffset = offset
            }
    }
    LaunchedEffect(assistantGridState) {
        snapshotFlow {
            assistantGridState.firstVisibleItemIndex to assistantGridState.firstVisibleItemScrollOffset
        }
            .distinctUntilChanged()
            .collectLatest { (index, offset) ->
                vm.assistantScrollIndex = index
                vm.assistantScrollOffset = offset
            }
    }

    // 唯一消费者：消费 Home 发起的软删除结果与撤销提示，不与 ChatDrawerVM 竞争
    LaunchedEffect(deleteOutcome) {
        val outcome = deleteOutcome ?: return@LaunchedEffect
        if (!vm.consumeDeleteOutcome(outcome.serial)) return@LaunchedEffect
        conversations.refresh()
        if (outcome.succeeded) {
            if (outcome.wasActiveDetail && navController.currentChat?.id == outcome.conversation.id.toString()) {
                navController.replace(Screen.Home)
            }
            toaster.show(
                message = context.getString(R.string.home_chat_deleted),
                type = ToastType.Success,
                duration = 6.seconds,
                action = ToastAction(context.getString(R.string.history_restore_chat)) {
                    vm.undoDelete(outcome.conversation) { restored ->
                        conversations.refresh()
                        if (restored) {
                            toaster.show(
                                message = context.getString(R.string.home_chat_restored),
                                type = ToastType.Success,
                            )
                        } else {
                            toaster.show(
                                message = context.getString(R.string.home_undo_delete_failed),
                                type = ToastType.Warning,
                            )
                        }
                    }
                },
            )
        } else {
            val msgRes = when (outcome.reason) {
                HomeDeleteFailureReason.BUSY_OR_CHANGED -> R.string.home_delete_busy_or_changed
                HomeDeleteFailureReason.FAILED, null -> R.string.home_delete_failed
            }
            toaster.show(
                message = context.getString(msgRes),
                type = ToastType.Warning,
            )
        }
    }

    // 新建对话：选启用助手与新 UUID，获准离场后复核助手仍启用再导航，不走 targetForAssistant
    fun startNewChat(assistantId: Uuid, characterId: Uuid? = null) {
        val newId = Uuid.random()
        val host = tablet
        if (host != null && (host.activeChatId != null || host.browsingResults || host.beforeDetailLeave != null)) {
            host.leave(changingChat = true) {
                val latest = settingsState.value
                if (latest.assistants.any { it.id == assistantId && it.enabled }) {
                    navController.replace(chatScreen(newId, characterId = characterId, assistantId = assistantId))
                    host.showChat()
                }
            }
        } else if (settingsState.value.assistants.any { it.id == assistantId && it.enabled }) {
            navigateToChatPage(
                navigator = navController,
                chatId = newId,
                characterId = characterId,
                assistantId = assistantId,
            )
        }
    }

    fun startCharacterChat(character: CharacterSummary) {
        val latest = settingsState.value
        val targetAssistant = latest.getCurrentAssistant().takeIf { it.enabled }
            ?: latest.assistants.firstOrNull { it.enabled }
        if (targetAssistant != null) {
            startNewChat(targetAssistant.id, characterId = character.id)
        } else {
            navController.navigate(Screen.Assistant)
        }
    }

    fun triggerNewChat() {
        val enabled = settingsState.value.assistants.filter { it.enabled }
        val only = enabled.singleOrNull()
        if (only != null) {
            startNewChat(only.id)
        } else if (enabled.isNotEmpty()) {
            showAssistantPicker = true
        } else {
            navController.navigate(Screen.Assistant)
        }
    }

    val closeSearch = {
        vm.updateSearchQuery("")
        searching = false
    }
    BackHandler(enabled = searching && tab == HomeTab.Conversations, onBack = closeSearch)

    val face = LocalFinishes.current
    val nickname = settings.displaySetting.userNickname.ifBlank { stringResource(R.string.user_default_name) }

    Scaffold(
        containerColor = face.linen,
        topBar = {
            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides AppCompactTopBarHeight) {
                TopAppBar(
                    modifier = Modifier.titleSurface(),
                    colors = titleColors(),
                    expandedHeight = AppCompactTopBarHeight,
                    navigationIcon = {
                        val openProfileLabel = stringResource(R.string.home_open_profile)
                        Box(
                            modifier = Modifier
                                .padding(start = 10.dp, end = 4.dp)
                                .size(30.dp)
                                .clip(CircleShape)
                                .semantics { contentDescription = openProfileLabel }
                                .clickable(
                                    role = Role.Button,
                                    onClick = { navController.navigate(Screen.Profile) },
                                )
                                .testTag("home_profile_button"),
                            contentAlignment = Alignment.Center,
                        ) {
                            UIAvatar(
                                name = nickname,
                                value = settings.displaySetting.userAvatar,
                                size = 30.dp,
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    },
                    title = {
                        if (searching && tab == HomeTab.Conversations) {
                            SettingSearchField(
                                query = searchQuery,
                                onChange = {
                                    vm.updateSearchQuery(it)
                                    scope.launch { conversationListState.scrollToItem(0) }
                                },
                                hint = stringResource(R.string.chat_page_search_chats),
                                autoFocus = true,
                            )
                        } else {
                            Text(
                                text = stringResource(tab.labelRes),
                                style = MaterialTheme.typography.titleMediumEmphasized,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        if (searching && tab == HomeTab.Conversations) {
                            IconButton(
                                onClick = {
                                    if (searchQuery.isNotEmpty()) vm.updateSearchQuery("") else closeSearch()
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    HugeIcons.Cancel01,
                                    contentDescription = stringResource(R.string.setting_page_search_clear),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else {
                            IconButton(
                                onClick = {
                                    val activeChat = navController.currentChat?.id
                                    navController.navigate(Screen.Work(conversationId = activeChat))
                                },
                                modifier = Modifier.size(36.dp).testTag("home_work_button"),
                            ) {
                                WorkShortcut()
                            }

                            if (tab == HomeTab.Conversations) {
                                if (hasAnyCharacters && favouriteCharacters.isEmpty()) {
                                    IconButton(
                                        onClick = { showCharacterSheet = true },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            HugeIcons.MaskTheater01,
                                            contentDescription = stringResource(R.string.character_page_title),
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { searching = true },
                                    modifier = Modifier.size(36.dp).testTag("home_search_button"),
                                ) {
                                    TitleGlyph(Glyphs.Find, stringResource(R.string.chat_page_search_chats))
                                }
                                HomeSortMenuButton(
                                    sortOrder = settings.displaySetting.conversationSortOrder,
                                    onSelect = { order ->
                                        vm.updateSortOrder(order)
                                        scope.launch { conversationListState.scrollToItem(0) }
                                    },
                                )
                            } else {
                                IconButton(
                                    onClick = { navController.navigate(Screen.Assistant) },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        HugeIcons.Settings03,
                                        contentDescription = stringResource(R.string.assistant_page_title),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }

                            IconButton(
                                onClick = ::triggerNewChat,
                                modifier = Modifier.size(36.dp).testTag("home_new_chat_button"),
                            ) {
                                TitleGlyph(Glyphs.NewChat, stringResource(R.string.chat_page_new_chat))
                            }
                        }
                    },
                )
            }
        },
        bottomBar = {
            HomeBottomBar(
                selected = tab,
                generatingCount = generatingIds.size,
                onSelect = { next ->
                    if (next != HomeTab.Conversations && searching) {
                        searching = false
                    }
                    tab = next
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .finish(SolidColor(face.linen), grain = face.grain),
        ) {
            when (tab) {
                HomeTab.Conversations -> HomeConversationsTab(
                    conversations = conversations,
                    previews = previews,
                    generatingIds = generatingIds,
                    deletingIds = deletingIds,
                    unsentDrafts = unsentDrafts,
                    favouriteCharacters = favouriteCharacters,
                    memoryDreamingAssistantId = memoryDreamingAssistantId,
                    searchQuery = searchQuery,
                    selectedId = selectedId,
                    settings = settings,
                    listState = conversationListState,
                    contentPadding = innerPadding,
                    onOpenBackup = { navController.navigate(Screen.Backup) },
                    onOpenMemoryDreaming = { assistantId ->
                        navController.navigate(Screen.AssistantMemory(assistantId.toString()))
                    },
                    onOpenCharacterPicker = { showCharacterSheet = true },
                    onStartCharacterChat = ::startCharacterChat,
                    onOpenDraft = { draft ->
                        if (navController.currentChat?.id == draft.owner.id.toString()) {
                            tablet?.showChat()
                        } else {
                            navigateToChatPage(
                                navigator = navController,
                                chatId = draft.owner.id,
                                assistantId = draft.owner.assistant,
                            )
                        }
                    },
                    onDiscardDraft = { draft ->
                        scope.launch {
                            val ok = drafts.discardUnsent(draft.owner)
                            if (!ok) {
                                toaster.show(
                                    message = context.getString(R.string.home_discard_draft_failed),
                                    type = ToastType.Warning,
                                )
                            }
                        }
                    },
                    onOpenMessageSearch = { navController.navigate(Screen.MessageSearch) },
                    onNewChat = ::triggerNewChat,
                    onClick = { conversation ->
                        if (navController.currentChat?.id == conversation.id.toString()) {
                            tablet?.showChat()
                        } else {
                            scope.launch {
                                if (vm.conversationExists(conversation.id)) {
                                    navigateToChatPage(navController, chatId = conversation.id)
                                } else {
                                    conversations.refresh()
                                    toaster.show(
                                        message = context.getString(R.string.home_chat_already_deleted),
                                        type = ToastType.Info,
                                    )
                                }
                            }
                        }
                    },
                    onTogglePinned = vm::togglePinned,
                    onRegenerateTitle = { conv ->
                        vm.regenerateTitle(conv) {
                            conversations.refresh()
                            toaster.show(
                                message = context.getString(R.string.home_chat_already_deleted),
                                type = ToastType.Info,
                            )
                        }
                    },
                    onDelete = { removingConversation = it },
                    onVisibleConversationsChanged = vm::updateVisibleConversations,
                )

                HomeTab.Assistants -> HomeAssistantsTab(
                    settings = settings,
                    selectedTagIds = vm.selectedAssistantTagIds,
                    onSelectedTagsChange = vm::updateSelectedAssistantTags,
                    gridState = assistantGridState,
                    contentPadding = innerPadding,
                    onStartChat = { assistant -> startNewChat(assistant.id) },
                    onEdit = { assistant ->
                        navController.navigate(Screen.AssistantDetail(id = assistant.id.toString()))
                    },
                    onCreateAssistant = { navController.navigate(Screen.Assistant) },
                )
            }
        }
    }

    if (showAssistantPicker) {
        NewChatAssistantSheet(
            settings = settings,
            onSelect = { assistant ->
                showAssistantPicker = false
                startNewChat(assistant.id)
            },
            onManageAssistants = { navController.navigate(Screen.Assistant) },
            onDismiss = { showAssistantPicker = false },
        )
    }

    if (showCharacterSheet) {
        val closeCharacterSheet = {
            showCharacterSheet = false
            vm.characterQuery.value = ""
        }
        HomeCharacterPickerSheet(
            vm = vm,
            assistantName = settings.getCurrentAssistant().let {
                it.name.ifBlank { stringResource(assistantNameFallback(it.id)) }
            },
            onStartChat = { character ->
                closeCharacterSheet()
                startCharacterChat(character)
            },
            onManage = {
                closeCharacterSheet()
                navController.navigate(Screen.Characters)
            },
            onDismiss = closeCharacterSheet,
        )
    }

    removingConversation?.let { target ->
        ConfirmChatRemoval(
            targets = listOf(target),
            alwaysConfirm = false,
            onDismiss = { removingConversation = null },
        ) { discardDocuments ->
            removingConversation = null
            val activeDetail = navController.currentChat?.id == target.id.toString()
            if (activeDetail && tablet != null && (tablet.activeChatId == target.id || tablet.beforeDetailLeave != null)) {
                tablet.leave(changingChat = true) {
                    vm.deleteConversation(target, discardDocuments, wasActiveDetail = true)
                }
            } else {
                vm.deleteConversation(target, discardDocuments, wasActiveDetail = activeDetail)
            }
        }
    }
}

@Composable
private fun HomeSortMenuButton(
    sortOrder: ConversationSortOrder,
    onSelect: (ConversationSortOrder) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                HugeIcons.Sorting01,
                contentDescription = stringResource(R.string.chat_page_sort_conversations),
                modifier = Modifier.size(18.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            ConversationSortOrder.entries.forEach { option ->
                androidx.compose.material3.DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (option) {
                                    ConversationSortOrder.UPDATE_TIME -> R.string.chat_page_sort_by_update_time
                                    ConversationSortOrder.CREATE_TIME -> R.string.chat_page_sort_by_create_time
                                },
                            ),
                        )
                    },
                    trailingIcon = {
                        if (option == sortOrder) {
                            Icon(HugeIcons.Tick01, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    },
                    onClick = {
                        expanded = false
                        if (option != sortOrder) onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun HomeBottomBar(
    selected: HomeTab,
    generatingCount: Int,
    onSelect: (HomeTab) -> Unit,
) {
    val face = LocalFinishes.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .composerSurface()
            .navigationBarsPadding(),
    ) {
        if (face.control == null) {
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HomeTab.entries.forEach { item ->
                val isSelected = item == selected
                val tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(vertical = 4.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                            else androidx.compose.ui.graphics.Color.Transparent,
                        )
                        .clickable { onSelect(item) }
                        .testTag("home_tab_${item.name.lowercase()}"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(item.labelRes),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        color = tint,
                        maxLines = 1,
                    )
                    if (item == HomeTab.Conversations && generatingCount > 0) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = generatingCount.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeCharacterPickerSheet(
    vm: HomeVM,
    assistantName: String,
    onStartChat: (CharacterSummary) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
) {
    val characters by vm.characters.collectAsStateWithLifecycle()
    val query by vm.characterQuery.collectAsStateWithLifecycle()
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxHeight(0.78f)
                .imePadding()
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            var creating by remember { mutableStateOf(false) }
            PickerToolbar(
                query = query,
                placeholder = stringResource(R.string.character_search),
                onQueryChange = { vm.characterQuery.value = it },
                onCreate = { creating = true },
                onManage = onManage,
            )
            if (creating) {
                val charactersVM = koinViewModel<CharacterVM>()
                val navigator = LocalNavController.current
                NewCharacterDialog(
                    onDismiss = { creating = false },
                    onCreate = { name ->
                        creating = false
                        charactersVM.createBlank(name) { id ->
                            onDismiss()
                            navigator.navigate(Screen.CharacterDetail(id.toString()))
                        }
                    },
                )
            }
            Text(
                text = stringResource(R.string.character_picker_assistant, assistantName),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val list = characters
            when {
                list == null -> Unit
                list.isEmpty() && query.isBlank() -> Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.character_page_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                }
                list.isEmpty() -> Text(
                    text = stringResource(R.string.character_picker_no_match),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
                else -> {
                    val ids = list.mapTo(HashSet()) { it.id }
                    val order = remember(query, ids) { list.map { it.id } }
                    val shown = remember(order, list) { CharacterListing.inOrder(order, list) }
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(shown, key = { it.id.toString() }) { character ->
                            CharacterRow(
                                c = character,
                                onOpen = { onStartChat(character) },
                                onToggleFav = { vm.setCharacterFavourite(character.id, !character.fav) },
                            )
                        }
                    }
                }
            }
        }
    }
}
