package me.rerere.rikkihub.ui.pages.extensions.workspace.book

import me.rerere.rikkihub.ui.components.ui.AppBarAction
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Lock
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.book.history.BookBranchActions
import me.rerere.rikkihub.data.book.history.BranchBlockKind
import me.rerere.rikkihub.data.book.history.BranchMergeBlockDto
import me.rerere.rikkihub.data.book.history.BranchMergeChoice
import me.rerere.rikkihub.data.book.history.BranchMergeDto
import me.rerere.rikkihub.data.book.history.ChapterDiff
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf

@Composable
fun BookBranchMergePage(workspaceId: String, branchId: String) {
    val vm: BookBranchMergeVM = koinViewModel(
        key = "book-branch-merge-$workspaceId-$branchId",
        parameters = { parametersOf(workspaceId, branchId) },
    )
    val state by vm.state.collectAsStateWithLifecycle()
    val nav = LocalNavController.current
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val actions = koinInject<BookBranchActions>()
    val showWrite = rememberBranchWriteToast()
    val merge = state.merge
    var confirmMerge by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }

    LifecycleResumeEffect(vm) {
        vm.reload()
        onPauseOrDispose { }
    }
    LaunchedEffect(vm) {
        vm.notices.collect { notice ->
            when (notice) {
                is BranchMergeNotice.Done -> {
                    showWrite(notice.result, notice.message) { sha, revision ->
                        actions.undoMainWrite(workspaceId, branchId, sha, revision)
                    }
                    nav.popBackStack()
                }
                is BranchMergeNotice.Failed -> toaster.show(context.getString(notice.message), type = ToastType.Error)
            }
        }
    }

    fun leave() {
        if (state.busy) return
        if (state.dirty) confirmDiscard = true else nav.popBackStack()
    }
    BackHandler(enabled = state.dirty || state.busy, onBack = ::leave)

    Scaffold(
        topBar = {
            Column {
                AppTopBar(
                    expandedHeight = AppTopBarHeight,
                    title = { Text(stringResource(R.string.book_branch_merge_title), maxLines = 2) },
                    navigationIcon = { BackButton(onClick = ::leave) },
                    actions = {
                        AppBarAction(
                            onClick = {
                                if (state.removesLockedPassage) confirmMerge = true else vm.applyMerge()
                            },
                            enabled = state.canMerge,
                        ) { Text(stringResource(R.string.book_branch_merge)) }
                        BranchMoreMenu(enabled = merge != null && !state.busy) { close ->
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.book_branch_replace_main)) },
                                enabled = merge?.chapterLocked == false,
                                onClick = { close(); vm.previewReplace() },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.book_branch_open_main_history)) },
                                onClick = {
                                    close()
                                    merge?.let { nav.navigate(Screen.BookHistory(workspaceId, it.chapterPath)) }
                                },
                            )
                        }
                    },
                )
                if (merge != null) Text(
                    stringResource(R.string.book_branch_merge_subtitle, merge.chapterTitle, merge.branchName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xxs),
                )
            }
        },
        containerColor = LocalFinishes.current.linen,
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val error = state.error
            when {
                state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                merge != null -> BranchMergeContent(state, merge, vm)
                error == R.string.book_branch_broken -> BranchBrokenBanner(onRetry = vm::retryBranches)
                error != null -> Column(
                    modifier = Modifier.align(Alignment.Center).padding(AppSpacing.sm),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(error), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                    TextButton(onClick = vm::reload, enabled = !state.busy) { Text(stringResource(R.string.workspace_editor_retry)) }
                }
            }
        }
    }

    RikkaConfirmDialog(
        show = confirmDiscard,
        title = stringResource(R.string.book_turn_discard),
        confirmText = stringResource(R.string.common_confirm),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            confirmDiscard = false
            nav.popBackStack()
        },
        onDismiss = { confirmDiscard = false },
    ) { Text(stringResource(R.string.book_branch_discard_text)) }
    RikkaConfirmDialog(
        show = confirmMerge,
        title = stringResource(R.string.book_branch_merge_title),
        confirmText = stringResource(R.string.book_branch_merge),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            confirmMerge = false
            vm.applyMerge()
        },
        onDismiss = { confirmMerge = false },
    ) { Text(stringResource(R.string.book_branch_remove_locked)) }
    state.replacePreview?.let { preview ->
        BranchReplaceDialog(preview, onDismiss = vm::closeReplacePreview, onReplace = { vm.replaceMain(preview) })
    }
    state.pendingPreview?.let { preview ->
        PendingReplaceDialog(preview, onDismiss = vm::closePendingPreview, onApply = { vm.applyPendingReplace(preview, it) })
    }
}

