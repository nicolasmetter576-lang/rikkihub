package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Globe02
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxStatusSnapshot
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.LoadingRing
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.workspace.sandbox.SandboxStatus

@Composable
internal fun WorkspaceSandboxCard(
    snapshot: WorkspaceSandboxStatusSnapshot?,
    busy: Boolean,
    error: String?,
    resetFailure: SandboxResetFailure? = null,
    onDismissResetFailure: () -> Unit = {},
    onRefreshStatus: () -> Unit,
    onPause: () -> Unit,
    onReset: (expectedSandboxId: String?) -> Unit,
    onForceClearLocalReset: (expectedSandboxId: String?) -> Unit = {},
    onClearUncertain: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val config = snapshot?.config
    val activeSandboxId = config?.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
    var resetDialogSandboxId by remember(activeSandboxId) { mutableStateOf<String?>(null) }
    var forceClearDialogSandboxId by remember(activeSandboxId) { mutableStateOf<String?>(null) }
    val status = snapshot?.status
    val preset = config?.resolvedPreset()
    val hasUncertain = snapshot?.uncertainCreate == true || snapshot?.pendingAbandonedSandboxIds?.isNotEmpty() == true

    CardGroup(
        modifier = modifier,
        title = { Text(stringResource(R.string.workspace_sandbox_title)) },
    ) {
        if (snapshot?.needsConfiguration == true) {
            item(
                headlineContent = {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_needs_config_notice),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                },
            )
        }

        if (hasUncertain) {
            item(
                headlineContent = {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.workspace_sandbox_uncertain_notice),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val abandonedIds = snapshot?.pendingAbandonedSandboxIds.orEmpty()
                            if (abandonedIds.isNotEmpty()) {
                                SelectionContainer {
                                    Text(
                                        text = stringResource(
                                            R.string.workspace_sandbox_uncertain_ids_hint,
                                            abandonedIds.joinToString(", "),
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = onClearUncertain,
                                enabled = !busy,
                                contentPadding = ButtonDefaults.SmallContentPadding,
                            ) {
                                Text(stringResource(R.string.workspace_sandbox_clear_uncertain))
                            }
                        }
                    }
                },
            )
        }

        item(
            leadingContent = { Icon(HugeIcons.Codesandbox, contentDescription = null) },
            headlineContent = { Text(stringResource(R.string.workspace_sandbox_status)) },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = sandboxStatusLabel(status, hasSandboxId = activeSandboxId != null),
                        color = when {
                            status == SandboxStatus.LOST -> MaterialTheme.colorScheme.error
                            status == SandboxStatus.RUNNING -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (activeSandboxId != null) {
                        SelectionContainer {
                            Text(
                                text = activeSandboxId,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (!error.isNullOrBlank()) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            trailingContent = {
                if (activeSandboxId != null) {
                    IconButton(
                        onClick = onRefreshStatus,
                        enabled = !busy && snapshot?.needsConfiguration != true,
                    ) {
                        if (busy) {
                            LoadingRing(modifier = Modifier.size(18.dp))
                        } else {
                            Icon(
                                imageVector = HugeIcons.Refresh01,
                                contentDescription = stringResource(R.string.workspace_sandbox_refresh_status),
                            )
                        }
                    }
                }
            },
        )

        if (config != null) {
            item(
                leadingContent = { Icon(HugeIcons.Folder01, contentDescription = null) },
                headlineContent = { Text(stringResource(R.string.workspace_sandbox_working_dir)) },
                supportingContent = {
                    val presetText = preset?.let { stringResource(it.labelRes()) } ?: config.service
                    val idleText = stringResource(R.string.workspace_sandbox_minutes, config.effectiveIdleMinutes())
                    val policyText = stringResource(
                        if (config.autoPause) R.string.workspace_sandbox_auto_pause_on_desc
                        else R.string.workspace_sandbox_auto_pause_off_desc,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${config.normalizedWorkspaceDir()} · $presetText (${config.template})")
                        Text(
                            text = "$idleText · $policyText",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )

            item(
                leadingContent = { Icon(HugeIcons.Globe02, contentDescription = null) },
                headlineContent = { Text(stringResource(R.string.workspace_sandbox_public_access)) },
                supportingContent = {
                    val isLost = status == SandboxStatus.LOST
                    val effectiveHost = if (isLost) null else snapshot.effectivePublicHost
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(
                                when {
                                    isLost && config.publicAccess -> R.string.workspace_sandbox_public_lost
                                    activeSandboxId != null && config.publicAccess -> R.string.workspace_sandbox_public_on_active
                                    activeSandboxId != null && !config.publicAccess -> R.string.workspace_sandbox_public_off_active
                                    config.publicAccess -> R.string.workspace_sandbox_public_on_pending
                                    else -> R.string.workspace_sandbox_public_off
                                },
                            ),
                            color = if (isLost && config.publicAccess) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (effectiveHost != null) {
                            SelectionContainer {
                                Text(
                                    text = stringResource(R.string.workspace_sandbox_public_host_hint, effectiveHost),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                },
            )
        }

        item(
            headlineContent = {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (activeSandboxId != null && status != SandboxStatus.PAUSED && status != SandboxStatus.LOST) {
                        FilledTonalButton(
                            onClick = onPause,
                            enabled = !busy && snapshot?.needsConfiguration != true,
                            contentPadding = ButtonDefaults.SmallContentPadding,
                        ) {
                            Icon(HugeIcons.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.workspace_sandbox_pause))
                        }
                    }
                    if (activeSandboxId != null) {
                        OutlinedButton(
                            onClick = { resetDialogSandboxId = activeSandboxId },
                            enabled = !busy,
                            contentPadding = ButtonDefaults.SmallContentPadding,
                        ) {
                            Icon(HugeIcons.Refresh01, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.workspace_sandbox_reset))
                        }
                    }
                    FilledTonalButton(
                        onClick = onEdit,
                        enabled = !busy,
                        contentPadding = ButtonDefaults.SmallContentPadding,
                    ) {
                        Icon(HugeIcons.PencilEdit01, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.workspace_sandbox_title_edit))
                    }
                }
            },
            supportingContent = if (activeSandboxId != null) {
                {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${stringResource(R.string.workspace_sandbox_pause_desc)} · ${stringResource(R.string.workspace_sandbox_reset_desc)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else null,
        )
    }

    val resetDialogOriginId = resetDialogSandboxId?.takeIf { it == activeSandboxId }
    RikkaConfirmDialog(
        show = resetDialogOriginId != null,
        title = stringResource(R.string.workspace_sandbox_reset),
        confirmText = stringResource(R.string.workspace_sandbox_reset),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val targetId = resetDialogOriginId
            resetDialogSandboxId = null
            if (targetId != null) onReset(targetId)
        },
        onDismiss = { resetDialogSandboxId = null },
    ) {
        Text(stringResource(R.string.workspace_sandbox_reset_confirm))
    }

    val matchingResetFailure = resetFailure?.takeIf { activeSandboxId != null && it.sandboxId == activeSandboxId }
    if (matchingResetFailure != null) {
        AlertDialog(
            onDismissRequest = onDismissResetFailure,
            title = { Text(stringResource(R.string.workspace_sandbox_reset_failed_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.workspace_sandbox_reset_failed_desc,
                        matchingResetFailure.sandboxId,
                        matchingResetFailure.message,
                    ),
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            onDismissResetFailure()
                            if (matchingResetFailure.sandboxId == activeSandboxId) {
                                forceClearDialogSandboxId = matchingResetFailure.sandboxId
                            }
                        },
                    ) {
                        Text(
                            text = stringResource(R.string.workspace_sandbox_clear_local_record),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            onDismissResetFailure()
                            onReset(matchingResetFailure.sandboxId)
                        },
                    ) {
                        Text(stringResource(R.string.workspace_sandbox_delete_retry))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissResetFailure) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    val forceClearOriginId = forceClearDialogSandboxId?.takeIf { it == activeSandboxId }
    RikkaConfirmDialog(
        show = forceClearOriginId != null,
        title = stringResource(R.string.workspace_sandbox_clear_local_record),
        confirmText = stringResource(R.string.workspace_sandbox_clear_local_record),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val targetId = forceClearOriginId
            forceClearDialogSandboxId = null
            if (targetId != null) onForceClearLocalReset(targetId)
        },
        onDismiss = { forceClearDialogSandboxId = null },
    ) {
        Text(
            stringResource(
                R.string.workspace_sandbox_clear_local_record_confirm,
                forceClearOriginId.orEmpty(),
            ),
        )
    }
}

@Composable
internal fun sandboxStatusLabel(status: SandboxStatus?, hasSandboxId: Boolean): String = stringResource(
    when {
        !hasSandboxId || status == SandboxStatus.NONE -> R.string.workspace_sandbox_status_none
        status == SandboxStatus.RUNNING -> R.string.workspace_sandbox_status_running
        status == SandboxStatus.PAUSED -> R.string.workspace_sandbox_status_paused
        status == SandboxStatus.LOST -> R.string.workspace_sandbox_status_lost
        else -> R.string.workspace_sandbox_status_unknown
    },
)
