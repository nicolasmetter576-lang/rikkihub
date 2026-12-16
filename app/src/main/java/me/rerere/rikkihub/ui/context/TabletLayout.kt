package me.rerere.rikkihub.ui.context

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import kotlinx.serialization.json.Json
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.rememberLifecycleOwner
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.pages.chat.board.LocalTabletBoardHost
import me.rerere.rikkihub.ui.pages.chat.drawerLayer
import me.rerere.rikkihub.ui.theme.*
import kotlin.math.roundToInt

internal data class PaneBounds(val start: Int, val end: Int, val gap: Int = 0) {
    fun divider(width: Int, rail: Int, ratio: Float) =
        (rail + ((width - rail - gap) * ratio).roundToInt()).coerceIn(start, end)
}

internal fun paneBounds(width: Int, density: Float, fontScale: Float, fold: IntRange? = null): PaneBounds? {
    val extra = ((fontScale - 1f).coerceIn(0f, 1f) * 72f)
    val minLeft = ((58 + 376 + extra) * density).roundToInt()
    val maxLeft = width - ((400 + extra) * density).roundToInt()
    if (width < (840 * density).roundToInt() || maxLeft < minLeft) return null
    return when {
        fold == null -> PaneBounds(minLeft, maxLeft)
        fold.first >= minLeft && fold.last <= maxLeft -> PaneBounds(fold.first, fold.first, fold.last - fold.first)
        else -> null
    }
}

