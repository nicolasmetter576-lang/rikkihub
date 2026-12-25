package me.rerere.rikkihub.ui.pages

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.ai.mcp.McpManager
import me.rerere.rikkihub.data.datastore.DEFAULT_CODEX_PROVIDER_ID
import me.rerere.rikkihub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.ui.components.ui.SettingSearchTarget
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.pages.setting.SettingProviderPage
import me.rerere.rikkihub.ui.pages.setting.SettingVM
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.floor
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class SettingProviderDiscoveryInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val ui get() = instrumentation.uiAutomation

    private var scenario: ActivityScenario<RouteActivity>? = null
    private val activityRef = AtomicReference<RouteActivity?>(null)

    private lateinit var tempDir: File
    private lateinit var appScope: AppScope
    private lateinit var store: SettingsStore
    private lateinit var vm: SettingVM
    private lateinit var backStack: MutableList<NavKey>
    private lateinit var navigator: Navigator

    private var mounted by mutableStateOf(true)
    private var mountKey by mutableIntStateOf(0)
    private var containerHeight by mutableStateOf<Dp?>(null)

    @Before
    fun setUp() {
        ui.executeShellCommand("cmd statusbar collapse").close()
        ui.serviceInfo = ui.serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }

        tempDir = File(context.cacheDir, "provider-discovery-test-${Uuid.random()}").apply { mkdirs() }
        appScope = AppScope()
        val dataStore = PreferenceDataStoreFactory.create(scope = appScope) {
            File(tempDir, "settings.preferences_pb")
        }
        val runtime = MutationRuntime(File(tempDir, "runtime"), File(tempDir, "restore.marker"))
        store = SettingsStore.forTesting(
            dataStore = dataStore,
            runtime = runtime,
            scope = appScope,
        )
        val mcpManager = GlobalContext.get().get<McpManager>()
        vm = SettingVM(store, mcpManager, appScope)

        runBlocking {
            withTimeout(10_000L) {
                GlobalContext.get().get<SettingsStore>().settingsFlow.first { !it.init }
            }
        }

        backStack = mutableListOf(Screen.Setting, Screen.SettingProvider)
        navigator = Navigator(backStack)
        mounted = true
        mountKey = 0
        containerHeight = null
    }

    @After
    fun tearDown() {
        val act = activityRef.getAndSet(null)
        instrumentation.runOnMainSync {
            mounted = false
            act?.finish()
        }
        if (act != null) {
            waitForDestroyed(act)
        }
        scenario = null
        if (::vm.isInitialized) {
            vm.viewModelScope.cancel()
        }
        if (::appScope.isInitialized) {
            appScope.cancel()
        }
        if (::tempDir.isInitialized) {
            tempDir.deleteRecursively()
        }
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

    private fun buildSeedList(
        featured: List<ProviderSetting>,
        hiddenNamePrefix: String,
        hiddenEnabled: (Int) -> Boolean = { true },
    ): List<ProviderSetting> {
        val featuredIds = featured.mapTo(HashSet()) { it.id }
        require(featuredIds.size == featured.size) { "Duplicate provider IDs in featured list" }
        val remaining = DEFAULT_PROVIDERS
            .filter { it.id !in featuredIds }
            .mapIndexed { index, provider ->
                provider.copyProvider(
                    name = "$hiddenNamePrefix $index",
                    enabled = hiddenEnabled(index),
                )
            }
        return featured + remaining
    }

    private fun seedProviders(providers: List<ProviderSetting>) = runBlocking {
        val defaultIds = DEFAULT_PROVIDERS.mapTo(HashSet()) { it.id }
        require(providers.size == DEFAULT_PROVIDERS.size && providers.mapTo(HashSet()) { it.id } == defaultIds) {
            "Seeded providers must contain every built-in DEFAULT_PROVIDERS id exactly once"
        }
        val expected = providers.map { Triple(it.id, it.name, it.enabled) }
        store.update { it.copy(providers = providers) }
        withTimeout(10_000L) {
            store.settingsFlow.first {
                !it.init && it.providers.map { p -> Triple(p.id, p.name, p.enabled) } == expected
            }
        }
    }

    private fun findHostMarker(): AccessibilityNodeInfo? =
        findVisibleNode { it.contentDescription?.toString() == HOST_MARKER }

    private fun mountProviderPage(
        height: Dp? = null,
        expectedFirstProviderName: String,
    ) {
        containerHeight = height
        val launched = ActivityScenario.launch<RouteActivity>(
            Intent(context, RouteActivity::class.java),
        )
        scenario = launched

        repeat(3) {
            if (findHostMarker() != null && findProviderRow(expectedFirstProviderName) != null) return
            launched.onActivity { act ->
                activityRef.set(act)
                act.setContent {
                    val constrainedHeight = containerHeight
                    val isMounted = mounted
                    val currentKey = mountKey
                    RikkihubTheme {
                        CompositionLocalProvider(
                            LocalNavController provides navigator,
                            LocalSettings provides Settings(),
                            LocalToaster provides rememberToasterState(),
                        ) {
                            val boxModifier = (if (constrainedHeight != null) {
                                Modifier
                                    .fillMaxWidth()
                                    .safeDrawingPadding()
                                    .height(constrainedHeight)
                                    .consumeWindowInsets(WindowInsets.ime)
                            } else {
                                Modifier
                                    .fillMaxSize()
                                    .safeDrawingPadding()
                            }).semantics { contentDescription = HOST_MARKER }
                            Box(modifier = boxModifier) {
                                if (isMounted) {
                                    key(currentKey) {
                                        SettingProviderPage(vm = vm)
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
                (findHostMarker() == null || findProviderRow(expectedFirstProviderName) == null)
            ) {
                SystemClock.sleep(100)
            }
        }
        waitFor("provider page ready ($expectedFirstProviderName)") {
            findHostMarker() != null && findProviderRow(expectedFirstProviderName) != null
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

    private fun matchesLeadingText(raw: String, label: String): Boolean =
        raw == label || raw.startsWith("$label\n") || raw.startsWith("$label, ")

    private fun hasDirectOrSelfContentDescription(node: AccessibilityNodeInfo, label: String): Boolean {
        if (node.contentDescription?.toString() == label) return true
        for (i in 0 until node.childCount) {
            if (node.getChild(i)?.contentDescription?.toString() == label) return true
        }
        return false
    }

    private fun clickableRowContainer(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable) return current
            current = current.parent
        }
        return node
    }

    private fun findProviderRow(name: String): AccessibilityNodeInfo? =
        findVisibleNode { node ->
            !node.isCheckable &&
                !node.isEditable &&
                node.text?.toString()?.let { matchesLeadingText(it, name) } == true
        }

    private fun findProviderSwitch(name: String): AccessibilityNodeInfo? =
        findVisibleNode { node ->
            node.isCheckable && node.isClickable && hasDirectOrSelfContentDescription(node, name)
        }

    private fun findReorderHandle(name: String): AccessibilityNodeInfo? {
        val label = context.getString(R.string.setting_provider_page_reorder, name)
        return findVisibleNode { node ->
            node.contentDescription?.toString() == label
        }
    }

    private fun findSearchField(): AccessibilityNodeInfo? {
        val label = context.getString(R.string.setting_provider_page_search_providers)
        return findVisibleNode { node ->
            node.isEditable && hasDirectOrSelfContentDescription(node, label)
        }
    }

    private fun findExactText(label: String): AccessibilityNodeInfo? =
        findVisibleNode { node -> !node.isEditable && node.text?.toString() == label }

    private fun findByContentDescription(label: String): AccessibilityNodeInfo? =
        findVisibleNode { node -> node.contentDescription?.toString() == label }

    private fun findScrollableList(): AccessibilityNodeInfo? =
        findVisibleNode { node ->
            !node.isEditable &&
                node.isScrollable &&
                node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ||
                        it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                }
        }

    private fun waitFor(label: String, timeoutMs: Long = 10_000L, stepMs: Long = 50L, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(stepMs)
        }
        error("Timed out waiting for $label")
    }

    private fun setSearchText(query: String) {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query)
        }
        waitFor("set provider search query '$query'") {
            val field = findSearchField() ?: return@waitFor false
            if (query.isNotEmpty() && field.text?.toString() == query) return@waitFor true
            if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return@waitFor false
            if (query.isEmpty()) return@waitFor true
            SystemClock.sleep(40)
            findSearchField()?.text?.toString() == query
        }
    }

    private fun clickNode(label: String, finder: () -> AccessibilityNodeInfo?) {
        waitFor("clickable $label") {
            var target = finder()
            while (target != null && !target.isClickable) target = target.parent
            target?.isEnabled == true && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun customActionLabels(node: AccessibilityNodeInfo): Set<String> =
        node.actionList.mapNotNull { it.label?.toString() }.toSet()

    private fun performCustomAction(providerName: String, actionLabel: String) {
        waitFor("custom action '$actionLabel' on $providerName") {
            val handle = findReorderHandle(providerName) ?: return@waitFor false
            val action = handle.actionList.firstOrNull { it.label?.toString() == actionLabel }
                ?: return@waitFor false
            handle.performAction(action.id)
        }
    }

    private fun focusReorderHandle(providerName: String) {
        waitFor("focus reorder handle for $providerName") {
            instrumentation.setInTouchMode(false)
            val handle = findReorderHandle(providerName) ?: return@waitFor false
            if (!handle.isFocused) {
                handle.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            }
            findReorderHandle(providerName)?.isFocused == true
        }
    }

    private fun sendHardwareKey(keyCode: Int) {
        val downTime = SystemClock.uptimeMillis()
        val downEvent = KeyEvent(
            downTime,
            downTime,
            KeyEvent.ACTION_DOWN,
            keyCode,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD,
        )
        val upEvent = KeyEvent(
            downTime,
            downTime + 25L,
            KeyEvent.ACTION_UP,
            keyCode,
            0,
            0,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD,
        )
        assertTrue("Failed to inject key down $keyCode", ui.injectInputEvent(downEvent, true))
        assertTrue("Failed to inject key up $keyCode", ui.injectInputEvent(upEvent, true))
    }

    private fun AccessibilityNodeInfo.isSelectionHighlight(): Boolean =
        isSelected || (isCheckable && isChecked && !isClickable)

    private fun isProviderHighlighted(name: String): Boolean {
        var current: AccessibilityNodeInfo? = findProviderRow(name) ?: return false
        while (current != null) {
            if (current.isSelectionHighlight()) return true
            current = current.parent
        }
        return false
    }

    private fun isAnyNodeSelected(): Boolean =
        findVisibleNode { it.isSelectionHighlight() } != null

    private fun currentSettingSearch(): SettingSearchTarget? {
        var current: SettingSearchTarget? = null
        instrumentation.runOnMainSync { current = navigator.settingSearch }
        return current
    }

    private fun setSettingSearch(target: SettingSearchTarget?) {
        instrumentation.runOnMainSync { navigator.settingSearch = target }
    }

    private fun storedProviders(): List<ProviderSetting> = store.settingsFlow.value.providers

    @Test
    fun providerSearchTrimsOuterSpacesTogglesByIdWithoutHarmingHiddenAndClears() {
        val defaultOpenAis = DEFAULT_PROVIDERS.filterIsInstance<ProviderSetting.OpenAI>()
        val openAi = defaultOpenAis[0].copyProvider(name = "OpenAI", enabled = true)
        val mySpace = defaultOpenAis[1].copyProvider(name = "My Space", enabled = false)
        val codex = DEFAULT_PROVIDERS.first { it.id == DEFAULT_CODEX_PROVIDER_ID }
            .copyProvider(name = "Codex", enabled = false)
        val claude = DEFAULT_PROVIDERS.filterIsInstance<ProviderSetting.Claude>().first()
            .copyProvider(name = "Claude", enabled = true)
        val seeded = buildSeedList(
            featured = listOf(openAi, mySpace, codex, claude),
            hiddenNamePrefix = "Hidden",
            hiddenEnabled = { it % 2 == 0 },
        )
        val expectedAfterToggle = seeded.map { provider ->
            Triple(provider.id, provider.name, if (provider.id == codex.id) true else provider.enabled)
        }
        seedProviders(seeded)
        mountProviderPage(expectedFirstProviderName = "OpenAI")

        val upLabel = context.getString(R.string.assistive_move_up)
        val downLabel = context.getString(R.string.assistive_move_down)
        val noResultLabel = context.getString(R.string.setting_provider_page_search_no_result)
        val clearLabel = context.getString(R.string.setting_page_search_clear)

        assertNotNull("Provider search field must expose accessible label", findSearchField())

        // Trim outer whitespace while keeping raw input text and disabling reorder while filtering.
        setSearchText(" Codex ")
        waitFor("only Codex visible for ' Codex '") {
            findProviderRow("Codex") != null &&
                findProviderRow("OpenAI") == null &&
                findProviderRow("My Space") == null &&
                findProviderRow("Claude") == null &&
                findProviderRow("Hidden 0") == null
        }
        assertEquals(" Codex ", findSearchField()?.text?.toString())

        val filteredHandle = checkNotNull(findReorderHandle("Codex"))
        assertFalse("Reorder handle must be disabled while filtering", filteredHandle.isEnabled)
        assertFalse(upLabel in customActionLabels(filteredHandle))
        assertFalse(downLabel in customActionLabels(filteredHandle))

        // Toggle Codex switch while filtered and verify only Codex.enabled changes across all 22 providers.
        val codexSwitchBefore = checkNotNull(findProviderSwitch("Codex"))
        assertFalse("Codex should start disabled", codexSwitchBefore.isChecked)
        clickNode("Codex switch") { findProviderSwitch("Codex") }
        waitFor("Codex toggled enabled in DataStore") {
            storedProviders().firstOrNull { it.id == codex.id }?.enabled == true &&
                findProviderSwitch("Codex")?.isChecked == true
        }
        assertEquals(DEFAULT_PROVIDERS.size, storedProviders().size)
        assertEquals(
            expectedAfterToggle,
            storedProviders().map { Triple(it.id, it.name, it.enabled) },
        )

        // Blank whitespace query shows full list and re-enables reorder.
        setSearchText("   ")
        waitFor("blank query shows top providers") {
            findProviderRow("OpenAI") != null &&
                findProviderRow("My Space") != null &&
                findProviderRow("Codex") != null &&
                findProviderRow("Claude") != null
        }
        assertTrue("Reorder handle should be enabled for whitespace-only query", findReorderHandle("OpenAI")?.isEnabled == true)

        // Inner spaces are preserved during matching.
        setSearchText("My Space")
        waitFor("single inner space matches My Space") {
            findProviderRow("My Space") != null &&
                findProviderRow("OpenAI") == null &&
                findProviderRow("Codex") == null
        }
        setSearchText("My  Space")
        waitFor("double inner space shows empty search state") {
            findExactText(noResultLabel) != null && findProviderRow("My Space") == null
        }

        // Unmatched query shows empty state and Clear search button restores full list and original names.
        setSearchText("NoSuchProvider")
        waitFor("NoSuchProvider empty state and clear button") {
            findExactText(noResultLabel) != null &&
                findExactText(clearLabel) != null &&
                findProviderRow("OpenAI") == null &&
                findProviderRow("Codex") == null
        }

        clickNode("empty-state clear search button") { findExactText(clearLabel) }
        waitFor("clear restores providers and removes empty state") {
            findExactText(noResultLabel) == null &&
                findProviderRow("OpenAI") != null &&
                findProviderRow("My Space") != null &&
                findProviderRow("Codex") != null &&
                findProviderRow("Claude") != null
        }
        assertTrue("Reorder handle should be enabled after clearing search", findReorderHandle("OpenAI")?.isEnabled == true)
        assertEquals(
            expectedAfterToggle,
            storedProviders().map { Triple(it.id, it.name, it.enabled) },
        )
    }

    @Test
    fun codexSearchTargetHighlightsOnceClearsOnInputCancelsCleanlyAndShowsMultipleMatches() {
        val codex = DEFAULT_PROVIDERS.first { it.id == DEFAULT_CODEX_PROVIDER_ID }
            .copyProvider(name = "Codex", enabled = false)
        val others = DEFAULT_PROVIDERS
            .filter { it.id != DEFAULT_CODEX_PROVIDER_ID }
            .mapIndexed { index, provider ->
                provider.copyProvider(name = "Provider $index", enabled = true)
            }
        val longList = others.take(13) + codex + others.drop(13)
        seedProviders(longList)
        mountProviderPage(height = 320.dp, expectedFirstProviderName = "Provider 0")

        val noResultLabel = context.getString(R.string.setting_provider_page_search_no_result)
        val codexLabel = context.getString(R.string.codex_provider)

        assertNull("Codex at index 13 must start outside the 320dp viewport", findProviderRow("Codex"))

        // Filter down to 0 items first so we also verify clearing filter + waiting for layout before scroll.
        setSearchText("NoMatchXYZ")
        waitFor("filtered list empty before Codex target") {
            findExactText(noResultLabel) != null
        }

        val request1 = SettingSearchTarget(Screen.SettingProvider, R.string.codex_provider)
        setSettingSearch(request1)

        waitFor("Codex scrolled into view and highlighted", stepMs = 40L) {
            findProviderRow("Codex") != null && isProviderHighlighted("Codex")
        }
        assertFalse(
            "Locating disabled Codex must not auto-enable it",
            storedProviders().first { it.id == codex.id }.enabled,
        )
        // Prove the 1800ms window is still active before interrupting via search input.
        assertSame(
            "Expected settingSearch request to still be active before typing",
            request1,
            currentSettingSearch(),
        )

        setSearchText("Provider 0")
        waitFor("typing clears highlight and settingSearch") {
            currentSettingSearch() == null &&
                !isAnyNodeSelected() &&
                findProviderRow("Provider 0") != null
        }
        assertNull(currentSettingSearch())

        // Re-trigger highlight and unmount mid-window to verify try/finally cleans navigator.settingSearch.
        val request2 = SettingSearchTarget(Screen.SettingProvider, R.string.codex_provider)
        setSettingSearch(request2)

        waitFor("second Codex highlight active before unmount", stepMs = 40L) {
            findProviderRow("Codex") != null && isProviderHighlighted("Codex")
        }
        assertSame(
            "Expected second settingSearch request to still be active before unmount",
            request2,
            currentSettingSearch(),
        )

        instrumentation.runOnMainSync { mounted = false }
        waitFor("unmounting clears navigator.settingSearch") {
            currentSettingSearch() == null && findProviderRow("Codex") == null
        }
        assertNull(currentSettingSearch())

        // Multiple Codex matches (built-in Codex renamed to "Work" + a non-Codex built-in named "Codex"):
        // prefill search with "Codex" without highlighting or auto-enabling either.
        val defaultOpenAis = DEFAULT_PROVIDERS.filterIsInstance<ProviderSetting.OpenAI>()
        val alpha = defaultOpenAis[0].copyProvider(name = "Alpha", enabled = true)
        val renamedCodex = DEFAULT_PROVIDERS.first { it.id == DEFAULT_CODEX_PROVIDER_ID }
            .copyProvider(name = "Work", enabled = false)
        val namedCodex = defaultOpenAis[1].copyProvider(name = "Codex", enabled = false)
        val beta = defaultOpenAis[2].copyProvider(name = "Beta", enabled = true)
        seedProviders(
            buildSeedList(
                featured = listOf(alpha, renamedCodex, namedCodex, beta),
                hiddenNamePrefix = "Extra",
            ),
        )

        instrumentation.runOnMainSync {
            containerHeight = null
            mountKey += 1
            mounted = true
        }
        waitFor("multi-Codex fixture mounted") {
            findHostMarker() != null &&
                findProviderRow("Alpha") != null &&
                findProviderRow("Work") != null
        }

        val request3 = SettingSearchTarget(Screen.SettingProvider, R.string.codex_provider)
        setSettingSearch(request3)

        waitFor("multi-Codex search prefilled and filtered") {
            currentSettingSearch() == null &&
                findSearchField()?.text?.toString() == codexLabel &&
                findProviderRow("Work") != null &&
                findProviderRow("Codex") != null &&
                findProviderSwitch("Work") != null &&
                findProviderSwitch("Codex") != null &&
                findProviderRow("Alpha") == null &&
                findProviderRow("Beta") == null &&
                findProviderRow("Extra 0") == null
        }
        assertFalse("Multi-match filter must not highlight a single row", isAnyNodeSelected())
        assertFalse(
            "Renamed Codex must remain disabled",
            storedProviders().first { it.id == renamedCodex.id }.enabled,
        )
        assertFalse(
            "Same-name Codex must remain disabled",
            storedProviders().first { it.id == namedCodex.id }.enabled,
        )
    }

    @Test
    fun importLabelsTouchTargetsOverflowBidirectionalTopShiftKeyboardAndLastItemBoundary() {
        val longProviders = DEFAULT_PROVIDERS.mapIndexed { index, provider ->
            provider.copyProvider(name = "P$index", enabled = true)
        }
        val lastName = "P${longProviders.lastIndex}"
        val initialOrder = longProviders.map { it.name }
        val movedDownOrder = listOf("P1", "P0") + (2 until longProviders.size).map { "P$it" }

        seedProviders(longProviders)
        mountProviderPage(height = 320.dp, expectedFirstProviderName = "P0")

        val importLabel = context.getString(R.string.setting_provider_page_import_provider)
        val importTitle = context.getString(R.string.setting_provider_page_import_dialog_title)
        val scanQrLabel = context.getString(R.string.setting_provider_page_scan_qr_code)
        val galleryLabel = context.getString(R.string.setting_provider_page_select_from_gallery)
        val cancelLabel = context.getString(R.string.cancel)
        val upLabel = context.getString(R.string.assistive_move_up)
        val downLabel = context.getString(R.string.assistive_move_down)
        val density = context.resources.displayMetrics.density
        val minHandlePx = floor(48.0 * density).toInt() - 1
        val minVisibleRowPx = floor(32.0 * density).toInt()

        // Prove real vertical overflow before any reorder (prevents false pass on tall screens).
        assertNotNull("P0 must be visible before reorder", findProviderRow("P0"))
        assertNull("$lastName must be outside the 320dp viewport before reorder", findProviderRow(lastName))

        // Verify accessible labels for import button and search box, plus import chooser dialog.
        assertNotNull("Import button must expose accessible label", findByContentDescription(importLabel))
        assertNotNull("Search field must expose accessible label", findSearchField())

        clickNode("import provider button") { findByContentDescription(importLabel) }
        waitFor("import chooser dialog visible") {
            findExactText(importTitle) != null &&
                findExactText(scanQrLabel) != null &&
                findExactText(galleryLabel) != null
        }
        clickNode("cancel import dialog") { findExactText(cancelLabel) }
        waitFor("import chooser dialog dismissed") { findExactText(importTitle) == null }

        // Verify reorder handle label, 48dp minimum touch target, and top-item custom actions.
        val p0Handle = checkNotNull(findReorderHandle("P0"))
        val p0HandleRect = Rect().also(p0Handle::getBoundsInScreen)
        assertTrue(
            "Reorder handle width ${p0HandleRect.width()}px must be >= ${minHandlePx}px",
            p0HandleRect.width() >= minHandlePx,
        )
        assertTrue(
            "Reorder handle height ${p0HandleRect.height()}px must be >= ${minHandlePx}px",
            p0HandleRect.height() >= minHandlePx,
        )
        val p0Actions = customActionLabels(p0Handle)
        assertTrue("First item handle must expose Move down", downLabel in p0Actions)
        assertFalse("First item handle must not expose Move up", upLabel in p0Actions)

        fun assertTopOrderVisible(first: String, second: String) {
            waitFor("$first visible at top above $second") {
                val firstRow = findProviderRow(first) ?: return@waitFor false
                val secondRow = findProviderRow(second) ?: return@waitFor false
                val firstContainer = clickableRowContainer(firstRow)
                val secondContainer = clickableRowContainer(secondRow)
                val firstRect = Rect().also(firstContainer::getBoundsInScreen)
                val secondRect = Rect().also(secondContainer::getBoundsInScreen)
                firstContainer.isVisibleToUser &&
                    secondContainer.isVisibleToUser &&
                    firstRect.height() >= minVisibleRowPx &&
                    secondRect.height() >= minVisibleRowPx &&
                    firstRect.top < secondRect.top
            }
        }

        // Accessibility Move down on P0 (0 -> 1): new first item P1 must stay visible at top of viewport.
        performCustomAction("P0", downLabel)
        waitFor("DataStore order after P0 move down") {
            storedProviders().map { it.name } == movedDownOrder
        }
        assertTopOrderVisible("P1", "P0")

        // Accessibility Move up on P0 (1 -> 0): P0 must return to index 0 and stay visible at top.
        performCustomAction("P0", upLabel)
        waitFor("DataStore order restored after P0 move up") {
            storedProviders().map { it.name } == initialOrder
        }
        assertTopOrderVisible("P0", "P1")

        // Hardware keyboard DPAD reorder:
        // 1. Focus P0 handle and press DPAD_UP -> first item does not wrap/move.
        instrumentation.setInTouchMode(false)
        focusReorderHandle("P0")
        sendHardwareKey(KeyEvent.KEYCODE_DPAD_UP)
        SystemClock.sleep(300)
        assertEquals(
            "DPAD_UP on first item must not change order",
            initialOrder,
            storedProviders().map { it.name },
        )

        // 2. Re-focus P0 handle (DPAD_UP released focus) and press DPAD_DOWN -> P0 moves to index 1, P1 visible at top.
        focusReorderHandle("P0")
        sendHardwareKey(KeyEvent.KEYCODE_DPAD_DOWN)
        waitFor("DataStore order after hardware DPAD_DOWN on P0") {
            storedProviders().map { it.name } == movedDownOrder
        }
        assertTopOrderVisible("P1", "P0")

        // Scroll to the bottom of the 22-item list to verify last-item boundary actions and DPAD_DOWN no-op.
        fun isLastItemVisible(): Boolean {
            val row = findProviderRow(lastName) ?: return false
            val handle = findReorderHandle(lastName) ?: return false
            val handleRect = Rect().also(handle::getBoundsInScreen)
            return row.isVisibleToUser && handle.isVisibleToUser && handleRect.height() >= minHandlePx
        }
        instrumentation.setInTouchMode(true)
        var attempts = 0
        while (attempts++ < 25 && !isLastItemVisible()) {
            val scrollable = findScrollableList()
            if (scrollable == null) {
                SystemClock.sleep(100)
                continue
            }
            val scrolled = scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) ||
                scrollable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id)
            if (scrolled) {
                runCatching { ui.waitForIdle(150, 1_500) }
                SystemClock.sleep(150)
            } else {
                SystemClock.sleep(100)
            }
        }
        waitFor("last provider $lastName row and handle visible") { isLastItemVisible() }

        val lastHandle = checkNotNull(findReorderHandle(lastName))
        val lastActions = customActionLabels(lastHandle)
        assertTrue("Last item handle must expose Move up", upLabel in lastActions)
        assertFalse("Last item handle must not expose Move down", downLabel in lastActions)

        focusReorderHandle(lastName)
        sendHardwareKey(KeyEvent.KEYCODE_DPAD_DOWN)
        SystemClock.sleep(300)
        assertEquals(
            "DPAD_DOWN on last item must not change order",
            movedDownOrder,
            storedProviders().map { it.name },
        )
    }

    private companion object {
        const val HOST_MARKER = "setting_provider_discovery_test_host"
    }
}
