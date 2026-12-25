package me.rerere.rikkihub.ui.pages.backup.tabs

import me.rerere.rikkihub.ui.pages.backup.BackupItemChoices
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.WebDavConfig
import me.rerere.rikkihub.data.sync.remoteReason
import me.rerere.rikkihub.data.sync.webdav.WebDavBackupItem
import me.rerere.rikkihub.data.sync.webdav.backupLocation
import me.rerere.rikkihub.data.sync.webdav.isConfigured
import me.rerere.rikkihub.data.sync.webdav.remote
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.backup.BackupVM
import me.rerere.rikkihub.ui.pages.backup.WorkspaceBackupNotice
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.toLocalDateTime
import java.time.Instant

@Composable
fun WebDavTab(
    vm: BackupVM,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val deviceState by vm.deviceState.collectAsStateWithLifecycle()
    val webDavConfig = settings.webDavConfig
    val backupItemsState by vm.webDavBackupItems.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deletingRemote by vm.deletingRemote.collectAsStateWithLifecycle()
    var showBackupFiles by remember { mutableStateOf(false) }
    // 位置一变，已经打开的确认框就关掉
    var deleteTarget by remember(webDavConfig.remote()) { mutableStateOf<Pair<WebDavConfig, WebDavBackupItem>?>(null) }

    // 在最新的配置上只改这一项（快速输入时不会被旧快照覆盖）
    fun updateWebDavConfig(transform: (WebDavConfig) -> WebDavConfig) {
        vm.updateSettings { latest -> latest.copy(webDavConfig = transform(latest.webDavConfig)) }
    }

    val lastBackupText = if (settings.backupReminderConfig.lastBackupTime == 0L) {
        stringResource(R.string.backup_page_reminder_no_record)
    } else {
        stringResource(
            R.string.backup_page_reminder_last_time,
            Instant.ofEpochMilli(settings.backupReminderConfig.lastBackupTime).toLocalDateTime()
        )
    }
    val encryptionSummary = stringResource(
        if (deviceState.encryption.enabled) R.string.backup_enc_status_on
        else R.string.backup_enc_status_off
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BackupStatusCard(
                title = stringResource(R.string.backup_page_webdav_backup),
                lastBackupText = lastBackupText,
                fileSummaryText = remoteFilesSummary(backupItemsState),
                encryptionSummaryText = encryptionSummary,
            )

            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_webdav_server_address)) },
                    supportingContent = {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = webDavConfig.url,
                            onValueChange = { updateWebDavConfig { current -> current.copy(url = it.trim()) } },
                            placeholder = { Text("https://example.com/dav") },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_username)) },
                    supportingContent = {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = webDavConfig.username,
                            onValueChange = {
                                updateWebDavConfig { current -> current.copy(username = it.trim()) }
                            },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_password)) },
                    supportingContent = {
                        var passwordVisible by remember { mutableStateOf(false) }
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = webDavConfig.password,
                            onValueChange = { updateWebDavConfig { current -> current.copy(password = it.trim()) } },
                            visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                val image = if (passwordVisible) HugeIcons.ViewOff else HugeIcons.View
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(
                                        imageVector = image,
                                        contentDescription = stringResource(if (passwordVisible) R.string.hide_password else R.string.show_password),
                                    )
                                }
                            },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_path)) },
                    supportingContent = {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = webDavConfig.path,
                            onValueChange = { updateWebDavConfig { current -> current.copy(path = it.trim()) } },
                            singleLine = true
                        )
                    },
                )
            }

            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_backup_items)) },
                    supportingContent = {
                        BackupItemChoices(
                            records = WebDavConfig.BackupItem.DATABASE,
                            attachments = WebDavConfig.BackupItem.FILES,
                            selected = webDavConfig.items,
                        ) { item, checked ->
                            updateWebDavConfig { current ->
                                current.copy(items = if (checked) current.items + item else current.items - item)
                            }
                        }
                        WorkspaceBackupNotice()
                    },
                )
            }
        }

        HorizontalDivider()
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
        ) {
            OutlinedButton(
                onClick = {
                    scope.launch {
                        try {
                            vm.testWebDav()
                            toaster.show(
                                context.getString(R.string.backup_page_connection_success),
                                type = ToastType.Success
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            toaster.show(
                                context.getString(
                                    R.string.backup_page_connection_failed,
                                    e.remoteReason()
                                ),
                                type = ToastType.Error
                            )
                        }
                    }
                },
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(stringResource(R.string.backup_page_test_connection))
            }
            OutlinedButton(
                onClick = {
                    vm.loadBackupFileItems()
                    showBackupFiles = true
                },
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(stringResource(R.string.backup_page_restore))
            }
            RemoteBackupButton(vm, { vm.settings.value.webDavConfig }) { config, password ->
                vm.backup(config, password)
                vm.reloadWebDavBackups(config)
            }
        }
    }

    if (showBackupFiles) {
        RemoteBackupSheet(
            title = stringResource(R.string.backup_page_webdav_backup_files),
            configured = webDavConfig.isConfigured,
            location = { it.backupLocation },
            state = backupItemsState,
            itemKey = { it.href },
            onLoad = vm::loadBackupFileItems,
            onDismiss = { showBackupFiles = false },
        ) { source, item ->
            RemoteBackupCard(
                name = item.displayName,
                encrypted = item.isEncrypted,
                lastModified = item.lastModified,
                size = item.size,
                deleting = (source.remote() to item.href) in deletingRemote,
                onDelete = { deleteTarget = source to item },
                onRestore = {
                    if (showBackupFiles) {
                        showBackupFiles = false
                        scope.launch {
                            try {
                                vm.startWebDavRestore(source, item)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                toaster.showRemoteRestoreFailure(context, e)
                            }
                        }
                    }
                },
            )
        }
    }

    deleteTarget?.let { (source, item) ->
        DeleteRemoteBackupDialog(
            name = item.displayName,
            lastModified = item.lastModified,
            size = item.size,
            location = source.backupLocation,
            onDismiss = { deleteTarget = null },
            onConfirm = {
                if (deleteTarget != null) {
                    deleteTarget = null
                    vm.deleteWebDavBackupFile(source, item)
                }
            },
        )
    }
}

@Composable
private fun BackupStatusCard(
    title: String,
    lastBackupText: String,
    fileSummaryText: String,
    encryptionSummaryText: String,
) {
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
                        text = fileSummaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = encryptionSummaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
        )
    }
}
