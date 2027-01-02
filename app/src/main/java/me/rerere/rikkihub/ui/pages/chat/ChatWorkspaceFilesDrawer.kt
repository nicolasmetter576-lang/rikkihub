package me.rerere.rikkihub.ui.pages.chat

import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import me.rerere.hugeicons.stroke.CommandLine
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import org.koin.compose.koinInject
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.DrawerDefaults
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.pages.chat.ChatWorkspaceSwipe.DrawerOwner
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceDetailVM
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceFilesBrowser
import me.rerere.rikkihub.ui.theme.CustomColors
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import kotlin.math.abs
import kotlin.math.roundToInt

private val EdgeStripWidth = 24.dp
private val EdgeExclusionMaxHeight = 200.dp
private val OpenStripBottomInset = 96.dp
private val OpenStripTopInset = 56.dp
private val ConversationDrawerMaxWidth = 300.dp
private const val AnimationMs = 240

internal val LocalChatDrawerCoordinator = compositionLocalOf<ChatDrawerCoordinator?> { null }

/**
 * Synchronous ownership arbitrator shared by the left conversation drawer and the right workspace
 * files panel from initial gesture claim through animation settlement.
 */
@Stable
class ChatDrawerCoordinator {
    /**
     * Live screen-coordinate hit regions published by the active chat message navigator.
     *
     * - [railBounds]: full touch region of the currently visible compact grip or expanded rail.
     * - [gripBounds]: resting handle or expanded center-line grab zone where inward drag zooms directly.
     * - [onLeft]: physical edge where the navigator is placed.
     * - [outerEdgeReservePx]: outermost strip (~8 dp) preserved for system back and edge drawers on horizontal drag.
     */
    data class NavigatorTouchRegion(
        val railBounds: Rect,
        val gripBounds: Rect,
        val onLeft: Boolean,
        val outerEdgeReservePx: Float,
    )

    var activeOwner: DrawerOwner by mutableStateOf(DrawerOwner.None)
        private set

    /** Live screen-coordinate bounds of an active board floating panel, read on edge down. */
    var boardFloatWindowBounds: Rect? = null

    /** Live screen-coordinate bounds of the status bar (dock), excluded from edge drawers on down. */
    var boardDockBounds: Rect? = null

    /**
     * Live screen-coordinate bounds of the chat area (below the top bar, above the input), where a rightward
     * swipe may open the conversation drawer. Null until the chat page publishes it: the host's own band then.
     */
    var conversationSwipeArea: Rect? = null

    /** Live screen-coordinate hit regions of the side message navigator, cleared on hide or dispose. */
    var navigatorRegion: NavigatorTouchRegion? = null

    /** True while the side message navigator owns an active drag gesture. */
    var navigatorDragActive: Boolean = false

    /** True while any board overlay (focus, pull-up tray, or float) is active; guards edge drags and Back. */
    var boardOverlayActive: Boolean by mutableStateOf(false)

    private fun NavigatorTouchRegion.isInOuterEdgeReserve(screenPoint: Offset): Boolean =
        if (onLeft) screenPoint.x <= railBounds.left + outerEdgeReservePx
        else screenPoint.x >= railBounds.right - outerEdgeReservePx

    /** True when a press lands on the navigator's center/compact grip (inset from the outermost edge strip). */
    fun shouldYieldToNavigatorOnDown(screenDown: Offset): Boolean {
        val region = navigatorRegion ?: return false
        return region.gripBounds.contains(screenDown) && !region.isInOuterEdgeReserve(screenDown)
    }

    /** True when a press lands on the expanded navigator rail outside the outermost edge strip. */
    fun isInNavigatorNonEdgeRail(screenDown: Offset): Boolean {
        val region = navigatorRegion ?: return false
        return region.railBounds.contains(screenDown) && !region.isInOuterEdgeReserve(screenDown)
    }

    fun tryClaim(owner: DrawerOwner): Boolean {
        val current = activeOwner
        if (current != DrawerOwner.None && current != owner) return false
        activeOwner = owner
        return true
    }

    fun release(owner: DrawerOwner) {
        if (activeOwner == owner) {
            activeOwner = DrawerOwner.None
        }
    }
}

// Draw the last frame while sliding out. The closing controls relinquish taps, Back and focus immediately.
@Composable
internal fun Modifier.drawerLayer(active: Boolean): Modifier {
    val layer = rememberGraphicsLayer()
    return drawWithContent {
        if (active) layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }
}

