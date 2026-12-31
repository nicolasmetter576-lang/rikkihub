package me.rerere.rikkihub.ui.pages.extensions.workspace

import me.rerere.rikkihub.ui.components.ui.BottomTabs
import me.rerere.rikkihub.ui.components.ui.BottomTab
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.AppSpacing
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.ui.graphics.vector.ImageVector
import me.rerere.rikkihub.ui.components.ui.switchItem
import me.rerere.rikkihub.data.ai.tools.toolEnabled
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror
import me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupState
import me.rerere.rikkihub.data.workspace.WorkspaceEnvStatus
import me.rerere.rikkihub.data.workspace.defaultRootfsUrl
import me.rerere.rikkihub.data.workspace.WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ComputerPhoneSync
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Bash
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.FolderSymlink
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.workspace.WorkspaceTransferState
import me.rerere.rikkihub.Screen
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.resolvedName
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import org.koin.compose.koinInject
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.ai.tools.workspaceToolApprovalItemsFor
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.components.ui.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.ui.semantics.Role
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.ui.theme.formLabel
import me.rerere.rikkihub.utils.fileSizeToString
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

/**
 * 工具线 T0–T2 单项快验通过后开放；这不是用户总开关，也不表示设备 COW 已放行。
 */
private const val WORKSPACE_TOOL_ENABLEMENT_UI_ENABLED = true

private enum class WorkspaceDetailTab(@StringRes val label: Int, val icon: ImageVector) {
    BASIC(R.string.workspace_detail_tab_basic, HugeIcons.Settings03),
    FILES(R.string.workspace_detail_tab_files, HugeIcons.File02),
}

