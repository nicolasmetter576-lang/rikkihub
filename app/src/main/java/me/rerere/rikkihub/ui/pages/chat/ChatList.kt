package me.rerere.rikkihub.ui.pages.chat


import me.rerere.rikkihub.service.TurnOutcome
import me.rerere.rikkihub.service.TurnOutcomeKind
import me.rerere.rikkihub.ui.components.message.LocalQubaguActions
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.ui.context.LocalHomeTwoPaneDetail
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.components.richtext.LocalMessageTextLayout
import me.rerere.rikkihub.ui.components.richtext.MessageTextLayout
import me.rerere.rikkihub.ui.components.richtext.findMatches
import me.rerere.rikkihub.ui.components.richtext.LocalFindHighlight
import me.rerere.rikkihub.ui.components.richtext.FindHighlight
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableIntStateOf
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.amoledOutlineBorder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.Clean
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Cancel01
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.layout.widthIn
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.MaterialPage
import me.rerere.rikkihub.ui.context.rememberSafeUriHandler
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtLeast
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
import me.rerere.rikkihub.data.datastore.ChatScrollMode
import me.rerere.rikkihub.ui.components.richtext.MarkdownParseResult
import me.rerere.rikkihub.ui.components.richtext.SettledMarkdownAstCache
import me.rerere.rikkihub.ui.components.richtext.normalizeLatexDelimiters
import me.rerere.rikkihub.ui.components.richtext.normalizeMarkdownLineEndings
import me.rerere.rikkihub.ui.components.richtext.parseMarkdown
import org.intellij.markdown.MarkdownElementTypes
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.displayModelOrNull
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.ui.components.message.ChatMessage
import me.rerere.rikkihub.ui.components.message.LocalIsCliSession
import me.rerere.rikkihub.ui.components.message.LocalMessageDepthFromEnd
import me.rerere.rikkihub.ui.components.message.LocalTurnSource
import me.rerere.rikkihub.ui.components.message.MessageConfiguration
import me.rerere.rikkihub.ui.components.message.WorkspacePreviewRequest
import me.rerere.rikkihub.ui.components.message.configurationResults
import me.rerere.rikkihub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkihub.ui.components.ui.ListSelectableItem
import me.rerere.rikkihub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkihub.ui.theme.ChatFontProvider
import me.rerere.rikkihub.utils.plus
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.uuid.Uuid
import androidx.compose.runtime.CompositionLocalProvider
import me.rerere.rikkihub.data.workspace.workspaceImageContext
import me.rerere.rikkihub.ui.context.LocalWorkspaceImages
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.ReadingTheme

private const val TAG = "ChatList"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"

internal val LocalChatReadingPosition = compositionLocalOf<ChatReadingPosition?> { null }

internal fun isAtChatBottom(
    canScrollForward: Boolean,
    totalItemsCount: Int,
    lastVisibleIndex: Int,
    lastVisibleBottom: Int,
    viewportEndOffset: Int,
): Boolean {
    if (totalItemsCount <= 0 || lastVisibleIndex < 0) return false
    return !canScrollForward ||
        (lastVisibleIndex == totalItemsCount - 1 && lastVisibleBottom <= viewportEndOffset)
}

internal fun LazyListState.isAtChatBottom(): Boolean {
    val layout = layoutInfo
    val last = layout.visibleItemsInfo.lastOrNull() ?: return false
    return isAtChatBottom(
        canScrollForward = canScrollForward,
        totalItemsCount = layout.totalItemsCount,
        lastVisibleIndex = last.index,
        lastVisibleBottom = last.offset + last.size,
        viewportEndOffset = layout.viewportEndOffset,
    )
}

internal class SearchLocateRequest(
    val nodeId: Uuid,
    val messageId: Uuid,
    val matchText: String,
    val matchOffset: Int,
)

private val AnchorPeekHeight = 120.dp

internal fun MessageNode.isAnchorableUserNode(): Boolean {
    val message = currentMessage
    if (role != MessageRole.USER || message.isContextCheckpoint || message.isSynthetic || message.isNoticeOnly()) {
        return false
    }
    return message.parts.any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Notice -> false
            else -> true
        }
    }
}

internal fun findTurnUserNode(nodes: List<MessageNode>, clickedMessageId: Uuid): MessageNode? {
    val index = nodes.indexOfFirst { node -> node.currentMessage.id == clickedMessageId }
    if (index < 0) return null
    for (i in index downTo 0) {
        val current = nodes[i]
        if (current.isAnchorableUserNode()) return current
        val msg = current.currentMessage
        if (msg.isClearContextCheckpoint ||
            (msg.isContextCheckpoint && msg.checkpointMeta?.inTurnContinuation != true)
        ) {
            return null
        }
    }
    return null
}

internal class ChatProgrammaticScrollCounter {
    private var depth by mutableIntStateOf(0)

    val active: Boolean
        get() = depth > 0

    fun enter() {
        depth++
    }

    fun exit() {
        depth = (depth - 1).coerceAtLeast(0)
    }
}

internal class ChatReadingPosition(
    private val state: LazyListState,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val programmaticScrollCounter: ChatProgrammaticScrollCounter = ChatProgrammaticScrollCounter(),
) {
    internal fun nowMs(): Long = clockMs()

    internal var onUserTakeover: (() -> Unit)? = null

    var pinnedToBottom by mutableStateOf(false)
        private set

    var settlingToBottom by mutableStateOf(false)
        private set

    var bottomSettleToken by mutableIntStateOf(0)
        private set

    var bottomReleaseToken by mutableIntStateOf(0)
        private set

    internal var settleMinItems by mutableIntStateOf(0)
        private set

    internal var lastSettleActivityMs: Long = 0L
        private set

    private val activeSelectionTokens = mutableSetOf<Any>()
    var hasTextSelection by mutableStateOf(false)
        private set

    // 置顶我的消息（PIN_MESSAGE）状态：pinActive 与补白（pinLastNodeMinHeight）分离释放
    var pinAnchorNodeId by mutableStateOf<Uuid?>(null)
        private set

    var pinAnchorMessageId by mutableStateOf<Uuid?>(null)
        private set

    var pinActive by mutableStateOf(false)
        private set

    var pinScrollPending by mutableStateOf(false)
        private set

    internal var pinSelfScrolling by mutableStateOf(false)

    internal var pinRestoringPadding by mutableStateOf(false)
        private set

    internal var pinHandoverPending by mutableStateOf(false)
        private set

    private var pendingHandoverSourceWasActive = false

    internal var carriedRegenOperationId: Uuid? = null
        private set

    internal var preservedDirectRegenSourceAnchor: String? = null
        private set

    internal fun clearPreservedDirectRegenSourceAnchor() {
        preservedDirectRegenSourceAnchor = null
    }

    internal val isProgrammaticScrolling: Boolean
        get() = pinSelfScrolling || pinRestoringPadding || programmaticScrollCounter.active

    internal fun beginProgrammaticScroll() {
        programmaticScrollCounter.enter()
        pinSelfScrolling = true
    }

    internal fun endProgrammaticScroll() {
        pinSelfScrolling = false
        programmaticScrollCounter.exit()
    }

    var pinAnchorMessageHeight by mutableIntStateOf(0)
        private set

    internal var pinImeShiftPx by mutableIntStateOf(0)
        private set

    val pinLastNodeMinHeight = mutableIntStateOf(0)

    internal var pinLastNodeRealKey by mutableStateOf<Any?>(null)
        private set

    internal var pinLastNodeRealHeight by mutableIntStateOf(0)
        private set

    internal fun updatePinLastNodeRealHeight(nodeKey: Any, height: Int) {
        if (pinLastNodeRealKey != nodeKey || pinLastNodeRealHeight != height) {
            pinLastNodeRealKey = nodeKey
            pinLastNodeRealHeight = height
        }
    }

    internal var pinScrollRequest by mutableIntStateOf(0)
        private set

    internal data class PaddingRestoreTarget(val token: Int, val index: Int, val offset: Int)
    private var paddingRestoreSeq = 0
    internal var pendingPaddingRestore by mutableStateOf<PaddingRestoreTarget?>(null)
        private set

    val hasActiveMessagePin: Boolean
        get() = pinActive || pinScrollPending

    val hasPinPadding: Boolean
        get() = pinAnchorNodeId != null && (
            pinRestoringPadding ||
                pinHandoverPending ||
                (pinLastNodeMinHeight.intValue > 0 &&
                    (pinLastNodeRealHeight == 0 || pinLastNodeMinHeight.intValue > pinLastNodeRealHeight))
            )

    val hasPinOrPadding: Boolean
        get() = hasActiveMessagePin || hasPinPadding

    fun persistedPinAnchorNodeId(): Uuid? = pinAnchorNodeId?.takeIf { hasPinOrPadding }

    fun persistedPinAnchorMessageId(): Uuid? = pinAnchorMessageId?.takeIf { hasPinOrPadding }

    fun isEffectivelyAtBottom(listState: LazyListState = state): Boolean {
        if (hasPinOrPadding) return false
        val visibleEmpty = listState.layoutInfo.visibleItemsInfo.isEmpty()
        return listState.isAtChatBottom() || settlingToBottom || (visibleEmpty && pinnedToBottom)
    }

    fun allowsImeScroll(delta: Int): Boolean =
        !pinScrollPending && !isProgrammaticScrolling && !(hasActiveMessagePin && delta < 0)

    internal fun computeImeScrollDelta(delta: Int, lastNodeIndex: Int): Int {
        if (delta == 0 || pinScrollPending || isProgrammaticScrolling) return 0
        if (!hasActiveMessagePin) return delta
        if (delta < 0) return 0
        // 置顶态弹起键盘时，仅当当前末回复底端确实会被缩小后的视口遮挡，才让位被遮挡的最小像素
        val info = state.layoutInfo
        val lastItem = info.visibleItemsInfo.firstOrNull { it.index == lastNodeIndex } ?: return 0
        val realHeight = if (pinLastNodeRealHeight > 0) pinLastNodeRealHeight else lastItem.size
        val realBottom = lastItem.offset + realHeight
        val viewportBottom = info.viewportSize.height - info.afterContentPadding
        val occluded = (realBottom - (viewportBottom - delta)).coerceIn(0, delta)
        if (occluded > 0) {
            pinImeShiftPx += occluded
        }
        return occluded
    }

    internal fun onImeHeightChanged(height: Int) {
        if (height <= 0 && pinImeShiftPx != 0) {
            pinImeShiftPx = 0
        }
    }

    fun releaseActiveMessagePin() {
        pendingPaddingRestore = null
        pinRestoringPadding = false
        pinHandoverPending = false
        pendingHandoverSourceWasActive = false
        pinActive = false
        pinScrollPending = false
        pinImeShiftPx = 0
    }

    fun clearPinPadding() {
        pinAnchorNodeId = null
        pinAnchorMessageId = null
        pinAnchorMessageHeight = 0
        pinLastNodeMinHeight.intValue = 0
        pinLastNodeRealKey = null
        pinLastNodeRealHeight = 0
        pinRestoringPadding = false
        pinHandoverPending = false
        pendingHandoverSourceWasActive = false
        pendingPaddingRestore = null
        pinImeShiftPx = 0
    }

    fun releaseScrollLocks(
        clearPin: Boolean = true,
        suppressCurrentLayout: Boolean = false,
        userInitiated: Boolean = true,
    ) {
        cancel()
        releaseBottomPin(suppressCurrentLayout = suppressCurrentLayout)
        if (clearPin) {
            if (userInitiated) {
                onUserTakeover?.invoke()
            }
            releaseActiveMessagePin()
        }
    }

    fun restorePinPadding(anchorNodeId: Uuid, index: Int, offset: Int, anchorMessageId: Uuid? = null) {
        releaseBottomPin(suppressCurrentLayout = true)
        releaseActiveMessagePin()
        if (pinAnchorNodeId != anchorNodeId || (anchorMessageId != null && pinAnchorMessageId != anchorMessageId)) {
            pinAnchorMessageHeight = 0
        }
        pinAnchorNodeId = anchorNodeId
        pinAnchorMessageId = anchorMessageId
        pinRestoringPadding = true
        pendingPaddingRestore = PaddingRestoreTarget(++paddingRestoreSeq, index, offset)
    }

    internal fun finishPaddingRestore(token: Int) {
        if (pendingPaddingRestore?.token == token) {
            pendingPaddingRestore = null
            pinRestoringPadding = false
        }
    }

    internal fun preparePendingRegenHandover(
        previous: ChatReadingPosition?,
        anchorNodeId: Uuid,
        anchorMessageId: Uuid?,
        keepActivePin: Boolean = true,
    ) {
        if (!keepActivePin) {
            pinActive = false
            pinScrollPending = false
            pinRestoringPadding = false
            pendingPaddingRestore = null
            pendingHandoverSourceWasActive = false
            if (previous != null && previous.pinAnchorNodeId != null) {
                pinAnchorNodeId = previous.pinAnchorNodeId
                pinAnchorMessageId = previous.pinAnchorMessageId
                pinAnchorMessageHeight = previous.pinAnchorMessageHeight
                pinLastNodeMinHeight.intValue = previous.pinLastNodeMinHeight.intValue
                pinLastNodeRealKey = previous.pinLastNodeRealKey
                pinLastNodeRealHeight = previous.pinLastNodeRealHeight
                pinImeShiftPx = previous.pinImeShiftPx
                pinHandoverPending = true
            } else {
                pinHandoverPending = false
            }
            return
        }
        val sameAnchor = previous != null &&
            previous.pinAnchorNodeId == anchorNodeId &&
            (anchorMessageId == null || previous.pinAnchorMessageId == null || previous.pinAnchorMessageId == anchorMessageId)
        pinAnchorNodeId = anchorNodeId
        pinAnchorMessageId = anchorMessageId
        if (sameAnchor) {
            pinAnchorMessageHeight = previous.pinAnchorMessageHeight
            pinLastNodeMinHeight.intValue = previous.pinLastNodeMinHeight.intValue
            pinLastNodeRealKey = previous.pinLastNodeRealKey
            pinLastNodeRealHeight = previous.pinLastNodeRealHeight
            pinImeShiftPx = previous.pinImeShiftPx
            pendingHandoverSourceWasActive = previous.pinActive && !previous.pinScrollPending
        } else {
            pinAnchorMessageHeight = 0
            pinLastNodeMinHeight.intValue = 0
            pinLastNodeRealKey = null
            pinLastNodeRealHeight = 0
            pinImeShiftPx = 0
            pendingHandoverSourceWasActive = false
        }
        pinActive = false
        pinScrollPending = false
        pinRestoringPadding = false
        pendingPaddingRestore = null
        pinHandoverPending = true
    }

    internal fun clearPendingRegenHandover() {
        if (!pinHandoverPending) return
        pinHandoverPending = false
        pendingHandoverSourceWasActive = false
        if (!hasActiveMessagePin && !pinRestoringPadding) {
            clearPinPadding()
        }
    }

    internal fun carryOverFrom(
        previous: ChatReadingPosition?,
        operationId: Uuid,
        anchorNodeId: Uuid,
        anchorMessageId: Uuid?,
        keepActivePin: Boolean,
    ) {
        if (carriedRegenOperationId == operationId) return
        carriedRegenOperationId = operationId
        val samePreviousAnchor = previous != null &&
            previous.pinAnchorNodeId == anchorNodeId &&
            (anchorMessageId == null || previous.pinAnchorMessageId == null || previous.pinAnchorMessageId == anchorMessageId)
        val sameSelfAnchor = previous == null &&
            pinAnchorNodeId == anchorNodeId &&
            (anchorMessageId == null || pinAnchorMessageId == null || pinAnchorMessageId == anchorMessageId)
        val sourceWasActive = when {
            previous != null -> samePreviousAnchor && previous.pinActive && !previous.pinScrollPending
            else -> sameSelfAnchor && pendingHandoverSourceWasActive
        }
        pinHandoverPending = false
        pendingHandoverSourceWasActive = false
        pinRestoringPadding = false
        pendingPaddingRestore = null

        if (!keepActivePin) {
            if (previous != null && previous.pinAnchorNodeId != null) {
                pinAnchorNodeId = previous.pinAnchorNodeId
                pinAnchorMessageId = previous.pinAnchorMessageId
                pinAnchorMessageHeight = previous.pinAnchorMessageHeight
                pinLastNodeMinHeight.intValue = previous.pinLastNodeMinHeight.intValue
                pinLastNodeRealKey = previous.pinLastNodeRealKey
                pinLastNodeRealHeight = previous.pinLastNodeRealHeight
                pinImeShiftPx = previous.pinImeShiftPx
            }
            pinActive = false
            pinScrollPending = false
            return
        }

        cancel()
        releaseBottomPin(suppressCurrentLayout = true)
        if (samePreviousAnchor) {
            pinAnchorMessageHeight = previous.pinAnchorMessageHeight
            pinLastNodeMinHeight.intValue = previous.pinLastNodeMinHeight.intValue
            pinLastNodeRealKey = previous.pinLastNodeRealKey
            pinLastNodeRealHeight = previous.pinLastNodeRealHeight
            pinImeShiftPx = previous.pinImeShiftPx
        } else if (!sameSelfAnchor) {
            pinAnchorMessageHeight = 0
            pinImeShiftPx = 0
        }
        pinAnchorNodeId = anchorNodeId
        pinAnchorMessageId = anchorMessageId

        val visibleAnchor = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == anchorNodeId }
        if (sourceWasActive && visibleAnchor != null) {
            pinActive = true
            pinScrollPending = false
        } else {
            pinActive = false
            pinScrollPending = true
            pinScrollRequest++
        }
    }

    internal fun activatePinAnchor(
        nodeId: Uuid,
        messageId: Uuid? = null,
        operationId: Uuid? = null,
        preservedSourceAnchor: String? = null,
    ) {
        cancel()
        releaseBottomPin(suppressCurrentLayout = true)
        pendingPaddingRestore = null
        pinRestoringPadding = false
        pinHandoverPending = false
        pendingHandoverSourceWasActive = false
        pinImeShiftPx = 0
        if (pinAnchorNodeId != nodeId || (messageId != null && pinAnchorMessageId != messageId)) {
            pinAnchorMessageHeight = 0
        }
        pinAnchorNodeId = nodeId
        pinAnchorMessageId = messageId
        if (operationId != null) {
            carriedRegenOperationId = operationId
        }
        preservedDirectRegenSourceAnchor = preservedSourceAnchor
        pinActive = false
        pinScrollPending = true
        pinScrollRequest++
    }

    internal fun markPinScrollSettled(active: Boolean) {
        if (active && pinScrollPending && pinAnchorNodeId != null) {
            pinActive = true
        }
        pinScrollPending = false
    }

    internal fun updatePinAnchorMessageHeight(nodeId: Uuid, messageId: Uuid, height: Int) {
        if (pinAnchorNodeId == nodeId &&
            (pinAnchorMessageId == null || pinAnchorMessageId == messageId) &&
            height >= 0 &&
            pinAnchorMessageHeight != height
        ) {
            pinAnchorMessageHeight = height
        }
    }

    fun requestScrollToBottom(targetIndex: Int, minItems: Int = 0) {
        releaseActiveMessagePin()
        clearPinPadding()
        cancel()
        pinnedToBottom = true
        settlingToBottom = true
        settleMinItems = minItems.coerceAtLeast(0)
        lastSettleActivityMs = clockMs()
        bottomSettleToken++
        state.requestScrollToItem(targetIndex.coerceAtLeast(0))
    }

    fun armBottomSettle(minItems: Int = 0) {
        if (hasTextSelection) return
        cancel()
        pinnedToBottom = true
        settlingToBottom = true
        settleMinItems = maxOf(settleMinItems, minItems.coerceAtLeast(0))
        lastSettleActivityMs = clockMs()
        bottomSettleToken++
    }

    fun touchSettleActivity() {
        lastSettleActivityMs = clockMs()
    }

    fun finishBottomSettle() {
        settlingToBottom = false
        settleMinItems = 0
    }

    /**
     * suppressCurrentLayout = true：仅用于显式非底编程跳转，防止重测前旧 layoutInfo 的 atBottom=true 误重钉；
     * suppressCurrentLayout = false：用于用户拖动/滚轮/选字/外部让权，绝不阻塞稍后手动滑回底部重钉。
     */
    fun releaseBottomPin(suppressCurrentLayout: Boolean = false) {
        if (pinnedToBottom || settlingToBottom) {
            pinnedToBottom = false
            settlingToBottom = false
            settleMinItems = 0
        }
        if (suppressCurrentLayout) {
            bottomReleaseToken++
        }
    }

    fun syncPinned(value: Boolean) {
        if (pinnedToBottom != value) pinnedToBottom = value
    }

    fun setTextSelectionActive(token: Any, active: Boolean) {
        if (active) {
            activeSelectionTokens.add(token)
            hasTextSelection = true
            releaseScrollLocks(clearPin = true, suppressCurrentLayout = false)
        } else {
            activeSelectionTokens.remove(token)
            hasTextSelection = activeSelectionTokens.isNotEmpty()
        }
    }

    val rows = mutableStateMapOf<Uuid, MessageTextLayout>()

    var pendingSearchLocate by mutableStateOf<SearchLocateRequest?>(null)
        private set

    fun requestSearchLocate(nodeId: Uuid, messageId: Uuid, matchText: String, matchOffset: Int) {
        pendingSearchLocate = SearchLocateRequest(nodeId, messageId, matchText, matchOffset)
    }

    fun clearSearchLocate(request: SearchLocateRequest? = null) {
        if (request == null || pendingSearchLocate === request) {
            pendingSearchLocate = null
        }
    }

    private data class Target(val index: Int, val position: ChatDraft.Position, val offset: Int = position.offset)

    private var timeline: Pair<Long, Int>? = null
    private var last: Target? = null
    private var pending by mutableStateOf<Target?>(null)

    fun cancel() {
        last = null
        pending = null
    }

    fun restore(index: Int, position: ChatDraft.Position) {
        last = null
        pending = Target(index, position)
    }

    fun saved(position: ChatDraft.Position): ChatDraft.Position {
        val target = pending ?: last ?: return position
        val saved = target.position
        if (position.node != saved.node || position.message != saved.message || state.isScrollInProgress) return position
        val pin = if (hasPinOrPadding) (position.pinAnchorNodeId ?: saved.pinAnchorNodeId) else null
        val pinMsg = if (hasPinOrPadding) (position.pinAnchorMessageId ?: saved.pinAnchorMessageId) else null
        // A temporary Markdown layout can clamp the restored offset before the real paragraph is measured.
        if (target === pending && position.atBottom && position.offset <= target.offset) {
            return saved.copy(pinAnchorNodeId = pin, pinAnchorMessageId = pinMsg)
        }
        return if (!position.atBottom && position.offset == target.offset) {
            saved.copy(pinAnchorNodeId = pin, pinAnchorMessageId = pinMsg)
        } else position
    }

    suspend fun observe(
        epoch: Long,
        density: () -> Density,
        nodes: () -> List<MessageNode>,
        nodeAtRow: ((Int) -> MessageNode?)? = null,
    ) {
        val current = epoch to nodes().size
        if (timeline != null && timeline != current) cancel()
        timeline = current
        snapshotFlow {
            if (state.isScrollInProgress || isProgrammaticScrolling || pendingPaddingRestore != null) null else {
                val idx = state.firstVisibleItemIndex
                val rowNode = if (nodeAtRow != null) nodeAtRow(idx) else nodes().getOrNull(idx)
                val row = rowNode?.id?.let { rows[it] }
                Triple(state.layoutInfo, row?.revision, pending)
            }
        }.collect { frame ->
            if (frame == null) {
                if (state.isScrollInProgress && !isProgrammaticScrolling && pendingPaddingRestore == null) {
                    cancel()
                }
            } else if (!state.isScrollInProgress) {
                update(nodes(), density(), nodeAtRow)
            }
        }
    }

    private fun update(
        nodes: List<MessageNode>,
        density: Density,
        nodeAtRow: ((Int) -> MessageNode?)? = null,
    ) {
        val info = state.layoutInfo
        val index = state.firstVisibleItemIndex
        val offset = state.firstVisibleItemScrollOffset
        val first = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return
        // requestScrollToItem updates the requested offset before the corresponding measure pass.
        if (first.offset != -offset) return
        val width = info.viewportSize.width
        val previous = pending ?: last
        if (previous != null && restoreAfterReflow(previous, nodes, density, first, nodeAtRow)) return
        cancel()
        if (settlingToBottom || isEffectivelyAtBottom(state)) return
        val node = if (nodeAtRow != null) nodeAtRow(index) else nodes.getOrNull(index) ?: return
        if (node == null) return
        val row = rows[node.id] ?: return
        if (node.id != first.key || node.currentMessage.id != row.message) return
        val visibleTop = info.viewportStartOffset - first.offset
        for (paragraph in row.paragraphs) {
            val layout = paragraph.lines ?: continue
            val top = row.topOf(paragraph) ?: continue
            val y = visibleTop - top
            if (y < 0f || y >= layout.height) continue
            val line = layout.getLineForVerticalPosition(y)
            val start = layout.getLineStart(line)
            if (start >= layout.text.length) continue
            val lineTop = layout.getLineTop(line)
            val fraction = (y - lineTop) / (layout.getLineBottom(line) - lineTop).coerceAtLeast(1f)
            val text = ChatDraft.TextAnchor(
                paragraph.part, paragraph.start, paragraph.sourceHash, layout.text.hashCode(), layout.text.length,
                start, fraction.coerceIn(0f, 1f), width, layout.constraintsMaxWidth, layout.height,
                layout.fontScale, layout.density,
            )
            last = Target(
                index,
                ChatDraft.Position(
                    node.id,
                    row.message,
                    offset,
                    false,
                    text,
                    persistedPinAnchorNodeId(),
                    persistedPinAnchorMessageId(),
                ),
            )
            break
        }
    }

    // Return true while waiting for a real paragraph or for the requested list measurement.
    private fun restoreAfterReflow(
        previous: Target,
        nodes: List<MessageNode>,
        density: Density,
        first: LazyListItemInfo,
        nodeAtRow: ((Int) -> MessageNode?)? = null,
    ): Boolean {
        val saved = previous.position
        val anchor = saved.text ?: return false
        val node = (if (nodeAtRow != null) nodeAtRow(previous.index) else nodes.getOrNull(previous.index)) ?: return false
        if (node.id != saved.node || node.currentMessage.id != saved.message) return false
        val info = state.layoutInfo
        val resized = anchor.viewportWidth != info.viewportSize.width ||
            anchor.fontScale != density.fontScale || anchor.density != density.density
        if (first.key != saved.node) {
            // A shorter item can be completely skipped by the old offset. Compose it once at its start.
            if (!resized || previous.offset == 0) return false
            pending = previous.copy(offset = 0)
            state.requestScrollToItem(previous.index)
            return true
        }
        val offset = state.firstVisibleItemScrollOffset
        if (previous.offset != offset && (!resized || state.canScrollForward)) return false
        val row = rows[saved.node] ?: return true
        if (row.message != saved.message) return false
        val paragraph = row.paragraphs.firstOrNull {
            it.part == anchor.part && it.start == anchor.paragraph && it.sourceHash == anchor.sourceHash
        }
        val layout = paragraph?.lines
        val top = paragraph?.let { row.topOf(it) }
        if (anchor.part in row.parsing || paragraph != null && (layout == null || top == null)) {
            pending = previous
            return true
        }

        val target = if (layout != null && top != null &&
            layout.text.length == anchor.length && layout.text.hashCode() == anchor.textHash &&
            anchor.lineStart in 0 until anchor.length &&
            (resized || anchor.width != layout.constraintsMaxWidth || anchor.height != layout.height)
        ) {
            val line = layout.getLineForOffset(anchor.lineStart)
            val y = layout.getLineTop(line)
            val next = (top + y + (layout.getLineBottom(line) - y) * anchor.fraction -
                info.viewportStartOffset).roundToInt()
            // animateContentSize can still be clipping the new paragraph to the old bubble.
            if (next >= first.size) {
                pending = previous
                return true
            }
            next
        } else if (previous.offset != saved.offset) saved.offset else return false

        if (target == offset) return false
        cancel()
        state.requestScrollToItem(previous.index, target)
        return true
    }

    internal fun MessageTextLayout.topOf(paragraph: MessageTextLayout.Paragraph): Float? {
        val parent = item?.takeIf { it.isAttached } ?: return null
        val text = paragraph.coordinates?.takeIf { it.isAttached } ?: return null
        return parent.localPositionOf(text, Offset.Zero).y
    }
}

