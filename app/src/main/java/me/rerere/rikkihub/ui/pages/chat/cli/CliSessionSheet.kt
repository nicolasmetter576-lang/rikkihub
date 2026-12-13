package me.rerere.rikkihub.ui.pages.chat.cli

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.CommandLine
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.AgyContextPreview
import me.rerere.rikkihub.data.cli.AgyGuardConfig
import me.rerere.rikkihub.data.cli.AgyGuardConfigStore
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.AgySelfTestReport
import me.rerere.rikkihub.data.cli.AgyTranscriptStepDetail
import me.rerere.rikkihub.data.cli.AgyTranscriptTrace
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliCatalogSnapshot
import me.rerere.rikkihub.data.cli.CliCatalogStore
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.cli.CliProcessState
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.WorkspaceAgentDescriptor
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ai.ChatModelButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.pages.setting.upsertCliAgentDefault
import me.rerere.rikkihub.ui.theme.AppSpacing
import org.koin.compose.koinInject

/** What the top bar shows for a chat's workspace CLI. */
enum class CliBarState { OFF, DORMANT, RUNNING, AWAITING_APPROVAL }

/** Top bar entry of the workspace CLI: tinted when the chat uses a CLI, a dot while its agent runs or waits for approval. */
@Composable
fun CliTopBarButton(state: CliBarState, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.testTag("cli_top_bar_button")) {
        BadgedBox(
            badge = {
                when (state) {
                    CliBarState.OFF, CliBarState.DORMANT -> Unit
                    CliBarState.RUNNING -> Badge(containerColor = MaterialTheme.colorScheme.primary)
                    CliBarState.AWAITING_APPROVAL -> Badge()
                }
            },
        ) {
            Icon(
                imageVector = HugeIcons.Code,
                contentDescription = stringResource(R.string.cli_title),
                tint = if (state == CliBarState.OFF) LocalContentColor.current else MaterialTheme.colorScheme.primary,
            )
        }
    }
}

/**
 * Takes the model picker's place in a CLI chat: the model the agent reports while its process
 * runs, or the pre-selected model resolved from the cached catalog when dormant, else the agent's name.
 */
@Composable
fun CliModelCapsule(
    agentName: String,
    runtime: AcpRuntimeInfo?,
    onClick: () -> Unit,
    cliSession: ConversationCliSession? = null,
    catalogSnapshot: CliCatalogSnapshot? = null,
    hostKey: String? = null,
) {
    val label = catalogSnapshot?.resolveCapsuleLabel(agentName, cliSession, runtime, hostKey)
        ?: runtime?.currentModelName
        ?: runtime?.currentModeName
        ?: agentName
    ChatModelButton(
        label = label,
        onClick = onClick,
        modifier = Modifier.testTag("cli_model_capsule"),
    ) {
        Icon(HugeIcons.CommandLine, contentDescription = null, modifier = Modifier.size(16.dp))
    }
}

