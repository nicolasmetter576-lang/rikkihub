package me.rerere.rikkihub.ui.pages.chat.cli

import me.rerere.rikkihub.ui.components.ui.ScrollablePageTabs
import me.rerere.rikkihub.ui.components.ui.ChoiceButton
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.widthIn
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.cli.AgyContextPreview
import me.rerere.rikkihub.data.cli.AgyContextSection
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyGuardLogEntry
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgyProjectionIssue
import me.rerere.rikkihub.data.cli.AgyRuntimeAlignment
import me.rerere.rikkihub.data.cli.AgySelfTestReport
import me.rerere.rikkihub.data.cli.AgyTranscriptEntry
import me.rerere.rikkihub.data.cli.AgyTranscriptStepDetail
import me.rerere.rikkihub.data.cli.AgyTranscriptTrace
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.WorkspaceAgentDescriptor
import me.rerere.rikkihub.ui.theme.LocalDesign
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.theme.AppSpacing
import org.koin.compose.koinInject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.uuid.Uuid

private const val MAX_INLINE_PREVIEW_CHARS = 12_000

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgyGuardSheet(
    conversationId: Uuid,
    workspaceId: String,
    workspace: WorkspaceEntity?,
    assistant: Assistant,
    curlAvailable: Boolean?,
    onDismiss: () -> Unit,
    onOpenTerminal: (command: String?) -> Unit,
    onBuildPreview: suspend () -> Pair<AgyContextPreview, AgyTranscriptTrace>?,
    onRunSelfTest: suspend () -> AgySelfTestReport,
    initialTab: Int = 0,
    usesSharedWorkspace: Boolean = false,
    filesScope: String? = null,
    onLoadStepDetail: suspend (String, Int) -> AgyTranscriptStepDetail? = { _, _ -> null },
    freehand: Boolean = false,
) {
    val workspaceRepository: WorkspaceRepository = koinInject()
    val configStore: AgyGuardConfigStore = koinInject()
    val profileStore: AgyProfileStore = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val pagerState = rememberPagerState(initialPage = if (freehand) 2 else initialTab.coerceIn(0, 3), pageCount = { 4 })
    val saveMutex = remember(workspaceId) { Mutex() }
    var localWorkspaceDir by remember(workspaceId) { mutableStateOf<File?>(null) }
    var config by remember(workspaceId) { mutableStateOf(AgyGuardConfig()) }
    var latestPendingConfig by remember(workspaceId) { mutableStateOf<AgyGuardConfig?>(null) }
    var configSavedVersion by remember(workspaceId) { mutableIntStateOf(0) }
    var workspaceAgents by remember(workspaceId, usesSharedWorkspace, filesScope) {
        mutableStateOf<List<WorkspaceAgentDescriptor>>(emptyList())
    }
    var logs by remember(workspaceId) { mutableStateOf<List<AgyGuardLogEntry>>(emptyList()) }
    var previewData by remember(workspaceId, conversationId) {
        mutableStateOf<Pair<AgyContextPreview, AgyTranscriptTrace>?>(null)
    }
    var previewError by remember(workspaceId, conversationId) { mutableStateOf<String?>(null) }
    var previewLoading by remember { mutableStateOf(false) }
    var manualRefreshTick by remember(workspaceId, conversationId) { mutableIntStateOf(0) }
    var logsRefreshTick by remember(workspaceId) { mutableIntStateOf(0) }
    var selfTestReport by remember { mutableStateOf<AgySelfTestReport?>(null) }
    var selfTestRunning by remember { mutableStateOf(false) }

    fun copyText(label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun persistConfig(updated: AgyGuardConfig) {
        config = updated
        latestPendingConfig = updated
        val dir = localWorkspaceDir ?: return
        scope.launch {
            saveMutex.withLock {
                val toWrite = latestPendingConfig ?: return@withLock
                withContext(Dispatchers.IO) {
                    configStore.save(dir, toWrite)
                }
                configSavedVersion++
            }
        }
    }

    val runtimeManager: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager = koinInject()
    val sharedRuntimeSnapshot by runtimeManager.sharedRuntimeState.collectAsState()
    LaunchedEffect(workspaceId, usesSharedWorkspace, filesScope, sharedRuntimeSnapshot.revision, freehand) {
        if (freehand) return@LaunchedEffect
        val wsDir = workspaceRepository.localWorkspaceDir(workspaceId, createIfMissing = false)
        val filesDir = if (usesSharedWorkspace) null else workspaceRepository.localFilesDir(workspaceId)
        localWorkspaceDir = wsDir
        if (wsDir != null) {
            config = withContext(Dispatchers.IO) { configStore.load(wsDir) }
            logs = withContext(Dispatchers.IO) { configStore.readLogs(wsDir) }
        }
        workspaceAgents = if (filesDir != null) {
            withContext(Dispatchers.IO) { profileStore.scanWorkspaceAgents(filesDir, filesScope) }
        } else {
            emptyList()
        }
    }

    val presetSubagents = remember(workspace?.subagentPresets, usesSharedWorkspace) {
        if (usesSharedWorkspace) emptyList()
        else workspace?.subagentPresets?.let { WorkspaceSubagentPresets.tryParse(it) }.orEmpty()
    }
    val previewNeeded = pagerState.settledPage == 2 || (presetSubagents.isNotEmpty() && pagerState.settledPage < 2)
    LaunchedEffect(workspace, conversationId, previewNeeded, configSavedVersion, manualRefreshTick, filesScope) {
        if (previewNeeded) {
            previewLoading = true
            previewError = null
            previewData = null
            try {
                previewData = onBuildPreview()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                previewError = t.message ?: t.javaClass.simpleName
            } finally {
                previewLoading = false
            }
        }
    }

    LaunchedEffect(workspaceId, localWorkspaceDir, pagerState.settledPage, logsRefreshTick) {
        if (pagerState.settledPage == 3) {
            val dir = localWorkspaceDir ?: return@LaunchedEffect
            logs = withContext(Dispatchers.IO) { configStore.readLogs(dir) }
        }
    }

    val syncedTools = remember(workspace, assistant, config, usesSharedWorkspace) {
        profileStore.resolveAllowedBuiltinTools(workspace, assistant, config, usesSharedWorkspace = usesSharedWorkspace)
    }
    val wsSubagents = remember(workspaceAgents, usesSharedWorkspace) {
        if (usesSharedWorkspace) emptyList() else workspaceAgents.filter { it.subagent }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
        sheetGesturesEnabled = false,
        dragHandle = null,
        contentWindowInsets = { WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom) },
    ) {
        val topSafe = WindowInsets.safeDrawing.asPaddingValues().calculateTopPadding()
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val boundedHeight = minOf(maxHeight * 0.85f, (maxHeight - topSafe - 12.dp).coerceAtLeast(220.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(boundedHeight),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(if (freehand) R.string.cli_agy_tab_preview else R.string.cli_agy_guard_title),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.5.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("agy_guard_close_btn"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.workspace_terminal_close),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                val tabs = remember {
                    listOf(
                        R.string.cli_agy_tab_guard to "agy_tab_guard",
                        R.string.cli_agy_tab_subagents to "agy_tab_subagents",
                        R.string.cli_agy_tab_preview to "agy_tab_preview",
                        R.string.cli_agy_tab_logs to "agy_tab_logs",
                    )
                }
                if (!freehand) ScrollablePageTabs(
                    count = tabs.size,
                    selectedIndex = pagerState.currentPage,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { index, tabModifier ->
                    val (titleRes, tag) = tabs[index]
                    ChoiceButton(
                        selected = pagerState.currentPage == index,
                        onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                        modifier = tabModifier.widthIn(min = 90.dp).testTag(tag),
                        role = Role.Tab,
                        height = 38.dp,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = stringResource(titleRes),
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, lineHeight = 16.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag("agy_guard_pager"),
                    userScrollEnabled = !freehand,
                ) { page ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        when (page) {
                            0 -> GuardAndToolsTab(
                                config = config,
                                workspace = workspace,
                                usesSharedWorkspace = usesSharedWorkspace,
                                curlAvailable = curlAvailable,
                                syncedTools = syncedTools,
                                allowedSubagents = previewData?.first?.allowedSubagents?.toSet()
                                    ?: (config.allowedWorkspaceSubagents + config.customAllowedSubagents).toSet(),
                                onUpdateConfig = ::persistConfig,
                                onOpenTerminal = onOpenTerminal,
                            )

                            1 -> SubagentsAndDirsTab(
                                config = config,
                                presetKeys = presetSubagents.map { it.key },
                                preview = previewData?.first,
                                loading = previewLoading,
                                wsSubagents = wsSubagents,
                                onUpdateConfig = ::persistConfig,
                            )

                            2 -> ContextAndTraceTab(
                                previewData = previewData,
                                loading = previewLoading,
                                errorMessage = previewError,
                                refreshKey = manualRefreshTick,
                                onRefresh = { manualRefreshTick++ },
                                onLoadStepDetail = onLoadStepDetail,
                                onCopy = ::copyText,
                            )

                            3 -> LogsAndSelfTestTab(
                                config = config,
                                logs = logs,
                                report = selfTestReport,
                                runningSelfTest = selfTestRunning,
                                onToggleLogDenied = { persistConfig(config.copy(logDenied = it)) },
                                onRunSelfTest = {
                                    scope.launch {
                                        selfTestRunning = true
                                        selfTestReport = runCatching { onRunSelfTest() }.getOrNull()
                                        selfTestRunning = false
                                    }
                                },
                                onRefreshLogs = { logsRefreshTick++ },
                                onClearLogs = {
                                    val dir = localWorkspaceDir ?: return@LogsAndSelfTestTab
                                    scope.launch(Dispatchers.IO) {
                                        configStore.clearLogs(dir)
                                        withContext(Dispatchers.Main) { logs = emptyList() }
                                    }
                                },
                                onCopy = ::copyText,
                            )
                        }
                        Spacer(Modifier.height(AppSpacing.sm))
                    }
                }
            }
        }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuardAndToolsTab(
    config: AgyGuardConfig,
    workspace: WorkspaceEntity?,
    usesSharedWorkspace: Boolean,
    curlAvailable: Boolean?,
    syncedTools: List<String>,
    allowedSubagents: Set<String>,
    onUpdateConfig: (AgyGuardConfig) -> Unit,
    onOpenTerminal: (command: String?) -> Unit,
) {
    if (curlAvailable == false) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
            ) {
                Text(
                    text = stringResource(R.string.cli_agy_curl_banner_missing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Button(
                    onClick = { onOpenTerminal(CliAgent.INSTALL_CURL_COMMAND) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier
                        .heightIn(min = 32.dp)
                        .testTag("agy_install_curl_btn"),
                ) {
                    Text(stringResource(R.string.cli_agy_install_curl))
                }
            }
        }
    }

    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_guard_enable),
        subtitle = stringResource(R.string.cli_agy_guard_enable_desc),
        checked = config.enabled,
        onCheckedChange = { onUpdateConfig(config.copy(enabled = it)) },
        tag = "agy_guard_enabled_switch",
    )

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Text(
                stringResource(R.string.cli_agy_tools_sync_title),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, lineHeight = 17.sp),
            )
            if (syncedTools.isEmpty()) {
                Text(
                    stringResource(R.string.cli_agy_tools_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    syncedTools.forEach { tool ->
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small,
                        ) {
                            Text(
                                text = tool,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
            Text(
                stringResource(R.string.cli_agy_tools_sync_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    HorizontalDivider()
    AgySectionTitle(stringResource(R.string.cli_agy_extra_tools_title))
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_allow_ask_question),
        checked = config.allowAskQuestion,
        onCheckedChange = { onUpdateConfig(config.copy(allowAskQuestion = it)) },
    )
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_allow_update_steps),
        checked = config.allowUpdateSteps,
        onCheckedChange = { onUpdateConfig(config.copy(allowUpdateSteps = it)) },
    )
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_block_platform_resources),
        checked = config.blockPlatformResources,
        onCheckedChange = { onUpdateConfig(config.copy(blockPlatformResources = it)) },
    )
    var customToolsText by remember(config.customAllowedTools) {
        mutableStateOf(config.customAllowedTools.joinToString(", "))
    }
    OutlinedTextField(
        value = customToolsText,
        onValueChange = {
            customToolsText = it
            val list = it.split(',', '，').map { s -> s.trim() }.filter { s -> s.isNotEmpty() }.distinct()
            onUpdateConfig(config.copy(customAllowedTools = list))
        },
        label = { Text(stringResource(R.string.cli_agy_custom_allowed_tools)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )

    HorizontalDivider()
    AgySectionTitle(stringResource(R.string.cli_agy_boundaries_title))
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_block_artifacts),
        checked = !config.allowBoundaries.externalArtifacts,
        onCheckedChange = {
            onUpdateConfig(config.copy(allowBoundaries = config.allowBoundaries.copy(externalArtifacts = !it)))
        },
    )
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_block_outside_write),
        checked = !config.allowBoundaries.outsideWorkspaceWrite,
        onCheckedChange = {
            onUpdateConfig(config.copy(allowBoundaries = config.allowBoundaries.copy(outsideWorkspaceWrite = !it)))
        },
    )
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_block_builtin_read),
        checked = !config.allowBoundaries.builtinSkillPluginRead,
        onCheckedChange = {
            onUpdateConfig(config.copy(allowBoundaries = config.allowBoundaries.copy(builtinSkillPluginRead = !it)))
        },
    )
    if (!usesSharedWorkspace && workspace?.bookMode == true) {
        CompactSwitchRow(
            title = stringResource(R.string.cli_agy_enforce_book_locks),
            subtitle = stringResource(R.string.cli_agy_enforce_book_locks_desc),
            checked = config.enforceBookLocksInHook,
            onCheckedChange = { onUpdateConfig(config.copy(enforceBookLocksInHook = it)) },
        )
    }

    HorizontalDivider()
    AgySectionTitle(stringResource(R.string.cli_agy_post_override_title))
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_session_start_override),
        checked = config.enableSessionStartOverride,
        onCheckedChange = { onUpdateConfig(config.copy(enableSessionStartOverride = it)) },
    )
    var customOverride by remember(config.customPostOverrideText) { mutableStateOf(config.customPostOverrideText) }
    OutlinedTextField(
        value = customOverride,
        onValueChange = {
            customOverride = it
            onUpdateConfig(config.copy(customPostOverrideText = it))
        },
        label = { Text(stringResource(R.string.cli_agy_custom_post_override)) },
        minLines = 2,
        maxLines = 5,
        modifier = Modifier.fillMaxWidth(),
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = {
            val defaultText = AgyProfileStore.buildPostOverrideText(
                config = config.copy(customPostOverrideText = ""),
                allowedBuiltinTools = syncedTools.toSet(),
                allowedSubagents = allowedSubagents,
                isWorkspaceAgentWithOwnBody = false,
            )
            customOverride = defaultText
            onUpdateConfig(config.copy(customPostOverrideText = defaultText))
        }) { Text(stringResource(R.string.cli_agy_fill_default)) }
        TextButton(onClick = {
            customOverride = ""
            onUpdateConfig(config.copy(customPostOverrideText = ""))
        }) { Text(stringResource(R.string.cli_agy_clear_auto)) }
    }
}

