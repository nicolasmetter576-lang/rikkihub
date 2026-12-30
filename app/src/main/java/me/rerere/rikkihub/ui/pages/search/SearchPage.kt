package me.rerere.rikkihub.ui.pages.search

import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MoreVertical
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

internal fun resolveSearchMatchText(result: MessageSearchResult, fallbackQuery: String): String {
    if (result.matchText.isNotBlank()) return result.matchText
    val start = result.snippet.indexOf('[')
    if (start >= 0) {
        val end = result.snippet.indexOf(']', start + 1)
        if (end > start + 1) {
            val highlighted = result.snippet.substring(start + 1, end)
            if (highlighted.isNotBlank()) return highlighted
        }
    }
    return fallbackQuery.trim()
}

@Composable
fun SearchPage(vm: SearchVM = koinViewModel()) {
    val navController = LocalNavController.current
    var appliedImDefaultScope by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!appliedImDefaultScope && navController.isImMode) {
            appliedImDefaultScope = true
            vm.onScopeChange(MessageSearchScope.ALL_ASSISTANTS)
        }
    }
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
    val rebuild by vm.indexRebuild.collectAsStateWithLifecycle()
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
    Box {
        var expanded by remember { mutableStateOf(false) }
        IconButton(onClick = { expanded = true }) {
            Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.more_options))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.search_page_rebuild_button)) },
                enabled = !rebuild.running,
                onClick = {
                    expanded = false
                    showRebuildDialog = true
                },
            )
        }
    }
}

@Composable
internal fun MessageSearchContent(
    vm: SearchVM,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
) {
    val navController = LocalNavController.current
    val rebuild by vm.indexRebuild.collectAsStateWithLifecycle()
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

        if (rebuild.running) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AppSpacing.sm, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (rebuild.total > 0) stringResource(
                        R.string.search_page_rebuilding,
                        rebuild.current,
                        rebuild.total,
                    ) else stringResource(R.string.search_page_rebuilding_simple),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (rebuild.total > 0) {
                    LinearProgressIndicator(
                        progress = { (rebuild.current.toFloat() / rebuild.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (rebuild.skipped > 0) {
                    Text(
                        text = stringResource(R.string.search_page_rebuild_skipped, rebuild.skipped),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        } else {
            val incomplete = rebuild.incomplete || vm.rebuildFailed
            val statusText = when {
                incomplete && rebuild.skipped > 0 ->
                    stringResource(R.string.search_page_rebuild_incomplete_skipped, rebuild.skipped)
                rebuild.skipped > 0 ->
                    stringResource(R.string.search_page_rebuild_skipped, rebuild.skipped)
                incomplete ->
                    stringResource(R.string.search_page_rebuild_failed)
                else -> null
            }
            if (statusText != null) {
                Text(
                    text = statusText,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 4.dp),
                )
            }
        }

        Box(modifier = Modifier.weight(1f)) {
            if (vm.isLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            when {
                vm.searchQuery.isBlank() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.search_page_hint),
                            modifier = Modifier.padding(horizontal = 24.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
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

                vm.results.isEmpty() && !vm.isLoading && vm.hasSearched -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.search_page_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = stringResource(R.string.search_page_no_results_scope),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = 4.dp),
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
                            val matchText = resolveSearchMatchText(result, vm.searchQuery)
                            ReplyResult(chat, node, Uuid.parseOrNull(result.messageId), open = { selected ->
                                if (navController.tablet?.enabled == true) {
                                    navController.result(
                                        id = chat,
                                        node = node,
                                        message = selected?.toString(),
                                        matchText = matchText,
                                        matchOffset = result.matchOffset,
                                    )
                                } else {
                                    onClose?.invoke()
                                    navigateToChatPage(
                                        navController,
                                        chatId = chat,
                                        nodeId = node,
                                        messageId = selected,
                                        matchText = matchText,
                                        matchOffset = result.matchOffset,
                                    )
                                }
                            }) { select -> SearchResultItem(result, select) }
                        }
                        if (vm.hasMore) {
                            item(key = "load_more") {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    when {
                                        vm.loadMoreFailed -> {
                                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                                Text(
                                                    text = stringResource(R.string.search_page_query_failed),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.error,
                                                )
                                                TextButton(onClick = vm::loadMore) {
                                                    Text(stringResource(R.string.chat_page_voice_retry))
                                                }
                                            }
                                        }

                                        vm.isLoadingMore -> {
                                            CircularProgressIndicator(
                                                modifier = Modifier
                                                    .padding(vertical = 8.dp)
                                                    .size(20.dp),
                                                strokeWidth = 2.dp,
                                            )
                                        }

                                        else -> {
                                            TextButton(
                                                onClick = vm::loadMore,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(stringResource(R.string.search_page_load_more, vm.results.size))
                                            }
                                        }
                                    }
                                }
                            }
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
