package me.rerere.rikkihub.ui.pages.chat.board

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.model.CollaborationMode
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import me.rerere.rikkihub.utils.getActivity
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowExpand01
import me.rerere.hugeicons.stroke.ArrowShrink01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.DashboardSquare02
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardBackgroundMode
import me.rerere.rikkihub.data.board.BoardDetent
import me.rerere.rikkihub.data.board.BoardDiceBridge
import me.rerere.rikkihub.data.board.BoardDockLayout
import me.rerere.rikkihub.data.board.BoardDockStyle
import me.rerere.rikkihub.data.board.BoardMediaGenNotice
import me.rerere.rikkihub.data.board.BoardMode
import me.rerere.rikkihub.data.board.BoardKind
import me.rerere.rikkihub.data.board.boardPayload
import me.rerere.rikkihub.data.board.displayPanels
import me.rerere.rikkihub.data.board.dockEligiblePanels
import me.rerere.rikkihub.data.board.hasCustomDockContent
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.data.board.BoardSafeCss
import me.rerere.rikkihub.data.board.BoardTemplate
import me.rerere.rikkihub.data.board.BoardTemplates
import me.rerere.rikkihub.data.board.ResolvedBoardThemeVars
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.BoardView
import me.rerere.rikkihub.data.repository.boardKind
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.utils.openUrl
import org.koin.compose.koinInject
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.readingLuminance
import androidx.compose.runtime.CompositionLocalProvider
import me.rerere.rikkihub.ui.pages.chat.canReadOn
import me.rerere.rikkihub.ui.pages.chat.compositeBound
import kotlin.math.ceil

@Composable
internal fun boardLabels(): Map<String, String> = mapOf(
    "empty" to stringResource(R.string.board_no_panels),
    "pin" to stringResource(R.string.board_pin),
    "expand" to stringResource(R.string.board_expand),
    "component" to stringResource(R.string.board_badge_component),
    "free" to stringResource(R.string.board_badge_free),
    "details" to stringResource(R.string.board_label_details),
    "secretLabel" to stringResource(R.string.board_label_secret),
    "redacted" to stringResource(R.string.board_label_redacted),
    "pendingImage" to stringResource(R.string.board_label_pending_image),
    "generating" to stringResource(R.string.board_label_generating),
    "mapGrid" to stringResource(R.string.board_label_map_grid),
    "mapRecenter" to stringResource(R.string.board_label_map_recenter),
    "mapFrom" to stringResource(R.string.board_label_map_from),
    "mapUnsupported" to stringResource(R.string.board_label_map_unsupported),
    "mapMeasure" to stringResource(R.string.board_label_map_measure),
    "mapMeasureHint" to stringResource(R.string.board_label_map_measure_hint),
    "mapMeasureNext" to stringResource(R.string.board_label_map_measure_next),
    "mapMeasureUndo" to stringResource(R.string.board_label_map_measure_undo),
    "mapMeasureClear" to stringResource(R.string.board_label_map_measure_clear),
    "mapMeasureExit" to stringResource(R.string.board_label_map_measure_exit),
    "mapEdit" to stringResource(R.string.board_label_map_edit),
    "mapEnterChild" to stringResource(R.string.board_label_map_enter_child),
    "mapPresent" to stringResource(R.string.board_label_map_present),
    "mapFogEditGuard" to stringResource(R.string.board_label_map_fog_edit_guard),
    "mapEnableGm" to stringResource(R.string.board_label_map_enable_gm),
    "mapUndo" to stringResource(R.string.board_label_map_undo),
    "mapRedo" to stringResource(R.string.board_label_map_redo),
    "mapGridSettings" to stringResource(R.string.board_label_map_grid_settings),
    "mapTerrainLock" to stringResource(R.string.board_label_map_terrain_lock),
    "mapExport" to stringResource(R.string.board_label_map_export),
    "mapDiscardConfirm" to stringResource(R.string.board_label_map_discard_confirm),
    "mapContinueEdit" to stringResource(R.string.board_label_map_continue_edit),
    "mapDiscard" to stringResource(R.string.board_label_map_discard),
    "mapForceOverwrite" to stringResource(R.string.board_label_map_force_overwrite),
    "mapConvertConfirm" to stringResource(R.string.board_label_map_convert_confirm),
    "mapConvertBounds" to stringResource(R.string.board_label_map_convert_bounds),
    "mapConvertCenters" to stringResource(R.string.board_label_map_convert_centers),
    "mapConvertSnap" to stringResource(R.string.board_label_map_convert_snap),
    "mapConvertSaveSnap" to stringResource(R.string.board_label_map_convert_save_snap),
    "mapConvertResize" to stringResource(R.string.board_label_map_convert_resize),
    "mapConvertFog" to stringResource(R.string.board_label_map_convert_fog),
    "mapConvertGridLimit" to stringResource(R.string.board_label_map_convert_grid_limit),
    "mapConvertNoCenter" to stringResource(R.string.board_label_map_convert_no_center),
    "mapConvertZoneError" to stringResource(R.string.board_label_map_convert_zone_error),
    "mapConvertMarkerError" to stringResource(R.string.board_label_map_convert_marker_error),
    "mapConvertRouteError" to stringResource(R.string.board_label_map_convert_route_error),
    "mapConvertLimit" to stringResource(R.string.board_label_map_convert_limit),
    "mapConvertFree" to stringResource(R.string.board_label_map_convert_free),
    "mapZoneName" to stringResource(R.string.board_label_map_zone_name),
    "mapMarkerProps" to stringResource(R.string.board_label_map_marker_props),
    "cancel" to stringResource(R.string.cancel),
    "done" to stringResource(R.string.board_label_done),
    "saving" to stringResource(R.string.board_label_saving),
    "confirm" to stringResource(R.string.confirm),
    "flip" to stringResource(R.string.board_label_flip),
    "front" to stringResource(R.string.board_label_front),
    "declassified" to stringResource(R.string.board_label_declassified),
    "nextTurn" to stringResource(R.string.board_label_next_turn),
    "round" to stringResource(R.string.board_label_round),
    "resetLayout" to stringResource(R.string.board_label_reset_layout),
    "replyPlaceholder" to stringResource(R.string.board_label_reply_placeholder),
    "fillReply" to stringResource(R.string.board_label_fill_reply),
    "noDice" to stringResource(R.string.board_label_no_dice),
    "locate" to stringResource(R.string.board_label_locate),
)

@Composable
private fun rememberPowerSaveMode(): Boolean {
    val context = LocalContext.current
    val powerManager = remember(context) { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }
    var powerSave by remember(powerManager) { mutableStateOf(powerManager?.isPowerSaveMode == true) }
    DisposableEffect(context, powerManager) {
        if (powerManager == null) return@DisposableEffect onDispose {}
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                powerSave = powerManager.isPowerSaveMode
            }
        }
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        runCatching { context.registerReceiver(receiver, filter) }
        powerSave = powerManager.isPowerSaveMode
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return powerSave
}

private fun ResolvedBoardThemeVars.nativeSurfaceColor(
    varKey: String,
    fallback: Color,
    hostIsDark: Boolean,
): Color {
    if (inheritHostColors) return fallback
    val argb = BoardSafeCss.parseHexArgb(vars[varKey]) ?: return fallback
    val color = Color(argb)
    return if ((color.luminance() < 0.5f) == hostIsDark) color else fallback
}

/** Behind the chat list, above the user's own background image (which it never replaces). */
@Composable
fun BoardBackgroundLayer(
    board: ChatBoard,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val view = if (LocalAmoledStrong.current) null else board.view?.takeIf { candidate ->
        candidate.settings.backgroundMode == BoardBackgroundMode.AMBIENT && candidate.snapshot.panels.any { it.background }
    }
    val opacity = view?.settings?.backgroundOpacity?.coerceIn(0.05f, 1f) ?: 0f
    val paper = LocalReadingColors.current
    val (veil, layered) = remember(paper, opacity) {
        if (paper == null || !paper.guard || opacity == 0f) return@remember Color.Transparent to paper
        // The live board can repaint anywhere between transparent, opaque black and opaque white.
        val alpha = ceil(opacity * 255f) / 255f
        val dimmest = Color.Black.copy(alpha = alpha).compositeBound(paper.minRgb, upper = false)
        val brightest = Color.White.copy(alpha = alpha).compositeBound(paper.maxRgb, upper = true)
        val worst = if (paper.dark) brightest else dimmest
        var low = 0
        var high = 255
        while (low < high) {
            val mid = (low + high) / 2
            val backdrop = paper.bg.copy(alpha = mid / 255f).compositeBound(worst, upper = paper.dark)
            if (paper.canReadOn(backdrop)) high = mid else low = mid + 1
        }
        val shade = paper.bg.copy(alpha = low / 255f)
        val min = shade.compositeBound(dimmest, upper = false)
        val max = shade.compositeBound(brightest, upper = true)
        shade to paper.copy(
            minRgb = min, maxRgb = max,
            minLuminance = min.readingLuminance(), maxLuminance = max.readingLuminance(),
        )
    }
    if (view != null) {
        val vars = rememberBoardVars(view).vars
        val labels = boardLabels()
        val powerSave = rememberPowerSaveMode()
        Box(modifier.fillMaxSize()) {
            BoardWebView(
                payload = remember(view, vars, powerSave, labels) {
                    boardPayload(view, BoardMode.BACKGROUND, vars, labels, powerSaveMode = powerSave)
                },
                paused = true,
                onMessage = {},
                modifier = Modifier.fillMaxSize().alpha(opacity),
            )
            if (veil.alpha > 0f) Box(Modifier.fillMaxSize().background(veil))
        }
    }
    CompositionLocalProvider(LocalReadingColors provides layered, content = content)
}

