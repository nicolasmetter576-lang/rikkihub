package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.lansync.SyncEngine
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.LanSyncFolderEntity
import me.rerere.rikkihub.data.lansync.LanSyncManager
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import me.rerere.workspace.LanSyncVersions
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.compose.koinInject

/** 工作区 → 局域网同步：共享给哪些设备、类型与同步方式、立即同步、冲突副本、忽略规则、同步留底。 */
@Composable
fun WorkspaceLanSyncPage(workspaceId: String) {
    val manager: LanSyncManager = koinInject()
    val repository: WorkspaceRepository = koinInject()
    val workspaceDao: WorkspaceDAO = koinInject()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val state by manager.state.collectAsStateWithLifecycle()
    val workspace by remember(workspaceId) { workspaceDao.listFlow().map { list -> list.firstOrNull { it.id == workspaceId } } }
        .collectAsStateWithLifecycle(null)
    val folder = state.folderFor(workspaceId)
    val status = folder?.let { state.engine.folders[it.folderId] }
    val copied = stringResource(R.string.copied)
    val restoredText = stringResource(R.string.lan_sync_restored)

    // 冲突副本和留底列表：进页面、同步完、处理完一项后重读
    var refresh by remember { mutableIntStateOf(0) }
    var conflicts by remember { mutableStateOf(emptyList<String>()) }
    var versions by remember { mutableStateOf(emptyList<LanSyncVersions.Version>()) }
    LaunchedEffect(workspaceId, folder?.folderId, status?.state, refresh) {
        conflicts = manager.conflicts(workspaceId)
        versions = if (workspace?.bookMode == true) emptyList() else manager.versions(workspaceId)
    }
    var showConflicts by remember { mutableStateOf(false) }
    var showVersions by remember { mutableStateOf(false) }
    var confirmUnshare by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }

    fun update(change: (LanSyncFolderEntity) -> LanSyncFolderEntity) {
        scope.launch { runCatching { manager.updateFolder(workspaceId, change) }.onFailure { toaster.show(it.message ?: "") } }
    }

    val resultTexts = mapOf(
        LanSyncManager.SyncNowResult.COMPLETE to stringResource(R.string.lan_sync_result_complete),
        LanSyncManager.SyncNowResult.SCANNED to stringResource(R.string.lan_sync_result_scanned),
        LanSyncManager.SyncNowResult.NO_PEER to stringResource(R.string.lan_sync_result_no_peer),
        LanSyncManager.SyncNowResult.TIMEOUT to stringResource(R.string.lan_sync_result_timeout),
        LanSyncManager.SyncNowResult.DISABLED to stringResource(R.string.lan_sync_result_disabled),
        LanSyncManager.SyncNowResult.BUSY to stringResource(R.string.lan_sync_result_busy),
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.lan_sync_title)) },
                navigationIcon = { BackButton() },
                colors = CustomColors.topBarColors,
                expandedHeight = AppTopBarHeight,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        val groupModifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (workspace?.remoteEnabled == true) {
                item {
                    CardGroup(modifier = groupModifier) {
                        item(headlineContent = { Text(stringResource(R.string.lan_sync_remote_unavailable)) })
                    }
                }
                return@LazyColumn
            }
            if (folder == null) {
                item {
                    CardGroup(modifier = groupModifier) {
                        item(
                            headlineContent = { Text(stringResource(R.string.lan_sync_share)) },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(stringResource(R.string.lan_sync_desc))
                                    Text(stringResource(R.string.lan_sync_share_desc))
                                    Button(onClick = {
                                        scope.launch { runCatching { manager.shareWorkspace(workspaceId) }.onFailure { toaster.show(it.message ?: "") } }
                                    }) { Text(stringResource(R.string.lan_sync_share)) }
                                }
                            },
                        )
                    }
                }
                return@LazyColumn
            }

            item {
                CardGroup(modifier = groupModifier) {
                    item(
                        headlineContent = { Text(folderStateText(state, folder, status)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    folder.lastSyncedAt?.let {
                                        stringResource(R.string.lan_sync_last_synced, DateUtils.getRelativeTimeSpanString(it).toString())
                                    } ?: stringResource(R.string.lan_sync_never_synced),
                                )
                                status?.failed?.size?.takeIf { it > 0 }?.let { Text(stringResource(R.string.lan_sync_failed_files, it), color = MaterialTheme.colorScheme.error) }
                                status?.deferred?.size?.takeIf { it > 0 }?.let { Text(stringResource(R.string.lan_sync_deferred_files, it)) }
                                if (folder.folderId in state.watchLimited) Text(stringResource(R.string.lan_sync_watch_limited))
                            }
                        },
                        trailingContent = {
                            Button(
                                enabled = !syncing && folder.folderId !in state.syncing,
                                onClick = {
                                    syncing = true
                                    scope.launch {
                                        val result = runCatching { manager.syncNow(workspaceId) }
                                        syncing = false
                                        refresh++
                                        result.onSuccess { toaster.show(resultTexts.getValue(it)) }.onFailure { toaster.show(it.message ?: "") }
                                    }
                                },
                            ) { Text(stringResource(R.string.lan_sync_sync_now)) }
                        },
                    )
                    switchItem(
                        checked = folder.paused,
                        onCheckedChange = { paused -> update { it.copy(paused = paused) } },
                        headlineContent = { Text(stringResource(R.string.lan_sync_pause)) },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.lan_sync_folder_id)) },
                        supportingContent = { Text(folder.folderId, fontFamily = FontFamily.Monospace) },
                        trailingContent = {
                            IconButton(onClick = {
                                clipboard.setText(AnnotatedString(folder.folderId))
                                toaster.show(copied)
                            }) { Icon(HugeIcons.Copy01, contentDescription = stringResource(R.string.copy)) }
                        },
                    )
                }
            }

            item {
                val shared = manager.devicesOf(folder).toSet()
                CardGroup(modifier = groupModifier, title = { Text(stringResource(R.string.lan_sync_share_with)) }) {
                    if (state.devices.isEmpty()) {
                        item(
                            onClick = { navController.navigate(Screen.SettingLanSync) },
                            headlineContent = { Text(stringResource(R.string.lan_sync_no_devices)) },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                        )
                    }
                    for (device in state.devices) {
                        val checked = device.deviceId in shared
                        fun share(on: Boolean) {
                            scope.launch { manager.setFolderDevice(workspaceId, device.deviceId, on) }
                        }
                        item(
                            onClick = { share(!checked) },
                            leadingContent = { Checkbox(checked = checked, onCheckedChange = ::share) },
                            headlineContent = { Text(device.name) },
                            supportingContent = {
                                val online = state.engine.connected.keys.any { it.toString() == device.deviceId }
                                Text(stringResource(if (online) R.string.lan_sync_online else R.string.lan_sync_offline))
                            },
                        )
                    }
                }
            }

            item {
                CardGroup(modifier = groupModifier) {
                    formItem(headlineContent = { Text(stringResource(R.string.lan_sync_folder_type)) }) {
                        val types = listOf(
                            "send_receive" to R.string.lan_sync_type_send_receive,
                            "send_only" to R.string.lan_sync_type_send_only,
                            "receive_only" to R.string.lan_sync_type_receive_only,
                        )
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            types.forEachIndexed { index, (id, label) ->
                                SegmentedButton(
                                    selected = folder.type == id,
                                    onClick = { update { it.copy(type = id) } },
                                    shape = SegmentedButtonDefaults.itemShape(index, types.size),
                                ) { Text(stringResource(label)) }
                            }
                        }
                    }
                    formItem(
                        headlineContent = { Text(stringResource(R.string.lan_sync_mode)) },
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (folder.syncMode == LanSyncManager.SyncMode.AUTO.id) R.string.lan_sync_mode_auto_desc
                                    else R.string.lan_sync_mode_paused_desc,
                                ),
                            )
                        },
                    ) {
                        val modes = listOf(
                            LanSyncManager.SyncMode.AUTO to R.string.lan_sync_mode_auto,
                            LanSyncManager.SyncMode.SCHEDULED to R.string.lan_sync_mode_scheduled,
                            LanSyncManager.SyncMode.MANUAL to R.string.lan_sync_mode_manual,
                        )
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            modes.forEachIndexed { index, (mode, label) ->
                                SegmentedButton(
                                    selected = folder.syncMode == mode.id,
                                    onClick = { update { it.copy(syncMode = mode.id) } },
                                    shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                                ) { Text(stringResource(label)) }
                            }
                        }
                        if (folder.syncMode == LanSyncManager.SyncMode.SCHEDULED.id) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.lan_sync_interval))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for (minutes in LanSyncManager.INTERVALS) {
                                        FilterChip(
                                            selected = folder.syncIntervalMinutes == minutes,
                                            onClick = { update { it.copy(syncIntervalMinutes = minutes) } },
                                            label = {
                                                Text(
                                                    if (minutes < 60) stringResource(R.string.lan_sync_interval_minutes, minutes)
                                                    else stringResource(R.string.lan_sync_interval_hours, minutes / 60),
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                CardGroup(modifier = groupModifier) {
                    item(
                        onClick = { showConflicts = true },
                        headlineContent = { Text(stringResource(R.string.lan_sync_conflicts)) },
                        supportingContent = {
                            Text(
                                if (conflicts.isEmpty()) stringResource(R.string.lan_sync_no_conflicts)
                                else stringResource(R.string.lan_sync_conflicts_count, conflicts.size),
                            )
                        },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                    item(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    if (!manager.hasIgnoreFile(workspaceId)) repository.createFile(workspaceId, IGNORE_FILE)
                                    navController.navigate(Screen.WorkspaceFileEditor(workspaceId, WorkspaceStorageArea.FILES.name, IGNORE_FILE))
                                }.onFailure { toaster.show(it.message ?: "") }
                            }
                        },
                        headlineContent = { Text(stringResource(R.string.lan_sync_ignore_rules)) },
                        supportingContent = { Text(stringResource(R.string.lan_sync_ignore_rules_desc)) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                    if (workspace?.bookMode != true) {
                        item(
                            onClick = { showVersions = true },
                            headlineContent = { Text(stringResource(R.string.lan_sync_versions)) },
                            supportingContent = { Text(stringResource(R.string.lan_sync_versions_desc)) },
                            trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                        )
                    }
                }
            }

            item {
                TextButton(onClick = { confirmUnshare = true }, modifier = groupModifier) {
                    Text(stringResource(R.string.lan_sync_unshare), color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    if (showConflicts) {
        AlertDialog(
            onDismissRequest = { showConflicts = false },
            title = { Text(stringResource(R.string.lan_sync_conflicts)) },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (conflicts.isEmpty()) item { Text(stringResource(R.string.lan_sync_no_conflicts)) }
                    items(conflicts.size) { index ->
                        val copy = conflicts[index]
                        val original = originalOf(copy)
                        Column {
                            Text(copy, style = MaterialTheme.typography.bodySmall)
                            Row {
                                TextButton(onClick = {
                                    scope.launch {
                                        runCatching { repository.deleteFile(workspaceId, WorkspaceStorageArea.FILES, copy, recursive = false) }
                                            .onFailure { toaster.show(it.message ?: "") }
                                        refresh++
                                    }
                                }) { Text(stringResource(R.string.lan_sync_conflict_keep_original)) }
                                TextButton(onClick = {
                                    scope.launch {
                                        runCatching { repository.moveFile(workspaceId, copy, original, overwrite = true) }
                                            .onFailure { toaster.show(it.message ?: "") }
                                        refresh++
                                    }
                                }) { Text(stringResource(R.string.lan_sync_conflict_use_copy)) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showConflicts = false }) { Text(stringResource(R.string.confirm)) } },
        )
    }

    if (showVersions) {
        AlertDialog(
            onDismissRequest = { showVersions = false },
            title = { Text(stringResource(R.string.lan_sync_versions)) },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (versions.isEmpty()) item { Text(stringResource(R.string.lan_sync_no_versions)) }
                    items(versions.size) { index ->
                        val version = versions[index]
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(version.path, style = MaterialTheme.typography.bodyMedium)
                                Text(DateUtils.getRelativeTimeSpanString(version.savedAt).toString(), style = MaterialTheme.typography.bodySmall)
                            }
                            TextButton(onClick = {
                                scope.launch {
                                    runCatching { manager.restoreVersion(workspaceId, version.name) }
                                        .onSuccess { toaster.show(restoredText) }
                                        .onFailure { toaster.show(it.message ?: "") }
                                }
                            }) { Text(stringResource(R.string.lan_sync_restore)) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showVersions = false }) { Text(stringResource(R.string.confirm)) } },
        )
    }

    if (confirmUnshare) {
        AlertDialog(
            onDismissRequest = { confirmUnshare = false },
            title = { Text(stringResource(R.string.lan_sync_unshare)) },
            text = { Text(stringResource(R.string.lan_sync_unshare_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnshare = false
                    scope.launch { manager.unshareWorkspace(workspaceId) }
                }) { Text(stringResource(R.string.lan_sync_unshare)) }
            },
            dismissButton = { TextButton(onClick = { confirmUnshare = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private const val IGNORE_FILE = ".stignore"

private val CONFLICT_SUFFIX = Regex("""\.sync-conflict-\d{8}-\d{6}-[A-Z2-7]{7}""")

/** `notes/a.sync-conflict-20261208-120803-MFRGGZD.txt` → `notes/a.txt`. */
private fun originalOf(copy: String): String = CONFLICT_SUFFIX.replaceFirst(copy, "")

@Composable
private fun folderStateText(state: LanSyncManager.State, folder: LanSyncFolderEntity, status: SyncEngine.FolderStatus?): String = when {
    folder.paused || status?.state == SyncEngine.FolderState.PAUSED && folder.syncMode == LanSyncManager.SyncMode.AUTO.id ->
        stringResource(R.string.lan_sync_paused)
    folder.folderId in state.syncing && status == null -> stringResource(R.string.lan_sync_status_syncing)
    status == null -> stringResource(R.string.lan_sync_state_not_running)
    status.error != null -> stringResource(R.string.lan_sync_state_error, status.error!!)
    status.state == SyncEngine.FolderState.SCANNING -> stringResource(R.string.lan_sync_state_scanning)
    status.state == SyncEngine.FolderState.SYNCING || status.needFiles > 0 -> stringResource(R.string.lan_sync_state_syncing, status.needFiles)
    else -> stringResource(R.string.lan_sync_state_idle)
}