/**
 * Physical-left modal conversation drawer host.
 *
 * When closed, a rightward swipe opens it from the physical left 24dp edge strip or from anywhere in the chat
 * area ([ChatDrawerCoordinator.conversationSwipeArea]). Nothing is consumed before the drawer claims a gesture,
 * so scrollable lists, clicks, double-taps and WebViews inside [content] never lose a slow scroll or a tap.
 * Away from the edge the claim is strict: a gesture whose vertical slop comes first stays vertical, the swipe
 * must be at least twice as horizontal as vertical, and anything a child consumed first (code blocks, tables,
 * chip rows, board web views) is left to the child. Open and close gestures both follow the finger 1:1 on
 * [PointerEventPass.Main], giving child scrollables (such as the drawer's horizontal folder bar or an active
 * board WebView) first priority.
 */
@Composable
fun ChatConversationDrawerHost(
    isOpen: Boolean,
    onOpenChange: (Boolean) -> Unit,
    canOpenByGesture: Boolean,
    permanent: Boolean = false,
    keepKeyboard: Boolean = false,
    coordinator: ChatDrawerCoordinator = remember { ChatDrawerCoordinator() },
    onDraggingChange: (Boolean) -> Unit = {},
    drawerContent: @Composable (contentVisible: Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val drawerWidthDp = maxWidth.coerceAtMost(ConversationDrawerMaxWidth)
        val drawerWidthPx = with(density) { drawerWidthDp.toPx() }.coerceAtLeast(1f)
        val closedOffsetPx = -drawerWidthPx
        val edgePx = with(density) { EdgeStripWidth.toPx() }
        val maxExclusionHeightPx = with(density) { EdgeExclusionMaxHeight.toPx() }
        val topInsetPx = with(density) { OpenStripTopInset.toPx() }
        val bottomInsetPx = with(density) { OpenStripBottomInset.toPx() }
        val velocityThresholdPx = with(density) { ChatWorkspaceSwipe.CONVERSATION_VELOCITY_THRESHOLD_DP.dp.toPx() }

        val scope = rememberCoroutineScope()
        val displayedOffset = remember(drawerWidthPx, permanent) {
            mutableFloatStateOf(if (isOpen && !permanent) 0f else closedOffsetPx)
        }
        var isDragging by remember { mutableStateOf(false) }
        var animJob by remember { mutableStateOf<Job?>(null) }
        var animTargetOpen by remember { mutableStateOf<Boolean?>(null) }

        val latestIsOpen = rememberUpdatedState(isOpen)
        val latestOnOpenChange = rememberUpdatedState(onOpenChange)
        val latestCanOpenByGesture = rememberUpdatedState(canOpenByGesture)
        val latestIsDragging = rememberUpdatedState(isDragging)
        val latestOnDraggingChange = rememberUpdatedState(onDraggingChange)

        val drawerVisible by remember(isOpen, isDragging, displayedOffset) {
            derivedStateOf { isOpen || isDragging || displayedOffset.floatValue > closedOffsetPx + 0.5f }
        }
        val isModalActive = !permanent && (isOpen || isDragging)
        val listProgress = animateFloatAsState(
            if (permanent) 1f else 0f, tween(190, easing = FastOutSlowInEasing), label = "conversationList",
        )
        val listOnScreen by remember { derivedStateOf { listProgress.value > 0f } }
        val showList = permanent || listOnScreen && !drawerVisible
        val fromOpenDrawer = remember(permanent) { permanent && (isOpen || isDragging) }

        fun animateToTarget(targetOpen: Boolean, initialVelocity: Float = 0f) {
            animJob?.cancel()
            animTargetOpen = targetOpen
            if (targetOpen) {
                coordinator.tryClaim(DrawerOwner.Conversation)
            }
            val target = if (targetOpen) 0f else closedOffsetPx
            animJob = scope.launch {
                try {
                    animate(
                        initialValue = displayedOffset.floatValue,
                        targetValue = target,
                        initialVelocity = initialVelocity,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                            visibilityThreshold = 0.5f,
                        ),
                    ) { value, _ ->
                        displayedOffset.floatValue = value.coerceIn(closedOffsetPx, 0f)
                    }
                    displayedOffset.floatValue = target
                } finally {
                    if (animTargetOpen == targetOpen) {
                        animTargetOpen = null
                    }
                    if (!latestIsOpen.value && !latestIsDragging.value && displayedOffset.floatValue <= closedOffsetPx + 0.5f) {
                        coordinator.release(DrawerOwner.Conversation)
                    }
                }
            }
        }

        LaunchedEffect(isOpen, drawerWidthPx, permanent) {
            if (permanent || isDragging) return@LaunchedEffect
            if (isOpen) {
                coordinator.tryClaim(DrawerOwner.Conversation)
            }
            val target = if (isOpen) 0f else closedOffsetPx
            if (animJob?.isActive == true && animTargetOpen == isOpen) return@LaunchedEffect
            if (abs(displayedOffset.floatValue - target) > 0.5f) {
                animateToTarget(isOpen)
            } else {
                displayedOffset.floatValue = target
                if (!isOpen) {
                    coordinator.release(DrawerOwner.Conversation)
                }
            }
        }

        DisposableEffect(drawerWidthPx, permanent) {
            onDispose {
                animJob?.cancel()
                animJob = null
                animTargetOpen = null
                if (isDragging) {
                    isDragging = false
                    latestOnDraggingChange.value(false)
                }
                if (!latestIsOpen.value) {
                    coordinator.release(DrawerOwner.Conversation)
                }
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                animJob?.cancel()
                latestOnDraggingChange.value(false)
                coordinator.release(DrawerOwner.Conversation)
            }
        }

        val excludeLeftEdge = !isOpen && !isDragging && canOpenByGesture &&
            coordinator.activeOwner == DrawerOwner.None && !coordinator.boardOverlayActive
        val scrimColor = DrawerDefaults.scrimColor
        val closeLabel = stringResource(R.string.workspace_transfer_dismiss)
        val drawerPaneTitle = stringResource(R.string.setting_page_tools_category_conversation)
        val drawerFocusRequester = remember { FocusRequester() }
        var hostScreenOrigin by remember { mutableStateOf(Offset.Zero) }

        LaunchedEffect(isOpen, keepKeyboard, permanent) {
            if (isOpen && !keepKeyboard && !permanent) {
                // Wait one frame so ChatPage's IME clearFocus finishes and the sheet is placed.
                withFrameNanos { }
                runCatching { drawerFocusRequester.requestFocus() }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { hostScreenOrigin = it.positionOnScreen() }
                .onPreviewKeyEvent { event ->
                    if (isOpen && !permanent && event.key == Key.Escape && event.type == KeyEventType.KeyUp) {
                        latestOnOpenChange.value(false)
                        true
                    } else false
                }
                .then(
                    if (excludeLeftEdge) {
                        Modifier.systemGestureExclusion { coords ->
                            val bottom = (coords.size.height - bottomInsetPx).coerceAtLeast(topInsetPx)
                            val top = (bottom - maxExclusionHeightPx).coerceAtLeast(topInsetPx)
                            Rect(
                                left = 0f,
                                top = top,
                                right = edgePx,
                                bottom = bottom,
                            )
                        }
                    } else {
                        Modifier
                    }
                )
                .pointerInput(drawerWidthPx, edgePx, topInsetPx, bottomInsetPx, permanent) {
                    if (permanent) return@pointerInput
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Main,
                        )
                        val open = latestIsOpen.value
                        val draggingNow = latestIsDragging.value
                        val currentOff = displayedOffset.floatValue
                        val visibleSheetWidth = currentOff + drawerWidthPx
                        val isClosingAnim = !open && !draggingNow && visibleSheetWidth > 0.5f

                        val requireRightward: Boolean
                        val requireLeftward: Boolean
                        var strictAngle = false
                        when {
                            open || draggingNow -> {
                                requireRightward = false
                                requireLeftward = currentOff >= -0.5f
                            }
                            isClosingAnim -> {
                                val onVisibleSheet = down.position.x <= visibleSheetWidth
                                val onLeftEdge = latestCanOpenByGesture.value &&
                                    ChatWorkspaceSwipe.isConversationGestureOrigin(
                                        x = down.position.x,
                                        y = down.position.y,
                                        height = size.height.toFloat(),
                                        edgePx = edgePx,
                                        topInsetPx = topInsetPx,
                                        bottomInsetPx = bottomInsetPx,
                                    )
                                if (!onVisibleSheet && !onLeftEdge) {
                                    return@awaitEachGesture
                                }
                                requireRightward = !onVisibleSheet
                                requireLeftward = false
                            }
                            else -> {
                                if (!latestCanOpenByGesture.value || coordinator.activeOwner != DrawerOwner.None || coordinator.boardOverlayActive) {
                                    return@awaitEachGesture
                                }
                                val screenDown = hostScreenOrigin + down.position
                                val onLeftEdge = ChatWorkspaceSwipe.isConversationGestureOrigin(
                                    x = down.position.x,
                                    y = down.position.y,
                                    height = size.height.toFloat(),
                                    edgePx = edgePx,
                                    topInsetPx = topInsetPx,
                                    bottomInsetPx = bottomInsetPx,
                                )
                                val inChatArea = coordinator.conversationSwipeArea?.contains(screenDown)
                                    ?: ChatWorkspaceSwipe.isInConversationSwipeBand(down.position.y, size.height.toFloat(), topInsetPx, bottomInsetPx)
                                if (!onLeftEdge && !inChatArea) {
                                    return@awaitEachGesture
                                }
                                strictAngle = !onLeftEdge
                                val dockBounds = coordinator.boardDockBounds
                                if (dockBounds != null && dockBounds.contains(screenDown)) {
                                    return@awaitEachGesture
                                }
                                val floatBounds = coordinator.boardFloatWindowBounds
                                if (floatBounds != null && floatBounds.contains(screenDown)) {
                                    return@awaitEachGesture
                                }
                                if (coordinator.shouldYieldToNavigatorOnDown(screenDown)) {
                                    return@awaitEachGesture
                                }
                                if (coordinator.isInNavigatorNonEdgeRail(screenDown)) {
                                    strictAngle = true
                                }
                                requireRightward = true
                                requireLeftward = false
                            }
                        }

                        var draggingThisGesture = false
                        var completedNormally = false
                        var releaseVelocity = 0f
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)
                        var currentId = down.id
                        var downOrigin = down.position
                        var lastPosition = down.position
                        var dragOffset = displayedOffset.floatValue

                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Main)
                                val active = event.changes.firstOrNull { it.id == currentId }
                                if (active == null || !active.pressed) {
                                    val nextPointer = event.changes.firstOrNull { it.pressed && it.id != currentId }
                                    if (nextPointer != null) {
                                        currentId = nextPointer.id
                                        lastPosition = nextPointer.position
                                        if (!draggingThisGesture) {
                                            downOrigin = nextPointer.position
                                        }
                                        velocityTracker.resetTracking()
                                        velocityTracker.addPosition(nextPointer.uptimeMillis, nextPointer.position)
                                        continue
                                    }
                                    completedNormally = true
                                    if (draggingThisGesture) {
                                        releaseVelocity = velocityTracker.calculateVelocity().x
                                    }
                                    break
                                }

                                if (!draggingThisGesture) {
                                    if (active.isConsumed || coordinator.navigatorDragActive) break
                                    val fromDown = active.position - downOrigin
                                    if (abs(fromDown.y) > touchSlop && (strictAngle || abs(fromDown.y) > abs(fromDown.x))) {
                                        break
                                    }
                                    val isHorizontal = abs(fromDown.x) > touchSlop && abs(fromDown.x) > abs(fromDown.y)
                                    if (isHorizontal) {
                                        if (strictAngle && !ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(fromDown.x, fromDown.y)) break
                                        if (requireRightward && fromDown.x <= 0f) break
                                        if (requireLeftward && fromDown.x >= 0f) break
                                        if (!coordinator.tryClaim(DrawerOwner.Conversation)) break
                                        animJob?.cancel()
                                        animTargetOpen = null
                                        draggingThisGesture = true
                                        isDragging = true
                                        latestOnDraggingChange.value(true)
                                        val postSlopX = fromDown.x - (if (fromDown.x > 0f) touchSlop else -touchSlop)
                                        dragOffset = (displayedOffset.floatValue + postSlopX).coerceIn(closedOffsetPx, 0f)
                                        displayedOffset.floatValue = dragOffset
                                        active.consume()
                                    }
                                    lastPosition = active.position
                                    velocityTracker.addPosition(active.uptimeMillis, active.position)
                                } else {
                                    if (active.isConsumed) break
                                    val deltaX = active.position.x - lastPosition.x
                                    lastPosition = active.position
                                    velocityTracker.addPosition(active.uptimeMillis, active.position)
                                    dragOffset = (dragOffset + deltaX).coerceIn(closedOffsetPx, 0f)
                                    displayedOffset.floatValue = dragOffset
                                    active.consume()
                                }
                            }
                        } finally {
                            if (draggingThisGesture) {
                                isDragging = false
                                latestOnDraggingChange.value(false)
                                if (completedNormally) {
                                    val shouldOpen = ChatWorkspaceSwipe.shouldOpenConversationDrawerAfterDrag(
                                        offset = displayedOffset.floatValue,
                                        drawerWidth = drawerWidthPx,
                                        velocity = releaseVelocity,
                                        velocityThreshold = velocityThresholdPx,
                                    )
                                    latestOnOpenChange.value(shouldOpen)
                                    animateToTarget(shouldOpen, initialVelocity = releaseVelocity)
                                } else {
                                    animateToTarget(latestIsOpen.value, initialVelocity = 0f)
                                }
                            }
                        }
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .absolutePadding(left = if (permanent) drawerWidthDp else 0.dp)
                    .then(
                        if (isModalActive && (isOpen || !keepKeyboard)) {
                            Modifier
                                .focusProperties { canFocus = false }
                                .semantics { hideFromAccessibility() }
                        } else {
                            Modifier
                        }
                    )
            ) {
                content()
            }

            // Registered after content so Back closes the drawer before underlying overlays (e.g. file preview),
            // while active board overlays (Float > Focus > Tray) keep higher precedence via boardOverlayActive.
            BackHandler(enabled = isOpen && !permanent && !coordinator.boardOverlayActive) {
                latestOnOpenChange.value(false)
            }

            if (drawerVisible && !permanent) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            val fraction = ((displayedOffset.floatValue + drawerWidthPx) / drawerWidthPx).coerceIn(0f, 1f)
                            if (fraction > 0f) {
                                drawRect(color = scrimColor.copy(alpha = scrimColor.alpha * fraction))
                            }
                        }
                        .then(
                            if (isModalActive) {
                                Modifier
                                    .pointerInput(Unit) {
                                        val touchSlop = viewConfiguration.touchSlop
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            val up = waitForUpOrCancellation()
                                            if (up != null &&
                                                !up.isConsumed &&
                                                (up.position - down.position).getDistance() <= touchSlop
                                            ) {
                                                up.consume()
                                                latestOnOpenChange.value(false)
                                            }
                                        }
                                    }
                                    .semantics {
                                        contentDescription = closeLabel
                                        onClick {
                                            latestOnOpenChange.value(false)
                                            true
                                        }
                                    }
                            } else {
                                Modifier
                            }
                        )
                )
            }

            val placement = when {
                showList -> Modifier
                    .then(if (permanent) Modifier.background(LocalFinishes.current.linen) else Modifier)
                    .graphicsLayer {
                        val fraction = if (fromOpenDrawer) 1f else listProgress.value
                        val rail = if (!permanent && keepKeyboard) 58.dp.toPx() else 0f
                        translationX = -rail - 18.dp.toPx() * (1f - fraction)
                        alpha = fraction
                    }
                drawerVisible -> Modifier.absoluteOffset { IntOffset(displayedOffset.floatValue.roundToInt(), 0) }
                else -> Modifier
            }
            val input = if (isModalActive) {
                Modifier.focusRequester(drawerFocusRequester)
                    .focusable()
                    .semantics {
                        paneTitle = drawerPaneTitle
                        if (isOpen) {
                            dismiss {
                                latestOnOpenChange.value(false)
                                true
                            }
                        }
                    }
            } else Modifier
            val active = permanent || isModalActive
            Box(
                modifier = Modifier.align(AbsoluteAlignment.TopLeft).then(
                    if (showList || drawerVisible) {
                        Modifier.width(drawerWidthDp).fillMaxHeight()
                            .then(placement).then(input).drawerLayer(active)
                    } else Modifier
                ),
            ) {
                drawerContent(active)
            }
        }
    }
}