private val HandleHeight = 18.dp

/** Reaches 1 over the part of [from]..[to] that [x] has crossed. */
private fun ramp(x: Float, from: Float, to: Float): Float = ((x - from) / (to - from)).coerceIn(0f, 1f)

/** How far the sheet is between its detents, for the layers that draw it. */
/**
 * [full] is null while the sheet stops at the status bar (keyboard up): only its rubber band shows then, measured
 * against [reach], and nothing grows toward full screen.
 */
private class SheetGeometry(val floor: Float, val tray: Float?, val full: Float?, reach: Float, val height: Float, skipTray: Boolean) {
    /** 0 at the status bar's top, 1 at the mini canvas (or full screen when there is no mini canvas). */
    val openProgress = ramp(height, floor, tray ?: full ?: reach)

    /** 0 at the mini canvas (or the status bar's top when it is skipped), 1 at full screen. */
    val fullProgress = when {
        full == null -> 0f
        tray != null && !skipTray -> ramp(height, tray, full)
        else -> ramp(height, floor, full)
    }
    val surfaceAlpha = ramp(openProgress, 0f, 0.25f)
    val trayAlpha = if (tray == null || skipTray) 0f else ramp(openProgress, 0.15f, 0.6f) * (1f - ramp(fullProgress, 0.5f, 0.95f))
    val focusAlpha = if (tray == null || skipTray) ramp(fullProgress, 0.3f, 0.9f) else ramp(fullProgress, 0.5f, 0.95f)
}

private fun ChatBoard.sheetGeometry(): SheetGeometry {
    val detents = detents
    return SheetGeometry(
        floor = sheetFloorPx,
        tray = detents.firstOrNull { it.first == BoardDetent.TRAY }?.second,
        full = detents.firstOrNull { it.first == BoardDetent.FULL }?.second,
        reach = fullHeightPx,
        height = sheetHeightPx.floatValue,
        skipTray = sheetSkipsTray,
    )
}

/**
 * Moves the board sheet with vertical drags that start here. Taps and horizontal drags are left to children,
 * and a gesture a child already consumed (a button, a scroller) is never taken over.
 */
private fun Modifier.boardSheetDrag(board: ChatBoard, onDraggingChange: (Boolean) -> Unit = {}): Modifier = composed {
    // The finger is followed in the root's space: this node rides on the sheet it moves, so its own deltas would
    // shrink by however far the sheet has gone.
    val placed = remember { mutableStateOf<LayoutCoordinates?>(null) }
    onPlaced { placed.value = it }.pointerInput(board) {
        val slop = viewConfiguration.touchSlop
        fun rootY(local: Offset) = placed.value?.takeIf { it.isAttached }?.localToRoot(local)?.y ?: local.y
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val tracker = VelocityTracker()
            var lastY = rootY(down.position)
            tracker.addPosition(down.uptimeMillis, Offset(0f, lastY))
            var dragging = false
            var totalDx = 0f
            var totalDy = 0f
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val y = rootY(change.position)
                    val dy = y - lastY
                    lastY = y
                    change.historical.forEach { tracker.addPosition(it.uptimeMillis, Offset(0f, rootY(it.position))) }
                    tracker.addPosition(change.uptimeMillis, Offset(0f, y))
                    if (!change.pressed) {
                        if (dragging) {
                            dragging = false
                            // A gesture the system takes away (the status bar pulling the shade, say) ends in a
                            // release that comes already consumed: it goes back where it started.
                            board.endSheetDrag(tracker.calculateVelocity().y, cancelled = change.isConsumed)
                        }
                        break
                    }
                    if (dragging) {
                        change.consume()
                        board.dragSheet(dy)
                        continue
                    }
                    if (change.isConsumed) break
                    totalDx += change.positionChange().x
                    totalDy += dy
                    if (abs(totalDy) > slop && abs(totalDy) > abs(totalDx)) {
                        dragging = true
                        onDraggingChange(true)
                        change.consume()
                        board.beginSheetDrag()
                        board.dragSheet(totalDy)
                    } else if (abs(totalDx) > slop) {
                        break
                    }
                }
            } finally {
                if (dragging) board.endSheetDrag(0f, cancelled = true)
                onDraggingChange(false)
            }
        }
    }
}

@Composable
private fun detentLabel(detent: BoardDetent): String = stringResource(
    when (detent) {
        BoardDetent.HANDLE -> R.string.board_detent_handle
        BoardDetent.DOCK -> R.string.board_detent_dock
        BoardDetent.TRAY -> R.string.board_detent_tray
        BoardDetent.FULL -> R.string.board_detent_full
    }
)

