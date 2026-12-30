package me.rerere.rikkihub.ui.pages.backup

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.LocalAppearance
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import me.rerere.rikkihub.ui.components.ui.ChoiceButton
import me.rerere.rikkihub.ui.components.ui.PageTabs
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.backup.components.BackupDialog
import me.rerere.rikkihub.ui.pages.backup.components.BackupPasswordPromptDialog
import me.rerere.rikkihub.ui.pages.backup.components.RestoreBusyDialog
import me.rerere.rikkihub.ui.pages.backup.components.RestorePrecheckDialog
import me.rerere.rikkihub.ui.pages.backup.tabs.ImportExportTab
import me.rerere.rikkihub.ui.pages.backup.tabs.LocalSnapshotsTab
import me.rerere.rikkihub.ui.pages.backup.tabs.ReminderTab
import me.rerere.rikkihub.ui.pages.backup.tabs.S3Tab
import me.rerere.rikkihub.ui.pages.backup.tabs.WebDavTab
import me.rerere.rikkihub.ui.pages.backup.tabs.showRemoteDeletion
import me.rerere.rikkihub.ui.theme.AppIcon
import me.rerere.rikkihub.ui.theme.LocalFinishes
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun BackupPage(vm: BackupVM = koinViewModel()) {
    val pagerState = rememberPagerState { 5 }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val restoreFlow by vm.restoreFlow.collectAsStateWithLifecycle()

    LaunchedEffect(vm) {
        vm.remoteDeletions.collect { toaster.showRemoteDeletion(context, it) }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                title = {
                    Text(stringResource(R.string.backup_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
            )
        },
        containerColor = LocalFinishes.current.linen
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .wrapContentWidth()
                .widthIn(max = 720.dp)
        ) {
            val labels = listOf(
                stringResource(R.string.backup_page_import_export),
                stringResource(R.string.backup_page_local_snapshots),
                "WebDAV", "S3",
                stringResource(R.string.backup_page_reminder),
            )
            PageTabs(
                labels = labels,
                lineLimit = { if (it == "WebDAV" || it == "S3") 1 else 2 },
                selectedIndex = pagerState.currentPage,
                onSelect = { index -> scope.launch { pagerState.animateScrollToPage(index) } },
            )

            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { page ->
                when (page) {
                    0 -> ImportExportTab(vm = vm)
                    1 -> LocalSnapshotsTab(vm = vm)
                    2 -> WebDavTab(vm = vm)
                    3 -> S3Tab(vm = vm)
                    4 -> ReminderTab(vm = vm)
                }
            }
        }
    }

    when (val state = restoreFlow) {
        RestoreFlowState.Idle -> Unit
        is RestoreFlowState.Busy -> RestoreBusyDialog(stage = state.stage)
        is RestoreFlowState.NeedPassword -> {
            BackupPasswordPromptDialog(
                title = stringResource(R.string.backup_enc_enter_password_title),
                description = stringResource(
                    R.string.backup_enc_enter_password_decrypt_desc,
                    state.session.displayName,
                ),
                errorMessage = state.errorMessage,
                onDismiss = { vm.cancelRestoreFlow() },
                onConfirm = { password ->
                    scope.launch {
                        runCatching {
                            vm.submitRestorePassword(password)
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
        is RestoreFlowState.ReadyToConfirm -> {
            RestorePrecheckDialog(
                displayName = state.session.displayName,
                report = state.report,
                activeSandboxes = state.activeSandboxes,
                sandboxActionBusy = state.sandboxActionBusy,
                sandboxActionNotice = state.sandboxActionNotice,
                onPauseAllSandboxes = {
                    scope.launch { vm.pauseAllActiveSandboxesForRestore() }
                },
                onKillAllSandboxes = {
                    scope.launch { vm.killAllActiveSandboxesForRestore() }
                },
                onDismiss = { vm.cancelRestoreFlow() },
                onConfirm = {
                    scope.launch {
                        runCatching {
                            vm.confirmAndStageRestore()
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
        RestoreFlowState.StagedNeedRestart -> BackupDialog()
    }
}

@Composable
internal fun <T> BackupItemChoices(
    records: T,
    attachments: T,
    selected: Collection<T>,
    onChange: (T, Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        listOf(records to R.string.backup_page_chat_records, attachments to R.string.backup_page_attachments)
            .forEach { (item, title) ->
                val checked = item in selected
                ChoiceButton(
                    selected = checked,
                    onClick = { onChange(item, !checked) },
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    role = Role.Checkbox,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(5.dp),
                    height = 40.dp,
                    contentPadding = PaddingValues(horizontal = 5.dp, vertical = 6.dp),
                ) {
                    if (checked) {
                        AppIcon(HugeIcons.Tick02, null, Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        text = stringResource(title),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelLarge,
                        autoSize = TextAutoSize.StepBased(11.sp, 14.sp, .5.sp),
                        maxLines = 2,
                    )
                }
            }
    }
    if (attachments in selected && LocalAppearance.current.reading.presets.values.any { it.composition?.asset != null }) {
        Text(stringResource(R.string.reading_backup), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun WorkspaceBackupNotice() {
    val repository = koinInject<WorkspaceRepository>()
    val count by remember(repository) {
        repository.listFlow().map { workspaces -> workspaces.count { !it.remoteEnabled } }
    }.collectAsStateWithLifecycle(initialValue = 0)
    if (count == 0) return

    val nav = LocalNavController.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button) { nav.navigate(Screen.Workspaces) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = stringResource(R.string.backup_page_workspaces_excluded, count),
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.bodySmall,
        )
        GlyphIcon(Glyphs.Forward, null, size = 15.dp, tint = MaterialTheme.colorScheme.primary)
    }
}
