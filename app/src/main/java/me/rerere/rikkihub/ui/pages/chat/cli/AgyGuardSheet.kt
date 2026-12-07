package me.rerere.rikkihub.ui.pages.chat.cli

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.cli.AgyContextPreview
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyGuardLogEntry
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgySelfTestReport
import me.rerere.rikkihub.data.cli.AgyTranscriptTrace
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.WorkspaceAgentDescriptor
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgyGuardSheet(
    initialTab: Int = 0,
    workspaceId: String,
    workspace: WorkspaceEntity?,
    assistant: Assistant,
    curlAvailable: Boolean?,
    onDismiss: () -> Unit,
    onOpenTerminal: (command: String?) -> Unit,
    onBuildPreview: suspend () -> Pair<AgyContextPreview, AgyTranscriptTrace>?,
    onRunSelfTest: suspend () -> AgySelfTestReport,
) {
    val workspaceRepository: WorkspaceRepository = koinInject()
    val configStore: AgyGuardConfigStore = koinInject()
    val profileStore: AgyProfileStore = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 3)) }
    var localWorkspaceDir by remember(workspaceId) { mutableStateOf<File?>(null) }
    var config by remember(workspaceId) { mutableStateOf(AgyGuardConfig()) }
    var workspaceAgents by remember(workspaceId) { mutableStateOf<List<WorkspaceAgentDescriptor>>(emptyList()) }
    var logs by remember(workspaceId) { mutableStateOf<List<AgyGuardLogEntry>>(emptyList()) }
    var previewData by remember(workspaceId) { mutableStateOf<Pair<AgyContextPreview, AgyTranscriptTrace>?>(null) }
    var previewLoading by remember { mutableStateOf(false) }
    var selfTestReport by remember { mutableStateOf<AgySelfTestReport?>(null) }
    var selfTestRunning by remember { mutableStateOf(false) }

    fun copyText(label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun persistConfig(updated: AgyGuardConfig) {
        config = updated
        val dir = localWorkspaceDir ?: return
        scope.launch(Dispatchers.IO) {
            configStore.save(dir, updated)
        }
    }

    fun refreshPreview() {
        scope.launch {
            previewLoading = true
            previewData = runCatching { onBuildPreview() }.getOrNull()
            previewLoading = false
        }
    }

    fun refreshLogs() {
        val dir = localWorkspaceDir ?: return
        scope.launch {
            logs = withContext(Dispatchers.IO) { configStore.readLogs(dir) }
        }
    }

    LaunchedEffect(workspaceId) {
        val wsDir = workspaceRepository.localWorkspaceDir(workspaceId)
        val filesDir = workspaceRepository.localFilesDir(workspaceId)
        localWorkspaceDir = wsDir
        if (wsDir != null) {
            config = withContext(Dispatchers.IO) { configStore.load(wsDir) }
            logs = withContext(Dispatchers.IO) { configStore.readLogs(wsDir) }
        }
        if (filesDir != null) {
            workspaceAgents = withContext(Dispatchers.IO) { profileStore.scanWorkspaceAgents(filesDir, null) }
        }
    }

    LaunchedEffect(selectedTab, config) {
        if (selectedTab == 2) {
            refreshPreview()
        } else if (selectedTab == 3) {
            refreshLogs()
        }
    }

    val syncedTools = remember(workspace, assistant, config) {
        profileStore.resolveAllowedBuiltinTools(workspace, assistant, config, usesSharedWorkspace = false)
    }
    val presetSubagents = remember(workspace?.subagentPresets) {
        workspace?.subagentPresets?.let { WorkspaceSubagentPresets.tryParse(it) }.orEmpty()
    }
    val wsSubagents = remember(workspaceAgents) { workspaceAgents.filter { it.subagent } }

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
                .padding(bottom = AppSpacing.md),
        ) {
            Text(
                text = stringResource(R.string.cli_agy_guard_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
            )
            SecondaryScrollableTabRow(
                selectedTabIndex = selectedTab,
                edgePadding = AppSpacing.md,
            ) {
                val tabs = listOf(
                    R.string.cli_agy_tab_guard to "agy_tab_guard",
                    R.string.cli_agy_tab_subagents to "agy_tab_subagents",
                    R.string.cli_agy_tab_preview to "agy_tab_preview",
                    R.string.cli_agy_tab_logs to "agy_tab_logs",
                )
                tabs.forEachIndexed { index, (titleRes, tag) ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        modifier = Modifier.testTag(tag),
                        text = {
                            Text(
                                text = stringResource(titleRes),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 280.dp, max = 560.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
            ) {
                when (selectedTab) {
                    0 -> GuardAndToolsTab(
                        config = config,
                        workspace = workspace,
                        curlAvailable = curlAvailable,
                        syncedTools = syncedTools,
                        allowedSubagents = (presetSubagents.filter { it.enabled }.map { it.key } +
                            config.allowedWorkspaceSubagents + config.customAllowedSubagents).toSet(),
                        onUpdateConfig = ::persistConfig,
                        onOpenTerminal = onOpenTerminal,
                    )

                    1 -> SubagentsAndDirsTab(
                        config = config,
                        presetSubagents = presetSubagents.map { it.key to it.enabled },
                        wsSubagents = wsSubagents,
                        onUpdateConfig = ::persistConfig,
                    )

                    2 -> ContextAndTraceTab(
                        previewData = previewData,
                        loading = previewLoading,
                        onRefresh = ::refreshPreview,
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
                        onRefreshLogs = ::refreshLogs,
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
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuardAndToolsTab(
    config: AgyGuardConfig,
    workspace: WorkspaceEntity?,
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
                modifier = Modifier.padding(AppSpacing.md),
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
                    modifier = Modifier.testTag("agy_install_curl_btn"),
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
            modifier = Modifier.padding(AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
        ) {
            Text(stringResource(R.string.cli_agy_tools_sync_title), style = MaterialTheme.typography.labelLarge)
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
    Text(stringResource(R.string.cli_agy_extra_tools_title), style = MaterialTheme.typography.titleSmall)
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
    Text(stringResource(R.string.cli_agy_boundaries_title), style = MaterialTheme.typography.titleSmall)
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
    if (workspace?.bookMode == true) {
        CompactSwitchRow(
            title = stringResource(R.string.cli_agy_enforce_book_locks),
            subtitle = stringResource(R.string.cli_agy_enforce_book_locks_desc),
            checked = config.enforceBookLocksInHook,
            onCheckedChange = { onUpdateConfig(config.copy(enforceBookLocksInHook = it)) },
        )
    }

    HorizontalDivider()
    Text(stringResource(R.string.cli_agy_post_override_title), style = MaterialTheme.typography.titleSmall)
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubagentsAndDirsTab(
    config: AgyGuardConfig,
    presetSubagents: List<Pair<String, Boolean>>,
    wsSubagents: List<WorkspaceAgentDescriptor>,
    onUpdateConfig: (AgyGuardConfig) -> Unit,
) {
    CompactSwitchRow(
        title = stringResource(R.string.cli_agy_subagent_whitelist),
        checked = config.subagentWhitelistEnabled,
        onCheckedChange = { onUpdateConfig(config.copy(subagentWhitelistEnabled = it)) },
    )

    if (presetSubagents.isNotEmpty()) {
        Text(stringResource(R.string.cli_agy_subagent_presets_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.cli_agy_subagent_presets_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            presetSubagents.forEach { (key, enabled) ->
                Surface(
                    color = if (enabled) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Text(
                        text = if (enabled) key else "$key (off)",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }

    if (wsSubagents.isNotEmpty()) {
        Text(stringResource(R.string.cli_agy_ws_subagents_title), style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            wsSubagents.forEach { sub ->
                val selected = config.allowedWorkspaceSubagents.any { it.equals(sub.name, ignoreCase = true) }
                FilterChip(
                    selected = selected,
                    onClick = {
                        val next = if (selected) {
                            config.allowedWorkspaceSubagents.filterNot { it.equals(sub.name, ignoreCase = true) }
                        } else {
                            (config.allowedWorkspaceSubagents + sub.name).distinct()
                        }
                        onUpdateConfig(config.copy(allowedWorkspaceSubagents = next))
                    },
                    label = { Text(sub.name) },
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
    Text(stringResource(R.string.cli_agy_protected_dirs_title), style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(R.string.cli_agy_protected_dirs_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        config.protectedDirs.forEach { dir ->
            FilterChip(
                selected = true,
                onClick = {
                    onUpdateConfig(config.copy(protectedDirs = config.protectedDirs.filterNot { it == dir }))
                },
                label = { Text("$dir ×") },
            )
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
    Text(stringResource(R.string.cli_agy_exclude_advanced), style = MaterialTheme.typography.titleSmall)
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

@Composable
private fun ContextAndTraceTab(
    previewData: Pair<AgyContextPreview, AgyTranscriptTrace>?,
    loading: Boolean,
    onRefresh: () -> Unit,
    onCopy: (String, String) -> Unit,
) {
    var subView by remember { mutableIntStateOf(0) } // 0 = pre-send, 1 = trace
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = subView == 0,
                onClick = { subView = 0 },
                label = { Text(stringResource(R.string.cli_agy_preview_presend)) },
            )
            FilterChip(
                selected = subView == 1,
                onClick = { subView = 1 },
                label = { Text(stringResource(R.string.cli_agy_preview_trace)) },
            )
        }
        TextButton(onClick = onRefresh, enabled = !loading) {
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

    val (preview, trace) = previewData ?: run {
        Text(
            stringResource(R.string.cli_agy_trace_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }

    if (subView == 0) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(AppSpacing.md),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.cli_agy_preview_summary,
                        preview.systemPromptChars,
                        preview.postOverrideChars,
                        preview.estimatedBaselineChars,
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

        ExpandablePreviewBlock(
            title = stringResource(R.string.cli_agy_preview_system_prompt),
            content = preview.systemPromptText.ifBlank { "(empty)" },
            defaultExpanded = true,
            onCopy = { onCopy("system_prompt", preview.systemPromptText) },
        )
        ExpandablePreviewBlock(
            title = stringResource(R.string.cli_agy_preview_post_override),
            content = preview.postOverrideText.ifBlank { "(none)" },
            defaultExpanded = false,
            onCopy = { onCopy("post_override", preview.postOverrideText) },
        )
        val toolsBreakdown = buildString {
            appendLine("Mode: ${preview.effectiveMode.name} (${preview.resolvedAgentName ?: "default"})")
            appendLine("Allowed built-in (${preview.allowedBuiltinTools.size}): ${preview.allowedBuiltinTools.joinToString(", ").ifEmpty { "none" }}")
            appendLine("Bridged MCP (${preview.bridgedMcpTools.size}): ${preview.bridgedMcpTools.joinToString(", ").ifEmpty { "none" }}")
            appendLine("Stripped 0-token (${preview.strippedBuiltinTools.size}): ${preview.strippedBuiltinTools.joinToString(", ").ifEmpty { "none" }}")
            appendLine("Allowed subagents: ${preview.allowedSubagents.joinToString(", ").ifEmpty { "none" }}")
            appendLine("Profile hash: ${preview.agentProfileHash.take(16)}")
        }
        ExpandablePreviewBlock(
            title = stringResource(R.string.cli_agy_preview_tools_detail),
            content = toolsBreakdown.trimEnd(),
            defaultExpanded = false,
            onCopy = { onCopy("tools_detail", toolsBreakdown) },
        )
    } else {
        if (!trace.available || trace.steps.isEmpty()) {
            Text(
                stringResource(R.string.cli_agy_trace_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(AppSpacing.md), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                trace.latestModel?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium)
                }
                val hitLabel = trace.cacheHitPercent?.let { "$it%" } ?: "--"
                Text(
                    text = stringResource(
                        R.string.cli_agy_trace_summary,
                        trace.totalSteps,
                        trace.latestInputTokens ?: 0L,
                        trace.latestCacheReadTokens ?: 0L,
                        hitLabel,
                        trace.latestOutputTokens ?: 0L,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        trace.steps.asReversed().forEach { step ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(AppSpacing.sm), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val header = buildString {
                        append("#${step.index} · ${step.type}")
                        step.inputTokens?.let { append(" · in=$it") }
                        step.cacheReadTokens?.let { append(" cache=$it") }
                        step.outputTokens?.let { append(" out=$it") }
                    }
                    Text(header, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    if (step.toolCalls.isNotEmpty()) {
                        Text(
                            "Tools: ${step.toolCalls.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        )
                    }
                    if (step.textPreview.isNotBlank()) {
                        Text(
                            text = step.textPreview,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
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
    Spacer(Modifier.height(AppSpacing.sm))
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
        headlineContent = { Text(title, style = MaterialTheme.typography.bodyMedium) },
        supportingContent = subtitle?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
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
) {
    var expanded by remember { mutableStateOf(defaultExpanded) }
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
                Text(
                    text = "${if (expanded) "▾" else "▸"} $title",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCopy) {
                    Text(stringResource(R.string.copy))
                }
            }
            if (expanded) {
                SelectionContainer {
                    Text(
                        text = content,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            }
        }
    }
}
