package me.rerere.rikkihub.ui.pages.chat


import me.rerere.rikkihub.ui.components.ai.label
import me.rerere.rikkihub.ui.components.ai.selectionLabel
import me.rerere.rikkihub.data.datastore.chatEffort
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.focus.focusProperties
import me.rerere.rikkihub.ui.theme.TitleGlyph
import me.rerere.rikkihub.ui.theme.Glyphs
import me.rerere.rikkihub.ui.theme.GlyphIcon
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.finish
import me.rerere.rikkihub.ui.theme.titleSurface
import me.rerere.rikkihub.ui.theme.titleColors
import androidx.compose.ui.graphics.SolidColor
import me.rerere.ai.core.MessageRole
import me.rerere.rikkihub.ui.pages.notes.NoteList
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.ui.floating.assistive.AssistiveBallTopBarButton
import me.rerere.rikkihub.ui.floating.assistive.AssistiveChatCommand
import androidx.compose.ui.platform.LocalContext
import androidx.activity.ComponentActivity
import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import me.rerere.ai.ui.UIMessage
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.size
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.data.datastore.ChatScrollMode
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.ui.pages.chat.cli.CliSessionSheet
import me.rerere.rikkihub.ui.pages.chat.cli.CliSheetMode
import me.rerere.rikkihub.ui.pages.chat.cli.canCompactFreehand
import me.rerere.rikkihub.ui.pages.chat.cli.CliCommandHint
import me.rerere.rikkihub.ui.pages.chat.cli.defaultCliSheetModeForTarget
import me.rerere.rikkihub.ui.pages.chat.cli.rememberCliSlashProvider
import me.rerere.rikkihub.ui.pages.chat.cli.rememberCompactDecision
import me.rerere.rikkihub.ui.pages.chat.cli.CliBarState
import me.rerere.rikkihub.ui.pages.chat.cli.CliModelCapsule
import me.rerere.rikkihub.ui.pages.chat.cli.CliTopBarButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.foundation.layout.absolutePadding
import me.rerere.rikkihub.ui.context.MaterialPage
import me.rerere.rikkihub.ui.context.TabletRail
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.ui.workspaceErrorResource
import me.rerere.rikkihub.ui.components.ui.toast.ToastAction
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.MessageMultiple02
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.context.LocalHomeTwoPaneDetail
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.components.ai.assistantNameFallback
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.ui.components.message.LocalActiveCharacter
import me.rerere.rikkihub.ui.components.message.tools.ContextDisplayToggle
import me.rerere.rikkihub.ui.components.message.tools.LocalContextDisplayToggle
import me.rerere.rikkihub.ui.components.message.tools.LocalOpenWorkingCopy
import me.rerere.rikkihub.ui.components.message.LocalTavernViewEnabled
import me.rerere.rikkihub.data.ai.tavern.linkedTavernSources
import me.rerere.rikkihub.data.ai.tavern.scriptItems
import me.rerere.rikkihub.ui.components.message.DiceActions
import me.rerere.rikkihub.ui.components.message.LocalDiceActions
import me.rerere.rikkihub.ui.components.message.LocalQubaguActions
import me.rerere.rikkihub.ui.components.message.QubaguActions
import me.rerere.rikkihub.ui.components.message.EditedFilePreview
import me.rerere.rikkihub.ui.components.message.WorkspacePreviewRequest
import me.rerere.rikkihub.data.workspace.workspaceImageContext
import me.rerere.rikkihub.ui.context.LocalWorkspaceImages
import me.rerere.rikkihub.ui.context.rememberSafeUriHandler
import androidx.compose.ui.platform.LocalUriHandler
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.board.BoardCharacterPackBridge
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.automaticCollaboration
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.data.board.BundledBoardInfo
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.ui.components.richtext.LocalChatWorkspaceId
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.codex.CodexSessions
import me.rerere.rikkihub.data.codex.CodexAccountRepository
import me.rerere.rikkihub.data.codex.previewModel
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.datastore.getCurrentAssistant
import me.rerere.rikkihub.data.datastore.getSelectedASRProvider
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.isLockedToEmptyWorkspace
import me.rerere.rikkihub.data.model.lastContextTokens
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.message.MutableTurnSource
import me.rerere.rikkihub.ui.components.message.TurnSource
import me.rerere.rikkihub.data.repository.CharacterRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.data.model.ReplyPoint
import me.rerere.rikkihub.service.TurnOutcome
import me.rerere.rikkihub.service.TurnOutcomeKind
import me.rerere.rikkihub.service.CompressState
import me.rerere.rikkihub.service.CompressStatus
import me.rerere.rikkihub.service.CompressOrigin
import me.rerere.rikkihub.service.CompressErrorCodes
import me.rerere.rikkihub.service.CompressRejectedException
import me.rerere.rikkihub.service.CompressRequest
import me.rerere.rikkihub.service.CompressSuggestion
import me.rerere.rikkihub.service.ContextCheckpointRecord
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.excludedAgyQuestion
import me.rerere.rikkihub.service.agyQuestion
import me.rerere.rikkihub.service.agyFollowing
import me.rerere.rikkihub.service.isAgyLocalCommand
import me.rerere.rikkihub.service.ContextMeter
import me.rerere.rikkihub.service.contextMeter
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.service.affectedByEdit
import me.rerere.rikkihub.service.canClearContext
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.service.listContextRecords
import me.rerere.rikkihub.ui.components.ai.CompressContextDialog
import me.rerere.rikkihub.ui.components.ai.CompressReviewDialog
import me.rerere.rikkihub.ui.components.ai.ContextRecordsSheet
import me.rerere.rikkihub.ui.components.ai.ContextUsageBreakdownSheet
import me.rerere.rikkihub.ui.components.ai.compressResultMetaLine
import me.rerere.rikkihub.ui.components.ai.ChatAttachmentPickerActions
import me.rerere.rikkihub.ui.components.ai.AssistantSwitchSheet
import me.rerere.rikkihub.ui.components.ai.ChatInput
import me.rerere.rikkihub.ui.components.ai.TavernScriptControls
import me.rerere.rikkihub.ui.components.message.tools.isRunningCommand
import me.rerere.rikkihub.ui.components.ai.ChatInputTools
import me.rerere.rikkihub.ui.components.ai.ComposerHeaderAction
import me.rerere.rikkihub.ui.components.ai.FilesPicker
import me.rerere.rikkihub.ui.components.ai.InjectionQuickConfigSheet
import me.rerere.rikkihub.ui.components.ai.SearchMode
import me.rerere.rikkihub.ui.components.ai.SearchPickerSheet
import me.rerere.rikkihub.ui.components.ai.currentSearchMode
import me.rerere.rikkihub.ui.components.ai.nextSearchModeOnToggle
import me.rerere.rikkihub.ui.components.ai.supportsBuiltInSearch
import me.rerere.rikkihub.service.AttachedSendState
import me.rerere.rikkihub.service.WorkspaceTarget
import me.rerere.rikkihub.service.workspaceTarget
import me.rerere.rikkihub.ui.hooks.WorkspaceSelection
import me.rerere.rikkihub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkihub.ui.hooks.rememberSharedPreferenceString
import me.rerere.rikkihub.data.ai.polish.PromptPolishException
import me.rerere.rikkihub.data.datastore.mergeObjectEdits
import me.rerere.rikkihub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkihub.ui.components.ai.rememberChatAttachmentPickerActions
import me.rerere.rikkihub.claudelife.rememberCacheWarmPlaceholder
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.LocalASRState
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.chat.board.BoardBackgroundLayer
import me.rerere.rikkihub.ui.pages.chat.board.BoardDock
import me.rerere.rikkihub.ui.pages.chat.board.BoardFloatWindow
import me.rerere.rikkihub.ui.pages.chat.board.BoardSheet
import me.rerere.rikkihub.ui.pages.chat.board.BoardSheetLayer
import me.rerere.rikkihub.ui.pages.chat.board.ChatBoard
import me.rerere.rikkihub.ui.pages.chat.board.StewardInputBar
import me.rerere.rikkihub.ui.pages.chat.board.StewardDisplayItem
import me.rerere.rikkihub.ui.pages.chat.board.StewardHistory
import me.rerere.rikkihub.ui.pages.chat.board.StewardPane
import me.rerere.rikkihub.ui.pages.chat.board.boardDoubleTap
import me.rerere.rikkihub.ui.pages.chat.board.rememberChatBoard
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.hooks.LocalInsertionDraft
import me.rerere.rikkihub.ui.hooks.ReplyNote
import me.rerere.rikkihub.ui.components.richtext.LocalSelectionActions
import me.rerere.rikkihub.ui.components.richtext.SelectedText
import me.rerere.rikkihub.ui.components.richtext.SelectionActions
import me.rerere.rikkihub.ui.context.TabletSession
import me.rerere.rikkihub.ui.hooks.EditStateContent
import me.rerere.rikkihub.ui.hooks.useEditState
import me.rerere.rikkihub.utils.base64Decode
import me.rerere.rikkihub.utils.writeClipboardText
import me.rerere.rikkihub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid
import me.rerere.rikkihub.ui.theme.ReadingSurface
import me.rerere.rikkihub.ui.theme.ReadingScene
import me.rerere.rikkihub.ui.theme.ReadingPanel
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.readingPreset
import me.rerere.rikkihub.ui.theme.hasReadingBackdrop
import me.rerere.ai.ui.displayTextOf
import androidx.compose.runtime.key
import androidx.compose.ui.unit.IntSize

internal class LiveRow(
    val nodeId: Uuid,
    val isNotice: Boolean,
    initial: MessageNode,
) {
    val state: MutableState<MessageNode> = mutableStateOf(initial)
}

internal fun isSameStructuralPathPrefix(
    seenPathIds: List<Pair<Uuid, Uuid>>,
    currentNodes: List<MessageNode>,
): Boolean {
    if (currentNodes.size < seenPathIds.size) return false
    for (i in seenPathIds.indices) {
        val (nodeId, messageId) = seenPathIds[i]
        val node = currentNodes[i]
        if (node.id != nodeId || node.currentMessage.id != messageId) return false
    }
    return true
}

internal fun verifyForkPrefixUnchanged(
    seenPrefixIds: List<Pair<Uuid, Uuid>>,
    targetNodeId: Uuid,
    targetMessageId: Uuid,
    currentNodes: List<MessageNode>,
): Boolean {
    if (seenPrefixIds.isEmpty()) {
        return currentNodes.any { it.id == targetNodeId && it.currentMessage.id == targetMessageId }
    }
    if (!isSameStructuralPathPrefix(seenPrefixIds, currentNodes)) return false
    val last = seenPrefixIds.last()
    return last.first == targetNodeId && last.second == targetMessageId
}

private val DefaultChatSizeInfo = ConversationSizeInfo(
    nodeCount = 0,
    lastAssistantInputTokens = 0,
    exceedNodeCountThreshold = false,
    exceedInputTokenThreshold = false,
    showWarning = false,
)

private fun computeChatSizeInfo(conversation: Conversation): ConversationSizeInfo {
    val nodeCount = conversation.messageNodes.size
    if (nodeCount <= MESSAGE_NODE_WARNING_THRESHOLD) return DefaultChatSizeInfo
    val lastAssistantInputTokens = conversation.lastContextTokens()?.let {
        conversation.messageNodes.lastOrNull { it.currentMessage.role == MessageRole.ASSISTANT }
            ?.currentMessage
            ?.lastRequestUsage()?.promptTokens
    } ?: 0
    val exceedInputTokenThreshold = lastAssistantInputTokens > LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD
    return ConversationSizeInfo(
        nodeCount = nodeCount,
        lastAssistantInputTokens = lastAssistantInputTokens,
        exceedNodeCountThreshold = true,
        exceedInputTokenThreshold = exceedInputTokenThreshold,
        showWarning = exceedInputTokenThreshold,
    )
}

private fun projectChatHeader(conversation: Conversation): Conversation =
    conversation.copy(messageNodes = emptyList())

private fun nodeHasPendingTool(node: MessageNode?): Boolean =
    node?.currentMessage?.parts.orEmpty().any { it is UIMessagePart.Tool && it.isPending }

private fun nodeHasRunningCommand(node: MessageNode?): Boolean =
    node?.currentMessage?.parts.orEmpty().any { it is UIMessagePart.Tool && it.isRunningCommand }

private fun nodeHasTools(node: MessageNode?): Boolean =
    node?.currentMessage?.getTools()?.isNotEmpty() == true

private fun computeVisibleIndexMap(nodes: List<MessageNode>): Map<Int, Int> = buildMap(nodes.size) {
    var visibleIndex = 0
    for (i in nodes.indices) {
        if (!nodes[i].currentMessage.isNoticeOnly()) {
            put(i, visibleIndex++)
        }
    }
}

private fun prefixNodesIdentical(a: List<MessageNode>, b: List<MessageNode>, count: Int): Boolean {
    if (a === b) return true
    for (i in 0 until count) {
        if (a[i] !== b[i]) return false
    }
    return true
}

/**
 * 页面作用域的结构/正文隔离状态容器：
 * 50Hz 流式期间仅原位更新活跃尾行的 [LiveRow.state] 与离散结构布尔值，
 * 避免 [ChatPage]、[ChatPageContent]、[ChatList] 及全部历史消息行重组。
 */
internal class ChatRows(
    initial: Conversation,
    initialLoadingJob: Job? = null,
    initialReplyMessageId: Uuid? = null,
    initialContextDisplay: ContextDisplay = ContextDisplay(),
) {
    @Volatile
    private var latestFull: Conversation = initial

    private var prevHistoryCount: Int = 0

    var contextDisplay: ContextDisplay by mutableStateOf(initialContextDisplay)
        private set

    var showOriginalContext: Boolean by mutableStateOf(false)
        private set

    var expandedCollapsedGroups: Set<Uuid> by mutableStateOf(emptySet())
        private set

    var expandedOriginalPartsByMsg: Map<Uuid, Set<Int>> by mutableStateOf(emptyMap())
        private set

    var expandedCollapsedRunsByMsg: Map<Uuid, Set<Int>> by mutableStateOf(emptyMap())
        private set

    var displayProjection: ChatDisplayProjection? by mutableStateOf(null)
        private set

    val effectiveContextDisplay: ContextDisplay
        get() = if (showOriginalContext) ContextDisplay() else contextDisplay

    var header: Conversation by mutableStateOf(projectChatHeader(initial))
        private set

    var draftOwner: ChatDraft.Owner by mutableStateOf(initial.draftOwner)
        private set

    var visibleHistory: List<MessageNode> by mutableStateOf(emptyList())
        private set

    var liveRow: LiveRow? by mutableStateOf(null)
        private set

    var structuralVisibleNodes: List<MessageNode> by mutableStateOf(emptyList())
        private set

    var structuralConversation: Conversation by mutableStateOf(initial)
        private set

    var visibleIndexByOriginalIndex: Map<Int, Int> by mutableStateOf(emptyMap())
        private set

    var structuralPathIds: List<Pair<Uuid, Uuid>> by mutableStateOf(emptyList())
        private set

    var hasPendingApproval: Boolean by mutableStateOf(initial.hasPendingApproval)
        private set

    var tailHasPendingTool: Boolean by mutableStateOf(nodeHasPendingTool(initial.messageNodes.lastOrNull()))
        private set

    var tailHasRunningCommand: Boolean by mutableStateOf(nodeHasRunningCommand(initial.messageNodes.lastOrNull()))
        private set

    var tailHasTools: Boolean by mutableStateOf(nodeHasTools(initial.messageNodes.lastOrNull()))
        private set

    var lastSelectedMessageId: Uuid? by mutableStateOf(initial.messageNodes.lastOrNull()?.currentMessage?.id)
        private set

    var latestUserMessageId: Uuid? by mutableStateOf(
        initial.messageNodes.lastOrNull { it.currentMessage.role == MessageRole.USER }
            ?.currentMessage?.takeUnless { it.literalInput }?.id
    )
        private set

    var hasMessages: Boolean by mutableStateOf(initial.messageNodes.isNotEmpty())
        private set

    var canClearMainContext: Boolean by mutableStateOf(canClearContext(initial.messageNodes))
        private set

    var replyPathKey: String by mutableStateOf(initial.replyPathKey)
        private set

    var selectedBranch: String by mutableStateOf(initial.selectedBranch)
        private set

    var sizeInfo: ConversationSizeInfo by mutableStateOf(computeChatSizeInfo(initial))
        private set

    var loadingJob: Job? by mutableStateOf(initialLoadingJob)
        private set

    var replyMessageId: Uuid? by mutableStateOf(initialReplyMessageId)
        private set

    private val mutableTurnSource = MutableTurnSource(
        conversationId = initial.id,
        generation = initial.generation,
        initialNodes = initial.messageNodes,
        sourceKind = "main",
    )

    val turnSource: TurnSource
        get() = mutableTurnSource

    init {
        applyStructural(initial, initialLoadingJob, initialReplyMessageId, isInit = true)
    }

    fun currentFullConversation(): Conversation = latestFull

    fun currentAllNodes(): List<MessageNode> = latestFull.messageNodes

    fun currentVisibleNodes(): List<MessageNode> {
        val currentLive = liveRow
        return if (currentLive == null || currentLive.isNotice) {
            visibleHistory
        } else {
            ArrayList<MessageNode>(visibleHistory.size + 1).apply {
                addAll(visibleHistory)
                add(currentLive.state.value)
            }
        }
    }

    fun totalRowCount(): Int {
        val proj = displayProjection
        if (proj != null) return proj.totalRowCount
        val currentLive = liveRow
        return visibleHistory.size + if (currentLive != null && !currentLive.isNotice) 1 else 0
    }

    fun lastMessageRowIndex(): Int {
        val proj = displayProjection
        if (proj != null) return proj.lastMessageRowIndex
        return totalRowCount() - 1
    }

    data class ResolvedRowTarget(val rowIndex: Int, val isCollapsedHeader: Boolean)

    fun nodeAtRowIndex(rowIndex: Int): MessageNode? {
        val proj = displayProjection
        if (proj != null) {
            return proj.nodeAtRowIndex(rowIndex, liveRow?.takeUnless { it.isNotice }?.state?.value)
        }
        return structuralVisibleNodes.getOrNull(rowIndex)
    }

    fun anchorForSave(rowIndex: Int, expectedKey: Any?): Pair<MessageNode, Boolean>? {
        if (expectedKey == null) return null
        val proj = displayProjection
        if (proj != null) {
            return proj.anchorNodeForRow(rowIndex, expectedKey, liveRow?.takeUnless { it.isNotice }?.state?.value)
        }
        return structuralVisibleNodes.getOrNull(rowIndex)
            ?.takeIf { it.id == expectedKey }
            ?.let { it to true }
    }

    fun sampleNodeAtRow(rowIndex: Int): MessageNode? {
        val proj = displayProjection
        if (proj != null) {
            return proj.sampleNodeAtRow(rowIndex, liveRow?.takeUnless { it.isNotice }?.state?.value)
        }
        return structuralVisibleNodes.getOrNull(rowIndex)
    }

    fun rowIndexOfNode(nodeId: Uuid): Int {
        val proj = displayProjection
        if (proj != null) return proj.rowIndexByNodeId[nodeId] ?: -1
        return structuralVisibleNodes.indexOfFirst { it.id == nodeId }
    }

    fun rowIndexOfMessage(messageId: Uuid): Int {
        val proj = displayProjection
        if (proj != null) return proj.rowIndexByMessageId[messageId] ?: -1
        return structuralVisibleNodes.indexOfFirst { it.currentMessage.id == messageId }
    }

    fun resolveNodeRow(nodeId: Uuid, fallbackIndex: Int = -1): ResolvedRowTarget {
        val proj = displayProjection
        if (proj != null) {
            val rowIdx = proj.rowIndexByNodeId[nodeId] ?: fallbackIndex
            val isCollapsed = rowIdx >= 0 && proj.historyRows.getOrNull(rowIdx) is ChatDisplayRow.CollapsedGroupHeader
            return ResolvedRowTarget(rowIdx, isCollapsed)
        }
        val idx = structuralVisibleNodes.indexOfFirst { it.id == nodeId }
        return ResolvedRowTarget(if (idx >= 0) idx else fallbackIndex, false)
    }

    fun resolveNodeRow(nodes: List<MessageNode>, nodeIndex: Int): ResolvedRowTarget {
        val nodeId = nodes.getOrNull(nodeIndex)?.id ?: return ResolvedRowTarget(nodeIndex, false)
        return resolveNodeRow(nodeId, fallbackIndex = nodeIndex)
    }

    private fun buildProjectionFor(
        nodes: List<MessageNode>,
        historyCount: Int,
        activeLive: LiveRow?,
        display: ContextDisplay,
        expandedGroups: Set<Uuid>,
    ): ChatDisplayProjection? {
        if (display.isEmpty) return null
        val live = activeLive?.takeUnless { it.isNotice }
        return buildChatDisplayProjection(
            allNodes = nodes,
            historyCount = historyCount,
            display = display,
            expandedGroups = expandedGroups,
            liveNode = live?.state?.value,
            liveOriginalIndex = if (live != null) nodes.lastIndex else -1,
        )
    }

    fun toggleCollapsedGroup(anchorNodeId: Uuid) {
        val nextExpanded = if (anchorNodeId in expandedCollapsedGroups) {
            expandedCollapsedGroups - anchorNodeId
        } else {
            expandedCollapsedGroups + anchorNodeId
        }
        val nodes = latestFull.messageNodes
        val nextProj = buildProjectionFor(nodes, prevHistoryCount, liveRow, effectiveContextDisplay, nextExpanded)
        val nextVisibleMap = nextProj?.rowIndexByOriginalIndex ?: computeVisibleIndexMap(nodes)
        Snapshot.withMutableSnapshot {
            expandedCollapsedGroups = nextExpanded
            displayProjection = nextProj
            if (visibleIndexByOriginalIndex != nextVisibleMap) visibleIndexByOriginalIndex = nextVisibleMap
        }
    }

    fun toggleOriginalPart(messageId: Uuid, partIndex: Int) {
        val current = expandedOriginalPartsByMsg[messageId].orEmpty()
        val next = if (partIndex in current) current - partIndex else current + partIndex
        expandedOriginalPartsByMsg = if (next.isEmpty()) {
            expandedOriginalPartsByMsg - messageId
        } else {
            expandedOriginalPartsByMsg + (messageId to next)
        }
    }

    fun toggleCollapsedPartRun(messageId: Uuid, firstPartIndex: Int) {
        val current = expandedCollapsedRunsByMsg[messageId].orEmpty()
        val next = if (firstPartIndex in current) current - firstPartIndex else current + firstPartIndex
        expandedCollapsedRunsByMsg = if (next.isEmpty()) {
            expandedCollapsedRunsByMsg - messageId
        } else {
            expandedCollapsedRunsByMsg + (messageId to next)
        }
    }

    /**
     * 搜索命中、目录、引用跳转目标落在收起处或已精简正文里时，自动展开/切回原文，并返回目标屏幕行下标。
     */
    fun revealForJump(
        nodeId: Uuid? = null,
        messageId: Uuid? = null,
        partIndex: Int? = null,
        revealAllParts: Boolean = false,
    ): Int {
        val proj = displayProjection
        if (proj == null) {
            val visible = currentVisibleNodes()
            if (nodeId != null) {
                val byNode = visible.indexOfFirst { it.id == nodeId }
                if (byNode >= 0) return byNode
            }
            if (messageId != null) {
                return visible.indexOfFirst { it.currentMessage.id == messageId }
            }
            return -1
        }

        val groupAnchor = nodeId?.let { proj.collapsedGroupByNodeId[it] }
            ?: messageId?.let { proj.collapsedGroupByMessageId[it] }
        var nextExpandedGroups = expandedCollapsedGroups
        var nextProj = proj
        var changedProjection = false
        if (groupAnchor != null && groupAnchor !in nextExpandedGroups) {
            nextExpandedGroups = nextExpandedGroups + groupAnchor
            val nodes = latestFull.messageNodes
            nextProj = buildProjectionFor(nodes, prevHistoryCount, liveRow, effectiveContextDisplay, nextExpandedGroups) ?: proj
            changedProjection = true
        }

        val targetNode = latestFull.messageNodes.firstOrNull { n ->
            (nodeId != null && n.id == nodeId) || (messageId != null && n.currentMessage.id == messageId)
        }
        var nextOrigParts = expandedOriginalPartsByMsg
        var nextCollapsedRuns = expandedCollapsedRunsByMsg
        var changedParts = false
        if (targetNode != null) {
            val msg = targetNode.currentMessage
            val marks = effectiveContextDisplay.parts[msg.id.toString()]
            if (marks != null) {
                val decision = resolvePartRevealForJump(
                    parts = msg.parts,
                    partMarks = marks,
                    targetPartIndex = partIndex,
                    revealAll = revealAllParts,
                )
                if (decision.originalTextParts.isNotEmpty()) {
                    val merged = nextOrigParts[msg.id].orEmpty() + decision.originalTextParts
                    if (merged != nextOrigParts[msg.id]) {
                        nextOrigParts = nextOrigParts + (msg.id to merged)
                        changedParts = true
                    }
                }
                if (decision.collapsedRuns.isNotEmpty()) {
                    val merged = nextCollapsedRuns[msg.id].orEmpty() + decision.collapsedRuns
                    if (merged != nextCollapsedRuns[msg.id]) {
                        nextCollapsedRuns = nextCollapsedRuns + (msg.id to merged)
                        changedParts = true
                    }
                }
            }
        }

        if (changedProjection || changedParts) {
            Snapshot.withMutableSnapshot {
                if (changedProjection) {
                    expandedCollapsedGroups = nextExpandedGroups
                    displayProjection = nextProj
                    if (visibleIndexByOriginalIndex != nextProj.rowIndexByOriginalIndex) {
                        visibleIndexByOriginalIndex = nextProj.rowIndexByOriginalIndex
                    }
                }
                if (changedParts) {
                    expandedOriginalPartsByMsg = nextOrigParts
                    expandedCollapsedRunsByMsg = nextCollapsedRuns
                }
            }
        }

        return (nodeId?.let { nextProj.rowIndexByNodeId[it] }
            ?: messageId?.let { nextProj.rowIndexByMessageId[it] })
            ?: -1
    }

    fun applyContextDisplayWithAnchor(
        nextDisplay: ContextDisplay,
        nextShowOriginal: Boolean,
        listState: LazyListState,
        reading: ChatReadingPosition?,
    ) {
        val normalizedShowOriginal = if (nextDisplay.isEmpty) false else nextShowOriginal
        if (nextDisplay == contextDisplay && normalizedShowOriginal == showOriginalContext) return

        val oldProj = displayProjection
        val layoutInfo = listState.layoutInfo
        val firstItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == listState.firstVisibleItemIndex }
        val anchor = if (firstItem != null && reading?.hasPinOrPadding != true) {
            captureChatScrollAnchor(
                atBottom = reading?.isEffectivelyAtBottom(listState) ?: listState.isAtChatBottom(),
                canScrollBackward = listState.canScrollBackward,
                firstVisibleKey = firstItem.key,
                firstVisibleOffset = listState.firstVisibleItemScrollOffset,
                oldProjection = oldProj,
            )
        } else null

        val nodes = latestFull.messageNodes
        val nextEffective = if (normalizedShowOriginal) ContextDisplay() else nextDisplay
        val nextExpandedGroups = if (nextDisplay.isEmpty) emptySet() else expandedCollapsedGroups
        val nextOrigParts = if (nextDisplay.isEmpty) emptyMap() else expandedOriginalPartsByMsg
        val nextCollapsedRuns = if (nextDisplay.isEmpty) emptyMap() else expandedCollapsedRunsByMsg
        val nextProj = buildProjectionFor(nodes, prevHistoryCount, liveRow, nextEffective, nextExpandedGroups)
        val nextVisibleMap = nextProj?.rowIndexByOriginalIndex ?: computeVisibleIndexMap(nodes)

        Snapshot.withMutableSnapshot {
            contextDisplay = nextDisplay
            showOriginalContext = normalizedShowOriginal
            expandedCollapsedGroups = nextExpandedGroups
            expandedOriginalPartsByMsg = nextOrigParts
            expandedCollapsedRunsByMsg = nextCollapsedRuns
            displayProjection = nextProj
            if (visibleIndexByOriginalIndex != nextVisibleMap) visibleIndexByOriginalIndex = nextVisibleMap
        }

        if (anchor != null) {
            val target = resolveScrollTargetAfterDisplayChange(
                anchor = anchor,
                newProjection = nextProj,
                plainVisibleNodes = currentVisibleNodes(),
            )
            if (target != null) {
                if (target.toBottom) {
                    listState.requestScrollToItem(target.rowIndex + 5)
                } else {
                    listState.requestScrollToItem(target.rowIndex, target.offset)
                }
            }
        }
    }

    fun messageHasTools(messageId: Uuid): Boolean {
        if (messageId == lastSelectedMessageId) return tailHasTools
        return latestFull.getMessageNodeByMessageId(messageId)?.currentMessage?.getTools()?.isNotEmpty() == true
    }

    fun accept(full: Conversation, job: Job?, replyId: Uuid?) {
        val prevFull = latestFull
        val prevNodes = prevFull.messageNodes
        val nodes = full.messageNodes
        val tail = nodes.lastOrNull()
        val loading = job != null
        val shouldHaveLiveTail = loading && tail != null &&
            (tail.currentMessage.id == replyId || (replyId == null && tail.currentMessage.role == MessageRole.ASSISTANT))
        val currentLive = liveRow
        val nextHeader = projectChatHeader(full)

        val fastPath = shouldHaveLiveTail &&
            currentLive != null &&
            tail != null &&
            nodes.size == prevNodes.size &&
            nodes.isNotEmpty() &&
            tail.id == currentLive.nodeId &&
            tail.currentMessage.id == prevNodes[nodes.lastIndex].currentMessage.id &&
            tail.selectIndex == prevNodes[nodes.lastIndex].selectIndex &&
            tail.messages.size == prevNodes[nodes.lastIndex].messages.size &&
            tail.currentMessage.isNoticeOnly() == currentLive.isNotice &&
            prefixNodesIdentical(prevNodes, nodes, nodes.lastIndex) &&
            nextHeader == header &&
            full.draftOwner == draftOwner

        if (fastPath) {
            val nextPendingApproval = full.hasPendingApproval
            val nextTailPendingTool = nodeHasPendingTool(tail)
            val nextTailRunningCmd = nodeHasRunningCommand(tail)
            val nextTailHasTools = nodeHasTools(tail)
            val nextCanClear = canClearContext(nodes)
            val nextSizeInfo = if (nodes.size > MESSAGE_NODE_WARNING_THRESHOLD) computeChatSizeInfo(full) else sizeInfo
            latestFull = full
            mutableTurnSource.update(full.id, full.generation, nodes)
            Snapshot.withMutableSnapshot {
                currentLive.state.value = tail
                if (hasPendingApproval != nextPendingApproval) hasPendingApproval = nextPendingApproval
                if (tailHasPendingTool != nextTailPendingTool) tailHasPendingTool = nextTailPendingTool
                if (tailHasRunningCommand != nextTailRunningCmd) tailHasRunningCommand = nextTailRunningCmd
                if (tailHasTools != nextTailHasTools) tailHasTools = nextTailHasTools
                if (canClearMainContext != nextCanClear) canClearMainContext = nextCanClear
                if (sizeInfo != nextSizeInfo) sizeInfo = nextSizeInfo
                if (loadingJob !== job) loadingJob = job
                if (replyMessageId != replyId) replyMessageId = replyId
            }
            return
        }

        applyStructural(full, job, replyId, isInit = false, precomputedHeader = nextHeader)
    }

    private fun applyStructural(
        full: Conversation,
        job: Job?,
        replyId: Uuid?,
        isInit: Boolean,
        precomputedHeader: Conversation = projectChatHeader(full),
    ) {
        val prevNodes = latestFull.messageNodes
        val nodes = full.messageNodes
        val tail = nodes.lastOrNull()
        val loading = job != null
        val shouldHaveLiveTail = loading && tail != null &&
            (tail.currentMessage.id == replyId || (replyId == null && tail.currentMessage.role == MessageRole.ASSISTANT))
        val tailIsNotice = tail?.currentMessage?.isNoticeOnly() == true
        val existingLive = liveRow
        val nextLiveRow = if (shouldHaveLiveTail && tail != null) {
            if (existingLive != null && existingLive.nodeId == tail.id && existingLive.isNotice == tailIsNotice) {
                existingLive
            } else {
                LiveRow(nodeId = tail.id, isNotice = tailIsNotice, initial = tail)
            }
        } else {
            null
        }

        val historyCount = if (nextLiveRow != null) (nodes.size - 1).coerceAtLeast(0) else nodes.size
        val reuseHistory = !isInit &&
            historyCount == prevHistoryCount &&
            prevNodes.size >= historyCount &&
            prefixNodesIdentical(prevNodes, nodes, historyCount)
        val nextVisibleHistory = if (reuseHistory) {
            visibleHistory
        } else {
            buildList(historyCount) {
                for (i in 0 until historyCount) {
                    val node = nodes[i]
                    if (!node.currentMessage.isNoticeOnly()) add(node)
                }
            }
        }
        val nextStructuralVisible = if (nextLiveRow == null || tail == null || tailIsNotice) {
            nextVisibleHistory
        } else {
            ArrayList<MessageNode>(nextVisibleHistory.size + 1).apply {
                addAll(nextVisibleHistory)
                add(tail)
            }
        }
        val nextProjection = buildProjectionFor(
            nodes = nodes,
            historyCount = historyCount,
            activeLive = nextLiveRow,
            display = effectiveContextDisplay,
            expandedGroups = expandedCollapsedGroups,
        )
        val nextVisibleMap = nextProjection?.rowIndexByOriginalIndex ?: computeVisibleIndexMap(nodes)
        val nextPathIds = nodes.map { it.id to it.currentMessage.id }
        val nextDraftOwner = full.draftOwner
        val nextPendingApproval = full.hasPendingApproval
        val nextTailPendingTool = nodeHasPendingTool(tail)
        val nextTailRunningCmd = nodeHasRunningCommand(tail)
        val nextTailHasTools = nodeHasTools(tail)
        val nextLastSelectedId = tail?.currentMessage?.id
        val nextLatestUserId = nodes.lastOrNull { it.currentMessage.role == MessageRole.USER }
            ?.currentMessage?.takeUnless { it.literalInput }?.id
        val nextHasMessages = nodes.isNotEmpty()
        val nextCanClear = canClearContext(nodes)
        val nextReplyPathKey = full.replyPathKey
        val nextSelectedBranch = full.selectedBranch
        val nextSizeInfo = computeChatSizeInfo(full)

        latestFull = full
        prevHistoryCount = historyCount
        if (!isInit) {
            mutableTurnSource.update(full.id, full.generation, nodes)
        }

        val commit = {
            if (nextLiveRow != null && tail != null) {
                nextLiveRow.state.value = tail
            }
            if (header != precomputedHeader) header = precomputedHeader
            if (draftOwner != nextDraftOwner) draftOwner = nextDraftOwner
            if (visibleHistory !== nextVisibleHistory) visibleHistory = nextVisibleHistory
            if (liveRow !== nextLiveRow) liveRow = nextLiveRow
            structuralVisibleNodes = nextStructuralVisible
            structuralConversation = full
            if (displayProjection != nextProjection) displayProjection = nextProjection
            if (visibleIndexByOriginalIndex != nextVisibleMap) visibleIndexByOriginalIndex = nextVisibleMap
            if (structuralPathIds != nextPathIds) structuralPathIds = nextPathIds
            if (hasPendingApproval != nextPendingApproval) hasPendingApproval = nextPendingApproval
            if (tailHasPendingTool != nextTailPendingTool) tailHasPendingTool = nextTailPendingTool
            if (tailHasRunningCommand != nextTailRunningCmd) tailHasRunningCommand = nextTailRunningCmd
            if (tailHasTools != nextTailHasTools) tailHasTools = nextTailHasTools
            if (lastSelectedMessageId != nextLastSelectedId) lastSelectedMessageId = nextLastSelectedId
            if (latestUserMessageId != nextLatestUserId) latestUserMessageId = nextLatestUserId
            if (hasMessages != nextHasMessages) hasMessages = nextHasMessages
            if (canClearMainContext != nextCanClear) canClearMainContext = nextCanClear
            if (replyPathKey != nextReplyPathKey) replyPathKey = nextReplyPathKey
            if (selectedBranch != nextSelectedBranch) selectedBranch = nextSelectedBranch
            if (sizeInfo != nextSizeInfo) sizeInfo = nextSizeInfo
            if (loadingJob !== job) loadingJob = job
            if (replyMessageId != replyId) replyMessageId = replyId
        }
        if (isInit) {
            commit()
        } else {
            Snapshot.withMutableSnapshot { commit() }
        }
    }
}

