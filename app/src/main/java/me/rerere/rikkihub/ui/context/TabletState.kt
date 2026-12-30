package me.rerere.rikkihub.ui.context

import android.app.Application
import android.util.AtomicFile
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.sync.restoreGeneration
import me.rerere.rikkihub.ui.pages.chat.board.TabletBoardHost
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorHost
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceEditorPosition
import me.rerere.rikkihub.ui.pages.notes.NoteListState
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import me.rerere.workspace.WorkspaceStorageArea
import java.io.File
import kotlin.uuid.Uuid

internal val LocalDirectory = compositionLocalOf { false }
internal val LocalDetail = compositionLocalOf<Screen?> { null }
internal val LocalHomeTwoPaneDetail = compositionLocalOf { false }
internal val LocalTablet = staticCompositionLocalOf<TabletState?> { null }

@Serializable
internal sealed interface MaterialPage {
    @Serializable @SerialName("folder") data class Folder(val workspace: String) : MaterialPage
    @Serializable @SerialName("file") data class File(val workspace: String, val area: WorkspaceStorageArea, val path: String) : MaterialPage
    @Serializable @SerialName("reader") data class Reader(val file: File, val source: String) : MaterialPage
    @Serializable @SerialName("preview") data class Preview(
        val chat: String, val assistant: String, val workspace: String, val path: String,
        val cwd: String?, val scoped: Boolean, val message: String,
        val fallbackPath: String? = null,
        val startLine: Int? = null,
        val endLine: Int? = null,
        val fromLink: Boolean = false,
    ) : MaterialPage
    @Serializable @SerialName("notes") data object Notes : MaterialPage
    @Serializable @SerialName("note") data class Note(val id: String) : MaterialPage
    @Serializable @SerialName("document") data class Document(val version: String, val owner: String, val digest: String) : MaterialPage
    @Serializable @SerialName("attachment")
    data class Attachment(
        val chat: String, val assistant: String, val message: String, val index: Int, val fileId: Long, val image: Boolean,
    ) : MaterialPage
    @Serializable @SerialName("board") data object Board : MaterialPage
}

@Serializable
internal data class TabletEditorRecovery(val file: MaterialPage.File, val owner: String?)

@Serializable
internal data class MaterialPin(val page: MaterialPage, val source: String, val generation: String)

@Serializable
internal data class TabletPreferences(val ratio: Float = .46f, val pin: MaterialPin? = null)

internal class TabletSession(app: Application) : AndroidViewModel(app) {
    private val root = app.noBackupFilesDir
    private val storage = AtomicFile(File(root, "tablet.json"))
    var preferences by mutableStateOf(TabletPreferences())
        private set
    var loaded by mutableStateOf(false)
        private set
    var generation by mutableStateOf<String?>(null)
        private set
    private var borrowed: MaterialPage? = null
    val histories = mutableMapOf<Uuid, List<MaterialPage>>()
    private val positions = mutableMapOf<Pair<Uuid?, MaterialPage.File>, WorkspaceEditorPosition>()
    private var pinnedOwner: Uuid? = null
    var materialOwner by mutableStateOf<Uuid?>(null)
        private set
    fun position(file: MaterialPage.File) =
        positions.getOrPut(materialOwner to file) { WorkspaceEditorPosition() }
    class Jump(
        val chat: Uuid,
        val node: Uuid,
        val message: String? = null,
        val matchText: String = "",
        val matchOffset: Int = 0,
    )
    var jump by mutableStateOf<Jump?>(null)
    var movedChat: Screen.Chat? = null
    var movedChatIndex: Int? = null
    data class ChatLocation(
        val key: String,
        val offset: Int,
        val atBottom: Boolean,
        val generation: Long = 0L,
        val replyPathKey: String? = null,
        val messageId: Uuid? = null,
        val pinAnchorNodeId: Uuid? = null,
        val pinAnchorMessageId: Uuid? = null,
        val assistantId: Uuid? = null,
    )
    val locations = mutableMapOf<Uuid, ChatLocation>()
    val directories = mutableMapOf<Pair<Uuid?, String>, Pair<WorkspaceStorageArea, String>>()
    val noteLists = mutableMapOf<Uuid, NoteListState>()
    var recovery by mutableStateOf<TabletEditorRecovery?>(null)
    var pendingReveal: Pair<MaterialPage.File, String>? = null
    var owner by mutableStateOf<Uuid?>(null)
    var stack by mutableStateOf<List<MaterialPage>>(emptyList())
    var right by mutableStateOf(false)
    var expanded by mutableStateOf(false)
    var comparing by mutableStateOf(false)