/**
 * Detents HANDLE and DOCK of the board sheet: the status bar above the chat input and the thin handle it collapses to.
 * It lays out at the resting height, so the chat list moves only once a drag has settled, and draws at the live sheet
 * height, reaching up over the chat while the user drags. Buttons inside the bar take taps, a double tap on the bar's
 * blank area opens the full board, and vertical drags on the bar or the handle move the sheet. The handle only drags.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BoardDock(
    board: ChatBoard,
    onFill: (String) -> Unit,
    onSend: (String) -> Unit,
    onCopy: (String) -> Unit,
    onBoundsChange: (Rect?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val view = board.view
    val clearMeasures = {
        board.dockBoundsOnScreen = null
        onBoundsChange(null)
        board.handleHeightPx = 0f
        board.dockRestHeightPx = null
        // A stale resting height keeps the transparent dismiss layer over the chat after unbinding.
        board.syncRest(animate = false)
    }
    DisposableEffect(Unit) { onDispose { clearMeasures() } }
    if (view == null || board.inPane) {
        LaunchedEffect(Unit) { clearMeasures() }
        return
    }
    // Changes made while the board is on screen (tray, full or float) were seen as they happened.
    LaunchedEffect(view.revision?.id, board.detent, board.floatPanelId) {
        if (board.seenRevisionId == null || !board.detent.isRest || board.floatPanelId != null) {
            board.markSeen()
        }
    }
    LaunchedEffect(view.board.id, view.revision?.id) {
        board.resetDockMetricsForRevision()
    }
    if (!view.settings.dockEnabled) {
        LaunchedEffect(Unit) { clearMeasures() }
        return
    }

    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val panels = remember(view) { view.displayPanels() }
    val dockPanels = remember(panels) { panels.dockEligiblePanels() }
    val hasCustomDock = remember(dockPanels) { dockPanels.hasCustomDockContent() }
    val imeVisible = WindowInsets.isImeVisible && board.tabletHost?.rightFocused != true
    val dot = board.hasUpdate

    val availableHeightDp = if (board.sheetAvailableHeightPx > 0f) {
        with(density) { board.sheetAvailableHeightPx.toDp().value }
    } else {
        configuration.screenHeightDp.toFloat()
    }
    val dockCapDp = BoardDockLayout.resolveDockCapDp(view.settings, availableHeightDp)
    val dockHeightDp = if (dockPanels.isEmpty()) {
        null
    } else {
        BoardDockLayout.resolveDockHeightDp(
            settings = view.settings,
            theme = view.snapshot.theme,
            availableHeightDp = availableHeightDp,
            measuredHeightDp = board.dockHeightDp,
            requestedHeightDp = board.dockRequestedHeightDp,
            hasContent = board.dockHasContent,
            pendingFrames = board.dockPendingFrames,
            hasCustomDockContent = hasCustomDock,
        )
    }
    val handlePx = with(density) { HandleHeight.toPx() }
    val dockPx = dockHeightDp?.let { with(density) { it.dp.toPx() } }
    val topPx = dockPx ?: handlePx

    SideEffect {
        board.density = density.density
        board.handleHeightPx = handlePx
        board.dockRestHeightPx = dockPx
        board.updateIme(imeVisible)
    }
    // The first measure of a board places the sheet; later changes (content resize, keyboard) animate it.
    var placed by remember(view.board.id) { mutableStateOf(false) }
    LaunchedEffect(view.board.id, board.restDetent, handlePx, dockPx, board.sheetAnimating) {
        board.syncRest(animate = placed)
        placed = true
    }

    val restPx = if (board.restDetent == BoardDetent.DOCK && dockPx != null) dockPx else handlePx
    val laidOutPx = remember(view.board.id) { Animatable(restPx) }
    LaunchedEffect(restPx) { laidOutPx.animateTo(restPx, BoardSheetSpring) }

    val dockStyle = BoardDockLayout.parseDockStyle(view.snapshot.theme)
    val lines = view.settings.dockMaxLines.coerceIn(0, 3)
    val resolvedTheme = rememberBoardVars(view)
    val baseVars = resolvedTheme.vars
    val vars = remember(baseVars, lines, dockCapDp, dockStyle) {
        baseVars + mapOf(
            "--rk-dock-lines" to lines.toString(),
            "--rk-dock-cap" to "${dockCapDp.coerceAtLeast(BoardDockLayout.MIN_HEIGHT_DP)}px",
            "--rk-dock-style" to dockStyle.name.lowercase(),
        )
    }
    val labels = boardLabels()

    val openMiniLabel = stringResource(R.string.board_tray_open)
    val expandDockLabel = stringResource(R.string.board_dock_expand)
    val collapseDockLabel = stringResource(R.string.board_collapse_dock)
    val fullScreenLabel = stringResource(R.string.board_tray_fullscreen)
    val stateLabel = detentLabel(board.detent)

    val dockCallbacks = remember(board) {
        object : DockGestureCallbacks {
            override fun onVerticalDragStart(downRawY: Float) = board.beginSheetDrag()
            override fun onVerticalDragDelta(deltaYPx: Float) = board.dragSheet(deltaYPx)
            override fun onVerticalDragEnd(velocityYPxPerSec: Float, cancelled: Boolean) =
                board.endSheetDrag(velocityYPxPerSec, cancelled)
        }
    }
    val revealOf = { height: Float -> if (dockPx == null) 0f else ramp(ramp(height, handlePx, dockPx), 0f, 0.4f) }
    val handleShown by remember(board, handlePx, dockPx) {
        derivedStateOf { dockPx == null || board.sheetHeightPx.floatValue <= handlePx + 1f }
    }
    var handleDragging by remember { mutableStateOf(false) }
    val cueAccent = board.sheetDragging && board.sheetProjected != board.sheetDragStart

    val shape = when (dockStyle) {
        BoardDockStyle.PILL -> RoundedCornerShape(if ((dockHeightDp ?: 0) <= 56) 22.dp else 16.dp)
        BoardDockStyle.GLASS -> RoundedCornerShape(16.dp)
        BoardDockStyle.BARE -> RoundedCornerShape(12.dp)
        BoardDockStyle.CARD -> RoundedCornerShape(14.dp)
    }
    val horizontalPad = if (dockStyle == BoardDockStyle.PILL) AppSpacing.md else AppSpacing.xs
    val containerModifier = when (dockStyle) {
        BoardDockStyle.BARE -> Modifier.clip(shape)
        BoardDockStyle.PILL -> Modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f))
            .border(0.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.22f), shape)
        BoardDockStyle.GLASS -> Modifier
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.88f),
                        MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.74f),
                    )
                )
            )
            .border(0.75.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f), shape)
        BoardDockStyle.CARD -> Modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f))
            .border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), shape)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val laidOut = laidOutPx.value.roundToInt()
                val drawn = board.sheetHeightPx.floatValue.coerceIn(handlePx, topPx).roundToInt()
                val maxSheetPx = BoardDockLayout.WIDE_SHEET_MAX_WIDTH_DP.dp.roundToPx()
                val sheetWidth = constraints.maxWidth.coerceAtMost(maxSheetPx)
                val placeable = measurable.measure(
                    Constraints(minWidth = sheetWidth, maxWidth = sheetWidth, minHeight = drawn, maxHeight = drawn)
                )
                val xOffset = ((constraints.maxWidth - placeable.width) / 2).coerceAtLeast(0)
                layout(constraints.maxWidth, laidOut) { placeable.place(xOffset, laidOut - drawn) }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    val pos = coords.positionOnScreen()
                    if (pos.x.isFinite() && pos.y.isFinite()) {
                        val rect = Rect(pos.x, pos.y, pos.x + coords.size.width, pos.y + coords.size.height)
                        board.dockBoundsOnScreen = rect
                        onBoundsChange(rect)
                    }
                }
                .semantics {
                    stateDescription = stateLabel
                    customActions = buildList {
                        if (dockPx != null && board.detent == BoardDetent.HANDLE) {
                            add(CustomAccessibilityAction(expandDockLabel) { board.chooseDockCollapsed(false); true })
                        }
                        if (dockPx != null && board.detent == BoardDetent.DOCK) {
                            add(CustomAccessibilityAction(collapseDockLabel) { board.chooseDockCollapsed(true); true })
                        }
                        add(CustomAccessibilityAction(openMiniLabel) { board.openTray(); true })
                        add(CustomAccessibilityAction(fullScreenLabel) { board.open(); true })
                    }
                },
        ) {
            if (dockPanels.isNotEmpty() && dockCapDp >= BoardDockLayout.MIN_HEIGHT_DP) {
                // While the panels evaluate empty the web view stays mounted at 0dp, so a later state update or a late
                // frame brings the status bar back on its own.
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = revealOf(board.sheetHeightPx.floatValue) }
                        .padding(horizontal = horizontalPad)
                        .then(if (dockPx != null) containerModifier else Modifier),
                ) {
                    val recentDice = remember(board.currentMessages) { BoardDiceBridge.extractRecentRolls(board.currentMessages) }
                    val powerSave = rememberPowerSaveMode()
                    BoardWebView(
                        board = board,
                        payload = remember(view, vars, recentDice, powerSave) {
                            boardPayload(view, BoardMode.DOCK, vars, labels, recentDice = recentDice, powerSaveMode = powerSave)
                        },
                        paused = false,
                        updating = board.maintaining,
                        dockGestureCallbacks = dockCallbacks,
                        onMessage = { board.handle(it, BoardMode.DOCK, onFill, onSend, onCopy) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .wrapContentHeight(Alignment.Top, unbounded = true)
                            .height((dockHeightDp ?: 0).dp),
                    )
                    if (dockPx != null) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 3.dp)
                                .size(width = if (cueAccent) 40.dp else 28.dp, height = 2.5.dp)
                                .background(
                                    when {
                                        cueAccent -> MaterialTheme.colorScheme.primary
                                        dockStyle == BoardDockStyle.BARE -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
                                        else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
                                    },
                                    CircleShape,
                                )
                        )
                        Box(Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 4.dp)) {
                            if (board.maintaining) UpdatingMark()
                            else if (board.stale) StaleMark()
                            else if (dot) UpdateDot()
                        }
                    }
                }
            }
            if (handleShown || handleDragging) {
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(HandleHeight)
                        .graphicsLayer { alpha = 1f - revealOf(board.sheetHeightPx.floatValue) }
                        .boardSheetDrag(board) { handleDragging = it },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(width = if (cueAccent) 44.dp else 34.dp, height = 3.dp)
                            .background(
                                if (cueAccent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f),
                                CircleShape,
                            )
                    )
                    if (board.maintaining) UpdatingMark(Modifier.padding(start = 6.dp))
                    else if (board.stale) StaleMark(Modifier.padding(start = 6.dp))
                    else if (dot) UpdateDot(Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

/**
 * Detents TRAY and FULL of the board sheet, over the whole chat page: the mini canvas rising from the status bar and
 * the full board, one surface whose height follows the sheet. The mini canvas crossfades into the full board near the
 * top. The mini canvas header, the full board's top strip and its bottom bar drag the sheet; back, the scrim, ✕ or a
 * blank double tap return to the resting detent.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BoardSheetLayer(
    board: ChatBoard,
    onFill: (String) -> Unit,
    onSend: (String) -> Unit,
    onCopy: (String) -> Unit,
    onActiveChange: (Boolean) -> Unit = {},
    onOpenSteward: () -> Unit = {},
    onOpenCollaboration: () -> Unit = {},
    recipient: String = "",
) {
    val host = LocalTabletBoardHost.current
    val sourceChanged = stringResource(R.string.board_source_changed)
    val editorLost = stringResource(R.string.board_editor_lost)
    SideEffect {
        board.recipient = recipient
        board.sourceChangedMessage = sourceChanged
        board.editorLostMessage = editorLost
    }
    host?.Bind(board) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            BoardFocusContent(
                board = board,
                widthPx = constraints.maxWidth.toFloat(),
                heightPx = constraints.maxHeight.toFloat(),
                pullDownCallbacks = null,
                onFill = onFill,
                onSend = onSend,
                onCopy = onCopy,
                onOpenSteward = onOpenSteward,
                pane = host,
            )
            BoardFloatWindow(board, onFill, onSend, onCopy, inPane = true)
        }
    }
    val view = board.view
    val density = LocalDensity.current
    val imeVisible = WindowInsets.isImeVisible && board.tabletHost?.rightFocused != true
    val statusBarTopPx = WindowInsets.statusBars.getTop(density).toFloat()
    val raised = !board.inPane && board.sheetRaised
    LaunchedEffect(board, view?.board?.id, view?.resolvedPath, view?.settings?.revealHidden) {
        if (view != null) board.observePresentation(view)
    }

    LaunchedEffect(raised) { onActiveChange(raised) }
    DisposableEffect(Unit) { onDispose { onActiveChange(false) } }

    // Another board (or none) under an open sheet drops it back to rest at once. A board made from the full board's
    // create pane keeps the full board open on it.
    var shownBoardId by remember { mutableStateOf(view?.board?.id) }
    LaunchedEffect(view?.board?.id) {
        val id = view?.board?.id
        if (shownBoardId != null && id != shownBoardId) {
            board.resetSheet()
            if (id == null && board.inPane) host?.onClose?.invoke()
        }
        shownBoardId = id
    }
    LaunchedEffect(board.designedBoard, view?.board?.id, view?.revision?.id, board.conversationId, imeVisible) {
        val (conversationId, boardId) = board.designedBoard ?: return@LaunchedEffect
        if (conversationId != board.conversationId) board.designedBoard = null
        else if (boardId == view?.board?.id && !imeVisible) {
            val panelId = board.pendingPanelId
            if (panelId != null && view.snapshot.panels.none { it.id == panelId } && board.addedRevisionId != view.revision?.id) {
                return@LaunchedEffect
            }
            board.designedBoard = null
            board.addedRevisionId = null
            board.showAddedPanel(board.panelDestination ?: BoardMode.FOCUS)
        }
    }
    LaunchedEffect(imeVisible, view?.settings?.dockCollapseWithIme) {
        if (!board.inPane && imeVisible && view?.settings?.dockCollapseWithIme == true && board.detent == BoardDetent.TRAY) board.closeSheet()
    }
    val backScope = rememberCoroutineScope()
    val backProgress = remember { Animatable(0f) }
    var backEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    var backResetJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(board.detent, board.sheetAnimating) {
        if (board.detent.isRest && !board.sheetAnimating) {
            backResetJob?.cancel()
            backProgress.snapTo(0f)
        }
    }

    val sheetCanTakeBack = !board.inPane && !board.detent.isRest && board.floatPanelId == null && board.activeEntityId == null && board.activeLightbox == null
    val focusEditorBack = sheetCanTakeBack && board.focusMapEditingActive && board.detent == BoardDetent.FULL
    PredictiveBackHandler(enabled = sheetCanTakeBack && !focusEditorBack) { progressFlow ->
        backResetJob?.cancel()
        var sawProgress = false
        try {
            progressFlow.collect { event ->
                val blocked = board.floatPanelId != null ||
                    board.activeEntityId != null ||
                    board.activeLightbox != null ||
                    board.detent.isRest ||
                    (board.focusMapEditingActive && board.detent == BoardDetent.FULL)
                if (blocked) {
                    backProgress.snapTo(0f)
                } else {
                    sawProgress = true
                    backEdge = event.swipeEdge
                    backProgress.snapTo(event.progress.coerceIn(0f, 1f))
                }
            }
            if (board.floatPanelId != null || board.activeEntityId != null || board.activeLightbox != null || board.detent.isRest) {
                backProgress.snapTo(0f)
            } else if (board.focusMapEditingActive && board.detent == BoardDetent.FULL) {
                backProgress.snapTo(0f)
                board.mapEditorBackTrigger++
            } else {
                board.closeSheet()
                if (sawProgress) {
                    backResetJob = backScope.launch { backProgress.animateTo(0f, tween(160)) }
                } else {
                    backProgress.snapTo(0f)
                }
            }
        } catch (e: CancellationException) {
            backResetJob = backScope.launch { backProgress.animateTo(0f, BoardSheetSpring) }
            throw e
        }
    }
    BackHandler(enabled = focusEditorBack) {
        board.mapEditorBackTrigger++
    }
    val toaster = LocalToaster.current
    val mediaGenUnavailable = stringResource(R.string.board_media_gen_unavailable)
    LaunchedEffect(board.mediaGenNoticeCount) {
        if (board.mediaGenNoticeCount > 0) {
            toaster.show(mediaGenUnavailable, type = ToastType.Info)
        }
    }
    val coordinatorNotice by (board.mediaGenNotices?.collectAsState() ?: remember { mutableStateOf(null) })
    val activeMediaGenNotice = board.mediaGenNotice ?: coordinatorNotice?.takeIf { it.boardId == view?.board?.id }
    LaunchedEffect(activeMediaGenNotice?.id) {
        val notice = activeMediaGenNotice ?: return@LaunchedEffect
        val toastType = when (notice.kind) {
            BoardMediaGenNotice.Kind.SUCCEEDED -> ToastType.Success
            BoardMediaGenNotice.Kind.FAILED,
            BoardMediaGenNotice.Kind.REJECTED,
            -> ToastType.Error
            BoardMediaGenNotice.Kind.NOT_CONFIGURED,
            BoardMediaGenNotice.Kind.CONFIGURED_MODEL_MISSING,
            -> ToastType.Warning
            BoardMediaGenNotice.Kind.STARTED,
            BoardMediaGenNotice.Kind.DUPLICATE,
            -> ToastType.Info
        }
        toaster.show(notice.message, type = toastType)
        board.clearMediaGenNotice(notice.id)
    }
    LaunchedEffect(board.mediaGenMessage) {
        val msg = board.mediaGenMessage?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        if (activeMediaGenNotice?.message != msg) {
            toaster.show(msg, type = ToastType.Info)
            board.mediaGenMessage = null
        }
    }

    val haptics = LocalHapticFeedback.current
    LaunchedEffect(board) {
        var last: BoardDetent? = null
        snapshotFlow { board.sheetProjected }.collect { projected ->
            if (last != null && projected != null && projected != last) {
                haptics.performHapticFeedback(
                    if (projected == BoardDetent.FULL) HapticFeedbackType.GestureThresholdActivate else HapticFeedbackType.SegmentTick
                )
            }
            last = projected
        }
    }

    var containerTopOnScreen by remember { mutableFloatStateOf(Float.NaN) }
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                val y = coords.positionOnScreen().y
                if (y.isFinite()) containerTopOnScreen = y
            },
    ) {
        if (board.inPane) return@BoxWithConstraints
        val containerPx = constraints.maxHeight.toFloat()
        val containerWidthPx = constraints.maxWidth.toFloat()
        val maxSheetWidthPx = with(density) { BoardDockLayout.WIDE_SHEET_MAX_WIDTH_DP.dp.toPx() }
        val trayWidthPx = containerWidthPx.coerceAtMost(maxSheetWidthPx)
        val rawDockBottomPx = board.dockBoundsOnScreen?.bottom
            ?.takeIf { containerTopOnScreen.isFinite() }
            ?.let { (it - containerTopOnScreen).coerceIn(0f, containerPx) }
        val dockBottomPx = rawDockBottomPx?.coerceAtLeast(containerPx * 0.45f) ?: containerPx
        // Hit-test cutoff stays at the real dock bottom when measured so exposed wide-screen scrim margins never cover chat input.
        val scrimBottomPx = rawDockBottomPx ?: dockBottomPx
        val availablePx = (dockBottomPx - statusBarTopPx).coerceAtLeast(with(density) { 180.dp.toPx() })
        val trayPx = with(density) {
            BoardDockLayout.resolveTrayHeightDp(view?.snapshot?.theme ?: JsonObject(emptyMap()), availablePx.toDp().value).dp.toPx()
        }.coerceIn(with(density) { 160.dp.toPx() }, availablePx)

        val contentPullCallbacks = remember(board) {
            object : DockGestureCallbacks {
                override fun onVerticalDragStart(downRawY: Float) = board.beginSheetDrag()
                override fun onVerticalDragDelta(deltaYPx: Float) = board.dragSheet(deltaYPx)
                override fun onVerticalDragEnd(velocityYPxPerSec: Float, cancelled: Boolean) =
                    board.endSheetDrag(velocityYPxPerSec, cancelled)
            }
        }

        SideEffect {
            board.density = density.density
            board.sheetAvailableHeightPx = availablePx
            board.trayHeightPx = trayPx
            board.fullHeightPx = dockBottomPx
        }
        LaunchedEffect(trayPx, dockBottomPx) { board.followOpenDetent() }

        val visible by remember(board) { derivedStateOf { board.sheetRaised } }
        var trayKept by remember(view?.board?.id) { mutableStateOf(false) }
        val trayWanted by remember(board) {
            derivedStateOf { board.sheetRaised && !board.sheetSkipsTray && board.detents.any { it.first == BoardDetent.TRAY } }
        }
        val focusWanted by remember(board) {
            derivedStateOf {
                val geometry = board.sheetGeometry()
                board.detent == BoardDetent.FULL ||
                    geometry.full != null && board.sheetHeightPx.floatValue > (geometry.tray ?: geometry.floor) + 1f
            }
        }
        if (!visible && !trayKept) return@BoxWithConstraints

        if (visible) {
            // Non-clickable visual dim over chat above the input bar (covers rounded corners and wide side margins).
            Box(
                Modifier
                    .layout { measurable, constraints ->
                        val h = scrimBottomPx.coerceIn(0f, containerPx).roundToInt()
                        val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, h))
                        layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, 0) }
                    }
                    .drawBehind {
                        val geometry = board.sheetGeometry()
                        val p = backProgress.value
                        drawRect(Color.Black.copy(alpha = 0.36f * geometry.openProgress * (1f - geometry.fullProgress) * (1f - 0.45f * p)))
                    },
            )
            val scrimInteraction = remember { MutableInteractionSource() }
            // Top dismiss hit region strictly above the sheet (0 height at FULL; never overlaps sheet content).
            Box(
                Modifier
                    .layout { measurable, constraints ->
                        val geometry = board.sheetGeometry()
                        val h = if (geometry.fullProgress >= 0.99f) 0 else (dockBottomPx - geometry.height).coerceIn(0f, scrimBottomPx).roundToInt()
                        val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, h))
                        layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, 0) }
                    }
                    .clickable(interactionSource = scrimInteraction, indication = null) { board.closeSheet() },
            )
            // Wide-screen left/right dismiss hit regions strictly beside the centered 640dp sheet above chat input.
            if (containerWidthPx > maxSheetWidthPx + 1f) {
                Box(
                    Modifier
                        .layout { measurable, constraints ->
                            val geometry = board.sheetGeometry()
                            val sheetW = BoardDockLayout.resolveSheetWidthPx(containerWidthPx, maxSheetWidthPx, geometry.fullProgress)
                            val sideW = if (geometry.fullProgress >= 0.99f) 0 else ((containerWidthPx - sheetW) / 2f).roundToInt().coerceAtLeast(0)
                            val top = (dockBottomPx - geometry.height).coerceIn(0f, scrimBottomPx).roundToInt()
                            val h = (scrimBottomPx.roundToInt() - top).coerceAtLeast(0)
                            val placeable = measurable.measure(Constraints.fixed(sideW, h))
                            layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, top) }
                        }
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { board.closeSheet() },
                )
                Box(
                    Modifier
                        .layout { measurable, constraints ->
                            val geometry = board.sheetGeometry()
                            val sheetW = BoardDockLayout.resolveSheetWidthPx(containerWidthPx, maxSheetWidthPx, geometry.fullProgress)
                            val sideW = if (geometry.fullProgress >= 0.99f) 0 else ((containerWidthPx - sheetW) / 2f).roundToInt().coerceAtLeast(0)
                            val top = (dockBottomPx - geometry.height).coerceIn(0f, scrimBottomPx).roundToInt()
                            val h = (scrimBottomPx.roundToInt() - top).coerceAtLeast(0)
                            val placeable = measurable.measure(Constraints.fixed(sideW, h))
                            layout(constraints.maxWidth, constraints.maxHeight) { placeable.place((constraints.maxWidth - sideW).coerceAtLeast(0), top) }
                        }
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { board.closeSheet() },
                )
            }
        }

        val hostIsDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val sheetTheme = view?.let { rememberBoardVars(it) }
        val surfaceColor = sheetTheme?.nativeSurfaceColor("--rk-surface", MaterialTheme.colorScheme.surfaceContainer, hostIsDark)
            ?: MaterialTheme.colorScheme.surfaceContainer
        val fullColor = sheetTheme?.nativeSurfaceColor("--rk-bg", MaterialTheme.colorScheme.background, hostIsDark)
            ?: MaterialTheme.colorScheme.background
        Box(
            Modifier
                .layout { measurable, constraints ->
                    val top: Float
                    val bottom: Float
                    val sheetWidth: Int
                    if (visible) {
                        val geometry = board.sheetGeometry()
                        top = (dockBottomPx - geometry.height).coerceAtLeast(0f)
                        bottom = dockBottomPx + (containerPx - dockBottomPx) * geometry.fullProgress
                        sheetWidth = BoardDockLayout.resolveSheetWidthPx(
                            containerWidthPx = constraints.maxWidth.toFloat(),
                            maxSheetWidthPx = maxSheetWidthPx,
                            fullProgress = geometry.fullProgress,
                        ).roundToInt()
                    } else {
                        // Parked below the screen, where no touch reaches it, so the mini canvas stays loaded.
                        top = containerPx
                        bottom = containerPx + trayPx
                        sheetWidth = trayWidthPx.roundToInt()
                    }
                    val xOffset = ((constraints.maxWidth - sheetWidth) / 2).coerceAtLeast(0)
                    val placeable = measurable.measure(Constraints.fixed(sheetWidth, (bottom - top).roundToInt().coerceAtLeast(0)))
                    layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(xOffset, top.roundToInt()) }
                }
                .graphicsLayer {
                    val geometry = board.sheetGeometry()
                    val p = backProgress.value
                    val baseTop = 20.dp.toPx() * (1f - geometry.fullProgress)
                    val baseBottom = 12.dp.toPx() * (1f - geometry.fullProgress)
                    val predictiveCorner = 16.dp.toPx() * p
                    val topCorner = max(baseTop, predictiveCorner)
                    val bottomCorner = max(baseBottom, predictiveCorner)
                    shape = RoundedCornerShape(topStart = topCorner, topEnd = topCorner, bottomEnd = bottomCorner, bottomStart = bottomCorner)
                    clip = true
                    shadowElevation = max(12.dp.toPx() * geometry.surfaceAlpha * (1f - geometry.fullProgress), 10.dp.toPx() * p)
                    if (p > 0f) {
                        val s = 1f - 0.06f * p
                        scaleX = s
                        scaleY = s
                        translationY = 28.dp.toPx() * p
                        translationX = (if (backEdge == BackEventCompat.EDGE_LEFT) 10.dp.toPx() else -10.dp.toPx()) * p
                    }
                }
                .drawBehind {
                    val geometry = board.sheetGeometry()
                    drawRect(lerp(surfaceColor, fullColor, geometry.fullProgress).copy(alpha = geometry.surfaceAlpha))
                },
        ) {
            if (view != null && (trayKept || trayWanted)) {
                LaunchedEffect(Unit) { trayKept = true }
                BoardTrayContent(
                    board = board,
                    view = view,
                    widthPx = trayWidthPx,
                    heightPx = trayPx,
                    paused = !visible || (board.detent == BoardDetent.FULL && !board.sheetDragging && !board.sheetAnimating),
                    pullDownCallbacks = contentPullCallbacks,
                    onFill = onFill,
                    onSend = onSend,
                    onCopy = onCopy,
                )
            }
            if (visible && focusWanted) {
                BoardFocusContent(
                    board = board,
                    widthPx = containerWidthPx,
                    heightPx = containerPx,
                    pullDownCallbacks = contentPullCallbacks,
                    onFill = onFill,
                    onSend = onSend,
                    onCopy = onCopy,
                    onOpenSteward = onOpenSteward,
                )
            }
        }
    }
    BoardSheets(board, onOpenSteward = onOpenSteward, onOpenCollaboration = onOpenCollaboration)
    BoardLinkDialog(board)
    BoardEntityDossierSheet(board)
    BoardLightboxDialog(board)
}

/** The mini canvas: a header that drags the sheet, then the tray view of the board, laid out once at the tray height. */
@Composable
private fun BoardTrayContent(
    board: ChatBoard,
    view: BoardView,
    widthPx: Float,
    heightPx: Float,
    paused: Boolean,
    pullDownCallbacks: DockGestureCallbacks,
    onFill: (String) -> Unit,
    onSend: (String) -> Unit,
    onCopy: (String) -> Unit,
) {
    val density = LocalDensity.current
    val contentAlpha by animateFloatAsState(
        targetValue = if (board.trayContentReady) 1f else 0f,
        animationSpec = tween(140),
        label = "BoardTrayContentAlpha",
    )
    val panels = remember(view) { view.displayPanels() }
    val hasDedicatedTray = remember(panels) { panels.any { it.tray } }
    val trayView = if (hasDedicatedTray) board.trayView ?: "tray" else "all"
    val vars = rememberBoardVars(view).vars
    val labels = boardLabels()
    val hinted = board.sheetProjected?.takeIf { board.sheetDragging && it != board.sheetDragStart }
    val toaster = LocalToaster.current
    val unavailable = stringResource(R.string.board_update_unavailable)

    Column(
        Modifier
            .wrapContentWidth(Alignment.CenterHorizontally, unbounded = true)
            .width(with(density) { widthPx.toDp() })
            .wrapContentHeight(Alignment.Top, unbounded = true)
            .height(with(density) { heightPx.toDp() })
            .graphicsLayer { alpha = board.sheetGeometry().trayAlpha },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .boardSheetDrag(board)
                .padding(horizontal = AppSpacing.xs),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 5.dp)
                    .size(width = if (hinted != null) 44.dp else 34.dp, height = 3.5.dp)
                    .background(
                        if (hinted != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                        CircleShape,
                    )
            )
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasDedicatedTray) {
                    TrayTabPill(
                        label = stringResource(R.string.board_tray_tab_mini),
                        selected = trayView == "tray",
                        onClick = { board.selectTrayView("tray") },
                    )
                    Spacer(Modifier.size(4.dp))
                    TrayTabPill(
                        label = stringResource(R.string.board_tray_tab_all),
                        selected = trayView == "all",
                        onClick = { board.selectTrayView("all") },
                    )
                } else {
                    Text(
                        text = view.board.name,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
                Spacer(Modifier.weight(1f))
                if (hinted != null) {
                    Text(
                        text = stringResource(R.string.board_sheet_release, detentLabel(hinted)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(end = 6.dp),
                    )
                }
                when {
                    board.maintaining -> BoardMaintenanceButton(board)
                    board.error != null -> Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable { board.open() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(7.dp).background(MaterialTheme.colorScheme.error, CircleShape))
                    }
                    board.stale && board.canMaintain -> Box(
                        Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .clickable { board.updateNow { toaster.show(unavailable, type = ToastType.Info) } },
                        contentAlignment = Alignment.Center,
                    ) {
                        StaleMark()
                    }
                }
                IconButton(
                    onClick = { board.open() },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        HugeIcons.ArrowExpand01,
                        contentDescription = stringResource(R.string.board_tray_fullscreen),
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = { board.closeSheet() },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        HugeIcons.ArrowDown01,
                        contentDescription = stringResource(R.string.board_tray_close),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            val recentDice = remember(board.currentMessages) { BoardDiceBridge.extractRecentRolls(board.currentMessages) }
            val powerSave = rememberPowerSaveMode()
            BoardWebView(
                board = board,
                payload = remember(view, vars, trayView, recentDice, powerSave) {
                    boardPayload(view, BoardMode.TRAY, vars, labels, trayView = trayView, recentDice = recentDice, powerSaveMode = powerSave)
                },
                paused = paused,
                updating = board.maintaining,
                sheetPullDownCallbacks = pullDownCallbacks,
                onMessage = { board.handle(it, BoardMode.TRAY, onFill, onSend, onCopy) },
                modifier = Modifier.fillMaxSize().alpha(contentAlpha),
            )
        }
    }
}

