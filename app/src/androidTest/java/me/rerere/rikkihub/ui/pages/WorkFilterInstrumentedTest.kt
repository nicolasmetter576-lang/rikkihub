package me.rerere.rikkihub.ui.pages

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.work.ValueChoices
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkFilterInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private lateinit var activity: RouteActivity
    private var values by mutableStateOf(listOf("Drafts", "Main conversation"))
    private var selected by mutableStateOf("")

    @Before fun mount() {
        ActivityScenario.launch<RouteActivity>(Intent(instrumentation.targetContext, RouteActivity::class.java)).onActivity {
            activity = it
            it.setContent {
                RikkihubTheme {
                    CompositionLocalProvider(LocalSettings provides Settings()) {
                        Box(Modifier.safeDrawingPadding()) {
                            ValueChoices("All sources", values, selected) { value -> selected = value }
                        }
                    }
                }
            }
        }
    }

    @After fun finish() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
    }

    private fun chips(): List<Pair<String, Boolean>> {
        val found = mutableListOf<Pair<String, Boolean>>()
        fun visit(node: AccessibilityNodeInfo, on: Boolean) {
            val chosen = on || node.isChecked || node.isSelected
            node.text?.let { found += it.toString() to chosen }
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, chosen) }
        }
        automation.rootInActiveWindow?.takeIf { it.packageName == activity.packageName }?.let { visit(it, false) }
        return found
    }

    private fun awaitChips(vararg expected: Pair<String, Boolean>) {
        val end = SystemClock.uptimeMillis() + 10_000L
        while (chips() != expected.toList() && SystemClock.uptimeMillis() < end) SystemClock.sleep(80)
        assertEquals(expected.toList(), chips())
    }

    private fun click(label: String) {
        fun visit(node: AccessibilityNodeInfo, button: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            val target = if (node.isClickable) node else button
            if (node.text?.toString() == label) return target
            for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, target) }?.let { return it }
            return null
        }
        val target = checkNotNull(visit(automation.rootInActiveWindow, null)) { "$label is not clickable" }
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "$label did not accept the click" }
    }

    @Test fun activeFilterStaysListedUntilCleared() {
        awaitChips("All sources" to true, "Drafts" to false, "Main conversation" to false)
        click("Main conversation")
        awaitChips("All sources" to false, "Drafts" to false, "Main conversation" to true)

        instrumentation.runOnMainSync { values = listOf("Notes") }
        awaitChips("All sources" to false, "Main conversation" to true, "Notes" to false)
        instrumentation.runOnMainSync { values = emptyList() }
        awaitChips("All sources" to false, "Main conversation" to true)

        click("All sources")
        awaitChips("All sources" to true)
        assertEquals("", selected)
    }
}
