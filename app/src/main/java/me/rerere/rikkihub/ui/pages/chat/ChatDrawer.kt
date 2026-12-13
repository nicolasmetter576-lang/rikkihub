package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.BorderStroke
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutline
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Forward02
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.FolderAdd
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.LanguageCircle
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.Folder
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.ui.components.ai.AssistantPicker
import me.rerere.rikkihub.ui.components.ai.updateCardAppearance
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.moveByKey
import me.rerere.rikkihub.ui.components.ui.BackupReminderCard
import me.rerere.rikkihub.ui.components.ui.Tooltip
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import androidx.compose.ui.draw.clip
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import me.rerere.rikkihub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.datastore.ConversationSortOrder
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Sorting01
import me.rerere.hugeicons.stroke.ImageToVideo
import me.rerere.rikkihub.ui.theme.AppSpacing

private class DrawerSelection(val assistantId: Uuid, val folderId: Uuid?) {
    var active by mutableStateOf(false)
    var needsReview by mutableStateOf(false)
    val items = mutableStateMapOf<Uuid, Conversation>()

    fun accepts(item: Conversation) = item.assistantId == assistantId && item.folderId == folderId

    fun toggle(item: Conversation) {
        if (!accepts(item)) return
        if (item.id in items) items.remove(item.id) else items[item.id] = item
        if (items.isEmpty()) needsReview = false
    }

    fun clear() {
        active = false
        needsReview = false
        items.clear()
    }
}

private enum class DrawerDialog { Delete, Regenerate, Folder, NewFolder, Assistant }

private val DrawerBatchAction.label: Int
    get() = when (this) {
        DrawerBatchAction.Delete -> R.string.chat_page_delete
        DrawerBatchAction.RegenerateTitles -> R.string.chat_page_regenerate_title
        is DrawerBatchAction.MoveToFolder, is DrawerBatchAction.CreateFolder -> R.string.chat_page_move_to_folder
        is DrawerBatchAction.MoveToAssistant -> R.string.chat_page_move_to_assistant
    }

@Composable
fun ChatDrawerContent(
    navController: Navigator,
    vm: ChatVM,
    settings: Settings,
    currentId: Uuid,
    contentVisible: Boolean = true,
    modifier: Modifier = Modifier.width(300.dp),
) {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = activity)
    // Keep Paging3 collection active at a stable composition site while the drawer is closed.
    val conversations = drawerVm.conversations.collectAsLazyPagingItems()
    val folderId by drawerVm.selectedFolderId.collectAsStateWithLifecycle()
    val selection = remember(settings.assistantId, folderId, currentId) {
        DrawerSelection(settings.assistantId, folderId)
    }
    val batch by drawerVm.batch.collectAsStateWithLifecycle()
    val result = batch?.takeUnless { it.running }
    // Keep result handling alive when the drawer closes during a batch.
    if (result != null) {
        val toaster = LocalToaster.current
        LaunchedEffect(result, selection) {
            val shouldNavigate = drawerVm.isBatchNavigationCurrent(result, currentId)
            if (drawerVm.batch.value !== result) return@LaunchedEffect
            val partial = result.failed.isNotEmpty() || result.skipped.isNotEmpty()
            selection.clear()
            if (partial) {
                result.items.forEach { item ->
                    if (item.id !in result.succeeded && selection.accepts(item)) selection.items[item.id] = item
                }
                selection.active = selection.items.isNotEmpty()
                selection.needsReview = selection.active
            }
            drawerVm.clearBatchResult()
            conversations.refresh()
            toaster.show(
                context.getString(
                    R.string.chat_batch_result, result.succeeded.size, result.skipped.size, result.failed.size,
                ),
                type = if (partial) ToastType.Warning else ToastType.Success,
            )
            if (shouldNavigate) {
                when (val action = result.action) {
                    DrawerBatchAction.Delete -> navigateToChatPage(navController)
                    is DrawerBatchAction.MoveToAssistant -> vm.updateSettings { latest ->
                        if (latest.assistants.any { it.id == action.assistantId }) {
                            latest.copy(assistantId = action.assistantId)
                        } else latest
                    }
                    DrawerBatchAction.RegenerateTitles,
                    is DrawerBatchAction.MoveToFolder,
                    is DrawerBatchAction.CreateFolder -> Unit
                }
            }
        }
    }

    if (!contentVisible) return

    ModalDrawerSheet(
        // AMOLED 强劲模式下侧边栏和页面同为纯黑，描边分出右侧边界
        modifier = modifier.amoledOutline(DrawerDefaults.shape)
    ) {
        ChatDrawerBody(
            navController = navController,
            vm = vm,
            drawerVm = drawerVm,
            conversations = conversations,
            settings = settings,
            currentId = currentId,
            selection = selection,
            batch = batch,
        )
    }
}

