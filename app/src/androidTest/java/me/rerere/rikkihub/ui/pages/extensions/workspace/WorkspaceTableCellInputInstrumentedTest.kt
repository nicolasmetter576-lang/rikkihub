package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 补-6：聚焦的表格单元格在两次输入挨得很近时（快打、输入法连续上屏、卡帧），
 * `LaunchedEffect(raw)` 拿着上一次输入的回声把单元格改回旧值，吞掉后一次输入。
 * 用无障碍 SET_TEXT 连发两次来制造这个时序，重复多轮统计被吞的次数。
 */
@RunWith(AndroidJUnit4::class)
class WorkspaceTableCellInputInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrumentation.uiAutomation
    private lateinit var scenario: ActivityScenario<RouteActivity>
    private var activity: RouteActivity? = null
    private val flush = WorkspaceEditorFlushController()
    private val state = TextFieldState("前言\n\n| 列一 | 列二 |\n| --- | --- |\n| cellzq | 2 |\n\n尾声")

    @Before
    fun showEditor() {
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        scenario = ActivityScenario.launch(Intent(instrumentation.targetContext, RouteActivity::class.java))
        // RouteActivity can recreate itself right after launch (settings arriving), dropping the
        // replaced content; put the editor back until it stays.
        repeat(3) {
            if (find { it.text?.toString() == "cellzq" } != null) return@repeat
            scenario.onActivity { activity ->
                this.activity = activity
                activity.setContent {
                    RikkihubTheme {
                        CompositionLocalProvider(
                            LocalSettings provides Settings(),
                            LocalToaster provides rememberToasterState(),
                        ) {
                            WorkspaceMarkdownEditor(
                                state = state,
                                markdown = true,
                                flushController = flush,
                                // Keep the toolbar clear of the status bar: a swipe there opens the shade.
                                modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                            )
                        }
                    }
                }
            }
            val deadline = SystemClock.uptimeMillis() + 4_000
            while (SystemClock.uptimeMillis() < deadline && find { it.text?.toString() == "cellzq" } == null) {
                SystemClock.sleep(200)
            }
        }
        val cell = node { it.text?.toString() == "cellzq" }
        click(cell)
        waitFor { focusedInput()?.text?.toString() == "cellzq" }
        SystemClock.sleep(600)
    }

    @After
    fun close() {
        // ActivityScenario.close()/onActivity wait for an idle main thread, which a focused text field never gives
        activity?.let { instrumentation.runOnMainSync { it.finish() } }
    }

    @Test
    fun backToBackInputsAreNeverRevertedByTheirOwnEcho() {
        val swallowed = mutableListOf<String>()
        repeat(ROUNDS) { round ->
            val first = "r${round}a"
            val second = "r${round}ab"
            val field = checkNotNull(focusedInput())
            setText(field, first)
            setText(field, second)
            SystemClock.sleep(250)
            val shown = focusedInput()?.text?.toString()
            if (shown != second) swallowed += "$second -> $shown"
        }
        assertTrue("swallowed ${swallowed.size}/$ROUNDS inputs: $swallowed", swallowed.isEmpty())
        SystemClock.sleep(400)
        assertTrue(state.text.toString(), state.text.contains("r${ROUNDS - 1}ab"))
        assertEquals(1, Regex("r${ROUNDS - 1}ab").findAll(state.text).count())
    }

    @Test
    fun leavingImmediatelyCommitsTheFocusedCellWithoutChangingItsFocus() {
        setText(checkNotNull(focusedInput()), "last cell before leaving")
        instrumentation.runOnMainSync { flush.flushNow() }
        assertTrue(state.text.toString(), "last cell before leaving" in state.text)
        assertEquals("last cell before leaving", focusedInput()?.text?.toString())
    }

    @Test
    fun undoRightAfterACellEditKeepsTheTableUndone() {
        // A first edit that lands gives the editor an undo history, so 撤销 is enabled from here on.
        setText(checkNotNull(focusedInput()), "warm")
        SystemClock.sleep(600)
        val initial = state.text.toString()
        assertTrue(initial, "warm" in initial)
        // Disabled (not clickable) until there is something to undo or a pending cell edit.
        fun undoButton() = find { it.text?.toString() in setOf("撤销", "Undo") }
        // The toolbar scrolls sideways; bring 撤销 on screen first.
        repeat(10) {
            if (undoButton() != null) return@repeat
            val anyItem = checkNotNull(find { it.text?.toString() in setOf("查找", "标题", "代码", "表格", "Find") }) { "toolbar not found" }
            swipeLeft(Rect().also(anyItem::getBoundsInScreen).centerY().toFloat())
            SystemClock.sleep(400)
        }
        val undo = checkNotNull(undoButton())
        setText(checkNotNull(focusedInput()), "undozq")
        // Within the 120 ms debounce: the toolbar's undo flushes the pending cell edit, then undoes it.
        click(undo)
        SystemClock.sleep(600)
        assertEquals(initial, state.text.toString())

        // The focused cell shows the undone value, and typing on must not bring "undozq" back.
        waitFor { focusedInput()?.text?.toString() == "warm" }
        setText(checkNotNull(focusedInput()), "warm2")
        SystemClock.sleep(600)
        val doc = state.text.toString()
        assertTrue(doc, "warm2" in doc)
        assertTrue(doc, "undozq" !in doc)
    }

    private fun setText(field: AccessibilityNodeInfo, text: String) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
    }

    // findFocus() stops at the AndroidComposeView; the focused cell is a semantics node below it
    private fun focusedInput(): AccessibilityNodeInfo? = find { it.isEditable && it.isFocused }

    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(current: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            current.refresh()
            if (predicate(current)) return current
            for (i in 0 until current.childCount) current.getChild(i)?.let { child ->
                visit(child)?.let { return it }
            }
            return null
        }
        // The editor toolbar can sit in its own window, so search every interactive window.
        return (listOfNotNull(automation.rootInActiveWindow) + automation.windows.mapNotNull { it.root })
            .firstNotNullOfOrNull(::visit)
    }

    private fun node(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        waitFor { find(predicate) != null }
        return find(predicate)!!
    }

    private fun click(node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        val x = bounds.centerX()
        val y = bounds.centerY()
        val down = SystemClock.uptimeMillis()
        listOf(
            android.view.MotionEvent.ACTION_DOWN to down,
            android.view.MotionEvent.ACTION_UP to down + 60,
        ).forEach { (action, time) ->
            val event = android.view.MotionEvent.obtain(down, time, action, x.toFloat(), y.toFloat(), 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            automation.injectInputEvent(event, true)
            event.recycle()
        }
    }

    private fun swipeLeft(y: Float) {
        val down = SystemClock.uptimeMillis()
        val width = instrumentation.targetContext.resources.displayMetrics.widthPixels
        val xs = (0..10).map { width * (0.85f - 0.07f * it) }
        xs.forEachIndexed { i, x ->
            val action = when (i) {
                0 -> android.view.MotionEvent.ACTION_DOWN
                xs.lastIndex -> android.view.MotionEvent.ACTION_UP
                else -> android.view.MotionEvent.ACTION_MOVE
            }
            val event = android.view.MotionEvent.obtain(down, down + i * 20L, action, x, y, 0).apply {
                source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            }
            automation.injectInputEvent(event, true)
            event.recycle()
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        assertTrue("UI condition timed out", condition())
    }

    private companion object {
        const val ROUNDS = 40
    }
}
