package me.rerere.rikkihub.ui.components

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.ai.provider.CliEffortOption
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.cli.withCatalog
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AntigravityCliModelListInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun allRoots(): List<AccessibilityNodeInfo> {
        val ui = instrumentation.uiAutomation
        val list = mutableListOf<AccessibilityNodeInfo>()
        ui.rootInActiveWindow?.let { list += it }
        ui.windows?.forEach { w -> w.root?.let { root -> if (root !in list) list += root } }
        return list
    }

    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (predicate(node)) return node
            for (i in 0 until node.childCount) {
                visit(node.getChild(i))?.let { return it }
            }
            return null
        }
        for (root in allRoots()) {
            visit(root)?.let { return it }
        }
        return null
    }

    private fun waitFor(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    private fun node(label: String, allowMergedPrefix: Boolean = false): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitFor("visible text: $label") {
            found = findNode { candidate ->
                val raw = candidate.text?.toString() ?: return@findNode false
                raw == label || (allowMergedPrefix && (raw.startsWith("$label, ") || raw.startsWith("$label\n")))
            }
            found != null
        }
        return checkNotNull(found)
    }

    private fun tap(label: String, allowMergedPrefix: Boolean = false) {
        val start = node(label, allowMergedPrefix)
        var cur: AccessibilityNodeInfo? = start
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            cur = cur.parent
        }
        assertTrue(label, start.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    @Test fun oneTapRepairsTheSlotAndAnotherLevelIsVisibleAfterDismiss() {
        val info = CliModelInfo(listOf(CliEffortOption("high", "Level H"), CliEffortOption("low", "Level L")), "low")
        val cli = AntigravityCli(hostId = "fixture").withCatalog(mapOf("fixture" to ("Neon" to info)))
        val settings = Settings(providers = listOf(cli))
        val resetLabel = context.getString(R.string.agy_reset)
        ActivityScenario.launch<RouteActivity>(Intent(context, RouteActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    RikkihubTheme {
                        CompositionLocalProvider(
                            LocalSettings provides settings,
                            LocalToaster provides rememberToasterState(),
                            LocalNavController provides remember { Navigator(mutableListOf()) },
                        ) {
                            Box(Modifier.statusBarsPadding().padding(24.dp)) {
                                var effort by remember { mutableStateOf<String?>("retired") }
                                ModelSelector(cli.models.single().id, settings.providers, ModelType.CHAT,
                                    currentCliEffort = effort, onSelectWithEffort = { _, selected -> effort = selected })
                            }
                        }
                    }
                }
            }
            tap("Neon · " + context.getString(R.string.agy_effort_removed))
            tap(resetLabel)
            waitFor("sheet dismiss after reset") { findNode { it.text?.toString() == resetLabel } == null }
            tap("Neon")
            tap("Level H")
            waitFor("sheet dismiss after Level H") { findNode { it.text?.toString() == "Level H" } == null }
            tap("Neon · Level H")
            node("Level H")
            tap("Neon", allowMergedPrefix = true)
            waitFor("sheet dismiss after model tap") { findNode { it.text?.toString() == "Level H" } == null }
            node("Neon · Level H")
        }
    }
}
