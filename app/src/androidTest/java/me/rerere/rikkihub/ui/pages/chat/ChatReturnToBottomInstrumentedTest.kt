package me.rerere.rikkihub.ui.pages.chat

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.max
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.utils.plus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose regression suite for chat return-to-bottom positioning:
 * - background resume with new messages & replyAnchorIds
 * - async content expansion after bottom restore (both enableAutoScroll modes)
 * - user drag release + manual drag-back re-pin + enableAutoScroll=false stream guard + remount catch-up
 * - 48.dp afterContentPadding dead zone & unmeasured/preview bottom pause
 * - viewport width shrink reflow follow + text selection guard + IME scroll guard
 * - transient draftOwner handover preserving LazyListState
 */
@RunWith(AndroidJUnit4::class)
class ChatReturnToBottomInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation
    private lateinit var scenario: ActivityScenario<RouteActivity>
    private var activity: RouteActivity? = null

    @Volatile private var rootOrigin: Offset = Offset.Zero
    @Volatile private var rootSize: Size = Size.Zero
    @Volatile private var touchSlopPx: Float = 24f
    @Volatile private var densityVal: Float = 2.625f
    @Volatile private var mounted: Boolean = false
    @Volatile private var mountToken: Int = 0

    private class FakeLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Before
    fun setUp() {
        mounted = false
        rootSize = Size.Zero
        runCatching { automation.executeShellCommand("cmd statusbar collapse").close() }
        scenario = ActivityScenario.launch(Intent(instrumentation.targetContext, RouteActivity::class.java))
    }

    @After
    fun tearDown() {
        activity?.let { instrumentation.runOnMainSync { it.finish() } }
    }

    private fun mountContent(content: @Composable () -> Unit) {
        val token = ++mountToken
        mounted = false
        rootSize = Size.Zero
        repeat(6) { attempt ->
            if (mounted && rootSize.width > 100f && rootSize.height > 100f) {
                SystemClock.sleep(250)
                if (mounted) return@repeat
            }
            val slotKey = token * 10 + attempt
            val applied = runCatching {
                scenario.onActivity { act ->
                    activity = act
                    act.setContent {
                        key(slotKey) {
                            DisposableEffect(slotKey) {
                                onDispose {
                                    if (mountToken == token) mounted = false
                                }
                            }
                            RikkihubTheme {
                                touchSlopPx = LocalViewConfiguration.current.touchSlop
                                densityVal = LocalDensity.current.density
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .safeDrawingPadding()
                                        .onGloballyPositioned { coords ->
                                            if (mountToken == token) {
                                                rootOrigin = coords.positionOnScreen()
                                                rootSize = coords.size.toSize()
                                                mounted = true
                                            }
                                        },
                                ) {
                                    content()
                                }
                            }
                        }
                    }
                }
            }.isSuccess
            if (!applied) {
                runCatching { scenario.close() }
                SystemClock.sleep(200)
                scenario = ActivityScenario.launch(Intent(instrumentation.targetContext, RouteActivity::class.java))
                return@repeat
            }
            val deadline = SystemClock.uptimeMillis() + 4_000
            while (SystemClock.uptimeMillis() < deadline && (!mounted || rootSize.width <= 100f)) {
                SystemClock.sleep(80)
            }
        }
        assertTrue("Fixture failed to mount: size=$rootSize", mounted && rootSize.width > 100f)
        SystemClock.sleep(200)
    }

    private fun screenX(fraction: Float): Float = rootOrigin.x + rootSize.width * fraction
    private fun screenY(fraction: Float): Float = rootOrigin.y + rootSize.height * fraction

    private fun sendTouch(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            automation.injectInputEvent(ev, true)
        } finally {
            ev.recycle()
        }
    }

    private fun sendDrag(
        startX: Float,
        startY: Float,
        dxPerStep: Float,
        dyPerStep: Float,
        steps: Int,
        stepMs: Long = 16L,
    ) {
        val downTime = SystemClock.uptimeMillis()
        var now = downTime
        sendTouch(downTime, now, MotionEvent.ACTION_DOWN, startX, startY)
        var x = startX
        var y = startY
        repeat(steps) {
            now += stepMs
            x += dxPerStep
            y += dyPerStep
            SystemClock.sleep(stepMs)
            sendTouch(downTime, now, MotionEvent.ACTION_MOVE, x, y)
        }
        SystemClock.sleep(stepMs)
        sendTouch(downTime, now + stepMs, MotionEvent.ACTION_UP, x, y)
    }

    private fun waitUntil(timeoutMs: Long = 3_500L, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            var matched = false
            instrumentation.runOnMainSync { matched = predicate() }
            if (matched) return true
            SystemClock.sleep(40)
        }
        var last = false
        instrumentation.runOnMainSync { last = predicate() }
        return last
    }

    private fun makeNodes(count: Int, prefix: String = "msg"): List<MessageNode> =
        List(count) { i -> MessageNode(messages = listOf(UIMessage.user("$prefix-$i"))) }

    @Composable
    private fun chatPadding(): PaddingValues =
        PaddingValues(horizontal = AppSpacing.sm, vertical = AppSpacing.md) + PaddingValues(bottom = 32.dp)

    @Test
    fun backgroundResumeAtBottomWithNewMessagesAndReplyAnchorsLandsAtNewestBottom() {
        val draftScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 1L, "")
            val draft = ChatDraft(draftScope, owner)
            val mainAnchor = "main/"
            val initialNodes = makeNodes(30)
            val replyAnchorIds = setOf(initialNodes[5].id)

            var observedNodes by mutableStateOf(initialNodes)
            var liveNodes = initialNodes
            var lastMainAnchor: String? = null
            val chatListInitialized = true

            val lifecycleOwner = FakeLifecycleOwner()
            instrumentation.runOnMainSync {
                lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
            }
            lateinit var listState: LazyListState
            lateinit var reading: ChatReadingPosition

            mountContent {
                listState = rememberLazyListState()
                reading = remember(listState, draft) { ChatReadingPosition(listState) }
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                    LifecycleResumeEffect(draft, mainAnchor, listState) {
                        val branchSwitched = lastMainAnchor != null && lastMainAnchor != mainAnchor
                        lastMainAnchor = mainAnchor
                        val position = draft.positions[mainAnchor]
                        val anchor = draft.anchors[mainAnchor]
                        when (
                            val action = resolveChatResumeAction(
                                position = position,
                                anchor = anchor,
                                nodes = liveNodes,
                                replyAnchorIds = replyAnchorIds,
                                branchSwitched = branchSwitched,
                                chatListInitialized = chatListInitialized,
                                nodeId = null,
                                loading = false,
                            )
                        ) {
                            ChatResumeAction.None -> Unit
                            ChatResumeAction.ScrollToBottom -> {
                                reading.requestScrollToBottom(liveNodes.size + 5, minItems = liveNodes.size + 1)
                            }
                            is ChatResumeAction.RestorePosition -> {
                                reading.releaseBottomPin(suppressCurrentLayout = true)
                                listState.requestScrollToItem(action.index, action.offset)
                            }
                            is ChatResumeAction.RestoreLegacyAnchor -> {
                                reading.releaseBottomPin(suppressCurrentLayout = true)
                                listState.requestScrollToItem(action.index, action.offset)
                            }
                            is ChatResumeAction.JumpToIndex -> {
                                reading.releaseBottomPin(suppressCurrentLayout = true)
                                listState.requestScrollToItem(action.index)
                            }
                        }
                        onPauseOrDispose {
                            val index = listState.firstVisibleItemIndex
                            val visible = listState.layoutInfo.visibleItemsInfo
                            val key = visible.firstOrNull { it.index == index }?.key
                            val first = observedNodes.getOrNull(index)
                            val atBottom = listState.isAtChatBottom() ||
                                reading.settlingToBottom ||
                                (visible.isEmpty() && reading.pinnedToBottom)
                            if (first != null && first.id == key) {
                                val current = ChatDraft.Position(
                                    first.id,
                                    first.currentMessage.id,
                                    listState.firstVisibleItemScrollOffset,
                                    atBottom,
                                )
                                draft.savePosition(mainAnchor, index, reading.saved(current))
                            } else if (atBottom && observedNodes.isNotEmpty()) {
                                val last = observedNodes.last()
                                draft.savePosition(
                                    mainAnchor,
                                    observedNodes.lastIndex,
                                    ChatDraft.Position(last.id, last.currentMessage.id, 0, atBottom = true),
                                )
                            }
                            reading.cancel()
                        }
                    }

                    Box(Modifier.fillMaxSize()) {
                        FollowChatTail(
                            state = listState,
                            streaming = false,
                            autoScrollStreaming = true,
                            reading = reading,
                        )
                        LazyColumn(
                            state = listState,
                            contentPadding = chatPadding(),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            itemsIndexed(observedNodes, key = { _, n -> n.id }) { idx, _ ->
                                Box(Modifier.fillMaxWidth().height(96.dp)) { Text("Message #$idx") }
                            }
                            item(key = "ScrollBottomKey") {
                                Spacer(Modifier.fillMaxWidth().height(5.dp))
                            }
                        }
                    }
                }
            }

            assertTrue(
                "Initial mount should land at bottom of 30 messages",
                waitUntil { !listState.canScrollForward && listState.layoutInfo.totalItemsCount == 31 },
            )

            // Simulate backgrounding (ON_PAUSE -> ON_STOP)
            instrumentation.runOnMainSync {
                lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
            }
            SystemClock.sleep(150)

            assertNull("Paused at bottom must clear anchors[\"main/\"]", draft.anchors[mainAnchor])
            assertNull("Paused at bottom with no unsent text must not persist empty snapshot", draft.snapshot(null))

            // Background adds 5 tall messages while observedNodes still holds stale 30-item snapshot during ON_START/ON_RESUME.
            val updatedNodes = initialNodes + makeNodes(5, prefix = "bg")
            liveNodes = updatedNodes
            instrumentation.runOnMainSync {
                lifecycleOwner.registry.currentState = Lifecycle.State.STARTED
                // Same-stack ON_RESUME before recomposition delivers updated observedNodes, then observed catches up.
                lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
                observedNodes = updatedNodes
            }

            assertTrue(
                "Resume with 5 new background messages & replyAnchorIds must settle at newest bottom (index 34 + sentinel)",
                waitUntil {
                    val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                    listState.layoutInfo.totalItemsCount == 36 &&
                        !listState.canScrollForward &&
                        lastVisible == 35
                },
            )
            assertNull(draft.anchors[mainAnchor])
            assertNull(draft.snapshot(null))
        } finally {
            draftScope.cancel()
        }
    }

    @Test
    fun asyncContentExpansionAfterBottomRestoreSettlesInBothAutoScrollModes() {
        for (autoScroll in listOf(true, false)) {
            var expanded by mutableStateOf(false)
            lateinit var listState: LazyListState
            lateinit var reading: ChatReadingPosition

            mountContent {
                listState = rememberLazyListState()
                reading = remember(listState, autoScroll) { ChatReadingPosition(listState) }
                Box(Modifier.fillMaxSize()) {
                    FollowChatTail(
                        state = listState,
                        streaming = false,
                        autoScrollStreaming = autoScroll,
                        reading = reading,
                    )
                    LazyColumn(
                        state = listState,
                        contentPadding = chatPadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(24) { idx ->
                            val isLast = idx == 23
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .animateContentSize()
                                    .height(if (isLast && expanded) 900.dp else 120.dp),
                            ) {
                                Text("Async item #$idx")
                            }
                        }
                        item(key = "ScrollBottomKey") {
                            Spacer(Modifier.fillMaxWidth().height(5.dp))
                        }
                    }
                }
            }

            instrumentation.runOnMainSync {
                reading.requestScrollToBottom(25, minItems = 25)
            }
            assertTrue(
                "autoScroll=$autoScroll should reach bottom before expansion",
                waitUntil { !listState.canScrollForward && listState.isAtChatBottom() },
            )

            SystemClock.sleep(150)
            instrumentation.runOnMainSync { expanded = true }

            val minExpandedPx = (800f * densityVal).toInt()
            assertTrue(
                "autoScroll=$autoScroll must settle back to bottom after 120dp -> 900dp async expansion",
                waitUntil(timeoutMs = 4_000L) {
                    val visible = listState.layoutInfo.visibleItemsInfo
                    val expandedSize = visible.firstOrNull { it.index == 23 }?.size ?: 0
                    val lastItem = visible.lastOrNull()
                    expandedSize >= minExpandedPx &&
                        !listState.canScrollForward &&
                        listState.isAtChatBottom() &&
                        lastItem?.index == 24
                },
            )
        }
    }

    @Test
    fun userDragUpThenBackToBottomRePinsAndAutoScrollOffGuardsStream() {
        // Subcase A: real drag up releases pin; subsequent growth doesn't yank; real drag back to bottom re-pins & follows stream.
        run {
            var lastHeight by mutableStateOf(160.dp)
            var streaming by mutableStateOf(false)
            lateinit var listState: LazyListState
            lateinit var reading: ChatReadingPosition

            mountContent {
                listState = rememberLazyListState()
                reading = remember(listState) { ChatReadingPosition(listState) }
                Box(Modifier.fillMaxSize()) {
                    FollowChatTail(
                        state = listState,
                        streaming = streaming,
                        autoScrollStreaming = true,
                        reading = reading,
                    )
                    LazyColumn(
                        state = listState,
                        contentPadding = chatPadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(20) { idx ->
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(if (idx == 19) lastHeight else 110.dp),
                            ) {
                                Text("Drag item #$idx")
                            }
                        }
                        item(key = "ScrollBottomKey") {
                            Spacer(Modifier.fillMaxWidth().height(5.dp))
                        }
                    }
                }
            }

            instrumentation.runOnMainSync { reading.requestScrollToBottom(25, minItems = 21) }
            assertTrue(waitUntil { !listState.canScrollForward && reading.pinnedToBottom })

            // Drag finger DOWN in mid-viewport to scroll list UP away from bottom.
            val step = max(12f, touchSlopPx * 0.8f)
            sendDrag(
                startX = screenX(0.5f),
                startY = screenY(0.35f),
                dxPerStep = 0f,
                dyPerStep = step,
                steps = 20,
            )
            assertTrue(
                "User drag up must release pinnedToBottom and leave bottom",
                waitUntil { !listState.isScrollInProgress && !reading.pinnedToBottom && listState.canScrollForward },
            )

            // Content grows while unpinned -> must NOT pull back to bottom.
            instrumentation.runOnMainSync { lastHeight = 760.dp }
            SystemClock.sleep(300)
            var stillAway = false
            instrumentation.runOnMainSync {
                stillAway = listState.canScrollForward && !reading.pinnedToBottom
            }
            assertTrue("Growth after user drag up must not yank back to bottom", stillAway)

            // Drag finger UP in mid-viewport to scroll back down to bottom.
            repeat(4) {
                var atEnd = false
                instrumentation.runOnMainSync { atEnd = listState.isAtChatBottom() && !listState.canScrollForward }
                if (!atEnd) {
                    sendDrag(
                        startX = screenX(0.5f),
                        startY = screenY(0.75f),
                        dxPerStep = 0f,
                        dyPerStep = -step * 1.5f,
                        steps = 22,
                    )
                    SystemClock.sleep(250)
                }
            }
            assertTrue(
                "Manually dragging back to bottom must re-pin reading.pinnedToBottom",
                waitUntil { !listState.isScrollInProgress && listState.isAtChatBottom() && reading.pinnedToBottom },
            )

            // Subsequent streaming expansion must auto-follow again.
            instrumentation.runOnMainSync {
                streaming = true
                lastHeight = 1_260.dp
            }
            val minStreamedPx = (1_100f * densityVal).toInt()
            assertTrue(
                "After manual drag-back re-pin, streaming growth must auto-follow to bottom",
                waitUntil {
                    val item19Size = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 19 }?.size ?: 0
                    item19Size >= minStreamedPx &&
                        !listState.canScrollForward &&
                        listState.isAtChatBottom()
                },
            )
        }

        // Subcase B: autoScrollStreaming=false + loading=true: send waits for minItems then stops settle; later stream growth & resize do NOT yank.
        run {
            var itemCount by mutableIntStateOf(20)
            var lastHeight by mutableStateOf(120.dp)
            var containerWidth by mutableStateOf<Dp?>(null)
            lateinit var listState: LazyListState
            lateinit var reading: ChatReadingPosition

            mountContent {
                listState = rememberLazyListState()
                reading = remember(listState) { ChatReadingPosition(listState) }
                val boxMod = if (containerWidth != null) Modifier.width(containerWidth!!).fillMaxSize() else Modifier.fillMaxSize()
                Box(boxMod) {
                    FollowChatTail(
                        state = listState,
                        streaming = true,
                        autoScrollStreaming = false,
                        reading = reading,
                    )
                    LazyColumn(
                        state = listState,
                        contentPadding = chatPadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(itemCount) { idx ->
                            val isLast = idx == itemCount - 1
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(if (isLast) lastHeight else 110.dp),
                            ) {
                                Text("Stream-off item #$idx")
                            }
                        }
                        item(key = "ScrollBottomKey") {
                            Spacer(Modifier.fillMaxWidth().height(5.dp))
                        }
                    }
                }
            }

            // Simulate send: minItems = N + 2 (N existing + 1 new user message + 1 ScrollBottomKey)
            instrumentation.runOnMainSync {
                reading.requestScrollToBottom(itemCount + 5, minItems = itemCount + 2)
                itemCount = 21
            }
            assertTrue(
                "Send with autoScrollStreaming=false must first land on new item then finish settle",
                waitUntil {
                    listState.layoutInfo.totalItemsCount == 22 &&
                        !listState.canScrollForward &&
                        !reading.settlingToBottom
                },
            )

            // Further streaming growth & viewport width change during streaming must NOT pull scroll down.
            instrumentation.runOnMainSync {
                lastHeight = 720.dp
                containerWidth = 280.dp
            }
            SystemClock.sleep(350)
            var stayedPut = false
            instrumentation.runOnMainSync {
                stayedPut = listState.canScrollForward && !reading.settlingToBottom
            }
            assertTrue(
                "With autoScrollStreaming=false, subsequent stream expansion & resize must not yank scroll",
                stayedPut,
            )
        }

        // Subcase C: remount FollowChatTail after long pause while streaming -> inherits pinnedToBottom and catches up.
        run {
            var mountTail by mutableStateOf(true)
            var lastHeight by mutableStateOf(120.dp)
            lateinit var listState: LazyListState
            lateinit var reading: ChatReadingPosition

            mountContent {
                listState = rememberLazyListState()
                reading = remember(listState) { ChatReadingPosition(listState) }
                Box(Modifier.fillMaxSize()) {
                    if (mountTail) {
                        FollowChatTail(
                            state = listState,
                            streaming = true,
                            autoScrollStreaming = true,
                            reading = reading,
                        )
                    }
                    LazyColumn(
                        state = listState,
                        contentPadding = chatPadding(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(20) { idx ->
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(if (idx == 19) lastHeight else 110.dp),
                            ) {
                                Text("Remount item #$idx")
                            }
                        }
                        item(key = "ScrollBottomKey") {
                            Spacer(Modifier.fillMaxWidth().height(5.dp))
                        }
                    }
                }
            }

            instrumentation.runOnMainSync { reading.requestScrollToBottom(25, minItems = 21) }
            assertTrue(waitUntil { !listState.canScrollForward && reading.pinnedToBottom })

            // Unmount FollowChatTail (e.g. entering preview/steward), call cancel() like ChatPage does, wait > 700ms & grow content.
            instrumentation.runOnMainSync {
                mountTail = false
                reading.cancel()
            }
            SystemClock.sleep(850)
            instrumentation.runOnMainSync { lastHeight = 720.dp }
            assertTrue(
                "Growth while FollowChatTail is unmounted must leave list away from bottom",
                waitUntil { listState.canScrollForward },
            )

            // Remount FollowChatTail -> must inherit reading.pinnedToBottom, refresh settle window, and catch up.
            instrumentation.runOnMainSync { mountTail = true }
            assertTrue(
                "Remounting FollowChatTail must inherit pinnedToBottom and catch up 600dp growth",
                waitUntil { !listState.canScrollForward && listState.isAtChatBottom() },
            )
        }
    }

    @Test
    fun pauseInside48dpDeadZoneAndUnmeasuredBottomPauseStillResumeAtBottom() {
        val draftScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            // Subcase A: pull back 24.dp inside 48.dp afterContentPadding dead zone -> pause -> +3 messages -> resume lands at bottom.
            run {
                val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 10L, "")
                val draft = ChatDraft(draftScope, owner)
                val mainAnchor = "main/"
                val initialNodes = makeNodes(20)
                var nodes by mutableStateOf(initialNodes)
                val lifecycleOwner = FakeLifecycleOwner()
                instrumentation.runOnMainSync {
                    lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
                }
                lateinit var listState: LazyListState
                lateinit var reading: ChatReadingPosition
                lateinit var scope: CoroutineScope

                mountContent {
                    listState = rememberLazyListState()
                    reading = remember(listState, draft) { ChatReadingPosition(listState) }
                    scope = rememberCoroutineScope()
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                        LifecycleResumeEffect(draft, mainAnchor, listState) {
                            when (
                                resolveChatResumeAction(
                                    position = draft.positions[mainAnchor],
                                    anchor = draft.anchors[mainAnchor],
                                    nodes = nodes,
                                    replyAnchorIds = emptySet(),
                                    branchSwitched = false,
                                    chatListInitialized = true,
                                    nodeId = null,
                                    loading = false,
                                )
                            ) {
                                ChatResumeAction.ScrollToBottom -> reading.requestScrollToBottom(nodes.size + 5, minItems = nodes.size + 1)
                                is ChatResumeAction.RestorePosition -> {}
                                is ChatResumeAction.RestoreLegacyAnchor -> {}
                                is ChatResumeAction.JumpToIndex -> {}
                                ChatResumeAction.None -> Unit
                            }
                            onPauseOrDispose {
                                val index = listState.firstVisibleItemIndex
                                val visible = listState.layoutInfo.visibleItemsInfo
                                val key = visible.firstOrNull { it.index == index }?.key
                                val first = nodes.getOrNull(index)
                                val atBottom = listState.isAtChatBottom() ||
                                    reading.settlingToBottom ||
                                    (visible.isEmpty() && reading.pinnedToBottom)
                                if (first != null && first.id == key) {
                                    draft.savePosition(
                                        mainAnchor,
                                        index,
                                        reading.saved(
                                            ChatDraft.Position(
                                                first.id,
                                                first.currentMessage.id,
                                                listState.firstVisibleItemScrollOffset,
                                                atBottom,
                                            ),
                                        ),
                                    )
                                }
                                reading.cancel()
                            }
                        }

                        Box(Modifier.fillMaxSize()) {
                            FollowChatTail(listState, streaming = false, reading = reading)
                            LazyColumn(
                                state = listState,
                                contentPadding = chatPadding(),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                itemsIndexed(nodes, key = { _, n -> n.id }) { idx, _ ->
                                    Box(Modifier.fillMaxWidth().height(96.dp)) { Text("DeadZone #$idx") }
                                }
                                item(key = "ScrollBottomKey") {
                                    Spacer(Modifier.fillMaxWidth().height(5.dp))
                                }
                            }
                        }
                    }
                }

                assertTrue(waitUntil { !listState.canScrollForward })

                // Pull back 24.dp inside the 48.dp afterContentPadding dead zone after initial settle finishes.
                val pullBackPx = 24f * densityVal
                instrumentation.runOnMainSync {
                    reading.finishBottomSettle()
                    scope.launch { listState.scrollBy(-pullBackPx) }
                }
                assertTrue(
                    "Inside 48dp dead zone: canScrollForward must be true while isAtChatBottom() is true",
                    waitUntil { !listState.isScrollInProgress && listState.canScrollForward && listState.isAtChatBottom() },
                )

                // Pause inside dead zone -> add 3 messages -> resume.
                instrumentation.runOnMainSync {
                    lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
                }
                SystemClock.sleep(100)
                assertEquals(true, draft.positions[mainAnchor]?.atBottom)
                assertNull(draft.anchors[mainAnchor])

                instrumentation.runOnMainSync {
                    nodes = initialNodes + makeNodes(3, prefix = "new")
                    lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
                }
                assertTrue(
                    "Resuming after pause in 48dp dead zone must land at newest bottom",
                    waitUntil {
                        listState.layoutInfo.totalItemsCount == 24 &&
                            !listState.canScrollForward &&
                            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index == 23
                    },
                )
            }

            // Subcase B: mid-thread pause writes stale mid anchor -> sync requestScrollToBottom + immediate pause before measure
            // AND previewMode unmount (visibleItemsInfo.isEmpty() && pinnedToBottom) pause both clear stale anchor & resume at bottom.
            run {
                val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 11L, "")
                val draft = ChatDraft(draftScope, owner)
                val mainAnchor = "main/"
                val nodes = makeNodes(24)
                val lifecycleOwner = FakeLifecycleOwner()
                instrumentation.runOnMainSync {
                    lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
                }
                lateinit var listState: LazyListState
                lateinit var reading: ChatReadingPosition

                mountContent {
                    listState = rememberLazyListState()
                    reading = remember(listState, draft) { ChatReadingPosition(listState) }
                    CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                        LifecycleResumeEffect(draft, mainAnchor, listState) {
                            when (
                                val action = resolveChatResumeAction(
                                    position = draft.positions[mainAnchor],
                                    anchor = draft.anchors[mainAnchor],
                                    nodes = nodes,
                                    replyAnchorIds = emptySet(),
                                    branchSwitched = false,
                                    chatListInitialized = true,
                                    nodeId = null,
                                    loading = false,
                                )
                            ) {
                                ChatResumeAction.ScrollToBottom -> reading.requestScrollToBottom(nodes.size + 5, minItems = nodes.size + 1)
                                is ChatResumeAction.RestorePosition -> {
                                    reading.releaseBottomPin(suppressCurrentLayout = true)
                                    listState.requestScrollToItem(action.index, action.offset)
                                }
                                is ChatResumeAction.RestoreLegacyAnchor -> listState.requestScrollToItem(action.index, action.offset)
                                is ChatResumeAction.JumpToIndex -> listState.requestScrollToItem(action.index)
                                ChatResumeAction.None -> Unit
                            }
                            onPauseOrDispose {
                                val index = listState.firstVisibleItemIndex
                                val visible = listState.layoutInfo.visibleItemsInfo
                                val key = visible.firstOrNull { it.index == index }?.key
                                val first = nodes.getOrNull(index)
                                val visibleEmpty = visible.isEmpty()
                                val atBottom = listState.isAtChatBottom() ||
                                    reading.settlingToBottom ||
                                    (visibleEmpty && reading.pinnedToBottom)
                                if (first != null && first.id == key) {
                                    draft.savePosition(
                                        mainAnchor,
                                        index,
                                        reading.saved(
                                            ChatDraft.Position(
                                                first.id,
                                                first.currentMessage.id,
                                                listState.firstVisibleItemScrollOffset,
                                                atBottom,
                                            ),
                                        ),
                                    )
                                } else if (atBottom && nodes.isNotEmpty()) {
                                    val last = nodes.last()
                                    draft.savePosition(
                                        mainAnchor,
                                        nodes.lastIndex,
                                        ChatDraft.Position(last.id, last.currentMessage.id, 0, atBottom = true),
                                    )
                                }
                                reading.cancel()
                            }
                        }

                        Box(Modifier.fillMaxSize()) {
                            FollowChatTail(listState, streaming = false, reading = reading)
                            LazyColumn(
                                state = listState,
                                contentPadding = chatPadding(),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                itemsIndexed(nodes, key = { _, n -> n.id }) { idx, _ ->
                                    Box(Modifier.fillMaxWidth().height(96.dp)) { Text("Unmeasured #$idx") }
                                }
                                item(key = "ScrollBottomKey") {
                                    Spacer(Modifier.fillMaxWidth().height(5.dp))
                                }
                            }
                        }
                    }
                }

                // 1) Scroll to mid-thread (index 2) and pause -> writes stale mid anchor.
                instrumentation.runOnMainSync {
                    reading.releaseBottomPin(suppressCurrentLayout = true)
                    listState.requestScrollToItem(2, 10)
                }
                assertTrue(waitUntil { listState.firstVisibleItemIndex == 2 && listState.canScrollForward })
                instrumentation.runOnMainSync {
                    lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
                }
                assertEquals(false, draft.positions[mainAnchor]?.atBottom)
                assertEquals(2 to 10, draft.anchors[mainAnchor])

                // 2) Resume, synchronously requestScrollToBottom, and immediately pause before measure completes.
                instrumentation.runOnMainSync {
                    lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
                    reading.requestScrollToBottom(nodes.size + 5, minItems = nodes.size + 1)
                    lifecycleOwner.registry.currentState = Lifecycle.State.CREATED
                }
                assertEquals(
                    "Immediate pause during settlingToBottom must overwrite stale mid-thread record with atBottom=true",
                    true,
                    draft.positions[mainAnchor]?.atBottom,
                )
                assertNull(draft.anchors[mainAnchor])

                // 3) Unmeasured previewMode pause: fresh LazyListState mounted in previewMode (visibleItemsInfo truly empty)
                //    with a stale mid-thread record in draft and reading.pinnedToBottom == true (settling finished)
                //    must overwrite the stale mid-thread record with atBottom=true on ON_PAUSE and land at bottom on resume.
                run {
                    val previewOwner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 12L, "")
                    val previewDraft = ChatDraft(draftScope, previewOwner)
                    val previewNodes = makeNodes(20, prefix = "preview")
                    // Seed a stale mid-thread position before entering preview mode.
                    previewDraft.savePosition(
                        mainAnchor,
                        3,
                        ChatDraft.Position(previewNodes[3].id, previewNodes[3].currentMessage.id, 45, atBottom = false),
                    )
                    assertEquals(false, previewDraft.positions[mainAnchor]?.atBottom)

                    var inPreview by mutableStateOf(true)
                    val previewLifecycle = FakeLifecycleOwner()
                    instrumentation.runOnMainSync {
                        previewLifecycle.registry.currentState = Lifecycle.State.RESUMED
                    }
                    lateinit var previewListState: LazyListState
                    lateinit var previewReading: ChatReadingPosition

                    mountContent {
                        previewListState = rememberLazyListState()
                        previewReading = remember(previewListState, previewDraft) { ChatReadingPosition(previewListState) }
                        CompositionLocalProvider(LocalLifecycleOwner provides previewLifecycle) {
                            LifecycleResumeEffect(previewDraft, mainAnchor, previewListState) {
                                when (
                                    resolveChatResumeAction(
                                        position = previewDraft.positions[mainAnchor],
                                        anchor = previewDraft.anchors[mainAnchor],
                                        nodes = previewNodes,
                                        replyAnchorIds = emptySet(),
                                        branchSwitched = false,
                                        chatListInitialized = true,
                                        nodeId = null,
                                        loading = false,
                                    )
                                ) {
                                    ChatResumeAction.ScrollToBottom -> {
                                        previewReading.requestScrollToBottom(
                                            previewNodes.size + 5,
                                            minItems = previewNodes.size + 1,
                                        )
                                    }
                                    is ChatResumeAction.RestorePosition -> Unit
                                    is ChatResumeAction.RestoreLegacyAnchor -> Unit
                                    is ChatResumeAction.JumpToIndex -> Unit
                                    ChatResumeAction.None -> Unit
                                }
                                onPauseOrDispose {
                                    val index = previewListState.firstVisibleItemIndex
                                    val visible = previewListState.layoutInfo.visibleItemsInfo
                                    val key = visible.firstOrNull { it.index == index }?.key
                                    val first = previewNodes.getOrNull(index)
                                    val atBottom = previewListState.isAtChatBottom() ||
                                        previewReading.settlingToBottom ||
                                        (visible.isEmpty() && previewReading.pinnedToBottom)
                                    if (first != null && first.id == key) {
                                        previewDraft.savePosition(
                                            mainAnchor,
                                            index,
                                            previewReading.saved(
                                                ChatDraft.Position(
                                                    first.id,
                                                    first.currentMessage.id,
                                                    previewListState.firstVisibleItemScrollOffset,
                                                    atBottom,
                                                ),
                                            ),
                                        )
                                    } else if (atBottom && previewNodes.isNotEmpty()) {
                                        val last = previewNodes.last()
                                        previewDraft.savePosition(
                                            mainAnchor,
                                            previewNodes.lastIndex,
                                            ChatDraft.Position(last.id, last.currentMessage.id, 0, atBottom = true),
                                        )
                                    }
                                    previewReading.cancel()
                                }
                            }

                            if (!inPreview) {
                                Box(Modifier.fillMaxSize()) {
                                    FollowChatTail(previewListState, streaming = false, reading = previewReading)
                                    LazyColumn(
                                        state = previewListState,
                                        contentPadding = chatPadding(),
                                        verticalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.fillMaxSize(),
                                    ) {
                                        itemsIndexed(previewNodes, key = { _, n -> n.id }) { idx, _ ->
                                            Box(Modifier.fillMaxWidth().height(96.dp)) { Text("Preview-return #$idx") }
                                        }
                                        item(key = "ScrollBottomKey") {
                                            Spacer(Modifier.fillMaxWidth().height(5.dp))
                                        }
                                    }
                                }
                            } else {
                                Box(Modifier.fillMaxSize()) { Text("Preview mode active") }
                            }
                        }
                    }

                    // Mark pinnedToBottom=true with settling finished while LazyColumn has never mounted (visibleItemsInfo truly empty).
                    instrumentation.runOnMainSync {
                        previewReading.syncPinned(true)
                        previewReading.finishBottomSettle()
                    }
                    assertTrue(
                        "Unmounted LazyColumn must have truly empty visibleItemsInfo",
                        waitUntil {
                            previewListState.layoutInfo.visibleItemsInfo.isEmpty() &&
                                previewReading.pinnedToBottom &&
                                !previewReading.settlingToBottom
                        },
                    )

                    instrumentation.runOnMainSync {
                        previewLifecycle.registry.currentState = Lifecycle.State.CREATED
                    }
                    assertEquals(
                        "Paused with visibleItemsInfo.isEmpty() && pinnedToBottom must overwrite stale mid-thread record",
                        true,
                        previewDraft.positions[mainAnchor]?.atBottom,
                    )
                    assertNull(previewDraft.anchors[mainAnchor])

                    instrumentation.runOnMainSync {
                        inPreview = false
                        previewLifecycle.registry.currentState = Lifecycle.State.RESUMED
                    }
                    assertTrue(
                        "Resuming from empty-visible preview bottom pause must land at bottom",
                        waitUntil { !previewListState.canScrollForward && previewListState.isAtChatBottom() },
                    )
                }
            }
        } finally {
            draftScope.cancel()
        }
    }

    @Test
    fun viewportWidthShrinkSelectionGuardAndImeScrollKeepExpectedState() {
        var narrow by mutableStateOf(false)
        var fakeImeBottom by mutableIntStateOf(0)
        val longBody = "这是一段用于测试视口宽度缩窄后发生多行折行并显著撑高末条消息气泡高度的长文本内容。".repeat(28)
        lateinit var listState: LazyListState
        lateinit var reading: ChatReadingPosition
        lateinit var scope: CoroutineScope

        mountContent {
            listState = rememberLazyListState()
            reading = remember(listState) { ChatReadingPosition(listState) }
            scope = rememberCoroutineScope()
            val maxW = with(LocalDensity.current) { rootSize.width.toDp() }.coerceAtLeast(320.dp)
            val widthDp = if (narrow) (maxW * 0.45f).coerceAtLeast(150.dp) else maxW

            Box(Modifier.width(widthDp).fillMaxSize()) {
                FollowChatTail(
                    state = listState,
                    streaming = false,
                    autoScrollStreaming = true,
                    reading = reading,
                    imeBottomProvider = { fakeImeBottom },
                )
                LazyColumn(
                    state = listState,
                    contentPadding = chatPadding(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(18) { idx ->
                        if (idx == 17) {
                            Column(Modifier.fillMaxWidth()) { Text(longBody) }
                        } else {
                            Box(Modifier.fillMaxWidth().height(90.dp)) { Text("Width test #$idx") }
                        }
                    }
                    item(key = "ScrollBottomKey") {
                        Spacer(Modifier.fillMaxWidth().height(5.dp))
                    }
                }
            }
        }

        instrumentation.runOnMainSync { reading.requestScrollToBottom(25, minItems = 19) }
        assertTrue(waitUntil { !listState.canScrollForward && reading.pinnedToBottom })

        var wideWidth = 0
        var wideItem17Height = 0
        instrumentation.runOnMainSync {
            wideWidth = listState.layoutInfo.viewportSize.width
            wideItem17Height = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 17 }?.size ?: 0
        }
        assertTrue("Expected measured wide viewport and item 17", wideWidth > 0 && wideItem17Height > 0)

        // Shrink width without changing height (!loading) -> long text wraps taller -> FollowChatTail keeps bottom pinned.
        instrumentation.runOnMainSync { narrow = true }
        assertTrue(
            "Shrinking viewport width while pinned at bottom must follow text-wrap height growth to bottom",
            waitUntil(timeoutMs = 4_000L) {
                val visible = listState.layoutInfo.visibleItemsInfo
                val narrowItem17Height = visible.firstOrNull { it.index == 17 }?.size ?: 0
                listState.layoutInfo.viewportSize.width < wideWidth &&
                    narrowItem17Height > wideItem17Height &&
                    !listState.canScrollForward &&
                    listState.isAtChatBottom() &&
                    visible.lastOrNull()?.index == 18
            },
        )

        // Selection guard: active selection releases pin and blocks re-pinning until selection clears.
        val token = Any()
        instrumentation.runOnMainSync {
            reading.setTextSelectionActive(token, true)
        }
        assertTrue(
            "Active text selection must release pinnedToBottom and prevent re-pinning",
            waitUntil { reading.hasTextSelection && !reading.pinnedToBottom },
        )

        // Expand width back while selection is active -> must remain unpinned.
        instrumentation.runOnMainSync { narrow = false }
        SystemClock.sleep(250)
        var stillUnpinned = false
        instrumentation.runOnMainSync { stillUnpinned = reading.hasTextSelection && !reading.pinnedToBottom }
        assertTrue("While text selection is active, viewport changes must not re-pin", stillUnpinned)

        // Clear selection -> re-arming bottom settle works normally again.
        instrumentation.runOnMainSync {
            reading.setTextSelectionActive(token, false)
            reading.requestScrollToBottom(25, minItems = 19)
        }
        assertTrue(
            "After clearing text selection, bottom pinning and settle must work again",
            waitUntil { !reading.hasTextSelection && reading.pinnedToBottom && !listState.canScrollForward },
        )

        // IME scroll guard: cross-frame scroll coinciding with IME inset change must NOT interrupt active settle/pin.
        var imeScrolled = false
        var observedScrollingDuringIme = false
        instrumentation.runOnMainSync {
            reading.armBottomSettle()
            fakeImeBottom = 360
            scope.launch {
                listState.scroll {
                    scrollBy(-120f)
                    delay(60)
                    observedScrollingDuringIme = listState.isScrollInProgress
                }
                imeScrolled = true
            }
        }
        assertTrue(
            "IME-guarded scroll must suspend across frames with isScrollInProgress=true",
            waitUntil { imeScrolled && observedScrollingDuringIme },
        )
        assertTrue(
            "Programmatic scroll during IME inset transition must preserve settlingToBottom & pinnedToBottom and re-settle",
            waitUntil {
                !listState.isScrollInProgress &&
                    reading.settlingToBottom &&
                    reading.pinnedToBottom &&
                    !listState.canScrollForward
            },
        )

        // Once outside the 120ms IME guard window, a non-IME upward scroll MUST immediately release pin & settle.
        SystemClock.sleep(220)
        var nonImeScrolled = false
        instrumentation.runOnMainSync {
            reading.armBottomSettle()
            scope.launch {
                listState.scroll {
                    scrollBy(-240f)
                    delay(60)
                }
                nonImeScrolled = true
            }
        }
        assertTrue("Non-IME scroll must finish", waitUntil { nonImeScrolled })
        assertTrue(
            "Non-IME upward scroll outside guard window must release pinnedToBottom and settlingToBottom",
            waitUntil { !listState.isScrollInProgress && !reading.pinnedToBottom && !reading.settlingToBottom },
        )
    }

    @Test
    fun transientDraftOwnerHandoverPreservesLazyListState() {
        var ownerMatches by mutableStateOf(true)
        var mountCount by mutableIntStateOf(0)
        var disposedCount by mutableIntStateOf(0)
        lateinit var listState: LazyListState

        mountContent {
            // Mirrors ChatPage structure: chatListState is hoisted ABOVE the `if (!ownerMatches) return` guard.
            val hoistedState = rememberLazyListState()
            listState = hoistedState
            if (!ownerMatches) return@mountContent

            DisposableEffect(Unit) {
                mountCount++
                onDispose { disposedCount++ }
            }
            LazyColumn(
                state = hoistedState,
                contentPadding = chatPadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(40) { idx ->
                    Box(Modifier.fillMaxWidth().height(90.dp)) { Text("Handover #$idx") }
                }
            }
        }

        instrumentation.runOnMainSync { listState.requestScrollToItem(12, 30) }
        assertTrue(
            waitUntil {
                mountCount == 1 &&
                    listState.firstVisibleItemIndex == 12 &&
                    listState.firstVisibleItemScrollOffset == 30
            },
        )

        // Simulate transient draftOwner mismatch: verify LazyColumn actually disposes, then remounts with preserved state.
        instrumentation.runOnMainSync { ownerMatches = false }
        assertTrue("LazyColumn must dispose during transient draftOwner mismatch", waitUntil { disposedCount == 1 })
        instrumentation.runOnMainSync { ownerMatches = true }

        assertTrue(
            "Hoisted LazyListState must preserve scroll index & offset across remount",
            waitUntil {
                mountCount == 2 &&
                    listState.firstVisibleItemIndex == 12 &&
                    listState.firstVisibleItemScrollOffset == 30
            },
        )
    }
}