@Composable
private fun ChatTTSAutoPlayHost(vm: ChatVM, setting: Settings) {
    if (!setting.displaySetting.autoPlayTTSAfterGeneration) return
    val observed by vm.conversation.collectAsStateWithLifecycle()
    TTSAutoPlay(vm = vm, setting = setting, conversation = observed)
}

private data class PendingRegeneration(
    val message: UIMessage,
    val excluded: Boolean,
    val source: Conversation,
)

private data class PendingMessageEdit(
    val messageId: Uuid,
    val parts: List<UIMessagePart>,
    val checkpoints: List<Uuid>,
    val expectedCurrentId: Uuid?,
)

internal sealed interface ChatResumeAction {
    data object None : ChatResumeAction
    data object ScrollToBottom : ChatResumeAction
    data class RestorePosition(
        val index: Int,
        val offset: Int,
        val restoreTextAnchor: Boolean,
    ) : ChatResumeAction
    data class RestoreLegacyAnchor(val index: Int, val offset: Int) : ChatResumeAction
    data class JumpToIndex(val index: Int) : ChatResumeAction
}

internal fun resolveChatResumeAction(
    position: ChatDraft.Position?,
    anchor: Pair<Int, Int>?,
    nodes: List<MessageNode>,
    replyAnchorIds: Set<Uuid>,
    branchSwitched: Boolean,
    chatListInitialized: Boolean,
    nodeId: Uuid?,
    loading: Boolean,
): ChatResumeAction {
    if (nodes.isEmpty()) return ChatResumeAction.None
    if (position?.atBottom == true) return ChatResumeAction.ScrollToBottom
    if (position != null) {
        val index = nodes.indexOfFirst { it.id == position.node && it.currentMessage.id == position.message }
            .takeIf { it >= 0 } ?: nodes.indexOfFirst { it.id == position.node }
        if (index >= 0) {
            val restoreText = position.text != null &&
                nodes[index].currentMessage.id == position.message &&
                !loading
            return ChatResumeAction.RestorePosition(index, position.offset, restoreText)
        }
    }
    if (anchor != null) {
        return ChatResumeAction.RestoreLegacyAnchor(anchor.first.coerceAtMost(nodes.lastIndex), anchor.second)
    }
    if (branchSwitched) {
        val at = nodes.indexOfLast { it.id in replyAnchorIds }
        return if (at >= 0) ChatResumeAction.JumpToIndex(at) else ChatResumeAction.None
    }
    if (chatListInitialized) {
        val targetIndex = nodeId?.let { target -> nodes.indexOfFirst { it.id == target } } ?: -1
        return if (targetIndex >= 0) ChatResumeAction.JumpToIndex(targetIndex)
        else ChatResumeAction.ScrollToBottom
    }
    return ChatResumeAction.None
}

private enum class RegenHandoverMatch {
    NONE,
    SAME_SOURCE,
    PENDING_LOOKUP,
    MATCHED_COMMIT,
    ENDED_FAILURE,
}

private data class DeferredRegenResume(
    val reading: ChatReadingPosition,
    val mainAnchor: String,
    val branchSwitched: Boolean,
)

private data class LastVisibleChatSnapshot(
    val owner: ChatDraft.Owner,
    val draft: ChatDraft,
    val mainAnchor: String,
    val conversation: Conversation,
    val visibleNodes: List<MessageNode>,
    val reading: ChatReadingPosition,
    val chatRows: ChatRows,
)

