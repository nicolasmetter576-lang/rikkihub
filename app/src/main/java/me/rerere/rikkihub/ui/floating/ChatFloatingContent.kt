package me.rerere.rikkihub.ui.floating

import kotlin.math.roundToInt
import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.theme.composerSurface
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.ColumnScope
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.Glyphs
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.graphics.lerp
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.MutatorMutex
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.LockOpen
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.decisionId
import me.rerere.rikkihub.ui.components.message.tools.localizedTitle
import me.rerere.rikkihub.ui.components.message.tools.reviewInfo
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.isLockedToEmptyWorkspace
import me.rerere.rikkihub.data.model.isWorkspaceSelectionCorrupted
import me.rerere.rikkihub.data.model.GenerationPhase
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.generationPhase
import me.rerere.rikkihub.data.model.pendingToolRefs
import me.rerere.rikkihub.ui.components.message.tools.extractCodemodeScriptCode
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.MessageQueueState
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.ui.components.ui.workspaceErrorResource
import me.rerere.rikkihub.ui.components.message.labelRes
import me.rerere.rikkihub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkihub.ui.components.ui.rememberLongLineText
import me.rerere.rikkihub.ui.theme.JetbrainsMono
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.writeClipboardText
import kotlin.uuid.Uuid

/** 预览只取回复末尾这么多字：纯文本不怕截断，太长的文本每次流式更新都要重新排版 */
private const val PREVIEW_MAX_CHARS = 3000

/** 横条只放一行，取末尾这么多字就够滚动了 */
private const val TICKER_MAX_CHARS = 160

/** 全文面板白名单，过滤 PROCESS_TEXT 避免无 Activity 的系统悬浮窗崩溃 */
private val ALLOWED_TEXT_MENU_KEYS = setOf(
    TextContextMenuKeys.CutKey,
    TextContextMenuKeys.CopyKey,
    TextContextMenuKeys.PasteKey,
    TextContextMenuKeys.SelectAllKey,
)

/** 悬浮聊天面板展示的单条消息 */
@Immutable
data class FloatingChatMessageItem(
    val id: Uuid,
    val role: MessageRole,
    val text: String,
    val reasoning: String = "",
    val attachments: List<String> = emptyList(),
    val cliCommandOutput: String? = null,
    val toolStatus: String? = null,
    val checkpointKind: ContextCheckpointKind? = null,
    val isStreaming: Boolean = false,
) {
    fun copyableText(): String = buildList {
        if (attachments.isNotEmpty()) add(attachments.joinToString(" "))
        if (text.isNotEmpty()) add(text)
        else if (reasoning.isNotEmpty()) add(reasoning)
        if (!cliCommandOutput.isNullOrEmpty()) add(cliCommandOutput)
        if (isEmpty() && !toolStatus.isNullOrEmpty()) add(toolStatus)
    }.joinToString("\n\n")
}

/** 悬浮窗展示的会话状态 */
data class FloatingChatUiState(
    val conversationId: Uuid,
    val title: String,
    val generating: Boolean,
    /** 正在压缩对话历史（不是生成任务，单独标出来） */
    val compressing: Boolean,
    /** 网络重试等临时提示 */
    val processingStatus: String?,
    /** 本轮回复在做什么 */
    val phase: GenerationPhase,
    /** 本轮是否已经有回复 */
    val hasReply: Boolean,
    /** 本轮回复的正文末尾，还没写正文时是思考内容 */
    val preview: String,
    val previewIsReasoning: Boolean,
    /** 等待审批的工具调用。CLI 回合在生成中途等审批，所以生成中也可能不为空 */
    val pendingTools: List<UIMessagePart.Tool>,
    val pendingToolRefs: List<PendingToolRef> = emptyList(),
    val queuedCount: Int,
    val queuePaused: Boolean,
    /** 这一轮出现的错误 */
    val error: ChatError?,
    /** 这一轮的异常结束原因（截断/拦截/步数上限/提前结束） */
    val stopReason: MessageStopReason? = null,
    val isCliSession: Boolean = false,
    val contextAvailable: Boolean = true,
    val sendBlockedReason: String? = null,
    /** 面板头部按钮显示的助手名和这个会话实际会用的模型名（CLI 会话是 CLI 程序名） */
    val assistantId: Uuid? = null,
    val assistantName: String = "",
    val modelId: Uuid? = null,
    val modelName: String = "",
    val messages: List<FloatingChatMessageItem> = emptyList(),
    val workspaceTarget: WorkspaceTarget? = null,
    val conversationRevision: Long = 0L,
) {
    val failed: Boolean get() = !generating && error != null
}

/**
 * 按桌面自适应图标的样子画应用图标：前后景是 108dp 画布，可见部分是中间 72dp，按比例放大后由外层裁成圆；
 * 前景和 ic_launcher.xml 一样按 [R.fraction.launcher_foreground_inset] 往里缩
 */
@Composable
internal fun LauncherIcon(size: Dp) {
    val canvas = size * 1.5f
    val inset = LocalResources.current.getFraction(R.fraction.launcher_foreground_inset, 1, 1)
    Image(
        painter = painterResource(R.mipmap.ic_launcher_background),
        contentDescription = null,
        modifier = Modifier.requiredSize(canvas),
    )
    Image(
        painter = painterResource(R.mipmap.ic_launcher_foreground),
        contentDescription = null,
        modifier = Modifier.requiredSize(canvas * (1 - 2 * inset)),
    )
}

/**
 * 生成时可与悬浮窗同时显示的横条：左边加载动画，右边一行滚动显示正在写的正文（还没写正文时是思考内容），
 * 新字出来时往左滚，始终露出最新的部分。执行工具、等审批或还没有输出时显示状态
 */
