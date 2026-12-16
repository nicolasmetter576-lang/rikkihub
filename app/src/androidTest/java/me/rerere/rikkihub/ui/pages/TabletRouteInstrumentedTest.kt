package me.rerere.rikkihub.ui.pages

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.view.descendants
import android.view.accessibility.AccessibilityNodeInfo
import androidx.navigation3.runtime.NavKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.NodeFavoriteTarget
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.FavoriteRepository
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.MediaCreationRepository
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.character.CharacterService
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.history.BookBranchActions
import me.rerere.rikkihub.data.files.FileManagerRoot
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.common.prompt.PromptRegistry
import me.rerere.rikkihub.ui.context.MaterialPage
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.hooks.readStringPreference
import me.rerere.rikkihub.ui.hooks.writeStringPreference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class TabletRouteInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val koin = GlobalContext.get()
    private val settings = koin.get<SettingsStore>()
    private val conversations = koin.get<ConversationRepository>()
    private val favorites = koin.get<FavoriteRepository>()
    private val first = Assistant(name = "Aster test")
    private val second = Assistant(name = "Birch test", enableWebSearch = true)
    private val providerA = ProviderSetting.OpenAI(name = "Panel alpha", enabled = false, baseUrl = "https://alpha.invalid")
    private val providerB = ProviderSetting.OpenAI(name = "Panel beta", enabled = false, baseUrl = "https://beta.invalid")
    private val query = "docksweep" + Uuid.random().toString().take(6)
    private val story = Conversation(
        assistantId = first.id,
        title = "Ferry test",
        messageNodes = (0..29).map { index ->
            val text = when (index) {
                2 -> "$query upstream"
                25 -> "$query downstream"
                else -> "Chapter $index " + "The ferry crossed the bay. ".repeat(4)
            }
            MessageNode.of(UIMessage.assistant(text))
        },
    )
    private val other = Conversation(
        assistantId = first.id, title = "Harbor test",
        messageNodes = listOf(MessageNode.of(UIMessage.assistant("The northern harbor"))),
    )
    private val remote = Conversation(
        assistantId = second.id, title = "Other assistant test",
        messageNodes = listOf(MessageNode.of(UIMessage.assistant("$query offshore"))),
    )
    private val previousChat = context.readStringPreference("lastConversationId")
    private var previousAssistant: Uuid? = null
    private lateinit var activity: RouteActivity
    private lateinit var navigator: Navigator
    private lateinit var stack: List<NavKey>

    private fun waitFor(label: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 12_000L
        while (SystemClock.uptimeMillis() < end) {
            if (condition()) return
            SystemClock.sleep(65)
        }
        error("Timed out waiting for $label")
    }

    @Before fun launch() {
        assumeTrue(context.resources.configuration.screenWidthDp >= 840)
        runBlocking {
            previousAssistant = settings.settingsSnapshot().assistantId
            settings.update {
                it.copy(
                    assistantId = first.id,
                    assistants = listOf(first, second) + it.assistants,
                    providers = listOf(providerA, providerB) + it.providers,
                )
            }
            for (chat in listOf(story, other, remote)) conversations.insertConversation(chat)
            for (index in listOf(2, 25)) {
                val node = story.messageNodes[index]
                favorites.addNodeFavorite(NodeFavoriteTarget(
                    conversationId = story.id, conversationTitle = story.title, nodeId = node.id, node = node,
                ))
            }
        }
        context.startActivity(Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", story.id.toString())
        })
        val navField = RouteActivity::class.java.getDeclaredField("rootNavigator").apply { isAccessible = true }
        val stackField = RouteActivity::class.java.getDeclaredField("navStack").apply { isAccessible = true }
        waitFor("real RouteActivity and its restored chat") {
            var ready = false
            instrumentation.runOnMainSync {
                val current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<RouteActivity>().firstOrNull() ?: return@runOnMainSync
                activity = current
                navigator = navField.get(current) as? Navigator ?: return@runOnMainSync
                @Suppress("UNCHECKED_CAST")
                val active = stackField.get(current) as? List<NavKey> ?: return@runOnMainSync
                stack = active
                ready = navigator.tablet?.wide == true && navigator.tablet?.activeChatId == story.id &&
                    navigator.tablet?.leaving == false && navigator.assistantId == first.id.toString()
            }
            ready
        }
        node("chat input") { it.viewIdResourceName == "chat_input" }
    }

    @After fun restore() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        val previous = previousAssistant ?: return
        runBlocking {
            for (index in listOf(2, 25)) favorites.removeNodeFavorite(story.id, story.messageNodes[index].id)
            for (chat in listOf(story, other, remote)) conversations.deleteConversation(chat)
            settings.update {
                it.copy(
                    assistantId = previous,
                    assistants = it.assistants.filterNot { item -> item.id == first.id || item.id == second.id },
                    providers = it.providers.filterNot { item -> item.id == providerA.id || item.id == providerB.id },
                )
            }
        }
        context.writeStringPreference("lastConversationId", previousChat)
    }

    private fun find(root: AccessibilityNodeInfo, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        root.refresh()
        if (predicate(root) && !Rect().also(root::getBoundsInScreen).isEmpty) return root
        for (index in 0 until root.childCount) {
            root.getChild(index)?.let { find(it, predicate) }?.let { return it }
        }
        return null
    }

    private fun node(label: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        val automation = instrumentation.uiAutomation
        waitFor(label) {
            val root = automation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }
            result = root?.let { find(it, predicate) }
            if (result == null) {
                result = automation.windows.firstNotNullOfOrNull { window ->
                    window.root?.takeIf { it.packageName == context.packageName }?.let { find(it, predicate) }
                }
            }
            result != null
        }
        return result!!
    }

    private fun nodeText(value: String, left: Boolean? = null): AccessibilityNodeInfo {
        val directory = if (left == null) null else {
            val panel = node("active directory") { it.viewIdResourceName == "tablet_directory" }
            Rect().also(panel::getBoundsInScreen)
        }
        return node("text $value, left=$left, directory=$directory") { candidate ->
            if (candidate.text?.toString()?.contains(value) != true) return@node false
            val area = Rect().also(candidate::getBoundsInScreen)
            directory == null || directory.contains(area.centerX(), area.centerY()) == left
        }
    }

    private fun click(value: String, left: Boolean? = null) {
        var item = nodeText(value, left)
        while (!item.isClickable) item = checkNotNull(item.parent) { "No action for $value" }
        assertTrue("Click $value", item.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun setText(field: AccessibilityNodeInfo, text: String) {
        assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
    }

    private fun at(screen: Screen) {
        waitFor("destination $screen") {
            var active = false
            instrumentation.runOnMainSync {
                active = stack.lastOrNull() == screen && navigator.tablet?.leaving == false &&
                    (screen !is Screen.Chat || navigator.tablet?.session?.jump == null)
            }
            active
        }
    }

    private fun show(screen: Screen) {
        instrumentation.runOnMainSync { navigator.navigate(screen) }
    }

    @Test fun directoryChangesAskBeforeDiscardingManualSettings() {
        show(Screen.Setting)
        at(Screen.SettingPreferencesTheme)
        val initial = runBlocking { settings.settingsSnapshot() }
        fun checkDraft(screen: Screen, original: String, edited: String) {
            show(screen)
            at(screen)
            val field = node("manual field in $screen") { it.isEditable && it.text?.toString() == original }
            setText(field, edited)
            node("new value in $screen") { it.isEditable && it.text?.toString() == edited }
            click(activity.getString(R.string.setting_page_providers), left = true)
            activity.clickExitButton(R.string.cancel)
            at(screen)
            node("preserve draft in $screen") { it.isEditable && it.text?.toString() == edited }
            click(activity.getString(R.string.setting_page_providers), left = true)
            activity.clickExitButton(R.string.workspace_editor_discard)
            at(Screen.SettingProvider)
        }
        checkDraft(Screen.SettingCacheKeepAlive, initial.cacheKeepAliveConfig.intervalSeconds.toString(), "103429")
        checkDraft(Screen.SettingCCDisguise, initial.ccDisguiseConfig.systemPrompt, "Pending draft")
        val after = runBlocking { settings.settingsSnapshot() }
        assertEquals(initial.cacheKeepAliveConfig, after.cacheKeepAliveConfig)
        assertEquals(initial.ccDisguiseConfig.systemPrompt, after.ccDisguiseConfig.systemPrompt)
    }

    @Test fun providerAndAssistantDirectoriesKeepTheCorrectEditor() {
        show(Screen.Setting)
        at(Screen.SettingPreferencesTheme)
        node("settings directory") { it.viewIdResourceName == "tablet_directory" }
        click(activity.getString(R.string.setting_page_providers), left = true)
        at(Screen.SettingProvider)
        click(providerA.name)
        at(Screen.SettingProviderDetail(providerA.id.toString()))
        val name = node("editable provider name") { it.isEditable && it.text?.toString() == providerA.name }
        val draftLabel = "Uncommitted alpha"
        setText(name, draftLabel)
        node("updated provider field") { it.isEditable && it.text?.toString() == draftLabel }
        nodeText(draftLabel, left = false)
        click(providerB.name, left = true)
        activity.clickExitButton(R.string.cancel)
        at(Screen.SettingProviderDetail(providerA.id.toString()))
        node("pending provider name after cancellation") { it.isEditable && it.text?.toString() == draftLabel }
        click(providerB.name, left = true)
        activity.clickExitButton(R.string.workspace_editor_discard)
        at(Screen.SettingProviderDetail(providerB.id.toString()))
        node("beta profile") { it.isEditable && it.text?.toString() == providerB.name }
        assertEquals(providerA.name, runBlocking { settings.settingsSnapshot() }.providers.first { it.id == providerA.id }.name)
        show(Screen.Assistant)
        at(Screen.AssistantDetail(first.id.toString()))
        nodeText(first.name, left = false)
        click(second.name, left = true)
        at(Screen.AssistantDetail(second.id.toString()))
        nodeText(second.name, left = false)
        click(activity.getString(R.string.assistant_page_tab_basic), left = false)
        at(Screen.AssistantBasic(second.id.toString()))
        click(first.name, left = true)
        at(Screen.AssistantDetail(first.id.toString()))
        nodeText(first.name, left = false)
        assertEquals(first.id, runBlocking { settings.settingsSnapshot() }.assistantId)
    }

    @Test fun searchingTheSameConversationTwicePreservesQueryAndOriginalDraft() {
        setText(node("original input") { it.viewIdResourceName == "chat_input" }, "Unsent search draft")
        show(Screen.MessageSearch)
        at(Screen.MessageSearch)
        val field = node("message search") { it.isEditable && it.viewIdResourceName != "chat_input" }
        setText(field, query)
        click("upstream")
        at(Screen.Chat(story.id.toString()))
        nodeText("upstream", left = false)
        node("preserved query") { it.isEditable && it.text?.toString() == query }
        click("downstream", left = true)
        nodeText("downstream", left = false)
        node("preserved input") { it.viewIdResourceName == "chat_input" && it.text?.contains("Unsent search draft") == true }
        click(activity.getString(R.string.search_page_scope_all_assistants), left = true)
        click("offshore", left = true)
        at(Screen.Chat(remote.id.toString()))
        nodeText("offshore", left = false)
        waitFor("other assistant active") { settings.settingsFlow.value.assistantId == second.id }
        click("upstream", left = true)
        at(Screen.Chat(story.id.toString()))
        nodeText("upstream", left = false)
        waitFor("original assistant active") { settings.settingsFlow.value.assistantId == first.id }
        instrumentation.runOnMainSync { navigator.popBackStack() }
        at(Screen.MessageSearch)
        node("query after back") { it.isEditable && it.text?.toString() == query }
    }

    @Test fun historyAndFavoritesKeepTheirListsWhenTheDetailChanges() {
        show(Screen.History)
        at(Screen.History)
        click(other.title)
        at(Screen.Chat(other.id.toString()))
        nodeText("northern harbor", left = false)
        click(story.title, left = true)
        at(Screen.Chat(story.id.toString()))
        nodeText(story.title, left = false)
        instrumentation.runOnMainSync { navigator.closeDirectory() }
        waitFor("old chat restored") { navigator.tablet?.activeChatId == story.id }
        show(Screen.Favorite)
        at(Screen.Favorite)
        click("upstream")
        at(Screen.Chat(story.id.toString()))
        nodeText("upstream", left = false)
        click("downstream", left = true)
        nodeText("downstream", left = false)
        instrumentation.runOnMainSync { navigator.popBackStack() }
        at(Screen.Favorite)
        nodeText("upstream")
        nodeText("downstream")
    }

    @Test fun everyRegisteredDestinationOpensInAnIsolatedWideWindow() {
        assumeTrue(android.os.Build.HARDWARE in setOf("ranchu", "goldfish"))
        val person = first.id.toString()
        val repositories = koin.get<WorkspaceRepository>()
        val books = koin.get<BookStore>()
        val mediaSessions = koin.get<MediaCreationRepository>()
        val characters = koin.get<CharacterService>()
        val workspace = runBlocking { repositories.create("Harbour-${Uuid.random()}", mode = WorkspaceMode.BOOK) }
        val id = workspace.id
        val path = "ferry.md"
        val media = runBlocking { mediaSessions.newSession() }
        val character = runBlocking { characters.createBlank("River guide") }
        val provider = MediaGenerationProviderSetting.OpenAI(baseUrl = "https://test.invalid")
        val dice = Dice(name = "Ticket")
        val lore = Lorebook(name = "Ferry")
        try {
            val chapter = runBlocking {
                books.initialize(id)
                books.createChapter(id, path, "The boat departed.", null).entryByPath(path)!!.id
            }
            val branch = runBlocking { koin.get<BookBranchActions>().createFromCurrent(id, path, "Draft").id }
            val search = runBlocking {
                settings.update {
                    it.copy(lorebooks = it.lorebooks + lore, dice = it.dice + dice,
                        mediaGenerationProviders = it.mediaGenerationProviders + provider)
                }
                settings.settingsSnapshot().searchServices.first().id.toString()
            }
            val libraryPath = "${context.getString(R.string.file_manager_workspaces_folder)}/${workspace.name}/$path"
            val pages = listOf(
                Screen.Chat(story.id.toString()), Screen.Notes, Screen.ShareHandler("Across the river"),
                Screen.History, Screen.Favorite, Screen.Assistant, Screen.AssistantDetail(person),
                Screen.AssistantBasic(person), Screen.AssistantPrompt(person), Screen.AssistantMemory(person),
                Screen.MemoryFile("__global__"), Screen.GlobalMemory, Screen.AssistantRequest(person),
                Screen.AssistantMcp(person), Screen.AssistantLocalTool(person),
                Screen.AssistantGenericSubagent(person), Screen.AssistantInjections(person), Screen.Translator,
                Screen.Setting, Screen.Backup, Screen.ImageGen, Screen.MediaCreationSessions,
                Screen.MediaCreation(media.id.toString()), Screen.WebView("about:blank"), Screen.SettingTheme,
                Screen.SettingPreferencesTheme, Screen.SettingAssistiveBall, Screen.SettingRootPrivilege,
                Screen.SettingPreferencesNotification, Screen.SettingPreferencesGeneral,
                Screen.SettingPreferencesUI, Screen.SettingMessageDisplay, Screen.SettingPreferencesNetwork,
                Screen.SettingLanSync, Screen.SettingPreferencesWorkspace, Screen.SettingCCDisguise,
                Screen.SettingCacheKeepAlive, Screen.SettingTools, Screen.SettingSubagentPresets(),
                Screen.SettingToolDetail("get_time_info"), Screen.SettingProvider,
                Screen.SettingProviderDetail(providerA.id.toString()), Screen.SettingModels,
                Screen.SettingTranslate, Screen.SettingAbout, Screen.SettingTuiqiao, Screen.SettingBook,
                Screen.SettingZaizao, Screen.SettingQubagu, Screen.SettingPromptTemplates,
                Screen.SettingPromptTemplateEdit(PromptRegistry.ORIGINAL_EN), Screen.SettingPromptPolish,
                Screen.SettingMemoryDream, Screen.SettingCompression, Screen.SettingSearch,
                Screen.SettingSearchDetail(search), Screen.SettingSpeech, Screen.SettingMedia,
                Screen.SettingMediaProviderDetail(provider.id.toString()), Screen.SettingMcp, Screen.SettingCli,
                Screen.SettingFiles, Screen.FileManager(),
                Screen.FileManagerEditor(FileManagerRoot.Library, libraryPath), Screen.SettingWeb, Screen.Debug,
                Screen.Log, Screen.QuickMessages, Screen.Prompts(), Screen.Lorebook(lore.id.toString()),
                Screen.Dice(dice.id.toString()), Screen.Characters, Screen.Persona,
                Screen.CharacterDetail(character.id.toString()), Screen.SettingWorldInfo, Screen.SettingRegex,
                Screen.BoardLibrary(person), Screen.Skills, Screen.Workspaces, Screen.BookImport(id),
                Screen.BookOutline(id), Screen.ChapterOutline(id, chapter), Screen.BookHistory(id, path),
                Screen.BookBranchMerge(id, branch),
                Screen.BookTurnReview(id, story.id.toString(), story.messageNodes.first().currentMessage.id.toString()),
                Screen.BookTrash(id), Screen.BookReplace(id), Screen.WorkspaceDetail(id),
                Screen.WorkspaceTerminal(id), Screen.WorkspaceFileEditor(id, "FILES", path),
                Screen.WorkspaceReader(id, "FILES", path), Screen.WorkspaceDeviceDirectory(id),
                Screen.WorkspaceLanSync(id), Screen.SkillDetail("rikkihub-guide"), Screen.MessageSearch,
                Screen.Stats,
            )
            assertEquals(96, pages.map { it::class }.distinct().size)
            val problems = mutableListOf<String>()
            val directory = java.io.File(context.filesDir, "tablet-coverage").apply { mkdirs() }
            for (page in pages) {
                val name = page.javaClass.simpleName
                android.util.Log.i("TabletCoverage", "Opening $name")
                instrumentation.runOnMainSync { navigator.replace(page) }
                if (page is Screen.WebView) {
                    node("web navigation controls") { it.contentDescription?.toString() == "Forward" }
                }
                SystemClock.sleep(700)
                val root = instrumentation.uiAutomation.rootInActiveWindow
                val area = Rect()
                root?.getBoundsInScreen(area)
                val mounted = stack.lastOrNull() == page && !area.isEmpty &&
                    root?.packageName?.toString() == context.packageName && root.childCount > 0
                if (!mounted) problems += name
                val shot = instrumentation.uiAutomation.takeScreenshot()
                if (shot != null) {
                    java.io.File(directory, "$name.png").outputStream().use {
                        shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                    shot.recycle()
                }
                android.util.Log.i("TabletCoverage", "$name mounted=$mounted size=${area.width()}x${area.height()}")
            }
            assertTrue("Unreachable destinations: $problems", problems.isEmpty())
        } finally {
            instrumentation.runOnMainSync { navigator.replace(Screen.Chat(story.id.toString())) }
            runBlocking {
                characters.delete(character.id)
                repositories.delete(id)
                mediaSessions.deleteSession(media.id)
                settings.update { it.copy(
                    lorebooks = it.lorebooks.filterNot { book -> book.id == lore.id },
                    dice = it.dice.filterNot { item -> item.id == dice.id },
                    mediaGenerationProviders = it.mediaGenerationProviders.filterNot { item -> item.id == provider.id },
                ) }
            }
        }
    }

    @Test fun boardActionsStayWithTheRenderedRecipientAcrossRolesAndChats() {
        val repository = koin.get<BoardRepository>()
        val board = runBlocking {
            repository.createBoard("Tablet routing", BoardKind.PERSISTENT, settings = BoardSettings(allowSend = false))
        }
        fun js(expression: String): String? {
            val latch = CountDownLatch(1)
            var result: String? = null
            instrumentation.runOnMainSync {
                val web = (activity.window.decorView as ViewGroup).descendants.filterIsInstance<WebView>()
                    .singleOrNull { it.isShown && it.url?.endsWith("/assets/board/board.html") == true }
                if (web == null) latch.countDown() else web.evaluateJavascript(expression) {
                    result = it
                    latch.countDown()
                }
            }
            assertTrue("Timed out evaluating $expression", latch.await(4, TimeUnit.SECONDS))
            return result
        }
        val buttons = "document.querySelectorAll('.rk-btn')"
        val frame = "document.querySelector('iframe.rk-frame')"
        fun showBoard() {
            instrumentation.runOnMainSync { navigator.tablet!!.open(MaterialPage.Board) }
            waitFor("single live board with three actions") {
                js("document.body.classList.contains('mode-focus') && $buttons.length === 3 && !!$frame") == "true"
            }
        }
        fun switchRole() {
            val toggle = node("role toggle") { it.viewIdResourceName == "chat_input_collaboration" && it.isEnabled }
            assertTrue(toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun draft(tag: String, expected: String) {
            node("$tag has only $expected") { it.viewIdResourceName == tag && it.text?.toString() == expected }
        }
        try {
            runBlocking {
                val panel = BoardOp.PanelAdd(
                    id = "actions", title = "Actions", type = BoardPanelType.COMPONENT,
                    content = """{"type":"column","children":[
                        {"type":"button","label":"First","fill":"main-only"},
                        {"type":"button","label":"Second","fill":"companion-only"},
                        {"type":"button","label":"Third","fill":"second-chat"}
                    ]}""",
                    dock = null, index = null, pinned = false, collapsed = false, background = false, bare = true,
                )
                val free = panel.copy(
                    id = "sandbox", title = "Session", type = BoardPanelType.FREE, content = "<span>Session</span>",
                )
                repository.commit(board.id, null, null, null, BoardRevisionSource.USER, listOf(panel, free))
                repository.bindConversation(story.id.toString(), board.id)
                repository.bindConversation(remote.id.toString(), board.id)
            }
            showBoard()
            js("window.mainFrame = $frame; window.priorMain = $buttons[0]; window.priorMain.click()")
            draft("chat_input", "main-only")
            switchRole()
            node("companion input") { it.viewIdResourceName == "steward_input_field" }
            waitFor("retired main frame") {
                js("!!window.mainFrame && !!$frame && window.mainFrame !== $frame") == "true"
            }
            js("window.companionFrame = $frame; window.priorCompanion = $buttons[1];" +
                "window.priorCompanion.click()")
            draft("steward_input_field", "companion-only")
            js("window.priorMain.click()")
            instrumentation.waitForIdleSync()
            draft("steward_input_field", "companion-only")
            switchRole()
            waitFor("retired companion frame") {
                js("!!window.companionFrame && !!$frame && window.companionFrame !== $frame") == "true"
            }
            js("window.priorCompanion.click()")
            draft("chat_input", "main-only")

            val destination = Screen.Chat(remote.id.toString())
            instrumentation.runOnMainSync { navigator.clearAndNavigate(destination) }
            at(destination)
            waitFor("second assistant") {
                var current = false
                instrumentation.runOnMainSync {
                    current = navigator.tablet?.activeChatId == remote.id && navigator.assistantId == second.id.toString()
                }
                current
            }
            showBoard()
            js("$buttons[2].click()")
            draft("chat_input", "second-chat")
            runBlocking {
                for (chat in listOf(story, remote)) {
                    assertEquals(chat.messageNodes.size, conversations.getConversationById(chat.id)?.messageNodes?.size)
                }
            }
        } finally {
            runBlocking { repository.delete(board.id) }
        }
    }
}
