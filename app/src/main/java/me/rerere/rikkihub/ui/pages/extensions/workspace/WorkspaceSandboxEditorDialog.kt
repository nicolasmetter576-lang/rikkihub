package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.entity.SandboxServicePreset
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxDraft
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxStatusSnapshot
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.components.ui.LoadingRing
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.workspace.sandbox.SandboxConnectionConfig
import me.rerere.workspace.sandbox.normalizeSandboxApiUrl
import me.rerere.workspace.sandbox.normalizeSandboxDomain
import me.rerere.workspace.sandbox.normalizeSandboxWorkspaceDir
import me.rerere.workspace.sandbox.parseSandboxApiUrl

@StringRes
internal fun SandboxServicePreset.labelRes(): Int = when (this) {
    SandboxServicePreset.E2B -> R.string.workspace_sandbox_preset_e2b
    SandboxServicePreset.QWEN -> R.string.workspace_sandbox_preset_qwen
    SandboxServicePreset.CUSTOM -> R.string.workspace_sandbox_preset_custom
}

private enum class SandboxDialogBusyOp { NONE, TEST, SAVE }

@Composable
internal fun WorkspaceSandboxEditorDialog(
    title: String,
    workspaceId: String?,
    initialSnapshot: WorkspaceSandboxStatusSnapshot?,
    onTestConnection: suspend (draft: WorkspaceSandboxDraft, apiKeyInput: String?) -> Unit,
    onSave: suspend (
        draft: WorkspaceSandboxDraft,
        apiKeyInput: String?,
        resetActiveSandbox: Boolean,
        forceClearLocalWithoutKill: Boolean,
        expectedResetSandboxId: String?,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val existing = initialSnapshot?.config
    val hasExistingKey = workspaceId != null && initialSnapshot?.hasApiKey == true
    val activeSandboxId = existing?.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
    val latestActiveSandboxId by rememberUpdatedState(activeSandboxId)

    // Key draft fields strictly on workspaceId (not existing.updatedAt) so background runtime/lazy-create
    // updates pushing fresh sandboxStatus never overwrite the user's in-progress form edits.
    val initialPreset = existing?.resolvedPreset() ?: SandboxServicePreset.E2B
    var presetName by rememberSaveable(workspaceId) {
        mutableStateOf(initialPreset.dbValue)
    }
    val preset = SandboxServicePreset.fromStored(presetName)

    var apiUrl by rememberSaveable(workspaceId) {
        mutableStateOf(existing?.apiUrl ?: initialPreset.defaultApiUrl)
    }
    var domain by rememberSaveable(workspaceId) {
        mutableStateOf(existing?.domain ?: initialPreset.defaultDomain)
    }
    var template by rememberSaveable(workspaceId) {
        mutableStateOf(existing?.template ?: initialPreset.defaultTemplate)
    }
    var workspaceDir by rememberSaveable(workspaceId) {
        mutableStateOf(existing?.normalizedWorkspaceDir() ?: SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR)
    }
    var idleMinutes by rememberSaveable(workspaceId) {
        mutableIntStateOf(existing?.effectiveIdleMinutes() ?: initialPreset.defaultIdleMinutes)
    }
    var autoPause by rememberSaveable(workspaceId) {
        mutableStateOf(existing?.autoPause ?: true)
    }
    var publicAccess by rememberSaveable(workspaceId) {
        mutableStateOf(existing?.publicAccess ?: false)
    }

    // Plaintext API key stays in volatile memory only (never saved to Bundle / never pre-filled).
    var apiKey by remember { mutableStateOf("") }
    var apiKeyVisible by remember { mutableStateOf(false) }

    var busyOp by remember { mutableStateOf(SandboxDialogBusyOp.NONE) }
    val busy = busyOp != SandboxDialogBusyOp.NONE
    var testPassed by remember { mutableStateOf(false) }
    var testFailed by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    // 二次确认与终止失败状态严格绑定当前实例 ID；实例变化时自动撤销旧确认，草稿字段（rememberSaveable(workspaceId)）不受影响。
    var resetConfirmSandboxId by remember(activeSandboxId) { mutableStateOf<String?>(null) }
    var resetKillFailedSandboxId by remember(activeSandboxId) { mutableStateOf<String?>(null) }
    var forceLocalClearConfirmSandboxId by remember(activeSandboxId) { mutableStateOf<String?>(null) }

    fun markEdited() {
        testPassed = false
        statusMessage = null
        errorMessage = null
        resetKillFailedSandboxId = null
    }

    fun selectPreset(next: SandboxServicePreset) {
        if (next == preset) return
        val prev = preset
        presetName = next.dbValue
        if (apiUrl.isBlank() || apiUrl.trim() == prev.defaultApiUrl) {
            apiUrl = next.defaultApiUrl
        }
        if (domain.isBlank() || domain.trim() == prev.defaultDomain) {
            domain = next.defaultDomain
        }
        if (template.isBlank() || template.trim() == prev.defaultTemplate) {
            template = next.defaultTemplate
        }
        idleMinutes = next.clampIdleMinutes(idleMinutes)
        markEdited()
    }

    fun buildDraft(): WorkspaceSandboxDraft = WorkspaceSandboxDraft(
        service = preset,
        apiUrl = apiUrl.trim().ifEmpty { preset.defaultApiUrl },
        domain = domain.trim().ifEmpty {
            if (preset == SandboxServicePreset.E2B) preset.defaultDomain else ""
        },
        template = template.trim().ifEmpty { preset.defaultTemplate },
        workspaceDir = workspaceDir.trim().ifEmpty { SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR },
        idleMinutes = preset.clampIdleMinutes(idleMinutes),
        autoPause = autoPause,
        publicAccess = publicAccess,
    )

    val existingComparable = remember(existing) {
        existing?.takeIf {
            it.apiUrl.isNotBlank() && runCatching { parseSandboxApiUrl(it.apiUrl) }.isSuccess
        }?.toConnectionConfig("")
    }

    val draftComparable = remember(preset, apiUrl, domain, template, workspaceDir, idleMinutes, autoPause, publicAccess) {
        runCatching { buildDraft().toConnectionConfig("") }.getOrNull()
    }

    val endpointChanged = existingComparable != null &&
        (draftComparable == null || !existingComparable.sameEndpointAs(draftComparable))

    val creationChanged = activeSandboxId != null && (
        existingComparable == null ||
            draftComparable == null ||
            !existingComparable.sameCreationConfigAs(draftComparable)
        )

    val needsExplicitApiKey = !hasExistingKey || endpointChanged

    fun validateLocally(): String? {
        val rawUrl = apiUrl.trim().ifEmpty { preset.defaultApiUrl }
        if (rawUrl.isEmpty() || runCatching { normalizeSandboxApiUrl(rawUrl) }.isFailure) {
            return context.getString(R.string.workspace_sandbox_validation_url)
        }
        val rawDomain = domain.trim().ifEmpty {
            if (preset == SandboxServicePreset.E2B) preset.defaultDomain else ""
        }
        if (runCatching { normalizeSandboxDomain(rawDomain) }.isFailure) {
            return context.getString(R.string.workspace_sandbox_validation_url)
        }
        val rawDir = workspaceDir.trim().ifEmpty { SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR }
        if (runCatching { normalizeSandboxWorkspaceDir(rawDir) }.isFailure) {
            return context.getString(R.string.workspace_sandbox_validation_dir)
        }
        if (needsExplicitApiKey && apiKey.trim().isEmpty()) {
            return if (endpointChanged && hasExistingKey) {
                context.getString(R.string.workspace_sandbox_api_key_endpoint_changed)
            } else {
                context.getString(R.string.workspace_sandbox_validation_key)
            }
        }
        return null
    }

    fun executeSave(
        resetActive: Boolean,
        forceClearLocal: Boolean = false,
        expectedResetSandboxId: String? = null,
    ) {
        val validationError = validateLocally()
        if (validationError != null) {
            errorMessage = validationError
            return
        }
        val originSandboxId = if (resetActive) {
            expectedResetSandboxId?.trim()?.takeIf { it.isNotEmpty() } ?: activeSandboxId
        } else {
            null
        }
        busyOp = SandboxDialogBusyOp.SAVE
        errorMessage = null
        statusMessage = null
        scope.launch {
            try {
                onSave(
                    buildDraft(),
                    apiKey.trim().takeIf { it.isNotEmpty() },
                    resetActive,
                    forceClearLocal,
                    originSandboxId,
                )
                resetKillFailedSandboxId = null
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                errorMessage = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                if (
                    resetActive &&
                    originSandboxId != null &&
                    !forceClearLocal &&
                    latestActiveSandboxId == originSandboxId
                ) {
                    resetKillFailedSandboxId = originSandboxId
                }
            } finally {
                busyOp = SandboxDialogBusyOp.NONE
            }
        }
    }

    val idleOptions = remember(preset) {
        SandboxServicePreset.IDLE_MINUTE_OPTIONS.filter { it >= preset.minIdleMinutes }
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                if (activeSandboxId != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.workspace_sandbox_plan_a_locked_hint,
                                activeSandboxId.take(16),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.workspace_sandbox_lazy_billing_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    text = stringResource(R.string.workspace_sandbox_service),
                    style = MaterialTheme.typography.labelMedium,
                )
                val presets = SandboxServicePreset.entries
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp),
                ) {
                    presets.forEachIndexed { index, item ->
                        SegmentedButton(
                            selected = item == preset,
                            onClick = { selectPreset(item) },
                            enabled = !busy,
                            shape = segmentShape(index, presets.size),
                            icon = {},
                            contentPadding = PaddingValues(horizontal = 4.dp),
                        ) {
                            Text(
                                text = stringResource(item.labelRes()),
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        markEdited()
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_sandbox_api_key)) },
                    placeholder = if (hasExistingKey && !endpointChanged) {
                        { Text(stringResource(R.string.workspace_sandbox_api_key_saved_hint)) }
                    } else null,
                    supportingText = if (hasExistingKey && endpointChanged && apiKey.isBlank()) {
                        {
                            Text(
                                text = stringResource(R.string.workspace_sandbox_api_key_endpoint_changed),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    } else null,
                    singleLine = true,
                    visualTransformation = if (apiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                            Icon(
                                imageVector = if (apiKeyVisible) HugeIcons.ViewOff else HugeIcons.View,
                                contentDescription = stringResource(
                                    if (apiKeyVisible) R.string.hide_password else R.string.show_password,
                                ),
                            )
                        }
                    },
                )

                if (preset == SandboxServicePreset.CUSTOM || apiUrl.trim() != preset.defaultApiUrl) {
                    OutlinedTextField(
                        value = apiUrl,
                        onValueChange = {
                            apiUrl = it
                            markEdited()
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_sandbox_api_url)) },
                        placeholder = { Text("https://api.e2b.app") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                }

                if (preset != SandboxServicePreset.QWEN || domain.isNotBlank()) {
                    OutlinedTextField(
                        value = domain,
                        onValueChange = {
                            domain = it
                            markEdited()
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.workspace_sandbox_domain)) },
                        placeholder = { Text(stringResource(R.string.workspace_sandbox_domain_placeholder)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = template,
                        onValueChange = {
                            template = it
                            markEdited()
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        label = { Text(stringResource(R.string.workspace_sandbox_template)) },
                        placeholder = { Text(SandboxConnectionConfig.E2B_DEFAULT_TEMPLATE) },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = workspaceDir,
                        onValueChange = {
                            workspaceDir = it
                            markEdited()
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1.3f),
                        label = { Text(stringResource(R.string.workspace_sandbox_working_dir)) },
                        placeholder = { Text(SandboxConnectionConfig.DEFAULT_WORKSPACE_DIR) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    )
                }

                Text(
                    text = stringResource(R.string.workspace_sandbox_idle),
                    style = MaterialTheme.typography.labelMedium,
                )
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    idleOptions.forEach { minutes ->
                        FilterChip(
                            selected = idleMinutes == minutes,
                            onClick = {
                                idleMinutes = minutes
                                markEdited()
                            },
                            enabled = !busy,
                            label = { Text(stringResource(R.string.workspace_sandbox_minutes, minutes)) },
                        )
                    }
                }
                Text(
                    text = stringResource(
                        if (preset == SandboxServicePreset.QWEN) R.string.workspace_sandbox_qwen_min_idle_hint
                        else R.string.workspace_sandbox_idle_desc,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !busy) {
                            autoPause = !autoPause
                            markEdited()
                        }
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_auto_pause),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(
                                if (autoPause) R.string.workspace_sandbox_auto_pause_on_desc
                                else R.string.workspace_sandbox_auto_pause_off_desc,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = autoPause,
                        onCheckedChange = {
                            autoPause = it
                            markEdited()
                        },
                        enabled = !busy,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !busy) {
                            publicAccess = !publicAccess
                            markEdited()
                        }
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_public_access),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.workspace_sandbox_public_access_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = publicAccess,
                        onCheckedChange = {
                            publicAccess = it
                            markEdited()
                        },
                        enabled = !busy,
                    )
                }

                FilledTonalButton(
                    onClick = {
                        val validationError = validateLocally()
                        if (validationError != null) {
                            errorMessage = validationError
                            return@FilledTonalButton
                        }
                        busyOp = SandboxDialogBusyOp.TEST
                        errorMessage = null
                        statusMessage = null
                        testPassed = false
                        testFailed = false
                        scope.launch {
                            try {
                                onTestConnection(buildDraft(), apiKey.trim().takeIf { it.isNotEmpty() })
                                testPassed = true
                                testFailed = false
                                statusMessage = context.getString(R.string.workspace_sandbox_test_ok)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                testPassed = false
                                testFailed = true
                                errorMessage = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                            } finally {
                                busyOp = SandboxDialogBusyOp.NONE
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = ButtonDefaults.SmallContentPadding,
                ) {
                    if (busyOp == SandboxDialogBusyOp.TEST) {
                        LoadingRing(modifier = Modifier.size(16.dp))
                    } else {
                        Icon(
                            imageVector = if (testPassed) HugeIcons.Tick02 else HugeIcons.Connect,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        stringResource(
                            if (busyOp == SandboxDialogBusyOp.TEST) R.string.workspace_sandbox_testing
                            else R.string.workspace_sandbox_test,
                        ),
                    )
                }

                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                errorMessage?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                val matchingResetKillFailedId = resetKillFailedSandboxId?.takeIf { it == activeSandboxId }
                if (matchingResetKillFailedId != null) {
                    TextButton(
                        enabled = !busy,
                        onClick = { forceLocalClearConfirmSandboxId = matchingResetKillFailedId },
                    ) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_clear_local_record),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    if (creationChanged) {
                        val validationError = validateLocally()
                        if (validationError != null) {
                            errorMessage = validationError
                        } else if (activeSandboxId != null) {
                            resetConfirmSandboxId = activeSandboxId
                        }
                    } else {
                        executeSave(resetActive = false)
                    }
                },
            ) {
                if (busyOp == SandboxDialogBusyOp.SAVE) {
                    LoadingRing(modifier = Modifier.size(16.dp))
                } else {
                    Text(
                        stringResource(
                            when {
                                creationChanged -> R.string.workspace_sandbox_save_and_reset
                                testFailed -> R.string.workspace_sandbox_save_anyway
                                else -> R.string.common_save
                            },
                        ),
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                enabled = !busy,
                onClick = onDismiss,
            ) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )

    val matchingResetConfirmId = resetConfirmSandboxId?.takeIf { it == activeSandboxId }
    RikkaConfirmDialog(
        show = matchingResetConfirmId != null,
        title = stringResource(R.string.workspace_sandbox_save_and_reset_title),
        confirmText = stringResource(R.string.workspace_sandbox_save_and_reset),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val targetId = matchingResetConfirmId
            resetConfirmSandboxId = null
            if (targetId != null) {
                executeSave(resetActive = true, forceClearLocal = false, expectedResetSandboxId = targetId)
            }
        },
        onDismiss = { resetConfirmSandboxId = null },
    ) {
        Text(
            stringResource(
                R.string.workspace_sandbox_save_and_reset_confirm,
                matchingResetConfirmId.orEmpty(),
            ),
        )
    }

    val matchingForceClearId = forceLocalClearConfirmSandboxId?.takeIf { it == activeSandboxId }
    RikkaConfirmDialog(
        show = matchingForceClearId != null,
        title = stringResource(R.string.workspace_sandbox_clear_local_record),
        confirmText = stringResource(R.string.workspace_sandbox_clear_local_record),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val targetId = matchingForceClearId
            forceLocalClearConfirmSandboxId = null
            if (targetId != null) {
                executeSave(resetActive = true, forceClearLocal = true, expectedResetSandboxId = targetId)
            }
        },
        onDismiss = { forceLocalClearConfirmSandboxId = null },
    ) {
        Text(
            stringResource(
                R.string.workspace_sandbox_clear_local_record_confirm,
                matchingForceClearId.orEmpty(),
            ),
        )
    }
}