    init { update { it } }

    // Each window has its own view of the workspace. Serialize only the field explicitly changed.
    private fun update(change: (TabletPreferences) -> TabletPreferences) =
        viewModelScope.launch {
            try {
                val (prefs, epoch) = writeLock.withLock {
                    withContext(Dispatchers.IO) {
                        val epoch = restoreGeneration(root)
                        val prior = if (storage.baseFile.exists()) {
                            runCatching { me.rerere.rikkihub.utils.JsonInstant.decodeFromString<TabletPreferences>(storage.readFully().decodeToString()) }
                                .getOrDefault(TabletPreferences())
                        } else TabletPreferences()
                        val next = change(prior)
                        if (next != prior) {
                            val stream = storage.startWrite()
                            try {
                                stream.write(Json.encodeToString(next).encodeToByteArray())
                                storage.finishWrite(stream)
                            } catch (e: Exception) {
                                storage.failWrite(stream)
                                throw e
                            }
                        }
                        next to epoch
                    }
                }
                generation = epoch
                preferences = prefs
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(getApplication<Application>(), R.string.tablet_storage_failed, Toast.LENGTH_SHORT).show()
            } finally {
                loaded = true
            }
        }

    fun resize(ratio: Float) {
        update { it.copy(ratio = ratio) }
    }

    private var pinUpdate: kotlinx.coroutines.Job? = null

    suspend fun setPin(pin: MaterialPin?) {
        pinUpdate?.join()
        val previous = preferences.pin
        update { if (pin == null && it.pin != previous) it else it.copy(pin = pin) }.join()
        if (preferences.pin == pin) pinnedOwner = if (pin != null) materialOwner else null
    }

    fun restorePrevious(all: Boolean) {
        stack = if (all) emptyList() else stack.dropLast(1)
        materialOwner = if (stack.lastOrNull() == preferences.pin?.page) pinnedOwner ?: owner else owner
    }

    fun visit(item: MaterialPage) {
        materialOwner = if (item == preferences.pin?.page) pinnedOwner ?: owner else owner
        val found = stack.indexOfLast { it == item }
        stack = if (found >= 0) stack.take(found + 1) else stack + item
        if (borrowed !in stack) borrowed = null
    }

    fun saved(file: MaterialPage.File, old: String, next: String) {
        pinUpdate = update { prior ->
            val pin = prior.pin
            if (pin?.page == file && pin.source == old && pin.generation == generation) {
                prior.copy(pin = pin.copy(source = next))
            } else prior
        }
    }

    fun activate(id: Uuid) {
        if (owner == id) return
        owner?.let { histories[it] = stack.filterNot { item -> item is MaterialPage.Board || item == borrowed } }
        owner = id
        val pinned = preferences.pin?.page
        if (pinned != null && pinnedOwner == null) pinnedOwner = id
        materialOwner = if (pinned != null) pinnedOwner else id
        val history = histories[id].orEmpty()
        val pending = recovery
        recovery = null
        val keepComparison = comparing && pinned != null && stack.lastOrNull() == pinned
        borrowed = pinned?.takeUnless { it in history }
        stack = if (pinned == null) history else history.filterNot { it == pinned } + pinned
        if (pending != null) {
            visit(pending.file)
            // The writer may have travelled from a different chat with the pin.
            materialOwner = pending.owner?.let(Uuid::parseOrNull) ?: id
            if (pending.file == pinned) pinnedOwner = materialOwner
        }
        if (keepComparison) return
        right = pending != null
        expanded = false
        comparing = false
    }

    private companion object {
        val writeLock = Mutex()
    }
}

