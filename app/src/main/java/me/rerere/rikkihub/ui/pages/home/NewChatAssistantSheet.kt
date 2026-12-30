package me.rerere.rikkihub.ui.pages.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import kotlin.uuid.Uuid

internal fun List<Assistant>.filterEnabledByTags(tagIds: Set<Uuid>): List<Assistant> =
    filter { assistant ->
        assistant.enabled && (tagIds.isEmpty() || assistant.tags.any { it in tagIds })
    }

@Composable
internal fun HomeAssistantTagFilter(
    settings: Settings,
    selectedTagIds: Set<Uuid>,
    onChange: (Set<Uuid>) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp),
) {
    if (settings.assistantTags.isEmpty()) return
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        LazyRow(
            modifier = modifier.fillMaxWidth(),
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(settings.assistantTags, key = { it.id.toString() }) { tag ->
                val selected = tag.id in selectedTagIds
                val strongSelected = selected && LocalAmoledStrong.current
                val containerColor = if (selected && !strongSelected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerLow
                }
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = containerColor,
                    contentColor = if (strongSelected) MaterialTheme.colorScheme.primary else contentColorFor(containerColor),
                    border = if (strongSelected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .clickable {
                            onChange(if (selected) selectedTagIds - tag.id else selectedTagIds + tag.id)
                        },
                ) {
                    Text(
                        text = tag.name,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun NewChatAssistantSheet(
    settings: Settings,
    onSelect: (Assistant) -> Unit,
    onManageAssistants: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    var selectedTagIds by remember { mutableStateOf(emptySet<Uuid>()) }
    val validTagIds = remember(settings.assistantTags) { settings.assistantTags.mapTo(HashSet()) { it.id } }
    val activeTagIds = remember(selectedTagIds, validTagIds) { selectedTagIds.intersect(validTagIds) }
    val assistants = remember(settings.assistants, settings.assistantId, activeTagIds) {
        val (current, others) = settings.assistants
            .filterEnabledByTags(activeTagIds)
            .partition { it.id == settings.assistantId }
        current + others
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 460.dp)
                .padding(bottom = AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.home_page_choose_assistant),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        scope.launch { sheetState.hide() }.invokeOnCompletion {
                            onDismiss()
                            onManageAssistants()
                        }
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        HugeIcons.Settings03,
                        contentDescription = stringResource(R.string.assistant_page_title),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (settings.assistantTags.isNotEmpty()) {
                HomeAssistantTagFilter(
                    settings = settings,
                    selectedTagIds = activeTagIds,
                    onChange = { selectedTagIds = it },
                )
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(assistants, key = { it.id.toString() }) { assistant ->
                    val current = assistant.id == settings.assistantId
                    val name = assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) }
                    val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
                    Surface(
                        onClick = {
                            scope.launch { sheetState.hide() }.invokeOnCompletion { onSelect(assistant) }
                        },
                        shape = MaterialTheme.shapes.medium,
                        color = if (current) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLow
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            UIAvatar(
                                name = name,
                                value = assistant.avatar,
                                size = 36.dp,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (model != null) {
                                    Text(
                                        text = model.displayName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (current) {
                                Icon(
                                    HugeIcons.Tick01,
                                    contentDescription = stringResource(R.string.assistant_page_current_assistant),
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
