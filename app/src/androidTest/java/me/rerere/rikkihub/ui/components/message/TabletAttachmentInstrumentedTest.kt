package me.rerere.rikkihub.ui.components.message

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.net.toUri
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.files.FileUtils
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.saveUploadFromBytes
import me.rerere.rikkihub.data.files.saveUploadText
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.*
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class TabletAttachmentInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val files = GlobalContext.get().get<FilesManager>()

    @Test fun pathsMustBeDirectChildrenOfThisUploadDirectory() {
        val root = files.uploadDir()
        val local = root.resolve("图片 1.png").toUri().toString()
        assertEquals("图片 1.png", uploadName(root, local))
        for (other in listOf(
            "https://example.invalid/files/upload/file.txt",
            "file://other${root.path}/file.txt",
            "file:///another/app/files/upload/file.txt",
            "file://${root.path}/folder/file.txt",
            "file://${root.path}/%2e%2e%2Ffile.txt",
            "$local?token=example",
        )) assertNull(other, uploadName(root, other))
    }

    private fun await(label: String, ready: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < until) {
            if (ready()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    private fun tagged(tag: String): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.viewIdResourceName == tag) return node
            repeat(node.childCount) { i -> node.getChild(i)?.let { visit(it) }?.let { return it } }
            return null
        }
        return instrumentation.uiAutomation.rootInActiveWindow?.let(::visit)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun attachmentKeepsItsOriginalMessageAndStopsOnBranchOrFileChange() {
        val chats = GlobalContext.get().get<ConversationRepository>()
        val text = "kept only in the original attachment"
        val document = runBlocking { files.saveUploadText(text, "fixture.md", "text/markdown") }
        val bitmap = Bitmap.createBitmap(12, 16, Bitmap.Config.ARGB_8888)
        val image = runBlocking { files.saveUploadFromBytes(FileUtils.compressBitmapToPng(bitmap), "fixture.png", "image/png") }
        bitmap.recycle()
        val file = files.getFile(document)
        val assistant = Assistant(name = "Attachment test")
        val part = UIMessagePart.Document(file.toUri().toString(), "fixture.md", "text/markdown")
        val photo = UIMessagePart.Image(files.getFile(image).toUri().toString())
        val message = UIMessage(role = MessageRole.USER, parts = listOf(part, photo))
        val node = MessageNode(messages = listOf(message, UIMessage.user("another branch")))
        val chat = Conversation(assistantId = assistant.id, messageNodes = listOf(node))
        val stack = mutableStateListOf<NavKey>(Screen.Chat(chat.id.toString()))
        var activity: RouteActivity? = null
        lateinit var tablet: TabletState
        var identity by mutableStateOf<String?>(null)
        var expected by mutableStateOf<String?>(null)
        try {
            runBlocking { chats.insertConversation(chat) }
            val scenario = ActivityScenario.launch<RouteActivity>(
                Intent(instrumentation.targetContext, RouteActivity::class.java)
            )
            scenario.onActivity { current ->
                activity = current
                current.setContent {
                    val session = viewModel<TabletSession>()
                    val scope = rememberCoroutineScope()
                    tablet = remember {
                        TabletState(session, stack, scope).apply {
                            enabled = true
                            wide = true
                            session.owner = chat.id
                            session.stack = emptyList()
                            messagePath = listOf(message.id)
                        }
                    }
                    RikkihubTheme {
                        CompositionLocalProvider(
                            LocalSettings provides Settings(assistants = listOf(assistant), assistantId = assistant.id),
                            LocalTablet provides tablet,
                            LocalToaster provides rememberToasterState(),
                        ) {
                            Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                                val open = tabletAttachmentAction(chat.id, assistant.id, message.id, 0, part)
                                LaunchedEffect(Unit) { checkNotNull(open).invoke() }
                                val target = tablet.page as? MaterialPage.Attachment
                                if (target != null) key(target) {
                                    TabletAttachment(tablet, target, expected, { identity = it }, {})
                                }
                            }
                        }
                    }
                }
            }
            val tag = "tablet_attachment_text"
            await("read-only text") { tagged(tag)?.text?.toString() == text && identity != null }
            assertFalse(tagged(tag)!!.isEditable)
            val source = identity!!
            val selected = tablet.page as MaterialPage.Attachment
            val encoded = Json.encodeToString(MaterialPin(selected, source, "epoch"))
            assertFalse(encoded.contains("file:") || encoded.contains(text) || encoded.contains("fixture.md"))
            val another = Uuid.random()
            instrumentation.runOnMainSync {
                expected = source
                stack[0] = Screen.Chat(another.toString())
                tablet.session.owner = another
                tablet.messagePath = emptyList()
            }
            runBlocking { chats.updateNodeSelectIndex(chat.id, node.id, 1) }
            await("old branch hidden") { identity == null && tagged(tag) == null }
            runBlocking { chats.updateNodeSelectIndex(chat.id, node.id, 0) }
            await("original branch restored") { identity == source && tagged(tag)?.text?.toString() == text }
            file.writeText("different bytes at the same path")
            await("replacement rejected") { identity == null && tagged(tag) == null }
            instrumentation.runOnMainSync {
                expected = null
                tablet.open(selected.copy(index = 1, fileId = image.id, image = true))
            }
            await("image bound to its actual part") { identity != null && identity != source }
            runBlocking { files.deleteManagedRow(image.id) }
            await("missing managed row") { identity == null }
        } finally {
            activity?.let { instrumentation.runOnMainSync { it.finish() } }
            runBlocking {
                chats.deleteConversation(chat)
                files.deleteManagedUpload(document.id)
                files.deleteManagedUpload(image.id)
                files.getFile(image).delete()
            }
        }
    }
}