@Composable
fun ChatPage(
    id: Uuid,
    text: String?,
    files: List<Uri>,
    nodeId: Uuid? = null,
    characterId: Uuid? = null,
    assistantId: Uuid? = null,
) {
    val drafts = koinViewModel<ChatDraftStore>(viewModelStoreOwner = LocalContext.current as ComponentActivity)
    val vm: ChatVM = koinViewModel(
        key = id.toString(),
        parameters = { parametersOf(id.toString(), characterId, drafts, assistantId) },
    )
    val draftHost = LocalTablet.current
    if (!vm.ready) return
    val chatListState = rememberLazyListState()
    val programmaticScrollCounter = remember(chatListState) { ChatProgrammaticScrollCounter() }
    val activeReading = remember(chatListState) { mutableStateOf<ChatReadingPosition?>(null) }
    val lastRenderedSnapshot = remember(id, chatListState) { mutableStateOf<LastVisibleChatSnapshot?>(null) }
    var visitToken by remember(id, vm, chatListState) { mutableLongStateOf(0L) }
    val lifecycleOwner = LocalLifecycleOwner.current

    fun shouldSkipDirectRegenSourcePositionSave(
        anchor: String,
        targetReading: ChatReadingPosition?,
    ): Boolean {
        if (targetReading?.preservedDirectRegenSourceAnchor == anchor) return true
        val handover = vm.activeRegenHandover ?: return false
        return handover.directAnchor &&
            !handover.userTakenOver &&
            visitToken != 0L &&
            handover.intent.visitToken == visitToken &&
            handover.sourceMainAnchor == anchor
    }

    fun saveVisibleSnapshot(persistDraft: Boolean, persistTablet: Boolean) {
        val snap = lastRenderedSnapshot.value
        val nodes = snap?.visibleNodes ?: vm.workspaceView(vm.conversation.value, vm.settings.value)
            .messageNodes.filterNot { it.currentMessage.isNoticeOnly() }
        val r = snap?.reading ?: activeReading.value
        val conv = snap?.conversation ?: vm.workspaceView(vm.conversation.value, vm.settings.value)
        val anchor = snap?.mainAnchor ?: "main/${conv.replyPathKey}"
        val skipDirectRegenSourceSave = shouldSkipDirectRegenSourcePositionSave(anchor, r)
        val index = chatListState.firstVisibleItemIndex
        val visibleItems = chatListState.layoutInfo.visibleItemsInfo
        val firstItem = visibleItems.firstOrNull { it.index == index }
        val savedAnchor = if (snap != null) {
            snap.chatRows.anchorForSave(index, firstItem?.key)
        } else {
            nodes.getOrNull(index)?.takeIf { it.id == firstItem?.key }?.let { it to true }
        }
        val firstNode = savedAnchor?.first
        val firstOffset = if (savedAnchor?.second == true) chatListState.firstVisibleItemScrollOffset else 0
        val atBottom = r?.isEffectivelyAtBottom(chatListState) ?: chatListState.isAtChatBottom()
        val pinAnchor = r?.persistedPinAnchorNodeId()
        val pinAnchorMsg = r?.persistedPinAnchorMessageId()

        if (persistDraft && snap != null && !skipDirectRegenSourceSave) {
            if (firstNode != null) {
                val current = ChatDraft.Position(
                    firstNode.id,
                    firstNode.currentMessage.id,
                    firstOffset,
                    atBottom,
                    pinAnchorNodeId = pinAnchor,
                    pinAnchorMessageId = pinAnchorMsg,
                )
                snap.draft.savePosition(snap.mainAnchor, index, snap.reading.saved(current))
                drafts.save(vm.conversation.value, snap.draft)
            } else if (atBottom && nodes.isNotEmpty()) {
                val last = nodes.last()
                snap.draft.savePosition(
                    snap.mainAnchor,
                    nodes.lastIndex,
                    ChatDraft.Position(last.id, last.currentMessage.id, 0, atBottom = true),
                )
                drafts.save(vm.conversation.value, snap.draft)
            }
        }
        if (persistTablet && draftHost?.enabled == true && !skipDirectRegenSourceSave && (firstNode != null || atBottom)) {
            draftHost.session.locations[id] = TabletSession.ChatLocation(
                key = firstNode?.id?.toString().orEmpty(),
                offset = if (firstNode != null) firstOffset else 0,
                atBottom = atBottom,
                generation = conv.generation,
                replyPathKey = conv.replyPathKey,
                messageId = firstNode?.currentMessage?.id,
                pinAnchorNodeId = pinAnchor,
                pinAnchorMessageId = pinAnchorMsg,
                assistantId = conv.assistantId,
            )
        }
    }

    // 在 draftOwner 门禁之前持有访问令牌与真实离页/暂停监听，避免草稿交接期间误杀本地滚动意图
    DisposableEffect(id, vm, chatListState, lifecycleOwner) {
        val pageVisible = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            (draftHost?.enabled != true || (draftHost.activeChatId == id && draftHost.chatVisible && !draftHost.leaving))
        if (pageVisible) {
            visitToken = vm.beginPageVisit()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    saveVisibleSnapshot(persistDraft = true, persistTablet = true)
                    val current = visitToken
                    if (current != 0L) {
                        vm.endPageVisit(current)
                        visitToken = 0L
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    val activeNow = draftHost?.enabled != true ||
                        (draftHost.activeChatId == id && draftHost.chatVisible && !draftHost.leaving)
                    if (activeNow && visitToken == 0L) {
                        visitToken = vm.beginPageVisit()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            saveVisibleSnapshot(persistDraft = false, persistTablet = true)
            val current = visitToken
            if (current != 0L) {
                vm.endPageVisit(current)
                visitToken = 0L
            }
        }
    }

    LaunchedEffect(id, draftHost?.enabled, draftHost?.activeChatId, draftHost?.chatVisible, draftHost?.leaving) {
        if (draftHost?.enabled != true) return@LaunchedEffect
        val activeNow = draftHost.activeChatId == id && draftHost.chatVisible && !draftHost.leaving
        if (!activeNow) {
            if (visitToken != 0L) {
                saveVisibleSnapshot(persistDraft = true, persistTablet = true)
                vm.endPageVisit(visitToken)
                visitToken = 0L
            }
        } else if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && visitToken == 0L) {
            visitToken = vm.beginPageVisit()
        }
    }
    val filesManager: FilesManager = koinInject()
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val setting by vm.settings.collectAsStateWithLifecycle()
    val rawContextDisplay by vm.contextDisplay.collectAsStateWithLifecycle()
    val chatRows = remember(id, vm) {
        ChatRows(
            initial = vm.workspaceView(vm.conversation.value, vm.settings.value),
            initialLoadingJob = vm.conversationJob.value,
            initialReplyMessageId = vm.replyMessageId.value,
            initialContextDisplay = vm.contextDisplay.value,
        )
    }
    LaunchedEffect(chatRows, rawContextDisplay) {
        chatRows.applyContextDisplayWithAnchor(
            nextDisplay = rawContextDisplay,
            nextShowOriginal = if (rawContextDisplay.isEmpty) false else chatRows.showOriginalContext,
            listState = chatListState,
            reading = activeReading.value,
        )
    }
    LaunchedEffect(vm, chatRows, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(Dispatchers.Main.immediate) {
                combine(
                    vm.conversation,
                    vm.settings,
                    vm.conversationJob,
                    vm.replyMessageId,
                ) { rawConv, currentSettings, job, replyId ->
                    Triple(vm.workspaceView(rawConv, currentSettings), job, replyId)
                }.collect { (full, job, replyId) ->
                    if (full.draftOwner == vm.draft.owner) {
                        vm.draft.displayed = full
                    }
                    chatRows.accept(full, job, replyId)
                }
            }
        }
    }
    val conversation = chatRows.header
    val currentDraftOwner = chatRows.draftOwner
    if (currentDraftOwner != vm.draft.owner) return
    val structuralVisibleNodes = chatRows.structuralVisibleNodes
    val localScrollIntent by vm.localScrollIntent.collectAsStateWithLifecycle()
    val turnOutcomes by vm.turnOutcomes.collectAsStateWithLifecycle()
    val scrollMode = setting.displaySetting.resolvedChatScrollMode()
    LaunchedEffect(scrollMode) {
        if (scrollMode != ChatScrollMode.PIN_MESSAGE) {
            vm.clearRegenerateHandover()
        }
    }
    val draft = vm.draft
    SideEffect { draft.displayed = chatRows.currentFullConversation() }
    LifecycleResumeEffect(draft) {
        onPauseOrDispose { drafts.save(vm.conversation.value, draft) }
    }
    if (draftHost == null || draftHost.activeChatId == id) {
        LaunchedEffect(vm, conversation.assistantId) { vm.activate() }
    }
    val loadingJob = chatRows.loadingJob
    val waiting by vm.waitState.collectAsStateWithLifecycle()
    val chatWait = remember(vm, waiting) {
        waiting?.let { state ->
            ChatWait(state, if (state.operationId != null && state.runId != null) ({ vm.cancelWait(state) }) else null)
        }
    }
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val replyMessageId = chatRows.replyMessageId
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    val activeCharacter by vm.activeCharacter.collectAsStateWithLifecycle()
    val enableWebSearch by vm.enableWebSearch.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()

    val imMode = navController.isImMode
    val homeTwoPane = LocalHomeTwoPaneDetail.current
    // 新会话发出第一条消息前：经典模式跟随抽屉当前选中的文件夹；IM 模式不套用经典筛选，保留空白草稿自身有效文件夹
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = LocalContext.current as ComponentActivity)
    val drawerFilter by drawerVm.filter.collectAsStateWithLifecycle()
    val drawerBatch by drawerVm.batch.collectAsStateWithLifecycle()
    val selectedFolderId = if (imMode) null else (drawerFilter as? DrawerFilter.Folder)?.id
    LaunchedEffect(imMode, conversation.id, selectedFolderId) {
        vm.updateDraftFolder(selectedFolderId, preserveExisting = imMode)
    }

    val drawerCoordinator = remember { ChatDrawerCoordinator() }
    var drawerOpen by rememberSaveable { mutableStateOf(false) }
    var drawerDragging by remember { mutableStateOf(false) }
    var boardSheetActive by remember { mutableStateOf(false) }
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val assistant = remember(setting.assistants, conversation.assistantId, setting.assistantId) {
        setting.getAssistantById(conversation.assistantId) ?: setting.getCurrentAssistant()
    }
    val effectiveWorkspaceIds = remember(conversation.workspaceSelection, conversation.assistantId, setting.assistants) {
        conversation.effectiveWorkspaceIds(setting).map { it.toString() }
    }
    val workspaceId = effectiveWorkspaceIds.firstOrNull()
    // A new state per conversation/workspace/scope closes the preview; the callback below is keyed on
    // it, so it never keeps writing to the state of a conversation that has since loaded or changed.
    val previewRequestState = remember(
        conversation.id, effectiveWorkspaceIds, conversation.workspaceCwd, conversation.workspaceCwdScoped,
    ) { mutableStateOf<WorkspacePreviewRequest?>(null) }
    var previewRequest by previewRequestState
    var filesOpen by rememberSaveable { mutableStateOf(false) }
    var lastWorkspaceId by rememberSaveable { mutableStateOf(workspaceId) }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(workspaceId, effectiveWorkspaceIds) {
        if (effectiveWorkspaceIds.isEmpty() || ChatWorkspaceSwipe.shouldResetFilesOpen(lastWorkspaceId, workspaceId)) {
            lastWorkspaceId = workspaceId
            filesOpen = false
            drawerCoordinator.release(ChatWorkspaceSwipe.DrawerOwner.Files)
        }
    }

    val rail = draftHost?.split == true
    val isBigScreen = draftHost?.permanentList == true
    val coveredByMaterial = draftHost?.activeChatId == id && !draftHost.chatVisible && draftHost.rightVisible
    // Only the phone's modal drawers/previews own focus. Switching the tablet's list and rail leaves the IME alone.
    LaunchedEffect(drawerOpen, drawerDragging, filesOpen, previewRequest != null, rail, isBigScreen, coveredByMaterial) {
        if (coveredByMaterial) return@LaunchedEffect
        if (previewRequest != null || filesOpen || (drawerOpen || drawerDragging) && !rail && !isBigScreen) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    LaunchedEffect(filesOpen) {
        if (filesOpen && drawerOpen) {
            drawerOpen = false
        }
    }

    if (draftHost != null && draftHost.activeChatId == id) {
        val path = remember(chatRows.structuralPathIds) { chatRows.structuralPathIds.map { it.second } }
        SideEffect {
            draftHost.messagePath = path
            draftHost.workspace = workspaceId
            draftHost.workspaceIds = effectiveWorkspaceIds
            draftHost.overlay = !coveredByMaterial && (drawerOpen || drawerDragging || filesOpen)
            draftHost.closeDrawer = { drawerOpen = false }
        }
        BackHandler(draftHost.shown && !draftHost.rightBack) { draftHost.close() }
    }

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen, coveredByMaterial) {
        if (isBigScreen || coveredByMaterial) {
            drawerOpen = false
            drawerDragging = false
            drawerCoordinator.release(ChatWorkspaceSwipe.DrawerOwner.Conversation)
        }
    }

    // The header omits message nodes, so it cannot determine the selected branch.
    val displayedWorkspace = conversation.workspaceTarget(setting)?.copy(branch = chatRows.selectedBranch)
    val startVoiceMode = rememberVoiceModeStarter(vm, setting, displayedWorkspace)

    val inputState = vm.inputState
    val routeActivity = LocalContext.current as? RouteActivity
    if (routeActivity != null) {
        LaunchedEffect(inputState, routeActivity) {
            routeActivity.assistiveCaptureAttachment.collect { attachment ->
                val request = attachment?.takeIf { it.first == id } ?: return@collect
                if (!routeActivity.assistiveCaptureAttachment.compareAndSet(request, null)) return@collect
                fun canAttach() = !vm.showingCompanion && !vm.materialDraft.visible && !inputState.isEditing() &&
                    vm.conversation.value.draftOwner == chatRows.draftOwner &&
                    (draftHost == null || draftHost.activeChatId == id && !draftHost.rightBack)
                if (!canAttach()) {
                    routeActivity.showAssistiveMessage(R.string.assistive_action_unavailable)
                    return@collect
                }
                var images = emptyList<Uri>()
                try {
                    withContext(Dispatchers.IO) { images = filesManager.createChatFilesByContents(listOf(request.second)) }
                    if (canAttach()) {
                        inputState.addImages(images)
                        images = emptyList()
                    } else routeActivity.showAssistiveMessage(R.string.assistive_action_unavailable)
                } finally {
                    if (images.isNotEmpty()) filesManager.deleteChatFiles(images)
                }
            }
        }
    }

    // 初始化输入状态（处理传入的 files 和 text 参数）
    var imported by rememberSaveable(id, files, text) { mutableStateOf(false) }
    LaunchedEffect(inputState, files, text) {
        val arguments = files to text
        // Recreating the page must not recopy an attachment and drop its direct-only destination.
        if (imported || vm.argumentsConsumed || inputState.importedArguments == arguments) {
            inputState.importedArguments = arguments
            vm.argumentsConsumed = true
            imported = true
            return@LaunchedEffect
        }
        if (files.isNotEmpty()) {
            val parts = withContext(Dispatchers.IO) {
                val localFiles = filesManager.createChatFilesByContents(files)
                val contentTypes = files.mapNotNull { file ->
                    filesManager.getFileMimeType(file)
                }
                buildList {
                    localFiles.forEachIndexed { index, file ->
                        val type = contentTypes.getOrNull(index)
                        if (type?.startsWith("image/") == true) {
                            add(UIMessagePart.Image(url = file.toString()))
                        } else if (type?.startsWith("video/") == true) {
                            add(UIMessagePart.Video(url = file.toString()))
                        } else if (type?.startsWith("audio/") == true) {
                            add(UIMessagePart.Audio(url = file.toString()))
                        }
                    }
                }
            }
            inputState.messageContent += parts
        }
        text?.base64Decode()?.let { decodedText ->
            if (decodedText.isNotEmpty()) {
                inputState.appendText(decodedText)
            }
        }
        inputState.importedArguments = arguments
        vm.argumentsConsumed = true
        imported = true
    }

    fun evaluateRegenHandover(
        handover: ChatVM.ActiveRegenHandover?,
        currentVisitToken: Long,
        currentScrollMode: ChatScrollMode,
        conv: Conversation,
        nodes: List<MessageNode>,
        anchor: String,
        outcomes: Map<Uuid, TurnOutcome>,
        verifiedReplyPoint: ReplyPoint? = null,
    ): RegenHandoverMatch {
        if (handover == null || currentVisitToken == 0L || handover.intent.visitToken != currentVisitToken) {
            return RegenHandoverMatch.NONE
        }
        val intent = handover.intent
        if (intent.conversationId != conv.id ||
            intent.assistantId != conv.assistantId ||
            intent.generation != conv.generation
        ) {
            return RegenHandoverMatch.NONE
        }
        val userMatches = nodes.any {
            it.id == intent.userNodeId && it.currentMessage.id == handover.userMessageId
        }
        if (!userMatches) return RegenHandoverMatch.NONE
        val prefix = intent.prefixNodeIds
        val prefixMatches = prefix.isEmpty() ||
            (nodes.size >= prefix.size && prefix.indices.all { idx -> nodes[idx].id == prefix[idx] })
        if (!prefixMatches) return RegenHandoverMatch.NONE

        if (currentScrollMode != ChatScrollMode.PIN_MESSAGE) return RegenHandoverMatch.NONE

        if (!handover.directAnchor) {
            val answerId = handover.answerMessageId
            val matchesAnswer = answerId == null || nodes.any { it.currentMessage.id == answerId }
            if (!matchesAnswer) return RegenHandoverMatch.NONE
            return if (handover.sourceMainAnchor != null && anchor == handover.sourceMainAnchor) {
                RegenHandoverMatch.SAME_SOURCE
            } else {
                RegenHandoverMatch.MATCHED_COMMIT
            }
        }

        val answerNodeId = intent.originalAnswerNodeId ?: return RegenHandoverMatch.NONE
        val originalAnswerId = handover.originalAnswerMessageId ?: return RegenHandoverMatch.NONE
        val sourceAnchor = handover.sourceMainAnchor ?: return RegenHandoverMatch.NONE
        val currentAnswerId = nodes.firstOrNull { it.id == answerNodeId }?.currentMessage?.id
        val outcome = outcomes[intent.operationId]

        val published = (outcome as? TurnOutcome.Published)?.takeIf {
            it.kind == TurnOutcomeKind.REGENERATE &&
                it.assistantId == intent.assistantId &&
                it.generation == intent.generation &&
                it.userNodeId == intent.userNodeId &&
                it.userMessageId == handover.userMessageId &&
                it.answerMessageId != null &&
                it.answerMessageId != originalAnswerId
        }
        if (published != null) {
            return when {
                currentAnswerId == published.answerMessageId && anchor != sourceAnchor -> RegenHandoverMatch.MATCHED_COMMIT
                anchor == sourceAnchor && currentAnswerId == originalAnswerId -> RegenHandoverMatch.SAME_SOURCE
                else -> RegenHandoverMatch.NONE
            }
        }

        if (anchor == sourceAnchor) {
            if (outcome is TurnOutcome.Ended) return RegenHandoverMatch.ENDED_FAILURE
            return if (currentAnswerId == originalAnswerId) RegenHandoverMatch.SAME_SOURCE else RegenHandoverMatch.NONE
        }

        if (currentAnswerId == null || currentAnswerId == originalAnswerId ||
            currentAnswerId in handover.originalAnswerMessageIds
        ) {
            return RegenHandoverMatch.NONE
        }

        val pointMatches = verifiedReplyPoint != null &&
            verifiedReplyPoint.chatId == conv.id &&
            verifiedReplyPoint.generation == conv.generation &&
            verifiedReplyPoint.assistantId == conv.assistantId &&
            verifiedReplyPoint.questionNode == intent.userNodeId &&
            verifiedReplyPoint.question == handover.userMessageId &&
            verifiedReplyPoint.anchor == answerNodeId &&
            verifiedReplyPoint.from == originalAnswerId &&
            verifiedReplyPoint.to == currentAnswerId
        if (pointMatches) return RegenHandoverMatch.MATCHED_COMMIT

        return RegenHandoverMatch.PENDING_LOOKUP
    }

    val mainAnchor = "main/${chatRows.replyPathKey}"
    val reading = remember(chatListState, draft, mainAnchor) {
        val previous = activeReading.value
        val handover = vm.activeRegenHandover
        val currentFull = chatRows.currentFullConversation()
        val currentVisible = chatRows.currentVisibleNodes()
        ChatReadingPosition(chatListState, programmaticScrollCounter = programmaticScrollCounter).also { next ->
            when (
                evaluateRegenHandover(
                    handover = handover,
                    currentVisitToken = visitToken,
                    currentScrollMode = scrollMode,
                    conv = currentFull,
                    nodes = currentVisible,
                    anchor = mainAnchor,
                    outcomes = turnOutcomes,
                )
            ) {
                RegenHandoverMatch.MATCHED_COMMIT -> {
                    val h = handover!!
                    next.carryOverFrom(
                        previous = previous,
                        operationId = h.intent.operationId,
                        anchorNodeId = h.intent.userNodeId,
                        anchorMessageId = h.userMessageId,
                        keepActivePin = !h.userTakenOver,
                    )
                }
                RegenHandoverMatch.PENDING_LOOKUP -> {
                    val h = handover!!
                    next.preparePendingRegenHandover(
                        previous = previous,
                        anchorNodeId = h.intent.userNodeId,
                        anchorMessageId = h.userMessageId,
                        keepActivePin = !h.userTakenOver,
                    )
                }
                else -> Unit
            }
            activeReading.value = next
        }
    }
    SideEffect {
        activeReading.value = reading
        reading.onUserTakeover = {
            reading.clearPreservedDirectRegenSourceAnchor()
            if (visitToken != 0L) {
                vm.invalidateLocalScrollIntent(visitToken = visitToken)
                vm.markRegenerateHandoverTakenOver(visitToken)
            }
            vm.chatListInitialized = true
        }
        lastRenderedSnapshot.value = LastVisibleChatSnapshot(
            owner = chatRows.draftOwner,
            draft = draft,
            mainAnchor = mainAnchor,
            conversation = chatRows.currentFullConversation(),
            visibleNodes = chatRows.currentVisibleNodes(),
            reading = reading,
            chatRows = chatRows,
        )
    }
    val jump = draftHost?.session?.jump?.takeIf { it.chat == id }
    var skipSavedRestoreAnchor by remember(chatListState, draft) { mutableStateOf<String?>(null) }
    LaunchedEffect(jump, nodeId, structuralVisibleNodes.size, mainAnchor) {
        val nodes = chatRows.currentVisibleNodes()
        if (jump != null) {
            reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
            reading.clearPinPadding()
            skipSavedRestoreAnchor = mainAnchor
            val targetNode = nodes.firstOrNull {
                it.id == jump.node && (jump.message == null || it.currentMessage.id.toString() == jump.message)
            }
            if (targetNode != null) {
                val targetRow = chatRows.revealForJump(
                    nodeId = targetNode.id,
                    messageId = targetNode.currentMessage.id,
                    revealAllParts = jump.matchText.isNotBlank(),
                )
                if (targetRow >= 0) {
                    chatListState.scrollToItem(targetRow)
                }
                reading.requestSearchLocate(
                    nodeId = jump.node,
                    messageId = targetNode.currentMessage.id,
                    matchText = jump.matchText,
                    matchOffset = jump.matchOffset,
                )
            } else {
                reading.clearSearchLocate()
                draftHost.message(R.string.tablet_missing_message)
            }
            if (draftHost.session.jump === jump) draftHost.session.jump = null
            vm.chatListInitialized = true
        } else if (!vm.chatListInitialized && nodes.isNotEmpty()) {
            // 新空聊由本页首发出现第一条可见节点时，不跑默认到底、不清空本地发送意图，交由 ChatMessagePinEffect 消费
            val activeFirstIntent = vm.localScrollIntent.value?.takeIf { intent ->
                visitToken != 0L &&
                    intent.visitToken == visitToken &&
                    intent.conversationId == conversation.id &&
                    intent.assistantId == conversation.assistantId &&
                    intent.generation == conversation.generation &&
                    vm.turnOutcomes.value[intent.operationId] !is TurnOutcome.Ended
            }
            if (activeFirstIntent != null) return@LaunchedEffect

            val location = draftHost?.session?.locations?.get(id)
            val locationMatches = location != null &&
                (location.replyPathKey == null ||
                    (location.generation == conversation.generation &&
                        location.replyPathKey == chatRows.replyPathKey &&
                        (location.assistantId == null || location.assistantId == conversation.assistantId)))
            when {
                nodeId != null -> {
                    reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                    reading.clearPinPadding()
                    val rowIndex = chatRows.revealForJump(nodeId = nodeId)
                    if (rowIndex >= 0) chatListState.scrollToItem(rowIndex, 0)
                    vm.chatListInitialized = true
                }
                locationMatches && !location!!.atBottom -> {
                    val index = nodes.indexOfFirst {
                        it.id.toString() == location.key &&
                            (location.messageId == null || it.currentMessage.id == location.messageId)
                    }
                    if (index >= 0) {
                        val target = chatRows.resolveNodeRow(nodes[index].id, fallbackIndex = index)
                        val targetOffset = if (target.isCollapsedHeader) 0 else location.offset
                        skipSavedRestoreAnchor = mainAnchor
                        val pinNode = location.pinAnchorNodeId?.let { pinId ->
                            nodes.firstOrNull {
                                it.id == pinId &&
                                    (location.pinAnchorMessageId == null || it.currentMessage.id == location.pinAnchorMessageId)
                            }
                        }
                        if (pinNode != null) {
                            reading.restorePinPadding(pinNode.id, target.rowIndex, targetOffset, pinNode.currentMessage.id)
                        } else {
                            reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                            reading.clearPinPadding()
                            chatListState.scrollToItem(target.rowIndex, targetOffset)
                        }
                        vm.chatListInitialized = true
                    } else {
                        val position = draft.positions[mainAnchor]
                        val anchor = draft.anchors[mainAnchor]
                        val totalRows = chatRows.totalRowCount()
                        when (
                            val action = resolveChatResumeAction(
                                position = position,
                                anchor = anchor,
                                nodes = nodes,
                                replyAnchorIds = conversation.replyAnchorIds,
                                branchSwitched = false,
                                chatListInitialized = true,
                                nodeId = null,
                                loading = loadingJob != null,
                            )
                        ) {
                            ChatResumeAction.None, ChatResumeAction.ScrollToBottom -> {
                                reading.requestScrollToBottom(totalRows + 5, minItems = totalRows + 1)
                            }
                            is ChatResumeAction.RestorePosition -> {
                                val target = chatRows.resolveNodeRow(nodes, action.index)
                                val targetOffset = if (target.isCollapsedHeader) 0 else action.offset
                                skipSavedRestoreAnchor = mainAnchor
                                val pinNode = position?.pinAnchorNodeId?.let { pinId ->
                                    nodes.firstOrNull {
                                        it.id == pinId &&
                                            (position.pinAnchorMessageId == null || it.currentMessage.id == position.pinAnchorMessageId)
                                    }
                                }
                                if (pinNode != null) {
                                    reading.restorePinPadding(pinNode.id, target.rowIndex, targetOffset, pinNode.currentMessage.id)
                                    if (!target.isCollapsedHeader && action.restoreTextAnchor && position != null) {
                                        reading.restore(target.rowIndex, position)
                                    } else {
                                        reading.cancel()
                                    }
                                } else {
                                    reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                                    reading.clearPinPadding()
                                    if (!target.isCollapsedHeader && action.restoreTextAnchor && position != null) {
                                        reading.restore(target.rowIndex, position)
                                    } else {
                                        reading.cancel()
                                    }
                                    chatListState.scrollToItem(target.rowIndex, targetOffset)
                                }
                            }
                            is ChatResumeAction.RestoreLegacyAnchor -> {
                                val target = chatRows.resolveNodeRow(nodes, action.index)
                                val targetOffset = if (target.isCollapsedHeader) 0 else action.offset
                                skipSavedRestoreAnchor = mainAnchor
                                reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                                reading.clearPinPadding()
                                chatListState.scrollToItem(target.rowIndex, targetOffset)
                            }
                            is ChatResumeAction.JumpToIndex -> {
                                val targetNode = nodes.getOrNull(action.index)
                                val rowIdx = if (targetNode != null) chatRows.revealForJump(nodeId = targetNode.id).takeIf { it >= 0 } ?: action.index else action.index
                                skipSavedRestoreAnchor = mainAnchor
                                reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                                reading.clearPinPadding()
                                chatListState.scrollToItem(rowIdx)
                            }
                        }
                        vm.chatListInitialized = true
                    }
                }
                locationMatches && location!!.atBottom -> {
                    val totalRows = chatRows.totalRowCount()
                    skipSavedRestoreAnchor = mainAnchor
                    reading.requestScrollToBottom(totalRows + 5, minItems = totalRows + 1)
                    vm.chatListInitialized = true
                }
                else -> {
                    val position = draft.positions[mainAnchor]
                    val anchor = draft.anchors[mainAnchor]
                    val totalRows = chatRows.totalRowCount()
                    when (
                        val action = resolveChatResumeAction(
                            position = position,
                            anchor = anchor,
                            nodes = nodes,
                            replyAnchorIds = conversation.replyAnchorIds,
                            branchSwitched = false,
                            chatListInitialized = true,
                            nodeId = null,
                            loading = loadingJob != null,
                        )
                    ) {
                        ChatResumeAction.None, ChatResumeAction.ScrollToBottom -> {
                            reading.requestScrollToBottom(totalRows + 5, minItems = totalRows + 1)
                        }
                        is ChatResumeAction.RestorePosition -> {
                            val target = chatRows.resolveNodeRow(nodes, action.index)
                            val targetOffset = if (target.isCollapsedHeader) 0 else action.offset
                            skipSavedRestoreAnchor = mainAnchor
                            val pinNode = position?.pinAnchorNodeId?.let { pinId ->
                                nodes.firstOrNull {
                                    it.id == pinId &&
                                        (position.pinAnchorMessageId == null || it.currentMessage.id == position.pinAnchorMessageId)
                                }
                            }
                            if (pinNode != null) {
                                reading.restorePinPadding(pinNode.id, target.rowIndex, targetOffset, pinNode.currentMessage.id)
                                if (!target.isCollapsedHeader && action.restoreTextAnchor && position != null) {
                                    reading.restore(target.rowIndex, position)
                                } else {
                                    reading.cancel()
                                }
                            } else {
                                reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                                reading.clearPinPadding()
                                if (!target.isCollapsedHeader && action.restoreTextAnchor && position != null) {
                                    reading.restore(target.rowIndex, position)
                                } else {
                                    reading.cancel()
                                }
                                chatListState.scrollToItem(target.rowIndex, targetOffset)
                            }
                        }
                        is ChatResumeAction.RestoreLegacyAnchor -> {
                            val target = chatRows.resolveNodeRow(nodes, action.index)
                            val targetOffset = if (target.isCollapsedHeader) 0 else action.offset
                            skipSavedRestoreAnchor = mainAnchor
                            reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                            reading.clearPinPadding()
                            chatListState.scrollToItem(target.rowIndex, targetOffset)
                        }
                        is ChatResumeAction.JumpToIndex -> {
                            val targetNode = nodes.getOrNull(action.index)
                            val rowIdx = if (targetNode != null) chatRows.revealForJump(nodeId = targetNode.id).takeIf { it >= 0 } ?: action.index else action.index
                            skipSavedRestoreAnchor = mainAnchor
                            reading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                            reading.clearPinPadding()
                            chatListState.scrollToItem(rowIdx)
                        }
                    }
                    vm.chatListInitialized = true
                }
            }
        }
    }
    fun applyResumeAction(
        action: ChatResumeAction,
        position: ChatDraft.Position?,
        nodes: List<MessageNode>,
        targetReading: ChatReadingPosition,
    ) {
        when (action) {
            ChatResumeAction.None -> Unit
            ChatResumeAction.ScrollToBottom -> {
                val totalRows = chatRows.totalRowCount()
                targetReading.requestScrollToBottom(totalRows + 5, minItems = totalRows + 1)
            }
            is ChatResumeAction.RestorePosition -> {
                val target = chatRows.resolveNodeRow(nodes, action.index)
                val targetOffset = if (target.isCollapsedHeader) 0 else action.offset
                val pinNode = position?.pinAnchorNodeId?.let { pinId ->
                    nodes.firstOrNull {
                        it.id == pinId &&
                            (position.pinAnchorMessageId == null || it.currentMessage.id == position.pinAnchorMessageId)
                    }
                }
                if (pinNode != null) {
                    targetReading.restorePinPadding(pinNode.id, target.rowIndex, targetOffset, pinNode.currentMessage.id)
                    if (!target.isCollapsedHeader && action.restoreTextAnchor && position != null) {
                        targetReading.restore(target.rowIndex, position)
                    } else {
                        targetReading.cancel()
                    }
                } else {
                    targetReading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                    targetReading.clearPinPadding()
                    if (!target.isCollapsedHeader && action.restoreTextAnchor && position != null) {
                        targetReading.restore(target.rowIndex, position)
                    } else {
                        targetReading.cancel()
                    }
                    chatListState.requestScrollToItem(target.rowIndex, targetOffset)
                }
            }
            is ChatResumeAction.RestoreLegacyAnchor -> {
                val target = chatRows.resolveNodeRow(nodes, action.index)
                val targetOffset = if (target.isCollapsedHeader) 0 else action.offset
                targetReading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                targetReading.clearPinPadding()
                chatListState.requestScrollToItem(target.rowIndex, targetOffset)
            }
            is ChatResumeAction.JumpToIndex -> {
                val targetNode = nodes.getOrNull(action.index)
                val rowIdx = if (targetNode != null) chatRows.revealForJump(nodeId = targetNode.id).takeIf { it >= 0 } ?: action.index else action.index
                targetReading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
                targetReading.clearPinPadding()
                chatListState.requestScrollToItem(rowIdx)
            }
        }
    }

    var deferredRegenResume by remember(chatListState, draft) { mutableStateOf<DeferredRegenResume?>(null) }

    LifecycleResumeEffect(draft, mainAnchor, chatListState) {
        val liveConversation = vm.workspaceView(vm.conversation.value, vm.settings.value)
        val liveAnchor = "main/${liveConversation.replyPathKey}"
        val ownerMatches = liveConversation.draftOwner == draft.owner &&
            liveConversation.draftOwner == chatRows.draftOwner &&
            liveAnchor == mainAnchor
        val liveVisibleNodes = liveConversation.messageNodes.filterNot { it.currentMessage.isNoticeOnly() }
        val liveLoading = vm.conversationJob.value != null
        var resumedForOwner = false
        if (ownerMatches) {
            resumedForOwner = true
            val branchSwitched = vm.lastMainAnchor != null && vm.lastMainAnchor != mainAnchor
            vm.lastMainAnchor = mainAnchor
            val anchor = draft.anchors[mainAnchor]
            val position = draft.positions[mainAnchor]
            val activeRegenIntent = (vm.localScrollIntent.value as? ChatVM.LocalScrollIntent.Regenerate)
                ?.takeIf { intent ->
                    visitToken != 0L &&
                        intent.visitToken == visitToken &&
                        intent.conversationId == liveConversation.id &&
                        intent.assistantId == liveConversation.assistantId &&
                        intent.generation == liveConversation.generation &&
                        vm.turnOutcomes.value[intent.operationId] !is TurnOutcome.Ended
                }
            val pendingRegenTransition = if (activeRegenIntent != null) {
                val userMatches = liveVisibleNodes.any { node ->
                    node.id == activeRegenIntent.userNodeId &&
                        (activeRegenIntent.allowUserReplacement ||
                            node.currentMessage.id == activeRegenIntent.originalUserMessageId)
                }
                val prefixMatches = activeRegenIntent.prefixNodeIds.isEmpty() ||
                    liveVisibleNodes.take(activeRegenIntent.prefixNodeIds.size).map { it.id } == activeRegenIntent.prefixNodeIds
                if (userMatches && prefixMatches) {
                    true
                } else {
                    vm.invalidateLocalScrollIntent(activeRegenIntent.visitToken, activeRegenIntent.seq, activeRegenIntent.operationId)
                    false
                }
            } else false
            val currentHandover = vm.activeRegenHandover
            val handoverMatch = evaluateRegenHandover(
                handover = currentHandover,
                currentVisitToken = visitToken,
                currentScrollMode = vm.settings.value.displaySetting.resolvedChatScrollMode(),
                conv = liveConversation,
                nodes = liveVisibleNodes,
                anchor = mainAnchor,
                outcomes = vm.turnOutcomes.value,
            )
            val carriedRegenCommit = when (handoverMatch) {
                RegenHandoverMatch.MATCHED_COMMIT,
                RegenHandoverMatch.SAME_SOURCE,
                RegenHandoverMatch.ENDED_FAILURE,
                -> {
                    deferredRegenResume = null
                    true
                }
                RegenHandoverMatch.PENDING_LOOKUP -> {
                    deferredRegenResume = DeferredRegenResume(reading, mainAnchor, branchSwitched)
                    true
                }
                RegenHandoverMatch.NONE -> {
                    deferredRegenResume = null
                    if (branchSwitched && currentHandover != null) {
                        vm.clearRegenerateHandover(currentHandover.intent.operationId)
                    }
                    false
                }
            }
            val suppressSavedRestore = jump != null ||
                reading.pendingSearchLocate != null ||
                skipSavedRestoreAnchor == mainAnchor ||
                pendingRegenTransition ||
                carriedRegenCommit
            if (skipSavedRestoreAnchor == mainAnchor && jump == null && reading.pendingSearchLocate == null) {
                skipSavedRestoreAnchor = null
            }
            if (!suppressSavedRestore && (nodeId == null || vm.chatListInitialized) && liveVisibleNodes.isNotEmpty()) {
                val action = resolveChatResumeAction(
                    position = position,
                    anchor = anchor,
                    nodes = liveVisibleNodes,
                    replyAnchorIds = liveConversation.replyAnchorIds,
                    branchSwitched = branchSwitched,
                    chatListInitialized = vm.chatListInitialized,
                    nodeId = nodeId,
                    loading = liveLoading,
                )
                applyResumeAction(action, position, liveVisibleNodes, reading)
                if (anchor != null || position != null) vm.chatListInitialized = true
            }
        }
        onPauseOrDispose {
            if (!resumedForOwner) return@onPauseOrDispose
            if (!shouldSkipDirectRegenSourcePositionSave(mainAnchor, reading)) {
                val liveNodes = chatRows.currentVisibleNodes()
                val index = chatListState.firstVisibleItemIndex
                val visibleItems = chatListState.layoutInfo.visibleItemsInfo
                val key = visibleItems.firstOrNull { it.index == index }?.key
                val savedAnchor = chatRows.anchorForSave(index, key)
                val atBottom = reading.isEffectivelyAtBottom(chatListState)
                val pinAnchor = reading.persistedPinAnchorNodeId()
                val pinAnchorMsg = reading.persistedPinAnchorMessageId()
                if (savedAnchor != null) {
                    val (first, preserveOffset) = savedAnchor
                    val offset = if (preserveOffset) chatListState.firstVisibleItemScrollOffset else 0
                    val current = ChatDraft.Position(
                        first.id,
                        first.currentMessage.id,
                        offset,
                        atBottom,
                        pinAnchorNodeId = pinAnchor,
                        pinAnchorMessageId = pinAnchorMsg,
                    )
                    draft.savePosition(mainAnchor, index, reading.saved(current))
                    drafts.save(vm.conversation.value, draft)
                } else if (atBottom && liveNodes.isNotEmpty()) {
                    val last = liveNodes.last()
                    draft.savePosition(
                        mainAnchor,
                        liveNodes.lastIndex,
                        ChatDraft.Position(last.id, last.currentMessage.id, 0, atBottom = true),
                    )
                    drafts.save(vm.conversation.value, draft)
                }
            }
            skipSavedRestoreAnchor = null
            reading.cancel()
        }
    }

    val latestSettingState by rememberUpdatedState(setting)
    val latestVisitTokenState by rememberUpdatedState(visitToken)
    val latestReadingState by rememberUpdatedState(reading)
    val latestTurnOutcomesState by rememberUpdatedState(turnOutcomes)
    val latestLoadingState by rememberUpdatedState(loadingJob != null)

    fun runDeferredRegenResume(targetReading: ChatReadingPosition, conv: Conversation, nodes: List<MessageNode>) {
        val deferred = deferredRegenResume ?: return
        val currentAnchor = "main/${conv.replyPathKey}"
        if (deferred.reading !== targetReading || deferred.mainAnchor != currentAnchor) {
            deferredRegenResume = null
            return
        }
        deferredRegenResume = null
        if ((nodeId != null && !vm.chatListInitialized) || nodes.isEmpty()) return
        val position = draft.positions[currentAnchor]
        val anchor = draft.anchors[currentAnchor]
        val action = resolveChatResumeAction(
            position = position,
            anchor = anchor,
            nodes = nodes,
            replyAnchorIds = conv.replyAnchorIds,
            branchSwitched = deferred.branchSwitched,
            chatListInitialized = vm.chatListInitialized,
            nodeId = nodeId,
            loading = latestLoadingState,
        )
        applyResumeAction(action, position, nodes, targetReading)
        if (anchor != null || position != null) vm.chatListInitialized = true
    }

    fun rollbackEndedDirectRegen(
        handover: ChatVM.ActiveRegenHandover,
        targetReading: ChatReadingPosition,
        conv: Conversation,
        nodes: List<MessageNode>,
    ) {
        val currentAnchor = "main/${conv.replyPathKey}"
        deferredRegenResume = null
        vm.clearRegenerateHandover(handover.intent.operationId)
        if (handover.userTakenOver || currentAnchor != handover.sourceMainAnchor) return
        targetReading.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true, userInitiated = false)
        targetReading.clearPinPadding()
        targetReading.clearPreservedDirectRegenSourceAnchor()
        if (nodes.isEmpty()) return
        val position = draft.positions[currentAnchor]
        val anchor = draft.anchors[currentAnchor]
        val action = resolveChatResumeAction(
            position = position,
            anchor = anchor,
            nodes = nodes,
            replyAnchorIds = conv.replyAnchorIds,
            branchSwitched = false,
            chatListInitialized = true,
            nodeId = null,
            loading = false,
        )
        applyResumeAction(action, position, nodes, targetReading)
    }

    val activeHandover = vm.activeRegenHandover
    val handoverOperationId = activeHandover?.intent?.operationId
    val handoverSelectedAnswerId = activeHandover?.intent?.originalAnswerNodeId?.let { answerNodeId ->
        chatRows.structuralPathIds.firstOrNull { it.first == answerNodeId }?.second
    }
    val handoverOutcome = handoverOperationId?.let { turnOutcomes[it] }
    LaunchedEffect(reading, handoverOperationId, handoverSelectedAnswerId, handoverOutcome) {
        val currentHandover = vm.activeRegenHandover
        val currentConv = chatRows.currentFullConversation()
        val currentNodes = chatRows.currentVisibleNodes()
        val currentAnchor = "main/${currentConv.replyPathKey}"
        val currentVisit = latestVisitTokenState
        val currentMode = latestSettingState.displaySetting.resolvedChatScrollMode()
        val currentOutcomes = latestTurnOutcomesState
        if (currentHandover == null) {
            reading.clearPendingRegenHandover()
            runDeferredRegenResume(reading, currentConv, currentNodes)
            return@LaunchedEffect
        }
        if (currentHandover.intent.operationId != handoverOperationId || currentAnchor != mainAnchor) {
            return@LaunchedEffect
        }
        when (
            evaluateRegenHandover(
                handover = currentHandover,
                currentVisitToken = currentVisit,
                currentScrollMode = currentMode,
                conv = currentConv,
                nodes = currentNodes,
                anchor = currentAnchor,
                outcomes = currentOutcomes,
            )
        ) {
            RegenHandoverMatch.SAME_SOURCE -> Unit
            RegenHandoverMatch.MATCHED_COMMIT -> {
                reading.carryOverFrom(
                    previous = null,
                    operationId = currentHandover.intent.operationId,
                    anchorNodeId = currentHandover.intent.userNodeId,
                    anchorMessageId = currentHandover.userMessageId,
                    keepActivePin = !currentHandover.userTakenOver,
                )
                deferredRegenResume = null
                vm.clearRegenerateHandover(currentHandover.intent.operationId)
            }
            RegenHandoverMatch.ENDED_FAILURE -> {
                rollbackEndedDirectRegen(currentHandover, reading, currentConv, currentNodes)
            }
            RegenHandoverMatch.NONE -> {
                reading.clearPendingRegenHandover()
                vm.clearRegenerateHandover(currentHandover.intent.operationId)
                runDeferredRegenResume(reading, currentConv, currentNodes)
            }
            RegenHandoverMatch.PENDING_LOOKUP -> {
                val point = withContext(Dispatchers.IO) {
                    vm.lookupReplyPoint(currentHandover.intent.operationId)
                }
                val afterHandover = vm.activeRegenHandover ?: run {
                    reading.clearPendingRegenHandover()
                    runDeferredRegenResume(reading, chatRows.currentFullConversation(), chatRows.currentVisibleNodes())
                    return@LaunchedEffect
                }
                if (afterHandover.intent.operationId != currentHandover.intent.operationId) return@LaunchedEffect
                val afterConv = chatRows.currentFullConversation()
                val afterNodes = chatRows.currentVisibleNodes()
                val afterAnchor = "main/${afterConv.replyPathKey}"
                if (afterAnchor != mainAnchor) return@LaunchedEffect
                val afterVisit = latestVisitTokenState
                val afterMode = latestSettingState.displaySetting.resolvedChatScrollMode()
                val afterOutcomes = latestTurnOutcomesState
                when (
                    evaluateRegenHandover(
                        handover = afterHandover,
                        currentVisitToken = afterVisit,
                        currentScrollMode = afterMode,
                        conv = afterConv,
                        nodes = afterNodes,
                        anchor = afterAnchor,
                        outcomes = afterOutcomes,
                        verifiedReplyPoint = point,
                    )
                ) {
                    RegenHandoverMatch.MATCHED_COMMIT -> {
                        reading.carryOverFrom(
                            previous = null,
                            operationId = afterHandover.intent.operationId,
                            anchorNodeId = afterHandover.intent.userNodeId,
                            anchorMessageId = afterHandover.userMessageId,
                            keepActivePin = !afterHandover.userTakenOver,
                        )
                        deferredRegenResume = null
                        vm.clearRegenerateHandover(afterHandover.intent.operationId)
                    }
                    RegenHandoverMatch.ENDED_FAILURE -> {
                        rollbackEndedDirectRegen(afterHandover, reading, afterConv, afterNodes)
                    }
                    RegenHandoverMatch.SAME_SOURCE -> Unit
                    RegenHandoverMatch.PENDING_LOOKUP, RegenHandoverMatch.NONE -> {
                        reading.clearPendingRegenHandover()
                        vm.clearRegenerateHandover(afterHandover.intent.operationId)
                        runDeferredRegenResume(reading, afterConv, afterNodes)
                    }
                }
            }
        }
    }

    val handleDirectRegeneratePinAdmitted: (
        ChatVM.LocalScrollIntent.Regenerate,
        String,
        Uuid,
        Set<Uuid>,
    ) -> Unit = { intent, sourceMainAnchor, originalAnswerMessageId, originalAnswerMessageIds ->
        val currentVisit = latestVisitTokenState
        val currentMode = latestSettingState.displaySetting.resolvedChatScrollMode()
        val snap = lastRenderedSnapshot.value
        val currentConv = chatRows.currentFullConversation()
        val currentReading = latestReadingState
        val currentNodes = chatRows.currentVisibleNodes()
        val currentMainAnchor = "main/${currentConv.replyPathKey}"
        if (currentVisit != 0L &&
            intent.visitToken == currentVisit &&
            currentMode == ChatScrollMode.PIN_MESSAGE &&
            currentMainAnchor == sourceMainAnchor &&
            currentConv.id == intent.conversationId &&
            currentConv.assistantId == intent.assistantId &&
            currentConv.generation == intent.generation &&
            snap != null &&
            snap.mainAnchor == sourceMainAnchor &&
            snap.owner == currentConv.draftOwner &&
            currentNodes.any {
                it.id == intent.userNodeId &&
                    it.currentMessage.id == intent.originalUserMessageId &&
                    it.isAnchorableUserNode()
            }
        ) {
            saveVisibleSnapshot(persistDraft = true, persistTablet = true)
            if (vm.beginDirectRegenerateHandover(
                    intent = intent,
                    sourceMainAnchor = sourceMainAnchor,
                    originalAnswerMessageId = originalAnswerMessageId,
                    originalAnswerMessageIds = originalAnswerMessageIds,
                )
            ) {
                vm.chatListInitialized = true
                currentReading.activatePinAnchor(
                    nodeId = intent.userNodeId,
                    messageId = intent.originalUserMessageId,
                    operationId = intent.operationId,
                    preservedSourceAnchor = sourceMainAnchor,
                )
            }
        }
    }

    val board = rememberChatBoard(
        rememberUpdatedState(chatRows.structuralConversation),
        rememberUpdatedState(loadingJob != null),
        vm::ensureConversationSaved,
    )
    val boardOverlayActive = boardSheetActive || (!board.inPane && board.floatPanelId != null)
    LaunchedEffect(boardOverlayActive) {
        drawerCoordinator.boardOverlayActive = boardOverlayActive
    }
    val filesGesturesEnabled = ChatWorkspaceSwipe.filesGesturesEnabled(
        workspaceBound = workspaceId != null,
        conversationDrawerOpen = drawerOpen || drawerDragging,
    ) && previewRequest == null && !boardSheetActive
    val canOpenConversationByGesture = ChatWorkspaceSwipe.conversationGesturesEnabled(filesOpen) &&
        previewRequest == null && !boardSheetActive
    val openConversationDrawer = remember(drawerCoordinator) {
        {
            if (!drawerCoordinator.boardOverlayActive && drawerCoordinator.tryClaim(ChatWorkspaceSwipe.DrawerOwner.Conversation)) {
                drawerOpen = true
            }
        }
    }

    ChatWorkspaceFilesHost(
        workspaceId = workspaceId,
        workspaceIds = effectiveWorkspaceIds,
        conversationId = conversation.id.toString(),
        isOpen = filesOpen && workspaceId == lastWorkspaceId,
        onOpenChange = {
            if (it && draftHost?.enabled == true && workspaceId != null) {
                draftHost.open(MaterialPage.Folder(workspaceId))
            } else filesOpen = it
        },
        asPane = draftHost?.enabled == true && !filesOpen,
        gesturesEnabled = filesGesturesEnabled,
        coordinator = drawerCoordinator,
    ) {
        val qubaguRefining by vm.qubaguRefining.collectAsStateWithLifecycle()
        val progress by vm.refineProgress.collectAsStateWithLifecycle()
        val qubaguActions = remember(vm, qubaguRefining, progress) {
            QubaguActions(
                refining = qubaguRefining,
                progress = progress,
                skip = vm::skipRefine,
                setApplied = { message, part, edit, applied -> vm.setQubaguApplied(message.id, part, edit, applied) },
                scan = { vm.scanWithQubagu(it.id) },
                refine = { vm.refineWithQubagu(it.id) },
            )
        }
        val latestUserMessageId = chatRows.latestUserMessageId
        val diceActions = remember(vm, latestUserMessageId, displayedWorkspace) {
            DiceActions(latestUserMessageId) { messageId -> displayedWorkspace?.let { vm.rerollDice(messageId, it) } }
        }
        val handlePreviewFile = remember(previewRequestState) {
            { request: WorkspacePreviewRequest? -> previewRequestState.value = request }
        }
        val handleDismissError = remember(vm) { { id: Uuid -> vm.dismissError(id) } }
        val handleClearAllErrors = remember(vm) { { vm.clearAllErrors() } }
        val activeGlobalScript = remember(assistant.tavernMode, setting.tavern.globalScripts) {
            assistant.tavernMode && setting.tavern.globalScripts.scriptItems().any { it.runnable }
        }
        CompositionLocalProvider(
            LocalChatReadingPosition provides reading,
            LocalChatDrawerCoordinator provides drawerCoordinator,
            LocalChatWait provides chatWait,
            LocalChatWorkspaceId provides workspaceId,
            LocalActiveCharacter provides activeCharacter,
            LocalTavernViewEnabled provides (assistant.tavernMode &&
                (assistant.tavernScriptsEnabled || activeGlobalScript ||
                    conversation.linkedTavernSources(assistant, setting, activeCharacter).any { it in setting.tavern.scriptSources })),
            LocalQubaguActions provides qubaguActions,
            LocalDiceActions provides diceActions,
        ) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().absolutePadding(left = if (rail) 58.dp else 0.dp)) {
                    ChatConversationDrawerHost(
                        isOpen = drawerOpen && !coveredByMaterial,
                        onOpenChange = { drawerOpen = it },
                        canOpenByGesture = !imMode && !coveredByMaterial && !isBigScreen && canOpenConversationByGesture,
                        permanent = isBigScreen,
                        keepKeyboard = rail,
                        coordinator = drawerCoordinator,
                        onDraggingChange = { drawerDragging = it },
                        drawerContent = { contentVisible ->
                            if (!imMode || contentVisible || drawerBatch != null) {
                                ChatDrawerContent(
                                    navController = navController,
                                    currentId = conversation.id,
                                    vm = vm,
                                    settings = setting,
                                    contentVisible = contentVisible,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        },
                    ) {
                        ChatPageContent(
                            onStartVoiceMode = startVoiceMode,
                            workspaceTarget = displayedWorkspace,
                            inputState = inputState,
                            loadingJob = loadingJob,
                            replyMessageId = replyMessageId,
                            processingStatus = chatWait?.takeIf {
                                it.state.messageId == null && it.state.reason !in setOf("write", "approval") &&
                                    (it.state.replyId == null || !chatRows.messageHasTools(it.state.replyId))
                            }?.let { stringResource(it.label) } ?: processingStatus,
                            setting = setting,
                            assistant = assistant,
                            conversation = conversation,
                            chatRows = chatRows,
                            board = board,
                            onBoardSheetActiveChange = {
                                boardSheetActive = it
                                drawerCoordinator.boardOverlayActive = it || (!board.inPane && board.floatPanelId != null)
                            },
                            onBoardDockBoundsChange = { drawerCoordinator.boardDockBounds = it },
                            onBoardFloatBoundsChange = { drawerCoordinator.boardFloatWindowBounds = it },
                            onChatAreaChange = { drawerCoordinator.conversationSwipeArea = it },
                            onOpenDrawer = openConversationDrawer,
                            navController = navController,
                            vm = vm,
                            chatListState = chatListState,
                            enableWebSearch = enableWebSearch,
                            currentChatModel = currentChatModel,
                            bigScreen = isBigScreen || rail || homeTwoPane,
                            workspaceBound = workspaceId != null,
                            previewRequest = previewRequest,
                            onPreviewFile = handlePreviewFile,
                            errors = errors,
                            onDismissError = handleDismissError,
                            onClearAllErrors = handleClearAllErrors,
                            activeVisitToken = visitToken,
                            localScrollIntent = localScrollIntent,
                            turnOutcomes = turnOutcomes,
                            onDirectRegeneratePinAdmitted = handleDirectRegeneratePinAdmitted,
                        )
                    }
                }
                TabletRail(visible = rail) {
                    if (imMode) {
                        draftHost?.close(all = true)
                    } else if (drawerOpen) {
                        drawerOpen = false
                    } else {
                        openConversationDrawer()
                    }
                }
            }
        }
    }
}

