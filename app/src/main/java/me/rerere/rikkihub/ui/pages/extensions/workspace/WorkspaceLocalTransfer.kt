package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.ButtonDefaults
import me.rerere.rikkihub.ui.components.ui.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.workspace.ConversionPreflight
import me.rerere.rikkihub.data.workspace.PushbackItemDto
import me.rerere.rikkihub.data.workspace.PushbackPreview
import me.rerere.rikkihub.data.workspace.WorkspaceTransferState
import me.rerere.rikkihub.ui.components.ui.CardGroupScope
import me.rerere.workspace.ssh.FolderTransferProgress
import me.rerere.workspace.ssh.PushbackAction
import me.rerere.workspace.ssh.PushbackMode
import me.rerere.workspace.ssh.PushbackOutcome

/** What the user asked for from the "Connect to PC" rows; the dialogs below carry it out. */
internal enum class LocalTransferRequest { CONVERT, SYNC_BACK, RECONNECT }

/** The running or stopped conversion / sync-back task of this workspace, with cancel, continue and abandon. */
internal fun CardGroupScope.localTransferItem(
    transfer: WorkspaceTransferState?,
    onRequest: (LocalTransferRequest) -> Unit,
    onCancel: () -> Unit,
    onAbandon: () -> Unit,
    onClose: () -> Unit,
) {
    val active = transfer?.takeIf { it.status != WorkspaceTransferState.Status.DONE } ?: return
    val isConvert = active.kind == WorkspaceTransferState.Kind.CONVERT
    item(
        headlineContent = {
            Text(
                stringResource(
                    when {
                        active.status == WorkspaceTransferState.Status.STOPPED -> R.string.workspace_transfer_stopped
                        isConvert -> R.string.workspace_transfer_converting
                        else -> R.string.workspace_transfer_pushing
                    },
                ),
            )
        },
        supportingContent = { TransferProgress(active) },
        trailingContent = {
            if (active.status == WorkspaceTransferState.Status.RUNNING) {
                OutlinedButton(onClick = onCancel, contentPadding = ButtonDefaults.SmallContentPadding, shape = MaterialTheme.shapes.medium) {
                    Text(stringResource(R.string.common_cancel))
                }
            } else {
                Column(horizontalAlignment = Alignment.End) {
                    FilledTonalButton(
                        onClick = { onRequest(if (isConvert) LocalTransferRequest.CONVERT else LocalTransferRequest.SYNC_BACK) },
                        contentPadding = ButtonDefaults.SmallContentPadding,
                    ) { Text(stringResource(R.string.workspace_transfer_resume)) }
                    TextButton(onClick = if (isConvert) onAbandon else onClose, contentPadding = ButtonDefaults.SmallContentPadding) {
                        Text(stringResource(if (isConvert) R.string.workspace_convert_abandon else R.string.workspace_transfer_dismiss))
                    }
                }
            }
        },
    )
}

/** Buttons of the "Connect to PC" panel: convert a bound workspace, or sync back / reconnect a converted one. */
@Composable
internal fun LocalTransferPanelActions(isRemote: Boolean, hasBaseline: Boolean, onRequest: (LocalTransferRequest) -> Unit) {
    when {
        isRemote -> TextButton(onClick = { onRequest(LocalTransferRequest.CONVERT) }) {
            Text(stringResource(R.string.workspace_convert_action))
        }
        hasBaseline -> {
            TextButton(onClick = { onRequest(LocalTransferRequest.SYNC_BACK) }) { Text(stringResource(R.string.workspace_pushback_action)) }
            TextButton(onClick = { onRequest(LocalTransferRequest.RECONNECT) }) { Text(stringResource(R.string.workspace_reconnect_action)) }
        }
    }
}

