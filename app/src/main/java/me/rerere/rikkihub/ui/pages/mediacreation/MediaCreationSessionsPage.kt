package me.rerere.rikkihub.ui.pages.mediacreation

import me.rerere.rikkihub.data.model.deriveMediaCreationTitle
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.model.MediaCreationSession
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.ItemAction
import me.rerere.rikkihub.ui.components.ui.ItemActionMenu
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.hooks.heroContainer
import me.rerere.rikkihub.utils.plus
import me.rerere.rikkihub.utils.toMessageTimeString
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import org.koin.androidx.compose.koinViewModel
import java.io.File
import java.time.ZoneId
import kotlin.uuid.Uuid

/**
 * 媒体创作的入口：列出所有会话，点进去是这个会话的创作页（[MediaCreationPage]）。
 */
@Composable
fun MediaCreationSessionsPage(vm: MediaCreationSessionsVM = koinViewModel()) {
    val navController = LocalNavController.current
    val sessions by vm.sessions.collectAsStateWithLifecycle()
    var renaming by remember { mutableStateOf<MediaCreationSession?>(null) }
    var deleting by remember { mutableStateOf<MediaCreationSession?>(null) }
    val listState = rememberLazyGridState()
    // 列表滚动后把按钮收成只剩图标，少挡一点内容
    val fabExpanded by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }

    val open: (Uuid) -> Unit = { id ->
        navController.navigate(Screen.MediaCreation(id.toString())) { launchSingleTop = true }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.media_creation_title)) },
                navigationIcon = { BackButton() },
                actions = {
                    // 旧的图片生成页即将废弃，从这里还能进去看以前生成的图片
                    IconButton(onClick = { navController.navigate(Screen.ImageGen) { launchSingleTop = true } }) {
                        Icon(HugeIcons.Image02, contentDescription = stringResource(R.string.chat_page_menu_image_generation))
                    }
                },
            )
        },
        floatingActionButton = {
            Button(
                onClick = { vm.newSession(open) },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
            ) {
                val create = stringResource(R.string.media_creation_page_new_session)
                Icon(HugeIcons.Add01, contentDescription = if (fabExpanded) null else create, modifier = Modifier.size(20.dp))
                AnimatedVisibility(fabExpanded) { Text(create, Modifier.padding(start = 6.dp)) }
            }
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        if (sessions?.isEmpty() == true) {
            Box(Modifier.fillMaxSize().padding(innerPadding), contentAlignment = Alignment.Center) {
                EmptySessionsState(Modifier.padding(horizontal = 20.dp))
            }
        } else LazyVerticalGrid(
            columns = GridCells.Adaptive(352.dp),
            modifier = Modifier.fillMaxSize(),
            state = listState,
            // 底部留出悬浮按钮的位置，最后一项的菜单才点得到
            contentPadding = innerPadding + PaddingValues(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 76.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(sessions.orEmpty(), key = { it.id.toString() }) { session ->
                SessionItem(
                    session = session,
                    resolve = vm::resolve,
                    onOpen = { open(session.id) },
                    onRename = { renaming = session },
                    onDelete = { deleting = session },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }

    renaming?.let { session ->
        RenameSessionDialog(
            initialTitle = session.title,
            onConfirm = { title ->
                vm.rename(session.id, title)
                renaming = null
            },
            onDismiss = { renaming = null },
        )
    }

    RikkaConfirmDialog(
        show = deleting != null,
        title = stringResource(R.string.confirm_delete),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            deleting?.let { vm.delete(it.id) }
            deleting = null
        },
        onDismiss = { deleting = null },
    ) {
        val session = deleting
        Text(
            stringResource(
                if ((session?.activeCount ?: 0) > 0) {
                    R.string.media_creation_page_delete_session_active_text
                } else {
                    R.string.media_creation_page_delete_session_text
                },
                session?.title?.ifBlank { null } ?: stringResource(R.string.media_creation_page_new_session),
                session?.nodeCount ?: 0,
            )
        )
    }
}

@Composable
private fun EmptySessionsState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        GlyphIcon(Glyphs.Media, null, size = 54.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            text = stringResource(R.string.media_creation_page_sessions_empty),
            style = MaterialTheme.typography.titleMediumEmphasized,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.media_creation_page_sessions_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private val SessionLeadingSize = 38.dp

@Composable
private fun SessionItem(
    session: MediaCreationSession,
    resolve: (String) -> File,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val face = LocalFinishes.current
    val shape = MaterialTheme.shapes.medium
    ListItem(
        onClick = onOpen,
        shapes = ListItemDefaults.shapes(shape = shape),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
        // 点开时展开成创作页
        modifier = modifier.heroContainer(mediaCreationHeroKey(session.id.toString()), shape)
            .finish(face.group, shape, rim = face.rim, light = face.light),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            val cover = session.cover
            when {
                session.activeCount > 0 -> CircularProgressIndicator(
                    modifier = Modifier.size(SessionLeadingSize).padding(6.dp), strokeWidth = 2.dp,
                )

                cover != null -> MediaThumbnail(
                    file = remember(cover.path) { resolve(cover.path) },
                    isVideo = cover.isVideo,
                    poster = cover.posterPath?.let(resolve),
                    playIconSize = 8.dp,
                    modifier = Modifier
                        .size(SessionLeadingSize)
                        .clip(shape),
                )

                else -> GlyphIcon(Glyphs.Media, null, size = SessionLeadingSize, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        supportingContent = {
            val time = remember(session.updateAt) {
                session.updateAt.atZone(ZoneId.systemDefault()).toLocalDateTime().toMessageTimeString()
            }
            val summary = when {
                session.nodeCount > 0 || (session.draft.isEmpty && session.title.isBlank()) ->
                    stringResource(R.string.media_creation_page_record_count, session.nodeCount)
                session.draft.prompt.isNotBlank() ->
                    stringResource(R.string.media_draft_summary, deriveMediaCreationTitle(session.draft.prompt))
                session.draft.assets.isNotEmpty() -> stringResource(R.string.media_draft_assets, session.draft.assets.size)
                else -> stringResource(R.string.book_status_draft)
            }
            Text(
                text = listOfNotNull(
                    summary,
                    stringResource(R.string.media_creation_page_active_count, session.activeCount)
                        .takeIf { session.activeCount > 0 },
                    time,
                ).joinToString(" · "),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            ItemActionMenu(
                actions = listOf(
                    ItemAction(
                        text = stringResource(R.string.common_rename),
                        icon = HugeIcons.PencilEdit01,
                        onClick = onRename,
                    ),
                    ItemAction(
                        text = stringResource(R.string.delete),
                        icon = HugeIcons.Delete01,
                        destructive = true,
                        onClick = onDelete,
                    ),
                )
            )
        },
    ) {
        Text(
            text = session.title.ifBlank { stringResource(R.string.media_creation_page_new_session) },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
