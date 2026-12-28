package me.rerere.rikkihub.ui.pages.chat


import me.rerere.rikkihub.ui.components.message.LocalQubaguActions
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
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
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.displayTextOf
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
import me.rerere.rikkihub.ui.components.message.MessageConfiguration
import me.rerere.rikkihub.ui.components.message.WorkspacePreviewRequest
import me.rerere.rikkihub.ui.components.message.configurationResults
import me.rerere.rikkihub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkihub.ui.components.ui.ListSelectableItem
import me.rerere.rikkihub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkihub.ui.theme.ChatFontProvider
import me.rerere.rikkihub.utils.plus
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

internal class ChatReadingPosition(
    private val state: LazyListState,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    internal fun nowMs(): Long = clockMs()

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

    fun requestScrollToBottom(targetIndex: Int, minItems: Int = 0) {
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
            releaseBottomPin(suppressCurrentLayout = false)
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
        // A temporary Markdown layout can clamp the restored offset before the real paragraph is measured.
        if (target === pending && position.atBottom && position.offset <= target.offset) return saved
        return if (!position.atBottom && position.offset == target.offset) saved else position
    }

    suspend fun observe(epoch: Long, density: () -> Density, nodes: () -> List<MessageNode>) {
        val current = epoch to nodes().size
        if (timeline != null && timeline != current) cancel()
        timeline = current
        snapshotFlow {
            if (state.isScrollInProgress) null else {
                val row = nodes().getOrNull(state.firstVisibleItemIndex)?.id?.let { rows[it] }
                Triple(state.layoutInfo, row?.revision, pending)
            }
        }.collect { frame ->
            if (frame == null || state.isScrollInProgress) cancel() else update(nodes(), density())
        }
    }

    private fun update(nodes: List<MessageNode>, density: Density) {
        val info = state.layoutInfo
        val index = state.firstVisibleItemIndex
        val offset = state.firstVisibleItemScrollOffset
        val first = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return
        // requestScrollToItem updates the requested offset before the corresponding measure pass.
        if (first.offset != -offset) return
        val width = info.viewportSize.width
        val previous = pending ?: last
        if (previous != null && restoreAfterReflow(previous, nodes, density, first)) return
        cancel()
        if (settlingToBottom || state.isAtChatBottom()) return
        val node = nodes.getOrNull(index) ?: return
        val row = rows[node.id] ?: return
        if (node.id != first.key || node.currentMessage.id != row.message) return
        val visibleTop = info.viewportStartOffset - first.offset
        for (paragraph in row.paragraphs) {
            val layout = paragraph.result ?: continue
            val top = row.topOf(paragraph) ?: continue
            val y = visibleTop - top
            if (y < 0f || y >= layout.size.height) continue
            val line = layout.getLineForVerticalPosition(y)
            val start = layout.getLineStart(line)
            val input = layout.layoutInput
            if (start >= input.text.length) continue
            val lineTop = layout.getLineTop(line)
            val fraction = (y - lineTop) / (layout.getLineBottom(line) - lineTop).coerceAtLeast(1f)
            val text = ChatDraft.TextAnchor(
                paragraph.part, paragraph.start, paragraph.sourceHash, input.text.text.hashCode(), input.text.length,
                start, fraction.coerceIn(0f, 1f), width, input.constraints.maxWidth, layout.size.height,
                input.density.fontScale, input.density.density,
            )
            last = Target(index, ChatDraft.Position(node.id, row.message, offset, false, text))
            break
        }
    }

    // Return true while waiting for a real paragraph or for the requested list measurement.
    private fun restoreAfterReflow(
        previous: Target,
        nodes: List<MessageNode>,
        density: Density,
        first: LazyListItemInfo,
    ): Boolean {
        val saved = previous.position
        val anchor = saved.text ?: return false
        val node = nodes.getOrNull(previous.index) ?: return false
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
        val layout = paragraph?.result
        val top = paragraph?.let { row.topOf(it) }
        if (anchor.part in row.parsing || paragraph != null && (layout == null || top == null)) {
            pending = previous
            return true
        }

        val input = layout?.layoutInput
        val target = if (layout != null && input != null && top != null &&
            input.text.length == anchor.length && input.text.text.hashCode() == anchor.textHash &&
            anchor.lineStart in 0 until anchor.length &&
            (resized || anchor.width != input.constraints.maxWidth || anchor.height != layout.size.height)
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
                reading?.releaseBottomPin(suppressCurrentLayout = false)
                reading?.cancel()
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

    // 触摸拖拽在首帧即释放贴底与落稳（仅订阅 LazyListState.interactionSource，不碰 PointerEventPass）
    LaunchedEffect(state, reading) {
        userDragging = false
        state.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    userDragging = true
                    reading?.releaseBottomPin(suppressCurrentLayout = false)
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
                prevReleaseToken = snap.releaseToken
                if (!imeAdjusting) {
                    pinned = false
                    pendingRemountCatchUp = false
                    lastRequestedLayout = null
                    suppressedAtBottomLayout = null
                    r?.releaseBottomPin(suppressCurrentLayout = false)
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

            val viewportFollowActive = viewportResized && (!loading || streamFollow)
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
                val allowRepin = suppressedAtBottomLayout == null
                pinned = (snap.atBottom && allowRepin) || effectiveSettling
                r?.syncPinned(pinned)
                if (effectiveSettling && snap.hasItems && snap.totalItems >= snap.settleMinItems &&
                    !snap.canScrollForward && loading && !streamFollow
                ) {
                    r?.finishBottomSettle()
                }
            }
        }
    }
}

@Composable
fun ChatList(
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
) {
    // 消息里写成工作区路径的图片（/workspace/out.png）要到这个会话的工作区里去读
    val workspaceId = assistant?.workspaceId?.toString()
    val workspaceImages = remember(workspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped) {
        workspaceImageContext(workspaceId, conversation.workspaceCwd, conversation.workspaceCwdScoped)
    }
    // 会话内查找：从预览列表点开一个命中后进入，正文里标出命中，顶部一条查找栏可以上一个 / 下一个
    val reading = LocalChatReadingPosition.current
    var findQuery by remember(conversation.id) { mutableStateOf<String?>(null) }
    var findIndex by remember(conversation.id) { mutableIntStateOf(0) }
    var findScrollToken by remember(conversation.id) { mutableIntStateOf(0) }
    var findFromSearch by remember(conversation.id) { mutableStateOf(false) }
    val findHits = if (findQuery == null) {
        emptyList()
    } else {
        remember(conversation.messageNodes, findQuery) {
            conversationFindHits(conversation.messageNodes, findQuery!!)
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
        val nodes = conversation.messageNodes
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
                ChatListPreview(
                    innerPadding = innerPadding,
                    conversation = conversation,
                    settings = settings,
                    hazeState = hazeState,
                    onJumpToMessage = { index, query ->
                        if (query.isBlank()) {
                            findQuery = null
                            findFromSearch = false
                        } else {
                            findQuery = query
                            findFromSearch = false
                            findIndex = conversationFindHits(conversation.messageNodes, query)
                                .indexOfFirst { it.nodeIndex == index }.coerceAtLeast(0)
                            findScrollToken++
                        }
                        onJumpToMessage(index)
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

    val layout = paragraph.result
    val top = with(reading) { row.topOf(paragraph) }
    if (layout == null || top == null) return LocateProbe.Pending

    val text = layout.layoutInput.text.text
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
    val trackReading = !loading && refiningId == null && findQuery == null
    val nodes by rememberUpdatedState(conversation.messageNodes)
    val density by rememberUpdatedState(LocalDensity.current)
    LaunchedEffect(reading, trackReading, conversation.replyEpoch, conversation.messageNodes.size) {
        if (trackReading) reading?.observe(conversation.replyEpoch, { density }) { nodes } else reading?.cancel()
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
    val findNodes = remember(findHits) { findHits.mapTo(HashSet()) { it.nodeIndex } }
    val activeFindHit = findHits.getOrNull(findIndex)
    // 跳到当前命中：先滚到那条消息，优先用 MessageTextLayout 实测段落坐标定位；一次消费完不再抢后续滚动
    LaunchedEffect(conversation.id, state, findScrollToken) {
        if (findScrollToken == 0) return@LaunchedEffect
        val query = findQuery ?: return@LaunchedEffect
        val hit = activeFindHit ?: return@LaunchedEffect
        val node = conversation.messageNodes.getOrNull(hit.nodeIndex) ?: return@LaunchedEffect
        reading?.releaseBottomPin(suppressCurrentLayout = true)
        reading?.cancel()
        state.scrollToItem(hit.nodeIndex)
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
                nodeIndex = hit.nodeIndex,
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
                    state.scrollToItem(hit.nodeIndex, result.offset)
                }
                return@LaunchedEffect
            }
            LocateResult.NotMeasured -> {
                if (findFromSearch || isUserScrollInterrupted(state, anchorIndex, anchorOffset)) return@LaunchedEffect
            }
        }

        val info = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == hit.nodeIndex } ?: return@LaunchedEffect
        val viewport = state.layoutInfo.viewportEndOffset - state.layoutInfo.viewportStartOffset
        val offset = (hit.fraction * info.size - viewport / 3f).toInt()
        if (offset > 0) state.scrollToItem(hit.nodeIndex, offset)
    }
    var isRecentScroll by remember { mutableStateOf(false) }
    val conversationUpdated by rememberUpdatedState(conversation)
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
    val sizeInfo = rememberConversationSizeInfo(conversation)
    var showSizeWarningDialog by rememberSaveable(conversation.id) { mutableStateOf(true) }
    if (sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = { showSizeWarningDialog = false }
        )
    }

    val navController = me.rerere.rikkihub.ui.context.LocalNavController.current
    val companion = org.koin.compose.koinInject<me.rerere.rikkihub.data.board.CompanionEngine>()
    val companionActivity by companion.activity.collectAsStateWithLifecycle()
    val reviews by remember(conversation.id) {
        companion.observeReports(conversation.id)
    }.collectAsStateWithLifecycle(emptyList())
    val byReply = remember(reviews) { reviews.groupBy { it.anchor } }
    val configuration = configurationResults(conversation.id)
    val turnScope = androidx.compose.runtime.rememberCoroutineScope()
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
    val workspaceCwd = conversation.workspaceCwd
    val workspaceCwdScoped = conversation.workspaceCwdScoped
    val conversationIdStr = conversation.id.toString()
    val lastMessageIndex = conversation.messageNodes.lastIndex
    val latestOnRegenerate by rememberUpdatedState(onRegenerate)
    val latestOnEdit by rememberUpdatedState(onEdit)
    val latestOnDelete by rememberUpdatedState(onDelete)
    val latestOnContinueAttachedSend by rememberUpdatedState(onContinueAttachedSend)
    val latestOnCancelAttachedSend by rememberUpdatedState(onCancelAttachedSend)
    val latestOnUpdateMessage by rememberUpdatedState(onUpdateMessage)
    val latestOnToggleFavorite by rememberUpdatedState(onToggleFavorite)

    Box(
        modifier = Modifier
            .fillMaxSize(),
    ) {
        FollowChatTail(
            state = state,
            streaming = loading && progress?.active != true,
            autoScrollStreaming = settings.displaySetting.enableAutoScroll,
            reading = reading,
        ) {
            val reply = replyMessageIdState
            !captureProgress &&
                !selecting &&
                findQueryState == null &&
                (reply == null || conversationUpdated.messageNodes.lastOrNull()?.currentMessage?.id == reply)
        }

        // 判断最近是否滚动
        LaunchedEffect(state.isScrollInProgress) {
            if (state.isScrollInProgress) {
                isRecentScroll = true
                delay(1500)
                isRecentScroll = false
            } else {
                delay(1500)
                isRecentScroll = false
            }
        }

        ChatFontProvider(displaySetting = settings.displaySetting) {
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
            itemsIndexed(
                items = conversation.messageNodes,
                key = { _, item -> item.id },
                contentType = { _, _ -> "message" },
            ) { index, node ->
                val nodeId = node.id
                val layout = if (reading != null && !isMessageNodeLoading(loading, replyMessageId, node)) {
                    val row = remember(nodeId, node.currentMessage.id) { MessageTextLayout(node.currentMessage.id) }
                    DisposableEffect(reading, nodeId, row) {
                        reading.rows[nodeId] = row
                        onDispose { reading.rows.remove(nodeId) }
                    }
                    row
                } else null
                val handleSelectChange = remember(conversation.id, nodeId) {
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
                val parts = node.currentMessage.parts
                val roomy = remember(parts) {
                    parts.any { part ->
                        part !is me.rerere.ai.ui.UIMessagePart.Text || part.text.contains("```") ||
                            part.text.contains("|") || part.text.contains("![")
                    }
                }
                val currentWorkspaceImages = LocalWorkspaceImages.current
                val nodeUriHandler = rememberSafeUriHandler(
                    workspaceContext = currentWorkspaceImages,
                    onOpenWorkspaceLink = currentWorkspaceImages?.let {
                        { ref ->
                            if (tablet?.enabled == true && assistant?.workspaceId != null) {
                                tablet.open(
                                    MaterialPage.Preview(
                                        chat = conversation.id.toString(),
                                        assistant = assistant.id.toString(),
                                        workspace = assistant.workspaceId.toString(),
                                        path = ref.guestPath,
                                        cwd = workspaceCwd,
                                        scoped = workspaceCwdScoped,
                                        message = node.currentMessage.id.toString(),
                                        fallbackPath = ref.fallbackPath,
                                        startLine = ref.lines?.first,
                                        endLine = ref.lines?.last,
                                        fromLink = true,
                                    )
                                )
                            } else if (onPreviewWorkspaceRequest != null) {
                                onPreviewWorkspaceRequest(
                                    WorkspacePreviewRequest(
                                        path = ref.guestPath,
                                        fallbackPath = ref.fallbackPath,
                                        startLine = ref.lines?.first,
                                        endLine = ref.lines?.last,
                                    )
                                )
                            } else {
                                onPreviewWorkspaceFile?.invoke(ref.guestPath)
                            }
                        }
                    },
                )
                CompositionLocalProvider(LocalUriHandler provides nodeUriHandler) {
                val itemModifier = if (tablet?.permanentList == true && !roomy) Modifier.widthIn(max = 680.dp) else Modifier
                Column(if (layout == null) itemModifier else itemModifier.onPlaced { layout.item = it }) {
                    ListSelectableItem(
                        key = nodeId,
                        onSelectChange = handleSelectChange,
                        selectedKeys = selectedItems,
                        enabled = selecting,
                    ) {
                        val resolvedModel = remember(node.currentMessage, modelsById) {
                            node.currentMessage.displayModelOrNull(modelsById)
                        }
                        val handleItemRegenerate = remember(node) { { latestOnRegenerate(node.currentMessage) } }
                        val handleItemUpdate = remember(node) { { updated: MessageNode -> latestOnUpdateMessage(node, updated) } }
                        val handleItemEdit = remember(node) { { latestOnEdit(node.currentMessage) } }
                        val handleItemFork = remember(node, onForkMessage) { { onForkMessage(node.currentMessage) } }
                        val handleItemDelete = remember(node) { { latestOnDelete(node.currentMessage) } }
                        val handleItemShare = remember(conversation.id, nodeId) {
                            {
                                selecting = true
                                selectedItems.clear()
                                shareAnchor = nodeId
                                selectedItems += nodeId
                            }
                        }
                        val handleItemToggleFavorite = remember(node) { { latestOnToggleFavorite?.invoke(node); Unit } }
                        CompositionLocalProvider(
                            LocalMessageTextLayout provides layout,
                            LocalMessageDepthFromEnd provides (lastMessageIndex - index),
                            LocalIsCliSession provides isCliSession,
                            LocalFindHighlight provides findQuery?.takeIf { index in findNodes }?.let {
                                FindHighlight(it, current = findHits.getOrNull(findIndex)?.nodeIndex == index)
                            },
                        ) {
                            ChatMessage(
                                conversationId = conversation.id,
                                node = node,
                                model = resolvedModel,
                                assistant = assistant,
                                loading = isMessageNodeLoading(loading, replyMessageId, node) &&
                                    !(progress?.active == true && progress.messageId == node.currentMessage.id && !progress.hasTools),
                                onRegenerate = handleItemRegenerate,
                                onEdit = handleItemEdit,
                                onFork = handleItemFork,
                                onDelete = handleItemDelete,
                                onShare = handleItemShare,
                                onQuote = onQuote,
                                onInsertDraft = onInsertDraft,
                                onEditUserMessage = latestOnEdit,
                                onOpenWorkTask = onOpenWorkTask,
                                onReconnectHistory = onReconnectHistory,
                                workspaceConnected = workspaceConnectedReply == node.currentMessage.id,
                                turnNodes = conversation.messageNodes,
                                onUpdate = handleItemUpdate,
                                isFavorite = node.isFavorite,
                                onToggleFavorite = handleItemToggleFavorite,
                                onTranslate = onTranslate,
                                onClearTranslation = onClearTranslation,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                onPreviewWorkspaceFile = if (tablet?.enabled == true && assistant?.workspaceId != null) {
                                    { path -> tablet.open(MaterialPage.Preview(
                                        conversation.id.toString(), assistant.id.toString(), assistant.workspaceId.toString(),
                                        path, workspaceCwd, workspaceCwdScoped, node.currentMessage.id.toString(),
                                    )) }
                                } else if (onPreviewWorkspaceRequest != null) {
                                    { path -> onPreviewWorkspaceRequest(WorkspacePreviewRequest(path = path)) }
                                } else onPreviewWorkspaceFile,
                                onOpenContextBreakdown = onOpenContextBreakdown?.let { open -> { open(node.currentMessage.id) } },
                                workspaceCwd = workspaceCwd,
                                workspaceCwdScoped = workspaceCwdScoped,
                                isCliSession = isCliSession,
                                lastMessage = index == lastMessageIndex,
                                attachedSend = attachedSend,
                                onContinueAttachedSend = attachedSend?.takeIf { it.messageId == node.currentMessage.id }?.let { state ->
                                    { latestOnContinueAttachedSend?.invoke(state) }
                                },
                                onCancelAttachedSend = attachedSend?.takeIf { it.messageId == node.currentMessage.id }?.let { state ->
                                    { latestOnCancelAttachedSend?.invoke(state) }
                                },
                            )
                        }
                    }
                    if (!selecting && node.currentMessage.role == me.rerere.ai.core.MessageRole.ASSISTANT) {
                        if (configuration.isNotEmpty()) {
                            MessageConfiguration(node, configuration) { updated -> latestOnUpdateMessage(node, updated) }
                        }
                        CompanionReviews(
                            conversation, node, replyMessageId, byReply[node.currentMessage.id.toString()].orEmpty(),
                            loading, acceptsCompanionReport, onOpenCompanion, companion,
                            companionActivity[conversation.id.toString()]?.takeIf { it.taskId == null }?.takeIf {
                                it.anchor == node.currentMessage.id.toString() ||
                                    it.synchronous && it.ownerReplyId == node.currentMessage.id.toString() &&
                                    isMessageNodeLoading(loading, replyMessageId, node)
                            },
                        )
                    }
                }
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
                Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 6.dp, shadowElevation = 4.dp) {
                    val nodes = conversation.messageNodes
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
                conversation = conversation,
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

            // 消息快速跳转
            MessageJumper(
                show = isRecentScroll && !state.isScrollInProgress && settings.displaySetting.showMessageJumper && !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state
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

    // 过滤消息，同时保留原始 index 避免后续 O(n) indexOf 查找
    val filteredMessages = remember(conversation.messageNodes, debouncedQuery) {
        if (debouncedQuery.isBlank()) {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
        } else {
            conversation.messageNodes.mapIndexed { index, node -> index to node }
                .filter { (_, node) ->
                    val message = node.currentMessage
                    message.title?.contains(debouncedQuery, ignoreCase = true) == true ||
                        message.toText().contains(debouncedQuery, ignoreCase = true)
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

        if (debouncedQuery.isNotBlank()) {
            val total = remember(conversation.messageNodes, debouncedQuery) {
                conversationFindHits(conversation.messageNodes, debouncedQuery.trim()).size
            }
            Text(
                text = stringResource(R.string.chat_find_match_count, total),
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
                key = { index, item -> item.second.id },
                contentType = { _, _ -> "preview_message" },
            ) { _, (originalIndex, node) ->
                val message = node.currentMessage
                val isUser = message.role == me.rerere.ai.core.MessageRole.USER
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (!isUser) Modifier.padding(end = 24.dp) else Modifier
                        ),
                    horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
                ) {
                    val paper = LocalReadingColors.current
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
                                        onJumpToMessage(originalIndex, debouncedQuery.trim())
                                    }
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val highlightColor = colors.tertiaryContainer
                                val highlightInk = paper?.selectedInk ?: Color.Black
                                val highlightedText = remember(debouncedQuery, message, highlightColor, highlightInk) {
                                    val fullText = message.toText().trim().ifBlank { "[...]" }
                                    val title = message.title
                                    // 有每轮标题就显示标题；只有正文命中时才显示正文里命中的那段
                                    val messageText = if (title != null && (debouncedQuery.isBlank() ||
                                            title.contains(debouncedQuery, ignoreCase = true) ||
                                            !fullText.contains(debouncedQuery, ignoreCase = true))
                                    ) {
                                        title.take(PREVIEW_CHARS)
                                    } else {
                                        extractMatchingSnippet(text = fullText, query = debouncedQuery)
                                    }
                                    buildHighlightedText(
                                        text = messageText,
                                        query = debouncedQuery,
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
                    reading?.releaseBottomPin(suppressCurrentLayout = true)
                    reading?.cancel()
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
                    reading?.releaseBottomPin(suppressCurrentLayout = true)
                    reading?.cancel()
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
                    reading?.releaseBottomPin(suppressCurrentLayout = true)
                    reading?.cancel()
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
                        reading.requestScrollToBottom(lastIndex)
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
