package me.rerere.rikkihub.ui.pages.favorite

import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.IconButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.CircularProgressIndicator
import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.ReplyResult
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import me.rerere.rikkihub.utils.toLocalDateTime
import org.koin.androidx.compose.koinViewModel
import java.time.Instant

@Composable
fun FavoritePage(vm: FavoriteVM = koinViewModel()) {
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val allFavorites by vm.nodeFavorites.collectAsStateWithLifecycle()
    var search by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(enabled = search != null) { search = null }
    val query = search.orEmpty().trim()
    val previewMatches = remember(allFavorites, query) {
        if (query.isEmpty()) emptySet<String>() else allFavorites.filter {
            it.conversationTitle.contains(query, ignoreCase = true) || it.preview.contains(query, ignoreCase = true)
        }.mapTo(hashSetOf()) { it.id }
    }
    var excerpts by remember(allFavorites, query) { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffect(allFavorites, query) {
        if (query.isNotEmpty()) {
            delay(180)
            excerpts = vm.matchingExcerpts(allFavorites.filterNot { it.id in previewMatches }, query)
        }
    }
    val favorites = remember(allFavorites, query, excerpts) {
        if (query.isEmpty()) allFavorites else allFavorites.mapNotNull { item ->
            if (item.id in previewMatches) item else excerpts?.get(item.id)?.let { item.copy(preview = it) }
        }
    }
    val favoriteRemovedText = stringResource(R.string.favorite_page_removed)
    val undoText = stringResource(R.string.history_page_undo)
    val operationFailedText = stringResource(R.string.error_title_operation)
    val toaster = LocalToaster.current

    Scaffold(
        topBar = {
            AppTopBar(
                expandedHeight = AppTopBarHeight,
                navigationIcon = {
                    BackButton {
                        if (search != null) search = null else navController.popBackStack()
                    }
                },
                title = {
                    if (search == null) {
                        Text(stringResource(R.string.favorite_page_title))
                    } else {
                        val focus = remember { FocusRequester() }
                        LaunchedEffect(Unit) { focus.requestFocus() }
                        val colors = MaterialTheme.colorScheme
                        BasicTextField(
                            value = search.orEmpty(),
                            onValueChange = { search = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().focusRequester(focus)
                                .background(colors.surfaceContainerHighest, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            decorationBox = { field ->
                                Box {
                                    if (search.isNullOrEmpty()) Text(
                                        stringResource(R.string.history_page_search),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurfaceVariant,
                                    )
                                    field()
                                }
                            },
                        )
                    }
                },
                actions = {
                    if (search == null) {
                        IconButton(onClick = { search = "" }) {
                            Icon(HugeIcons.Search01, stringResource(R.string.history_page_search))
                        }
                    } else if (!search.isNullOrEmpty()) {
                        IconButton(onClick = { search = "" }) {
                            Icon(HugeIcons.Cancel01, stringResource(R.string.setting_page_search_clear))
                        }
                    }
                },
            )
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState)
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        if (favorites.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) {
                if (query.isNotEmpty() && excerpts == null) {
                    CircularProgressIndicator()
                } else {
                    Text(
                        text = stringResource(
                            if (query.isEmpty()) R.string.favorite_page_no_favorites else R.string.search_page_no_results
                        ),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                    )
                }
            }
            return@Scaffold
        }

        LazyColumn(
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(favorites, key = { it.id }) { item ->
                ReplyResult(item.conversationId, item.nodeId, message = null, open = { selected ->
                    navController.result(item.conversationId, item.nodeId, selected?.toString())
                }) { select ->
                    SwipeableFavoriteCard(
                        item = item,
                        onClick = select,
                        onDelete = {
                            // Keep the operation alive when the deleted row leaves composition.
                            scope.launch {
                                try {
                                    deleteFavoriteWithUndo(
                                        load = { vm.getEntityByRefKey(item.refKey) },
                                        remove = { vm.removeFavorite(item.refKey) },
                                        offerUndo = {
                                            snackbarHostState.showSnackbar(
                                                message = favoriteRemovedText,
                                                actionLabel = undoText,
                                                withDismissAction = true,
                                            ) == SnackbarResult.ActionPerformed
                                        },
                                        restore = vm::restoreFavorite,
                                    )
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    toaster.show(
                                        error.message?.let { "$operationFailedText: $it" } ?: operationFailedText,
                                        type = ToastType.Error,
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .animateItem(),
                    )
                }
            }
        }
    }
}

@Composable
private fun SwipeableFavoriteCard(
    item: NodeFavoriteListItem,
    onClick: () -> Unit,
    onDelete: () -> Job,
    modifier: Modifier = Modifier,
) {
    val dismissState = rememberSwipeToDismissBoxState(
        initialValue = SwipeToDismissBoxValue.Settled,
    )

    LaunchedEffect(dismissState.settledValue) {
        if (shouldDeleteSettledFavorite(dismissState.settledValue)) {
            // join only observes the page-owned job: row disposal must not cancel Undo.
            onDelete().join()
            // If deletion failed or a fast Undo kept this row mounted, allow another swipe.
            // Reset AFTER deletion, not before it (the old upstream cancellation window).
            dismissState.reset()
        }
    }

    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        MaterialTheme.colorScheme.errorContainer,
                        RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    imageVector = HugeIcons.Delete01,
                    contentDescription = stringResource(R.string.chat_message_remove_favorite),
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        },
        enableDismissFromStartToEnd = false,
        modifier = modifier,
    ) {
        FavoriteCard(
            item = item,
            onClick = onClick,
        )
    }
}

@Composable
private fun FavoriteCard(
    item: NodeFavoriteListItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.conversationTitle.ifBlank { stringResource(R.string.favorite_page_untitled_conversation) },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                )
                val dateText = Instant.ofEpochMilli(item.createdAt).toLocalDateTime()
                Text(
                    text = item.preview,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = dateText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}