@Composable
internal fun TabletLayout(tablet: TabletState, content: @Composable () -> Unit) {
    val session = tablet.session
    val chat = tablet.activeChatId
    val ready = session.loaded
    val registry = LocalSaveableStateRegistry.current
    val recoveryKey = "tablet.editor.recovery"
    // Read before the first measurement can activate the current chat, even when preferences are warm.
    val restored = remember(registry, session) {
        (registry?.consumeRestored(recoveryKey) as? String)?.let {
            runCatching { Json.decodeFromString<TabletEditorRecovery>(it) }.getOrNull()
        }
    }
    if (session.owner == null && restored != null) session.recovery = restored
    DisposableEffect(registry, tablet) {
        val provider = registry?.registerProvider(recoveryKey) {
            val file = tablet.page as? MaterialPage.File
            if (file != null && tablet.editor?.needsRecovery == true) {
                Json.encodeToString(TabletEditorRecovery(file, session.materialOwner?.toString()))
            } else null
        }
        onDispose { provider?.unregister() }
    }
    val hinge = currentWindowAdaptiveInfo().windowPosture.hingeList.firstOrNull {
        it.isVertical && (it.isSeparating || it.isOccluding)
    }?.bounds
    val safe = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
    val density = LocalDensity.current
    val left = safe.getLeft(density, LayoutDirection.Ltr)
    val fold = hinge?.let { (it.left.roundToInt() - left)..(it.right.roundToInt() - left) }
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(safe)) {
        val width = constraints.maxWidth
        val bounds = paneBounds(width, density.density, density.fontScale, fold)
        val usable = maxWidth >= 600.dp && maxHeight >= 440.dp
        val enabled = usable || session.recovery != null || session.owner != null && session.stack.isNotEmpty()
        val board = tablet.board
        val route = chat != null
        // Width, placement and the drawer must use one window measurement, including on the threshold frame.
        tablet.enabled = enabled
        tablet.wide = usable && bounds != null
        if (chat != null && ready && enabled && session.owner != chat) session.activate(chat)
        val boardDisplayed = tablet.shown && tablet.page == MaterialPage.Board
        val boardVisible = boardDisplayed && tablet.rightVisible && !tablet.overlay && !tablet.leaving
        val rightBack = tablet.rightBack
        SideEffect {
            board.activeConversationId = chat
            board.displayed = boardDisplayed
            board.visible = boardVisible
            board.backEnabled = rightBack
            if (!tablet.rightVisible) board.rightFocused = false
            board.onOpen = if (enabled && route) ({ tablet.open(MaterialPage.Board) }) else null
            board.onClose = { if (tablet.page == MaterialPage.Board) tablet.close() }
        }
        val split = tablet.split && bounds != null
        val rail = with(density) { 58.dp.roundToPx() }
        val intendedRatio = session.preferences.ratio
        val drag = remember(width, intendedRatio, split) { mutableFloatStateOf(intendedRatio) }
        val preview = remember(drag) { mutableFloatStateOf(intendedRatio) }
        val leftVisible = !route || tablet.chatVisible
        val rightVisible = tablet.rightVisible
        val showContent = tablet.page != null && ready
        val mainOwner = rememberLifecycleOwner(when {
            leftVisible -> Lifecycle.State.RESUMED
            rightVisible && tablet.page == MaterialPage.Board -> Lifecycle.State.STARTED
            else -> Lifecycle.State.CREATED
        })
        val paneOwner = rememberLifecycleOwner(if (rightVisible) Lifecycle.State.RESUMED else Lifecycle.State.CREATED)
        val hideActions = tablet.overlay
        val rightKey = tablet.page
        val distance = with(density) { 22.dp.toPx() }
        val enter = remember(rightKey, rightVisible, split) { Animatable(if (rightVisible) 0f else 1f) }
        LaunchedEffect(enter) {
            if (rightVisible) enter.animateTo(1f, tween(190, easing = FastOutSlowInEasing))
        }
        val leftMotion = remember(leftVisible, split) { Animatable(if (leftVisible && enabled) 0f else 1f) }
        LaunchedEffect(leftMotion) {
            if (leftVisible) leftMotion.animateTo(1f, tween(190, easing = FastOutSlowInEasing))
        }
        CompositionLocalProvider(LocalTablet provides tablet, LocalTabletBoardHost provides board) {
            Layout(
                modifier = Modifier.fillMaxSize(),
                content = {
                    Box(Modifier.graphicsLayer {
                        translationX = if (enabled && route) distance * (1f - leftMotion.value) * (if (split) 1f else -.6f) else 0f
                    }.pane(leftVisible, "tablet_navigation") {
                        if (split && !hideActions) session.right = false
                    }) {
                        CompositionLocalProvider(LocalLifecycleOwner provides mainOwner) { content() }
                    }
                    if (showContent) {
                        Box(Modifier.graphicsLayer {
                            val progress = enter.value
                            val exit = tablet.departure.value
                            alpha = (.76f + .24f * progress) * (.4f + .6f * exit)
                            translationX = distance * ((1f - progress) * (if (split) 1f else 1.5f) + (1f - exit))
                        }.pane(rightVisible, "tablet_material") {
                            if (split) session.right = true
                        }.onFocusChanged { board.rightFocused = it.hasFocus }.focusGroup()) {
                            CompositionLocalProvider(LocalLifecycleOwner provides paneOwner) {
                                BackHandler(tablet.rightBack) { tablet.close() }
                                TabletMaterial(tablet, tablet.page!!)
                            }
                        }
                    }
                    if (split && bounds.start < bounds.end) {
                        DividerHandle(width, rail, bounds, drag, preview, session::resize)
                    }
                },
            ) { children, limits ->
                val w = limits.maxWidth
                val h = limits.maxHeight
                val divider = if (split) bounds.divider(w, rail, drag.floatValue) else w
                val rightX = if (split) divider + bounds.gap else 0
                val single = if (fold == null || split || !route) 0 to w
                    else if (fold.first >= w - fold.last) 0 to fold.first else fold.last to w - fold.last
                val start = single.first
                val main = children[0].measure(Constraints.fixed(if (split) divider else single.second, h))
                val material = if (showContent) children[1].measure(
                    Constraints.fixed(if (split) w - rightX else single.second, h)
                ) else null
                val handle = children.getOrNull(2)?.measure(Constraints.fixed(48.dp.roundToPx(), h))
                layout(w, h) {
                    if (leftVisible) main.place(start, 0)
                    if (rightVisible) material?.place(if (split) rightX else start, 0)
                    if (handle != null && bounds != null) {
                        handle.placeWithLayer(divider - handle.width / 2, 0) {
                            translationX = (bounds.divider(w, rail, preview.floatValue) - divider).toFloat()
                            alpha = enter.value * tablet.departure.value
                        }
                    }
                }
            }
        }
    }
}

private fun Modifier.pane(visible: Boolean, tag: String, onUse: () -> Unit): Modifier =
    fillMaxSize().clipToBounds().testTag(tag).then(
        if (visible) Modifier.pointerInput(onUse) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                onUse()
            }
        } else Modifier.focusProperties { canFocus = false }.clearAndSetSemantics { hideFromAccessibility() }
    )

