package me.rerere.rikkihub.ui.pages.setting

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Laptop
import me.rerere.hugeicons.stroke.QrCode
import me.rerere.hugeicons.stroke.QrCodeScan
import me.rerere.lansync.DeviceId
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.LanSyncDeviceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.lansync.LanSyncManager
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.QRCode
import me.rerere.rikkihub.ui.components.ui.QRCodeScannerDialog
import me.rerere.rikkihub.ui.components.ui.permission.PermissionLocalNetwork
import me.rerere.rikkihub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkihub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppTopBarHeight
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.compose.koinInject

/** 设置 → 局域网同步：总开关、本机 ID 与二维码、待处理的设备和文件夹、已配对设备。 */
@Composable
fun SettingLanSyncPage() {
    val manager: LanSyncManager = koinInject()
    val workspaceDao: WorkspaceDAO = koinInject()
    val state by manager.state.collectAsStateWithLifecycle()
    val workspaces by workspaceDao.listFlow().collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val toaster = LocalToaster.current
    val copied = stringResource(R.string.copied)

    // 页面开着时（Wi-Fi 下）让引擎跑着，陌生设备和对方共享的文件夹才看得到
    DisposableEffect(manager) {
        val hold = manager.hold()
        onDispose { hold.close() }
    }

    val permissionState = rememberPermissionState(
        permissions = buildSet { if (Build.VERSION.SDK_INT >= 37) add(PermissionLocalNetwork) },
    )
    PermissionManager(permissionState = permissionState)

    var showQr by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<DeviceDraft?>(null) }
    var removing by remember { mutableStateOf<LanSyncDeviceEntity?>(null) }
    var accepting by remember { mutableStateOf<LanSyncManager.PendingFolder?>(null) }
    var nameText by remember { mutableStateOf<String?>(null) }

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
        val settings = state.settings
        val groupModifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
        LazyColumn(
            state = rememberSettingSearchListState(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                CardGroup(modifier = groupModifier) {
                    switchItem(
                        checked = settings?.enabled == true,
                        onCheckedChange = { enabled ->
                            if (enabled && !permissionState.allPermissionsGranted) permissionState.requestPermissions()
                            scope.launch { manager.setEnabled(enabled) }
                        },
                        enabled = settings != null,
                        supportingContent = { Text(lanSyncStatusText(state)) },
                        searchKey = R.string.lan_sync_enable,
                        headlineContent = { Text(stringResource(R.string.lan_sync_enable)) },
                    )
                    switchItem(
                        checked = settings?.keepAlive == true,
                        onCheckedChange = { scope.launch { manager.setKeepAlive(it) } },
                        enabled = settings?.enabled == true,
                        supportingContent = { Text(stringResource(R.string.lan_sync_keep_alive_desc)) },
                        searchKey = R.string.lan_sync_keep_alive,
                        headlineContent = { Text(stringResource(R.string.lan_sync_keep_alive)) },
                    )
                    formItem(
                        headlineContent = { Text(stringResource(R.string.lan_sync_device_name)) },
                        searchKey = R.string.lan_sync_device_name,
                    ) {
                        OutlinedTextField(
                            value = nameText ?: settings?.deviceName?.ifBlank { Build.MODEL } ?: "",
                            onValueChange = { value ->
                                nameText = value
                                if (value.isNotBlank()) scope.launch { manager.setDeviceName(value) }
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                CardGroup(modifier = groupModifier) {
                    item(
                        headlineContent = { Text(stringResource(R.string.lan_sync_my_device_id)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(state.deviceId.orEmpty(), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                Text(stringResource(R.string.lan_sync_my_device_id_desc), style = MaterialTheme.typography.bodySmall)
                            }
                        },
                        trailingContent = {
                            Row {
                                IconButton(onClick = {
                                    clipboard.setText(AnnotatedString(state.deviceId.orEmpty()))
                                    toaster.show(copied)
                                }) { Icon(HugeIcons.Copy01, contentDescription = stringResource(R.string.copy)) }
                                IconButton(onClick = { showQr = true }) {
                                    Icon(HugeIcons.QrCode, contentDescription = stringResource(R.string.lan_sync_show_qr))
                                }
                            }
                        },
                        searchKey = R.string.lan_sync_my_device_id,
                    )
                }
            }

            if (state.pendingDevices.isNotEmpty() || state.pendingFolders.isNotEmpty()) {
                item {
                    CardGroup(modifier = groupModifier, title = { Text(stringResource(R.string.lan_sync_pending)) }) {
                        for ((id, name) in state.pendingDevices) {
                            item(
                                headlineContent = { Text(stringResource(R.string.lan_sync_pending_device, name.ifBlank { id.take(7) })) },
                                supportingContent = { Text(id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) },
                                trailingContent = {
                                    Row {
                                        TextButton(onClick = { manager.ignoreDevice(id) }) { Text(stringResource(R.string.lan_sync_ignore)) }
                                        TextButton(onClick = { editing = DeviceDraft(id = id, name = name, isNew = true) }) {
                                            Text(stringResource(R.string.lan_sync_accept))
                                        }
                                    }
                                },
                            )
                        }
                        for (folder in state.pendingFolders) {
                            item(
                                headlineContent = { Text(stringResource(R.string.lan_sync_pending_folder, folder.deviceName.ifBlank { folder.deviceId.take(7) }, folder.label.ifBlank { folder.folderId })) },
                                supportingContent = { Text(folder.folderId, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) },
                                trailingContent = {
                                    Row {
                                        TextButton(onClick = { manager.ignoreFolder(folder.deviceId, folder.folderId) }) { Text(stringResource(R.string.lan_sync_ignore)) }
                                        TextButton(onClick = { accepting = folder }) { Text(stringResource(R.string.lan_sync_accept)) }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            item {
                CardGroup(modifier = groupModifier, title = { Text(stringResource(R.string.lan_sync_devices)) }) {
                    for (device in state.devices) {
                        val online = state.engine.connected.keys.any { it.toString() == device.deviceId }
                        item(
                            onClick = {
                                editing = DeviceDraft(
                                    id = device.deviceId,
                                    name = device.name,
                                    addresses = manager.addressesOf(device).joinToString("\n"),
                                    paused = device.paused,
                                    isNew = false,
                                )
                            },
                            leadingContent = { Icon(HugeIcons.Laptop, contentDescription = null) },
                            headlineContent = { Text(device.name) },
                            supportingContent = {
                                Text(
                                    stringResource(
                                        when {
                                            device.paused -> R.string.lan_sync_paused
                                            online -> R.string.lan_sync_online
                                            else -> R.string.lan_sync_offline
                                        },
                                    ) + " · " + device.deviceId.take(7),
                                )
                            },
                        )
                    }
                    item(
                        onClick = { editing = DeviceDraft(isNew = true) },
                        leadingContent = { Icon(HugeIcons.Add01, contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.lan_sync_add_device)) },
                        searchKey = R.string.lan_sync_add_device,
                    )
                }
            }
        }
    }

    if (showQr && state.deviceId != null) {
        AlertDialog(
            onDismissRequest = { showQr = false },
            title = { Text(stringResource(R.string.lan_sync_my_device_id)) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    QRCode(value = state.deviceId!!, modifier = Modifier.size(240.dp))
                    Text(state.deviceId!!, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { showQr = false }) { Text(stringResource(R.string.confirm)) } },
        )
    }

    editing?.let { draft ->
        DeviceDialog(
            draft = draft,
            onDismiss = { editing = null },
            onSave = { saved ->
                scope.launch {
                    runCatching {
                        manager.saveDevice(saved.id, saved.name, saved.addresses.lines())
                        if (!saved.isNew) manager.setDevicePaused(DeviceId.parse(saved.id).toString(), saved.paused)
                    }.onSuccess { editing = null }
                        .onFailure { toaster.show(it.message ?: "") }
                }
            },
            onRemove = if (draft.isNew) null else {
                { removing = state.devices.firstOrNull { it.deviceId == draft.id }; editing = null }
            },
        )
    }

    removing?.let { device ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.lan_sync_remove_device)) },
            text = { Text(stringResource(R.string.lan_sync_remove_device_confirm, device.name)) },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    scope.launch { manager.removeDevice(device.deviceId) }
                }) { Text(stringResource(R.string.lan_sync_remove_device)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    accepting?.let { offer ->
        val shared = state.folders.map { it.workspaceId }.toSet()
        val free = workspaces.filter { !it.remoteEnabled && it.id !in shared }
        AcceptFolderDialog(
            free = free,
            onDismiss = { accepting = null },
            onPick = { workspace ->
                accepting = null
                scope.launch {
                    runCatching {
                        if (state.devices.none { it.deviceId == offer.deviceId }) manager.saveDevice(offer.deviceId, offer.deviceName)
                        manager.acceptFolder(offer.deviceId, offer.folderId, offer.label, workspace.id)
                    }.onFailure { toaster.show(it.message ?: "") }
                }
            },
        )
    }
}

private data class DeviceDraft(
    val id: String = "",
    val name: String = "",
    val addresses: String = "dynamic",
    val paused: Boolean = false,
    val isNew: Boolean,
)

@Composable
private fun DeviceDialog(
    draft: DeviceDraft,
    onDismiss: () -> Unit,
    onSave: (DeviceDraft) -> Unit,
    onRemove: (() -> Unit)?,
) {
    var value by remember(draft) { mutableStateOf(draft) }
    var scanning by remember { mutableStateOf(false) }
    val toaster = LocalToaster.current
    val validId = remember(value.id) { runCatching { DeviceId.parse(value.id) }.isSuccess }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (draft.isNew) R.string.lan_sync_add_device else R.string.lan_sync_devices)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = value.id,
                    onValueChange = { value = value.copy(id = it.trim()) },
                    label = { Text(stringResource(R.string.lan_sync_device_id)) },
                    isError = value.id.isNotEmpty() && !validId,
                    supportingText = if (value.id.isNotEmpty() && !validId) {
                        { Text(stringResource(R.string.lan_sync_invalid_device_id)) }
                    } else null,
                    enabled = draft.isNew,
                    trailingIcon = if (draft.isNew) {
                        {
                            IconButton(onClick = { scanning = true }) {
                                Icon(HugeIcons.QrCodeScan, contentDescription = stringResource(R.string.lan_sync_scan_qr))
                            }
                        }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = value.name,
                    onValueChange = { value = value.copy(name = it) },
                    label = { Text(stringResource(R.string.lan_sync_device_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = value.addresses,
                    onValueChange = { value = value.copy(addresses = it) },
                    label = { Text(stringResource(R.string.lan_sync_addresses)) },
                    supportingText = { Text(stringResource(R.string.lan_sync_addresses_desc)) },
                    minLines = 1,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!draft.isNew) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.lan_sync_pause_device), modifier = Modifier.weight(1f))
                        Switch(checked = value.paused, onCheckedChange = { value = value.copy(paused = it) })
                    }
                }
                if (onRemove != null) {
                    TextButton(onClick = onRemove) {
                        Text(stringResource(R.string.lan_sync_remove_device), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(value) }, enabled = validId) { Text(stringResource(R.string.common_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
    if (scanning) {
        QRCodeScannerDialog(
            onResult = { text ->
                scanning = false
                value = value.copy(id = text.trim())
            },
            onPermissionDenied = { scanning = false },
            onError = {
                scanning = false
                toaster.show(it.message ?: "")
            },
            onDismissRequest = { scanning = false },
        )
    }
}

@Composable
private fun AcceptFolderDialog(free: List<WorkspaceEntity>, onDismiss: () -> Unit, onPick: (WorkspaceEntity) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.lan_sync_choose_workspace)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.lan_sync_choose_workspace_desc), style = MaterialTheme.typography.bodySmall)
                if (free.isEmpty()) Text(stringResource(R.string.lan_sync_no_free_workspace))
                for (workspace in free) {
                    TextButton(onClick = { onPick(workspace) }, modifier = Modifier.fillMaxWidth()) { Text(workspace.name) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun lanSyncStatusText(state: LanSyncManager.State): String = when {
    state.settings?.enabled != true -> stringResource(R.string.lan_sync_status_off)
    state.missingPermission -> stringResource(R.string.lan_sync_status_missing_permission)
    state.engine.listenError != null -> stringResource(R.string.lan_sync_port_busy, state.engine.listenError!!)
    state.running -> stringResource(R.string.lan_sync_status_running, state.engine.connected.size)
    else -> stringResource(R.string.lan_sync_status_idle)
}
