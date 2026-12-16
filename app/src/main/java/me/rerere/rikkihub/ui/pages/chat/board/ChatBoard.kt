package me.rerere.rikkihub.ui.pages.chat.board

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardCharacterPackBridge
import me.rerere.rikkihub.data.board.BoardDetent
import me.rerere.rikkihub.data.board.BoardDiceBridge
import me.rerere.rikkihub.data.board.BoardDockLayout
import me.rerere.rikkihub.data.board.BoardIdentifiers
import me.rerere.rikkihub.data.board.BoardLayout
import me.rerere.rikkihub.data.board.BoardLimits
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardMediaGenCoordinator
import me.rerere.rikkihub.data.board.BoardMediaGenNotice
import me.rerere.rikkihub.data.board.BoardMediaGenRequest
import me.rerere.rikkihub.data.board.BoardOp
import me.rerere.rikkihub.data.board.BoardOpException
import me.rerere.rikkihub.data.board.BoardPackCodec
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetCatalog
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardRevisionSource
import me.rerere.rikkihub.data.board.BoardSettings
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardSnapshot
import me.rerere.rikkihub.data.board.BoardStateFilter
import me.rerere.rikkihub.data.board.BoardTemplate
import me.rerere.rikkihub.data.board.BoardTemplates
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.board.CompanionActivity
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.data.board.StewardFeed
import me.rerere.rikkihub.data.board.MapEditSaveOutcome
import me.rerere.rikkihub.data.board.MapEditSaveRequest
import me.rerere.rikkihub.data.board.ResolvedBoardThemeVars
import me.rerere.rikkihub.data.board.SafeApplyPlan
import me.rerere.rikkihub.data.board.apply
import me.rerere.rikkihub.data.board.mergePatch
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.db.entity.BoardRevisionEntity
import me.rerere.rikkihub.data.db.entity.BoardEntity
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardRepository.Destination
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.data.repository.decodeSettings
import me.rerere.rikkihub.data.repository.toSnapshot
import me.rerere.rikkihub.ui.hooks.rememberAmoledDarkMode
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.compose.koinInject
import kotlin.math.abs
import kotlin.uuid.Uuid

enum class BoardSheet { SETTINGS, HISTORY, EDIT, LOG, SWITCH, CATALOG, SKINS, ADDED }

data class BoardLightboxRequest(
    val src: String,
    val caption: String = "",
    val meta: String = "",
    val entityId: String = "",
)

data class BoardMapTarget(
    val panelId: String?,
    val layerId: String,
)

data class BoardMapEditTarget(
    val panelId: String,
    val nodePath: String,
    val layerId: String,
)

data class BoardMapSaveAck(
    val requestId: String,
    val status: String,
    val message: String = "",
    val createdIds: Map<String, String> = emptyMap(),
    val targetMode: BoardMode = BoardMode.FOCUS,
    val editorSessionId: String = "",
)

internal data class PendingBoardExport(val fileName: String, val json: String, val source: Source) {
    data class Source(val editorSessionId: String, val mode: BoardMode, val revealed: Boolean)
}

internal fun safeExportFileName(rawName: String): String {
    val clean = rawName.trim().replace(Regex("[^a-zA-Z0-9._\\-\\u4E00-\\u9FFF]+"), "_").trim('_').take(48).ifEmpty { "board" }
    return if (clean.endsWith(".rkboard.json")) clean else "$clean.rkboard.json"
}

/** A release at least this fast (dp/s) is a fling: one detent in its direction. */
private const val SHEET_FLING_DP = 500f

/** The least a slow release must travel (dp) to leave the detent it started at. */
private const val SHEET_COMMIT_DP = 24f

internal val BoardSheetSpring = spring<Float>(dampingRatio = 0.88f, stiffness = 500f)

enum class BoardMode(val wire: String) {
    FOCUS("focus"),
    FLOAT("float"),
    DOCK("dock"),
    TRAY("tray"),
    BACKGROUND("background"),
}

/**
 * The board of one open conversation: what it shows and the user's edits to it. Writes run on
 * [AppScope] so leaving the page never drops one halfway.
 */