@Composable
private fun DeleteMessageDialog(
    request: ChatVM.DeletionRequest,
    dismiss: () -> Unit,
    records: () -> Unit,
    confirm: (Boolean) -> Unit,
) {
    val expanded = request.impact != null
    // The selected version owns the entire suffix, including its dependent checkpoints.
    val summaries = !expanded && request.checkpoints.isNotEmpty()
    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            Text(stringResource(when {
                expanded -> R.string.history_delete_branch_title
                summaries -> R.string.chat_page_stale_delete_title
                else -> R.string.message_context_delete_title
            }))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                request.impact?.let { Text(stringResource(R.string.history_delete_branch_impact, it.count)) }
                if (summaries) Text(stringResource(R.string.chat_page_stale_delete_message, request.checkpoints.size))
                if (request.related) {
                    Text(stringResource(if (expanded) R.string.history_delete_branch_requests else R.string.message_context_delete_notice))
                    TextButton(onClick = {
                        dismiss()
                        records()
                    }) { Text(stringResource(if (expanded) R.string.history_delete_manage_requests else R.string.message_context_manage_records)) }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    dismiss()
                    confirm(summaries)
                },
                modifier = if (summaries) Modifier.testTag("stale_delete_and_revoke") else Modifier,
            ) {
                Text(stringResource(when {
                    summaries -> R.string.chat_page_stale_delete_and_revoke
                    expanded -> R.string.history_delete_branch_confirm
                    else -> R.string.delete
                }), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
                if (summaries) TextButton(
                    onClick = {
                        dismiss()
                        confirm(false)
                    },
                    modifier = Modifier.testTag("stale_delete_only"),
                ) {
                    Text(stringResource(R.string.chat_page_stale_delete_only))
                }
            }
        },
    )
}

@Composable
private fun rememberSendAction(action: () -> Unit): () -> Unit {
    val latestAction by rememberUpdatedState(action)
    return remember { { latestAction() } }
}

