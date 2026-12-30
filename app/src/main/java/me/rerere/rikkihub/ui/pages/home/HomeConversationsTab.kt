package me.rerere.rikkihub.ui.pages.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemContentType
import androidx.paging.compose.itemKey
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.MaskTheater01
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.ConversationSortOrder
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.CharacterSummary
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.BackupReminderCard
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.pages.character.CharacterAvatar
import me.rerere.rikkihub.ui.pages.chat.ChatDraftStore
import me.rerere.rikkihub.ui.pages.chat.ConversationListItem
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.utils.toLocalString
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.uuid.Uuid

@Composable
internal fun HomeConversationsTab(
    conversations: LazyPagingItems<ConversationListItem>,
    previews: Map<Uuid, String>,
    generatingIds: Set<Uuid>,
    deletingIds: Set<Uuid>,
    unsentDrafts: List<ChatDraftStore.UnsentDraft>,
    favouriteCharacters: List<CharacterSummary>,
    memoryDreamingAssistantId: Uuid?,
    searchQuery: String,
    selectedId: Uuid?,
    settings: Settings,
    listState: LazyListState,
    contentPadding: PaddingValues,
    onOpenBackup: () -> Unit,
    onOpenMemoryDreaming: (Uuid) -> Unit,
    onOpenCharacterPicker: () -> Unit,
    onStartCharacterChat: (CharacterSummary) -> Unit,
    onOpenDraft: (ChatDraftStore.UnsentDraft) -> Unit,
    onDiscardDraft: (ChatDraftStore.UnsentDraft) -> Unit,
    onOpenMessageSearch: () -> Unit,
    onNewChat: () -> Unit,
    onClick: (Conversation) -> Unit,
    onTogglePinned: (Conversation) -> Unit,
    onRegenerateTitle: (Conversation) -> Unit,
    onDelete: (Conversation) -> Unit,
    onVisibleConversationsChanged: (List<Conversation>) -> Unit,
) {
    val snapshotItems = conversations.itemSnapshotList.items
    val persistedIds = remember(snapshotItems) {
        snapshotItems.mapNotNullTo(HashSet()) { (it as? ConversationListItem.Item)?.conversation?.id }
    }
    val visibleUnsent = remember(unsentDrafts, persistedIds, searchQuery, settings.assistants) {
        val trimmed = searchQuery.trim()
        unsentDrafts.filter { draft ->
            if (draft.owner.id in persistedIds) return@filter false
            if (trimmed.isEmpty()) return@filter true
            val assistantName = settings.getAssistantById(draft.owner.assistant)?.name.orEmpty()
            draft.summary.contains(trimmed, ignoreCase = true) ||
                assistantName.contains(trimmed, ignoreCase = true)
        }
    }

    // 仅追踪当前可见会话 ID，按需合批读取预览（由 snapshotFlow 内响应 itemSnapshotList 变化，不重启协程）
    LaunchedEffect(listState, conversations) {
        snapshotFlow {
            val visibleKeys = listState.layoutInfo.visibleItemsInfo.mapTo(HashSet()) { it.key }
            conversations.itemSnapshotList.items.mapNotNull { entry ->
                val conv = (entry as? ConversationListItem.Item)?.conversation ?: return@mapNotNull null
                if (conv.id.toString() in visibleKeys) conv else null
            }
        }
            .distinctUntilChanged()
            .collectLatest { visible ->
                onVisibleConversationsChanged(visible)
            }
    }

    val refreshError = conversations.loadState.refresh as? LoadState.Error
    val appendError = conversations.loadState.append as? LoadState.Error
    val showEmpty = conversations.itemCount == 0 &&
        visibleUnsent.isEmpty() &&
        conversations.loadState.refresh is LoadState.NotLoading

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .testTag("home_conversations_list"),
        contentPadding = contentPadding,
    ) {
        item(key = "home_backup_reminder", contentType = "banner") {
            Box(modifier = Modifier.padding(horizontal = 10.dp)) {
                BackupReminderCard(settings = settings, onClick = onOpenBackup)
            }
        }

        if (memoryDreamingAssistantId != null) {
            item(key = "home_memory_dreaming", contentType = "banner") {
                HomeMemoryDreamingRow(
                    onClick = { onOpenMemoryDreaming(memoryDreamingAssistantId) },
                )
            }
        }

        if (favouriteCharacters.isNotEmpty() && searchQuery.isBlank()) {
            item(key = "home_favourite_characters", contentType = "characters") {
                HomeFavouriteCharactersBar(
                    favourites = favouriteCharacters,
                    onStartChat = onStartCharacterChat,
                    onOpenPicker = onOpenCharacterPicker,
                )
            }
        }

        if (searchQuery.isNotBlank()) {
            item(key = "home_full_text_search", contentType = "search_jump") {
                Surface(
                    onClick = onOpenMessageSearch,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            HugeIcons.Search01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = stringResource(R.string.home_search_all_messages),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (visibleUnsent.isNotEmpty()) {
            item(key = "home_unsent_header", contentType = "header") {
                HomeGroupHeader(
                    label = stringResource(R.string.ctx_draft),
                    first = true,
                )
            }
            items(
                items = visibleUnsent,
                key = { "unsent_${it.owner.id}" },
                contentType = { "unsent" },
            ) { draft ->
                HomeUnsentDraftRow(
                    draft = draft,
                    settings = settings,
                    selected = draft.owner.id == selectedId,
                    onOpen = { onOpenDraft(draft) },
                    onDiscard = { onDiscardDraft(draft) },
                )
            }
        }

        if (refreshError != null) {
            item(key = "home_refresh_error", contentType = "error") {
                HomeLoadErrorBanner(
                    message = refreshError.error.localizedMessage ?: stringResource(R.string.home_load_failed),
                    onRetry = { conversations.retry() },
                )
            }
        }

        if (showEmpty) {
            item(key = "home_empty", contentType = "empty") {
                HomeEmptyConversations(
                    searching = searchQuery.isNotBlank(),
                    onNewChat = onNewChat,
                    onOpenMessageSearch = onOpenMessageSearch,
                )
            }
        } else {
            items(
                count = conversations.itemCount,
                key = conversations.itemKey { item ->
                    when (item) {
                        is ConversationListItem.DateHeader -> "date_${item.sortOrder}_${item.date}"
                        is ConversationListItem.PinnedHeader -> "pinned_header"
                        is ConversationListItem.Item -> item.conversation.id.toString()
                    }
                },
                contentType = conversations.itemContentType { it::class },
            ) { index ->
                when (val item = conversations[index]) {
                    is ConversationListItem.PinnedHeader -> HomeGroupHeader(
                        label = stringResource(R.string.pinned_chats),
                        icon = HugeIcons.Pin,
                        first = index == 0 && visibleUnsent.isEmpty(),
                    )

                    is ConversationListItem.DateHeader -> HomeGroupHeader(
                        label = item.label,
                        first = index == 0 && visibleUnsent.isEmpty(),
                    )

                    is ConversationListItem.Item -> {
                        val conv = item.conversation
                        HomeConversationRow(
                            conversation = conv,
                            preview = previews[conv.id].orEmpty(),
                            settings = settings,
                            generating = conv.id in generatingIds,
                            deleting = conv.id in deletingIds,
                            selected = conv.id == selectedId,
                            onClick = { onClick(conv) },
                            onTogglePinned = { onTogglePinned(conv) },
                            onRegenerateTitle = { onRegenerateTitle(conv) },
                            onDelete = { onDelete(conv) },
                        )
                    }

                    null -> Unit
                }
            }
        }

        if (appendError != null) {
            item(key = "home_append_error", contentType = "error") {
                HomeLoadErrorBanner(
                    message = appendError.error.localizedMessage ?: stringResource(R.string.home_load_failed),
                    onRetry = { conversations.retry() },
                )
            }
        }
    }
}

@Composable
private fun HomeMemoryDreamingRow(onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ContainedLoadingIndicator(modifier = Modifier.size(16.dp))
            Text(
                text = stringResource(R.string.memory_dreaming),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HomeFavouriteCharactersBar(
    favourites: List<CharacterSummary>,
    onStartChat: (CharacterSummary) -> Unit,
    onOpenPicker: () -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(favourites, key = { it.id.toString() }) { character ->
            Surface(
                onClick = { onStartChat(character) },
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CharacterAvatar(character, size = 24.dp)
                    Text(
                        text = character.name.ifBlank { "?" },
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        item(key = "all_characters") {
            Surface(
                onClick = onOpenPicker,
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(HugeIcons.MaskTheater01, contentDescription = null, modifier = Modifier.size(14.dp))
                    Text(
                        text = stringResource(R.string.character_page_title),
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeUnsentDraftRow(
    draft: ChatDraftStore.UnsentDraft,
    settings: Settings,
    selected: Boolean,
    onOpen: () -> Unit,
    onDiscard: () -> Unit,
) {
    val assistant = settings.getAssistantById(draft.owner.assistant)
    val assistantName = assistant?.name?.ifBlank { stringResource(assistantNameFallback(assistant.id)) }
        ?: stringResource(R.string.home_deleted_assistant)
    val preview = draft.summary.ifBlank {
        if (draft.hasAttachments) "[${stringResource(R.string.upload_file)}]"
        else stringResource(R.string.favorite_page_untitled_conversation)
    }
    val strongSelected = selected && LocalAmoledStrong.current
    val containerColor = when {
        selected && !strongSelected -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.7f)
    }

    Surface(
        onClick = onOpen,
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        border = if (strongSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            UIAvatar(
                name = assistantName,
                value = assistant?.avatar ?: Avatar.Dummy,
                size = 36.dp,
                onClick = onOpen,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.ctx_draft),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = assistantName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onDiscard,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.chat_delete_draft),
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun HomeGroupHeader(
    label: String,
    first: Boolean,
    icon: ImageVector? = null,
) {
    Row(
        modifier = Modifier.padding(
            start = 12.dp,
            end = 12.dp,
            top = if (first) 4.dp else 10.dp,
            bottom = 2.dp,
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HomeConversationRow(
    conversation: Conversation,
    preview: String,
    settings: Settings,
    generating: Boolean,
    deleting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onTogglePinned: () -> Unit,
    onRegenerateTitle: () -> Unit,
    onDelete: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }
    val assistant = settings.getAssistantById(conversation.assistantId)
    val assistantName = assistant?.name?.ifBlank { stringResource(assistantNameFallback(assistant.id)) }
        ?: stringResource(R.string.home_deleted_assistant)
    val strongSelected = selected && LocalAmoledStrong.current
    val backgroundColor = when {
        selected && !strongSelected -> MaterialTheme.colorScheme.secondaryContainer
        else -> Color.Transparent
    }
    val timeText = remember(
        conversation.createAt,
        conversation.updateAt,
        conversation.isPinned,
        settings.displaySetting.conversationSortOrder,
    ) {
        when (settings.displaySetting.conversationSortOrder) {
            ConversationSortOrder.CREATE_TIME -> conversation.createAt
            ConversationSortOrder.UPDATE_TIME -> conversation.updateAt
        }.toHomeConversationTime(conversation.isPinned)
    }
    val nameColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)
    val generatingColor = MaterialTheme.colorScheme.primary
    val replyingText = stringResource(R.string.home_page_replying)
    val subtitle = remember(assistantName, preview, generating, replyingText, nameColor, generatingColor) {
        buildAnnotatedString {
            val detail = if (generating) replyingText else preview
            if (detail.isEmpty()) {
                append(assistantName)
                return@buildAnnotatedString
            }
            withStyle(SpanStyle(color = nameColor, fontWeight = FontWeight.Medium)) {
                append(assistantName)
                append(": ")
            }
            if (generating) {
                withStyle(SpanStyle(color = generatingColor)) { append(detail) }
            } else {
                append(detail)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = backgroundColor,
            border = if (strongSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .combinedClickable(
                    enabled = !deleting,
                    onClick = onClick,
                    onLongClick = { showMenu = true },
                ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                UIAvatar(
                    name = assistantName,
                    value = assistant?.avatar ?: Avatar.Dummy,
                    loading = generating,
                    size = 40.dp,
                    onClick = if (!deleting) onClick else null,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_message) },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = if (generating) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (conversation.isPinned) {
                            Icon(
                                HugeIcons.Pin,
                                contentDescription = null,
                                modifier = Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = timeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        DropdownMenu(
            expanded = showMenu,
            onDismissRequest = { showMenu = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(if (conversation.isPinned) R.string.unpin_chat else R.string.pin_chat)) },
                leadingIcon = { Icon(if (conversation.isPinned) HugeIcons.PinOff else HugeIcons.Pin, null) },
                onClick = {
                    showMenu = false
                    onTogglePinned()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_page_regenerate_title)) },
                leadingIcon = { Icon(HugeIcons.Refresh01, null) },
                onClick = {
                    showMenu = false
                    onRegenerateTitle()
                },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = {
                    Text(
                        text = stringResource(R.string.chat_page_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                leadingIcon = {
                    Icon(HugeIcons.Delete01, null, tint = MaterialTheme.colorScheme.error)
                },
                enabled = !deleting,
                onClick = {
                    showMenu = false
                    onDelete()
                },
            )
        }
    }
}

@Composable
private fun HomeLoadErrorBanner(
    message: String,
    onRetry: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.backup_page_remote_retry))
            }
        }
    }
}

@Composable
private fun HomeEmptyConversations(
    searching: Boolean,
    onNewChat: () -> Unit,
    onOpenMessageSearch: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.medium),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (searching) HugeIcons.Search01 else HugeIcons.Message02,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            text = stringResource(
                if (searching) R.string.home_search_no_chats else R.string.chat_page_no_conversations,
            ),
            style = MaterialTheme.typography.titleSmall,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(
                if (searching) R.string.home_search_no_chats_hint else R.string.home_page_empty_hint,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.width(4.dp))
        TextButton(onClick = if (searching) onOpenMessageSearch else onNewChat) {
            Text(
                stringResource(
                    if (searching) R.string.home_search_all_messages else R.string.chat_page_new_chat,
                ),
            )
        }
    }
}

private fun Instant.toHomeConversationTime(pinned: Boolean): String {
    val dateTime = atZone(ZoneId.systemDefault())
    val date = dateTime.toLocalDate()
    val today = LocalDate.now()
    return if (pinned && date != today) {
        date.toLocalString(includeYear = date.year != today.year)
    } else {
        DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(Locale.getDefault()).format(dateTime)
    }
}
