package me.rerere.rikkihub.ui.pages.backup.tabs

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.sync.RemoteBackups
import me.rerere.rikkihub.data.sync.isDeletionUnconfirmed
import me.rerere.rikkihub.data.sync.remoteReason
import me.rerere.rikkihub.data.sync.remoteStatus
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.LoadingRing
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.ui.toast.ToasterState
import me.rerere.rikkihub.ui.pages.backup.components.BackupFileName
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.utils.UiState
import me.rerere.rikkihub.utils.fileSizeToString
import me.rerere.rikkihub.utils.toLocalDateTime
import java.time.Instant

/** 页首的状态卡，WebDAV 和 S3 共用。 */
@Composable
internal fun BackupStatusCard(
    title: String,
    lastBackupTime: Long,
    state: UiState<RemoteBackups<*, *>>,
    encryptionEnabled: Boolean,
) {
    val lastBackupText = if (lastBackupTime == 0L) {
        stringResource(R.string.backup_page_reminder_no_record)
    } else {
        stringResource(
            R.string.backup_page_reminder_last_time,
            Instant.ofEpochMilli(lastBackupTime).toLocalDateTime()
        )
    }
    val encryptionSummary = stringResource(
        if (encryptionEnabled) R.string.backup_enc_status_on
        else R.string.backup_enc_status_off
    )
    CardGroup {
        item(
            headlineContent = {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium
                )
            },
            supportingContent = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = lastBackupText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = remoteFilesSummary(state),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = encryptionSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
        )
    }
}

@Composable
private fun remoteFilesSummary(state: UiState<RemoteBackups<*, *>>): String {
    val value = when (state) {
        is UiState.Success -> state.data.items.size.toString()
        UiState.Loading -> "..."
        UiState.Idle -> stringResource(R.string.backup_page_files_unread)
        is UiState.Error -> stringResource(R.string.backup_page_files_failed)
    }
    return "${stringResource(R.string.backup_page_files)}: $value"
}

/** 文件列表弹层，WebDAV 和 S3 共用。打开着时位置变了会按新位置重读。 */
@Composable
internal fun <C, T> RemoteBackupSheet(
    title: String,
    configured: Boolean,
    location: (C) -> String,
    state: UiState<RemoteBackups<C, T>>,
    itemKey: (T) -> Any,
    onLoad: () -> Unit,
    onDismiss: () -> Unit,
    row: @Composable (C, T) -> Unit,
) {
    val unread = state is UiState.Idle
    LaunchedEffect(configured, unread) {
        if (configured && unread) onLoad()
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.8f)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(title, modifier = Modifier.fillMaxWidth())
            when {
                !configured -> SheetNote(stringResource(R.string.backup_page_remote_not_configured))
                state is UiState.Error -> SheetNote(
                    text = stringResource(R.string.backup_page_loading_failed, state.error.remoteReason()),
                    failed = true,
                    action = R.string.backup_page_remote_retry,
                    onAction = onLoad,
                )
                state is UiState.Success && state.data.items.isEmpty() -> SheetNote(
                    text = stringResource(R.string.backup_page_remote_empty),
                    detail = location(state.data.config).takeIf { it.isNotEmpty() }
                        ?.let { stringResource(R.string.backup_page_remote_location, it) },
                    action = R.string.backup_page_remote_back,
                    onAction = onDismiss,
                )
                state is UiState.Success -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.data.items, key = itemKey) { item -> row(state.data.config, item) }
                }
                else -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { LoadingRing() }
            }
        }
    }
}

@Composable
private fun SheetNote(
    text: String,
    detail: String? = null,
    failed: Boolean = false,
    action: Int? = null,
    onAction: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = text,
            textAlign = TextAlign.Center,
            color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        detail?.let {
            Text(
                text = it,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        action?.let {
            OutlinedButton(onClick = onAction, shape = MaterialTheme.shapes.medium) { Text(stringResource(it)) }
        }
    }
}

@Composable
internal fun RemoteBackupCard(
    name: String,
    encrypted: Boolean,
    lastModified: Instant,
    size: Long,
    deleting: Boolean,
    onDelete: () -> Unit,
    onRestore: () -> Unit,
) {
    CardGroup {
        item(
            headlineContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (encrypted) {
                        AppIcon(
                            Lucide.Lock,
                            contentDescription = stringResource(R.string.backup_enc_remote_encrypted_tag),
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    BackupFileName(
                        name = name,
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (encrypted) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                text = stringResource(R.string.backup_enc_remote_encrypted_tag),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            },
            supportingContent = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TimeAndSize(lastModified, size)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = onDelete, enabled = !deleting) {
                            if (deleting) LoadingRing(Modifier.size(18.dp)) else Text(stringResource(R.string.backup_page_delete))
                        }
                        Button(
                            onClick = onRestore,
                            enabled = !deleting,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Text(stringResource(R.string.backup_page_restore_now))
                        }
                    }
                }
            },
        )
    }
}

/** 服务器没给时间时只写大小，不写成 1970 年。 */
@Composable
private fun TimeAndSize(lastModified: Instant, size: Long) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (lastModified != Instant.EPOCH) {
            Text(lastModified.toLocalDateTime(), style = MaterialTheme.typography.bodySmall)
        }
        Text(size.fileSizeToString(), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun DeleteRemoteBackupDialog(
    name: String,
    lastModified: Instant,
    size: Long,
    location: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_page_remote_delete_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BackupFileName(name)
                TimeAndSize(lastModified, size)
                if (location.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.backup_page_remote_location, location),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = MaterialTheme.shapes.medium,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(stringResource(R.string.delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

internal fun ToasterState.showRemoteDeletion(context: Context, result: Result<Unit>) {
    val error = result.exceptionOrNull()
    when {
        error == null -> show(context.getString(R.string.backup_page_delete_success), type = ToastType.Success)
        error.remoteStatus == 404 -> show(context.getString(R.string.backup_page_remote_missing), type = ToastType.Info)
        error.isDeletionUnconfirmed ->
            show(context.getString(R.string.backup_page_remote_delete_unconfirmed), type = ToastType.Warning)
        else -> show(context.getString(R.string.backup_page_delete_failed, error.remoteReason()), type = ToastType.Error)
    }
}

internal fun ToasterState.showRemoteRestoreFailure(context: Context, error: Exception) = show(
    if (error.remoteStatus == 404) context.getString(R.string.backup_page_remote_missing)
    else context.getString(R.string.backup_page_restore_failed, error.remoteReason()),
    type = ToastType.Error,
)