@Composable
private fun TransferProgress(state: WorkspaceTransferState) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (state.status == WorkspaceTransferState.Status.RUNNING) {
            if (state.totalFiles > 0 && state.phase != FolderTransferProgress.Phase.SCANNING) {
                LinearProgressIndicator(progress = { state.doneFiles.toFloat() / state.totalFiles }, modifier = Modifier.fillMaxWidth())
                Text(
                    stringResource(
                        R.string.workspace_transfer_progress,
                        state.doneFiles,
                        state.totalFiles,
                        Formatter.formatShortFileSize(context, state.doneBytes),
                        Formatter.formatShortFileSize(context, state.totalBytes),
                    ),
                )
                state.currentPath?.let { Text(it, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, style = MaterialTheme.typography.bodySmall) }
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.workspace_transfer_scanning))
            }
        } else {
            Text(transferErrorText(state), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun transferErrorText(state: WorkspaceTransferState): String {
    val context = LocalContext.current
    return when (state.error) {
        WorkspaceTransferState.ERROR_CANCELLED -> stringResource(R.string.workspace_transfer_error_cancelled)
        WorkspaceTransferState.ERROR_CONNECTION_LOST -> stringResource(R.string.workspace_transfer_error_connection_lost)
        WorkspaceTransferState.ERROR_NO_SPACE ->
            stringResource(R.string.workspace_convert_error_no_space, Formatter.formatShortFileSize(context, state.requiredBytes))
        WorkspaceTransferState.ERROR_REMOTE_ROOT_MISSING -> stringResource(R.string.workspace_transfer_error_remote_root_missing)
        WorkspaceTransferState.ERROR_CONFIG_CHANGED -> stringResource(R.string.workspace_transfer_error_config_changed)
        else -> state.error.orEmpty()
    }
}

/**
 * Carries out a [LocalTransferRequest]: the conversion preflight, the reconnect choice and the sync-back preview, then
 * shows the finished task's result ([transfer] in DONE) until [onDismissResult].
 */
@Composable
internal fun LocalTransferDialogs(
    request: LocalTransferRequest?,
    onRequestDone: () -> Unit,
    workspaceName: String,
    transfer: WorkspaceTransferState?,
    showLinuxHint: Boolean,
    loadPreflight: suspend () -> ConversionPreflight,
    onStartConversion: (excludeNodeModules: Boolean) -> Unit,
    hasLocalChanges: suspend () -> Boolean,
    loadPreview: suspend (PushbackMode) -> PushbackPreview,
    onStartPushback: (previewId: String, unchecked: Set<String>) -> Unit,
    reconnect: suspend (discardLocalCopy: Boolean) -> Unit,
    onDismissResult: () -> Unit,
    onOpenLanSync: () -> Unit,
) {
    var previewMode by remember { mutableStateOf<PushbackMode?>(null) }
    when (request) {
        LocalTransferRequest.CONVERT -> ConvertPreflightDialog(
            workspaceName = workspaceName,
            load = loadPreflight,
            onStart = { exclude ->
                onStartConversion(exclude)
                onRequestDone()
            },
            onDismiss = onRequestDone,
        )
        LocalTransferRequest.SYNC_BACK -> LaunchedEffect(request) {
            previewMode = PushbackMode.SYNC_ONLY
            onRequestDone()
        }
        LocalTransferRequest.RECONNECT -> ReconnectDialog(
            hasLocalChanges = hasLocalChanges,
            reconnect = reconnect,
            onSyncFirst = {
                previewMode = PushbackMode.SYNC_AND_RECONNECT
                onRequestDone()
            },
            onDismiss = onRequestDone,
        )
        null -> Unit
    }
    previewMode?.let { mode ->
        PushbackPreviewSheet(
            mode = mode,
            load = { loadPreview(mode) },
            onStart = { previewId, unchecked ->
                onStartPushback(previewId, unchecked)
                previewMode = null
            },
            onDismiss = { previewMode = null },
        )
    }
    transfer?.takeIf { it.status == WorkspaceTransferState.Status.DONE }?.let { done ->
        done.conversion?.let { report ->
            ConversionResultDialog(report, showLinuxHint, onDismissResult) {
                onDismissResult()
                onOpenLanSync()
            }
        }
        done.pushback?.let { PushbackResultDialog(it, onDismissResult) }
    }
}

/** Loads with [load] and shows a spinner, the error, or [content] with the result. */
@Composable
private fun <T> Loading(load: suspend () -> T, content: @Composable (T) -> Unit, error: @Composable (String) -> Unit) {
    var result by remember { mutableStateOf<Result<T>?>(null) }
    LaunchedEffect(Unit) {
        result = try {
            Result.success(load())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    when (val r = result) {
        null -> Row(modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) {
            CircularProgressIndicator()
        }
        else -> r.fold(onSuccess = { content(it) }, onFailure = { error(it.message ?: it.javaClass.simpleName) })
    }
}

@Composable
private fun ConvertPreflightDialog(
    workspaceName: String,
    load: suspend () -> ConversionPreflight,
    onStart: (excludeNodeModules: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var preflight by remember { mutableStateOf<ConversionPreflight?>(null) }
    var excludeNodeModules by remember { mutableStateOf(true) }
    val enoughSpace = preflight?.let { it.freeBytes >= it.totalBytes + it.totalBytes / 10 + SPACE_MARGIN_BYTES } ?: false
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_convert_action)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Loading(
                    load = { load().also { preflight = it } },
                    error = { Text(it, color = MaterialTheme.colorScheme.error) },
                    content = { p ->
                        Text(stringResource(R.string.workspace_convert_preflight_summary, p.fileCount, Formatter.formatShortFileSize(context, p.totalBytes)))
                        p.topLevelBytes.entries.sortedByDescending { it.value }.take(5).forEach { (name, bytes) ->
                            Text(
                                "· $name  ${Formatter.formatShortFileSize(context, bytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                        }
                        if (p.nodeModulesDirs.isNotEmpty()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable { excludeNodeModules = !excludeNodeModules },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = excludeNodeModules, onCheckedChange = { excludeNodeModules = it })
                                Text(stringResource(R.string.workspace_convert_exclude_node_modules, p.nodeModulesDirs.size))
                            }
                        }
                        if (p.skippedCount > 0) Text(stringResource(R.string.workspace_convert_preflight_skipped, p.skippedCount))
                        Text(
                            if (enoughSpace) stringResource(R.string.workspace_convert_preflight_free, Formatter.formatShortFileSize(context, p.freeBytes))
                            else stringResource(
                                R.string.workspace_convert_preflight_no_space,
                                Formatter.formatShortFileSize(context, p.totalBytes + p.totalBytes / 10 + SPACE_MARGIN_BYTES),
                            ),
                            color = if (enoughSpace) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                        )
                        if (p.existingLocalFiles > 0) {
                            Text(
                                stringResource(
                                    R.string.workspace_convert_preflight_existing,
                                    p.existingLocalFiles,
                                    stringResource(R.string.workspace_convert_aside_name, workspaceName),
                                ),
                            )
                        }
                        if (p.resumable) Text(stringResource(R.string.workspace_convert_preflight_resume))
                    },
                )
            }
        },
        confirmButton = {
            Button(
                enabled = preflight != null && enoughSpace,
                shape = MaterialTheme.shapes.medium,
                onClick = { onStart(excludeNodeModules) },
            ) { Text(stringResource(R.string.workspace_convert_start)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun ReconnectDialog(
    hasLocalChanges: suspend () -> Boolean,
    reconnect: suspend (discardLocalCopy: Boolean) -> Unit,
    onSyncFirst: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun runReconnect(discard: Boolean) {
        busy = true
        scope.launch {
            try {
                reconnect(discard)
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
                busy = false
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.workspace_reconnect_action)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Loading(
                    load = {
                        hasLocalChanges().also {
                            // Nothing new on the phone: the PC already has everything, reconnect right away.
                            if (!it) runReconnect(discard = true)
                        }
                    },
                    error = { Text(it, color = MaterialTheme.colorScheme.error) },
                    content = { hasChanges ->
                        when {
                            !hasChanges || busy -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator()
                                Text(stringResource(R.string.workspace_reconnecting))
                            }
                            else -> {
                                Text(stringResource(R.string.workspace_reconnect_changed))
                                Button(onClick = onSyncFirst, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
                                    Text(stringResource(R.string.workspace_reconnect_sync_first))
                                }
                                OutlinedButton(onClick = { runReconnect(discard = false) }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
                                    Text(stringResource(R.string.workspace_reconnect_skip))
                                }
                                Text(
                                    stringResource(R.string.workspace_reconnect_skip_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PushbackPreviewSheet(
    mode: PushbackMode,
    load: suspend () -> PushbackPreview,
    onStart: (previewId: String, unchecked: Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var preview by remember { mutableStateOf<PushbackPreview?>(null) }
    var unchecked by remember { mutableStateOf(emptySet<String>()) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.workspace_pushback_preview_title), style = MaterialTheme.typography.titleMedium)
            Loading(
                load = { load().also { preview = it } },
                error = { Text(it, color = MaterialTheme.colorScheme.error) },
                content = { p ->
                    if (p.items.isEmpty()) {
                        Text(stringResource(R.string.workspace_pushback_nothing))
                        return@Loading
                    }
                    val groups = p.items.groupBy { pushbackGroup(it.action) }.toSortedMap()
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                        groups.forEach { (group, items) ->
                            item(key = "g$group") {
                                val bytes = items.sumOf { it.localSize ?: 0L }
                                Text(
                                    when (group) {
                                        GROUP_UPLOAD -> stringResource(R.string.workspace_pushback_group_upload, Formatter.formatShortFileSize(context, bytes))
                                        GROUP_DELETE -> stringResource(R.string.workspace_pushback_group_delete)
                                        GROUP_CONFLICT -> stringResource(R.string.workspace_pushback_group_conflict)
                                        else -> stringResource(R.string.workspace_pushback_group_pull)
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (group == GROUP_DELETE) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                                )
                            }
                            items(items, key = { it.id }) { item ->
                                PushbackItemRow(
                                    item = item,
                                    checked = item.id !in unchecked,
                                    onCheckedChange = { checked -> unchecked = if (checked) unchecked - item.id else unchecked + item.id },
                                )
                            }
                        }
                    }
                },
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
                val p = preview
                Button(
                    // Reconnecting goes ahead even with nothing to send (content already equal) or everything unchecked.
                    enabled = p != null && (mode == PushbackMode.SYNC_AND_RECONNECT || p.items.size > unchecked.size),
                    shape = MaterialTheme.shapes.medium,
                    onClick = { p?.let { onStart(it.previewId, unchecked) } },
                ) {
                    Text(
                        stringResource(
                            if (mode == PushbackMode.SYNC_AND_RECONNECT) R.string.workspace_reconnect_sync_first
                            else R.string.workspace_pushback_start,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun PushbackItemRow(item: PushbackItemDto, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    val isDir = item.action.endsWith("_DIR")
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onCheckedChange(!checked) }.heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Column(modifier = Modifier.weight(1f)) {
            Text(if (isDir) "${item.path}/" else item.path, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            val size = (item.localSize ?: item.remoteSize)?.takeIf { !isDir }
            if (size != null) {
                Text(Formatter.formatShortFileSize(context, size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ConversionResultDialog(
    report: me.rerere.rikkihub.data.workspace.ConversionReport,
    showLinuxHint: Boolean,
    onDismiss: () -> Unit,
    onOpenLanSync: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_converted_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.workspace_convert_result_downloaded, report.downloadedFiles))
                report.savedAsideName?.let { Text(stringResource(R.string.workspace_convert_result_aside, it)) }
                val skipped = report.skipped.map { (path, reason) -> path to skipReasonText(reason) } +
                    report.vanished.map { it to stringResource(R.string.workspace_skip_vanished) } +
                    report.stillChanging.map { it to stringResource(R.string.workspace_skip_still_changing) } +
                    report.failed.map { (path, error) -> path to "${stringResource(R.string.workspace_skip_failed)}: $error" }
                if (skipped.isNotEmpty()) {
                    Text(stringResource(R.string.workspace_convert_result_skipped), style = MaterialTheme.typography.labelLarge)
                    skipped.take(MAX_LISTED).forEach { (path, why) ->
                        Text("· $path — $why", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (skipped.size > MAX_LISTED) Text("…", style = MaterialTheme.typography.bodySmall)
                }
                if (report.detachedDuplicateLocalBindings > 0) {
                    Text(
                        stringResource(
                            R.string.workspace_convert_result_detached_bindings,
                            report.detachedDuplicateLocalBindings,
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showLinuxHint) {
                    Text(stringResource(R.string.workspace_convert_result_no_linux), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_confirm)) } },
        dismissButton = { TextButton(onClick = onOpenLanSync) { Text(stringResource(R.string.lan_sync_title)) } },
    )
}

@Composable
private fun skipReasonText(reason: String): String = stringResource(
    when (reason) {
        "SYMLINK" -> R.string.workspace_skip_symlink
        "SPECIAL_FILE" -> R.string.workspace_skip_special
        "NAME_TOO_LONG" -> R.string.workspace_skip_name_too_long
        else -> R.string.workspace_skip_permission
    },
)

@Composable
private fun PushbackResultDialog(report: me.rerere.rikkihub.data.workspace.PushbackReport, onDismiss: () -> Unit) {
    val count = { status: PushbackOutcome.Status -> report.outcomes.count { it.status == status.name } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_pushback_result_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        R.string.workspace_pushback_result_counts,
                        count(PushbackOutcome.Status.DONE) + count(PushbackOutcome.Status.KEPT_REMOTE),
                        count(PushbackOutcome.Status.CONFLICT_COPY),
                        report.failedCount,
                        report.uncheckedCount,
                    ),
                )
                if (report.mode == PushbackMode.SYNC_AND_RECONNECT) {
                    Text(
                        stringResource(
                            if (report.reconnected) R.string.workspace_pushback_result_reconnected
                            else R.string.workspace_pushback_result_not_reconnected,
                        ),
                    )
                }
                if (report.reconnected && report.uncheckedCount > 0) {
                    Text(stringResource(R.string.workspace_pushback_result_unchecked_kept, report.uncheckedCount))
                }
                report.outcomes.filter { it.status == PushbackOutcome.Status.CONFLICT_COPY.name }.take(MAX_LISTED).forEach {
                    Text("· ${it.path} → ${it.conflictCopy}", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                report.outcomes.filter { it.status == PushbackOutcome.Status.FAILED.name || it.status == PushbackOutcome.Status.LOCKED.name }
                    .take(MAX_LISTED).forEach {
                        val why = when {
                            it.status == PushbackOutcome.Status.LOCKED.name -> stringResource(R.string.workspace_pushback_reason_locked)
                            it.reason == PushbackOutcome.REASON_LOCAL_CHANGED -> stringResource(R.string.workspace_pushback_reason_local_changed)
                            it.reason == PushbackOutcome.REASON_REMOTE_CHANGED -> stringResource(R.string.workspace_pushback_reason_remote_changed)
                            else -> it.reason.orEmpty()
                        }
                        Text(
                            "· ${it.path} — $why",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_confirm)) } },
    )
}

private const val GROUP_UPLOAD = 0
private const val GROUP_DELETE = 1
private const val GROUP_CONFLICT = 2
private const val GROUP_PULL = 3
private const val MAX_LISTED = 50
private const val SPACE_MARGIN_BYTES = 200L * 1024 * 1024

private fun pushbackGroup(action: String): Int = when (PushbackAction.valueOf(action)) {
    PushbackAction.UPLOAD_NEW, PushbackAction.UPLOAD_MODIFIED, PushbackAction.CREATE_REMOTE_DIR -> GROUP_UPLOAD
    PushbackAction.DELETE_REMOTE, PushbackAction.DELETE_REMOTE_DIR -> GROUP_DELETE
    PushbackAction.CONFLICT -> GROUP_CONFLICT
    PushbackAction.PULL, PushbackAction.DELETE_LOCAL, PushbackAction.CREATE_LOCAL_DIR, PushbackAction.DELETE_LOCAL_DIR -> GROUP_PULL
}
