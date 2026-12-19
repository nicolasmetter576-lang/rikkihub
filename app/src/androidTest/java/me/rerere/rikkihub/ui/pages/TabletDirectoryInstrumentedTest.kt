package me.rerere.rikkihub.ui.pages

import android.content.Intent
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.service.MessageQueueState
import me.rerere.rikkihub.service.QueuedMessage
import me.rerere.rikkihub.ui.components.ai.ChatInput
import me.rerere.rikkihub.ui.context.LocalASRState
import me.rerere.rikkihub.ui.hooks.CustomAsrState
import me.rerere.rikkihub.ui.pages.chat.board.StewardInputBar
import me.rerere.rikkihub.ui.pages.chat.cli.CliModelCapsule
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.ui.pages.chat.ChatDraftStore
import me.rerere.rikkihub.ui.pages.chat.MaterialRecipient
import org.koin.core.context.GlobalContext
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.chrisbanes.haze.rememberHazeState
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ai.ChatComposerField
import me.rerere.rikkihub.ui.components.ai.ChatInputPanel
import me.rerere.rikkihub.ui.components.ai.ChatInputTools
import me.rerere.rikkihub.ui.components.ai.SearchMode
import me.rerere.rikkihub.ui.components.ui.CardGroup
import me.rerere.rikkihub.ui.components.ui.SettingSearchTarget
import me.rerere.rikkihub.ui.components.ui.rememberSettingSearchListState
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.ConfirmDetailExit
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.context.TabletSession
import me.rerere.rikkihub.ui.context.TabletState
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

internal fun RouteActivity.clickExitButton(label: Int) {
    val title = getString(label)
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val labels = mutableSetOf<String>()
    fun findButton(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!node.refresh()) return null
        node.text?.toString()?.let { labels += it }
        if (node.text?.toString() == title) {
            var button: AccessibilityNodeInfo? = node
            while (button != null && !button.isClickable) button = button.parent
            if (button?.isEnabled == true) return button
        }
        for (index in 0 until node.childCount) {
            node.getChild(index)?.let { findButton(it) }?.let { return it }
        }
        return null
    }
    val until = SystemClock.uptimeMillis() + 10_000L
    while (SystemClock.uptimeMillis() < until) {
        val root = automation.rootInActiveWindow?.takeIf { it.packageName == packageName }
        val button = root?.let(::findButton)
        if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
            // The first dialog can remain in the accessibility cache after its continuation resumes.
            while (SystemClock.uptimeMillis() < until) {
                val current = automation.rootInActiveWindow
                if (current?.packageName == packageName && current.windowId != button.windowId) {
                    val frame = CountDownLatch(1)
                    window.decorView.postOnAnimation { frame.countDown() }
                    assertTrue("No frame after $title", frame.await(5, TimeUnit.SECONDS))
                    return
                }
                SystemClock.sleep(35)
            }
            error("Dialog still open after $title")
        }
        SystemClock.sleep(50)
    }
    error("Cannot click $title in $labels")
}