@Composable
fun WorkspaceDetailPage(id: String, showFiles: Boolean = false) {
    val navController = LocalNavController.current
    val vm: WorkspaceDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val state by vm.state.collectAsStateWithLifecycle()
    val installProgress by vm.installProgress.collectAsStateWithLifecycle()
    val installError by vm.installError.collectAsStateWithLifecycle()
    val settingsError by vm.settingsError.collectAsStateWithLifecycle()
    val envSetup by vm.envSetup.collectAsStateWithLifecycle()
    val envStatus by vm.envStatus.collectAsStateWithLifecycle()
    var showEnvSheet by remember { mutableStateOf(false) }
    var shownTab by rememberSaveable { mutableStateOf<WorkspaceDetailTab?>(null) }
    val tabs = listOf(WorkspaceDetailTab.BASIC, WorkspaceDetailTab.FILES)
    val pagerState = rememberPagerState(initialPage = if (showFiles) 1 else 0) { tabs.size }
    LaunchedEffect(tabs) {
        if (state.workspace == null) return@LaunchedEffect
        shownTab?.let { tabs.indexOf(it) }?.takeIf { it >= 0 }?.let { pagerState.scrollToPage(it) }
        snapshotFlow { pagerState.settledPage }.collect { shownTab = tabs.getOrNull(it) }
    }
    val scope = rememberCoroutineScope()
    val terminals: WorkspaceTerminalSessionManager = koinInject()
    val terminalState by remember(state.workspace?.root) { terminals.observeWorkspace(state.workspace?.root ?: id) }
        .collectAsStateWithLifecycle(initialValue = WorkspaceTerminalTabsState())
    val terminalCount = terminalState.tabs.size
    var pendingSwitch by remember(id) { mutableStateOf<WorkspaceModeChange?>(null) }
    var confirmCodemodeOffActive by remember { mutableStateOf(false) }
    var showCodemodeApprovalSheet by remember { mutableStateOf(false) }
    pendingSwitch?.let { change ->
        me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog(
            show = true,
            title = stringResource(R.string.workspace_mode_switch_active_title),
            confirmText = stringResource(
                if (change.generating) R.string.workspace_stop_switch else R.string.workspace_mode_switch_confirm,
            ),
            dismissText = stringResource(R.string.common_cancel),
            onConfirm = {
                pendingSwitch = null
                vm.setMode(change)
            },
            onDismiss = { pendingSwitch = null },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (change.generating) Text(stringResource(R.string.workspace_switch_interrupt))
                if (change.unconfirmed) Text(stringResource(R.string.workspace_switch_unconfirmed))
                if (change.backgroundTaskCount > 0) {
                    Text(stringResource(R.string.background_tasks_confirm_switch_workspace, change.backgroundTaskCount))
                }
                if (terminalCount > 0) Text(stringResource(R.string.workspace_switch_terminals, terminalCount))
            }
        }
    }
    me.rerere.rikkihub.ui.components.ui.RikkaConfirmDialog(
        show = confirmCodemodeOffActive,
        title = stringResource(R.string.workspace_mode_switch_active_title),
        confirmText = stringResource(R.string.workspace_mode_switch_confirm),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            confirmCodemodeOffActive = false
            vm.setCodemodeMode(CodemodeMode.OFF)
        },
        onDismiss = { confirmCodemodeOffActive = false },
    ) { Text(stringResource(R.string.workspace_codemode_off_active_text)) }
    var showInstallDialog by remember { mutableStateOf(false) }
    var showRemoteDialog by remember { mutableStateOf(false) }
    var showSandboxDialog by remember { mutableStateOf(false) }
    val remoteStatus by vm.remoteStatus.collectAsStateWithLifecycle()
    val sandboxStatus by vm.sandboxStatus.collectAsStateWithLifecycle()
    val sandboxActionBusy by vm.sandboxActionBusy.collectAsStateWithLifecycle()
    val sandboxActionError by vm.sandboxActionError.collectAsStateWithLifecycle()
    val sandboxResetFailure by vm.sandboxResetFailure.collectAsStateWithLifecycle()
    val localTransfer by vm.localTransfer.collectAsStateWithLifecycle()
    val hasConversionBaseline by vm.hasConversionBaseline.collectAsStateWithLifecycle()
    val unboundLocalFiles by vm.unboundLocalFiles.collectAsStateWithLifecycle()
    var localTransferRequest by remember { mutableStateOf<LocalTransferRequest?>(null) }
    val sharedRuntimeSnapshot by vm.sharedRuntimeState.collectAsStateWithLifecycle()
    val storageStats by vm.storageStats.collectAsStateWithLifecycle()
    val runtimeModeBusy by vm.runtimeModeBusy.collectAsStateWithLifecycle()
    var confirmSharedReinstall by rememberSaveable { mutableStateOf(false) }
    var confirmMergeToShared by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = tabs.getOrNull(pagerState.currentPage) == WorkspaceDetailTab.FILES && state.path.isNotBlank()) {
        vm.goUp()
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(
                        text = state.workspace?.name ?: stringResource(R.string.workspace_detail_title),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = {
                        vm.refresh()
                    }) {
                        Icon(HugeIcons.Refresh01, contentDescription = null)
                    }
                    if (state.workspace?.shellReady == true && state.workspace?.isSandbox != true) {
                        IconButton(onClick = { navController.navigate(Screen.WorkspaceTerminal(id)) }) {
                            Icon(HugeIcons.ComputerTerminal01, contentDescription = null)
                        }
                    }
                },
            )
        },
        bottomBar = {
            BottomTabs {
                tabs.forEachIndexed { index, tab ->
                    BottomTab(
                        selected = pagerState.currentPage == index,
                        label = { Text(stringResource(tab.label)) },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                    )
                }
            }
        },
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .padding(innerPadding)
                .fillMaxSize(),
        ) { page ->
            when (tabs.getOrNull(page) ?: WorkspaceDetailTab.BASIC) {

                WorkspaceDetailTab.BASIC -> WorkspaceBasicPage(
                    workspace = state.workspace,
                    remoteStatus = remoteStatus,
                    onOpenRemoteConfig = { showRemoteDialog = true },
                    sandboxStatus = sandboxStatus,
                    sandboxActionBusy = sandboxActionBusy,
                    sandboxActionError = sandboxActionError,
                    sandboxResetFailure = sandboxResetFailure,
                    onDismissSandboxResetFailure = vm::dismissSandboxResetFailure,
                    onRefreshSandboxStatus = vm::refreshSandboxStatus,
                    onPauseSandbox = vm::pauseSandbox,
                    onResetSandbox = { expectedSandboxId ->
                        vm.resetSandbox(
                            expectedSandboxId = expectedSandboxId,
                            forceClearLocalWithoutKill = false,
                        )
                    },
                    onForceClearLocalResetSandbox = { expectedSandboxId ->
                        vm.resetSandbox(
                            expectedSandboxId = expectedSandboxId,
                            forceClearLocalWithoutKill = true,
                        )
                    },
                    onClearSandboxUncertain = vm::clearSandboxUncertainCreate,
                    onOpenSandboxConfig = { showSandboxDialog = true },
                    localTransfer = localTransfer,
                    hasConversionBaseline = hasConversionBaseline,
                    onLocalTransferRequest = { localTransferRequest = it },
                    onCancelLocalTransfer = vm::cancelLocalTransfer,
                    onAbandonConversion = vm::abandonConversion,
                    onCloseLocalTransfer = vm::dismissLocalTransfer,
                    presetVm = vm,
                    installProgress = installProgress,
                    onInstallRootfs = {
                        val ws = state.workspace
                        if (ws?.isSharedRuntime == true && ws.shellReady) {
                            confirmSharedReinstall = true
                        } else {
                            showInstallDialog = true
                        }
                    },
                    onCancelInstall = vm::cancelRootfsInstall,
                    sharedRuntimeSnapshot = sharedRuntimeSnapshot,
                    hasOrphanIsolatedDir = storageStats?.orphanIsolatedWorkspaceIds?.contains(id) == true,
                    runtimeModeBusy = runtimeModeBusy,
                    onSwitchRuntimeMode = { action ->
                        if (action == "merge_to_shared") {
                            confirmMergeToShared = true
                        } else {
                            vm.switchRuntimeMode(action)
                        }
                    },
                    envSetup = envSetup,
                    envStatus = envStatus,
                    onOpenEnvSetup = {
                        if (envSetup == null) vm.refreshEnvStatus()
                        showEnvSheet = true
                    },
                    onFirstMessageFileSnapshotDepthChange = vm::setFirstMessageFileSnapshotDepth,
                    onOpenDeviceDirectory = { navController.navigate(Screen.WorkspaceDeviceDirectory(id)) },
                    onOpenLanSync = { navController.navigate(Screen.WorkspaceLanSync(id)) },
                    onToolApprovalChange = vm::setToolApproval,
                    onFreehandContextEditingChange = vm::setFreehandContextEditing,
                    onFreehandContextUsageChange = vm::setFreehandContextUsage,
                    onToolEnablementChange = vm::setToolEnablement,
                    onToolEnablementReset = vm::resetToolEnablement,
                    onShellCompatibilityModeChange = vm::setShellCompatibilityMode,
                    onFirstMessageFileSnapshotChange = vm::setFirstMessageFileSnapshot,
                    onExposedMountChange = vm::setExposedMount,
                    onSubagentModelChange = vm::setSubagentModel,
                    onSubagentAllowContextChange = vm::setSubagentAllowContext,
                    hostMountEntries = vm::hostMountEntries,
                    terminalCount = terminalCount,
                    onModeChange = { target ->
                        val current = state.workspace ?: return@WorkspaceBasicPage
                        if (target == current.mode) return@WorkspaceBasicPage
                        scope.launch {
                            val change = vm.modeChange(current, target)
                            if (change.needsConfirmation) pendingSwitch = change else vm.setMode(change)
                        }
                    },
                    onCodemodeModeChange = { target ->
                        val current = state.workspace?.resolvedCodemodeMode ?: return@WorkspaceBasicPage
                        if (target == current) return@WorkspaceBasicPage
                        if (target == CodemodeMode.OFF && vm.hasActiveModelExecution()) {
                            confirmCodemodeOffActive = true
                        } else {
                            vm.setCodemodeMode(target)
                        }
                    },
                    onOpenCodemodeApproval = { showCodemodeApprovalSheet = true },
                )

                WorkspaceDetailTab.FILES -> WorkspaceFilesBrowser(
                    workspaceId = id,
                    vm = vm,
                    state = state,
                )
            }
        }
    }

    RikkaConfirmDialog(
        show = confirmSharedReinstall,
        title = stringResource(R.string.workspace_shared_runtime_reinstall),
        confirmText = stringResource(R.string.common_confirm),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            confirmSharedReinstall = false
            showInstallDialog = true
        },
        onDismiss = { confirmSharedReinstall = false },
    ) {
        Text(stringResource(R.string.workspace_shared_runtime_reinstall_confirm, sharedRuntimeSnapshot.sharedWorkspaceIds.size))
    }

    RikkaConfirmDialog(
        show = confirmMergeToShared,
        title = stringResource(R.string.workspace_shared_runtime_merge_action),
        confirmText = stringResource(R.string.common_confirm),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            confirmMergeToShared = false
            vm.switchRuntimeMode("merge_to_shared")
        },
        onDismiss = { confirmMergeToShared = false },
    ) {
        Text(stringResource(R.string.workspace_runtime_merge_confirm))
    }

    state.workspace?.let { workspace ->
        if (showInstallDialog) {
            InstallRootfsDialog(
                workspace = workspace,
                initialEnvMirror = vm.lastEnvMirror,
                onDismiss = { showInstallDialog = false },
                onConfirm = { url, envMirror ->
                    vm.installRootfs(url, envMirror)
                    showInstallDialog = false
                },
            )
        }
        if (showCodemodeApprovalSheet && workspace.mode != WorkspaceMode.FREEHAND) {
            CodemodeApprovalSheet(
                selected = workspace.resolvedCodemodeApproval,
                onSelect = { policy ->
                    vm.setCodemodeApproval(policy)
                    showCodemodeApprovalSheet = false
                },
                onDismiss = { showCodemodeApprovalSheet = false },
            )
        }
    }

    LocalTransferDialogs(
        request = localTransferRequest,
        onRequestDone = { localTransferRequest = null },
        workspaceName = state.workspace?.name.orEmpty(),
        transfer = localTransfer,
        showLinuxHint = state.workspace?.let { !it.shellReady } == true,
        loadPreflight = vm::conversionPreflight,
        onStartConversion = vm::startConversion,
        hasLocalChanges = vm::hasLocalChangesSinceConversion,
        loadPreview = vm::previewPushback,
        onStartPushback = vm::startPushback,
        reconnect = vm::reconnectToPc,
        onDismissResult = vm::dismissLocalTransfer,
        onOpenLanSync = { navController.navigate(Screen.WorkspaceLanSync(id)) },
    )

    if (showRemoteDialog && state.workspace?.isSandbox != true) {
        val ws = state.workspace
        WorkspaceRemoteConfigDialog(
            title = stringResource(R.string.workspace_remote_title),
            workspaceId = id,
            initialStatus = remoteStatus,
            allowUnbind = ws?.isSsh == true,
            onTestAndBrowse = vm::testAndBrowseRemote,
            onSave = vm::saveRemote,
            onUnbind = if (ws?.isSsh == true) vm::unbindRemote else null,
            notice = listOfNotNull(
                if (unboundLocalFiles) stringResource(R.string.workspace_remote_local_files_notice) else null,
                if (ws?.mode == WorkspaceMode.FREEHAND) stringResource(R.string.freehand_ssh_upload) else null,
            ).joinToString("\n").ifEmpty { null },
            extraActions = if (localTransfer == null || localTransfer?.status == WorkspaceTransferState.Status.DONE) {
                {
                    LocalTransferPanelActions(isRemote = ws?.isSsh == true, hasBaseline = hasConversionBaseline) {
                        showRemoteDialog = false
                        localTransferRequest = it
                    }
                }
            } else {
                null
            },
            onDismiss = { showRemoteDialog = false },
        )
    }

    if (showSandboxDialog && state.workspace?.isSandbox == true) {
        WorkspaceSandboxEditorDialog(
            title = stringResource(R.string.workspace_sandbox_title_edit),
            workspaceId = id,
            initialSnapshot = sandboxStatus,
            onTestConnection = vm::testSandboxConnection,
            onSave = vm::saveSandboxConfig,
            onDismiss = { showSandboxDialog = false },
        )
    }

    if (showEnvSheet) {
        WorkspaceEnvSetupSheet(
            setup = envSetup,
            status = envStatus,
            initialMirror = vm.lastEnvMirror,
            onStart = vm::startEnvSetup,
            onCancel = vm::cancelEnvSetup,
            onDismissResult = vm::dismissEnvSetup,
            onDismiss = { showEnvSheet = false },
        )
    }

    settingsError?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissSettingsError,
            title = { Text(stringResource(R.string.workspace_detail_settings_save_failed)) },
            text = { Text(message.ifBlank { stringResource(R.string.workspace_detail_settings_save_failed) }) },
            confirmButton = {
                TextButton(onClick = vm::dismissSettingsError) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
        )
    }

    installError?.let { message ->
        AlertDialog(
            onDismissRequest = vm::dismissInstallError,
            title = { Text(stringResource(R.string.workspace_detail_rootfs_install_failed)) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = vm::dismissInstallError) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
        )
    }

}