@Composable
fun ChatFloatingStrip(state: FloatingChatUiState, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val showsPreview = state.preview.isNotEmpty() && state.pendingTools.isEmpty() &&
        state.phase !is GenerationPhase.RunningTool
    Row(
        modifier = Modifier
            .widthIn(max = 560.dp)
            .fillMaxWidth()
            .height(44.dp)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(colors.surfaceContainerHigh)
            .clickable(onClick = onClick)
            .padding(start = 6.dp, end = 16.dp)
            .testTag("assistive_strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RabbitLoadingIndicator(modifier = Modifier.size(32.dp))
        TickerText(
            text = if (showsPreview) state.preview.takeLast(TICKER_MAX_CHARS).replace('\n', ' ') else state.statusText(),
            color = when {
                state.pendingTools.isNotEmpty() -> colors.error
                showsPreview && !state.previewIsReasoning -> colors.onSurface
                else -> colors.onSurfaceVariant
            },
            modifier = Modifier.weight(1f),
        )
    }
}

// 单行不换行，内容超出时滚到末尾；新内容到来时打断上一段滚动直接追到新的末尾
@Composable
private fun TickerText(text: String, color: Color, modifier: Modifier) {
    val scrollState = rememberScrollState()
    LaunchedEffect(scrollState) {
        snapshotFlow { scrollState.maxValue }.collectLatest { scrollState.animateScrollTo(it) }
    }
    Text(
        text = text,
        color = color,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 1,
        softWrap = false,
        modifier = modifier
            .horizontalScroll(scrollState, enabled = false)
            .testTag("floating_chat_ticker"),
    )
}

/** 面板头部的锁定按钮和助手/模型按钮行。[onPickModel] 为 null 时模型按钮不可点（CLI 会话） */
data class FloatingPanelPickers(
    val locked: Boolean,
    val onToggleLock: () -> Unit,
    val assistantName: String,
    val onPickAssistant: () -> Unit,
    val modelName: String,
    val onPickModel: (() -> Unit)?,
)

/**
 * 窗口默认不可聚焦时的输入框：[editable] 为假时点输入框只调 [onRequest]（去申请窗口焦点），
 * 拿到后 [focusNow] 变真，输入框取焦点并弹出输入法；输入法收起或发送后调 [onEnd]。
 */
data class FloatingInputGate(
    val editable: Boolean,
    val focusNow: Boolean,
    val onRequest: () -> Unit,
    val onEnd: () -> Unit,
)

internal fun floatingPanelBackgroundAlpha(opacity: Float): Float {
    val percent = (opacity.coerceIn(.3f, 1f) * 100).roundToInt()
    return 1f - (100 - percent) * .0045f
}

@Composable
private fun PanelTitle(content: @Composable () -> Unit) {
    val face = LocalFinishes.current
    CompositionLocalProvider(LocalContentColor provides face.barInk) {
        Box(Modifier.fillMaxWidth().finish(face.bar, grain = face.grain, light = face.light)) {
            content()
        }
    }
}

@Composable
internal fun HalfScreenPanel(
    height: Dp,
    opacity: Float,
    modifier: Modifier,
    header: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val face = LocalFinishes.current
    val shape = MaterialTheme.shapes.medium
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier.fillMaxWidth().height(height).padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            modifier = modifier.widthIn(max = 560.dp).fillMaxSize().amoledOutline(shape),
            shape = shape,
            color = face.paper.copy(alpha = floatingPanelBackgroundAlpha(opacity)),
            contentColor = colors.onSurface,
            shadowElevation = 0.dp,
            onClick = {},
        ) {
            Column(Modifier.fillMaxSize()) {
                PanelTitle {
                    Box(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) { header() }
                }
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(start = 10.dp, top = 6.dp, end = 10.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    content = content,
                )
            }
        }
    }
}

/** 半屏半透明聊天面板：紧凑顶底栏 + 中间多轮对话流（点击进入全文面板），支持工具审批和快速回复 */
@Composable
fun ChatFloatingPanel(
    state: FloatingChatUiState,
    panelHeight: Dp,
    opacity: Float,
    onDismiss: () -> Unit,
    onNewChat: () -> Unit,
    onOpenConversation: () -> Unit,
    onOpenContext: () -> Unit,
    onOpenFullText: () -> Unit,
    onToolApproval: (toolCallId: String, approved: Boolean, messageId: Uuid?, partIndex: Int?) -> Unit,
    onReviewCodemode: ((PendingToolRef) -> Unit)? = null,
    onStop: () -> Unit,
    onSend: (String) -> Boolean,
    onResumeQueue: () -> Unit,
    pickers: FloatingPanelPickers,
    recovery: (@Composable () -> Unit)? = null,
    scrollRequest: Int = 0,
    draft: String? = null,
    onDraftChange: ((String) -> Unit)? = null,
    inputGate: FloatingInputGate? = null,
) {
    val textMenu = remember { InlineTextContextMenu() }

    HalfScreenPanel(
        height = panelHeight,
        opacity = opacity,
        modifier = Modifier.testTag("floating_chat_panel"),
        header = {
            CompactPanelHeader(
                state = state,
                locked = pickers.locked,
                onToggleLock = pickers.onToggleLock,
                onNewChat = onNewChat,
                onOpenConversation = onOpenConversation,
                onOpenContext = onOpenContext,
                onDismiss = onDismiss,
            )
        },
    ) {
        PanelPickerRow(pickers)

        HalfScreenMessageStream(
            conversationId = state.conversationId,
            messages = state.messages,
            scrollRequest = scrollRequest,
            onOpenFullText = onOpenFullText,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )

        if (state.pendingTools.isNotEmpty() || state.queuedCount > 0) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 110.dp)
                    .testTag("floating_pending_tools")
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val refs = state.pendingToolRefs
                if (refs.isNotEmpty()) {
                    refs.forEach { ref ->
                        key(ref.messageId, ref.partIndex, ref.tool.toolCallId) {
                            PendingToolCard(
                                tool = ref.tool,
                                target = ref,
                                onToolApproval = onToolApproval,
                                onOpenConversation = onOpenConversation,
                                onReviewCodemode = onReviewCodemode?.let { cb -> { cb(ref) } },
                            )
                        }
                    }
                } else {
                    state.pendingTools.forEach { tool ->
                        PendingToolCard(
                            tool = tool,
                            onToolApproval = onToolApproval,
                            onOpenConversation = onOpenConversation,
                        )
                    }
                }
                if (state.queuedCount > 0) {
                    QueueRow(count = state.queuedCount, paused = state.queuePaused, onResume = onResumeQueue)
                }
            }
        }

        recovery?.invoke()
        textMenu.Bar()
        CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides textMenu) {
            key(state.conversationId) {
                ReplyBar(
                    conversationId = state.conversationId,
                    generating = state.generating || state.compressing && state.isCliSession,
                    canSend = state.sendBlockedReason == null,
                    onSend = onSend,
                    onStop = onStop,
                    draft = draft,
                    onDraftChange = onDraftChange,
                    gate = inputGate,
                )
            }
        }
    }
}