@Composable
private fun BranchMergeContent(state: BookBranchMergeState, merge: BranchMergeDto, vm: BookBranchMergeVM) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val unresolved = state.unresolved
    val conflictCount = merge.blocks.count { it.kind == BranchBlockKind.CONFLICT }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
    ) {
        item("summary") {
            Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                if (merge.chapterLocked) {
                    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium) {
                        BranchLockNote(R.string.book_branch_chapter_locked, Modifier.padding(AppSpacing.sm))
                    }
                }
                if (merge.pendingReplaces.isNotEmpty()) PendingReplacesCard(
                    merge = merge,
                    enabled = !state.busy,
                    onPreview = vm::previewPendingReplace,
                    onApplyAll = { vm.applyAllPendingReplaces(merge) },
                    onDismiss = { vm.dismissReplaces(merge) },
                )
                if (merge.replaceHistoryTruncated) Text(
                    stringResource(R.string.book_branch_replace_truncated),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val degradation = when {
                    merge.baseMissing -> R.string.book_branch_base_missing
                    merge.noChange -> R.string.book_branch_no_change
                    merge.alreadySame -> R.string.book_branch_already_same
                    merge.layoutOnly -> R.string.book_branch_layout_only
                    merge.wholeOnly -> R.string.book_branch_whole_only
                    else -> null
                }
                if (degradation != null) {
                    Column {
                        Text(stringResource(degradation), style = MaterialTheme.typography.bodyMedium)
                        TextButton(enabled = !state.busy && !merge.chapterLocked, onClick = vm::previewReplace) {
                            Text(stringResource(R.string.book_branch_replace_main))
                        }
                    }
                }
                if (merge.blocks.isNotEmpty()) {
                    Text(
                        stringResource(R.string.book_branch_merge_summary, merge.blocks.size - conflictCount, conflictCount),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (unresolved.isNotEmpty()) TextButton(
                        onClick = {
                            val visibleIndex = listState.firstVisibleItemIndex - 1
                            val next = unresolved.firstOrNull { merge.blocks.indexOf(it) > visibleIndex } ?: unresolved.first()
                            scope.launch { listState.scrollToItem(merge.blocks.indexOf(next) + 1) }
                        },
                    ) { Text(stringResource(R.string.book_branch_unresolved, unresolved.size)) }
                }
            }
        }
        items(merge.blocks, key = { it.index }) { block ->
            MergeBlockCard(block, state.choice(block), enabled = !state.busy) { vm.select(block, it) }
        }
    }
}

@Composable
private fun PendingReplacesCard(
    merge: BranchMergeDto,
    enabled: Boolean,
    onPreview: () -> Unit,
    onApplyAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(AppSpacing.xxs)) {
            Text(stringResource(R.string.book_branch_pending_replaces, merge.pendingReplaces.size), style = MaterialTheme.typography.titleSmall)
            val oldest = merge.pendingReplaces.first()
            Text(oldest.summary, style = MaterialTheme.typography.bodyMedium)
            if (oldest.pairsMissing) Text(
                stringResource(R.string.book_branch_past_replace),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xxs)) {
                if (merge.pendingReplaces.any { !it.pairsMissing }) TextButton(onClick = onPreview, enabled = enabled) {
                    Text(stringResource(R.string.book_branch_preview_replace))
                }
                if (merge.canApplyAllReplaces) TextButton(onClick = onApplyAll, enabled = enabled) {
                    Text(stringResource(R.string.book_branch_apply_all_replaces))
                }
                TextButton(onClick = onDismiss, enabled = enabled) { Text(stringResource(R.string.book_branch_ignore_replaces)) }
            }
        }
    }
}

