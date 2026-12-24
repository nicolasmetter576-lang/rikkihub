package me.rerere.rikkihub.ui.pages.search

import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.compose.foundation.layout.Row
import me.rerere.hugeicons.stroke.Sorting01
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import me.rerere.rikkihub.ui.components.ui.RadioButton
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.fts.MessageSearchResult
import me.rerere.rikkihub.data.db.fts.MessageSearchSort
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.ui.pages.chat.ReplyResult
import me.rerere.rikkihub.utils.navigateToChatPage
import me.rerere.rikkihub.utils.plus
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.AppSpacing

@Composable
fun SearchPage(vm: SearchVM = koinViewModel()) {
    Scaffold(
        topBar = {
            AppTopBar(
                navigationIcon = { BackButton() },
                title = { Text(stringResource(R.string.search_page_title)) },
                actions = {
                    SearchActions(vm)
                },
            )
        },
        containerColor = LocalFinishes.current.linen,
    ) { contentPadding ->
        MessageSearchContent(vm, Modifier.padding(contentPadding))
    }
}

@Composable
private fun SearchActions(vm: SearchVM) {
    var showRebuildDialog by remember { mutableStateOf(false) }

    if (showRebuildDialog) {
        AlertDialog(
            onDismissRequest = { showRebuildDialog = false },
            title = { Text(stringResource(R.string.search_page_rebuild_index)) },
            text = { Text(stringResource(R.string.search_page_rebuild_index_desc)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRebuildDialog = false
                        vm.rebuildIndex()
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRebuildDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    SortMenuButton(
        current = vm.sortOrder,
        onSortChange = { vm.onSortChange(it) },
    )
    IconButton(
        onClick = { showRebuildDialog = true },
        enabled = !vm.isRebuilding,
    ) {
        Icon(
            HugeIcons.Refresh01,
            contentDescription = stringResource(R.string.search_page_rebuild_button)
        )
    }
}

@Composable
internal fun MessageSearchContent(
    vm: SearchVM,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
) {
    val navController = LocalNavController.current
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (vm.searchQuery.isBlank()) focusRequester.requestFocus()
    }

    Column(modifier.fillMaxSize()) {
        OutlinedTextField(
            value = vm.searchQuery,
            onValueChange = { vm.onQueryChange(it) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (onClose == null) 16.dp else 4.dp, vertical = 8.dp)
                .focusRequester(focusRequester),
            placeholder = { Text(stringResource(R.string.search_page_placeholder), maxLines = 1) },
            trailingIcon = onClose?.let { close ->
                {
                    Row {
                        SearchActions(vm)
                        IconButton(onClick = close) {
                            Icon(HugeIcons.Cancel01, stringResource(R.string.cancel))
                        }
                    }
                }
            },
            shape = MaterialTheme.shapes.small,
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = { vm.search() }
            ),
        )

        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp),
        ) {
            MessageSearchScope.entries.forEachIndexed { index, scope ->
                SegmentedButton(
                    selected = vm.searchScope == scope,
                    onClick = { vm.onScopeChange(scope) },
                    shape = segmentShape(
                        index = index,
                        count = MessageSearchScope.entries.size,
                    ),
                ) {
                    Text(
                        stringResource(
                            when (scope) {
                                MessageSearchScope.CURRENT_ASSISTANT -> R.string.search_page_scope_current_assistant
                                MessageSearchScope.ALL_ASSISTANTS -> R.string.search_page_scope_all_assistants
                            }
                        )
                    )
                }
            }
        }

        if (vm.rebuildFailed) {
            Text(
                text = stringResource(R.string.search_page_rebuild_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 4.dp),
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            if (vm.isLoading || vm.isRebuilding) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            when {
                vm.isRebuilding -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        val (current, total) = vm.rebuildProgress
                        Text(
                            text = if (total > 0) stringResource(
                                R.string.search_page_rebuilding,
                                current,
                                total
                            ) else stringResource(R.string.search_page_rebuilding_simple),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                vm.searchQuery.isBlank() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.search_page_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                vm.searchFailed -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(stringResource(R.string.search_page_query_failed))
                        TextButton(onClick = vm::search) {
                            Text(stringResource(R.string.chat_page_voice_retry))
                        }
                    }
                }

                vm.results.isEmpty() && !vm.isLoading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.search_page_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        contentPadding = PaddingValues(horizontal = AppSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(
                            items = vm.results,
                            // 同一节点的多个重新生成分支会分别命中
                            key = { "${it.conversationId}:${it.nodeId}:${it.messageId}" },
                        ) { result ->
                            val chat = Uuid.parse(result.conversationId)
                            val node = Uuid.parse(result.nodeId)
                            ReplyResult(chat, node, Uuid.parseOrNull(result.messageId), open = { selected ->
                                if (navController.tablet?.enabled == true) {
                                    navController.result(chat, node, selected?.toString())
                                } else {
                                    onClose?.invoke()
                                    navigateToChatPage(navController, chatId = chat, nodeId = node)
                                }
                            }) { select -> SearchResultItem(result, select) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SortMenuButton(
    current: MessageSearchSort,
    onSortChange: (MessageSearchSort) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                HugeIcons.Sorting01,
                contentDescription = stringResource(R.string.search_page_sort)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            MessageSearchSort.entries.forEach { sort ->
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                when (sort) {
                                    MessageSearchSort.RELEVANCE -> R.string.search_page_sort_relevance
                                    MessageSearchSort.NEWEST_FIRST -> R.string.search_page_sort_newest
                                    MessageSearchSort.OLDEST_FIRST -> R.string.search_page_sort_oldest
                                }
                            )
                        )
                    },
                    leadingIcon = {
                        RadioButton(
                            selected = sort == current,
                            onClick = null,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSortChange(sort)
                    },
                )
            }
        }
    }
}

@Composable
private fun SearchResultItem(
    result: MessageSearchResult,
    onClick: () -> Unit,
) {
    val highlightColor = MaterialTheme.colorScheme.tertiaryContainer
    val untitled = stringResource(R.string.search_page_untitled)
    val snippetText = remember(result.snippet, highlightColor) {
        buildAnnotatedString {
            val snippet = result.snippet
            var index = 0
            while (index < snippet.length) {
                val start = snippet.indexOf('[', index)
                if (start == -1) {
                    append(snippet.substring(index))
                    break
                }
                if (start > index) {
                    append(snippet.substring(index, start))
                }
                val end = snippet.indexOf(']', start + 1)
                if (end == -1) {
                    append(snippet.substring(start))
                    break
                }
                val matched = snippet.substring(start + 1, end)
                withStyle(SpanStyle(background = highlightColor)) {
                    append(matched)
                }
                index = end + 1
            }
        }
    }
    val formattedTime = remember(result.updateAt) {
        result.updateAt.toLocalDateTime()
    }

    Surface(
        onClick = onClick,
        color = CustomColors.listItemColors.containerColor,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = result.title.ifBlank { untitled },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = snippetText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = formattedTime,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
