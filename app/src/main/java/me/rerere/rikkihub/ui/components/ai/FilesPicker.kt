package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkihub.ui.pages.assistant.detail.PromptEntrySwitches
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.stroke.AiSearch02
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutline
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.CardGroupCorner
import me.rerere.rikkihub.ui.components.ui.CardGroupDivider
import me.rerere.rikkihub.ui.components.ui.CardGroupDividerThickness
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.cardGroupDividerColor
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.clip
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
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Bot
import me.rerere.hugeicons.stroke.DashboardSquare02
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Fire
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Video01
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.service.contextUsage
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.utils.formatNumber
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getCurrentChatModel
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ui.ExtensionSelector
import me.rerere.rikkihub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkihub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkihub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.hooks.ChatInputState
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.ai.provider.ModelAbility
import org.koin.compose.koinInject
import kotlin.uuid.Uuid
import me.rerere.hugeicons.stroke.PaintBoard
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkihub.ui.components.ui.CompactListItem
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import androidx.compose.material3.DropdownMenuItem

@Composable
internal fun FilesPicker(
    conversation: Conversation,
    assistant: Assistant,
    state: ChatInputState,
    mcpManager: McpManager,
    onOpenCompressDialog: () -> Unit,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onShowInjectionSheetChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onTakePic: () -> Unit,
    onPickImage: () -> Unit,
    onPickVideo: () -> Unit,
    onPickAudio: () -> Unit,
    onSketch: () -> Unit,
    onOpenNotes: () -> Unit,
    onStartVoiceMode: (() -> Unit)? = null,
    onToggleCacheKeepAlive: (Boolean) -> Unit = {},
    onToggleQubagu: (Boolean) -> Unit = {},
    onToggleSearch: (() -> Unit)? = null,
    onOpenSearch: (() -> Unit)? = null,
    onOpenContextBreakdown: (() -> Unit)? = null,
    onOpenContextRecords: (() -> Unit)? = null,
    onClearContext: (() -> Unit)? = null,
    canClearContext: Boolean = false,
    showContextControls: Boolean = conversation.cliSession == null,
    contextConversation: Conversation = conversation,
    meter: ContextMeter,
    isStewardView: Boolean = false,
    onOpenBoard: (() -> Unit)? = null,
    onOpenCollaboration: (() -> Unit)? = null,
    onSendMaterial: (() -> Unit)? = null,
    boardLoaded: Boolean = true,
    hasBoard: Boolean = false,
) {
    val settings = LocalSettings.current
    val chatModel = settings.getCurrentChatModel()
    val provider = chatModel?.findProvider(providers = settings.providers)
    val navController = LocalNavController.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaces by workspaceRepository.listFlow().collectAsStateWithLifecycle(initialValue = emptyList())
    var showTavernSheet by rememberSaveable { mutableStateOf(false) }
    var showReasoningPicker by rememberSaveable { mutableStateOf(false) }
    var showPromptSheet by rememberSaveable { mutableStateOf(false) }
    val toaster = LocalToaster.current
    val noQubaguRules = stringResource(R.string.qubagu_no_rules)
    val isCliSession = conversation.cliSession != null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 上传文件在输入栏工具条上已有按钮，这里不再重复
        val searchMode = currentSearchMode(assistant.enableWebSearch, chatModel)
        val contextUsage = meter.used?.let { used -> meter.window?.takeIf { it > 0 }?.let { used.toFloat() / it } }
        if (showContextControls && onOpenContextBreakdown != null) {
            val estimate by produceState<Int?>(null, meter, contextConversation.messageNodes) {
                if (meter.used == null && contextConversation.cliSession == null && !isStewardView) {
                    value = withContext(Dispatchers.Default) { contextConversation.contextUsage().tokens }
                }
            }
            val displayed = if (meter.used == null && estimate != null) meter.copy(used = estimate, estimated = true) else meter
            var showContextActionsMenu by remember { mutableStateOf(false) }
            Box(modifier = Modifier.fillMaxWidth()) {
                Surface(
                    shape = RoundedCornerShape(CardGroupCorner),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(CardGroupCorner))
                        .amoledOutline(RoundedCornerShape(CardGroupCorner))
                        .clickable { showContextActionsMenu = true }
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
                        }
                    }
                }
                DropdownMenu(
                    expanded = showContextActionsMenu,
                    onDismissRequest = { showContextActionsMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_compress_context)) },
                        leadingIcon = { Icon(HugeIcons.Package01, null, modifier = Modifier.size(18.dp)) },
                        onClick = {
                            showContextActionsMenu = false
                            onOpenCompressDialog()
                        },
                        modifier = Modifier.testTag("menu_compress_context"),
                    )
                    if (onOpenContextRecords != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_context_records)) },
                            leadingIcon = { Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                showContextActionsMenu = false
                                onOpenContextRecords()
                            },
                            modifier = Modifier.testTag("menu_context_records"),
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_context_usage_breakdown)) },
                        leadingIcon = { Icon(HugeIcons.ChartColumn, null, modifier = Modifier.size(18.dp)) },
                        onClick = {
                            showContextActionsMenu = false
                            onOpenContextBreakdown()
                        },
                        modifier = Modifier.testTag("menu_context_breakdown"),
                    )
                    if (onClearContext != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_context_clear)) },
                            leadingIcon = { Icon(HugeIcons.Clean, null, modifier = Modifier.size(18.dp)) },
                            enabled = canClearContext,
                            onClick = {
                                showContextActionsMenu = false
                                onClearContext()
                            },
                            modifier = Modifier.testTag("menu_clear_context"),
                        )
                    }
                }
            }
        }
        AttachmentGrid(
            actions = buildList {
                if (isStewardView) {
                    if (showContextControls) {
                        add(AttachmentAction(
                            icon = HugeIcons.Package01,
                            label = R.string.chat_page_compress_context,
                            onClick = onOpenCompressDialog,
                            onLongClick = onOpenContextBreakdown,
                            longClickLabel = R.string.chat_page_context_usage_breakdown,
                            progress = contextUsage,
                            testTag = "chat_more_compress",
                        ))
                    }
                    onOpenCollaboration?.let {
                        add(AttachmentAction(HugeIcons.Bot, R.string.collab_title, it, testTag = "chat_more_collaboration"))
                    }
                    onSendMaterial?.let {
                        add(AttachmentAction(HugeIcons.File02, R.string.collab_material, it, testTag = "chat_more_material"))
                    }
                    if (onOpenBoard != null && boardLoaded) {
                        add(AttachmentAction(
                            icon = HugeIcons.DashboardSquare02,
                            label = R.string.board_default_name,
                            onClick = { if (boardLoaded) onOpenBoard() },
                            checked = hasBoard,
                            testTag = "chat_more_board",
                        ))
                    }
                } else {
                    add(AttachmentAction(HugeIcons.Camera01, R.string.take_picture, onTakePic))
                    add(AttachmentAction(HugeIcons.Image02, R.string.photo, onPickImage))
                    add(AttachmentAction(HugeIcons.PaintBoard, R.string.sketch, onSketch))
                    add(AttachmentAction(HugeIcons.File02, R.string.notes, onOpenNotes))
                    if (provider != null && provider is ProviderSetting.Google && !isCliSession) {
                        add(AttachmentAction(HugeIcons.Video01, R.string.video, onPickVideo))
                        add(AttachmentAction(HugeIcons.MusicNote03, R.string.audio, onPickAudio))
                    }
                    // 网络搜索：点按开关，长按打开搜索设置面板
                    if (onToggleSearch != null) {
                        add(
                            AttachmentAction(
                                icon = if (searchMode == SearchMode.BUILT_IN) HugeIcons.AiSearch02 else HugeIcons.Search01,
                                label = R.string.use_web_search,
                                onClick = onToggleSearch,
                                onLongClick = onOpenSearch,
                                longClickLabel = R.string.search_picker_title,
                                checked = searchMode != SearchMode.OFF,
                                testTag = "chat_more_search",
                            )
                        )
                    }
                    if (chatModel?.abilities?.contains(ModelAbility.REASONING) == true && !isCliSession) {
                        add(AttachmentAction(
                            HugeIcons.Idea01, R.string.setting_provider_page_reasoning,
                            { showReasoningPicker = true }, testTag = "chat_more_reasoning",
                        ))
                    }
                    // 提示词：点按打开当前助手的提示词开关面板，长按进当前助手主页
                    add(AttachmentAction(
                        icon = HugeIcons.Message02,
                        label = R.string.assistant_page_tab_prompt,
                        onClick = { showPromptSheet = true },
                        onLongClick = {
                            onDismiss()
                            navController.navigate(Screen.AssistantDetail(assistant.id.toString()))
                        },
                        longClickLabel = R.string.chat_more_open_assistant_settings,
                        testTag = "chat_more_prompt",
                    ))
                    // 看板：无看板开创建面板，已有看板开看板设置页
                    onOpenCollaboration?.let {
                        add(AttachmentAction(HugeIcons.Bot, R.string.collab_title, it, testTag = "chat_more_collaboration"))
                    }
                    onSendMaterial?.let {
                        add(AttachmentAction(HugeIcons.File02, R.string.collab_material, it, testTag = "chat_more_material"))
                    }
                    if (onOpenBoard != null && boardLoaded) {
                        add(AttachmentAction(
                            icon = HugeIcons.DashboardSquare02,
                            label = R.string.board_default_name,
                            onClick = { if (boardLoaded) onOpenBoard() },
                            checked = hasBoard,
                            testTag = "chat_more_board",
                        ))
                    }
                    // 压缩历史：圈出最近一次回复的上下文占用 / 会话模型的上下文窗口（压缩之后、新回复之前取不到）；CLI 对话的上下文在 CLI 自己那里
                    if (showContextControls) add(AttachmentAction(
                        icon = HugeIcons.Package01,
                        label = R.string.chat_page_compress_context,
                        onClick = onOpenCompressDialog,
                        onLongClick = onOpenContextBreakdown,
                        longClickLabel = R.string.chat_page_context_usage_breakdown,
                        progress = contextUsage,
                        testTag = "chat_more_compress",
                    ))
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

        if (showPromptSheet) {
            AssistantSwitchSheet(
                title = R.string.assistant_page_tab_prompt,
                onOpenSettings = {
                    showPromptSheet = false
                    onDismiss()
                    navController.navigate(Screen.AssistantPrompt(assistant.id.toString()))
                },
                onDismiss = { showPromptSheet = false },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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

        if (showTavernSheet) {
            ConversationTavernSheet(conversation = conversation, settings = settings, onDismiss = { showTavernSheet = false })
        }

        val boundWorkspace = remember(workspaces, assistant.workspaceId) {
            workspaces.find { it.id == assistant.workspaceId?.toString() }
        }
        val showWorkspaceRow = !isStewardView && workspaces.isNotEmpty()
        val showCwdRow = !isStewardView && boundWorkspace != null && boundWorkspace.filesReady
        val showMcpRow = !isStewardView && settings.mcpServers.isNotEmpty()
        if (showWorkspaceRow || showCwdRow || showMcpRow) {
            val groupShape = RoundedCornerShape(CardGroupCorner)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(groupShape)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .amoledOutline(groupShape),
            ) {
                var hasPreviousRow = false
                if (showWorkspaceRow) {
                    WorkspacePickerListItem(
                        assistant = assistant,
                        conversation = conversation,
                        workspaces = workspaces,
                        onUpdateAssistant = onUpdateAssistant,
                        onUpdateConversation = onUpdateConversation,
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
                                    onUpdateConversation(conversation.copy(workspaceCwdScoped = checked))
                                },
                                modifier = Modifier.scale(0.86f),
                            )
                        }
                    }
                    if (showCwdSheet) {
                        WorkspaceCwdPickerSheet(
                            workspaceId = boundWorkspace.id,
                            currentCwd = conversation.workspaceCwd,
                            onSelectCwd = { newCwd ->
                                onUpdateConversation(conversation.copy(workspaceCwd = newCwd))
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

/** 上下文用量环，接近上限时变色提醒压缩 */
@Composable
private fun ContextUsageRing(fraction: Float) {
    val color = when {
        fraction >= 0.9f -> MaterialTheme.colorScheme.error
        fraction >= 0.7f -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    CircularProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        modifier = Modifier
            .size(24.dp)
            .testTag("context_usage_ring"),
        color = color,
        strokeWidth = 2.5.dp,
        // AMOLED 强劲模式下 surfaceContainerHighest 是纯黑，轨道改用描边色
        trackColor = if (LocalAmoledStrong.current) MaterialTheme.colorScheme.outlineVariant
        else MaterialTheme.colorScheme.surfaceContainerHighest,
    )
}

@Composable
private fun WorkspacePickerListItem(
    assistant: Assistant,
    conversation: Conversation,
    workspaces: List<WorkspaceEntity>,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onNavigateToDetail: (String) -> Unit,
    onNavigateToManage: () -> Unit,
) {
    var showSheet by remember { mutableStateOf(false) }
    val boundWorkspace = remember(workspaces, assistant.workspaceId) {
        workspaces.find { it.id == assistant.workspaceId?.toString() }
    }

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
                text = boundWorkspace?.name ?: stringResource(R.string.assistant_page_workspace_unbound),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (boundWorkspace != null) {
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
            }
        },
        colors = ListItemDefaults.colors(
            containerColor = Color.Transparent
        ),
        modifier = Modifier.clickable { showSheet = true },
    )

    if (showSheet) {
        WorkspaceSelectSheet(
            assistant = assistant,
            workspaces = workspaces,
            onSelect = { workspaceId ->
                val newId = workspaceId?.let { Uuid.parse(it) }
                if (newId != assistant.workspaceId) {
                    onUpdateAssistant(assistant.withWorkspace(newId))
                    if (conversation.workspaceCwd != null || !conversation.workspaceCwdScoped) {
                        onUpdateConversation(
                            conversation.copy(
                                workspaceCwd = null,
                                workspaceCwdScoped = true,
                            )
                        )
                    }
                }
                showSheet = false
            },
            onManage = {
                showSheet = false
                onNavigateToManage()
            },
            onDismiss = { showSheet = false },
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
    onDismiss: () -> Unit,
    onDismissAll: () -> Unit,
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
            ExtensionSelector(
                assistant = assistant,
                settings = settings,
                onUpdate = onUpdateAssistant,
                conversation = conversation,
                onUpdateConversation = onUpdateConversation,
                modifier = Modifier.weight(1f),
                onNavigateToQuickMessages = {
                    onDismissAll()
                    navController.navigate(Screen.QuickMessages)
                },
                onNavigateToPrompts = { tab ->
                    onDismissAll()
                    navController.navigate(Screen.Prompts(tab = tab))
                },
                onNavigateToSkills = {
                    onDismissAll()
                    navController.navigate(Screen.Skills)
                })

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

/** 「+」面板里改当前助手某组开关的面板：标题行右侧的按钮进助手对应的完整设置页。 */
@Composable
private fun AssistantSwitchSheet(
    @StringRes title: Int,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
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
                    text = stringResource(title),
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.5.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onOpenSettings, modifier = Modifier.size(36.dp)) {
                    Icon(
                        HugeIcons.Settings03,
                        contentDescription = stringResource(R.string.chat_more_open_assistant_settings),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            content()
        }
    }
}

private class AttachmentAction(
    val icon: ImageVector,
    @StringRes val label: Int,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null,
    @StringRes val longClickLabel: Int? = null,
    // 不为空时是开关方块，开着时高亮
    val checked: Boolean? = null,
    // 不为空时图标外画一圈占用比例（0..1）
    val progress: Float? = null,
    val testTag: String? = null,
)

private const val ATTACHMENT_GRID_COLUMNS = 5

/** 「+」面板顶部的快捷宫格：每行五个等宽，和主设置页一样整张分组卡片加细线分隔。 */
@Composable
private fun AttachmentGrid(
    actions: List<AttachmentAction>,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(CardGroupCorner)
    val dividerColor = cardGroupDividerColor()
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .amoledOutline(shape),
    ) {
        val rows = actions.chunked(ATTACHMENT_GRID_COLUMNS)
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

@Composable
private fun AttachmentTile(
    action: AttachmentAction,
    modifier: Modifier = Modifier,
) {
    val strong = LocalAmoledStrong.current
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
            checked && strong -> colorScheme.primary
            checked -> colorScheme.onPrimaryContainer
            else -> colorScheme.onSurface
        }
    )
    val longClickLabel = action.longClickLabel?.let { stringResource(it) }
    Box(
        modifier = modifier
            .heightIn(min = 64.dp)
            .background(containerColor)
            .then(if (action.testTag != null) Modifier.testTag(action.testTag) else Modifier)
            .combinedClickable(
                onClick = action.onClick,
                onLongClick = action.onLongClick,
                onLongClickLabel = longClickLabel,
                role = if (action.checked != null) Role.Switch else Role.Button,
            )
            .then(if (action.checked != null) Modifier.semantics { selected = checked } else Modifier)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (action.progress == null) {
                Icon(
                    imageVector = action.icon,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = contentColor,
                )
            } else {
                Box(contentAlignment = Alignment.Center) {
                    ContextUsageRing(fraction = action.progress)
                    Icon(
                        imageVector = action.icon,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = contentColor,
                    )
                }
            }
            Text(
                text = stringResource(action.label),
                color = contentColor,
                style = MaterialTheme.typography.labelMedium.copy(lineHeight = 15.sp),
                // 五个并排时较长的译文放不下，自动缩小字号
                autoSize = TextAutoSize.StepBased(minFontSize = 9.5.sp, maxFontSize = 12.sp),
                maxLines = 1,
                softWrap = false,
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
            AttachmentAction(HugeIcons.Image02, R.string.photo, {}),
            AttachmentAction(HugeIcons.PaintBoard, R.string.sketch, {}),
            AttachmentAction(HugeIcons.Search01, R.string.use_web_search, {}, checked = true),
            AttachmentAction(HugeIcons.Voice, R.string.chat_page_voice_title, {}),
        ),
        modifier = Modifier.padding(16.dp),
    )
}