@Composable
private fun PendingReplaceDialog(preview: BranchPendingPreview, onDismiss: () -> Unit, onApply: (Set<Int>) -> Unit) {
    val step = preview.step
    var selected by remember(preview) { mutableStateOf(step.hits.mapTo(mutableSetOf()) { it.start }.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.book_branch_preview_replace)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                Text(step.summary, style = MaterialTheme.typography.bodyMedium)
                if (step.partial) Text(
                    stringResource(R.string.book_branch_partial_replace),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                    items(step.hits, key = { it.start }) { hit ->
                        val checked = hit.start in selected
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = checked, role = Role.Checkbox) {
                                selected = if (it) selected + hit.start else selected - hit.start
                            },
                            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            val primary = MaterialTheme.colorScheme.primary
                            Text(
                                buildAnnotatedString {
                                    append(hit.before)
                                    withStyle(SpanStyle(color = primary)) { append(hit.match) }
                                    append(hit.after)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(vertical = AppSpacing.xxs),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = selected.isNotEmpty(), onClick = { onApply(selected) }) {
                Text(stringResource(R.string.book_replace_apply, selected.size))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun MergeBlockCard(
    block: BranchMergeBlockDto,
    choice: BranchMergeChoice?,
    enabled: Boolean,
    onSelect: (BranchMergeChoice) -> Unit,
) {
    val conflict = block.kind == BranchBlockKind.CONFLICT
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
            if (block.moveGroupId != null) Text(
                stringResource(if (block.sameTextLink) R.string.book_branch_same_text_link else R.string.book_branch_move_link),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            if (block.nearOursEdit) Column {
                Text(
                    stringResource(R.string.book_branch_near_ours),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                block.nearOursPreview?.let {
                    Text(
                        it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (block.locked) BranchLockNote(R.string.book_branch_passage_locked)
            if (conflict) {
                BranchConflictDiff(block)
                val options = buildList {
                    add(BranchMergeChoice.OURS)
                    add(BranchMergeChoice.THEIRS)
                    if (block.allowMoveMerged) add(BranchMergeChoice.MOVE_MERGED)
                    if (block.allowNeither) {
                        add(BranchMergeChoice.BOTH_OURS_FIRST)
                        add(BranchMergeChoice.BOTH_THEIRS_FIRST)
                        add(BranchMergeChoice.NEITHER)
                    }
                }
                FlowRow(
                    modifier = Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
                ) {
                    options.forEach { option ->
                        FilterChip(
                            selected = option == choice,
                            onClick = { onSelect(option) },
                            label = { Text(stringResource(option.labelResource())) },
                            enabled = enabled,
                        )
                    }
                }
                if (block.locked && choice == BranchMergeChoice.NEITHER) Text(
                    stringResource(R.string.book_branch_remove_locked),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                DiffLines(block.ours, block.theirs, block.spans)
                Row(
                    Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
                ) {
                    for (option in listOf(BranchMergeChoice.THEIRS, BranchMergeChoice.OURS)) {
                        val selected = if (option == BranchMergeChoice.OURS) choice == option else choice != BranchMergeChoice.OURS
                        Surface(
                            Modifier.weight(1f),
                            color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Box(
                                Modifier.selectable(selected = selected, enabled = enabled, role = Role.RadioButton) { onSelect(option) }
                                    .heightIn(min = 32.dp).padding(horizontal = AppSpacing.xxs, vertical = AppSpacing.xxs),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(stringResource(option.labelResource()), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BranchConflictDiff(block: BranchMergeBlockDto) {
    var showBase by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // 两侧各有一层页面和卡片内边距。
        if (maxWidth + AppSpacing.sm * 4 >= 600.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm)) {
                BranchDiffSide(R.string.book_branch_ours, block.ours, block.oursSpans, Modifier.weight(1f))
                BranchDiffSide(R.string.book_branch_theirs, block.theirs, block.theirsSpans, Modifier.weight(1f))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                BranchDiffSide(R.string.book_branch_ours, block.ours, block.oursSpans)
                BranchDiffSide(R.string.book_branch_theirs, block.theirs, block.theirsSpans)
            }
        }
    }
    TextButton(onClick = { showBase = !showBase }) {
        Text(stringResource(if (showBase) R.string.book_branch_hide_base else R.string.book_branch_show_base))
    }
    if (showBase) {
        if (block.base.all { it.isBlank() }) Text(stringResource(R.string.book_branch_empty_passage), style = MaterialTheme.typography.bodySmall)
        else Text(block.base.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun BranchDiffSide(
    label: Int,
    lines: List<String>,
    spans: List<List<ChapterDiff.Span>>?,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    Column(modifier) {
        Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
        if (lines.all { it.isBlank() }) Text(
            stringResource(R.string.book_branch_empty_passage),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        ) else DiffLines(emptyList(), lines, spans, showOld = false)
    }
}

@Composable
private fun BranchLockNote(message: Int, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(HugeIcons.Lock, null, Modifier.size(16.dp))
        Text(stringResource(message), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}

private fun BranchMergeChoice.labelResource(): Int = when (this) {
    BranchMergeChoice.OURS -> R.string.book_branch_keep_ours
    BranchMergeChoice.THEIRS -> R.string.book_branch_take_theirs
    BranchMergeChoice.BOTH_OURS_FIRST -> R.string.book_branch_both_ours_first
    BranchMergeChoice.BOTH_THEIRS_FIRST -> R.string.book_branch_both_theirs_first
    BranchMergeChoice.NEITHER -> R.string.book_branch_neither
    BranchMergeChoice.MOVE_MERGED -> R.string.book_branch_move_merged
}
