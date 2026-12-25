package me.rerere.rikkihub.ui.components

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.ui.components.ai.MODEL_LIST_COLLAPSED_PROVIDERS_KEY
import me.rerere.rikkihub.ui.components.ai.ModelSelector
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ModelFirstUseInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui get() = instrumentation.uiAutomation

    private var scenario: ActivityScenario<RouteActivity>? = null
    private val activityRef = AtomicReference<RouteActivity?>(null)

    private var hadCollapsedPref = false
    private var savedCollapsedPref: String? = null

    private data class SelectorFixture(
        val id: Int,
        val providers: List<ProviderSetting>,
        val modelId: Uuid? = null,
        val type: ModelType = ModelType.CHAT,
        val allowProviderSetup: Boolean = true,
    )

    private var fixtureState by mutableStateOf<SelectorFixture?>(null)
    private lateinit var backStack: MutableList<NavKey>
    private lateinit var navigator: Navigator

    @Before
    fun setUp() {
        ui.executeShellCommand("cmd statusbar collapse").close()
        ui.serviceInfo = ui.serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        hadCollapsedPref = prefs.contains(MODEL_LIST_COLLAPSED_PROVIDERS_KEY)
        savedCollapsedPref = prefs.getString(MODEL_LIST_COLLAPSED_PROVIDERS_KEY, null)
        prefs.edit().remove(MODEL_LIST_COLLAPSED_PROVIDERS_KEY).commit()

        runBlocking {
            withTimeout(10_000L) {
                GlobalContext.get().get<SettingsStore>().settingsFlow.first { !it.init }
            }
        }

        backStack = mutableListOf(Screen.Chat(Uuid.random().toString()))
        navigator = Navigator(backStack)
        fixtureState = null
    }

    @After
    fun tearDown() {
        val act = activityRef.getAndSet(null)
        instrumentation.runOnMainSync {
            fixtureState = null
            act?.finish()
        }
        if (act != null) {
            waitForDestroyed(act)
        }
        scenario = null

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (hadCollapsedPref) {
                putString(MODEL_LIST_COLLAPSED_PROVIDERS_KEY, savedCollapsedPref)
            } else {
                remove(MODEL_LIST_COLLAPSED_PROVIDERS_KEY)
            }
        }.commit()
    }

    private fun waitForDestroyed(act: RouteActivity, timeoutMs: Long = 3_000L) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            var destroyed = false
            instrumentation.runOnMainSync { destroyed = act.isDestroyed }
            if (destroyed) return
            SystemClock.sleep(50)
        }
    }

    private fun findHostMarker(): AccessibilityNodeInfo? =
        findVisibleNode { it.contentDescription?.toString() == HOST_MARKER }

    private fun mountSelectorHost(initial: SelectorFixture) {
        val selectLabel = context.getString(R.string.model_list_select_model)
        val launched = ActivityScenario.launch<RouteActivity>(
            Intent(context, RouteActivity::class.java),
        )
        scenario = launched

        repeat(3) {
            if (findHostMarker() != null && findVisibleText(selectLabel) != null) return
            launched.onActivity { act ->
                activityRef.set(act)
                fixtureState = initial
                act.setContent {
                    val current = fixtureState
                    RikkihubTheme {
                        CompositionLocalProvider(
                            LocalSettings provides Settings(providers = current?.providers.orEmpty()),
                            LocalToaster provides rememberToasterState(),
                            LocalNavController provides navigator,
                        ) {
                            Box(
                                Modifier
                                    .safeDrawingPadding()
                                    .padding(16.dp)
                                    .semantics { contentDescription = HOST_MARKER },
                            ) {
                                if (current != null) {
                                    key(current.id) {
                                        ModelSelector(
                                            modelId = current.modelId,
                                            providers = current.providers,
                                            type = current.type,
                                            allowProviderSetup = current.allowProviderSetup,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val deadline = SystemClock.uptimeMillis() + 4_000L
            while (
                SystemClock.uptimeMillis() < deadline &&
                (findHostMarker() == null || findVisibleText(selectLabel) == null)
            ) {
                SystemClock.sleep(100)
            }
        }
        waitFor("model selector trigger") {
            findHostMarker() != null && findVisibleText(selectLabel) != null
        }
    }

    private fun switchFixture(next: SelectorFixture) {
        val selectLabel = context.getString(R.string.model_list_select_model)
        instrumentation.runOnMainSync { fixtureState = null }
        waitFor("previous model sheet dismissed") {
            findVisibleNode { it.isEditable } == null
        }
        instrumentation.runOnMainSync { fixtureState = next }
        waitFor("re-mounted model selector trigger") {
            findHostMarker() != null && findVisibleText(selectLabel) != null
        }
    }

    private fun allAppRoots(): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val seenWindows = mutableSetOf<Int>()
        fun addRoot(root: AccessibilityNodeInfo?) {
            if (root == null) return
            if (root.packageName?.toString() != context.packageName) return
            if (seenWindows.add(root.windowId)) {
                roots += root
            }
        }
        addRoot(ui.rootInActiveWindow)
        ui.windows?.forEach { window -> addRoot(window.root) }
        return roots
    }

    private fun findVisibleNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.isVisibleToUser) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (!bounds.isEmpty && predicate(node)) return node
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i))?.let { return it }
            }
            return null
        }
        for (root in allAppRoots()) {
            visit(root)?.let { return it }
        }
        return null
    }

    private fun countVisibleNodes(predicate: (AccessibilityNodeInfo) -> Boolean): Int {
        var count = 0
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null || !node.refresh()) return
            if (node.isVisibleToUser) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (!bounds.isEmpty && predicate(node)) count++
            }
            for (i in 0 until node.childCount) {
                visit(node.getChild(i))
            }
        }
        allAppRoots().forEach(::visit)
        return count
    }

    private fun matchesLeadingText(raw: String, label: String): Boolean =
        raw == label || raw.startsWith("$label\n") || raw.startsWith("$label, ")

    private fun findVisibleText(label: String, allowMergedPrefix: Boolean = false): AccessibilityNodeInfo? =
        findVisibleNode { node ->
            if (node.isEditable) return@findVisibleNode false
            val text = node.text?.toString()
            val desc = node.contentDescription?.toString()
            if (allowMergedPrefix) {
                (text != null && matchesLeadingText(text, label)) ||
                    (desc != null && matchesLeadingText(desc, label))
            } else {
                text == label || desc == label
            }
        }

    private fun lastScreen(): NavKey? {
        var top: NavKey? = null
        instrumentation.runOnMainSync { top = backStack.lastOrNull() }
        return top
    }

    private fun waitFor(label: String, timeoutMs: Long = 10_000L, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(60)
        }
        error("Timed out waiting for $label")
    }

    private fun tapText(label: String) {
        waitFor("clickable $label") {
            var target = findVisibleText(label)
            while (target != null && !target.isClickable) target = target.parent
            target?.isEnabled == true && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun openModelSheet() {
        tapText(context.getString(R.string.model_list_select_model))
        waitFor("model search field") { findVisibleNode { it.isEditable } != null }
    }

    private fun setSearchText(query: String) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
        }
        waitFor("set model search text '$query'") {
            val field = findVisibleNode { it.isEditable } ?: return@waitFor false
            if (query.isNotEmpty() && field.text?.toString() == query) return@waitFor true
            if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return@waitFor false
            if (query.isEmpty()) return@waitFor true
            SystemClock.sleep(40)
            findVisibleNode { it.isEditable }?.text?.toString() == query
        }
    }

    private fun settleUi() {
        runCatching { ui.waitForIdle(200, 3_000) }
        SystemClock.sleep(150)
    }

    @Test
    fun freshInstallShowsSetupAlongsideCliAndGptSearchHidesCliWithClear() {
        val providers = listOf(
            ProviderSetting.OpenAI(name = "OpenAI", enabled = true, models = emptyList()),
            ProviderSetting.AntigravityCli(enabled = true, name = "Antigravity CLI", models = emptyList()),
        )
        mountSelectorHost(SelectorFixture(id = 1, providers = providers))
        openModelSheet()

        val setupTitle = context.getString(R.string.setting_page_config_api_title)
        val setupHint = context.getString(R.string.model_list_setup_hint)
        val setupButton = context.getString(R.string.model_list_setup_provider)
        val noSearchResult = context.getString(R.string.model_list_search_no_result)
        val clearSearch = context.getString(R.string.setting_page_search_clear)
        val cliLocal = context.getString(R.string.agy_local)

        waitFor("first-use setup guidance and CLI group") {
            findVisibleText(setupTitle) != null &&
                findVisibleText(setupHint) != null &&
                findVisibleText(setupButton) != null &&
                findVisibleText("Antigravity CLI") != null &&
                findVisibleText(cliLocal) != null
        }
        assertNull("Search no-result should not appear before searching", findVisibleText(noSearchResult))

        setSearchText("GPT")
        waitFor("GPT search hides CLI and keeps setup guidance") {
            findVisibleText(noSearchResult) != null &&
                findVisibleText(clearSearch) != null &&
                findVisibleText(setupTitle) != null &&
                findVisibleText(setupButton) != null &&
                findVisibleText("Antigravity CLI") == null &&
                findVisibleText(cliLocal) == null
        }
        assertEquals(
            "No-matching-models text should appear once",
            1,
            countVisibleNodes { it.text?.toString() == noSearchResult },
        )

        tapText(clearSearch)
        waitFor("clearing search restores CLI group") {
            findVisibleText("Antigravity CLI") != null &&
                findVisibleText(cliLocal) != null &&
                findVisibleText(noSearchResult) == null &&
                findVisibleText(setupTitle) != null
        }

        tapText(setupButton)
        waitFor("setup button dismisses sheet and routes to SettingProvider") {
            findVisibleText(setupTitle) == null && lastScreen() == Screen.SettingProvider
        }
        assertEquals(Screen.SettingProvider, lastScreen())
    }

    @Test
    fun readyModelsAndNonChatEmptyStatesSuppressFirstUseBannerWithoutDuplicateTitles() {
        val chatModel = Model(modelId = "gpt-4.1", displayName = "GPT-4.1", type = ModelType.CHAT)
        val readyProviders = listOf(
            ProviderSetting.OpenAI(name = "OpenAI", enabled = true, models = listOf(chatModel)),
            ProviderSetting.AntigravityCli(enabled = true, name = "Antigravity CLI", models = emptyList()),
        )
        val setupTitle = context.getString(R.string.setting_page_config_api_title)
        val setupButton = context.getString(R.string.model_list_setup_provider)
        val noSearchResult = context.getString(R.string.model_list_search_no_result)
        val noMatchingModels = context.getString(R.string.model_list_no_matching_models)
        val clearSearch = context.getString(R.string.setting_page_search_clear)
        val cliLocal = context.getString(R.string.agy_local)

        mountSelectorHost(SelectorFixture(id = 1, providers = readyProviders))
        openModelSheet()

        waitFor("ready chat model and CLI group visible") {
            findVisibleText("GPT-4.1", allowMergedPrefix = true) != null &&
                findVisibleText("Antigravity CLI") != null
        }
        assertNull("Ready chat models must not show unconfigured banner", findVisibleText(setupTitle))
        assertNull("Ready chat models must not show setup button", findVisibleText(setupButton))

        setSearchText("XYZ")
        waitFor("unmatched search shows only search-no-result and clear") {
            findVisibleText(noSearchResult) != null &&
                findVisibleText(clearSearch) != null &&
                findVisibleText("GPT-4.1", allowMergedPrefix = true) == null &&
                findVisibleText("Antigravity CLI") == null &&
                findVisibleText(cliLocal) == null
        }
        assertEquals(
            "Search no-result should not duplicate",
            1,
            countVisibleNodes { it.text?.toString() == noSearchResult },
        )
        assertNull("Search miss with ready models must not show unconfigured banner", findVisibleText(setupTitle))
        assertNull("Search miss with ready models must not show empty-state title", findVisibleText(noMatchingModels))

        tapText(clearSearch)
        waitFor("clearing search restores GPT-4.1") {
            findVisibleText("GPT-4.1", allowMergedPrefix = true) != null &&
                findVisibleText(noSearchResult) == null
        }

        // Only non-chat models available: show "No models available to pick", never "No models configured".
        val imageOnlyProviders = listOf(
            ProviderSetting.OpenAI(
                name = "Image Only",
                enabled = true,
                models = listOf(Model(modelId = "gpt-image-1", displayName = "Image Model", type = ModelType.IMAGE)),
            ),
        )
        switchFixture(SelectorFixture(id = 2, providers = imageOnlyProviders, type = ModelType.CHAT))
        openModelSheet()

        waitFor("non-chat empty state visible") {
            findVisibleText(noMatchingModels) != null
        }
        assertNull("Image-only provider must not show unconfigured title", findVisibleText(setupTitle))
        assertNull("Image-only provider must not show setup button", findVisibleText(setupButton))

        setSearchText("GPT")
        settleUi()
        assertNotNull("Empty state remains visible while searching", findVisibleText(noMatchingModels))
        assertEquals(
            "Empty state title must not duplicate while searching",
            1,
            countVisibleNodes { !it.isEditable && it.text?.toString() == noMatchingModels },
        )
        assertNull("Empty state must not also show search-no-result", findVisibleText(noSearchResult))
    }

    @Test
    fun disabledAndConnectionTesterStatesShowCleanEmptyWithoutUnconfiguredOrSetupButton() {
        val setupTitle = context.getString(R.string.setting_page_config_api_title)
        val setupButton = context.getString(R.string.model_list_setup_provider)
        val gotoProviders = context.getString(R.string.model_list_goto_providers)
        val allDisabled = context.getString(R.string.model_list_all_disabled)
        val noMatchingModels = context.getString(R.string.model_list_no_matching_models)
        val noSearchResult = context.getString(R.string.model_list_search_no_result)

        // (a) All providers disabled: keep disabled message, never show "No models configured" or contradictory search miss.
        val disabledProviders = listOf(
            ProviderSetting.OpenAI(
                name = "Disabled OpenAI",
                enabled = false,
                models = listOf(Model(modelId = "gpt-4.1", displayName = "GPT-4.1", type = ModelType.CHAT)),
            ),
        )
        mountSelectorHost(SelectorFixture(id = 1, providers = disabledProviders, allowProviderSetup = true))
        openModelSheet()

        waitFor("all-disabled state visible") {
            findVisibleText(allDisabled) != null
        }
        assertNull("All-disabled state must not show unconfigured banner", findVisibleText(setupTitle))
        assertNull("All-disabled state must not show setup button", findVisibleText(setupButton))

        setSearchText("GPT")
        settleUi()
        assertNotNull("All-disabled state remains visible while searching", findVisibleText(allDisabled))
        assertNull("All-disabled state must not show contradictory search-no-result", findVisibleText(noSearchResult))
        assertNull("All-disabled state must not show unconfigured banner while searching", findVisibleText(setupTitle))

        // (b) allowProviderSetup = false (e.g. ProviderConnectionTester with a single empty provider):
        // suppress both first-use setup banner and ModelListEmptyState's "Go to provider settings" button.
        val connectionTesterProviders = listOf(
            ProviderSetting.OpenAI(name = "Draft OpenAI", enabled = true, models = emptyList()),
        )
        switchFixture(
            SelectorFixture(
                id = 2,
                providers = connectionTesterProviders,
                allowProviderSetup = false,
            ),
        )
        openModelSheet()

        waitFor("connection tester empty state visible") {
            findVisibleText(noMatchingModels) != null
        }
        assertNull("allowProviderSetup=false must suppress unconfigured title", findVisibleText(setupTitle))
        assertNull("allowProviderSetup=false must suppress Configure providers button", findVisibleText(setupButton))
        assertNull("allowProviderSetup=false must suppress Go to provider settings button", findVisibleText(gotoProviders))

        setSearchText("GPT")
        settleUi()
        assertEquals(
            "allowProviderSetup=false must not duplicate empty state title while searching",
            1,
            countVisibleNodes { !it.isEditable && it.text?.toString() == noMatchingModels },
        )
        assertNull("allowProviderSetup=false must not show search-no-result banner", findVisibleText(noSearchResult))
        assertNull("allowProviderSetup=false must still hide Go to provider settings", findVisibleText(gotoProviders))
    }

    private companion object {
        const val PREFS_NAME = "rikkihub.preferences"
        const val HOST_MARKER = "model_first_use_test_host"
    }
}