@RunWith(AndroidJUnit4::class)
class TabletDirectoryInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: RouteActivity
    private val stack = mutableListOf<NavKey>()
    private val nav = Navigator(stack)

    private fun mount(content: @Composable () -> Unit) {
        val scenario = ActivityScenario.launch<RouteActivity>(Intent(instrumentation.targetContext, RouteActivity::class.java))
        scenario.onActivity {
            activity = it
            it.setContent {
                val session = viewModel<TabletSession>()
                val scope = rememberCoroutineScope()
                val tablet = remember {
                    TabletState(session, stack, scope).also { host ->
                        host.enabled = true
                        host.wide = true
                        nav.tablet = host
                    }
                }
                RikkihubTheme {
                    CompositionLocalProvider(
                        LocalNavController provides nav,
                        LocalTablet provides tablet,
                        LocalSettings provides Settings(),
                        LocalToaster provides rememberToasterState(),
                        content = content,
                    )
                }
            }
        }
    }

    @After fun finish() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
    }

    private fun await(label: String, ready: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < until) {
            var done = false
            instrumentation.runOnMainSync { done = ready() }
            if (done) return
            SystemClock.sleep(40)
        }
        error("Timed out waiting for $label")
    }

    @Test fun clearingTheChatEntryRetainsDirectMaterialButNeverSharesItWithAnotherRecipient() {
        val koin = GlobalContext.get()
        val files = koin.get<FilesManager>()
        val a = Conversation.ofId(Uuid.random(), assistantId = Uuid.random(), newConversation = true)
        val b = a.copy(id = Uuid.random(), assistantId = Uuid.random())
        val store = runBlocking(Dispatchers.Main) { ChatDraftStore(files, koin.get(), koin.get(), koin.get()) }
        val attachment = runBlocking { files.createChatMarkdownAttachments(listOf("draft.md" to "draft text")).single() }
        try {
            files.attachmentLeases.release(attachment.file.relativePath)
            instrumentation.runOnMainSync {
                val original = store.acquire(a)
                original.main.setMessageText("Unsent")
                original.main.messageContent = listOf(attachment.part)
                original.main.targetMaterial(attachment.part, "original")
                original.companion(CollaborationMode.TRINE, null).setMessageText("Other draft")
                original.material.destination = MaterialRecipient("A", "original", "Helper")
                original.material.instructions = "Keep this target"
                store.release(a, original, companion = true)
                val second = store.acquire(b)
                assertTrue(second.main.isEmpty())
                assertTrue(!second.material.hasContent())
                store.release(b, second, companion = false)
                assertEquals(a, store.unsent(a.id))
                assertEquals(emptyList<Pair<Uuid, String>>(), store.unsentFor(b.assistantId))
                Snapshot.sendApplyNotifications()
            }
            await("detached attachment lease") { files.attachmentLeases.leaseExpiry(attachment.file.relativePath) != null }
            instrumentation.runOnMainSync {
                val moved = a.copy(assistantId = b.assistantId)
                val other = store.acquire(moved)
                assertTrue(other.main.isEmpty())
                store.release(moved, other, companion = false)
                val generation = a.copy(generation = a.generation + 1)
                val fresh = store.acquire(generation)
                assertTrue(fresh.main.isEmpty())
                store.release(generation, fresh, companion = false)
                val restored = store.acquire(a)
                assertTrue(store.showingCompanion(a))
                assertEquals("original", restored.main.materialTarget(attachment.part))
                assertEquals("Unsent", restored.main.textContent.text.toString())
                assertTrue(attachment.part !in restored.main.getContents())
                assertEquals("Other draft", restored.companion(CollaborationMode.TRINE, null).textContent.text.toString())
                assertEquals("Keep this target", restored.material.instructions)
                restored.main.clearInput()
                store.release(a, restored, companion = true)
            }
        } finally {
            store.viewModelScope.cancel()
            runBlocking { files.deleteManagedUpload(attachment.file.id) }
        }
    }

    @Test fun repeatedSettingsSearchCanMoveBothWaysWithoutLeavingItsDetail() {
        val screen = Screen.SettingPreferencesGeneral
        stack += Screen.Setting
        stack += screen
        var list: LazyListState? = null
        mount {
            val state = rememberSettingSearchListState(screen)
            list = state
            LazyColumn(Modifier.width(300.dp).height(152.dp), state = state) {
                items(20) { index ->
                    CardGroup { item(searchKey = index + 1) { Text("Option $index") } }
                }
            }
        }
        await("initial list") { list?.layoutInfo?.totalItemsCount == 20 }
        fun search(index: Int) {
            val request = SettingSearchTarget(screen, index + 1)
            instrumentation.runOnMainSync {
                nav.navigate(screen) {
                    launchSingleTop = true
                    settingSearch = request
                }
            }
            await("row $index") {
                request.found && list!!.layoutInfo.visibleItemsInfo.any { it.index == index }
            }
        }
        search(18)
        search(1)
        search(1)
        search(11)
        val state = checkNotNull(list)
        var before = 0 to 0
        instrumentation.runOnMainSync {
            before = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset
            nav.navigate(screen) { settingSearch = SettingSearchTarget(screen, 1000) }
        }
        await("hidden setting to complete") { nav.settingSearch == null }
        instrumentation.runOnMainSync {
            assertEquals(before, state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset)
        }
        assertEquals(listOf(Screen.Setting, screen), stack)
    }

    @Test fun threeRowsSurviveNarrowingWithAnOversizedQueueAndAllEightActions() {
        val input = ChatInputState().apply { setMessageText("渡口") }
        val actions = ChatInputTools(SearchMode.OFF, {}, null, {}, {}, null, {}, {}, {})
        var width by mutableFloatStateOf(517f)
        val boxes = mutableMapOf<String, Rect>()
        val density = minOf(1f, instrumentation.targetContext.resources.displayMetrics.widthPixels / 550f)
        fun Modifier.report(key: String) = onGloballyPositioned { boxes[key] = it.boundsInRoot() }
        mount {
            CompositionLocalProvider(LocalDensity provides Density(density, 1.25f)) {
                Box(Modifier.width(width.dp).height(156.dp)
                    .consumeWindowInsets(WindowInsets.navigationBars).consumeWindowInsets(WindowInsets.ime).report("pane")) {
                    ChatInputPanel(
                        state = input,
                        hazeState = rememberHazeState(),
                        tools = actions,
                        placeholder = "",
                        onMoreClick = {},
                        collaborationButton = { Box(Modifier.size(38.dp, 34.dp)) },
                        model = { Box(Modifier.fillMaxWidth().height(34.dp).report("model")) },
                        beforePanel = { Box(Modifier.height(200.dp)) },
                        editor = { open ->
                            ChatComposerField(input.textContent, Modifier.report("field"), "", onOpenFullScreen = open)
                        },
                        actions = {
                            Box(Modifier.weight(1f, fill = false).size(48.dp, 40.dp).report("polish"))
                            Box(Modifier.size(36.dp).report("voice"))
                            Box(Modifier.size(38.dp).report("send"))
                        },
                    )
                }
            }
        }
        for (size in listOf(517f, 376f, 517f)) {
            instrumentation.runOnMainSync { width = size }
            await("all three rows visible at $size dp") {
                val pane = boxes["pane"] ?: return@await false
                val header = boxes["model"] ?: return@await false
                val field = boxes["field"] ?: return@await false
                val send = boxes["send"] ?: return@await false
                val voice = boxes["voice"] ?: return@await false
                val polish = boxes["polish"] ?: return@await false
                kotlin.math.abs(pane.width - size * density) < 1f &&
                    header.height > 0 && field.height > 0 && send.height > 0 &&
                    field.top >= header.bottom - 1f && field.bottom <= send.top + 1f &&
                    voice.left >= polish.right && voice.right <= send.left &&
                    pane.right - send.right in 0f..(25f * density) &&
                    send.bottom <= pane.bottom + 1f
            }
        }
        assertEquals("渡口", input.textContent.text.toString())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun realComposerKeepsActionsVisibleAcrossVoiceCliAndCompanionModes() {
        val asr = object : CustomAsrState {
            override val state = MutableStateFlow(ASRState(isAvailable = true))
            override fun start(onTranscriptChange: (String) -> Unit) = error("No microphone in this fixture")
            override fun stop() {}
            override fun cleanup() {}
        }
        val model = Model(modelId = "draft-model", displayName = "A very long model name ".repeat(10))
        val quick = QuickMessage(title = "Shorten", content = "Shorten a little")
        val actor = Assistant(name = "Editor", chatModelId = model.id, quickMessageIds = setOf(quick.id))
        val base = Settings(
            assistants = listOf(actor), assistantId = actor.id,
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model), baseUrl = "https://test.invalid")),
            quickMessages = listOf(quick),
        )
        val main = ChatInputState().apply { setMessageText("A draft") }
        val companion = ChatInputState().apply { setMessageText("A separate draft") }
        val tools = ChatInputTools(SearchMode.OFF, {}, null, {}, {}, null, {}, {}, {})
        val queue = MessageQueueState(messages = listOf(QueuedMessage(parts = listOf(UIMessagePart.Text("Queued")))))
        var cli by mutableStateOf(false)
        var polishing by mutableStateOf(true)
        var other by mutableStateOf(false)
        mount {
            val current = base.copy(promptPolish = base.promptPolish.copy(enabled = polishing))
            val haze = rememberHazeState()
            val control: @Composable () -> Unit = { Box(Modifier.size(38.dp, 34.dp)) }
            CompositionLocalProvider(
                LocalDensity provides Density(1f, 1.35f),
                LocalASRState provides asr,
                LocalSettings provides current,
            ) {
                Box(Modifier.width(376.dp).padding(top = 80.dp).height(360.dp)
                    .semantics { testTagsAsResourceId = true }
                    .consumeWindowInsets(WindowInsets.navigationBars).consumeWindowInsets(WindowInsets.ime)) {
                    if (other) StewardInputBar(
                        state = companion, running = true, isAgy = true, onMoreClick = {},
                        collaborationButton = control, onSendClick = {}, onStopClick = {},
                        tools = tools, hazeState = haze, modelLabel = model.displayName,
                    ) else ChatInput(
                        state = main, modelId = model.id, loading = false, settings = current, hazeState = haze,
                        assistant = actor, currentCliEffort = null, pureText = false,
                        onUpdateChatModel = { _, _ -> }, onMoreClick = {}, collaborationButton = control,
                        tools = tools, onCancelClick = {}, onSendClick = {}, onLongSendClick = {}, messageQueue = queue,
                        cliCapsule = if (cli) ({ CliModelCapsule(model.displayName, null, {}) }) else null,
                    )
                }
            }
        }
        fun controls(label: String, ready: (Map<String, android.graphics.Rect>) -> Boolean) {
            val until = SystemClock.uptimeMillis() + 10_000L
            val seen = mutableMapOf<String, android.graphics.Rect>()
            fun visit(node: AccessibilityNodeInfo) {
                node.refresh()
                val rect = android.graphics.Rect().also(node::getBoundsInScreen)
                if (!rect.isEmpty) {
                    node.viewIdResourceName?.let { seen[it] = rect }
                    node.contentDescription?.let { seen[it.toString()] = rect }
                    node.text?.let { seen[it.toString()] = rect }
                }
                for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
            }
            while (SystemClock.uptimeMillis() < until) {
                seen.clear()
                instrumentation.uiAutomation.rootInActiveWindow?.let(::visit)
                if (ready(seen)) return
                SystemClock.sleep(50)
            }
            error("Missing controls in $label: $seen")
        }
        val bottom = listOf(
            R.string.photo, R.string.assistant_page_tab_prompt, R.string.upload_file,
            R.string.assistant_page_tab_extensions, R.string.more_options, R.string.chat_input_polish,
            R.string.asr_button_content_description, R.string.send,
        ).map { activity.getString(it) }
        controls("eight buttons") { items ->
            val icons = bottom.mapNotNull { items[it] }
            items.containsKey(activity.getString(R.string.assistant_page_quick_messages)) &&
                "chat_toolbar_search" in items && "chat_message_queue" in items && "chat_input" in items &&
                icons.size == 8 && icons.zipWithNext().all { (a, b) -> b.centerX() > a.centerX() } &&
                icons.maxOf { it.centerY() } - icons.minOf { it.centerY() } < 4
        }
        instrumentation.runOnMainSync { asr.state.value = ASRState(status = ASRStatus.Listening, isAvailable = true) }
        controls("active dictation") { activity.getString(R.string.asr_button_stop) in it && "chat_send_button" !in it }
        instrumentation.runOnMainSync {
            asr.state.value = ASRState(isAvailable = true)
            polishing = false
        }
        controls("polishing disabled") { "chat_polish_button" !in it && "chat_send_button" in it }
        instrumentation.runOnMainSync { polishing = true; cli = true }
        controls("CLI") { "cli_model_capsule" in it && "chat_polish_button" !in it && "chat_send_button" in it }
        instrumentation.runOnMainSync { other = true }
        controls("running companion with another draft") { items ->
            val stop = items["steward_stop_button"]
            val send = items["steward_send_button"]
            "steward_input_field" in items && stop != null && send != null && stop.right <= send.left
        }
        assertEquals("A draft", main.textContent.text.toString())
        assertEquals("A separate draft", companion.textContent.text.toString())
    }

    @Test fun switchingProvidersWaitsForAnExplicitDiscard() {
        val first = Screen.SettingProviderDetail("A")
        val second = Screen.SettingProviderDetail("B")
        stack += Screen.SettingProvider
        stack += first
        var text = "unsaved"
        mount {
            Text("Provider A")
            ConfirmDetailExit(dirty = { text.isNotEmpty() }, discard = { text = "" })
        }
        await("provider exit guard") { nav.tablet?.beforeDetailLeave != null }
        fun answer(label: Int) {
            instrumentation.runOnMainSync { nav.navigate(second) }
            await("provider change to be suspended") { nav.tablet?.leaving == true }
            activity.clickExitButton(label)
            await("provider change completed") { nav.tablet?.leaving == false }
        }
        answer(R.string.cancel)
        assertEquals(first, stack.last())
        assertEquals("unsaved", text)
        answer(R.string.workspace_editor_discard)
        assertEquals(second, stack.last())
        assertTrue(text.isEmpty())
        assertEquals(2, stack.size)
    }
}
