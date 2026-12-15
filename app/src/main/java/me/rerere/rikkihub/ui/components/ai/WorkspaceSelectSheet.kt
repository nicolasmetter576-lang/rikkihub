package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.pages.extensions.workspace.badge
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.ui.pages.extensions.workspace.toShellStatusLabel
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import org.koin.compose.koinInject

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
    assistant: Assistant,
    workspaces: List<WorkspaceEntity>,
    onSelect: (String?) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
    remoteHosts: Map<String, String>? = null,
) {
    val resolvedRemoteHosts = remoteHosts ?: run {
        val remoteService: WorkspaceRemoteService = koinInject()
        val configsFlow = remember(remoteService) { remoteService.observeAllConfigs() }
        val configs by configsFlow.collectAsStateWithLifecycle(initialValue = emptyMap())
        remember(configs) { configs.mapValues { it.value.host } }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(R.string.workspace_select),
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 15.5.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )

            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                // 不绑定
                WorkspaceSelectRow(
                    title = stringResource(R.string.workspace_no_binding),
                    selected = assistant.workspaceId == null,
                    onClick = { onSelect(null) },
                )
                workspaces.forEach { workspace ->
                    val host = resolvedRemoteHosts[workspace.id]
                    val remoteBadgeText = if (workspace.remoteEnabled) {
                        stringResource(R.string.workspace_remote_badge, host?.trim()?.takeIf { it.isNotEmpty() } ?: "PC")
                    } else ""
                    val shellStatusLabel = if (workspace.remoteEnabled) "" else workspace.shellStatus.toShellStatusLabel()
                    val modeBadgeText = workspace.mode.badge()?.let { stringResource(it) }
                    WorkspaceSelectRow(
                        title = workspace.name,
                        status = formatWorkspaceStatusLabel(
                            workspace = workspace,
                            remoteHost = host,
                            formatRemoteBadge = { remoteBadgeText },
                            formatShellStatus = { shellStatusLabel },
                            formatModeBadge = { modeBadgeText.orEmpty() },
                        ),
                        selected = workspace.id == assistant.workspaceId?.toString(),
                        onClick = { onSelect(workspace.id) },
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 3.dp))

            // 管理工作区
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

@Composable
private fun WorkspaceSelectRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    status: String? = null,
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
        trailingContent = if (selected) {
            {
                Icon(
                    imageVector = HugeIcons.Tick02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else null,
        colors = ListItemDefaults.colors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.surfaceContainerHigh
            } else {
                Color.Transparent
            }
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable { onClick() },
    )
}