@Composable
private fun ChatPageContent(
    onStartVoiceMode: (() -> Unit)?,
    workspaceTarget: WorkspaceTarget?,
    inputState: ChatInputState,
    loadingJob: Job?,
    replyMessageId: Uuid? = null,
    processingStatus: String? = null,
    setting: Settings,
    assistant: Assistant,
    bigScreen: Boolean,
    conversation: Conversation,
    chatRows: ChatRows,
    board: ChatBoard,
    onBoardSheetActiveChange: (Boolean) -> Unit,
    onBoardDockBoundsChange: (Rect?) -> Unit,
    onBoardFloatBoundsChange: (Rect?) -> Unit,
    onChatAreaChange: (Rect?) -> Unit,
    onOpenDrawer: () -> Unit,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    workspaceBound: Boolean,
    previewRequest: WorkspacePreviewRequest?,
    onPreviewFile: (WorkspacePreviewRequest?) -> Unit,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    activeVisitToken: Long,
    localScrollIntent: ChatVM.LocalScrollIntent?,
    turnOutcomes: Map<Uuid, TurnOutcome>,
    onDirectRegeneratePinAdmitted: (ChatVM.LocalScrollIntent.Regenerate, String, Uuid, Set<Uuid>) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val readingPosition by rememberUpdatedState(LocalChatReadingPosition.current)
    fun requestMainItem(index: Int) {
        readingPosition?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
        readingPosition?.clearPinPadding()
        chatListState.requestScrollToItem(index)
    }
    fun requestMainBottom(index: Int, minItems: Int = 0) {
        val reading = readingPosition
        if (reading != null) {
            val hadPadding = reading.hasPinPadding
            reading.onUserTakeover?.invoke()
            reading.releaseActiveMessagePin()
            reading.clearPinPadding()
            if (hadPadding) {
                scope.launch {
                    withFrameNanos {}
                    reading.requestScrollToBottom(index, minItems = minItems)
                }
            } else {
                reading.requestScrollToBottom(index, minItems = minItems)
            }
        } else {
            chatListState.requestScrollToItem(index)
        }
    }
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val characterRepository: CharacterRepository = koinInject()
    val boardPresetRegistry: BoardPresetRegistry = koinInject()
    val boardSteward: CompanionEngine = koinInject()
    val effort by vm.cliEffort.collectAsStateWithLifecycle()
    val pureText by vm.pureText.collectAsStateWithLifecycle()
    val refining by vm.refineProgress.collectAsStateWithLifecycle()
    val visibleErrors = remember(errors, conversation.id) {
        errors.filterNot { it.error is ChatService.PendingReplySave && it.conversationId != conversation.id }
    }
    val recoverable = errors.lastOrNull { it.conversationId == conversation.id && it.recoverableCause() != null }
    val conversationAssistant = assistant.takeIf { it.id == conversation.assistantId }
    val library by rememberSpecialistLibrary()
    val route = remember(conversation, assistant, board.view?.board, library, setting) {
        CompanionRoute(conversation, assistant, board.view?.board, library?.presets.orEmpty(), setting)
    }
    fun currentFullRoute(): CompanionRoute = CompanionRoute(
        chatRows.currentFullConversation(),
        assistant,
        board.view?.board,
        library?.presets.orEmpty(),
        setting,
    )
    val collaborationAllowed = assistant.id == conversation.assistantId
    val showCompanion = collaborationAllowed && board.viewLoaded && route.mode != CollaborationMode.SOLO
    val companionTitle = if (route.mode == CollaborationMode.FUSION) {
        route.specialist?.name ?: stringResource(R.string.collab_assistant)
    } else stringResource(R.string.board_steward_title)
    var showCollaboration by remember(conversation.id) { mutableStateOf(false) }
    var focusInboxItem by remember(conversation.id) { mutableStateOf<String?>(null) }
    val recipient = if (showCompanion && library != null) route.identity else null
    val draft = vm.draft
    val replies = remember(draft.main, chatListState) {
        ReplySelection(draft.main, chatListState) { index, offset ->
            readingPosition?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
            chatListState.requestScrollToItem(index, offset)
        }
    }
    replies.Effects()
    SideEffect { draft.main.acceptsCommands = conversation.cliSession != null }
    val materialDraft = draft.material
    var stewardViewActive by rememberSaveable(conversation.id.toString(), inputState) { mutableStateOf(vm.showingCompanion) }
    SideEffect { vm.showingCompanion = stewardViewActive }
    LaunchedEffect(board.viewLoaded, showCompanion) {
        if (board.viewLoaded && !showCompanion) {
            stewardViewActive = false
        }
    }
    BackHandler(enabled = stewardViewActive && LocalTablet.current?.chatVisible != false) { stewardViewActive = false }
    BackHandler(enabled = replies.card != null && LocalTablet.current?.chatVisible != false) { replies.close() }
    val stewardHistory = if (stewardViewActive) androidx.compose.runtime.key(conversation.id) {
        remember(boardSteward, conversation.id) {
            boardSteward.observeMessages(conversation.id).map { StewardHistory(it) }
                .flowOn(Dispatchers.Default).buffer(0)
        }.collectAsStateWithLifecycle(initialValue = null).value
    } else null
    val stewardKey = conversation.id.toString()
    val observeInboxActive = stewardViewActive || route.board != null || showCollaboration
    val inboxSourceState = if (observeInboxActive) {
        remember(boardSteward, conversation.id, conversation.generation) {
            boardSteward.inboxSource(stewardKey)
        }.collectAsStateWithLifecycle(initialValue = null).value
    } else null
    val stewardInbox by produceState<List<CompanionRoute.InboxItem>>(
        initialValue = emptyList(),
        inboxSourceState,
        route,
        chatRows.structuralPathIds,
        loadingJob == null,
    ) {
        val source = inboxSourceState
        if (source == null || source.rows.isEmpty()) {
            value = emptyList()
            return@produceState
        }
        val fullRoute = currentFullRoute()
        value = withContext(Dispatchers.Default) {
            fullRoute.inbox(source.rows, source.cursor)
        }
    }
    val stewardLiveReplies = if (stewardViewActive) boardSteward.liveReplies.collectAsStateWithLifecycle() else null
    val stewardProblems by boardSteward.problems.collectAsStateWithLifecycle()
    val stewardModelWarnings by boardSteward.modelWarnings.collectAsStateWithLifecycle()
    val stewardCompressStates by boardSteward.compressStates.collectAsStateWithLifecycle()
    val stewardProblem = stewardProblems[stewardKey]
    val stewardBackend = remember(route) {
        boardSteward.resolveBackend(route)
    }
    val stewardApiModel = (stewardBackend as? CompanionEngine.StewardBackend.Api)?.model
    val stewardDisplayItems = remember(stewardHistory, stewardInbox) {
        stewardHistory?.displayItems(stewardInbox).orEmpty()
    }
    val latestStewardHistory by rememberUpdatedState(stewardHistory)
    val stewardInputState = vm.draft.companion(route.mode, route.specialistId)
    val companionKey = "${route.mode}/${route.specialistId}"
    val stewardListState = remember(stewardInputState) {
        val anchor = vm.draft.anchors[companionKey]
        LazyListState(anchor?.first ?: 0, anchor?.second ?: 0)
    }
    DisposableEffect(stewardListState) {
        val owner = vm.draft
        onDispose {
            owner.anchors[companionKey] = stewardListState.firstVisibleItemIndex to stewardListState.firstVisibleItemScrollOffset
        }
    }
    var sendingToCompanion by remember(conversation.id) { mutableStateOf(false) }
    var stewardCompressJob by remember(conversation.id) { mutableStateOf<Job?>(null) }
    val stewardActiveCompressState = stewardCompressStates[stewardKey]
    val isAgy = conversation.cliSession?.agentId == CliAgent.AGY
    val activeShowContextControls = if (stewardViewActive) {
        stewardBackend !is CompanionEngine.StewardBackend.Unavailable
    } else true
    val activeContextConversation = if (stewardViewActive) {
        remember(conversation.id, conversation.assistantId, conversation.compression, stewardHistory) {
            Conversation(
                id = conversation.id,
                assistantId = conversation.assistantId,
                messageNodes = stewardHistory?.nodes.orEmpty(),
                compression = conversation.compression,
            )
        }
    } else conversation
    val activeCharacterRevision = LocalActiveCharacter.current?.takeIf { it.id == conversation.characterId }?.record?.revision
    var bundledBoardInfo by remember(conversation.id, conversation.characterId) { mutableStateOf<BundledBoardInfo?>(null) }
    var bundledBoardEnabling by remember(conversation.id, conversation.characterId) { mutableStateOf(false) }
    var pendingScriptBundle by remember(conversation.id, conversation.characterId) { mutableStateOf<BundledBoardInfo?>(null) }
    LaunchedEffect(conversation.id, conversation.characterId, board.viewLoaded, board.view == null, activeCharacterRevision) {
        val charId = conversation.characterId
        if (charId == null || !board.viewLoaded || board.view != null) {
            bundledBoardInfo = null
            return@LaunchedEffect
        }
        val info = withContext(Dispatchers.IO) {
            val record = characterRepository.get(charId) ?: return@withContext null
            val extracted = BoardCharacterPackBridge.extractBundledPack(record.card, boardPresetRegistry)
                ?: return@withContext null
            val prefs = context.getSharedPreferences("board_char_bundle_dismiss", Context.MODE_PRIVATE)
            if (prefs.getBoolean("${conversation.id}:${extracted.digestSha256}", false)) null else extracted
        }
        bundledBoardInfo = info
    }
    val enableBundledBoard: (BundledBoardInfo) -> Unit = { info ->
        if (!bundledBoardEnabling) {
            bundledBoardEnabling = true
            board.enableBundledCharacterBoard(info.rawPackJson) { result ->
                bundledBoardEnabling = false
                result.onSuccess {
                    bundledBoardInfo = null
                    toaster.show(context.getString(R.string.board_character_bundle_enabled), type = ToastType.Success)
                }.onFailure { err ->
                    toaster.show(err.message ?: "error", type = ToastType.Error)
                }
            }
        }
    }
    val compressState by vm.compressState.collectAsStateWithLifecycle()
    val compressSuggestion by vm.compressSuggestion.collectAsStateWithLifecycle()
    var showCompressDialog by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    // 摘要生成好、等确认时自动弹一次；关掉后从状态条再打开
    var showReviewDialog by remember(conversation.id) { mutableStateOf(false) }
    var contextAnchor by remember(conversation.id) { mutableStateOf<String?>(null) }
    var inspectorRole by remember(conversation.id) { mutableStateOf("main") }
    var showContextRecordsSheet by remember(conversation.id) { mutableStateOf(false) }
    var showContextBreakdownSheet by remember(conversation.id) { mutableStateOf(false) }
    val work = koinInject<ChatService>().work
    val tasks by remember(work, conversation.id) {
        work?.ledger?.observe(conversation.id.toString()) ?: kotlinx.coroutines.flow.flowOf(emptyList())
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val deferredTasks by remember(work) {
        work?.ledger?.observeDeferred() ?: kotlinx.coroutines.flow.flowOf(emptySet())
    }.collectAsStateWithLifecycle(initialValue = emptySet())
    val visibleTasks = if (deferredTasks.isEmpty()) tasks else tasks.filterNot { it.id in deferredTasks }
    val companionActivity = boardSteward.activity.collectAsStateWithLifecycle().value[stewardKey]
    val soloTarget = boardSteward.soloTargets.collectAsStateWithLifecycle().value[stewardKey]
    val submittedBoard = board.submitted?.takeIf { it.conversationId == stewardKey }
    val boardTarget = companionActivity?.boardTarget
    val buttonInboxRows = remember(stewardInbox) {
        stewardInbox.filter { it.accepted && it.row.source == CompanionEngine.Source.BUTTON.name }
    }
    val needFullRouteEval = boardTarget != null || submittedBoard != null || soloTarget != null || buttonInboxRows.isNotEmpty()
    val fullRouteForBoard = remember(
        needFullRouteEval,
        route,
        chatRows.structuralPathIds,
        loadingJob == null,
    ) {
        if (needFullRouteEval) currentFullRoute() else null
    }
    val activeBoardRequest = remember(companionActivity, fullRouteForBoard) {
        companionActivity?.takeIf { activity ->
            val target = activity.boardTarget ?: return@takeIf false
            fullRouteForBoard?.acceptsDestination(target) == true
        }
    }
    val requested = remember(submittedBoard, fullRouteForBoard) {
        submittedBoard?.takeIf { fullRouteForBoard?.accepts(it, null) == true }
    }
    val pendingUpdates = remember(buttonInboxRows, fullRouteForBoard) {
        if (buttonInboxRows.isEmpty()) emptyList()
        else buttonInboxRows.filter { fullRouteForBoard?.accepts(it.row, null) == true }
    }
    val manualTask = tasks.firstOrNull { it.id == requested?.id && it.conversationId == stewardKey }
    val requestId = manualTask?.takeIf { !it.status.terminal }?.id ?: activeBoardRequest?.boardRequest
        ?: pendingUpdates.firstOrNull()?.row?.id
    val soloResultHere = remember(soloTarget, fullRouteForBoard) {
        soloTarget != null && fullRouteForBoard?.acceptsDestination(soloTarget) == true
    }
    SideEffect {
        board.soloResultHere = soloResultHere
        board.maintenance = requestId?.let { id ->
            val task = tasks.find { it.id == id && it.conversationId == stewardKey }
            val activity = activeBoardRequest?.takeIf { it.boardRequest == id }
            val pending = pendingUpdates.firstOrNull { it.row.id == id }
            if (task?.status?.terminal == true || (task == null && activity == null && !board.updating)) null
            else ChatBoard.Maintenance(id, activity, pending, task, route.identity)
        }
    }
    val currentRequest by rememberUpdatedState(requested)
    LaunchedEffect(board, boardSteward) {
        boardSteward.legacyBoardResults.collect { (itemId, status) ->
            if (currentRequest?.id == itemId && board.focusOpen) {
                val label = when (status) {
                    CompanionEngine.STATUS_DONE -> R.string.board_checked
                    CompanionEngine.STATUS_STOPPED -> R.string.board_update_stopped
                    else -> R.string.board_log_failed
                }
                toaster.show(context.getString(label), onClick = { board.showSharedRequest = true })
            }
        }
    }
    LaunchedEffect(manualTask?.id, manualTask?.status) {
        val task = manualTask ?: return@LaunchedEffect
        if (board.focusOpen && task.status.terminal) {
            val result = when (task.status) {
                WorkStatus.COMPLETED -> R.string.board_checked
                WorkStatus.STOPPED -> R.string.board_update_stopped
                else -> R.string.board_log_failed
            }
            toaster.show(context.getString(result), onClick = { board.sheet = BoardSheet.LOG })
        }
    }
    var treeRoot by remember(conversation.id) { mutableStateOf<WorkTask?>(null) }
    var showWork by remember(conversation.id) { mutableStateOf(false) }
    fun stopWork(task: WorkTask) {
        scope.launch {
            if (work?.control(task, Uuid.random().toString(), WorkAction.STOP) != true) {
                toaster.show(context.getString(R.string.work_conflict), ToastType.Warning)
            }
        }
    }
    if (work != null) {
        treeRoot?.let { WorkTreeConfirmation(work, it) { treeRoot = null } }
        if (showWork || board.selectedWork != null) WorkPanel(
            work, conversation.id.toString(), global = false, initialTask = board.selectedWork,
            onInspect = {
                board.selectedWork = null
                showWork = false
                inspectorRole = it
                showContextBreakdownSheet = true
            },
            onOpenOriginal = { chat, node, message ->
                board.selectedWork = null
                showWork = false
                val host = navController.tablet
                if (host?.activeChatId == chat) {
                    host.session.jump = me.rerere.rikkihub.ui.context.TabletSession.Jump(chat, node, message.toString())
                    host.showChat()
                } else navigateToChatPage(navController, chat, nodeId = node, messageId = message)
            },
            onInsertMainDraft = { targetId, text ->
                Uuid.parseOrNull(targetId)?.let { vm.drafts.insertIntoMainDraft(it, text) } == true
            },
            onUndoMainDraft = { targetId ->
                Uuid.parseOrNull(targetId)?.let { vm.drafts.undoMainDraftInsert(it) } == true
            },
            onDismiss = { board.selectedWork = null; showWork = false },
        )
    }
    var showBackgroundTasks by remember(conversation.id) { mutableStateOf(false) }
    val backgroundShellManager: me.rerere.rikkihub.service.BackgroundShellManager = koinInject()
    val backgroundTasks by remember(backgroundShellManager, conversation.id) {
        backgroundShellManager.observeTasks(conversation.id)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    val backgroundKeepAliveState by backgroundShellManager.keepAliveState.collectAsStateWithLifecycle()
    LaunchedEffect(backgroundShellManager, conversation.id) {
        backgroundShellManager.listTasks(conversation.id)
    }
    if (showBackgroundTasks) {
        val liveConv = chatRows.currentFullConversation()
        val bgCommands = remember(liveConv.messageNodes) {
            me.rerere.rikkihub.ui.components.ai.extractBackgroundTaskCommands(liveConv)
        }
        me.rerere.rikkihub.ui.components.ai.BackgroundTasksSheet(
            conversationId = conversation.id,
            tasks = backgroundTasks,
            keepAliveState = backgroundKeepAliveState,
            commandsByTaskId = bgCommands,
            onStop = { taskId -> backgroundShellManager.stopByUser(conversation.id, taskId) },
            onDismiss = { showBackgroundTasks = false },
        )
    }
    var showClearContextConfirm by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var pendingStaleEdit by remember(inputState) { mutableStateOf<PendingMessageEdit?>(null) }
    var pendingStaleSelection by remember(chatRows.draftOwner, conversation.replyEpoch, inputState) {
        mutableStateOf<Triple<MessageNode, MessageNode, List<Uuid>>?>(null)
    }
    var pendingDelete by remember(chatRows.draftOwner, conversation.replyEpoch) {
        mutableStateOf<ChatVM.DeletionRequest?>(null)
    }
    var pendingCascadeCheckpoint by remember { mutableStateOf<ContextCheckpointRecord?>(null) }
    var lastCompressState by remember(conversation.id) { mutableStateOf<CompressState?>(null) }
    val completedToast = compressState?.takeIf { it.status == CompressStatus.SUCCEEDED }?.let {
        when {
            it.cliNative -> stringResource(R.string.cli_native_complete)
            it.cliOperationId != null -> stringResource(R.string.chat_page_compress_checkpoint_title)
            else -> compressResultMetaLine(it)
        }
    }
    val newConvToast = stringResource(R.string.chat_page_compress_new_conversation_created)
    val clearSuccessToast = stringResource(R.string.chat_page_context_clear_success)
    val revokedToast = stringResource(R.string.chat_page_context_record_revoked)
    LaunchedEffect(compressState) {
        val current = compressState
        val previous = lastCompressState
        lastCompressState = current
        showReviewDialog = current?.status == CompressStatus.AWAITING_REVIEW && current.origin == CompressOrigin.APP
        val sameRun = previous != null &&
            (previous.status == CompressStatus.RUNNING || previous.status == CompressStatus.AWAITING_REVIEW) &&
            previous.startedAt == current?.startedAt
        val targetId = current?.targetConversationId
        if (sameRun && current?.cliOperationId != null && current.status == CompressStatus.FAILED) {
            current.errorMessage?.let { toaster.show(it, type = ToastType.Error) }
        } else if (sameRun && current?.status == CompressStatus.SUCCEEDED) {
            if (targetId != null && current.origin == CompressOrigin.APP) {
                toaster.show(newConvToast, type = ToastType.Success)
                navigateToChatPage(navController, chatId = targetId)
            } else if (completedToast != null) {
                toaster.show(completedToast, type = ToastType.Success)
            }
        }
    }
    val sessions = koinInject<me.rerere.rikkihub.data.cli.AcpSessionManager>()
    val cliProcess by remember(sessions, conversation.id) { sessions.processFor(conversation.id) }
        .collectAsStateWithLifecycle(initialValue = sessions.processState(conversation.id))
    val cliRuntime = cliProcess?.takeIf {
        it.conversationId == conversation.id && it.agentId == conversation.cliSession?.agentId
    }?.runtime?.collectAsStateWithLifecycle()?.value
    val thoughtLevel = conversation.cliSession?.configValues?.get("thought_level")
    var previousLevel by remember(conversation.id) { mutableStateOf(thoughtLevel) }
    LaunchedEffect(conversation.id, thoughtLevel) {
        val old = previousLevel
        if (old != null && thoughtLevel != null && old != thoughtLevel && conversation.cliSession?.inheritedThoughtLevel == true) {
            toaster.show(context.getString(R.string.cli_choice_level_adjusted, old, thoughtLevel), type = ToastType.Info)
        }
        previousLevel = thoughtLevel
    }
    val cliCatalogStore: me.rerere.rikkihub.data.cli.CliCatalogStore = koinInject()
    LaunchedEffect(cliCatalogStore) { cliCatalogStore.ensureLoaded() }
    val cliCatalogs by cliCatalogStore.catalogs.collectAsStateWithLifecycle()
    var showCliSheet by remember(conversation.id) { mutableStateOf(false) }
    var cliSheetTarget by remember(conversation.id) { mutableStateOf<CliInput.Local?>(null) }
    var cliSheetMode by remember(conversation.id) { mutableStateOf(CliSheetMode.FULL) }
    var cliSheetRequestId by remember(conversation.id) { mutableIntStateOf(0) }
    fun openCliSheet(
        target: CliInput.Local? = null,
        mode: CliSheetMode = defaultCliSheetModeForTarget(target),
    ) {
        cliSheetTarget = target
        cliSheetMode = mode
        cliSheetRequestId++
        showCliSheet = true
    }

    val runtimeManager: me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager = koinInject()
    val sharedRuntimeSnapshot by runtimeManager.sharedRuntimeState.collectAsStateWithLifecycle()
    val allWorkspaces by remember(workspaceRepository) { workspaceRepository.listFlow() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val sharedCliWorkspaceId by androidx.compose.runtime.produceState<String?>(
        initialValue = null,
        setting.sharedCliWorkspaceId,
        workspaceRepository,
        sharedRuntimeSnapshot,
        allWorkspaces,
    ) {
        value = workspaceRepository.resolveSharedCliWorkspaceId(setting.sharedCliWorkspaceId)
    }
    val effectivePrimaryWorkspaceId = workspaceTarget?.workspaceId
    val effectiveWorkspaceIds = remember(workspaceTarget?.workspaceIds) {
        workspaceTarget?.workspaceIds.orEmpty().map { it.toString() }
    }
    val isLockedEmptyWorkspace = conversation.isLockedToEmptyWorkspace
    val cliWorkspaceId = effectivePrimaryWorkspaceId?.toString()
        ?: sharedCliWorkspaceId.takeUnless { isLockedEmptyWorkspace }
    val cliUsesSharedWorkspace = !isLockedEmptyWorkspace && effectivePrimaryWorkspaceId == null && sharedCliWorkspaceId != null
    val cliWorkspace = remember(cliWorkspaceId, allWorkspaces) {
        if (cliWorkspaceId == null || cliWorkspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID) {
            null
        } else {
            allWorkspaces.firstOrNull { it.id == cliWorkspaceId }
        }
    }
    val freehandWorkspace = cliWorkspace?.takeIf {
        it.mode == WorkspaceMode.FREEHAND && effectivePrimaryWorkspaceId?.toString() == it.id
    }
    val freehandLocation = freehandWorkspace?.let { workspace ->
        val location = if (workspace.remoteEnabled) {
            val remote = koinInject<WorkspaceRemoteService>()
            val status by remember(workspace.id) { remote.observeStatus(workspace.id) }
                .collectAsStateWithLifecycle(initialValue = null)
            listOfNotNull("SSH", status?.config?.host).joinToString(" · ")
        } else stringResource(R.string.freehand_phone)
        "${workspace.name} · ${stringResource(R.string.workspace_mode_short_freehand)} · $location"
    }
    val contextDisplayToggle = remember(
        assistant.followContextEdits,
        freehandWorkspace == null,
        chatRows.contextDisplay.isEmpty,
        chatRows.showOriginalContext,
        chatRows,
        chatListState,
    ) {
        ContextDisplayToggle(
            following = assistant.followContextEdits && freehandWorkspace == null,
            hasChanges = !chatRows.contextDisplay.isEmpty,
            showingOriginal = chatRows.showOriginalContext,
            onToggle = {
                chatRows.applyContextDisplayWithAnchor(
                    nextDisplay = chatRows.contextDisplay,
                    nextShowOriginal = !chatRows.showOriginalContext,
                    listState = chatListState,
                    reading = readingPosition,
                )
            },
        )
    }
    fun latestConversation(): Conversation = chatRows.currentFullConversation()
    val decideCompact = androidx.compose.runtime.key(conversation.id, stewardViewActive) { rememberCompactDecision() }
    var requestingCompact by remember(conversation.id) { mutableStateOf(false) }
    var pendingShell by remember(conversation.id) { mutableStateOf<Job?>(null) }
    LaunchedEffect(pendingShell) {
        val command = pendingShell ?: return@LaunchedEffect
        command.join()
        if (pendingShell === command) pendingShell = null
    }
    val freehandAgy = conversation.cliSession?.isFreehandAgy == true
    val compactAvailable = if (freehandAgy) {
        conversation.cliSession.canCompactFreehand(cliRuntime)
    } else cliRuntime?.commands?.any { it.name == "compact" } == true
    fun compactMain(draft: List<UIMessagePart>?, appSummary: Boolean = freehandAgy && !compactAvailable) {
        if (requestingCompact) return
        if (draft != null && freehandAgy && !compactAvailable) {
            toaster.show(context.getString(R.string.freehand_no_compact), type = ToastType.Info)
            return
        }
        val id = conversation.id
        val target = workspaceTarget ?: return
        val binding = WorkspaceSelection.pendingFor(target, conversation.id)
        val commandText = inputState.textContent.text
        val commandFiles = inputState.messageContent
        requestingCompact = true
        scope.launch {
            try {
                if (draft == null) {
                    val hint = if (!appSummary && compactAvailable) {
                        R.string.cli_summary_native
                    } else R.string.cli_summary_app
                    val message = if (freehandAgy && appSummary) {
                        listOfNotNull(
                            if (!compactAvailable) context.getString(R.string.freehand_no_compact) else null,
                            context.getString(hint),
                            context.getString(R.string.freehand_summary_hint),
                        ).joinToString("\n")
                    } else context.getString(hint)
                    if (decideCompact(message, false) != true) return@launch
                }
                val accepted = vm.compactCli(
                    latestConversation().revision, draft, decideCompact, sessions, useAppSummary = appSummary,
                    expectedWorkspace = binding?.resolve(target) ?: target,
                )
                if (accepted && draft != null && latestConversation().id == id && inputState.textContent.text === commandText &&
                    inputState.messageContent === commandFiles && !inputState.isEditing() && inputState.directAttachments.isEmpty()
                ) inputState.clearInput()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (latestConversation().id == id) {
                    val message = workspaceErrorResource(e.message)?.let { context.getString(it) }
                        ?: e.message ?: context.getString(R.string.error_title_compress_conversation)
                    toaster.show(message, type = ToastType.Error)
                }
            } finally {
                requestingCompact = false
            }
        }
    }
    fun openCompress() {
        if (!stewardViewActive && isAgy) compactMain(null) else showCompressDialog = true
    }
    if (showCliSheet) {
        val cliSheetConversation = chatRows.currentFullConversation()
        CliSessionSheet(
            target = cliSheetTarget,
            initialMode = cliSheetMode,
            requestId = cliSheetRequestId,
            conversation = cliSheetConversation,
            assistant = assistant,
            settings = setting,
            workspaceId = cliWorkspaceId,
            processState = cliProcess,
            onDismiss = { showCliSheet = false },
            freehandLocation = freehandLocation,
            generationBusy = loadingJob != null || chatRows.hasPendingApproval,
            onFreehandCompact = { appSummary ->
                showCliSheet = false
                compactMain(null, appSummary)
            },
            onOpenWorkspace = {
                showCliSheet = false
                cliWorkspaceId?.let { navController.navigate(Screen.WorkspaceDetail(it)) }
            },
            onSelectAgent = { agentId ->
                if (!showCliSheet) return@CliSessionSheet
                if (freehandWorkspace != null || freehandAgy) showCliSheet = false
                vm.selectCli(agentId, freehand = freehandWorkspace != null && agentId == CliAgent.AGY)?.let { newChat ->
                    showCliSheet = false
                    navigateToChatPage(navController, chatId = newChat)
                }
            },
            onExitCliToOrdinaryChat = {
                vm.exitCliToOrdinaryChat()
                showCliSheet = false
            },
            onPermissionMode = vm::setCliPermissionMode,
            onConfigOption = { id, value -> vm.setCliConfigOption(chatRows.currentFullConversation(), id, value) },
            onModel = { vm.setCliModel(chatRows.currentFullConversation(), it) },
            onMode = { vm.setCliMode(chatRows.currentFullConversation(), it) },
            onRestart = {
                vm.restartCliSession()
                showCliSheet = false
            },
            onAssistantDefault = vm::setCliAssistantDefault,
            onOpenTerminal = { command ->
                val wsId = cliWorkspaceId ?: return@CliSessionSheet
                showCliSheet = false
                navController.navigate(Screen.WorkspaceTerminal(wsId, command?.ifBlank { null }))
            },
            onUpdateSettings = { vm.updateSettings(it) },
            stderrTail = vm::cliStderrTail,
            remoteWorkspace = !cliUsesSharedWorkspace && cliWorkspace?.remoteEnabled == true,
            workspaceResolved = cliWorkspaceId == null ||
                cliWorkspaceId == WorkspaceRuntimeIds.SHARED_CLI_HOST_ID ||
                cliWorkspace != null,
            workspace = cliWorkspace,
            usesSharedWorkspace = cliUsesSharedWorkspace,
            onProfileMode = vm::setCliProfileMode,
            onWorkspaceAgent = vm::setCliWorkspaceAgent,
            onReplaceWorkspaceAgentBody = vm::setCliReplaceWorkspaceAgentBody,
            onBuildAgyPreview = vm::buildAgyContextPreview,
            onLoadAgyTraceDetail = vm::readAgyTranscriptStepDetail,
            onRunAgySelfTest = {
                val wsId = cliWorkspaceId ?: error("No workspace")
                vm.runAgyGuardSelfTest(wsId)
            },
            onOpenCliSettings = {
                showCliSheet = false
                navController.navigate(Screen.SettingCli)
            },
            onProbeCatalog = { agentId -> vm.probeCliCatalog(agentId, cliWorkspaceId) },
        )
    }
    var previewMode by rememberSaveable { mutableStateOf(false) }
    if (previewMode || stewardViewActive) SideEffect { readingPosition?.cancel() }
    val pendingLocate = readingPosition?.pendingSearchLocate
    LaunchedEffect(pendingLocate) {
        if (pendingLocate != null) {
            if (stewardViewActive) stewardViewActive = false
            if (previewMode) previewMode = false
            if (previewRequest != null) onPreviewFile(null)
        }
    }
    val hazeState = rememberHazeState()
    var showFilesSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var readingSample by remember(conversation.id, conversation.assistantId, stewardViewActive) { mutableStateOf<String?>(null) }
    var readingViewport by remember(conversation.id, stewardViewActive) { mutableStateOf(IntSize.Zero) }
    var showNotesSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var showPromptSheet by rememberSaveable(conversation.id.toString(), stewardViewActive) { mutableStateOf(false) }
    var showInjectionSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    var showSearchSheet by remember(conversation.id, stewardViewActive) { mutableStateOf(false) }
    // 上次开着的搜索方式，「网络搜索」按钮点开时恢复它
    var lastSearchMode by rememberSharedPreferenceString("lastWebSearchMode")
    val assistantId = conversation.assistantId
    val searchEnabledMsg = stringResource(R.string.web_search_enabled)
    val searchDisabledMsg = stringResource(R.string.web_search_disabled)
    val defaultSearchModel = currentChatModel
    val codexSessions = if (conversation.cliSession == null && defaultSearchModel?.findProvider(setting.providers) is ProviderSetting.Codex) {
        koinInject<CodexSessions>()
    } else null
    val codexDialog = if (codexSessions != null) {
        androidx.compose.runtime.key(conversation.id) {
            remember(conversation.id) { codexSessions.observe(conversation.id.toString()) }
                .collectAsStateWithLifecycle(initialValue = CodexDialog()).value
        }
    } else null
    val contextModel = if (codexDialog != null && defaultSearchModel != null && (showFilesSheet || showCompressDialog)) {
        val accounts by koinInject<CodexAccountRepository>().accounts.collectAsStateWithLifecycle()
        codexDialog.previewModel(defaultSearchModel, accounts, loadingJob?.isActive == true)
    } else defaultSearchModel
    val searchModel = defaultSearchModel?.let { codexDialog?.modelFor(it) ?: it }
    val effectiveSearch = codexDialog?.search?.let { it == "local" } ?: enableWebSearch
    val canToggleSearch = !stewardViewActive
    val searchMode = when {
        !canToggleSearch -> SearchMode.OFF
        conversation.cliSession != null -> if (enableWebSearch) SearchMode.LOCAL else SearchMode.OFF
        else -> currentSearchMode(effectiveSearch, searchModel)
    }
    val onUpdateSearchMode: (SearchMode) -> Unit = update@{ mode ->
        if (mode != SearchMode.OFF) lastSearchMode = mode.name
        if (codexSessions != null) {
            val search = when (mode) {
                SearchMode.OFF -> "off"
                SearchMode.BUILT_IN -> "native"
                SearchMode.LOCAL -> "local"
            }
            scope.launch { codexSessions.edit(conversation.id.toString()) { it.copy(search = search) } }
            return@update
        }
        // 助手和模型都从最新的设置里取，不用界面手里的旧快照覆盖
        vm.updateSettings { latest ->
            val current = latest.getAssistantById(assistantId) ?: latest.getCurrentAssistant()
            val model = currentChatModel?.id?.let { latest.findModelById(it) }
            latest.copy(
                assistants = latest.assistants.map { assistant ->
                    if (assistant.id == current.id) {
                        assistant.copy(enableWebSearch = mode == SearchMode.LOCAL)
                    } else {
                        assistant
                    }
                },
                providers = if (model == null) {
                    latest.providers
                } else {
                    latest.providers.map { provider ->
                        provider.editModel(
                            model.copy(
                                tools = if (mode == SearchMode.BUILT_IN) {
                                    model.tools + BuiltInTools.Search
                                } else {
                                    model.tools - BuiltInTools.Search
                                }
                            )
                        )
                    }
                },
            )
        }
        toaster.show(
            message = if (mode != SearchMode.OFF) searchEnabledMsg else searchDisabledMsg,
            duration = 1.seconds,
            type = if (mode != SearchMode.OFF) ToastType.Success else ToastType.Normal,
        )
    }
    val onUpdateSearchService: (Int) -> Unit = { index ->
        vm.updateSettings { latest -> latest.copy(searchServiceSelected = index) }
    }
    val polishErrorMessages = mapOf(
        PromptPolishException.Reason.NO_MODEL to stringResource(R.string.chat_input_polish_error_no_model),
        PromptPolishException.Reason.EMPTY_RESULT to stringResource(R.string.chat_input_polish_error_empty),
    )
    LaunchedEffect(vm, loadingJob) {
        if (loadingJob == null) vm.finishedReplyNotice()?.let { toaster.show(context.getString(it)) }
    }
    val polishFailed = stringResource(R.string.chat_input_polish_failed)
    LaunchedEffect(vm) {
        vm.promptPolishErrors.collect { error ->
            val message = (error as? PromptPolishException)?.let { polishErrorMessages[it.reason] }
                ?: "$polishFailed: ${error.message ?: error.javaClass.simpleName}"
            toaster.show(message, type = ToastType.Error)
        }
    }
    val attachmentPickerActions = rememberChatAttachmentPickerActions(
        inputState = inputState,
        setting = setting,
        owner = vm,
        recipient = if (stewardViewActive) null else listOf(
            conversation.id, conversation.generation, conversation.assistantId, inputState.editingMessage,
            currentChatModel?.id, conversation.cliSession?.agentId, conversation.cliSession?.runtimeGeneration,
        ).joinToString(":"),
        onAttachmentAdded = { showFilesSheet = false },
    )
    val routeActivity = context as? RouteActivity
    val onUpdateAssistant: (Assistant) -> Unit = { updated ->
        // 面板改的是界面上的这份助手：只把改到的字段写到最新的助手上
        val base = assistant
        vm.updateSettings { latest ->
            latest.copy(
                assistants = latest.assistants.map { current ->
                    if (current.id == updated.id) mergeObjectEdits(Assistant.serializer(), base, updated, current)
                    else current
                }
            )
        }
    }
    val onUpdateConversation: (Conversation) -> Unit = { updated ->
        val live = latestConversation()
        val safeUpdated = if (updated.messageNodes.isEmpty() && live.messageNodes.isNotEmpty()) {
            updated.copy(messageNodes = live.messageNodes)
        } else {
            updated
        }
        vm.updateConversation(safeUpdated)
        vm.saveConversationAsync()
    }

    val cliProvider = rememberCliSlashProvider(conversation.cliSession?.agentId, cliRuntime)
    val cliEnabled = conversation.cliSession != null
    val noWorkspaceError = stringResource(R.string.cli_error_no_workspace)
    val remoteWorkspaceCliError = stringResource(R.string.cli_error_remote_workspace)
    val completionProviders = remember(
        effectivePrimaryWorkspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped, workspaceRepository, cliProvider,
    ) {
        listOfNotNull(cliProvider) + effectivePrimaryWorkspaceId?.let { workspaceId ->
            listOf(
                WorkspaceCompletionProvider(
                    workspaceId = workspaceId.toString(),
                    repository = workspaceRepository,
                    currentCwd = conversation.workspaceCwd,
                    scoped = conversation.workspaceCwdScoped,
                )
            )
        }.orEmpty()
    }

    ChatTTSAutoPlayHost(vm = vm, setting = setting)

    val strongBlack = LocalAmoledStrong.current
    val reading = readingPreset(ReadingScene.CHAT, conversationAssistant)
    val hasCustomBg = !strongBlack && reading == null && conversationAssistant?.hasReadingBackdrop == true
    val canClear = activeShowContextControls && if (stewardViewActive) {
        remember(stewardHistory) { canClearContext(stewardHistory?.nodes.orEmpty()) }
    } else {
        chatRows.canClearMainContext
    }
    val stewardSubtitle = if (route.usesAgy) {
        val cliLabel = remember(cliRuntime, cliCatalogs, cliWorkspaceId, conversation.cliSession) {
            conversation.cliSession?.let { cli ->
                cliCatalogs.resolveModelLabel(cli, cliRuntime, cliWorkspaceId) ?: cli.modelId
            }
        }
        if (cliLabel.isNullOrBlank()) "agy" else "agy · $cliLabel"
    } else {
        route.apiModel?.selectionLabel(setting.providers,
            if (route.fixedModelId != null) route.config.stewardCliEffort else setting.chatEffort(assistant))
            ?: stringResource(R.string.model_list_select_model)
    }
    if (routeActivity != null) {
        val request by routeActivity.assistiveCommands.collectAsStateWithLifecycle()
        LaunchedEffect(request, conversation.id, conversation.cliSession?.agentId, cliWorkspaceId) {
            val pending = request ?: return@LaunchedEffect
            if (pending.command is AssistiveChatCommand.Cli && (conversation.cliSession == null || cliWorkspaceId == null)) {
                return@LaunchedEffect
            }
            if (pending.conversationId != conversation.id || pending.command == AssistiveChatCommand.DICTATE ||
                !routeActivity.takeAssistiveCommand(pending)
            ) return@LaunchedEffect
            when (val command = pending.command) {
                AssistiveChatCommand.CAMERA -> {
                    runCatching { attachmentPickerActions.onTakePicture() }.onFailure {
                        routeActivity.showAssistiveMessage(R.string.assistive_action_unavailable)
                    }
                }
                AssistiveChatCommand.SCROLL_BOTTOM -> {
                    val count = chatRows.totalRowCount()
                    requestMainBottom(count + 5, minItems = count + 1)
                }
                AssistiveChatCommand.DICTATE -> Unit
                is AssistiveChatCommand.Context -> {
                    stewardViewActive = false
                    inspectorRole = "main"
                    contextAnchor = command.messageId?.toString()
                    showContextRecordsSheet = contextAnchor != null
                    showContextBreakdownSheet = contextAnchor == null
                }
                is AssistiveChatCommand.Cli -> {
                    if (command.target != workspaceTarget || WorkspaceSelection.pendingFor(conversation) != null) {
                        toaster.show(context.getString(R.string.workspace_send_changed), type = ToastType.Error)
                        return@LaunchedEffect
                    }
                    stewardViewActive = false
                    when (val input = CliInput.parse(command.text)) {
                        is CliInput.LocalCommand -> {
                            if (input.local == CliInput.Local.LOGIN) {
                                val agent = CliAgent.find(setting, conversation.cliSession?.agentId ?: return@LaunchedEffect)
                                navController.navigate(Screen.WorkspaceTerminal(cliWorkspaceId ?: return@LaunchedEffect, agent?.loginCommand?.ifBlank { null }))
                            } else openCliSheet(target = input.local)
                            command.accepted()
                        }
                        CliInput.Prompt -> if (isAgy && CliInput.slashName(command.text) == "compact") {
                            if (!inputState.isEmpty() || inputState.isEditing()) {
                                toaster.show(context.getString(R.string.cli_draft_kept), type = ToastType.Info)
                            } else {
                                inputState.setMessageText(command.text)
                                command.accepted()
                                compactMain(inputState.getContents())
                            }
                        }
                        is CliInput.Shell -> Unit
                    }
                }
            }
        }
    }
    val filesManager: FilesManager = koinInject()
    val materialRecipientBase = recipient?.let { identity ->
        val label = when (stewardBackend) {
            is CompanionEngine.StewardBackend.Api -> stewardBackend.recipientLabel
            is CompanionEngine.StewardBackend.Agy -> stewardSubtitle
            is CompanionEngine.StewardBackend.Unavailable -> return@let null
        }
        MaterialRecipient(
            identity,
            "${route.key}:${route.conversation.generation}:${route.assistant.id}:$companionKey",
            "$companionTitle · $label",
            stewardBackend !is CompanionEngine.StewardBackend.Api || me.rerere.ai.provider.Modality.IMAGE in stewardBackend.model.inputModalities,
            branch = null,
        )
    }
    val needMaterialBranch = materialRecipientBase != null &&
        (stewardViewActive || materialDraft.visible || materialDraft.hasContent() || showFilesSheet || showNotesSheet)
    val materialBranch by produceState<String?>(
        initialValue = null,
        needMaterialBranch,
        route,
        chatRows.structuralPathIds,
        loadingJob == null,
    ) {
        if (!needMaterialBranch) {
            value = null
            return@produceState
        }
        val fullRoute = currentFullRoute()
        value = withContext(Dispatchers.Default) { fullRoute.encodeDestination() }
    }
    val materialRecipient = materialRecipientBase?.copy(branch = materialBranch)
    fun resolveMaterialRecipient(): MaterialRecipient? {
        val base = materialRecipient ?: return null
        return if (base.branch != null) base else base.copy(branch = currentFullRoute().encodeDestination())
    }
    val latestMaterialKey by rememberUpdatedState(materialRecipient?.key)
    var routing by remember(conversation.id) { mutableStateOf(false) }
    var partialDelivery by remember(conversation.id) {
        mutableStateOf<Pair<String, kotlinx.coroutines.CompletableDeferred<Boolean>>?>(null)
    }
    partialDelivery?.let { (issues, decision) ->
        AlertDialog(
            onDismissRequest = { decision.complete(false) },
            text = { Text(issues, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { decision.complete(true) }) { Text(stringResource(R.string.material_send_valid)) } },
            dismissButton = { TextButton(onClick = { decision.complete(false) }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    fun sendRoutedAttachments(answer: Boolean): Boolean {
        if (routing) return true
        if (inputState.agyHistoryEditor) return false
        val direct = inputState.directAttachments
        if (direct.isEmpty()) return false
        if (inputState.savingSketch) {
            toaster.show(context.getString(R.string.material_saving), type = ToastType.Info)
            return true
        }
        if (materialRecipient == null || direct.any { inputState.materialTarget(it) != materialRecipient.key }) {
            toaster.show(context.getString(R.string.collab_reselect_hint), type = ToastType.Error)
            return true
        }
        val main = inputState.getContents()
        val binding = WorkspaceSelection.pendingFor(conversation)
        if (main.isNotEmpty()) {
            if (conversation.cliSession == null && currentChatModel == null) {
                toaster.show(context.getString(R.string.media_creation_page_select_model_first), type = ToastType.Error)
                return true
            }
            if (binding == null && conversation.cliSession != null && cliWorkspace?.remoteEnabled == true) {
                toaster.show(remoteWorkspaceCliError, type = ToastType.Error)
                return true
            }
            val input = inputState.textContent.text.toString()
            if (cliEnabled && (CliInput.parse(input) != CliInput.Prompt || isAgy && CliInput.slashName(input) == "compact")) {
                toaster.show(context.getString(R.string.collab_main_command), type = ToastType.Error)
                return true
            }
        }
        val target = conversation.id
        val capturedVisitToken = vm.currentPageVisitToken()
        val originalText = inputState.textContent.text.toString()
        val originalParts = inputState.messageContent
        val originalNotes = inputState.notes
        routing = true
        scope.launch {
            try {
                if (binding != null) {
                    try {
                        binding.resolve(requireNotNull(workspaceTarget))
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        val reason = if (binding.workspaceId == null) R.string.workspace_unbind_failed_draft
                            else R.string.workspace_bind_failed_draft
                        toaster.show(context.getString(reason), type = ToastType.Error)
                        return@launch
                    }
                }
                val payload = filesManager.prepareMaterial(direct, acceptsImages = materialRecipient.acceptsImages, allowPartial = true)
                if (payload.rejected.isNotEmpty()) {
                    val issues = payload.rejected.joinToString("\n") { it.second.describe(context) }
                    if (main.isEmpty() && payload.sources.isEmpty()) {
                        toaster.show(issues, type = ToastType.Error)
                        return@launch
                    }
                    val decision = kotlinx.coroutines.CompletableDeferred<Boolean>()
                    partialDelivery = issues to decision
                    try {
                        if (!decision.await()) return@launch
                    } finally {
                        partialDelivery = null
                    }
                }
                if (latestConversation().id != target || latestMaterialKey != materialRecipient.key ||
                    vm.conversation.value.draftOwner != chatRows.draftOwner || draft.activeInput !== inputState ||
                    direct.any { inputState.materialTarget(it) != materialRecipient.key }
                ) {
                    toaster.show(context.getString(R.string.collab_reselect_hint), type = ToastType.Error)
                    return@launch
                }
                val submitted = payload.sources.map { it.first }
                if (submitted.isNotEmpty()) {
                    val operation = inputState.materialSubmission("${materialRecipient.key}:${payload.sources}")
                    val fullConv = latestConversation()
                    vm.drafts.save(fullConv, draft)?.join()
                    val result = boardSteward.submitMaterial(target, payload.documents, payload.images,
                        materialRecipient.identity, operation, currentFullRoute().pathFingerprint)
                    if (result.isFailure) {
                        toaster.show(result.exceptionOrNull()?.message ?: context.getString(R.string.collab_retry_failed), type = ToastType.Error)
                        return@launch
                    }
                    inputState.receivedMaterial(operation)
                    inputState.messageContent = inputState.messageContent.filterNot { part -> submitted.any { it === part } }
                    vm.drafts.save(latestConversation(), draft)
                    toaster.show(context.getString(R.string.collab_sent, companionTitle), type = ToastType.Success)
                }
                if (main.isNotEmpty() && vm.conversation.value.draftOwner == chatRows.draftOwner) {
                    if (!vm.handleMessageSend(main, answer, expectedWorkspace = workspaceTarget, binding = binding, visitToken = capturedVisitToken)) return@launch
                    val sent = originalParts.filterNot { part -> direct.any { it === part } }
                    inputState.messageContent = inputState.messageContent.filterNot { part -> sent.any { it === part } }
                    inputState.notes = inputState.notes - originalNotes.toSet()
                    if (inputState.textContent.text.toString() == originalText && inputState.messageContent.isEmpty()) {
                        inputState.clearInput()
                    } else if (originalText.isNotEmpty() && inputState.textContent.text.startsWith(originalText)) {
                        inputState.textContent.edit { replace(0, originalText.length, "") }
                    }
                    vm.drafts.save(vm.conversation.value, draft)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (limit: MaterialLimit) {
                if (latestConversation().id == target) toaster.show(limit.describe(context), type = ToastType.Error)
            } catch (_: Exception) {
                if (latestConversation().id == target) toaster.show(context.getString(R.string.collab_unreadable), type = ToastType.Error)
            } finally {
                routing = false
            }
        }
        return true
    }
    val latestLoadingJob by rememberUpdatedState(loadingJob)
    val latestOnPreviewFile by rememberUpdatedState(onPreviewFile)
    val handleCompressAndRetry = remember(vm) { { id: Uuid -> vm.compressAndRetry(id) } }
    val handlePreviewWorkspaceFile = remember { { path: String -> latestOnPreviewFile(WorkspacePreviewRequest(path = path)) } }
    val handlePreviewWorkspaceRequest = remember { { req: WorkspacePreviewRequest -> latestOnPreviewFile(req) } }
    val handleOpenContextBreakdown: (Uuid) -> Unit = remember(conversation.id) {
        { messageId ->
            contextAnchor = messageId.toString()
            inspectorRole = "main"
            showContextRecordsSheet = true
        }
    }
    val replacementPicker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(), vm::replaceMissingAttachment,
    )
    vm.attachmentRequest?.takeIf { it.source.id == conversation.id }?.let { request ->
        LaunchedEffect(request) {
            toaster.show(context.getString(R.string.history_replace_file, request.missing.name))
            replacementPicker.launch(arrayOf(request.missing.mime.ifBlank { "*/*" }))
        }
    }
    val attachedSend by vm.attachedSend.collectAsStateWithLifecycle()
    val bindingStatus = conversation.cliSession?.agyBindingStatus
    var canRetryFork by remember(conversation.id, bindingStatus) { mutableStateOf(false) }
    LaunchedEffect(conversation.id, bindingStatus) {
        if (bindingStatus == "NEEDS_CHOICE" || bindingStatus == "WAITING_SOURCE") {
            canRetryFork = vm.canRetryFork()
        }
    }
    val historyStatus = vm.historyStatus(conversation) ?: bindingStatus.takeIf { canRetryFork }
    val connected = conversation.cliSession?.takeIf { it.agyBindingStatus == "CONNECTED" }?.agyBindingId
    var shownBinding by rememberSaveable(conversation.id.toString()) { mutableStateOf(connected) }
    var connectedReply by rememberSaveable(conversation.id.toString()) { mutableStateOf<String?>(null) }
    LaunchedEffect(connected) {
        if (connected == null || connected == shownBinding) return@LaunchedEffect
        shownBinding = connected
        // The verified handover can arrive before the reply placeholder. Never pin it to a later job.
        val turn = vm.conversationJob.value
        val anchor = if (turn?.isActive == true) {
            combine(vm.replyMessageId, vm.conversationJob, ::Pair)
                .first { (id, job) -> id != null || job !== turn }.takeIf { it.second === turn }?.first
        } else null
        if (anchor != null) connectedReply = anchor.toString()
        else toaster.show(context.getString(R.string.workspace_history_connected), type = ToastType.Success)
    }
    val latestAttachedSend by rememberUpdatedState(attachedSend)
    val latestTarget by rememberUpdatedState(workspaceTarget)
    val handleContinueAttached = remember(vm) {
        { state: AttachedSendState -> latestTarget?.let { vm.continueAttachedSend(state, it) } ?: Unit }
    }
    vm.review?.let { item ->
        WorkspaceReviewSheet(vm, item, chatRows.currentFullConversation(), workspaceTarget, allWorkspaces, attachedSend?.messageId)
    }
    vm.pendingAttachedSendChoice?.let { (attachedId, pendingParts, pendingAnswer, target, runId) ->
        AlertDialog(
            onDismissRequest = vm::dismissAttachedSendChoice,
            title = { Text(stringResource(R.string.agy_attached_send_blocking_title)) },
            text = {
                val stale = latestAttachedSend?.let { it.messageId != attachedId || it.runId != runId } != false
                val message = when {
                    stale -> R.string.workspace_review_changed
                    target != workspaceTarget -> R.string.workspace_send_changed
                    else -> R.string.agy_attached_send_blocking_body
                }
                Text(stringResource(message))
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val original = latestAttachedSend?.takeIf { it.messageId == attachedId && it.runId == runId }
                    if (original?.canContinueWithConfirm == true) {
                        TextButton(onClick = {
                            vm.dismissAttachedSendChoice()
                            handleContinueAttached(original)
                        }) {
                            Text(stringResource(R.string.agy_attached_send_continue_original))
                        }
                    }
                    TextButton(
                        enabled = original != null && target == workspaceTarget && inputState.getContents() == pendingParts &&
                            !inputState.isEditing() && WorkspaceSelection.pendingFor(conversation) == null,
                        onClick = {
                            vm.dismissAttachedSendChoice()
                            if (original != null && inputState.getContents() == pendingParts &&
                                vm.handleMessageSend(pendingParts, pendingAnswer, expectedWorkspace = target, binding = null, skip = original)
                            ) {
                                inputState.clearInput()
                            }
                        },
                    ) {
                        Text(stringResource(R.string.agy_attached_send_skip_and_send))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissAttachedSendChoice) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    var pendingRegeneration by remember(conversation.id, workspaceTarget) {
        mutableStateOf<PendingRegeneration?>(null)
    }
    val regenTabletHost = LocalTablet.current
    val latestDirectPinEligible by rememberUpdatedState(
        !previewMode &&
            !stewardViewActive &&
            activeVisitToken != 0L &&
            (regenTabletHost?.enabled != true ||
                (regenTabletHost.activeChatId == conversation.id &&
                    regenTabletHost.chatVisible &&
                    !regenTabletHost.leaving)) &&
            setting.displaySetting.resolvedChatScrollMode() == ChatScrollMode.PIN_MESSAGE,
    )
    val latestOnDirectRegeneratePinAdmitted by rememberUpdatedState(onDirectRegeneratePinAdmitted)
    fun submitRegenerate(
        message: UIMessage,
        target: WorkspaceTarget,
        source: Conversation,
        includeOnce: Boolean = false,
    ) {
        vm.regenerateAtMessage(
            message = message,
            target = target,
            includeOnce = includeOnce,
            source = source,
            directPinEligible = latestDirectPinEligible,
            onDirectPinAdmitted = { intent, sourceMainAnchor, originalAnswerMessageId, originalAnswerMessageIds ->
                latestOnDirectRegeneratePinAdmitted(
                    intent,
                    sourceMainAnchor,
                    originalAnswerMessageId,
                    originalAnswerMessageIds,
                )
            },
        )
    }
    val handleRegenerate = remember(vm, board, context, toaster, workspaceTarget) {
        regenerate@{ msg: UIMessage ->
            if (!board.canLeaveEditor() || workspaceTarget == null) return@regenerate
            val pendingAttached = latestAttachedSend?.takeIf { it.messageId == msg.id }
            if (pendingAttached != null) {
                handleContinueAttached(pendingAttached)
                return@regenerate
            }
            val current = latestConversation()
            val agy = current.cliSession?.agentId == CliAgent.AGY
            val question = if (agy) current.agyQuestion(msg) else msg
            if (question == null) {
                toaster.show(context.getString(if (current.isAgyLocalCommand(msg.id)) R.string.history_edit_command
                    else R.string.history_question_missing))
                return@regenerate
            }
            val excluded = current.excludedAgyQuestion(msg).isNotEmpty()
            if (excluded || current.cliSession != null && !agy && msg.role == MessageRole.USER) {
                pendingRegeneration = PendingRegeneration(msg, excluded, current)
            } else submitRegenerate(msg, workspaceTarget, source = current)
        }
    }
    pendingRegeneration?.let { (message, excluded, source) ->
        AlertDialog(
            onDismissRequest = { pendingRegeneration = null },
            title = { Text(stringResource(R.string.regenerate)) },
            text = {
                Text(stringResource(if (excluded) R.string.history_answer_once_question else R.string.regenerate_confirm_message))
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingRegeneration = null
                    val current = latestConversation()
                    if (current.replyEpoch != source.replyEpoch || current.cliSession?.agentId == CliAgent.AGY &&
                        current.agyQuestion(message)?.let { current.agyFollowing(it) } !=
                        source.agyQuestion(message)?.let { source.agyFollowing(it) }
                    ) toaster.show(context.getString(R.string.history_edit_changed))
                    else if (workspaceTarget != null) {
                        submitRegenerate(message, workspaceTarget, source = source, includeOnce = excluded)
                    }
                }) { Text(stringResource(if (excluded) R.string.history_answer_once else R.string.regenerate)) }
            },
            dismissButton = { TextButton(onClick = { pendingRegeneration = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    val handleEdit = remember(vm) { { msg: UIMessage -> vm.startMessageEdit(msg); Unit } }
    val forkHost = LocalTablet.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun openFork(id: Uuid) {
        val current = latestConversation()
        if (current.id != conversation.id || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            forkHost?.enabled == true && (forkHost.activeChatId != conversation.id || forkHost.leaving)
        ) return
        draft.pendingFork = null
        vm.drafts.save(current, draft)
        navigateToChatPage(navController, chatId = id)
    }
    val latestOpenFork by rememberUpdatedState(::openFork)
    val handleForkMessage: (UIMessage) -> Unit = remember(
        vm, scope, conversation.id, conversation.generation, context, toaster,
    ) {
        { message ->
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                val live = vm.workspaceView(vm.conversation.value, vm.settings.value)
                if (live.id != conversation.id || live.generation != conversation.generation ||
                    live.messageNodes.none { it.currentMessage.id == message.id }
                ) {
                    toaster.show(context.getString(R.string.history_edit_changed), type = ToastType.Info)
                    return@launch
                }
                vm.forkMessage(live, message.id)?.let(latestOpenFork)
            }
        }
    }
    val handleForkNode: (Uuid, UIMessage, List<Pair<Uuid, Uuid>>) -> Unit = remember(
        vm, scope, conversation.id, conversation.generation, context, toaster,
    ) {
        { nodeId, message, seenPrefixIds ->
            scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                val live = vm.workspaceView(vm.conversation.value, vm.settings.value)
                if (live.id != conversation.id || live.generation != conversation.generation ||
                    !verifyForkPrefixUnchanged(seenPrefixIds, nodeId, message.id, live.messageNodes)
                ) {
                    toaster.show(context.getString(R.string.history_edit_changed), type = ToastType.Info)
                    return@launch
                }
                vm.forkMessage(live, message.id)?.let(latestOpenFork)
            }
        }
    }
    draft.deletions.forEach { (token, undo) ->
        key(token) {
            LaunchedEffect(draft, token) {
                val remaining = undo.expires - System.currentTimeMillis()
                if (remaining > 0) {
                    toaster.show(
                        context.getString(if (undo.attachment) R.string.history_attachment_removed else R.string.history_message_deleted),
                        duration = minOf(remaining.milliseconds, 6.seconds),
                        action = ToastAction(context.getString(if (undo.attachment) R.string.history_page_undo else R.string.history_restore_message)) {
                            readingPosition?.cancel()
                            vm.restoreDeletion(draft, token)
                        },
                    )
                    delay(remaining)
                }
                draft.deletions.remove(token)
            }
        }
    }
    val handleDelete = remember(vm, board, scope, chatRows.draftOwner, conversation.replyEpoch) {
        delete@{ msg: UIMessage ->
            if (!board.canLeaveEditor()) return@delete
            if (latestLoadingJob != null) {
                vm.showDeleteBlockedWhileGeneratingError()
                return@delete
            }
            val source = latestConversation()
            if (msg.isContextCheckpoint) {
                val record = listContextRecords(source.messageNodes).firstOrNull { it.messageId == msg.id }
                if (record != null && record.laterCheckpointNodeIds.isNotEmpty()) {
                    pendingCascadeCheckpoint = record
                    return@delete
                }
            }
            scope.launch {
                val request = vm.prepareDeletion(source, msg) ?: return@launch
                if (request.impact != null || request.checkpoints.isNotEmpty() || request.related) {
                    pendingDelete = request
                } else vm.deleteMessage(request)
            }
            Unit
        }
    }
    fun submitEdit(expectedCurrentId: Uuid? = null) {
        val messageId = inputState.editingMessage ?: return
        if (!board.canLeaveEditor()) return
        val parts = inputState.getContents()
        val affected = latestConversation().affectedByEdit(expectedCurrentId ?: messageId)
        if (affected.isNotEmpty()) {
            pendingStaleEdit = PendingMessageEdit(messageId, parts, affected.map { it.currentMessage.id }, expectedCurrentId)
        } else {
            vm.handleMessageEdit(
                parts, messageId, expectedCurrentId = expectedCurrentId,
                onNativeSummary = { pendingStaleEdit = PendingMessageEdit(messageId, parts, emptyList(), expectedCurrentId) },
            )
        }
    }
    val handleUpdateMessage = remember(vm, board, chatRows.draftOwner, conversation.replyEpoch, inputState) {
        { original: MessageNode, updated: MessageNode ->
            if (board.canLeaveEditor()) vm.updateMessageNode(original, updated, expectedReplyEpoch = conversation.replyEpoch) { checkpoints ->
                pendingStaleSelection = Triple(original, updated, checkpoints)
            }
        }
    }
    val handleClickSuggestion = remember(inputState) {
        { suggestion: String ->
            if (!inputState.agyHistoryEditor) {
                inputState.editingMessage = null
                inputState.setMessageText(suggestion)
            }
        }
    }
    val handleTranslate = remember(vm) {
        { message: UIMessage, locale: java.util.Locale ->
            vm.translateMessage(message, locale)
        }
    }
    val handleClearTranslation = remember(vm) {
        { message: UIMessage ->
            vm.clearTranslationField(message.id)
        }
    }
    val handleJumpToMessage = remember(chatListState) {
        { index: Int ->
            previewMode = false
            requestMainItem(index)
        }
    }
    val handleToolApproval = remember(vm) {
        { target: PendingToolRef, approved: Boolean, reason: String ->
            vm.handleToolApproval(target, approved, reason)
        }
    }
    val handleToolAnswer = remember(vm) {
        { target: PendingToolRef, answer: String ->
            vm.handleToolApproval(target, approved = true, answer = answer)
        }
    }
    val handleToggleFavorite = remember(vm) {
        { node: MessageNode ->
            vm.toggleMessageFavorite(node)
        }
    }
    val handleConversationSystemPromptChange = remember(vm) {
        { newPrompt: String? ->
            vm.updateConversation(latestConversation().copy(customSystemPrompt = newPrompt))
            vm.saveConversationAsync()
        }
    }

    val inputHost = LocalTablet.current
    var composerFocused by remember(inputState, stewardViewActive) { mutableStateOf(false) }
    if (!previewMode && !stewardViewActive && !replies.ownsKeyboard &&
        (inputHost?.enabled != true || inputHost.chatVisible && inputHost.activeChatId == conversation.id && composerFocused)
    ) {
        ImeLazyListAutoScroller(
            lazyListState = chatListState,
            allowsImeScroll = { delta -> readingPosition?.allowsImeScroll(delta) ?: true },
            imeScrollDelta = { delta -> readingPosition?.computeImeScrollDelta(delta, chatRows.lastMessageRowIndex()) ?: delta },
            onImeHeightChanged = { height -> readingPosition?.onImeHeightChanged(height) },
        )
    }
    val dictation = LocalASRState.current
    val openCompanion: () -> Unit = {
        if (inputHost?.enabled == true && (dictation.state.value.isRecording || vm.voiceSession.state.value.isActive)) {
            toaster.show(context.getString(R.string.chat_page_voice_finish_dictation), type = ToastType.Info)
        } else stewardViewActive = true
    }
    LaunchedEffect(board.showSharedRequest) {
        if (board.showSharedRequest) {
            board.showSharedRequest = false
            board.closeSheet()
            if (showCompanion) openCompanion()
        }
    }
    val receiveNote = BindChatDraft(
        vm = vm,
        conversation = chatRows.structuralConversation,
        companion = stewardViewActive,
        activeInput = if (stewardViewActive) stewardInputState else inputState,
        recipient = materialRecipient,
        title = if (stewardViewActive) companionTitle else assistant.name,
        sending = sendingToCompanion || routing || requestingCompact,
    )

    val inputTools = ChatInputTools(
        searchMode = searchMode,
        onSearchClick = {
            if (canToggleSearch) {
                onUpdateSearchMode(nextSearchModeOnToggle(
                    current = searchMode,
                    lastMode = SearchMode.entries.find { it.name == lastSearchMode },
                    builtInSupported = conversation.cliSession == null && supportsBuiltInSearch(searchModel?.findProvider(setting.providers)),
                ))
            } else navController.navigate(Screen.SettingSearch)
        },
        onLongPressSearch = if (canToggleSearch) ({ showSearchSheet = true }) else null,
        onPickImage = if (stewardViewActive) {
            { materialDraft.open(CompanionMaterialDraft.PickFiles(resolveMaterialRecipient(), "image/*")) }
        } else attachmentPickerActions.onPickImage,
        onOpenPrompt = { showPromptSheet = true },
        onLongPressPrompt = if (stewardViewActive) null else {
            { navController.navigate(Screen.AssistantDetail(assistant.id.toString())) }
        },
        onOpenNotes = { inputHost?.takeIf { it.enabled }?.openNotes() ?: run { showNotesSheet = true } },
        onPickFile = if (stewardViewActive) {
            { materialDraft.open(CompanionMaterialDraft.PickFiles(resolveMaterialRecipient(), "*/*")) }
        } else attachmentPickerActions.onPickFile,
        onOpenExtensions = { showInjectionSheet = true },
    )
    val stewardSendFailed = stringResource(R.string.board_steward_send_failed)
    fun sendToCompanion(boardMessage: String? = null) {
        val text = boardMessage ?: stewardInputState.textContent.text.toString().trim()
        if (text.isEmpty() || sendingToCompanion) return
        val targetId = conversation.id
        sendingToCompanion = true
        scope.launch {
            var draft = text
            try {
                // Only a command typed into the companion editor may trigger local compression.
                if (boardMessage == null && stewardBackend is CompanionEngine.StewardBackend.Agy && CliInput.slashName(text) == "compact") {
                    val followUp = CliInput.arguments(text)
                    val summary = if (followUp.isEmpty()) true else {
                        decideCompact(context.getString(R.string.cli_summary_continue_hint), true) ?: return@launch
                    }
                    if (summary) {
                        val request = CompressRequest(review = setting.compression.reviewBeforeApply)
                        val operation = Uuid.random().toString()
                        val first = boardSteward.compress(targetId, request, route.identity, operation)
                        val error = first.exceptionOrNull()
                        if (error is CompressRejectedException && error.code == CompressErrorCodes.CLI_MULTIPLE_REQUESTS) {
                            if (decideCompact(error.message.orEmpty(), false) != true) return@launch
                            boardSteward.compress(targetId, request, route.identity, operation, allowMultiple = true).getOrThrow()
                        } else first.getOrThrow()
                        if (latestConversation().id != targetId) return@launch
                        if (stewardInputState.textContent.text.toString().trim() == text) {
                            stewardInputState.setMessageText(followUp)
                        }
                        toaster.show(context.getString(R.string.chat_page_compress_checkpoint_title), type = ToastType.Success)
                        if (followUp.isEmpty()) return@launch
                        draft = followUp
                    }
                }
                val queued = boardSteward.request(targetId, CompanionEngine.Source.STEWARD_VIEW, draft, route.identity)
                if (latestConversation().id != targetId) return@launch
                if (queued) {
                    if (boardMessage == null && stewardInputState.textContent.text.toString().trim() == draft) {
                        stewardInputState.clearInput()
                    }
                    delay(60.milliseconds)
                    stewardListState.requestScrollToItem(stewardDisplayItems.size + 5)
                } else toaster.show(stewardSendFailed, type = ToastType.Error)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (latestConversation().id == targetId) toaster.show(e.message ?: stewardSendFailed, type = ToastType.Error)
            } finally {
                sendingToCompanion = false
            }
        }
    }

    val boardToCompanion = stewardViewActive
    val activeInput = if (boardToCompanion) stewardInputState else inputState
    val boardInputBusy = activeInput.isEditing() || materialDraft.visible || routing || previewMode ||
        requestingCompact || pendingShell != null || if (stewardViewActive) {
            sendingToCompanion || !showCompanion || stewardActiveCompressState?.status == CompressStatus.RUNNING
        } else {
            loadingJob?.isCancelled == true || inputState.savingSketch
        }
    val cliQuote = if (stewardViewActive) stewardBackend is CompanionEngine.StewardBackend.Agy else cliEnabled
    val insertQuote = remember(chatRows.draftOwner, activeInput, cliQuote, boardInputBusy, toaster, context) {
        { text: String, source: UIMessage? ->
            val inserted = latestConversation().draftOwner == chatRows.draftOwner && !boardInputBusy &&
                (inputHost?.enabled != true || inputHost.activeChatId == conversation.id && !inputHost.leaving) &&
                activeInput.insertQuote(text, cliQuote, source)
            if (!inserted) toaster.show(context.getString(R.string.tablet_wait), type = ToastType.Info)
            inserted
        }
    }
    val annotateReply: ((SelectedText) -> Unit)? = remember(replies, inputState) {
        if (inputState !== replies.input) null else { selected ->
            replies.annotate(selected, chatRows.currentAllNodes().indexOfFirst { it.currentMessage.id == selected.message })
        }
    }
    val selectionActions = remember(replies, annotateReply) {
        SelectionActions(
            marks = { replies.marks(it) },
            translate = replies::translate,
            annotate = annotateReply,
            onSelectingChange = { token, active -> readingPosition?.setTextSelectionActive(token, active) },
            hasMarks = replies::hasMarks,
        )
    }
    val locateReply: (ReplyNote) -> Unit = { note ->
        val partIndex = note.spans.firstOrNull()?.block?.firstOrNull()
        val index = chatRows.revealForJump(
            messageId = note.message,
            partIndex = partIndex,
            revealAllParts = partIndex == null,
        )
        if (index < 0) toaster.show(context.getString(R.string.reply_note_source_gone), type = ToastType.Info)
        else {
            requestMainItem(index)
            scope.launch {
                replies.located = note
                delay(1500.milliseconds)
                if (replies.located === note) replies.located = null
            }
        }
    }
    val destination = draft.main
    val canInsert by rememberUpdatedState(!boardInputBusy && !stewardViewActive && inputState === destination)
    val insertIntoMainDraft = remember(chatRows.draftOwner, destination, toaster, context) {
        { text: String ->
            val live = latestConversation()
            val inserted = live.draftOwner == chatRows.draftOwner && draft.main === destination &&
                canInsert && (inputHost?.enabled != true || inputHost.activeChatId == conversation.id && !inputHost.leaving) &&
                destination.insertIntoDraftAtCursor(text)
            if (inserted) {
                vm.drafts.save(live, draft)
                toaster.show(
                    context.getString(R.string.draft_inserted_unsent),
                    type = ToastType.Info,
                    action = ToastAction(context.getString(R.string.draft_undo_insert)) {
                        val liveUndo = latestConversation()
                        if (draft.main === destination && liveUndo.draftOwner == chatRows.draftOwner && destination.undoLastDraftInsert()) {
                            vm.drafts.save(liveUndo, draft)
                            readingPosition?.cancel()
                            toaster.show(context.getString(R.string.draft_insert_undone), type = ToastType.Info)
                        }
                    },
                )
            } else {
                toaster.show(context.getString(R.string.tablet_wait), type = ToastType.Info)
            }
            inserted
        }
    }
    val boardRecipient = remember(
        board, conversation.assistantId, conversation.generation, boardToCompanion, activeInput,
        if (boardToCompanion) recipient else null,
    ) { Uuid.random().toString() }
    val inputGate = remember(
        materialRecipient?.key, currentChatModel?.id, cliRuntime?.currentModelId, loadingJob, boardInputBusy,
    ) { Any() }
    SideEffect { board.inputGate = inputGate }
    fun acceptBoardText(sending: Boolean): Boolean {
        val current = vm.conversation.value
        // The role switch mutates Compose state before the next frame can retire the old bridge.
        val samePath = isSameStructuralPathPrefix(chatRows.structuralPathIds, current.messageNodes)
        val settingsNow = vm.settings.value
        val sameRole = settingsNow.getAssistantById(current.assistantId)?.let { actor ->
            current.automaticCollaboration(actor) == conversation.automaticCollaboration(assistant) &&
                current.resolveCollaboration(actor, null).executionSettings() ==
                conversation.resolveCollaboration(assistant, null).executionSettings()
        } == true
        if (boardToCompanion != stewardViewActive || !sameRole || boardInputBusy || activeInput.isEditing() ||
            materialDraft.visible || routing || (boardToCompanion && sendingToCompanion) ||
            inputHost != null && (inputHost.activeChatId != conversation.id || inputHost.leaving || inputHost.chatBusy) ||
            current.id != conversation.id || current.assistantId != conversation.assistantId ||
            current.generation != conversation.generation || current.deletedAt != null || !samePath ||
            vm.conversationJob.value !== loadingJob || loadingJob?.isCancelled == true ||
            sending && (vm.currentChatModel.value != currentChatModel || settingsNow != setting)
        ) {
            toaster.show(context.getString(R.string.board_input_unavailable), type = ToastType.Info)
            return false
        }
        return true
    }
    // The right pane can recompose independently. The bridge validates its recipient and input
    // generation before dispatch. Read the matching handler, not a previous role's captured editor.
    val deliverBoardText by rememberUpdatedState<(String, Boolean) -> Unit> { text, requested ->
        val send = requested && if (boardToCompanion) {
            recipient != null && stewardBackend !is CompanionEngine.StewardBackend.Unavailable &&
                stewardApiModel?.findProvider(setting.providers, false) !is ProviderSetting.Siwc
        } else {
            conversation.cliSession != null || currentChatModel != null &&
                currentChatModel.findProvider(setting.providers, false) !is ProviderSetting.Siwc
        }
        if (acceptBoardText(send)) {
            when {
                !send -> activeInput.setMessageText(text)
                boardToCompanion -> sendToCompanion(text)
                else -> {
                    vm.handleMessageSend(listOf(UIMessagePart.Text(text)), fromBoard = true, expectedWorkspace = workspaceTarget)
                }
            }
        }
    }
    val boardFill: (String) -> Unit = { deliverBoardText(it, false) }
    val boardSend: (String) -> Unit = { deliverBoardText(it, true) }
    val boardCopy = remember(context) {
        { text: String ->
            if (context.writeClipboardText(text)) {
                toaster.show(context.getString(R.string.copied), type = ToastType.Success)
            }
        }
    }

    val face = LocalFinishes.current
    Surface(
        color = face.paper,
        contentColor = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.fillMaxSize()
    ) {
        if (!strongBlack && !hasCustomBg && reading == null && face.grain > 0f) {
            Box(Modifier.fillMaxSize().finish(SolidColor(face.paper), grain = face.grain))
        }
        if (hasCustomBg) key(assistant.id, assistant.background, assistant.useGradientBackground) {
            AssistantBackground(
                assistant = assistant,
                modifier = if (setting.displaySetting.enableBlurEffect) Modifier.hazeSource(hazeState) else Modifier,
            )
        }
        Scaffold(
            modifier = if (board.focusOpen && !board.inPane) {
                Modifier.focusProperties { canFocus = false }.clearAndSetSemantics { hideFromAccessibility() }
            } else Modifier,
            topBar = {
                TopBar(
                    settings = setting,
                    model = currentChatModel,
                    title = conversation.title,
                    assistant = assistant,
                    cliAgentId = conversation.cliSession?.agentId,
                    bigScreen = bigScreen,
                    onOpenDrawer = onOpenDrawer,
                    previewMode = previewMode,
                    freehandLocation = freehandLocation,
                    workspaceBound = freehandWorkspace != null ||
                        (!isLockedEmptyWorkspace && effectivePrimaryWorkspaceId == null && conversation.characterId == null) ||
                        (workspaceBound && cliWorkspace?.remoteEnabled != true),
                    cliState = when {
                        conversation.cliSession == null -> CliBarState.OFF
                        chatRows.tailHasPendingTool -> CliBarState.AWAITING_APPROVAL
                        cliProcess?.let { it.conversationId == conversation.id && it.busy } == true -> CliBarState.RUNNING
                        else -> CliBarState.DORMANT
                    },
                    cliModelName = conversation.cliSession?.let { cli ->
                        cliCatalogs.resolveModelLabel(cli, cliRuntime, cliWorkspaceId)
                    } ?: cliRuntime?.currentModelName,
                    onOpenCli = { openCliSheet(mode = CliSheetMode.FULL) },
                    companionTitle = companionTitle,
                    stewardViewActive = stewardViewActive,
                    stewardSubtitle = if (library == null && route.mode == CollaborationMode.FUSION) stringResource(R.string.collab_checking) else stewardSubtitle,
                    onNewChat = {
                        if (navController.isImMode) {
                            val targetAssistant = setting.assistants
                                .firstOrNull { it.id == conversation.assistantId && it.enabled }?.id
                            navigateToChatPage(navController, assistantId = targetAssistant)
                        } else {
                            navigateToChatPage(navController)
                        }
                    },
                    onClickMenu = {
                        previewMode = !previewMode
                    },
                    onUpdateTitle = {
                        vm.updateTitle(it)
                    }
                )
            },
            bottomBar = {
                val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
                val cacheWarmStatus by vm.cacheWarmStatus.collectAsStateWithLifecycle()
                val cacheWarmPlaceholder = rememberCacheWarmPlaceholder(cacheWarmStatus, vm::cacheWarmNowMs)
                val polishState by vm.promptPolisher.state.collectAsStateWithLifecycle()
                val running = showCompanion && board.updating
                val botClock = rememberCompanionBotClock(conversation.id, running)
                val collaborationButton: @Composable () -> Unit = {
                    if (collaborationAllowed) {
                        val action = when {
                            stewardViewActive -> stringResource(R.string.board_steward_back_to_main)
                            showCompanion -> stringResource(R.string.collab_switch_to, companionTitle)
                            else -> stringResource(R.string.collab_title)
                        }
                        ComposerHeaderAction(
                            modifier = Modifier.testTag("chat_input_collaboration")
                                .semantics { if (showCompanion) selected = stewardViewActive },
                            enabled = board.viewLoaded,
                            onLongClickLabel = stringResource(R.string.collab_title),
                            onLongClick = { showCollaboration = true },
                            onClick = {
                                when {
                                    !showCompanion -> showCollaboration = true
                                    stewardViewActive -> stewardViewActive = false
                                    else -> openCompanion()
                                }
                            },
                        ) {
                            CompanionBotIcon(
                                active = stewardViewActive,
                                running = running,
                                elapsedMillis = botClock,
                                contentDescription = if (running) "$action · ${stringResource(R.string.collab_running)}" else action,
                            )
                        }
                    }
                }
                Column(
                    Modifier.onGloballyPositioned { coordinates ->
                        val y = coordinates.positionOnScreen().y
                        if (y.isFinite()) routeActivity?.reportAssistiveInputTop(conversation.id, y.toInt())
                    },
                ) {
                    if (!stewardViewActive) {
                        CompressionStatusBar(
                            state = compressState,
                            onCancel = vm::cancelCompression,
                            onReview = { showReviewDialog = true },
                        )
                        CompressSuggestionBar(
                            suggestion = compressSuggestion.takeIf { compressState?.status != CompressStatus.RUNNING },
                            onCompress = { openCompress() },
                            onDismiss = vm::dismissCompressSuggestion,
                        )
                        TavernOffBar(
                            show = conversation.characterId != null &&
                                setting.assistants.firstOrNull { it.id == conversation.assistantId }?.tavernMode == false,
                            onTurnOn = {
                                vm.updateSettings { latest ->
                                    latest.copy(assistants = latest.assistants.map {
                                        if (it.id == conversation.assistantId) it.copy(tavernMode = true) else it
                                    })
                                }
                            },
                        )
                        BundledCharacterBoardBar(
                            info = bundledBoardInfo.takeIf {
                                conversation.characterId != null && board.viewLoaded && board.view == null
                            },
                            enabling = bundledBoardEnabling,
                            onEnable = { info ->
                                if (info.containsCustomScript) {
                                    pendingScriptBundle = info
                                } else {
                                    enableBundledBoard(info)
                                }
                            },
                            onDismiss = { info ->
                                context.getSharedPreferences("board_char_bundle_dismiss", Context.MODE_PRIVATE)
                                    .edit()
                                    .putBoolean("${conversation.id}:${info.digestSha256}", true)
                                    .apply()
                                bundledBoardInfo = null
                            },
                        )
                    }
                    BoardDock(
                        board = board,
                        onFill = boardFill,
                        onSend = boardSend,
                        onCopy = boardCopy,
                        onBoundsChange = onBoardDockBoundsChange,
                    )
                    WorkStrip(
                        visibleTasks, conversation.id.toString(), work?.ledger, onOpen = { item ->
                            if (item == null) showWork = true else board.selectedWork = item
                        },
                        onStop = ::stopWork, onTree = { treeRoot = it },
                        onPost = { navController.navigate(Screen.Work("projects", target = "post", id = it)) },
                    )
                    if (!cliEnabled && !stewardViewActive) {
                        me.rerere.rikkihub.ui.components.ai.BackgroundTasksStrip(
                            tasks = backgroundTasks,
                            keepAliveState = backgroundKeepAliveState,
                            onOpen = { showBackgroundTasks = true },
                        )
                    }
                    SpecialistMemoryReviews(conversation.id.toString())
                    if (stewardViewActive) {
                        val activity = companionActivity
                        val companionTask = tasks.find { it.id == activity?.taskId && it.status == WorkStatus.RUNNING }
                        val stewardCompressing = stewardActiveCompressState?.status == CompressStatus.RUNNING
                        if (stewardCompressing) {
                            CompressionStatusBar(
                                state = stewardActiveCompressState,
                                onCancel = { boardSteward.cancelCompression(conversation.id) },
                                onReview = {},
                            )
                        }
                        StewardInputBar(
                            assistant = conversationAssistant,
                            state = stewardInputState,
                            tools = inputTools,
                            hazeState = hazeState,
                            modelLabel = stewardSubtitle,
                            modelId = if (route.usesAgy) cliRuntime?.currentModelId ?: conversation.cliSession?.modelId
                                else route.apiModel?.modelId,
                            onOpenModel = { showCollaboration = true },
                            collaborationButton = collaborationButton,
                            companionTitle = companionTitle,
                            sending = sendingToCompanion,
                            running = board.updating || stewardCompressing,
                            isAgy = stewardBackend is CompanionEngine.StewardBackend.Agy,
                            onMoreClick = { showFilesSheet = true },
                            stopTarget = companionTask?.let { it.id to it.attempt }
                                ?: activity?.startedAt ?: stewardActiveCompressState?.startedAt,
                            onLongStopClick = companionTask?.let { task -> { treeRoot = task } },
                            onStopClick = {
                                if (companionTask != null) stopWork(companionTask)
                                else if (!boardSteward.cancelCompression(conversation.id)) scope.launch {
                                    when {
                                        activity?.background == true -> boardSteward.stopActivity(
                                            conversation.id, activity.startedAt, activity.anchor, activity.taskId,
                                        )
                                        activity?.synchronous == true && activity.taskId != null ->
                                            boardSteward.stopQuestion(conversation.id, activity.startedAt, activity.taskId)
                                        else -> boardSteward.stop(conversation.id)
                                    }
                                }
                            },
                            onSendClick = { sendToCompanion() },
                        )
                    } else {
                        if (cliEnabled && !inputState.isEditing()) {
                            CliCommandHint(inputState.textContent, cliRuntime, isAgy, { openCliSheet(target = it) })
                        }
                        if (!cliEnabled) {
                            CliQueueStatus(conversation.id.toString())
                            vm.polishWork?.progress?.takeIf { it.total > 1 }?.let { segment ->
                                Text(segment.label(), Modifier.padding(horizontal = 12.dp),
                                    style = MaterialTheme.typography.labelSmall)
                            }
                            (vm.polishWork?.progress?.inputDelivery ?: vm.polishInputDelivery)?.let { delivery ->
                                me.rerere.rikkihub.ui.components.ai.LongTextDeliveryNotice(
                                    delivery, Modifier.padding(horizontal = 12.dp),
                                )
                            }
                            if (recoverable != null && loadingJob == null) key(recoverable.id) {
                                CliRecoveryBar(
                                    recoverable.recoverableCause()!!, setting, currentChatModel, effort,
                                    retry = { if (workspaceTarget != null) vm.retryRequest(recoverable, it, workspaceTarget) },
                                    change = { model, level ->
                                        if (workspaceTarget != null) vm.setChatModel(assistant, model, level, recoverable to workspaceTarget)
                                    },
                                    compress = { vm.compressAndRetry(conversation.id) },
                                    dismiss = { onDismissError(recoverable.id) },
                                )
                            }
                        }
                        if (inputState === draft.main) {
                            if (draft.forking) {
                                Text(stringResource(R.string.history_fork_creating), Modifier.padding(horizontal = 12.dp),
                                    style = MaterialTheme.typography.bodySmall)
                            } else draft.pendingFork?.let { pending ->
                                var child by remember(pending) { mutableStateOf<Uuid?>(null) }
                                var checked by remember(pending) { mutableStateOf(false) }
                                LaunchedEffect(pending) {
                                    child = vm.checkFork(draft)
                                    checked = true
                                }
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(enabled = checked, onClick = {
                                        scope.launch {
                                            val result = child ?: vm.forkMessage(latestConversation(), pending.message, retry = pending)
                                            if (result != null && draft.pendingFork == pending) openFork(result)
                                        }
                                    }) {
                                        Text(stringResource(when {
                                            !checked -> R.string.history_fork_check
                                            child != null -> R.string.history_fork_open
                                            else -> R.string.history_fork_repeat
                                        }))
                                    }
                                    TextButton(onClick = {
                                        draft.pendingFork = null
                                        vm.drafts.save(latestConversation(), draft)
                                    }) { Text(stringResource(R.string.cancel)) }
                                }
                            }
                            if (historyStatus in listOf("NEEDS_CHOICE", "WAITING_SOURCE") && attachedSend == null &&
                                draft.nextHistory == null && draft.pending.isEmpty() &&
                                messageQueue.messages.none { it.holdReason == "HISTORY_CHOICE" || it.holdReason == "WAITING_SOURCE" }
                            ) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    val waiting = historyStatus == "WAITING_SOURCE"
                                    TextButton(onClick = vm::openHistoryReview, modifier = Modifier.weight(1f)) {
                                        Text(stringResource(if (waiting) R.string.history_fork_preparing else R.string.history_fork_choice))
                                    }
                                    if (!waiting && canRetryFork) TextButton(onClick = vm::retryFork) { Text(stringResource(R.string.history_fork_retry)) }
                                }
                            }
                            WorkspaceDraftStatus(vm, draft, workspaceTarget, allWorkspaces)
                            WithdrawnDrafts(draft) { vm.drafts.save(latestConversation(), draft) }
                        }
                        IncomingDrafts(vm, draft, chatRows.structuralConversation)
                        if (inputState === draft.activeInput) EditRecovery(
                            draft,
                            if (inputState.editingMessage != null) chatRows.currentFullConversation() else conversation,
                            onCopy = boardCopy,
                            onDelete = handleDelete,
                            saveVersion = { submitEdit(it) },
                        )
                        TavernScriptControls(assistant, conversation, inputState)
                        if (replies.card != null && inputState === replies.input) ReplyCardDock(replies, annotateReply) else ChatInput(
                            currentCliEffort = effort,
                            pureText = pureText,
                            onInputFocusChanged = { composerFocused = it },
                            modelId = currentChatModel?.id,
                            collaborationButton = collaborationButton,
                            assistiveConversationId = conversation.id,
                            codexDialog = codexDialog,
                            materialTarget = materialRecipient?.key,
                            materialRecipient = materialRecipient?.title,
                            materialBusy = routing,
                            placeholderText = if (inputState.notes.isEmpty()) cacheWarmPlaceholder else stringResource(R.string.reply_notes_continue),
                            notesRow = { if (inputState === replies.input) ReplyNotesRow(replies, locateReply) },
                            onStartVoiceMode = onStartVoiceMode,
                            voiceState = voiceState,
                            onStopVoiceMode = vm.voiceSession::stop,
                            polishState = polishState,
                            onPolish = vm.promptPolisher::start,
                            onCancelPolish = vm.promptPolisher::cancel,
                            onUndoPolish = {
                                vm.clearPolishInputDelivery()
                                vm.promptPolisher.undo()
                            },
                            onPolishTextChanged = { text ->
                                val done = polishState as? PromptPolishState.Done
                                if (vm.polishWork == null && (done == null || text != done.polished)) {
                                    vm.clearPolishInputDelivery()
                                }
                                vm.promptPolisher.onTextChanged(text)
                            },
                            onOpenPolishSettings = { navController.navigate(Screen.SettingPromptPolish) },
                            cliCapsule = conversation.cliSession?.let { cli ->
                                {
                                    CliModelCapsule(
                                        agentName = CliAgent.find(setting, cli.agentId)?.name ?: cli.agentId,
                                        runtime = cliRuntime,
                                        cliSession = cli,
                                        catalogSnapshot = cliCatalogs,
                                        hostKey = cliWorkspaceId,
                                        onClick = { openCliSheet(mode = CliSheetMode.QUICK) },
                                    )
                                }
                            },
                            state = inputState,
                            messageQueue = messageQueue,
                            onRemoveQueuedMessage = vm::removeQueuedMessage,
                            onReviewQueuedMessage = { vm.review = WorkspaceReview.Queued(it) },
                            onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                            onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                            onResumeMessageQueue = vm::resumeMessageQueue,
                            loading = loadingJob != null,
                            commandRunning = loadingJob != null && chatRows.tailHasRunningCommand,
                            stopTarget = loadingJob,
                            mainStopVisible = workStripFocus(visibleTasks)?.let {
                                it.role == "main" && it.status != WorkStatus.STOPPING
                            } == true,
                            settings = setting,
                            hazeState = hazeState,
                            completionProviders = completionProviders,
                            onCancelClick = {
                                val main = tasks.singleOrNull { it.role == "main" && it.status == WorkStatus.RUNNING }
                                if (vm.conversationJob.value === loadingJob && loadingJob?.isActive == true) {
                                    if (refining?.active == true) vm.skipRefine()
                                    else if (main == null) vm.stopGeneration(replyMessageId) else stopWork(main)
                                }
                            },
                            onLongCancelClick = {
                                treeRoot = tasks.singleOrNull { it.role == "main" && it.status == WorkStatus.RUNNING }
                                if (treeRoot == null) toaster.show(context.getString(R.string.work_no_children))
                            },
                            assistant = conversationAssistant,
                            onSendClick = rememberSendAction {
                                if (vm.conversation.value.draftOwner != chatRows.draftOwner || draft.activeInput !== inputState) return@rememberSendAction
                                if (sendRoutedAttachments(answer = true)) return@rememberSendAction
                                if (conversation.cliSession == null && currentChatModel == null) {
                                    toaster.show(context.getString(R.string.media_creation_page_select_model_first), type = ToastType.Error)
                                    return@rememberSendAction
                                }
                                if (conversation.cliSession != null && !inputState.isEditing()) {
                                    val linking = WorkspaceSelection.pendingFor(conversation) != null
                                    if (!linking && cliWorkspace?.remoteEnabled == true) {
                                        toaster.show(remoteWorkspaceCliError, type = ToastType.Error)
                                        return@rememberSendAction
                                    }
                                    val commandText = inputState.textContent.text
                                    val text = commandText.toString()
                                    val input = CliInput.parse(text)
                                    val compact = isAgy && CliInput.slashName(text) == "compact"
                                    if (linking && input is CliInput.LocalCommand) {
                                        toaster.show(context.getString(R.string.workspace_binding_busy), type = ToastType.Info)
                                        return@rememberSendAction
                                    }
                                    if (inputState.messageContent.isNotEmpty() &&
                                        (input != CliInput.Prompt || compact && CliInput.isBareCompact(text))
                                    ) {
                                        toaster.show(context.getString(R.string.cli_command_attachments), type = ToastType.Error)
                                        return@rememberSendAction
                                    }
                                    if (compact) {
                                        compactMain(inputState.getContents())
                                        return@rememberSendAction
                                    }
                                    val clearCommand: () -> Unit = {
                                        if (latestConversation().id == conversation.id && inputState.textContent.text === commandText &&
                                            !inputState.isEditing() && inputState.messageContent.isEmpty()
                                        ) inputState.clearInput()
                                    }
                                    when (input) {
                                        is CliInput.LocalCommand -> {
                                            when (input.local) {
                                                CliInput.Local.RESTART -> {
                                                    vm.restartCliSession(clearCommand)
                                                    return@rememberSendAction
                                                }
                                                CliInput.Local.LOGIN -> {
                                                    val workspace = cliWorkspaceId
                                                    if (workspace == null) {
                                                        toaster.show(noWorkspaceError, type = ToastType.Error)
                                                        return@rememberSendAction
                                                    }
                                                    val agent = CliAgent.find(setting, conversation.cliSession.agentId)
                                                    navController.navigate(Screen.WorkspaceTerminal(workspace, agent?.loginCommand?.ifBlank { null }))
                                                }
                                                else -> openCliSheet(target = input.local)
                                            }
                                            inputState.clearInput()
                                            return@rememberSendAction
                                        }
                                        is CliInput.Shell -> {
                                            if (pendingShell?.isActive == true) {
                                                toaster.show(context.getString(R.string.floating_chat_cli_cmd_busy), type = ToastType.Info)
                                            } else if (workspaceTarget != null) {
                                                pendingShell = vm.runCliShellCommand(input.command, workspaceTarget, clearCommand)
                                            }
                                            return@rememberSendAction
                                        }
                                        CliInput.Prompt -> Unit
                                    }
                                }
                                if (inputState.isEditing()) {
                                    submitEdit()
                                } else {
                                    if (!vm.handleMessageSend(inputState.getContents(), expectedWorkspace = workspaceTarget)) return@rememberSendAction
                                    inputState.clearInput()
                                }
                            },
                            onLongSendClick = rememberSendAction {
                                if (vm.conversation.value.draftOwner != chatRows.draftOwner || draft.activeInput !== inputState) return@rememberSendAction
                                if (sendRoutedAttachments(answer = false)) return@rememberSendAction
                                if (inputState.isEditing()) {
                                    submitEdit()
                                } else {
                                    if (!vm.handleMessageSend(inputState.getContents(), answer = false, expectedWorkspace = workspaceTarget)) return@rememberSendAction
                                    inputState.clearInput()
                                }
                            },
                            onUpdateChatModel = { model, level -> vm.setChatModel(assistant, model, level) },
                            onMoreClick = { showFilesSheet = true },
                            tools = inputTools,
                        )
                    }
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            val density = LocalDensity.current
            ReadingSurface(
                scene = ReadingScene.CHAT,
                assistant = conversationAssistant,
                provideTheme = false,
                backgroundModifier = Modifier.padding(innerPadding),
                onViewport = { readingViewport = it },
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { coords ->
                        // The chat area between the bars: where a rightward swipe may open the conversation drawer.
                        val origin = coords.positionOnScreen()
                        if (origin.x.isFinite() && origin.y.isFinite()) {
                            val top = with(density) { innerPadding.calculateTopPadding().toPx() }
                            val bottom = coords.size.height - with(density) { innerPadding.calculateBottomPadding().toPx() }
                            onChatAreaChange(Rect(origin.x, origin.y + top, origin.x + coords.size.width, origin.y + bottom))
                        }
                    }
                    .then(replies.dismissOnTap())
                    .boardDoubleTap(enabled = !previewMode && previewRequest == null) {
                        when {
                            !board.viewLoaded -> toaster.show(context.getString(R.string.board_reading))
                            board.view == null -> board.sheet = BoardSheet.SWITCH
                            else -> board.open()
                        }
                    },
            ) {
                val chatWorkspaceId = effectivePrimaryWorkspaceId?.toString()
                val chatWorkspaceImages = remember(chatWorkspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped) {
                    workspaceImageContext(chatWorkspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped)
                }
                val currentTablet = LocalTablet.current
                val chatUriHandler = rememberSafeUriHandler(
                    workspaceContext = chatWorkspaceImages,
                    onOpenWorkspaceLink = chatWorkspaceImages?.let { wsCtx ->
                        { ref ->
                            if (currentTablet?.enabled == true) {
                                currentTablet.open(
                                    me.rerere.rikkihub.ui.context.MaterialPage.Preview(
                                        chat = conversation.id.toString(),
                                        assistant = assistant.id.toString(),
                                        workspace = wsCtx.workspaceId,
                                        path = ref.guestPath,
                                        cwd = conversation.workspaceCwd,
                                        scoped = conversation.workspaceCwdScoped,
                                        message = "",
                                        fallbackPath = ref.fallbackPath,
                                        startLine = ref.lines?.first,
                                        endLine = ref.lines?.last,
                                        fromLink = true,
                                    )
                                )
                            } else {
                                onPreviewFile(
                                    WorkspacePreviewRequest(
                                        path = ref.guestPath,
                                        fallbackPath = ref.fallbackPath,
                                        startLine = ref.lines?.first,
                                        endLine = ref.lines?.last,
                                    )
                                )
                            }
                        }
                    },
                )
                CompositionLocalProvider(
                    LocalOpenWorkingCopy provides {
                        inspectorRole = "main"
                        showContextBreakdownSheet = true
                    },
                    LocalContextDisplayToggle provides contextDisplayToggle.takeUnless { stewardViewActive },
                    LocalInsertionDraft provides activeInput,
                    LocalSelectionActions provides selectionActions.takeUnless { stewardViewActive },
                    LocalWorkspaceImages provides chatWorkspaceImages,
                    LocalUriHandler provides chatUriHandler,
                ) {
                    BoardBackgroundLayer(board, Modifier.padding(innerPadding)) {
                    if (stewardViewActive) {
                        // A newer checkpoint can render above this reply. Use insertion order for eligibility.
                        val resumable = stewardHistory?.lastRow?.takeIf { row ->
                            row.conversationId == stewardKey && row.kind == CompanionEngine.KIND_STEWARD &&
                                (row.status == CompanionEngine.STATUS_FAILED || row.status == CompanionEngine.STATUS_STOPPED ||
                                    row.status == CompanionEngine.STATUS_INTERRUPTED) &&
                                stewardInbox.all { it.held } &&
                                (stewardDisplayItems.lastOrNull { it !is StewardDisplayItem.PendingInbox } as? StewardDisplayItem.Reply)?.seq == row.seq &&
                                recipient != null && !sendingToCompanion && !board.updating &&
                                loadingJob == null && stewardActiveCompressState?.status != CompressStatus.RUNNING
                        }
                        val resumablePathFingerprint = remember(resumable?.seq, route, chatRows.structuralPathIds, loadingJob == null) {
                            resumable?.let { currentFullRoute().pathFingerprint }
                        }
                        var confirming by remember(
                            resumable?.seq, recipient, resumablePathFingerprint,
                            route.board?.settings, route.board?.locked, board.view?.revision?.id,
                        ) { mutableStateOf(false) }
                        if (confirming && resumable != null && recipient != null) {
                            val failure = stringResource(R.string.companion_continue_unavailable)
                            AlertDialog(
                                onDismissRequest = { confirming = false },
                                title = { Text(stringResource(R.string.companion_continue_title, companionTitle)) },
                                text = { Text(stringResource(R.string.companion_continue_message)) },
                                dismissButton = {
                                    TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) }
                                },
                                confirmButton = {
                                    TextButton(onClick = {
                                        if (!confirming || sendingToCompanion) return@TextButton
                                        confirming = false
                                        sendingToCompanion = true
                                        val target = conversation.id
                                        scope.launch {
                                            try {
                                                val queued = boardSteward.continueLast(target, resumable.seq, recipient)
                                                if (latestConversation().id != target) return@launch
                                                if (queued) {
                                                    stewardListState.requestScrollToItem(stewardDisplayItems.size + 5)
                                                } else toaster.show(failure, type = ToastType.Error)
                                            } catch (e: kotlinx.coroutines.CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                if (latestConversation().id == target) toaster.show(failure, type = ToastType.Error)
                                            } finally {
                                                sendingToCompanion = false
                                            }
                                        }
                                    }) { Text(stringResource(R.string.companion_continue)) }
                                },
                            )
                        }
                        if (stewardHistory != null) StewardPane(
                            conversationId = conversation.id,
                            onContinue = if (resumable != null) ({ confirming = true }) else null,
                            innerPadding = innerPadding,
                            listState = stewardListState,
                            assistant = assistant,
                            settings = setting,
                            turnNodes = stewardHistory.nodes,
                            onInsertDraft = { text ->
                                val live = latestConversation()
                                val inserted = latestStewardHistory === stewardHistory && vm.showingCompanion &&
                                    live.draftOwner == chatRows.draftOwner &&
                                    !boardInputBusy && stewardInputState.insertIntoDraftAtCursor(text)
                                if (inserted) {
                                    vm.drafts.save(live, draft)
                                    toaster.show(context.getString(R.string.draft_inserted_unsent))
                                } else toaster.show(context.getString(R.string.cli_delivery_changed))
                                inserted
                            },
                            items = stewardDisplayItems,
                            liveReply = { stewardLiveReplies?.value?.get(stewardKey) },
                            stewardRunning = board.updating,
                            backend = stewardBackend,
                            companionTitle = companionTitle,
                            problem = stewardProblem
                                ?: (stewardBackend as? CompanionEngine.StewardBackend.Unavailable)?.reason?.takeIf { library != null },
                            modelWarning = stewardModelWarnings[stewardKey],
                            onOpenBoardSettings = {
                                if (route.legacyBoard) board.sheet = BoardSheet.SETTINGS else showCollaboration = true
                            },
                            legacyBoard = route.legacyBoard,
                            onOpenInbox = {
                                focusInboxItem = it
                                showCollaboration = true
                            },
                            onRevokeCheckpoint = { nodeId ->
                                scope.launch {
                                    boardSteward.revokeCheckpoints(conversation.id, nodeId, cascadeLater = false)
                                        .onSuccess { toaster.show(revokedToast, type = ToastType.Success) }
                                        .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                                }
                            },
                            onCopy = boardCopy,
                            onCopyOriginal = { id ->
                                val chat = conversation.id
                                scope.launch {
                                    val body = boardSteward.inboxOriginal(chat, id)
                                    if (latestConversation().id == chat) {
                                        if (body == null) toaster.show(context.getString(R.string.work_error), type = ToastType.Error)
                                        else boardCopy(body)
                                    }
                                }
                            },
                        )
                    } else {
                        val canAcceptCompanionReport = recipient != null && route.config.mainAware
                        val acceptsCompanionReport: ((String) -> Boolean)? = remember(
                            canAcceptCompanionReport,
                            route,
                            chatRows.structuralPathIds,
                            loadingJob == null,
                        ) {
                            if (canAcceptCompanionReport) {
                                val reportRoute = currentFullRoute()
                                val checker: (String) -> Boolean = { target -> reportRoute.acceptsDestination(target) }
                                checker
                            } else null
                        }
                        ChatList(
                            assistant = conversationAssistant,
                            acceptsCompanionReport = acceptsCompanionReport,
                            onOpenCompanion = openCompanion.takeIf { showCompanion },
                            innerPadding = innerPadding,
                            conversation = conversation,
                            state = chatListState,
                            loading = loadingJob != null,
                            replyMessageId = replyMessageId,
                            processingStatus = processingStatus,
                            previewMode = previewMode,
                            settings = setting,
                            hazeState = hazeState,
                            errors = if (recoverable != null && !cliEnabled) visibleErrors - recoverable else visibleErrors,
                            onDismissError = onDismissError,
                            onClearAllErrors = if (visibleErrors.size == errors.size) onClearAllErrors else {
                                { visibleErrors.forEach { onDismissError(it.id) } }
                            },
                            onCompressAndRetry = handleCompressAndRetry,
                            onPreviewWorkspaceFile = handlePreviewWorkspaceFile,
                            onPreviewWorkspaceRequest = handlePreviewWorkspaceRequest,
                            onOpenContextBreakdown = handleOpenContextBreakdown,
                            onOpenWorkTask = if (work != null) ({ board.selectedWork = it }) else null,
                            onRegenerate = handleRegenerate,
                            onEdit = handleEdit,
                            onForkMessage = handleForkMessage,
                            onForkNode = handleForkNode,
                            onDelete = handleDelete,
                            onUpdateMessage = handleUpdateMessage,
                            onClickSuggestion = handleClickSuggestion,
                            onQuote = insertQuote,
                            onInsertDraft = insertIntoMainDraft,
                            onTranslate = handleTranslate,
                            onClearTranslation = handleClearTranslation,
                            onJumpToMessage = handleJumpToMessage,
                            onToolApproval = handleToolApproval,
                            onToolAnswer = handleToolAnswer,
                            onToggleFavorite = handleToggleFavorite,
                            onConversationSystemPromptChange = handleConversationSystemPromptChange,
                            attachedSend = attachedSend,
                            onContinueAttachedSend = handleContinueAttached,
                            onCancelAttachedSend = vm::cancelAttachedSend,
                            onReconnectHistory = if (isAgy) vm::openHistoryReview else null,
                            workspaceConnectedReply = connectedReply?.let(Uuid::parse),
                            visibleNodes = null,
                            chatRows = chatRows,
                            scrollActive = !previewMode && !stewardViewActive && activeVisitToken != 0L &&
                                (inputHost?.enabled != true || (inputHost.activeChatId == conversation.id && inputHost.chatVisible && !inputHost.leaving)),
                            localScrollIntent = localScrollIntent,
                            turnOutcomes = turnOutcomes,
                            activeVisitToken = activeVisitToken,
                            onIntentConsumed = { intent, published ->
                                vm.invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                                if (intent is ChatVM.LocalScrollIntent.Regenerate &&
                                    setting.displaySetting.resolvedChatScrollMode() == ChatScrollMode.PIN_MESSAGE
                                ) {
                                    vm.recordConsumedRegenerate(
                                        intent,
                                        published,
                                        sourceMainAnchor = "main/${chatRows.replyPathKey}",
                                    )
                                }
                                vm.chatListInitialized = true
                            },
                            onIntentInvalidated = { intent ->
                                vm.invalidateLocalScrollIntent(intent.visitToken, intent.seq, intent.operationId)
                            },
                        )
                    }
                    val previewWorkspaceId = previewRequest?.workspaceId
                        ?.takeIf { it in effectiveWorkspaceIds }
                        ?: chatWorkspaceId
                    if (previewRequest != null && previewWorkspaceId != null) {
                        val isPrimaryPreview = previewWorkspaceId == chatWorkspaceId
                        EditedFilePreview(
                            workspaceId = previewWorkspaceId,
                            path = previewRequest.path,
                            fallbackPath = previewRequest.fallbackPath,
                            startLine = previewRequest.startLine,
                            endLine = previewRequest.endLine,
                            workspaceCwd = if (isPrimaryPreview) conversation.workspaceCwd else null,
                            workspaceCwdScoped = isPrimaryPreview && conversation.workspaceCwdScoped,
                            onDismiss = { onPreviewFile(null) },
                            onQuote = { quoteText ->
                                if (insertQuote(quoteText, null)) onPreviewFile(null)
                            },
                            onOpenEditor = { relativePath, reveal ->
                                onPreviewFile(null)
                                navController.navigate(
                                    Screen.WorkspaceFileEditor(
                                        previewWorkspaceId,
                                        me.rerere.workspace.WorkspaceStorageArea.FILES.name,
                                        relativePath,
                                        reveal = reveal,
                                    )
                                )
                            },
                            modifier = Modifier.padding(innerPadding),
                        )
                    }
                    }
                }
            }
        }
        BoardSheetLayer(
            board = board,
            recipient = boardRecipient,
            onFill = boardFill,
            onSend = boardSend,
            onCopy = boardCopy,
            onActiveChange = onBoardSheetActiveChange,
            onOpenSteward = openCompanion,
            onOpenCollaboration = { showCollaboration = true },
        )
        BoardFloatWindow(
            board = board,
            onFill = boardFill,
            onSend = boardSend,
            onCopy = boardCopy,
            onBoundsChange = onBoardFloatBoundsChange,
        )

        if ((showCollaboration || stewardViewActive && showPromptSheet) && collaborationAllowed && board.viewLoaded) {
            val collaborationRoute = remember(route, chatRows.structuralPathIds, loadingJob == null) {
                currentFullRoute()
            }
            CollaborationSheet(
                assistant = assistant,
                instructionsOnly = showPromptSheet,
                route = collaborationRoute,
                sharedInboxItems = stewardInbox,
                generating = loadingJob != null,
                library = library,
                backend = stewardBackend,
                focusInboxItem = focusInboxItem,
                onOpenBoard = { board.sheet = BoardSheet.SETTINGS },
                onOpenCli = { openCliSheet(mode = CliSheetMode.FULL) },
                onDismiss = {
                    showCollaboration = false
                    if (board.returnFromCollaboration && board.view != null) board.sheet = BoardSheet.SETTINGS
                    board.returnFromCollaboration = false
                    showPromptSheet = false
                    focusInboxItem = null
                },
                onSave = { value, displayed, chooseMode ->
                    vm.updateConversationCollaboration(latestConversation(), value, displayed, chooseMode)
                },
            )
        }
        if (materialDraft.visible) {
            val materialRoute = remember(route, chatRows.structuralPathIds, loadingJob == null) {
                currentFullRoute()
            }
            MaterialSheet(
                route = materialRoute,
                recipient = resolveMaterialRecipient(),
                draft = materialDraft,
                saveDraft = { vm.drafts.save(latestConversation(), draft)?.join() },
                onDismiss = { materialDraft.visible = false },
                onSent = {
                    materialDraft.visible = false
                    if (latestConversation().id == conversation.id) {
                        toaster.show(context.getString(R.string.collab_sent, companionTitle), type = ToastType.Success)
                    }
                },
            )
        }
        readingSample?.let { sample ->
            ReadingPanel(
                ReadingScene.CHAT, sample, assistant = conversationAssistant,
                viewport = if (LocalTablet.current?.chatVisible == false) IntSize.Zero else readingViewport,
            ) { readingSample = null }
        }
        if (showFilesSheet) {
            val revision by ContextJournal.changes.collectAsStateWithLifecycle()
            val activeRole = if (stewardViewActive) "companion" else "main"
            val liveMainConversation = chatRows.currentFullConversation()
            val liveContextConversation = if (stewardViewActive) activeContextConversation else liveMainConversation
            val meter = remember(revision, activeRole, liveContextConversation, setting, contextModel, stewardBackend) {
                contextMeter(liveContextConversation, setting, assistant,
                    if (stewardViewActive) stewardApiModel else contextModel, activeRole,
                    if (stewardViewActive) stewardBackend is CompanionEngine.StewardBackend.Agy else isAgy)
            }
            ChatFilesPickerSheet(
                onOpenReading = {
                    showFilesSheet = false
                    val message = if (stewardViewActive) {
                        val nodes = activeContextConversation.messageNodes
                        nodes.getOrNull(stewardListState.firstVisibleItemIndex)?.currentMessage
                            ?: nodes.lastOrNull()?.currentMessage
                    } else {
                        val rowIndex = chatListState.firstVisibleItemIndex
                        chatRows.sampleNodeAtRow(rowIndex)?.currentMessage
                            ?: chatRows.currentVisibleNodes().lastOrNull()?.currentMessage
                    }
                    readingSample = message?.parts?.firstNotNullOfOrNull { part ->
                        if (part is UIMessagePart.Text) message.displayTextOf(part).take(600) else null
                    }.orEmpty()
                },
                onSendMaterial = if (recipient != null || materialDraft.hasContent()) ({
                    if (!materialDraft.hasContent()) materialDraft.destination = resolveMaterialRecipient()
                    materialDraft.visible = true
                }) else null,
                onSendDraftToWeb = if (stewardViewActive) null else rememberSendDraftToWeb(vm, draft, liveMainConversation),
                setting = setting,
                conversation = liveMainConversation,
                assistant = assistant,
                allWorkspaces = allWorkspaces,
                vm = vm,
                attachmentPickerActions = attachmentPickerActions,
                onUpdateAssistant = onUpdateAssistant,
                onStartVoiceMode = onStartVoiceMode.takeIf { !stewardViewActive },
                onOpenCompressDialog = { openCompress() },
                onOpenContextBreakdown = {
                    inspectorRole = activeRole
                    showContextBreakdownSheet = true
                },
                onOpenContextRecords = {
                    inspectorRole = activeRole
                    contextAnchor = null
                    showContextRecordsSheet = true
                },
                onClearContext = if (activeShowContextControls) ({ showClearContextConfirm = true }) else null,
                canClearContext = canClear,
                showContextControls = activeShowContextControls,
                contextConversation = liveContextConversation,
                meter = meter,
                isStewardView = stewardViewActive,
                onOpenBoard = {
                    board.sheet = if (board.view != null) BoardSheet.SETTINGS else BoardSheet.SWITCH
                },
                boardLoaded = board.viewLoaded,
                hasBoard = board.view != null,
                onDismiss = { showFilesSheet = false },
            )
        }

        if (showNotesSheet && routeActivity != null) {
            val targetId = conversation.id
            val forSteward = stewardViewActive
            val notesSheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
            ModalBottomSheet(
                sheetState = notesSheetState,
                onDismissRequest = { showNotesSheet = false },
            ) {
                Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).padding(16.dp)) {
                    NoteList(repository = koinInject(), onPaste = { paste ->
                        fun current() = showNotesSheet && latestConversation().id == targetId &&
                            stewardViewActive == forSteward
                        val accepted = receiveNote(paste, ::current)
                        if (accepted) showNotesSheet = false
                        accepted
                    })
                }
            }
        }

        me.rerere.rikkihub.ui.pages.chat.board.StewardCompressionReview(conversation.id, stewardActiveCompressState, boardSteward)
        if (showCompressDialog && !(stewardViewActive && stewardActiveCompressState?.status == CompressStatus.AWAITING_REVIEW)) {
            if (stewardViewActive) {
                val stewardModel = stewardApiModel
                CompressContextDialog(
                    compressState = stewardActiveCompressState,
                    conversation = ContextJournal.policy(conversation.id, "companion").project(activeContextConversation),
                    config = setting.compression,
                    budget = remember(stewardModel, assistant.maxTokens) {
                        stewardModel?.let { compressionInputBudget(it, assistant.maxTokens) }
                    },
                    compressionBudget = remember(stewardModel, setting.compression.summaryTokens) {
                        stewardModel?.let { compressionInputBudget(it, setting.compression.summaryTokens) }
                    },
                    separateModel = false,
                    onDismiss = { showCompressDialog = false },
                    onConfirm = { request ->
                        val targetId = conversation.id
                        stewardCompressJob?.cancel()
                        stewardCompressJob = scope.launch {
                            boardSteward.compress(targetId, request, expectedIdentity = route.identity, allowMultiple = true).onSuccess {
                                showCompressDialog = false
                                toaster.show(context.getString(R.string.chat_page_compress_checkpoint_title), type = ToastType.Success)
                            }.onFailure { err ->
                                if (err !is CancellationException) {
                                    toaster.show(err.message ?: "error", type = ToastType.Error)
                                }
                            }
                        }
                    },
                    onOverrideChange = vm::updateCompressionOverride,
                    onCancelCompression = {
                        if (!boardSteward.cancelCompression(conversation.id)) stewardCompressJob?.cancel()
                    },
                )
            } else {
                val chatModel = contextModel
                val compressionModel = remember(setting.providers, chatModel, setting.compression.modelId) {
                    setting.compression.modelId?.takeUnless { it == chatModel?.id }?.let { setting.findModelById(it) } ?: chatModel
                }
                val liveMainForCompress = chatRows.currentFullConversation()
                CompressContextDialog(
                    compressState = compressState,
                    conversation = ContextJournal.policy(conversation.id).project(liveMainForCompress),
                    config = setting.compression,
                    budget = remember(chatModel, assistant.maxTokens) {
                        chatModel?.let { compressionInputBudget(it, assistant.maxTokens) }
                    },
                    compressionBudget = remember(compressionModel, setting.compression.summaryTokens) {
                        compressionModel?.let { compressionInputBudget(it, setting.compression.summaryTokens) }
                    },
                    separateModel = chatModel != null && compressionModel != null && compressionModel.id != chatModel.id,
                    onDismiss = { showCompressDialog = false },
                    onConfirm = vm::startCompression,
                    onOverrideChange = vm::updateCompressionOverride,
                    onCancelCompression = vm::cancelCompression,
                )
            }
        }
        compressState?.reviewSummary?.takeIf { showReviewDialog && !stewardViewActive }?.let { summary ->
            CompressReviewDialog(
                summary = summary,
                compressState = compressState,
                createNewConversation = compressState?.createNewConversation == true,
                onApply = { text ->
                    showReviewDialog = false
                    vm.resolveCompressionReview(text)
                },
                onDiscard = {
                    showReviewDialog = false
                    vm.resolveCompressionReview(null)
                },
                onDismiss = { showReviewDialog = false },
            )
        }

        if (showContextRecordsSheet) {
            val recordsNodes = if (stewardViewActive) stewardHistory?.nodes.orEmpty() else chatRows.currentAllNodes()
            val records = remember(recordsNodes) { listContextRecords(recordsNodes) }
            val recordsBusy = if (stewardViewActive) {
                board.updating || stewardActiveCompressState?.status == CompressStatus.RUNNING
            } else {
                loadingJob != null || compressState?.status == CompressStatus.RUNNING
            }
            ContextRecordsSheet(
                conversationId = conversation.id,
                initialAnchor = contextAnchor,
                initialRole = inspectorRole,
                agy = !stewardViewActive && isAgy,
                onOpenWork = {
                    showContextRecordsSheet = false
                    navController.navigate(me.rerere.rikkihub.Screen.Work(
                        "context", conversation.id.toString(), if (contextAnchor == null) "local" else "request", contextAnchor,
                    ))
                },
                onInspectRole = {
                    inspectorRole = it
                    showContextRecordsSheet = false
                    showContextBreakdownSheet = true
                },
                records = records,
                canClear = canClear,
                isBusy = recordsBusy,
                onDismiss = { showContextRecordsSheet = false },
                onJumpToNode = { targetNodeId ->
                    if (stewardViewActive) {
                        val headerCount = (if (stewardProblem != null) 1 else 0) +
                            (if (stewardModelWarnings[stewardKey] != null) 1 else 0)
                        val idx = stewardDisplayItems.indexOfFirst {
                            it.nodeId == targetNodeId || it is StewardDisplayItem.UserRequest && it.contains(targetNodeId)
                        }
                        if (idx >= 0) {
                            scope.launch { stewardListState.requestScrollToItem(headerCount + idx) }
                        }
                    } else {
                        previewMode = false
                        val idx = chatRows.revealForJump(nodeId = targetNodeId)
                        if (idx >= 0) {
                            requestMainItem(idx)
                        }
                    }
                },
                onRevoke = { nodeId, cascade ->
                    if (stewardViewActive) {
                        scope.launch {
                            boardSteward.revokeCheckpoints(conversation.id, nodeId, cascade)
                                .onSuccess { toaster.show(revokedToast, type = ToastType.Success) }
                                .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                        }
                    } else {
                        vm.revokeCheckpoints(nodeId, cascade) {
                            toaster.show(revokedToast, type = ToastType.Success)
                        }
                    }
                },
                onClearContext = {
                    if (stewardViewActive) {
                        scope.launch {
                            boardSteward.clearContext(conversation.id)
                                .onSuccess { toaster.show(clearSuccessToast, type = ToastType.Success) }
                                .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                        }
                    } else {
                        vm.clearContext {
                            toaster.show(clearSuccessToast, type = ToastType.Success)
                        }
                    }
                },
            )
        }

        if (showContextBreakdownSheet) {
            val draftSnapshot = remember(conversation.id, inspectorRole) {
                when (inspectorRole) {
                    "main" -> inputState.getContents()
                    "companion" -> stewardInputState.getContents()
                    else -> emptyList()
                }
            }
            val names = buildMap {
                put("main", stringResource(R.string.journal_main))
                if (showCompanion) put("companion", companionTitle)
                put("expert:00000000-0000-0000-0000-000000000000", stringResource(R.string.ctx_worker))
                for (preset in route.presets) if (preset.enabled) put("expert:${preset.id}", preset.name)
                val boundIds = effectiveWorkspaceIds.toSet()
                allWorkspaces.filter { it.id in boundIds }.forEach { ws ->
                    WorkspaceSubagentPresets.tryParse(ws.subagentPresets)
                        .orEmpty()
                        .filter { it.enabled && it.libraryPresetId == null }
                        .forEach { put("expert:${it.id}", it.name) }
                }
            }
            var previewTarget by remember(conversation.id, inspectorRole) { mutableStateOf<WorkspaceTarget?>(null) }
            ContextUsageBreakdownSheet(
                conversationId = conversation.id,
                historyStatus = historyStatus,
                onReconnectHistory = if (isAgy && inspectorRole == "main" && chatRows.hasMessages) ({
                    showContextBreakdownSheet = false
                    vm.openHistoryReview()
                }) else null,
                turnBusy = loadingJob != null || chatRows.hasPendingApproval,
                freehandAgy = freehandAgy,
                canCompact = compactAvailable,
                onAgySummary = {
                    showContextBreakdownSheet = false
                    compactMain(null, appSummary = true)
                },
                role = inspectorRole,
                roles = names,
                onRole = { inspectorRole = it },
                onOpenRecords = {
                    contextAnchor = null
                    showContextBreakdownSheet = false
                    showContextRecordsSheet = true
                },
                onDestination = { destination ->
                    showContextBreakdownSheet = false
                    navController.navigate(destination)
                },
                onSource = { section ->
                    val sourceId = section.messageId?.substringBefore("/tool/") ?: return@ContextUsageBreakdownSheet
                    val sourceUuid = Uuid.parseOrNull(sourceId)
                    val index = if (sourceUuid != null) chatRows.revealForJump(messageId = sourceUuid) else -1
                    if (index >= 0) {
                        showContextBreakdownSheet = false
                        stewardViewActive = false
                        requestMainItem(index)
                    } else {
                        contextAnchor = sourceId
                        showContextBreakdownSheet = false
                        showContextRecordsSheet = true
                    }
                },
                contextDisplayToggle = contextDisplayToggle,
                onLoad = {
                    val target = if (inspectorRole == "main") {
                        val seen = requireNotNull(workspaceTarget)
                        WorkspaceSelection.pendingFor(seen, conversation.id)?.resolve(seen) ?: seen
                    } else null
                    vm.inspectContext(inspectorRole, draftSnapshot, target).also { previewTarget = target }
                },
                onStats = {
                    if (inspectorRole == "companion") boardSteward.contextUsageBreakdown(conversation.id, draftSnapshot)
                    else vm.loadContextUsageBreakdown(draftSnapshot)
                },
                onSave = vm::editContext,
                onSend = if (inspectorRole == "main" && !stewardViewActive && !inputState.isEditing() &&
                    inputState.directAttachments.isEmpty() && loadingJob == null
                ) { token ->
                    require(inputState.getContents() == draftSnapshot) { context.getString(R.string.context_preview_stale) }
                    require(previewTarget == workspaceTarget && WorkspaceSelection.pendingFor(conversation) == null) {
                        context.getString(R.string.context_preview_stale)
                    }
                    if (!vm.handleMessageSend(draftSnapshot, expectedWorkspace = previewTarget, previewToken = token)) {
                        return@ContextUsageBreakdownSheet
                    }
                    inputState.clearInput()
                    showContextBreakdownSheet = false
                } else null,
                onDismiss = { showContextBreakdownSheet = false },
                onOpenCompress = if (inspectorRole == (if (stewardViewActive) "companion" else "main")) ({
                    showContextBreakdownSheet = false
                    openCompress()
                }) else null,
            )
        }

        if (showClearContextConfirm) {
            AlertDialog(
                onDismissRequest = { showClearContextConfirm = false },
                title = { Text(stringResource(R.string.chat_page_context_clear_confirm_title)) },
                text = {
                    Text(stringResource(if (isAgy && !stewardViewActive) R.string.context_acy_clear_detail else R.string.chat_page_context_clear_confirm_message) +
                        "\n" + stringResource(R.string.work_rebuild))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showClearContextConfirm = false
                            if (stewardViewActive) {
                                scope.launch {
                                    boardSteward.clearContext(conversation.id)
                                        .onSuccess { toaster.show(clearSuccessToast, type = ToastType.Success) }
                                        .onFailure { toaster.show(it.message ?: "error", type = ToastType.Error) }
                                }
                            } else {
                                vm.clearContext {
                                    toaster.show(clearSuccessToast, type = ToastType.Success)
                                }
                            }
                        },
                        modifier = Modifier.testTag("context_clear_confirm_button"),
                    ) {
                        Text(stringResource(R.string.chat_page_context_clear))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showClearContextConfirm = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }

        pendingStaleSelection?.let { (original, updated, checkpoints) ->
            AlertDialog(
                onDismissRequest = { pendingStaleSelection = null },
                title = { Text(stringResource(R.string.history_select_title)) },
                text = { Text(if (checkpoints.isEmpty()) stringResource(R.string.history_edit_revoke)
                    else stringResource(R.string.history_select_revoke, checkpoints.size)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (!board.canLeaveEditor()) return@TextButton
                            pendingStaleSelection = null
                            vm.updateMessageNode(original, updated, confirmedCheckpoints = checkpoints)
                        },
                        modifier = Modifier.testTag("stale_select_and_revoke"),
                    ) { Text(stringResource(R.string.history_select_confirm)) }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = { pendingStaleSelection = null }) { Text(stringResource(R.string.cancel)) }
                        if (checkpoints.isNotEmpty()) TextButton(onClick = {
                            if (!board.canLeaveEditor()) return@TextButton
                            pendingStaleSelection = null
                            vm.updateMessageNode(original, updated, confirmedCheckpoints = checkpoints, revokeSummaries = false)
                        }) { Text(stringResource(R.string.history_keep_summaries)) }
                    }
                },
            )
        }

        pendingStaleEdit?.let { (messageId, editedParts, checkpoints, expectedCurrentId) ->
            AlertDialog(
                onDismissRequest = { pendingStaleEdit = null },
                title = { Text(stringResource(R.string.chat_page_stale_edit_title)) },
                text = {
                    Text(if (inputState.agyHistoryEditor) stringResource(R.string.history_edit_revoke)
                        else stringResource(R.string.chat_page_stale_edit_message, checkpoints.size))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (!board.canLeaveEditor()) return@TextButton
                            pendingStaleEdit = null
                            vm.handleMessageEdit(editedParts, messageId, revokeAffectedCheckpoints = true,
                                confirmedCheckpoints = checkpoints, expectedCurrentId = expectedCurrentId)
                        },
                        modifier = Modifier.testTag("stale_edit_and_revoke"),
                    ) {
                        Text(stringResource(R.string.chat_page_stale_edit_and_revoke))
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { pendingStaleEdit = null }) {
                            Text(stringResource(R.string.cancel))
                        }
                        if (!inputState.agyHistoryEditor || checkpoints.isNotEmpty()) TextButton(
                            onClick = {
                                if (!board.canLeaveEditor()) return@TextButton
                                pendingStaleEdit = null
                                vm.handleMessageEdit(editedParts, messageId, revokeAffectedCheckpoints = false,
                                    confirmedCheckpoints = checkpoints.takeIf { inputState.agyHistoryEditor },
                                    expectedCurrentId = expectedCurrentId)
                            },
                            modifier = Modifier.testTag("stale_edit_only"),
                        ) {
                            Text(stringResource(R.string.chat_page_stale_edit_only))
                        }
                    }
                },
            )
        }

        pendingDelete?.let { request ->
            DeleteMessageDialog(
                request = request,
                dismiss = { pendingDelete = null },
                records = { handleOpenContextBreakdown(request.node.currentMessage.id) },
                confirm = { revoke -> vm.deleteMessage(request, revoke) },
            )
        }

        pendingCascadeCheckpoint?.let { target ->
            AlertDialog(
                onDismissRequest = { pendingCascadeCheckpoint = null },
                title = { Text(stringResource(R.string.chat_page_context_record_revoke_title)) },
                text = {
                    Text(
                        stringResource(
                            R.string.chat_page_context_record_revoke_later_message,
                            target.laterCheckpointNodeIds.size,
                        )
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingCascadeCheckpoint = null
                            vm.revokeCheckpoints(target.nodeId, cascadeLater = true) {
                                toaster.show(revokedToast, type = ToastType.Success)
                            }
                        },
                        modifier = Modifier.testTag("context_record_revoke_cascade"),
                    ) {
                        Text(
                            stringResource(R.string.chat_page_context_record_revoke_cascade),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { pendingCascadeCheckpoint = null }) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            onClick = {
                                pendingCascadeCheckpoint = null
                                vm.revokeCheckpoints(target.nodeId, cascadeLater = false) {
                                    toaster.show(revokedToast, type = ToastType.Success)
                                }
                            },
                            modifier = Modifier.testTag("context_record_revoke_single"),
                        ) {
                            Text(stringResource(R.string.chat_page_context_record_revoke_single))
                        }
                    }
                },
            )
        }

        if (showPromptSheet && !stewardViewActive) {
            AssistantSwitchSheet(
                assistant = assistant,
                isCliSession = cliEnabled,
                onUpdateAssistant = onUpdateAssistant,
                onDismiss = { showPromptSheet = false },
            )
        }
        if (showSearchSheet) {
            SearchPickerSheet(
                assistantId = assistant.id,
                enableSearch = effectiveSearch,
                onRestoreDefault = if (codexSessions != null && codexDialog?.search != null) ({
                    scope.launch { codexSessions.edit(conversation.id.toString()) { it.copy(search = null) } }
                }) else null,
                settings = setting,
                model = searchModel,
                onUpdateSearchMode = onUpdateSearchMode,
                onUpdateSearchService = onUpdateSearchService,
                onDismiss = { showSearchSheet = false },
            )
        }

        pendingScriptBundle?.let { info ->
            AlertDialog(
                onDismissRequest = { pendingScriptBundle = null },
                title = { Text(info.packName.ifBlank { stringResource(R.string.board_default_name) }) },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.board_character_bundle_script_warning),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            SelectionContainer {
                                Text(
                                    text = info.scriptSnippets.joinToString("\n\n---\n\n"),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !bundledBoardEnabling,
                        onClick = {
                            pendingScriptBundle = null
                            enableBundledBoard(info)
                        },
                    ) {
                        Text(stringResource(R.string.board_character_bundle_enable))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingScriptBundle = null }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
            )
        }

        if (showInjectionSheet) {
            InjectionQuickConfigSheet(
                conversation = chatRows.currentFullConversation(),
                assistant = assistant,
                settings = setting,
                onUpdateAssistant = onUpdateAssistant,
                onUpdateConversation = onUpdateConversation,
                scopeLabel = if (stewardViewActive) stringResource(R.string.journal_main) + " · " + assistant.name else null,
                onDismiss = { showInjectionSheet = false },
            )
        }
    }
}