/** 标题行下面的助手 / 模型两个按钮，各占一半，名字过长省略 */
@Composable
private fun PanelPickerRow(pickers: FloatingPanelPickers) {
    Row(
        modifier = Modifier.fillMaxWidth().height(28.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PanelPickerButton(
            label = pickers.assistantName,
            description = stringResource(R.string.floating_chat_pick_assistant),
            onClick = pickers.onPickAssistant,
            modifier = Modifier.weight(1f).testTag("floating_chat_pick_assistant"),
        )
        PanelPickerButton(
            label = pickers.modelName,
            description = stringResource(R.string.floating_chat_pick_model),
            onClick = pickers.onPickModel,
            modifier = Modifier.weight(1f).testTag("floating_chat_pick_model"),
        )
    }
}

@Composable
internal fun PanelPickerButton(label: String, description: String, onClick: (() -> Unit)?, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val content = if (onClick != null) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.6f)
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    Row(
        modifier = modifier
            .fillMaxHeight()
            .keySurface(colors.surfaceContainerHigh, MaterialTheme.shapes.small, pressed, LocalFinishes.current.control)
            .clickable(enabled = onClick != null, onClickLabel = description, interactionSource = source) { onClick?.invoke() }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = content,
            maxLines = 1,
            overflow = if (" · " in label) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onClick != null) GlyphIcon(Glyphs.Expand, null, tint = content, size = 13.dp)
    }
}

