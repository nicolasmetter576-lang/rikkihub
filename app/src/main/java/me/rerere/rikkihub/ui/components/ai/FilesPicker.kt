package me.rerere.rikkihub.ui.components.ai

import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.finish
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import me.rerere.rikkihub.ui.components.ui.keySurface
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkihub.ui.pages.assistant.detail.PromptEntrySwitches
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutline
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.CardGroupCorner
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.CardGroupDividerThickness
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.cardGroupDividerColor
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.DashboardSquare02
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.CommandLine
import me.rerere.hugeicons.stroke.ComputerArrowUp
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.LockOpen
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Video01
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.utils.formatNumber
import me.rerere.rikkihub.service.contextUsage
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.ai.provider.Model
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.isWorkspaceLocked
import me.rerere.rikkihub.data.model.isWorkspaceSelectionCorrupted
import me.rerere.rikkihub.data.projects.ProjectStore
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ui.ExtensionSelector
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.hooks.WorkspaceSelection
import me.rerere.rikkihub.web.dto.ConversationMetadataPatch
import me.rerere.ai.provider.ModelAbility
import org.koin.compose.koinInject
import java.text.BreakIterator
import kotlin.uuid.Uuid
import me.rerere.hugeicons.stroke.PaintBoard
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import me.rerere.hugeicons.stroke.TextFont
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign

