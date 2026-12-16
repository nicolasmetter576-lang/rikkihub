package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.DisplaySetting
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.MaterialPage
import me.rerere.rikkihub.ui.context.MaterialPin
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.context.TabletLayout
import me.rerere.rikkihub.ui.context.TabletSession
import me.rerere.rikkihub.ui.context.TabletState
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.workspace.WorkspaceStorageArea
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class WorkspaceEditorHostInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val repository get() = GlobalContext.get().get<WorkspaceRepository>()
    private lateinit var id: String
    private lateinit var file: File
    private lateinit var activity: RouteActivity
    private val original = "开头\n相同的句子。\n相同的句子。\n末尾"
    private val raw = "\uFEFF" + original.replace("\n", "\r\n")
    private val host = WorkspaceEditorHost()
    private var mounted by mutableStateOf(true)
    private var width by mutableStateOf(1f)

    @Before
    fun open() {
        val workspace = runBlocking { repository.create("editor-itest-${Uuid.random()}") }
        id = workspace.id
        file = File(context.filesDir, "workspaces/${workspace.root}/files/editor-itest.txt").apply { writeText(raw) }
        val scenario = ActivityScenario.launch<RouteActivity>(Intent(context, RouteActivity::class.java))
        repeat(3) {
            scenario.onActivity {
                activity = it
                it.setContent {
                    RikkihubTheme {
                        CompositionLocalProvider(
                            LocalNavController provides Navigator(mutableListOf()),
                            LocalSettings provides Settings(
                                displaySetting = DisplaySetting(workspaceEditorToolbarOrder = listOf("undo", "redo")),
                            ),
                            LocalToaster provides rememberToasterState(),
                        ) {
                            if (mounted) Box(Modifier.fillMaxHeight().fillMaxWidth(width)) {
                                WorkspaceFileEditorPage(id, WorkspaceStorageArea.FILES, file.name, editorHost = host)
                            }
                        }
                    }
                }
            }
            val until = SystemClock.uptimeMillis() + 4_000
            while (SystemClock.uptimeMillis() < until) {
                if (field()?.text?.toString() == original) return
                SystemClock.sleep(100)
            }
        }
        error("Editor failed to load the test file")
    }

    @After
    fun close() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        if (::id.isInitialized) runBlocking { repository.delete(id) }
    }

    private fun field() = find { it.isEditable && it.text?.contains("开头") == true }

    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            node.refresh()
            if (predicate(node)) return node
            repeat(node.childCount) { child -> node.getChild(child)?.let { visit(it) }?.let { return it } }
            return null
        }
        return instrumentation.uiAutomation.rootInActiveWindow?.let(::visit)
    }

    private fun waitUntil(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (!condition() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        assertTrue(label, condition())
    }

    private fun clickWhenReady(label: String) {
        fun button() = find {
            (it.text?.toString() == label || it.contentDescription?.toString() == label) && it.isEnabled
        }
        waitUntil("Enabled action $label") { button() != null }
        var node = checkNotNull(button())
        while (!node.isClickable) node = checkNotNull(node.parent)
        assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun selectLastSentence(): WorkspaceReplyTarget {
        val start = original.lastIndexOf("相同的句子。")
        val end = original.indexOf('\n', start)
        checkNotNull(field()).performAction(AccessibilityNodeInfo.ACTION_CLICK)
        waitUntil("Editor focus") { field()?.isFocused == true }
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
        }
        assertTrue(checkNotNull(field()).performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args))
        waitUntil("Selection updates the real reply target") {
            runBlocking(Dispatchers.Main) { host.position.selection == TextRange(start, end) }
        }
        return checkNotNull(runBlocking(Dispatchers.Main) { host.prepare() })
    }

    @Test
    fun aPinnedConflictSurvivesARegistryRoundTripWithANewOwnerInTheSecondChat() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val first = Uuid.random()
        val second = Uuid.random()
        val page = MaterialPage.File(id, WorkspaceStorageArea.FILES, file.name)
        val prefs = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "editor-state-").toFile()
        val app = object : Application() {
            init { attachBaseContext(activity.application) }
            override fun getNoBackupFilesDir(): File = prefs
        }
        val stack = mutableStateListOf<NavKey>(Screen.Chat(first.toString()))
        val stores = mutableListOf<ViewModelStore>()
        var saved: Map<String, List<Any?>> = emptyMap()
        fun mount(registry: SaveableStateRegistry): TabletState {
            val owner = object : ViewModelStoreOwner {
                override val viewModelStore = ViewModelStore().also(stores::add)
            }
            val session = runBlocking(Dispatchers.Main) { TabletSession(app) }
            waitUntil("Preferences loaded before composition") { session.loaded }
            val tablet = TabletState(session, stack, activity.lifecycleScope)
            val nav = Navigator(stack).also { it.tablet = tablet }
            instrumentation.runOnMainSync {
                activity.setContent {
                    RikkihubTheme {
                        CompositionLocalProvider(
                            LocalSaveableStateRegistry provides registry,
                            LocalViewModelStoreOwner provides owner,
                            LocalNavController provides nav,
                            LocalSettings provides Settings(),
                            LocalToaster provides rememberToasterState(),
                        ) { TabletLayout(tablet) {} }
                    }
                }
            }
            return tablet
        }
        try {
            val registry = SaveableStateRegistry(restoredValues = null, canBeSaved = { true })
            val prior = mount(registry)
            waitUntil("First chat active") { prior.session.owner == first }
            instrumentation.runOnMainSync { prior.open(page) }
            waitUntil("First file loaded") { prior.editor?.source != null && field()?.text?.toString() == original }
            runBlocking(Dispatchers.Main) {
                prior.session.setPin(MaterialPin(page, prior.editor!!.source!!, prior.session.generation!!))
                stack[0] = Screen.Chat(second.toString())
            }
            waitUntil("Pin belongs to the original editor after changing chat") {
                prior.session.owner == second && prior.session.materialOwner == first && field() != null
            }
            val draft = "$original\n未保存的异地校改"
            file.writeText("另一份外部修改")
            assertTrue(checkNotNull(field()).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, draft)
            }))
            fun hasConflict() = find { it.text?.toString() == activity.getString(R.string.workspace_editor_autosave_conflict) } != null
            waitUntil("Source conflict before teardown") { hasConflict() && prior.editor?.needsRecovery == true }
            instrumentation.runOnMainSync {
                saved = registry.performSave()
                activity.setContent {}
            }
            assertFalse(saved.toString().contains("未保存的异地校改"))
            assertTrue(saved["tablet.editor.recovery"].toString().contains(first.toString()))
            waitUntil("Old composition disposed") { prior.editor == null }
            instrumentation.runOnMainSync { stores.first().clear() }
            val current = mount(SaveableStateRegistry(restoredValues = saved, canBeSaved = { true }))
            waitUntil("Restored conflict and exact draft in a new owner") {
                current.session.owner == second && current.session.materialOwner == first &&
                    current.editor?.needsRecovery == true && hasConflict() && field()?.text?.toString() == draft
            }
            assertFalse(runBlocking(Dispatchers.Main) { current.editor!!.flush() })
            assertEquals("另一份外部修改", file.readText())
        } finally {
            instrumentation.runOnMainSync { activity.setContent {} }
            val store = WorkspaceEditorDraftStore(File(context.noBackupFilesDir, WorkspaceEditorDraftStore.DIR_NAME))
            saved.values.flatten().filterIsInstance<String>().filter { store.isValidToken(it) }.forEach { token ->
                if (store.restore(token)?.fileKey == "$id\u0000FILES\u0000${file.name}") store.delete(token)
            }
            prefs.deleteRecursively()
        }
    }

    @Test
    fun anIdleUnfocusedEditorDoesNotContinuouslyRenderFrames() {
        SystemClock.sleep(1_000)
        val frames = AtomicInteger()
        val observer = ViewTreeObserver.OnDrawListener { frames.incrementAndGet() }
        instrumentation.runOnMainSync { activity.window.decorView.viewTreeObserver.addOnDrawListener(observer) }
        try {
            SystemClock.sleep(2_000)
        } finally {
            instrumentation.runOnMainSync { activity.window.decorView.viewTreeObserver.removeOnDrawListener(observer) }
        }
        assertTrue("Idle editor drew ${frames.get()} frames in two seconds", frames.get() <= 12)
    }

    @Test
    fun widthChangeRetainsSelectionAndReplacingTheSecondOccurrencePreservesEncoding() {
        assertNull(runBlocking(Dispatchers.Main) { host.prepare() })
        val target = selectLastSentence()
        assertEquals("相同的句子。", target.selection)
        val oldWidth = android.graphics.Rect().also(checkNotNull(field())::getBoundsInScreen).width()
        val metrics = context.resources.displayMetrics
        instrumentation.runOnMainSync { width = .72f * minOf(1f, 860f * metrics.density / metrics.widthPixels) }
        waitUntil("The same document is laid out at a narrower width") {
            field()?.let { android.graphics.Rect().also(it::getBoundsInScreen).width() < oldWidth } == true
        }
        assertFalse(runBlocking(Dispatchers.Main) { target.apply("旧消息", true) { false } })
        assertEquals(raw, file.readText())
        assertTrue(runBlocking(Dispatchers.Main) { target.apply("雨🌧  \n", true) { true } })
        assertTrue(runBlocking(Dispatchers.Main) { host.flush() })
        assertEquals("\uFEFF开头\r\n相同的句子。\r\n雨🌧  \r\n\r\n末尾", file.readText())
        assertFalse(runBlocking(Dispatchers.Main) { target.apply("重复提交", true) { true } })
    }

    @Test
    fun keyboardUndoAndRedoSaveAsSeparateGuardedEditsAndAReopenedFileKeepsTheCaret() {
        val target = selectLastSentence()
        val insert = "新段。"
        val expected = raw.replace("\r\n末尾", "$insert\r\n末尾")
        assertTrue(runBlocking(Dispatchers.Main) { target.apply(insert, false) { true } })
        waitUntil("Inserted text appears in the editor and on disk") {
            field()?.text?.contains(insert) == true && file.readText() == expected
        }
        fun sendShortcut(key: Int) {
            if (field()?.isFocused != true) checkNotNull(field()).performAction(AccessibilityNodeInfo.ACTION_CLICK)
            waitUntil("Keyboard shortcut target") { field()?.isFocused == true }
            val now = SystemClock.uptimeMillis()
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                val event = KeyEvent(now, now, action, key, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
                assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
            }
        }
        sendShortcut(KeyEvent.KEYCODE_Z)
        waitUntil("One undo is persisted") { field()?.text?.toString() == original && file.readText() == raw }
        sendShortcut(KeyEvent.KEYCODE_Y)
        waitUntil("One redo is persisted") { field()?.text?.contains(insert) == true && file.readText() == expected }
        assertTrue(runBlocking(Dispatchers.Main) { host.flush() })
        val caret = runBlocking(Dispatchers.Main) { host.position.selection }
        instrumentation.runOnMainSync { mounted = false }
        waitUntil("Editor detached") { runBlocking(Dispatchers.Main) { host.saveAll == null } }
        instrumentation.runOnMainSync {
            host.expectedSource = host.source
            mounted = true
        }
        waitUntil("Saved source reopened at the same cursor") {
            field()?.let { it.text.contains(insert) && it.textSelectionEnd == caret.end } == true
        }
        assertTrue(runBlocking(Dispatchers.Main) { host.prepare() != null })
    }

    @Test
    fun toolbarUndoAndRedoEachPersistOnceAndOldReplyTargetsAreInvalidated() {
        val target = selectLastSentence()
        val insert = "段落尾声。"
        val expected = raw.replace("\r\n末尾", "$insert\r\n末尾")
        assertTrue(runBlocking(Dispatchers.Main) { target.apply(insert, false) { true } })
        clickWhenReady(activity.getString(R.string.workspace_editor_undo))
        waitUntil("Toolbar undo restores saved original") { file.readText() == raw && field()?.text?.toString() == original }
        assertFalse(runBlocking(Dispatchers.Main) { target.apply("旧消息", false) { true } })
        clickWhenReady(activity.getString(R.string.workspace_editor_redo))
        waitUntil("Toolbar redo restores reply") { file.readText() == expected && field()?.text?.contains(insert) == true }
    }

    @Test
    fun comparingFlushesBothPanesButCannotLeaveAConflictingReference() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val reference = file.resolveSibling("reference-itest.txt").apply { writeText("Reference") }
        clickWhenReady(activity.getString(R.string.more_options))
        clickWhenReady(activity.getString(R.string.workspace_reference_open))
        clickWhenReady(reference.name)
        fun second() = find { it.isEditable && it.text?.startsWith("Reference") == true }
        waitUntil("Both files are visible and editable") { field() != null && second() != null }
        fun write(node: AccessibilityNodeInfo, text: String) {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        }
        write(checkNotNull(field()), "开头\n第一份")
        write(checkNotNull(second()), "Reference · 第二份")
        assertTrue(runBlocking(Dispatchers.Main) { host.flush() })
        assertEquals("\uFEFF开头\r\n第一份", file.readText())
        assertEquals("Reference · 第二份", reference.readText())
        val active = checkNotNull(second())
        reference.writeText("外部修改参考稿")
        write(active, "Reference · 本地修改")
        assertFalse(runBlocking(Dispatchers.Main) { host.flush() })
        assertTrue(runBlocking(Dispatchers.Main) { host.needsRecovery })
        assertEquals("外部修改参考稿", reference.readText())
    }

    @Test
    fun externalEditBeforeLeavingStopsNavigationAndProtectsDisk() {
        val input = checkNotNull(field())
        val edited = "$original\n还没有保存"
        file.writeText("外部修改")
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, edited) }
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        waitUntil("Unsent editor changes") { field()?.text?.toString() == edited }
        assertFalse(runBlocking(Dispatchers.Main) { host.flush() })
        assertEquals("外部修改", file.readText())
    }

    @Test
    fun unmountedEditorCannotConfirmOrAcceptAnOldSelection() {
        val target = selectLastSentence()
        instrumentation.runOnMainSync { mounted = false }
        waitUntil("Editor was disposed") { runBlocking(Dispatchers.Main) { host.saveAll == null } }
        assertFalse(runBlocking(Dispatchers.Main) { host.flush() })
        assertFalse(runBlocking(Dispatchers.Main) { target.apply("旧位置", false) { true } })
        assertEquals(raw, file.readText())
    }
}