@Composable
private fun ChatFilesPickerSheet(
    onOpenReading: () -> Unit,
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    allWorkspaces: List<me.rerere.rikkihub.data.db.entity.WorkspaceEntity>,
    vm: ChatVM,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onUpdateAssistant: (Assistant) -> Unit,
    onStartVoiceMode: (() -> Unit)?,
    onOpenCompressDialog: () -> Unit,
    onDismiss: () -> Unit,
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
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val filesSheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = onDismiss,
    ) {
        FilesPicker(
            onOpenReading = onOpenReading,
            conversation = conversation,
            chatModel = vm.currentChatModel.collectAsStateWithLifecycle().value,
            onUseSavedWindow = { saved ->
                vm.updateSettings { latest ->
                    val model = latest.findModelById(saved.id)
                    if (model == null || model.codexManualContext != null || model.contextLength != saved.contextLength) latest
                    else latest.copy(providers = latest.providers.map { it.editModel(model.copy(codexManualContext = true)) })
                }
            },
            assistant = assistant,
            mcpManager = vm.mcpManager,
            onOpenCompressDialog = {
                onDismiss()
                onOpenCompressDialog()
            },
            onUpdateAssistant = onUpdateAssistant,
            onChangeWorkspaces = { vm.changeWorkspaces(conversation, setting, it, allWorkspaces) },
            onToggleWorkspaceLock = { vm.toggleWorkspaceLock(conversation, setting, allWorkspaces) },
            onChangeDirectory = { patch ->
                conversation.workspaceTarget(setting)?.let { vm.changeDirectory(it, patch) }
            },
            onToggleCacheKeepAlive = { enabled -> vm.setCacheKeepAliveEnabled(enabled) },
            onToggleQubagu = { enabled -> vm.setQubaguEnabled(enabled) },
            onOpenContextBreakdown = onOpenContextBreakdown?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            onOpenContextRecords = onOpenContextRecords?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            onClearContext = onClearContext?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            canClearContext = canClearContext,
            showContextControls = showContextControls,
            contextConversation = contextConversation,
            meter = meter,
            isStewardView = isStewardView,
            onSendMaterial = onSendMaterial?.let { callback -> { onDismiss(); callback() } },
            onSendDraftToWeb = onSendDraftToWeb?.let { callback -> { onDismiss(); callback() } },
            onOpenBoard = onOpenBoard?.let { callback ->
                {
                    onDismiss()
                    callback()
                }
            },
            boardLoaded = boardLoaded,
            hasBoard = hasBoard,
            onDismiss = onDismiss,
            onTakePic = attachmentPickerActions.onTakePicture,
            onPickVideo = attachmentPickerActions.onPickVideo,
            onPickAudio = attachmentPickerActions.onPickAudio,
            onSketch = attachmentPickerActions.onSketch,
            onStartVoiceMode = if (
                onStartVoiceMode != null &&
                setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true &&
                voiceState.phase == VoicePhase.Off
            ) {
                {
                    onDismiss()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    onStartVoiceMode()
                }
            } else null,
        )
    }
}

