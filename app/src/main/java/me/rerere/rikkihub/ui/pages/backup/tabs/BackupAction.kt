package me.rerere.rikkihub.ui.pages.backup.tabs

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Upload02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.sync.BackupEncryptionConfig
import me.rerere.rikkihub.data.sync.remoteReason
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.LoadingRing
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.backup.BackupPasswordResolution
import me.rerere.rikkihub.ui.pages.backup.BackupVM
import me.rerere.rikkihub.ui.pages.backup.components.BackupPasswordPromptDialog
import me.rerere.rikkihub.ui.theme.AppIcon

private class PendingPassword<T>(
    val target: T,
    val encryption: BackupEncryptionConfig,
    val showKeystoreWarning: Boolean,
) {
    var verification: Job? = null
}

@Composable
internal fun <T : Any> rememberBackupAction(
    vm: BackupVM,
    selection: () -> T,
    perform: suspend (T, String?) -> Unit,
): (() -> Unit)? {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf<PendingPassword<T>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    fun start(pending: PendingPassword<T>? = null, entered: String? = null) {
        if (busy || prompt !== pending) return
        val target = pending?.target ?: selection()
        val encryption = pending?.encryption ?: vm.deviceState.value.encryption
        // Keep the same destination across the password prompt, including retries.
        busy = true
        val operation = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val password = if (entered != null) {
                    val valid = vm.verifyEnteredBackupPassword(entered)
                    if (!valid) {
                        error = context.getString(R.string.backup_enc_wrong_password)
                        return@launch
                    }
                    prompt = null
                    entered
                } else when (val result = vm.resolveBackupPassword()) {
                    BackupPasswordResolution.NotEncrypted -> null
                    is BackupPasswordResolution.Resolved -> result.password
                    is BackupPasswordResolution.NeedPrompt -> {
                        error = null
                        prompt = PendingPassword(target, encryption, result.showKeystoreWarning)
                        return@launch
                    }
                }
                if (selection() != target || vm.deviceState.value.encryption != encryption) {
                    toaster.show(context.getString(R.string.backup_page_selection_expired), type = ToastType.Error)
                    return@launch
                }
                perform(target, password)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                toaster.show(failure.remoteReason(), type = ToastType.Error)
            } finally {
                busy = false
            }
        }
        pending?.verification = operation
    }

    prompt?.let { request ->
        BackupPasswordPromptDialog(
            title = stringResource(R.string.backup_enc_enter_password_title),
            description = stringResource(
                if (request.showKeystoreWarning) R.string.backup_enc_keystore_unavailable
                else R.string.backup_enc_enter_password_encrypt_desc
            ),
            errorMessage = error,
            checking = busy,
            onDismiss = {
                request.verification?.cancel()
                prompt = null
            },
            onConfirm = { start(request, it) },
        )
    }
    return if (busy) null else ({ start() })
}

@Composable
internal fun <T : Any> RemoteBackupButton(
    vm: BackupVM,
    selection: () -> T,
    upload: suspend (T, String?) -> List<String>,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val start = rememberBackupAction(vm, selection) { target, password ->
        val missingAvatars = upload(target, password)
        if (missingAvatars.isNotEmpty()) {
            toaster.show(
                context.getString(R.string.backup_page_backup_success_missing_avatars, missingAvatars.size),
                type = ToastType.Warning,
            )
        } else {
            toaster.show(context.getString(R.string.backup_page_backup_success), type = ToastType.Success)
        }
    }
    Button(
        enabled = start != null,
        onClick = { start?.invoke() },
        shape = MaterialTheme.shapes.medium,
    ) {
        if (start == null) {
            LoadingRing(Modifier.size(18.dp))
        } else {
            AppIcon(HugeIcons.Upload02, null, Modifier.size(18.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text(stringResource(if (start == null) R.string.backup_page_backing_up else R.string.backup_page_backup_now))
    }
}
