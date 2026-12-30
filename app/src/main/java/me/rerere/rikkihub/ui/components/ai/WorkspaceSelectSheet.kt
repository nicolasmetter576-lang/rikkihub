package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.normalizeWorkspaceIds
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxService
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.pages.extensions.workspace.badge
import me.rerere.rikkihub.ui.pages.extensions.workspace.labelRes
import me.rerere.rikkihub.ui.pages.extensions.workspace.toShellStatusLabel
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal fun formatWorkspaceStatusLabel(
    workspace: WorkspaceEntity,
    remoteHost: String?,
    formatRemoteBadge: (String) -> String,
    formatShellStatus: (String) -> String,
    formatModeBadge: (Int) -> String,
): String = buildString {
    if (workspace.remoteEnabled) {
        append(formatRemoteBadge(remoteHost?.trim()?.takeIf { it.isNotEmpty() } ?: "PC"))
    } else {
        append(formatShellStatus(workspace.shellStatus))
    }
    workspace.mode.badge()?.let {
        append(" · ")
        append(formatModeBadge(it))
    }
}

@Composable
internal fun WorkspaceSelectSheet(
    selectedWorkspaceIds: List<Uuid>,
    workspaces: List<WorkspaceEntity>,
    onChangeWorkspaces: (List<Uuid>) -> Unit,
    onManage: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    scopeHint: String? = null,
    corruptedNotice: String? = null,
    remoteHosts: Map<String, String>? = null,
) {
    val resolvedRemoteHosts = remoteHosts ?: run {
        val remoteService: WorkspaceRemoteService = koinInject()
        val configsFlow = remember(remoteService) { remoteService.observeAllConfigs() }
        val configs by configsFlow.collectAsStateWithLifecycle(initialValue = emptyMap())
        remember(configs) { configs.mapValues { it.value.host } }
    }
    val sandboxService: WorkspaceSandboxService = koinInject()
    val sandboxConfigsFlow = remember(sandboxService) { sandboxService.observeAllConfigs() }
    val sandboxConfigs by sandboxConfigsFlow.collectAsStateWithLifecycle(initialValue = emptyMap())
    val (remoteWorkspaces, localWorkspaces) = remember(workspaces) {
        workspaces.partition { it.remoteEnabled }
    }
    val workspacesById = remember(workspaces) { workspaces.associateBy { it.id } }
    val selectedSet = remember(selectedWorkspaceIds) { selectedWorkspaceIds.toSet() }
    val selectedLocalId = remember(selectedWorkspaceIds, workspacesById) {
        selectedWorkspaceIds.firstOrNull { id ->
            val entity = workspacesById[id.toString()]
            entity != null && !entity.remoteEnabled
        }
    }
    val primaryId = selectedWorkspaceIds.firstOrNull()
    val hasRemotes = remoteWorkspaces.isNotEmpty()

    fun selectLocal(newLocalId: Uuid?) {
        val withoutLocals = selectedWorkspaceIds.filter { id ->
            val entity = workspacesById[id.toString()]
            entity == null || entity.remoteEnabled
        }
        val next = normalizeWorkspaceIds(
            ids = if (newLocalId != null) listOf(newLocalId) + withoutLocals else withoutLocals,
            workspaces = workspaces,
            preserveUnknown = true,
        )
        onChangeWorkspaces(next)
        if (!hasRemotes) onDismiss()
    }

    fun toggleRemote(remoteId: Uuid, enabled: Boolean) {
        val nextRaw = if (enabled) {
            if (remoteId in selectedSet) selectedWorkspaceIds else selectedWorkspaceIds + remoteId
        } else {
            selectedWorkspaceIds.filterNot { it == remoteId }
        }
        val next = normalizeWorkspaceIds(
            ids = nextRaw,
            workspaces = workspaces,
            preserveUnknown = true,
        )
        onChangeWorkspaces(next)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.workspace_select),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.5.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                    if (!scopeHint.isNullOrBlank()) {
                        Text(
                            text = scopeHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (hasRemotes && selectedWorkspaceIds.isNotEmpty()) {
                    TextButton(
                        onClick = { onChangeWorkspaces(emptyList()) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        modifier = Modifier.testTag("workspace_select_clear_all"),
                    ) {
                        Text(
                            text = stringResource(R.string.workspace_clear_all),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                if (hasRemotes) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.workspace_terminal_close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            if (!corruptedNotice.isNullOrBlank()) {
                Text(
                    text = corruptedNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }

            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (localWorkspaces.isNotEmpty() || !hasRemotes) {
                    if (hasRemotes) {
                        SectionHeader(stringResource(R.string.workspace_section_local))
                    }
                    WorkspaceLocalRadioRow(
                        title = stringResource(
                            if (hasRemotes) R.string.workspace_no_local_binding else R.string.workspace_no_binding
                        ),
                        selected = selectedLocalId == null,
                        onClick = { selectLocal(null) },
                        testTag = "workspace_select_local_none",
                    )
                    localWorkspaces.forEach { workspace ->
                        val wsUuid = remember(workspace.id) { Uuid.parseOrNull(workspace.id) }
                        if (wsUuid != null) {
                            val shellStatusLabel = workspace.shellStatus.toShellStatusLabel()
                            val modeBadgeText = workspace.mode.badge()?.let { stringResource(it) }
                            val status = formatWorkspaceStatusLabel(
                                workspace = workspace,
                                remoteHost = null,
                                formatRemoteBadge = { "" },
                                formatShellStatus = { shellStatusLabel },
                                formatModeBadge = { modeBadgeText.orEmpty() },
                            )
                            val isPrimary = primaryId == wsUuid && selectedWorkspaceIds.size > 1
                            WorkspaceLocalRadioRow(
                                title = if (isPrimary) {
                                    "${workspace.name} · ${stringResource(R.string.workspace_primary_badge)}"
                                } else workspace.name,
                                status = status,
                                selected = selectedLocalId == wsUuid,
                                onClick = { selectLocal(wsUuid) },
                                testTag = "workspace_select_local_${workspace.id}",
                            )
                        }
                    }
                }

                if (hasRemotes) {
                    if (localWorkspaces.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    }
                    SectionHeader(stringResource(R.string.workspace_section_remote))
                    remoteWorkspaces.forEach { workspace ->
                        val wsUuid = remember(workspace.id) { Uuid.parseOrNull(workspace.id) }
                        if (wsUuid != null) {
                            val host = resolvedRemoteHosts[workspace.id]
                            val remoteBadgeText = if (workspace.isSandbox) {
                                val preset = sandboxConfigs[workspace.id]?.resolvedPreset()
                                val presetLabel = preset?.let { stringResource(it.labelRes()) }
                                    ?: stringResource(R.string.workspace_sandbox_preset_e2b)
                                stringResource(R.string.workspace_sandbox_badge, presetLabel)
                            } else {
                                stringResource(
                                    R.string.workspace_remote_badge,
                                    host?.trim()?.takeIf { it.isNotEmpty() } ?: "PC",
                                )
                            }
                            val modeBadgeText = workspace.mode.badge()?.let { stringResource(it) }
                            val status = formatWorkspaceStatusLabel(
                                workspace = workspace,
                                remoteHost = host,
                                formatRemoteBadge = { remoteBadgeText },
                                formatShellStatus = { "" },
                                formatModeBadge = { modeBadgeText.orEmpty() },
                            )
                            val checked = wsUuid in selectedSet
                            val isPrimary = primaryId == wsUuid && selectedWorkspaceIds.size > 1
                            WorkspaceRemoteSwitchRow(
                                title = if (isPrimary) {
                                    "${workspace.name} · ${stringResource(R.string.workspace_primary_badge)}"
                                } else workspace.name,
                                status = status,
                                checked = checked,
                                onCheckedChange = { toggleRemote(wsUuid, it) },
                                testTag = "workspace_select_remote_${workspace.id}",
                            )
                        }
                    }
                }
            }

            if (onManage != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 3.dp))
                CompactListItem(
                    leadingContent = {
                        Icon(HugeIcons.Codesandbox, contentDescription = null, modifier = Modifier.size(20.dp))
                    },
                    headlineContent = {
                        Text(stringResource(R.string.workspace_manage))
                    },
                    trailingContent = {
                        Icon(
                            imageVector = HugeIcons.ArrowRight01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onManage() },
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun WorkspaceLocalRadioRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    status: String? = null,
    testTag: String? = null,
) {
    CompactListItem(
        leadingContent = {
            Icon(HugeIcons.Codesandbox, contentDescription = null, modifier = Modifier.size(20.dp))
        },
        headlineContent = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = status?.let {
            {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailingContent = {
            RadioButton(
                selected = selected,
                onClick = null,
            )
        },
        colors = ListItemDefaults.colors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                Color.Transparent
            },
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clickable { onClick() },
    )
}

@Composable
private fun WorkspaceRemoteSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    status: String? = null,
    testTag: String? = null,
) {
    CompactListItem(
        leadingContent = {
            Icon(HugeIcons.Codesandbox, contentDescription = null, modifier = Modifier.size(20.dp))
        },
        headlineContent = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = status?.let {
            {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                modifier = Modifier.scale(0.86f),
            )
        },
        colors = ListItemDefaults.colors(
            containerColor = if (checked) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                Color.Transparent
            },
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clickable { onCheckedChange(!checked) },
    )
}
