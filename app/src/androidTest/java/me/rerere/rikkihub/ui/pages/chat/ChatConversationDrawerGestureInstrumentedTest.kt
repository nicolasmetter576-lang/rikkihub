package me.rerere.rikkihub.ui.pages.chat

import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.view.descendants
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlin.math.max
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.board.BoardDetent
import me.rerere.rikkihub.data.board.BoardLayout
import me.rerere.rikkihub.data.board.BoardPanel
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.BoardTemplates
import me.rerere.rikkihub.data.board.BoardMode
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.pages.chat.board.BoardDock
import me.rerere.rikkihub.ui.pages.chat.board.BoardMessage
import me.rerere.rikkihub.ui.pages.chat.board.BoardSheetLayer
import me.rerere.rikkihub.ui.pages.chat.board.BoardWebView
import me.rerere.rikkihub.ui.pages.chat.board.ChatBoard
import me.rerere.rikkihub.ui.pages.chat.board.LocalTabletBoardHost
import me.rerere.rikkihub.ui.pages.chat.board.TabletBoardHost
import me.rerere.rikkihub.ui.pages.chat.board.DockGestureCallbacks
import me.rerere.rikkihub.ui.pages.chat.board.boardDoubleTap
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.compose.koinInject

/**
 * Real-MotionEvent regression suite for ChatConversationDrawerHost, ChatWorkspaceFilesHost,
 * RTL physical edges, BoardWebView/BoardCreatePane blank-area double-tap exit, and touch pickup.
 */