@Composable
private fun projectionIssueText(issue: AgyProjectionIssue?) = stringResource(
    when (issue) {
        AgyProjectionIssue.DISABLED -> R.string.cli_agy_subagent_disabled
        AgyProjectionIssue.UNMANAGED -> R.string.cli_agy_subagent_unmanaged
        AgyProjectionIssue.NAME_CONFLICT -> R.string.cli_agy_subagent_conflict
        AgyProjectionIssue.CONTROLLED -> R.string.cli_agy_subagent_controlled
        AgyProjectionIssue.APPROVAL_REQUIRED -> R.string.cli_agy_subagent_approval
        AgyProjectionIssue.TOOL_DISABLED -> R.string.cli_agy_subagent_tool_disabled
        null -> R.string.cli_agy_subagent_no_preview
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentsAndDirsTab(
    config: AgyGuardConfig,
    presetKeys: List<String>,
    preview: AgyContextPreview?,
    loading: Boolean,
    wsSubagents: List<WorkspaceAgentDescriptor>,
    onUpdateConfig: (AgyGuardConfig) -> Unit,
) {
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_subagent_whitelist),
        checked = config.subagentWhitelistEnabled,
        onCheckedChange = { onUpdateConfig(config.copy(subagentWhitelistEnabled = it)) },
    )

    if (presetKeys.isNotEmpty()) {
        AgySectionTitle(stringResource(R.string.cli_agy_subagent_presets_title))
        Text(
            stringResource(R.string.cli_agy_subagent_presets_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            presetKeys.forEach { key ->
                val enabled = key in preview?.projectedSubagentPresets.orEmpty()
                val issue = preview?.subagentProjectionIssues?.get(key)
                Surface(
                    color = if (enabled) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = when {
                            enabled -> key
                            loading -> "$key …"
                            else -> "$key · ${projectionIssueText(issue)}"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }

    if (wsSubagents.isNotEmpty()) {
        AgySectionTitle(stringResource(R.string.cli_agy_ws_subagents_title))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            wsSubagents.forEach { sub ->
                val selected = config.allowedWorkspaceSubagents.any { it.equals(sub.name, ignoreCase = true) }
                CliChoiceChip(
                    label = sub.name,
                    selected = selected,
                    onClick = {
                        val next = if (selected) {
                            config.allowedWorkspaceSubagents.filterNot { it.equals(sub.name, ignoreCase = true) }
                        } else {
                            (config.allowedWorkspaceSubagents + sub.name).distinct()
                        }
                        onUpdateConfig(config.copy(allowedWorkspaceSubagents = next))
                    },
                )
            }
        }
    }

    var customSubagentsText by remember(config.customAllowedSubagents) {
        mutableStateOf(config.customAllowedSubagents.joinToString(", "))
    }
    OutlinedTextField(
        value = customSubagentsText,
        onValueChange = {
            customSubagentsText = it
            val list = it.split(',', '，').map { s -> s.trim() }.filter { s -> s.isNotEmpty() }.distinct()
            onUpdateConfig(config.copy(customAllowedSubagents = list))
        },
        label = { Text(stringResource(R.string.cli_agy_custom_subagents)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )

    HorizontalDivider()
    AgySectionTitle(stringResource(R.string.cli_agy_protected_dirs_title))
    Text(
        stringResource(R.string.cli_agy_protected_dirs_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val tagShape = RoundedCornerShape(LocalDesign.current.corner)
        config.protectedDirs.forEach { dir ->
            Surface(
                shape = tagShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                border = amoledOutlineBorder(),
                modifier = Modifier
                    .clip(tagShape)
                    .clickable(role = Role.Button) {
                        onUpdateConfig(config.copy(protectedDirs = config.protectedDirs.filterNot { it == dir }))
                    }
                    .heightIn(min = 28.dp),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "$dir ×",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
    var newDir by remember { mutableStateOf("") }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = newDir,
            onValueChange = { newDir = it },
            label = { Text(stringResource(R.string.cli_agy_add_dir_hint)) },
            singleLine = true,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            enabled = newDir.trim().isNotEmpty(),
            onClick = {
                val cleaned = newDir.trim().trim('/')
                if (cleaned.isNotEmpty() && cleaned !in config.protectedDirs) {
                    onUpdateConfig(config.copy(protectedDirs = config.protectedDirs + cleaned))
                }
                newDir = ""
            },
        ) { Text("+") }
    }

    HorizontalDivider()
    AgySectionTitle(stringResource(R.string.cli_agy_exclude_advanced))
    var skillsText by remember(config.excludedSkills) { mutableStateOf(config.excludedSkills.joinToString(", ")) }
    OutlinedTextField(
        value = skillsText,
        onValueChange = {
            skillsText = it
            val list = it.split(',', '，').map { s -> s.trim() }.filter { s -> s.isNotEmpty() }.distinct()
            onUpdateConfig(config.copy(excludedSkills = list))
        },
        label = { Text(stringResource(R.string.cli_agy_excluded_skills)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    var pluginsText by remember(config.excludedPlugins) { mutableStateOf(config.excludedPlugins.joinToString(", ")) }
    OutlinedTextField(
        value = pluginsText,
        onValueChange = {
            pluginsText = it
            val list = it.split(',', '，').map { s -> s.trim() }.filter { s -> s.isNotEmpty() }.distinct()
            onUpdateConfig(config.copy(excludedPlugins = list))
        },
        label = { Text(stringResource(R.string.cli_agy_excluded_plugins)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContextAndTraceTab(
    previewData: Pair<AgyContextPreview, AgyTranscriptTrace>?,
    loading: Boolean,
    errorMessage: String?,
    refreshKey: Int,
    onRefresh: () -> Unit,
    onLoadStepDetail: suspend (String, Int) -> AgyTranscriptStepDetail?,
    onCopy: (String, String) -> Unit,
) {
    var subView by remember { mutableIntStateOf(0) } // 0 = pre-send, 1 = trace
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CliChoiceChip(
                label = stringResource(R.string.cli_agy_preview_presend),
                selected = subView == 0,
                onClick = { subView = 0 },
                modifier = Modifier.testTag("agy_preview_sub_presend"),
            )
            CliChoiceChip(
                label = stringResource(R.string.cli_agy_preview_trace),
                selected = subView == 1,
                onClick = { subView = 1 },
                modifier = Modifier.testTag("agy_preview_sub_trace"),
            )
        }
        TextButton(
            onClick = onRefresh,
            enabled = !loading,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            modifier = Modifier.heightIn(min = 28.dp),
        ) {
            Text(stringResource(R.string.cli_agy_refresh))
        }
    }

    if (loading) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.md),
            horizontalArrangement = Arrangement.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
        }
        return
    }

    if (errorMessage != null) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.cli_agy_preview_error, errorMessage),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.padding(AppSpacing.md),
            )
        }
        return
    }

    val (preview, trace) = previewData ?: run {
        Text(
            stringResource(R.string.cli_agy_trace_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }

    if (subView == 0) {
        PreSendSplicingView(preview = preview, onCopy = onCopy)
    } else {
        LiveTraceView(
            trace = trace,
            refreshKey = refreshKey,
            onLoadStepDetail = onLoadStepDetail,
            onCopy = onCopy,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreSendSplicingView(
    preview: AgyContextPreview,
    onCopy: (String, String) -> Unit,
) {
    if (preview.effectiveMode == AgyProfileMode.FREEHAND) {
        Text(stringResource(R.string.freehand_agy_context), style = MaterialTheme.typography.titleSmall)
        SelectionContainer { Text(stringResource(R.string.freehand_agy_input), style = MaterialTheme.typography.bodySmall) }
        (preview.stableSections + preview.dynamicSections).forEach { section ->
            ExpandablePreviewBlock(
                title = section.label,
                subtitle = stringResource(R.string.prompt_layout_chars, section.chars),
                content = section.content,
                defaultExpanded = false,
                onCopy = { onCopy(section.key, section.content) },
            )
        }
        return
    }
    RuntimeAlignmentCard(alignment = preview.runtimeAlignment)

    val mode = when (preview.companionMode) {
        CollaborationMode.SOLO -> "Solo"
        CollaborationMode.FUSION -> "Fusion · " + (preview.companionName ?: stringResource(R.string.specialist_assistant))
        CollaborationMode.TRINE -> "Trine · " + stringResource(R.string.specialist_steward)
        null -> null
    }
    if (mode != null || preview.canRequest || preview.controlledSpecialists.isNotEmpty() || preview.specialistUnavailable.isNotEmpty()
    ) {
        val status = when {
            preview.canRequest -> stringResource(R.string.specialist_preview_sync)
            preview.controlledSpecialists.isNotEmpty() -> preview.controlledSpecialists.joinToString { it.name }
            preview.companionMode == CollaborationMode.SOLO -> stringResource(R.string.specialist_preview_off)
            else -> stringResource(R.string.specialist_preview_no_request)
        }
        val summary = buildString {
            if (mode != null) appendLine(mode)
            if (preview.controlledSpecialists.isEmpty()) appendLine(status)
            preview.controlledSpecialists.forEach { role ->
                appendLine("${role.name} (${role.key}) · ${role.model}")
                if (role.description.isNotBlank()) appendLine(role.description)
                appendLine(stringResource(if (role.acceptsContext) R.string.specialist_context_on else R.string.specialist_context_off))
                val viewOnly = stringResource(R.string.specialist_view)
                appendLine(if (role.tools.isEmpty()) stringResource(R.string.specialist_text_only) else role.tools.joinToString { tool ->
                    if (role.viewOnlyEditor && tool == BuiltinToolIds.STR_REPLACE_EDITOR) "$tool ($viewOnly)" else tool
                })
                appendLine()
            }
            if (preview.specialistUnavailable.isNotEmpty()) {
                appendLine(stringResource(R.string.specialist_unavailable))
                preview.specialistUnavailable.forEach { (key, reason) ->
                    appendLine(if (key == "*") reason else "$key · $reason")
                }
            }
        }.trimEnd()
        ExpandablePreviewBlock(
            title = listOfNotNull(stringResource(R.string.specialist_preview_title), mode).joinToString(" · "),
            subtitle = status,
            content = summary,
            defaultExpanded = false,
            onCopy = { onCopy("collaboration", summary) },
        )
    }

    val baselineChars = if (preview.effectiveMode == AgyProfileMode.RAW_AGY) {
        preview.estimatedRawBaselineChars
    } else {
        preview.estimatedBaselineChars
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(
                    R.string.cli_agy_preview_summary,
                    preview.systemPromptChars,
                    preview.postOverrideChars,
                    baselineChars,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = stringResource(
                    R.string.cli_agy_preview_tools_summary,
                    preview.allowedBuiltinTools.size,
                    preview.bridgedMcpTools.size,
                    preview.strippedBuiltinTools.size,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    for ((title, values) in listOf(
        R.string.work_native_skills to preview.nativeSkills,
        R.string.work_platform to preview.platformDeclarations,
    )) {
        if (values.isNotEmpty()) {
            val content = values.joinToString("\n")
            ExpandablePreviewBlock(
                title = stringResource(title), subtitle = values.size.toString(), content = content,
                defaultExpanded = false, onCopy = { onCopy("tools", content) },
            )
        }
    }
    if (preview.generatedAgentFrontmatter.isNotBlank()) {
        ExpandablePreviewBlock(
            title = stringResource(R.string.cli_agy_preview_frontmatter),
            subtitle = "YAML · ${preview.generatedAgentFrontmatter.length} chars",
            content = preview.generatedAgentFrontmatter,
            defaultExpanded = false,
            onCopy = { onCopy("agent_frontmatter", preview.generatedAgentFrontmatter) },
        )
    }

    val stableSections = preview.stableSections
    if (stableSections.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AgySectionTitle(
                text = stringResource(
                    R.string.cli_agy_preview_stable_chain,
                    stableSections.size,
                    preview.systemPromptChars,
                ),
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { onCopy("system_prompt", preview.systemPromptText) },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 28.dp),
            ) {
                Text(stringResource(R.string.copy))
            }
        }
        stableSections.forEachIndexed { idx, section ->
            ContextSectionBlock(
                orderNumber = idx + 1,
                section = section,
                defaultExpanded = idx == 0,
                onCopy = { onCopy(section.key, section.content) },
            )
        }
    } else {
        ExpandablePreviewBlock(
            title = stringResource(R.string.cli_agy_preview_system_prompt),
            subtitle = "${preview.systemPromptChars} chars",
            content = preview.systemPromptText.ifBlank { "(empty)" },
            defaultExpanded = true,
            onCopy = { onCopy("system_prompt", preview.systemPromptText) },
        )
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(R.string.cli_agy_preview_baseline_note, baselineChars),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(AppSpacing.sm),
        )
    }

    ExpandablePreviewBlock(
        title = stringResource(R.string.cli_agy_preview_post_override),
        subtitle = buildString {
            append("${preview.postOverrideChars} chars")
            if (preview.sessionStartText.isNotBlank()) {
                append(" · ")
                append(stringResource(R.string.cli_agy_preview_session_start_badge))
            }
        },
        content = preview.postOverrideText.ifBlank { "(none)" },
        defaultExpanded = false,
        onCopy = { onCopy("post_override", preview.postOverrideText) },
    )

    val dynamicSections = preview.dynamicSections
    val dynamicTotalChars = dynamicSections.sumOf { it.chars }
    AgySectionTitle(
        text = stringResource(R.string.cli_agy_preview_dynamic_chain, dynamicSections.size, dynamicTotalChars),
    )
    if (dynamicSections.isEmpty()) {
        Text(
            text = stringResource(R.string.cli_agy_preview_dynamic_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        dynamicSections.forEachIndexed { idx, section ->
            ContextSectionBlock(
                orderNumber = idx + 1,
                section = section,
                defaultExpanded = false,
                onCopy = { onCopy(section.key, section.content) },
            )
        }
    }

    val toolsBreakdown = buildString {
        appendLine("Mode: ${preview.effectiveMode.name} (${preview.resolvedAgentName ?: "default"})")
        appendLine("Allowed built-in (${preview.allowedBuiltinTools.size}): ${preview.allowedBuiltinTools.joinToString(", ").ifEmpty { "none" }}")
        appendLine("Bridged MCP (${preview.bridgedMcpTools.size}): ${preview.bridgedMcpTools.joinToString(", ").ifEmpty { "none" }}")
        appendLine("Stripped 0-token (${preview.strippedBuiltinTools.size}): ${preview.strippedBuiltinTools.joinToString(", ").ifEmpty { "none" }}")
        appendLine("Allowed subagents: ${preview.allowedSubagents.joinToString(", ").ifEmpty { "none" }}")
        if (preview.projectedSubagentPresets.isNotEmpty()) {
            appendLine("Projected presets: ${preview.projectedSubagentPresets.joinToString(", ")}")
        }
        for ((key, issue) in preview.subagentProjectionIssues) {
            appendLine("$key · ${projectionIssueText(issue)}")
        }
        appendLine("Profile hash: ${preview.agentProfileHash.take(16)}")
    }
    ExpandablePreviewBlock(
        title = stringResource(R.string.cli_agy_preview_tools_detail),
        content = toolsBreakdown.trimEnd(),
        defaultExpanded = false,
        onCopy = { onCopy("tools_detail", toolsBreakdown) },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuntimeAlignmentCard(alignment: AgyRuntimeAlignment) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = stringResource(R.string.cli_agy_alignment_title),
                style = MaterialTheme.typography.labelLarge,
            )
            val sessionLine = alignment.acpSessionId?.let {
                stringResource(R.string.cli_agy_alignment_session, it.take(16))
            } ?: stringResource(R.string.cli_agy_alignment_no_session)
            Text(
                text = sessionLine,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val procLabel = when {
                    alignment.processBusy -> stringResource(R.string.cli_agy_alignment_process_busy)
                    alignment.processAlive -> stringResource(R.string.cli_agy_alignment_process_running)
                    else -> stringResource(R.string.cli_agy_alignment_process_stopped)
                }
                StatusBadge(
                    text = procLabel,
                    containerColor = if (alignment.processAlive) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = if (alignment.processAlive) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )

                val diskLabel = when (alignment.diskProfileStatus) {
                    "READY" -> stringResource(R.string.cli_agy_alignment_disk_ready)
                    "NOT_APPLICABLE" -> stringResource(R.string.cli_agy_alignment_disk_na)
                    else -> stringResource(R.string.cli_agy_alignment_disk_not_written)
                }
                StatusBadge(
                    text = diskLabel,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            val (syncText, syncContainer, syncContent) = when (alignment.configSyncStatus) {
                "SYNCED" -> Triple(
                    stringResource(R.string.cli_agy_alignment_sync_ok),
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.onSecondaryContainer,
                )
                "BODY_UNVERIFIED" -> Triple(
                    stringResource(R.string.cli_agy_alignment_sync_body_unverified),
                    MaterialTheme.colorScheme.tertiaryContainer,
                    MaterialTheme.colorScheme.onTertiaryContainer,
                )
                "RESTORE_PENDING" -> Triple(
                    stringResource(R.string.cli_agy_alignment_restore_pending),
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.onSecondaryContainer,
                )
                "REBUILD_REQUIRED" -> Triple(
                    stringResource(R.string.cli_agy_alignment_sync_rebuild),
                    MaterialTheme.colorScheme.errorContainer,
                    MaterialTheme.colorScheme.onErrorContainer,
                )
                else -> Triple(
                    stringResource(R.string.cli_agy_alignment_sync_no_session),
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                    MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            StatusBadge(text = syncText, containerColor = syncContainer, contentColor = syncContent)

            if (alignment.rebuildReasons.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    alignment.rebuildReasons.forEach { code ->
                        StatusBadge(
                            text = localizedRebuildReason(code),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (alignment.worldInfoDedupCandidateCount > 0) {
                Text(
                    text = stringResource(
                        R.string.cli_agy_alignment_worldinfo_dedup,
                        alignment.worldInfoDedupCandidateCount,
                        alignment.worldInfoDedupSkippedCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun localizedRebuildReason(code: String): String = when (code) {
    "NEEDS_HISTORY_SEED" -> stringResource(R.string.cli_agy_rebuild_reason_needs_seed)
    "SYSTEM_PROMPT_CHANGED" -> stringResource(R.string.cli_agy_rebuild_reason_prompt)
    "AGENT_PROFILE_CHANGED" -> stringResource(R.string.cli_agy_rebuild_reason_profile)
    "HOST_CHANGED" -> stringResource(R.string.cli_agy_rebuild_reason_host)
    "RUNTIME_GENERATION_CHANGED" -> stringResource(R.string.cli_agy_rebuild_reason_gen)
    "HISTORY_CHANGED" -> stringResource(R.string.cli_agy_rebuild_reason_history)
    else -> code
}

@Composable
private fun ContextSectionBlock(
    orderNumber: Int,
    section: AgyContextSection,
    defaultExpanded: Boolean,
    onCopy: () -> Unit,
) {
    val subtitle = buildString {
        append(section.delivery)
        append(" · ")
        append("${section.chars} chars")
        if (section.note.isNotBlank()) {
            append(" · ")
            append(section.note)
        }
    }
    ExpandablePreviewBlock(
        title = "#$orderNumber ${section.label}",
        subtitle = subtitle,
        content = section.content.ifBlank { "(empty)" },
        defaultExpanded = defaultExpanded,
        onCopy = onCopy,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveTraceView(
    trace: AgyTranscriptTrace,
    refreshKey: Int,
    onLoadStepDetail: suspend (String, Int) -> AgyTranscriptStepDetail?,
    onCopy: (String, String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val loadedDetails = remember(trace.sessionId, refreshKey) { mutableStateMapOf<Int, AgyTranscriptStepDetail>() }
    val loadingSteps = remember(trace.sessionId, refreshKey) { mutableStateMapOf<Int, Boolean>() }
    val failedSteps = remember(trace.sessionId, refreshKey) { mutableStateMapOf<Int, Boolean>() }

    val entries: List<AgyTranscriptEntry> = remember(trace) {
        if (trace.timeline.isNotEmpty()) {
            trace.timeline
        } else {
            trace.steps.map { step ->
                AgyTranscriptEntry(
                    index = step.index,
                    sourceStepIndex = null,
                    type = step.type,
                    timestamp = step.timestamp,
                    model = step.model,
                    contentPreview = step.textPreview,
                    toolCalls = step.toolCalls.map { me.rerere.rikkihub.data.cli.AgyTranscriptToolCall(name = it) },
                    inputTokens = step.inputTokens,
                    cacheReadTokens = step.cacheReadTokens,
                    outputTokens = step.outputTokens,
                )
            }
        }
    }

    if (!trace.available || entries.isEmpty()) {
        val diagMessage = when (trace.diagnosticCode) {
            "HOST_UNAVAILABLE" -> stringResource(R.string.cli_agy_trace_diag_host_unavailable)
            "HOST_MISMATCH" -> stringResource(R.string.cli_agy_trace_diag_host_mismatch)
            "FILE_MISSING" -> stringResource(
                R.string.cli_agy_trace_diag_file_missing,
                trace.sessionId?.take(16).orEmpty(),
            )
            "UNSAFE_PATH" -> stringResource(R.string.cli_agy_trace_diag_unsafe_path)
            "READ_ERROR" -> stringResource(R.string.cli_agy_trace_diag_read_error)
            "EMPTY_FILE" -> stringResource(R.string.cli_agy_trace_diag_empty_file)
            "BUDGET_EXHAUSTED" -> stringResource(R.string.cli_agy_trace_diag_budget_exhausted)
            "NO_SUPPORTED_STEPS" -> stringResource(R.string.cli_agy_trace_diag_no_steps, trace.rawLineCount)
            else -> stringResource(R.string.cli_agy_trace_empty)
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = diagMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(AppSpacing.md),
            )
        }
        return
    }

    val tokenSnap = trace.latestStepTokens
    val inputTokens = tokenSnap?.inputTokens ?: trace.latestInputTokens ?: 0L
    val cacheReadTokens = tokenSnap?.cacheReadTokens ?: trace.latestCacheReadTokens ?: 0L
    val outputTokens = tokenSnap?.outputTokens ?: trace.latestOutputTokens ?: 0L
    val hitPercent = tokenSnap?.cacheHitPercent ?: trace.cacheHitPercent
    val hitLabel = hitPercent?.let { "$it%" } ?: "--"

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = trace.latestModel ?: (trace.sessionId?.take(16) ?: "transcript"),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                trace.sessionId?.let { sid ->
                    Text(
                        text = sid.take(12),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = stringResource(
                    R.string.cli_agy_trace_summary,
                    trace.totalSteps,
                    inputTokens,
                    cacheReadTokens,
                    hitLabel,
                    outputTokens,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            if (tokenSnap != null) {
                val accountingNote = when (tokenSnap.accountingMode) {
                    "UNCACHED_PLUS_CACHE" -> stringResource(R.string.cli_agy_trace_accounting_uncached_plus)
                    "TOTAL_INCLUSIVE" -> stringResource(R.string.cli_agy_trace_accounting_inclusive)
                    else -> stringResource(R.string.cli_agy_trace_accounting_unknown)
                }
                Text(
                    text = accountingNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (trace.partialScan || trace.skippedOversizedLines > 0) {
                val scannedKb = ((trace.scannedBytes + 1023L) / 1024L).toInt().coerceAtLeast(1)
                Text(
                    text = stringResource(
                        R.string.cli_agy_trace_partial_scan,
                        scannedKb,
                        trace.skippedOversizedLines,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }

    entries.asReversed().forEach { entry ->
        val stepKey = entry.sourceStepIndex ?: entry.index
        var expanded by remember(trace.sessionId, entry.index, entry.sourceStepIndex) { mutableStateOf(false) }
        val detail = entry.sourceStepIndex?.let { loadedDetails[it] }
        val isLoadingDetail = entry.sourceStepIndex?.let { loadingSteps[it] == true } == true
        val detailFailed = entry.sourceStepIndex?.let { failedSteps[it] == true } == true

        fun triggerLoadFull() {
            val sid = trace.sessionId ?: return
            val srcIdx = entry.sourceStepIndex ?: return
            if (loadingSteps[srcIdx] == true || loadedDetails[srcIdx] != null) return
            loadingSteps[srcIdx] = true
            failedSteps[srcIdx] = false
            scope.launch {
                val result = try {
                    onLoadStepDetail(sid, srcIdx)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                loadingSteps[srcIdx] = false
                if (result != null) {
                    loadedDetails[srcIdx] = result
                } else {
                    failedSteps[srcIdx] = true
                }
            }
        }

        val cardColor = if (entry.isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLowest
        }
        val titleColor = if (entry.isError) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.primary
        }

        Surface(
            color = cardColor,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    expanded = !expanded
                    if (expanded && entry.hasTruncatedFields && detail == null) {
                        triggerLoadFull()
                    }
                },
        ) {
            Column(modifier = Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${if (expanded) "▾" else "▸"} #$stepKey · ${entry.type}",
                        style = MaterialTheme.typography.labelSmall,
                        color = titleColor,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    formatShortTimestamp(entry.timestamp)?.let { ts ->
                        Text(
                            text = ts,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (entry.isRikkihubSessionStart || detail != null || entry.inputTokens != null || entry.outputTokens != null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (entry.isRikkihubSessionStart) {
                            StatusBadge(
                                text = stringResource(R.string.cli_agy_trace_session_start_tag),
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        if (detail?.fromFullLog == true) {
                            StatusBadge(
                                text = stringResource(R.string.cli_agy_trace_full_loaded_badge),
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        val tokenMeta = buildString {
                            entry.inputTokens?.let { append("in=$it") }
                            entry.cacheReadTokens?.let {
                                if (isNotEmpty()) append(" ")
                                append("cache=$it")
                            }
                            entry.outputTokens?.let {
                                if (isNotEmpty()) append(" ")
                                append("out=$it")
                            }
                        }
                        if (tokenMeta.isNotEmpty()) {
                            Text(
                                text = tokenMeta,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                val effectiveTools = detail?.toolCalls ?: entry.toolCalls
                if (effectiveTools.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        effectiveTools.forEach { tc ->
                            val line = if (tc.argsSummary.isNotBlank()) "${tc.name}(${tc.argsSummary})" else tc.name
                            Text(
                                text = "⚙ $line",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = if (expanded) 8 else 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                val effectiveThinking = detail?.thinking?.ifBlank { null } ?: entry.thinkingPreview.ifBlank { null }
                if (effectiveThinking != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.cli_agy_trace_thinking_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = if (expanded) effectiveThinking.take(MAX_INLINE_PREVIEW_CHARS) else effectiveThinking,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = if (expanded) Int.MAX_VALUE else 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                val effectiveContent = detail?.content?.ifBlank { null } ?: entry.contentPreview.ifBlank { null }
                if (effectiveContent != null) {
                    val displayContent = if (expanded) effectiveContent.take(MAX_INLINE_PREVIEW_CHARS) else effectiveContent
                    if (expanded) {
                        SelectionContainer {
                            Text(
                                text = displayContent,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    } else {
                        Text(
                            text = displayContent,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (expanded) {
                    if (isLoadingDetail) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            Text(
                                text = stringResource(R.string.cli_agy_trace_loading_full),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else if (detailFailed) {
                        Text(
                            text = stringResource(R.string.cli_agy_trace_full_failed),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (!detail?.note.isNullOrBlank()) {
                        Text(
                            text = detail.note,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        if (trace.sessionId != null && entry.sourceStepIndex != null && detail == null && !isLoadingDetail) {
                            TextButton(onClick = ::triggerLoadFull) {
                                Text(stringResource(R.string.cli_agy_trace_load_full))
                            }
                        }
                        val copyPayload = buildString {
                            if (effectiveThinking != null) {
                                appendLine("[Thinking]")
                                appendLine(effectiveThinking)
                            }
                            if (effectiveContent != null) {
                                if (isNotEmpty()) appendLine()
                                append(effectiveContent)
                            }
                            if (effectiveTools.isNotEmpty()) {
                                if (isNotEmpty()) appendLine()
                                appendLine("[Tool Calls]")
                                effectiveTools.forEach { tc ->
                                    appendLine(if (tc.argsSummary.isNotBlank()) "${tc.name}(${tc.argsSummary})" else tc.name)
                                }
                            }
                        }.trim()
                        if (copyPayload.isNotEmpty()) {
                            TextButton(onClick = { onCopy("trace_step_$stepKey", copyPayload) }) {
                                Text(stringResource(R.string.copy))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatShortTimestamp(raw: String?): String? {
    val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val tIdx = s.indexOf('T')
    if (tIdx in 0 until s.lastIndex) {
        val afterT = s.substring(tIdx + 1).trimEnd('Z')
        val dot = afterT.indexOf('.')
        return if (dot > 0) afterT.substring(0, dot) else afterT.take(8)
    }
    return s.take(19)
}

@Composable
private fun StatusBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(color = containerColor, shape = MaterialTheme.shapes.small) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun LogsAndSelfTestTab(
    config: AgyGuardConfig,
    logs: List<AgyGuardLogEntry>,
    report: AgySelfTestReport?,
    runningSelfTest: Boolean,
    onToggleLogDenied: (Boolean) -> Unit,
    onRunSelfTest: () -> Unit,
    onRefreshLogs: () -> Unit,
    onClearLogs: () -> Unit,
    onCopy: (String, String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = onRunSelfTest,
            enabled = !runningSelfTest,
            modifier = Modifier.testTag("agy_run_selftest_btn"),
        ) {
            Text(
                stringResource(
                    if (runningSelfTest) R.string.cli_agy_selftest_running else R.string.cli_agy_selftest_run,
                ),
            )
        }
        report?.let { r ->
            Text(
                text = stringResource(R.string.cli_agy_selftest_result, r.passed, r.total),
                style = MaterialTheme.typography.labelLarge,
                color = if (r.passed == r.total) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }

    report?.items?.forEach { item ->
        Surface(
            color = if (item.passed) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.errorContainer,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "${if (item.passed) "✓" else "✕"} ${item.name} (${item.actual})",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (item.passed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer,
                )
                if (item.detail.isNotBlank()) {
                    Text(
                        text = item.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.passed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    HorizontalDivider()
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_logs_enable),
        checked = config.logDenied,
        onCheckedChange = onToggleLogDenied,
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onRefreshLogs) { Text(stringResource(R.string.cli_agy_refresh)) }
        TextButton(onClick = onClearLogs, enabled = logs.isNotEmpty()) {
            Text(stringResource(R.string.cli_agy_logs_clear))
        }
    }

    if (logs.isEmpty()) {
        Text(
            stringResource(R.string.cli_agy_logs_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        val fmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
        logs.forEach { entry ->
            var expanded by remember(entry.timestamp, entry.toolName) { mutableStateOf(false) }
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
            ) {
                Column(modifier = Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = entry.toolName,
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = fmt.format(Date(entry.timestamp)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = entry.reason,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = if (expanded) 12 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (expanded) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { onCopy("guard_log", "${entry.toolName}: ${entry.reason}") }) {
                                Text(stringResource(R.string.copy))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgySectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge.copy(
            fontSize = 13.sp,
            lineHeight = 17.sp,
            fontWeight = FontWeight.SemiBold,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

@Composable
private fun CompactSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String? = null,
) {
    CompactListItem(
        headlineContent = {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 18.sp),
            )
        },
        supportingContent = subtitle?.let {
            {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                )
            }
        },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                modifier = (if (tag != null) Modifier.testTag(tag) else Modifier).scale(0.86f),
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
private fun ExpandablePreviewBlock(
    title: String,
    content: String,
    defaultExpanded: Boolean,
    onCopy: () -> Unit,
    subtitle: String? = null,
) {
    var expanded by remember { mutableStateOf(defaultExpanded) }
    val truncated = content.length > MAX_INLINE_PREVIEW_CHARS
    val displayed = if (truncated) content.take(MAX_INLINE_PREVIEW_CHARS) else content
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${if (expanded) "▾" else "▸"} $title",
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, lineHeight = 17.sp),
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TextButton(
                    onClick = onCopy,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 28.dp),
                ) {
                    Text(stringResource(R.string.copy))
                }
            }
            if (expanded) {
                SelectionContainer {
                    Text(
                        text = displayed,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (truncated) {
                    Text(
                        text = stringResource(R.string.cli_agy_preview_inline_truncated, MAX_INLINE_PREVIEW_CHARS),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