/** 点击半屏对话区展开的可上下滑动全文面板：高不透明阅读底色、完整对话历史、选字与一键复制 */
@Composable
fun ChatFullTextPanel(
    state: FloatingChatUiState,
    opacity: Float,
    maxHeight: Dp,
    onBack: () -> Unit,
    onNewChat: () -> Unit,
    onDismiss: () -> Unit,
    onOpenConversation: () -> Unit,
    onOpenContext: (Uuid?) -> Unit,
    onReviewCodemode: ((PendingToolRef) -> Unit)? = null,
    scrollRequest: Int = 0,
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val textMenu = remember { InlineTextContextMenu() }
    val userLabel = stringResource(R.string.user_default_name)
    val shape = MaterialTheme.shapes.medium
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = state.messages.size.coerceAtLeast(0),
    )

    LaunchedEffect(scrollRequest) {
        if (scrollRequest != 0 && state.messages.isNotEmpty()) {
            listState.scrollToItem(state.messages.size)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(maxHeight)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxSize()
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), shape)
                .amoledOutline(shape)
                .testTag("floating_chat_full_panel"),
            shape = shape,
            color = LocalFinishes.current.paper.copy(alpha = maxOf(.95f, floatingPanelBackgroundAlpha(opacity))),
            contentColor = colors.onSurface,
            shadowElevation = 0.dp,
            onClick = {},
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                PanelTitle {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        CompactHeaderAction(
                            icon = HugeIcons.ArrowLeft01,
                            contentDescription = stringResource(R.string.back),
                            onClick = onBack,
                            modifier = Modifier.testTag("floating_chat_full_back"),
                        )
                        Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                            Text(
                                text = state.title.ifBlank { stringResource(R.string.floating_chat_full_text) },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = state.statusText(),
                                style = MaterialTheme.typography.labelSmall,
                                color = LocalContentColor.current.copy(alpha = .8f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        CompactHeaderAction(
                            icon = HugeIcons.Add01,
                            contentDescription = stringResource(R.string.assistive_new_chat),
                            onClick = onNewChat,
                            modifier = Modifier.testTag("floating_chat_full_new_chat"),
                        )
                        CompactHeaderAction(
                            icon = HugeIcons.Copy01,
                            contentDescription = stringResource(R.string.copy),
                            enabled = state.messages.isNotEmpty(),
                            onClick = {
                                val transcript = state.messages.mapNotNull { item ->
                                    if (item.checkpointKind != null && item.text.isBlank()) return@mapNotNull null
                                    val body = item.copyableText()
                                    if (body.isBlank()) null
                                    else {
                                        val prefix = if (item.role == MessageRole.USER) userLabel else "AI"
                                        "[$prefix]\n$body"
                                    }
                                }.joinToString("\n\n")
                                if (transcript.isNotEmpty()) {
                                    context.writeClipboardText(transcript)
                                    Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                        if (state.contextAvailable) {
                            CompactHeaderAction(
                                icon = HugeIcons.ChartColumn,
                                contentDescription = stringResource(R.string.floating_chat_open_context),
                                onClick = { onOpenContext(null) },
                                modifier = Modifier.testTag("floating_chat_full_context"),
                            )
                        }
                        CompactHeaderAction(
                            icon = HugeIcons.Fullscreen,
                            contentDescription = stringResource(R.string.floating_chat_open_conversation),
                            onClick = onOpenConversation,
                        )
                        CompactHeaderAction(
                            icon = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.floating_chat_close),
                            onClick = onDismiss,
                        )
                    }
                }
                textMenu.Bar()

                if (state.pendingTools.isNotEmpty()) {
                    val firstCodemodeRef = state.pendingToolRefs.firstOrNull { ref ->
                        ref.tool.metadataAs<CodemodeMetadata>() != null || ref.tool.toolName == BuiltinToolIds.CODEMODE
                    }
                    Surface(
                        color = colors.errorContainer.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .clickable {
                                if (firstCodemodeRef != null && onReviewCodemode != null) {
                                    onReviewCodemode(firstCodemodeRef)
                                } else {
                                    onBack()
                                }
                            },
                    ) {
                        Text(
                            text = stringResource(R.string.floating_codemode_pending_bar, state.pendingTools.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                CompositionLocalProvider(LocalTextContextMenuToolbarProvider provides textMenu) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .testTag("floating_chat_full_list"),
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(state.messages, key = { it.id }) { item ->
                            FullTextMessageCard(
                                item = item,
                                userLabel = userLabel,
                                onOpenContext = onOpenContext.takeIf { state.contextAvailable },
                            )
                        }
                        item(key = "__full_bottom_anchor__") {
                            Spacer(Modifier.height(1.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HalfScreenMessageStream(
    conversationId: Uuid,
    messages: List<FloatingChatMessageItem>,
    scrollRequest: Int,
    onOpenFullText: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.surfaceContainerLowest.copy(alpha = 0.42f))
            .clickable(
                enabled = messages.isNotEmpty(),
                onClickLabel = stringResource(R.string.floating_chat_tap_for_full),
                onClick = onOpenFullText,
            )
            .testTag("floating_chat_messages"),
        contentAlignment = if (messages.isEmpty()) Alignment.Center else Alignment.TopStart,
    ) {
        if (messages.isEmpty()) {
            Text(
                text = stringResource(R.string.floating_chat_empty),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            return@Box
        }

        val listState = rememberLazyListState()
        var stickToBottom by remember(conversationId) { mutableStateOf(true) }
        LaunchedEffect(listState) {
            snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
                .collect { (scrolling, canForward) ->
                    if (scrolling) stickToBottom = !canForward
                }
        }
        val lastItem = messages.lastOrNull()
        val tailSignature = lastItem?.let {
            Triple(it.id, it.text.length, it.reasoning.length + (it.cliCommandOutput?.length ?: 0))
        }
        LaunchedEffect(conversationId, scrollRequest, messages.size, tailSignature, stickToBottom) {
            if (scrollRequest != 0) stickToBottom = true
            if (scrollRequest != 0 || stickToBottom) {
                listState.scrollToItem(messages.size)
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(messages, key = { it.id }) { item ->
                CompactMessageBubble(
                    item = item,
                    isLastAssistant = item.id == lastItem?.id && item.role == MessageRole.ASSISTANT,
                )
            }
            item(key = "__bottom_anchor__") {
                Spacer(Modifier.height(1.dp))
            }
        }
    }
}

@Composable
private fun CompactMessageBubble(item: FloatingChatMessageItem, isLastAssistant: Boolean) {
    val colors = MaterialTheme.colorScheme
    if (item.checkpointKind != null) {
        CheckpointDivider(kind = item.checkpointKind, compact = true)
        return
    }
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp)
    if (item.role == MessageRole.USER) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(
                modifier = Modifier.widthIn(max = 300.dp),
                shape = MaterialTheme.shapes.small,
                color = colors.primaryContainer.copy(alpha = 0.85f),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (item.attachments.isNotEmpty()) {
                        Text(
                            text = item.attachments.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onPrimaryContainer.copy(alpha = 0.85f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (item.text.isNotEmpty()) {
                        FloatingMarkdown(
                            content = item.text,
                            isStreaming = false,
                            interactiveLinks = false,
                            textStyle = bodyStyle,
                            textColor = colors.onPrimaryContainer,
                        )
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .let { if (isLastAssistant) it.testTag("floating_chat_preview") else it }
                .padding(horizontal = 2.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (item.attachments.isNotEmpty()) {
                Text(
                    text = item.attachments.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            when {
                item.text.isNotEmpty() -> {
                    FloatingMarkdown(
                        content = item.text,
                        isStreaming = item.isStreaming,
                        interactiveLinks = false,
                        textStyle = bodyStyle,
                        textColor = colors.onSurface,
                    )
                }
                item.reasoning.isNotEmpty() -> {
                    Text(
                        text = previewTail(item.reasoning),
                        style = bodyStyle.copy(fontStyle = FontStyle.Italic),
                        color = colors.onSurfaceVariant,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!item.cliCommandOutput.isNullOrEmpty()) {
                CliOutputBox(item.cliCommandOutput)
            }
            if (item.text.isEmpty() && item.reasoning.isEmpty() && item.cliCommandOutput.isNullOrEmpty() && !item.toolStatus.isNullOrEmpty()) {
                Text(
                    text = item.toolStatus,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun FullTextMessageCard(item: FloatingChatMessageItem, userLabel: String, onOpenContext: ((Uuid) -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    if (item.checkpointKind != null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            CheckpointDivider(kind = item.checkpointKind, compact = false)
            if (item.text.isNotEmpty()) {
                val content = @Composable {
                    FloatingMarkdown(
                        content = item.text,
                        isStreaming = false,
                        interactiveLinks = true,
                        textStyle = MaterialTheme.typography.bodySmall,
                        textColor = colors.onSurfaceVariant,
                    )
                }
                if (!item.isStreaming) SelectionContainer { content() } else content()
            }
        }
        return
    }

    val isUser = item.role == MessageRole.USER
    val bgColor = if (isUser) colors.primaryContainer.copy(alpha = .72f) else Color.Transparent
    val fgColor = if (isUser) colors.onPrimaryContainer else colors.onSurface
    val cardShape = MaterialTheme.shapes.small

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = cardShape,
        color = bgColor,
        contentColor = fgColor,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = if (isUser) 10.dp else 2.dp, vertical = if (isUser) 6.dp else 2.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isUser) userLabel else "AI",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isUser) colors.onPrimaryContainer else colors.primary,
                    modifier = Modifier.weight(1f),
                )
                if (!isUser && onOpenContext != null) {
                    CompactHeaderAction(
                        icon = HugeIcons.TransactionHistory,
                        contentDescription = stringResource(R.string.message_context_records),
                        onClick = { onOpenContext(item.id) },
                        modifier = Modifier.testTag("floating_chat_reply_context"),
                    )
                }
                val copyText = item.copyableText()
                if (copyText.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable {
                                context.writeClipboardText(copyText)
                                Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        GlyphIcon(Glyphs.Copy, tint = fgColor.copy(alpha = .8f), size = 15.dp)
                    }
                }
            }

            val messageBody: @Composable () -> Unit = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (item.attachments.isNotEmpty()) {
                        Text(
                            text = item.attachments.joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = fgColor.copy(alpha = 0.8f),
                        )
                    }
                    if (item.reasoning.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.surfaceContainer.copy(alpha = 0.65f),
                        ) {
                            Text(
                                text = item.reasoning,
                                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(8.dp),
                            )
                        }
                    }
                    if (item.text.isNotEmpty()) {
                        FloatingMarkdown(
                            content = item.text,
                            isStreaming = item.isStreaming,
                            interactiveLinks = true,
                            textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 16.sp, lineHeight = 25.sp),
                            textColor = fgColor,
                        )
                    }
                    if (!item.cliCommandOutput.isNullOrEmpty()) {
                        CliOutputBox(item.cliCommandOutput)
                    }
                    if (item.text.isEmpty() && item.reasoning.isEmpty() && item.cliCommandOutput.isNullOrEmpty() && !item.toolStatus.isNullOrEmpty()) {
                        Text(
                            text = item.toolStatus,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }

            // 流式输出中跳过 SelectionContainer，避免节点高频增删触发选区排序 ConcurrentModificationException
            if (!item.isStreaming) {
                SelectionContainer { messageBody() }
            } else {
                messageBody()
            }
        }
    }
}

@Composable
private fun CheckpointDivider(kind: ContextCheckpointKind, compact: Boolean) {
    val label = stringResource(
        if (kind == ContextCheckpointKind.CLEAR) R.string.chat_page_context_cleared_title
        else R.string.chat_page_compress_checkpoint_title
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f), thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        HorizontalDivider(modifier = Modifier.weight(1f), thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun CliOutputBox(output: String) {
    Text(
        text = rememberLongLineText(output),
        fontFamily = JetbrainsMono,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.85f))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

/**
 * 悬浮窗没有 Activity，系统的文本工具栏（ActionMode）起不来，长按输入框或选区什么都不出。
 * 这里接管 Compose 的文本菜单，并白名单保留基础编辑项，规避无 Activity 窗口触发 PROCESS_TEXT 崩溃。
 */
internal class InlineTextContextMenu : TextContextMenuProvider {
    private class Shown(val dataProvider: TextContextMenuDataProvider, val session: TextContextMenuSession)

    private val mutex = MutatorMutex()
    private var shown by mutableStateOf<Shown?>(null)

    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
        mutex.mutate {
            val closed = CompletableDeferred<Unit>()
            val session = object : TextContextMenuSession {
                override fun close() {
                    closed.complete(Unit)
                }
            }
            shown = Shown(dataProvider, session)
            try {
                closed.await()
            } finally {
                shown = null
            }
        }
    }

    @Composable
    fun Bar() {
        val current = shown ?: return
        val items = current.dataProvider.data().components
            .filterIsInstance<TextContextMenuItem>()
            .filter { it.key in ALLOWED_TEXT_MENU_KEYS }
        if (items.isEmpty()) return
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 4.dp)
                .testTag("floating_chat_text_menu"),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items.forEach { item ->
                TextButton(
                    onClick = { item.onClick(current.session) },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) {
                    Text(item.label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun CompactPanelHeader(
    state: FloatingChatUiState,
    locked: Boolean,
    onToggleLock: () -> Unit,
    onNewChat: () -> Unit,
    onOpenConversation: () -> Unit,
    onOpenContext: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ink = LocalContentColor.current
    val faded = ink.copy(alpha = .78f)
    val error = lerp(ink, MaterialTheme.colorScheme.error, .45f)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (state.generating || state.compressing) {
            RabbitLoadingIndicator(modifier = Modifier.size(20.dp))
        } else {
            Icon(
                imageVector = state.statusIcon(),
                contentDescription = null,
                tint = if (state.failed) error else ink,
                modifier = Modifier.size(18.dp),
            )
        }
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = state.title.ifBlank { stringResource(R.string.favorite_page_untitled_conversation) },
                style = MaterialTheme.typography.labelLarge,
                color = ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = "·",
                style = MaterialTheme.typography.labelSmall,
                color = faded,
            )
            Text(
                text = state.statusText(),
                style = MaterialTheme.typography.labelSmall,
                color = if (state.failed) error else faded,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("floating_chat_status"),
            )
        }
        CompactHeaderAction(
            icon = HugeIcons.Add01,
            contentDescription = stringResource(R.string.assistive_new_chat),
            onClick = onNewChat,
            modifier = Modifier.testTag("floating_chat_new_chat"),
        )
        CompactHeaderAction(
            icon = if (locked) HugeIcons.Lock else HugeIcons.LockOpen,
            contentDescription = stringResource(if (locked) R.string.floating_chat_unlock else R.string.floating_chat_lock),
            onClick = onToggleLock,
            modifier = Modifier.testTag("floating_chat_lock"),
        )
        if (state.contextAvailable) {
            CompactHeaderAction(
                icon = HugeIcons.ChartColumn,
                contentDescription = stringResource(R.string.floating_chat_open_context),
                onClick = onOpenContext,
                modifier = Modifier.testTag("floating_chat_context"),
            )
        }
        CompactHeaderAction(
            icon = HugeIcons.Fullscreen,
            contentDescription = stringResource(R.string.floating_chat_open_conversation),
            onClick = onOpenConversation,
        )
        CompactHeaderAction(
            icon = HugeIcons.Cancel01,
            contentDescription = stringResource(R.string.floating_chat_close),
            onClick = onDismiss,
        )
    }
}

@Composable
internal fun CompactHeaderAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val tint = LocalContentColor.current.let { if (enabled) it else it.copy(alpha = .38f) }
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClickLabel = contentDescription, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(17.dp),
        )
    }
}

@Composable
private fun PendingToolCard(
    tool: UIMessagePart.Tool,
    target: PendingToolRef? = null,
    onToolApproval: (toolCallId: String, approved: Boolean, messageId: Uuid?, partIndex: Int?) -> Unit,
    onOpenConversation: () -> Unit,
    onReviewCodemode: (() -> Unit)? = null,
) {
    fun onApproval(approved: Boolean) = onToolApproval(tool.decisionId, approved, target?.messageId, target?.partIndex)
    val isAskUser = tool.isAskUserTool()
    val cmMeta = remember(tool.metadata) { tool.metadataAs<CodemodeMetadata>() }
    val isCodemode = cmMeta != null || tool.toolName == BuiltinToolIds.CODEMODE
    val review = remember(tool.metadata) { tool.reviewInfo() }
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = when {
                    isAskUser -> stringResource(R.string.floating_chat_ask_user)
                    isCodemode -> stringResource(R.string.codemode_card_title) + " · " + stringResource(R.string.codemode_card_pending)
                    review != null -> review.localizedTitle() ?: run {
                        val toolTitle = if (AcpParts.isAcpTool(tool)) AcpParts.titleOf(tool) else tool.toolName.substringAfterLast("__")
                        stringResource(R.string.floating_chat_tool_request, toolTitle)
                    }
                    else -> {
                        val toolTitle = if (AcpParts.isAcpTool(tool)) {
                            AcpParts.titleOf(tool)
                        } else {
                            tool.toolName.substringAfterLast("__")
                        }
                        stringResource(R.string.floating_chat_tool_request, toolTitle)
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (review != null && !isCodemode && !isAskUser) {
                if (review.refreshed) {
                    Text(
                        text = stringResource(R.string.agy_approval_target_changed),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                review.recipient?.let { recipient ->
                    Text(
                        text = stringResource(R.string.agy_approval_recipient, recipient),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                    )
                }
                review.path?.let { path ->
                    Text(
                        text = stringResource(R.string.agy_approval_path, path),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                review.scope?.let { dirScope ->
                    Text(
                        text = stringResource(R.string.agy_approval_scope_dir, dirScope),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    )
                }
                Text(
                    text = stringResource(R.string.agy_approval_scope_once),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                val diffSnippet = review.diff?.lineSequence()?.dropWhile { it.startsWith("---") || it.startsWith("+++") }
                    ?.take(4)?.joinToString("\n")
                if (!diffSnippet.isNullOrBlank()) {
                    Text(
                        text = diffSnippet,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else if (isCodemode) {
                val snippet = remember(tool.input) {
                    extractCodemodeScriptCode(tool, tool.inputAsJson()).lineSequence().take(2).joinToString("\n")
                }
                val triggered = cmMeta?.pendingSnapshot?.displayedGatedStableIds.orEmpty()
                if (triggered.isNotEmpty()) {
                    Text(
                        text = triggered.joinToString(", "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (snippet.isNotBlank()) {
                    Text(
                        text = snippet,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else if (!isAskUser && tool.input.isNotBlank()) {
                Text(
                    text = tool.input.take(200),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                when {
                    isAskUser -> {
                        Button(
                            onClick = onOpenConversation,
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 32.dp),
                        ) { Text(stringResource(R.string.floating_chat_answer)) }
                    }
                    isCodemode && onReviewCodemode != null -> {
                        OutlinedButton(
                            onClick = { onApproval(false) },
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 32.dp),
                        ) { Text(stringResource(R.string.chat_message_tool_deny)) }
                        Button(
                            onClick = onReviewCodemode,
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 32.dp),
                        ) { Text(stringResource(R.string.floating_codemode_review_action)) }
                    }
                    else -> {
                        OutlinedButton(
                            onClick = { onApproval(false) },
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 32.dp),
                        ) { Text(stringResource(R.string.chat_message_tool_deny)) }
                        Button(
                            onClick = { onApproval(true) },
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 32.dp).testTag("floating_pending_tool_approve_${target?.partIndex}"),
                        ) {
                            Text(
                                stringResource(
                                    if (review != null) R.string.agy_approval_allow_once else R.string.chat_message_tool_approve,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(count: Int, paused: Boolean, onResume: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(
                if (paused) R.string.chat_page_queue_paused_count else R.string.chat_page_queue_pending_count,
                count,
            ),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (paused) {
            TextButton(onClick = onResume, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                Text(stringResource(R.string.chat_page_queue_resume), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReplyBar(
    conversationId: Uuid,
    generating: Boolean,
    canSend: Boolean,
    onSend: (String) -> Boolean,
    onStop: () -> Unit,
    draft: String?,
    onDraftChange: ((String) -> Unit)?,
    gate: FloatingInputGate?,
) {
    val colors = MaterialTheme.colorScheme
    val focusManager = LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    if (gate != null) {
        LaunchedEffect(gate.focusNow) {
            if (gate.focusNow) {
                focusRequester.requestFocus()
                keyboard?.show()
            }
        }
        // 输入法弹出过又收起了，就结束输入，让窗口回到不可聚焦；忽略交接期底层应用输入法收起的瞬时抖动
        val imeVisible = WindowInsets.isImeVisible
        var imeShown by remember { mutableStateOf(false) }
        var editingStartedAtMs by remember { mutableStateOf(0L) }
        LaunchedEffect(gate.editable) {
            imeShown = false
            if (gate.editable) editingStartedAtMs = SystemClock.uptimeMillis()
        }
        LaunchedEffect(imeVisible, gate.editable) {
            if (!gate.editable) {
                imeShown = false
                return@LaunchedEffect
            }
            if (imeVisible) {
                val remaining = 350L - (SystemClock.uptimeMillis() - editingStartedAtMs)
                if (remaining > 0L) delay(remaining)
                imeShown = true
            } else if (imeShown) {
                delay(180L)
                imeShown = false
                gate.onEnd()
            }
        }
    }
    var localText by remember(conversationId) { mutableStateOf("") }
    val text = draft ?: localText
    fun updateText(value: String) {
        if (onDraftChange != null) onDraftChange(value) else localText = value
    }

    fun send() {
        val content = text.trim()
        if (content.isEmpty()) return
        if (onSend(content) && canSend) {
            updateText("")
            focusManager.clearFocus()
            gate?.onEnd?.invoke()
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().composerSurface(MaterialTheme.shapes.medium).padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.weight(1f)) {
            BasicTextField(
                value = text,
                onValueChange = ::updateText,
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).testTag("floating_chat_input"),
                readOnly = gate?.editable == false,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                maxLines = 3,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                decorationBox = { innerTextField ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 34.dp)
                            .inputSurface()
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (text.isEmpty()) {
                            Text(
                                text = stringResource(
                                    if (generating) R.string.floating_chat_reply_queued_placeholder else R.string.floating_chat_reply_placeholder
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            if (gate?.editable == false) {
                // 窗口还不可聚焦：点输入框先去申请焦点
                Box(Modifier.matchParentSize().clickable(interactionSource = null, indication = null, onClick = gate.onRequest))
            }
        }
        if (generating) {
            FilledTonalIconButton(onClick = onStop, modifier = Modifier.size(34.dp)) {
                Icon(HugeIcons.Stop, contentDescription = stringResource(R.string.stop), modifier = Modifier.size(18.dp))
            }
        }
        Button(
            onClick = ::send,
            enabled = text.isNotBlank(),
            modifier = Modifier.size(34.dp).testTag("floating_chat_send"),
            shape = CircleShape,
            contentPadding = PaddingValues(0.dp),
        ) { GlyphIcon(Glyphs.Send) }
    }
}

private fun FloatingChatUiState.statusIcon(): ImageVector = when {
    error != null -> HugeIcons.Alert01
    pendingTools.isNotEmpty() -> HugeIcons.Wrench01
    hasReply -> HugeIcons.Tick01
    else -> HugeIcons.Sparkles
}

internal fun UIMessagePart.Tool.isAskUserTool(): Boolean =
    toolName == BuiltinToolIds.ASK_USER || toolName == AcpParts.ASK_QUESTION

@Composable
private fun FloatingChatUiState.statusText(): String {
    // CLI 回合在生成中途等审批，有待审批的就先说这个，免得以为卡住了
    when {
        pendingTools.any { it.isAskUserTool() } ->
            return stringResource(R.string.floating_chat_status_awaiting_answer)
        pendingTools.isNotEmpty() -> return stringResource(R.string.floating_chat_status_awaiting_approval)
        compressing -> return stringResource(R.string.chat_page_compressing)
    }
    if (!generating) {
        return when {
            error != null -> workspaceErrorResource(error.error.message)?.let { stringResource(it) }
                ?: error.title ?: error.error.message ?: stringResource(R.string.floating_chat_status_failed)
            stopReason != null -> stringResource(stopReason.labelRes())
            hasReply -> stringResource(R.string.floating_chat_status_done)
            else -> stringResource(R.string.floating_chat_status_idle)
        }
    }
    // 网络重试等提示优先
    processingStatus?.let { return it }
    return when (phase) {
        is GenerationPhase.RunningTool -> stringResource(R.string.notification_live_update_tool, phase.toolName)
        is GenerationPhase.Thinking -> stringResource(R.string.notification_live_update_thinking)
        is GenerationPhase.Writing -> stringResource(R.string.notification_live_update_writing)
        GenerationPhase.Waiting -> stringResource(R.string.notification_live_update_title)
    }
}

/** 预览只要末尾，而且要从行首开始，避免第一行是半截 */
internal fun previewTail(text: String): String {
    if (text.length <= PREVIEW_MAX_CHARS) return text
    val tail = text.takeLast(PREVIEW_MAX_CHARS)
    val lineStart = tail.indexOf('\n')
    return if (lineStart in 0 until tail.length - 1) tail.substring(lineStart + 1) else tail
}

/** 这一轮（[since] 之后）让回复失败的最近一个错误；标题生成失败这类不影响回复的不算 */
internal fun turnError(errors: List<ChatError>, conversationId: Uuid, since: Long?): ChatError? =
    since?.let { errors.lastOrNull { it.conversationId == conversationId && it.timestamp >= since && it.affectsReply } }

internal fun resolveSendBlockedReason(
    conversation: Conversation,
    settings: Settings,
    noModelMessage: String,
    noWorkspaceMessage: String,
    noAgentMessage: String,
    isRemoteWorkspace: Boolean = false,
    remoteWorkspaceMessage: String? = null,
    sharedCliAvailable: Boolean = false,
    lockedEmptyWorkspaceMessage: String? = null,
): String? {
    val cli = conversation.cliSession
    return if (cli != null) {
        val primaryWorkspaceId = conversation.effectivePrimaryWorkspaceId(settings)
        val lockedEmpty = conversation.isWorkspaceSelectionCorrupted || conversation.isLockedToEmptyWorkspace
        val hasWorkspaceOrShared = primaryWorkspaceId != null || (!lockedEmpty && sharedCliAvailable)
        when {
            lockedEmpty -> lockedEmptyWorkspaceMessage ?: noWorkspaceMessage
            !hasWorkspaceOrShared -> noWorkspaceMessage
            primaryWorkspaceId != null && isRemoteWorkspace -> remoteWorkspaceMessage ?: noWorkspaceMessage
            CliAgent.find(settings, cli.agentId) == null -> noAgentMessage
            else -> null
        }
    } else {
        val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
        if (settings.findModelById(assistant.chatModelId ?: settings.chatModelId) == null) noModelMessage else null
    }
}

internal class FloatingMessageItemCache {
    private class Entry(
        val messageRef: UIMessage,
        val isStreaming: Boolean,
        val item: FloatingChatMessageItem?,
    )

    private val entries = HashMap<Uuid, Entry>()

    @Synchronized
    fun resolve(
        nodeId: Uuid,
        message: UIMessage,
        isStreaming: Boolean,
        builder: (UIMessage, Boolean) -> FloatingChatMessageItem?,
    ): FloatingChatMessageItem? {
        val cached = entries[nodeId]
        if (cached != null && cached.messageRef === message && cached.isStreaming == isStreaming) {
            return cached.item
        }
        val built = builder(message, isStreaming)
        entries[nodeId] = Entry(message, isStreaming, built)
        return built
    }

    @Synchronized
    fun trimIfNeeded(activeCount: Int) {
        if (entries.size > activeCount + 32) {
            entries.clear()
        }
    }
}

private fun MessageNode.findReply(id: Uuid): UIMessage? {
    for (index in messages.indices) {
        val message = messages[index]
        if (message.id == id) return message
    }
    return null
}

/** 提取整场对话的多轮悬浮展示消息；重新生成早先节点时以正在生成的分支为准并截断后续旧节点 */
internal fun buildFloatingChatMessages(
    conversation: Conversation,
    replyMessageId: Uuid?,
    generating: Boolean,
    cache: FloatingMessageItemCache? = null,
): List<FloatingChatMessageItem> {
    cache?.trimIfNeeded(conversation.messageNodes.size)
    val result = ArrayList<FloatingChatMessageItem>(conversation.messageNodes.size)
    for (node in conversation.messageNodes) {
        val matchedGenerating = if (generating && replyMessageId != null) {
            node.findReply(replyMessageId)
        } else null
        val isStreaming = matchedGenerating != null
        val message = matchedGenerating ?: node.messages.getOrNull(node.selectIndex) ?: continue
        if (!message.isSynthetic && (message.role == MessageRole.USER || message.role == MessageRole.ASSISTANT)) {
            val item = if (cache != null) {
                cache.resolve(node.id, message, isStreaming, ::toFloatingChatMessageItem)
            } else {
                toFloatingChatMessageItem(message, isStreaming)
            }
            if (item != null) result.add(item)
        }
        if (isStreaming) break
    }
    return result
}

private fun toFloatingChatMessageItem(message: UIMessage, isStreaming: Boolean): FloatingChatMessageItem? {
    if (message.isContextCheckpoint) {
        val kind = if (message.isClearContextCheckpoint) ContextCheckpointKind.CLEAR
        else (message.checkpointMeta?.kind ?: ContextCheckpointKind.MANUAL)
        val summary = if (kind == ContextCheckpointKind.CLEAR) "" else message.toText().trim()
        return FloatingChatMessageItem(
            id = message.id,
            role = message.role,
            text = summary,
            checkpointKind = kind,
            isStreaming = isStreaming,
        )
    }

    val text = message.parts
        .filterIsInstance<UIMessagePart.Text>()
        .map { message.displayTextOf(it, streaming = isStreaming).trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n\n")
    val reasoning = if (message.role == MessageRole.ASSISTANT) {
        message.parts
            .filterIsInstance<UIMessagePart.Reasoning>()
            .map { it.reasoning.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
    } else ""

    val attachments = message.parts.mapNotNull { part ->
        when (part) {
            is UIMessagePart.Document -> part.fileName.ifBlank { "file" }
            is UIMessagePart.Image -> "🖼"
            is UIMessagePart.Video -> "🎬"
            is UIMessagePart.Audio -> "🎵"
            else -> null
        }
    }

    val cliCommandOutput = message.parts
        .filter { AcpParts.isLocalCommand(it) }
        .filterIsInstance<UIMessagePart.Tool>()
        .mapNotNull { tool ->
            val command = runCatching {
                JsonInstant.parseToJsonElement(tool.input).jsonObject["command"]?.jsonPrimitive?.contentOrNull
            }.getOrNull()?.trim()
            val out = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }.trim()
            listOfNotNull(
                command?.takeIf { it.isNotEmpty() }?.let { "$ $it" },
                out.takeIf { it.isNotEmpty() },
            ).joinToString("\n").takeIf { it.isNotEmpty() }
        }
        .joinToString("\n\n")
        .takeIf { it.isNotEmpty() }

    val toolStatus = if (message.role == MessageRole.ASSISTANT && text.isEmpty() && reasoning.isEmpty() && cliCommandOutput == null) {
        when (val phase = message.generationPhase()) {
            is GenerationPhase.RunningTool -> phase.toolName
            else -> message.parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()?.let { tool ->
                if (AcpParts.isAcpTool(tool)) AcpParts.titleOf(tool)
                else tool.toolName.substringAfterLast("__")
            }
        }
    } else null

    if (text.isEmpty() && reasoning.isEmpty() && attachments.isEmpty() && cliCommandOutput == null && toolStatus == null) {
        return null
    }
    return FloatingChatMessageItem(
        id = message.id,
        role = message.role,
        text = text,
        reasoning = reasoning,
        attachments = attachments,
        cliCommandOutput = cliCommandOutput,
        toolStatus = toolStatus,
        isStreaming = isStreaming,
    )
}

/** [replyMessageId] 是本轮正在写的助手消息，这一轮还没有输出时为空 */
internal fun buildFloatingChatUiState(
    conversation: Conversation,
    replyMessageId: Uuid?,
    generating: Boolean,
    compressing: Boolean,
    processingStatus: String?,
    queue: MessageQueueState,
    error: ChatError?,
    sendBlockedReason: String? = null,
    includeMessages: Boolean = true,
    messageCache: FloatingMessageItemCache? = null,
): FloatingChatUiState {
    // 不看末尾也不看节点选中的分支：重新生成较早的消息时，后面的节点还在，用户也可能切回了旧回复
    val reply = replyMessageId?.let { id ->
        conversation.messageNodes.firstNotNullOfOrNull { node -> node.findReply(id) }
    }
    val text = reply?.parts?.filterIsInstance<UIMessagePart.Text>()
        ?.map { reply.displayTextOf(it, streaming = true).trim() }
        ?.filter { it.isNotEmpty() }
        ?.joinToString("\n\n")
        .orEmpty()
    val reasoning = reply?.parts?.filterIsInstance<UIMessagePart.Reasoning>()?.lastOrNull()?.reasoning?.trim().orEmpty()
    val pending = conversation.pendingToolRefs
    return FloatingChatUiState(
        conversationId = conversation.id,
        title = conversation.title,
        generating = generating,
        compressing = compressing,
        processingStatus = processingStatus,
        phase = reply?.generationPhase() ?: GenerationPhase.Waiting,
        hasReply = reply != null,
        // 还没写正文时显示思考内容
        preview = previewTail(text.ifEmpty { reasoning }),
        previewIsReasoning = text.isEmpty(),
        // 和 ChatService 判断是否在等审批用同一个条件，否则快速回复会被审批挡住却看不到原因
        pendingTools = pending.map { it.tool },
        pendingToolRefs = pending,
        queuedCount = queue.messages.size,
        queuePaused = queue.paused,
        error = error,
        stopReason = reply?.stopReason,
        isCliSession = conversation.cliSession != null,
        contextAvailable = conversation.cliSession == null || conversation.cliSession.agentId == CliAgent.AGY,
        sendBlockedReason = sendBlockedReason,
        messages = if (includeMessages) {
            buildFloatingChatMessages(conversation, replyMessageId, generating, messageCache)
        } else {
            emptyList()
        },
    )
}
