package me.rerere.rikkihub.ui.components

import android.content.Intent
import android.graphics.Rect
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
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AntigravityCliModelListInstrumentedTest {
    private var effort by mutableStateOf<String?>(null)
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

    private fun withSelector(
        providers: List<ProviderSetting>,
        currentModel: Model,
        initialEffort: String,
        checkPicker: () -> Unit,
    ) {
        val settings = Settings(providers = providers)
        effort = initialEffort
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
                                ModelSelector(currentModel.id, settings.providers, ModelType.CHAT,
                                    currentCliEffort = effort, onSelectWithEffort = { _, selected -> effort = selected })
                            }
                        }
                    }
                }
            }
            checkPicker()
        }
    }

    @Test fun selectedFirstModelOpensBelowTheStickyHeaderOfTheSecondProvider() {
        val gateway = ProviderSetting.OpenAI(models = listOf(Model(modelId = "gateway")))
        val info = CliModelInfo(listOf(CliEffortOption("high", "High")), toolHandoff = true)
        val cli = AntigravityCli(hostId = "fixture").withCatalog(buildMap {
            put("neon", "Gemini 4 Neon" to info)
            // Keep enough rows after the selection to prevent end-of-list scroll correction.
            repeat(12) { put("model-$it", "Model $it" to info) }
        })
        withSelector(listOf(gateway, cli), cli.models.first(), "high") {
            tap("Gemini 4 Neon · High")
            node(context.getString(R.string.agy_local))
            instrumentation.uiAutomation.waitForIdle(250, 5_000)
            val notice = context.getString(R.string.agy_notice)
            val headerEnd = findNode { it.text?.toString() == notice } ?: node(context.getString(R.string.agy_local))
            val header = Rect().also { headerEnd.getBoundsInScreen(it) }
            val title = node("Gemini 4 Neon", allowMergedPrefix = true)
            val bounds = Rect().also { title.getBoundsInScreen(it) }
            assertTrue("Selected model $bounds overlaps header ending at $header",
                title.isVisibleToUser && !bounds.isEmpty && bounds.top >= header.bottom)
        }
    }

    @Test fun oneTapRepairsTheSlotAndAnotherLevelIsVisibleAfterDismiss() {
        val info = CliModelInfo(listOf(CliEffortOption("high", "Level H"), CliEffortOption("low", "Level L")), "low")
        val cli = AntigravityCli(hostId = "fixture").withCatalog(mapOf("fixture" to ("Neon" to info)))
        val defaultLabel = context.getString(R.string.setting_display_page_chat_font_family_default)
        fun awaitClosed() = waitFor("sheet dismiss") { findNode { it.text?.toString() == "Level H" } == null }
        withSelector(listOf(cli), cli.models.single(), "retired") {
            // The cached list is only a reference: a level missing from it neither blocks the model nor gets cleared.
            tap("Neon")
            node("Level H")
            for (warning in listOf(R.string.agy_effort_removed, R.string.agy_reset)) {
                val text = context.getString(warning)
                assertNull(text, findNode { it.text?.toString() == text })
            }
            tap("Neon", allowMergedPrefix = true)
            awaitClosed()
            assertEquals("retired", effort)

            tap("Neon")
            tap(defaultLabel)
            awaitClosed()
            assertNull(effort)

            tap("Neon")
            tap("Level H")
            awaitClosed()
            assertEquals("high", effort)
            tap("Neon · Level H")
            node("Level H")
            tap("Neon", allowMergedPrefix = true)
            awaitClosed()
            assertEquals("high", effort)
            node("Neon · Level H")
        }
    }
}