/**
 * Full-screen workspace files panel that slides in from the physical right edge.
 *
 * Open/close drags are owned by a parent [pointerInput] that wraps both chat
 * and the panel. The modifier is keyed only on workspace id / width so an
 * in-progress open swipe is not cancelled when the panel is composed.
 */
@Composable
fun ChatWorkspaceFilesHost(
    workspaceId: String?,
    workspaceIds: List<String> = listOfNotNull(workspaceId),
    conversationId: String = "",
    isOpen: Boolean,
    onOpenChange: (Boolean) -> Unit,
    gesturesEnabled: Boolean,
    asPane: Boolean = false,
    coordinator: ChatDrawerCoordinator = remember { ChatDrawerCoordinator() },
    content: @Composable () -> Unit,
) {
    val resolvedIds = remember(workspaceId, workspaceIds) {
        if (workspaceIds.isNotEmpty()) workspaceIds.distinct() else listOfNotNull(workspaceId)
    }
    val hasWorkspace = resolvedIds.isNotEmpty()
    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val panelOpen = hasWorkspace && isOpen && !asPane
        val edgeOrigin = remember { mutableFloatStateOf(0f) }
        val panelWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val scope = rememberCoroutineScope()
        val displayedOffset = remember(hasWorkspace, panelWidthPx, asPane) {
            mutableFloatStateOf(if (panelOpen) 0f else panelWidthPx)
        }
        var dragging by remember { mutableStateOf(false) }
        var animJob by remember { mutableStateOf<Job?>(null) }
        var animTargetOpen by remember { mutableStateOf<Boolean?>(null) }
        var hostScreenOrigin by remember { mutableStateOf(Offset.Zero) }

        val latestOpenChange = rememberUpdatedState(onOpenChange)
        val latestIsOpen = rememberUpdatedState(panelOpen)
        val latestDragging = rememberUpdatedState(dragging)
        val latestGesturesEnabled = rememberUpdatedState(gesturesEnabled)
        val density = LocalDensity.current
        val edgePx = with(density) { EdgeStripWidth.toPx() }
        val maxExclusionHeightPx = with(density) { EdgeExclusionMaxHeight.toPx() }
        val bottomInsetPx = with(density) { OpenStripBottomInset.toPx() }
        val topInsetPx = with(density) { OpenStripTopInset.toPx() }

        fun animateToTarget(targetOpen: Boolean) {
            animJob?.cancel()
            animTargetOpen = targetOpen
            if (targetOpen) {
                coordinator.tryClaim(DrawerOwner.Files)
            }
            val target = if (targetOpen) 0f else panelWidthPx
            animJob = scope.launch {
                try {
                    animate(
                        initialValue = displayedOffset.floatValue,
                        targetValue = target,
                        animationSpec = tween(durationMillis = if (asPane) 150 else AnimationMs),
                    ) { value, _ ->
                        displayedOffset.floatValue = value.coerceIn(0f, panelWidthPx)
                    }
                    displayedOffset.floatValue = target
                } finally {
                    if (animTargetOpen == targetOpen) {
                        animTargetOpen = null
                    }
                    if (!latestIsOpen.value && !latestDragging.value && displayedOffset.floatValue >= panelWidthPx - 1f) {
                        coordinator.release(DrawerOwner.Files)
                    }
                }
            }
        }

        LaunchedEffect(panelOpen, displayedOffset) {
            if (dragging) return@LaunchedEffect
            if (panelOpen) {
                coordinator.tryClaim(DrawerOwner.Files)
            }
            val target = if (panelOpen) 0f else panelWidthPx
            if (animJob?.isActive == true && animTargetOpen == panelOpen) return@LaunchedEffect
            if (abs(displayedOffset.floatValue - target) > 0.5f) {
                animateToTarget(panelOpen)
            } else {
                displayedOffset.floatValue = target
                if (!panelOpen) {
                    coordinator.release(DrawerOwner.Files)
                }
            }
        }

        DisposableEffect(displayedOffset) {
            onDispose {
                animJob?.cancel()
                animJob = null
                animTargetOpen = null
                dragging = false
                if (!latestIsOpen.value) {
                    coordinator.release(DrawerOwner.Files)
                }
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                animJob?.cancel()
                coordinator.release(DrawerOwner.Files)
            }
        }

        val excludeRightEdge = hasWorkspace && !panelOpen && !dragging && gesturesEnabled &&
            coordinator.activeOwner == DrawerOwner.None && !coordinator.boardOverlayActive

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords -> hostScreenOrigin = coords.positionOnScreen() }
                .then(
                    if (excludeRightEdge) {
                        Modifier.systemGestureExclusion { coords ->
                            val size = coords.size
                            val bottom = (size.height - bottomInsetPx).coerceAtLeast(topInsetPx)
                            val top = (bottom - maxExclusionHeightPx).coerceAtLeast(topInsetPx)
                            Rect(
                                left = size.width - edgePx,
                                top = top,
                                right = size.width.toFloat(),
                                bottom = bottom,
                            )
                        }
                    } else {
                        Modifier
                    }
                )
                .pointerInput(hasWorkspace, panelWidthPx, asPane) {
                    if (!hasWorkspace) return@pointerInput
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Initial,
                        )
                        val open = latestIsOpen.value || latestDragging.value
                        var strictAngle = false
                        if (!open) {
                            if (!latestGesturesEnabled.value || coordinator.activeOwner != DrawerOwner.None || coordinator.boardOverlayActive) {
                                return@awaitEachGesture
                            }
                            if (!ChatWorkspaceSwipe.isOpenGestureOrigin(
                                    x = down.position.x,
                                    y = down.position.y,
                                    width = size.width.toFloat(),
                                    height = size.height.toFloat(),
                                    edgePx = edgePx,
                                    topInsetPx = topInsetPx,
                                    bottomInsetPx = bottomInsetPx,
                                )
                            ) {
                                return@awaitEachGesture
                            }
                            val screenDown = hostScreenOrigin + down.position
                            val dockBounds = coordinator.boardDockBounds
                            if (dockBounds != null && dockBounds.contains(screenDown)) {
                                return@awaitEachGesture
                            }
                            val floatBounds = coordinator.boardFloatWindowBounds
                            if (floatBounds != null && floatBounds.contains(screenDown)) {
                                return@awaitEachGesture
                            }
                            if (coordinator.shouldYieldToNavigatorOnDown(screenDown)) {
                                return@awaitEachGesture
                            }
                            strictAngle = coordinator.isInNavigatorNonEdgeRail(screenDown)
                        }
                        var draggingThisGesture = false
                        var completedNormally = false
                        var releaseVelocity = 0f
                        var dragOffset = displayedOffset.floatValue
                        try {
                            trackHorizontalDrag(
                                downPosition = down.position,
                                downTime = down.uptimeMillis,
                                pointerId = down.id,
                                touchSlop = touchSlop,
                                requireLeftwardStart = !open,
                                strictHorizontalAngle = strictAngle,
                                shouldAbort = { !open && coordinator.navigatorDragActive },
                                canStartDrag = {
                                    (open || !coordinator.navigatorDragActive) &&
                                        coordinator.tryClaim(DrawerOwner.Files)
                                },
                                onDragStarted = {
                                    animJob?.cancel()
                                    animTargetOpen = null
                                    draggingThisGesture = true
                                    dragging = true
                                    edgeOrigin.floatValue = down.position.y
                                    dragOffset = displayedOffset.floatValue
                                },
                                onDelta = { delta ->
                                    dragOffset = (dragOffset + delta).coerceIn(0f, panelWidthPx)
                                    displayedOffset.floatValue = dragOffset
                                },
                                onDragStopped = { velocity ->
                                    completedNormally = true
                                    releaseVelocity = velocity
                                },
                            )
                        } finally {
                            if (draggingThisGesture) {
                                dragging = false
                                if (completedNormally) {
                                    val shouldOpen = ChatWorkspaceSwipe.shouldOpenAfterDrag(
                                        offset = displayedOffset.floatValue,
                                        panelWidth = panelWidthPx,
                                        velocity = releaseVelocity,
                                    )
                                    latestOpenChange.value(shouldOpen)
                                    if (asPane && shouldOpen) {
                                        displayedOffset.floatValue = panelWidthPx
                                        coordinator.release(DrawerOwner.Files)
                                    } else animateToTarget(shouldOpen)
                                } else {
                                    animateToTarget(latestIsOpen.value)
                                }
                            }
                        }
                    }
                },
        ) {
            Box(
                Modifier.fillMaxSize().then(
                    if (panelOpen) {
                        Modifier.focusProperties { canFocus = false }.semantics { hideFromAccessibility() }
                    } else Modifier
                )
            ) {
                content()
            }
            if (!hasWorkspace) return@Box
            if (asPane) {
                val colors = MaterialTheme.colorScheme
                Box(Modifier.matchParentSize().drawBehind {
                    val travel = panelWidthPx - displayedOffset.floatValue
                    if (travel <= 0f) return@drawBehind
                    val progress = (travel / (panelWidthPx * ChatWorkspaceSwipe.SETTLE_FRACTION)).coerceAtMost(1f)
                    val opacity = (travel / 30.dp.toPx()).coerceAtMost(1f)
                    val radius = 19.dp.toPx()
                    val center = Offset(size.width - (6.dp.toPx() + radius * progress), edgeOrigin.floatValue)
                    drawCircle(colors.primary, radius, center, alpha = opacity)
                    val tip = center - Offset(3.dp.toPx(), 0f)
                    val stroke = 2.dp.toPx()
                    val arm = 6.dp.toPx()
                    drawLine(colors.onPrimary, tip, tip + Offset(arm, -arm), stroke, StrokeCap.Round, alpha = opacity)
                    drawLine(colors.onPrimary, tip, tip + Offset(arm, arm), stroke, StrokeCap.Round, alpha = opacity)
                })
            } else {
                val active = panelOpen || dragging
                val visible by remember(displayedOffset) {
                    derivedStateOf { displayedOffset.floatValue < panelWidthPx - 1f }
                }
                if (active || visible) {
                    Box(Modifier.fillMaxSize().zIndex(1f)
                        .absoluteOffset { IntOffset(displayedOffset.floatValue.roundToInt(), 0) }
                        .drawerLayer(active)) {
                        if (active) ChatWorkspaceFilesPane(
                            conversationId = conversationId,
                            workspaceIds = resolvedIds,
                            isOpen = panelOpen,
                            boardOverlayActive = coordinator.boardOverlayActive,
                            onOpenChange = onOpenChange,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatWorkspaceFilesPane(
    conversationId: String,
    workspaceIds: List<String>,
    isOpen: Boolean,
    boardOverlayActive: Boolean,
    onOpenChange: (Boolean) -> Unit,
) {
    val workspaceRepository: WorkspaceRepository = koinInject()
    val allWorkspaces by remember(workspaceRepository) { workspaceRepository.listFlow() }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val workspacesById = remember(allWorkspaces) { allWorkspaces.associateBy { it.id } }
    var browsingWorkspaceId by rememberSaveable(conversationId) {
        mutableStateOf(workspaceIds.firstOrNull())
    }
    val activeWorkspaceId = browsingWorkspaceId?.takeIf { it in workspaceIds } ?: workspaceIds.firstOrNull() ?: return
    LaunchedEffect(activeWorkspaceId) {
        if (browsingWorkspaceId != activeWorkspaceId) browsingWorkspaceId = activeWorkspaceId
    }
    val nav = LocalNavController.current

    key(conversationId, activeWorkspaceId) {
        val vm: WorkspaceDetailVM = koinViewModel(
            key = "workspace-files-$conversationId-$activeWorkspaceId",
            parameters = { parametersOf(activeWorkspaceId) },
        )
        val state by vm.state.collectAsStateWithLifecycle()

        BackHandler(enabled = isOpen && !boardOverlayActive) {
            when (ChatWorkspaceSwipe.backAction(
                filesDrawerOpen = true,
                // A second Back may arrive before the first path change has recomposed.
                canNavigateUpInFiles = vm.state.value.path.isNotBlank(),
                conversationDrawerOpen = false,
            )) {
                ChatWorkspaceSwipe.BackAction.NavigateUpInFiles -> vm.goUp()
                else -> onOpenChange(false)
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize().testTag("workspace_files_drawer"),
            color = CustomColors.topBarColors.containerColor,
            shadowElevation = 4.dp,
        ) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                topBar = {
                    Column {
                        AppTopBar(
                            title = {
                                Text(
                                    text = state.workspace?.name
                                        ?: workspacesById[activeWorkspaceId]?.name
                                        ?: stringResource(R.string.workspace_detail_tab_files),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            navigationIcon = {
                                IconButton(
                                    onClick = { onOpenChange(false) },
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.ArrowLeft01,
                                        contentDescription = stringResource(R.string.back),
                                    )
                                }
                            },
                            actions = {
                                val activeWorkspace = state.workspace ?: workspacesById[activeWorkspaceId]
                                if (activeWorkspace?.shellReady == true) {
                                    IconButton(
                                        onClick = {
                                            nav.navigate(Screen.WorkspaceTerminal(activeWorkspaceId))
                                        },
                                        modifier = Modifier.testTag("workspace_files_drawer_terminal"),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.CommandLine,
                                            contentDescription = stringResource(R.string.workspace_terminal),
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                                IconButton(onClick = vm::refresh) {
                                    Icon(HugeIcons.Refresh01, contentDescription = null)
                                }
                            },
                        )
                        if (workspaceIds.size > 1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                workspaceIds.forEachIndexed { index, wsId ->
                                    val name = workspacesById[wsId]?.name ?: wsId.take(8)
                                    val label = if (index == 0) {
                                        "$name · ${stringResource(R.string.workspace_primary_badge)}"
                                    } else name
                                    FilterChip(
                                        selected = wsId == activeWorkspaceId,
                                        onClick = { browsingWorkspaceId = wsId },
                                        label = {
                                            Text(
                                                text = label,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        modifier = Modifier.testTag("workspace_files_drawer_tab_$wsId"),
                                    )
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                },
                containerColor = LocalFinishes.current.linen,
            ) { innerPadding ->
                WorkspaceFilesBrowser(
                    workspaceId = activeWorkspaceId,
                    vm = vm,
                    state = state,
                    interceptBackToGoUp = false,
                    contentPadding = innerPadding,
                    backEnabled = isOpen,
                )
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.trackHorizontalDrag(
    downPosition: Offset,
    downTime: Long,
    pointerId: PointerId,
    touchSlop: Float,
    requireLeftwardStart: Boolean,
    strictHorizontalAngle: Boolean = false,
    shouldAbort: () -> Boolean = { false },
    canStartDrag: () -> Boolean,
    onDragStarted: () -> Unit,
    onDelta: (Float) -> Unit,
    onDragStopped: (Float) -> Unit,
) {
    val velocityTracker = VelocityTracker()
    velocityTracker.addPosition(downTime, downPosition)
    var draggingPanel = false
    var downOrigin = downPosition
    var lastPosition = downPosition
    var currentId = pointerId
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == currentId }
        if (change == null || !change.pressed) {
            val next = event.changes.firstOrNull { it.pressed && it.id != currentId }
            if (next != null) {
                currentId = next.id
                lastPosition = next.position
                if (!draggingPanel) {
                    downOrigin = next.position
                }
                velocityTracker.resetTracking()
                velocityTracker.addPosition(next.uptimeMillis, next.position)
                continue
            }
            if (draggingPanel) {
                onDragStopped(velocityTracker.calculateVelocity().x)
            }
            break
        }
        val delta = change.position - lastPosition
        lastPosition = change.position
        velocityTracker.addPosition(change.uptimeMillis, change.position)
        if (!draggingPanel) {
            if (shouldAbort()) break
            val fromDown = change.position - downOrigin
            if (abs(fromDown.y) > touchSlop && (strictHorizontalAngle || abs(fromDown.y) > abs(fromDown.x))) {
                break
            }
            val isHorizontal = abs(fromDown.x) > touchSlop && abs(fromDown.x) > abs(fromDown.y)
            val isLeftward = fromDown.x < 0f
            if (isHorizontal) {
                if (strictHorizontalAngle && !ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(fromDown.x, fromDown.y)) break
                if (requireLeftwardStart && !isLeftward) break
                if (!canStartDrag()) break
                draggingPanel = true
                onDragStarted()
                change.consume()
                val postSlopX = fromDown.x - (if (fromDown.x > 0f) touchSlop else -touchSlop)
                onDelta(postSlopX)
            }
        } else {
            change.consume()
            onDelta(delta.x)
        }
    }
}
