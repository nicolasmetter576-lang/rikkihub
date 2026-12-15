package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteDraft
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteStatus
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshDirectoryEntry
import me.rerere.workspace.ssh.SshHostKeyChangedException
import me.rerere.workspace.ssh.SshHostKeyUntrustedException
import me.rerere.workspace.ssh.SshProbeResult
import me.rerere.workspace.ssh.SshSecret

private sealed interface TofuPrompt {
    val endpointLabel: String
    val fingerprint: String
    val keyType: String

    data class Untrusted(
        override val endpointLabel: String,
        override val fingerprint: String,
        override val keyType: String,
        val onAccepted: (fingerprint: String, keyType: String) -> Unit,
    ) : TofuPrompt

    data class Changed(
        override val endpointLabel: String,
        val expectedFingerprint: String,
        override val fingerprint: String,
        override val keyType: String,
        val onAccepted: (fingerprint: String, keyType: String) -> Unit,
    ) : TofuPrompt
}

internal fun normalizeRemoteEndpointKey(host: String, portText: String): String? {
    val h = host.trim().lowercase()
    val p = portText.trim().toIntOrNull()
    if (h.isEmpty() || p == null || p !in 1..65535) return null
    return "$h:$p"
}

internal data class EndpointHostKeyPin(
    val endpointKey: String,
    val fingerprint: String,
    val keyType: String?,
)

internal fun resolveEffectiveHostKeyPin(
    currentEndpointKey: String?,
    verifiedPin: EndpointHostKeyPin?,
    initialPin: EndpointHostKeyPin?,
): EndpointHostKeyPin? {
    if (currentEndpointKey == null) return null
    if (verifiedPin != null && verifiedPin.endpointKey == currentEndpointKey) return verifiedPin
    if (initialPin != null && initialPin.endpointKey == currentEndpointKey) return initialPin
    return null
}

internal const val MAX_PRIVATE_KEY_IMPORT_BYTES = 256 * 1024

internal fun readBoundedPrivateKeyText(
    stream: InputStream,
    maxBytes: Int = MAX_PRIVATE_KEY_IMPORT_BYTES,
    checkCancelled: () -> Unit = {},
): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8 * 1024)
    var total = 0
    while (true) {
        checkCancelled()
        val read = stream.read(buf)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            throw IllegalArgumentException("Private key file exceeds ${maxBytes / 1024} KB limit")
        }
        out.write(buf, 0, read)
    }
    val bytes = out.toByteArray()
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
            .trim()
    } catch (_: CharacterCodingException) {
        throw IllegalArgumentException("Selected file is not valid UTF-8 text")
    }
    if (text.isEmpty()) {
        throw IllegalArgumentException("Selected private key file is empty")
    }
    return text
}

private enum class RemoteDialogBusyOp { NONE, PROBE, SAVE, UNBIND, IMPORT_KEY }