// A scrollable trailing spacer alone leaves earlier messages drawing beneath the composer.
internal fun Modifier.chatViewport(padding: PaddingValues): Modifier =
    padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()).clipToBounds()

@Composable
internal fun ChatVolumePaging(state: LazyListState, settings: Settings, id: Uuid) {
    val display by rememberUpdatedState(settings.displaySetting)
    val reading by rememberUpdatedState(LocalChatReadingPosition.current)
    val activity = LocalContext.current as? me.rerere.rikkihub.RouteActivity
    val window = LocalTablet.current
    val scope = rememberCoroutineScope()
    DisposableEffect(activity, window, id, state) {
        val listener: (Boolean) -> Boolean = { up ->
            if (display.enableVolumeKeyScroll && (window == null ||
                    window.chatVisible && !window.rightBack && window.activeChatId == id)) {
                reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = false)
                val distance = state.layoutInfo.viewportSize.height * display.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (up) -distance else distance) }
                true
            } else false
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose { activity?.volumeKeyListeners?.remove(listener) }
    }
}

private data class TailLayoutSignature(
    val totalItems: Int,
    val lastIndex: Int,
    val lastBottom: Int,
    val viewportWidth: Int,
    val viewportHeight: Int,
)

private data class TailSnapshot(
    val hasItems: Boolean,
    val atBottom: Boolean,
    val canScrollForward: Boolean,
    val scrolling: Boolean,
    val canFollow: Boolean,
    val viewportWidth: Int,
    val viewportHeight: Int,
    val imeBottom: Int,
    val totalItems: Int,
    val lastIndex: Int,
    val lastBottom: Int,
    val settleToken: Int,
    val releaseToken: Int,
    val settleMinItems: Int,
    val settling: Boolean,
    val pinnedExternally: Boolean,
)

private const val SETTLE_QUIET_MS = 700L
private const val SETTLE_MAX_MS = 2_500L
private const val IME_SCROLL_GUARD_MS = 120L

