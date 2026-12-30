package me.rerere.rikkihub.ui.pages.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Edit03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.ui.components.ui.UIAvatar
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.utils.plus
import kotlin.uuid.Uuid

@Composable
internal fun HomeAssistantsTab(
    settings: Settings,
    selectedTagIds: Set<Uuid>,
    onSelectedTagsChange: (Set<Uuid>) -> Unit,
    gridState: LazyGridState,
    contentPadding: PaddingValues,
    onStartChat: (Assistant) -> Unit,
    onEdit: (Assistant) -> Unit,
    onCreateAssistant: () -> Unit,
) {
    LaunchedEffect(settings.assistantTags) {
        val validIds = settings.assistantTags.mapTo(HashSet()) { it.id }
        if (selectedTagIds.any { it !in validIds }) {
            onSelectedTagsChange(selectedTagIds.intersect(validIds))
        }
    }

    val assistants = remember(settings.assistants, selectedTagIds) {
        settings.assistants.filterEnabledByTags(selectedTagIds)
    }

    LazyVerticalGrid(
        state = gridState,
        columns = GridCells.Adaptive(minSize = 152.dp),
        modifier = Modifier
            .fillMaxSize()
            .testTag("home_assistants_grid"),
        contentPadding = contentPadding + PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (settings.assistantTags.isNotEmpty()) {
            item(key = "tags", span = { GridItemSpan(maxLineSpan) }, contentType = "tags") {
                HomeAssistantTagFilter(
                    settings = settings,
                    selectedTagIds = selectedTagIds,
                    onChange = onSelectedTagsChange,
                    contentPadding = PaddingValues(bottom = 4.dp),
                )
            }
        }

        items(assistants, key = { it.id.toString() }, contentType = { "assistant" }) { assistant ->
            HomeAssistantCard(
                assistant = assistant,
                settings = settings,
                onClick = { onStartChat(assistant) },
                onEdit = { onEdit(assistant) },
            )
        }

        item(key = "create_assistant", span = { GridItemSpan(maxLineSpan) }, contentType = "create") {
            val face = LocalFinishes.current
            Surface(
                onClick = onCreateAssistant,
                shape = MaterialTheme.shapes.medium,
                color = Color.Transparent,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp)
                    .finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)
                    .amoledOutline(MaterialTheme.shapes.medium),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                ) {
                    Icon(
                        HugeIcons.Add01,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = stringResource(R.string.assistant_page_add),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeAssistantCard(
    assistant: Assistant,
    settings: Settings,
    onClick: () -> Unit,
    onEdit: () -> Unit,
) {
    val name = assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) }
    val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
    val subtitle = assistant.cardNote.takeIf { it.isNotBlank() } ?: model?.displayName
    val face = LocalFinishes.current

    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = Color.Transparent,
        modifier = Modifier
            .fillMaxWidth()
            .finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)
            .amoledOutline(MaterialTheme.shapes.medium),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            UIAvatar(
                name = name,
                value = assistant.avatar,
                size = 36.dp,
                onClick = onClick,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(
                onClick = onEdit,
                modifier = Modifier.size(30.dp),
            ) {
                Icon(
                    HugeIcons.Edit03,
                    contentDescription = stringResource(R.string.assistant_page_title),
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