@Composable
private fun TopBar(
    settings: Settings,
    model: Model?,
    title: String,
    assistant: Assistant,
    cliAgentId: String?,
    onOpenDrawer: () -> Unit,
    bigScreen: Boolean,
    previewMode: Boolean,
    workspaceBound: Boolean,
    freehandLocation: String?,
    cliState: CliBarState,
    cliModelName: String?,
    onOpenCli: () -> Unit,
    companionTitle: String,
    stewardViewActive: Boolean,
    stewardSubtitle: String?,
    onClickMenu: () -> Unit,
    onNewChat: () -> Unit,
    onUpdateTitle: (String) -> Unit
) {
    val imMode = LocalNavController.current.isImMode
    val titleState = useEditState<String> {
        onUpdateTitle(it)
    }

    TopAppBar(
        modifier = Modifier.titleSurface(),
        colors = titleColors(),
        navigationIcon = {
            if (!bigScreen) {
                if (imMode) {
                    BackButton(modifier = Modifier.size(40.dp).testTag("chat_back_button"))
                } else {
                    IconButton(
                        onClick = onOpenDrawer,
                        modifier = Modifier.size(40.dp).testTag("chat_drawer_button"),
                    ) {
                        TitleGlyph(Glyphs.Menu, stringResource(R.string.menu))
                    }
                }
            }
        },
        title = {
            Surface(
                onClick = {
                    if (stewardViewActive) return@Surface
                    titleState.open(title)
                },
                color = Color.Transparent,
            ) {
                Column {
                    if (stewardViewActive) {
                        Text(
                            text = companionTitle,
                            maxLines = 1,
                            style = MaterialTheme.typography.titleSmallEmphasized,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!stewardSubtitle.isNullOrBlank()) {
                            Text(
                                text = stewardSubtitle,
                                overflow = TextOverflow.Ellipsis,
                                maxLines = 1,
                                color = LocalContentColor.current.copy(0.65f),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            )
                        }
                    } else {
                    val provider = remember(model, settings.providers) {
                        model?.findProvider(providers = settings.providers, checkOverwrite = false)
                    }
                    val cliAgent = remember(cliAgentId, settings.customCliAgents) {
                        cliAgentId?.let { CliAgent.find(settings, it) }
                    }
                    val chatTitle = title.ifBlank { stringResource(R.string.favorite_page_untitled_conversation) }
                    Text(
                        text = if (freehandLocation != null && cliAgent != null) "${cliAgent.name} · $chatTitle" else chatTitle,
                        maxLines = 1,
                        style = MaterialTheme.typography.titleSmallEmphasized,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val character = LocalActiveCharacter.current
                    if (freehandLocation != null) {
                        Text(
                            text = freehandLocation,
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.8f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    } else if (cliAgent != null) {
                        Text(
                            text = "${assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) }} / ${cliAgent.name} CLI" +
                                cliModelName?.let { " · $it" }.orEmpty(),
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        )
                    } else if (model != null && provider != null) {
                        Text(
                            text = (character?.let { "${it.name} · " } ?: "") +
                                "${assistant.name.ifBlank { stringResource(assistantNameFallback(assistant.id)) }} / ${model.displayName} (${provider.name})",
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                            )
                        )
                    }
                    }
                }
            }
        },
        actions = {
            val tablet = LocalTablet.current
            if (tablet != null && tablet.enabled && (tablet.shown && !tablet.split || tablet.page == null && tablet.pin != null || tablet.workspace != null)) {
                IconButton(
                    modifier = Modifier.size(40.dp).testTag("tablet_open"),
                    onClick = {
                        val folder = tablet.workspace?.let { MaterialPage.Folder(it) }
                        when {
                            tablet.shown && !tablet.split -> tablet.session.right = true
                            tablet.page == null && tablet.pin != null -> tablet.open(tablet.pin!!.page)
                            folder != null -> tablet.open(folder)
                            else -> Unit
                        }
                    },
                ) {
                    TitleGlyph(
                        if (tablet.shown && !tablet.split) Glyphs.Next else Glyphs.File,
                        stringResource(if (tablet.shown && !tablet.split || tablet.page == null && tablet.pin != null) R.string.tablet_switch_material
                            else R.string.workspace_detail_tab_files),
                    )
                }
            }
            AssistiveBallTopBarButton(enabled = !settings.init)

            // 工作区文件改由右边缘滑动打开；这个位置给工作区 CLI
            if (workspaceBound || cliAgentId != null) {
                CliTopBarButton(state = cliState, onClick = onOpenCli)
            }

            if (imMode && !stewardViewActive) {
                IconButton(
                    modifier = Modifier.size(36.dp).testTag("chat_assistant_drawer_button"),
                    onClick = onOpenDrawer,
                ) {
                    Icon(
                        HugeIcons.MessageMultiple02,
                        contentDescription = stringResource(R.string.home_current_assistant_chats),
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            IconButton(
                modifier = Modifier.size(36.dp),
                onClick = {
                    onClickMenu()
                }
            ) {
                if (previewMode) Icon(HugeIcons.Cancel01, stringResource(R.string.chat_page_close_message_overview))
                else GlyphIcon(Glyphs.Options)
            }

            IconButton(
                modifier = Modifier.size(36.dp),
                onClick = {
                    onNewChat()
                }
            ) {
                GlyphIcon(Glyphs.NewChat, stringResource(R.string.chat_page_new_chat))
            }
        },
        expandedHeight = 50.dp,
    )
    titleState.EditStateContent { title, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                titleState.dismiss()
            },
            title = {
                Text(stringResource(R.string.chat_page_edit_title))
            },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        titleState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        titleState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }
}

/** Background compression in progress, also when started from the web. */
/** 会话绑了角色、所用助手却关着酒馆模式：角色卡不会发送，给一条提示和一键打开。 */
@Composable
private fun BundledCharacterBoardBar(
    info: BundledBoardInfo?,
    enabling: Boolean,
    onEnable: (BundledBoardInfo) -> Unit,
    onDismiss: (BundledBoardInfo) -> Unit,
) {
    if (info == null) return
    val packName = info.packName.ifBlank { stringResource(R.string.board_default_name) }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.board_character_bundle_banner, packName),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(enabled = !enabling, onClick = { onEnable(info) }) {
                Text(stringResource(R.string.board_character_bundle_enable))
            }
            TextButton(enabled = !enabling, onClick = { onDismiss(info) }) {
                Text(stringResource(R.string.board_character_bundle_dismiss))
            }
        }
    }
}

