package me.rerere.rikkihub.ui.components.ui

import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import me.rerere.rikkihub.R

@Composable
internal fun rememberDraftSheetState(
    dirty: Boolean,
    saving: Boolean = false,
    enabledValues: Set<SheetValue> = setOf(SheetValue.Hidden, SheetValue.Expanded),
    onDiscard: () -> Unit,
): SheetState {
    val hasChanges by rememberUpdatedState(dirty)
    val busy by rememberUpdatedState(saving)
    var confirming by remember { mutableStateOf(false) }
    if (confirming) {
        RikkaConfirmDialog(
            show = dirty && !saving,
            title = stringResource(R.string.workspace_device_files_discard_changes),
            confirmText = stringResource(R.string.workspace_editor_discard),
            dismissText = stringResource(R.string.ctx_keep_editing),
            onConfirm = { confirming = false; onDiscard() },
            onDismiss = { confirming = false },
        ) { Text(stringResource(R.string.workspace_device_files_discard_changes_body)) }
    }
    return rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = enabledValues,
        confirmValueChange = { target ->
            when {
                target != SheetValue.Hidden -> true
                busy -> false
                hasChanges -> { confirming = true; false }
                else -> true
            }
        },
    )
}

@Composable
fun RikkaConfirmDialog(
    show: Boolean,
    title: String,
    confirmText: String,
    dismissText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    text: @Composable () -> Unit,
) {
    if (!show) {
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = text,
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(confirmText)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dismissText)
            }
        }
    )
}