/** Compact selectable chip without M3 FilterChip's 48dp invisible vertical inflation. */
@Composable
internal fun CliChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(8.dp)
    val containerColor = when {
        !enabled -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        selected -> MaterialTheme.colorScheme.secondaryContainer
        else -> Color.Transparent
    }
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        selected -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val borderColor = when {
        !enabled -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        selected -> Color.Transparent
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    Surface(
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        border = if (selected) null else BorderStroke(1.dp, borderColor),
        modifier = modifier
            .clip(shape)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .heightIn(min = 26.dp),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Which installed programs the workspace has, looked up in the login shell PATH plus ~/.local/bin. */
private suspend fun WorkspaceRepository.installedExecutables(workspaceId: String, executables: List<String>): Set<String> {
    if (executables.isEmpty()) return emptySet()
    val names = executables.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
    val result = executeCommand(
        workspaceId,
        "export PATH=\"\$HOME/.local/bin:\$PATH\"; for e in $names; do command -v -- \"\$e\" >/dev/null 2>&1 && printf '%s\\n' \"\$e\"; done",
        timeoutMillis = 30_000,
    )
    return result.stdout.lines().filter { it.isNotBlank() }.toSet()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CliSessionSheet(
    conversation: Conversation,
    assistant: Assistant,
    settings: Settings,
    workspaceId: String?,
    processState: CliProcessState?,
    onDismiss: () -> Unit,
    onSelectAgent: (String?) -> Unit,
    onExitCliToOrdinaryChat: (() -> Unit)? = null,
    onPermissionMode: (CliPermissionMode) -> Unit,
    onConfigOption: (String, String) -> Unit,
    onModel: (String) -> Unit,
    onMode: (String) -> Unit,
    onRestart: () -> Unit,
    onAssistantDefault: (Boolean) -> Unit,
    onOpenTerminal: (command: String?) -> Unit,
    onUpdateSettings: ((Settings) -> Settings) -> Unit,
    stderrTail: () -> String?,
    remoteWorkspace: Boolean = false,
    workspaceResolved: Boolean = true,
    workspace: WorkspaceEntity? = null,
    usesSharedWorkspace: Boolean = false,
    onProfileMode: (AgyProfileMode) -> Unit = {},
    onWorkspaceAgent: (String?) -> Unit = {},
    onReplaceWorkspaceAgentBody: (Boolean) -> Unit = {},
    onBuildAgyPreview: suspend () -> Pair<AgyContextPreview, AgyTranscriptTrace>? = { null },
    onLoadAgyTraceDetail: suspend (String, Int) -> AgyTranscriptStepDetail? = { _, _ -> null },
    onRunAgySelfTest: suspend () -> AgySelfTestReport = { AgySelfTestReport(0, 0, emptyList()) },
    onOpenCliSettings: () -> Unit = {},
    onProbeCatalog: (suspend (agentId: String) -> AcpRuntimeInfo)? = null,
    target: CliInput.Local? = null,
) {
    val workspaceRepository: WorkspaceRepository = koinInject()
    val agyGuardConfigStore: AgyGuardConfigStore = koinInject()
    val agyProfileStore: AgyProfileStore = koinInject()
    val catalogStore: CliCatalogStore = koinInject()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(catalogStore) {
        catalogStore.ensureLoaded()
    }

    val catalogSnapshot by catalogStore.catalogs.collectAsState()
    val agents = remember(settings.customCliAgents, settings.builtInCliEnvOverrides) { CliAgent.all(settings) }
    var installed by remember { mutableStateOf<Set<String>?>(null) }
    var curlAvailable by remember(workspaceId) { mutableStateOf<Boolean?>(null) }
    var guardConfig by remember(workspaceId) { mutableStateOf(AgyGuardConfig()) }
    var deniedCount by remember(workspaceId) { mutableStateOf(0) }
    var wsMainAgents by remember(workspaceId) { mutableStateOf<List<WorkspaceAgentDescriptor>>(emptyList()) }
    var guardRefreshTick by remember { mutableStateOf(0) }
    LaunchedEffect(workspaceId, remoteWorkspace, workspaceResolved, usesSharedWorkspace, agents.map { it.executable }, guardRefreshTick) {
        if (workspaceId == null || remoteWorkspace || !workspaceResolved) {
            installed = emptySet()
            curlAvailable = null
            wsMainAgents = emptyList()
        } else {
            installed = runCatching { workspaceRepository.installedExecutables(workspaceId, agents.map { it.executable }.distinct()) }
                .getOrDefault(emptySet())
            curlAvailable = runCatching { workspaceRepository.hasRootfsCurl(workspaceId) }.getOrNull()
            val wsDir = workspaceRepository.localWorkspaceDir(workspaceId, createIfMissing = false)
            val filesDir = if (usesSharedWorkspace) null else workspaceRepository.localFilesDir(workspaceId)
            if (wsDir != null) {
                guardConfig = withContext(Dispatchers.IO) { agyGuardConfigStore.load(wsDir) }
                deniedCount = withContext(Dispatchers.IO) { agyGuardConfigStore.readLogs(wsDir).size }
            }
            if (filesDir != null) {
                val scopeDir = if (conversation.workspaceCwdScoped) {
                    me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
                } else null
                wsMainAgents = withContext(Dispatchers.IO) {
                    agyProfileStore.scanWorkspaceAgents(filesDir, scopeDir).filter { it.mainAgent }
                }
            } else {
                wsMainAgents = emptyList()
            }
        }
    }
    var showLog by remember { mutableStateOf(false) }
    var showAgyGuardSheet by remember { mutableStateOf(false) }
    val cli = conversation.cliSession
    val selected = cli?.let { current -> agents.firstOrNull { it.id == current.agentId } }
    val live = processState?.takeIf { it.conversationId == conversation.id && it.agentId == cli?.agentId }
    val runtime by (live?.runtime ?: remember { MutableStateFlow(AcpRuntimeInfo()) }).collectAsState()
    var probing by remember(selected?.id, workspaceId) { mutableStateOf(false) }
    var probeError by remember(selected?.id, workspaceId) { mutableStateOf<String?>(null) }
    var savedDefaultFeedback by remember(selected?.id, cli?.modelId, cli?.modeId, cli?.configValues) { mutableStateOf(false) }

    val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val compactBtnPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
    val chipRowH = Arrangement.spacedBy(5.dp)
    val chipRowV = Arrangement.spacedBy(4.dp)
    val scroll = rememberScrollState()
    val dragging by scroll.interactionSource.collectIsDraggedAsState()
    var targetY by remember(target) { mutableStateOf<Int?>(null) }
    var located by remember(target) { mutableStateOf(false) }
    val marker = if (target == null || located) Modifier else Modifier.onPlaced {
        targetY = (it.positionInParent().y.toInt() + scroll.value).coerceAtLeast(0)
    }
    LaunchedEffect(dragging, targetY) {
        if (dragging) located = true
        val y = targetY ?: return@LaunchedEffect
        if (!located) {
            located = true
            scroll.scrollTo(y)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // 在抽屉外预留顶部安全区，避免内容下拉时内边距随位移变化，反复重算展开位置。
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scroll)
                .padding(horizontal = AppSpacing.sm)
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = stringResource(R.string.cli_title),
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, lineHeight = 18.sp),
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            )
            if (usesSharedWorkspace && !remoteWorkspace) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.cli_shared_pure_chat_banner),
                        style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }
            if (remoteWorkspace) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.cli_error_remote_workspace),
                            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 15.sp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        if (cli != null) {
                            Button(
                                onClick = {
                                    if (onExitCliToOrdinaryChat != null) {
                                        onExitCliToOrdinaryChat()
                                    } else {
                                        onSelectAgent(null)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 28.dp)
                                    .testTag("cli_exit_ordinary_chat"),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(stringResource(R.string.cli_exit_ordinary_chat), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                return@Column
            }
            if (workspaceId == null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.cli_error_no_workspace),
                            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 15.sp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        if (cli != null) {
                            Button(
                                onClick = {
                                    if (conversation.messageNodes.isNotEmpty() && onExitCliToOrdinaryChat != null) {
                                        onExitCliToOrdinaryChat()
                                    } else {
                                        onSelectAgent(null)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier
                                    .heightIn(min = 28.dp)
                                    .testTag("cli_exit_ordinary_chat"),
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(stringResource(R.string.cli_exit_ordinary_chat), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
            if (conversation.messageNodes.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.cli_new_chat_hint),
                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                AgentRow(
                    title = stringResource(R.string.cli_off),
                    subtitle = null,
                    selected = cli == null,
                    onClick = { onSelectAgent(null) },
                    tag = "cli_agent_off",
                )
                agents.forEach { agent ->
                    val status = when {
                        installed == null -> stringResource(R.string.cli_status_checking)
                        agent.executable in installed.orEmpty() -> stringResource(R.string.cli_status_installed)
                        else -> stringResource(R.string.cli_status_missing)
                    }
                    val state = when {
                        live?.agentId != agent.id -> null
                        live.busy -> stringResource(R.string.cli_state_running)
                        else -> stringResource(R.string.cli_state_idle)
                    }
                    AgentRow(
                        title = agent.name,
                        subtitle = listOfNotNull("${agent.executable} · $status", state).joinToString(" · "),
                        selected = cli?.agentId == agent.id,
                        enabled = workspaceId != null,
                        onClick = { onSelectAgent(agent.id) },
                        tag = "cli_agent_${agent.executable}",
                    )
                }
            }

            if (cli != null && selected != null) {
                HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 1.dp))
                if (target == CliInput.Local.STATUS) {
                    val model = catalogSnapshot.resolveModelLabel(cli, runtime, workspaceId)
                    val state = when {
                        live == null -> R.string.cli_state_stopped
                        live.busy -> R.string.cli_state_running
                        else -> R.string.cli_state_idle
                    }
                    val commands = if (runtime.commandsReady) {
                        stringResource(R.string.cli_commands_count, runtime.commands.size)
                    } else stringResource(R.string.cli_commands_waiting)
                    Text(
                        text = listOfNotNull(
                            selected.name, live?.agent?.version?.takeIf(String::isNotBlank), model,
                            runtime.currentModeName, stringResource(state), commands,
                        ).joinToString(" · "),
                        modifier = marker.padding(horizontal = 4.dp).testTag("cli_command_status"),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                CliSectionHeader(stringResource(R.string.cli_permission))
                FlowRow(
                    horizontalArrangement = chipRowH,
                    verticalArrangement = chipRowV,
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.cli_permission_ask),
                        selected = cli.permissionMode == CliPermissionMode.ASK,
                        onClick = { onPermissionMode(CliPermissionMode.ASK) },
                        modifier = Modifier.testTag("cli_permission_ask"),
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.cli_permission_auto),
                        selected = cli.permissionMode == CliPermissionMode.AUTO,
                        onClick = { onPermissionMode(CliPermissionMode.AUTO) },
                        modifier = Modifier.testTag("cli_permission_auto"),
                    )
                }

                if (selected.id == CliAgent.AGY && workspaceId != null && !remoteWorkspace) {
                    val effectiveMode = agyProfileStore.resolveEffectiveMode(
                        cliSession = cli,
                        guardConfig = guardConfig,
                        usesSharedWorkspace = usesSharedWorkspace,
                    )
                    HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 1.dp))
                    CliSectionHeader(stringResource(R.string.cli_agy_profile_mode))
                    FlowRow(
                        horizontalArrangement = chipRowH,
                        verticalArrangement = chipRowV,
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.cli_agy_mode_native),
                            selected = effectiveMode == AgyProfileMode.NATIVE_ALIGNED,
                            onClick = { onProfileMode(AgyProfileMode.NATIVE_ALIGNED) },
                            modifier = Modifier.testTag("cli_agy_mode_native"),
                        )
                        if (!usesSharedWorkspace) {
                            CliChoiceChip(
                                label = stringResource(R.string.cli_agy_mode_workspace),
                                selected = effectiveMode == AgyProfileMode.WORKSPACE_AGENT,
                                enabled = wsMainAgents.isNotEmpty(),
                                onClick = {
                                    onProfileMode(AgyProfileMode.WORKSPACE_AGENT)
                                    if (cli.workspaceAgentName.isNullOrBlank()) {
                                        wsMainAgents.firstOrNull()?.name?.let(onWorkspaceAgent)
                                    }
                                },
                                modifier = Modifier.testTag("cli_agy_mode_workspace"),
                            )
                            CliChoiceChip(
                                label = stringResource(R.string.cli_agy_mode_raw),
                                selected = effectiveMode == AgyProfileMode.RAW_AGY,
                                onClick = { onProfileMode(AgyProfileMode.RAW_AGY) },
                                modifier = Modifier.testTag("cli_agy_mode_raw"),
                            )
                        }
                    }
                    if (effectiveMode == AgyProfileMode.WORKSPACE_AGENT) {
                        if (wsMainAgents.isEmpty()) {
                            Text(
                                stringResource(R.string.cli_agy_workspace_agent_none),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        } else {
                            Text(
                                stringResource(R.string.cli_agy_workspace_agent),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                            FlowRow(
                                horizontalArrangement = chipRowH,
                                verticalArrangement = chipRowV,
                            ) {
                                val selectedWsName = cli.workspaceAgentName ?: wsMainAgents.firstOrNull()?.name
                                wsMainAgents.forEach { desc ->
                                    CliChoiceChip(
                                        label = desc.name,
                                        selected = desc.name.equals(selectedWsName, ignoreCase = true),
                                        onClick = { onWorkspaceAgent(desc.name) },
                                    )
                                }
                            }
                            CliSwitchRow(
                                title = stringResource(R.string.cli_agy_replace_body),
                                subtitle = stringResource(R.string.cli_agy_replace_body_desc),
                                checked = cli.replaceWorkspaceAgentBody,
                                onCheckedChange = onReplaceWorkspaceAgentBody,
                            )
                        }
                    }
                    val statusBadge = when {
                        curlAvailable == false -> stringResource(R.string.cli_agy_guard_status_missing_curl)
                        guardConfig.enabled -> stringResource(R.string.cli_agy_guard_status_enabled, deniedCount)
                        else -> stringResource(R.string.cli_agy_guard_status_disabled)
                    }
                    TextButton(
                        onClick = { showAgyGuardSheet = true },
                        contentPadding = compactBtnPadding,
                        modifier = Modifier
                            .heightIn(min = 24.dp)
                            .testTag("cli_agy_open_guard"),
                    ) {
                        Text(
                            text = "${stringResource(R.string.cli_agy_guard_entry)} · $statusBadge",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                        )
                    }
                }

                HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 1.dp))
                val liveHasChoices = live != null && runtime.hasCatalogChoices
                val cachedCatalog = remember(catalogSnapshot, selected.id, workspaceId, target) {
                    catalogSnapshot.resolve(selected.id, workspaceId)?.takeIf {
                        target == null || target == CliInput.Local.STATUS || it.hostKey == workspaceId
                    }
                }
                val hasCachedChoices = cachedCatalog?.hasChoices == true
                val options = if (liveHasChoices) runtime.configOptions else cachedCatalog?.configOptions.orEmpty()
                val targetOption = options.firstOrNull { option ->
                    when (target) {
                        CliInput.Local.MODEL -> option.category == "model" || option.id == "model"
                        CliInput.Local.MODE -> option.category == "mode" || option.id == "mode"
                        CliInput.Local.EFFORT -> listOf(option.category, option.id).any {
                            it in setOf("thought_level", "effort", "thinking", "reasoning_effort")
                        }
                        else -> false
                    }
                }
                val missingTarget = when {
                    target == null || target == CliInput.Local.STATUS -> false
                    options.isNotEmpty() -> targetOption?.options.isNullOrEmpty()
                    target == CliInput.Local.MODEL -> if (liveHasChoices) runtime.models.isEmpty() else cachedCatalog?.models.isNullOrEmpty()
                    target == CliInput.Local.MODE -> if (liveHasChoices) runtime.modes.isEmpty() else cachedCatalog?.modes.isNullOrEmpty()
                    else -> true
                }
                val canSaveCurrentAsDefault = liveHasChoices ||
                    (hasCachedChoices && (cli.configValues.isNotEmpty() || !cli.modelId.isNullOrBlank() || !cli.modeId.isNullOrBlank()))

                Row(
                    modifier = Modifier.fillMaxWidth().then(if (missingTarget) marker else Modifier),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CliSectionHeader(
                        text = stringResource(R.string.cli_session_settings),
                        modifier = Modifier.weight(1f),
                    )
                    if (canSaveCurrentAsDefault) {
                        TextButton(
                            onClick = {
                                val nextConfigValues = if (liveHasChoices && runtime.configOptions.isNotEmpty()) {
                                    runtime.configOptions.associate { it.id to it.currentValue }.filterValues { it.isNotBlank() }
                                } else {
                                    cli.configValues
                                }
                                val nextModelId = if (liveHasChoices && runtime.configOptions.isEmpty()) {
                                    runtime.currentModelId
                                } else if (cachedCatalog?.configOptions.isNullOrEmpty()) {
                                    cli.modelId
                                } else {
                                    null
                                }
                                val nextModeId = if (liveHasChoices && runtime.configOptions.isEmpty()) {
                                    runtime.currentModeId
                                } else if (cachedCatalog?.configOptions.isNullOrEmpty()) {
                                    cli.modeId
                                } else {
                                    null
                                }
                                onUpdateSettings { latest ->
                                    latest.copy(
                                        cliAgentDefaults = upsertCliAgentDefault(latest.cliAgentDefaults, selected.id) {
                                            it.copy(
                                                modelId = nextModelId,
                                                modeId = nextModeId,
                                                configValues = nextConfigValues,
                                            )
                                        },
                                    )
                                }
                                savedDefaultFeedback = true
                            },
                            contentPadding = compactBtnPadding,
                            modifier = Modifier
                                .heightIn(min = 24.dp)
                                .testTag("cli_save_as_default"),
                        ) {
                            Text(
                                text = stringResource(
                                    if (savedDefaultFeedback) R.string.cli_saved_as_default else R.string.cli_save_as_default,
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                            )
                        }
                    }
                    if ((!liveHasChoices || missingTarget) && workspaceId != null && onProbeCatalog != null) {
                        TextButton(
                            enabled = !probing,
                            onClick = {
                                scope.launch {
                                    probing = true
                                    probeError = null
                                    try {
                                        val probed = onProbeCatalog(selected.id)
                                        if (!probed.hasCatalogChoices) {
                                            probeError = context.getString(R.string.cli_probe_no_options)
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Throwable) {
                                        probeError = e.message?.ifBlank { null } ?: e.toString()
                                    } finally {
                                        probing = false
                                    }
                                }
                            },
                            contentPadding = compactBtnPadding,
                            modifier = Modifier
                                .heightIn(min = 24.dp)
                                .testTag("cli_sheet_probe_options"),
                        ) {
                            if (probing) {
                                CircularProgressIndicator(
                                    modifier = Modifier
                                        .size(11.dp)
                                        .padding(end = 4.dp),
                                    strokeWidth = 1.5.dp,
                                )
                                Text(
                                    text = stringResource(R.string.cli_loading_options),
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                                )
                            } else {
                                Text(
                                    text = stringResource(
                                        if (hasCachedChoices || liveHasChoices) R.string.cli_refresh_options else R.string.cli_load_options,
                                    ),
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                                )
                            }
                        }
                    }
                }

                if (missingTarget && (hasCachedChoices || liveHasChoices)) {
                    Text(
                        text = stringResource(R.string.cli_option_missing, target!!.command),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
                if (!probeError.isNullOrBlank()) {
                    Text(
                        text = probeError.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                if (liveHasChoices) {
                    if (runtime.configOptions.isNotEmpty()) {
                        runtime.configOptions.forEach { option ->
                            Text(
                                text = option.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = (if (option == targetOption && !missingTarget) marker else Modifier).padding(horizontal = 4.dp),
                            )
                            FlowRow(
                                horizontalArrangement = chipRowH,
                                verticalArrangement = chipRowV,
                            ) {
                                option.options.forEach { choice ->
                                    CliChoiceChip(
                                        label = choice.name.ifBlank { choice.id },
                                        selected = option.currentValue == choice.id,
                                        onClick = { onConfigOption(option.id, choice.id) },
                                    )
                                }
                            }
                        }
                    } else {
                        if (runtime.models.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.cli_model),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = (if (target == CliInput.Local.MODEL) marker else Modifier).padding(horizontal = 4.dp),
                            )
                            FlowRow(
                                horizontalArrangement = chipRowH,
                                verticalArrangement = chipRowV,
                            ) {
                                runtime.models.forEach { model ->
                                    CliChoiceChip(
                                        label = model.name.ifBlank { model.id },
                                        selected = runtime.currentModelId == model.id,
                                        onClick = { onModel(model.id) },
                                    )
                                }
                            }
                        }
                        if (runtime.modes.isNotEmpty()) {
                            Text(
                                text = stringResource(R.string.cli_mode),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = (if (target == CliInput.Local.MODE) marker else Modifier).padding(horizontal = 4.dp),
                            )
                            FlowRow(
                                horizontalArrangement = chipRowH,
                                verticalArrangement = chipRowV,
                            ) {
                                runtime.modes.forEach { mode ->
                                    CliChoiceChip(
                                        label = mode.name.ifBlank { mode.id },
                                        selected = runtime.currentModeId == mode.id,
                                        onClick = { onMode(mode.id) },
                                    )
                                }
                            }
                        }
                    }
                } else if (cachedCatalog != null && cachedCatalog.hasChoices) {
                    Text(
                        text = stringResource(R.string.cli_options_cached_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    if (cachedCatalog.configOptions.isNotEmpty()) {
                        cachedCatalog.configOptions.forEach { option ->
                            val selectedValue = when {
                                option.category == "model" && !cli.modelId.isNullOrBlank() -> cli.modelId
                                option.category == "mode" && !cli.modeId.isNullOrBlank() -> cli.modeId
                                else -> cli.configValues[option.id]?.takeIf { it.isNotBlank() } ?: option.currentValue
                            }
                            Text(
                                text = option.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = (if (option == targetOption && !missingTarget) marker else Modifier).padding(horizontal = 4.dp),
                            )
                            FlowRow(
                                horizontalArrangement = chipRowH,
                                verticalArrangement = chipRowV,
                            ) {
                                option.options.forEach { choice ->
                                    CliChoiceChip(
                                        label = choice.name.ifBlank { choice.id },
                                        selected = selectedValue == choice.id,
                                        onClick = { onConfigOption(option.id, choice.id) },
                                    )
                                }
                            }
                        }
                    } else {
                        if (cachedCatalog.models.isNotEmpty()) {
                            val selectedModelId = cli.modelId?.takeIf { it.isNotBlank() } ?: cachedCatalog.defaultModelId
                            Text(
                                text = stringResource(R.string.cli_model),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = (if (target == CliInput.Local.MODEL) marker else Modifier).padding(horizontal = 4.dp),
                            )
                            FlowRow(
                                horizontalArrangement = chipRowH,
                                verticalArrangement = chipRowV,
                            ) {
                                cachedCatalog.models.forEach { model ->
                                    CliChoiceChip(
                                        label = model.name.ifBlank { model.id },
                                        selected = selectedModelId == model.id,
                                        onClick = { onModel(model.id) },
                                    )
                                }
                            }
                        }
                        if (cachedCatalog.modes.isNotEmpty()) {
                            val selectedModeId = cli.modeId?.takeIf { it.isNotBlank() } ?: cachedCatalog.defaultModeId
                            Text(
                                text = stringResource(R.string.cli_mode),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = (if (target == CliInput.Local.MODE) marker else Modifier).padding(horizontal = 4.dp),
                            )
                            FlowRow(
                                horizontalArrangement = chipRowH,
                                verticalArrangement = chipRowV,
                            ) {
                                cachedCatalog.modes.forEach { mode ->
                                    CliChoiceChip(
                                        label = mode.name.ifBlank { mode.id },
                                        selected = selectedModeId == mode.id,
                                        onClick = { onMode(mode.id) },
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text = stringResource(R.string.cli_options_empty_cache_hint),
                        style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 1.dp))
                CliSwitchRow(
                    title = stringResource(R.string.cli_default_for_assistant),
                    subtitle = null,
                    checked = assistant.defaultCliAgentId == cli.agentId,
                    onCheckedChange = onAssistantDefault,
                )
                CliActionRow(
                    title = stringResource(R.string.cli_restart),
                    subtitle = stringResource(R.string.cli_restart_desc),
                    actionLabel = stringResource(R.string.confirm),
                    onAction = onRestart,
                    modifier = Modifier.testTag("cli_restart"),
                )
            }

            HorizontalDivider(color = dividerColor, modifier = Modifier.padding(vertical = 1.dp))
            FlowRow(
                horizontalArrangement = chipRowH,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (workspaceId != null) {
                    val installCommand = selected?.installCommand?.takeIf { selected.executable !in installed.orEmpty() }
                    TextButton(
                        onClick = { onOpenTerminal(installCommand ?: selected?.loginCommand) },
                        contentPadding = compactBtnPadding,
                        modifier = Modifier.heightIn(min = 26.dp),
                    ) {
                        Text(
                            stringResource(R.string.cli_open_terminal),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                        )
                    }
                }
                TextButton(
                    onClick = onOpenCliSettings,
                    contentPadding = compactBtnPadding,
                    modifier = Modifier
                        .heightIn(min = 26.dp)
                        .testTag("cli_manage"),
                ) {
                    Text(
                        stringResource(R.string.cli_manage),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                    )
                }
                if (live != null) {
                    TextButton(
                        onClick = { showLog = !showLog },
                        contentPadding = compactBtnPadding,
                        modifier = Modifier.heightIn(min = 26.dp),
                    ) {
                        Text(
                            stringResource(R.string.cli_stderr),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
                        )
                    }
                }
            }
            if (showLog) {
                SelectionContainer {
                    Text(
                        text = stderrTail()?.takeLast(4_000)?.ifBlank { null } ?: stringResource(R.string.cli_stderr_empty),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, lineHeight = 14.sp),
                        modifier = Modifier
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 4.dp),
                    )
                }
            }
        }
        }
    }

    if (showAgyGuardSheet && workspaceId != null && !remoteWorkspace) {
        val activeFilesScope = if (!usesSharedWorkspace && conversation.workspaceCwdScoped) {
            me.rerere.workspace.WorkspaceFilesScope.normalize(conversation.workspaceCwd)
        } else null
        AgyGuardSheet(
            conversationId = conversation.id,
            workspaceId = workspaceId,
            workspace = workspace,
            assistant = assistant,
            usesSharedWorkspace = usesSharedWorkspace,
            filesScope = activeFilesScope,
            curlAvailable = curlAvailable,
            onDismiss = {
                showAgyGuardSheet = false
                guardRefreshTick++
            },
            onOpenTerminal = { cmd ->
                showAgyGuardSheet = false
                onOpenTerminal(cmd)
            },
            onBuildPreview = onBuildAgyPreview,
            onLoadStepDetail = onLoadAgyTraceDetail,
            onRunSelfTest = onRunAgySelfTest,
        )
    }
}

@Composable
private fun CliSectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, lineHeight = 14.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = 4.dp),
    )
}

@Composable
private fun AgentRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String,
    enabled: Boolean = true,
) {
    val muted = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    val subColor = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else muted
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .testTag(tag)
            .heightIn(min = 28.dp)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            enabled = enabled,
            modifier = Modifier.size(16.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 16.sp),
                color = if (enabled) Color.Unspecified else muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
                    color = subColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun CliSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = 28.dp)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 16.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.scale(0.82f),
        )
    }
}

@Composable
private fun CliActionRow(
    title: String,
    subtitle: String?,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 28.dp)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 16.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TextButton(
            onClick = onAction,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
            modifier = Modifier.heightIn(min = 24.dp),
        ) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, lineHeight = 14.sp),
            )
        }
    }
}