@Stable
class ChatBoard(
    private val repository: BoardRepository,
    private val scope: CoroutineScope,
    /** Runs the sheet's animations; it carries the composition's frame clock. */
    private val uiScope: CoroutineScope,
    private val conversation: () -> Conversation,
    private val ensureSaved: suspend () -> Unit,
    private val steward: CompanionEngine,
    private val templates: BoardTemplates,
    viewState: State<BoardView?>,
    updatingState: State<Boolean>,
    staleState: State<Boolean>,
    private val presetRegistry: BoardPresetRegistry? = null,
    viewLoadedState: State<Boolean> = mutableStateOf(true),
    private val mediaGenCoordinator: BoardMediaGenCoordinator? = null,
    private val selectedMode: State<CollaborationMode?> = mutableStateOf(null),
    private val isCurrentConversation: () -> Boolean = { true },
    private val saveFailed: String = "",
    private val assetConflict: String = "",
) {
    val collaborationConfigured get() = selectedMode.value != null
    val designMode get() = selectedMode.value ?: CollaborationMode.TRINE
    val solo get() = designMode == CollaborationMode.SOLO
    val canMaintain get() = !CreatorAssistantDefinition.isCreator(assistantId)
    private var pendingRequest by mutableStateOf<Uuid?>(null)
    val requesting get() = pendingRequest == conversationId
    private var retryTask: Pair<String, String>? = null
    internal var designedBoard by mutableStateOf<Pair<Uuid, String>?>(null)
    private data class Design(val boardId: String, val text: String, val mode: CollaborationMode, val path: List<String>)
    private var undeliveredDesign by mutableStateOf<Design?>(null)
    val designBoardCreated get() = undeliveredDesign != null
    val canRetryDesign get() = undeliveredDesign?.let {
        view?.board?.id == it.boardId && designMode == it.mode && view?.resolvedPath == it.path
    } == true
    var saving by mutableStateOf(false)
        private set
    var editFieldLabel by mutableStateOf<String?>(null)

    internal var submitted by mutableStateOf<BoardStewardInboxEntity?>(null)
        private set
    internal data class Maintenance(
        val requestId: String,
        val activity: CompanionActivity?,
        val item: CompanionRoute.InboxItem?,
        val task: WorkTask?,
        val identity: String,
    ) {
        val queued get() = task?.status == WorkStatus.QUEUED || (task == null && activity == null)
    }

    internal var soloResultHere by mutableStateOf(false)
    internal var maintenance by mutableStateOf<Maintenance?>(null)
    internal val maintaining get() = maintenance != null || requesting

    internal fun stopMaintenance(work: WorkCoordinator?, onChanged: () -> Unit) {
        val target = maintenance ?: return
        val id = conversationId
        scope.launch {
            val stopped = when {
                target.task != null -> work?.control(target.task, Uuid.random().toString(), WorkAction.STOP) == true
                target.activity != null -> steward.stopBoardRequest(id, target.activity, target.requestId)
                else -> target.item != null
            }
            if (stopped && target.item != null) {
                val result = steward.updateInbox(id, target.requestId, CompanionEngine.InboxAction.DISMISS, target.identity, target.item.revision)
                if (target.task == null && target.activity == null && result != CompanionEngine.InboxResult.Done) onChanged()
            } else if (!stopped) onChanged()
        }
    }

    val view by viewState
    val viewLoaded by viewLoadedState

    /** Includes companion tasks unrelated to the board. */
    val updating by updatingState

    /**
     * No writer has finished on the latest reply: it ran before the app was killed, failed, or this is a candidate
     * reply whose run was cancelled by regenerating.
     */
    val stale by staleState

    val conversationId: Uuid get() = conversation().id
    val assistantId: Uuid get() = conversation().assistantId
    val currentMessages: List<UIMessage> get() = conversation().currentMessages

    /** A CLI chat (shows the CLI maintainer-model hint in board settings). */
    val cliChat: Boolean get() = conversation().cliSession != null

    /** A managed `agy` chat: when no maintainer model is set, the board agent runs in a fresh `agy` session. */
    val managedAgyChat: Boolean get() = conversation().cliSession?.let { cli ->
        cli.agentId == CliAgent.AGY &&
            (cli.usesSharedWorkspace || (cli.profileMode != AgyProfileMode.RAW_AGY && !(cli.profileMode == null && cli.acpSessionId != null)))
    } == true

    /** The revision id the user last saw in the tray or full board; a newer one lights the dock dot. */
    var seenRevisionId by mutableStateOf<String?>(null)
    internal val focusScrollOffsets = mutableMapOf<String, Int>()
    var error by mutableStateOf<String?>(null)

    var floatPanelId by mutableStateOf<String?>(null)
    var pendingLink by mutableStateOf<String?>(null)
    var activeEntityId by mutableStateOf<String?>(null)
    var activeEntityFromPanelId by mutableStateOf<String?>(null)
    var activeLightbox by mutableStateOf<BoardLightboxRequest?>(null)
    internal var pendingHistoryRevisionId by mutableStateOf<String?>(null)
    internal var pendingPanelId by mutableStateOf<String?>(null)
    internal var panelDestination by mutableStateOf<BoardMode?>(null)
    internal var addedRevisionId by mutableStateOf<String?>(null)
    var pendingLocateEntityId by mutableStateOf<String?>(null)
    var pendingMapTarget by mutableStateOf<BoardMapTarget?>(null)
    var pendingEditMap by mutableStateOf<BoardMapEditTarget?>(null)
    val pendingMapSaveAcks = mutableStateListOf<BoardMapSaveAck>()
    internal var pendingExportMap by mutableStateOf<PendingBoardExport?>(null)
    private data class Editor(
        val boardId: String,
        val path: List<String>,
        val dirty: Boolean,
        val requestId: String?,
        val invalidated: Boolean = false,
    )

    private val editors = mutableStateMapOf<Pair<BoardMode, String>, Editor>()
    val focusMapEditingActive get() = editors.keys.any { it.first == BoardMode.FOCUS }
    val floatMapEditingActive get() = editors.keys.any { it.first == BoardMode.FLOAT }
    val mapEditingActive: Boolean get() = focusMapEditingActive || floatMapEditingActive
    var mapEditorBackTrigger by mutableIntStateOf(0)
    var floatMapEditorBackTrigger by mutableIntStateOf(0)
    var mediaGenNoticeCount by mutableIntStateOf(0)
    var mediaGenMessage by mutableStateOf<String?>(null)
    var mediaGenNotice by mutableStateOf<BoardMediaGenNotice?>(null)
    internal val mediaGenNotices: StateFlow<BoardMediaGenNotice?>? get() = mediaGenCoordinator?.latestNotice

    internal fun clearMediaGenNotice(id: String? = null) {
        if (id == null || mediaGenNotice?.id == id) {
            mediaGenNotice = null
            mediaGenMessage = null
        }
        mediaGenCoordinator?.clearNotice(id)
    }

    private val inFlightSaveRequestIds = HashSet<Triple<BoardMode, String, String>>()
    private val handledSaveRequestIds = LinkedHashSet<Triple<BoardMode, String, String>>()

    internal var tabletHost by mutableStateOf<TabletBoardHost?>(null)
    internal val inPane get() = tabletHost?.displayed == true
    internal var recipient by mutableStateOf("")
    internal var inputGate by mutableStateOf<Any?>(null)
    internal var sourceChangedMessage = ""
    internal var editorLostMessage = ""

    internal fun acceptsPath(path: List<String>): Boolean {
        val current = conversation()
        return current.deletedAt == null && current.messageNodes.size >= path.size &&
            path.indices.all { i -> current.messageNodes[i].currentMessage.id.toString() == path[i] }
    }

    private var lastPath: List<String> = emptyList()
    private var lastReveal = false

    internal fun observePresentation(current: BoardView) {
        if (lastReveal && !current.settings.revealHidden || !acceptsPath(lastPath)) {
            clearPanelRequests()
        }
        lastReveal = current.settings.revealHidden
        lastPath = current.resolvedPath
        if (editors.isEmpty()) return
        for ((key, state) in editors.toMap()) {
            if (state.invalidated) continue
            val path = current.resolvedPath
            if (state.boardId != current.board.id || path.size < state.path.size ||
                path.subList(0, state.path.size) != state.path
            ) {
                editors[key] = state.copy(invalidated = true)
                error = sourceChangedMessage
            } else if (path.size > state.path.size) {
                editors[key] = state.copy(path = path)
            }
        }
    }

    private suspend fun requireSource(current: BoardView, path: List<String>) {
        val id = current.board.id
        if (repository.effectiveBoardId(conversationId.toString(), assistantId.toString()) != id ||
            repository.getBoard(id)?.decodeSettings()?.revealHidden != current.settings.revealHidden ||
            !acceptsPath(current.resolvedPath) || !acceptsPath(path)
        ) throw BoardOpException(sourceChangedMessage)
    }

    internal fun canLeaveEditor(): Boolean {
        if (editors.isEmpty()) return true
        if (inPane && tabletHost?.visible == false) {
            tabletHost?.onOpen?.invoke()
        } else if (floatMapEditingActive) {
            floatMapEditorBackTrigger++
        } else {
            mapEditorBackTrigger++
        }
        return false
    }

    internal fun awaits(ack: BoardMapSaveAck): Boolean =
        editors[ack.targetMode to ack.editorSessionId]?.requestId == ack.requestId

    internal fun consumed(ack: BoardMapSaveAck) {
        if (ack.status == "ok") editors.remove(ack.targetMode to ack.editorSessionId)
        pendingMapSaveAcks.remove(ack)
    }

    internal fun editorClosed(mode: BoardMode) {
        val lost = editors.any { (key, state) -> key.first == mode && (state.dirty || state.requestId != null) }
        editors.keys.filter { it.first == mode }.forEach(editors::remove)
        pendingMapSaveAcks.removeAll { it.targetMode == mode }
        if (lost) error = editorLostMessage
    }

    var dockHeightDp by mutableIntStateOf(0)
    var dockRequestedHeightDp by mutableStateOf<Int?>(null)
    var dockHasContent by mutableStateOf(true)
    var dockPendingFrames by mutableIntStateOf(0)
    var dockBoundsOnScreen by mutableStateOf<Rect?>(null)

    internal var selectedWork by mutableStateOf<WorkTask?>(null)
    internal var showSharedRequest by mutableStateOf(false)
    internal val templateNameDraft = mutableStateOf<String?>(null)
    internal var returnFromCollaboration by mutableStateOf(false)
    private var parentSheet: BoardSheet? = null
    private var currentSheet by mutableStateOf<BoardSheet?>(null)
    var sheet: BoardSheet?
        get() = currentSheet
        set(value) {
            if (value != null && !canLeaveEditor()) return
            parentSheet = if (value != null && value != currentSheet) currentSheet else null
            currentSheet = value
        }

    internal fun returnToParent() {
        currentSheet = parentSheet
        parentSheet = null
    }

    // The board sheet: one height that runs from the handle through the status bar and the mini canvas to full
    // screen, resting only at detents (BoardDockLayout.sheetDetents). It is measured up from the dock's bottom edge.

    /** The detent the sheet rests at or is animating to. */
    var detent by mutableStateOf(BoardDetent.HANDLE)
        private set
    val sheetHeightPx = mutableFloatStateOf(0f)
    var sheetDragging by mutableStateOf(false)
        private set
    var sheetAnimating by mutableStateOf(false)
        private set

    /** Where the sheet would settle if released now; null when no drag is going on. */
    var sheetProjected by mutableStateOf<BoardDetent?>(null)
        private set

    /** The detent the current drag began at. */
    var sheetDragStart by mutableStateOf(BoardDetent.HANDLE)
        private set

    /** Opening the full board straight from rest skips showing the mini canvas on the way up. */
    var sheetSkipsTray by mutableStateOf(false)
        private set

    // Choices made here wait for the layout write to come back through [view]; they only count for the board they
    // were made on.
    private var dockCollapsedChoice by mutableStateOf<Pair<String, Boolean>?>(null)
    private var trayViewChoice by mutableStateOf<Pair<String, String>?>(null)

    /** The user rests this board as the handle ([BoardLayout.dockCollapsed]). */
    val dockCollapsed: Boolean
        get() = view?.let { current -> dockCollapsedChoice?.takeIf { it.first == current.board.id }?.second ?: current.layout.dockCollapsed } == true

    /** The mini canvas tab ([BoardLayout.trayView]). */
    val trayView: String?
        get() = view?.let { current -> trayViewChoice?.takeIf { it.first == current.board.id }?.second ?: current.layout.trayView }
    internal var trayContentReady by mutableStateOf(false)

    // Measured by BoardDock and BoardSheetLayer.
    internal var handleHeightPx by mutableFloatStateOf(0f)
    internal var dockRestHeightPx by mutableStateOf<Float?>(null)
    internal var trayHeightPx by mutableFloatStateOf(0f)
    internal var fullHeightPx by mutableFloatStateOf(0f)
    internal var sheetAvailableHeightPx by mutableFloatStateOf(0f)
    internal var density by mutableFloatStateOf(1f)
    var imeVisible by mutableStateOf(false)
        private set

    /** The user pulled the status bar out while the keyboard is up, overriding "collapse with keyboard" until it hides. */
    private var imeExpandedDock by mutableStateOf(false)

    internal fun updateIme(visible: Boolean) {
        if (visible == imeVisible) return
        imeVisible = visible
        if (!visible) imeExpandedDock = false
    }

    private var frozenDetents: List<Pair<BoardDetent, Float>>? = null
    private var dragRawHeightPx = 0f
    private var sheetJob: Job? = null

    val focusOpen: Boolean get() = if (inPane) tabletHost?.mode == BoardMode.FOCUS else detent == BoardDetent.FULL

    /** The status bar's top while resting: the floor of the tray and full layers. */
    val sheetFloorPx: Float get() = dockRestHeightPx ?: handleHeightPx

    /** The mini canvas or full board is on screen, or a drag or animation is showing the sheet above the status bar. */
    val sheetRaised: Boolean
        get() = !detent.isRest || sheetHeightPx.floatValue > sheetFloorPx + 1f

    /** Where the sheet goes when the board is left. */
    val restDetent: BoardDetent
        get() = when {
            dockRestHeightPx == null || dockCollapsed -> BoardDetent.HANDLE
            imeVisible && view?.settings?.dockCollapseWithIme == true && !imeExpandedDock -> BoardDetent.HANDLE
            else -> BoardDetent.DOCK
        }

    /** The detents now; frozen while a drag or settle runs so they never move under the finger. */
    val detents: List<Pair<BoardDetent, Float>>
        get() = frozenDetents ?: liveDetents()

    private fun liveDetents() = BoardDockLayout.sheetDetents(
        handle = handleHeightPx,
        dock = dockRestHeightPx,
        tray = trayHeightPx,
        full = fullHeightPx,
        minGap = 96f * density,
        capAtDock = imeVisible && detent.isRest && tabletHost?.onOpen == null,
    )

    private fun heightOf(target: BoardDetent, detents: List<Pair<BoardDetent, Float>>): Float? =
        detents.firstOrNull { it.first == target }?.second

    fun selectTrayView(value: String) {
        val current = view ?: return
        trayViewChoice = current.board.id to value
        updateLayout { it.copy(trayView = value) }
    }

    private fun setDockCollapsedByUser(collapsed: Boolean) {
        val current = view ?: return
        if (collapsed == dockCollapsed) return
        dockCollapsedChoice = current.board.id to collapsed
        updateLayout { it.copy(dockCollapsed = collapsed) }
    }

    /** Full board, from wherever the sheet is. */
    fun open() {
        if (tabletHost?.show(BoardMode.FOCUS) == true) return
        if (detent == BoardDetent.FULL) return
        settle(BoardDetent.FULL, skipTray = detent.isRest)
    }

    internal fun showAddedPanel(mode: BoardMode) {
        if (tabletHost?.show(mode) == true) return
        when (mode) {
            BoardMode.DOCK -> if (restDetent == BoardDetent.DOCK) closeSheet() else sheet = BoardSheet.ADDED
            BoardMode.TRAY -> if (trayView == "all" || heightOf(BoardDetent.TRAY, detents) == null) {
                sheet = BoardSheet.ADDED
            } else settle(BoardDetent.TRAY)
            BoardMode.FOCUS -> open()
            BoardMode.BACKGROUND, BoardMode.FLOAT -> Unit
        }
    }

    fun openTray() {
        if (view == null || tabletHost?.show(BoardMode.TRAY) == true || detent == BoardDetent.FULL) return
        if (heightOf(BoardDetent.TRAY, detents) != null) settle(BoardDetent.TRAY)
    }

    /** Leaves the mini canvas or full board for the resting detent. */
    fun closeSheet() {
        if (!canLeaveEditor()) return
        if (inPane) {
            tabletHost?.onClose?.invoke()
            return
        }
        if (detent.isRest) return
        settle(restDetent, skipTray = detent == BoardDetent.FULL)
    }

    /** Back to rest at once, without animating: the board or conversation changed under the sheet. */
    internal fun resetSheet() {
        parkSheet()
        if (designedBoard == null) {
            pendingPanelId = null
            panelDestination = null
            addedRevisionId = null
        }
        clearPanelRequests()
        floatPanelId = null
    }

    private fun clearPanelRequests() {
        pendingLink = null
        activeEntityId = null
        activeEntityFromPanelId = null
        activeLightbox = null
        pendingHistoryRevisionId = null
        pendingLocateEntityId = null
        pendingMapTarget = null
        pendingEditMap = null
        pendingExportMap = null
    }

    internal fun parkSheet() {
        sheetJob?.cancel()
        sheetJob = null
        sheetDragging = false
        sheetAnimating = false
        sheetProjected = null
        sheetSkipsTray = false
        frozenDetents = null
        val target = restDetent
        detent = target
        sheetHeightPx.floatValue = heightOf(target, liveDetents()) ?: 0f
    }

    internal fun restoreSheet(target: BoardDetent) {
        detent = target
        sheetHeightPx.floatValue = heightOf(target, liveDetents()) ?: 0f
    }

    /** Rest chosen from the status bar's accessibility actions. */
    fun chooseDockCollapsed(collapsed: Boolean) {
        setDockCollapsedByUser(collapsed)
        syncRest(animate = true)
    }

    /**
     * Keeps a resting sheet on the resting height while nothing else moves it (content resize, collapse with keyboard,
     * the first measure of a board), animated when [animate].
     */
    internal fun syncRest(animate: Boolean) {
        if (sheetDragging || !detent.isRest) return
        val target = restDetent
        val height = heightOf(target, liveDetents()) ?: return
        if (detent == target && (sheetAnimating || abs(sheetHeightPx.floatValue - height) < 0.5f)) return
        if (animate) {
            settle(target)
        } else {
            sheetJob?.cancel()
            sheetJob = null
            sheetAnimating = false
            frozenDetents = null
            detent = target
            sheetHeightPx.floatValue = height
        }
    }

    /** Keeps an open sheet on its detent when that detent's height changes (rotation, keyboard). */
    internal fun followOpenDetent() {
        if (sheetDragging || sheetAnimating || detent.isRest) return
        heightOf(detent, liveDetents())?.let { sheetHeightPx.floatValue = it }
    }

    internal fun beginSheetDrag() {
        if (inPane || mapEditingActive) return
        sheetJob?.cancel()
        sheetJob = null
        sheetAnimating = false
        val frozen = liveDetents()
        frozenDetents = frozen
        val height = sheetHeightPx.floatValue
        sheetDragStart = if (heightOf(detent, frozen)?.let { abs(it - height) < 1f } == true) {
            detent
        } else {
            frozen.minBy { abs(it.second - height) }.first
        }
        dragRawHeightPx = height
        sheetSkipsTray = false
        sheetDragging = true
        sheetProjected = sheetDragStart
    }

    /** [deltaYPx] is the finger's movement, positive downwards. */
    internal fun dragSheet(deltaYPx: Float) {
        if (!sheetDragging) return
        val frozen = frozenDetents ?: return
        val min = frozen.first().second
        val max = frozen.last().second
        dragRawHeightPx = (dragRawHeightPx - deltaYPx).coerceAtLeast(min)
        val over = dragRawHeightPx - max
        sheetHeightPx.floatValue = if (over > 0f) max + minOf(over * 0.35f, 24f * density) else dragRawHeightPx
        sheetProjected = BoardDockLayout.settleDetent(frozen, sheetDragStart, sheetHeightPx.floatValue, 0f, SHEET_FLING_DP * density, SHEET_COMMIT_DP * density)
    }

    /** [velocityYPxPerSec] is positive downwards, as touch events report it. */
    internal fun endSheetDrag(velocityYPxPerSec: Float, cancelled: Boolean) {
        if (!sheetDragging) return
        val frozen = frozenDetents ?: liveDetents()
        sheetDragging = false
        sheetProjected = null
        val target = if (cancelled) {
            sheetDragStart
        } else {
            BoardDockLayout.settleDetent(frozen, sheetDragStart, sheetHeightPx.floatValue, -velocityYPxPerSec, SHEET_FLING_DP * density, SHEET_COMMIT_DP * density)
        }
        when (target) {
            BoardDetent.HANDLE -> if (dockRestHeightPx != null) setDockCollapsedByUser(true)
            BoardDetent.DOCK -> {
                setDockCollapsedByUser(false)
                if (imeVisible) imeExpandedDock = true
            }
            else -> Unit
        }
        if (!cancelled && !target.isRest &&
            tabletHost?.show(if (target == BoardDetent.FULL) BoardMode.FOCUS else BoardMode.TRAY) == true
        ) {
            // The work pane may still be waiting for the previous document to save.
            settle(sheetDragStart)
        } else {
            settle(target, initialVelocity = -velocityYPxPerSec)
        }
    }

    /** [skipTray]: a straight trip between rest and full that does not show the mini canvas on the way. */
    private fun settle(target: BoardDetent, initialVelocity: Float = 0f, skipTray: Boolean = false) {
        val frozen = frozenDetents ?: liveDetents()
        val targetHeight = heightOf(target, frozen) ?: return
        frozenDetents = frozen
        if (!target.isRest) markSeen()
        sheetSkipsTray = skipTray
        detent = target
        sheetJob?.cancel()
        val min = frozen.first().second
        val max = frozen.last().second
        sheetJob = uiScope.launch {
            sheetAnimating = true
            try {
                animate(
                    initialValue = sheetHeightPx.floatValue,
                    targetValue = targetHeight,
                    initialVelocity = initialVelocity,
                    animationSpec = BoardSheetSpring,
                ) { value, _ -> sheetHeightPx.floatValue = value.coerceIn(min, max) }
            } finally {
                if (sheetJob === coroutineContext[Job]) {
                    sheetAnimating = false
                    frozenDetents = null
                    if (target.isRest) sheetSkipsTray = false
                }
            }
        }
    }

    internal fun resetDockMetricsForRevision() {
        dockRequestedHeightDp = null
        dockHasContent = true
        dockPendingFrames = 0
    }

    /** Handles everything a panel can ask for; [onFill] / [onSend] reach the chat input. */
    fun handle(
        message: BoardMessage,
        mode: BoardMode,
        onFill: (String) -> Unit,
        onSend: (String) -> Unit,
        onCopy: (String) -> Unit,
    ) {
        if (message !is BoardMessage.MapEditorState && message !is BoardMessage.MapEditSave &&
            view?.let { !acceptsPath(it.resolvedPath) } == true
        ) return
        when (message) {
            is BoardMessage.EditField -> if (mode == BoardMode.FOCUS && !mapEditingActive) {
                editFieldLabel = message.label
                sheet = BoardSheet.EDIT
            }
            is BoardMessage.Fill -> {
                onFill(message.text)
                // The mini canvas sits above the input, so it stays open for more taps; the full board covers it.
                if (!inPane && mode == BoardMode.FOCUS) closeSheet()
            }
            is BoardMessage.Send -> {
                if (view?.settings?.allowSend == true) onSend(message.text) else onFill(message.text)
                if (!inPane && (mode == BoardMode.FOCUS || mode == BoardMode.TRAY)) closeSheet()
            }
            is BoardMessage.SetState -> setState(message.patch)
            is BoardMessage.Copy -> onCopy(message.text)
            is BoardMessage.OpenLink -> pendingLink = message.url
            is BoardMessage.Local -> setLocal(message.panelId, message.key, message.value)
            is BoardMessage.Pin -> updateLayout { it.copy(pinned = it.pinned + (message.panelId to message.pinned)) }
            is BoardMessage.Collapse -> updateLayout { it.copy(collapsed = it.collapsed + (message.panelId to message.collapsed)) }
            is BoardMessage.Expand -> if (canLeaveEditor()) {
                if (!inPane && !detent.isRest) closeSheet()
                floatPanelId = message.panelId
            }
            is BoardMessage.Height -> if (mode == BoardMode.DOCK) dockHeightDp = message.px
            is BoardMessage.DockMetrics -> if (mode == BoardMode.DOCK) {
                dockHeightDp = message.heightDp
                dockHasContent = message.hasContent
                dockPendingFrames = message.pendingFrames
            }
            is BoardMessage.RequestHeight -> if (mode == BoardMode.DOCK) {
                dockRequestedHeightDp = message.dp
            }
            is BoardMessage.OpenEntity -> {
                activeEntityId = message.entityId
                activeEntityFromPanelId = message.fromPanelId
            }
            is BoardMessage.LocateEntity -> {
                pendingLocateEntityId = message.entityId
                if (mode != BoardMode.FOCUS) open()
            }
            is BoardMessage.OpenLightbox -> activeLightbox = BoardLightboxRequest(
                src = message.src,
                caption = message.caption,
                meta = message.meta,
                entityId = message.entityId,
            )
            is BoardMessage.RequestMediaGen -> {
                val current = view
                if (mediaGenCoordinator != null && current != null) {
                    val conv = conversation()
                    mediaGenCoordinator.submit(
                        boardId = current.board.id,
                        conversationId = conv.id.toString(),
                        pathMessageIds = conv.currentMessages.map { it.id.toString() },
                        anchorMessageId = tailAnchor(),
                        request = BoardMediaGenRequest(
                            slotId = message.slotId,
                            aspect = message.aspect,
                            prompt = message.prompt,
                            styleHint = message.styleHint,
                            targetStatePath = message.targetStatePath,
                            entityId = message.entityId,
                        ),
                        boardSettings = current.settings,
                        ensureSaved = ensureSaved,
                        onNotice = { notice ->
                            uiScope.launch {
                                mediaGenNotice = notice
                                mediaGenMessage = notice.message
                            }
                        },
                    )
                } else {
                    mediaGenNoticeCount++
                }
            }
            is BoardMessage.CommitOps -> commit(message.ops)
            is BoardMessage.PatchItem -> patchItem(message)
            is BoardMessage.AdvanceTurn -> advanceTurn(message)
            is BoardMessage.MapEditSave -> saveMapEdit(message.request, mode, message.editorSessionId)
            is BoardMessage.ExportMap -> exportMapDraft(message, mode)
            is BoardMessage.MapEditorState -> {
                val current = view
                val key = mode to message.editorSessionId
                if (message.editorSessionId.isEmpty()) {
                    if (!message.editing) editorClosed(mode)
                } else if (!message.editing) {
                    editors.remove(key)
                    // A fog revocation can close a session before its receipt arrives. A different
                    // session on this WebView must not be stuck behind that retired request.
                    if (message.requestId != null) pendingMapSaveAcks.removeAll {
                        it.targetMode == mode && it.editorSessionId == message.editorSessionId &&
                            it.requestId == message.requestId
                    }
                } else if (message.opening && key !in editors) {
                    if (message.invalidated || current == null || !acceptsPath(current.resolvedPath)) {
                        editors[key] = Editor("", emptyList(), message.dirty, null, invalidated = true)
                        error = sourceChangedMessage
                    } else {
                        editors[key] = Editor(current.board.id, current.resolvedPath, message.dirty, null)
                    }
                } else {
                    val original = editors[key] ?: return
                    editors[key] = original.copy(dirty = message.dirty, requestId = message.requestId)
                }
            }
            is BoardMessage.OpenFocusEdit -> {
                if (!canLeaveEditor()) return
                pendingEditMap = BoardMapEditTarget(
                    panelId = message.panelId,
                    nodePath = message.nodePath,
                    layerId = message.layerId,
                )
                open()
            }
            is BoardMessage.EnableGm -> updateSettings { it.copy(revealHidden = true) }
            is BoardMessage.OpenFocus -> if (mode == BoardMode.DOCK || mode == BoardMode.TRAY) open()
            is BoardMessage.OpenTray -> if (mode == BoardMode.DOCK) openTray()
            is BoardMessage.CloseTray -> if (mode == BoardMode.TRAY) closeSheet()
            is BoardMessage.Ready -> if (mode == BoardMode.TRAY) trayContentReady = true
            is BoardMessage.PanelError -> error = "${message.panelId}: ${message.message}"
            is BoardMessage.Report -> Unit
            is BoardMessage.Close -> if (mode == BoardMode.FOCUS && !focusMapEditingActive) closeSheet()
        }
    }

    val hasUpdate: Boolean
        get() = view?.revision?.id?.let { it != seenRevisionId } == true && seenRevisionId != null

    private fun tailAnchor(): String? = conversation().currentMessages.lastOrNull()?.id?.toString()

    private fun write(manual: Boolean = false, block: suspend () -> Unit) {
        if (manual) {
            if (saving || requesting || !viewLoaded || !canLeaveEditor()) return
            saving = true
            error = null
        }
        scope.launch(Dispatchers.Main.immediate) {
            try {
                ensureSaved()
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: BoardRepository.SourceChanged) {
                error = sourceChangedMessage
            } catch (_: BoardRepository.AssetConflict) {
                error = assetConflict
            } catch (e: BoardOpException) {
                error = e.message
            } catch (_: Exception) {
                error = saveFailed
            } finally {
                if (manual) saving = false
            }
        }
    }

    fun markSeen() {
        seenRevisionId = view?.revision?.id ?: ""
    }

    private fun currentPath() = currentMessages.map { it.id.toString() }

    private suspend fun requireEditSource(expected: BoardView) {
        requireSource(expected, expected.resolvedPath)
        if (!isCurrentConversation() || currentPath() != expected.resolvedPath) throw BoardRepository.SourceChanged()
    }

    private data class Undo(
        val previous: BoardView,
        val applied: BoardRevisionEntity,
        val removedPanelId: String?,
    )

    private var lastEdit by mutableStateOf<Undo?>(null)
    val canUndo: Boolean get() = lastEdit?.let {
        val current = view
        current?.board?.id == it.applied.boardId && current.resolvedPath == it.previous.resolvedPath &&
            (current.revision?.id == it.applied.id || it.removedPanelId != null)
    } == true

    fun applyPlan(expected: BoardView, plan: SafeApplyPlan, onDone: (BoardRevisionEntity) -> Unit = {}) {
        if (plan.requiresNewBoard) {
            error = sourceChangedMessage
            return
        }
        commitEdit(expected, plan.ops, plan.assets, onDone)
    }

    fun commitEdit(
        expected: BoardView,
        ops: List<BoardOp>,
        assets: Map<String, ByteArray> = emptyMap(),
        onDone: (BoardRevisionEntity) -> Unit = {},
    ) {
        val path = expected.resolvedPath
        val startingSheet = sheet
        write(manual = true) {
            var previous = expected
            val applied = repository.commitOnBranch(
                expected.board.id, conversationId.toString(), path, path.lastOrNull(), BoardRevisionSource.USER,
                assets = assets,
                beforeCommit = { requireEditSource(expected) },
            ) { base, latest, blobs ->
                if (base?.id == expected.revision?.id) {
                    expandUserOpsWithOrphanCleanup(latest, blobs, ops)
                } else {
                    val change = ops.singleOrNull()
                    val edited = when (change) {
                        is BoardOp.StateSet -> change.state
                        is BoardOp.StateMerge -> expected.snapshot.state.mergePatch(change.patch)
                        else -> throw BoardRepository.SourceChanged()
                    }
                    previous = expected.copy(revision = base, snapshot = latest, blobs = blobs)
                    listOf(BoardOp.StateSet(mergeEditedState(expected.snapshot.state, edited, latest.state)))
                }
            }
            lastEdit = Undo(previous, applied, (ops.singleOrNull() as? BoardOp.PanelRemove)?.id)
            if (isCurrentConversation() && uiScope.isActive && startingSheet == sheet) onDone(applied)
        }
    }

    fun undo(revisionId: String? = null) {
        val edit = lastEdit ?: return
        if (revisionId != null && revisionId != edit.applied.id) {
            error = sourceChangedMessage
            return
        }
        val previous = edit.previous
        val path = previous.resolvedPath
        write(manual = true) {
            repository.commitOnBranch(
                previous.board.id, conversationId.toString(), path, path.lastOrNull(), BoardRevisionSource.USER,
                beforeCommit = { requireEditSource(previous) },
            ) { base, latest, _ ->
                if (base?.id == edit.applied.id) {
                    buildList {
                        latest.panels.forEach { add(BoardOp.PanelRemove(it.id)) }
                        previous.snapshot.panels.forEachIndexed { i, _ -> add(previous.panelAt(i)) }
                        add(BoardOp.StateSet(previous.snapshot.state))
                        add(BoardOp.ThemeSet(previous.snapshot.theme))
                    }
                } else {
                    val id = edit.removedPanelId ?: throw BoardRepository.SourceChanged()
                    val add = previous.panelAt(previous.snapshot.panels.indexOfFirst { it.id == id })
                    if (latest.panels.any { it.id == id || it.background && add.background }) throw BoardRepository.SourceChanged()
                    val merged = mergeEditedState(edit.applied.toSnapshot().state, previous.snapshot.state, latest.state)
                    listOf(add, BoardOp.StateSet(merged))
                }
            }
            lastEdit = null
        }
    }

    private fun BoardView.panelAt(index: Int): BoardOp.PanelAdd = with(snapshot.panels[index]) {
        BoardOp.PanelAdd(
            id, title, type, blobs.getValue(contentHash), dockHash?.let { blobs.getValue(it) }, index,
            pinned, collapsed, background, bare, dockOnly, tray, presetId, userLocked,
        )
    }

    /** Ops from the user or a panel script, applied on top of this branch with explicit orphan `_map_units` cleanup. */
    fun commit(ops: List<BoardOp>, onDone: (BoardRevisionEntity) -> Unit = {}) {
        val current = view ?: return
        val conv = conversation()
        val pathIds = conv.currentMessages.map { it.id.toString() }
        val anchor = tailAnchor()
        write {
            val revision = repository.commitOnBranch(
                boardId = current.board.id,
                conversationId = conv.id.toString(),
                pathMessageIds = pathIds,
                anchorMessageId = anchor,
                source = BoardRevisionSource.USER,
                beforeCommit = { requireSource(current, pathIds) },
            ) { _, latestSnapshot, latestBlobs ->
                expandUserOpsWithOrphanCleanup(latestSnapshot, latestBlobs, ops)
            }
            onDone(revision)
        }
    }

    /** Atomically updates one field of one row identified by stable `id` on the latest branch snapshot (Phase 4A P0-3). */
    private fun patchItem(msg: BoardMessage.PatchItem) {
        val current = view ?: return
        val conv = conversation()
        val pathIds = conv.currentMessages.map { it.id.toString() }
        val anchor = tailAnchor()
        write {
            repository.tryCommitOnBranch(
                boardId = current.board.id,
                conversationId = conv.id.toString(),
                pathMessageIds = pathIds,
                anchorMessageId = anchor,
                source = BoardRevisionSource.USER,
                beforeCommit = { requireSource(current, pathIds) },
            ) { _, latestSnapshot, _ ->
                compilePatchItemOp(
                    state = latestSnapshot.state,
                    arrayPath = msg.arrayPath,
                    rowId = msg.rowId,
                    field = msg.field,
                    value = msg.value,
                )?.let(::listOf)
            }
        }
    }

    /** Atomically advances an initiative turn index (and optional round counter) on the latest branch snapshot (Phase 4A P0-3). */
    private fun advanceTurn(msg: BoardMessage.AdvanceTurn) {
        val current = view ?: return
        val conv = conversation()
        val pathIds = conv.currentMessages.map { it.id.toString() }
        val anchor = tailAnchor()
        val revealHidden = current.settings.revealHidden
        write {
            repository.tryCommitOnBranch(
                boardId = current.board.id,
                conversationId = conv.id.toString(),
                pathMessageIds = pathIds,
                anchorMessageId = anchor,
                source = BoardRevisionSource.USER,
                beforeCommit = { requireSource(current, pathIds) },
            ) { _, latestSnapshot, _ ->
                compileAdvanceTurnOp(
                    state = latestSnapshot.state,
                    entriesPath = msg.entriesPath,
                    activePath = msg.activePath,
                    roundPath = msg.roundPath,
                    delta = msg.delta,
                    revealHidden = revealHidden,
                )?.let(::listOf)
            }
        }
    }

    private fun saveMapEdit(req: MapEditSaveRequest, mode: BoardMode, sessionId: String) {
        val key = Triple(mode, sessionId, req.requestId)
        if (key in inFlightSaveRequestIds || key in handledSaveRequestIds) return
        val current = view
        val editor = editors[mode to sessionId]
        if (current == null || req.boardId != current.board.id || editor == null || editor.invalidated || editor.boardId != req.boardId ||
            editor.requestId != req.requestId || !acceptsPath(editor.path) || !acceptsPath(current.resolvedPath)
        ) {
            pendingMapSaveAcks += BoardMapSaveAck(
                requestId = req.requestId,
                status = "rejected",
                message = sourceChangedMessage,
                targetMode = mode,
                editorSessionId = sessionId,
            )
            return
        }
        inFlightSaveRequestIds.add(key)
        val conv = conversation()
        val pathIds = conv.currentMessages.map { it.id.toString() }
        val anchorId = conv.currentMessages.lastOrNull()?.id?.toString()
        scope.launch {
            val ack = try {
                ensureSaved()
                val baseRev = req.baseRevisionId?.let { repository.getRevision(it) }
                if (req.baseRevisionId != null && (baseRev == null || baseRev.boardId != req.boardId) && !req.forceOverwrite) {
                    BoardMapSaveAck(
                        requestId = req.requestId,
                        status = "conflict",
                        message = "编辑基线修订已失效，是否强制覆盖？",
                        targetMode = mode,
                    )
                } else {
                    val baseSnapshot = baseRev?.takeIf { it.boardId == req.boardId }?.toSnapshot()
                    val baseBlobs = if (baseSnapshot != null) repository.loadBlobs(req.boardId, baseSnapshot.panels) else emptyMap()
                    val availableAssets = withContext(Dispatchers.IO) {
                        repository.listAssets(req.boardId).mapTo(hashSetOf()) { it.name }
                    }
                    val availableIcons = presetRegistry?.ensureLoaded()?.availableIconIds.orEmpty()
                    compileAndCommitMapEditSave(
                        repository = repository,
                        boardId = req.boardId,
                        conversationId = conv.id.toString(),
                        pathMessageIds = pathIds,
                        anchorMessageId = anchorId,
                        baseSnapshot = baseSnapshot,
                        baseBlobs = baseBlobs,
                        availableAssets = availableAssets,
                        availableIcons = availableIcons,
                        request = req,
                        targetMode = mode,
                        beforeCommit = {
                            requireSource(current, pathIds)
                            val active = editors[mode to sessionId]
                            if (active == null || active.invalidated || active.requestId != req.requestId ||
                                active.boardId != req.boardId || !acceptsPath(editor.path) || !acceptsPath(active.path)
                            ) throw BoardOpException(sourceChangedMessage)
                        },
                    )
                }
            } catch (e: BoardOpException) {
                BoardMapSaveAck(req.requestId, "rejected", e.message ?: "保存失败", targetMode = mode)
            } catch (e: Exception) {
                BoardMapSaveAck(req.requestId, "rejected", e.message ?: "保存失败", targetMode = mode)
            }
            withContext(Dispatchers.Main.immediate) {
                inFlightSaveRequestIds.remove(key)
                handledSaveRequestIds.add(key)
                while (handledSaveRequestIds.size > 32) {
                    val it = handledSaveRequestIds.iterator()
                    it.next()
                    it.remove()
                }
                if (editors[mode to sessionId]?.requestId == req.requestId) {
                    pendingMapSaveAcks += ack.copy(editorSessionId = sessionId)
                }
            }
        }
    }

    internal suspend fun canExportMap(request: PendingBoardExport.Source): Boolean {
        val target = view ?: return false
        val key = request.mode to request.editorSessionId
        val editor = editors[key] ?: return false
        if (editor.invalidated || editor.boardId != target.board.id ||
            request.revealed && !target.settings.revealHidden || inPane && tabletHost?.visible != true
        ) return false
        return try {
            requireSource(target, editor.path)
            editors[key] == editor
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun exportMapDraft(message: BoardMessage.ExportMap, mode: BoardMode) {
        val revealed = view?.settings?.revealHidden ?: return
        scope.launch {
            val result = runCatching {
                val raw = message.content
                if (raw.toByteArray(Charsets.UTF_8).size > BoardLimits.PANEL_BYTES) {
                    throw BoardOpException("地图内容超过 ${BoardLimits.PANEL_BYTES / 1024} KB 上限。")
                }
                BoardPackCodec.checkRawLimits(raw, BoardLimits.PANEL_BYTES, BoardPackCodec.MAX_PACK_DEPTH)
                val parsed = JsonInstant.parseToJsonElement(raw) as? JsonObject
                    ?: throw BoardOpException("导出的地图内容不是合法 JSON 对象。")
                if (!BoardMap.isV2(parsed) || BoardMap.layers(parsed).isEmpty()) {
                    throw BoardOpException("导出的内容不是有效的 v2 地图。")
                }
                val title = message.title.trim().ifBlank { message.panelId }
                val json = BoardPackCodec.exportPanel(
                    panelId = message.panelId,
                    title = title,
                    type = BoardPanelType.COMPONENT,
                    content = raw,
                    dock = null,
                    pinned = false,
                    collapsed = false,
                    background = false,
                    bare = false,
                    dockOnly = false,
                    tray = false,
                )
                presetRegistry?.let { reg ->
                    val catalog = reg.ensureLoaded()
                    BoardPackCodec(reg).inspectAgainst(json, catalog)
                }
                PendingBoardExport(
                    safeExportFileName(title), json,
                    PendingBoardExport.Source(message.editorSessionId, mode, revealed),
                )
            }
            withContext(Dispatchers.Main.immediate) {
                result.onSuccess { exportReq ->
                    if (canExportMap(exportReq.source)) pendingExportMap = exportReq else error = sourceChangedMessage
                }.onFailure { err ->
                    error = err.message ?: "导出失败"
                }
            }
        }
    }

    fun setState(patch: JsonObject) = commit(listOf(BoardOp.StateMerge(patch)))

    fun updateLayout(change: (BoardLayout) -> BoardLayout) {
        val current = view ?: return
        scope.launch { repository.updateLayout(current.board.id, change) }
    }

    fun updateSettings(change: (BoardSettings) -> BoardSettings) {
        val current = view ?: return
        scope.launch { repository.updateSettings(current.board.id, change) }
    }

    fun setLocal(panelId: String, key: String, value: JsonElement?) = updateLayout { layout ->
        val panel = layout.local[panelId] ?: JsonObject(emptyMap())
        val next = if (value == null || value is JsonNull) panel - key else panel + (key to value)
        layout.copy(local = layout.local + (panelId to JsonObject(next)))
    }

    fun restore(
        revisionId: String,
        expected: BoardView? = view,
        onDone: (BoardRevisionEntity) -> Unit = {},
    ) {
        if (expected == null || revisionId == expected.revision?.id) return
        val path = expected.resolvedPath
        val id = conversationId.toString()
        val startingSheet = sheet
        write(manual = true) {
            val applied = repository.restore(revisionId, id, path.lastOrNull()) { target ->
                if (target.boardId != expected.board.id ||
                    repository.resolve(target.boardId, id, path)?.id != expected.revision?.id
                ) throw BoardRepository.SourceChanged()
                requireEditSource(expected)
            }
            lastEdit = Undo(expected, applied, null)
            if (isCurrentConversation() && uiScope.isActive && sheet == startingSheet) onDone(applied)
        }
    }

    fun dismissElsewhere() {
        val current = view ?: return
        write { repository.dismissElsewhere(current.board.id, conversation().id.toString()) }
    }

    private data class SettingsDraft(val source: BoardEntity, val name: String, val instructions: String)
    private var switchDraft by mutableStateOf<SettingsDraft?>(null)
    val settingsNameDraft get() = switchDraft?.takeIf { it.source.id == view?.board?.id }?.name
    val settingsInstructionsDraft get() = switchDraft?.takeIf { it.source.id == view?.board?.id }?.instructions

    fun beginSwitch(name: String, instructions: String) {
        val current = view ?: return
        switchDraft = SettingsDraft(current.board, name, instructions)
        sheet = BoardSheet.SWITCH
    }

    fun clearSettingsDraft() {
        switchDraft = null
    }

    private suspend fun switchTo(
        expected: BoardView?,
        path: List<String>,
        destination: Destination,
        keepCurrent: Boolean,
    ): String {
        val draft = switchDraft?.takeIf { it.source.id == expected?.board?.id }
        val name = draft?.let { d -> d.name.trim().takeIf { it.isNotEmpty() && it != d.source.name } }
        val instructions = draft?.let { d -> d.instructions.takeIf { it != d.source.decodeSettings().instructions } }
        if (draft != null && expected != null &&
            (name != null && expected.board.name != draft.source.name ||
                instructions != null && expected.settings.instructions != draft.source.decodeSettings().instructions)
        ) throw BoardRepository.SourceChanged()
        val id = repository.switchConversationBoard(
            conversationId.toString(), assistantId.toString(), path, expected,
            destination, keepCurrent, name, instructions,
        ) {
            isCurrentConversation() && currentPath() == path && acceptsPath(path) && !mapEditingActive
        }
        switchDraft = null
        templateNameDraft.value = null
        lastEdit = null
        undeliveredDesign = null
        return id
    }

    private fun selectBoard(
        expected: BoardView?,
        keepCurrent: Boolean,
        onReady: () -> Unit,
        destination: suspend () -> Destination,
    ) {
        val startingSheet = sheet
        val path = currentPath()
        write(manual = true) {
            val id = switchTo(expected, path, destination(), keepCurrent)
            if (isCurrentConversation() && uiScope.isActive && startingSheet == sheet) {
                designedBoard = conversationId to id
                onReady()
            }
        }
    }

    fun createConversationBoard(
        name: String,
        template: BoardTemplate,
        keepCurrent: Boolean = true,
        expected: BoardView? = view,
        onReady: () -> Unit = {},
    ) = selectBoard(expected, keepCurrent, onReady) {
        Destination.New(name, BoardSettings(templateId = template.id), SafeApplyPlan(template.ops, template.assets()))
    }

    fun createFromPlan(
        name: String,
        plan: SafeApplyPlan,
        guide: String = "",
        keepCurrent: Boolean = true,
        expected: BoardView? = view,
        onReady: () -> Unit = {},
    ) = selectBoard(expected, keepCurrent, onReady) {
        Destination.New(name, BoardSettings(instructions = guide), plan)
    }

    fun bindPersistent(
        target: BoardEntity,
        keepCurrent: Boolean = true,
        expected: BoardView? = view,
        onReady: () -> Unit = {},
    ) = selectBoard(expected, keepCurrent, onReady) {
        Destination.Existing(target)
    }

    fun designConversationBoard(
        name: String,
        onUnavailable: () -> Unit,
        requirements: String = "",
        expected: BoardView? = view,
        onReady: () -> Unit = {},
    ) {
        val mode = designMode
        val request = when (mode) {
            CollaborationMode.SOLO -> "根据当前对话直接设计看板，无需先询问。" + requirements.trim()
            CollaborationMode.FUSION -> "请为这个对话设计看板。由你直接创建，有必要时先向我确认需求。"
            CollaborationMode.TRINE -> DESIGN_REQUEST
        }
        requestMaintenance(name, request, mode, onUnavailable, original = expected, onReady = onReady)
    }

    fun retryDesign(onUnavailable: () -> Unit, onReady: () -> Unit = {}) {
        val failed = undeliveredDesign?.takeIf { canRetryDesign } ?: return onUnavailable()
        requestMaintenance(null, failed.text, failed.mode, onUnavailable, designRetry = true, onReady = onReady)
    }

    fun saveAsTemplate(name: String, instructions: String? = null, onSaved: (missingImages: Int) -> Unit) {
        val current = view ?: return
        val startingSheet = sheet
        write(manual = true) {
            val guide = listOfNotNull(
                current.settings.templateId?.let { templates.get(it) }?.guide,
                instructions ?: current.settings.instructions,
            ).filter { it.isNotBlank() }.joinToString("\n\n")
            requireEditSource(current)
            val missing = templates.save(name, guide, current.snapshot, current.blobs, repository.assetDir(current.board.id))
            if (isCurrentConversation() && uiScope.isActive && startingSheet == sheet) onSaved(missing)
        }
    }

    fun deleteTemplate(id: String) {
        scope.launch {
            try {
                templates.delete(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = saveFailed
            }
        }
    }

    fun makePersistent() {
        val current = view ?: return
        scope.launch { repository.makePersistent(current.board.id) }
    }

    fun rename(name: String) {
        val current = view ?: return
        scope.launch { repository.rename(current.board.id, name) }
    }

    fun setLocked(locked: Boolean) {
        val current = view ?: return
        scope.launch { repository.setLocked(current.board.id, locked) }
    }

    /** Materializes a validated character-card bundled board pack into this conversation. */
    fun enableBundledCharacterBoard(rawPackJson: String, onResult: (Result<Unit>) -> Unit) {
        val conv = conversation()
        scope.launch {
            val result = runCatching {
                ensureSaved()
                BoardCharacterPackBridge.materializeForConversation(
                    rawPackJson = rawPackJson,
                    conversationId = conv.id.toString(),
                    assistantId = conv.assistantId.toString(),
                    repository = repository,
                    registry = presetRegistry,
                ).getOrThrow()
                Unit
            }
            withContext(Dispatchers.Main.immediate) {
                onResult(result)
            }
        }
    }

    fun updateNow(onUnavailable: () -> Unit) {
        val request = if (designMode == CollaborationMode.TRINE) UPDATE_REQUEST else "请根据主会话的最新进展直接更新看板。"
        requestMaintenance(null, request, designMode, onUnavailable) {}
    }

    fun retryMaintenance(onUnavailable: () -> Unit) {
        val request = "请根据主会话的最新进展直接更新看板。"
        requestMaintenance(null, request, designMode, onUnavailable, retry = true) {}
    }

    private fun requestMaintenance(
        createName: String?,
        text: String,
        mode: CollaborationMode,
        onUnavailable: () -> Unit,
        retry: Boolean = false,
        original: BoardView? = view,
        designRetry: Boolean = false,
        onReady: () -> Unit,
    ) {
        if (requesting || saving || !canMaintain || !viewLoaded) return
        val expected = conversation()
        val oldBoard = original?.board?.id
        val path = currentPath()
        val startingSheet = sheet
        if (createName != null) undeliveredDesign = null
        fun foreground() = isCurrentConversation() && uiScope.isActive && startingSheet == sheet && currentPath() == path
        fun unavailable() {
            if (!foreground()) return
            if (createName != null) undeliveredDesign?.let { designedBoard = expected.id to it.boardId }
            onUnavailable()
        }
        pendingRequest = expected.id
        scope.launch(Dispatchers.Main.immediate) {
            try {
                ensureSaved()
                if (!isCurrentConversation() || currentPath() != path) return@launch
                val before = steward.route(expected)
                if (before == null || before.board?.id != oldBoard || mode != designMode) return@launch unavailable()
                if (createName != null && (
                        before.board?.locked == true && before.board.ownerConversationId == expected.id.toString() ||
                            mode != CollaborationMode.FUSION && !before.maintenanceAllowed)
                ) {
                    return@launch unavailable()
                }
                val id = if (createName == null) oldBoard ?: return@launch unavailable() else {
                    val destination = Destination.New(createName, BoardSettings(), SafeApplyPlan(emptyList()))
                    switchTo(original, path, destination, keepCurrent = true).also {
                        undeliveredDesign = Design(it, text, mode, path)
                    }
                }
                val route = if (createName != null) steward.route(expected) else before
                if (!isCurrentConversation() || currentPath() != path) return@launch
                if (route == null || route.board?.id != id || route.mode != mode) return@launch unavailable()
                val task = retryTask?.takeIf { retry && it.first == route.identity }?.second ?: text
                if (mode == CollaborationMode.SOLO) retryTask = route.identity to task
                val pending = if (createName == null && (mode == CollaborationMode.SOLO || designRetry)) {
                    steward.observeInbox(expected.id).first().firstOrNull {
                        it.source == CompanionEngine.Source.BUTTON.name && route.accepts(it, null) &&
                            (!designRetry || it.text == text)
                    }
                } else null
                val accepted = if (pending == null) {
                    steward.request(expected.id, CompanionEngine.Source.BUTTON, task, route.identity, route.pathFingerprint) {
                        submitted = it
                    }
                } else steward.updateInbox(
                    expected.id, pending.id, CompanionEngine.InboxAction.RETRY, route.identity, revision = null,
                ) == CompanionEngine.InboxResult.Done
                if (accepted && (createName != null || designRetry)) undeliveredDesign = null
                if (foreground()) {
                    if (accepted) {
                        if (createName != null && mode == CollaborationMode.SOLO) designedBoard = expected.id to id
                        onReady()
                    } else unavailable()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: BoardRepository.SourceChanged) {
                if (foreground()) error = sourceChangedMessage
            } catch (_: Exception) {
                unavailable()
            } finally {
                if (pendingRequest == expected.id) pendingRequest = null
            }
        }
    }
}

/** Rebase disjoint edits without treating a literal JSON null as deletion or an array offset as an identity. */
private fun mergeEditedState(before: JsonObject, edited: JsonObject, latest: JsonObject): JsonObject {
    fun rowIds(rows: JsonArray): List<JsonPrimitive> {
        val ids = rows.map { row ->
            ((row as? JsonObject)?.get("id") as? JsonPrimitive)
                ?.takeIf { !it.contentOrNull.isNullOrBlank() } ?: throw BoardRepository.SourceChanged()
        }
        if (ids.toSet().size != ids.size) throw BoardRepository.SourceChanged()
        return ids
    }
    fun merge(old: JsonElement?, mine: JsonElement?, live: JsonElement?): JsonElement? = when {
        mine == old || mine == live -> live
        old == live -> mine
        old is JsonObject && mine is JsonObject && live is JsonObject -> {
            val result = live.toMutableMap()
            for (key in old.keys + mine.keys) {
                val value = merge(old[key], mine[key], live[key])
                if (value == null) result.remove(key) else result[key] = value
            }
            JsonObject(result)
        }
        old is JsonArray && mine is JsonArray && live is JsonArray -> {
            val ids = rowIds(old)
            if (ids != rowIds(mine)) throw BoardRepository.SourceChanged()
            val positions = rowIds(live).withIndex().associate { (index, id) -> id to index }
            val result = live.toMutableList()
            ids.forEachIndexed { i, id ->
                if (old[i] != mine[i]) {
                    val index = positions[id] ?: throw BoardRepository.SourceChanged()
                    result[index] = merge(old[i], mine[i], live[index]) ?: throw BoardRepository.SourceChanged()
                }
            }
            JsonArray(result)
        }
        else -> throw BoardRepository.SourceChanged()
    }
    return merge(before, edited, latest) as JsonObject
}

private const val STALE_DELAY_MS = 2_000L
private const val UPDATE_REQUEST = "请检查看板是否跟上了主会话的最新内容，需要的话派维护会话更新。"
private const val DESIGN_REQUEST = "请为这个对话设计看板，先问清楚用户想要什么。"

private data class LoadedBoardView(
    val conversationId: String,
    val assistantId: String,
    val view: BoardView?,
    val loaded: Boolean,
)

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun rememberChatBoard(
    conversation: State<Conversation>,
    generating: State<Boolean>,
    ensureSaved: suspend () -> Unit,
): ChatBoard {
    val repository: BoardRepository = koinInject()
    val appScope: AppScope = koinInject()
    val viewFlow = remember(repository) {
        snapshotFlow { conversation.value.id.toString() to conversation.value.assistantId.toString() }
            .distinctUntilChanged()
            .flatMapLatest { (conversationId, assistantId) ->
                repository.observeView(
                    conversationId = conversationId,
                    assistantId = assistantId,
                    pathMessageIds = snapshotFlow { conversation.value.messageNodes.map { it.currentMessage.id } }
                        .map { ids -> ids.map { it.toString() } },
                )
                    .map { LoadedBoardView(conversationId, assistantId, it, loaded = true) }
                    .onStart { emit(LoadedBoardView(conversationId, assistantId, null, loaded = false)) }
            }
    }
    val initialLoadedView = remember { LoadedBoardView("", "", null, loaded = false) }
    val loadedViewState = viewFlow.collectAsState(initial = initialLoadedView)
    val viewState = remember {
        derivedStateOf {
            val conv = conversation.value
            val loaded = loadedViewState.value
            if (loaded.conversationId == conv.id.toString() && loaded.assistantId == conv.assistantId.toString()) {
                loaded.view
            } else {
                null
            }
        }
    }
    val viewLoadedState = remember {
        derivedStateOf {
            val conv = conversation.value
            val loaded = loadedViewState.value
            loaded.loaded &&
                loaded.conversationId == conv.id.toString() &&
                loaded.assistantId == conv.assistantId.toString()
        }
    }
    val steward: CompanionEngine = koinInject()
    val templates: BoardTemplates = koinInject()
    val presetRegistry: BoardPresetRegistry = koinInject()
    val mediaGenCoordinator: BoardMediaGenCoordinator = koinInject()
    val running by steward.running.collectAsState()
    val updatingState = remember { derivedStateOf { conversation.value.id.toString() in running } }
    val view = viewState.value
    LaunchedEffect(view?.board?.id) {
        val current = view ?: return@LaunchedEffect
        val state = current.snapshot.state
        if ("mediaSlots" in state || "_mediaGen" in state) {
            val conv = conversation.value
            mediaGenCoordinator.recoverStaleGeneratingSlots(
                boardId = current.board.id,
                conversationId = conv.id.toString(),
                pathMessageIds = conv.currentMessages.map { it.id.toString() },
                anchorMessageId = conv.currentMessages.lastOrNull()?.id?.toString(),
            )
        }
    }
    val stewardRow by remember(steward) {
        snapshotFlow { conversation.value.id }
            .distinctUntilChanged()
            .flatMapLatest { id -> steward.observeSteward(id) }
    }.collectAsState(initial = null)
    val assistant = LocalSettings.current.getAssistantById(conversation.value.assistantId)
    val selectedMode = rememberUpdatedState((conversation.value.collaborationOverride ?: assistant?.collaboration)?.mode)
    val solo = assistant?.let { conversation.value.resolveCollaboration(it, view?.settings).mode == CollaborationMode.SOLO } == true
    val replyPath = if (view == null || view.board.locked || updatingState.value || generating.value) {
        emptyList()
    } else {
        val current = conversation.value
        remember(current.messageNodes) {
            val messages = current.currentMessages
            messages.subList(0, messages.indexOfLast { it.role == MessageRole.ASSISTANT } + 1)
        }
    }
    val reply = replyPath.lastOrNull()
    val staleState = produceState(false, view?.board?.id, view?.board?.locked, replyPath, stewardRow, updatingState.value, generating.value, solo) {
        value = false
        if (view == null || view.board.locked || reply == null || updatingState.value || generating.value) return@produceState
        // A board added to a chat later starts from the reply after it, not the ones before; ignore invisible/synthetic/local-command tails.
        if (!StewardFeed.hasVisibleTail(replyPath) ||
            reply.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds() < view.board.createdAt
        ) {
            return@produceState
        }
        if (solo) {
            value = !steward.soloCovered(conversation.value.id, view.board.id, conversation.value.currentMessages)
            return@produceState
        }
        if (steward.isReplyUpToDate(stewardRow, view.board.id, replyPath)) return@produceState
        // The steward's turn for a finished reply starts just after generation ends.
        delay(STALE_DELAY_MS)
        value = !steward.isReplyUpToDate(stewardRow, view.board.id, replyPath)
    }
    val uiScope = rememberCoroutineScope()
    val current = conversation.value
    val ownConversation = key(current.id, current.assistantId, current.generation) { rememberUpdatedState(current) }
    val saveFailed = stringResource(R.string.board_save_failed)
    val assetConflict = stringResource(R.string.board_asset_conflict)
    return remember(repository, ownConversation, saveFailed, assetConflict) {
        ChatBoard(
            repository = repository,
            scope = appScope,
            uiScope = uiScope,
            conversation = { ownConversation.value },
            ensureSaved = ensureSaved,
            steward = steward,
            templates = templates,
            viewState = viewState,
            updatingState = updatingState,
            staleState = staleState,
            presetRegistry = presetRegistry,
            viewLoadedState = viewLoadedState,
            mediaGenCoordinator = mediaGenCoordinator,
            selectedMode = selectedMode,
            isCurrentConversation = {
                val active = conversation.value
                val owner = ownConversation.value
                active.id == owner.id && active.assistantId == owner.assistantId && active.generation == owner.generation
            },
            saveFailed = saveFailed,
            assetConflict = assetConflict,
        )
    }
}

/** A panel with the user's own arrangement applied. */
data class DisplayPanel(
    val id: String,
    val title: String,
    val type: BoardPanelType,
    val content: String,
    val dock: String?,
    val pinned: Boolean,
    val collapsed: Boolean,
    val background: Boolean,
    val bare: Boolean,
    val dockOnly: Boolean = false,
    val tray: Boolean = false,
    val presetId: String? = null,
    val userLocked: Boolean = false,
)

fun BoardView.displayPanels(): List<DisplayPanel> {
    val byId = snapshot.panels.associateBy { it.id }
    val ordered = layout.order.mapNotNull { byId[it] } + snapshot.panels.filter { it.id !in layout.order }
    return ordered.map { panel ->
        DisplayPanel(
            id = panel.id,
            title = panel.title,
            type = panel.type,
            content = blobs[panel.contentHash].orEmpty(),
            dock = panel.dockHash?.let { blobs[it] }?.takeIf { it.isNotBlank() },
            pinned = layout.pinned[panel.id] ?: (panel.pinned || panel.dockOnly),
            collapsed = layout.collapsed[panel.id] ?: panel.collapsed,
            background = panel.background,
            bare = panel.bare,
            dockOnly = panel.dockOnly,
            tray = panel.tray,
            presetId = panel.presetId,
            userLocked = panel.userLocked,
        )
    }
}

/** Panels eligible to render in the status bar (dock). */
fun List<DisplayPanel>.dockEligiblePanels(): List<DisplayPanel> = filter { panel ->
    panel.pinned && (
        panel.type == BoardPanelType.COMPONENT ||
            !panel.dock.isNullOrBlank() ||
            (panel.dockOnly && panel.content.isNotBlank())
        )
}

fun List<DisplayPanel>.hasCustomDockContent(): Boolean =
    any { !it.dock.isNullOrBlank() || it.dockOnly }

/**
 * Appends explicit `_map_units` orphan cleanup ops when user-initiated [ops] delete or structurally edit a panel
 * (Ruling 10-7). Pure and safe to run inside [BoardRepository.commitOnBranch].
 */
internal fun expandUserOpsWithOrphanCleanup(
    snapshot: BoardSnapshot,
    blobs: Map<String, String>,
    ops: List<BoardOp>,
): List<BoardOp> {
    val mayOrphanUnits = ops.any { op ->
        op is BoardOp.PanelRemove ||
            op is BoardOp.PanelReplace ||
            (op is BoardOp.PanelSet && (op.content != null || op.type != null || op.dock != null))
    }
    if (!mayOrphanUnits) return ops
    val edit = snapshot.apply(ops) { hash -> blobs[hash] ?: error("missing blob $hash") }
    val afterBlobs = blobs + edit.newBlobs
    val cleanup = BoardMap.appendOrphanUnitCleanupOps(snapshot, edit.snapshot, blobs, afterBlobs)
    return if (cleanup.isEmpty()) ops else ops + cleanup
}

/**
 * Compiles and atomically commits a [MapEditSaveRequest] on the conversation's branch under [BoardRepository]'s
 * write lock (Rulings 10-4, 10-5, 10-9). Skips writing a DB revision when no ops are needed, conflicted, or rejected.
 */
internal suspend fun compileAndCommitMapEditSave(
    repository: BoardRepository,
    boardId: String,
    conversationId: String,
    pathMessageIds: List<String>,
    anchorMessageId: String?,
    baseSnapshot: BoardSnapshot?,
    baseBlobs: Map<String, String>,
    availableAssets: Set<String>,
    availableIcons: Map<String, Set<String>>,
    request: MapEditSaveRequest,
    targetMode: BoardMode = BoardMode.FOCUS,
    beforeCommit: suspend () -> Unit = {},
): BoardMapSaveAck {
    var outcome: MapEditSaveOutcome? = null
    repository.tryCommitOnBranch(
        boardId = boardId,
        conversationId = conversationId,
        pathMessageIds = pathMessageIds,
        anchorMessageId = anchorMessageId,
        source = BoardRevisionSource.USER,
        beforeCommit = beforeCommit,
    ) { _, latestSnapshot, latestBlobs ->
        val compiled = BoardMap.compileEditorSave(
            baseSnapshot = baseSnapshot,
            baseBlobs = baseBlobs,
            currentSnapshot = latestSnapshot,
            currentBlobs = latestBlobs,
            availableAssets = availableAssets,
            availableIcons = availableIcons,
            req = request,
        )
        outcome = compiled
        when (compiled) {
            is MapEditSaveOutcome.Applied -> compiled.ops.takeIf { it.isNotEmpty() }
            MapEditSaveOutcome.ConfirmGridSnap,
            is MapEditSaveOutcome.Conflict,
            is MapEditSaveOutcome.Rejected,
            -> null
        }
    }
    return when (val finalOutcome = outcome) {
        MapEditSaveOutcome.ConfirmGridSnap -> BoardMapSaveAck(
            requestId = request.requestId,
            status = "confirmGridSnap",
            targetMode = targetMode,
        )
        is MapEditSaveOutcome.Applied -> BoardMapSaveAck(
            requestId = request.requestId,
            status = "ok",
            message = "",
            createdIds = finalOutcome.createdUnitIds,
            targetMode = targetMode,
        )
        is MapEditSaveOutcome.Conflict -> BoardMapSaveAck(
            requestId = request.requestId,
            status = "conflict",
            message = finalOutcome.reason,
            targetMode = targetMode,
        )
        is MapEditSaveOutcome.Rejected -> BoardMapSaveAck(
            requestId = request.requestId,
            status = "rejected",
            message = finalOutcome.reason,
            targetMode = targetMode,
        )
        null -> BoardMapSaveAck(
            requestId = request.requestId,
            status = "rejected",
            message = "保存失败",
            targetMode = targetMode,
        )
    }
}

private fun splitSafeStatePath(path: String): List<String>? {
    val parts = path.trim().split('.')
    if (parts.isEmpty() || parts.size > 8) return null
    if (parts.any { it.isBlank() || it in BoardIdentifiers.RESERVED_JS_KEYS || BoardStateFilter.isSecretKey(it) }) return null
    return parts
}

private fun readJsonAtPath(root: JsonObject, parts: List<String>): JsonElement? {
    var cur: JsonElement = root
    for (seg in parts) {
        val obj = cur as? JsonObject ?: return null
        cur = obj[seg] ?: return null
    }
    return cur
}

private fun wrapJsonPatch(parts: List<String>, leaf: JsonElement): JsonObject {
    var cur: JsonElement = leaf
    for (i in parts.indices.reversed()) {
        cur = JsonObject(mapOf(parts[i] to cur))
    }
    return cur as JsonObject
}

private fun isHiddenStateRow(obj: JsonObject): Boolean {
    if ((obj["hiddenEntity"] as? JsonPrimitive)?.booleanOrNull == true) return true
    if ((obj["hiddenItem"] as? JsonPrimitive)?.booleanOrNull == true) return true
    if ((obj["hiddenOnly"] as? JsonPrimitive)?.booleanOrNull == true) return true
    val hidden = obj["hidden"] as? JsonPrimitive
    if (hidden != null && !hidden.isString && hidden.booleanOrNull == true) return true
    return false
}

/**
 * Builds a single-field patch for one row identified by unique string `id` inside an authoritative state array.
 * Rejects missing/duplicate IDs and reserved/secret keys so player-projected edits never clobber hidden rows or fields.
 */
internal fun compilePatchItemOp(
    state: JsonObject,
    arrayPath: String,
    rowId: String,
    field: String,
    value: JsonElement,
): BoardOp.StateMerge? {
    val parts = splitSafeStatePath(arrayPath) ?: return null
    val cleanField = field.trim()
    if (cleanField.isEmpty() || cleanField == "id" || cleanField.startsWith("_") ||
        cleanField in BoardIdentifiers.RESERVED_JS_KEYS ||
        BoardStateFilter.isSecretKey(cleanField) ||
        cleanField == "hiddenEntity" || cleanField == "hiddenItem" || cleanField == "hiddenOnly"
    ) return null
    val arr = readJsonAtPath(state, parts) as? JsonArray ?: return null
    val matches = arr.indices.filter { idx ->
        val obj = arr[idx] as? JsonObject ?: return@filter false
        (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content == rowId
    }
    if (matches.size != 1) return null
    val targetIdx = matches[0]
    val oldRow = arr[targetIdx] as JsonObject
    if (oldRow[cleanField] == value) return null
    val updatedRow = JsonObject(oldRow + (cleanField to value))
    val updatedArr = JsonArray(arr.mapIndexed { idx, el -> if (idx == targetIdx) updatedRow else el })
    return BoardOp.StateMerge(wrapJsonPatch(parts, updatedArr))
}

/**
 * Atomically advances an initiative active pointer (numeric index or string row ID) and optionally increments/decrements
 * a round counter on wrap-around, skipping hidden rows in non-GM view.
 */
internal fun compileAdvanceTurnOp(
    state: JsonObject,
    entriesPath: String,
    activePath: String,
    roundPath: String?,
    delta: Int,
    revealHidden: Boolean,
): BoardOp.StateMerge? {
    if (delta == 0) return null
    val step = if (delta > 0) 1 else -1
    val entryParts = splitSafeStatePath(entriesPath) ?: return null
    val activeParts = splitSafeStatePath(activePath) ?: return null
    val roundParts = roundPath?.takeIf { it.isNotBlank() }?.let { splitSafeStatePath(it) ?: return null }
    val entries = readJsonAtPath(state, entryParts) as? JsonArray ?: return null
    if (entries.isEmpty()) return null
    val visibleIndices = if (revealHidden) {
        entries.indices.toList()
    } else {
        entries.indices.filter { idx ->
            val obj = entries[idx] as? JsonObject
            obj == null || !isHiddenStateRow(obj)
        }
    }
    if (visibleIndices.isEmpty()) return null

    val curActive = readJsonAtPath(state, activeParts) as? JsonPrimitive
    val byId = curActive != null && curActive.isString && curActive.content.isNotBlank()
    val curVisiblePos = if (byId) {
        val wantedId = curActive!!.content
        visibleIndices.indexOfFirst { idx ->
            ((entries[idx] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull == wantedId
        }.let { if (it >= 0) it else 0 }
    } else {
        val curIndex = curActive?.intOrNull ?: 0
        visibleIndices.indexOf(curIndex).let { if (it >= 0) it else 0 }
    }
    val rawNextPos = curVisiblePos + step
    val wrappedForward = rawNextPos >= visibleIndices.size
    val wrappedBackward = rawNextPos < 0
    val nextPos = ((rawNextPos % visibleIndices.size) + visibleIndices.size) % visibleIndices.size
    val nextEntryIdx = visibleIndices[nextPos]
    val nextActiveValue: JsonPrimitive = if (byId) {
        val nextId = ((entries[nextEntryIdx] as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
            ?: nextEntryIdx.toString()
        JsonPrimitive(nextId)
    } else {
        JsonPrimitive(nextEntryIdx)
    }

    var patch = wrapJsonPatch(activeParts, nextActiveValue)
    if (roundParts != null && (wrappedForward || wrappedBackward)) {
        val curRound = (readJsonAtPath(state, roundParts) as? JsonPrimitive)?.intOrNull ?: 1
        val nextRound = (curRound + if (wrappedForward) 1 else -1).coerceAtLeast(1)
        patch = patch.mergePatch(wrapJsonPatch(roundParts, JsonPrimitive(nextRound)))
    }
    return BoardOp.StateMerge(patch)
}

/** Filters namespaced corkboard position keys (`cb:<path>:<noteId>`) so hidden/omitted note IDs never leak to player WebView. */
internal fun filterLocalForViewer(
    local: Map<String, JsonObject>,
    viewerState: JsonObject,
    revealHidden: Boolean,
    omittedEntityIds: Set<String>,
): JsonObject {
    if (revealHidden || local.isEmpty()) return JsonObject(local)
    val visibleIds = HashSet<String>()
    fun collectIds(el: JsonElement) {
        when (el) {
            is JsonArray -> el.forEach(::collectIds)
            is JsonObject -> {
                (el["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(visibleIds::add)
                (el["entityId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(visibleIds::add)
                el.forEach { (k, v) ->
                    if (k == "_entities" && v is JsonObject) visibleIds.addAll(v.keys)
                    collectIds(v)
                }
            }
            else -> Unit
        }
    }
    collectIds(viewerState)
    val filtered = local.mapValues { (_, panelObj) ->
        JsonObject(
            panelObj.filterKeys { key ->
                if (!key.startsWith("cb:")) return@filterKeys true
                val noteId = key.removePrefix("cb:").substringAfter(':', "")
                noteId.isNotEmpty() && noteId !in omittedEntityIds && noteId in visibleIds
            }
        )
    }
    return JsonObject(filtered)
}

fun boardPayload(
    view: BoardView,
    mode: BoardMode,
    vars: Map<String, String>,
    labels: Map<String, String>,
    panelId: String? = null,
    trayView: String = "auto",
    recentDice: JsonArray = JsonArray(emptyList()),
    powerSaveMode: Boolean = false,
): JsonObject {
    val revealHidden = view.settings.revealHidden
    val filtered = BoardStateFilter.filterForViewer(
        state = view.snapshot.state,
        revealHidden = revealHidden,
        emitRedactedFlags = true,
    )
    val viewerState = BoardMap.fogFilterState(
        snapshot = view.snapshot,
        blobs = view.blobs,
        state = filtered.state,
        revealHidden = revealHidden,
        omittedEntityIds = filtered.omittedEntityIds,
    )
    val viewerLocal = filterLocalForViewer(
        local = view.layout.local,
        viewerState = viewerState,
        revealHidden = revealHidden,
        omittedEntityIds = filtered.omittedEntityIds,
    )
    return JsonObject(
        mapOf(
            "mode" to JsonPrimitive(mode.wire),
            "boardId" to JsonPrimitive(view.board.id),
            "panelId" to (panelId?.let(::JsonPrimitive) ?: JsonNull),
            "revisionId" to (view.revision?.id?.let(::JsonPrimitive) ?: JsonNull),
            "parentRevisionId" to (view.revision?.parentRevisionId?.let(::JsonPrimitive) ?: JsonNull),
            "revisionSource" to (view.revision?.source?.let(::JsonPrimitive) ?: JsonNull),
            "trayView" to JsonPrimitive(trayView),
            "revealHidden" to JsonPrimitive(revealHidden),
            "ambientEnabled" to JsonPrimitive(view.settings.ambientEnabled && !powerSaveMode),
            "dice" to recentDice,
            "panels" to JsonArray(view.displayPanels().map { p ->
                val projectedContent = if (!revealHidden && p.type == BoardPanelType.COMPONENT) {
                    BoardMap.projectMapForViewer(p.content, revealHidden = false)
                } else {
                    p.content
                }
                val projectedDock = if (!revealHidden && p.type == BoardPanelType.COMPONENT && p.dock != null) {
                    BoardMap.projectMapForViewer(p.dock, revealHidden = false)
                } else {
                    p.dock
                }
                JsonObject(
                    mapOf(
                        "id" to JsonPrimitive(p.id),
                        "title" to JsonPrimitive(p.title),
                        "type" to JsonPrimitive(p.type.name),
                        "content" to JsonPrimitive(projectedContent),
                        "dock" to (projectedDock?.let(::JsonPrimitive) ?: JsonNull),
                        "pinned" to JsonPrimitive(p.pinned),
                        "collapsed" to JsonPrimitive(p.collapsed),
                        "background" to JsonPrimitive(p.background),
                        "bare" to JsonPrimitive(p.bare),
                        "dockOnly" to JsonPrimitive(p.dockOnly),
                        "tray" to JsonPrimitive(p.tray),
                        "presetId" to (p.presetId?.let(::JsonPrimitive) ?: JsonNull),
                        "userLocked" to JsonPrimitive(p.userLocked),
                    )
                )
            }),
            "state" to viewerState,
            "theme" to view.snapshot.theme,
            "vars" to JsonObject(vars.mapValues { JsonPrimitive(it.value) }),
            "labels" to JsonObject(labels.mapValues { JsonPrimitive(it.value) }),
            "local" to viewerLocal,
        )
    )
}

/** Resolves Material You base colors + AMOLED mode + selected skin + board theme overrides. */
@Composable
fun rememberBoardVars(view: BoardView): ResolvedBoardThemeVars {
    val colorScheme = MaterialTheme.colorScheme
    val isDark = colorScheme.background.luminance() < 0.5f
    val amoledDarkMode by rememberAmoledDarkMode()
    val amoledStrong = LocalAmoledStrong.current
    val mode = when {
        !isDark -> BoardThemeMode.LIGHT
        amoledStrong -> BoardThemeMode.AMOLED_STRONG
        amoledDarkMode -> BoardThemeMode.AMOLED
        else -> BoardThemeMode.DARK
    }
    val presetRegistry: BoardPresetRegistry = koinInject()
    val catalog by presetRegistry.catalog.collectAsState()
    LaunchedEffect(presetRegistry) { presetRegistry.ensureLoaded() }
    val baseVars = remember(colorScheme) { colorScheme.boardVars() }
    val skinId = BoardSkinResolver.skinIdOf(view.snapshot.theme)
    val skin = catalog.resolveSkin(skinId)?.spec
    return remember(baseVars, skin, mode, view.snapshot.theme) {
        BoardSkinResolver.resolve(baseVars, skin, mode, view.snapshot.theme)
    }
}

private fun Color.hex(): String = String.format("#%06X", toArgb() and 0xFFFFFF)

/** App colors handed to panels as CSS variables so they follow light, dark and AMOLED switches. */
fun ColorScheme.boardVars(): Map<String, String> {
    val isDark = background.luminance() < 0.5f
    return mapOf(
        "--rk-bg" to background.hex(),
        "--rk-surface-low" to surfaceContainerLow.hex(),
        "--rk-surface" to surfaceContainer.hex(),
        "--rk-surface-2" to surfaceContainerHigh.hex(),
        "--rk-surface-highest" to surfaceContainerHighest.hex(),
        "--rk-fg" to onSurface.hex(),
        "--rk-muted" to onSurfaceVariant.hex(),
        "--rk-border" to outlineVariant.hex(),
        "--rk-accent" to primary.hex(),
        "--rk-accent-2" to secondary.hex(),
        "--rk-accent-3" to tertiary.hex(),
        "--rk-accent-soft" to primaryContainer.hex(),
        "--rk-on-accent" to onPrimary.hex(),
        "--rk-ok" to if (isDark) "#34D399" else "#15803D",
        "--rk-warn" to if (isDark) "#FBBF24" else "#B45309",
        "--rk-info" to if (isDark) "#60A5FA" else "#1D4ED8",
        "--rk-danger" to error.hex(),
        "--rk-is-dark" to if (isDark) "1" else "0",
    )
}

/**
 * Detects a double tap that no child consumed, without delaying single taps (it never consumes).
 */
@Composable
fun Modifier.boardDoubleTap(enabled: Boolean, onDoubleTap: () -> Unit): Modifier {
    if (!enabled) return this
    val config = LocalViewConfiguration.current
    return pointerInput(Unit) {
        var lastUp = 0L
        var lastX = 0f
        var lastY = 0f
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            val up = waitForUpOrCancellation(PointerEventPass.Main)
            if (up == null || down.isConsumed || up.isConsumed || up.uptimeMillis - down.uptimeMillis > config.longPressTimeoutMillis) {
                lastUp = 0L
                return@awaitEachGesture
            }
            val near = kotlin.math.abs(up.position.x - lastX) < config.touchSlop * 4 &&
                kotlin.math.abs(up.position.y - lastY) < config.touchSlop * 4
            if (lastUp != 0L && up.uptimeMillis - lastUp < config.doubleTapTimeoutMillis && near) {
                lastUp = 0L
                onDoubleTap()
            } else {
                lastUp = up.uptimeMillis
                lastX = up.position.x
                lastY = up.position.y
            }
        }
    }
}
