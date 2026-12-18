package me.rerere.rikkihub.ui.components.message

import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import org.junit.Rule
import org.junit.rules.TestName
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.R
import me.rerere.rikkihub.ui.hooks.readBooleanPreference
import me.rerere.rikkihub.ui.hooks.readStringPreference
import me.rerere.rikkihub.ui.hooks.writeBooleanPreference
import me.rerere.rikkihub.ui.hooks.writeStringPreference
import me.rerere.rikkihub.ui.theme.Appearance
import me.rerere.rikkihub.ui.theme.CustomTheme
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class WorkspaceFilePreviewInstrumentedTest {
    @get:Rule val testName = TestName()
    private var launchStart = 0L
    private var readyMillis = 0L
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation
    private val settings get() = GlobalContext.get().get<SettingsStore>()
    private val workspaces get() = GlobalContext.get().get<WorkspaceRepository>()
    private val conversations get() = GlobalContext.get().get<ConversationRepository>()
    private lateinit var scenario: ActivityScenario<RouteActivity>
    private lateinit var activity: RouteActivity
    private lateinit var workspaceId: String
    private lateinit var file: File
    private lateinit var conversation: Conversation
    private var previousAssistantId = Uuid.NIL
    private val assistantId = Uuid.random()
    private val text = "alpha beta gamma delta\n" +
        (1..250).joinToString("\n") { "Line $it: 中文范围复制, punctuation & <source>." } +
        "\nEND_OF_PREVIEW"

    @Before
    fun prepareConversation() {
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        runBlocking {
            val workspace = workspaces.create("preview-itest-$assistantId")
            workspaceId = workspace.id
            val files = File(context.filesDir.canonicalFile, "workspaces/${workspace.root}/files")
            file = File(files, "notes/preview.txt").apply { parentFile!!.mkdirs(); writeText(text) }
            File(files, "other/private.txt").apply { parentFile!!.mkdirs(); writeText("OUTSIDE_SCOPE_SECRET") }
            val previous = settings.settingsSnapshot()
            previousAssistantId = previous.assistantId
            val assistant = previous.assistants.first { it.id == previousAssistantId }.copy(
                id = assistantId, name = "File preview test", workspaceId = Uuid.parse(workspace.id),
            )
            settings.update { it.copy(assistantId = assistantId, assistants = it.assistants + assistant) }
            val parts = listOf("notes/preview.txt", "other/private.txt").map { path ->
                UIMessagePart.Tool(
                    toolCallId = Uuid.random().toString(),
                    toolName = "workspace_write_file",
                    input = buildJsonObject { put("path", "/workspace/$path"); put("text", "recorded write") }.toString(),
                    output = listOf(UIMessagePart.Text("""{"ok":true}""")),
                )
            } + UIMessagePart.Text("Preview fixture ready")
            val history = if (testName.methodName == "readingAndResizingALongConversationHasOneVisiblePreview") {
                List(100) { i ->
                    MessageNode.of(UIMessage(role = if (i % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("第${i + 1}段\n\n" + "渡口的灯亮了，末班船正离岸。".repeat(20)))))
                }
            } else emptyList()
            val response = UIMessage(role = MessageRole.ASSISTANT, parts = parts)
            val node = if (testName.methodName == "tabletPreviewTracksBranchChangesWithoutAConversationTimestampChange") {
                MessageNode(messages = listOf(response, UIMessage.assistant("No edited file")))
            } else MessageNode.of(response)
            conversation = Conversation(
                assistantId = assistantId, title = "1107 file preview",
                workspaceCwd = "/workspace/notes", workspaceCwdScoped = true,
                messageNodes = history + node,
            )
            conversations.insertConversation(conversation)
        }
        launchStart = SystemClock.uptimeMillis()
        scenario = ActivityScenario.launch(
            Intent(context, RouteActivity::class.java).putExtra("conversationId", conversation.id.toString()),
        )
        scenario.onActivity { activity = it }
        waitFor { find { it.text?.toString() == "preview.txt" } != null }
        readyMillis = SystemClock.uptimeMillis() - launchStart
    }

    @After
    fun cleanUp() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        runBlocking {
            settings.update {
                it.copy(assistantId = previousAssistantId, assistants = it.assistants.filterNot { a -> a.id == assistantId })
            }
            if (::conversation.isInitialized) conversations.deleteConversation(conversation)
            if (::workspaceId.isInitialized) workspaces.delete(workspaceId)
        }
    }

    @Test
    fun fullTextIsReadOnlyAndStableUntilReopened() {
        openPreview()
        assertEquals(text, field().text.toString())
        assertFalse(field().isEditable)
        val replacement = "Updated after opening\n中文与 emoji 🌊\nNEW_END"
        file.writeText(replacement)
        assertEquals("ongoing model writes must not reset a reader's selection", text, field().text.toString())
        click(node { it.viewIdResourceName == "workspace-file-preview-close" })
        openPreview()
        assertEquals(replacement, field().text.toString())
        assertEquals(replacement, file.readText())
        screenshot("full-text")
    }

    @Test
    fun longPressDragCopiesARangeAndSelectAllCopiesTheWholeFile() {
        openPreview()
        val bounds = bounds(field())
        gesture(bounds.left + 25f, bounds.top + 20f, bounds.left + 220f, bounds.top + 55f, hold = 650)
        waitFor { field().textSelectionStart != field().textSelectionEnd }
        val selected = field()
        val from = minOf(selected.textSelectionStart, selected.textSelectionEnd)
        val to = maxOf(selected.textSelectionStart, selected.textSelectionEnd)
        assertTrue("a drag selects a proper range", from >= 0 && to > from && to < text.length)
        assertTrue(preview() != null)
        screenshot("range-selected")
        click(node { it.text?.toString()?.lowercase() in setOf("copy", "复制") })
        assertEquals(text.substring(from, to), clipboard())

        gesture(bounds.left + 25f, bounds.top + 20f, bounds.left + 25f, bounds.top + 20f, hold = 650)
        click(node { it.text?.toString()?.lowercase() in setOf("select all", "全选") })
        waitFor { kotlin.math.abs(field().textSelectionEnd - field().textSelectionStart) == text.length }
        screenshot("select-all")
        click(node { it.text?.toString()?.lowercase() in setOf("copy", "复制") })
        assertEquals(text, clipboard())
        assertEquals(text, file.readText())
    }

    @Test
    fun scrollingDoesNotCloseThePreviewButDoubleTapDoes() {
        openPreview()
        val bounds = bounds(field())
        gesture(bounds.centerX().toFloat(), bounds.bottom - 80f, bounds.centerX().toFloat(), bounds.top + 80f)
        screenshot("scrolled")
        gesture(bounds.left + 25f, bounds.top + 20f, bounds.left + 25f, bounds.top + 20f, hold = 650)
        waitFor { minOf(field().textSelectionStart, field().textSelectionEnd) > text.indexOf("Line 5:") }
        assertTrue(preview() != null)
        tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        SystemClock.sleep(500)
        tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        SystemClock.sleep(80)
        tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        waitFor { preview() == null }
    }

    @Test
    fun keyboardAndMultilineInputNeverCoverThePreview() {
        openPreview()
        val before = bounds(preview()!!).height()
        val input = node { it.isEditable && it.viewIdResourceName != "workspace-file-preview-text" }
        assertSeparateFromInput(input)
        click(input)
        waitFor { bounds(preview()!!).height() < before - 100 }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "one\ntwo\nthree\nfour")
        }
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
        SystemClock.sleep(500)
        val currentInput = node { it.isEditable && it.viewIdResourceName != "workspace-file-preview-text" }
        assertSeparateFromInput(currentInput)
        screenshot("keyboard-multiline")
        assertEquals(text, file.readText())
    }

    @Test
    fun missingFileCanBeRetriedAndChangingWorkspaceClosesThePreview() {
        file.delete()
        click(node { it.text?.toString() == "preview.txt" })
        node { it.text?.toString() in setOf("Retry", "重试") }
        assertTrue(find { it.viewIdResourceName == "workspace-file-preview-text" } == null)
        file.writeText("Recovered file")
        click(node { it.text?.toString() in setOf("Retry", "重试") })
        assertEquals("Recovered file", field().text.toString())
        runBlocking {
            settings.update { s -> s.copy(assistants = s.assistants.map {
                if (it.id == assistantId) it.copy(workspaceId = null) else it
            }) }
        }
        waitFor { preview() == null }
    }

    @Test
    fun previewStillOpensAfterTheAssistantWorkspaceChangesAndComesBack() {
        val other = runBlocking { workspaces.create("preview-itest-other-$assistantId") }
        try {
            fun bindWorkspace(id: String) = runBlocking {
                settings.update { s -> s.copy(assistants = s.assistants.map {
                    if (it.id == assistantId) it.copy(workspaceId = Uuid.parse(id)) else it
                }) }
            }
            bindWorkspace(other.id)
            SystemClock.sleep(500)
            bindWorkspace(workspaceId)
            SystemClock.sleep(500)
            openPreview()
            assertEquals(text, field().text.toString())
        } finally {
            runBlocking { workspaces.delete(other.id) }
        }
    }

    @Test
    fun tabletPreviewTracksBranchChangesWithoutAConversationTimestampChange() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        openPreview()
        val messageNode = conversation.messageNodes.single()
        runBlocking { conversations.updateNodeSelectIndex(conversation.id, messageNode.id, 1) }
        node { it.text?.toString() == activity.getString(R.string.tablet_missing) }
        assertTrue(preview() == null)
        runBlocking { conversations.updateNodeSelectIndex(conversation.id, messageNode.id, 0) }
        assertEquals(text, field().text.toString())
    }

    @Test
    fun fileOutsideTheConversationScopeIsNotDisplayed() {
        click(node { it.text?.toString() == "private.txt" })
        node { it.text?.toString() in setOf("Retry", "重试") }
        assertTrue(find { it.viewIdResourceName == "workspace-file-preview-text" } == null)
        assertTrue(find { it.text?.contains("OUTSIDE_SCOPE_SECRET") == true } == null)
        screenshot("scope-refused")
    }

    @Test
    fun emptyFileIsNotMistakenForALoadFailureAndOversizedFileIsNotTruncated() {
        file.writeText("")
        openPreview()
        assertEquals("", field().text.toString())
        click(node { it.viewIdResourceName == "workspace-file-preview-close" })
        waitFor { preview() == null }
        file.outputStream().use { output ->
            repeat(8) { output.write(ByteArray(1024 * 1024) { 'a'.code.toByte() }) }
            output.write('x'.code)
        }
        click(node { it.text?.toString() == "preview.txt" })
        val tooLarge = activity.getString(R.string.workspace_preview_too_large, 8)
        val export = activity.getString(R.string.common_export)
        val retry = activity.getString(R.string.workspace_editor_retry)
        node { it.text?.toString() == tooLarge }
        node { it.text?.toString() == export }
        assertTrue(find { it.text?.toString() == retry } == null)
        assertTrue(find { it.viewIdResourceName == "workspace-file-preview-text" } == null)
        assertEquals(8L * 1024 * 1024 + 1, file.length())
    }

    @Test
    fun landscapePreviewFitsTheChatPaneAndKeepsExportAndShare() {
        openPreview()
        try {
            scenario.onActivity {
                it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            waitFor { context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
            val input = node { it.isEditable && it.viewIdResourceName != "workspace-file-preview-text" }
            assertSeparateFromInput(input)
            assertEquals(text, field().text.toString())
            screenshot("landscape")
            val previewBounds = bounds(preview()!!)
            click(node { it.contentDescription?.toString() in setOf("More options", "更多选项") &&
                previewBounds.contains(bounds(it).centerX(), bounds(it).centerY()) })
            node { it.text?.toString() in setOf("Export", "导出") }
            node { it.text?.toString() in setOf("Share", "分享") }
        } finally {
            scenario.onActivity {
                it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    private fun assertSeparateFromInput(input: AccessibilityNodeInfo) {
        val preview = bounds(preview()!!)
        val composer = bounds(input)
        if (find { it.viewIdResourceName == "tablet_divider" } != null) {
            assertTrue("preview to the right of the composer", preview.left >= composer.right)
        } else {
            assertTrue("phone preview above the composer", preview.bottom <= composer.top)
        }
    }

    @Test
    fun tabletPinKeepsTheOriginalWriterAcrossAssistantsAndSameNamedFiles() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val original = File(file.parentFile!!.parentFile, "chapter.txt").apply { writeText("Draft A") }
        val second = runBlocking { workspaces.create("other-itest-$assistantId") }
        val other = File(context.filesDir, "workspaces/${second.root}/files/chapter.txt").apply { writeText("Draft B") }
        val secondAssistant = Uuid.random()
        val next = Conversation(assistantId = secondAssistant, title = "Other conversation", messageNodes = listOf(
            MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Other response"))))
        ))
        fun tag(id: String) = node { it.viewIdResourceName == id }
        fun setText(field: AccessibilityNodeInfo, value: String) {
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }))
        }
        try {
            runBlocking {
                settings.update { current ->
                    val originalAssistant = current.assistants.first { it.id == assistantId }
                    current.copy(assistants = current.assistants + originalAssistant.copy(
                        id = secondAssistant, name = "Second test assistant", workspaceId = Uuid.parse(second.id),
                    ))
                }
                conversations.insertConversation(next)
            }
            setText(tag("chat_input"), "Unsent A")
            click(tag("tablet_open"))
            click(node { it.text?.toString() == "chapter.txt" })
            val editor = node { it.isEditable && it.text?.toString() == "Draft A" }
            assertEquals("Unsent A", tag("chat_input").text.toString())
            setText(editor, "Draft A changed")
            waitFor { original.readText() == "Draft A changed" }
            val handle = bounds(tag("tablet_divider"))
            val direction = if (handle.centerX() > context.resources.displayMetrics.widthPixels / 2) -1 else 1
            gesture(handle.exactCenterX(), handle.exactCenterY(), handle.exactCenterX() + 150 * direction, handle.exactCenterY())
            waitFor { (bounds(tag("tablet_divider")).centerX() - handle.centerX()) * direction > 40 }
            screenshot("tablet-edited")
            click(tag("tablet_pin"))
            waitFor { File(context.noBackupFilesDir, "tablet.json").takeIf { it.exists() }?.readText()?.contains("chapter.txt") == true }
            val pin = File(context.noBackupFilesDir, "tablet.json").readText()
            assertFalse(pin.contains("Draft A"))
            assertFalse(pin.contains("Unsent A"))
            click(tag("tablet_expand"))
            waitFor { find { it.viewIdResourceName == "tablet_divider" } == null }
            click(tag("tablet_expand"))
            tag("tablet_divider")
            context.startActivity(Intent(context, RouteActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("conversationId", next.id.toString())
            })
            node { it.text?.contains("Other response") == true }
            assertFalse(tag("chat_input").text.toString().contains("Unsent A"))
            setText(node { it.isEditable && it.text?.toString() == "Draft A changed" }, "Checked from B")
            waitFor { original.readText() == "Checked from B" }
            assertEquals("Draft B", other.readText())
            assertEquals(1, runBlocking { conversations.getConversationById(next.id) }!!.messageNodes.size)
            screenshot("tablet-cross-chat")
            click(node { it.contentDescription?.toString() == context.getString(R.string.notes) && it.isVisibleToUser })
            click(tag("tablet_return_pin"))
            node { it.isEditable && it.text?.toString() == "Checked from B" }
            val preferences = File(context.noBackupFilesDir, "tablet.json")
            assertTrue(preferences.readText().contains(workspaceId))
            click(tag("tablet_open"))
            click(node { it.text?.toString() == "chapter.txt" && it.isVisibleToUser })
            node { it.isEditable && it.text?.toString() == "Draft B" }
            click(tag("tablet_pin"))
            waitFor { preferences.readText().contains(second.id) }
            assertFalse(preferences.readText().contains(workspaceId))
            assertEquals("Checked from B", original.readText())
            assertEquals("Draft B", other.readText())
            click(tag("tablet_pin"))
            waitFor { !File(context.noBackupFilesDir, "tablet.json").readText().contains("chapter.txt") }
            click(tag("tablet_close"))
            waitFor { find { it.viewIdResourceName == "tablet_divider" } == null }
        } finally {
            runBlocking {
                settings.update { it.copy(assistants = it.assistants.filterNot { a -> a.id == secondAssistant }) }
                conversations.deleteConversation(next)
                workspaces.delete(second.id)
            }
        }
    }

    @Test
    fun selectedAssistantTextReplacesOnlyTheSecondOccurrenceAfterReview() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val source = "First target  \nSecond target  \n"
        val original = File(file.parentFile!!.parentFile, "replace.txt").apply { writeText(source) }
        fun tag(id: String) = node { it.viewIdResourceName == id }
        fun select(field: AccessibilityNodeInfo, start: Int, end: Int) {
            field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
            }))
        }
        click(tag("tablet_open"))
        click(node { it.text?.toString() == "replace.txt" })
        val index = source.lastIndexOf("target")
        select(node { it.isEditable && it.text?.toString() == source }, index, index + 6)
        waitFor { find { it.isEditable && it.textSelectionStart == index } != null }
        SystemClock.sleep(450)
        if (automation.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }) {
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            waitFor { automation.windows.none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        }
        val edge = bounds(tag("tablet_divider")).centerX()
        click(node { it.contentDescription?.toString() == context.getString(R.string.more_options) &&
            bounds(it).bottom < bounds(tag("chat_input")).top && bounds(it).right < edge && it.isVisibleToUser })
        val action = node { it.text?.toString() == context.getString(R.string.tablet_write) }
        val write = generateSequence(action) { it.parent }.first { it.isClickable }
        assertTrue(write.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val reply = tag("tablet_reply_text")
        assertEquals("Preview fixture ready", reply.text.toString())
        select(reply, 8, 15)
        click(tag("tablet_replace"))
        tag("tablet_confirm_replace")
        screenshot("tablet-review")
        assertEquals(source, original.readText())
        click(node { it.text?.toString() == context.getString(R.string.cancel) && it.isVisibleToUser })
        waitFor { find { it.viewIdResourceName == "tablet_replace" && it.isEnabled } != null }
        assertEquals(source, original.readText())
        click(tag("tablet_replace"))
        click(tag("tablet_confirm_replace"))
        waitFor { original.readText() == source.replaceRange(index, index + 6, "fixture") }
        screenshot("tablet-review-written")
    }

    @Test
    fun tabletThemesKeepTheWriterAndDraftAcrossRotationAndRestore() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val content = "渡口 · 第七章\n\n" + "河心起了雾，渡船在岸边等着。\n\n".repeat(45)
        val chapter = File(file.parentFile!!.parentFile, "chapter-seven.md").apply { writeText(content) }
        val previous = runBlocking { settings.settingsSnapshot() }
        val mode = context.readStringPreference("colorMode", null)
        val dark = context.readBooleanPreference("amoledDark")
        val strong = context.readBooleanPreference("amoledDarkStrong")
        val theme = CustomTheme(name = "Test Sea", primaryColorArgb = 0xFF156860, secondaryColorArgb = 0xFF586A89)
        fun tag(id: String) = node { it.viewIdResourceName == id }
        fun verify(name: String) {
            SystemClock.sleep(750)
            val field = node { it.isEditable && it.text?.startsWith("渡口") == true }
            val editor = bounds(field)
            val draft = bounds(tag("chat_input"))
            assertTrue(name, draft.right <= editor.left && editor.width() > 100)
            assertTrue(tag("chat_input").text.toString().contains("Harbour"))
            assertEquals(content, chapter.readText())
            screenshot("tablet-$name")
        }
        try {
            assertTrue(tag("chat_input").performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Harbour")
            }))
            click(tag("tablet_open"))
            click(node { it.text?.toString() == "chapter-seven.md" })
            verify("square")
            runBlocking { settings.update { it.copy(appearance = Appearance(design = "classic")) } }
            verify("classic")
            context.writeStringPreference("colorMode", "DARK")
            context.writeBooleanPreference("amoledDark", true)
            context.writeBooleanPreference("amoledDarkStrong", true)
            runBlocking { settings.update { it.copy(appearance = Appearance()) } }
            verify("amoled")
            context.writeStringPreference("colorMode", "LIGHT")
            runBlocking {
                settings.update { it.copy(themeId = theme.id, dynamicColor = false, customThemes = it.customThemes + theme,
                    appearance = Appearance(icons = "physical")) }
            }
            verify("custom")
            if (android.os.Build.VERSION.SDK_INT >= 36) {
                assertTrue(automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90))
            } else instrumentation.runOnMainSync {
                activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            waitFor { context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT }
            tag("tablet_to_chat")
            SystemClock.sleep(700)
            screenshot("tablet-portrait")
            click(tag("tablet_to_chat"))
            assertTrue(tag("chat_input").text.toString().contains("Harbour"))
            click(tag("tablet_open"))
            node { it.isEditable && it.text?.startsWith("渡口") == true }
            if (android.os.Build.VERSION.SDK_INT >= 36) {
                assertTrue(automation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0))
            } else instrumentation.runOnMainSync {
                activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            tag("tablet_divider")
            verify("restored")
        } finally {
            context.writeStringPreference("colorMode", mode)
            context.writeBooleanPreference("amoledDark", dark)
            context.writeBooleanPreference("amoledDarkStrong", strong)
            runBlocking {
                settings.update { it.copy(appearance = previous.appearance, themeId = previous.themeId,
                    dynamicColor = previous.dynamicColor, customThemes = previous.customThemes) }
            }
            if (android.os.Build.VERSION.SDK_INT >= 36) {
                automation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
            } else instrumentation.runOnMainSync {
                activity.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    @Test
    fun readingAndResizingALongConversationHasOneVisiblePreview() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val durations = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val listener = Window.OnFrameMetricsAvailableListener { _, frame, _ ->
            durations += frame.getMetric(FrameMetrics.TOTAL_DURATION)
        }
        var refresh = 0f
        instrumentation.runOnMainSync {
            refresh = activity.windowManager.defaultDisplay.refreshRate
            activity.window.addOnFrameMetricsAvailableListener(listener, Handler(Looper.getMainLooper()))
        }
        fun record(name: String) {
            SystemClock.sleep(220)
            val frames = durations.toList().sorted()
            assertTrue("Expected frame metrics for $name", frames.isNotEmpty())
            val late = frames.count { it > 1_000_000_000 / refresh }
            fun pct(p: Double) = frames[((frames.size - 1) * p).toInt()] / 1_000_000.0
            Log.i("TabletMeasurement", "$name hz=$refresh n=${frames.size} p50=${pct(.50)} p95=${pct(.95)} late=$late")
            durations.clear()
        }
        try {
            openPreview()
            val split = find { it.viewIdResourceName == "tablet_divider" } != null
            val start = Debug.getPss()
            SystemClock.sleep(450)
            durations.clear()
            repeat(4) { index ->
                val area = bounds(field())
                val from = if (index % 2 == 0) .78f else .25f
                gesture(area.exactCenterX(), area.top + from * area.height(),
                    area.exactCenterX(), area.bottom - from * area.height(), duration = 420)
            }
            record("scroll")
            if (split) {
                repeat(4) { index ->
                    val handle = bounds(node { it.viewIdResourceName == "tablet_divider" })
                    val x = handle.exactCenterX()
                    gesture(x, handle.exactCenterY(), x + if (index % 2 == 0) -100 else 100,
                        handle.exactCenterY(), duration = 550)
                }
                record("resize")
            }
            val latencies = mutableListOf<Long>()
            repeat(5) { i ->
                val input = node { it.viewIdResourceName == "chat_input" }
                val next = "draft-$i"
                val before = SystemClock.uptimeMillis()
                assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
                }))
                waitFor { find { it.isEditable && it.text?.toString() == next } != null }
                latencies += SystemClock.uptimeMillis() - before
            }
            val reads = mutableListOf<Long>()
            val close = if (split) "tablet_close" else "workspace-file-preview-close"
            repeat(10) { i ->
                click(node { it.viewIdResourceName == close })
                waitFor { preview() == null }
                openPreview()
                assertEquals(text, field().text.toString())
                if (i in listOf(0, 4, 9)) reads += Debug.getPss()
            }
            Log.i("TabletMeasurement", "split=$split readyMs=$readyMillis accessibilityMs=$latencies pssKiB=$start -> $reads")
            assertEquals(text, file.readText())
            assertEquals(101, runBlocking { conversations.getConversationById(conversation.id) }!!.messageNodes.size)
        } finally {
            instrumentation.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
        }
    }

    @Test
    fun phoneFileDrawerGoesUpOneDirectoryAndReturnsToTheSamePathAfterEditing() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp < 600)
        val dm = context.resources.displayMetrics
        val y = dm.heightPixels - 180f * dm.density
        val end = dm.widthPixels - 16f * dm.density
        fun files() {
            gesture(end, y, 32f * dm.density, y)
            node { it.viewIdResourceName == "workspace_files_drawer" && it.isVisibleToUser }
            node { it.text?.toString() == "notes" && it.isVisibleToUser }
            SystemClock.sleep(400)
        }
        fun systemBack() = instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        fun fileRow() = node { item ->
            item.text?.toString() == "preview.txt" && item.isVisibleToUser &&
                generateSequence(item) { it.parent }.any { it.viewIdResourceName == "workspace_files_drawer" }
        }
        fun enter() {
            click(node { it.text?.toString() == "notes" && it.isVisibleToUser })
            fileRow()
        }
        files()
        enter()
        systemBack()
        node { it.text?.toString() == "other" && it.isVisibleToUser }
        enter()
        click(fileRow())
        node { it.isEditable && it.text?.startsWith("alpha beta") == true }
        systemBack()
        fileRow()
        click(node { it.contentDescription?.toString() == context.getString(R.string.back) && it.isVisibleToUser })
        waitFor { find { it.text?.toString() == "notes" && it.isVisibleToUser } == null }
        node { it.viewIdResourceName == "chat_input" }
        assertEquals(text, file.readText())
        files()
        systemBack()
        systemBack()
        waitFor { find { it.text?.toString() == "other" && it.isVisibleToUser } == null }
        node { it.viewIdResourceName == "chat_input" }
    }

    @Test
    fun reopeningAPinRejectsAnIdenticalReplacementAndKeepsDraftOutOfTheLocator() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val folder = file.parentFile!!.parentFile!!
        val original = File(folder, "pinned.md").apply { writeText("Original chapter") }
        val preferences = File(context.noBackupFilesDir, "tablet.json")
        fun tag(id: String) = node { it.viewIdResourceName == id }
        click(tag("tablet_open"))
        click(node { it.text?.toString() == original.name })
        node { it.text?.toString() == original.readText() && it.isEditable }
        click(tag("tablet_pin"))
        waitFor { preferences.exists() && preferences.readText().contains(original.name) }
        assertFalse(preferences.readText().contains(original.readText()))
        click(tag("tablet_close"))
        waitFor { find { it.viewIdResourceName == "tablet_material" && it.isVisibleToUser } == null }
        val replacement = File(folder, "new-identity").apply { writeText(original.readText()) }
        assertTrue(replacement.renameTo(original))
        click(tag("tablet_open"))
        node { it.text?.toString() == context.getString(R.string.workspace_editor_source_changed) }
        assertTrue(find { it.isEditable && it.text?.toString() == original.readText() } == null)
        click(tag("tablet_pin"))
        waitFor { !preferences.readText().contains(original.name) }
        assertEquals("Original chapter", original.readText())
    }

    @Test
    fun quoteFromTheRightGoesAfterTheSelectedDraftWithoutCreatingAMessage() {
        org.junit.Assume.assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        val input = node { it.viewIdResourceName == "chat_input" }
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Before Keep After")
        }))
        assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 7)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 11)
        }))
        openPreview()
        val nav = RouteActivity::class.java.getDeclaredField("rootNavigator").apply { isAccessible = true }
            .get(activity) as me.rerere.rikkihub.ui.context.Navigator
        instrumentation.runOnMainSync { assertTrue(nav.tablet!!.quote!!.invoke("! no command")) }
        val updated = node { it.viewIdResourceName == "chat_input" && it.text?.contains("! no command") == true }
        val result = updated.text.toString()
        assertTrue(result, result.startsWith("Before Keep") && result.endsWith(" After"))
        assertEquals(1, runBlocking { conversations.getConversationById(conversation.id) }!!.messageNodes.size)
        assertEquals(text, file.readText())
    }

    private fun openPreview() {
        click(node { it.text?.toString() == "preview.txt" })
        node { it.viewIdResourceName == "workspace-file-preview-text" }
    }

    private fun preview() = find { it.viewIdResourceName == "workspace-file-preview" }
    private fun field() = node { it.viewIdResourceName == "workspace-file-preview-text" }

    private fun find(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(current: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            current.refresh()
            if (predicate(current)) return current
            for (i in 0 until current.childCount) current.getChild(i)?.let { child ->
                visit(child)?.let { return it }
            }
            return null
        }
        for (window in automation.windows) window.root?.let { root ->
            visit(root)?.let { return it }
        }
        return automation.rootInActiveWindow?.let(::visit)
    }

    private fun node(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        waitFor { find(predicate) != null }
        return find(predicate)!!
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    private fun click(node: AccessibilityNodeInfo) {
        val bounds = bounds(node)
        tap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        SystemClock.sleep(125)
    }

    private fun tap(x: Float, y: Float) = gesture(x, y, x, y, duration = 30)

    private fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, hold: Long = 0, duration: Long = 350) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(automation.injectInputEvent(event, true))
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, x1, y1)
        SystemClock.sleep(hold)
        for (step in 1..10) {
            SystemClock.sleep(duration / 10)
            val fraction = step / 10f
            send(MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * fraction, y1 + (y2 - y1) * fraction)
        }
        send(MotionEvent.ACTION_UP, x2, y2)
    }

    private fun clipboard(): String {
        var text = ""
        instrumentation.runOnMainSync {
            text = context.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
        }
        return text
    }

    private fun screenshot(name: String) {
        val directory = File(context.filesDir, "preview-test-shots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            automation.takeScreenshot()!!.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        screenshot("failure-${SystemClock.uptimeMillis()}")
        assertTrue("UI condition timed out", condition())
    }
}