@Composable
private fun DividerHandle(
    width: Int, rail: Int, bounds: PaneBounds, drag: MutableFloatState, preview: MutableFloatState, commit: (Float) -> Unit,
) {
    val description = stringResource(R.string.tablet_resize)
    val reset = stringResource(R.string.tablet_reset)
    val available = (width - rail).toFloat()
    val range = (bounds.start - rail) / available..(bounds.end - rail) / available
    val line = MaterialTheme.colorScheme.outlineVariant
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val primary = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()
    var active by remember { mutableStateOf(false) }
    fun adjust(value: Float) {
        drag.floatValue = value.coerceIn(range)
        preview.floatValue = drag.floatValue
        commit(drag.floatValue)
    }
    Box(contentAlignment = Alignment.Center) {
        Box(Modifier.width(1.dp).fillMaxHeight().background(if (active) primary else line))
        Box(Modifier.fillMaxHeight().windowInsetsPadding(
            WindowInsets.ime.union(WindowInsets.systemBars).only(WindowInsetsSides.Vertical)
        ), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(48.dp, 84.dp).testTag("tablet_divider")
                    .semantics {
                        contentDescription = description
                        progressBarRangeInfo = ProgressBarRangeInfo(drag.floatValue.coerceIn(range), range)
                        setProgress { adjust(it); true }
                        customActions = listOf(CustomAccessibilityAction(reset) { commit(.46f); true })
                    }
                    .onKeyEvent {
                        if (it.type != KeyEventType.KeyDown) return@onKeyEvent false
                        when (it.key) {
                            Key.DirectionLeft -> adjust(drag.floatValue.coerceIn(range) - .02f)
                            Key.DirectionRight -> adjust(drag.floatValue.coerceIn(range) + .02f)
                            Key.Enter -> commit(.46f)
                            else -> return@onKeyEvent false
                        }
                        true
                    }.focusable()
                    .pointerInput(width, bounds, drag) {
                        var reflow: kotlinx.coroutines.Job? = null
                        var before = 0f
                        var position = 0f
                        detectHorizontalDragGestures(
                            onDragStart = {
                                active = true
                                before = drag.floatValue
                                position = bounds.divider(width, rail, before).toFloat()
                            },
                            onDragCancel = {
                                reflow?.cancel()
                                active = false
                                drag.floatValue = before
                                preview.floatValue = before
                            },
                            onDragEnd = {
                                reflow?.cancel()
                                active = false
                                adjust(preview.floatValue)
                            },
                        ) { change, delta ->
                            change.consume()
                            position += delta
                            preview.floatValue = ((position - rail) / available).coerceIn(range)
                            // Only the guide layer moves with the finger. Reflow text on a pause or release, never on every pointer sample.
                            reflow?.cancel()
                            reflow = scope.launch {
                                delay(220)
                                drag.floatValue = preview.floatValue
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(if (active) 5.dp else 3.dp, 60.dp)
                    .background(if (active) primary else ink.copy(alpha = .42f), RoundedCornerShape(4.dp)))
            }
        }
    }
}

@Composable
internal fun BoxScope.TabletRail(visible: Boolean, onMenu: () -> Unit) {
    val progress = animateFloatAsState(
        if (visible) 1f else 0f, tween(190, easing = FastOutSlowInEasing), label = "tabletRail",
    )
    val onScreen by remember { derivedStateOf { progress.value > 0f } }
    if (!visible && !onScreen) return
    val surface = LocalFinishes.current
    Box(
        Modifier.align(AbsoluteAlignment.TopLeft).width(58.dp).fillMaxHeight()
            .then(if (visible) Modifier.background(surface.linen) else Modifier)
            .graphicsLayer {
                translationX = -12.dp.toPx() * (1f - progress.value)
                alpha = progress.value
            }
            .drawerLayer(visible),
    ) {
        if (!visible) return@Box
        val nav = LocalNavController.current
        BoxWithConstraints(
            Modifier.fillMaxSize().background(surface.linen)
                .systemBarsPadding().imePadding().padding(vertical = 4.dp).testTag("tablet_rail"),
        ) {
            val controls = 48.dp * 4
            val spacing = ((maxHeight - controls) / 4).coerceIn(0.dp, 10.dp)
            Column(
                Modifier.fillMaxSize().then(
                    if (maxHeight < controls) Modifier.verticalScroll(rememberScrollState()) else Modifier
                ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                IconButton(onClick = onMenu, modifier = Modifier.testTag("tablet_chats")) {
                    TitleGlyph(Glyphs.Menu, stringResource(R.string.setting_page_tools_category_conversation))
                }
                IconButton(onClick = { nav.navigate(Screen.MessageSearch) }) {
                    TitleGlyph(Glyphs.Find, stringResource(R.string.chat_page_search_chats))
                }
                IconButton(onClick = { nav.navigate(Screen.Assistant) }) {
                    TitleGlyph(Glyphs.AssistantSpecialists, stringResource(R.string.setting_page_assistant))
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { nav.navigate(Screen.Setting) }) { TitleGlyph(Glyphs.Settings) }
            }
        }
    }
}