@Composable
internal fun FollowChatTail(
    state: LazyListState,
    streaming: Boolean,
    autoScrollStreaming: Boolean = true,
    reading: ChatReadingPosition? = null,
    imeBottomProvider: (() -> Int)? = null,
    allowed: () -> Boolean = { true },
) {
    val loading by rememberUpdatedState(streaming)
    val streamFollow by rememberUpdatedState(autoScrollStreaming)
    val canFollow by rememberUpdatedState(allowed)
    val currentReading by rememberUpdatedState(reading)
    val currentImeBottomProvider by rememberUpdatedState(imeBottomProvider)
    val ime = WindowInsets.ime
    val density = LocalDensity.current
    var userDragging by remember(state) { mutableStateOf(false) }

    // 触摸拖拽在首帧即释放贴底、落稳与置顶纠偏（短轮补白保留至安全释放）
    LaunchedEffect(state, reading) {
        userDragging = false
        state.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    userDragging = true
                    reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = false)
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    userDragging = false
                }
            }
        }
    }

    // 有界落稳窗口：距末次布局撑高静默 700ms 或总时长满 2500ms 自动收敛
    if (reading != null) {
        LaunchedEffect(reading, reading.bottomSettleToken) {
            if (!reading.settlingToBottom) return@LaunchedEffect
            val startedAt = reading.nowMs()
            while (reading.settlingToBottom) {
                val now = reading.nowMs()
                val waitMs = minOf(
                    SETTLE_QUIET_MS - (now - reading.lastSettleActivityMs),
                    SETTLE_MAX_MS - (now - startedAt),
                )
                if (waitMs <= 0L) {
                    reading.finishBottomSettle()
                    break
                }
                delay(waitMs)
            }
        }
    }

    LaunchedEffect(state, reading) {
        var pinned = currentReading?.pinnedToBottom ?: false
        var pendingRemountCatchUp = pinned
        var prevWidth = 0
        var prevHeight = 0
        var prevImeBottom = currentImeBottomProvider?.invoke() ?: ime.getBottom(density)
        var lastImeChangeMs = Long.MIN_VALUE
        var prevSettleToken = currentReading?.bottomSettleToken ?: 0
        var prevReleaseToken = currentReading?.bottomReleaseToken ?: 0
        var lastRequestedLayout: TailLayoutSignature? = null
        var suppressedAtBottomLayout: TailLayoutSignature? = null

        snapshotFlow {
            val layout = state.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            val r = currentReading
            TailSnapshot(
                hasItems = layout.totalItemsCount > 0 && last != null,
                atBottom = state.isAtChatBottom(),
                canScrollForward = state.canScrollForward,
                scrolling = state.isScrollInProgress,
                canFollow = canFollow() && r?.hasTextSelection != true,
                viewportWidth = layout.viewportSize.width,
                viewportHeight = layout.viewportSize.height,
                imeBottom = currentImeBottomProvider?.invoke() ?: ime.getBottom(density),
                totalItems = layout.totalItemsCount,
                lastIndex = last?.index ?: -1,
                lastBottom = last?.let { it.offset + it.size } ?: -1,
                settleToken = r?.bottomSettleToken ?: 0,
                releaseToken = r?.bottomReleaseToken ?: 0,
                settleMinItems = r?.settleMinItems ?: 0,
                settling = r?.settlingToBottom == true,
                pinnedExternally = r?.pinnedToBottom == true,
            )
        }.collect { snap ->
            val r = currentReading
            val nowMs = r?.nowMs() ?: (System.nanoTime() / 1_000_000L)
            val imeChanged = snap.imeBottom != prevImeBottom
            if (imeChanged) {
                prevImeBottom = snap.imeBottom
                lastImeChangeMs = nowMs
            }
            val sig = if (snap.hasItems) {
                TailLayoutSignature(
                    snap.totalItems, snap.lastIndex, snap.lastBottom, snap.viewportWidth, snap.viewportHeight,
                )
            } else null

            if (snap.scrolling) {
                val imeAdjusting = !userDragging &&
                    (imeChanged || (lastImeChangeMs != Long.MIN_VALUE && nowMs - lastImeChangeMs <= IME_SCROLL_GUARD_MS))
                val programmatic = !userDragging && r?.isProgrammaticScrolling == true
                prevReleaseToken = snap.releaseToken
                if (!imeAdjusting && !programmatic) {
                    pinned = false
                    pendingRemountCatchUp = false
                    lastRequestedLayout = null
                    suppressedAtBottomLayout = null
                    r?.releaseBottomPin(suppressCurrentLayout = false)
                    if (r != null) {
                        r.onUserTakeover?.invoke()
                        r.releaseActiveMessagePin()
                    }
                }
                if (snap.viewportWidth > 0 && snap.viewportHeight > 0) {
                    prevWidth = snap.viewportWidth
                    prevHeight = snap.viewportHeight
                }
                return@collect
            }

            if (snap.releaseToken != prevReleaseToken) {
                prevReleaseToken = snap.releaseToken
                pinned = false
                pendingRemountCatchUp = false
                lastRequestedLayout = null
                suppressedAtBottomLayout = sig
            } else if (suppressedAtBottomLayout != null && sig != suppressedAtBottomLayout) {
                suppressedAtBottomLayout = null
            }

            if (!snap.canFollow) {
                pinned = false
                pendingRemountCatchUp = false
                lastRequestedLayout = null
                suppressedAtBottomLayout = null
                if (r != null && (r.settlingToBottom || r.pinnedToBottom)) {
                    r.releaseBottomPin(suppressCurrentLayout = false)
                }
                if (snap.viewportWidth > 0 && snap.viewportHeight > 0) {
                    prevWidth = snap.viewportWidth
                    prevHeight = snap.viewportHeight
                }
                return@collect
            }

            if (snap.settleToken != prevSettleToken) {
                prevSettleToken = snap.settleToken
                lastRequestedLayout = null
                suppressedAtBottomLayout = null
                if (snap.settling) pinned = true
            }
            if (r != null && !snap.pinnedExternally && !snap.settling && pinned) {
                pinned = false
                lastRequestedLayout = null
            }

            val hasViewport = snap.viewportWidth > 0 && snap.viewportHeight > 0
            val viewportResized = hasViewport &&
                ((prevWidth > 0 && prevWidth != snap.viewportWidth) ||
                    (prevHeight > 0 && prevHeight != snap.viewportHeight))
            if (hasViewport) {
                prevWidth = snap.viewportWidth
                prevHeight = snap.viewportHeight
            }

            var effectiveSettling = snap.settling
            if (pendingRemountCatchUp && snap.hasItems) {
                pendingRemountCatchUp = false
                if (pinned && !snap.atBottom && r != null) {
                    r.armBottomSettle()
                    effectiveSettling = true
                }
            }

            val viewportFollowActive = viewportResized && streamFollow
            if (viewportFollowActive && pinned && r != null && !effectiveSettling) {
                r.armBottomSettle()
                effectiveSettling = true
            }

            val streamFollowActive = loading && streamFollow
            val followReason = effectiveSettling || (pinned && (viewportFollowActive || streamFollowActive))
            val needsScroll = if (effectiveSettling) snap.canScrollForward else !snap.atBottom

            if (snap.hasItems && followReason && needsScroll) {
                if (sig != null && sig != lastRequestedLayout) {
                    lastRequestedLayout = sig
                    r?.touchSettleActivity()
                    state.requestScrollToItem(snap.totalItems - 1)
                }
                pinned = true
                r?.syncPinned(true)
            } else {
                if (snap.atBottom) {
                    lastRequestedLayout = null
                }
                val allowRepin = suppressedAtBottomLayout == null && streamFollow
                pinned = (snap.atBottom && allowRepin) || effectiveSettling
                r?.syncPinned(pinned)
                if (effectiveSettling && snap.hasItems && snap.totalItems >= snap.settleMinItems &&
                    !snap.canScrollForward && loading && !streamFollow
                ) {
                    r?.finishBottomSettle()
                    pinned = false
                    r?.syncPinned(false)
                }
            }
        }
    }
}