@Composable
private fun TavernOffBar(show: Boolean, onTurnOn: () -> Unit) {
    if (!show) return
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.chat_page_tavern_off),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onTurnOn) {
                Text(stringResource(R.string.chat_page_tavern_turn_on))
            }
        }
    }
}

@Composable
private fun CompressionStatusBar(state: CompressState?, onCancel: () -> Unit, onReview: () -> Unit) {
    val awaitingReview = state?.status == CompressStatus.AWAITING_REVIEW
    if (state?.status != CompressStatus.RUNNING && !awaitingReview) return
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    awaitingReview -> stringResource(R.string.chat_page_compress_review_ready)
                    state.chunked && state.totalChunks > 0 -> stringResource(
                        R.string.chat_page_compress_running_chunked,
                        (state.completedChunks + 1).coerceAtMost(state.totalChunks),
                        state.totalChunks,
                    )
                    state.origin == CompressOrigin.AUTO -> stringResource(R.string.chat_page_compress_auto_running)
                    else -> stringResource(R.string.chat_page_compress_running)
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            if (awaitingReview) {
                TextButton(onClick = onReview, modifier = Modifier.testTag("compress_review_open")) {
                    Text(stringResource(R.string.chat_page_compress_review_open))
                }
            }
            TextButton(onClick = onCancel) {
                Text(stringResource(if (awaitingReview) R.string.chat_page_compress_review_discard else R.string.chat_page_compress_cancel))
            }
        }
    }
}

/** 「仅提醒」档位：用量越过触发比例时在输入框上方提示，点「压缩」打开压缩对话框。 */
@Composable
private fun CompressSuggestionBar(suggestion: CompressSuggestion?, onCompress: () -> Unit, onDismiss: () -> Unit) {
    if (suggestion == null) return
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("compress_suggestion"),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = (if (suggestion.exact) "" else "≈ ") +
                    stringResource(R.string.chat_page_compress_suggestion, suggestion.percent),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onCompress) { Text(stringResource(R.string.chat_page_compress_now)) }
            IconButton(onClick = onDismiss) {
                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.chat_page_compress_hide), modifier = Modifier.size(16.dp))
            }
        }
    }
}
