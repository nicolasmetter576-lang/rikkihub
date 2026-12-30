package me.rerere.rikkihub.ui.pages.backup.tabs

import me.rerere.rikkihub.ui.pages.backup.BackupItemChoices
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import me.rerere.rikkihub.ui.components.ui.LoadingRing
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composables.icons.lucide.Key
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.Lucide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.WebDavConfig
import me.rerere.rikkihub.data.sync.BackupEncryption
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.StickyHeader
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.backup.BackupVM
import me.rerere.rikkihub.ui.pages.backup.WorkspaceBackupNotice
import me.rerere.rikkihub.ui.pages.backup.components.BackupPasswordPromptDialog
import me.rerere.rikkihub.ui.pages.backup.components.SetBackupPasswordDialog
import me.rerere.rikkihub.ui.theme.AppSpacing
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
fun ImportExportTab(
    vm: BackupVM,
) {
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val selectedBackupItems by vm.localBackupItems.collectAsStateWithLifecycle()
    val deviceState by vm.deviceState.collectAsStateWithLifecycle()
    val hasRememberedPwd by vm.hasRememberedPassword.collectAsStateWithLifecycle()
    val encryptionConfig = deviceState.encryption

    var isExporting by remember { mutableStateOf(vm.pendingLocalExport != null) }
    var isImportingThirdParty by remember { mutableStateOf(false) }
    var thirdPartyType by remember { mutableStateOf("") }
    var showImportConfirmDialog by remember { mutableStateOf(false) }

    var showSetPasswordDialog by remember { mutableStateOf(false) }
    var isChangePasswordMode by remember { mutableStateOf(false) }
    var showDisableEncryptionConfirm by remember { mutableStateOf(false) }
    var showRememberPasswordPrompt by remember { mutableStateOf(false) }
    var rememberPromptError by remember { mutableStateOf<String?>(null) }

    fun handleExportUri(uri: Uri?, encrypted: Boolean) {
        val request = vm.pendingLocalExport
        vm.pendingLocalExport = null
        isExporting = false
        if (uri == null) return
        if (request == null || request.encrypted != encrypted) {
            toaster.show(context.getString(R.string.backup_page_selection_expired), type = ToastType.Error)
            return
        }
        isExporting = true
        scope.launch {
            try {
                val missingAvatars = vm.exportToUri(uri, request)
                if (missingAvatars.isNotEmpty()) {
                    toaster.show(
                        context.getString(R.string.backup_page_backup_success_missing_avatars, missingAvatars.size),
                        type = ToastType.Warning,
                    )
                } else {
                    toaster.show(
                        context.getString(R.string.backup_page_backup_success),
                        type = ToastType.Success,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toaster.show(e.message ?: context.getString(R.string.backup_page_unknown_error), type = ToastType.Error)
            } finally {
                isExporting = false
            }
        }
    }

    val createPlainDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> handleExportUri(uri, encrypted = false) }

    val createEncryptedDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> handleExportUri(uri, encrypted = true) }

    val export = rememberBackupAction(vm, { vm.localBackupItems.value }) { items, password ->
        if (isExporting) return@rememberBackupAction
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        vm.pendingLocalExport = BackupVM.LocalExport(items, password)
        isExporting = true
        try {
            if (password == null) {
                createPlainDocumentLauncher.launch("rikkihub_backup_$stamp.zip")
            } else {
                createEncryptedDocumentLauncher.launch("rikkihub_backup_$stamp.${BackupEncryption.EXTENSION}")
            }
        } catch (failure: Exception) {
            vm.pendingLocalExport = null
            isExporting = false
            throw failure
        }
    }
    val busy = isExporting || export == null

    val openLocalBackupLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val items = vm.pendingRestoreItems
        vm.pendingRestoreItems = null
        val sourceUri = uri ?: return@rememberLauncherForActivityResult
        if (items == null) {
            toaster.show(context.getString(R.string.backup_page_selection_expired), type = ToastType.Error)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            runCatching {
                val displayName = resolveDisplayName(context, sourceUri) ?: "backup"
                vm.startLocalRestoreFromUri(sourceUri, displayName, items)
            }.onFailure { e ->
                e.printStackTrace()
                toaster.show(
                    context.getString(R.string.backup_page_restore_failed, e.message ?: ""),
                    type = ToastType.Error,
                )
            }
        }
    }

    val openThirdPartyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val sourceUri = uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            isImportingThirdParty = true
            runCatching {
                when (thirdPartyType) {
                    "chatbox" -> {
                        val result = vm.restoreFromChatBox(sourceUri)
                        toaster.show(
                            context.getString(
                                R.string.backup_page_chatbox_import_done,
                                result.importedConversations,
                                result.importedProviders,
                                result.skippedExistingConversations,
                            ),
                            type = ToastType.Success,
                        )
                    }
                    "cherry" -> {
                        val count = vm.restoreFromCherryStudio(sourceUri)
                        toaster.show(
                            context.getString(R.string.backup_page_cherry_import_done, count),
                            type = ToastType.Success,
                        )
                    }
                }
            }.onFailure { e ->
                e.printStackTrace()
                toaster.show(
                    context.getString(R.string.backup_page_restore_failed, e.message ?: ""),
                    type = ToastType.Error,
                )
            }
            isImportingThirdParty = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(AppSpacing.sm),
    ) {
        stickyHeader {
            StickyHeader {
                Text(stringResource(R.string.backup_page_local_backup_export))
            }
        }

        item {
            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_backup_items)) },
                    supportingContent = {
                        BackupItemChoices(
                            records = WebDavConfig.BackupItem.DATABASE,
                            attachments = WebDavConfig.BackupItem.FILES,
                            selected = selectedBackupItems,
                        ) { item, checked ->
                            val newItems = if (checked) {
                                selectedBackupItems + item
                            } else {
                                selectedBackupItems - item
                            }
                            vm.updateLocalBackupItems(newItems)
                        }
                        WorkspaceBackupNotice()
                    },
                )
                item(
                    onClick = export.takeUnless { isExporting },
                    headlineContent = { Text(stringResource(R.string.backup_page_local_backup_export)) },
                    supportingContent = {
                        Text(
                            if (busy) {
                                stringResource(R.string.backup_page_exporting)
                            } else {
                                stringResource(R.string.backup_page_export_desc)
                            }
                        )
                    },
                    leadingContent = {
                        if (busy) {
                            LoadingRing(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.File01, null)
                        }
                    },
                )

                item(
                    onClick = { showImportConfirmDialog = true },
                    headlineContent = { Text(stringResource(R.string.backup_page_local_backup_import)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_import_desc)) },
                    leadingContent = { Icon(HugeIcons.FileImport, null) },
                )
            }
        }

        stickyHeader {
            StickyHeader {
                Text(stringResource(R.string.backup_enc_section_title))
            }
        }

        item {
            CardGroup {
                switchItem(
                    checked = encryptionConfig.enabled,
                    onCheckedChange = { wantEnable ->
                        if (wantEnable) {
                            isChangePasswordMode = false
                            showSetPasswordDialog = true
                        } else {
                            showDisableEncryptionConfirm = true
                        }
                    },
                    leadingContent = { Icon(Lucide.Lock, contentDescription = null) },
                    supportingContent = {
                        Text(
                            stringResource(
                                if (encryptionConfig.enabled) R.string.backup_enc_enabled_status
                                else R.string.backup_enc_disabled_status
                            )
                        )
                    },
                ) {
                    Text(stringResource(R.string.backup_enc_enable))
                }

                if (encryptionConfig.enabled) {
                    switchItem(
                        checked = encryptionConfig.rememberPasswordOnDevice && hasRememberedPwd,
                        onCheckedChange = { wantRemember ->
                            if (wantRemember) {
                                rememberPromptError = null
                                showRememberPasswordPrompt = true
                            } else {
                                scope.launch { vm.forgetRememberedPassword() }
                            }
                        },
                        supportingContent = { Text(stringResource(R.string.backup_enc_remember_password_desc)) },
                    ) {
                        Text(stringResource(R.string.backup_enc_remember_password))
                    }

                    item(
                        onClick = {
                            isChangePasswordMode = true
                            showSetPasswordDialog = true
                        },
                        leadingContent = { Icon(Lucide.Key, contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.backup_enc_change_password)) },
                    )
                }
            }
        }

        stickyHeader {
            StickyHeader {
                Text(stringResource(R.string.backup_page_import_from_other_app))
            }
        }

        item {
            CardGroup {
                item(
                    onClick = if (!isImportingThirdParty) {
                        {
                            thirdPartyType = "chatbox"
                            openThirdPartyLauncher.launch(arrayOf("application/zip", "*/*"))
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_import_from_chatbox)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_import_chatbox_desc)) },
                    leadingContent = {
                        if (isImportingThirdParty && thirdPartyType == "chatbox") {
                            LoadingRing(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.FileImport, null)
                        }
                    },
                )

                item(
                    onClick = if (!isImportingThirdParty) {
                        {
                            thirdPartyType = "cherry"
                            openThirdPartyLauncher.launch(arrayOf("application/zip", "*/*"))
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_import_from_cherry_studio)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_import_cherry_studio_desc)) },
                    leadingContent = {
                        if (isImportingThirdParty && thirdPartyType == "cherry") {
                            LoadingRing(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.FileImport, null)
                        }
                    },
                )
            }
        }
    }

    if (showImportConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showImportConfirmDialog = false },
            title = { Text(stringResource(R.string.backup_page_local_backup_import)) },
            text = { Text(stringResource(R.string.backup_page_import_overwrite_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showImportConfirmDialog = false
                        // 使用 */* 以允许选择 .rkbackup 加密备份与 .zip 备份
                        vm.pendingRestoreItems = selectedBackupItems
                        openLocalBackupLauncher.launch(arrayOf("*/*"))
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportConfirmDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showSetPasswordDialog) {
        SetBackupPasswordDialog(
            isChange = isChangePasswordMode,
            initialRemember = if (isChangePasswordMode) encryptionConfig.rememberPasswordOnDevice else true,
            onDismiss = { showSetPasswordDialog = false },
            onConfirm = { password, rememberOnDevice ->
                showSetPasswordDialog = false
                scope.launch {
                    runCatching {
                        vm.enableOrChangeEncryption(password, rememberOnDevice)
                        toaster.show(
                            context.getString(
                                if (isChangePasswordMode) R.string.backup_enc_password_updated
                                else R.string.backup_enc_password_saved
                            ),
                            type = ToastType.Success,
                        )
                    }.onFailure { err ->
                        toaster.show(
                            err.message ?: context.getString(R.string.backup_page_unknown_error),
                            type = ToastType.Error,
                        )
                    }
                }
            },
        )
    }

    if (showDisableEncryptionConfirm) {
        AlertDialog(
            onDismissRequest = { showDisableEncryptionConfirm = false },
            title = { Text(stringResource(R.string.backup_enc_disable_confirm_title)) },
            text = { Text(stringResource(R.string.backup_enc_disable_confirm_msg)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDisableEncryptionConfirm = false
                        scope.launch {
                            vm.disableEncryption()
                            toaster.show(
                                context.getString(R.string.backup_enc_disabled_toast),
                                type = ToastType.Info,
                            )
                        }
                    }
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisableEncryptionConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showRememberPasswordPrompt) {
        BackupPasswordPromptDialog(
            title = stringResource(R.string.backup_enc_remember_password),
            description = stringResource(R.string.backup_enc_enter_password_encrypt_desc),
            errorMessage = rememberPromptError,
            onDismiss = { showRememberPasswordPrompt = false },
            onConfirm = { password ->
                scope.launch {
                    if (vm.enableRememberPassword(password)) {
                        showRememberPasswordPrompt = false
                    } else {
                        rememberPromptError = context.getString(R.string.backup_enc_wrong_password)
                    }
                }
            },
        )
    }
}

private fun resolveDisplayName(context: Context, uri: Uri): String? {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
    }
    return uri.lastPathSegment?.substringAfterLast('/')
}
