package me.rerere.rikkihub.ui.pages

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalTablet
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.context.TabletSession
import me.rerere.rikkihub.ui.context.TabletState
import me.rerere.rikkihub.ui.hooks.readStringPreference
import me.rerere.rikkihub.ui.hooks.writeStringPreference
import me.rerere.rikkihub.ui.pages.share.handler.ShareHandlerPage
import me.rerere.rikkihub.ui.pages.share.handler.ShareHandlerVM
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.utils.CrashHandler
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.base64Decode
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
class ShareHandlerInstrumentedTest {
    private companion object {
        private val MODE_READ_ONLY_DIR = "555".toInt(8)
        private val MODE_WRITABLE_DIR = "700".toInt(8)
        private const val WAIT_TIMEOUT_MS = 15_000L
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val context = instrumentation.targetContext
    private val koin = GlobalContext.get()
    private val settingsStore = koin.get<SettingsStore>()
    private val conversationRepository = koin.get<ConversationRepository>()
    private val chatService = koin.get<ChatService>()

    private var originalAssistantId: Uuid? = null
    private var originalLastConversationId: String? = null
    private val addedAssistantIds = mutableSetOf<Uuid>()
    private val conversationsToDelete = mutableListOf<Conversation>()
    private val draftChatIdsToClean = mutableSetOf<Uuid>()
    private val filesToDelete = mutableListOf<File>()
    private val dirsToClean = mutableListOf<File>()
    private val scopesToCancel = mutableListOf<CoroutineScope>()

    private class ConcurrentDeleteDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        @Volatile
        var deleteAssistantOnNextWrite: Uuid? = null

        override val data: Flow<Preferences> = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val targetDelete = deleteAssistantOnNextWrite
            if (targetDelete != null) {
                deleteAssistantOnNextWrite = null
                delegate.updateData { prefs ->
                    val raw = prefs[SettingsStore.ASSISTANTS] ?: return@updateData prefs
                    val updated = JsonInstant
                        .decodeFromString(ListSerializer(Assistant.serializer()), raw)
                        .filterNot { it.id == targetDelete }
                    prefs.toMutablePreferences().apply {
                        this[SettingsStore.ASSISTANTS] =
                            JsonInstant.encodeToString(ListSerializer(Assistant.serializer()), updated)
                    }
                }
            }
            return delegate.updateData(transform)
        }
    }

    private data class IsolatedStoreEnv(
        val store: SettingsStore,
        val datastoreDir: File,
        val interceptor: ConcurrentDeleteDataStore,
    )

    @Before
    fun setUp() {
        val datastoreDir = context.preferencesDataStoreFile("settings").parentFile
        if (datastoreDir != null && datastoreDir.exists()) {
            Os.chmod(datastoreDir.path, MODE_WRITABLE_DIR)
        }
        CrashHandler.clearCrashed(context)
        runCatching { automation.executeShellCommand("cmd statusbar collapse").close() }
        finishAllRouteActivities()
        originalLastConversationId = context.readStringPreference("lastConversationId")
        originalAssistantId = runBlocking { settingsStore.settingsSnapshot().assistantId }
    }

    @After
    fun tearDown() {
        val datastoreDir = context.preferencesDataStoreFile("settings").parentFile
        if (datastoreDir != null && datastoreDir.exists()) {
            runCatching { Os.chmod(datastoreDir.path, MODE_WRITABLE_DIR) }
        }
        runCatching { finishAllRouteActivities() }
        scopesToCancel.forEach { runCatching { it.cancel() } }
        scopesToCancel.clear()
        runBlocking {
            for (chat in conversationsToDelete) {
                runCatching { conversationRepository.deleteConversation(chat) }
            }
            conversationsToDelete.clear()
            if (addedAssistantIds.isNotEmpty() || originalAssistantId != null) {
                runCatching {
                    settingsStore.update { current ->
                        val remaining = current.assistants.filterNot { it.id in addedAssistantIds }
                        val restoredId = originalAssistantId
                            ?.takeIf { id -> remaining.any { it.id == id } }
                            ?: remaining.firstOrNull()?.id
                            ?: current.assistantId
                        current.copy(
                            assistantId = restoredId,
                            assistants = remaining,
                        )
                    }
                }
                addedAssistantIds.clear()
            }
        }
        val draftsRoot = context.noBackupFilesDir.resolve("chat-drafts")
        draftChatIdsToClean.forEach { chatId ->
            runCatching { draftsRoot.resolve(chatId.toString()).deleteRecursively() }
        }
        draftChatIdsToClean.clear()
        filesToDelete.forEach { file -> runCatching { file.delete() } }
        filesToDelete.clear()
        dirsToClean.forEach { dir ->
            runCatching {
                dir.walkBottomUp().forEach { entry ->
                    if (entry.isDirectory) runCatching { Os.chmod(entry.path, MODE_WRITABLE_DIR) }
                }
                dir.deleteRecursively()
            }
        }
        dirsToClean.clear()
        context.writeStringPreference("lastConversationId", originalLastConversationId)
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

    private fun await(label: String, timeoutMs: Long = WAIT_TIMEOUT_MS, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    private fun roots(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        automation.rootInActiveWindow
            ?.takeIf { it.packageName == context.packageName }
            ?.let(result::add)
        if (result.isEmpty()) {
            automation.windows.forEach { window ->
                window.root
                    ?.takeIf { it.packageName == context.packageName }
                    ?.let(result::add)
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

    private fun findNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            if (predicate(node) && !rectOf(node).isEmpty) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(::visit)?.let { return it }
            }
            return null
        }
        return roots().firstNotNullOfOrNull(::visit)
    }

    private fun findAnyNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            if (predicate(node)) return node
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(::visit)?.let { return it }
            }
            return null
        }
        return roots().firstNotNullOfOrNull(::visit)
    }

    private fun findText(exact: String): AccessibilityNodeInfo? =
        findNode { it.text?.toString() == exact }

    private fun findContentDescription(description: String): AccessibilityNodeInfo? =
        findNode { it.contentDescription?.toString() == description }

    private fun findClickable(
        exact: String? = null,
        contains: String? = null,
        requireEnabled: Boolean = true,
    ): AccessibilityNodeInfo? {
        fun matches(node: AccessibilityNodeInfo): Boolean {
            if (!node.isClickable || (requireEnabled && !node.isEnabled)) return false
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
        return roots().firstNotNullOfOrNull(::visit)
    }

    private fun clickClickable(label: String, exact: String? = null, contains: String? = null) {
        await("clickable $label") {
            findClickable(exact = exact, contains = contains)
                ?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String) {
        assertTrue(
            "Failed to set text on node",
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                },
            ),
        )
    }

    private fun routeNavigator(activity: RouteActivity): Navigator? = onMain {
        val stackField = RouteActivity::class.java.getDeclaredField("navStack").apply { isAccessible = true }
        if (stackField.get(activity) == null) return@onMain null
        val navField = RouteActivity::class.java.getDeclaredField("rootNavigator").apply { isAccessible = true }
        runCatching { navField.get(activity) as? Navigator }.getOrNull()
    }

    @Suppress("UNCHECKED_CAST")
    private fun routeNavStack(activity: RouteActivity): List<NavKey>? = onMain {
        val stackField = RouteActivity::class.java.getDeclaredField("navStack").apply { isAccessible = true }
        (stackField.get(activity) as? List<NavKey>)?.toList()
    }

    private fun registerGlobalAssistants(
        assistants: List<Assistant>,
        activeId: Uuid,
    ) = runBlocking {
        addedAssistantIds += assistants.map(Assistant::id)
        settingsStore.update { current ->
            val filtered = current.assistants.filterNot { it.id in addedAssistantIds }
            current.copy(
                assistantId = activeId,
                assistants = assistants + filtered,
            )
        }
        settingsStore.settingsFlow.first { s ->
            !s.init && s.assistantId == activeId && assistants.all { a -> s.assistants.any { it.id == a.id } }
        }
    }

    private fun createIsolatedStore(
        assistants: List<Assistant>,
        activeId: Uuid,
    ): IsolatedStoreEnv {
        val root = File(context.cacheDir, "share_handler_isolated_${Uuid.random()}").apply { mkdirs() }
        dirsToClean += root
        val datastoreDir = File(root, "datastore").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scopesToCancel += scope
        val realDataStore = PreferenceDataStoreFactory.create(scope = scope) {
            File(datastoreDir, "settings.preferences_pb")
        }
        val interceptor = ConcurrentDeleteDataStore(realDataStore)
        val runtime = MutationRuntime(File(root, "mutation"), File(root, "restore.marker"))
        val store = SettingsStore.forTesting(interceptor, runtime, scope)
        runBlocking {
            store.update { current ->
                current.copy(
                    assistantId = activeId,
                    assistants = assistants,
                )
            }
            val expectedIds = assistants.map(Assistant::id)
            store.settingsFlow.first { s ->
                !s.init && s.assistantId == activeId && s.assistants.map(Assistant::id) == expectedIds
            }
        }
        return IsolatedStoreEnv(store, datastoreDir, interceptor)
    }

    private fun createTestPngFile(name: String): Pair<File, Uri> {
        val file = File(context.cacheDir, name)
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(32, 128, 224))
        file.outputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
        filesToDelete += file
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return file to uri
    }

    private fun createCorruptImageFile(name: String): Pair<File, Uri> {
        val file = File(context.cacheDir, name)
        file.writeBytes("not-a-valid-png-image-payload".toByteArray())
        filesToDelete += file
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return file to uri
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

    private fun mountIsolatedSharePage(
        content: @Composable (RouteActivity) -> Unit,
    ): RouteActivity {
        val scenario = ActivityScenario.launch<RouteActivity>(Intent(context, RouteActivity::class.java))
        lateinit var activity: RouteActivity
        scenario.onActivity { act ->
            activity = act
            act.setContent { content(act) }
        }
        val title = activity.getString(R.string.share_handler_page_title)
        await("isolated ShareHandlerPage mounted") {
            val current = activeRouteActivity()
            if (current != null && current !== activity) {
                activity = current
                instrumentation.runOnMainSync { current.setContent { content(current) } }
            }
            findText(title) != null
        }
        return activity
    }

    // I1: 标题、当前助手标识与图文预填不自动发送
    @Test
    fun shareActionShowsTitleCurrentAssistantAndPrefillsTextAndImageWithoutSending() {
        val assistantA = Assistant(name = "ShareAlpha-I1")
        val assistantB = Assistant(name = "ShareBeta-I1")
        registerGlobalAssistants(listOf(assistantA, assistantB), activeId = assistantA.id)

        val shareText = "Shared text payload for I1"
        val (imageFile, imageUri) = createTestPngFile("share_i1_${Uuid.random().toString().take(6)}.png")

        val activity = launchRealRouteActivity(
            Intent(Intent.ACTION_SEND).apply {
                setClass(context, RouteActivity::class.java)
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
                putExtra(Intent.EXTRA_STREAM, imageUri)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            },
        )

        val pageTitle = activity.getString(R.string.share_handler_page_title)
        val currentLabel = activity.getString(R.string.assistant_page_current_assistant)
        val previewCd = activity.getString(R.string.share_handler_image_preview_cd)

        await("ShareHandlerPage title and rows") {
            findText(pageTitle) != null &&
                findText(shareText) != null &&
                findContentDescription(previewCd) != null &&
                findClickable(contains = assistantA.name) != null &&
                findClickable(contains = assistantB.name) != null
        }

        val rowA = requireNotNull(findClickable(contains = assistantA.name))
        val rowB = requireNotNull(findClickable(contains = assistantB.name))
        assertTrue(
            "Current assistant row must show current assistant badge",
            subtreeText(rowA).contains(currentLabel),
        )
        assertFalse(
            "Non-current assistant row must not show current assistant badge",
            subtreeText(rowB).contains(currentLabel),
        )

        clickClickable(assistantB.name, contains = assistantB.name)

        await("prefilled chat input text") {
            findNode {
                it.viewIdResourceName == "chat_input" && it.text?.toString()?.contains(shareText) == true
            } != null
        }
        await("prefilled image attachment chip") {
            findNode { it.text?.toString()?.contains(imageFile.name) == true } != null
        }

        assertEquals(assistantB.id, runBlocking { settingsStore.settingsSnapshot().assistantId })

        val chatScreen = routeNavStack(activity)?.lastOrNull() as? Screen.Chat
        assertNotNull("Expected Screen.Chat after selecting assistant", chatScreen)
        assertEquals(1, chatScreen!!.files.size)
        val chatId = Uuid.parse(chatScreen.id)
        draftChatIdsToClean += chatId

        assertEquals(0, chatService.getConversationFlow(chatId).value.messageNodes.size)
        val stored = runBlocking { conversationRepository.getConversationById(chatId) }
        assertEquals(0, stored?.messageNodes?.size ?: 0)
        assertNull(runBlocking { chatService.getGenerationJobStateFlow(chatId).first() })
    }

    // I2: 甲的未发送草稿完整保留
    @Test
    fun sharingToAnotherAssistantPreservesPreviousAssistantUnsentDraft() {
        val assistantA = Assistant(name = "ShareAlpha-I2")
        val assistantB = Assistant(name = "ShareBeta-I2")
        registerGlobalAssistants(listOf(assistantA, assistantB), activeId = assistantA.id)

        val alphaMarker = "Alpha original message I2"
        val chatA = Conversation(
            assistantId = assistantA.id,
            title = "Alpha Draft Conversation",
            messageNodes = listOf(MessageNode.of(UIMessage.assistant(alphaMarker))),
        )
        val persistedChatA = runBlocking {
            conversationRepository.insertConversation(chatA)
            conversationsToDelete += chatA
            requireNotNull(conversationRepository.getConversationById(chatA.id))
        }

        val activity = launchRealRouteActivity(
            Intent(context, RouteActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra("conversationId", persistedChatA.id.toString())
            },
        )

        await("Alpha conversation loaded") {
            findNode { it.text?.toString()?.contains(alphaMarker) == true } != null &&
                findNode { it.viewIdResourceName == "chat_input" } != null
        }

        val alphaDraft = "Unsent draft owned by Alpha I2"
        setNodeText(requireNotNull(findNode { it.viewIdResourceName == "chat_input" }), alphaDraft)
        await("Alpha draft typed") {
            findNode { it.viewIdResourceName == "chat_input" && it.text?.toString() == alphaDraft } != null
        }

        val draftFile = context.noBackupFilesDir
            .resolve("chat-drafts/${persistedChatA.id}/${persistedChatA.assistantId}.${persistedChatA.generation}.json")
        await("Alpha draft persisted to disk") {
            draftFile.isFile && runCatching { draftFile.readText().contains(alphaDraft) }.getOrDefault(false)
        }

        val shareText = "Incoming share for Beta I2"
        context.startActivity(
            Intent(Intent.ACTION_SEND).apply {
                setClass(context, RouteActivity::class.java)
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
        )

        val pageTitle = activity.getString(R.string.share_handler_page_title)
        await("ShareHandlerPage opened over Alpha chat") {
            findText(pageTitle) != null && findClickable(contains = assistantB.name) != null
        }

        clickClickable(assistantB.name, contains = assistantB.name)

        await("Beta new chat prefilled with share text") {
            findNode {
                it.viewIdResourceName == "chat_input" && it.text?.toString()?.contains(shareText) == true
            } != null
        }
        (routeNavStack(activity)?.lastOrNull() as? Screen.Chat)?.id?.let(Uuid::parseOrNull)?.let {
            draftChatIdsToClean += it
        }
        assertEquals(assistantB.id, runBlocking { settingsStore.settingsSnapshot().assistantId })
        assertTrue(
            "Alpha draft file must remain intact on disk after switching to Beta",
            draftFile.isFile && draftFile.readText().contains(alphaDraft),
        )

        val navigator = requireNotNull(routeNavigator(activity)) { "Missing RouteActivity navigator" }
        instrumentation.runOnMainSync {
            navigator.clearAndNavigate(Screen.Chat(persistedChatA.id.toString()))
        }

        await("Alpha conversation restored with intact unsent draft") {
            findNode { it.text?.toString()?.contains(alphaMarker) == true } != null &&
                findNode { it.viewIdResourceName == "chat_input" && it.text?.toString() == alphaDraft } != null
        }
    }

    // I3: 串行外部删除实时移除
    @Test
    fun externallyDeletedAssistantDisappearsImmediatelyAndOtherCanStillOpen() {
        val assistantA = Assistant(name = "ShareAlpha-I3")
        val assistantB = Assistant(name = "ShareBeta-I3")
        registerGlobalAssistants(listOf(assistantA, assistantB), activeId = assistantA.id)

        val shareText = "Shared text for external deletion I3"
        val activity = launchRealRouteActivity(
            Intent(Intent.ACTION_SEND).apply {
                setClass(context, RouteActivity::class.java)
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )

        val pageTitle = activity.getString(R.string.share_handler_page_title)
        await("both assistants visible") {
            findText(pageTitle) != null &&
                findClickable(contains = assistantA.name) != null &&
                findClickable(contains = assistantB.name) != null
        }

        runBlocking {
            settingsStore.update { current ->
                current.copy(assistants = current.assistants.filterNot { it.id == assistantB.id })
            }
        }

        await("deleted assistant removed in real time") {
            findClickable(contains = assistantB.name) == null &&
                findNode { it.text?.toString()?.contains(assistantB.name) == true } == null &&
                findClickable(contains = assistantA.name) != null
        }
        assertFalse(CrashHandler.hasCrashed(context))
        assertNotNull(findText(shareText))

        clickClickable(assistantA.name, contains = assistantA.name)

        await("chat opened for remaining assistant") {
            findNode {
                it.viewIdResourceName == "chat_input" && it.text?.toString()?.contains(shareText) == true
            } != null
        }
        (routeNavStack(activity)?.lastOrNull() as? Screen.Chat)?.id?.let(Uuid::parseOrNull)?.let {
            draftChatIdsToClean += it
        }
        assertEquals(assistantA.id, runBlocking { settingsStore.settingsSnapshot().assistantId })
        assertFalse(CrashHandler.hasCrashed(context))
    }

    // I3b-①: 并发删除竞态（多助手）
    @Test
    fun concurrentDeleteWithRemainingAssistantsShowsNonRetryableBannerAndAllowsFallback() {
        val assistantA = Assistant(name = "ShareAlpha-I3b1")
        val assistantB = Assistant(name = "ShareBeta-I3b1")
        val env = createIsolatedStore(listOf(assistantA, assistantB), activeId = assistantA.id)

        val shareText = "Concurrent delete multi-assistant payload"
        val vm = ShareHandlerVM(shareText, env.store)
        lateinit var backStack: MutableList<NavKey>

        val activity = mountIsolatedSharePage {
            val stack = remember { mutableStateListOf<NavKey>(Screen.ShareHandler(shareText, null)) }
            backStack = stack
            val navigator = remember(stack) { Navigator(stack) }
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalSettings provides Settings(),
                ) {
                    Box(Modifier.safeDrawingPadding().fillMaxSize()) {
                        ShareHandlerPage(text = shareText, image = null, vm = vm)
                    }
                }
            }
        }

        await("both isolated assistants visible") {
            findText(shareText) != null &&
                findClickable(contains = assistantA.name) != null &&
                findClickable(contains = assistantB.name) != null
        }

        env.interceptor.deleteAssistantOnNextWrite = assistantB.id
        clickClickable(assistantB.name, contains = assistantB.name)

        val pageTitle = activity.getString(R.string.share_handler_page_title)
        val deletedMessage = activity.getString(R.string.share_handler_error_deleted, assistantB.name)
        val retryLabel = activity.getString(R.string.share_handler_retry)

        await("deleted error banner without retry") {
            findText(deletedMessage) != null && findClickable(contains = assistantB.name) == null
        }
        assertFalse(CrashHandler.hasCrashed(context))
        assertNotNull("Share text must remain visible", findText(shareText))
        assertNull("Deleted assistant error must not offer Retry", findClickable(exact = retryLabel))
        assertNull("Deleted assistant error must not render Retry text", findText(retryLabel))

        val titleBounds = rectOf(requireNotNull(findText(pageTitle)))
        val bannerBounds = rectOf(requireNotNull(findText(deletedMessage)))
        val previewBounds = rectOf(requireNotNull(findText(shareText)))
        assertTrue("Error banner must appear below top bar", bannerBounds.top >= titleBounds.bottom)
        assertTrue("Error banner must appear above preview card", bannerBounds.bottom <= previewBounds.top)

        clickClickable(assistantA.name, contains = assistantA.name)

        await("fallback assistant clears error and navigates to chat") {
            vm.uiState.value.failure == null && onMain { backStack.lastOrNull() is Screen.Chat }
        }
        assertEquals(assistantA.id, runBlocking { env.store.settingsSnapshot().assistantId })
        val destination = onMain { backStack.last() as Screen.Chat }
        assertEquals(shareText, destination.text?.base64Decode())
    }

    // I3b-②: 并发删除竞态（唯一可用助手无矛盾空态）
    @Test
    fun concurrentDeleteOfSoleVisibleAssistantShowsUnifiedEmptyCardWithoutContradictoryBanner() {
        val disabled = Assistant(name = "HiddenDisabled-I3b2", enabled = false)
        val soleVisible = Assistant(name = "SoleVisible-I3b2", enabled = true)
        val env = createIsolatedStore(listOf(disabled, soleVisible), activeId = soleVisible.id)

        val shareText = "Concurrent delete sole assistant payload"
        val vm = ShareHandlerVM(shareText, env.store)
        lateinit var backStack: MutableList<NavKey>

        val activity = mountIsolatedSharePage {
            val stack = remember { mutableStateListOf<NavKey>(Screen.ShareHandler(shareText, null)) }
            backStack = stack
            val navigator = remember(stack) { Navigator(stack) }
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalSettings provides Settings(),
                ) {
                    Box(Modifier.safeDrawingPadding().fillMaxSize()) {
                        ShareHandlerPage(text = shareText, image = null, vm = vm)
                    }
                }
            }
        }

        await("sole visible assistant rendered") {
            findText(shareText) != null && findClickable(contains = soleVisible.name) != null
        }

        env.interceptor.deleteAssistantOnNextWrite = soleVisible.id
        clickClickable(soleVisible.name, contains = soleVisible.name)

        val contradictoryBanner = activity.getString(R.string.share_handler_error_deleted, soleVisible.name)
        val emptyAfterDeleted = activity.getString(R.string.share_handler_empty_after_deleted, soleVisible.name)
        val settingsButton = activity.getString(R.string.assistant_page_title)

        await("unified empty-after-deleted card shown") {
            findText(emptyAfterDeleted) != null && findClickable(exact = settingsButton) != null
        }
        assertFalse(CrashHandler.hasCrashed(context))
        assertNotNull("Share text must remain visible", findText(shareText))
        assertNull(
            "Top banner asking to choose another assistant must not render when empty",
            findText(contradictoryBanner),
        )

        clickClickable(settingsButton, exact = settingsButton)

        await("assistant settings navigation clears failure") {
            vm.uiState.value.failure == null && onMain { backStack.lastOrNull() == Screen.Assistant }
        }
    }

    // I4: 手机存储写入失败防崩与重试恢复
    @Test
    fun storageWriteFailureOnPhoneStaysWithoutCrashAndRecoversOnRetry() {
        val assistantA = Assistant(name = "ShareAlpha-I4")
        val assistantB = Assistant(name = "ShareBeta-I4")
        registerGlobalAssistants(listOf(assistantA, assistantB), activeId = assistantA.id)

        val shareText = "Storage failure recovery payload I4"
        val activity = launchRealRouteActivity(
            Intent(Intent.ACTION_SEND).apply {
                setClass(context, RouteActivity::class.java)
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )

        val pageTitle = activity.getString(R.string.share_handler_page_title)
        await("ShareHandlerPage ready for storage failure test") {
            findText(pageTitle) != null &&
                findText(shareText) != null &&
                findClickable(contains = assistantB.name) != null
        }

        val datastoreDir = checkNotNull(context.preferencesDataStoreFile("settings").parentFile) {
            "Expected settings datastore directory"
        }
        try {
            Os.chmod(datastoreDir.path, MODE_READ_ONLY_DIR)
            clickClickable(assistantB.name, contains = assistantB.name)

            val failedTitle = activity.getString(R.string.share_handler_switch_failed, assistantB.name)
            val storageReason = activity.getString(R.string.share_handler_error_storage)
            val retryLabel = activity.getString(R.string.share_handler_retry)

            await("storage write error banner shown") {
                findText(failedTitle) != null &&
                    findText(storageReason) != null &&
                    findClickable(exact = retryLabel) != null
            }

            assertFalse("Storage failure must not trigger CrashHandler", CrashHandler.hasCrashed(context))
            assertNotNull("Share preview must remain on screen", findText(shareText))
            assertEquals(assistantA.id, settingsStore.settingsFlow.value.assistantId)

            val titleBounds = rectOf(requireNotNull(findText(pageTitle)))
            val errorBounds = rectOf(requireNotNull(findText(failedTitle)))
            val previewBounds = rectOf(requireNotNull(findText(shareText)))
            assertTrue("Error banner must be directly below top bar", errorBounds.top >= titleBounds.bottom)
            assertTrue("Error banner must be above preview card", errorBounds.bottom <= previewBounds.top)

            Os.chmod(datastoreDir.path, MODE_WRITABLE_DIR)
            clickClickable(retryLabel, exact = retryLabel)

            await("retry enters new chat with prefilled text") {
                findNode {
                    it.viewIdResourceName == "chat_input" && it.text?.toString()?.contains(shareText) == true
                } != null
            }
            (routeNavStack(activity)?.lastOrNull() as? Screen.Chat)?.id?.let(Uuid::parseOrNull)?.let {
                draftChatIdsToClean += it
            }
            assertEquals(assistantB.id, runBlocking { settingsStore.settingsSnapshot().assistantId })
            assertFalse(CrashHandler.hasCrashed(context))
        } finally {
            Os.chmod(datastoreDir.path, MODE_WRITABLE_DIR)
        }
    }

    // I5: 平板模式 tablet.leave 失败恢复
    @Test
    fun tabletLeaveRecoversFromStorageFailureAndCompletesSwitchOnRetry() {
        val assistantA = Assistant(name = "ShareAlpha-I5")
        val assistantB = Assistant(name = "ShareBeta-I5")
        val env = createIsolatedStore(listOf(assistantA, assistantB), activeId = assistantA.id)

        val shareText = "Tablet leave failure recovery payload I5"
        val vm = ShareHandlerVM(shareText, env.store)
        lateinit var backStack: MutableList<NavKey>
        lateinit var tabletState: TabletState
        var leaveInvocations = 0

        val activity = mountIsolatedSharePage {
            val stack = remember { mutableStateListOf<NavKey>(Screen.ShareHandler(shareText, null)) }
            backStack = stack
            val session: TabletSession = viewModel()
            val layoutScope = rememberCoroutineScope()
            val tablet = remember(stack) {
                TabletState(session, stack, layoutScope).apply {
                    enabled = true
                    beforeDetailLeave = {
                        leaveInvocations += 1
                        true
                    }
                }
            }
            tabletState = tablet
            val navigator = remember(stack) { Navigator(stack).also { it.tablet = tablet } }
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalTablet provides tablet,
                    LocalSettings provides Settings(),
                ) {
                    Box(Modifier.safeDrawingPadding().fillMaxSize()) {
                        ShareHandlerPage(text = shareText, image = null, vm = vm)
                    }
                }
            }
        }

        val pageTitle = activity.getString(R.string.share_handler_page_title)
        await("tablet ShareHandlerPage ready") {
            findText(pageTitle) != null &&
                findText(shareText) != null &&
                findClickable(contains = assistantB.name) != null
        }

        try {
            Os.chmod(env.datastoreDir.path, MODE_READ_ONLY_DIR)
            clickClickable(assistantB.name, contains = assistantB.name)

            val failedTitle = activity.getString(R.string.share_handler_switch_failed, assistantB.name)
            val storageReason = activity.getString(R.string.share_handler_error_storage)
            val retryLabel = activity.getString(R.string.share_handler_retry)

            await("tablet error banner and leaving reset") {
                findText(failedTitle) != null &&
                    findText(storageReason) != null &&
                    findClickable(exact = retryLabel) != null &&
                    onMain { !tabletState.leaving }
            }

            assertFalse(CrashHandler.hasCrashed(context))
            assertEquals(1, leaveInvocations)
            assertFalse(onMain { tabletState.leaving })
            assertEquals(
                Screen.ShareHandler(shareText, null),
                onMain { backStack.lastOrNull() },
            )
            assertEquals(assistantA.id, env.store.settingsFlow.value.assistantId)

            val titleBounds = rectOf(requireNotNull(findText(pageTitle)))
            val errorBounds = rectOf(requireNotNull(findText(failedTitle)))
            val previewBounds = rectOf(requireNotNull(findText(shareText)))
            assertTrue("Error banner must appear below top bar", errorBounds.top >= titleBounds.bottom)
            assertTrue("Error banner must appear above preview card", errorBounds.bottom <= previewBounds.top)

            Os.chmod(env.datastoreDir.path, MODE_WRITABLE_DIR)
            clickClickable(retryLabel, exact = retryLabel)

            await("tablet retry completes switch") {
                onMain { backStack.lastOrNull() is Screen.Chat && !tabletState.leaving }
            }
            assertEquals(2, leaveInvocations)
            assertEquals(assistantB.id, runBlocking { env.store.settingsSnapshot().assistantId })
            val destination = onMain { backStack.last() as Screen.Chat }
            assertEquals(shareText, destination.text?.base64Decode())
            assertFalse(CrashHandler.hasCrashed(context))
        } finally {
            Os.chmod(env.datastoreDir.path, MODE_WRITABLE_DIR)
        }
    }

    // I6-1: 0 可用助手常规空态点「助手设置」导航到 Screen.Assistant
    @Test
    fun emptyAssistantsStateNavigatesToAssistantSettings() {
        val disabled = Assistant(name = "DisabledOnly-I6", enabled = false)
        val env = createIsolatedStore(listOf(disabled), activeId = Uuid.random())
        val shareText = "Empty assistants payload I6"
        val vm = ShareHandlerVM(shareText, env.store)
        lateinit var backStack: MutableList<NavKey>

        val activity = mountIsolatedSharePage {
            val stack = remember { mutableStateListOf<NavKey>(Screen.ShareHandler(shareText, null)) }
            backStack = stack
            val navigator = remember(stack) { Navigator(stack) }
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalSettings provides Settings(),
                ) {
                    Box(Modifier.safeDrawingPadding().fillMaxWidth().height(340.dp)) {
                        ShareHandlerPage(text = shareText, image = null, vm = vm)
                    }
                }
            }
        }

        val emptyMessage = activity.getString(R.string.share_handler_empty_assistants)
        val settingsLabel = activity.getString(R.string.assistant_page_title)
        await("empty state card visible") {
            findText(emptyMessage) != null && findClickable(exact = settingsLabel) != null
        }

        clickClickable(settingsLabel, exact = settingsLabel)

        await("navigated to Screen.Assistant") {
            onMain { backStack.lastOrNull() == Screen.Assistant }
        }
    }

    // I6-2: 纯图无文本时不渲染空文本节点
    @Test
    fun imageOnlyShareRendersPreviewWithoutEmptyTextNode() {
        val assistantA = Assistant(name = "ShareAlpha-I6img")
        val env = createIsolatedStore(listOf(assistantA), activeId = assistantA.id)
        val (_, imageUri) = createTestPngFile("share_i6_only_${Uuid.random().toString().take(6)}.png")
        val vm = ShareHandlerVM("", env.store)

        val activity = mountIsolatedSharePage {
            val stack = remember { mutableStateListOf<NavKey>(Screen.ShareHandler("", imageUri.toString())) }
            val navigator = remember(stack) { Navigator(stack) }
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalSettings provides Settings(),
                ) {
                    Box(Modifier.safeDrawingPadding().fillMaxWidth().height(340.dp)) {
                        ShareHandlerPage(text = "", image = imageUri.toString(), vm = vm)
                    }
                }
            }
        }

        val pageTitle = activity.getString(R.string.share_handler_page_title)
        val previewCd = activity.getString(R.string.share_handler_image_preview_cd)
        val failedNotice = activity.getString(R.string.share_handler_image_preview_failed)

        await("image-only preview rendered") {
            findContentDescription(previewCd) != null && findClickable(contains = assistantA.name) != null
        }
        assertNull("Valid image preview must not fail", findText(failedNotice))
        assertNull(
            "Image-only share must not render any empty text node",
            findAnyNode { it.text != null && it.text.toString().isBlank() },
        )

        val titleBounds = rectOf(requireNotNull(findText(pageTitle)))
        val firstAssistantBounds = rectOf(requireNotNull(findClickable(contains = assistantA.name)))
        assertNull(
            "No text node should appear inside the image-only preview region",
            findNode { node ->
                val text = node.text?.toString()
                !text.isNullOrEmpty() &&
                    text != pageTitle &&
                    rectOf(node).let { r -> r.top >= titleBounds.bottom && r.bottom <= firstAssistantBounds.top }
            },
        )
    }

    // I6-3: 矮屏图文下首屏首个助手立即可见并可点击
    @Test
    fun compactHeightTextAndImageKeepsFirstAssistantVisibleAndClickable() {
        val assistantA = Assistant(name = "ShareAlpha-I6compact")
        val assistantB = Assistant(name = "ShareBeta-I6compact")
        val env = createIsolatedStore(listOf(assistantA, assistantB), activeId = assistantA.id)
        val (_, imageUri) = createTestPngFile("share_i6_compact_${Uuid.random().toString().take(6)}.png")
        val shareText = "Compact height shared caption with thumbnail preview"
        val vm = ShareHandlerVM(shareText, env.store)
        lateinit var backStack: MutableList<NavKey>

        val activity = mountIsolatedSharePage {
            val stack = remember { mutableStateListOf<NavKey>(Screen.ShareHandler(shareText, imageUri.toString())) }
            backStack = stack
            val navigator = remember(stack) { Navigator(stack) }
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalSettings provides Settings(),
                ) {
                    Box(Modifier.safeDrawingPadding().fillMaxWidth().height(340.dp)) {
                        ShareHandlerPage(text = shareText, image = imageUri.toString(), vm = vm)
                    }
                }
            }
        }

        val previewCd = activity.getString(R.string.share_handler_image_preview_cd)
        val failedNotice = activity.getString(R.string.share_handler_image_preview_failed)

        await("compact thumbnail preview and first assistant visible without scrolling") {
            findContentDescription(previewCd) != null &&
                findText(shareText) != null &&
                findClickable(contains = assistantA.name) != null
        }
        assertNull(findText(failedNotice))

        val imageBounds = rectOf(requireNotNull(findContentDescription(previewCd)))
        val textBounds = rectOf(requireNotNull(findText(shareText)))
        assertTrue(
            "Compact height text+image preview should arrange thumbnail and text horizontally",
            imageBounds.right <= textBounds.left + 4 || textBounds.right <= imageBounds.left + 4,
        )

        val firstRow = requireNotNull(findClickable(contains = assistantA.name))
        assertTrue("First assistant must be visible on initial compact viewport", firstRow.isVisibleToUser)

        clickClickable(assistantA.name, contains = assistantA.name)

        await("clicking first visible assistant opens chat") {
            onMain { backStack.lastOrNull() is Screen.Chat }
        }
        assertEquals(assistantA.id, runBlocking { env.store.settingsSnapshot().assistantId })
        val destination = onMain { backStack.last() as Screen.Chat }
        assertEquals(shareText, destination.text?.base64Decode())
        assertEquals(listOf(imageUri.toString()), destination.files)
    }

    // I6-4: 矮屏加载不可读/损坏图片 URI 触发 onError 后回退纵向显示提示且不阻断点击助手
    @Test
    fun compactHeightBrokenImageFallsBackVerticallyAndDoesNotBlockAssistantSelection() {
        val assistantA = Assistant(name = "ShareAlpha-I6err")
        val assistantB = Assistant(name = "ShareBeta-I6err")
        val env = createIsolatedStore(listOf(assistantA, assistantB), activeId = assistantA.id)
        val (_, corruptUri) = createCorruptImageFile("share_i6_broken_${Uuid.random().toString().take(6)}.png")
        val shareText = "Compact height broken image fallback caption"
        val vm = ShareHandlerVM(shareText, env.store)
        lateinit var backStack: MutableList<NavKey>

        val activity = mountIsolatedSharePage {
            val stack = remember { mutableStateListOf<NavKey>(Screen.ShareHandler(shareText, corruptUri.toString())) }
            backStack = stack
            val navigator = remember(stack) { Navigator(stack) }
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides navigator,
                    LocalSettings provides Settings(),
                ) {
                    Box(Modifier.safeDrawingPadding().fillMaxWidth().height(340.dp)) {
                        ShareHandlerPage(text = shareText, image = corruptUri.toString(), vm = vm)
                    }
                }
            }
        }

        val failedNotice = activity.getString(R.string.share_handler_image_preview_failed)

        await("broken image fallback notice rendered") {
            findText(failedNotice) != null &&
                findText(shareText) != null &&
                findClickable(contains = assistantB.name) != null
        }

        val textBounds = rectOf(requireNotNull(findText(shareText)))
        val failedBounds = rectOf(requireNotNull(findText(failedNotice)))
        val density = activity.resources.displayMetrics.density
        assertTrue(
            "Failed preview notice must fall back vertically below share text",
            failedBounds.top >= textBounds.bottom - 2,
        )
        assertTrue(
            "Failed preview notice must span full card width instead of 76dp thumbnail slot",
            failedBounds.width() > (120f * density).toInt(),
        )

        clickClickable(assistantB.name, contains = assistantB.name)

        await("broken image does not block selecting assistant") {
            onMain { backStack.lastOrNull() is Screen.Chat }
        }
        assertEquals(assistantB.id, runBlocking { env.store.settingsSnapshot().assistantId })
        val destination = onMain { backStack.last() as Screen.Chat }
        assertEquals(shareText, destination.text?.base64Decode())
    }
}
