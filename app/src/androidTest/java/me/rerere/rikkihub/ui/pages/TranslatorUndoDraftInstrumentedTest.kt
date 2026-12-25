package me.rerere.rikkihub.ui.pages

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.setContent
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.TranslationHistoryDAO
import me.rerere.rikkihub.data.db.entity.TranslationHistoryEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.TranslationHistoryRepository
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalSharedTransitionScope
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.pages.translator.ReplaceUndoKind
import me.rerere.rikkihub.ui.pages.translator.TranslatorDraftStore
import me.rerere.rikkihub.ui.pages.translator.TranslatorPage
import me.rerere.rikkihub.ui.pages.translator.TranslatorVM
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.utils.CrashHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class TranslatorUndoDraftInstrumentedTest {
    private companion object {
        private val MODE_READ_ONLY_DIR = "555".toInt(8)
        private val MODE_WRITABLE_DIR = "700".toInt(8)
        private const val WAIT_TIMEOUT_MS = 15_000L
        private const val ACTION_TRANSLATE = "me.rerere.rikkihub.action.TRANSLATE"
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val context = instrumentation.targetContext
    private val koin = GlobalContext.get()
    private val globalSettingsStore = koin.get<SettingsStore>()
    private val globalHistoryRepository = koin.get<TranslationHistoryRepository>()
    private val globalDraftStore = koin.get<TranslatorDraftStore>()

    private val dirsToClean = mutableListOf<File>()
    private val scopesToCancel = mutableListOf<CoroutineScope>()
    private val vmsToCancel = mutableListOf<TranslatorVM>()
    private val addedGlobalHistoryIds = mutableListOf<String>()

    @Volatile
    private var activeFocusManager: FocusManager? = null

    private class InMemoryHistoryDao(
        initial: List<TranslationHistoryEntity> = emptyList(),
    ) : TranslationHistoryDAO {
        private val items = initial.sortedWith(
            compareByDescending<TranslationHistoryEntity> { it.createAt }.thenByDescending { it.id },
        ).toMutableList()
        private val sources = mutableListOf<PagingSource<Int, TranslationHistoryEntity>>()

        private fun invalidateAll() {
            val snapshot = synchronized(this) {
                val copy = sources.toList()
                sources.clear()
                copy
            }
            snapshot.forEach { it.invalidate() }
        }

        override fun pagingAll(): PagingSource<Int, TranslationHistoryEntity> {
            val source = object : PagingSource<Int, TranslationHistoryEntity>() {
                override fun getRefreshKey(state: PagingState<Int, TranslationHistoryEntity>): Int? = null
                override suspend fun load(params: LoadParams<Int>): LoadResult<Int, TranslationHistoryEntity> {
                    val snapshot = synchronized(this@InMemoryHistoryDao) { items.toList() }
                    return LoadResult.Page(data = snapshot, prevKey = null, nextKey = null)
                }
            }
            synchronized(this) { sources += source }
            return source
        }

        override suspend fun page(offset: Int, limit: Int): List<TranslationHistoryEntity> = synchronized(this) {
            items.drop(offset).take(limit)
        }

        override suspend fun count(): Int = synchronized(this) { items.size }

        override suspend fun insert(entity: TranslationHistoryEntity) {
            synchronized(this) {
                items.removeAll { it.id == entity.id }
                items += entity
                items.sortWith(compareByDescending<TranslationHistoryEntity> { it.createAt }.thenByDescending { it.id })
            }
            invalidateAll()
        }

        override suspend fun deleteById(id: String): Int {
            val removed = synchronized(this) {
                val before = items.size
                items.removeAll { it.id == id }
                before - items.size
            }
            if (removed > 0) invalidateAll()
            return removed
        }

        override suspend fun deleteAll() {
            val hadItems = synchronized(this) {
                val nonEmpty = items.isNotEmpty()
                items.clear()
                nonEmpty
            }
            if (hadItems) invalidateAll()
        }

        override suspend fun trimTo(keep: Int) {
            val trimmed = synchronized(this) {
                if (items.size > keep) {
                    items.subList(keep, items.size).clear()
                    true
                } else {
                    false
                }
            }
            if (trimmed) invalidateAll()
        }

        override suspend fun insertAndTrim(entity: TranslationHistoryEntity, keep: Int) {
            synchronized(this) {
                items.removeAll { it.id == entity.id }
                items += entity
                items.sortWith(compareByDescending<TranslationHistoryEntity> { it.createAt }.thenByDescending { it.id })
                if (items.size > keep) {
                    items.subList(keep, items.size).clear()
                }
            }
            invalidateAll()
        }
    }

    @Before
    fun setUp() {
        CrashHandler.clearCrashed(context)
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        runCatching { automation.executeShellCommand("cmd statusbar collapse").close() }
        finishAllRouteActivities()
    }

    @After
    fun tearDown() {
        activeFocusManager = null
        runCatching { finishAllRouteActivities() }
        vmsToCancel.forEach { vm -> runCatching { vm.viewModelScope.cancel() } }
        vmsToCancel.clear()
        scopesToCancel.forEach { scope -> runCatching { scope.cancel() } }
        scopesToCancel.clear()
        if (addedGlobalHistoryIds.isNotEmpty()) {
            runBlocking {
                addedGlobalHistoryIds.forEach { id ->
                    runCatching { globalHistoryRepository.deleteById(id) }
                }
            }
            addedGlobalHistoryIds.clear()
        }
        dirsToClean.forEach { dir ->
            runCatching {
                dir.walkTopDown().forEach { entry ->
                    if (entry.isDirectory) runCatching { Os.chmod(entry.absolutePath, MODE_WRITABLE_DIR) }
                }
                dir.deleteRecursively()
            }
        }
        dirsToClean.clear()
        CrashHandler.clearCrashed(context)
    }

    private fun <T> onMain(block: () -> T): T {
        var result: T? = null
        instrumentation.runOnMainSync { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun activeRouteActivity(exclude: RouteActivity? = null): RouteActivity? = onMain {
        ActivityLifecycleMonitorRegistry.getInstance()
            .getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<RouteActivity>()
            .firstOrNull { it !== exclude && !it.isFinishing && !it.isDestroyed }
    }

    private fun finishAllRouteActivities() {
        val stages = listOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.STOPPED, Stage.CREATED)
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            stages.flatMap { monitor.getActivitiesInStage(it) }
                .filterIsInstance<RouteActivity>()
                .distinct()
                .forEach { act ->
                    if (!act.isFinishing && !act.isDestroyed) {
                        act.finish()
                    }
                }
        }
        val deadline = SystemClock.uptimeMillis() + 5_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (activeRouteActivity() == null) break
            SystemClock.sleep(50)
        }
    }

    private fun clearFocusAndHideIme(activity: RouteActivity) {
        instrumentation.runOnMainSync {
            activeFocusManager?.clearFocus(force = true)
            val currentFocus = activity.currentFocus
            val token = currentFocus?.windowToken ?: activity.window.decorView.windowToken
            activity.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(token, 0)
            currentFocus?.clearFocus()
            activity.window.decorView.clearFocus()
        }
        SystemClock.sleep(150)
    }

    private fun setClipboardText(text: String) {
        instrumentation.runOnMainSync {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("translator_test", text))
        }
    }

    private fun runShell(command: String): String {
        val pfd = automation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
    }

    private fun queryNightMode(): String? {
        val out = runShell("cmd uimode night").trim().lowercase()
        return when {
            out.contains("auto") -> "auto"
            out.contains("yes") -> "yes"
            out.contains("no") -> "no"
            else -> null
        }
    }

    private fun createIsolatedSettingsStore(targetLanguage: String = "zh-CN"): SettingsStore {
        val root = File(context.cacheDir, "translator_undo_store_${Uuid.random()}").apply { mkdirs() }
        dirsToClean += root
        val datastoreDir = File(root, "datastore").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopesToCancel += scope
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            File(datastoreDir, "settings.preferences_pb")
        }
        val runtime = MutationRuntime(File(root, "mutation"), File(root, "restore.marker"))
        val store = SettingsStore.forTesting(dataStore, runtime, scope)
        runBlocking {
            store.update { current ->
                current.copy(translateTargetLanguage = targetLanguage)
            }
            store.settingsFlow.first { !it.init && it.translateTargetLanguage == targetLanguage }
        }
        return store
    }

    private fun createDraftStore(dir: File? = null): Pair<File, TranslatorDraftStore> {
        val targetDir = dir ?: File(context.cacheDir, "translator_draft_${Uuid.random()}").apply { mkdirs() }
        if (targetDir !in dirsToClean) dirsToClean += targetDir
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopesToCancel += scope
        return targetDir to TranslatorDraftStore(dir = targetDir, appScope = scope)
    }

    private fun createCountingRunner(onCall: () -> Unit): TranslationRunner = TranslationRunner(
        readSettings = { Settings() },
        streamTranslation = { _, _, _ ->
            flow {
                onCall()
            }
        },
        recordHistory = { _, _, _, _ -> },
    )

    private fun await(
        label: String,
        timeoutMs: Long = WAIT_TIMEOUT_MS,
        details: () -> String = { "" },
        check: () -> Boolean,
    ) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label${details()}")
    }

    private fun roots(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        automation.rootInActiveWindow
            ?.takeIf { it.packageName == context.packageName }
            ?.let(result::add)
        automation.windows.forEach { window ->
            window.root
                ?.takeIf { it.packageName == context.packageName }
                ?.let { root ->
                    if (result.none { it.windowId == root.windowId }) {
                        result.add(root)
                    }
                }
        }
        return result
    }

    private fun rectOf(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)

    private fun subtreeText(node: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        fun collect(n: AccessibilityNodeInfo) {
            n.text?.let {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(it)
            }
            n.contentDescription?.let {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(it)
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let(::collect)
            }
        }
        collect(node)
        return sb.toString()
    }

    private fun findNodeInSubtree(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (!root.refresh()) return null
        if (predicate(root) && !rectOf(root).isEmpty) return root
        for (i in 0 until root.childCount) {
            root.getChild(i)?.let { findNodeInSubtree(it, predicate) }?.let { return it }
        }
        return null
    }

    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        roots().firstNotNullOfOrNull { root -> findNodeInSubtree(root, predicate) }

    private fun findByTag(tag: String): AccessibilityNodeInfo? =
        findNode { it.viewIdResourceName == tag }

    private fun findText(exact: String): AccessibilityNodeInfo? =
        findNode { it.text?.toString() == exact }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        while (current != null) {
            if (current.isClickable && current.isEnabled && !rectOf(current).isEmpty) return current
            current = current.parent
        }
        return null
    }

    private fun findClickable(
        exact: String? = null,
        contains: String? = null,
        excludeEditable: Boolean = false,
        windowId: Int? = null,
    ): AccessibilityNodeInfo? {
        fun matches(node: AccessibilityNodeInfo): Boolean {
            if (!node.isClickable || !node.isEnabled) return false
            if (excludeEditable && node.isEditable) return false
            if (windowId != null && node.windowId != windowId) return false
            if (rectOf(node).isEmpty) return false
            val full = subtreeText(node)
            if (exact != null) {
                if (node.text?.toString() == exact || full == exact) return true
                for (i in 0 until node.childCount) {
                    if (node.getChild(i)?.text?.toString() == exact) return true
                }
                return false
            }
            return contains != null && full.contains(contains)
        }

        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(::visit)?.let { return it }
            }
            return if (matches(node)) node else null
        }

        return roots()
            .filter { windowId == null || it.windowId == windowId }
            .firstNotNullOfOrNull(::visit)
    }

    private fun findClickableByDescription(description: String): AccessibilityNodeInfo? {
        val matched = findNode { it.contentDescription?.toString() == description } ?: return null
        return clickableAncestor(matched)
    }

    private fun clickClickable(
        label: String,
        exact: String? = null,
        contains: String? = null,
        excludeEditable: Boolean = false,
        windowId: Int? = null,
    ) {
        await("clickable $label") {
            findClickable(
                exact = exact,
                contains = contains,
                excludeEditable = excludeEditable,
                windowId = windowId,
            )?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun clickByTag(tag: String) {
        await("clickable tag $tag") {
            val node = findByTag(tag) ?: return@await false
            val target = clickableAncestor(node) ?: return@await false
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun clickByDescription(description: String) {
        await("clickable description $description") {
            findClickableByDescription(description)
                ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun clickConfirmInDialog(expectedTitle: String, confirmLabel: String) {
        var dialogWindowId: Int? = null
        await("dialog titled '$expectedTitle'") {
            val titleNode = findText(expectedTitle) ?: return@await false
            dialogWindowId = titleNode.windowId
            findClickable(exact = confirmLabel, windowId = dialogWindowId) != null
        }
        clickClickable(confirmLabel, exact = confirmLabel, windowId = dialogWindowId)
    }

    private fun setEditableText(text: String) {
        await("editable input field") {
            findNode { it.isEditable }?.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                },
            ) == true
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun mountViewport(
        widthDp: Int,
        heightDp: Int,
        content: @Composable () -> Unit,
    ): RouteActivity {
        val scenario = ActivityScenario.launch<RouteActivity>(Intent(context, RouteActivity::class.java))
        lateinit var activity: RouteActivity
        val rootContent: @Composable () -> Unit = {
            RikkihubTheme {
                SharedTransitionLayout {
                    CompositionLocalProvider(
                        LocalSharedTransitionScope provides this,
                        LocalNavController provides Navigator(mutableListOf()),
                        LocalSettings provides Settings(),
                        LocalToaster provides rememberToasterState(),
                    ) {
                        activeFocusManager = LocalFocusManager.current
                        BoxWithConstraints(
                            Modifier
                                .fillMaxSize()
                                .safeDrawingPadding()
                                .semantics { testTagsAsResourceId = true },
                        ) {
                            val currentDensity = LocalDensity.current
                            val fitDensity = if (constraints.maxWidth > 0 && constraints.maxHeight > 0) {
                                minOf(
                                    currentDensity.density,
                                    constraints.maxWidth / widthDp.toFloat(),
                                    constraints.maxHeight / heightDp.toFloat(),
                                ).coerceAtLeast(0.5f)
                            } else {
                                currentDensity.density
                            }
                            CompositionLocalProvider(LocalDensity provides Density(fitDensity)) {
                                Box(
                                    Modifier
                                        .width(widthDp.dp)
                                        .height(heightDp.dp),
                                ) {
                                    content()
                                }
                            }
                        }
                    }
                }
            }
        }
        scenario.onActivity { act ->
            activity = act
            act.setContent { rootContent() }
        }
        await("mounted TranslatorPage (${widthDp}x${heightDp}dp)") {
            val current = activeRouteActivity()
            if (current != null && current !== activity) {
                activity = current
                instrumentation.runOnMainSync { current.setContent { rootContent() } }
            }
            findByTag("translator_source") != null
        }
        return activity
    }

    private fun launchRealRouteActivity(intent: Intent): RouteActivity {
        val previous = activeRouteActivity()
        context.startActivity(intent)
        var launched: RouteActivity? = null
        await("real RouteActivity resumed") {
            activeRouteActivity(exclude = previous)?.also { launched = it } != null
        }
        return requireNotNull(launched)
    }

    // I1a: 360dp 窄屏撤销条布局（历史替换与清空）
    @Test
    fun undoBarLayoutOnNarrow360dpPhone() {
        val store = createIsolatedSettingsStore("zh-CN")
        val (_, draftStore) = createDraftStore()
        val historyEntry = TranslationHistoryEntity(
            id = "i1-narrow-history",
            sourceText = "History source I1 narrow",
            translatedText = "History translated I1 narrow",
            targetLanguage = "en",
            modelId = Uuid.random().toString(),
            createAt = 1_000L,
        )
        val historyRepo = TranslationHistoryRepository(InMemoryHistoryDao(listOf(historyEntry)))
        val vm = TranslatorVM(store, createCountingRunner {}, historyRepo, draftStore).also(vmsToCancel::add)

        val activity = mountViewport(widthDp = 360, heightDp = 640) { TranslatorPage(vm) }

        val pasteLabel = activity.getString(R.string.translator_page_paste)
        val clearDescription = activity.getString(R.string.translator_page_clear_input)
        val replacedLabel = activity.getString(R.string.translator_page_input_replaced)
        val clearedLabel = activity.getString(R.string.translator_page_input_cleared)
        val replaceConfirmTitle = activity.getString(R.string.translator_page_replace_input_confirm)
        val confirmLabel = activity.getString(R.string.confirm)

        instrumentation.runOnMainSync { vm.updateInputText("Draft before narrow replace") }
        await("narrow initial state without undo bar") {
            findByTag("translator_result") == null &&
                findClickable(exact = pasteLabel) != null &&
                findClickableByDescription(clearDescription) != null &&
                findClickable(contains = historyEntry.sourceText, excludeEditable = true) != null
        }
        assertNull("Undo bar must not occupy layout before any replacement", findByTag("translator_undo_bar"))

        // 触发历史替换并确认
        clickClickable("history row", contains = historyEntry.sourceText, excludeEditable = true)
        clickConfirmInDialog(replaceConfirmTitle, confirmLabel)

        val replacedCountText = activity.getString(
            R.string.translator_page_char_count,
            historyEntry.sourceText.codePointCount(0, historyEntry.sourceText.length),
        )
        await("narrow replaced undo bar visible with full toolbar") {
            findByTag("translator_undo_bar") != null &&
                findByTag("translator_undo_button") != null &&
                findText(replacedLabel) != null &&
                findClickable(exact = pasteLabel) != null &&
                findClickableByDescription(clearDescription) != null &&
                findText(replacedCountText) != null
        }

        val sourceBounds = rectOf(requireNotNull(findByTag("translator_source")))
        val pasteBounds = rectOf(requireNotNull(findClickable(exact = pasteLabel)))
        val clearBounds = rectOf(requireNotNull(findClickableByDescription(clearDescription)))
        val charCountBounds = rectOf(requireNotNull(findText(replacedCountText)))
        val undoBarNode = requireNotNull(findByTag("translator_undo_bar"))
        val undoBarBounds = rectOf(undoBarNode)
        val undoLabelBounds = rectOf(requireNotNull(findNodeInSubtree(undoBarNode) { it.text?.toString() == replacedLabel }))
        val undoButtonBounds = rectOf(requireNotNull(findByTag("translator_undo_button")))

        assertTrue("Toolbar items must stay side by side without overlap", pasteBounds.right <= clearBounds.left + 2)
        assertTrue("Clear button and char count must not overlap", clearBounds.right <= charCountBounds.left + 2)
        assertTrue("Undo bar must sit below paste button", undoBarBounds.top >= pasteBounds.bottom - 2)
        assertTrue("Undo bar must sit below clear button", undoBarBounds.top >= clearBounds.bottom - 2)
        assertTrue("Undo bar must sit below char count", undoBarBounds.top >= charCountBounds.bottom - 2)
        assertFalse("Undo bar must not overlap paste button", Rect.intersects(undoBarBounds, pasteBounds))
        assertFalse("Undo bar must not overlap clear button", Rect.intersects(undoBarBounds, clearBounds))
        assertFalse("Undo bar must not overlap char count", Rect.intersects(undoBarBounds, charCountBounds))
        assertTrue(
            "Undo bar must span full input width inside source column",
            undoBarBounds.left >= sourceBounds.left &&
                undoBarBounds.right <= sourceBounds.right &&
                undoBarBounds.width() >= (sourceBounds.width() * 0.75f).toInt(),
        )
        assertTrue(
            "Undo button must stay unclipped inside undo bar",
            undoButtonBounds.width() > 0 &&
                undoButtonBounds.height() > 0 &&
                undoButtonBounds.left >= undoBarBounds.left &&
                undoButtonBounds.right <= undoBarBounds.right &&
                undoButtonBounds.top >= undoBarBounds.top - 2 &&
                undoButtonBounds.bottom <= undoBarBounds.bottom + 2,
        )
        assertTrue("Undo label and button must not overlap", undoLabelBounds.right <= undoButtonBounds.left + 2)
        assertFalse("Undo label and button bounds must not intersect", Rect.intersects(undoLabelBounds, undoButtonBounds))

        // 触发清空（当前原文已在历史中，直接清空并切换为已清空文案）
        clickByDescription(clearDescription)
        val zeroCountText = activity.getString(R.string.translator_page_char_count, 0)
        await("narrow cleared undo bar visible") {
            findByTag("translator_undo_bar") != null &&
                findByTag("translator_undo_button") != null &&
                findText(clearedLabel) != null &&
                findText(zeroCountText) != null
        }

        val pasteBoundsAfterClear = rectOf(requireNotNull(findClickable(exact = pasteLabel)))
        val countBoundsAfterClear = rectOf(requireNotNull(findText(zeroCountText)))
        val clearedBarNode = requireNotNull(findByTag("translator_undo_bar"))
        val clearedBarBounds = rectOf(clearedBarNode)
        val clearedLabelBounds = rectOf(requireNotNull(findNodeInSubtree(clearedBarNode) { it.text?.toString() == clearedLabel }))
        val clearedButtonBounds = rectOf(requireNotNull(findByTag("translator_undo_button")))

        assertTrue("Cleared undo bar must sit below paste button", clearedBarBounds.top >= pasteBoundsAfterClear.bottom - 2)
        assertTrue("Cleared undo bar must sit below char count", clearedBarBounds.top >= countBoundsAfterClear.bottom - 2)
        assertFalse("Cleared undo bar must not overlap paste", Rect.intersects(clearedBarBounds, pasteBoundsAfterClear))
        assertFalse("Cleared undo bar must not overlap char count", Rect.intersects(clearedBarBounds, countBoundsAfterClear))
        assertTrue(
            "Cleared undo button must stay inside bar without overlapping label",
            clearedButtonBounds.left >= clearedLabelBounds.right - 2 &&
                clearedButtonBounds.right <= clearedBarBounds.right,
        )
    }

    // I1b: 平板宽屏（900dp x 520dp）撤销条位于左栏，右栏译文不受干扰
    @Test
    fun undoBarLayoutOnWide900dpTablet() {
        val store = createIsolatedSettingsStore("zh-CN")
        val (_, draftStore) = createDraftStore()
        val historyEntry = TranslationHistoryEntity(
            id = "i1-wide-history",
            sourceText = "History source I1 wide",
            translatedText = "History translated I1 wide",
            targetLanguage = "en",
            modelId = Uuid.random().toString(),
            createAt = 1_000L,
        )
        val historyRepo = TranslationHistoryRepository(InMemoryHistoryDao(listOf(historyEntry)))
        val vm = TranslatorVM(store, createCountingRunner {}, historyRepo, draftStore).also(vmsToCancel::add)

        val activity = mountViewport(widthDp = 900, heightDp = 520) { TranslatorPage(vm) }

        val clearDescription = activity.getString(R.string.translator_page_clear_input)
        val replacedLabel = activity.getString(R.string.translator_page_input_replaced)
        val clearedLabel = activity.getString(R.string.translator_page_input_cleared)
        val replaceConfirmTitle = activity.getString(R.string.translator_page_replace_input_confirm)
        val previousResultTitle = activity.getString(R.string.translator_page_previous_result)
        val confirmLabel = activity.getString(R.string.confirm)

        instrumentation.runOnMainSync { vm.updateInputText("Draft before wide replace") }
        await("wide split layout ready") {
            findByTag("translator_source") != null &&
                findByTag("translator_result") != null &&
                findClickable(contains = historyEntry.sourceText, excludeEditable = true) != null
        }

        clickClickable("wide history row", contains = historyEntry.sourceText, excludeEditable = true)
        clickConfirmInDialog(replaceConfirmTitle, confirmLabel)

        await("wide replaced undo bar and right-column translation") {
            val resultCol = findByTag("translator_result")
            findByTag("translator_undo_bar") != null &&
                findByTag("translator_undo_button") != null &&
                findText(replacedLabel) != null &&
                resultCol != null &&
                findNodeInSubtree(resultCol) { it.text?.toString()?.contains(historyEntry.translatedText) == true } != null
        }

        val sourceBounds = rectOf(requireNotNull(findByTag("translator_source")))
        val resultNode = requireNotNull(findByTag("translator_result"))
        val resultBounds = rectOf(resultNode)
        val undoBarBounds = rectOf(requireNotNull(findByTag("translator_undo_bar")))
        val undoButtonBounds = rectOf(requireNotNull(findByTag("translator_undo_button")))
        val translatedBounds = rectOf(
            requireNotNull(
                findNodeInSubtree(resultNode) { it.text?.toString()?.contains(historyEntry.translatedText) == true },
            ),
        )

        assertTrue("Source and result columns must sit side by side", sourceBounds.right <= resultBounds.left + 2)
        assertTrue(
            "Undo bar must remain inside left source column",
            undoBarBounds.left >= sourceBounds.left &&
                undoBarBounds.right <= sourceBounds.right &&
                undoBarBounds.right <= resultBounds.left + 2,
        )
        assertTrue(
            "Undo button must remain inside undo bar",
            undoButtonBounds.left >= undoBarBounds.left && undoButtonBounds.right <= undoBarBounds.right,
        )
        assertFalse("Undo bar must not overlap right result column", Rect.intersects(undoBarBounds, resultBounds))
        assertFalse("Undo bar must not overlap right translated text", Rect.intersects(undoBarBounds, translatedBounds))
        assertTrue(
            "Translated text must remain intact inside right result column",
            translatedBounds.left >= resultBounds.left && translatedBounds.right <= resultBounds.right,
        )

        // 宽屏清空，校验左栏切换为「已清空原文」且右栏保留旧译文不受干扰
        clickByDescription(clearDescription)
        await("wide cleared undo bar and preserved previous translation") {
            val rightCol = findByTag("translator_result")
            findText(clearedLabel) != null &&
                findText(previousResultTitle) != null &&
                rightCol != null &&
                findNodeInSubtree(rightCol) { it.text?.toString()?.contains(historyEntry.translatedText) == true } != null
        }
        val clearedBarBounds = rectOf(requireNotNull(findByTag("translator_undo_bar")))
        val rightBoundsAfterClear = rectOf(requireNotNull(findByTag("translator_result")))
        assertTrue(
            "Cleared undo bar must remain inside left column",
            clearedBarBounds.right <= rightBoundsAfterClear.left + 2,
        )
        assertFalse("Cleared undo bar must not overlap right column", Rect.intersects(clearedBarBounds, rightBoundsAfterClear))
    }

    // I2: 四入口实点撤销（历史替换、用作输入、粘贴、清空）+ 编辑自动收起撤销条
    @Test
    fun fourReplacementEntriesUndoAndEditingDismissesBanner() {
        var translateCalls = 0
        val store = createIsolatedSettingsStore("zh-CN")
        val (_, draftStore) = createDraftStore()
        val historyEntry = TranslationHistoryEntity(
            id = "i2-history",
            sourceText = "History source I2",
            translatedText = "History translated I2",
            targetLanguage = "en",
            modelId = Uuid.random().toString(),
            createAt = 1_000L,
        )
        val historyRepo = TranslationHistoryRepository(InMemoryHistoryDao(listOf(historyEntry)))
        val vm = TranslatorVM(store, createCountingRunner { translateCalls++ }, historyRepo, draftStore)
            .also(vmsToCancel::add)

        val activity = mountViewport(widthDp = 360, heightDp = 640) { TranslatorPage(vm) }

        val draftText = "Unsaved original draft I2"
        val pastedText = "Clipboard pasted payload I2"
        val typedText = "Typed fresh text I2"

        val pasteLabel = activity.getString(R.string.translator_page_paste)
        val useAsInputLabel = activity.getString(R.string.translator_page_use_as_input)
        val clearDescription = activity.getString(R.string.translator_page_clear_input)
        val replaceConfirmTitle = activity.getString(R.string.translator_page_replace_input_confirm)
        val clearConfirmTitle = activity.getString(R.string.translator_page_clear_input_confirm)
        val replacedLabel = activity.getString(R.string.translator_page_input_replaced)
        val clearedLabel = activity.getString(R.string.translator_page_input_cleared)
        val confirmLabel = activity.getString(R.string.confirm)

        // 1) 历史替换 -> 确认 -> 撤销
        instrumentation.runOnMainSync { vm.updateInputText(draftText) }
        await("initial draft and history visible") {
            vm.inputText.value == draftText &&
                findClickable(contains = historyEntry.sourceText, excludeEditable = true) != null
        }

        clickClickable("history entry", contains = historyEntry.sourceText, excludeEditable = true)
        await("replace dialog for history") { findText(replaceConfirmTitle) != null }
        assertNull("History replace must not show clear dialog text", findText(clearConfirmTitle))
        clickConfirmInDialog(replaceConfirmTitle, confirmLabel)

        await("history applied and replaced undo bar shown") {
            vm.inputText.value == historyEntry.sourceText &&
                vm.translatedText.value == historyEntry.translatedText &&
                vm.targetLanguage.value.toLanguageTag() == "en" &&
                findByTag("translator_undo_bar") != null &&
                findText(replacedLabel) != null &&
                findByTag("translator_undo_button") != null
        }
        clickByTag("translator_undo_button")
        await("history replacement undone") {
            vm.inputText.value == draftText &&
                vm.translatedText.value.isEmpty() &&
                findByTag("translator_undo_bar") == null &&
                vm.targetLanguage.value.toLanguageTag() == "zh-CN"
        }
        assertEquals(0, translateCalls)

        // 2) 用作输入 -> 确认 -> 撤销（先载入历史译文再恢复未保存原稿，零翻译调用）
        instrumentation.runOnMainSync {
            vm.restoreHistory(historyEntry)
            vm.updateInputText(draftText)
        }
        await("use-as-input button ready") {
            vm.inputText.value == draftText &&
                vm.translatedText.value == historyEntry.translatedText &&
                vm.undoBanner.value == null &&
                findClickable(exact = useAsInputLabel) != null
        }

        clickClickable(useAsInputLabel, exact = useAsInputLabel)
        clickConfirmInDialog(replaceConfirmTitle, confirmLabel)
        await("use-as-input applied and replaced undo bar shown") {
            vm.inputText.value == historyEntry.translatedText &&
                vm.translatedText.value.isEmpty() &&
                findByTag("translator_undo_bar") != null &&
                findText(replacedLabel) != null
        }
        clickByTag("translator_undo_button")
        await("use-as-input undone with original draft and translation") {
            vm.inputText.value == draftText &&
                vm.translatedText.value == historyEntry.translatedText &&
                findByTag("translator_undo_bar") == null
        }
        assertEquals(0, translateCalls)

        // 3) 粘贴 -> 确认 -> 撤销
        setClipboardText(pastedText)
        clickClickable(pasteLabel, exact = pasteLabel)
        clickConfirmInDialog(replaceConfirmTitle, confirmLabel)
        await("paste applied and replaced undo bar shown") {
            vm.inputText.value == pastedText &&
                findByTag("translator_undo_bar") != null &&
                findText(replacedLabel) != null
        }
        clickByTag("translator_undo_button")
        await("paste undone") {
            vm.inputText.value == draftText &&
                vm.translatedText.value == historyEntry.translatedText &&
                findByTag("translator_undo_bar") == null
        }
        assertEquals(0, translateCalls)

        // 4) 清空 -> 校验专属清空弹窗文案 -> 确认 -> 撤销
        clickByDescription(clearDescription)
        await("clear confirm dialog with dedicated copy") { findText(clearConfirmTitle) != null }
        assertNull("Clear dialog must not reuse replace wording", findText(replaceConfirmTitle))
        clickConfirmInDialog(clearConfirmTitle, confirmLabel)
        await("input cleared and cleared undo bar shown") {
            vm.inputText.value.isEmpty() &&
                findByTag("translator_undo_bar") != null &&
                findText(clearedLabel) != null &&
                findText(replacedLabel) == null
        }
        clickByTag("translator_undo_button")
        await("clear undone") {
            vm.inputText.value == draftText &&
                vm.translatedText.value == historyEntry.translatedText &&
                findByTag("translator_undo_bar") == null
        }
        assertEquals(0, translateCalls)

        // 5) 再次替换后模拟新输入，撤销条自动消失且不再存在
        setClipboardText(pastedText)
        clickClickable(pasteLabel, exact = pasteLabel)
        clickConfirmInDialog(replaceConfirmTitle, confirmLabel)
        await("undo bar visible before fresh typing") {
            vm.inputText.value == pastedText &&
                findByTag("translator_undo_bar") != null &&
                vm.undoBanner.value?.kind == ReplaceUndoKind.REPLACED
        }

        setEditableText(typedText)
        clearFocusAndHideIme(activity)

        await("fresh typing dismisses undo bar") {
            vm.inputText.value == typedText &&
                vm.undoBanner.value == null &&
                findByTag("translator_undo_bar") == null &&
                findByTag("translator_undo_button") == null
        }
        // 撤销快照已清空，再次调用 undoReplacement 不得覆盖新输入
        instrumentation.runOnMainSync { vm.undoReplacement() }
        assertEquals(typedText, vm.inputText.value)
        assertEquals(0, translateCalls)
    }

    // I3: 离页重进留稿 & 清空删盘
    @Test
    fun draftPersistsAcrossReentryAndDeletesOnClear() {
        val store = createIsolatedSettingsStore("zh-CN")
        val (draftDir, draftStore) = createDraftStore()
        val draftFile = File(draftDir, "source.txt")
        val historyEntry = TranslationHistoryEntity(
            id = "i3-history",
            sourceText = "Old history source I3",
            translatedText = "Old translation should not return I3",
            targetLanguage = "en",
            modelId = Uuid.random().toString(),
            createAt = 1_000L,
        )
        val historyRepo = TranslationHistoryRepository(InMemoryHistoryDao(listOf(historyEntry)))
        val runner = createCountingRunner {}

        val vm1 = TranslatorVM(store, runner, historyRepo, draftStore).also(vmsToCancel::add)
        var activeVm by mutableStateOf(vm1)
        var generation by mutableIntStateOf(0)

        val activity = mountViewport(widthDp = 360, heightDp = 640) {
            key(generation) {
                TranslatorPage(activeVm)
            }
        }

        val draftText = "Persisted unsaved draft I3"
        val clearDescription = activity.getString(R.string.translator_page_clear_input)
        val clearConfirmTitle = activity.getString(R.string.translator_page_clear_input_confirm)
        val confirmLabel = activity.getString(R.string.confirm)
        val placeholder = activity.getString(R.string.translator_page_input_placeholder)
        val useAsInputLabel = activity.getString(R.string.translator_page_use_as_input)
        val previousResultLabel = activity.getString(R.string.translator_page_previous_result)
        val copyLabel = activity.getString(R.string.copy)

        // VM1 产生旧译文并写入草稿，再 flushDraft()
        instrumentation.runOnMainSync {
            vm1.restoreHistory(historyEntry)
            vm1.updateInputText(draftText)
            vm1.flushDraft()
        }
        await("VM1 rendered previous translation result and flushed draft to disk") {
            draftFile.isFile &&
                runCatching { draftFile.readText(Charsets.UTF_8) == draftText }.getOrDefault(false) &&
                findText(useAsInputLabel) != null &&
                findText(previousResultLabel) != null &&
                findText(copyLabel) != null
        }

        // 离开 VM1 并挂载复用同一 TranslatorDraftStore 的新 VM2
        val vm2 = TranslatorVM(store, runner, historyRepo, draftStore).also(vmsToCancel::add)
        instrumentation.runOnMainSync {
            activeVm = vm2
            generation++
        }
        vm1.viewModelScope.cancel()

        await("VM2 auto-restored draft without old translation or undo bar") {
            vm2.inputText.value == draftText &&
                findNode { it.isEditable && it.text?.toString() == draftText } != null &&
                findText(useAsInputLabel) == null &&
                findText(previousResultLabel) == null &&
                findText(copyLabel) == null
        }
        assertEquals("", vm2.translatedText.value)
        assertNull("Re-entering translator must not show stale undo banner", vm2.undoBanner.value)
        assertNull("Re-entering translator must not render undo bar", findByTag("translator_undo_bar"))
        assertNull("Old translation use-as-input action must not render on reentry", findText(useAsInputLabel))
        assertNull("Previous translation label must not render on reentry", findText(previousResultLabel))
        assertNull("Old translation copy action must not render on reentry", findText(copyLabel))

        // 在 VM2 上实点清空并确认，触发删盘
        clickByDescription(clearDescription)
        clickConfirmInDialog(clearConfirmTitle, confirmLabel)
        await("VM2 cleared input and removed draft file from disk") {
            vm2.inputText.value.isEmpty() && !draftFile.exists()
        }

        // 离开 VM2 并挂载新 VM3，校验输入框干净为空
        val vm3 = TranslatorVM(store, runner, historyRepo, draftStore).also(vmsToCancel::add)
        instrumentation.runOnMainSync {
            activeVm = vm3
            generation++
        }
        vm2.viewModelScope.cancel()

        assertNull("Draft store must return null after clear", runBlocking { draftStore.load() })
        await("VM3 starts empty after clear") {
            vm3.inputText.value.isEmpty() &&
                findText(placeholder) != null &&
                findByTag("translator_undo_bar") == null
        }
        assertNull("Cleared draft text must not reappear", findNode { it.isEditable && it.text?.toString() == draftText })
    }

    // I4: 深浅色（uiMode）重建保留草稿、撤销条与确认弹窗
    @Test
    fun uiModeRecreationPreservesDraftUndoBannerAndConfirmDialog() {
        val originalTargetLanguage = runBlocking { globalSettingsStore.settingsSnapshot().translateTargetLanguage }
        val globalDraftFile = File(File(context.noBackupFilesDir, TranslatorDraftStore.DIR_NAME), "source.txt")
        val originalGlobalDraft = globalDraftFile.takeIf { it.isFile }?.readText(Charsets.UTF_8)
        val originalNightMode = queryNightMode()

        val historySource = "History source I4 ${Uuid.random().toString().take(6)}"
        val historyTranslated = "History translated I4 ${Uuid.random().toString().take(6)}"
        val historyTargetLang = if (originalTargetLanguage == "en") "ja" else "en"
        val draftText = "Draft before uiMode recreate I4"

        var initialIsNight = false
        try {
            runBlocking {
                globalDraftStore.saveAsync("").join()
                val added = checkNotNull(
                    globalHistoryRepository.add(
                        sourceText = historySource,
                        translatedText = historyTranslated,
                        targetLanguage = historyTargetLang,
                        modelId = Uuid.random(),
                    ),
                )
                addedGlobalHistoryIds += added.id
            }

            var activity = launchRealRouteActivity(
                Intent(ACTION_TRANSLATE).apply {
                    setClass(context, RouteActivity::class.java)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                },
            )

            val pasteLabel = activity.getString(R.string.translator_page_paste)
            val clearDescription = activity.getString(R.string.translator_page_clear_input)
            val replaceConfirmTitle = activity.getString(R.string.translator_page_replace_input_confirm)
            val clearConfirmTitle = activity.getString(R.string.translator_page_clear_input_confirm)
            val replacedLabel = activity.getString(R.string.translator_page_input_replaced)
            val clearedLabel = activity.getString(R.string.translator_page_input_cleared)
            val confirmLabel = activity.getString(R.string.confirm)

            await("real RouteActivity Screen.Translator ready") {
                activeRouteActivity()?.also { activity = it }
                findByTag("translator_source") != null &&
                    findClickable(exact = pasteLabel) != null &&
                    findClickable(contains = historySource, excludeEditable = true) != null
            }

            initialIsNight =
                (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

            // 通过粘贴填入未保存草稿（不聚焦 BasicTextField）
            setClipboardText(draftText)
            clickClickable(pasteLabel, exact = pasteLabel)
            await("initial draft pasted into real translator") {
                findNode { it.isEditable && it.text?.toString() == draftText } != null
            }

            // 点历史替换并确认，生成撤销条
            clickClickable("i4 history item", contains = historySource, excludeEditable = true)
            clickConfirmInDialog(replaceConfirmTitle, confirmLabel)
            await("replaced undo bar shown before uiMode toggle") {
                findNode { it.isEditable && it.text?.toString() == historySource } != null &&
                    findByTag("translator_undo_bar") != null &&
                    findText(replacedLabel) != null &&
                    findByTag("translator_undo_button") != null
            }

            // 第一次深浅色切换：校验草稿与撤销条存活且可正常点撤销
            val beforeFirstToggle = activeRouteActivity() ?: activity
            clearFocusAndHideIme(beforeFirstToggle)
            val toggledMode = if (initialIsNight) "no" else "yes"
            runShell("cmd uimode night $toggledMode")

            var recreated: RouteActivity? = null
            await("RouteActivity recreated after uiMode -> $toggledMode") {
                val candidate = activeRouteActivity(exclude = beforeFirstToggle)
                if (candidate != null) {
                    val nowNight =
                        (candidate.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                    if (nowNight != initialIsNight) {
                        recreated = candidate
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
            val darkOrLightActivity = requireNotNull(recreated)

            await("draft and undo bar survived uiMode recreation") {
                findNode { it.isEditable && it.text?.toString() == historySource } != null &&
                    findByTag("translator_undo_bar") != null &&
                    findText(replacedLabel) != null &&
                    findByTag("translator_undo_button") != null
            }
            clickByTag("translator_undo_button")
            await("undo works after uiMode recreation") {
                findNode { it.isEditable && it.text?.toString() == draftText } != null &&
                    findByTag("translator_undo_bar") == null
            }

            // 弹出清空确认弹窗后，第二次切换深浅色：校验确认弹窗与原稿存活且可正常确认并撤销
            clickByDescription(clearDescription)
            await("clear confirm dialog visible before second uiMode toggle") {
                findText(clearConfirmTitle) != null && findClickable(exact = confirmLabel) != null
            }

            clearFocusAndHideIme(darkOrLightActivity)
            val backMode = if (initialIsNight) "yes" else "no"
            runShell("cmd uimode night $backMode")

            var restoredActivity: RouteActivity? = null
            await("RouteActivity recreated after uiMode -> $backMode") {
                val candidate = activeRouteActivity(exclude = darkOrLightActivity)
                if (candidate != null) {
                    val nowNight =
                        (candidate.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                    if (nowNight == initialIsNight) {
                        restoredActivity = candidate
                        true
                    } else {
                        false
                    }
                } else {
                    false
                }
            }
            assertNotNull(restoredActivity)

            await("clear confirm dialog survived second uiMode recreation") {
                findText(clearConfirmTitle) != null && findClickable(exact = confirmLabel) != null
            }
            clickConfirmInDialog(clearConfirmTitle, confirmLabel)
            await("confirmed clear after uiMode recreation shows cleared undo bar") {
                findText(clearConfirmTitle) == null &&
                    findByTag("translator_undo_bar") != null &&
                    findText(clearedLabel) != null &&
                    findByTag("translator_undo_button") != null
            }
            clickByTag("translator_undo_button")
            await("undo after dialog-recreated clear restores original draft") {
                findNode { it.isEditable && it.text?.toString() == draftText } != null &&
                    findByTag("translator_undo_bar") == null
            }
            assertFalse(CrashHandler.hasCrashed(context))
        } finally {
            runCatching { finishAllRouteActivities() }
            val restoreNightMode = originalNightMode ?: if (initialIsNight) "yes" else "no"
            runCatching { runShell("cmd uimode night $restoreNightMode") }
            runBlocking {
                runCatching { globalDraftStore.saveAsync(originalGlobalDraft.orEmpty()).join() }
                runCatching {
                    globalSettingsStore.update { current ->
                        current.copy(translateTargetLanguage = originalTargetLanguage)
                    }
                }
            }
        }
    }

    // I5: 只读草稿目录零闪退，内存内编辑、粘贴、清空与撤销完全正常
    @Test
    fun readOnlyDraftDirectoryNeverCrashesAndKeepsInMemoryUndoWorking() {
        val store = createIsolatedSettingsStore("zh-CN")
        val roOuter = File(context.cacheDir, "translator_ro_outer_${Uuid.random()}").apply { mkdirs() }
        val readOnlyDir = File(roOuter, TranslatorDraftStore.DIR_NAME).apply { mkdirs() }
        dirsToClean += roOuter
        val (_, draftStore) = createDraftStore(readOnlyDir)
        val historyRepo = TranslationHistoryRepository(InMemoryHistoryDao())

        try {
            Os.chmod(readOnlyDir.absolutePath, MODE_READ_ONLY_DIR)
            Os.chmod(roOuter.absolutePath, MODE_READ_ONLY_DIR)

            val vm = TranslatorVM(store, createCountingRunner {}, historyRepo, draftStore).also(vmsToCancel::add)
            val activity = mountViewport(widthDp = 360, heightDp = 640) { TranslatorPage(vm) }

            val initialText = "ReadOnly draft I5"
            val pastedText = "ReadOnly pasted I5"
            val pasteLabel = activity.getString(R.string.translator_page_paste)
            val clearDescription = activity.getString(R.string.translator_page_clear_input)
            val replaceConfirmTitle = activity.getString(R.string.translator_page_replace_input_confirm)
            val clearConfirmTitle = activity.getString(R.string.translator_page_clear_input_confirm)
            val replacedLabel = activity.getString(R.string.translator_page_input_replaced)
            val clearedLabel = activity.getString(R.string.translator_page_input_cleared)
            val confirmLabel = activity.getString(R.string.confirm)

            // 1) 输入并主动刷盘，触发只读目录写入失败但不崩溃
            setEditableText(initialText)
            clearFocusAndHideIme(activity)
            await("input entered under read-only draft dir") { vm.inputText.value == initialText }
            instrumentation.runOnMainSync { vm.flushDraft() }
            assertNull(runBlocking { draftStore.load() })
            assertFalse("Read-only draft write must not crash", CrashHandler.hasCrashed(context))

            // 2) 粘贴 -> 确认 -> 撤销
            setClipboardText(pastedText)
            clickClickable(pasteLabel, exact = pasteLabel)
            clickConfirmInDialog(replaceConfirmTitle, confirmLabel)
            await("paste succeeded in memory under read-only draft dir") {
                vm.inputText.value == pastedText &&
                    findByTag("translator_undo_bar") != null &&
                    findText(replacedLabel) != null
            }
            clickByTag("translator_undo_button")
            await("paste undone under read-only draft dir") {
                vm.inputText.value == initialText &&
                    findByTag("translator_undo_bar") == null
            }

            // 3) 清空 -> 确认 -> 撤销
            clickByDescription(clearDescription)
            clickConfirmInDialog(clearConfirmTitle, confirmLabel)
            await("clear succeeded in memory under read-only draft dir") {
                vm.inputText.value.isEmpty() &&
                    findByTag("translator_undo_bar") != null &&
                    findText(clearedLabel) != null
            }
            clickByTag("translator_undo_button")
            await("clear undone under read-only draft dir") {
                vm.inputText.value == initialText &&
                    findByTag("translator_undo_bar") == null
            }

            instrumentation.runOnMainSync { vm.flushDraft() }
            assertTrue("Read-only draft dir must remain intact under read-only parent", readOnlyDir.isDirectory)
            assertNull(runBlocking { draftStore.load() })
            assertFalse(File(readOnlyDir, "source.txt").exists())
            assertFalse("Process must stay crash-free throughout read-only draft operations", CrashHandler.hasCrashed(context))
            assertEquals(initialText, vm.inputText.value)
        } finally {
            runCatching { Os.chmod(roOuter.absolutePath, MODE_WRITABLE_DIR) }
            runCatching { Os.chmod(readOnlyDir.absolutePath, MODE_WRITABLE_DIR) }
        }
    }
}