@Composable
internal fun WorkspaceRemoteConfigDialog(
    title: String,
    workspaceId: String?,
    initialStatus: WorkspaceRemoteStatus?,
    allowUnbind: Boolean,
    onTestAndBrowse: suspend (
        draft: WorkspaceRemoteDraft,
        secret: SshSecret?,
        browsePath: String?,
        acceptNew: Boolean,
        acceptChangedFingerprint: String?,
    ) -> SshProbeResult,
    onSave: suspend (draft: WorkspaceRemoteDraft, secret: SshSecret?) -> Unit,
    onUnbind: (suspend () -> Unit)? = null,
    notice: String? = null,
    extraActions: (@Composable () -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val existing = initialStatus?.config
    val hasExistingSecret = initialStatus?.hasSecret == true

    var host by rememberSaveable(workspaceId, existing?.host) { mutableStateOf(existing?.host.orEmpty()) }
    var portText by rememberSaveable(workspaceId, existing?.port) { mutableStateOf((existing?.port ?: 22).toString()) }
    var username by rememberSaveable(workspaceId, existing?.username) { mutableStateOf(existing?.username.orEmpty()) }
    var authTypeName by rememberSaveable(workspaceId, existing?.authType) {
        mutableStateOf(existing?.authType ?: SshAuthType.PASSWORD.name)
    }
    val authType = runCatching { SshAuthType.valueOf(authTypeName) }.getOrDefault(SshAuthType.PASSWORD)

    var password by remember { mutableStateOf("") }
    var privateKeyPem by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var remotePath by rememberSaveable(workspaceId, existing?.remotePath) {
        mutableStateOf(existing?.remotePath ?: "~")
    }
    val initialPin = remember(workspaceId, existing?.host, existing?.port, existing?.trustedFingerprint, existing?.trustedKeyType) {
        val fp = existing?.trustedFingerprint?.trim()?.takeIf { it.isNotEmpty() }
        val key = existing?.let { normalizeRemoteEndpointKey(it.host, it.port.toString()) }
        if (fp != null && key != null) EndpointHostKeyPin(key, fp, existing.trustedKeyType?.trim()?.takeIf { it.isNotEmpty() }) else null
    }
    var verifiedEndpointKey by rememberSaveable(workspaceId, existing?.host, existing?.port, existing?.trustedFingerprint) {
        mutableStateOf(initialPin?.endpointKey)
    }
    var verifiedFingerprint by rememberSaveable(workspaceId, existing?.trustedFingerprint) {
        mutableStateOf(initialPin?.fingerprint)
    }
    var verifiedKeyType by rememberSaveable(workspaceId, existing?.trustedKeyType) {
        mutableStateOf(initialPin?.keyType)
    }
    val verifiedPin = remember(verifiedEndpointKey, verifiedFingerprint, verifiedKeyType) {
        val ek = verifiedEndpointKey
        val fp = verifiedFingerprint?.takeIf { it.isNotBlank() }
        if (ek != null && fp != null) EndpointHostKeyPin(ek, fp, verifiedKeyType?.takeIf { it.isNotBlank() }) else null
    }
    val currentEndpointKey = normalizeRemoteEndpointKey(host, portText)
    val effectivePin = resolveEffectiveHostKeyPin(currentEndpointKey, verifiedPin, initialPin)

    var activeOp by remember { mutableStateOf(RemoteDialogBusyOp.NONE) }
    var activeOpToken by remember { mutableStateOf(0L) }
    val busy = activeOp != RemoteDialogBusyOp.NONE
    var pendingKeyImportContext by remember { mutableStateOf<Pair<String?, String>?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var tofuPrompt by remember { mutableStateOf<TofuPrompt?>(null) }
    var browseResult by remember { mutableStateOf<SshProbeResult?>(null) }
    var confirmUnbind by remember { mutableStateOf(false) }

    fun beginOp(op: RemoteDialogBusyOp): Long {
        val nextToken = activeOpToken + 1L
        activeOpToken = nextToken
        activeOp = op
        return nextToken
    }

    fun endOp(token: Long) {
        if (activeOpToken == token) {
            activeOp = RemoteDialogBusyOp.NONE
        }
    }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val expectedCtx = pendingKeyImportContext
        pendingKeyImportContext = null
        if (uri == null || busy) return@rememberLauncherForActivityResult
        if (expectedCtx != null && (expectedCtx.first != workspaceId || expectedCtx.second != authTypeName)) {
            return@rememberLauncherForActivityResult
        }
        val token = beginOp(RemoteDialogBusyOp.IMPORT_KEY)
        errorMessage = null
        statusMessage = null
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    val ctx = currentCoroutineContext()
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Unable to open selected file")
                    stream.use { readBoundedPrivateKeyText(it) { ctx.ensureActive() } }
                }
                privateKeyPem = text
            } catch (e: CancellationException) {
                throw e
            } catch (err: Throwable) {
                errorMessage = err.message ?: err.javaClass.simpleName
            } finally {
                endOp(token)
            }
        }
    }

    fun currentDraft(pin: EndpointHostKeyPin? = effectivePin): WorkspaceRemoteDraft =
        WorkspaceRemoteDraft(
            host = host.trim(),
            port = portText.trim().toIntOrNull() ?: 22,
            username = username.trim(),
            authType = authType,
            remotePath = remotePath.trim().ifEmpty { "~" },
            trustedFingerprint = pin?.fingerprint?.takeIf { it.isNotBlank() },
            trustedKeyType = pin?.keyType?.takeIf { it.isNotBlank() },
        )

    fun currentSecretInput(): SshSecret? = when (authType) {
        SshAuthType.PASSWORD -> password.takeIf { it.isNotEmpty() }?.let { SshSecret.Password(it) }
        SshAuthType.PRIVATE_KEY -> privateKeyPem.takeIf { it.isNotBlank() }?.let {
            SshSecret.PrivateKey(it.trim(), passphrase.takeIf { p -> p.isNotEmpty() })
        }
    }

    fun validateInputs(requireRemotePath: Boolean = true): String? {
        val portNum = portText.trim().toIntOrNull()
        if (host.trim().isEmpty()) return "Host is required"
        if (portNum == null || portNum !in 1..65535) return "Port must be 1..65535"
        if (username.trim().isEmpty()) return "Username is required"
        val hasSecret = currentSecretInput() != null ||
            (hasExistingSecret && workspaceId != null && existing?.authType == authType.name)
        if (!hasSecret) return "Password or Private Key is required"
        if (requireRemotePath && remotePath.trim().isEmpty()) return "Remote folder path is required"
        return null
    }

    suspend fun runProbeWithTofu(
        draftSnapshot: WorkspaceRemoteDraft,
        secretSnapshot: SshSecret?,
        endpointKeySnapshot: String,
        browsePath: String?,
        acceptChangedFingerprint: String?,
        onSuccess: (SshProbeResult) -> Unit,
    ) {
        val token = beginOp(RemoteDialogBusyOp.PROBE)
        errorMessage = null
        statusMessage = null
        val endpointLabel = "${draftSnapshot.username}@${draftSnapshot.host}:${draftSnapshot.port}"
        try {
            val res = onTestAndBrowse(
                draftSnapshot,
                secretSnapshot,
                browsePath,
                false,
                acceptChangedFingerprint,
            )
            verifiedEndpointKey = endpointKeySnapshot
            verifiedFingerprint = res.fingerprint
            verifiedKeyType = res.keyType
            if (browsePath == null && res.resolvedPath.isNotBlank()) {
                remotePath = res.resolvedPath
            }
            onSuccess(res)
        } catch (e: CancellationException) {
            throw e
        } catch (untrusted: SshHostKeyUntrustedException) {
            tofuPrompt = TofuPrompt.Untrusted(
                endpointLabel = endpointLabel,
                fingerprint = untrusted.fingerprint,
                keyType = untrusted.keyType,
                onAccepted = { fp, _ ->
                    scope.launch {
                        runProbeWithTofu(
                            draftSnapshot = draftSnapshot,
                            secretSnapshot = secretSnapshot,
                            endpointKeySnapshot = endpointKeySnapshot,
                            browsePath = browsePath,
                            acceptChangedFingerprint = fp,
                            onSuccess = onSuccess,
                        )
                    }
                },
            )
        } catch (changed: SshHostKeyChangedException) {
            tofuPrompt = TofuPrompt.Changed(
                endpointLabel = endpointLabel,
                expectedFingerprint = changed.expectedFingerprint,
                fingerprint = changed.actualFingerprint,
                keyType = changed.keyType,
                onAccepted = { fp, _ ->
                    scope.launch {
                        runProbeWithTofu(
                            draftSnapshot = draftSnapshot,
                            secretSnapshot = secretSnapshot,
                            endpointKeySnapshot = endpointKeySnapshot,
                            browsePath = browsePath,
                            acceptChangedFingerprint = fp,
                            onSuccess = onSuccess,
                        )
                    }
                },
            )
        } catch (t: Throwable) {
            errorMessage = t.message ?: t.javaClass.simpleName
        } finally {
            endOp(token)
        }
    }

    fun performSave(
        draftSnapshot: WorkspaceRemoteDraft? = null,
        secretSnapshot: SshSecret? = null,
        endpointKeySnapshot: String? = null,
        acceptChangedFp: String? = null,
    ) {
        val draft: WorkspaceRemoteDraft
        val secret: SshSecret?
        val epKey: String
        if (draftSnapshot == null || endpointKeySnapshot == null) {
            val localErr = validateInputs(requireRemotePath = true)
            if (localErr != null) {
                errorMessage = localErr
                return
            }
            epKey = normalizeRemoteEndpointKey(host, portText) ?: run {
                errorMessage = "Port must be 1..65535"
                return
            }
            draft = currentDraft()
            secret = currentSecretInput()
        } else {
            draft = draftSnapshot
            secret = secretSnapshot
            epKey = endpointKeySnapshot
        }
        val endpointLabel = "${draft.username}@${draft.host}:${draft.port}"
        val token = beginOp(RemoteDialogBusyOp.SAVE)
        errorMessage = null
        statusMessage = null
        scope.launch {
            try {
                // Ensure host key is verified/pinned and remote path is expanded before saving credentials.
                val needsProbe = draft.trustedFingerprint.isNullOrBlank() ||
                    acceptChangedFp != null ||
                    verifiedPin?.endpointKey != epKey ||
                    !me.rerere.workspace.ssh.SshRemotePaths.isAbsoluteRemotePath(draft.remotePath)
                var pinnedFp = draft.trustedFingerprint
                var pinnedKt = draft.trustedKeyType
                var resolvedRemotePath = draft.remotePath
                if (needsProbe) {
                    val probe = onTestAndBrowse(
                        draft,
                        secret,
                        draft.remotePath,
                        false,
                        acceptChangedFp,
                    )
                    pinnedFp = probe.fingerprint
                    pinnedKt = probe.keyType
                    if (probe.resolvedPath.isNotBlank()) {
                        resolvedRemotePath = probe.resolvedPath
                        remotePath = probe.resolvedPath
                    }
                    verifiedEndpointKey = epKey
                    verifiedFingerprint = pinnedFp
                    verifiedKeyType = pinnedKt
                }
                val finalDraft = draft.copy(
                    remotePath = resolvedRemotePath,
                    trustedFingerprint = pinnedFp,
                    trustedKeyType = pinnedKt,
                )
                onSave(finalDraft, secret)
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (untrusted: SshHostKeyUntrustedException) {
                tofuPrompt = TofuPrompt.Untrusted(
                    endpointLabel = endpointLabel,
                    fingerprint = untrusted.fingerprint,
                    keyType = untrusted.keyType,
                    onAccepted = { fp, _ ->
                        performSave(
                            draftSnapshot = draft,
                            secretSnapshot = secret,
                            endpointKeySnapshot = epKey,
                            acceptChangedFp = fp,
                        )
                    },
                )
            } catch (changed: SshHostKeyChangedException) {
                tofuPrompt = TofuPrompt.Changed(
                    endpointLabel = endpointLabel,
                    expectedFingerprint = changed.expectedFingerprint,
                    fingerprint = changed.actualFingerprint,
                    keyType = changed.keyType,
                    onAccepted = { fp, _ ->
                        performSave(
                            draftSnapshot = draft,
                            secretSnapshot = secret,
                            endpointKeySnapshot = epKey,
                            acceptChangedFp = fp,
                        )
                    },
                )
            } catch (t: Throwable) {
                errorMessage = t.message ?: t.javaClass.simpleName
            } finally {
                endOp(token)
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { next ->
                            if (normalizeRemoteEndpointKey(next, portText) != currentEndpointKey) {
                                statusMessage = null
                                browseResult = null
                                tofuPrompt = null
                            }
                            host = next
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        label = { Text(stringResource(R.string.workspace_remote_host)) },
                        placeholder = { Text(stringResource(R.string.workspace_remote_host_hint)) },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { raw ->
                            val next = raw.filter { ch -> ch.isDigit() }.take(5)
                            if (normalizeRemoteEndpointKey(host, next) != currentEndpointKey) {
                                statusMessage = null
                                browseResult = null
                                tofuPrompt = null
                            }
                            portText = next
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(0.42f),
                        label = { Text(stringResource(R.string.workspace_remote_port)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                }

                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_remote_username)) },
                    singleLine = true,
                )

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    val options = listOf(
                        SshAuthType.PASSWORD to stringResource(R.string.workspace_remote_auth_password),
                        SshAuthType.PRIVATE_KEY to stringResource(R.string.workspace_remote_auth_key),
                    )
                    options.forEachIndexed { idx, (type, label) ->
                        SegmentedButton(
                            enabled = !busy,
                            selected = authType == type,
                            onClick = { authTypeName = type.name },
                            shape = segmentShape(idx, options.size),
                        ) {
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                if (authType == SshAuthType.PASSWORD) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_remote_password)) },
                        placeholder = if (hasExistingSecret && existing?.authType == SshAuthType.PASSWORD.name) {
                            { Text(stringResource(R.string.workspace_remote_password_keep_hint)) }
                        } else null,
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                    )
                } else {
                    OutlinedTextField(
                        value = privateKeyPem,
                        onValueChange = { privateKeyPem = it },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_remote_private_key)) },
                        placeholder = if (hasExistingSecret && existing?.authType == SshAuthType.PRIVATE_KEY.name) {
                            { Text(stringResource(R.string.workspace_remote_private_key_keep_hint)) }
                        } else null,
                        minLines = 3,
                        maxLines = 5,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                pendingKeyImportContext = workspaceId to authTypeName
                                keyPicker.launch(arrayOf("*/*"))
                            },
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Text(stringResource(R.string.workspace_remote_import_key))
                        }
                    }
                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_remote_passphrase)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = remotePath,
                        onValueChange = { remotePath = it },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        label = { Text(stringResource(R.string.workspace_remote_path)) },
                        placeholder = { Text(stringResource(R.string.workspace_remote_path_hint)) },
                        singleLine = true,
                    )
                    FilledTonalButton(
                        enabled = !busy,
                        onClick = {
                            val err = validateInputs(requireRemotePath = false)
                            if (err != null) {
                                errorMessage = err
                                return@FilledTonalButton
                            }
                            val epKey = normalizeRemoteEndpointKey(host, portText) ?: return@FilledTonalButton
                            val draft = currentDraft()
                            val secret = currentSecretInput()
                            scope.launch {
                                runProbeWithTofu(
                                    draftSnapshot = draft,
                                    secretSnapshot = secret,
                                    endpointKeySnapshot = epKey,
                                    browsePath = remotePath.trim().ifEmpty { "~" },
                                    acceptChangedFingerprint = null,
                                ) { res ->
                                    browseResult = res
                                }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.workspace_remote_browse))
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        enabled = !busy,
                        shape = MaterialTheme.shapes.medium,
                        onClick = {
                            val err = validateInputs(requireRemotePath = true)
                            if (err != null) {
                                errorMessage = err
                                return@OutlinedButton
                            }
                            val epKey = normalizeRemoteEndpointKey(host, portText) ?: return@OutlinedButton
                            val draft = currentDraft()
                            val secret = currentSecretInput()
                            scope.launch {
                                runProbeWithTofu(
                                    draftSnapshot = draft,
                                    secretSnapshot = secret,
                                    endpointKeySnapshot = epKey,
                                    browsePath = null,
                                    acceptChangedFingerprint = null,
                                ) { res ->
                                    statusMessage = context.getString(
                                        R.string.workspace_remote_test_ok,
                                        res.directories.size,
                                    )
                                }
                            }
                        },
                    ) {
                        Text(
                            stringResource(
                                if (activeOp == RemoteDialogBusyOp.PROBE) R.string.workspace_remote_testing
                                else R.string.workspace_remote_test,
                            ),
                        )
                    }
                }

                effectivePin?.fingerprint?.let { fp ->
                    Text(
                        text = stringResource(R.string.workspace_remote_fingerprint_label, fp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                errorMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                notice?.let {
                    Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                val showUnbind = allowUnbind && onUnbind != null
                if (showUnbind || extraActions != null) {
                    HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow {
                        extraActions?.invoke()
                        if (showUnbind) {
                            TextButton(
                                enabled = !busy,
                                onClick = { confirmUnbind = true },
                            ) {
                                Text(
                                    text = stringResource(R.string.workspace_remote_action_unbind),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                shape = MaterialTheme.shapes.medium,
                onClick = { performSave() },
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )

    browseResult?.let { currentBrowse ->
        RemoteDirectoryBrowserDialog(
            result = currentBrowse,
            busy = busy,
            onNavigate = { targetDir ->
                val epKey = normalizeRemoteEndpointKey(host, portText) ?: return@RemoteDirectoryBrowserDialog
                val draft = currentDraft()
                val secret = currentSecretInput()
                scope.launch {
                    runProbeWithTofu(
                        draftSnapshot = draft,
                        secretSnapshot = secret,
                        endpointKeySnapshot = epKey,
                        browsePath = targetDir,
                        acceptChangedFingerprint = null,
                    ) { next -> browseResult = next }
                }
            },
            onConfirm = { chosenPath ->
                remotePath = chosenPath
                browseResult = null
            },
            onDismiss = { browseResult = null },
        )
    }

    tofuPrompt?.let { prompt ->
        val endpointLabel = prompt.endpointLabel
        AlertDialog(
            onDismissRequest = { tofuPrompt = null },
            title = {
                Text(
                    stringResource(
                        if (prompt is TofuPrompt.Changed) R.string.workspace_remote_tofu_changed_title
                        else R.string.workspace_remote_tofu_new_title,
                    ),
                )
            },
            text = {
                Text(
                    when (prompt) {
                        is TofuPrompt.Untrusted -> stringResource(
                            R.string.workspace_remote_tofu_new_desc,
                            endpointLabel,
                            prompt.keyType,
                            prompt.fingerprint,
                        )
                        is TofuPrompt.Changed -> stringResource(
                            R.string.workspace_remote_tofu_changed_desc,
                            endpointLabel,
                            prompt.expectedFingerprint,
                            prompt.keyType,
                            prompt.fingerprint,
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val fp = prompt.fingerprint
                        val kt = prompt.keyType
                        val callback = when (prompt) {
                            is TofuPrompt.Untrusted -> prompt.onAccepted
                            is TofuPrompt.Changed -> prompt.onAccepted
                        }
                        tofuPrompt = null
                        callback(fp, kt)
                    },
                ) {
                    Text(stringResource(R.string.workspace_remote_tofu_trust))
                }
            },
            dismissButton = {
                TextButton(onClick = { tofuPrompt = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (confirmUnbind && onUnbind != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmUnbind = false },
            title = { Text(stringResource(R.string.workspace_remote_action_unbind)) },
            text = { Text(stringResource(R.string.workspace_remote_unbind_confirm)) },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (busy) return@TextButton
                        val token = beginOp(RemoteDialogBusyOp.UNBIND)
                        confirmUnbind = false
                        statusMessage = null
                        errorMessage = null
                        scope.launch {
                            try {
                                onUnbind()
                                onDismiss()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                errorMessage = t.message ?: t.javaClass.simpleName
                            } finally {
                                endOp(token)
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.common_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmUnbind = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun RemoteDirectoryBrowserDialog(
    result: SshProbeResult,
    busy: Boolean,
    onNavigate: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val parentPath = remember(result.resolvedPath) { computeParentRemotePath(result.resolvedPath) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_remote_browse_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        parentPath?.let { parent ->
                            IconButton(
                                enabled = !busy,
                                onClick = { onNavigate(parent) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(HugeIcons.ArrowLeft01, contentDescription = null)
                            }
                        }
                        Text(
                            text = result.resolvedPath,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(result.directories, key = { it.path }) { dir: SshDirectoryEntry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(enabled = !busy) { onNavigate(dir.path) }
                                .padding(horizontal = AppSpacing.xs, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Folder01,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = dir.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy,
                shape = MaterialTheme.shapes.medium,
                onClick = { onConfirm(result.resolvedPath) },
            ) {
                Text(stringResource(R.string.workspace_remote_browse_select_current))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

private fun computeParentRemotePath(current: String): String? =
    me.rerere.workspace.ssh.SshRemotePaths.parentRemotePath(current)