/**
 * 基础页：设置页同款分组列表（CardGroup），每行一个开关或入口。Shell 状态行右侧就是安装 Rootfs；
 * 原有项目角色和工具授权保留在进阶设置中。
 */
@Composable
private fun WorkspaceBasicPage(
    workspace: WorkspaceEntity?,
    remoteStatus: me.rerere.rikkihub.data.workspace.WorkspaceRemoteStatus?,
    onOpenRemoteConfig: () -> Unit,
    sandboxStatus: me.rerere.rikkihub.data.workspace.WorkspaceSandboxStatusSnapshot?,
    sandboxActionBusy: Boolean,
    sandboxActionError: String?,
    sandboxResetFailure: SandboxResetFailure?,
    onDismissSandboxResetFailure: () -> Unit,
    onRefreshSandboxStatus: () -> Unit,
    onPauseSandbox: () -> Unit,
    onResetSandbox: (expectedSandboxId: String?) -> Unit,
    onForceClearLocalResetSandbox: (expectedSandboxId: String?) -> Unit,
    onClearSandboxUncertain: () -> Unit,
    onOpenSandboxConfig: () -> Unit,
    localTransfer: me.rerere.rikkihub.data.workspace.WorkspaceTransferState?,
    hasConversionBaseline: Boolean,
    onLocalTransferRequest: (LocalTransferRequest) -> Unit,
    onCancelLocalTransfer: () -> Unit,
    onAbandonConversion: () -> Unit,
    onCloseLocalTransfer: () -> Unit,
    presetVm: WorkspaceDetailVM,
    installProgress: RootfsInstallProgress?,
    onInstallRootfs: () -> Unit,
    onCancelInstall: () -> Unit,
    sharedRuntimeSnapshot: me.rerere.rikkihub.data.workspace.SharedRuntimeSnapshot,
    hasOrphanIsolatedDir: Boolean,
    runtimeModeBusy: Boolean,
    onSwitchRuntimeMode: (String) -> Unit,
    envSetup: WorkspaceEnvSetupState?,
    envStatus: WorkspaceEnvStatus?,
    onOpenEnvSetup: () -> Unit,
    onFirstMessageFileSnapshotDepthChange: (Int) -> Unit,
    onOpenDeviceDirectory: () -> Unit,
    onOpenLanSync: () -> Unit,
    onToolApprovalChange: (String, Boolean) -> Unit,
    onFreehandContextEditingChange: (Boolean) -> Unit,
    onFreehandContextUsageChange: (Boolean) -> Unit,
    onToolEnablementChange: (String, Boolean) -> Unit,
    onToolEnablementReset: () -> Unit,
    onShellCompatibilityModeChange: (Boolean) -> Unit,
    onFirstMessageFileSnapshotChange: (Boolean) -> Unit,
    onExposedMountChange: (String, Boolean) -> Unit,
    onSubagentModelChange: (String?) -> Unit,
    onSubagentAllowContextChange: (Boolean) -> Unit,
    hostMountEntries: (String) -> List<WorkspaceFileEntry>,
    terminalCount: Int,
    onModeChange: (WorkspaceMode) -> Unit,
    onCodemodeModeChange: (CodemodeMode) -> Unit,
    onOpenCodemodeApproval: () -> Unit,
) {
    val freehand = workspace?.mode == WorkspaceMode.FREEHAND && workspace.isSandbox.not()
    val shellStatus = workspace?.shellStatus
    val isSandbox = workspace?.isSandbox == true
    val isSsh = workspace?.isSsh == true
    val isRemote = workspace?.remoteEnabled == true
    val installing = installProgress != null || shellStatus == WorkspaceShellStatus.INSTALLING.name
    val rootfsReady = shellStatus == WorkspaceShellStatus.READY.name
    val installButtonText = when {
        installing -> stringResource(R.string.workspace_detail_installing)
        rootfsReady -> stringResource(R.string.workspace_detail_reinstall_rootfs)
        else -> stringResource(R.string.workspace_detail_install_rootfs)
    }
    // null = 存储 JSON 损坏 (fail-closed: 视为全部不可用)
    val enablement = workspace?.let { WorkspaceToolEnablement.tryParse(it.toolEnablement) }
    val subagentEnabled = enablement?.toolEnabled(BuiltinToolIds.SUBAGENT) == true
    var advanced by rememberSaveable(workspace?.id) { mutableStateOf(false) }
    val navigator = LocalNavController.current
    val contextEditing = LocalSettings.current.toolExecution.freehandContextEditing
    val contextUsage = LocalSettings.current.toolExecution.freehandContextUsage
    val assistants = LocalSettings.current.assistants.filter { workspace != null && it.workspaceId?.toString() == workspace.id }
    val groupModifier = Modifier.padding(horizontal = AppSpacing.xxs)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (isSandbox) {
            item {
                WorkspaceSandboxCard(
                    snapshot = sandboxStatus,
                    busy = sandboxActionBusy,
                    error = sandboxActionError,
                    resetFailure = sandboxResetFailure,
                    onDismissResetFailure = onDismissSandboxResetFailure,
                    onRefreshStatus = onRefreshSandboxStatus,
                    onPause = onPauseSandbox,
                    onReset = onResetSandbox,
                    onForceClearLocalReset = onForceClearLocalResetSandbox,
                    onClearUncertain = onClearSandboxUncertain,
                    onEdit = onOpenSandboxConfig,
                    modifier = groupModifier,
                )
            }
        }
        item {
            CardGroup(
                modifier = groupModifier,
                title = { Text(stringResource(R.string.workspace_detail_workspace_info)) },
            ) {
                item(
                    headlineContent = { Text(stringResource(R.string.workspace_detail_name)) },
                    trailingContent = {
                        WorkspaceRowValue(workspace?.name ?: stringResource(R.string.workspace_detail_loading))
                    },
                )
                if (!isSandbox) {
                    item(
                        onClick = if (workspace != null) onOpenRemoteConfig else null,
                        headlineContent = { Text(stringResource(R.string.workspace_remote_title)) },
                        supportingContent = {
                            val cfg = remoteStatus?.config
                            Text(
                                when {
                                    isSsh && cfg != null -> stringResource(
                                        R.string.workspace_remote_desc_connected,
                                        "${cfg.username}@${cfg.host}:${cfg.port}",
                                        cfg.remotePath,
                                    )
                                    hasConversionBaseline -> stringResource(R.string.workspace_converted_desc)
                                    else -> stringResource(R.string.workspace_remote_desc_disconnected)
                                },
                            )
                        },
                        trailingContent = {
                            FilledTonalButton(
                                onClick = onOpenRemoteConfig,
                                enabled = workspace != null,
                                contentPadding = ButtonDefaults.SmallContentPadding,
                            ) {
                                Text(
                                    stringResource(
                                        if (isSsh) R.string.workspace_remote_action_edit
                                        else R.string.workspace_remote_action_connect,
                                    ),
                                )
                            }
                        },
                    )
                    if (workspace != null) {
                        localTransferItem(
                            transfer = localTransfer,
                            onRequest = onLocalTransferRequest,
                            onCancel = onCancelLocalTransfer,
                            onAbandon = onAbandonConversion,
                            onClose = onCloseLocalTransfer,
                        )
                    }
                }
                if (!isRemote) {
                    item(
                        headlineContent = { Text(stringResource(R.string.workspace_detail_shell_status)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(workspace?.shellStatus?.toShellStatusLabel() ?: "-")
                                installProgress?.let { RootfsProgress(it) }
                            }
                        },
                        trailingContent = {
                            if (installProgress != null) {
                                // 安装在服务级跑（App/Web 共用），任意一端都能取消
                                OutlinedButton(
                                    onClick = onCancelInstall,
                                    contentPadding = ButtonDefaults.SmallContentPadding,
                                    shape = MaterialTheme.shapes.medium,
                                ) {
                                    Text(stringResource(R.string.common_cancel))
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = onInstallRootfs,
                                    enabled = workspace != null && !installing,
                                    contentPadding = ButtonDefaults.SmallContentPadding
                                ) {
                                    Text(installButtonText)
                                }
                            }
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.workspace_env_title)) },
                        supportingContent = { Text(workspaceEnvRowText(rootfsReady, envSetup, envStatus)) },
                        trailingContent = {
                            FilledTonalButton(
                                onClick = onOpenEnvSetup,
                                enabled = envSetup != null || (rootfsReady && !installing),
                                contentPadding = ButtonDefaults.SmallContentPadding,
                                modifier = Modifier.testTag("workspace_env_open")
                            ) {
                                Text(stringResource(R.string.workspace_env_configure))
                            }
                        },
                    )
                    if (workspace != null) {
                        item(
                            headlineContent = { Text(stringResource(R.string.workspace_runtime_mode_title)) },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        stringResource(
                                            if (workspace.isSharedRuntime) R.string.workspace_runtime_mode_shared_desc
                                            else R.string.workspace_runtime_mode_isolated_desc,
                                        ),
                                    )
                                    @OptIn(ExperimentalLayoutApi::class)
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (workspace.isSharedRuntime) {
                                            if (sharedRuntimeSnapshot.ready) {
                                                OutlinedButton(
                                                    onClick = { onSwitchRuntimeMode("isolated_clone") },
                                                    enabled = !installing && !runtimeModeBusy,
                                                    contentPadding = ButtonDefaults.SmallContentPadding,
                                                ) {
                                                    Text(stringResource(R.string.workspace_runtime_detach_clone))
                                                }
                                            }
                                            OutlinedButton(
                                                onClick = { onSwitchRuntimeMode("isolated_fresh") },
                                                enabled = !installing && !runtimeModeBusy,
                                                contentPadding = ButtonDefaults.SmallContentPadding,
                                            ) {
                                                Text(stringResource(R.string.workspace_runtime_detach_fresh))
                                            }
                                            if (hasOrphanIsolatedDir) {
                                                OutlinedButton(
                                                    onClick = { onSwitchRuntimeMode("clean_orphan") },
                                                    enabled = !installing && !runtimeModeBusy,
                                                    contentPadding = ButtonDefaults.SmallContentPadding,
                                                ) {
                                                    Text(stringResource(R.string.workspace_runtime_orphan_clean))
                                                }
                                            }
                                        } else {
                                            if (!sharedRuntimeSnapshot.ready && workspace.shellReady) {
                                                FilledTonalButton(
                                                    onClick = { onSwitchRuntimeMode("promote_to_shared") },
                                                    enabled = !installing && !runtimeModeBusy,
                                                    contentPadding = ButtonDefaults.SmallContentPadding,
                                                ) {
                                                    Text(stringResource(R.string.workspace_shared_runtime_promote_action))
                                                }
                                            }
                                            if (sharedRuntimeSnapshot.ready) {
                                                OutlinedButton(
                                                    onClick = { onSwitchRuntimeMode("merge_to_shared") },
                                                    enabled = !installing && !runtimeModeBusy,
                                                    contentPadding = ButtonDefaults.SmallContentPadding,
                                                ) {
                                                    Text(stringResource(R.string.workspace_shared_runtime_merge_action))
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
                if (workspace != null && !isSandbox) {
                    item(
                        headlineContent = { Text(stringResource(R.string.workspace_detail_mode_title)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                WorkspaceModeSelector(
                                    selected = workspace.mode,
                                    onSelect = onModeChange,
                                    remote = isSsh,
                                    workspace = workspace,
                                    host = remoteStatus?.config?.host,
                                    assistantCount = assistants.size,
                                )
                                if (terminalCount > 0) Text(stringResource(R.string.workspace_switch_terminals, terminalCount))
                                if (freehand) {
                                    Text(
                                        stringResource(R.string.freehand_paused),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                    )
                }
                if (workspace != null && freehand) {
                    if (enablement != null) {
                        switchItem(
                            checked = workspace.isFreehandCommandEnabled(),
                            onCheckedChange = { onToolEnablementChange(BuiltinToolIds.BASH, it) },
                        ) { Text(stringResource(R.string.freehand_commands)) }
                    }
                    switchItem(
                        checked = resolveFreehandBashApproval(workspace.toolApprovalOverrides(), isRemote),
                        onCheckedChange = { onToolApprovalChange(BuiltinToolIds.BASH, it) },
                    ) { Text(stringResource(R.string.freehand_ask)) }
                    switchItem(
                        checked = contextEditing,
                        onCheckedChange = onFreehandContextEditingChange,
                        supportingContent = { Text(stringResource(R.string.freehand_context_editing_desc)) },
                    ) { Text(stringResource(R.string.freehand_context_editing)) }
                    switchItem(
                        checked = contextUsage,
                        onCheckedChange = onFreehandContextUsageChange,
                        supportingContent = { Text(stringResource(R.string.freehand_context_usage_desc)) },
                    ) { Text(stringResource(R.string.freehand_context_usage)) }
                }
                if (workspace != null && !freehand) {
                    val codemodeOptions = listOf(
                        CodemodeMode.OFF to R.string.workspace_codemode_short_off,
                        CodemodeMode.HYBRID to R.string.workspace_codemode_short_hybrid,
                        CodemodeMode.ONLY to R.string.workspace_codemode_short_only,
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.workspace_codemode_title)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.workspace_codemode_desc))
                                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                    codemodeOptions.forEachIndexed { index, (option, labelRes) ->
                                        SegmentedButton(
                                            selected = workspace.resolvedCodemodeMode == option,
                                            onClick = { onCodemodeModeChange(option) },
                                            shape = segmentShape(index, codemodeOptions.size),
                                            icon = {},
                                            contentPadding = PaddingValues(horizontal = 6.dp),
                                        ) {
                                            Text(
                                                text = stringResource(labelRes),
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    )
                    if (workspace.resolvedCodemodeMode != CodemodeMode.OFF) {
                        item(
                            onClick = onOpenCodemodeApproval,
                            headlineContent = { Text(stringResource(R.string.workspace_codemode_approval_title)) },
                            trailingContent = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    WorkspaceRowValue(stringResource(workspace.resolvedCodemodeApproval.labelRes()))
                                    Icon(HugeIcons.ArrowRight01, contentDescription = null)
                                }
                            },
                        )
                    }
                }
                if (!freehand) {
                    item(
                        headlineContent = { Text(stringResource(R.string.workspace_detail_first_message_snapshot)) },
                        supportingContent = { Text(stringResource(R.string.workspace_detail_first_message_snapshot_desc)) },
                        trailingContent = {
                            Switch(
                                contentDescription = stringResource(R.string.workspace_detail_first_message_snapshot),
                                checked = workspace?.firstMessageFileSnapshot == true,
                                onCheckedChange = onFirstMessageFileSnapshotChange,
                                enabled = workspace != null,
                            )
                        },
                    )
                    if (workspace?.firstMessageFileSnapshot == true) {
                        val depth = workspace.firstMessageFileSnapshotDepth
                        item(
                            headlineContent = { Text(stringResource(R.string.workspace_detail_first_message_snapshot_depth)) },
                            supportingContent = { Text(stringResource(R.string.workspace_detail_first_message_snapshot_depth_desc)) },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = { onFirstMessageFileSnapshotDepthChange(depth - 1) },
                                        enabled = depth > 1,
                                    ) { Icon(HugeIcons.MinusSign, contentDescription = null) }
                                    Text(depth.toString(), style = MaterialTheme.typography.titleMedium)
                                    IconButton(
                                        onClick = { onFirstMessageFileSnapshotDepthChange(depth + 1) },
                                        enabled = depth < WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH,
                                    ) { Icon(HugeIcons.PlusSign, contentDescription = null) }
                                }
                            },
                        )
                    }
                }
                if (!isRemote) {
                    item(
                        onClick = onOpenDeviceDirectory,
                        leadingContent = { Icon(HugeIcons.FolderSymlink, contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.workspace_device_title)) },
                        supportingContent = { Text(stringResource(R.string.workspace_device_entry_desc)) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                }
                if (!isSandbox) {
                    item(
                        onClick = if (isSsh) ({ onLocalTransferRequest(LocalTransferRequest.CONVERT) }) else onOpenLanSync,
                        leadingContent = { Icon(HugeIcons.ComputerPhoneSync, contentDescription = null) },
                        headlineContent = { Text(stringResource(R.string.lan_sync_title)) },
                        supportingContent = {
                            Text(stringResource(if (isSsh) R.string.workspace_convert_action else R.string.lan_sync_workspace_entry_desc))
                        },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                }
            }
        }

        if (!freehand) {
            item {
                WorkspaceExposedMountsGroup(
                    workspace = workspace,
                    onExposedMountChange = onExposedMountChange,
                    hostMountEntries = hostMountEntries,
                    modifier = groupModifier,
                )
            }
        }

        if ((!freehand && WORKSPACE_TOOL_ENABLEMENT_UI_ENABLED) || (freehand && enablement == null)) {
            item {
                WorkspaceToolEnablementGroup(
                    workspace = workspace,
                    enablement = enablement,
                    onToolEnablementChange = onToolEnablementChange,
                    onReset = onToolEnablementReset,
                    modifier = groupModifier,
                )
            }
        }

        if (!freehand) {
            item {
                CardGroup(modifier = groupModifier) {
                    item(
                        onClick = {
                            val owner = assistants.singleOrNull()
                            navigator.navigate(if (owner != null) Screen.AssistantBasic(owner.id.toString()) else Screen.Assistant)
                        },
                        headlineContent = { Text(stringResource(R.string.dispatch_title)) },
                        supportingContent = { Text(stringResource(R.string.dispatch_moved)) },
                        trailingContent = { Icon(HugeIcons.ArrowRight01, contentDescription = null) },
                    )
                    item(
                        onClick = { advanced = !advanced },
                        headlineContent = { Text(stringResource(R.string.dispatch_advanced)) },
                        supportingContent = { Text(stringResource(R.string.dispatch_advanced_hint)) },
                        trailingContent = {
                            Text(stringResource(if (advanced) R.string.prompt_layout_collapse else R.string.prompt_layout_expand))
                        },
                    )
                    if (advanced && enablement != null) {
                        item(
                            headlineContent = { Text(stringResource(R.string.dispatch_legacy_tool)) },
                            supportingContent = { Text(BuiltinToolIds.SUBAGENT) },
                            trailingContent = {
                                Switch(
                                    contentDescription = stringResource(R.string.dispatch_legacy_tool),
                                    checked = subagentEnabled,
                                    onCheckedChange = { onToolEnablementChange(BuiltinToolIds.SUBAGENT, it) },
                                )
                            },
                        )
                    }
                }
            }
            if (advanced && subagentEnabled) {
                item {
                    WorkspaceSubagentGroup(
                        workspace = workspace,
                        onSubagentModelChange = onSubagentModelChange,
                        onSubagentAllowContextChange = onSubagentAllowContextChange,
                        modifier = groupModifier,
                    )
                }

                item {
                    Box(groupModifier) { WorkspaceSubagentLibraryCard(workspace = workspace, vm = presetVm) }
                }

                item {
                    Box(groupModifier) { WorkspaceSubagentPresetCard(workspace = workspace, vm = presetVm) }
                }
            }

            item {
                WorkspaceToolApprovalGroup(
                    workspace = workspace,
                    onToolApprovalChange = onToolApprovalChange,
                    onOpenCodemodeApproval = onOpenCodemodeApproval,
                    modifier = groupModifier,
                )
            }
        }

        if (!isRemote) {
            item {
                CardGroup(modifier = groupModifier) {
                    item(
                        headlineContent = { Text(stringResource(R.string.workspace_detail_compatibility_mode)) },
                        supportingContent = { Text(stringResource(R.string.workspace_detail_compatibility_mode_desc)) },
                        trailingContent = {
                            Switch(
                                contentDescription = stringResource(R.string.workspace_detail_compatibility_mode),
                                checked = workspace?.shellCompatibilityMode ?: false,
                                onCheckedChange = onShellCompatibilityModeChange,
                                enabled = workspace != null,
                            )
                        },
                    )
                }
            }
        }
    }
}

/** 分组标题下的一行说明，替代原来卡片里的说明段落。 */
@Composable
private fun WorkspaceGroupTitle(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title)
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun WorkspaceRowValue(value: String) {
    Text(
        text = value,
        modifier = Modifier.widthIn(max = 200.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun WorkspaceExposedMountsGroup(
    workspace: WorkspaceEntity?,
    onExposedMountChange: (String, Boolean) -> Unit,
    hostMountEntries: (String) -> List<WorkspaceFileEntry>,
    modifier: Modifier = Modifier,
) {
    var previewTarget by remember { mutableStateOf<String?>(null) }
    val allMounts = listOf(
        Triple("/upload", R.string.workspace_detail_mount_upload, R.string.workspace_detail_mount_upload_desc),
        Triple("/skills", R.string.workspace_detail_mount_skills, R.string.workspace_detail_mount_skills_desc),
        Triple("/tool_outputs", R.string.workspace_detail_mount_tool_outputs, R.string.workspace_detail_mount_tool_outputs_desc),
    )
    val mounts = if (workspace?.remoteEnabled == true) {
        allMounts.filter { it.first == "/tool_outputs" }
    } else {
        allMounts
    }

    CardGroup(
        modifier = modifier,
        title = {
            WorkspaceGroupTitle(
                stringResource(R.string.workspace_detail_mounts),
                stringResource(R.string.workspace_detail_mounts_desc),
            )
        },
    ) {
        mounts.forEach { (target, titleRes, descRes) ->
            val checked = when (target) {
                "/upload" -> workspace?.exposeUpload == true
                "/skills" -> workspace?.exposeSkills == true
                "/tool_outputs" -> workspace?.exposeToolOutputs == true
                else -> false
            }
            item(
                // 点行预览该目录内容，开关单独切换
                onClick = if (workspace != null) ({ previewTarget = target }) else null,
                headlineContent = { Text(stringResource(titleRes)) },
                supportingContent = { Text(stringResource(descRes)) },
                trailingContent = {
                    Switch(
                        checked = checked,
                        onCheckedChange = { onExposedMountChange(target, it) },
                        enabled = workspace != null,
                    )
                },
            )
        }
    }

    previewTarget?.let { target ->
        val entries = remember(target) { hostMountEntries(target) }
        AlertDialog(
            onDismissRequest = { previewTarget = null },
            title = { Text(target) },
            text = {
                if (entries.isEmpty()) {
                    Text(
                        text = stringResource(R.string.workspace_detail_mount_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        entries.forEach { entry ->
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (entry.isDirectory) {
                                        stringResource(R.string.workspace_detail_mount_directory)
                                    } else {
                                        entry.sizeBytes.fileSizeToString()
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { previewTarget = null }) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
        )
    }
}

/**
 * 「工具启用」独立区：按工作区模式 展示可配置工具，按稳定内建 ID
 * 保存 (tool_enablement JSON)，与下方工具审批区相互独立。行标题用本地化标签，
 * 副标题显示当前 wire 名 —— 用户在设置里 Override 了工具名时这里看到的就是
 * Override 后的名字。配置损坏时 fail-closed：开关隐藏、只给显式重置入口。
 */
@Composable
private fun WorkspaceToolEnablementGroup(
    workspace: WorkspaceEntity?,
    enablement: Map<String, Boolean>?,
    onToolEnablementChange: (String, Boolean) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overrides = LocalSettings.current.toolOverrides
    var showResetDialog by remember { mutableStateOf(false) }
    val corrupt = workspace != null && enablement == null

    CardGroup(
        modifier = modifier,
        title = {
            WorkspaceGroupTitle(
                stringResource(R.string.workspace_detail_tool_enablement),
                stringResource(R.string.workspace_detail_tool_enablement_desc),
            )
        },
    ) {
        if (corrupt) {
            item(
                onClick = { showResetDialog = true },
                headlineContent = { Text(stringResource(R.string.workspace_detail_tool_enablement_reset)) },
                supportingContent = {
                    Text(
                        text = stringResource(R.string.workspace_detail_tool_enablement_corrupt),
                        color = MaterialTheme.colorScheme.error,
                    )
                },
            )
        } else {
            WorkspaceToolEnablement.idsFor(workspace?.mode ?: WorkspaceMode.NORMAL).filterNot { it == BuiltinToolIds.SUBAGENT }.forEach { toolId ->
                // 显示 Override 后的当前 wire 名 (没 Override 时即默认名 = stable id)
                val wireName = BuiltinToolCatalog.require(toolId).resolvedName(overrides)
                item(
                    headlineContent = { Text(workspaceToolLabel(toolId)) },
                    supportingContent = { Text(wireName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    trailingContent = {
                        Switch(
                            checked = enablement?.toolEnabled(toolId) ?: true,
                            onCheckedChange = { onToolEnablementChange(toolId, it) },
                            enabled = workspace != null,
                        )
                    },
                )
            }
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.workspace_detail_tool_enablement_reset)) },
            text = { Text(stringResource(R.string.workspace_detail_tool_enablement_reset_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        onReset()
                    }
                ) {
                    Text(stringResource(R.string.common_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun workspaceToolLabel(toolId: String): String = when (toolId) {
    BuiltinToolIds.WORKSPACE_READ_FILE -> stringResource(R.string.workspace_detail_tool_read_file)
    BuiltinToolIds.WORKSPACE_WRITE_FILE -> stringResource(R.string.workspace_detail_tool_write_file)
    BuiltinToolIds.WORKSPACE_EDIT_FILE -> stringResource(R.string.workspace_detail_tool_edit_file)
    BuiltinToolIds.WORKSPACE_SHELL -> stringResource(R.string.workspace_detail_tool_shell)
    BuiltinToolIds.BASH -> stringResource(R.string.workspace_detail_tool_bash)
    BuiltinToolIds.SUBAGENT -> stringResource(R.string.dispatch_legacy_tool)
    else -> toolId
}

@Composable
private fun WorkspaceToolApprovalGroup(
    workspace: WorkspaceEntity?,
    onToolApprovalChange: (String, Boolean) -> Unit,
    onOpenCodemodeApproval: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val overrides = workspace?.toolApprovalOverrides().orEmpty()
    val items = workspaceToolApprovalItemsFor(workspace?.mode ?: WorkspaceMode.NORMAL)
    var confirmNoApproval by remember(workspace?.id, overrides) { mutableStateOf<String?>(null) }

    CardGroup(
        modifier = modifier,
        title = {
            WorkspaceGroupTitle(
                stringResource(R.string.workspace_detail_tool_approval),
                stringResource(
                    if (workspace?.isSandbox == true) R.string.workspace_sandbox_approval_hint
                    else R.string.workspace_detail_tool_approval_desc,
                ),
            )
        },
    ) {
        if (workspace != null && workspace.resolvedCodemodeMode != CodemodeMode.OFF) {
            val bannerRes = when (workspace.resolvedCodemodeApproval) {
                CodemodeApprovalPolicy.FOLLOW_TOOLS -> R.string.workspace_codemode_approval_banner_follow
                CodemodeApprovalPolicy.ALWAYS -> R.string.workspace_codemode_approval_banner_always
                CodemodeApprovalPolicy.NEVER -> R.string.workspace_codemode_approval_banner_never
            }
            item(
                onClick = onOpenCodemodeApproval,
                headlineContent = {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(bannerRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                },
            )
        }
        items.forEach { toolName ->
            item(
                headlineContent = { Text(workspaceToolLabel(toolName)) },
                supportingContent = { Text(toolName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                trailingContent = {
                    Switch(
                        checked = resolveWorkspaceToolApproval(
                            toolName,
                            overrides,
                            remoteEnabled = workspace?.remoteEnabled == true,
                        ),
                        onCheckedChange = { enabled ->
                            if (!enabled && toolName in setOf(
                                    BuiltinToolIds.SUBAGENT, BuiltinToolIds.WORKSPACE_READ_FILE,
                                )
                            ) confirmNoApproval = toolName
                            else onToolApprovalChange(toolName, enabled)
                        },
                        enabled = workspace != null,
                    )
                },
            )
        }
    }
    confirmNoApproval?.let { tool ->
        AlertDialog(
            onDismissRequest = { confirmNoApproval = null },
            title = { Text(workspaceToolLabel(tool)) },
            text = { Text(stringResource(R.string.dispatch_no_approval, workspace?.name.orEmpty(), tool)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmNoApproval = null
                    onToolApprovalChange(tool, false)
                }) { Text(stringResource(R.string.common_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmNoApproval = null }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@StringRes
private fun CodemodeApprovalPolicy.labelRes(): Int = when (this) {
    CodemodeApprovalPolicy.FOLLOW_TOOLS -> R.string.workspace_codemode_approval_follow
    CodemodeApprovalPolicy.ALWAYS -> R.string.workspace_codemode_approval_always
    CodemodeApprovalPolicy.NEVER -> R.string.workspace_codemode_approval_never
}

@Composable
private fun CodemodeApprovalSheet(
    selected: CodemodeApprovalPolicy,
    onSelect: (CodemodeApprovalPolicy) -> Unit,
    onDismiss: () -> Unit,
) {
    val options = listOf(
        Triple(CodemodeApprovalPolicy.FOLLOW_TOOLS, R.string.workspace_codemode_approval_follow, R.string.workspace_codemode_approval_follow_desc),
        Triple(CodemodeApprovalPolicy.ALWAYS, R.string.workspace_codemode_approval_always, R.string.workspace_codemode_approval_always_desc),
        Triple(CodemodeApprovalPolicy.NEVER, R.string.workspace_codemode_approval_never, R.string.workspace_codemode_approval_never_desc),
    )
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
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.workspace_codemode_approval_title),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            options.forEach { (policy, titleRes, descRes) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = selected == policy,
                            role = Role.RadioButton,
                            onClick = { onSelect(policy) },
                        )
                        .heightIn(min = 48.dp)
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected == policy, onClick = null)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(text = stringResource(titleRes), style = MaterialTheme.typography.formLabel)
                        Text(
                            text = stringResource(descRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceSubagentGroup(
    workspace: WorkspaceEntity?,
    onSubagentModelChange: (String?) -> Unit,
    onSubagentAllowContextChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val settings = LocalSettings.current
    val selectedId = workspace?.subagentModelId
        ?.let { runCatching { Uuid.parse(it) }.getOrNull() }
    CardGroup(
        modifier = modifier,
        title = {
            WorkspaceGroupTitle(
                stringResource(R.string.workspace_detail_subagent),
                stringResource(R.string.workspace_detail_subagent_desc),
            )
        },
    ) {
        item(
            headlineContent = { Text(stringResource(R.string.workspace_detail_subagent_model)) },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.workspace_detail_subagent_model_desc))
                    ModelSelector(
                        modelId = selectedId,
                        providers = settings.providers,
                        modelFilter = { model, _ -> ModelAbility.TOOL in model.abilities },
                        type = ModelType.CHAT,
                        allowClear = true,
                        onSelect = { model ->
                            val id = model.modelId.takeIf { it.isNotBlank() }?.let { model.id.toString() }
                            onSubagentModelChange(id)
                        },
                    )
                }
            },
        )
        item(
            headlineContent = { Text(stringResource(R.string.workspace_detail_subagent_allow_context)) },
            supportingContent = { Text(stringResource(R.string.workspace_detail_subagent_allow_context_desc)) },
            trailingContent = {
                Switch(
                    contentDescription = stringResource(R.string.workspace_detail_subagent_allow_context),
                    checked = workspace?.subagentAllowContext == true,
                    onCheckedChange = onSubagentAllowContextChange,
                    enabled = workspace != null,
                )
            },
        )
    }
}

@Composable
internal fun RootfsProgress(progress: RootfsInstallProgress) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val fraction = progress.totalBytes?.takeIf { it > 0 }?.let {
            (progress.bytesRead.toFloat() / it).coerceIn(0f, 1f)
        }
        if (fraction != null && progress.stage == RootfsInstallStage.DOWNLOADING) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            text = when (progress.stage) {
                RootfsInstallStage.DOWNLOADING -> {
                    val total = progress.totalBytes?.let { " / ${it.fileSizeToString()}" }.orEmpty()
                    stringResource(R.string.workspace_detail_downloading, progress.bytesRead.fileSizeToString(), total)
                }

                RootfsInstallStage.EXTRACTING -> {
                    val entry = progress.currentEntry?.let { " · $it" }.orEmpty()
                    stringResource(R.string.workspace_detail_extracting, progress.entriesExtracted, entry)
                }

                RootfsInstallStage.INSTALLED -> stringResource(R.string.workspace_detail_install_complete)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun InstallRootfsDialog(
    workspace: WorkspaceEntity,
    initialEnvMirror: WorkspaceEnvMirror,
    onDismiss: () -> Unit,
    /** url, mirror of the environment setup to run afterwards (null = none). */
    onConfirm: (String, WorkspaceEnvMirror?) -> Unit,
) {
    var url by rememberSaveable(workspace.id) { mutableStateOf(defaultRootfsUrl()) }
    var setupEnvironment by rememberSaveable(workspace.id) { mutableStateOf(false) }
    var envMirror by rememberSaveable(workspace.id) { mutableStateOf(initialEnvMirror) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_detail_install_rootfs)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.workspace_detail_install_rootfs_desc, workspace.name),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.workspace_detail_download_url)) },
                    maxLines = 5,
                )
                WorkspaceEnvSetupOption(
                    title = stringResource(R.string.workspace_env_setup_after_install),
                    description = stringResource(R.string.workspace_env_setup_after_install_desc),
                    checked = setupEnvironment,
                    onCheckedChange = { setupEnvironment = it },
                    mirror = envMirror,
                    onMirrorChange = { envMirror = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(url.trim(), envMirror.takeIf { setupEnvironment }) },
                enabled = url.isNotBlank(),
            ) {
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
internal fun String.toShellStatusLabel(): String = when (this) {
    WorkspaceShellStatus.DISABLED.name -> stringResource(R.string.workspace_status_light_ready)
    WorkspaceShellStatus.INSTALLING.name -> stringResource(R.string.workspace_detail_shell_installing)
    WorkspaceShellStatus.READY.name -> stringResource(R.string.workspace_detail_shell_ready)
    WorkspaceShellStatus.BROKEN.name -> stringResource(R.string.workspace_status_missing_dir)
    else -> lowercase()
}