@Composable
private fun TrayTabPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = CircleShape,
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        modifier = Modifier.clip(CircleShape).clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun UpdateDot(modifier: Modifier = Modifier) {
    Box(modifier.size(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
}

/** The latest reply's board was never updated; the full board offers to run it. */
@Composable
private fun StaleMark(modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(7.dp)
            .border(1.5.dp, MaterialTheme.colorScheme.error, CircleShape)
    )
}

@Composable
internal fun UpdatingMark(modifier: Modifier = Modifier) {
    CircularProgressIndicator(modifier.size(10.dp), strokeWidth = 1.5.dp)
}

/**
 * The full board, laid out once at full height. Entered by double-tapping the chat or the status bar's blank area, or
 * by pulling the sheet past the mini canvas; the top strip and bottom bar drag it down, and a blank double tap, back
 * or ✕ leave it.
 */
@Composable
private fun BoardFocusContent(
    board: ChatBoard,
    widthPx: Float,
    heightPx: Float,
    pullDownCallbacks: DockGestureCallbacks?,
    onFill: (String) -> Unit,
    onSend: (String) -> Unit,
    onCopy: (String) -> Unit,
    onOpenSteward: () -> Unit = {},
    pane: TabletBoardHost? = null,
) {
    val view = board.view
    val mode = pane?.mode ?: BoardMode.FOCUS
    if (pane != null) {
        LaunchedEffect(view?.revision?.id, pane.visible) {
            if (pane.visible) board.markSeen()
        }
    }
    val density = LocalDensity.current
    val hostIsDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val resolvedTheme = view?.let { rememberBoardVars(it) }
    val focusBg = resolvedTheme?.nativeSurfaceColor("--rk-bg", MaterialTheme.colorScheme.background, hostIsDark)
        ?: MaterialTheme.colorScheme.background
    if (pane == null && board.focusOpen) {
        val root = LocalView.current
        val window = root.context.getActivity()?.window
        val darkIcons = focusBg.luminance() > 0.45f
        if (window != null) LifecycleResumeEffect(root, darkIcons) {
            val controller = WindowCompat.getInsetsController(window, root)
            val previous = controller.isAppearanceLightStatusBars
            controller.isAppearanceLightStatusBars = darkIcons
            onPauseOrDispose { controller.isAppearanceLightStatusBars = previous }
        }
    }
    Box(
        Modifier
            .wrapContentWidth(Alignment.CenterHorizontally, unbounded = true)
            .width(with(density) { widthPx.toDp() })
            .wrapContentHeight(Alignment.Top, unbounded = true)
            .height(with(density) { heightPx.toDp() })
            .graphicsLayer { alpha = if (pane != null) 1f else board.sheetGeometry().focusAlpha }
            .background(focusBg),
    ) {
        val editing = board.focusMapEditingActive
        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .then(if (editing) Modifier.imePadding() else Modifier)
                .boardDoubleTap(enabled = board.focusOpen && board.floatPanelId == null && !board.focusMapEditingActive) { board.closeSheet() },
        ) {
            if (pane != null) {
                if (view != null && !editing) BoardPaneTabs(board, pane, view)
            } else if (!editing) {
                // Tall enough that the grabber sits below the zone where the status bar takes a downward swipe for the
                // notification shade (about 16dp under the bar on stock Android).
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(40.dp)
                        .boardSheetDrag(board),
                    contentAlignment = Alignment.Center,
                ) {
                    val hinted = board.sheetDragging && board.sheetProjected != board.sheetDragStart
                    Box(
                        Modifier
                            .size(width = if (hinted) 44.dp else 34.dp, height = 3.5.dp)
                            .background(
                                if (hinted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                                CircleShape,
                            )
                    )
                }
            }
            if (!editing && view != null && view.updatedElsewhere) {
                Banner(
                    text = stringResource(R.string.board_updated_elsewhere),
                    action = stringResource(R.string.board_sync_here) to {
                        board.pendingHistoryRevisionId = view.board.headRevisionId
                        board.sheet = BoardSheet.HISTORY
                    },
                    secondary = stringResource(R.string.board_dismiss) to board::dismissElsewhere,
                )
            }
            if (!editing && view != null && board.solo && board.canMaintain && !board.updating && board.soloResultHere) {
                val engine: CompanionEngine = koinInject()
                val results by engine.soloResults.collectAsState()
                val problems by engine.problems.collectAsState()
                val key = board.conversationId.toString()
                val problem = problems[key]
                val status = problem ?: results[key]
                var dismissed by remember(view.board.id, status) { mutableStateOf(false) }
                if (status != null && !dismissed) {
                    val toaster = LocalToaster.current
                    val unavailable = stringResource(R.string.board_update_unavailable)
                    Banner(
                        text = if (problem != null && problem.contains("Exception")) boardFailureText(problem, expanded = true) else status,
                        action = stringResource(R.string.board_dismiss) to { dismissed = true },
                        secondary = if (problem != null && !view.board.locked) {
                            stringResource(R.string.collab_retry) to {
                                board.retryMaintenance { toaster.show(unavailable, type = ToastType.Error) }
                            }
                        } else null,
                    )
                }
            }
            if (!editing && board.canRetryDesign) {
                val toaster = LocalToaster.current
                val failed = stringResource(R.string.board_design_pending)
                Banner(
                    text = failed,
                    action = stringResource(R.string.collab_retry) to {
                        board.retryDesign(onUnavailable = { toaster.show(failed, type = ToastType.Error) }) {
                            if (!board.solo) {
                                board.closeSheet()
                                onOpenSteward()
                            }
                        }
                    },
                    secondary = stringResource(R.string.board_edit) to { board.sheet = BoardSheet.EDIT },
                )
            }
            board.error?.let { message ->
                Banner(text = message, action = stringResource(R.string.board_dismiss) to { board.error = null })
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (view == null) {
                    BoardCreatePane(
                        board = board,
                        onDesigned = {
                            board.closeSheet()
                            onOpenSteward()
                        },
                    )
                } else if (view.snapshot.panels.isEmpty() && !editing && mode == BoardMode.FOCUS) {
                    Column(Modifier.fillMaxWidth().padding(AppSpacing.sm)) {
                        Text(stringResource(R.string.board_no_panels), style = MaterialTheme.typography.bodyMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { board.sheet = BoardSheet.CATALOG }) {
                                Text(stringResource(R.string.board_add_panel))
                            }
                            TextButton(onClick = { board.sheet = BoardSheet.EDIT }) {
                                Text(stringResource(R.string.board_edit))
                            }
                        }
                    }
                } else {
                    val vars = resolvedTheme?.vars ?: MaterialTheme.colorScheme.boardVars()
                    val labels = boardLabels()
                    val recentDice = remember(board.currentMessages) { BoardDiceBridge.extractRecentRolls(board.currentMessages) }
                    val powerSave = rememberPowerSaveMode()
                    key(view.board.id) {
                        BoardWebView(
                            board = board,
                            payload = remember(view, vars, labels, mode, recentDice, powerSave) {
                                boardPayload(view, mode, vars, labels, recentDice = recentDice, powerSaveMode = powerSave)
                            },
                            paused = pane?.visible == false,
                            updating = board.maintaining,
                            sheetPullDownCallbacks = pullDownCallbacks,
                            onMessage = { message ->
                                board.handle(message, mode, onFill, onSend, onCopy)
                            },
                            pendingFocusEntityId = board.pendingLocateEntityId,
                            onFocusEntityHandled = { board.pendingLocateEntityId = null },
                            pendingMapTarget = board.pendingMapTarget,
                            onMapTargetHandled = { board.pendingMapTarget = null },
                            pendingEditMap = board.pendingEditMap,
                            onEditMapHandled = { board.pendingEditMap = null },
                            mapSaveAck = board.pendingMapSaveAcks.firstOrNull { it.targetMode == BoardMode.FOCUS },
                            onMapSaveAckHandled = board::consumed,
                            mapBackTrigger = board.mapEditorBackTrigger,
                            onMapBackResult = { consumed ->
                                if (!consumed) {
                                    board.editorClosed(BoardMode.FOCUS)
                                    board.closeSheet()
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
            if (!editing) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .then(if (pane == null) Modifier.boardSheetDrag(board) else Modifier)
                        .padding(horizontal = AppSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (pane == null) {
                        IconButton(onClick = { board.closeSheet() }, modifier = Modifier.size(40.dp)) {
                            Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.board_close))
                        }
                    }
                    if (view != null) {
                        Text(
                            view.board.name,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                        )
                        if (board.canMaintain) BoardMaintenanceButton(board)
                        IconButton(onClick = { board.sheet = BoardSheet.CATALOG }, modifier = Modifier.size(42.dp)) {
                            Icon(HugeIcons.Add01, contentDescription = stringResource(R.string.board_add_panel))
                        }
                        IconButton(onClick = { board.sheet = BoardSheet.HISTORY }, modifier = Modifier.size(42.dp)) {
                            Icon(HugeIcons.TransactionHistory, contentDescription = stringResource(R.string.board_history))
                        }
                        IconButton(onClick = { board.sheet = BoardSheet.EDIT }, modifier = Modifier.size(42.dp)) {
                            Icon(HugeIcons.PencilEdit01, contentDescription = stringResource(R.string.board_edit))
                        }
                        IconButton(onClick = { board.sheet = BoardSheet.SETTINGS }, modifier = Modifier.size(42.dp)) {
                            Icon(HugeIcons.Settings03, contentDescription = stringResource(R.string.board_settings))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoardPaneTabs(board: ChatBoard, pane: TabletBoardHost, view: BoardView) {
    val panels = remember(view) { view.displayPanels() }
    val hasDock = panels.dockEligiblePanels().isNotEmpty()
    val hasTray = panels.any { it.tray }
    val mode = pane.mode
    LaunchedEffect(mode, hasDock, hasTray) {
        if ((mode == BoardMode.DOCK && !hasDock) || (mode == BoardMode.TRAY && !hasTray)) {
            pane.show(BoardMode.FOCUS)
        }
    }
    if (!hasDock && !hasTray) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val options = buildList {
            add(BoardMode.FOCUS to R.string.board_tray_tab_all)
            if (hasTray) add(BoardMode.TRAY to R.string.board_detent_tray)
            if (hasDock) add(BoardMode.DOCK to R.string.board_detent_dock)
        }
        options.forEach { (tab, label) ->
            val active = mode == tab
            TextButton(
                onClick = { if (!active) pane.show(tab) },
                modifier = Modifier.weight(1f).semantics { selected = active },
                enabled = !board.mapEditingActive || active,
            ) {
                Text(
                    stringResource(label),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun Banner(text: String, action: Pair<String, () -> Unit>, secondary: Pair<String, () -> Unit>? = null) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.xs, vertical = AppSpacing.xxs),
    ) {
        Row(Modifier.padding(start = AppSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            secondary?.let { (label, onClick) -> TextButton(onClick = onClick) { Text(label) } }
            TextButton(onClick = action.second) { Text(action.first) }
        }
    }
}

@Composable
internal fun BoardMaintenanceButton(board: ChatBoard) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val work = koinInject<ChatService>().work
    val maintenance = board.maintenance
    val locked = board.view?.board?.locked == true
    val shared = maintenance?.activity?.sharedRequest == true
    val waiting = maintenance?.task?.status in setOf(
        WorkStatus.PAUSED, WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN, WorkStatus.SLEEPING,
    )
    val label = when {
        waiting || shared -> R.string.board_label_details
        maintenance?.queued == true -> R.string.board_withdraw
        maintenance != null -> R.string.stop
        else -> R.string.collab_update
    }
    val message = stringResource(R.string.board_update_unavailable)
    Box(
        Modifier.width(60.dp).height(44.dp).clickable {
            when {
                shared || waiting -> {
                    board.sheet = null
                    if (maintenance?.task != null) board.selectedWork = maintenance.task
                    else board.showSharedRequest = true
                }
                maintenance != null -> board.stopMaintenance(work) {
                    toaster.show(context.getString(R.string.work_conflict), type = ToastType.Warning)
                }
                locked -> toaster.show(context.getString(R.string.board_locked_hint), onClick = { board.sheet = BoardSheet.SETTINGS })
                board.requesting -> toaster.show(context.getString(R.string.work_queue))
                else -> board.updateNow { toaster.show(message, type = ToastType.Error) }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            if (board.maintaining) UpdatingMark() else if (board.stale) StaleMark()
            Text(
                stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary.copy(alpha = if (locked && maintenance == null) 0.48f else 1f),
            )
        }
    }
}

private class BoardChoice(
    val title: String,
    val design: Boolean,
    val apply: (keepCurrent: Boolean) -> Unit,
)

@Composable
internal fun BoardCreatePane(
    board: ChatBoard,
    onPicked: () -> Unit = {},
    onDesigned: () -> Unit = {},
) {
    val repository: BoardRepository = koinInject()
    val library by repository.observePersistentBoards().collectAsState(initial = emptyList())
    val templates by rememberBoardTemplates()
    val view = board.view
    val current = view?.board
    val currentName = board.settingsNameDraft?.trim()?.takeIf { it.isNotEmpty() } ?: current?.name.orEmpty()
    val defaultName = stringResource(R.string.board_default_name)
    val focus = LocalFocusManager.current
    val mode = board.designMode
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var requirements by rememberSaveable(board.conversationId.toString(), mode) { mutableStateOf("") }
    var choice by remember(board, current?.id) { mutableStateOf<BoardChoice?>(null) }
    var deleting by remember(board) { mutableStateOf<BoardTemplate?>(null) }
    val busy = board.requesting || board.saving
    fun select(title: String, design: Boolean = false, apply: (Boolean) -> Unit) {
        if (busy) return
        focus.clearFocus()
        if (current == null) apply(true) else choice = BoardChoice(title, design, apply)
    }
    fun unavailable() {
        if (board.designBoardCreated) {
            onPicked()
        } else {
            toaster.show(context.getString(R.string.board_design_unavailable), type = ToastType.Error)
        }
    }
    val designTitle = stringResource(when (mode) {
        CollaborationMode.SOLO -> R.string.collab_design
        CollaborationMode.FUSION -> R.string.board_design_specialist
        CollaborationMode.TRINE -> R.string.board_design
    })
    fun design() = select(designTitle, design = true) {
        board.designConversationBoard(
            name = defaultName, requirements = requirements, expected = view,
            onUnavailable = ::unavailable,
            onReady = {
                onPicked()
                if (mode != CollaborationMode.SOLO) onDesigned()
            },
        )
    }

    val selected = choice
    if (selected != null && current != null) {
        val onlyHere = current.boardKind == BoardKind.CONVERSATION
        var confirmDelete by remember(selected) { mutableStateOf(false) }
        BackHandler(enabled = !busy) { choice = null }
        Column(Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs)) {
            Text(selected.title, style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(when {
                    confirmDelete -> R.string.board_replace_warning
                    onlyHere -> R.string.board_keep_explanation
                    view.inherited -> R.string.board_replace_inherited
                    else -> R.string.board_replace_persistent
                }, currentName),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(vertical = AppSpacing.sm),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { choice = null }, enabled = !busy) { Text(stringResource(R.string.cancel)) }
                if (confirmDelete) {
                    TextButton(onClick = { selected.apply(false) }, enabled = !busy) {
                        Text(stringResource(R.string.board_replace_delete), color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    Button(onClick = { selected.apply(true) }, enabled = !busy) {
                        if (busy) UpdatingMark()
                        Text(stringResource(when {
                            onlyHere && selected.design -> R.string.board_keep_design
                            onlyHere -> R.string.board_keep_switch
                            selected.design -> R.string.board_start_design
                            else -> R.string.board_replace_use
                        }))
                    }
                }
            }
            if (onlyHere && !selected.design && !confirmDelete) {
                HorizontalDivider(Modifier.padding(top = AppSpacing.sm))
                TextButton(onClick = { confirmDelete = true }, enabled = !busy) {
                    Text(stringResource(R.string.board_replace_delete), color = MaterialTheme.colorScheme.error)
                }
            }
        }
        return
    }
    deleting?.let { template ->
        val users by produceState<List<String>?>(null, template.id) { value = repository.templateUsers(template.id) }
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.board_delete_template)) },
            text = {
                Column {
                    Text(stringResource(R.string.board_template_delete_warning, template.name))
                    val affected = users
                    if (affected == null) UpdatingMark()
                    else if (affected.isNotEmpty()) {
                        LazyColumn(Modifier.heightIn(max = 164.dp)) {
                            items(affected) { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = users != null, onClick = { board.deleteTemplate(template.id); deleting = null }) {
                    Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp).imePadding().padding(horizontal = AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(AppSpacing.xs),
    ) {
        if (current != null) {
            item {
                Text(
                    stringResource(R.string.board_switch_current, currentName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (board.canMaintain) {
            item {
                if (mode == CollaborationMode.SOLO) {
                    OutlinedTextField(
                        value = requirements,
                        onValueChange = { requirements = it },
                        label = { Text(stringResource(R.string.collab_design_requirements)) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { design() }),
                    )
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = ::design),
                ) {
                    Column(Modifier.padding(AppSpacing.sm)) {
                        Text(designTitle, style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(when (mode) {
                                CollaborationMode.SOLO -> R.string.collab_design_solo
                                CollaborationMode.FUSION -> R.string.collab_design_fusion
                                CollaborationMode.TRINE -> R.string.board_design_hint
                            }),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (board.requesting) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                UpdatingMark()
                                Text(stringResource(R.string.board_design_progress), Modifier.padding(start = 6.dp))
                            }
                        }
                    }
                }
            }
        }
        if (current == null) {
            item {
                TextButton(onClick = { board.sheet = BoardSheet.CATALOG }, enabled = !busy) {
                    Icon(HugeIcons.Add01, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.board_from_panel))
                }
            }
        }
        items(templates, key = { "template:" + it.id }) { template ->
            Row(
                Modifier.fillMaxWidth().clickable(enabled = !busy) {
                    select(template.name) { keep ->
                        board.createConversationBoard(defaultName, template, keep, view, onPicked)
                    }
                }.padding(vertical = AppSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(template.name, style = MaterialTheme.typography.titleSmall)
                    if (template.description.isNotBlank()) {
                        Text(template.description, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (template.id.startsWith(BoardTemplates.USER_PREFIX)) {
                    IconButton(onClick = { deleting = template }, enabled = !busy) {
                        Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.board_delete_template))
                    }
                }
            }
        }
        item {
            BoardBlueprintRows(board) { name, guide, plan ->
                select(name) { keep -> board.createFromPlan(name, plan, guide, keep, view, onPicked) }
            }
        }
        if (library.isNotEmpty()) {
            item { Text(stringResource(R.string.board_pick_library), style = MaterialTheme.typography.labelLarge) }
            items(library, key = { it.id }) { entity ->
                val active = entity.id == current?.id
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 42.dp).clickable(enabled = !busy && !active) {
                        select(entity.name) { keep -> board.bindPersistent(entity, keep, view, onPicked) }
                    }, verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(entity.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (active) Text(stringResource(R.string.board_history_current), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        item { Spacer(Modifier.height(AppSpacing.sm)) }
    }
}

/** The board templates on offer, in order; empty until loaded. */
@Composable
fun rememberBoardTemplates(): State<List<BoardTemplate>> {
    val templates: BoardTemplates = koinInject()
    val locale = LocalConfiguration.current.locales[0]
    val revision by templates.revision.collectAsState()
    return produceState(emptyList(), locale, revision) { value = templates.list(locale) }
}

/** "放大窗": one panel in a draggable, resizable window over the chat. */
@Composable
fun BoardFloatWindow(
    board: ChatBoard,
    onFill: (String) -> Unit,
    onSend: (String) -> Unit,
    onCopy: (String) -> Unit,
    onBoundsChange: (Rect?) -> Unit = {},
    inPane: Boolean = false,
) {
    if (board.inPane != inPane) return
    val panelId = board.floatPanelId ?: return
    val view = board.view ?: return
    val panel = view.displayPanels().firstOrNull { it.id == panelId }
    val initialTitle = remember(board, view.board.id, panelId) { panel?.title.orEmpty() }
    if (panel == null && !board.floatMapEditingActive) {
        LaunchedEffect(panelId) { board.floatPanelId = null }
        return
    }
    DisposableEffect(panelId) {
        onDispose { onBoundsChange(null) }
    }
    BackHandler(enabled = !inPane || board.tabletHost?.let { it.visible && it.backEnabled } == true) {
        if (board.floatMapEditingActive) {
            board.floatMapEditorBackTrigger++
        } else {
            board.floatPanelId = null
        }
    }
    val density = LocalDensity.current
    var maximizeWindow by rememberSaveable(panelId) { mutableStateOf(false) }
    val maximized = maximizeWindow || board.floatMapEditingActive
    var offset by remember(panelId) { mutableStateOf(Offset(12f, 24f)) } // dp
    var widthDp by rememberSaveable(panelId) { mutableStateOf(320f) }
    var heightDp by rememberSaveable(panelId) { mutableStateOf(300f) }
    BoxWithConstraints(
        Modifier.fillMaxSize().systemBarsPadding().then(if (board.floatMapEditingActive) Modifier.imePadding() else Modifier)
    ) {
        val maxW = maxWidth.value
        val maxH = maxHeight.value
        val minW = minOf(maxW, 200f)
        val minH = minOf(maxH, 160f)
        val w = if (maximized) maxW else widthDp.coerceIn(minW, maxW)
        val h = if (maximized) maxH else heightDp.coerceIn(minH, maxH)
        val x = if (maximized) 0f else offset.x.coerceIn(0f, maxW - w)
        val y = if (maximized) 0f else offset.y.coerceIn(0f, maxH - h)
        val hostIsDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
        val floatTheme = rememberBoardVars(view)
        val floatSurface = floatTheme.nativeSurfaceColor("--rk-surface", MaterialTheme.colorScheme.surfaceContainer, hostIsDark)
        Surface(
            shape = RoundedCornerShape(if (maximized) 0.dp else 14.dp),
            color = floatSurface,
            shadowElevation = 8.dp,
            modifier = Modifier
                .offset { IntOffset(with(density) { x.dp.roundToPx() }, with(density) { y.dp.roundToPx() }) }
                .size(w.dp, h.dp)
                .onGloballyPositioned { coords ->
                    val pos = coords.positionOnScreen()
                    onBoundsChange(Rect(pos.x, pos.y, pos.x + coords.size.width, pos.y + coords.size.height))
                },
        ) {
            Column {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .pointerInput(maximized, maxW - w, maxH - h) {
                            if (!maximized) detectDragGestures { change, drag ->
                                change.consume()
                                offset = Offset(
                                    (offset.x.coerceIn(0f, maxW - w) + drag.x / density.density).coerceIn(0f, maxW - w),
                                    (offset.y.coerceIn(0f, maxH - h) + drag.y / density.density).coerceIn(0f, maxH - h),
                                )
                            }
                        }
                        .padding(start = AppSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        panel?.title ?: initialTitle,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!inPane && !board.floatMapEditingActive) {
                        IconButton(onClick = {
                            board.floatPanelId = null
                            board.panelDestination = BoardMode.FOCUS
                            board.pendingPanelId = panelId
                            board.open()
                        }, modifier = Modifier.size(36.dp)) {
                            Icon(HugeIcons.DashboardSquare02, stringResource(R.string.board_tray_fullscreen), Modifier.size(17.dp))
                        }
                    }
                    IconButton(onClick = { maximizeWindow = !maximized }, enabled = !board.floatMapEditingActive, modifier = Modifier.size(32.dp)) {
                        Icon(
                            if (maximized) HugeIcons.ArrowShrink01 else HugeIcons.ArrowExpand01,
                            contentDescription = stringResource(if (maximized) R.string.board_float_restore else R.string.board_float_maximize),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    IconButton(onClick = {
                        if (board.floatMapEditingActive) board.floatMapEditorBackTrigger++ else board.floatPanelId = null
                    }, modifier = Modifier.size(32.dp)) {
                        Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.board_float_close), modifier = Modifier.size(16.dp))
                    }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    val vars = floatTheme.vars
                    val labels = boardLabels()
                    val recentDice = remember(board.currentMessages) { BoardDiceBridge.extractRecentRolls(board.currentMessages) }
                    val powerSave = rememberPowerSaveMode()
                    BoardWebView(
                        board = board,
                        payload = remember(view, vars, labels, panelId, recentDice, powerSave) {
                            boardPayload(view, BoardMode.FLOAT, vars, labels, panelId, recentDice = recentDice, powerSaveMode = powerSave)
                        },
                        paused = inPane && board.tabletHost?.visible != true,
                        updating = board.maintaining,
                        onMessage = { board.handle(it, BoardMode.FLOAT, onFill, onSend, onCopy) },
                        pendingMapTarget = board.pendingMapTarget?.takeIf { it.panelId == null || it.panelId == panelId },
                        onMapTargetHandled = { board.pendingMapTarget = null },
                        pendingEditMap = board.pendingEditMap?.takeIf { it.panelId == panelId },
                        onEditMapHandled = { board.pendingEditMap = null },
                        mapSaveAck = board.pendingMapSaveAcks.firstOrNull { it.targetMode == BoardMode.FLOAT },
                        onMapSaveAckHandled = board::consumed,
                        mapBackTrigger = board.floatMapEditorBackTrigger,
                        onMapBackResult = { consumed ->
                            if (!consumed) {
                                board.editorClosed(BoardMode.FLOAT)
                                board.floatPanelId = null
                            }
                        },
                        modifier = Modifier.fillMaxSize().padding(bottom = if (maximized) 0.dp else 20.dp),
                    )
                    if (!maximized) {
                        // Resize from the bottom-right corner.
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .size(24.dp)
                                .pointerInput(maxW, maxH) {
                                    detectDragGestures { change, drag ->
                                        change.consume()
                                        widthDp = (widthDp.coerceIn(minW, maxW) + drag.x / density.density).coerceIn(minW, maxW)
                                        heightDp = (heightDp.coerceIn(minH, maxH) + drag.y / density.density).coerceIn(minH, maxH)
                                    }
                                }
                        ) {
                            Text(
                                "◢",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                modifier = Modifier.align(Alignment.Center),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoardLinkDialog(board: ChatBoard) {
    val url = board.pendingLink ?: return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = { board.pendingLink = null },
        title = { Text(stringResource(R.string.board_open_link_title)) },
        text = { Text(url, maxLines = 4, overflow = TextOverflow.Ellipsis) },
        confirmButton = {
            TextButton(onClick = {
                board.pendingLink = null
                if (url.startsWith("https://") || url.startsWith("http://")) context.openUrl(url)
            }) { Text(stringResource(R.string.board_open_link_confirm)) }
        },
        dismissButton = { TextButton(onClick = { board.pendingLink = null }) { Text(stringResource(R.string.cancel)) } },
    )
}
