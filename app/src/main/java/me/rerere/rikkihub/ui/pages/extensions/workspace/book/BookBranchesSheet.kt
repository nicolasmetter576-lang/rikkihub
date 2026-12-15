package me.rerere.rikkihub.ui.pages.extensions.workspace.book

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.book.history.BranchRefusedException
import me.rerere.rikkihub.data.book.history.BranchReplacePreviewDto
import me.rerere.rikkihub.data.book.history.BranchSummaryDto
import me.rerere.rikkihub.data.book.history.BranchTableBrokenException
import me.rerere.rikkihub.data.book.history.BranchWriteOutcome
import me.rerere.rikkihub.data.book.history.BranchWriteResult
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceFileRevisionConflictException
import org.koin.compose.koinInject
import java.text.NumberFormat
import kotlin.time.Duration.Companion.seconds

@Composable
internal fun BookBranchesSheet(
    chapterPath: String,
    chapterTitle: String,
    branches: List<BranchSummaryDto>,
    newOnOpen: Boolean,
    vm: BookVM,
    onDismiss: () -> Unit,
    onOpen: (String) -> Unit,
    onMerge: (String) -> Unit,
    onHistory: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val showWrite = rememberBranchWriteToast()
    var busy by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(newOnOpen) }
    var renaming by remember { mutableStateOf<BranchSummaryDto?>(null) }
    var deleting by remember { mutableStateOf<BranchSummaryDto?>(null) }
    var replacing by remember { mutableStateOf<BranchReplacePreviewDto?>(null) }

    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                toaster.show(context.getString(branchFailureResource(error)), type = ToastType.Error)
            } finally {
                busy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetGesturesEnabled = !busy,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = AppSpacing.sm),
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(chapterTitle, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { creating = true }, enabled = !busy) {
                Text(stringResource(R.string.book_branch_new))
            }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = AppSpacing.xs)) {
            if (branches.isEmpty()) item {
                Text(
                    stringResource(R.string.book_branch_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AppSpacing.sm),
                )
            }
            items(branches, key = { it.id }) { branch ->
                BookBranchRow(branch, enabled = !busy, onOpen = { onOpen(branch.path) }) {
                    TextButton(enabled = !busy, onClick = { onMerge(branch.id) }) {
                        Text(stringResource(R.string.book_branch_merge))
                    }
                    BranchMoreMenu(enabled = !busy) { close ->
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.book_branch_merge_title)) },
                            onClick = { close(); onMerge(branch.id) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.book_branch_replace_main)) },
                            onClick = {
                                close()
                                work {
                                    val preview = vm.previewReplace(branch.id)
                                    if (preview.chapterLocked) {
                                        toaster.show(context.getString(R.string.book_branch_chapter_locked), type = ToastType.Warning)
                                    } else {
                                        replacing = preview
                                    }
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.book_history_title)) },
                            onClick = { close(); onHistory(branch.path) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.common_rename)) },
                            onClick = { close(); renaming = branch },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) },
                            onClick = { close(); deleting = branch },
                        )
                    }
                }
            }
        }
    }

    if (creating) BranchNameDialog(
        title = stringResource(R.string.book_branch_create),
        onDismiss = { creating = false },
        onSave = { vm.createBranch(chapterPath, it) },
    )
    renaming?.let { branch ->
        BranchNameDialog(
            title = stringResource(R.string.common_rename),
            initial = branch.name,
            onDismiss = { renaming = null },
            onSave = { vm.renameBranch(branch.id, it) },
        )
    }
    deleting?.let { branch ->
        BranchDeleteDialog(branch, onDismiss = { deleting = null }) {
            deleting = null
            work { vm.deleteBranch(branch.id) }
        }
    }
    replacing?.let { preview ->
        BranchReplaceDialog(preview, onDismiss = { replacing = null }) {
            replacing = null
            work {
                val id = preview.branchId
                val result = vm.replaceMain(id, preview.chapterRevision, preview.branchRevision)
                showWrite(result, R.string.book_branch_replaced) { sha, revision -> vm.undoBranchWrite(id, sha, revision) }
            }
        }
    }
}

@Composable
internal fun BookBranchRow(
    branch: BranchSummaryDto,
    onOpen: () -> Unit,
    enabled: Boolean = true,
    actions: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, onClick = onOpen),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = AppSpacing.xxs)) {
            Text(branch.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.book_words, NumberFormat.getIntegerInstance().format(branch.words)) +
                    " · " + formatHistoryTime(branch.modifiedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val fork = branch.forkedFromHistoryAt
            val detail = when {
                fork != null -> stringResource(R.string.book_branch_fork_date, formatHistoryTime(fork))
                branch.baseMissing -> stringResource(R.string.book_branch_external)
                else -> null
            }
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        actions()
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
}

@Composable
internal fun BranchMoreMenu(
    enabled: Boolean = true,
    content: @Composable (close: () -> Unit) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = enabled) {
            Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options), Modifier.size(18.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) { content { open = false } }
    }
}