@Composable
internal fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    assistant: Assistant?,
    state: LazyListState,
    loading: Boolean,
    replyMessageId: Uuid? = null,
    processingStatus: String? = null,
    previewMode: Boolean,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onCompressAndRetry: (conversationId: Uuid) -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onForkNode: ((nodeId: Uuid, message: UIMessage, seenPrefixIds: List<Pair<Uuid, Uuid>>) -> Unit)? = null,
    onDelete: (UIMessage) -> Unit = {},
    onUpdateMessage: (MessageNode, MessageNode) -> Unit = { _, _ -> },
    onClickSuggestion: (String) -> Unit = {},
    onQuote: ((String, UIMessage?) -> Boolean)? = null,
    onInsertDraft: ((String) -> Boolean)? = null,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: ((target: PendingToolRef, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((target: PendingToolRef, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onPreviewWorkspaceFile: ((String) -> Unit)? = null,
    onPreviewWorkspaceRequest: ((WorkspacePreviewRequest) -> Unit)? = null,
    onOpenContextBreakdown: ((Uuid) -> Unit)? = null,
    onOpenWorkTask: ((me.rerere.rikkihub.data.board.WorkTask) -> Unit)? = null,
    onOpenCompanion: (() -> Unit)? = null,
    acceptsCompanionReport: ((String) -> Boolean)? = null,
    attachedSend: me.rerere.rikkihub.service.AttachedSendState? = null,
    onContinueAttachedSend: ((me.rerere.rikkihub.service.AttachedSendState) -> Unit)? = null,
    onCancelAttachedSend: ((me.rerere.rikkihub.service.AttachedSendState) -> Unit)? = null,
    onReconnectHistory: (() -> Unit)? = null,
    workspaceConnectedReply: Uuid? = null,
    visibleNodes: List<MessageNode>? = null,
    chatRows: ChatRows? = null,
    scrollActive: Boolean = true,
    localScrollIntent: ChatVM.LocalScrollIntent? = null,
    turnOutcomes: Map<Uuid, TurnOutcome> = emptyMap(),
    activeVisitToken: Long = 0L,
    onIntentConsumed: (ChatVM.LocalScrollIntent, TurnOutcome.Published) -> Unit = { _, _ -> },
    onIntentInvalidated: (ChatVM.LocalScrollIntent) -> Unit = {},
) {
    // 消息里写成工作区路径的图片（/workspace/out.png）要到这个会话的有效工作区里去读
    val effectiveWorkspaceIds = remember(conversation.workspaceSelection, conversation.assistantId, settings.assistants) {
        conversation.effectiveWorkspaceIds(settings).map { it.toString() }
    }
    val workspaceId = effectiveWorkspaceIds.firstOrNull()
    val workspaceImages = remember(workspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped) {
        workspaceImageContext(workspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped)
    }
    // 会话内查找：从预览列表点开一个命中后进入，正文里标出命中，顶部一条查找栏可以上一个 / 下一个
    val reading = LocalChatReadingPosition.current
    var findQuery by remember(conversation.id) { mutableStateOf<String?>(null) }
    var findIndex by remember(conversation.id) { mutableIntStateOf(0) }
    var findScrollToken by remember(conversation.id) { mutableIntStateOf(0) }
    var findFromSearch by remember(conversation.id) { mutableStateOf(false) }
    val findSourceNodes = if (findQuery == null) {
        emptyList()
    } else {
        // Subscribe to liveRow content only while find bar is open; unbinds automatically when closed.
        @Suppress("UNUSED_VARIABLE")
        val liveTick = chatRows?.liveRow?.state?.value
        chatRows?.currentAllNodes() ?: conversation.messageNodes
    }
    val findHits = if (findQuery == null) {
        emptyList()
    } else {
        remember(findSourceNodes, findQuery) {
            conversationFindHits(findSourceNodes, findQuery!!)
        }
    }
    val latestFindHits by rememberUpdatedState(findHits)
    val handleFindStep = remember(conversation.id) {
        { delta: Int ->
            val currentHits = latestFindHits
            if (currentHits.isNotEmpty()) {
                val clamped = findIndex.coerceIn(0, currentHits.lastIndex)
                findIndex = Math.floorMod(clamped + delta, currentHits.size)
                findFromSearch = false
                findScrollToken++
            }
        }
    }
    val handleFindClose = remember(conversation.id) {
        {
            findQuery = null
            findFromSearch = false
        }
    }
    val pendingLocate = reading?.pendingSearchLocate
    LaunchedEffect(conversation.id, previewMode, pendingLocate) {
        val req = pendingLocate ?: return@LaunchedEffect
        if (previewMode) return@LaunchedEffect
        reading.clearSearchLocate(req)
        val nodes = chatRows?.currentAllNodes() ?: conversation.messageNodes
        val nodeIndex = nodes.indexOfFirst { it.id == req.nodeId && it.currentMessage.id == req.messageId }
        if (nodeIndex < 0) return@LaunchedEffect
        val message = nodes[nodeIndex].currentMessage
        if (req.matchText.isBlank()) {
            findQuery = null
            findFromSearch = false
            return@LaunchedEffect
        }
        val textAreaEnd = messageFtsTextAreaLength(message)
        if (req.matchOffset >= textAreaEnd) {
            findQuery = null
            findFromSearch = false
            return@LaunchedEffect
        }
        val hits = conversationFindHits(nodes, req.matchText)
        val targetHitIndex = hits.withIndex()
            .filter { it.value.nodeIndex == nodeIndex }
            .minByOrNull { kotlin.math.abs(it.value.ftsOffset - req.matchOffset) }
            ?.index
        if (targetHitIndex == null) {
            findQuery = null
            findFromSearch = false
            return@LaunchedEffect
        }
        findQuery = req.matchText
        findIndex = targetHitIndex
        findFromSearch = true
        findScrollToken++
    }
    CompositionLocalProvider(LocalWorkspaceImages provides workspaceImages) {
        AnimatedContent(
            targetState = previewMode,
            label = "ChatListMode",
            transitionSpec = {
                (fadeIn() + scaleIn(initialScale = 0.8f) togetherWith fadeOut() + scaleOut(targetScale = 0.8f))
            }
        ) { target ->
            if (target) {
                @Suppress("UNUSED_VARIABLE")
                val liveTick = chatRows?.liveRow?.state?.value
                val previewConversation = chatRows?.currentFullConversation() ?: conversation
                ChatListPreview(
                    innerPadding = innerPadding,
                    conversation = previewConversation,
                    settings = settings,
                    hazeState = hazeState,
                    onJumpToMessage = { index, query ->
                        val fullNodes = chatRows?.currentAllNodes() ?: previewConversation.messageNodes
                        val targetNode = fullNodes.getOrNull(index)
                        var hitPartIndex: Int? = null
                        if (query.isBlank()) {
                            findQuery = null
                            findFromSearch = false
                        } else {
                            findQuery = query
                            findFromSearch = false
                            val hits = conversationFindHits(fullNodes, query)
                            val firstHitIdx = hits.indexOfFirst { it.nodeIndex == index }
                            findIndex = firstHitIdx.coerceAtLeast(0)
                            hitPartIndex = hits.getOrNull(firstHitIdx)?.partIndex?.takeIf { it >= 0 }
                            findScrollToken++
                        }
                        val visibleIndex = if (chatRows != null && targetNode != null) {
                            chatRows.revealForJump(
                                nodeId = targetNode.id,
                                messageId = targetNode.currentMessage.id,
                                partIndex = hitPartIndex,
                                revealAllParts = query.isNotBlank() && hitPartIndex == null,
                            ).takeIf { it >= 0 }
                                ?: chatRows.visibleIndexByOriginalIndex[index]
                                ?: 0
                        } else {
                            chatRows?.visibleIndexByOriginalIndex?.get(index)
                                ?: (fullNodes.take(index + 1).count { !it.currentMessage.isNoticeOnly() } - 1)
                        }
                        onJumpToMessage(visibleIndex.coerceAtLeast(0))
                    },
                    animatedVisibilityScope = this@AnimatedContent,
                )
            } else {
                ChatListNormal(
                    assistant = assistant,
                    innerPadding = innerPadding,
                    conversation = conversation,
                    state = state,
                    loading = loading,
                    replyMessageId = replyMessageId,
                    processingStatus = processingStatus,
                    settings = settings,
                    hazeState = hazeState,
                    errors = errors,
                    onDismissError = onDismissError,
                    onClearAllErrors = onClearAllErrors,
                    onCompressAndRetry = onCompressAndRetry,
                    onRegenerate = onRegenerate,
                    onEdit = onEdit,
                    onForkMessage = onForkMessage,
                    onForkNode = onForkNode,
                    onDelete = onDelete,
                    onUpdateMessage = onUpdateMessage,
                    onClickSuggestion = onClickSuggestion,
                    onQuote = onQuote,
                    onInsertDraft = onInsertDraft,
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation,
                    animatedVisibilityScope = this@AnimatedContent,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onToggleFavorite = onToggleFavorite,
                    onConversationSystemPromptChange = onConversationSystemPromptChange,
                    onPreviewWorkspaceFile = onPreviewWorkspaceFile,
                    onPreviewWorkspaceRequest = onPreviewWorkspaceRequest,
                    onOpenContextBreakdown = onOpenContextBreakdown,
                    onOpenWorkTask = onOpenWorkTask,
                    onOpenCompanion = onOpenCompanion,
                    acceptsCompanionReport = acceptsCompanionReport,
                    attachedSend = attachedSend,
                    onContinueAttachedSend = onContinueAttachedSend,
                    onCancelAttachedSend = onCancelAttachedSend,
                    onReconnectHistory = onReconnectHistory,
                    workspaceConnectedReply = workspaceConnectedReply,
                    providedVisibleNodes = visibleNodes,
                    chatRows = chatRows,
                    scrollActive = scrollActive && !previewMode,
                    localScrollIntent = localScrollIntent,
                    turnOutcomes = turnOutcomes,
                    activeVisitToken = activeVisitToken,
                    onIntentConsumed = onIntentConsumed,
                    onIntentInvalidated = onIntentInvalidated,
                    findQuery = findQuery,
                    findHits = findHits,
                    findIndex = findIndex.coerceIn(0, (findHits.size - 1).coerceAtLeast(0)),
                    findScrollToken = findScrollToken,
                    findFromSearch = findFromSearch,
                    onFindStep = handleFindStep,
                    onFindClose = handleFindClose,
                )
            }
        }
    }
}

/** 判定某条消息节点当前是否正在生成：严格匹配屏幕上当前分支的 replyMessageId，不误标旧末条。 */
internal fun isMessageNodeLoading(loading: Boolean, replyMessageId: Uuid?, node: MessageNode): Boolean =
    loading && replyMessageId != null && node.currentMessage.id == replyMessageId

/** 一处命中：所在消息的下标，和命中在这条消息文字里的相对位置（0..1，滚动时据此定位；标题里的算 0）。 */
internal data class FindHit(
    val nodeIndex: Int,
    val fraction: Float,
    val inTitle: Boolean = false,
    val partIndex: Int = -1,
    val localOffset: Int = 0,
    val ftsOffset: Int = 0,
)

private data class TextPartSpan(
    val partIndex: Int,
    val toTextStart: Int,
    val toTextEnd: Int,
    val ftsStart: Int,
)

private fun textPartSpans(message: UIMessage): List<TextPartSpan> = buildList {
    var toTextCursor = 0
    var ftsCursor = message.title?.let { it.length + 1 } ?: 0
    message.parts.forEachIndexed { partIndex, part ->
        if (part is UIMessagePart.Text) {
            val len = message.displayTextOf(part).length
            add(TextPartSpan(partIndex, toTextCursor, toTextCursor + len, ftsCursor))
            toTextCursor += len + 1
            ftsCursor += len + 1
        } else {
            toTextCursor += 1
        }
    }
}

private fun messageFtsTextAreaLength(message: UIMessage): Int {
    var total = 0
    var count = 0
    message.title?.let {
        total += it.length
        count++
    }
    for (part in message.parts) {
        if (part is UIMessagePart.Text) {
            if (count > 0) total += 1
            total += message.displayTextOf(part).length
            count++
        }
    }
    return total
}

/** 当前分支每条消息的正文（文字部分）和每轮标题里的全部命中，按顺序。 */
internal fun conversationFindHits(nodes: List<MessageNode>, query: String): List<FindHit> = buildList {
    nodes.forEachIndexed { index, node ->
        val message = node.currentMessage
        val title = message.title
        title?.let { t ->
            findMatches(t, query).forEach { match ->
                add(
                    FindHit(
                        nodeIndex = index,
                        fraction = 0f,
                        inTitle = true,
                        partIndex = -1,
                        localOffset = match.first,
                        ftsOffset = match.first,
                    )
                )
            }
        }
        val text = message.toText()
        val matches = findMatches(text, query)
        if (matches.isNotEmpty()) {
            val partSpans = textPartSpans(message)
            val totalLen = text.length.coerceAtLeast(1)
            matches.forEach { match ->
                val span = partSpans.firstOrNull { match.first in it.toTextStart until it.toTextEnd }
                val localOffset = if (span != null) (match.first - span.toTextStart).coerceAtLeast(0) else match.first
                val ftsOffset = if (span != null) {
                    span.ftsStart + localOffset
                } else {
                    (title?.let { it.length + 1 } ?: 0) + match.first
                }
                add(
                    FindHit(
                        nodeIndex = index,
                        fraction = match.first.toFloat() / totalLen,
                        inTitle = false,
                        partIndex = span?.partIndex ?: -1,
                        localOffset = localOffset,
                        ftsOffset = ftsOffset,
                    )
                )
            }
        }
    }
}

private data class TargetParagraphSpan(
    val startOffset: Int,
    val endOffset: Int,
    val targetOffset: Int,
)

private fun findTargetParagraphSpan(
    partText: String,
    localOffset: Int,
    parsed: MarkdownParseResult,
): TargetParagraphSpan? {
    val targetOffset = if (parsed.preprocessed == partText) {
        localOffset
    } else {
        normalizeLatexDelimiters(
            normalizeMarkdownLineEndings(partText.substring(0, localOffset.coerceIn(0, partText.length))),
            collapseBlockLineBreaks = true,
        ).length
    }
    val node = parsed.astTree.children.firstOrNull { child ->
        child.type == MarkdownElementTypes.PARAGRAPH &&
            targetOffset in child.startOffset until child.endOffset
    } ?: return null
    return TargetParagraphSpan(node.startOffset, node.endOffset, targetOffset)
}

private sealed interface LocateResult {
    data object Aborted : LocateResult
    data object NotMeasured : LocateResult
    data class Found(val offset: Int) : LocateResult
}

private sealed interface LocateProbe {
    data object Pending : LocateProbe
    data object NeedAst : LocateProbe
    data object Aborted : LocateProbe
    data object NotMeasured : LocateProbe
    data class Found(val offset: Int) : LocateProbe
}

private fun isUserScrollInterrupted(
    state: LazyListState,
    anchorIndex: Int,
    anchorOffset: Int,
): Boolean {
    if (state.isScrollInProgress) return true
    val currentIndex = state.firstVisibleItemIndex
    val currentOffset = state.firstVisibleItemScrollOffset
    return currentIndex != anchorIndex ||
        (currentOffset != anchorOffset && (currentOffset > anchorOffset || state.canScrollForward))
}

private fun probeMeasuredHitScrollOffset(
    state: LazyListState,
    reading: ChatReadingPosition,
    nodeId: Uuid,
    messageId: Uuid,
    nodeIndex: Int,
    partIndex: Int,
    partTextHash: Int,
    localOffset: Int,
    query: String,
    anchorIndex: Int,
    anchorOffset: Int,
    astResolved: Boolean,
    targetSpan: TargetParagraphSpan?,
): LocateProbe {
    if (isUserScrollInterrupted(state, anchorIndex, anchorOffset)) return LocateProbe.Aborted
    val info = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == nodeIndex }
        ?: return LocateProbe.Pending
    val row = reading.rows[nodeId]?.takeIf { it.message == messageId }
        ?: return LocateProbe.Pending
    if (row.item?.isAttached != true) return LocateProbe.Pending
    if (partIndex in row.parsing) return LocateProbe.Pending

    val partParagraphs = row.paragraphs.filter { it.part == partIndex && it.sourceHash == partTextHash }
    if (partParagraphs.isEmpty()) return LocateProbe.NotMeasured

    val plain = partParagraphs.firstOrNull { it.start < 0 }
    val paragraph = if (plain != null) {
        plain
    } else {
        if (!astResolved) return LocateProbe.NeedAst
        val span = targetSpan ?: return LocateProbe.NotMeasured
        partParagraphs.firstOrNull { it.start == span.startOffset } ?: return LocateProbe.NotMeasured
    }

    val layout = paragraph.lines
    val top = with(reading) { row.topOf(paragraph) }
    if (layout == null || top == null) return LocateProbe.Pending

    val text = layout.text
    val matches = findMatches(text, query)
    if (matches.isEmpty()) return LocateProbe.NotMeasured
    val chosen = if (plain != null) {
        matches.firstOrNull { localOffset in it } ?: return LocateProbe.NotMeasured
    } else {
        val span = targetSpan ?: return LocateProbe.NotMeasured
        val sourceLen = (span.endOffset - span.startOffset).coerceAtLeast(1)
        val approxInRendered = (((span.targetOffset - span.startOffset).toFloat() / sourceLen) * text.length).roundToInt()
        matches.minBy { kotlin.math.abs(it.first - approxInRendered) }
    }

    val line = layout.getLineForOffset(chosen.first.coerceIn(0, text.length))
    val y = top + layout.getLineTop(line)
    val viewport = (state.layoutInfo.viewportEndOffset - state.layoutInfo.viewportStartOffset).coerceAtLeast(0)
    val target = (y - viewport / 3f).roundToInt().coerceAtLeast(0)
    if (info.size <= 0 || target >= info.size) return LocateProbe.Pending
    return LocateProbe.Found(target)
}

private suspend fun resolveMeasuredHitScrollOffset(
    state: LazyListState,
    reading: ChatReadingPosition?,
    nodeId: Uuid,
    messageId: Uuid,
    nodeIndex: Int,
    partIndex: Int,
    partText: String?,
    localOffset: Int,
    query: String,
    anchorIndex: Int,
    anchorOffset: Int,
): LocateResult {
    if (reading == null || partIndex < 0 || partText == null) return LocateResult.NotMeasured
    val partTextHash = partText.hashCode()
    var astResolved = false
    var targetSpan: TargetParagraphSpan? = null
    return withTimeoutOrNull(600L) {
        while (true) {
            when (
                val probe = probeMeasuredHitScrollOffset(
                    state = state,
                    reading = reading,
                    nodeId = nodeId,
                    messageId = messageId,
                    nodeIndex = nodeIndex,
                    partIndex = partIndex,
                    partTextHash = partTextHash,
                    localOffset = localOffset,
                    query = query,
                    anchorIndex = anchorIndex,
                    anchorOffset = anchorOffset,
                    astResolved = astResolved,
                    targetSpan = targetSpan,
                )
            ) {
                LocateProbe.Aborted -> return@withTimeoutOrNull LocateResult.Aborted
                LocateProbe.NotMeasured -> return@withTimeoutOrNull LocateResult.NotMeasured
                is LocateProbe.Found -> return@withTimeoutOrNull LocateResult.Found(probe.offset)
                LocateProbe.NeedAst -> {
                    val parsed = SettledMarkdownAstCache.get(partText)
                        ?: withContext(Dispatchers.Default) {
                            runCatching { parseMarkdown(partText) }.getOrNull()
                        }
                    targetSpan = parsed?.let { findTargetParagraphSpan(partText, localOffset, it) }
                    astResolved = true
                }
                LocateProbe.Pending -> withFrameNanos { }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        LocateResult.NotMeasured
    } ?: if (isUserScrollInterrupted(state, anchorIndex, anchorOffset)) LocateResult.Aborted else LocateResult.NotMeasured
}

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    assistant: Assistant?,
    state: LazyListState,
    loading: Boolean,
    replyMessageId: Uuid? = null,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onCompressAndRetry: (conversationId: Uuid) -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onForkNode: ((nodeId: Uuid, message: UIMessage, seenPrefixIds: List<Pair<Uuid, Uuid>>) -> Unit)? = null,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode, MessageNode) -> Unit,
    onClickSuggestion: (String) -> Unit,
    onQuote: ((String, UIMessage?) -> Boolean)?,
    onInsertDraft: ((String) -> Boolean)? = null,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onToolApproval: ((target: PendingToolRef, approved: Boolean, reason: String) -> Unit)? = null,
    onToolAnswer: ((target: PendingToolRef, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    onPreviewWorkspaceFile: ((String) -> Unit)? = null,
    onPreviewWorkspaceRequest: ((WorkspacePreviewRequest) -> Unit)? = null,
    onOpenContextBreakdown: ((Uuid) -> Unit)? = null,
    onOpenWorkTask: ((me.rerere.rikkihub.data.board.WorkTask) -> Unit)? = null,
    onOpenCompanion: (() -> Unit)? = null,
    acceptsCompanionReport: ((String) -> Boolean)? = null,
    attachedSend: me.rerere.rikkihub.service.AttachedSendState? = null,
    onContinueAttachedSend: ((me.rerere.rikkihub.service.AttachedSendState) -> Unit)? = null,
    onCancelAttachedSend: ((me.rerere.rikkihub.service.AttachedSendState) -> Unit)? = null,
    onReconnectHistory: (() -> Unit)? = null,
    workspaceConnectedReply: Uuid? = null,
    providedVisibleNodes: List<MessageNode>? = null,
    chatRows: ChatRows? = null,
    scrollActive: Boolean = true,
    localScrollIntent: ChatVM.LocalScrollIntent? = null,
    turnOutcomes: Map<Uuid, TurnOutcome> = emptyMap(),
    activeVisitToken: Long = 0L,
    onIntentConsumed: (ChatVM.LocalScrollIntent, TurnOutcome.Published) -> Unit = { _, _ -> },
    onIntentInvalidated: (ChatVM.LocalScrollIntent) -> Unit = {},
    findQuery: String? = null,
    findHits: List<FindHit> = emptyList(),
    findIndex: Int = 0,
    findScrollToken: Int = 0,
    findFromSearch: Boolean = false,
    onFindStep: (Int) -> Unit = {},
    onFindClose: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val progress = LocalQubaguActions.current?.progress
    // Keep the reader's latest position when the final edit changes the height of the reply.
    val refiningId = progress?.takeIf { it.active }?.messageId
    val reading = LocalChatReadingPosition.current
    val captureProgress by rememberUpdatedState(LocalScrollCaptureInProgress.current)
    LaunchedEffect(captureProgress) {
        if (captureProgress) reading?.releaseBottomPin(suppressCurrentLayout = false)
    }
    val visibleHistory = chatRows?.visibleHistory ?: providedVisibleNodes ?: remember(conversation.messageNodes) {
        conversation.messageNodes.filterNot { it.currentMessage.isNoticeOnly() }
    }
    val activeLiveRow = chatRows?.liveRow?.takeUnless { it.isNotice }
    val displayProjection = chatRows?.displayProjection
    val totalVisibleCount = visibleHistory.size + if (activeLiveRow != null) 1 else 0
    val totalRowCount = displayProjection?.totalRowCount ?: totalVisibleCount
    val structuralVisibleNodes = chatRows?.structuralVisibleNodes ?: visibleHistory
    val visibleIndexByOriginalIndex = chatRows?.visibleIndexByOriginalIndex ?: remember(conversation.messageNodes) {
        buildMap<Int, Int> {
            var visibleIdx = 0
            conversation.messageNodes.forEachIndexed { originalIdx, node ->
                if (!node.currentMessage.isNoticeOnly()) {
                    put(originalIdx, visibleIdx++)
                }
            }
        }
    }
    val hasPendingApproval = chatRows?.hasPendingApproval ?: conversation.hasPendingApproval
    val lastSelectedMessageId = chatRows?.lastSelectedMessageId
        ?: conversation.messageNodes.lastOrNull()?.currentMessage?.id
    val structuralPathIds = chatRows?.structuralPathIds
        ?: remember(conversation.messageNodes) { conversation.messageNodes.map { it.id to it.currentMessage.id } }

    val trackReading = !loading && refiningId == null && findQuery == null
    val nodesProvider by rememberUpdatedState<() -> List<MessageNode>>({
        chatRows?.currentVisibleNodes() ?: visibleHistory
    })
    val density by rememberUpdatedState(LocalDensity.current)
    LaunchedEffect(reading, trackReading, conversation.replyEpoch, totalRowCount, displayProjection != null) {
        if (trackReading) {
            reading?.observe(
                epoch = conversation.replyEpoch,
                density = { density },
                nodes = { nodesProvider() },
                nodeAtRow = if (chatRows != null) ({ idx -> chatRows.nodeAtRowIndex(idx) }) else null,
            )
        } else {
            reading?.cancel()
        }
    }
    DisposableEffect(state, refiningId) {
        onDispose {
            if (refiningId != null && !state.isScrollInProgress && !state.isAtChatBottom()) {
                state.requestScrollToItem(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
            }
        }
    }
    val replyMessageIdState by rememberUpdatedState(replyMessageId)
    val findQueryState by rememberUpdatedState(findQuery)
    val findNodeIds = remember(findHits, structuralPathIds) {
        findHits.mapNotNullTo(HashSet()) { structuralPathIds.getOrNull(it.nodeIndex)?.first }
    }
    val activeFindHit = findHits.getOrNull(findIndex)
    val activeFindNodeId = activeFindHit?.let { structuralPathIds.getOrNull(it.nodeIndex)?.first }
    // 跳到当前命中：先展开收起处/切回原文，再滚到那条消息，优先用 MessageTextLayout 实测段落坐标定位；一次消费完不再抢后续滚动
    LaunchedEffect(conversation.id, state, findScrollToken) {
        if (findScrollToken == 0) return@LaunchedEffect
        val query = findQuery ?: return@LaunchedEffect
        val hit = activeFindHit ?: return@LaunchedEffect
        val allNodes = chatRows?.currentAllNodes() ?: conversation.messageNodes
        val node = allNodes.getOrNull(hit.nodeIndex) ?: return@LaunchedEffect
        val hadOverlay = chatRows?.displayProjection != null
        val targetIndex = if (chatRows != null) {
            chatRows.revealForJump(
                nodeId = node.id,
                messageId = node.currentMessage.id,
                partIndex = hit.partIndex.takeIf { it >= 0 },
                revealAllParts = hit.partIndex < 0,
            ).takeIf { it >= 0 } ?: visibleIndexByOriginalIndex[hit.nodeIndex] ?: return@LaunchedEffect
        } else {
            visibleIndexByOriginalIndex[hit.nodeIndex] ?: return@LaunchedEffect
        }
        reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
        reading?.clearPinPadding()
        if (hadOverlay) withFrameNanos { }
        state.scrollToItem(targetIndex)
        val anchorIndex = state.firstVisibleItemIndex
        val anchorOffset = state.firstVisibleItemScrollOffset
        withFrameNanos { }
        if (hit.inTitle) return@LaunchedEffect

        val partText = (node.currentMessage.parts.getOrNull(hit.partIndex) as? UIMessagePart.Text)
            ?.let { node.currentMessage.displayTextOf(it) }
        when (
            val result = resolveMeasuredHitScrollOffset(
                state = state,
                reading = reading,
                nodeId = node.id,
                messageId = node.currentMessage.id,
                nodeIndex = targetIndex,
                partIndex = hit.partIndex,
                partText = partText,
                localOffset = hit.localOffset,
                query = query,
                anchorIndex = anchorIndex,
                anchorOffset = anchorOffset,
            )
        ) {
            LocateResult.Aborted -> return@LaunchedEffect
            is LocateResult.Found -> {
                if (!state.isScrollInProgress && result.offset > 0) {
                    state.scrollToItem(targetIndex, result.offset)
                }
                return@LaunchedEffect
            }
            LocateResult.NotMeasured -> {
                if (findFromSearch || isUserScrollInterrupted(state, anchorIndex, anchorOffset)) return@LaunchedEffect
            }
        }

        val info = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex } ?: return@LaunchedEffect
        val viewport = state.layoutInfo.viewportEndOffset - state.layoutInfo.viewportStartOffset
        val offset = (hit.fraction * info.size - viewport / 3f).toInt()
        if (offset > 0) state.scrollToItem(targetIndex, offset)
    }
    ChatVolumePaging(state, settings, conversation.id)

    // 聊天选择
    val selectedItems = remember(conversation.id) { mutableStateListOf<Uuid>() }
    var shareAnchor by remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    var selecting by remember(conversation.id) { mutableStateOf(false) }
    var exportMessages by remember(conversation.id) { mutableStateOf(emptyList<UIMessage>()) }
    fun exitSelection() {
        selecting = false
        shareAnchor = null
        selectedItems.clear()
        exportMessages = emptyList()
    }
    BackHandler(enabled = selecting && exportMessages.isEmpty(), onBack = ::exitSelection)

    // 对话大小警告对话框
    val sizeInfo = chatRows?.sizeInfo ?: rememberConversationSizeInfo(conversation)
    var showSizeWarningDialog by rememberSaveable(conversation.id) { mutableStateOf(true) }
    if (sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = { showSizeWarningDialog = false }
        )
    }

    val companion = org.koin.compose.koinInject<me.rerere.rikkihub.data.board.CompanionEngine>()
    val companionActivity by companion.activity.collectAsStateWithLifecycle()
    val reviews by remember(conversation.id) {
        companion.observeReports(conversation.id)
    }.collectAsStateWithLifecycle(emptyList())
    val byReply = remember(reviews) { reviews.groupBy { it.anchor } }
    val configuration = configurationResults(conversation.id)
    val modelsById = remember(settings.providers) {
        buildMap<Uuid, Model> {
            settings.providers.forEach { provider ->
                provider.models.forEach { model ->
                    put(model.id, model)
                }
            }
        }
    }
    val isCliSession = conversation.cliSession != null
    val effectiveWorkspaceIds = remember(conversation.workspaceSelection, conversation.assistantId, settings.assistants) {
        conversation.effectiveWorkspaceIds(settings).map { it.toString() }
    }
    val workspaceId = effectiveWorkspaceIds.firstOrNull()
    val workspaceCwd = conversation.workspaceCwd
    val workspaceCwdScoped = conversation.workspaceCwdScoped
    val conversationIdStr = conversation.id.toString()
    val lastMessageIndex = totalVisibleCount - 1
    val latestOnRegenerate by rememberUpdatedState(onRegenerate)
    val latestOnEdit by rememberUpdatedState(onEdit)
    val latestOnForkMessage by rememberUpdatedState(onForkMessage)
    val latestOnForkNode by rememberUpdatedState(onForkNode)
    val latestOnDelete by rememberUpdatedState(onDelete)
    val latestOnContinueAttachedSend by rememberUpdatedState(onContinueAttachedSend)
    val latestOnCancelAttachedSend by rememberUpdatedState(onCancelAttachedSend)
    val latestOnUpdateMessage by rememberUpdatedState(onUpdateMessage)
    val latestOnToggleFavorite by rememberUpdatedState(onToggleFavorite)
    val latestOnPreviewWorkspaceFile by rememberUpdatedState(onPreviewWorkspaceFile)
    val latestOnPreviewWorkspaceRequest by rememberUpdatedState(onPreviewWorkspaceRequest)
    val latestOnOpenContextBreakdown by rememberUpdatedState(onOpenContextBreakdown)
    val latestStructuralPathIds by rememberUpdatedState(structuralPathIds)

    val scrollMode = settings.displaySetting.resolvedChatScrollMode()
    val scrollActiveState by rememberUpdatedState(scrollActive)
    val loadingState by rememberUpdatedState(loading)
    if (reading != null && scrollActive) {
        ChatMessagePinEffect(
            reading = reading,
            state = state,
            conversation = conversation,
            visibleNodes = structuralVisibleNodes,
            chatRows = chatRows,
            replyPathKey = chatRows?.replyPathKey ?: conversation.replyPathKey,
            selectedBranch = chatRows?.selectedBranch ?: conversation.selectedBranch,
            scrollMode = scrollMode,
            bottomKey = ScrollBottomKey,
            localScrollIntent = localScrollIntent,
            turnOutcomes = turnOutcomes,
            activeVisitToken = activeVisitToken,
            onIntentConsumed = onIntentConsumed,
            onIntentInvalidated = onIntentInvalidated,
        )
    }

    val startShareSelection = remember(conversation.id, reading) {
        { targetNodeId: Uuid ->
            reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = false)
            selecting = true
            selectedItems.clear()
            shareAnchor = targetNodeId
            selectedItems += targetNodeId
            Unit
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        FollowChatTail(
            state = state,
            streaming = loading && progress?.active != true,
            autoScrollStreaming = scrollMode == ChatScrollMode.FOLLOW_REPLY,
            reading = reading,
        ) {
            val reply = replyMessageIdState
            val currentNodes = nodesProvider()
            val streamingHistoricalReply = loadingState &&
                reply != null &&
                currentNodes.lastOrNull()?.currentMessage?.id != reply &&
                currentNodes.any { it.currentMessage.id == reply }
            scrollActiveState &&
                !captureProgress &&
                !selecting &&
                findQueryState == null &&
                reading?.hasPinOrPadding != true &&
                !streamingHistoricalReply
        }

        ChatFontProvider(displaySetting = settings.displaySetting) {
            CompositionLocalProvider(
                LocalTurnSource provides (chatRows?.turnSource ?: LocalTurnSource.current),
            ) {
            LazyColumn(
                state = state,
                contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = AppSpacing.md) + PaddingValues(bottom = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (settings.displaySetting.enableBlurEffect) {
                            Modifier.hazeSource(state = hazeState)
                        } else {
                            Modifier
                        }
                    )
                    .chatViewport(innerPadding),
            ) {
            if (displayProjection == null) {
                itemsIndexed(
                    items = visibleHistory,
                    key = { _, item -> item.id },
                    contentType = { _, _ -> "message" },
                ) { index, node ->
                    ChatListMessageRow(
                        index = index,
                        lastMessageIndex = lastMessageIndex,
                        node = node,
                        conversationId = conversation.id,
                        conversationIdStr = conversationIdStr,
                        conversationGeneration = conversation.generation,
                        assistant = assistant,
                        loading = loading,
                        replyMessageId = replyMessageId,
                        progress = progress,
                        reading = reading,
                        selecting = selecting,
                        selectedItems = selectedItems,
                        modelsById = modelsById,
                        isCliSession = isCliSession,
                        workspaceId = workspaceId,
                        effectiveWorkspaceIds = effectiveWorkspaceIds,
                        workspaceCwd = workspaceCwd,
                        workspaceCwdScoped = workspaceCwdScoped,
                        findQuery = findQuery,
                        findNodeIds = findNodeIds,
                        activeFindNodeId = activeFindNodeId,
                        attachedSend = attachedSend?.takeIf { it.messageId == node.currentMessage.id },
                        workspaceConnectedReply = workspaceConnectedReply,
                        fallbackTurnNodes = if (chatRows != null) emptyList() else conversation.messageNodes,
                        hasPendingApproval = hasPendingApproval,
                        lastSelectedMessageId = lastSelectedMessageId,
                        configuration = configuration,
                        byReply = byReply,
                        companion = companion,
                        companionActivity = companionActivity[conversationIdStr],
                        acceptsCompanionReport = acceptsCompanionReport,
                        onOpenCompanion = onOpenCompanion,
                        onQuote = onQuote,
                        onInsertDraft = onInsertDraft,
                        onTranslate = onTranslate,
                        onClearTranslation = onClearTranslation,
                        onToolApproval = onToolApproval,
                        onToolAnswer = onToolAnswer,
                        onOpenWorkTask = onOpenWorkTask,
                        onReconnectHistory = onReconnectHistory,
                        onStartShare = startShareSelection,
                        latestOnRegenerate = { latestOnRegenerate },
                        latestOnEdit = { latestOnEdit },
                        latestOnForkMessage = { latestOnForkMessage },
                        latestOnForkNode = { latestOnForkNode },
                        latestOnDelete = { latestOnDelete },
                        latestOnUpdateMessage = { latestOnUpdateMessage },
                        latestOnToggleFavorite = { latestOnToggleFavorite },
                        latestOnPreviewWorkspaceFile = { latestOnPreviewWorkspaceFile },
                        latestOnPreviewWorkspaceRequest = { latestOnPreviewWorkspaceRequest },
                        latestOnOpenContextBreakdown = { latestOnOpenContextBreakdown },
                        latestOnContinueAttachedSend = { latestOnContinueAttachedSend },
                        latestOnCancelAttachedSend = { latestOnCancelAttachedSend },
                        latestStructuralPathIds = { latestStructuralPathIds },
                    )
                }
            } else {
                val expandedOrigPartsMap = chatRows.expandedOriginalPartsByMsg
                val expandedCollapsedRunsMap = chatRows.expandedCollapsedRunsByMsg
                val totalVisibleMessages = displayProjection.totalVisibleMessages
                val lastVisibleMsgIndex = totalVisibleMessages - 1
                itemsIndexed(
                    items = displayProjection.historyRows,
                    key = { _, row -> row.key },
                    contentType = { _, row ->
                        when (row) {
                            is ChatDisplayRow.Message -> "message"
                            is ChatDisplayRow.CollapsedGroupHeader -> "context_collapsed_row"
                            is ChatDisplayRow.Note -> "context_note_row"
                        }
                    },
                ) { _, row ->
                    when (row) {
                        is ChatDisplayRow.CollapsedGroupHeader -> {
                            ContextCollapsedMessagesRow(
                                count = row.count,
                                expanded = row.expanded,
                                onToggle = { chatRows.toggleCollapsedGroup(row.anchorNodeId) },
                            )
                        }

                        is ChatDisplayRow.Note -> {
                            ContextAssistantNoteCard(note = row.note)
                        }

                        is ChatDisplayRow.Message -> {
                            val node = row.node
                            val msgId = node.currentMessage.id
                            val marks = row.partMarks
                            val onTogglePart = remember(chatRows, msgId) {
                                { partIdx: Int -> chatRows.toggleOriginalPart(msgId, partIdx) }
                            }
                            val onToggleRun = remember(chatRows, msgId) {
                                { firstPartIdx: Int -> chatRows.toggleCollapsedPartRun(msgId, firstPartIdx) }
                            }
                            ChatListMessageRow(
                                index = row.visibleMessageIndex,
                                lastMessageIndex = lastVisibleMsgIndex,
                                node = node,
                                conversationId = conversation.id,
                                conversationIdStr = conversationIdStr,
                                conversationGeneration = conversation.generation,
                                assistant = assistant,
                                loading = loading,
                                replyMessageId = replyMessageId,
                                progress = progress,
                                reading = reading,
                                selecting = selecting,
                                selectedItems = selectedItems,
                                modelsById = modelsById,
                                isCliSession = isCliSession,
                                workspaceId = workspaceId,
                                effectiveWorkspaceIds = effectiveWorkspaceIds,
                                workspaceCwd = workspaceCwd,
                                workspaceCwdScoped = workspaceCwdScoped,
                                findQuery = findQuery,
                                findNodeIds = findNodeIds,
                                activeFindNodeId = activeFindNodeId,
                                attachedSend = attachedSend?.takeIf { it.messageId == msgId },
                                workspaceConnectedReply = workspaceConnectedReply,
                                fallbackTurnNodes = emptyList(),
                                hasPendingApproval = hasPendingApproval,
                                lastSelectedMessageId = lastSelectedMessageId,
                                configuration = configuration,
                                byReply = byReply,
                                companion = companion,
                                companionActivity = companionActivity[conversationIdStr],
                                acceptsCompanionReport = acceptsCompanionReport,
                                onOpenCompanion = onOpenCompanion,
                                onQuote = onQuote,
                                onInsertDraft = onInsertDraft,
                                onTranslate = onTranslate,
                                onClearTranslation = onClearTranslation,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                onOpenWorkTask = onOpenWorkTask,
                                onReconnectHistory = onReconnectHistory,
                                onStartShare = startShareSelection,
                                latestOnRegenerate = { latestOnRegenerate },
                                latestOnEdit = { latestOnEdit },
                                latestOnForkMessage = { latestOnForkMessage },
                                latestOnForkNode = { latestOnForkNode },
                                latestOnDelete = { latestOnDelete },
                                latestOnUpdateMessage = { latestOnUpdateMessage },
                                latestOnToggleFavorite = { latestOnToggleFavorite },
                                latestOnPreviewWorkspaceFile = { latestOnPreviewWorkspaceFile },
                                latestOnPreviewWorkspaceRequest = { latestOnPreviewWorkspaceRequest },
                                latestOnOpenContextBreakdown = { latestOnOpenContextBreakdown },
                                latestOnContinueAttachedSend = { latestOnContinueAttachedSend },
                                latestOnCancelAttachedSend = { latestOnCancelAttachedSend },
                                latestStructuralPathIds = { latestStructuralPathIds },
                                partMarks = marks,
                                inExpandedCollapsedGroup = row.inExpandedGroup,
                                expandedOriginalParts = if (marks != null) expandedOrigPartsMap[msgId].orEmpty() else emptySet(),
                                onToggleOriginalPart = if (marks != null) onTogglePart else null,
                                expandedCollapsedRuns = if (marks != null) expandedCollapsedRunsMap[msgId].orEmpty() else emptySet(),
                                onToggleCollapsedRun = if (marks != null) onToggleRun else null,
                            )
                        }
                    }
                }
            }

            if (activeLiveRow != null) {
                item(
                    key = activeLiveRow.nodeId,
                    contentType = "message",
                ) {
                    val liveNode = activeLiveRow.state.value
                    ChatListMessageRow(
                        index = visibleHistory.size,
                        lastMessageIndex = lastMessageIndex,
                        node = liveNode,
                        conversationId = conversation.id,
                        conversationIdStr = conversationIdStr,
                        conversationGeneration = conversation.generation,
                        assistant = assistant,
                        loading = loading,
                        replyMessageId = replyMessageId,
                        progress = progress,
                        reading = reading,
                        selecting = selecting,
                        selectedItems = selectedItems,
                        modelsById = modelsById,
                        isCliSession = isCliSession,
                        workspaceId = workspaceId,
                        effectiveWorkspaceIds = effectiveWorkspaceIds,
                        workspaceCwd = workspaceCwd,
                        workspaceCwdScoped = workspaceCwdScoped,
                        findQuery = findQuery,
                        findNodeIds = findNodeIds,
                        activeFindNodeId = activeFindNodeId,
                        attachedSend = attachedSend?.takeIf { it.messageId == liveNode.currentMessage.id },
                        workspaceConnectedReply = workspaceConnectedReply,
                        fallbackTurnNodes = emptyList(),
                        hasPendingApproval = hasPendingApproval,
                        lastSelectedMessageId = lastSelectedMessageId,
                        configuration = configuration,
                        byReply = byReply,
                        companion = companion,
                        companionActivity = companionActivity[conversationIdStr],
                        acceptsCompanionReport = acceptsCompanionReport,
                        onOpenCompanion = onOpenCompanion,
                        onQuote = onQuote,
                        onInsertDraft = onInsertDraft,
                        onTranslate = onTranslate,
                        onClearTranslation = onClearTranslation,
                        onToolApproval = onToolApproval,
                        onToolAnswer = onToolAnswer,
                        onOpenWorkTask = onOpenWorkTask,
                        onReconnectHistory = onReconnectHistory,
                        onStartShare = startShareSelection,
                        latestOnRegenerate = { latestOnRegenerate },
                        latestOnEdit = { latestOnEdit },
                        latestOnForkMessage = { latestOnForkMessage },
                        latestOnForkNode = { latestOnForkNode },
                        latestOnDelete = { latestOnDelete },
                        latestOnUpdateMessage = { latestOnUpdateMessage },
                        latestOnToggleFavorite = { latestOnToggleFavorite },
                        latestOnPreviewWorkspaceFile = { latestOnPreviewWorkspaceFile },
                        latestOnPreviewWorkspaceRequest = { latestOnPreviewWorkspaceRequest },
                        latestOnOpenContextBreakdown = { latestOnOpenContextBreakdown },
                        latestOnContinueAttachedSend = { latestOnContinueAttachedSend },
                        latestOnCancelAttachedSend = { latestOnCancelAttachedSend },
                        latestStructuralPathIds = { latestStructuralPathIds },
                    )
                }
            }

            if (!loading && assistant?.allowConversationSystemPrompt == true && onConversationSystemPromptChange != null) {
                item(key = "ConversationSystemPrompt") {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        ConversationSystemPromptButton(
                            customSystemPrompt = conversation.customSystemPrompt,
                            onSystemPromptChange = onConversationSystemPromptChange,
                        )
                        if (conversation.cliSession != null) {
                            Text(
                                text = stringResource(R.string.cli_system_prompt_restarts_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }

            if (loading) {
                item(LoadingIndicatorKey) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RabbitLoadingIndicator(
                            modifier = Modifier.size(28.dp)
                        )
                        AnimatedVisibility(
                            visible = processingStatus != null,
                        ) {
                            Text(
                                text = processingStatus ?: "",
                                style = MaterialTheme.typography.labelMedium,
                                color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // 为了能正确滚动到这
            item(ScrollBottomKey) {
                Spacer(
                    Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                )
            }
            }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onCompressAndRetry = onCompressAndRetry,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(5f)
            )

            // 完成选择
            AnimatedVisibility(
                visible = selecting && exportMessages.isEmpty(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -(48).dp),
                enter = slideInVertically(
                    initialOffsetY = { it * 2 },
                ),
                exit = slideOutVertically(
                    targetOffsetY = { it * 2 },
                ),
            ) {
                val selectionPaneTitle = stringResource(R.string.chat_page_select_messages_to_export)
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 6.dp,
                    shadowElevation = 4.dp,
                    modifier = Modifier.semantics { paneTitle = selectionPaneTitle },
                ) {
                    val nodes = chatRows?.currentVisibleNodes() ?: visibleHistory
                    val anchor = nodes.indexOfFirst { it.id == shareAnchor }
                    val selected = selectedItems.toHashSet()
                    val messages = nodes.filter { it.id in selected }.map { it.currentMessage }
                    LazyRow(
                        verticalAlignment = Alignment.CenterVertically,
                        contentPadding = PaddingValues(horizontal = 4.dp),
                    ) {
                        item {
                            IconButton(onClick = ::exitSelection, modifier = Modifier.size(36.dp)) {
                                Icon(HugeIcons.Cancel01, stringResource(R.string.cancel))
                            }
                        }
                        item {
                            Text(stringResource(R.string.share_count, messages.size),
                                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(end = 4.dp))
                        }
                        item {
                            ShareAction(R.string.share_through, enabled = anchor >= 0) {
                                selectedItems.clear()
                                nodes.take(anchor + 1).mapTo(selectedItems) { it.id }
                            }
                        }
                        item {
                            ShareAction(R.string.history_page_select_all) {
                                selectedItems.clear()
                                nodes.mapTo(selectedItems) { it.id }
                            }
                        }
                        item {
                            ShareAction(R.string.share_clear, enabled = messages.isNotEmpty()) { selectedItems.clear() }
                        }
                        item {
                            ShareAction(R.string.export_title, enabled = messages.isNotEmpty()) {
                                exportMessages = messages
                            }
                        }
                    }
                }
            }

            // 导出对话框
            ChatExportSheet(
                visible = exportMessages.isNotEmpty(),
                onDismissRequest = { exportMessages = emptyList() },
                onExported = ::exitSelection,
                conversation = if (exportMessages.isNotEmpty()) {
                    chatRows?.currentFullConversation() ?: conversation
                } else conversation,
                selectedMessages = exportMessages
            )

            if (findQuery != null) {
                FindBar(
                    query = findQuery,
                    index = findIndex,
                    total = findHits.size,
                    onStep = onFindStep,
                    onClose = onFindClose,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 8.dp, start = 16.dp, end = 16.dp),
                )
            }

            // 消息快速跳转（独立作用域观察滚动，消除滚动期间 ChatList 重组）
            RecentMessageJumper(
                state = state,
                enabled = settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
            )

            // Suggestion
            if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                ChatSuggestionsRow(
                    conversation = conversation,
                    onClickSuggestion = onClickSuggestion,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}

@Composable
private fun ChatListMessageRow(
    index: Int,
    lastMessageIndex: Int,
    node: MessageNode,
    conversationId: Uuid,
    conversationIdStr: String,
    conversationGeneration: Long,
    assistant: Assistant?,
    loading: Boolean,
    replyMessageId: Uuid?,
    progress: me.rerere.rikkihub.data.ai.qubagu.QubaguProgress?,
    reading: ChatReadingPosition?,
    selecting: Boolean,
    selectedItems: MutableList<Uuid>,
    modelsById: Map<Uuid, Model>,
    isCliSession: Boolean,
    workspaceId: String?,
    effectiveWorkspaceIds: List<String>,
    workspaceCwd: String?,
    workspaceCwdScoped: Boolean,
    findQuery: String?,
    findNodeIds: Set<Uuid>,
    activeFindNodeId: Uuid?,
    attachedSend: me.rerere.rikkihub.service.AttachedSendState?,
    workspaceConnectedReply: Uuid?,
    fallbackTurnNodes: List<MessageNode>,
    hasPendingApproval: Boolean,
    lastSelectedMessageId: Uuid?,
    configuration: Map<String, me.rerere.rikkihub.data.creator.CreatorResult>,
    byReply: Map<String, List<me.rerere.rikkihub.data.board.CompanionReport>>,
    companion: me.rerere.rikkihub.data.board.CompanionEngine,
    companionActivity: me.rerere.rikkihub.data.board.CompanionActivity?,
    acceptsCompanionReport: ((String) -> Boolean)?,
    onOpenCompanion: (() -> Unit)?,
    onQuote: ((String, UIMessage?) -> Boolean)?,
    onInsertDraft: ((String) -> Boolean)?,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    onToolApproval: ((target: PendingToolRef, approved: Boolean, reason: String) -> Unit)?,
    onToolAnswer: ((target: PendingToolRef, answer: String) -> Unit)?,
    onOpenWorkTask: ((me.rerere.rikkihub.data.board.WorkTask) -> Unit)?,
    onReconnectHistory: (() -> Unit)?,
    onStartShare: (Uuid) -> Unit,
    latestOnRegenerate: () -> (UIMessage) -> Unit,
    latestOnEdit: () -> (UIMessage) -> Unit,
    latestOnForkMessage: () -> (UIMessage) -> Unit,
    latestOnForkNode: () -> ((Uuid, UIMessage, List<Pair<Uuid, Uuid>>) -> Unit)?,
    latestOnDelete: () -> (UIMessage) -> Unit,
    latestOnUpdateMessage: () -> (MessageNode, MessageNode) -> Unit,
    latestOnToggleFavorite: () -> ((MessageNode) -> Unit)?,
    latestOnPreviewWorkspaceFile: () -> ((String) -> Unit)?,
    latestOnPreviewWorkspaceRequest: () -> ((WorkspacePreviewRequest) -> Unit)?,
    latestOnOpenContextBreakdown: () -> ((Uuid) -> Unit)?,
    latestOnContinueAttachedSend: () -> ((me.rerere.rikkihub.service.AttachedSendState) -> Unit)?,
    latestOnCancelAttachedSend: () -> ((me.rerere.rikkihub.service.AttachedSendState) -> Unit)?,
    latestStructuralPathIds: () -> List<Pair<Uuid, Uuid>>,
    partMarks: List<me.rerere.rikkihub.data.freehand.ContextDisplay.Part>? = null,
    inExpandedCollapsedGroup: Boolean = false,
    expandedOriginalParts: Set<Int> = emptySet(),
    onToggleOriginalPart: ((Int) -> Unit)? = null,
    expandedCollapsedRuns: Set<Int> = emptySet(),
    onToggleCollapsedRun: ((Int) -> Unit)? = null,
) {
    val nodeId = node.id
    val currentMessage = node.currentMessage
    val selectedId = currentMessage.id
    val latestNode by rememberUpdatedState(node)
    val latestAttachedSend by rememberUpdatedState(attachedSend)
    val nodeLoading = isMessageNodeLoading(loading, replyMessageId, node)
    val layout = if (reading != null && !nodeLoading) {
        val row = remember(nodeId, selectedId) { MessageTextLayout(selectedId) }
        DisposableEffect(reading, nodeId, row) {
            reading.rows[nodeId] = row
            onDispose { reading.rows.remove(nodeId) }
        }
        row
    } else null
    val handleSelectChange = remember(conversationId, nodeId) {
        { _: Any ->
            if (!selectedItems.contains(nodeId)) {
                selectedItems.add(nodeId)
            } else {
                selectedItems.remove(nodeId)
            }
            Unit
        }
    }
    val tablet = LocalTablet.current
    val parts = currentMessage.parts
    val roomy = remember(parts) {
        parts.any { part ->
            part !is UIMessagePart.Text || part.text.contains("```") ||
                part.text.contains("|") || part.text.contains("![")
        }
    }
    val currentWorkspaceImages = LocalWorkspaceImages.current
    val latestTablet by rememberUpdatedState(tablet)
    val latestAssistant by rememberUpdatedState(assistant)
    val onOpenWorkspaceLink = remember(
        currentWorkspaceImages,
        conversationIdStr,
        selectedId,
        workspaceCwd,
        workspaceCwdScoped,
    ) {
        currentWorkspaceImages?.let { wsCtx ->
            { ref: me.rerere.rikkihub.data.workspace.WorkspaceLinkRef ->
                val activeTablet = latestTablet
                val activeAssistant = latestAssistant
                if (activeTablet?.enabled == true && activeAssistant != null) {
                    activeTablet.open(
                        MaterialPage.Preview(
                            chat = conversationIdStr,
                            assistant = activeAssistant.id.toString(),
                            workspace = wsCtx.workspaceId,
                            path = ref.guestPath,
                            cwd = workspaceCwd,
                            scoped = workspaceCwdScoped,
                            message = selectedId.toString(),
                            fallbackPath = ref.fallbackPath,
                            startLine = ref.lines?.first,
                            endLine = ref.lines?.last,
                            fromLink = true,
                        )
                    )
                } else {
                    val reqHandler = latestOnPreviewWorkspaceRequest()
                    if (reqHandler != null) {
                        reqHandler(
                            WorkspacePreviewRequest(
                                path = ref.guestPath,
                                fallbackPath = ref.fallbackPath,
                                startLine = ref.lines?.first,
                                endLine = ref.lines?.last,
                            )
                        )
                    } else {
                        latestOnPreviewWorkspaceFile()?.invoke(ref.guestPath)
                        Unit
                    }
                }
            }
        }
    }
    val nodeUriHandler = rememberSafeUriHandler(
        workspaceContext = currentWorkspaceImages,
        onOpenWorkspaceLink = onOpenWorkspaceLink,
    )
    CompositionLocalProvider(LocalUriHandler provides nodeUriHandler) {
        val homeTwoPane = LocalHomeTwoPaneDetail.current
        val itemModifier = if ((tablet?.permanentList == true || homeTwoPane) && !roomy) Modifier.widthIn(max = 680.dp) else Modifier
        val isLastNode = index == lastMessageIndex
        val isPinAnchor = reading != null && reading.pinAnchorNodeId == nodeId
        val originBorderColor = if (inExpandedCollapsedGroup) {
            LocalReadingColors.current?.ink?.copy(alpha = 0.25f) ?: MaterialTheme.colorScheme.outlineVariant
        } else null
        val outerModifier = itemModifier
            .then(if (originBorderColor != null) Modifier.expandedCollapsedOriginBorder(originBorderColor) else Modifier)
            .then(if (layout != null) Modifier.onPlaced { layout.item = it } else Modifier)
            .then(if (isLastNode && reading != null) Modifier.chatAnchorMinHeight(reading, nodeId) else Modifier)
        Column(outerModifier) {
            Box(
                modifier = if (isPinAnchor) {
                    Modifier.onPlaced {
                        reading.updatePinAnchorMessageHeight(nodeId, selectedId, it.size.height)
                    }
                } else {
                    Modifier
                },
            ) {
                ListSelectableItem(
                    key = nodeId,
                    onSelectChange = handleSelectChange,
                    selectedKeys = selectedItems,
                    enabled = selecting,
                ) {
                    val resolvedModel = remember(currentMessage.modelId, currentMessage.modelSnapshot, modelsById) {
                        currentMessage.displayModelOrNull(modelsById)
                    }
                    val handleItemRegenerate = remember(conversationId, conversationGeneration, nodeId, selectedId) {
                        { latestOnRegenerate()(latestNode.currentMessage) }
                    }
                    val handleItemUpdate = remember(conversationId, conversationGeneration, nodeId, selectedId) {
                        { updated: MessageNode -> latestOnUpdateMessage()(latestNode, updated) }
                    }
                    val handleItemEdit = remember(conversationId, conversationGeneration, nodeId, selectedId) {
                        { latestOnEdit()(latestNode.currentMessage) }
                    }
                    val handleItemFork = remember(conversationId, conversationGeneration, nodeId, selectedId) {
                        {
                            val forkNodeHandler = latestOnForkNode()
                            if (forkNodeHandler != null) {
                                val path = latestStructuralPathIds()
                                val cut = path.indexOfFirst { it.first == nodeId && it.second == selectedId }
                                val prefix = if (cut >= 0) path.subList(0, cut + 1).toList() else emptyList()
                                forkNodeHandler(nodeId, latestNode.currentMessage, prefix)
                            } else {
                                latestOnForkMessage()(latestNode.currentMessage)
                            }
                        }
                    }
                    val handleItemDelete = remember(conversationId, conversationGeneration, nodeId, selectedId) {
                        { latestOnDelete()(latestNode.currentMessage) }
                    }
                    val handleItemShare = remember(conversationId, nodeId, onStartShare) {
                        { onStartShare(nodeId) }
                    }
                    val handleItemToggleFavorite = remember(conversationId, conversationGeneration, nodeId, selectedId) {
                        { latestOnToggleFavorite()?.invoke(latestNode); Unit }
                    }
                    val handleItemPreviewFile = remember(
                        conversationIdStr,
                        conversationGeneration,
                        nodeId,
                        selectedId,
                        workspaceId,
                        workspaceCwd,
                        workspaceCwdScoped,
                        tablet?.enabled,
                        assistant?.id,
                    ) {
                        if (tablet?.enabled == true && workspaceId != null && assistant != null) {
                            { path: String ->
                                tablet.open(
                                    MaterialPage.Preview(
                                        conversationIdStr,
                                        assistant.id.toString(),
                                        workspaceId,
                                        path,
                                        workspaceCwd,
                                        workspaceCwdScoped,
                                        selectedId.toString(),
                                    )
                                )
                            }
                        } else {
                            { path: String ->
                                val reqHandler = latestOnPreviewWorkspaceRequest()
                                if (reqHandler != null) {
                                    reqHandler(WorkspacePreviewRequest(path = path))
                                } else {
                                    latestOnPreviewWorkspaceFile()?.invoke(path)
                                    Unit
                                }
                            }
                        }
                    }
                    val handleItemPreviewRequest = remember(
                        conversationIdStr,
                        conversationGeneration,
                        nodeId,
                        selectedId,
                        workspaceId,
                        effectiveWorkspaceIds,
                        workspaceCwd,
                        workspaceCwdScoped,
                        tablet?.enabled,
                        assistant?.id,
                    ) {
                        if (tablet?.enabled == true && assistant != null) {
                            { req: WorkspacePreviewRequest ->
                                val targetWs = req.workspaceId?.takeIf { it in effectiveWorkspaceIds } ?: workspaceId
                                if (targetWs != null) {
                                    val isPrimaryTarget = targetWs == workspaceId
                                    tablet.open(
                                        MaterialPage.Preview(
                                            conversationIdStr,
                                            assistant.id.toString(),
                                            targetWs,
                                            req.path,
                                            if (isPrimaryTarget) workspaceCwd else null,
                                            isPrimaryTarget && workspaceCwdScoped,
                                            selectedId.toString(),
                                            fallbackPath = req.fallbackPath,
                                            startLine = req.startLine,
                                            endLine = req.endLine,
                                        )
                                    )
                                }
                            }
                        } else {
                            { req: WorkspacePreviewRequest -> latestOnPreviewWorkspaceRequest()?.invoke(req); Unit }
                        }
                    }
                    val hasContextBreakdown = latestOnOpenContextBreakdown() != null
                    val handleItemContextBreakdown = remember(conversationId, nodeId, selectedId, hasContextBreakdown) {
                        if (hasContextBreakdown) ({ latestOnOpenContextBreakdown()?.invoke(selectedId); Unit }) else null
                    }
                    val handleItemContinueAttached = remember(conversationId, nodeId, selectedId, attachedSend != null) {
                        if (attachedSend != null) ({ latestAttachedSend?.let { latestOnContinueAttachedSend()?.invoke(it) }; Unit }) else null
                    }
                    val handleItemCancelAttached = remember(conversationId, nodeId, selectedId, attachedSend != null) {
                        if (attachedSend != null) ({ latestAttachedSend?.let { latestOnCancelAttachedSend()?.invoke(it) }; Unit }) else null
                    }

                    CompositionLocalProvider(
                        LocalMessageTextLayout provides layout,
                        LocalMessageDepthFromEnd provides (lastMessageIndex - index),
                        LocalIsCliSession provides isCliSession,
                        LocalFindHighlight provides findQuery?.takeIf { nodeId in findNodeIds }?.let {
                            FindHighlight(it, current = activeFindNodeId == nodeId)
                        },
                    ) {
                        ChatMessage(
                            conversationId = conversationId,
                            node = node,
                            model = resolvedModel,
                            assistant = assistant,
                            loading = nodeLoading &&
                                !(progress?.active == true && progress.messageId == selectedId && !progress.hasTools),
                            onRegenerate = handleItemRegenerate,
                            onEdit = handleItemEdit,
                            onFork = handleItemFork,
                            onDelete = handleItemDelete,
                            onShare = handleItemShare,
                            onQuote = onQuote,
                            onInsertDraft = onInsertDraft,
                            onEditUserMessage = latestOnEdit(),
                            onOpenWorkTask = onOpenWorkTask,
                            onReconnectHistory = onReconnectHistory,
                            workspaceConnected = workspaceConnectedReply == selectedId,
                            turnNodes = fallbackTurnNodes,
                            onUpdate = handleItemUpdate,
                            isFavorite = node.isFavorite,
                            onToggleFavorite = handleItemToggleFavorite,
                            onTranslate = onTranslate,
                            onClearTranslation = onClearTranslation,
                            onToolApproval = onToolApproval,
                            onToolAnswer = onToolAnswer,
                            onPreviewWorkspaceFile = handleItemPreviewFile,
                            onPreviewWorkspaceRequest = handleItemPreviewRequest,
                            workspaceId = workspaceId,
                            boundWorkspaceIds = effectiveWorkspaceIds,
                            onOpenContextBreakdown = handleItemContextBreakdown,
                            workspaceCwd = workspaceCwd,
                            workspaceCwdScoped = workspaceCwdScoped,
                            isCliSession = isCliSession,
                            lastMessage = isLastNode,
                            attachedSend = attachedSend,
                            onContinueAttachedSend = handleItemContinueAttached,
                            onCancelAttachedSend = handleItemCancelAttached,
                            partMarks = partMarks,
                            expandedOriginalParts = expandedOriginalParts,
                            onToggleOriginalPart = onToggleOriginalPart,
                            expandedCollapsedRuns = expandedCollapsedRuns,
                            onToggleCollapsedRun = onToggleCollapsedRun,
                        )
                    }
                }
            }
            if (!selecting && currentMessage.role == MessageRole.ASSISTANT) {
                if (configuration.isNotEmpty()) {
                    MessageConfiguration(node, configuration) { updated -> latestOnUpdateMessage()(latestNode, updated) }
                }
                CompanionReviews(
                    conversationId = conversationId,
                    hasPendingApproval = hasPendingApproval,
                    lastSelectedMessageId = lastSelectedMessageId,
                    node = node,
                    replyMessageId = replyMessageId,
                    reports = byReply[selectedId.toString()].orEmpty(),
                    loading = loading,
                    acceptsReport = acceptsCompanionReport,
                    onOpen = onOpenCompanion,
                    engine = companion,
                    activity = companionActivity?.takeIf { it.taskId == null }?.takeIf {
                        it.anchor == selectedId.toString() ||
                            it.synchronous && it.ownerReplyId == selectedId.toString() && nodeLoading
                    },
                )
            }
        }
    }
}

private const val PREVIEW_CHARS = 512

/**
 * 提取包含搜索词的文本片段，确保匹配词在开头可见
 */
private fun extractMatchingSnippet(
    text: String,
    query: String
): String {
    if (query.isBlank()) {
        return text.take(PREVIEW_CHARS)
    }

    val matchIndex = text.indexOf(query, ignoreCase = true)
    if (matchIndex == -1) {
        return text.take(PREVIEW_CHARS)
    }

    // 直接从匹配词开始显示，确保匹配词在最前面
    val snippet = text.substring(matchIndex, minOf(matchIndex + PREVIEW_CHARS, text.length))

    // 只在前面有内容时添加省略号
    return if (matchIndex > 0) {
        "...$snippet"
    } else {
        snippet
    }
}

private fun buildHighlightedText(
    text: String,
    query: String,
    highlightColor: Color,
    highlightInk: Color,
): AnnotatedString {
    if (query.isBlank()) {
        return AnnotatedString(text)
    }

    return buildAnnotatedString {
        var startIndex = 0
        var index = text.indexOf(query, startIndex, ignoreCase = true)

        while (index >= 0) {
            // 添加高亮前的文本
            append(text.substring(startIndex, index))

            // 添加高亮文本
            withStyle(
                style = SpanStyle(
                    background = highlightColor,
                    color = highlightInk,
                )
            ) {
                append(text.substring(index, index + query.length))
            }

            startIndex = index + query.length
            index = text.indexOf(query, startIndex, ignoreCase = true)
        }

        // 添加剩余文本
        if (startIndex < text.length) {
            append(text.substring(startIndex))
        }
    }
}

@OptIn(FlowPreview::class)
@Composable
private fun ChatListPreview(
    innerPadding: PaddingValues,
    conversation: Conversation,
    settings: Settings,
    hazeState: HazeState,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onJumpToMessage: (index: Int, query: String) -> Unit
) {
    val previewState = rememberLazyListState()
    ChatVolumePaging(previewState, settings, conversation.id)
    var searchQuery by remember(conversation.id) { mutableStateOf("") }
    val debouncedQuery by produceState(initialValue = "", key1 = conversation.id, key2 = searchQuery) {
        snapshotFlow { searchQuery }
            .debounce(200)
            .collect { value = it }
    }

    val trimmedQuery = debouncedQuery.trim()
    val findHits = remember(conversation.messageNodes, trimmedQuery) {
        if (trimmedQuery.isEmpty()) emptyList()
        else conversationFindHits(conversation.messageNodes, trimmedQuery)
    }

    // 过滤消息，同时保留原始 index 避免后续 O(n) indexOf 查找；
    // 搜索仅以 conversationFindHits 的正文/标题命中为唯一事实来源，不把检查点装饰标题计为正文。
    val filteredMessages = remember(conversation.messageNodes, trimmedQuery, findHits) {
        if (trimmedQuery.isEmpty()) {
            conversation.messageNodes.mapIndexedNotNull { index, node ->
                if (node.currentMessage.isNoticeOnly()) null else index to node
            }
        } else {
            val matchedIndices = findHits.mapTo(HashSet()) { it.nodeIndex }
            conversation.messageNodes.mapIndexedNotNull { index, node ->
                if (index in matchedIndices && !node.currentMessage.isNoticeOnly()) index to node else null
            }
        }
    }

    Column(
        modifier = Modifier
            .chatViewport(innerPadding)
            .fillMaxSize()
            .then(
                if (settings.displaySetting.enableBlurEffect) {
                    Modifier.hazeSource(state = hazeState)
                } else {
                    Modifier
                }
            ),
    ) {
        // 搜索框
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            placeholder = { Text(stringResource(R.string.history_page_search)) },
            leadingIcon = {
                Icon(
                    imageVector = HugeIcons.Search01,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.chat_page_conversation_system_prompt_clear),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = MaterialTheme.shapes.small,
            maxLines = 1,
        )

        if (trimmedQuery.isNotEmpty()) {
            Text(
                text = stringResource(R.string.chat_find_match_count, findHits.size),
                style = MaterialTheme.typography.labelMedium,
                color = LocalReadingColors.current?.ink ?: MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }

        // 消息预览
        LazyColumn(
            state = previewState,
            contentPadding = PaddingValues(horizontal = AppSpacing.sm, vertical = AppSpacing.md) + PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            itemsIndexed(
                items = filteredMessages,
                key = { _, item -> item.second.id },
                contentType = { _, (_, node) ->
                    if (node.currentMessage.isContextCheckpoint) "preview_checkpoint" else "preview_message"
                },
            ) { _, (originalIndex, node) ->
                val message = node.currentMessage
                val paper = LocalReadingColors.current
                if (message.isContextCheckpoint) {
                    val isStale = message.cliHistoryStatus == "stale"
                    val isClear = !isStale && message.isClearContextCheckpoint
                    val checkpointTitleRes = when {
                        isStale -> R.string.chat_preview_context_stale
                        isClear -> R.string.chat_preview_context_cleared
                        else -> R.string.chat_preview_context_compressed
                    }
                    val checkpointIcon = if (isClear) HugeIcons.Clean else HugeIcons.Package01
                    ReadingTheme(paper) {
                        val colors = MaterialTheme.colorScheme
                        val containerColor = when {
                            isStale || isClear -> colors.surfaceContainerHigh
                            paper != null -> colors.surfaceContainerHighest
                            else -> colors.tertiaryContainer.copy(alpha = 0.55f)
                        }
                        val headerColor = if (isStale || isClear) {
                            colors.onSurfaceVariant
                        } else {
                            colors.onSurface
                        }
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = containerColor,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onJumpToMessage(originalIndex, trimmedQuery)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = checkpointIcon,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = headerColor,
                                    )
                                    Text(
                                        text = stringResource(checkpointTitleRes),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = headerColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (!isClear) {
                                    val summaryBody = message.toText().trim()
                                    if (summaryBody.isNotEmpty()) {
                                        val highlightColor = colors.tertiaryContainer
                                        val highlightInk = paper?.selectedInk ?: Color.Black
                                        val highlightedSummary = remember(trimmedQuery, summaryBody, highlightColor, highlightInk) {
                                            val snippet = if (trimmedQuery.isEmpty()) {
                                                summaryBody.take(PREVIEW_CHARS * 2)
                                            } else {
                                                extractMatchingSnippet(text = summaryBody, query = trimmedQuery)
                                            }
                                            buildHighlightedText(
                                                text = snippet,
                                                query = trimmedQuery,
                                                highlightColor = highlightColor,
                                                highlightInk = highlightInk,
                                            )
                                        }
                                        Text(
                                            text = highlightedSummary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    return@itemsIndexed
                }

                val isUser = message.role == me.rerere.ai.core.MessageRole.USER
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (!isUser) Modifier.padding(end = 24.dp) else Modifier
                        ),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    ReadingTheme(paper) {
                        val colors = MaterialTheme.colorScheme
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = when {
                                paper != null -> if (isUser) colors.secondaryContainer else colors.surfaceContainer
                                isUser -> colors.primaryContainer
                                else -> colors.secondaryContainer
                            },
                        ) {
                            Row(
                                modifier = Modifier
                                    .clickable {
                                        onJumpToMessage(originalIndex, trimmedQuery)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val highlightColor = colors.tertiaryContainer
                                val highlightInk = paper?.selectedInk ?: Color.Black
                                val highlightedText = remember(trimmedQuery, message, highlightColor, highlightInk) {
                                    val fullText = message.toText().trim().ifBlank { "[...]" }
                                    val title = message.title
                                    // 有每轮标题就显示标题；只有正文命中时才显示正文里命中的那段
                                    val messageText = if (title != null && (trimmedQuery.isEmpty() ||
                                            title.contains(trimmedQuery, ignoreCase = true) ||
                                            !fullText.contains(trimmedQuery, ignoreCase = true))
                                    ) {
                                        title.take(PREVIEW_CHARS)
                                    } else {
                                        extractMatchingSnippet(text = fullText, query = trimmedQuery)
                                    }
                                    buildHighlightedText(
                                        text = messageText,
                                        query = trimmedQuery,
                                        highlightColor = highlightColor,
                                        highlightInk = highlightInk,
                                    )
                                }
                                Text(
                                    text = highlightedText,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FindBar(
    query: String,
    index: Int,
    total: Int,
    onStep: (Int) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp, end = 4.dp),
        ) {
            Icon(HugeIcons.Search01, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(
                text = query,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .weight(1f, fill = false),
            )
            Text(
                text = if (total == 0) "0/0" else "${index + 1}/$total",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            IconButton(onClick = { onStep(-1) }, enabled = total > 0) {
                Icon(HugeIcons.ArrowUp01, contentDescription = stringResource(R.string.chat_find_previous), modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = { onStep(1) }, enabled = total > 0) {
                Icon(HugeIcons.ArrowDown01, contentDescription = stringResource(R.string.chat_find_next), modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = onClose) {
                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.chat_find_close), modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun ChatSuggestionsRow(
    modifier: Modifier = Modifier,
    conversation: Conversation,
    onClickSuggestion: (String) -> Unit
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(conversation.chatSuggestions) { suggestion ->
            Card(
                onClick = { onClickSuggestion(suggestion) },
                shape = MaterialTheme.shapes.small,
                colors = CardDefaults.cardColors(
                    containerColor = if (LocalAmoledStrong.current) MaterialTheme.colorScheme.surface
                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
            ) {
                Text(
                    text = suggestion,
                    modifier = Modifier.padding(vertical = 5.dp, horizontal = 9.dp),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun BoxScope.RecentMessageJumper(
    state: LazyListState,
    enabled: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
) {
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(state, enabled) {
        if (!enabled) {
            show = false
            return@LaunchedEffect
        }
        var isRecentScroll = false
        snapshotFlow { state.isScrollInProgress }
            .distinctUntilChanged()
            .collectLatest { scrolling ->
                if (scrolling) {
                    isRecentScroll = true
                    show = false
                    delay(1500)
                    isRecentScroll = false
                } else {
                    show = isRecentScroll
                    delay(1500)
                    isRecentScroll = false
                    show = false
                }
            }
    }
    MessageJumper(
        show = enabled && show,
        onLeft = onLeft,
        scope = scope,
        state = state,
    )
}

@Composable
private fun BoxScope.MessageJumper(
    show: Boolean,
    onLeft: Boolean,
    scope: CoroutineScope,
    state: LazyListState
) {
    val reading = LocalChatReadingPosition.current
    AnimatedVisibility(
        visible = show,
        modifier = Modifier.align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd),
        enter = slideInHorizontally(
            initialOffsetX = { if (onLeft) -it * 2 else it * 2 },
        ),
        exit = slideOutHorizontally(
            targetOffsetX = { if (onLeft) -it * 2 else it * 2 },
        )
    ) {
        // AMOLED 强劲模式下按钮不叠色调，纯黑加细描边
        val jumperColor = if (LocalAmoledStrong.current) {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
        } else {
            MaterialTheme.colorScheme.surfaceColorAtElevation(4.dp).copy(alpha = 0.65f)
        }
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                onClick = {
                    reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
                    reading?.clearPinPadding()
                    scope.launch {
                        state.scrollToItem(0)
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = jumperColor,
                border = amoledOutlineBorder()
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUpDouble,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
                    scope.launch {
                        state.animateScrollToItem(
                            (state.firstVisibleItemIndex - 1).fastCoerceAtLeast(
                                0
                            )
                        )
                    }
                },
                shape = CircleShape,
                tonalElevation = 4.dp,
                color = jumperColor,
                border = amoledOutlineBorder()
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowUp01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    reading?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
                    scope.launch {
                        state.animateScrollToItem(state.firstVisibleItemIndex + 1)
                    }
                },
                shape = CircleShape,
                color = jumperColor,
                border = amoledOutlineBorder()
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
            Surface(
                onClick = {
                    val lastIndex = (state.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                    if (reading != null) {
                        val hadPadding = reading.hasPinPadding
                        reading.onUserTakeover?.invoke()
                        reading.releaseActiveMessagePin()
                        reading.clearPinPadding()
                        if (hadPadding) {
                            scope.launch {
                                withFrameNanos {}
                                val target = (state.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                reading.requestScrollToBottom(target)
                            }
                        } else {
                            reading.requestScrollToBottom(lastIndex)
                        }
                    } else {
                        scope.launch {
                            state.scrollToItem(lastIndex)
                        }
                    }
                },
                shape = CircleShape,
                color = jumperColor,
                border = amoledOutlineBorder(),
            ) {
                Icon(
                    imageVector = HugeIcons.ArrowDownDouble,
                    contentDescription = stringResource(R.string.chat_page_scroll_to_bottom),
                    modifier = Modifier
                        .padding(4.dp)
                )
            }
        }
    }
}

@Composable
private fun ShareAction(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        stringResource(label),
        style = MaterialTheme.typography.labelLarge,
        color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 13.dp),
    )
}

internal fun Modifier.chatAnchorMinHeight(reading: ChatReadingPosition, nodeKey: Any): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    reading.updatePinLastNodeRealHeight(nodeKey, placeable.height)
    val height = maxOf(placeable.height, reading.pinLastNodeMinHeight.intValue)
        .coerceIn(constraints.minHeight, constraints.maxHeight)
    layout(placeable.width, height) { placeable.place(0, 0) }
}

internal fun calculatePinLastNodeMinHeight(
    info: LazyListLayoutInfo,
    anchorIndex: Int,
    lastNodeIndex: Int,
    bottomKey: Any,
    anchorOffset: Int,
    canPrePad: Boolean,
    restoreIndex: Int = -1,
    restoreOffset: Int = 0,
    fallbackTailHeight: Int = 0,
): Int? {
    val items = info.visibleItemsInfo
    val viewportHeight = (info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding).coerceAtLeast(0)
    val fromIndex = if (restoreIndex in 0..lastNodeIndex) restoreIndex else anchorIndex
    val effectiveOffset = if (restoreIndex in 0..lastNodeIndex && restoreIndex != anchorIndex) {
        restoreOffset.coerceAtLeast(0)
    } else {
        maxOf(anchorOffset, restoreOffset.coerceAtLeast(0))
    }
    val neededHeight = (viewportHeight + effectiveOffset).coerceAtLeast(0)
    if (items.isEmpty()) return if (canPrePad) neededHeight else null
    if (fromIndex > items.last().index) return if (canPrePad) neededHeight else null
    val fromItem = items.firstOrNull { it.index == fromIndex } ?: return null
    val lastItem = items.firstOrNull { it.index == lastNodeIndex }
    if (lastItem == null) {
        return if (lastNodeIndex > items.last().index) 0 else null
    }
    val bottomItem = items.lastOrNull { it.key == bottomKey }
    val distanceBeforeLast = (lastItem.offset - fromItem.offset).coerceAtLeast(0)
    val tailHeight = if (bottomItem != null) {
        (bottomItem.offset + bottomItem.size - (lastItem.offset + lastItem.size)).coerceAtLeast(0)
    } else {
        fallbackTailHeight.coerceAtLeast(0)
    }
    return (neededHeight - distanceBeforeLast - tailHeight).coerceAtLeast(0)
}

private data class PinAnchorLayoutSnapshot(
    val info: LazyListLayoutInfo,
    val anchorIndex: Int,
    val anchorNodeId: Uuid?,
    val lastNodeIndex: Int,
    val lastNodeId: Uuid?,
    val anchorOffset: Int,
    val restoreIndex: Int,
    val restoreOffset: Int,
    val pinActive: Boolean,
    val pinScrollPending: Boolean,
    val pinRestoringPadding: Boolean,
    val pinHandoverPending: Boolean,
    val pinScrollRequest: Int,
    val isScrolling: Boolean,
    val lastNodeRealHeight: Int,
    val imeShiftPx: Int,
)

private data class PinCorrectionKey(
    val req: Int,
    val anchorIndex: Int,
    val anchorOffset: Int,
    val currentOffset: Int,
    val lastNodeIndex: Int,
    val viewportHeight: Int,
    val lastNodeRealHeight: Int,
)

@Composable
private fun ChatMessagePinEffect(
    reading: ChatReadingPosition,
    state: LazyListState,
    conversation: Conversation,
    visibleNodes: List<MessageNode>,
    chatRows: ChatRows? = null,
    replyPathKey: String,
    selectedBranch: String,
    scrollMode: ChatScrollMode,
    bottomKey: Any,
    localScrollIntent: ChatVM.LocalScrollIntent?,
    turnOutcomes: Map<Uuid, TurnOutcome>,
    activeVisitToken: Long,
    onIntentConsumed: (ChatVM.LocalScrollIntent, TurnOutcome.Published) -> Unit,
    onIntentInvalidated: (ChatVM.LocalScrollIntent) -> Unit,
) {
    val currentNodes by rememberUpdatedState(visibleNodes)
    val currentConversation by rememberUpdatedState(conversation)
    val currentReplyPathKey by rememberUpdatedState(replyPathKey)
    val currentSelectedBranch by rememberUpdatedState(selectedBranch)
    val currentScrollMode by rememberUpdatedState(scrollMode)
    val currentIntent by rememberUpdatedState(localScrollIntent)
    val currentOutcomes by rememberUpdatedState(turnOutcomes)
    val currentVisitToken by rememberUpdatedState(activeVisitToken)
    val latestOnIntentConsumed by rememberUpdatedState(onIntentConsumed)
    val latestOnIntentInvalidated by rememberUpdatedState(onIntentInvalidated)
    val density = LocalDensity.current
    val peekPx = with(density) { AnchorPeekHeight.roundToPx() }
    val defaultTailPx = with(density) { 17.dp.roundToPx() }
    val currentPeekPx by rememberUpdatedState(peekPx)
    fun anchorOffset(): Int = (reading.pinAnchorMessageHeight - currentPeekPx).coerceAtLeast(0)

    val anchorIndex by remember(reading, chatRows) {
        derivedStateOf {
            reading.pinAnchorNodeId?.let { id ->
                chatRows?.rowIndexOfNode(id) ?: currentNodes.indexOfFirst { it.id == id }
            } ?: -1
        }
    }
    val lastNodeIndex by remember(reading, chatRows) {
        derivedStateOf { chatRows?.lastMessageRowIndex() ?: currentNodes.lastIndex }
    }

    // 换档本身不滚；撤销旧档尚未执行的目标，切离置顶模式时停止主动纠偏，补白按安全规则自然回收
    var previousScrollMode by remember(reading) { mutableStateOf(scrollMode) }
    LaunchedEffect(reading, scrollMode) {
        if (scrollMode != previousScrollMode) {
            previousScrollMode = scrollMode
            currentIntent?.let { latestOnIntentInvalidated(it) }
        }
        if (scrollMode != ChatScrollMode.PIN_MESSAGE && reading.hasActiveMessagePin) {
            reading.releaseActiveMessagePin()
        }
    }

    // 单一匹配协程：仅按服务已确证的 TurnOutcome 与当前可见选中树关联，避免每 token 重启
    LaunchedEffect(reading, state) {
        snapshotFlow {
            val intent = currentIntent
            val outcomes = currentOutcomes
            val conv = currentConversation
            val nodes = currentNodes
            val mode = currentScrollMode
            val visit = currentVisitToken
            val outcome = intent?.let { outcomes[it.operationId] }
            arrayOf<Any?>(intent, outcome, conv.id, conv.assistantId, conv.generation, currentReplyPathKey, currentSelectedBranch, nodes, mode, visit)
        }.collect {
            val intent = currentIntent ?: return@collect
            val visit = currentVisitToken
            val conv = currentConversation
            if (visit == 0L || intent.visitToken != visit ||
                intent.conversationId != conv.id ||
                intent.assistantId != conv.assistantId ||
                intent.generation != conv.generation
            ) {
                latestOnIntentInvalidated(intent)
                return@collect
            }
            val outcome = currentOutcomes[intent.operationId]
            if (outcome is TurnOutcome.Ended) {
                latestOnIntentInvalidated(intent)
                return@collect
            }
            val nodes = currentNodes
            val mode = currentScrollMode
            when (intent) {
                is ChatVM.LocalScrollIntent.Send -> {
                    if (!intent.admitted) return@collect
                    val published = outcome as? TurnOutcome.Published ?: return@collect
                    if (published.kind != TurnOutcomeKind.SEND) return@collect
                    if (published.assistantId != intent.assistantId || published.generation != intent.generation) {
                        latestOnIntentInvalidated(intent)
                        return@collect
                    }
                    if (intent.expectedQueueRunId != null && published.queueRunId != null &&
                        intent.expectedQueueRunId != published.queueRunId
                    ) {
                        latestOnIntentInvalidated(intent)
                        return@collect
                    }
                    if (intent.expectedMessageId != null && published.userMessageId != intent.expectedMessageId) {
                        latestOnIntentInvalidated(intent)
                        return@collect
                    }
                    if (currentReplyPathKey != intent.replyPathKey && currentSelectedBranch != intent.selectedBranch) {
                        latestOnIntentInvalidated(intent)
                        return@collect
                    }
                    val targetNode = nodes.firstOrNull {
                        it.id == published.userNodeId && it.currentMessage.id == published.userMessageId
                    } ?: return@collect
                    latestOnIntentConsumed(intent, published)
                    if (mode == ChatScrollMode.PIN_MESSAGE && targetNode.isAnchorableUserNode()) {
                        reading.activatePinAnchor(targetNode.id, targetNode.currentMessage.id)
                    } else {
                        val totalRows = chatRows?.totalRowCount() ?: nodes.size
                        reading.requestScrollToBottom(
                            totalRows + 5,
                            minItems = totalRows + 1,
                        )
                    }
                }

                is ChatVM.LocalScrollIntent.Regenerate -> {
                    val published = outcome as? TurnOutcome.Published ?: return@collect
                    if (published.kind != TurnOutcomeKind.REGENERATE) return@collect
                    if (published.assistantId != intent.assistantId || published.generation != intent.generation) {
                        latestOnIntentInvalidated(intent)
                        return@collect
                    }
                    if (published.userNodeId != intent.userNodeId) {
                        latestOnIntentInvalidated(intent)
                        return@collect
                    }
                    if (!intent.allowUserReplacement && published.userMessageId != intent.originalUserMessageId) {
                        latestOnIntentInvalidated(intent)
                        return@collect
                    }
                    val answerId = published.answerMessageId ?: return@collect
                    val targetUserNode = nodes.firstOrNull {
                        it.id == published.userNodeId &&
                            it.currentMessage.id == published.userMessageId &&
                            it.isAnchorableUserNode()
                    } ?: return@collect
                    val hasSelectedAnswer = nodes.any { it.currentMessage.id == answerId }
                    if (!hasSelectedAnswer) return@collect
                    latestOnIntentConsumed(intent, published)
                    if (mode == ChatScrollMode.PIN_MESSAGE) {
                        reading.activatePinAnchor(
                            targetUserNode.id,
                            targetUserNode.currentMessage.id,
                            operationId = intent.operationId,
                        )
                    } else if (mode == ChatScrollMode.FOLLOW_REPLY && intent.isTailTurnAtInitiation) {
                        val totalRows = chatRows?.totalRowCount() ?: nodes.size
                        reading.requestScrollToBottom(
                            totalRows + 5,
                            minItems = totalRows + 1,
                        )
                    }
                }
            }
        }
    }

    // 置顶滚动执行：离屏目标先滚入测量，确认目标 key 与实测高度、误差 <= 1px 后才消费完成
    LaunchedEffect(reading, reading.pinScrollRequest) {
        val req = reading.pinScrollRequest
        if (req == 0) return@LaunchedEffect
        var completed = false
        try {
            withFrameNanos {}
            if (!reading.pinScrollPending || reading.pinScrollRequest != req) return@LaunchedEffect
            val targetNodeId = reading.pinAnchorNodeId ?: return@LaunchedEffect
            reading.beginProgrammaticScroll()
            try {
                for (attempt in 0 until 8) {
                    if (!reading.pinScrollPending || reading.pinScrollRequest != req) return@LaunchedEffect
                    val idx = chatRows?.rowIndexOfNode(targetNodeId) ?: currentNodes.indexOfFirst { it.id == targetNodeId }
                    if (idx < 0) return@LaunchedEffect
                    val targetOffset = anchorOffset()
                    val info = state.layoutInfo
                    val anchorItem = info.visibleItemsInfo.firstOrNull { it.key == targetNodeId }
                    if (anchorItem == null) {
                        state.scrollToItem(idx, targetOffset)
                        withFrameNanos {}
                        continue
                    }
                    val error = abs(anchorItem.offset + targetOffset)
                    if (error <= 1 && reading.pinAnchorMessageHeight > 0 && attempt > 0) {
                        completed = true
                        break
                    }
                    if (attempt == 0) {
                        state.animateScrollToItem(idx, targetOffset)
                    } else {
                        state.scrollToItem(idx, targetOffset)
                    }
                    withFrameNanos {}
                    val afterItem = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == targetNodeId }
                    val afterOffset = anchorOffset()
                    if (afterItem != null && abs(afterItem.offset + afterOffset) <= 1 && reading.pinAnchorMessageHeight > 0) {
                        completed = true
                        break
                    }
                }
                val finalItem = state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == targetNodeId }
                completed = completed || (
                    reading.pinScrollPending &&
                        reading.pinScrollRequest == req &&
                        finalItem != null &&
                        abs(finalItem.offset + anchorOffset()) <= 1
                    )
            } finally {
                reading.endProgrammaticScroll()
            }
        } finally {
            if (reading.pinScrollRequest == req) {
                reading.markPinScrollSettled(active = completed)
            }
        }
    }

    // 非底冷恢复 / 平板恢复：先套补白并等实测完成再恢复原偏移，不重新钉顶也不重放发送
    LaunchedEffect(reading, reading.pendingPaddingRestore) {
        val restore = reading.pendingPaddingRestore ?: return@LaunchedEffect
        try {
            withFrameNanos {}
            withFrameNanos {}
            if (reading.pendingPaddingRestore?.token != restore.token) return@LaunchedEffect
            reading.beginProgrammaticScroll()
            try {
                for (attempt in 0 until 4) {
                    if (reading.pendingPaddingRestore?.token != restore.token) return@LaunchedEffect
                    state.scrollToItem(restore.index, restore.offset)
                    withFrameNanos {}
                    val first = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == restore.index }
                    if (first != null && abs(first.offset + restore.offset) <= 1) {
                        break
                    }
                }
            } finally {
                reading.endProgrammaticScroll()
            }
        } finally {
            reading.finishPaddingRestore(restore.token)
        }
    }

    // 动态计算末项最小高度、维持置顶纠偏（不要求底标可见），并按真实内容底端安全释放残留补白
    LaunchedEffect(reading, state) {
        var lastCorrection: PinCorrectionKey? = null
        var measuredTailHeight = defaultTailPx
        snapshotFlow {
            val nodes = currentNodes
            val lastIdx = chatRows?.lastMessageRowIndex() ?: nodes.lastIndex
            val lastId = chatRows?.nodeAtRowIndex(lastIdx)?.id ?: nodes.getOrNull(lastIdx)?.id
            PinAnchorLayoutSnapshot(
                info = state.layoutInfo,
                anchorIndex = anchorIndex,
                anchorNodeId = reading.pinAnchorNodeId,
                lastNodeIndex = lastIdx,
                lastNodeId = lastId,
                anchorOffset = anchorOffset(),
                restoreIndex = reading.pendingPaddingRestore?.index ?: -1,
                restoreOffset = reading.pendingPaddingRestore?.offset ?: 0,
                pinActive = reading.pinActive,
                pinScrollPending = reading.pinScrollPending,
                pinRestoringPadding = reading.pinRestoringPadding,
                pinHandoverPending = reading.pinHandoverPending,
                pinScrollRequest = reading.pinScrollRequest,
                isScrolling = state.isScrollInProgress,
                lastNodeRealHeight = reading.pinLastNodeRealHeight,
                imeShiftPx = reading.pinImeShiftPx,
            )
        }.collect { snap ->
            if (snap.anchorNodeId == null) {
                if (reading.pinLastNodeMinHeight.intValue != 0) reading.pinLastNodeMinHeight.intValue = 0
                lastCorrection = null
                return@collect
            }
            val nodes = currentNodes
            val anchorNode = chatRows?.nodeAtRowIndex(snap.anchorIndex) ?: nodes.getOrNull(snap.anchorIndex)
            val versionMismatch = anchorNode == null ||
                anchorNode.id != snap.anchorNodeId ||
                (reading.pinAnchorMessageId != null && anchorNode.currentMessage.id != reading.pinAnchorMessageId)
            if (versionMismatch || snap.lastNodeIndex < snap.anchorIndex) {
                reading.releaseActiveMessagePin()
                reading.clearPinPadding()
                lastCorrection = null
                return@collect
            }
            val visibleItems = snap.info.visibleItemsInfo
            val lastItem = visibleItems.firstOrNull { it.index == snap.lastNodeIndex }
            val bottomItem = visibleItems.lastOrNull { it.key == bottomKey }
            if (lastItem != null && bottomItem != null) {
                val tail = (bottomItem.offset + bottomItem.size - (lastItem.offset + lastItem.size)).coerceAtLeast(0)
                if (tail > 0) measuredTailHeight = tail
            }
            val holding = snap.pinActive || snap.pinScrollPending || snap.pinRestoringPadding || snap.pinHandoverPending
            val calculated = calculatePinLastNodeMinHeight(
                info = snap.info,
                anchorIndex = snap.anchorIndex,
                lastNodeIndex = snap.lastNodeIndex,
                bottomKey = bottomKey,
                anchorOffset = snap.anchorOffset,
                canPrePad = holding,
                restoreIndex = if (snap.pinRestoringPadding) snap.restoreIndex else -1,
                restoreOffset = if (snap.pinRestoringPadding) snap.restoreOffset else 0,
                fallbackTailHeight = measuredTailHeight,
            )
            if (!holding) {
                if (visibleItems.isEmpty()) return@collect
                val realHeight = if (reading.pinLastNodeRealKey == snap.lastNodeId) snap.lastNodeRealHeight else 0
                val realBottomPastViewport = (lastItem == null && snap.lastNodeIndex > visibleItems.last().index) ||
                    (lastItem != null && realHeight > 0 &&
                        lastItem.offset + realHeight > snap.info.viewportEndOffset)
                if (calculated == 0 || realBottomPastViewport) {
                    reading.clearPinPadding()
                    lastCorrection = null
                    return@collect
                }
                if (calculated != null) {
                    reading.pinLastNodeMinHeight.intValue = calculated
                }
                lastCorrection = null
                return@collect
            }
            if (calculated != null) {
                reading.pinLastNodeMinHeight.intValue = calculated
            }
            if (snap.pinActive && !snap.pinScrollPending && !snap.isScrolling && snap.imeShiftPx == 0) {
                val anchorItem = visibleItems.firstOrNull { it.key == snap.anchorNodeId }
                if (anchorItem != null && abs(anchorItem.offset + snap.anchorOffset) > 1) {
                    val key = PinCorrectionKey(
                        req = snap.pinScrollRequest,
                        anchorIndex = snap.anchorIndex,
                        anchorOffset = snap.anchorOffset,
                        currentOffset = anchorItem.offset,
                        lastNodeIndex = snap.lastNodeIndex,
                        viewportHeight = snap.info.viewportSize.height,
                        lastNodeRealHeight = snap.lastNodeRealHeight,
                    )
                    if (lastCorrection != key) {
                        lastCorrection = key
                        state.requestScrollToItem(snap.anchorIndex, snap.anchorOffset)
                    }
                } else {
                    lastCorrection = null
                }
            }
        }
    }
}