@Composable
private fun ChatDrawerBody(
    navController: Navigator,
    vm: ChatVM,
    drawerVm: ChatDrawerVM,
    conversations: LazyPagingItems<ConversationListItem>,
    settings: Settings,
    currentId: Uuid,
    selection: DrawerSelection,
    batch: DrawerBatchState?,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val repo = koinInject<ConversationRepository>()

    val folders by drawerVm.folders.collectAsStateWithLifecycle()
    val selectedFolderId = selection.folderId
    val memoryDreaming by drawerVm.memoryDreaming.collectAsStateWithLifecycle()
    val favouriteCharacters by drawerVm.favouriteCharacters.collectAsStateWithLifecycle()
    val conversationListState = rememberLazyListState(
        initialFirstVisibleItemIndex = drawerVm.scrollIndex,
        initialFirstVisibleItemScrollOffset = drawerVm.scrollOffset,
    )

    LaunchedEffect(conversationListState) {
        snapshotFlow {
            Triple(
                conversationListState.firstVisibleItemIndex,
                conversationListState.firstVisibleItemScrollOffset,
                conversations.itemCount,
            )
        }
            .distinctUntilChanged()
            .collectLatest { (index, offset, itemCount) ->
                if (itemCount > 0) {
                    drawerVm.saveScrollPosition(index, offset)
                }
            }
    }

    val conversationJobs by vm.conversationJobs.collectAsStateWithLifecycle(
        initialValue = emptyMap(),
    )

    val focusManager = LocalFocusManager.current
    var dialog by remember(selection) { mutableStateOf<DrawerDialog?>(null) }
    var conversationToMove by remember(selection) { mutableStateOf<Conversation?>(null) }
    var targetAssistant by remember(selection) { mutableStateOf<Assistant?>(null) }
    val selecting = selection.active
    val busy = batch != null
    BackHandler(enabled = selecting && !busy && dialog == null && targetAssistant == null) {
        selection.clear()
    }

    fun submit(action: DrawerBatchAction) {
        if (drawerVm.runBatch(selection.items.values.toList(), action)) {
            dialog = null
            targetAssistant = null
        }
    }

    // 角色选择层
    var showCharacterSheet by remember { mutableStateOf(false) }

    // 文件夹相关状态
    var folderToRename by remember { mutableStateOf<Folder?>(null) }
    var folderToDelete by remember { mutableStateOf<Folder?>(null) }

    Column(
        modifier = Modifier.padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (batch != null) {
            BatchProgress(batch)
        } else if (selecting) {
            SelectionHeader(selection, conversations)
        } else {
            BackupReminderCard(
                settings = settings,
                onClick = { navController.navigate(Screen.Backup) },
            )

            DrawerActions(navController = navController)

            DrawerCharacterEntry(
                favourites = favouriteCharacters,
                onOpenPicker = { showCharacterSheet = true },
                onStartChat = { navigateToChatPage(navController, characterId = it.id) },
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FolderBar(
                    folders = folders,
                    selectedFolderId = selectedFolderId,
                    onSelect = { drawerVm.selectFolder(it) },
                    onCreate = { dialog = DrawerDialog.NewFolder },
                    onRename = { folderToRename = it },
                    onDelete = { folderToDelete = it },
                    modifier = Modifier.weight(1f),
                )

                Surface(
                    onClick = {
                        focusManager.clearFocus(force = true)
                        selection.active = true
                    },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.testTag("drawer_select_chats"),
                ) {
                    val label = stringResource(R.string.media_creation_page_select)
                    Tooltip(tooltip = { Text(label) }) {
                        Icon(HugeIcons.CheckList, label, modifier = Modifier.padding(8.dp).size(16.dp))
                    }
                }

                ConversationSortButton(
                    sortOrder = settings.displaySetting.conversationSortOrder,
                    onSortOrderChange = { sortOrder ->
                        vm.updateSettings { latest ->
                            latest.copy(displaySetting = latest.displaySetting.copy(conversationSortOrder = sortOrder))
                        }
                        // 换排序后回到顶部，否则会停在原来滚动到的位置
                        scope.launch { conversationListState.scrollToItem(0) }
                    },
                )
            }
        }

        ConversationList(
            currentId = currentId,
            conversations = conversations,
            conversationJobs = conversationJobs.keys,
            listState = conversationListState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            enabled = !busy,
            selectedIds = if (selecting) selection.items.keys else null,
            onStartSelection = if (busy) null else { item ->
                if (selection.accepts(item)) {
                    selection.active = true
                    selection.toggle(item)
                }
            },
            onClick = {
                if (selecting) selection.toggle(it) else navigateToChatPage(navController, it.id)
            },
            onRegenerateTitle = {
                vm.generateTitle(it, true)
            },
            onDelete = {
                scope.launch {
                    vm.deleteConversation(it).join()
                    conversations.refresh()
                    if (it.id == currentId) {
                        navigateToChatPage(navController)
                    }
                }
            },
            onPin = {
                vm.updatePinnedStatus(it)
            },
            onMoveToAssistant = {
                conversationToMove = it
                dialog = DrawerDialog.Assistant
            },
            onMoveToFolder = {
                conversationToMove = it
                dialog = DrawerDialog.Folder
            }
        )

        if (selecting && !busy) {
            BatchActions(enabled = selection.items.isNotEmpty()) { dialog = it }
        } else if (!busy) {
            if (memoryDreaming) {
                MemoryDreamingEntry(
                    onClick = { navController.navigate(Screen.AssistantMemory(settings.assistantId.toString())) },
                )
            }

            // 助手选择器 + 全局设置
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AssistantPicker(
                    settings = settings,
                    onSelectAssistant = { assistant ->
                        val updateJob = vm.updateSettings { latest -> latest.copy(assistantId = assistant.id) }
                        scope.launch {
                            updateJob.join()
                            val id = if (context.readBooleanPreference("create_new_conversation_on_start", true)) {
                                Uuid.random()
                            } else {
                                repo.getFirstConversationIdOfAssistant(assistant.id) ?: Uuid.random()
                            }
                            navigateToChatPage(navigator = navController, chatId = id)
                        }
                    },
                    onReorderAssistants = { movedId, targetId ->
                        vm.updateSettings { latest ->
                            latest.copy(assistants = latest.assistants.moveByKey({ it.id }, movedId, targetId))
                        }
                    },
                    onUpdateCardAppearance = { assistantId, note, cardWide ->
                        vm.updateSettings { latest ->
                            latest.copy(assistants = latest.assistants.updateCardAppearance(assistantId, note, cardWide))
                        }
                    },
                    modifier = Modifier.weight(1f),
                    onClickSetting = {
                        val currentAssistantId = settings.assistantId
                        navController.navigate(Screen.AssistantDetail(id = currentAssistantId.toString()))
                    },
                )

                DrawerAction(
                    modifier = Modifier.testTag("drawer_settings_button"),
                    icon = {
                        Icon(HugeIcons.Settings03, stringResource(R.string.settings))
                    },
                    label = { Text(stringResource(R.string.settings)) },
                    onClick = {
                        navController.navigate(Screen.Setting)
                    },
                )
            }

            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
            ) {
                DrawerAction(
                    icon = {
                        Icon(
                            imageVector = HugeIcons.LanguageCircle,
                            contentDescription = stringResource(R.string.chat_page_menu_ai_translator)
                        )
                    },
                    label = {
                        Text(stringResource(R.string.chat_page_menu_ai_translator))
                    },
                    onClick = {
                        navController.navigate(Screen.Translator)
                    },
                )

                DrawerAction(
                    icon = {
                        Icon(
                            imageVector = HugeIcons.ImageToVideo,
                            contentDescription = stringResource(R.string.media_creation_title)
                        )
                    },
                    label = {
                        Text(stringResource(R.string.media_creation_title))
                    },
                    onClick = {
                        navController.navigate(Screen.MediaCreationSessions)
                    },
                )

                DrawerAction(
                    icon = {
                        Icon(HugeIcons.InLove, stringResource(R.string.favorite_page_title))
                    },
                    label = {
                        Text(stringResource(R.string.favorite_page_title))
                    },
                    onClick = {
                        navController.navigate(Screen.Favorite)
                    },
                )

                DrawerAction(
                    icon = {
                        Icon(HugeIcons.ChartColumn, stringResource(R.string.stats_page_title))
                    },
                    label = {
                        Text(stringResource(R.string.stats_page_title))
                    },
                    onClick = {
                        navController.navigate(Screen.Stats)
                    },
                )

                DrawerAction(
                    icon = { Icon(HugeIcons.File02, stringResource(R.string.notes)) },
                    label = { Text(stringResource(R.string.notes)) },
                    onClick = { navController.navigate(Screen.Notes) },
                )
            }
        }
    }

    // 选择角色 Bottom Sheet
    if (showCharacterSheet) {
        val closeCharacterSheet = {
            showCharacterSheet = false
            drawerVm.characterQuery.value = ""
        }
        CharacterPickerSheet(
            vm = drawerVm,
            assistantName = settings.getCurrentAssistant().name
                .ifBlank { stringResource(R.string.assistant_page_default_assistant) },
            onStartChat = {
                closeCharacterSheet()
                navigateToChatPage(navController, characterId = it.id)
            },
            onManage = {
                closeCharacterSheet()
                navController.navigate(Screen.Characters)
            },
            onDismiss = closeCharacterSheet,
        )
    }

    val target = targetAssistant
    val confirm = when {
        dialog == DrawerDialog.Delete -> DrawerBatchAction.Delete
        dialog == DrawerDialog.Regenerate -> DrawerBatchAction.RegenerateTitles
        target != null -> DrawerBatchAction.MoveToAssistant(target.id)
        else -> null
    }
    if (confirm != null) {
        fun dismiss() {
            dialog = null
            targetAssistant = null
        }
        val count = selection.items.size
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Text(stringResource(confirm.label)) },
            text = {
                val message = when {
                    target != null -> stringResource(
                        R.string.chat_batch_move_confirm,
                        count,
                        target.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) },
                    )
                    confirm == DrawerBatchAction.Delete -> stringResource(R.string.chat_batch_delete_confirm, count)
                    else -> stringResource(R.string.chat_batch_titles_confirm, count)
                }
                Text(message, modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(onClick = { submit(confirm) }, enabled = !busy && count > 0) {
                    if (confirm == DrawerBatchAction.Delete) {
                        Text(stringResource(R.string.chat_page_delete), color = MaterialTheme.colorScheme.error)
                    } else {
                        Text(stringResource(R.string.common_confirm))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = ::dismiss) { Text(stringResource(R.string.chat_page_cancel)) }
            },
        )
    }

    if (dialog == DrawerDialog.Folder) {
        val folderSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
        val currentFolder = if (selecting) selectedFolderId else conversationToMove?.folderId
        fun moveToFolder(folderId: Uuid?) {
            if (selecting) {
                submit(DrawerBatchAction.MoveToFolder(folderId))
            } else {
                val item = conversationToMove ?: return
                drawerVm.moveConversationToFolder(item.id, folderId)
                scope.launch {
                    folderSheetState.hide()
                    dialog = null
                    conversationToMove = null
                    conversations.refresh()
                }
            }
        }
        ModalBottomSheet(
            onDismissRequest = {
                dialog = null
                conversationToMove = null
            },
            sheetState = folderSheetState,
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp).padding(AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item {
                    Text(
                        text = stringResource(R.string.chat_page_move_to_folder),
                        style = MaterialTheme.typography.compactSheetTitle,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                if (selecting) {
                    item {
                        FolderDestination(
                            label = stringResource(R.string.chat_page_create_folder),
                            icon = HugeIcons.FolderAdd,
                            onClick = { dialog = DrawerDialog.NewFolder },
                        )
                    }
                }
                if (!selecting || currentFolder != null) {
                    item {
                        FolderDestination(
                            label = stringResource(R.string.chat_page_remove_from_folder),
                            current = currentFolder == null,
                            onClick = { moveToFolder(null) },
                        )
                    }
                }
                val targets = folders.filter { it.assistantId == settings.assistantId && (!selecting || it.id != currentFolder) }
                items(targets, key = { it.id }, contentType = { "folder" }) { folder ->
                    FolderDestination(
                        label = folder.name,
                        current = folder.id == currentFolder,
                        onClick = { moveToFolder(folder.id) },
                    )
                }
            }
        }
    }

    // 新建文件夹对话框
    if (dialog == DrawerDialog.NewFolder) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text(stringResource(R.string.chat_page_create_folder)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.chat_page_folder_name)) }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (selecting) {
                            submit(DrawerBatchAction.CreateFolder(name.trim()))
                        } else {
                            drawerVm.createFolder(name)
                            dialog = null
                        }
                    },
                    enabled = name.isNotBlank() && !busy,
                ) {
                    Text(stringResource(if (selecting) R.string.chat_batch_create_move else R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { dialog = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 重命名文件夹对话框
    folderToRename?.let { folder ->
        var name by remember(folder.id) { mutableStateOf(folder.name) }
        AlertDialog(
            onDismissRequest = { folderToRename = null },
            title = { Text(stringResource(R.string.chat_page_rename_folder)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        drawerVm.renameFolder(folder.id, name)
                        folderToRename = null
                    },
                    enabled = name.isNotBlank()
                ) { Text(stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                TextButton(onClick = { folderToRename = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 删除文件夹确认
    folderToDelete?.let { folder ->
        AlertDialog(
            onDismissRequest = { folderToDelete = null },
            title = { Text(stringResource(R.string.chat_page_delete_folder)) },
            text = { Text(stringResource(R.string.chat_page_delete_folder_confirm, folder.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (drawerVm.deleteFolder(folder.id)) {
                            folderToDelete = null
                            conversations.refresh()
                        } else {
                            toaster.show(context.getString(R.string.chat_page_delete_folder_generating), type = ToastType.Warning)
                        }
                    }
                ) { Text(stringResource(R.string.chat_page_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { folderToDelete = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 移动到助手 Bottom Sheet
    if (dialog == DrawerDialog.Assistant) {
        val bottomSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
        ModalBottomSheet(
            onDismissRequest = {
                dialog = null
                conversationToMove = null
            },
            sheetState = bottomSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .padding(AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.chat_page_move_to_assistant),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.padding(bottom = 4.dp)
                )

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val targets = settings.assistants.filter {
                        if (selecting) it.enabled && it.id != settings.assistantId
                        else it.enabled || it.id == conversationToMove?.assistantId
                    }
                    if (targets.isEmpty()) {
                        item { Text(stringResource(R.string.chat_batch_no_target), modifier = Modifier.padding(8.dp)) }
                    }
                    items(targets, key = { it.id }, contentType = { "assistant" }) { assistant ->
                        AssistantItem(
                            assistant = assistant,
                            isCurrentAssistant = assistant.id == conversationToMove?.assistantId,
                            onClick = {
                                if (selecting) {
                                    dialog = null
                                    targetAssistant = assistant
                                } else conversationToMove?.let { conversation ->
                                    vm.moveConversationToAssistant(conversation, assistant.id)
                                    scope.launch {
                                        bottomSheetState.hide()
                                        dialog = null
                                        conversationToMove = null
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectionHeader(
    selection: DrawerSelection,
    conversations: LazyPagingItems<ConversationListItem>,
) {
    val snapshot = conversations.itemSnapshotList.items
    val loaded = remember(snapshot, selection) {
        snapshot.mapNotNull { (it as? ConversationListItem.Item)?.conversation?.takeIf(selection::accepts) }
    }
    val allLoaded = selection.items.isNotEmpty() && loaded.all { it.id in selection.items }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.history_page_selected_count, selection.items.size),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall,
        )
        TextButton(
            onClick = {
                if (allLoaded) {
                    selection.items.clear()
                    selection.needsReview = false
                } else {
                    loaded.forEach { if (it.id !in selection.items) selection.items[it.id] = it }
                }
            },
            enabled = loaded.isNotEmpty() || allLoaded,
            modifier = Modifier.weight(1.2f).testTag("drawer_select_loaded"),
        ) {
            Text(
                text = stringResource(
                    if (allLoaded) R.string.media_creation_page_deselect_all else R.string.chat_batch_select_loaded,
                ),
                maxLines = 2,
                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 14.sp),
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = selection::clear,
            modifier = Modifier.size(40.dp).testTag("drawer_cancel_selection"),
        ) {
            Icon(HugeIcons.Cancel01, stringResource(R.string.media_creation_page_exit_selection))
        }
    }
    if (selection.needsReview) {
        Text(
            text = stringResource(R.string.chat_batch_review),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun BatchProgress(batch: DrawerBatchState) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(batch.action.label),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        Text("${batch.completed} / ${batch.total}", style = MaterialTheme.typography.labelLarge)
    }
    LinearProgressIndicator(
        progress = { batch.completed.toFloat() / batch.total },
        modifier = Modifier.fillMaxWidth().testTag("drawer_batch_progress"),
    )
}

@Composable
private fun BatchActions(enabled: Boolean, onAction: (DrawerDialog) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BatchButton(HugeIcons.Folder01, R.string.chat_page_move_to_folder, enabled) {
            onAction(DrawerDialog.Folder)
        }
        BatchButton(HugeIcons.Forward02, R.string.chat_page_move_to_assistant, enabled) {
            onAction(DrawerDialog.Assistant)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        BatchButton(HugeIcons.Refresh01, R.string.chat_page_regenerate_title, enabled) {
            onAction(DrawerDialog.Regenerate)
        }
        BatchButton(HugeIcons.Delete01, R.string.chat_page_delete, enabled) {
            onAction(DrawerDialog.Delete)
        }
    }
}

@Composable
private fun RowScope.BatchButton(
    icon: ImageVector,
    label: Int,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.medium,
        color = colors.surfaceContainerLow,
        contentColor = when {
            !enabled -> colors.onSurface.copy(alpha = 0.38f)
            label == R.string.chat_page_delete -> colors.error
            else -> colors.onSurface
        },
        modifier = Modifier.weight(1f).amoledOutline(MaterialTheme.shapes.medium),
    ) {
        Row(
            modifier = Modifier.heightIn(min = 44.dp).padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, modifier = Modifier.size(17.dp))
            Text(
                text = stringResource(label),
                style = MaterialTheme.typography.labelMedium.copy(lineHeight = 15.sp),
                maxLines = 2,
                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 13.sp),
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun FolderDestination(
    label: String,
    icon: ImageVector = HugeIcons.Folder01,
    current: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (current) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
        tonalElevation = if (current) 2.dp else 0.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(AppSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, null)
            Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun DrawerActions(navController: Navigator) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 搜索入口
        Surface(
            onClick = { navController.navigate(Screen.MessageSearch) },
            modifier = Modifier.weight(1f),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Search01,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.chat_page_search_chats),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 历史记录入口
        Surface(
            onClick = { navController.navigate(Screen.History) },
            modifier = Modifier.weight(1f),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.TransactionHistory,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.chat_page_history),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// 后台正在整理当前助手的记忆，点开是记忆页
@Composable
private fun MemoryDreamingEntry(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ContainedLoadingIndicator(modifier = Modifier.size(18.dp))
            Text(
                text = stringResource(R.string.memory_dreaming),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun DrawerAction(
    modifier: Modifier = Modifier,
    icon: @Composable () -> Unit,
    label: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    // AMOLED 强劲模式下按钮底色也是纯黑，靠细描边区分
    val strong = LocalAmoledStrong.current
    Surface(
        onClick = onClick,
        modifier = modifier.size(48.dp),
        color = if (strong) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.primaryContainer,
        shape = CircleShape,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = if (strong) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null,
    ) {
        Tooltip(
            tooltip = {
                label()
            }
        ) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Box(modifier = Modifier.size(20.dp)) {
                    icon()
                }
            }
        }
    }
}

@Composable
private fun FolderBar(
    folders: List<Folder>,
    selectedFolderId: Uuid?,
    onSelect: (Uuid?) -> Unit,
    onCreate: () -> Unit,
    onRename: (Folder) -> Unit,
    onDelete: (Folder) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item {
            FolderChip(
                label = stringResource(R.string.chat_page_folder_default),
                selected = selectedFolderId == null,
                onClick = { onSelect(null) },
                onLongClick = {},
            )
        }
        items(folders, key = { it.id }, contentType = { "folder_chip" }) { folder ->
            var menuExpanded by remember { mutableStateOf(false) }
            Box {
                FolderChip(
                    label = folder.name,
                    icon = HugeIcons.Folder01,
                    selected = selectedFolderId == folder.id,
                    onClick = { onSelect(folder.id) },
                    onLongClick = { menuExpanded = true },
                )
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_rename)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null) },
                        onClick = {
                            onRename(folder)
                            menuExpanded = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_delete)) },
                        leadingIcon = { Icon(HugeIcons.Delete01, null) },
                        onClick = {
                            onDelete(folder)
                            menuExpanded = false
                        }
                    )
                }
            }
        }
        item {
            FolderChip(
                label = stringResource(R.string.chat_page_folder_add),
                icon = HugeIcons.FolderAdd,
                selected = false,
                onClick = onCreate,
                onLongClick = {},
            )
        }
    }
}

@Composable
private fun ConversationSortButton(
    sortOrder: ConversationSortOrder,
    onSortOrderChange: (ConversationSortOrder) -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box {
        Surface(
            onClick = { menuExpanded = true },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Tooltip(
                tooltip = { Text(stringResource(R.string.chat_page_sort_conversations)) }
            ) {
                Icon(
                    imageVector = HugeIcons.Sorting01,
                    contentDescription = stringResource(R.string.chat_page_sort_conversations),
                    modifier = Modifier
                        .padding(8.dp)
                        .size(16.dp),
                )
            }
        }
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
        ) {
            ConversationSortOrder.entries.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (option) {
                                    ConversationSortOrder.UPDATE_TIME -> R.string.chat_page_sort_by_update_time
                                    ConversationSortOrder.CREATE_TIME -> R.string.chat_page_sort_by_create_time
                                }
                            )
                        )
                    },
                    trailingIcon = {
                        if (option == sortOrder) {
                            Icon(HugeIcons.Tick01, null, modifier = Modifier.size(18.dp))
                        }
                    },
                    onClick = {
                        menuExpanded = false
                        if (option != sortOrder) onSortOrderChange(option)
                    }
                )
            }
        }
    }
}

@Composable
private fun FolderChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    icon: ImageVector? = null,
) {
    // AMOLED 强劲模式下选中项不填色，改用主色描边和主色文字
    val strongSelected = selected && LocalAmoledStrong.current
    val containerColor = if (selected && !strongSelected) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    Surface(
        shape = CircleShape,
        color = containerColor,
        contentColor = if (strongSelected) MaterialTheme.colorScheme.primary else contentColorFor(containerColor),
        border = if (strongSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .clip(CircleShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(icon, null, modifier = Modifier.size(14.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AssistantItem(
    assistant: Assistant,
    isCurrentAssistant: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (isCurrentAssistant) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.surface
        },
        tonalElevation = if (isCurrentAssistant) 2.dp else 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            UIAvatar(
                name = assistant.name,
                value = assistant.avatar,
                onUpdate = {},
                modifier = Modifier.size(40.dp),
            )
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isCurrentAssistant) {
                    Text(
                        text = stringResource(R.string.assistant_page_current_assistant),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