// Callbacks belong to the current composition only, never to the retained session.
@Stable
internal class TabletState(
    val session: TabletSession,
    private val navigation: List<NavKey>,
    private val scope: CoroutineScope,
) {
    val board = TabletBoardHost()
    val workChat get() = navigation.dropLastWhile { it is Screen.Work }.lastOrNull() as? Screen.Chat
    val activeChatId get() = (navigation.lastOrNull() as? Screen.Chat)?.id?.let(Uuid::parseOrNull)
    val page get() = session.stack.lastOrNull()
    val pin by derivedStateOf { session.preferences.pin }
    var enabled by mutableStateOf(false)
    var wide by mutableStateOf(false)
    var overlay by mutableStateOf(false)
    val browsingResults get() = wide && page != null && page != MaterialPage.Board &&
        !session.expanded && (navigation.lastOrNull() as? Screen)?.results == true
    val shown get() = enabled && page != null &&
        (activeChatId != null && activeChatId == session.owner || browsingResults)
    val split get() = shown && wide && !session.expanded
    val chatVisible get() = activeChatId != null && (!shown || split || !session.right && !session.expanded)
    val rightVisible get() = shown && (split || session.right || session.expanded)
    val rightBack get() = rightVisible && !overlay && (session.right || !split)
    val imMode get() = navigation.firstOrNull() == Screen.Home
    val inResults get() = wide && !shown && (navigation.getOrNull(navigation.lastIndex - 1) as? Screen)?.results == true
    val permanentList get() = wide && !shown && !inResults && !imMode
    var editor by mutableStateOf<WorkspaceEditorHost?>(null)
    var chatBusy = false
    var messagePath by mutableStateOf<List<Uuid>>(emptyList())
    var quote by mutableStateOf<((String) -> Boolean)?>(null)
    var pasteNote by mutableStateOf<(suspend (NotePaste) -> Boolean)?>(null)
    var recipientName by mutableStateOf("")
    var beforeDetailLeave: (suspend () -> Boolean)? = null
    var validateLeave: (suspend () -> Boolean)? = null
    val departure = androidx.compose.animation.core.Animatable(1f)
    var closeDrawer: (() -> Unit)? = null
    var workspace by mutableStateOf<String?>(null)
    var workspaceIds by mutableStateOf<List<String>>(emptyList())
    var leaving by mutableStateOf(false)
        private set

    fun message(res: Int) {
        Toast.makeText(session.getApplication<Application>(), res, Toast.LENGTH_SHORT).show()
    }

    fun leave(changingChat: Boolean = false, closing: Boolean = false, action: suspend () -> Unit) {
        if (leaving) return
        if (changingChat && chatBusy) {
            message(R.string.tablet_wait)
            return
        }
        if (!board.canLeave()) return
        val current = page
        val route = navigation.lastOrNull()
        val host = editor
        leaving = true
        scope.launch {
            try {
                if (validateLeave?.invoke() == false || host != null && !host.flush()) {
                    session.right = true
                    closeDrawer?.invoke()
                    return@launch
                }
                if (current == page && navigation.lastOrNull() == route && host === editor &&
                    (!changingChat || !chatBusy) && board.canLeave()
                ) {
                    if (beforeDetailLeave?.invoke() == false || navigation.lastOrNull() != route) return@launch
                    if (closing && rightVisible) {
                        departure.animateTo(0f, androidx.compose.animation.core.tween(140))
                        if (host?.needsRecovery == true || validateLeave?.invoke() == false || !board.canLeave()) return@launch
                    }
                    closeDrawer?.invoke()
                    action()
                    if (enabled && session.loaded) activeChatId?.let(session::activate)
                }
            } finally {
                if (departure.value < 1f) departure.snapTo(1f)
                leaving = false
            }
        }
    }

    fun open(item: MaterialPage) {
        if (page == item) {
            session.right = true
            return
        }
        leave {
            session.visit(item)
            session.right = true
            session.expanded = false
        }
    }

    fun openNotes() = open(MaterialPage.Notes)

    fun openFile(id: String, area: WorkspaceStorageArea, path: String, reveal: String = "") {
        val target = MaterialPage.File(id, area, path)
        if (reveal.isNotEmpty()) {
            session.pendingReveal = target to reveal
        }
        open(target)
    }

    fun close(all: Boolean = false) {
        if (!all && session.expanded && !session.comparing) {
            session.expanded = false
            return
        }
        leave(closing = all || session.stack.size == 1) {
            session.restorePrevious(all)
            session.right = page != null
            session.expanded = false
            session.comparing = false
        }
    }

    fun showChat() {
        session.expanded = false
        session.right = false
    }

    @Composable
    fun boundQuote(): (String) -> Unit {
        val receiver = quote
        val chat = activeChatId
        return remember(receiver, chat) {
            { text ->
                if (rightVisible && chat == activeChatId && quote === receiver && receiver?.invoke(text) == true) {
                    showChat()
                } else message(R.string.tablet_wait)
            }
        }
    }
}