@Composable
internal fun FilesPicker(
    onOpenReading: () -> Unit,
    conversation: Conversation,
    assistant: Assistant,
    chatModel: Model?,
    onUseSavedWindow: (Model) -> Unit,
    mcpManager: McpManager,
    onOpenCompressDialog: () -> Unit,
    onUpdateAssistant: (Assistant) -> Unit,
    onChangeWorkspaces: (List<Uuid>) -> Unit,
    onToggleWorkspaceLock: () -> Unit,
    onChangeDirectory: (ConversationMetadataPatch) -> Unit,
    onDismiss: () -> Unit,
    onTakePic: () -> Unit,
    onPickVideo: () -> Unit,
    onPickAudio: () -> Unit,
    onSketch: () -> Unit,
    onStartVoiceMode: (() -> Unit)? = null,
    onToggleCacheKeepAlive: (Boolean) -> Unit = {},
    onToggleQubagu: (Boolean) -> Unit = {},
    onOpenContextBreakdown: (() -> Unit)? = null,
    onOpenContextRecords: (() -> Unit)? = null,
    onClearContext: (() -> Unit)? = null,
    canClearContext: Boolean = false,
    showContextControls: Boolean = true,
    contextConversation: Conversation = conversation,
    meter: ContextMeter,
    isStewardView: Boolean = false,
    onOpenBoard: (() -> Unit)? = null,
    onSendMaterial: (() -> Unit)? = null,
    onSendDraftToWeb: (() -> Unit)? = null,
    boardLoaded: Boolean = true,
    hasBoard: Boolean = false,
) {
    val settings = LocalSettings.current
    val provider = chatModel?.findProvider(providers = settings.providers)
    val codexAudio = if (provider is ProviderSetting.Codex) {
        koinInject<me.rerere.rikkihub.data.codex.CodexAccountRepository>().accounts.collectAsStateWithLifecycle().value
            .any { account -> account.enabled && account.models.any { it.slug == chatModel.modelId && it.audio } }
    } else false
    val navController = LocalNavController.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaces by workspaceRepository.listFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    var showTavernSheet by rememberSaveable { mutableStateOf(false) }
    var showScripts by rememberSaveable { mutableStateOf(false) }
    var showReasoningPicker by rememberSaveable { mutableStateOf(false) }
    val toaster = LocalToaster.current
    val noQubaguRules = stringResource(R.string.qubagu_no_rules)
    val isCliSession = conversation.cliSession != null
    val pendingWorkspace = WorkspaceSelection.pendingFor(conversation)
    val effectiveWorkspaceIds = remember(pendingWorkspace?.workspaceIds, conversation.workspaceSelection, conversation.assistantId, settings.assistants) {
        pendingWorkspace?.workspaceIds ?: conversation.effectiveWorkspaceIds(settings)
    }
    val effectiveLocked = pendingWorkspace?.locked ?: conversation.isWorkspaceLocked
    val effectiveCorrupted = pendingWorkspace == null && conversation.isWorkspaceSelectionCorrupted
    val effectivePrimaryId = effectiveWorkspaceIds.firstOrNull()
    val boundWorkspace = remember(workspaces, effectivePrimaryId) {
        effectivePrimaryId?.let { id -> workspaces.find { it.id == id.toString() } }
    }
    val face = LocalFinishes.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (showContextControls && onOpenContextBreakdown != null) {
            val estimate by produceState<Int?>(null, meter, contextConversation.messageNodes) {
                if (meter.used == null && !isStewardView) {
                    value = withContext(Dispatchers.Default) { contextConversation.contextUsage().tokens }
                }
            }
            val displayed = if (meter.used == null && estimate != null) meter.copy(used = estimate, estimated = true) else meter
            var showActions by remember { mutableStateOf(false) }
            if (showActions) {
                Surface(
                    shape = RoundedCornerShape(CardGroupCorner),
                    color = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)
                        .amoledOutline(MaterialTheme.shapes.medium),
                ) {
                    BoxWithConstraints {
                        val actions = buildList {
                            add(AttachmentAction(HugeIcons.Package01, R.string.chat_page_compress_context,
                                onOpenCompressDialog, testTag = "menu_compress_context"))
                            if (onOpenContextRecords != null) {
                                add(AttachmentAction(HugeIcons.TransactionHistory, R.string.chat_page_context_records,
                                    onOpenContextRecords, testTag = "menu_context_records"))
                            }
                            add(AttachmentAction(HugeIcons.ChartColumn, R.string.chat_page_context_usage_breakdown,
                                onOpenContextBreakdown, testTag = "menu_context_breakdown"))
                            if (onClearContext != null) {
                                add(AttachmentAction(HugeIcons.Clean, R.string.chat_page_context_clear,
                                    onClearContext, enabled = canClearContext, testTag = "menu_clear_context"))
                            }
                        }
                        val density = LocalDensity.current
                        val textWidthPx = ((constraints.maxWidth - with(density) { 36.dp.roundToPx() }) / actions.size -
                            with(density) { AttachmentTilePadding.roundToPx() } * 2).coerceAtLeast(0)
                        val labels = rememberTileLabels(actions, textWidthPx)
                        Row(
                            modifier = Modifier.height(IntrinsicSize.Min),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            actions.forEachIndexed { index, action ->
                                AttachmentTile(
                                    action = action,
                                    label = labels[index],
                                    labelLines = labels.maxOf { it.lines },
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                    onClick = {
                                        showActions = false
                                        action.onClick()
                                    },
                                )
                            }
                            IconButton(onClick = { showActions = false }, modifier = Modifier.size(36.dp)) {
                                Icon(HugeIcons.Cancel01, stringResource(R.string.cancel), Modifier.size(18.dp))
                            }
                        }
                    }
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(CardGroupCorner),
                    color = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .finish(face.group, MaterialTheme.shapes.medium, rim = face.rim, light = face.light)
                        .amoledOutline(RoundedCornerShape(CardGroupCorner))
                        .clickable { showActions = true }
                        .testTag("files_picker_context_breakdown"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.ChartColumn,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.chat_page_context_breakdown_pill, displayed.usageText()),
                                    style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                                Text(stringResource(R.string.chat_page_context_menu), style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary)
                            }
                            ContextScale(displayed)
                            Text(displayed.thresholdText(), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (!isStewardView && chatModel != null && chatModel.codexManualContext == null &&
                                displayed.window != chatModel.contextLength &&
                                provider is ProviderSetting.Codex
                            ) {
                                TextButton(onClick = { onUseSavedWindow(chatModel) }) {
                                    Text(stringResource(R.string.codex_use_window, chatModel.contextLength.formatNumber()))
                                }
                            }
                        }
                    }
                }
            }
        }
        val projects by koinInject<ProjectStore>().state.collectAsStateWithLifecycle()
        val chatId = conversation.id.toString()
        val task = projects.member(chatId)?.let { projects.task(it.taskId) }
        val loading = stringResource(R.string.board_reading)
        val boardAction = onOpenBoard?.let { open ->
            AttachmentAction(
                icon = HugeIcons.DashboardSquare02,
                label = R.string.board_default_name,
                onClick = { if (boardLoaded) open() else toaster.show(loading) },
                actionLabel = if (hasBoard) R.string.board_settings else R.string.board_create_conversation,
                testTag = "chat_more_board",
            )
        }
        val projectAction = AttachmentAction(
            HugeIcons.CheckList, if (task == null) R.string.hub_join else R.string.wp_view_task,
            {
                onDismiss()
                navController.navigate(if (task == null) Screen.Work("projects", target = "join", extra = chatId)
                    else Screen.Work("projects", target = "task", id = task.id))
            }, testTag = "chat_more_join_task", taskName = task?.name, wrapsEarly = true,
        )
        AttachmentGrid(
            actions = buildList {
                if (isStewardView) {
                    add(projectAction)
                    onSendMaterial?.let {
                        add(AttachmentAction(HugeIcons.File02, R.string.collab_material, it, testTag = "chat_more_material"))
                    }
                    boardAction?.let { add(it) }
                } else {
                    add(AttachmentAction(HugeIcons.Camera01, R.string.take_picture, onTakePic))
                    add(AttachmentAction(HugeIcons.PaintBoard, R.string.sketch, onSketch))
                    val isFreehandAgy = conversation.cliSession?.isFreehandAgy == true
                    val cliWorkspaceFiles = isCliSession && boundWorkspace != null && boundWorkspace.filesReady &&
                        (isFreehandAgy || (!boundWorkspace.remoteEnabled && boundWorkspace.exposeUpload))
                    val showVideoPicker = if (isCliSession) cliWorkspaceFiles else provider is ProviderSetting.Google
                    val showAudioPicker = if (isCliSession) {
                        conversation.cliSession?.agentId == CliAgent.AGY || cliWorkspaceFiles
                    } else {
                        codexAudio || provider is ProviderSetting.Google
                    }
                    if (showVideoPicker) {
                        add(AttachmentAction(HugeIcons.Video01, R.string.video, onPickVideo))
                    }
                    if (showAudioPicker) {
                        add(AttachmentAction(HugeIcons.MusicNote03, R.string.audio, onPickAudio))
                    }
                    if (chatModel?.abilities?.contains(ModelAbility.REASONING) == true && !isCliSession) {
                        add(AttachmentAction(
                            HugeIcons.Idea01, R.string.setting_provider_page_reasoning,
                            { showReasoningPicker = true }, testTag = "chat_more_reasoning",
                        ))
                    }
                    onSendMaterial?.let {
                        add(AttachmentAction(HugeIcons.File02, R.string.collab_material, it, testTag = "chat_more_material"))
                    }
                    boardAction?.let { add(it) }
                    onSendDraftToWeb?.let {
                        add(AttachmentAction(HugeIcons.ComputerArrowUp, R.string.draft_handoff_send, it,
                            testTag = "chat_more_draft_to_web", wrapsEarly = true))
                    }
                    if (!isCliSession) {
                        add(AttachmentAction(
                            icon = HugeIcons.Fire,
                            label = R.string.setting_page_cache_keep_alive,
                            onClick = { onToggleCacheKeepAlive(!settings.cacheKeepAliveConfig.enabled) },
                            onLongClick = {
                                onDismiss()
                                navController.navigate(Screen.SettingCacheKeepAlive)
                            },
                            longClickLabel = R.string.setting_cache_keep_alive_title,
                            checked = settings.cacheKeepAliveConfig.enabled,
                            testTag = "chat_more_cache_keep_alive",
                        ))
                    }
                    // 去八股：点按开关（全局），长按进去八股设置
                    add(AttachmentAction(
                        icon = HugeIcons.Clean,
                        label = R.string.qubagu_title,
                        onClick = {
                            val enabling = !settings.qubagu.enabled
                            onToggleQubagu(enabling)
                            if (enabling && !settings.qubagu.hasWork) toaster.show(noQubaguRules)
                        },
                        onLongClick = {
                            onDismiss()
                            navController.navigate(Screen.SettingQubagu)
                        },
                        longClickLabel = R.string.qubagu_title,
                        checked = settings.qubagu.enabled,
                        testTag = "chat_more_qubagu",
                    ))
                    onStartVoiceMode?.let { start ->
                        add(AttachmentAction(HugeIcons.Voice, R.string.chat_page_voice_title, start))
                    }
                    // 作者注释与变量：会话级的酒馆设置
                    add(AttachmentAction(HugeIcons.PencilEdit01, R.string.tavern_sheet_title, { showTavernSheet = true }))
                }
                add(AttachmentAction(HugeIcons.TextFont, R.string.reading_appearance, onOpenReading,
                    testTag = "chat_more_reading", wrapsEarly = true))
                if (!isStewardView) add(projectAction)
                if (assistant.tavernMode && !isStewardView) {
                    add(AttachmentAction(HugeIcons.Codesandbox, R.string.tavern_scripts, { showScripts = true }))
                }
            }
        )

        if (showReasoningPicker) {
            ReasoningPicker(
                reasoningLevel = assistant.reasoningLevel,
                onDismissRequest = { showReasoningPicker = false },
                onUpdateReasoningLevel = { onUpdateAssistant(assistant.copy(reasoningLevel = it)) },
            )
        }

        if (showScripts) TavernScriptSheet(assistant, { showScripts = false }, conversation.id)
        if (showTavernSheet) {
            ConversationTavernSheet(conversation = conversation, settings = settings, onDismiss = { showTavernSheet = false })
        }

        val showWorkspaceRow = !isStewardView && (workspaces.isNotEmpty() || effectiveLocked)
        val showCwdRow = !isStewardView && boundWorkspace != null && boundWorkspace.filesReady &&
            pendingWorkspace == null && !effectiveCorrupted
        val showMcpRow = !isStewardView && settings.mcpServers.isNotEmpty()
        if (showWorkspaceRow || showCwdRow || showMcpRow) {
            val groupShape = RoundedCornerShape(CardGroupCorner)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .finish(face.group, groupShape, rim = face.rim, light = face.light)
                    .amoledOutline(groupShape),
            ) {
                var hasPreviousRow = false
                if (showWorkspaceRow) {
                    WorkspacePickerListItem(
                        conversationId = conversation.id,
                        effectiveWorkspaceIds = effectiveWorkspaceIds,
                        locked = effectiveLocked,
                        corrupted = effectiveCorrupted,
                        pending = pendingWorkspace,
                        workspaces = workspaces,
                        onChangeWorkspaces = onChangeWorkspaces,
                        onToggleWorkspaceLock = onToggleWorkspaceLock,
                        onOpenTerminal = { id ->
                            onDismiss()
                            navController.navigate(Screen.WorkspaceTerminal(id))
                        },
                        onNavigateToDetail = { id ->
                            onDismiss()
                            navController.navigate(Screen.WorkspaceDetail(id))
                        },
                        onNavigateToManage = {
                            onDismiss()
                            navController.navigate(Screen.Workspaces)
                        },
                    )
                    hasPreviousRow = true
                }
                if (showCwdRow) {
                    if (hasPreviousRow) CardGroupDivider()
                    var showCwdSheet by remember { mutableStateOf(false) }
                    // 工作目录 + 「仅此目录」开关并排：开且选了子目录时模型只看得到该目录。
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 42.dp)
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = { showCwdSheet = true },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 32.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Folder01,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = conversation.workspaceCwd ?: "/workspace",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text(
                                text = stringResource(R.string.workspace_cwd_scoped),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (conversation.workspaceCwd != null) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Spacer(Modifier.width(6.dp))
                            Switch(
                                checked = conversation.workspaceCwdScoped,
                                onCheckedChange = { checked ->
                                    onChangeDirectory(ConversationMetadataPatch(workspaceCwdScoped = checked))
                                },
                                modifier = Modifier.scale(0.86f),
                            )
                        }
                    }
                    if (showCwdSheet) {
                        val original = remember { boundWorkspace.id to conversation.workspaceCwd }
                        val applyDirectory = remember { onChangeDirectory }
                        WorkspaceCwdPickerSheet(
                            workspaceId = original.first,
                            currentCwd = original.second,
                            onSelectCwd = { newCwd ->
                                applyDirectory(ConversationMetadataPatch(patchedWorkspaceCwd = true, workspaceCwd = newCwd))
                            },
                            onDismiss = { showCwdSheet = false },
                        )
                    }
                    hasPreviousRow = true
                }
                if (showMcpRow) {
                    if (hasPreviousRow) CardGroupDivider()
                    McpPickerListItem(
                        assistant = assistant,
                        servers = settings.mcpServers,
                        mcpManager = mcpManager,
                        containerColor = Color.Transparent,
                        shape = RectangleShape,
                        onUpdateAssistant = onUpdateAssistant,
                    )
                }
            }
            if (showMcpRow && isCliSession) {
                Text(
                    text = stringResource(R.string.cli_mcp_http_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun WorkspacePickerListItem(
    conversationId: Uuid,
    effectiveWorkspaceIds: List<Uuid>,
    locked: Boolean,
    corrupted: Boolean,
    pending: WorkspaceSelection?,
    workspaces: List<WorkspaceEntity>,
    onChangeWorkspaces: (List<Uuid>) -> Unit,
    onToggleWorkspaceLock: () -> Unit,
    onOpenTerminal: (String) -> Unit,
    onNavigateToDetail: (String) -> Unit,
    onNavigateToManage: () -> Unit,
) {
    var showSheet by remember { mutableStateOf(false) }
    val primaryId = effectiveWorkspaceIds.firstOrNull()
    val boundWorkspace = remember(workspaces, primaryId) {
        primaryId?.let { id -> workspaces.find { it.id == id.toString() } }
    }
    val extraCount = (effectiveWorkspaceIds.size - 1).coerceAtLeast(0)
    val failure = WorkspaceSelection.failureForConversation(conversationId)

    val summaryText = when {
        pending != null -> {
            val primaryName = pending.workspaceId?.let { id ->
                workspaces.firstOrNull { it.id == id.toString() }?.name
            }
            if (primaryName == null) {
                stringResource(R.string.workspace_binding_updating)
            } else {
                val extra = (pending.workspaceIds.size - 1).coerceAtLeast(0)
                val targetLabel = if (extra > 0) {
                    stringResource(R.string.workspace_bound_more, primaryName, extra)
                } else primaryName
                stringResource(R.string.workspace_binding_progress, targetLabel)
            }
        }
        corrupted -> stringResource(R.string.workspace_lock_corrupted)
        effectiveWorkspaceIds.isEmpty() -> stringResource(
            if (locked) R.string.workspace_chat_unbound else R.string.assistant_page_workspace_unbound
        )
        else -> {
            val primaryName = boundWorkspace?.name ?: stringResource(R.string.workspace_binding_updating)
            val base = if (extraCount > 0) {
                stringResource(R.string.workspace_bound_more, primaryName, extraCount)
            } else primaryName
            if (locked) "$base · ${stringResource(R.string.workspace_locked_badge)}" else base
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        CompactListItem(
            leadingContent = {
                Icon(
                    imageVector = HugeIcons.Codesandbox,
                    contentDescription = stringResource(R.string.assistant_page_workspace),
                    modifier = Modifier.size(20.dp),
                )
            },
            headlineContent = {
                Text(stringResource(R.string.assistant_page_workspace))
            },
            supportingContent = {
                Text(
                    text = summaryText,
                    color = if (corrupted) MaterialTheme.colorScheme.error else Color.Unspecified,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (boundWorkspace != null) {
                        if (!boundWorkspace.isSandbox) {
                            IconButton(
                                onClick = {
                                    if (boundWorkspace.shellReady) onOpenTerminal(boundWorkspace.id)
                                    else onNavigateToDetail(boundWorkspace.id)
                                },
                                modifier = Modifier
                                    .size(34.dp)
                                    .testTag("files_picker_workspace_terminal"),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.CommandLine,
                                    contentDescription = stringResource(R.string.workspace_terminal),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        IconButton(
                            onClick = { onNavigateToDetail(boundWorkspace.id) },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Settings02,
                                contentDescription = stringResource(R.string.workspace_detail),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    // Fixed rightmost lock button: always reachable at a constant coordinate, even when unbound.
                    IconButton(
                        onClick = onToggleWorkspaceLock,
                        modifier = Modifier
                            .size(34.dp)
                            .testTag("files_picker_workspace_lock"),
                    ) {
                        Icon(
                            imageVector = if (locked) HugeIcons.Lock else HugeIcons.LockOpen,
                            contentDescription = stringResource(
                                if (locked) R.string.workspace_unlock_follow_assistant
                                else R.string.workspace_lock_this_chat
                            ),
                            tint = if (locked) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            },
            colors = ListItemDefaults.colors(
                containerColor = Color.Transparent,
            ),
            modifier = Modifier.clickable { showSheet = true },
        )

        if (failure != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = failure.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = failure.retry,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.testTag("files_picker_workspace_retry"),
                ) {
                    Text(
                        text = stringResource(R.string.workspace_editor_retry),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }

    if (showSheet) {
        WorkspaceSelectSheet(
            selectedWorkspaceIds = effectiveWorkspaceIds,
            workspaces = workspaces,
            onChangeWorkspaces = onChangeWorkspaces,
            onManage = {
                showSheet = false
                onNavigateToManage()
            },
            onDismiss = { showSheet = false },
            scopeHint = stringResource(
                if (locked) R.string.workspace_select_scope_locked
                else R.string.workspace_select_scope_unlocked
            ),
            corruptedNotice = if (corrupted) stringResource(R.string.workspace_lock_corrupted) else null,
        )
    }
}

@Composable
internal fun InjectionQuickConfigSheet(
    conversation: Conversation,
    assistant: Assistant,
    settings: Settings,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    scopeLabel: String?,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    val navController = LocalNavController.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.75f)
                .padding(horizontal = 16.dp),
        ) {
            scopeLabel?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
            ExtensionSelector(
                assistant = assistant,
                settings = settings,
                onUpdate = onUpdateAssistant,
                conversation = conversation,
                onUpdateConversation = onUpdateConversation,
                modifier = Modifier.weight(1f),
                onNavigateToPrompts = { tab ->
                    onDismiss()
                    navController.navigate(Screen.Prompts(tab = tab))
                },
                onNavigateToSkills = {
                    onDismiss()
                    navController.navigate(Screen.Skills)
                })

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
internal fun AssistantSwitchSheet(
    assistant: Assistant,
    isCliSession: Boolean,
    onUpdateAssistant: (Assistant) -> Unit,
    onDismiss: () -> Unit,
) {
    val navController = LocalNavController.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.75f)
                .verticalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.assistant_page_tab_prompt),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        onDismiss()
                        navController.navigate(Screen.AssistantPrompt(assistant.id.toString()))
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        HugeIcons.Settings03,
                        contentDescription = stringResource(R.string.chat_more_open_assistant_settings),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            if (isCliSession) {
                Text(
                    text = stringResource(R.string.cli_prompt_entries_scope_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            PromptEntrySwitches(
                assistant = assistant,
                onUpdate = onUpdateAssistant,
                isCliSession = isCliSession,
            )
        }
    }
}

internal class AttachmentAction(
    val icon: ImageVector,
    @StringRes val label: Int,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null,
    @StringRes val longClickLabel: Int? = null,
    // 不为空时是开关方块，开着时高亮
    val checked: Boolean? = null,
    val enabled: Boolean = true,
    val testTag: String? = null,
    val taskName: String? = null,
    @StringRes val actionLabel: Int? = null,
    // 名称较长，宁可分两行也不缩小字号
    val wrapsEarly: Boolean = false,
)

private const val ATTACHMENT_GRID_COLUMNS = 5
private val AttachmentTilePadding = 4.dp

private class TileLabel(val text: String, val style: TextStyle, val lines: Int)

/** 先缩小字号争取排成一行，仍放不下才用两行，尽量不把单词从中间拆开。 */
@Composable
private fun rememberTileLabels(actions: List<AttachmentAction>, maxTextWidthPx: Int): List<TileLabel> {
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val density = LocalDensity.current
    val locale = LocalConfiguration.current.locales[0]
    val base = MaterialTheme.typography.labelMedium.copy(
        letterSpacing = 0.04.em,
        textAlign = TextAlign.Center,
        lineBreak = LineBreak.Heading,
        localeList = LocaleList(locale.toLanguageTag()),
    )
    val texts = actions.map { action ->
        when {
            action.actionLabel != null -> stringResource(action.label) + "\u00A0›"
            action.taskName != null -> stringResource(action.label, action.taskName)
            else -> stringResource(action.label)
        }
    }
    val wrapsEarly = actions.map { it.wrapsEarly }
    return remember(measurer, density, locale, base, texts, wrapsEarly, maxTextWidthPx) {
        val width = maxTextWidthPx.coerceAtLeast(0)
        val floor = with(density) { 9.dp.toSp() }.value
        val sizes = generateSequence(12f) { it - .25f }.takeWhile { it >= minOf(floor, 9.5f) }.toList()
        val breaks = BreakIterator.getLineInstance(locale)
        fun TextStyle.atSize(size: Float) = copy(fontSize = size.sp, lineHeight = (size * 1.25f).sp)
        texts.mapIndexed { index, text ->
            breaks.setText(text)
            fun fits(size: Float, lines: Int, style: TextStyle = base): Int? {
                val layout = measurer.measure(text, style.atSize(size), constraints = Constraints(maxWidth = width))
                val clean = style.hyphens == Hyphens.Auto ||
                    (0 until layout.lineCount - 1).all { breaks.isBoundary(layout.getLineEnd(it)) }
                return layout.lineCount.takeIf { it <= lines && clean }
            }
            val oneLineFloor = if (wrapsEarly[index]) 12f else 9.5f
            val single = sizes.firstOrNull { it >= oneLineFloor && fits(it, 1) != null }
            if (single != null) {
                TileLabel(text, base.atSize(single), lines = 1)
            } else {
                val whole = sizes.firstNotNullOfOrNull { size -> fits(size, 2)?.let { size to it } }
                if (whole != null) {
                    TileLabel(text, base.atSize(whole.first), lines = whole.second)
                } else {
                    val hyphenated = base.copy(hyphens = Hyphens.Auto)
                    val fitted = sizes.firstNotNullOfOrNull { size -> fits(size, 2, hyphenated)?.let { size to it } }
                    TileLabel(text, hyphenated.atSize(fitted?.first ?: sizes.last()), lines = fitted?.second ?: 2)
                }
            }
        }
    }
}

/** 「+」面板顶部的快捷宫格：每行五个等宽，和主设置页一样整张分组卡片加细线分隔。 */
@Composable
internal fun AttachmentGrid(
    actions: List<AttachmentAction>,
    modifier: Modifier = Modifier,
) {
    val shape = MaterialTheme.shapes.medium
    val face = LocalFinishes.current
    val dividerColor = cardGroupDividerColor()
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .finish(face.group, shape, rim = face.rim, light = face.light)
            .amoledOutline(shape),
    ) {
        val density = LocalDensity.current
        val dividerPx = with(density) { CardGroupDividerThickness.roundToPx() }
        val paddingPx = with(density) { AttachmentTilePadding.roundToPx() }
        val textWidthPx = ((constraints.maxWidth - dividerPx * (ATTACHMENT_GRID_COLUMNS - 1)) / ATTACHMENT_GRID_COLUMNS -
            paddingPx * 2).coerceAtLeast(0)
        val labels = rememberTileLabels(actions, textWidthPx).chunked(ATTACHMENT_GRID_COLUMNS)
        val rows = actions.chunked(ATTACHMENT_GRID_COLUMNS)
        Column {
            rows.forEachIndexed { rowIndex, row ->
                if (rowIndex > 0) CardGroupDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    for (col in 0 until ATTACHMENT_GRID_COLUMNS) {
                        if (col > 0) {
                            if (col < row.size) {
                                VerticalDivider(
                                    modifier = Modifier.padding(vertical = 8.dp),
                                    thickness = CardGroupDividerThickness,
                                    color = dividerColor,
                                )
                            } else {
                                Spacer(Modifier.width(CardGroupDividerThickness))
                            }
                        }
                        val action = row.getOrNull(col)
                        if (action != null) {
                            AttachmentTile(
                                action = action,
                                label = labels[rowIndex][col],
                                // 同一行共用行数，图标才能对齐
                                labelLines = labels[rowIndex].maxOf { it.lines },
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentTile(
    action: AttachmentAction,
    label: TileLabel,
    labelLines: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = action.onClick,
) {
    val strong = LocalAmoledStrong.current
    val face = LocalFinishes.current
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val checked = action.checked == true
    val colorScheme = MaterialTheme.colorScheme
    // 强劲模式底色保持纯黑，用主色图标文字和极轻底色表示「开着」
    val containerColor by animateColorAsState(
        when {
            checked && strong -> colorScheme.primary.copy(alpha = 0.12f)
            checked -> colorScheme.primaryContainer
            else -> Color.Transparent
        }
    )
    val contentColor by animateColorAsState(
        when {
            !action.enabled -> colorScheme.onSurface.copy(alpha = 0.38f)
            checked && strong -> colorScheme.primary
            checked && face.control != null -> face.actionInk
            checked -> colorScheme.onPrimaryContainer
            else -> colorScheme.onSurface
        }
    )
    val longClickLabel = action.longClickLabel?.let { stringResource(it) }
    Box(
        modifier = modifier
            .heightIn(min = 64.dp)
            .then(
                if (face.control == null || strong) Modifier.background(containerColor)
                else Modifier.keySurface(
                    if (checked) face.action else colorScheme.surfaceContainerHigh, RectangleShape,
                    pressed || checked, surface = face.control.takeUnless { checked },
                )
            )
            .then(if (action.testTag != null) Modifier.testTag(action.testTag) else Modifier)
            .combinedClickable(
                interactionSource = press,
                indication = LocalIndication.current,
                enabled = action.enabled,
                onClick = onClick,
                onLongClick = action.onLongClick,
                onLongClickLabel = longClickLabel,
                onClickLabel = action.actionLabel?.let { stringResource(it) },
                role = if (action.checked != null) Role.Switch else Role.Button,
            )
            .then(if (action.checked != null) Modifier.semantics { selected = checked } else Modifier)
            .padding(horizontal = AttachmentTilePadding, vertical = 10.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            val glyph = if (action.label == R.string.wp_view_task || action.label == R.string.hub_join)
                Glyphs.Work else Glyphs.moreByLabel[action.label]
            if (glyph != null) GlyphIcon(glyph, null, tint = contentColor, size = 24.dp)
            else Icon(action.icon, null, Modifier.size(24.dp), contentColor)
            Text(
                text = label.text,
                color = contentColor,
                style = label.style,
                minLines = labelLines,
                maxLines = labelLines,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun AttachmentGridPreview() {
    AttachmentGrid(
        actions = listOf(
            AttachmentAction(HugeIcons.Camera01, R.string.take_picture, {}),
            AttachmentAction(HugeIcons.PaintBoard, R.string.sketch, {}),
            AttachmentAction(HugeIcons.DashboardSquare02, R.string.board_default_name, {}, checked = true),
            AttachmentAction(HugeIcons.Voice, R.string.chat_page_voice_title, {}),
        ),
        modifier = Modifier.padding(16.dp),
    )
}