@RunWith(AndroidJUnit4::class)
class ChatConversationDrawerGestureInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation
    private lateinit var scenario: ActivityScenario<RouteActivity>
    private var activity: RouteActivity? = null

    @Volatile private var rootOrigin: Offset = Offset.Zero
    @Volatile private var rootSize: Size = Size.Zero
    @Volatile private var touchSlopPx: Float = 24f
    @Volatile private var densityVal: Float = 2.625f
    @Volatile private var mounted: Boolean = false

    @Before
    fun setUp() {
        mounted = false
        rootSize = Size.Zero
        scenario = ActivityScenario.launch(Intent(instrumentation.targetContext, RouteActivity::class.java))
    }

    @After
    fun tearDown() {
        activity?.let { instrumentation.runOnMainSync { it.finish() } }
    }

    private fun mountContent(
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        content: @Composable () -> Unit,
    ) {
        mounted = false
        rootSize = Size.Zero
        repeat(6) {
            if (mounted && rootSize.width > 100f && rootSize.height > 100f) {
                SystemClock.sleep(300)
                if (mounted) return@repeat
            }
            val applied = runCatching {
                scenario.onActivity { act ->
                    activity = act
                    act.setContent {
                        DisposableEffect(Unit) {
                            onDispose { mounted = false }
                        }
                        RikkihubTheme {
                            CompositionLocalProvider(
                                LocalNavController provides Navigator(mutableListOf()),
                                LocalSettings provides Settings(),
                                LocalToaster provides rememberToasterState(),
                                LocalLayoutDirection provides layoutDirection,
                            ) {
                                touchSlopPx = LocalViewConfiguration.current.touchSlop
                                densityVal = LocalDensity.current.density
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .safeDrawingPadding()
                                        .onGloballyPositioned { coords ->
                                            rootOrigin = coords.positionOnScreen()
                                            rootSize = coords.size.toSize()
                                            mounted = true
                                        }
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
                SystemClock.sleep(100)
            }
        }
        assertTrue("Fixture failed to mount: size=$rootSize", mounted && rootSize.width > 100f)
        SystemClock.sleep(250)
    }

    private fun screenX(fraction: Float): Float = rootOrigin.x + rootSize.width * fraction
    private fun screenY(fraction: Float): Float = rootOrigin.y + rootSize.height * fraction
    private fun dpPx(dp: Float): Float = dp * densityVal
    /** Inside the bottom 200dp Android system-gesture exclusion zone right above the input inset. */
    private fun edgeBandY(): Float = rootOrigin.y + rootSize.height - dpPx(180f)

    private fun sendTouch(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            automation.injectInputEvent(ev, true)
        } finally {
            ev.recycle()
        }
    }

    private fun sendTap(x: Float, y: Float, jitterPx: Float = 0f) {
        val t0 = SystemClock.uptimeMillis()
        sendTouch(t0, t0, MotionEvent.ACTION_DOWN, x, y)
        if (jitterPx > 0f) {
            SystemClock.sleep(16)
            sendTouch(t0, t0 + 16L, MotionEvent.ACTION_MOVE, x + jitterPx, y + jitterPx)
            SystemClock.sleep(16)
            sendTouch(t0, t0 + 32L, MotionEvent.ACTION_UP, x + jitterPx, y + jitterPx)
        } else {
            SystemClock.sleep(16)
            sendTouch(t0, t0 + 16L, MotionEvent.ACTION_UP, x, y)
        }
    }

    private fun sendDrag(
        startX: Float,
        startY: Float,
        dxPerStep: Float,
        dyPerStep: Float,
        steps: Int,
        stepMs: Long = 16L,
        beforeUp: (() -> Unit)? = null,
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
        beforeUp?.invoke()
        SystemClock.sleep(stepMs)
        sendTouch(downTime, now + stepMs, MotionEvent.ACTION_UP, x, y)
    }

    private fun totalScrolledPx(state: LazyListState): Int {
        var result = 0
        instrumentation.runOnMainSync {
            val firstSize = state.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 1
            result = state.firstVisibleItemIndex * firstSize + state.firstVisibleItemScrollOffset
        }
        return result
    }

    @Test
    fun centerSlowVerticalScrollAndJitteredTapAndDiagonalDragAllWork() {
        val listState = LazyListState()
        var drawerOpen by mutableStateOf(false)
        var clickCount by mutableIntStateOf(0)
        var floatDragTotal by mutableIntStateOf(0)

        mountContent {
            ChatConversationDrawerHost(
                isOpen = drawerOpen,
                onOpenChange = { drawerOpen = it },
                canOpenByGesture = true,
                drawerContent = { visible ->
                    if (visible) Surface(Modifier.fillMaxSize()) { Text("Drawer") }
                },
            ) {
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        items(80) { i ->
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(96.dp)
                                    .clickable { clickCount++ },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("Item #$i")
                            }
                        }
                    }
                    // Small draggable handle like BoardFloatWindow title bar in bottom-center
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 120.dp)
                            .size(width = 180.dp, height = 48.dp)
                            .background(Color.Gray)
                            .pointerInput(Unit) {
                                detectDragGestures { change, drag ->
                                    change.consume()
                                    floatDragTotal += abs(drag.x).toInt() + abs(drag.y).toInt()
                                }
                            }
                    )
                }
            }
        }

        // 1) Slow sub-slop vertical drag in center screen: must scroll BEFORE UP
        val step = max(4f, touchSlopPx / 4f)
        var scrolledBeforeUp = 0
        sendDrag(
            startX = screenX(0.5f),
            startY = screenY(0.65f),
            dxPerStep = 0f,
            dyPerStep = -step,
            steps = 28,
            beforeUp = {
                SystemClock.sleep(50)
                scrolledBeforeUp = totalScrolledPx(listState)
            },
        )
        assertTrue(
            "Expected slow sub-slop vertical drag (step=$step, slop=$touchSlopPx) to scroll before UP, got ${scrolledBeforeUp}px",
            scrolledBeforeUp > (touchSlopPx * 2f).toInt(),
        )
        assertFalse("Center vertical scroll must not open drawer", drawerOpen)

        // 2) Micro-jitter tap (2.8px < touchSlop) in center screen: must fire exactly 1 click
        SystemClock.sleep(250)
        sendTap(screenX(0.5f), screenY(0.35f), jitterPx = 2f)
        SystemClock.sleep(200)
        assertEquals("Tap with 2.8px jitter must register 1 click", 1, clickCount)

        // 3) Diagonal drag in center screen: must scroll list further, must NOT open drawer
        val beforeDiag = totalScrolledPx(listState)
        var afterDiagBeforeUp = 0
        sendDrag(
            startX = screenX(0.45f),
            startY = screenY(0.65f),
            dxPerStep = step * 0.7f,
            dyPerStep = -step * 1.1f,
            steps = 24,
            beforeUp = {
                SystemClock.sleep(50)
                afterDiagBeforeUp = totalScrolledPx(listState)
            },
        )
        assertTrue(
            "Diagonal drag should scroll list (before=$beforeDiag, after=$afterDiagBeforeUp)",
            afterDiagBeforeUp > beforeDiag + touchSlopPx.toInt(),
        )
        assertFalse("Diagonal drag in center must not open drawer", drawerOpen)

        // 4) Slow drag on float-window-like handle (detectDragGestures)
        val handleY = rootOrigin.y + rootSize.height - dpPx(144f)
        sendDrag(
            startX = screenX(0.5f),
            startY = handleY,
            dxPerStep = step,
            dyPerStep = 0f,
            steps = 18,
        )
        SystemClock.sleep(150)
        assertTrue("Slow drag on float handle must move, got ${floatDragTotal}px", floatDragTotal > touchSlopPx.toInt())
        assertFalse("Float handle drag must not open drawer", drawerOpen)
    }

    @Test
    fun leftEdgeOpensWithFingerFollowVerticalIgnoreReverseStaysClosed() {
        val listState = LazyListState()
        var drawerOpen by mutableStateOf(false)
        var sawDragging by mutableStateOf(false)
        var drawerVisibleMidDrag by mutableStateOf(false)
        val coordinator = ChatDrawerCoordinator()

        mountContent {
            ChatConversationDrawerHost(
                isOpen = drawerOpen,
                onOpenChange = { drawerOpen = it },
                canOpenByGesture = true,
                coordinator = coordinator,
                onDraggingChange = { if (it) sawDragging = true },
                drawerContent = { visible ->
                    if (visible) {
                        drawerVisibleMidDrag = true
                        Surface(Modifier.fillMaxSize()) { Text("Drawer") }
                    }
                },
            ) {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(60) { i ->
                        Box(Modifier.fillMaxWidth().height(96.dp)) { Text("Row #$i") }
                    }
                }
            }
        }

        val edgeX = rootOrigin.x + dpPx(10f)
        val midY = edgeBandY()
        val step = max(6f, touchSlopPx / 3f)

        // 2) Vertical scroll starting INSIDE left 24dp edge strip must scroll list, NOT open drawer
        var leftEdgeScrolled = 0
        sendDrag(
            startX = edgeX,
            startY = screenY(0.65f),
            dxPerStep = 0f,
            dyPerStep = -step,
            steps = 26,
            beforeUp = {
                SystemClock.sleep(50)
                leftEdgeScrolled = totalScrolledPx(listState)
            },
        )
        assertTrue("Vertical scroll in left edge strip must scroll list, got ${leftEdgeScrolled}px", leftEdgeScrolled > touchSlopPx.toInt())
        assertFalse("Vertical scroll in left edge strip must not open drawer", drawerOpen)

        // 3) Left-edge rightward drag that reverses back before release stays closed
        val downTime = SystemClock.uptimeMillis()
        var now = downTime
        var x = edgeX
        sendTouch(downTime, now, MotionEvent.ACTION_DOWN, x, midY)
        repeat(10) {
            now += 16L; x += step; SystemClock.sleep(16)
            sendTouch(downTime, now, MotionEvent.ACTION_MOVE, x, midY)
        }
        repeat(12) {
            now += 16L; x -= step; SystemClock.sleep(16)
            sendTouch(downTime, now, MotionEvent.ACTION_MOVE, x, midY)
        }
        SystemClock.sleep(16)
        sendTouch(downTime, now + 16L, MotionEvent.ACTION_UP, x, midY)
        SystemClock.sleep(350)
        assertFalse("Reversed edge drag must settle closed", drawerOpen)
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)

        // 4) Left-edge rightward drag past midpoint follows finger mid-drag and settles open
        sawDragging = false
        drawerVisibleMidDrag = false
        var visibleBeforeUp = false
        sendDrag(
            startX = edgeX,
            startY = midY,
            dxPerStep = dpPx(12f),
            dyPerStep = 0f,
            steps = 20,
            beforeUp = {
                SystemClock.sleep(50)
                visibleBeforeUp = drawerVisibleMidDrag && sawDragging
            },
        )
        SystemClock.sleep(350)
        assertTrue("Drawer must follow finger and become visible before UP", visibleBeforeUp)
        assertTrue("Left-edge rightward drag must settle open", drawerOpen)
    }

    @Test
    fun openDrawerFolderRowScrollsScrimBlocksChatTapClosesAndCenterClosingDoesNotReopen() {
        val chatListState = LazyListState()
        val folderRowState = LazyListState()
        var drawerOpen by mutableStateOf(true)
        val coordinator = ChatDrawerCoordinator()

        mountContent {
            ChatConversationDrawerHost(
                isOpen = drawerOpen,
                onOpenChange = { drawerOpen = it },
                canOpenByGesture = true,
                coordinator = coordinator,
                drawerContent = { visible ->
                    if (visible) {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.fillMaxSize().padding(top = 48.dp)) {
                                LazyRow(
                                    state = folderRowState,
                                    modifier = Modifier.fillMaxWidth().height(56.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(25) { idx ->
                                        Box(
                                            Modifier.width(96.dp).fillMaxHeight().background(Color.DarkGray),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text("Folder $idx")
                                        }
                                    }
                                }
                                Text("Drawer body")
                            }
                        }
                    }
                },
            ) {
                LazyColumn(state = chatListState, modifier = Modifier.fillMaxSize()) {
                    items(60) { i ->
                        Box(Modifier.fillMaxWidth().height(96.dp)) { Text("Chat #$i") }
                    }
                }
            }
        }

        // 1) Horizontal drag on overflowing FolderBar LazyRow scrolls FolderBar WITHOUT closing drawer
        val folderY = rootOrigin.y + dpPx(76f)
        val step = max(6f, touchSlopPx / 3f)
        sendDrag(rootOrigin.x + dpPx(240f), folderY, dxPerStep = -step, dyPerStep = 0f, steps = 22)
        SystemClock.sleep(200)
        assertTrue("FolderBar horizontal swipe must keep drawer open", drawerOpen)
        assertTrue(
            "FolderBar LazyRow should have scrolled horizontally",
            totalScrolledPx(folderRowState) > touchSlopPx.toInt(),
        )

        // 2) Vertical drag on Scrim (right of 300dp sheet) must NOT scroll chat list behind it
        val scrimX = rootOrigin.x + rootSize.width - dpPx(20f)
        sendDrag(scrimX, screenY(0.65f), dxPerStep = 0f, dyPerStep = -step, steps = 22)
        SystemClock.sleep(150)
        assertEquals("Vertical swipe on open Scrim must leave background chat still", 0, totalScrolledPx(chatListState))
        assertTrue("Vertical swipe on Scrim must leave drawer open", drawerOpen)

        // 3) Tap on Scrim closes drawer, and fresh center-screen rightward swipe on exposed chat during closing anim MUST NOT reopen it
        sendTap(scrimX, screenY(0.5f))
        SystemClock.sleep(100) // Sheet has slid well past center; 0.72 * width is exposed chat
        sendDrag(screenX(0.72f), screenY(0.5f), dxPerStep = dpPx(12f), dyPerStep = 0f, steps = 14)
        SystemClock.sleep(350)
        assertFalse("Center swipe during closing animation must NOT reopen drawer", drawerOpen)
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)

        // 4) Reopen programmatically and verify Escape key-up closes drawer
        instrumentation.runOnMainSync { drawerOpen = true }
        SystemClock.sleep(350)
        assertTrue(drawerOpen)
        val now = SystemClock.uptimeMillis()
        automation.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE, 0), true)
        SystemClock.sleep(30)
        automation.injectInputEvent(KeyEvent(now, now + 30L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE, 0), true)
        SystemClock.sleep(350)
        assertFalse("Escape key must close open conversation drawer", drawerOpen)
    }

    @Test
    fun chatAreaSwipeOpensButYieldsToScrollsScrollableContentAndTheInput() {
        val listState = LazyListState()
        val codeState = ScrollState(0)
        var drawerOpen by mutableStateOf(false)
        var sawDragging by mutableStateOf(false)
        var drawerVisibleMidDrag by mutableStateOf(false)
        val coordinator = ChatDrawerCoordinator()

        mountContent {
            ChatConversationDrawerHost(
                isOpen = drawerOpen,
                onOpenChange = { drawerOpen = it },
                canOpenByGesture = true,
                coordinator = coordinator,
                onDraggingChange = { if (it) sawDragging = true },
                drawerContent = { visible ->
                    if (visible) {
                        drawerVisibleMidDrag = true
                        Surface(Modifier.fillMaxSize()) { Text("Drawer") }
                    }
                },
            ) {
                Box(Modifier.fillMaxSize()) {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        item {
                            // A wide code block, the kind of content that scrolls sideways.
                            Row(Modifier.fillMaxWidth().height(120.dp).background(Color.LightGray).horizontalScroll(codeState)) {
                                Text("code ".repeat(80), modifier = Modifier.width(2400.dp))
                            }
                        }
                        items(80) { i ->
                            Box(Modifier.fillMaxWidth().height(96.dp)) { Text("Message #$i") }
                        }
                    }
                    // The input bar, outside the chat area.
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(96.dp).background(Color.Gray))
                }
            }
        }
        instrumentation.runOnMainSync {
            coordinator.conversationSwipeArea = Rect(rootOrigin.x, rootOrigin.y, rootOrigin.x + rootSize.width, rootOrigin.y + rootSize.height - dpPx(96f))
        }
        val step = max(4f, touchSlopPx / 4f)
        val midX = screenX(0.4f)

        // 1) A slow, sub-slop vertical scroll that drifts sideways stays a scroll.
        var scrolled = 0
        sendDrag(midX, screenY(0.7f), dxPerStep = step * 0.45f, dyPerStep = -step, steps = 30, beforeUp = {
            SystemClock.sleep(50)
            scrolled = totalScrolledPx(listState)
        })
        SystemClock.sleep(300)
        assertTrue("drifting vertical scroll must scroll, got ${scrolled}px", scrolled > touchSlopPx.toInt())
        assertFalse("drifting vertical scroll must not open the drawer", drawerOpen)

        // 2) A 35-degree swipe is not horizontal enough.
        sendDrag(midX, screenY(0.5f), dxPerStep = step, dyPerStep = step * 0.7f, steps = 24)
        SystemClock.sleep(300)
        assertFalse("a 35 degree swipe must not open the drawer", drawerOpen)
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)

        // 3) The code block keeps sideways swipes: left scrolls it, right scrolls it back, and even at its start a
        // rightward swipe stays with it.
        instrumentation.runOnMainSync { kotlinx.coroutines.runBlocking { listState.scrollToItem(0) } }
        SystemClock.sleep(200)
        val codeY = rootOrigin.y + dpPx(60f)
        sendDrag(screenX(0.7f), codeY, dxPerStep = -step, dyPerStep = 0f, steps = 30)
        SystemClock.sleep(300)
        val codeScrolled = codeState.value
        assertTrue("leftward swipe scrolls the code block, got $codeScrolled", codeScrolled > touchSlopPx.toInt())
        sendDrag(screenX(0.3f), codeY, dxPerStep = step, dyPerStep = 0f, steps = 30)
        SystemClock.sleep(300)
        assertTrue("rightward swipe scrolls the code block back", codeState.value < codeScrolled)
        assertFalse("a rightward swipe on the code block must not open the drawer", drawerOpen)
        instrumentation.runOnMainSync { kotlinx.coroutines.runBlocking { codeState.scrollTo(0) } }
        sendDrag(screenX(0.3f), codeY, dxPerStep = dpPx(10f), dyPerStep = 0f, steps = 20)
        SystemClock.sleep(300)
        assertFalse("a code block at its start still keeps the rightward swipe", drawerOpen)

        // 4) The input bar is outside the chat area.
        sendDrag(midX, rootOrigin.y + rootSize.height - dpPx(48f), dxPerStep = dpPx(10f), dyPerStep = 0f, steps = 20)
        SystemClock.sleep(300)
        assertFalse("a swipe on the input must not open the drawer", drawerOpen)

        // 5) A slow, sub-slop rightward swipe in the middle of the chat follows the finger and opens.
        instrumentation.runOnMainSync { kotlinx.coroutines.runBlocking { listState.scrollToItem(10) } }
        SystemClock.sleep(200)
        var visibleBeforeUp = false
        // 200dp past the slop: beyond half of the 300dp drawer, slow enough that only the position decides.
        val slowSteps = ((dpPx(200f) + touchSlopPx) / step).toInt() + 1
        sendDrag(screenX(0.15f), screenY(0.5f), dxPerStep = step, dyPerStep = step * 0.15f, steps = slowSteps, beforeUp = {
            SystemClock.sleep(50)
            visibleBeforeUp = drawerVisibleMidDrag && sawDragging
        })
        SystemClock.sleep(400)
        assertTrue("the drawer follows the finger from the middle of the chat", visibleBeforeUp)
        assertTrue("a slow rightward swipe past half the drawer opens it", drawerOpen)

        // 6) A short quick flick from the middle opens it too, once the close animation has released the drawer.
        instrumentation.runOnMainSync { drawerOpen = false }
        val closeDeadline = SystemClock.uptimeMillis() + 2_000L
        while (coordinator.activeOwner != ChatWorkspaceSwipe.DrawerOwner.None && SystemClock.uptimeMillis() < closeDeadline) {
            SystemClock.sleep(20)
        }
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)
        sendDrag(screenX(0.3f), screenY(0.5f), dxPerStep = dpPx(30f), dyPerStep = 0f, steps = 3, stepMs = 8L)
        SystemClock.sleep(450)
        assertTrue("a quick rightward flick from the middle opens the drawer", drawerOpen)
    }

    @Test
    fun workspaceRebindingAndListCollapseKeepChatFocusAndReleaseOutgoingTouches() {
        val coordinator = ChatDrawerCoordinator()
        val focus = FocusRequester()
        val editor = FocusRequester()
        var editorFocused by mutableStateOf(false)
        var focused by mutableStateOf(false)
        var disposals = 0
        var backEvents = 0
        var stage = "launch"
        val trace = mutableListOf<String>()
        var workspace by mutableStateOf<String?>(null)
        var permanent by mutableStateOf(true)
        var open by mutableStateOf(false)
        var drawerClicks by mutableIntStateOf(0)
        var chatClicks by mutableIntStateOf(0)
        var workspaceRequests by mutableIntStateOf(0)
        val collapsed = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val unbound = CountDownLatch(1)
        fun record(event: String) {
            trace += "$stage $event, disposals=$disposals, back=$backEvents, finishing=${activity?.isFinishing}"
        }
        fun intact(next: String) {
            record("before $next")
            assertEquals(trace.joinToString("\n"), 0, disposals)
            stage = next
        }
        mountContent {
            // An unbound right edge returns to Android. Keep the host alive and record system Back separately.
            BackHandler {
                backEvents++
                record("system Back")
            }
            DisposableEffect(Unit) { onDispose { record("fixture disposed") } }
            DisposableEffect(workspace) {
                val wasBound = workspace != null
                onDispose { if (wasBound) unbound.countDown() }
            }
            ChatWorkspaceFilesHost(
                workspaceId = workspace,
                isOpen = false,
                onOpenChange = { if (it) workspaceRequests++ },
                gesturesEnabled = true,
                asPane = true,
                coordinator = coordinator,
            ) {
                DisposableEffect(Unit) {
                    record("file host mounted")
                    onDispose { record("file host disposed") }
                }
                ChatConversationDrawerHost(
                    isOpen = open,
                    onOpenChange = { open = it },
                    permanent = permanent,
                    keepKeyboard = !permanent,
                    canOpenByGesture = !permanent,
                    coordinator = coordinator,
                    drawerContent = { visible ->
                        if (visible) {
                            DisposableEffect(Unit) {
                                if (!permanent) opened.countDown()
                                onDispose { collapsed.countDown() }
                            }
                            Box(Modifier.fillMaxSize().clickable { drawerClicks++ })
                        }
                    },
                ) {
                    DisposableEffect(Unit) {
                        record("chat mounted")
                        onDispose {
                            disposals++
                            record("chat disposed")
                        }
                    }
                    Box(Modifier.fillMaxSize().focusRequester(focus)
                        .onFocusChanged { focused = it.isFocused }.focusable().clickable { chatClicks++ })
                }
            }
            Box(Modifier.size(1.dp).focusRequester(editor).onFocusChanged { editorFocused = it.isFocused }.focusable())
        }
        instrumentation.runOnMainSync {
            assertTrue(focus.requestFocus())
            intact("bind and collapse")
            workspace = "new-workspace"
            permanent = false
        }
        assertTrue("Outgoing list detached", collapsed.await(4, TimeUnit.SECONDS))
        instrumentation.runOnMainSync {
            intact("tap during exit")
            assertTrue("Layout changes keep composer focus", focused)
        }
        sendTap(rootOrigin.x + dpPx(100f), screenY(.5f))
        instrumentation.runOnMainSync {
            assertEquals("Tap reaches the chat during list exit", 1, chatClicks)
            assertEquals(0, drawerClicks)
            intact("open above composer")
            assertTrue(focus.requestFocus())
            open = true
        }
        assertTrue("Drawer opened over the chat", opened.await(4, TimeUnit.SECONDS))
        SystemClock.sleep(350)
        instrumentation.runOnMainSync {
            intact("close list and focus editor")
            assertFalse("Covered chat cannot receive text", focused)
            open = false
            assertTrue(editor.requestFocus())
        }
        SystemClock.sleep(350)
        instrumentation.runOnMainSync {
            intact("open with editor focus")
            open = true
        }
        SystemClock.sleep(350)
        instrumentation.runOnMainSync {
            intact("close with editor focus")
            assertTrue("Left overlay did not steal focus from the right editor", editorFocused)
            open = false
        }
        val deadline = SystemClock.uptimeMillis() + 3_000L
        while (coordinator.activeOwner != ChatWorkspaceSwipe.DrawerOwner.None && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(25)
        }
        instrumentation.runOnMainSync { intact("swipe bound edge") }
        val x = rootOrigin.x + rootSize.width - dpPx(10f)
        sendDrag(x, edgeBandY(), -rootSize.width * .04f, 0f, steps = 10)
        instrumentation.runOnMainSync {
            intact("unbind")
            assertEquals("The bound gesture belongs to the workspace", 0, backEvents)
            assertEquals(1, workspaceRequests)
            assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)
            workspace = null
        }
        assertTrue("Workspace unbound", unbound.await(4, TimeUnit.SECONDS))
        instrumentation.runOnMainSync {
            intact("swipe unbound edge")
            assertTrue("Unbinding preserves the editor focus", editorFocused)
        }
        sendDrag(x, edgeBandY(), -rootSize.width * .04f, 0f, steps = 10)
        instrumentation.runOnMainSync {
            intact("cleanup")
            assertEquals("An unbound chat has no right-edge gesture", 1, workspaceRequests)
        }
    }

    @Test
    fun rtlKeepsConversationOnPhysicalLeftEdgeAndFilesOnPhysicalRight() {
        var drawerOpen by mutableStateOf(false)
        var filesOpen by mutableStateOf(false)
        val coordinator = ChatDrawerCoordinator()

        mountContent(layoutDirection = LayoutDirection.Rtl) {
            ChatWorkspaceFilesHost(
                workspaceId = "ws-rtl",
                isOpen = filesOpen,
                onOpenChange = { filesOpen = it },
                gesturesEnabled = !drawerOpen,
                coordinator = coordinator,
            ) {
                ChatConversationDrawerHost(
                    isOpen = drawerOpen,
                    onOpenChange = { drawerOpen = it },
                    canOpenByGesture = !filesOpen,
                    coordinator = coordinator,
                    drawerContent = { visible ->
                        if (visible) Surface(Modifier.fillMaxSize()) { Text("RTL Drawer") }
                    },
                ) {
                    Box(Modifier.fillMaxSize()) { Text("RTL Chat") }
                }
            }
        }

        val edgeY = edgeBandY()
        val leftEdgeX = rootOrigin.x + dpPx(10f)
        val rightEdgeX = rootOrigin.x + rootSize.width - dpPx(10f)

        // 1) Physical left edge rightward swipe in RTL MUST open conversation drawer (not files)
        sendDrag(leftEdgeX, edgeY, dxPerStep = dpPx(14f), dyPerStep = 0f, steps = 18)
        SystemClock.sleep(350)
        assertTrue("Physical left edge must open conversation drawer even in RTL", drawerOpen)
        assertFalse("Left edge swipe must not open files drawer", filesOpen)

        // 2) While conversation drawer is open, right-edge swipe MUST NOT open files drawer (mutual exclusion)
        sendDrag(rightEdgeX, edgeY, dxPerStep = -dpPx(14f), dyPerStep = 0f, steps = 18)
        SystemClock.sleep(300)
        assertFalse("Right-edge swipe while conversation drawer is open must not open files drawer", filesOpen)

        // 3) Close conversation drawer, then physical right edge leftward swipe MUST open files drawer (not conversation)
        instrumentation.runOnMainSync { drawerOpen = false }
        SystemClock.sleep(400)
        assertFalse(drawerOpen)
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)

        sendDrag(rightEdgeX, edgeY, dxPerStep = -dpPx(14f), dyPerStep = 0f, steps = 18)
        SystemClock.sleep(350)
        assertTrue("Physical right edge must open workspace files drawer even in RTL", filesOpen)
        assertFalse("Physical right edge must not open conversation drawer in RTL", drawerOpen)
    }

    @Test
    fun boardBlankDoubleTapClosesWebViewAndComposeWhileInteractiveButtonDoesNot() {
        var focusOpen by mutableStateOf(true)
        var createPaneOpen by mutableStateOf(false)
        var fillReceived by mutableStateOf<String?>(null)
        var closeMessages by mutableIntStateOf(0)

        val payload = buildJsonObject {
            put("mode", "focus")
            put("boardId", "test-board")
            put(
                "panels",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("id", "p1")
                            put("title", "Status")
                            put("type", "COMPONENT")
                            put(
                                "content",
                                """{"type":"column","children":[{"type":"button","label":"HitMe","fill":"ok"},{"type":"text","text":"Static area"}]}""",
                            )
                            put("pinned", false)
                            put("collapsed", false)
                            put("background", false)
                            put("bare", false)
                        }
                    )
                ),
            )
            put("state", JsonObject(emptyMap()))
            put("theme", JsonObject(emptyMap()))
            put("vars", JsonObject(emptyMap()))
            put("local", JsonObject(emptyMap()))
            put("paused", false)
            put("labels", JsonObject(emptyMap()))
        }

        mountContent {
            Box(Modifier.fillMaxSize()) {
                if (focusOpen) {
                    BoardWebView(
                        payload = payload,
                        paused = false,
                        onMessage = { msg ->
                            when (msg) {
                                is BoardMessage.Close -> {
                                    closeMessages++
                                    focusOpen = false
                                }
                                is BoardMessage.Fill -> fillReceived = msg.text
                                else -> Unit
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (createPaneOpen) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .boardDoubleTap(enabled = true) { createPaneOpen = false },
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(80.dp)
                                    .clickable { fillReceived = "card" },
                            ) {
                                Text("Card")
                            }
                            Box(Modifier.weight(1f).fillMaxWidth())
                        }
                    }
                }
            }
        }

        // Wait for BoardWebView to load board.html and render
        SystemClock.sleep(1500)

        // 0) Double-tap the interactive HitMe button inside BoardWebView (top-left of panel body): must fill, NOT close!
        val btnX = rootOrigin.x + dpPx(44f)
        val btnY = rootOrigin.y + dpPx(66f)
        sendTap(btnX, btnY)
        SystemClock.sleep(90)
        sendTap(btnX, btnY)
        SystemClock.sleep(350)
        assertTrue("Double-tapping interactive button inside BoardWebView must NOT close board", focusOpen)
        assertEquals(0, closeMessages)
        assertEquals("ok", fillReceived)

        // 1) Double-tap in blank lower viewport of BoardWebView (below the small status panel) MUST emit Close
        val blankX = screenX(0.5f)
        val blankY = screenY(0.75f)
        sendTap(blankX, blankY)
        SystemClock.sleep(90)
        sendTap(blankX, blankY)
        val deadline = SystemClock.uptimeMillis() + 2_000
        while (SystemClock.uptimeMillis() < deadline && focusOpen) {
            SystemClock.sleep(50)
        }
        assertFalse("Blank-area double-tap inside BoardWebView must close focus board", focusOpen)
        assertEquals(1, closeMessages)

        // 2) Compose BoardCreatePane: double-tapping clickable card must NOT close, double-tapping blank area MUST close
        instrumentation.runOnMainSync { createPaneOpen = true }
        SystemClock.sleep(250)
        val cardY = rootOrigin.y + dpPx(40f)
        sendTap(blankX, cardY)
        SystemClock.sleep(90)
        sendTap(blankX, cardY)
        SystemClock.sleep(250)
        assertTrue("Double-tapping clickable card in BoardCreatePane must NOT close", createPaneOpen)
        assertEquals("card", fillReceived)

        sendTap(blankX, blankY)
        SystemClock.sleep(90)
        sendTap(blankX, blankY)
        SystemClock.sleep(250)
        assertFalse("Double-tapping blank area in BoardCreatePane MUST close", createPaneOpen)
    }

    @Test
    fun floatWindowBoundsProtectRightEdgeFromWorkspaceFilesHost() {
        val coordinator = ChatDrawerCoordinator()
        var filesOpen by mutableStateOf(false)
        var handleDragTotal by mutableIntStateOf(0)

        mountContent {
            ChatWorkspaceFilesHost(
                workspaceId = "ws-test",
                isOpen = filesOpen,
                onOpenChange = { filesOpen = it },
                gesturesEnabled = true,
                coordinator = coordinator,
            ) {
                Box(Modifier.fillMaxSize()) {
                    // Simulated BoardFloatWindow parked flush against the right edge over the thumb exclusion zone
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(bottom = 110.dp)
                            .size(width = 220.dp, height = 220.dp)
                            .background(Color.DarkGray)
                            .onGloballyPositioned { coords ->
                                val pos = coords.positionOnScreen()
                                coordinator.boardFloatWindowBounds = Rect(
                                    pos.x,
                                    pos.y,
                                    pos.x + coords.size.width,
                                    pos.y + coords.size.height,
                                )
                            }
                            .pointerInput(Unit) {
                                detectDragGestures { change, drag ->
                                    change.consume()
                                    handleDragTotal += abs(drag.x).toInt()
                                }
                            }
                    )
                }
            }
        }

        // Leftward drag starting on the right edge INSIDE the float window bounds must move the float handle, NOT open files panel
        val rightEdgeX = rootOrigin.x + rootSize.width - dpPx(10f)
        val step = max(6f, touchSlopPx / 3f)
        sendDrag(rightEdgeX, edgeBandY(), dxPerStep = -step, dyPerStep = 0f, steps = 20)
        SystemClock.sleep(300)
        assertFalse("Drag inside BoardFloatWindow bounds must NOT open workspace files panel", filesOpen)
        assertTrue("Float window handle should receive drag, got ${handleDragTotal}px", handleDragTotal > touchSlopPx.toInt())
    }

    @Test
    fun dockTextOnlyFallbackRendersNonEmptyAndTrulyEmptyHides() {
        var latestMetrics by mutableStateOf<BoardMessage.DockMetrics?>(null)
        fun dockPayload(contentJson: String, revisionId: String) = buildJsonObject {
            put("mode", "dock")
            put("boardId", "dock-test")
            put("revisionId", revisionId)
            put("parentRevisionId", "r0")
            put("revisionSource", "AGENT")
            put(
                "panels",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("id", "hp")
                            put("title", "HP")
                            put("type", "COMPONENT")
                            put("content", contentJson)
                            put("pinned", true)
                            put("collapsed", false)
                            put("background", false)
                            put("bare", false)
                            put("dockOnly", false)
                            put("tray", false)
                        }
                    )
                ),
            )
            put("state", buildJsonObject { put("hp", 100) })
            put("theme", JsonObject(emptyMap()))
            put("vars", buildJsonObject { put("--rk-dock-lines", "1") })
            put("local", JsonObject(emptyMap()))
            put("labels", JsonObject(emptyMap()))
        }

        var payload by mutableStateOf(
            dockPayload(
                """{"type":"column","children":[{"type":"text","text":"HP: {{hp}} / 100"},{"type":"kv","items":[{"label":"MP","text":"50"}]}]}""",
                "r1",
            )
        )

        mountContent {
            Box(Modifier.fillMaxSize()) {
                BoardWebView(
                    payload = payload,
                    paused = false,
                    onMessage = { if (it is BoardMessage.DockMetrics) latestMetrics = it },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(48.dp),
                )
            }
        }

        val deadline1 = SystemClock.uptimeMillis() + 4_000
        while (SystemClock.uptimeMillis() < deadline1 && latestMetrics == null) {
            SystemClock.sleep(80)
        }
        val m1 = latestMetrics
        assertTrue("Text/KV pinned component must report hasContent=true & height>0, got $m1", m1 != null && m1.hasContent && m1.heightDp >= 24)

        // Now switch to a conditionally hidden empty component panel: must report hasContent=false, pendingFrames=0.
        instrumentation.runOnMainSync {
            latestMetrics = null
            payload = dockPayload("""{"type":"text","if":"missing_flag","text":"Hidden"}""", "r2")
        }
        val deadline2 = SystemClock.uptimeMillis() + 3_000
        while (SystemClock.uptimeMillis() < deadline2 && latestMetrics == null) {
            SystemClock.sleep(80)
        }
        val m2 = latestMetrics
        assertTrue("Truly empty dock panel must report hasContent=false & pendingFrames=0, got $m2", m2 != null && !m2.hasContent && m2.pendingFrames == 0)
    }

    @Test
    fun dockFreeIframeTapScrollPullUpAndDrawerExclusionWorkCleanly() {
        val coordinator = ChatDrawerCoordinator()
        var drawerOpen by mutableStateOf(false)
        var fillCount by mutableIntStateOf(0)
        var openFocusCount by mutableIntStateOf(0)
        var openTrayCount by mutableIntStateOf(0)
        var dragStarts by mutableIntStateOf(0)
        var dragEnds by mutableIntStateOf(0)
        var dragDeltaSum by mutableStateOf(0f)
        var lastCancelled by mutableStateOf(false)
        var dockRect by mutableStateOf<Rect?>(null)
        var metrics by mutableStateOf<BoardMessage.DockMetrics?>(null)

        val freeHtml = """
            <div style="display:flex;flex-direction:column;gap:8px;padding:2px">
              <div style="display:flex;align-items:center;gap:12px">
                <button id="heal" class="rk-btn" style="min-width:88px;height:32px" onclick="board.fill('heal')">Heal</button>
                <span id="status" style="flex:1;padding:6px">HP 88 / 100</span>
              </div>
              <div id="strip" class="rk-scroll-x" style="height:26px">
                <span class="rk-pill" style="min-width:140px">Tag A</span>
                <span class="rk-pill" style="min-width:140px">Tag B</span>
                <span class="rk-pill" style="min-width:140px">Tag C</span>
                <span class="rk-pill" style="min-width:140px">Tag D</span>
              </div>
            </div>
            <script>
              setTimeout(function () { board.openTray(); }, 150);
            </script>
        """.trimIndent()

        val payload = buildJsonObject {
            put("mode", "dock")
            put("boardId", "dock-free-test")
            put("revisionId", "r1")
            put(
                "panels",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("id", "hud")
                            put("title", "HUD")
                            put("type", "FREE")
                            put("content", freeHtml)
                            put("dock", freeHtml)
                            put("pinned", true)
                            put("collapsed", false)
                            put("background", false)
                            put("bare", false)
                            put("dockOnly", true)
                            put("tray", false)
                        }
                    )
                ),
            )
            put("state", JsonObject(emptyMap()))
            put("theme", buildJsonObject { put("dockHeight", 96) })
            put("vars", buildJsonObject { put("--rk-dock-lines", "0") })
            put("local", JsonObject(emptyMap()))
            put("labels", JsonObject(emptyMap()))
        }

        val callbacks = object : DockGestureCallbacks {
            override fun onVerticalDragStart(downRawY: Float) {
                dragStarts++
            }
            override fun onVerticalDragDelta(deltaYPx: Float) {
                dragDeltaSum += deltaYPx
            }
            override fun onVerticalDragEnd(velocityYPxPerSec: Float, cancelled: Boolean) {
                dragEnds++
                lastCancelled = cancelled
            }
        }

        mountContent {
            ChatConversationDrawerHost(
                isOpen = drawerOpen,
                onOpenChange = { drawerOpen = it },
                canOpenByGesture = true,
                coordinator = coordinator,
                drawerContent = { Box(Modifier.fillMaxSize().background(Color.DarkGray)) },
            ) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 120.dp)
                            .fillMaxWidth()
                            .height(96.dp)
                            .onGloballyPositioned { coords ->
                                val pos = coords.positionOnScreen()
                                val rect = Rect(pos.x, pos.y, pos.x + coords.size.width, pos.y + coords.size.height)
                                dockRect = rect
                                coordinator.boardDockBounds = rect
                            }
                    ) {
                        BoardWebView(
                            payload = payload,
                            paused = false,
                            dockGestureCallbacks = callbacks,
                            onMessage = { msg ->
                                when (msg) {
                                    is BoardMessage.Fill -> fillCount++
                                    is BoardMessage.OpenFocus -> openFocusCount++
                                    is BoardMessage.OpenTray -> openTrayCount++
                                    is BoardMessage.DockMetrics -> metrics = msg
                                    else -> Unit
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        // Wait for iframe + rogue 150ms timer to run.
        val readyDeadline = SystemClock.uptimeMillis() + 4_000
        while (SystemClock.uptimeMillis() < readyDeadline && (metrics == null || metrics?.pendingFrames != 0)) {
            SystemClock.sleep(100)
        }
        SystemClock.sleep(400)
        val rect = dockRect!!

        // 1) Unactivated setTimeout board.openTray() MUST be blocked by host activation gate.
        assertEquals("Unactivated script openTray() must be blocked", 0, openTrayCount)

        // 2) Tapping interactive Heal button inside FREE iframe triggers Fill, NOT OpenFocus.
        val btnX = rect.left + dpPx(56f)
        val btnY = rect.top + dpPx(26f)
        sendTap(btnX, btnY)
        val tapDeadline = SystemClock.uptimeMillis() + 2_000
        while (SystemClock.uptimeMillis() < tapDeadline && fillCount == 0) {
            SystemClock.sleep(50)
        }
        assertEquals("Interactive button inside FREE dock iframe must trigger Fill", 1, fillCount)
        assertEquals("Button tap must NOT open focus board", 0, openFocusCount)

        // 3) A single tap on the blank text area inside the FREE dock iframe does nothing; a double tap opens Focus.
        val blankX = rect.left + dpPx(220f)
        val blankY = rect.top + dpPx(26f)
        sendTap(blankX, blankY)
        SystemClock.sleep(700)
        assertEquals("Single blank tap inside FREE dock iframe must NOT open Focus", 0, openFocusCount)
        sendTap(blankX, blankY)
        SystemClock.sleep(90)
        sendTap(blankX, blankY)
        val focusDeadline = SystemClock.uptimeMillis() + 2_000
        while (SystemClock.uptimeMillis() < focusDeadline && openFocusCount == 0) {
            SystemClock.sleep(50)
        }
        assertEquals("Blank double tap inside FREE dock iframe must emit OpenFocus", 1, openFocusCount)

        // 4) Horizontal swipe across .rk-scroll-x stays horizontal (zero vertical drag, zero drawer open).
        val stripY = rect.top + dpPx(68f)
        sendDrag(rect.left + dpPx(260f), stripY, dxPerStep = -dpPx(10f), dyPerStep = 0f, steps = 16)
        SystemClock.sleep(250)
        assertEquals("Horizontal scroll in dock must NOT start vertical tray drag", 0, dragStarts)
        assertFalse("Horizontal scroll in dock must NOT open conversation drawer", drawerOpen)

        // 5) 6px multi-step vertical drag UP starting on the Heal button cancels button tap & drives upward tray drag.
        sendDrag(btnX, btnY, dxPerStep = 0f, dyPerStep = -6f, steps = 30)
        SystemClock.sleep(250)
        assertEquals("Vertical pull-up must trigger onVerticalDragStart once", 1, dragStarts)
        assertEquals("Vertical pull-up must trigger onVerticalDragEnd once", 1, dragEnds)
        assertFalse("Normal UP release must not report cancelled", lastCancelled)
        assertTrue("Upward drag delta must accumulate strongly negative, got $dragDeltaSum", dragDeltaSum < -100f)
        assertEquals("Vertical drag starting on button must cancel click (no extra Fill)", 1, fillCount)
        assertEquals("Vertical drag must NOT trigger OpenFocus", 1, openFocusCount)

        // 6) Rightward swipe from physical left 24dp edge INSIDE boardDockBounds must NOT open left drawer.
        val leftEdgeX = rect.left + dpPx(8f)
        sendDrag(leftEdgeX, rect.top + dpPx(48f), dxPerStep = dpPx(14f), dyPerStep = 0f, steps = 16)
        SystemClock.sleep(300)
        assertFalse("Left-edge swipe inside boardDockBounds must NOT open conversation drawer", drawerOpen)
    }

    @Test
    fun tabletBoardKeepsOneMapAcrossResizeAndRecipientChanges() {
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        val host = TabletBoardHost().apply {
            activeConversationId = conversation.id
            onOpen = { displayed = true; visible = true; backEnabled = true }
            onClose = { displayed = false; visible = false; backEnabled = false }
        }
        val view = BoardView(
            board = BoardEntity(id = "tablet", name = "Map", kind = "PERSISTENT", createdAt = 0L, updatedAt = 0L),
            settings = BoardSettings(allowSend = false),
            layout = BoardLayout(),
            revision = null,
            snapshot = BoardSnapshot(
                panels = listOf(
                    BoardPanel("map", "Map", BoardPanelType.COMPONENT, "m"),
                    BoardPanel("hud", "Bar", BoardPanelType.COMPONENT, "d", dockOnly = true),
                    BoardPanel("mini", "Mini", BoardPanelType.COMPONENT, "t", tray = true),
                ),
            ),
            blobs = mapOf(
                "m" to """{"type":"map","version":2,"layers":[{"id":"main","cols":6,"rows":5}]}""",
                "d" to """{"type":"button","label":"Bar","send":"bar-only"}""",
                "t" to """{"type":"button","label":"Mini","fill":"tray-only"}""",
            ),
            updatedElsewhere = false,
        )
        val rendered = mutableStateOf(view)
        lateinit var board: ChatBoard
        var width by mutableStateOf(.6f)
        var role by mutableStateOf("main")
        val deliveries = mutableListOf<String>()
        mountContent {
            val repository: BoardRepository = koinInject()
            val appScope: AppScope = koinInject()
            val steward: CompanionEngine = koinInject()
            val templates: BoardTemplates = koinInject()
            val uiScope = rememberCoroutineScope()
            board = remember {
                ChatBoard(
                    repository, appScope, uiScope, { conversation }, {}, steward, templates,
                    rendered, mutableStateOf(false), mutableStateOf(false),
                )
            }
            CompositionLocalProvider(LocalTabletBoardHost provides host) {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f - width).fillMaxHeight()) {
                        BoardDock(board, {}, {}, {})
                        BoardSheetLayer(
                            board, { deliveries += "$role:$it" }, { deliveries += "send:$it" }, {},
                            recipient = role,
                        )
                    }
                    host.Content(Modifier.weight(width))
                }
            }
        }
        fun js(expression: String): String? {
            val latch = CountDownLatch(1)
            var result: String? = null
            instrumentation.runOnMainSync {
                val views = (activity!!.window.decorView as ViewGroup).descendants.filterIsInstance<WebView>().toList()
                val web = views.singleOrNull()
                if (web == null) latch.countDown() else web.evaluateJavascript(expression) {
                    result = it
                    latch.countDown()
                }
            }
            assertTrue("Timed out evaluating $expression", latch.await(4, TimeUnit.SECONDS))
            return result
        }
        fun awaitScript(expression: String) {
            val end = SystemClock.uptimeMillis() + 6_000
            do {
                if (js(expression) == "true") return
                SystemClock.sleep(80)
            } while (SystemClock.uptimeMillis() < end)
            throw AssertionError("Expected a single live board matching $expression")
        }
        instrumentation.runOnMainSync { board.open() }
        awaitScript("!!document.querySelector('.rk-map2')")
        instrumentation.runOnMainSync {
            assertTrue(host.visible)
            assertEquals(null, board.dockBoundsOnScreen)
            host.show(BoardMode.DOCK)
        }
        awaitScript("document.body.classList.contains('mode-dock') && !!document.querySelector('.rk-btn')")
        js("document.querySelector('.rk-btn').click()")
        instrumentation.runOnMainSync { host.show(BoardMode.TRAY) }
        awaitScript("document.body.classList.contains('mode-tray') && !!document.querySelector('.rk-btn')")
        js("document.querySelector('.rk-btn').click()")
        instrumentation.runOnMainSync { board.open() }
        awaitScript("!!document.querySelector('.rk-map2')")
        val lock = instrumentation.targetContext.getString(me.rerere.rikkihub.R.string.board_label_map_terrain_lock)
        assertEquals("true", js("window.originalMap = document; rkBoard.startMapEdit('map', 'r', 'main')"))
        js("document.querySelector('.rk-map2-ed-btn[aria-label=\"$lock\"]').click()")
        awaitScript("!!document.querySelector('.rk-map2-ed-btn.on')")
        instrumentation.runOnMainSync {
            assertEquals(listOf("main:bar-only", "main:tray-only"), deliveries)
            width = .94f
            role = "companion"
        }
        awaitScript("window.originalMap === document && rkBoardMapEditor.isEditing('map', 'r')")
        instrumentation.runOnMainSync {
            assertTrue(board.focusMapEditingActive)
            assertFalse(host.canLeave())
        }
        awaitScript("!!document.querySelector('.rk-map2-ed-confirm')")
        js("document.querySelector('.rk-map2-ed-confirm .danger').click()")
        awaitScript("!rkBoardMapEditor.isAnyEditing()")
        instrumentation.runOnMainSync {
            assertTrue(host.canLeave())
            board.closeSheet()
            assertFalse(host.displayed)
            deliveries.clear()
            rendered.value = view.copy(
                settings = BoardSettings(allowSend = true),
                snapshot = BoardSnapshot(panels = listOf(BoardPanel("boot", "Session", BoardPanelType.FREE, "startup"))),
                blobs = mapOf("startup" to "<script>board.fill('first'); board.send('second')</script>"),
            )
            board.open()
        }
        val frame = "document.querySelector('iframe.rk-frame')"
        awaitScript("!!$frame")
        val end = SystemClock.uptimeMillis() + 6_000
        var ready = false
        do {
            instrumentation.runOnMainSync { ready = deliveries.size >= 2 }
            if (!ready) SystemClock.sleep(80)
        } while (!ready && SystemClock.uptimeMillis() < end)
        assertTrue("The active frame can fill and send", ready)
        js("window.bootFrame = $frame")
        fun changeGate(change: () -> Unit) {
            js("window.before = window.bootFrame._interaction")
            instrumentation.runOnMainSync { change() }
            awaitScript("window.bootFrame === $frame && window.bootFrame._interaction !== window.before")
        }
        changeGate { board.inputGate = Any() }
        changeGate { host.visible = false }
        changeGate { host.visible = true }
        changeGate { board.inputGate = null }
        instrumentation.runOnMainSync {
            assertEquals(listOf("companion:first", "send:second"), deliveries)
        }
    }

    /**
     * The board sheet with a real [ChatBoard] and injected touches: every detent reached by dragging up and down,
     * the handle ignoring taps, flings moving one detent, back and a blank double tap leaving the mini canvas, and a
     * drag catching a settle animation without a jump.
     */
    @Test
    fun boardSheetFollowsDragsAndSettlesOnEveryDetent() {
        lateinit var board: ChatBoard
        val view = BoardView(
            board = BoardEntity(id = "sheet-test", name = "Sheet", kind = "CONVERSATION", createdAt = 0L, updatedAt = 0L),
            settings = BoardSettings(dockCollapseWithIme = false),
            layout = BoardLayout(dockCollapsed = true),
            revision = null,
            snapshot = BoardSnapshot(
                panels = listOf(
                    BoardPanel(id = "hud", title = "HUD", type = BoardPanelType.FREE, contentHash = "c", dockHash = "d", pinned = true),
                ),
                theme = buildJsonObject { put("dockHeight", 72) },
            ),
            blobs = mapOf(
                "c" to "<div data-rk-blank style=\"height:900px;padding:8px\">Plain board text</div>",
                "d" to "<div style=\"padding:6px\">HP 88 / 100</div>",
            ),
            updatedElsewhere = false,
        )
        mountContent {
            val repository: BoardRepository = koinInject()
            val appScope: AppScope = koinInject()
            val steward: CompanionEngine = koinInject()
            val templates: BoardTemplates = koinInject()
            val uiScope = rememberCoroutineScope()
            board = remember {
                val conversation = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
                ChatBoard(
                    repository, appScope, uiScope, { conversation }, {}, steward, templates,
                    mutableStateOf(view), mutableStateOf(false), mutableStateOf(false),
                )
            }
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth())
                    BoardDock(board = board, onFill = {}, onSend = {}, onCopy = {})
                    Box(Modifier.fillMaxWidth().height(56.dp).background(Color.Gray))
                }
                BoardSheetLayer(board = board, onFill = {}, onSend = {}, onCopy = {})
            }
        }
        fun <T> onMain(read: () -> T): T {
            var result: T? = null
            instrumentation.runOnMainSync { result = read() }
            @Suppress("UNCHECKED_CAST")
            return result as T
        }
        fun settled() {
            val deadline = SystemClock.uptimeMillis() + 3_000
            SystemClock.sleep(80)
            while (SystemClock.uptimeMillis() < deadline && onMain { board.sheetAnimating || board.sheetDragging }) SystemClock.sleep(30)
            SystemClock.sleep(120)
        }
        fun detent() = onMain { board.detent }
        fun heightDp() = onMain { board.sheetHeightPx.floatValue } / densityVal
        fun heightOf(target: BoardDetent) = onMain { board.detents.first { it.first == target }.second }
        fun dock() = onMain { board.dockBoundsOnScreen }!!
        /** Screen y of the sheet's top edge while the mini canvas or full board is up. */
        fun sheetTop() = rootOrigin.y + onMain { board.fullHeightPx - board.sheetHeightPx.floatValue }
        val slow = 4f // dp per 16ms step: 250dp/s, under the 500dp/s fling speed

        settled()
        assertEquals("starts at the remembered handle", BoardDetent.HANDLE, detent())
        assertEquals(18f, heightDp(), 1.5f)

        // The handle only drags: a tap leaves everything as it is.
        sendTap(dock().center.x, dock().center.y)
        SystemClock.sleep(500)
        assertEquals("tapping the handle does nothing", BoardDetent.HANDLE, detent())

        // Handle -> status bar, following the finger on the way.
        var midDrag = 0f
        sendDrag(dock().center.x, dock().center.y, 0f, -dpPx(slow), steps = 10, beforeUp = { midDrag = heightDp() })
        assertTrue("the bar follows the finger up from the handle, got $midDrag", midDrag in 48f..66f)
        settled()
        assertEquals("handle pulled up 40dp rests at the status bar", BoardDetent.DOCK, detent())
        assertEquals(72f, heightDp(), 1.5f)
        assertFalse("pulling the bar out is remembered", onMain { board.dockCollapsed })

        // Status bar -> mini canvas, dragging on the bar's web view.
        sendDrag(dock().center.x, dock().center.y, 0f, -dpPx(5f), steps = 30)
        settled()
        assertEquals("status bar pulled up 150dp opens the mini canvas", BoardDetent.TRAY, detent())
        assertEquals(heightOf(BoardDetent.TRAY) / densityVal, heightDp(), 1.5f)

        // Mini canvas header -> full board.
        sendDrag(rootSize.width / 2f + rootOrigin.x, sheetTop() + dpPx(18f), 0f, -dpPx(8f), steps = 50, stepMs = 24L)
        settled()
        assertEquals("mini canvas header pulled up opens the full board", BoardDetent.FULL, detent())

        // Full board top strip -> mini canvas.
        // On the grabber, 20dp under the status bar: higher up the status bar takes a downward swipe for the shade.
        val stripY = rootOrigin.y + dpPx(20f)
        sendDrag(rootSize.width / 2f + rootOrigin.x, stripY, 0f, dpPx(slow), steps = 45, beforeUp = { midDrag = heightDp() })
        assertTrue("the full board follows the finger down, got $midDrag", midDrag < heightOf(BoardDetent.FULL) / densityVal - 150f)
        settled()
        assertEquals("full board top strip pulled down 180dp returns to the mini canvas", BoardDetent.TRAY, detent())

        // A fling up from the mini canvas goes one detent, to full; a fling down on the bottom bar goes back one.
        sendDrag(rootSize.width / 2f + rootOrigin.x, sheetTop() + dpPx(18f), 0f, -dpPx(30f), steps = 3, stepMs = 8L)
        settled()
        assertEquals("fling up from the mini canvas", BoardDetent.FULL, detent())
        sendDrag(rootOrigin.x + rootSize.width * 0.5f, rootOrigin.y + rootSize.height - dpPx(46f), 0f, dpPx(25f), steps = 3, stepMs = 8L)
        settled()
        assertEquals("fling down on the full board's bottom bar", BoardDetent.TRAY, detent())

        // Mini canvas header -> status bar.
        sendDrag(rootSize.width / 2f + rootOrigin.x, sheetTop() + dpPx(18f), 0f, dpPx(5f), steps = 30)
        settled()
        assertEquals("mini canvas header pulled down 150dp rests at the status bar", BoardDetent.DOCK, detent())

        // Status bar -> handle, following the finger down.
        sendDrag(dock().center.x, dock().center.y, 0f, dpPx(slow), steps = 8, beforeUp = { midDrag = heightDp() })
        assertTrue("the bar follows the finger down, got $midDrag", midDrag in 34f..50f)
        settled()
        assertEquals("status bar pulled down 32dp collapses to the handle", BoardDetent.HANDLE, detent())
        assertTrue("collapsing is remembered", onMain { board.dockCollapsed })

        // One fling, one detent: a short flick that stays under the status bar's height lands on it, not past it.
        sendDrag(dock().center.x, dock().center.y, 0f, -dpPx(15f), steps = 3, stepMs = 4L)
        settled()
        assertEquals("fling up from the handle stops at the status bar", BoardDetent.DOCK, detent())
        sendDrag(dock().center.x, dock().center.y, 0f, -dpPx(25f), steps = 3, stepMs = 8L)
        settled()
        assertEquals("fling up from the status bar stops at the mini canvas", BoardDetent.TRAY, detent())

        // Back leaves the mini canvas for the resting detent.
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        settled()
        assertEquals("back from the mini canvas", BoardDetent.DOCK, detent())

        // A blank double tap on the mini canvas leaves it too.
        instrumentation.runOnMainSync { board.openTray() }
        settled()
        assertEquals(BoardDetent.TRAY, detent())
        SystemClock.sleep(1_200) // the tray web view loads on first use
        val blankY = sheetTop() + dpPx(120f)
        sendTap(rootOrigin.x + rootSize.width * 0.5f, blankY)
        SystemClock.sleep(90)
        sendTap(rootOrigin.x + rootSize.width * 0.5f, blankY)
        settled()
        assertEquals("blank double tap closes the mini canvas", BoardDetent.DOCK, detent())

        // A drag that catches a settle animation starts where the sheet is, without a jump.
        val start = heightOf(BoardDetent.DOCK)
        val end = heightOf(BoardDetent.FULL)
        instrumentation.runOnMainSync { board.open() }
        val deadline = SystemClock.uptimeMillis() + 3_000
        var caught: Float?
        do {
            caught = onMain {
                val height = board.sheetHeightPx.floatValue
                if (board.sheetAnimating && height > start + 1f && height < end - 1f) {
                    board.beginSheetDrag()
                    height
                } else null
            }
            if (caught != null) break
            SystemClock.sleep(8)
        } while (SystemClock.uptimeMillis() < deadline)
        checkNotNull(caught) {
            "No intermediate animation frame from ${start / densityVal}dp to ${end / densityVal}dp; " +
                "height=${heightDp()}dp, animating=${onMain { board.sheetAnimating }}"
        }
        assertTrue("drag took over the sheet", onMain { board.sheetDragging })
        SystemClock.sleep(100)
        assertFalse("catching stops the animation", onMain { board.sheetAnimating })
        assertEquals("caught height holds", caught, onMain { board.sheetHeightPx.floatValue }, 0.5f)
        instrumentation.runOnMainSync { board.endSheetDrag(0f, cancelled = false) }
        settled()
        assertTrue("released on a detent", detent() in listOf(BoardDetent.DOCK, BoardDetent.TRAY, BoardDetent.FULL))
        assertEquals(heightOf(detent()) / densityVal, heightDp(), 1.5f)
    }
}
