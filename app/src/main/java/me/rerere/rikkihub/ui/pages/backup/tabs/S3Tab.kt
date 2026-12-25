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
import me.rerere.rikkihub.ui.components.ui.Switch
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
import me.rerere.rikkihub.data.sync.S3BackupItem
import me.rerere.rikkihub.data.sync.s3.S3Config
import me.rerere.rikkihub.data.sync.backupLocation
import me.rerere.rikkihub.data.sync.isConfigured
import me.rerere.rikkihub.data.sync.remote
import me.rerere.rikkihub.data.sync.remoteReason
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.backup.BackupVM
import me.rerere.rikkihub.ui.pages.backup.WorkspaceBackupNotice
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.toLocalDateTime
import java.time.Instant

@Composable
fun S3Tab(
    vm: BackupVM,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val deviceState by vm.deviceState.collectAsStateWithLifecycle()
    val s3Config = settings.s3Config
    val backupItemsState by vm.s3BackupItems.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deletingRemote by vm.deletingRemote.collectAsStateWithLifecycle()
    var showBackupFiles by remember { mutableStateOf(false) }
    // 位置一变，已经打开的确认框就关掉
    var deleteTarget by remember(s3Config.remote()) { mutableStateOf<Pair<S3Config, S3BackupItem>?>(null) }

    // 在最新的配置上只改这一项（快速输入时不会被旧快照覆盖）
    fun updateS3Config(transform: (S3Config) -> S3Config) {
        vm.updateSettings { latest -> latest.copy(s3Config = transform(latest.s3Config)) }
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
                title = stringResource(R.string.backup_page_s3_backup),
                lastBackupText = lastBackupText,
                fileSummaryText = remoteFilesSummary(backupItemsState),
                encryptionSummaryText = encryptionSummary,
            )

            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_endpoint)) },
                    supportingContent = {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.endpoint,
                            onValueChange = { updateS3Config { current -> current.copy(endpoint = it.trim()) } },
                            placeholder = { Text("https://s3.amazonaws.com") },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_access_key_id)) },
                    supportingContent = {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.accessKeyId,
                            onValueChange = { updateS3Config { current -> current.copy(accessKeyId = it.trim()) } },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_secret_access_key)) },
                    supportingContent = {
                        var passwordVisible by remember { mutableStateOf(false) }
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.secretAccessKey,
                            onValueChange = { updateS3Config { current -> current.copy(secretAccessKey = it.trim()) } },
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
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_bucket)) },
                    supportingContent = {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.bucket,
                            onValueChange = { updateS3Config { current -> current.copy(bucket = it.trim()) } },
                            placeholder = { Text("my-bucket") },
                            singleLine = true
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_path_style)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_s3_path_style_desc)) },
                    trailingContent = {
                        Switch(
                            checked = s3Config.pathStyle,
                            onCheckedChange = { updateS3Config { current -> current.copy(pathStyle = it) } },
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_region)) },
                    supportingContent = {
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.region,
                            onValueChange = { updateS3Config { current -> current.copy(region = it.trim()) } },
                            placeholder = { Text("auto") },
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
                            records = S3Config.BackupItem.DATABASE,
                            attachments = S3Config.BackupItem.FILES,
                            selected = s3Config.items,
                        ) { item, checked ->
                            updateS3Config { current ->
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
                            vm.testS3()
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
                    vm.loadS3BackupFileItems()
                    showBackupFiles = true
                },
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(stringResource(R.string.backup_page_restore))
            }

            RemoteBackupButton(vm, { vm.settings.value.s3Config }) { config, password ->
                vm.backupToS3(config, password)
                vm.reloadS3Backups(config)
            }
        }
    }

    if (showBackupFiles) {
        RemoteBackupSheet(
            title = stringResource(R.string.backup_page_s3_backup_files),
            configured = s3Config.isConfigured,
            location = { it.backupLocation },
            state = backupItemsState,
            itemKey = { it.key },
            onLoad = vm::loadS3BackupFileItems,
            onDismiss = { showBackupFiles = false },
        ) { source, item ->
            RemoteBackupCard(
                name = item.displayName,
                encrypted = item.isEncrypted,
                lastModified = item.lastModified,
                size = item.size,
                deleting = (source.remote() to item.key) in deletingRemote,
                onDelete = { deleteTarget = source to item },
                onRestore = {
                    if (showBackupFiles) {
                        showBackupFiles = false
                        scope.launch {
                            try {
                                vm.startS3Restore(source, item)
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
                    vm.deleteS3BackupFile(source, item)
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
