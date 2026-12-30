package me.rerere.rikkihub.ui.pages.extensions.workspace

import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.FilterChip
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.clickable
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import me.rerere.rikkihub.ui.components.ui.ChoiceButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.foundation.layout.height
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.rikkihub.Screen
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import me.rerere.rikkihub.ui.components.ui.Switch
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.fileSizeToString
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import androidx.compose.ui.res.stringResource
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import me.rerere.rikkihub.ui.theme.AppSpacing
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.graphics.Shape
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.cardGroupItemShape

@Composable
fun WorkspacePage(vm: WorkspaceVM = koinViewModel()) {
    val navController = LocalNavController.current
    val toaster = me.rerere.rikkihub.ui.context.LocalToaster.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val workspaces by vm.workspaces.collectAsStateWithLifecycle()
    val remoteConfigs by vm.remoteConfigs.collectAsStateWithLifecycle()
    val sandboxConfigs by vm.sandboxConfigs.collectAsStateWithLifecycle()
    val deleteFailure by vm.deleteFailure.collectAsStateWithLifecycle()
    val deletingWorkspaceId by vm.deletingWorkspaceId.collectAsStateWithLifecycle()
    val sharedRuntime by vm.sharedRuntime.collectAsStateWithLifecycle()
    val storageStats by vm.storageStats.collectAsStateWithLifecycle()
    val sharedInstallProgress by vm.sharedInstallProgress.collectAsStateWithLifecycle()
    val sharedInstallError by vm.sharedInstallError.collectAsStateWithLifecycle()
    val sharedEnvSetup by vm.sharedEnvSetup.collectAsStateWithLifecycle()
    val sharedEnvStatus by vm.sharedEnvStatus.collectAsStateWithLifecycle()
    val runtimeBusy by vm.runtimeBusy.collectAsStateWithLifecycle()
    val cleanedFreedBytes by vm.cleanedFreedBytes.collectAsStateWithLifecycle()
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var showSharedManageSheet by rememberSaveable { mutableStateOf(false) }
    var showSharedInstallDialog by rememberSaveable { mutableStateOf(false) }
    var showSharedEnvSheet by rememberSaveable { mutableStateOf(false) }
    var confirmSharedReinstall by rememberSaveable { mutableStateOf(false) }
    var confirmSharedUninstall by rememberSaveable { mutableStateOf(false) }
    var pendingRemoteCreate by remember { mutableStateOf<Triple<String, WorkspaceMode, CodemodeMode>?>(null) }
    var pendingSandboxCreate by remember { mutableStateOf<Pair<String, CodemodeMode>?>(null) }
    var editTarget by remember { mutableStateOf<WorkspaceEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<WorkspaceEntity?>(null) }
    var confirmLocalOnlyDelete by remember { mutableStateOf<WorkspaceEntity?>(null) }

    androidx.compose.runtime.LaunchedEffect(cleanedFreedBytes) {
        val bytes = cleanedFreedBytes ?: return@LaunchedEffect
        toaster.show(
            context.getString(R.string.workspace_cache_cleaned_toast, bytes.fileSizeToString()),
            type = me.rerere.rikkihub.ui.components.ui.toast.ToastType.Success,
        )
        vm.consumeCleanedFreedBytes()
    }

    val promoteCandidate = remember(sharedRuntime.ready, sharedRuntime.installing, workspaces) {
        if (sharedRuntime.ready || sharedRuntime.installing) null
        else workspaces.firstOrNull { !it.remoteEnabled && !it.isSharedRuntime && it.shellReady }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = { Text(stringResource(R.string.workspace_page_title)) },
                navigationIcon = { BackButton() },
            )
        },
        floatingActionButton = {
            Button(onClick = { showAddDialog = true }, modifier = Modifier.size(48.dp), contentPadding = PaddingValues(0.dp)) {
                Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.workspace_page_create))
            }
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            item(key = "shared_runtime_card") {
                SharedRuntimeBannerCard(
                    snapshot = sharedRuntime,
                    storageStats = storageStats,
                    installProgress = sharedInstallProgress,
                    promoteCandidate = promoteCandidate,
                    busy = runtimeBusy,
                    onInstall = { showSharedInstallDialog = true },
                    onCancelInstall = vm::cancelSharedInstall,
                    onPromote = { ws -> vm.promoteToShared(ws.id) },
                    onOpenTerminal = {
                        navController.navigate(
                            Screen.WorkspaceTerminal(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                        )
                    },
                    onManage = { showSharedManageSheet = true },
                )
            }

            val orphanWsIds = storageStats?.orphanIsolatedWorkspaceIds.orEmpty()
            if (orphanWsIds.isNotEmpty()) {
                item(key = "orphan_cleanup_banner") {
                    val firstId = orphanWsIds.first()
                    val firstName = workspaces.firstOrNull { it.id == firstId }?.name ?: firstId
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CustomColors.cardColorsOnSurfaceContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AppSpacing.sm, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.workspace_runtime_orphan_banner, firstName),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { vm.cleanOrphanIsolatedDir(firstId) },
                                enabled = !runtimeBusy,
                            ) {
                                Text(stringResource(R.string.workspace_runtime_orphan_clean))
                            }
                        }
                    }
                }
            }

            if (workspaces.isEmpty()) {
                item {
                    EmptyWorkspaceState()
                }
            }

            itemsIndexed(workspaces, key = { _, workspace -> workspace.id }) { index, workspace ->
                val remoteHost = remoteConfigs[workspace.id]?.host
                val sandboxConfig = sandboxConfigs[workspace.id]
                WorkspaceCard(
                    workspace = workspace,
                    remoteHost = remoteHost,
                    sandboxConfig = sandboxConfig,
                    shape = cardGroupItemShape(index, workspaces.size),
                    divider = index > 0,
                    onRename = { editTarget = workspace },
                    onDelete = { deleteTarget = workspace },
                    onOpen = { navController.navigate(Screen.WorkspaceDetail(workspace.id)) },
                )
            }
        }
    }

    if (showSharedManageSheet) {
        SharedRuntimeManageSheet(
            snapshot = sharedRuntime,
            storageStats = storageStats,
            busy = runtimeBusy,
            onDismiss = { showSharedManageSheet = false },
            onOpenTerminal = {
                showSharedManageSheet = false
                navController.navigate(
                    Screen.WorkspaceTerminal(me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.SHARED_CLI_HOST_ID),
                )
            },
            onOpenEnvSetup = {
                showSharedManageSheet = false
                if (sharedEnvSetup == null) vm.refreshSharedEnvStatus()
                showSharedEnvSheet = true
            },
            onToggleCompatMode = { enabled -> vm.updateSharedSettings(shellCompatibilityMode = enabled) },
            onMirrorChange = { mirror -> vm.updateSharedSettings(mirror = mirror) },
            onCleanCache = { scope -> vm.cleanSharedCache(scope) },
            onReinstall = {
                showSharedManageSheet = false
                confirmSharedReinstall = true
            },
            onUninstall = {
                showSharedManageSheet = false
                confirmSharedUninstall = true
            },
        )
    }

    if (showSharedInstallDialog) {
        SharedRuntimeInstallDialog(
            initialMirror = sharedRuntime.mirror,
            onDismiss = { showSharedInstallDialog = false },
            onConfirm = { mirror, customUrl, setupEnv ->
                vm.installShared(mirror = mirror, customUrl = customUrl, setupEnv = setupEnv)
                showSharedInstallDialog = false
            },
        )
    }

    if (showSharedEnvSheet) {
        WorkspaceEnvSetupSheet(
            setup = sharedEnvSetup,
            status = sharedEnvStatus,
            initialMirror = sharedRuntime.mirror,
            onStart = vm::startSharedEnvSetup,
            onCancel = vm::cancelSharedEnvSetup,
            onDismissResult = vm::dismissSharedEnvSetup,
            onDismiss = { showSharedEnvSheet = false },
        )
    }

    RikkaConfirmDialog(
        show = confirmSharedReinstall,
        title = stringResource(R.string.workspace_shared_runtime_reinstall),
        confirmText = stringResource(R.string.common_confirm),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            confirmSharedReinstall = false
            showSharedInstallDialog = true
        },
        onDismiss = { confirmSharedReinstall = false },
    ) {
        Text(stringResource(R.string.workspace_shared_runtime_reinstall_confirm, sharedRuntime.sharedWorkspaceIds.size))
    }

    RikkaConfirmDialog(
        show = confirmSharedUninstall,
        title = stringResource(R.string.workspace_shared_runtime_uninstall),
        confirmText = stringResource(R.string.common_delete),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            confirmSharedUninstall = false
            vm.uninstallShared()
        },
        onDismiss = { confirmSharedUninstall = false },
    ) {
        Text(stringResource(R.string.workspace_shared_runtime_uninstall_confirm, sharedRuntime.sharedWorkspaceIds.size))
    }

    sharedInstallError?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissSharedError,
            title = { Text(stringResource(R.string.workspace_detail_rootfs_install_failed)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = vm::dismissSharedError) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
        )
    }

    if (showAddDialog) {
        EditWorkspaceDialog(
            title = stringResource(R.string.workspace_page_create),
            initialName = "",
            existingNames = workspaces.map { it.name.trim() }.toSet(),
            showModeOption = true,
            initialEnvMirror = vm.lastEnvMirror,
            sharedRuntimeReady = sharedRuntime.ready,
            onDismiss = { showAddDialog = false },
            onConfigureRemote = { name, mode, codemodeMode ->
                showAddDialog = false
                pendingRemoteCreate = Triple(name, mode, codemodeMode)
            },
            onConfigureSandbox = { name, codemodeMode ->
                showAddDialog = false
                pendingSandboxCreate = name to codemodeMode
            },
            onConfirm = { name, mode, envMirror, codemodeMode ->
                vm.create(name, mode, envMirror, codemodeMode = codemodeMode)
                showAddDialog = false
            },
        )
    }

    pendingSandboxCreate?.let { (name, codemodeMode) ->
        WorkspaceSandboxEditorDialog(
            title = stringResource(R.string.workspace_sandbox_title_create),
            workspaceId = null,
            initialSnapshot = null,
            onTestConnection = vm::testSandboxConnection,
            onSave = { draft, apiKeyInput, _, _, _ ->
                val key = requireNotNull(apiKeyInput?.trim()?.takeIf { it.isNotEmpty() }) {
                    "Cloud sandbox API key is required"
                }
                val created = vm.createSandbox(name, draft, key, codemodeMode = codemodeMode)
                pendingSandboxCreate = null
                navController.navigate(Screen.WorkspaceDetail(created.id))
            },
            onDismiss = { pendingSandboxCreate = null },
        )
    }

    pendingRemoteCreate?.let { (name, mode, codemodeMode) ->
        WorkspaceRemoteConfigDialog(
            title = stringResource(R.string.workspace_remote_title),
            workspaceId = null,
            initialStatus = null,
            allowUnbind = false,
            notice = if (mode == WorkspaceMode.FREEHAND) stringResource(R.string.freehand_ssh_upload) else null,
            onTestAndBrowse = vm::testAndBrowseRemote,
            onSave = { draft, secret ->
                val nonNullSecret = requireNotNull(secret) { "SSH credentials are required" }
                vm.createRemote(name, mode, draft, nonNullSecret, codemodeMode = codemodeMode)
            },
            onDismiss = { pendingRemoteCreate = null },
        )
    }

    editTarget?.let { workspace ->
        EditWorkspaceDialog(
            title = stringResource(R.string.workspace_page_rename),
            initialName = workspace.name,
            existingNames = workspaces.filter { it.id != workspace.id }.map { it.name.trim() }.toSet(),
            onDismiss = { editTarget = null },
            onConfirm = { name, _, _, _ ->
                vm.rename(workspace, name)
                editTarget = null
            },
        )
    }

    val backgroundShellManager: me.rerere.rikkihub.service.BackgroundShellManager = org.koin.compose.koinInject()
    RikkaConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.workspace_page_delete),
        confirmText = stringResource(R.string.common_delete),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            deleteTarget?.let { vm.delete(it) }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
    ) {
        val target = deleteTarget
        val activeBgCount = target?.let { backgroundShellManager.activeTaskCountForWorkspace(it.id) } ?: 0
        val hasUnconfirmedBg = target?.let { backgroundShellManager.hasUnconfirmedTasksForWorkspace(it.id) } == true
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                target?.isSandbox == true ->
                    Text(stringResource(R.string.workspace_sandbox_delete_confirm, target.name))
                target?.isSsh == true ->
                    Text(stringResource(R.string.workspace_remote_delete_confirm, target.name))
                else ->
                    Text(stringResource(R.string.workspace_page_delete_confirm))
            }
            if (activeBgCount > 0) {
                Text(
                    text = stringResource(R.string.background_tasks_confirm_delete_workspace, activeBgCount),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (hasUnconfirmedBg) {
                Text(
                    text = stringResource(R.string.background_shell_unconfirmed_exit_blocked, activeBgCount.coerceAtLeast(1)),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }

    deleteFailure?.let { failure ->
        val isSandbox = failure.workspace.isSandbox
        AlertDialog(
            onDismissRequest = vm::dismissDeleteFailure,
            title = {
                Text(
                    stringResource(
                        if (isSandbox) R.string.workspace_sandbox_delete_kill_failed_title
                        else R.string.workspace_page_delete,
                    ),
                )
            },
            text = {
                Text(
                    if (isSandbox) {
                        stringResource(
                            R.string.workspace_sandbox_delete_kill_failed_desc,
                            failure.workspace.name,
                            failure.message,
                        )
                    } else {
                        failure.message
                    },
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isSandbox) {
                        TextButton(
                            enabled = deletingWorkspaceId == null,
                            onClick = {
                                val target = failure.workspace
                                vm.dismissDeleteFailure()
                                confirmLocalOnlyDelete = target
                            },
                        ) {
                            Text(
                                text = stringResource(R.string.workspace_sandbox_delete_local_only),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        TextButton(
                            enabled = deletingWorkspaceId == null,
                            onClick = {
                                val target = failure.workspace
                                vm.dismissDeleteFailure()
                                vm.delete(target, skipRemoteSandboxKill = false)
                            },
                        ) {
                            Text(stringResource(R.string.workspace_sandbox_delete_retry))
                        }
                    } else {
                        TextButton(onClick = vm::dismissDeleteFailure) {
                            Text(stringResource(R.string.common_confirm))
                        }
                    }
                }
            },
            dismissButton = if (isSandbox) {
                {
                    TextButton(onClick = vm::dismissDeleteFailure) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            } else null,
        )
    }

    RikkaConfirmDialog(
        show = confirmLocalOnlyDelete != null,
        title = stringResource(R.string.workspace_sandbox_delete_local_only),
        confirmText = stringResource(R.string.workspace_sandbox_delete_local_only),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val target = confirmLocalOnlyDelete
            confirmLocalOnlyDelete = null
            if (target != null) {
                vm.delete(target, skipRemoteSandboxKill = true)
            }
        },
        onDismiss = { confirmLocalOnlyDelete = null },
    ) {
        Text(
            stringResource(
                R.string.workspace_sandbox_delete_local_only_confirm,
                confirmLocalOnlyDelete?.name.orEmpty(),
            ),
        )
    }
}

@Composable
private fun EmptyWorkspaceState() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = HugeIcons.File02,
            contentDescription = null,
            modifier = Modifier.size(48.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.workspace_page_empty),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.workspace_page_empty_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun WorkspaceCard(
    workspace: WorkspaceEntity,
    remoteHost: String? = null,
    sandboxConfig: me.rerere.rikkihub.data.db.entity.WorkspaceSandboxConfigEntity? = null,
    shape: Shape,
    divider: Boolean,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onOpen: () -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
        shape = shape,
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (divider) CardGroupDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = AppSpacing.sm, top = 10.dp, bottom = 10.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = HugeIcons.File02,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = workspace.name,
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            workspace.isSandbox -> {
                                val presetLabel = sandboxConfig?.resolvedPreset()?.let { stringResource(it.labelRes()) }
                                    ?: stringResource(R.string.workspace_sandbox_preset_e2b)
                                stringResource(R.string.workspace_sandbox_badge, presetLabel)
                            }
                            workspace.isSsh -> {
                                stringResource(R.string.workspace_remote_badge, remoteHost ?: "PC")
                            }
                            else -> workspace.shellStatus.toShellStatusLabel()
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val sandboxNeedsConfig = workspace.isSandbox && (sandboxConfig == null || sandboxConfig.secretRef.isNullOrBlank())
                    val modeBadgeRes = workspace.mode.badge()
                    val cmBadgeRes = when (workspace.effectiveCodemodeMode) {
                        CodemodeMode.HYBRID -> R.string.workspace_codemode_badge_hybrid
                        CodemodeMode.ONLY -> R.string.workspace_codemode_badge_only
                        CodemodeMode.OFF -> null
                    }
                    val runtimeBadgeRes = when {
                        workspace.remoteEnabled -> null
                        workspace.isSharedRuntime && workspace.shellReady -> R.string.workspace_runtime_badge_shared
                        !workspace.isSharedRuntime && workspace.shellReady -> R.string.workspace_runtime_badge_isolated
                        else -> null
                    }
                    if (sandboxNeedsConfig || modeBadgeRes != null || cmBadgeRes != null || runtimeBadgeRes != null) {
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (sandboxNeedsConfig) {
                                WorkspaceCompactBadge(
                                    text = stringResource(R.string.workspace_sandbox_badge_needs_config),
                                    highlight = true,
                                )
                            }
                            runtimeBadgeRes?.let { res ->
                                WorkspaceCompactBadge(
                                    text = stringResource(res),
                                    highlight = workspace.isSharedRuntime,
                                )
                            }
                            modeBadgeRes?.let { res ->
                                WorkspaceCompactBadge(
                                    text = stringResource(res),
                                    highlight = false,
                                )
                            }
                            cmBadgeRes?.let { res ->
                                WorkspaceCompactBadge(
                                    text = stringResource(res),
                                    highlight = true,
                                )
                            }
                        }
                    }
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(HugeIcons.MoreVertical, contentDescription = null)
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.common_rename)) },
                            leadingIcon = { Icon(HugeIcons.Edit01, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(
                                    imageVector = HugeIcons.Delete01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceCompactBadge(text: String, highlight: Boolean) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = if (highlight) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (highlight) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private enum class WorkspaceCreateSource { LOCAL, SSH, SANDBOX }

@Composable
private fun EditWorkspaceDialog(
    title: String,
    initialName: String,
    existingNames: Set<String>,
    showModeOption: Boolean = false,
    /** Non-null on the create dialog: offers "install the system and set up the environment". */
    initialEnvMirror: WorkspaceEnvMirror? = null,
    sharedRuntimeReady: Boolean = false,
    onDismiss: () -> Unit,
    onConfigureRemote: ((String, WorkspaceMode, CodemodeMode) -> Unit)? = null,
    onConfigureSandbox: ((String, CodemodeMode) -> Unit)? = null,
    /** name, mode, mirror of the environment setup to run (null = none), codemodeMode. */
    onConfirm: (String, WorkspaceMode, WorkspaceEnvMirror?, CodemodeMode) -> Unit,
) {
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    var mode by rememberSaveable { mutableStateOf(WorkspaceMode.NORMAL) }
    var source by rememberSaveable { mutableStateOf(WorkspaceCreateSource.LOCAL) }
    var enableCodemode by rememberSaveable { mutableStateOf(false) }
    var setupEnvironment by rememberSaveable { mutableStateOf(false) }
    var envMirror by rememberSaveable { mutableStateOf(initialEnvMirror ?: WorkspaceEnvMirror.OFFICIAL) }
    val trimmedName = name.trim()
    val isDuplicate = trimmedName.isNotEmpty() && trimmedName in existingNames
    val effectiveMode = if (source == WorkspaceCreateSource.SANDBOX) WorkspaceMode.NORMAL else mode
    val selectedCodemode = if (enableCodemode && effectiveMode != WorkspaceMode.FREEHAND) CodemodeMode.HYBRID else CodemodeMode.OFF
    val canSetupLocalLinux = initialEnvMirror != null && source == WorkspaceCreateSource.LOCAL
    androidx.compose.runtime.LaunchedEffect(canSetupLocalLinux) {
        if (!canSetupLocalLinux) setupEnvironment = false
    }
    androidx.compose.runtime.LaunchedEffect(source) {
        if (source == WorkspaceCreateSource.SANDBOX && mode != WorkspaceMode.NORMAL) {
            mode = WorkspaceMode.NORMAL
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_page_name)) },
                    singleLine = true,
                    isError = isDuplicate,
                    supportingText = if (isDuplicate) {
                        { Text(stringResource(R.string.workspace_page_name_duplicate)) }
                    } else null,
                )
                if (onConfigureRemote != null || onConfigureSandbox != null) {
                    val choices = buildList {
                        add(WorkspaceCreateSource.LOCAL to R.string.workspace_storage_local)
                        if (onConfigureRemote != null) add(WorkspaceCreateSource.SSH to R.string.workspace_storage_remote)
                        if (onConfigureSandbox != null) add(WorkspaceCreateSource.SANDBOX to R.string.workspace_storage_sandbox)
                    }
                    val descRes = when (source) {
                        WorkspaceCreateSource.LOCAL -> R.string.workspace_storage_local_desc
                        WorkspaceCreateSource.SSH -> R.string.workspace_storage_remote_desc
                        WorkspaceCreateSource.SANDBOX -> R.string.workspace_storage_sandbox_desc
                    }
                    WorkspaceChoice(
                        title = R.string.workspace_storage_source,
                        choices = choices,
                        selected = source,
                        description = descRes,
                        onSelect = { source = it },
                    )
                }
                if (showModeOption && source != WorkspaceCreateSource.SANDBOX) {
                    Text(stringResource(R.string.workspace_create_mode), style = MaterialTheme.typography.labelMedium)
                    WorkspaceModeSelector(selected = mode, onSelect = { mode = it }, remote = source == WorkspaceCreateSource.SSH)
                }
                if (showModeOption && effectiveMode != WorkspaceMode.FREEHAND) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { enableCodemode = !enableCodemode }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.workspace_codemode_enable_on_create),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = stringResource(R.string.workspace_codemode_enable_on_create_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = enableCodemode,
                            onCheckedChange = { enableCodemode = it },
                        )
                    }
                }
                if (canSetupLocalLinux) {
                    if (sharedRuntimeReady) {
                        Text(
                            text = stringResource(R.string.workspace_create_auto_shared_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        WorkspaceEnvSetupOption(
                            title = stringResource(R.string.workspace_env_setup_on_create),
                            description = stringResource(R.string.workspace_env_setup_on_create_desc),
                            checked = setupEnvironment,
                            onCheckedChange = { setupEnvironment = it },
                            mirror = envMirror,
                            onMirrorChange = { envMirror = it },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    when {
                        source == WorkspaceCreateSource.SANDBOX && onConfigureSandbox != null ->
                            onConfigureSandbox(trimmedName, selectedCodemode)
                        source == WorkspaceCreateSource.SSH && onConfigureRemote != null ->
                            onConfigureRemote(trimmedName, effectiveMode, selectedCodemode)
                        else ->
                            onConfirm(trimmedName, effectiveMode, envMirror.takeIf { canSetupLocalLinux && !sharedRuntimeReady && setupEnvironment }, selectedCodemode)
                    }
                },
                enabled = name.isNotBlank() && !isDuplicate,
            ) {
                Text(
                    stringResource(
                        when {
                            source == WorkspaceCreateSource.SANDBOX && onConfigureSandbox != null ->
                                R.string.workspace_sandbox_configure_before_create
                            source == WorkspaceCreateSource.SSH && onConfigureRemote != null ->
                                R.string.workspace_remote_configure_before_create
                            else -> R.string.common_save
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

@Composable
private fun <T> WorkspaceChoice(
    @StringRes title: Int,
    choices: List<Pair<T, Int>>,
    selected: T,
    @StringRes description: Int,
    onSelect: (T) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.labelMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().height(36.dp)) {
            choices.forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = value == selected,
                    onClick = { onSelect(value) },
                    shape = segmentShape(index, choices.size),
                    icon = {},
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) {
                    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Text(stringResource(description), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

internal val workspaceModeLabels = listOf(
    WorkspaceMode.NORMAL to R.string.workspace_mode_short_normal,
    WorkspaceMode.FREEHAND to R.string.workspace_mode_short_freehand,
)

internal fun workspaceModeColumns(width: Int, buttonWidths: List<Int>, gap: Int): Int =
    if (buttonWidths.sum() + gap * (buttonWidths.size - 1) <= width) buttonWidths.size else 1

@Composable
internal fun WorkspaceModeSelector(
    selected: WorkspaceMode,
    onSelect: (WorkspaceMode) -> Unit,
    remote: Boolean,
    workspace: WorkspaceEntity? = null,
    host: String? = null,
    assistantCount: Int = 0,
) {
    val labels = workspaceModeLabels.map { stringResource(it.second) }
    val style = MaterialTheme.typography.labelLarge
    val measurer = rememberTextMeasurer()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val density = LocalDensity.current
            val gap = with(density) { 2.dp.roundToPx() }
            val widths = labels.map {
                val width = measurer.measure(it, style, softWrap = false).size.width
                with(density) { (width + 2 * 6.dp.roundToPx()).coerceAtLeast(48.dp.roundToPx()) }
            }
            val columns = workspaceModeColumns(constraints.maxWidth, widths, gap)
            val extra = (constraints.maxWidth - widths.sum() - gap * (columns - 1)) / columns
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                labels.indices.chunked(columns).forEach { row ->
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        row.forEachIndexed { position, index ->
                            val mode = workspaceModeLabels[index].first
                            val weight = if (columns == labels.size) (widths[index] + extra).toFloat() else 1f
                            ChoiceButton(
                                selected = selected == mode,
                                onClick = { onSelect(mode) },
                                modifier = Modifier.weight(weight).fillMaxHeight(),
                                role = Role.RadioButton,
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                shape = segmentShape(position, columns),
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            ) { Text(labels[index], style = style) }
                        }
                    }
                }
            }
        }
        val description = when (selected) {
            WorkspaceMode.NORMAL -> R.string.workspace_mode_normal_desc
            WorkspaceMode.FREEHAND -> R.string.workspace_mode_freehand_desc
        }
        Text(stringResource(description), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (selected == WorkspaceMode.FREEHAND) {
            val location = when {
                remote -> listOfNotNull("SSH", host).joinToString(" · ")
                workspace?.isSharedRuntime == false -> stringResource(R.string.freehand_phone_isolated)
                else -> stringResource(R.string.freehand_phone_shared)
            }
            val command = when {
                workspace?.isFreehandCommandEnabled() == false -> R.string.freehand_commands_off
                resolveFreehandBashApproval(workspace?.toolApprovalOverrides().orEmpty(), remote) -> R.string.freehand_ask
                else -> R.string.freehand_direct
            }
            Text(
                listOfNotNull(
                    location,
                    stringResource(command),
                    if (assistantCount > 0) stringResource(R.string.freehand_assistants, assistantCount) else null,
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            if (remote || workspace?.shellReady == false) {
                Text(
                    stringResource(if (remote) R.string.freehand_ssh_upload else R.string.freehand_linux_needed),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** 列表里跟在状态后面的模式标记；标准模式不标。 */
@StringRes
internal fun WorkspaceMode.badge(): Int? = when (this) {
    WorkspaceMode.NORMAL -> null
    WorkspaceMode.FREEHAND -> R.string.workspace_mode_short_freehand
}

@Composable
private fun SharedRuntimeBannerCard(
    snapshot: me.rerere.rikkihub.data.workspace.SharedRuntimeSnapshot,
    storageStats: me.rerere.rikkihub.data.workspace.RuntimeStorageStats?,
    installProgress: me.rerere.workspace.RootfsInstallProgress?,
    promoteCandidate: WorkspaceEntity?,
    busy: Boolean,
    onInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onPromote: (WorkspaceEntity) -> Unit,
    onOpenTerminal: () -> Unit,
    onManage: () -> Unit,
) {
    val installing = installProgress != null || snapshot.installing
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.ComputerTerminal01,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = if (snapshot.ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.workspace_shared_runtime_title),
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when {
                        installing -> stringResource(R.string.workspace_shared_runtime_installing)
                        snapshot.ready -> buildString {
                            if (snapshot.sharedWorkspaceIds.isEmpty()) {
                                append(stringResource(R.string.workspace_shared_runtime_ready_zero))
                            } else {
                                append(stringResource(R.string.workspace_shared_runtime_ready_summary, snapshot.sharedWorkspaceIds.size))
                            }
                            storageStats?.sharedSizeBytes?.takeIf { it > 0L }?.let { bytes ->
                                append(" · ")
                                append(bytes.fileSizeToString())
                            }
                        }
                        else -> stringResource(R.string.workspace_shared_runtime_not_installed)
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (installing) {
                    OutlinedButton(
                        onClick = onCancelInstall,
                        contentPadding = androidx.compose.material3.ButtonDefaults.SmallContentPadding,
                    ) {
                        Text(stringResource(R.string.common_cancel))
                    }
                } else if (snapshot.ready) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(onClick = onOpenTerminal, enabled = !busy) {
                            Icon(
                                imageVector = HugeIcons.ComputerTerminal01,
                                contentDescription = stringResource(R.string.workspace_shared_runtime_open_terminal),
                            )
                        }
                        FilledTonalButton(
                            onClick = onManage,
                            enabled = !busy,
                            contentPadding = androidx.compose.material3.ButtonDefaults.SmallContentPadding,
                        ) {
                            Text(stringResource(R.string.workspace_shared_runtime_manage))
                        }
                    }
                } else {
                    FilledTonalButton(
                        onClick = onInstall,
                        enabled = !busy,
                        contentPadding = androidx.compose.material3.ButtonDefaults.SmallContentPadding,
                    ) {
                        Text(stringResource(R.string.common_install))
                    }
                }
            }
            installProgress?.let { RootfsProgress(it) }
            if (!installing && !snapshot.ready && promoteCandidate != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.workspace_shared_runtime_promote_banner, promoteCandidate.name),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onPromote(promoteCandidate) }, enabled = !busy) {
                        Text(stringResource(R.string.workspace_shared_runtime_promote_action))
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedRuntimeInstallDialog(
    initialMirror: WorkspaceEnvMirror,
    onDismiss: () -> Unit,
    onConfirm: (WorkspaceEnvMirror, String?, Boolean) -> Unit,
) {
    var mirror by rememberSaveable { mutableStateOf(initialMirror) }
    var customUrl by rememberSaveable { mutableStateOf("") }
    var setupEnv by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_shared_runtime_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.workspace_shared_mirror_label),
                modifier = Modifier.padding(horizontal = 12.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = mirror == WorkspaceEnvMirror.CHINA,
                        onClick = { mirror = WorkspaceEnvMirror.CHINA },
                        label = { Text(stringResource(R.string.workspace_shared_mirror_china)) },
                    )
                    FilterChip(
                        selected = mirror == WorkspaceEnvMirror.OFFICIAL,
                        onClick = { mirror = WorkspaceEnvMirror.OFFICIAL },
                        label = { Text(stringResource(R.string.workspace_shared_mirror_official)) },
                    )
                }
                OutlinedTextField(
                    value = customUrl,
                    onValueChange = { customUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Custom rootfs URL (optional)") },
                    singleLine = true,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { setupEnv = !setupEnv }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.workspace_env_setup_on_create), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            stringResource(R.string.workspace_env_setup_on_create_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = setupEnv, onCheckedChange = { setupEnv = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(mirror, customUrl.trim().ifEmpty { null }, setupEnv) }) {
                Text(stringResource(R.string.common_install))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

@Composable
private fun SharedRuntimeManageSheet(
    snapshot: me.rerere.rikkihub.data.workspace.SharedRuntimeSnapshot,
    storageStats: me.rerere.rikkihub.data.workspace.RuntimeStorageStats?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenEnvSetup: () -> Unit,
    onToggleCompatMode: (Boolean) -> Unit,
    onMirrorChange: (WorkspaceEnvMirror) -> Unit,
    onCleanCache: (me.rerere.rikkihub.data.workspace.CacheCleanScope) -> Unit,
    onReinstall: () -> Unit,
    onUninstall: () -> Unit,
) {
    me.rerere.rikkihub.ui.components.ui.ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = androidx.compose.material3.rememberBottomSheetState(
            initialValue = androidx.compose.material3.SheetValue.Hidden,
            enabledValues = setOf(androidx.compose.material3.SheetValue.Hidden, androidx.compose.material3.SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.workspace_shared_runtime_title),
                modifier = Modifier.padding(horizontal = 12.dp),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            me.rerere.rikkihub.ui.components.ui.CompactListItem(
                headlineContent = { Text(stringResource(R.string.workspace_shared_runtime_open_terminal)) },
                supportingContent = { Text(stringResource(R.string.workspace_shared_runtime_open_terminal_desc)) },
                modifier = Modifier.clickable(enabled = !busy, onClick = onOpenTerminal),
            )
            me.rerere.rikkihub.ui.components.ui.CompactListItem(
                headlineContent = { Text(stringResource(R.string.workspace_env_title)) },
                supportingContent = { Text(stringResource(R.string.workspace_env_configure)) },
                modifier = Modifier.clickable(enabled = !busy, onClick = onOpenEnvSetup),
            )
            me.rerere.rikkihub.ui.components.ui.CompactListItem(
                headlineContent = { Text(stringResource(R.string.workspace_detail_compatibility_mode)) },
                trailingContent = {
                    Switch(
                        checked = snapshot.shellCompatibilityMode,
                        onCheckedChange = onToggleCompatMode,
                        enabled = !busy,
                    )
                },
            )
            Text(
                text = stringResource(R.string.workspace_shared_mirror_label),
                modifier = Modifier.padding(horizontal = 12.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                modifier = Modifier.padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = snapshot.mirror == WorkspaceEnvMirror.CHINA,
                    onClick = { onMirrorChange(WorkspaceEnvMirror.CHINA) },
                    label = { Text(stringResource(R.string.workspace_shared_mirror_china)) },
                )
                FilterChip(
                    selected = snapshot.mirror == WorkspaceEnvMirror.OFFICIAL,
                    onClick = { onMirrorChange(WorkspaceEnvMirror.OFFICIAL) },
                    label = { Text(stringResource(R.string.workspace_shared_mirror_official)) },
                )
            }
            androidx.compose.material3.HorizontalDivider()
            val dlBytes = storageStats?.rootfsCacheBytes ?: 0L
            val sysBytes = storageStats?.systemCacheBytes ?: 0L
            me.rerere.rikkihub.ui.components.ui.CompactListItem(
                headlineContent = { Text(stringResource(R.string.workspace_shared_runtime_clean_download_cache)) },
                supportingContent = { Text(dlBytes.fileSizeToString()) },
                modifier = Modifier.clickable(enabled = !busy) {
                    onCleanCache(me.rerere.rikkihub.data.workspace.CacheCleanScope.DOWNLOAD_CACHE)
                },
            )
            me.rerere.rikkihub.ui.components.ui.CompactListItem(
                headlineContent = { Text(stringResource(R.string.workspace_shared_runtime_clean_all_cache)) },
                supportingContent = { Text((dlBytes + sysBytes).fileSizeToString()) },
                modifier = Modifier.clickable(enabled = !busy) {
                    onCleanCache(me.rerere.rikkihub.data.workspace.CacheCleanScope.ALL)
                },
            )
            androidx.compose.material3.HorizontalDivider()
            me.rerere.rikkihub.ui.components.ui.CompactListItem(
                headlineContent = { Text(stringResource(R.string.workspace_shared_runtime_reinstall)) },
                modifier = Modifier.clickable(enabled = !busy, onClick = onReinstall),
            )
            me.rerere.rikkihub.ui.components.ui.CompactListItem(
                headlineContent = {
                    Text(
                        stringResource(R.string.workspace_shared_runtime_uninstall),
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                modifier = Modifier.clickable(enabled = !busy, onClick = onUninstall),
            )
        }
    }
}