@Composable
internal fun BranchNameDialog(
    title: String,
    onDismiss: () -> Unit,
    initial: String = "",
    onSave: suspend (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it; error = null },
                label = { Text(stringResource(R.string.book_branch_name)) },
                enabled = !busy,
                isError = error != null,
                supportingText = error?.let { message -> { Text(stringResource(message)) } },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        try {
                            onSave(name)
                            onDismiss()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = branchFailureResource(failure)
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@Composable
internal fun BranchDeleteDialog(branch: BranchSummaryDto, onDismiss: () -> Unit, onDelete: () -> Unit) {
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.common_delete),
        confirmText = stringResource(R.string.common_delete),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = onDelete,
        onDismiss = onDismiss,
    ) { Text(stringResource(R.string.book_branch_delete_confirm, branch.name)) }
}

@Composable
internal fun BranchReplaceDialog(preview: BranchReplacePreviewDto, onDismiss: () -> Unit, onReplace: () -> Unit) {
    RikkaConfirmDialog(
        show = true,
        title = stringResource(R.string.book_branch_replace_main),
        confirmText = stringResource(R.string.book_branch_replace_main),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = onReplace,
        onDismiss = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
            Text(stringResource(R.string.book_branch_replace_confirm))
            Text(
                preview.chapterChangesSinceFork?.let { stringResource(R.string.book_branch_replace_changes, it) }
                    ?: stringResource(R.string.book_branch_replace_changes_unknown),
            )
            if (preview.passageLockCount > 0) Text(
                stringResource(R.string.book_branch_replace_locks, preview.passageLockCount),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
internal fun BranchBrokenBanner(onRetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = AppSpacing.sm),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.book_branch_broken),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRetry) { Text(stringResource(R.string.workspace_editor_retry)) }
    }
}

internal fun branchFailureResource(error: Throwable): Int = when (error) {
    is BranchTableBrokenException -> R.string.book_branch_broken
    is WorkspaceFileRevisionConflictException -> R.string.book_branch_conflict
    is BranchRefusedException -> when (error.reason) {
        BranchRefusedException.Reason.NOT_TRACKED -> R.string.book_branch_not_tracked
        BranchRefusedException.Reason.FROM_BRANCH -> R.string.book_branch_from_branch
        BranchRefusedException.Reason.TOO_LARGE -> R.string.book_branch_too_large
        BranchRefusedException.Reason.INVALID_NAME -> R.string.book_branch_invalid_name
        BranchRefusedException.Reason.DUPLICATE_NAME -> R.string.book_branch_duplicate_name
        BranchRefusedException.Reason.CHAPTER_LIMIT -> R.string.book_branch_chapter_limit
        BranchRefusedException.Reason.BOOK_LIMIT -> R.string.book_branch_book_limit
        BranchRefusedException.Reason.VERSION_MISSING -> R.string.book_history_missing
        BranchRefusedException.Reason.NOT_FOUND -> R.string.book_branch_missing
    }
    is WorkspaceFileOperationException -> when (error.code) {
        WorkspaceFileOperationException.FILE_NOT_FOUND, WorkspaceFileOperationException.FILE_NOT_FILE -> R.string.book_branch_missing
        WorkspaceFileOperationException.INVALID_REVISION -> R.string.book_branch_conflict
        else -> R.string.book_branch_failed
    }
    else -> R.string.book_branch_failed
}

internal fun BranchWriteOutcome.messageResource(): Int = when (this) {
    BranchWriteOutcome.OK -> R.string.book_branch_undone
    BranchWriteOutcome.CONFLICT -> R.string.book_branch_conflict
    BranchWriteOutcome.LOCKED -> R.string.book_branch_chapter_locked
    BranchWriteOutcome.FAILED -> R.string.book_branch_failed
    BranchWriteOutcome.MISSING -> R.string.book_branch_missing
}

@Composable
internal fun rememberBranchWriteToast(): (BranchWriteResult, Int, suspend (String, String) -> BranchWriteResult) -> Unit {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val appScope = koinInject<AppScope>()
    return remember(context, toaster, appScope) {
        { result, message, undo ->
            if (result.outcome != BranchWriteOutcome.OK) {
                toaster.show(context.getString(result.outcome.messageResource()), type = ToastType.Error)
            } else {
                val sha = result.beforeSha
                val revision = result.writtenRevision
                val action = if (sha != null && revision != null) {
                    ToastAction(context.getString(R.string.book_turn_undo)) {
                        appScope.launch {
                            try {
                                val undone = undo(sha, revision).outcome
                                toaster.show(
                                    context.getString(undone.messageResource()),
                                    type = if (undone == BranchWriteOutcome.OK) ToastType.Success else ToastType.Warning,
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                toaster.show(context.getString(branchFailureResource(error)), type = ToastType.Error)
                            }
                        }
                    }
                } else null
                toaster.show(context.getString(message), type = ToastType.Success, duration = 8.seconds, action = action)
            }
        }
    }
}
