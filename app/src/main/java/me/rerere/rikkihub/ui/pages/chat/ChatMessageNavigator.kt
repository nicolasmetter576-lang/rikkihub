package me.rerere.rikkihub.ui.pages.chat

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onLayoutRectChanged
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MESSAGE_TITLE_CLOSE
import me.rerere.ai.ui.MESSAGE_TITLE_OPEN
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.stripMessageTitle
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.local.PseudoIo
import me.rerere.rikkihub.data.freehand.ContextDisplay
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.ui.components.richtext.MessageTextLayout
import me.rerere.rikkihub.ui.components.richtext.ReadingLines
import me.rerere.rikkihub.ui.pages.chat.ChatWorkspaceSwipe.DrawerOwner
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalAmoledStrong
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.ui.theme.LocalReadingColors
import me.rerere.rikkihub.ui.theme.hasReadingBackdrop
import me.rerere.rikkihub.ui.theme.readableOn
import java.text.NumberFormat
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.uuid.Uuid

private val REST_TOUCH_HEIGHT = 48.dp
private val RAIL_TOUCH_WIDTH = 40.dp
private val RAIL_MAX_HEIGHT = 306.dp
private val RAIL_END_CAP = 14.dp
private val OUTER_EDGE_RESERVE = 8.dp
private val PER_ITEM_STEP = 14.dp
private val TICK_SPACING_BASE = 9.dp
private val END_TAP_ZONE = 28.dp
private val CENTER_GRIP_HALF_HEIGHT = 15.dp
private val ADJACENT_TAP_HALF_HEIGHT = 44.dp
private val IME_HEIGHT_ABORT_THRESHOLD = 48.dp
private val SCRIM_WIDTH = 66.dp
private val SCRIM_VERTICAL_BLEED = 18.dp
private val TICK_CANVAS_WIDTH = 48.dp
private val TICK_CANVAS_VERTICAL_PAD = 8.dp
private const val EXPAND_COLLAPSE_DELAY_MS = 1500L
private const val TOOLTIP_FAST_SNIPPET_THROTTLE_MS = 32L
private const val LONG_ROW_VIEWPORT_RATIO = 1.5f
private const val LONG_SECTION_VIEWPORT_RATIO = 0.8f
private const val MAX_SNIPPET_SCAN_CHARS = 512
private const val MAX_SNIPPET_LENGTH = 64

// Adaptive spatial-velocity crown haptic parameters (all zero-allocation scalar constants)
private const val HAPTIC_MIN_SAMPLE_DT_MS = 4L
private const val HAPTIC_IDLE_DECAY_GAP_MS = 80L
private const val HAPTIC_TAU_UP_MS = 18f
private const val HAPTIC_TAU_DOWN_MS = 32f
private const val HAPTIC_TAU_INWARD_MS = 20f
private const val HAPTIC_V_SLOW_ENTER_DP_S = 95f
private const val HAPTIC_V_FAST_EXIT_DP_S = 175f
private const val HAPTIC_V_INSTANT_ABORT_DP_S = 260f
private const val HAPTIC_INSTANT_ABORT_STEP_DP = 2.2f
private const val HAPTIC_SLOW_CONFIRM_MS = 28L
private const val HAPTIC_SLOW_ONSET_READY_MS = 35L
private const val HAPTIC_ITEM_LOCK_MIN_STEP_DP = 2.2f
private const val HAPTIC_GROUP_TARGET_DP = 2.4f
private const val HAPTIC_GROUP_MIN_STEP_DP = 1.1f
private const val HAPTIC_VIRTUAL_CROWN_PITCH_DP = 4.5f
private const val HAPTIC_REVERSE_HYST_SCALE = 1.25f
private const val HAPTIC_FREQUENT_TICK_MIN_MS = 42L
private const val HAPTIC_SEGMENT_TICK_MIN_MS = 50L
private const val HAPTIC_HORIZ_SUPPRESS_MIN_DP_S = 45f
private const val HAPTIC_HORIZ_DOMINANCE_RATIO = 1.15f
private const val HAPTIC_STAGE_COOLDOWN_MS = 110L
private const val HAPTIC_END_STOP_REARM_DP = 10f
private const val HAPTIC_FRAME_BUDGET_ABORT_NS = 5_500_000L

private val REST_CROWN_LENGTHS_DP = floatArrayOf(4f, 7f, 10f, 7f, 4f)
private val REST_CROWN_THICKNESS_DP = floatArrayOf(1.65f, 1.85f, 2.15f, 1.85f, 1.65f)
private val REST_CROWN_ALPHAS_BASE = floatArrayOf(0.24f, 0.42f, 0.72f, 0.42f, 0.24f)
private val REST_CROWN_ALPHAS_RICH = floatArrayOf(0.32f, 0.52f, 0.84f, 0.52f, 0.32f)

private val FOG_H_STOPS = floatArrayOf(0.00f, 0.18f, 0.45f, 0.78f, 1.00f)
private val FOG_H_ALPHAS = floatArrayOf(0.94f, 0.90f, 0.72f, 0.24f, 0.00f)
private val FOG_V_STOPS = floatArrayOf(0.00f, 0.06f, 0.14f, 0.20f, 0.80f, 0.86f, 0.94f, 1.00f)
private val FOG_V_ALPHAS = floatArrayOf(0.00f, 0.30f, 0.88f, 1.00f, 1.00f, 0.88f, 0.30f, 0.00f)

/**
 * Pure zero-allocation haptic state machine for the side-edge ruler:
 * - Fast scrubbing stays completely silent.
 * - Slow precision aiming yields 1:1 target-locked ticks (when unit step >= 2.2dp),
 *   grouped integer-row detents (1.1..2.2dp), or a 4.5dp virtual crown ratchet (< 1.1dp).
 * - Stage shifts and top/bottom mechanical end-stops emit distinct threshold clicks with hysteresis.
 */
internal class NavigatorHapticEngine {
    private var vyEma: Float = 0f
    private var vxEma: Float = 0f
    private var slowArmed: Boolean = false
    private var slowBelowSinceMs: Long = -1L
    private var horizDominant: Boolean = false

    private var lastSampleYDp: Float = 0f
    private var lastSampleInwardDp: Float = 0f
    private var lastSampleMs: Long = Long.MIN_VALUE

    private var lastHapticYDp: Float = 0f
    private var lastHapticTarget: Int = Int.MIN_VALUE
    private var lastHapticDir: Int = 0
    private var lastStepHapticMs: Long = Long.MIN_VALUE / 4
    private var lastStageHapticMs: Long = Long.MIN_VALUE / 4

    private var topStopArmed: Boolean = true
    private var bottomStopArmed: Boolean = true

    val isFastScrubbing: Boolean
        get() = !slowArmed

    fun reset() {
        vyEma = 0f
        vxEma = 0f
        slowArmed = false
        slowBelowSinceMs = -1L
        horizDominant = false
        lastSampleYDp = 0f
        lastSampleInwardDp = 0f
        lastSampleMs = Long.MIN_VALUE
        lastHapticYDp = 0f
        lastHapticTarget = Int.MIN_VALUE
        lastHapticDir = 0
        lastStepHapticMs = Long.MIN_VALUE / 4
        lastStageHapticMs = Long.MIN_VALUE / 4
        topStopArmed = true
        bottomStopArmed = true
    }

    fun beginDrag(
        baselineYDp: Float,
        baselineUptimeMs: Long,
        startYDp: Float,
        startInwardDp: Float,
        startUptimeMs: Long,
        startedAtTop: Boolean,
        startedAtBottom: Boolean,
    ) {
        val dtStart = (startUptimeMs - baselineUptimeMs).coerceAtLeast(0L)
        val vInit = abs(startYDp - baselineYDp) / (max(12L, dtStart) / 1000f)
        vyEma = vInit
        vxEma = 0f
        slowArmed = vInit <= HAPTIC_V_SLOW_ENTER_DP_S && dtStart >= HAPTIC_SLOW_ONSET_READY_MS
        slowBelowSinceMs = if (slowArmed) startUptimeMs else -1L
        horizDominant = false
        lastSampleYDp = startYDp
        lastSampleInwardDp = startInwardDp
        lastSampleMs = startUptimeMs
        lastHapticYDp = startYDp
        lastHapticTarget = Int.MIN_VALUE
        lastHapticDir = 0
        lastStepHapticMs = Long.MIN_VALUE / 4
        lastStageHapticMs = Long.MIN_VALUE / 4
        topStopArmed = !startedAtTop
        bottomStopArmed = !startedAtBottom
    }

    fun onPointerSample(yDp: Float, inwardDp: Float, uptimeMs: Long) {
        if (lastSampleMs == Long.MIN_VALUE) {
            lastSampleYDp = yDp
            lastSampleInwardDp = inwardDp
            lastSampleMs = uptimeMs
            return
        }
        val dtMs = uptimeMs - lastSampleMs
        if (dtMs < HAPTIC_MIN_SAMPLE_DT_MS) {
            return
        }
        if (dtMs > HAPTIC_IDLE_DECAY_GAP_MS) {
            val decayGap = dtMs.coerceAtMost(1_000L).toFloat()
            vyEma *= exp(-decayGap / HAPTIC_TAU_DOWN_MS)
            vxEma *= exp(-decayGap / HAPTIC_TAU_INWARD_MS)
        }

        val dtClampedMs = dtMs.coerceAtMost(100L)
        val dtEffSec = dtClampedMs / 1000f
        val dyDp = abs(yDp - lastSampleYDp)
        val dxDp = abs(inwardDp - lastSampleInwardDp)
        val vyRaw = dyDp / dtEffSec
        val vxRaw = dxDp / dtEffSec

        val tauY = if (vyRaw > vyEma) HAPTIC_TAU_UP_MS else HAPTIC_TAU_DOWN_MS
        val alphaY = 1f - exp(-dtClampedMs / tauY)
        vyEma += alphaY * (vyRaw - vyEma)

        val alphaX = 1f - exp(-dtClampedMs / HAPTIC_TAU_INWARD_MS)
        vxEma += alphaX * (vxRaw - vxEma)

        lastSampleYDp = yDp
        lastSampleInwardDp = inwardDp
        lastSampleMs = uptimeMs

        val instantFastAbort = dtMs >= 6L && vyRaw >= HAPTIC_V_INSTANT_ABORT_DP_S && dyDp >= HAPTIC_INSTANT_ABORT_STEP_DP
        if (vyEma >= HAPTIC_V_FAST_EXIT_DP_S || instantFastAbort) {
            slowArmed = false
            slowBelowSinceMs = -1L
        } else if (!slowArmed) {
            if (vyEma <= HAPTIC_V_SLOW_ENTER_DP_S) {
                if (slowBelowSinceMs < 0L) {
                    slowBelowSinceMs = uptimeMs
                } else if (uptimeMs - slowBelowSinceMs >= HAPTIC_SLOW_CONFIRM_MS) {
                    slowArmed = true
                    lastHapticYDp = yDp
                    lastHapticTarget = Int.MIN_VALUE
                    lastHapticDir = 0
                }
            } else {
                slowBelowSinceMs = -1L
            }
        }

        horizDominant = vxEma > HAPTIC_HORIZ_SUPPRESS_MIN_DP_S && vxEma > HAPTIC_HORIZ_DOMINANCE_RATIO * vyEma
        if (horizDominant) {
            lastHapticYDp = yDp
        }
    }

    fun onStageShifted(uptimeMs: Long, yDp: Float): HapticFeedbackType {
        lastStageHapticMs = uptimeMs
        lastHapticYDp = yDp
        lastHapticTarget = Int.MIN_VALUE
        lastHapticDir = 0
        return HapticFeedbackType.GestureThresholdActivate
    }

    fun updateEndStopRearm(distFromTopDp: Float, distFromBottomDp: Float) {
        if (!topStopArmed && distFromTopDp >= HAPTIC_END_STOP_REARM_DP) {
            topStopArmed = true
        }
        if (!bottomStopArmed && distFromBottomDp >= HAPTIC_END_STOP_REARM_DP) {
            bottomStopArmed = true
        }
    }

    fun onEndStopReached(isBottom: Boolean, uptimeMs: Long, yDp: Float): HapticFeedbackType? {
        val armed = if (isBottom) bottomStopArmed else topStopArmed
        if (!armed) return null
        if (isBottom) {
            bottomStopArmed = false
        } else {
            topStopArmed = false
        }
        lastStageHapticMs = uptimeMs
        lastHapticYDp = yDp
        lastHapticTarget = Int.MIN_VALUE
        lastHapticDir = 0
        return HapticFeedbackType.GestureThresholdActivate
    }

    fun onStepChanged(
        uptimeMs: Long,
        yDp: Float,
        targetKey: Int,
        unitStepDp: Float,
        isFinestPrecision: Boolean,
        frameBudgetExceeded: Boolean = false,
    ): HapticFeedbackType? {
        if (frameBudgetExceeded) {
            lastHapticYDp = yDp
            return null
        }
        if (!slowArmed) return null
        if (uptimeMs - lastStageHapticMs < HAPTIC_STAGE_COOLDOWN_MS) {
            lastHapticYDp = yDp
            return null
        }
        if (horizDominant) {
            lastHapticYDp = yDp
            return null
        }

        val type = if (isFinestPrecision) {
            HapticFeedbackType.SegmentTick
        } else {
            HapticFeedbackType.SegmentFrequentTick
        }
        val minIntervalMs = if (isFinestPrecision) {
            HAPTIC_SEGMENT_TICK_MIN_MS
        } else {
            HAPTIC_FREQUENT_TICK_MIN_MS
        }
        if (uptimeMs - lastStepHapticMs < minIntervalMs) return null

        val deltaY = yDp - lastHapticYDp
        val absDeltaY = abs(deltaY)
        val dir = when {
            deltaY > 0.001f -> 1
            deltaY < -0.001f -> -1
            else -> 0
        }
        val reversing = dir != 0 && lastHapticDir != 0 && dir != lastHapticDir

        val shouldFire = when {
            unitStepDp >= HAPTIC_ITEM_LOCK_MIN_STEP_DP -> {
                val baseThresh = (0.50f * unitStepDp).coerceIn(1.2f, 2.4f)
                val thresh = if (reversing) baseThresh * 1.30f else baseThresh
                targetKey != lastHapticTarget && absDeltaY >= thresh
            }
            unitStepDp >= HAPTIC_GROUP_MIN_STEP_DP -> {
                val groupRows = ceil(HAPTIC_GROUP_TARGET_DP / unitStepDp).toInt().coerceAtLeast(2)
                val groupPitchDp = groupRows * unitStepDp
                val thresh = if (reversing) groupPitchDp * HAPTIC_REVERSE_HYST_SCALE else groupPitchDp
                val rowSpanOk = lastHapticTarget == Int.MIN_VALUE || abs(targetKey - lastHapticTarget) >= groupRows
                rowSpanOk && absDeltaY >= thresh
            }
            else -> {
                val thresh = if (reversing) {
                    HAPTIC_VIRTUAL_CROWN_PITCH_DP * HAPTIC_REVERSE_HYST_SCALE
                } else {
                    HAPTIC_VIRTUAL_CROWN_PITCH_DP
                }
                absDeltaY >= thresh
            }
        }
        if (!shouldFire) return null

        lastStepHapticMs = uptimeMs
        lastHapticYDp = yDp
        lastHapticTarget = targetKey
        if (dir != 0) lastHapticDir = dir
        return type
    }
}

private data class RailGeometry(
    val containerWidth: Float,
    val containerHeight: Float,
    val safeTop: Float,
    val safeBottom: Float,
    val readableHeight: Float,
    val railTop: Float,
    val railHeight: Float,
    val endCapPx: Float,
    val trackTop: Float,
    val trackHeight: Float,
    val restCenterY: Float,
    val restTop: Float,
    val restHeight: Float,
    val touchWidth: Float,
    val railLeft: Float,
    val outerEdgeReservePx: Float,
)

private data class ZoomStage(
    val span: Int,
    val enterPx: Float,
    val exitPx: Float,
    val isGlobal: Boolean,
    val isPerItem: Boolean,
)

private class InternalStop(
    val offsetPx: Int,
    val isParagraph: Boolean,
    val paragraphIndex: Int,
    val paragraphTotal: Int,
    val percent: Int,
    private val linesRef: ReadingLines? = null,
    private val previewStart: Int = 0,
    initialPreview: String? = null,
) {
    private var cachedPreview: String? = initialPreview

    fun resolvePreview(): String {
        cachedPreview?.let { return it }
        val computed = linesRef?.let { extractFirstVisibleLine(it.text, startAt = previewStart) }.orEmpty()
        cachedPreview = computed
        return computed
    }
}

private data class LongRowModel(
    val rowIndex: Int,
    val rowKey: Any,
    val nodeId: Uuid?,
    val messageId: Uuid?,
    val layoutRevision: Int?,
    val realHeightPx: Int,
    val maxOffsetPx: Int,
    val hasParagraphs: Boolean,
    val stops: List<InternalStop>,
)

private data class LongLayoutObservation(
    val waitingRow: Int,
    val waitedItemSize: Int,
    val modelItemSize: Int,
    val revision: Int?,
)

private val IDLE_LONG_LAYOUT_OBS = LongLayoutObservation(-1, -1, -1, null)

private class NavigatorStrings(context: Context) {
    val roleMe: String = context.getString(R.string.chat_nav_role_me)
    val roleAssistantFallback: String = context.getString(R.string.ctx_role_assistant)
    val roleSystem: String = context.getString(R.string.ctx_role_system)
    val roleTool: String = context.getString(R.string.ctx_role_tool)
    val stageAll: String = context.getString(R.string.chat_nav_stage_all)
    val stageStep: String = context.getString(R.string.chat_nav_stage_step)
    val atBottom: String = context.getString(R.string.chat_nav_at_bottom)
    val typeImage: String = context.getString(R.string.chat_nav_type_image)
    val typeVideo: String = context.getString(R.string.chat_nav_type_video)
    val typeAudio: String = context.getString(R.string.chat_nav_type_audio)
    val typeDocument: String = context.getString(R.string.chat_nav_type_document)
    val typeTool: String = context.getString(R.string.chat_nav_type_tool)
    val typeThinking: String = context.getString(R.string.chat_nav_type_thinking)
    val typeReplying: String = context.getString(R.string.chat_nav_type_replying)
    val collapsedPart: String = context.getString(R.string.chat_context_collapsed_part)
    val noteTitle: String = context.getString(R.string.chat_context_note_title)
    val a11yLabel: String = context.getString(R.string.chat_nav_a11y_label)
    val a11yTop: String = context.getString(R.string.chat_nav_action_top)
    val a11yPrev: String = context.getString(R.string.chat_nav_action_previous)
    val a11yNext: String = context.getString(R.string.chat_nav_action_next)
    val a11yBottom: String = context.getString(R.string.chat_nav_action_bottom)
    val a11yPrevSec: String = context.getString(R.string.chat_nav_action_previous_section)
    val a11yNextSec: String = context.getString(R.string.chat_nav_action_next_section)
}

private sealed interface TapSlot {
    data object Expand : TapSlot
    data object Top : TapSlot
    data object Bottom : TapSlot
    data object Center : TapSlot
    data object Previous : TapSlot
    data object Next : TapSlot
    data class Proportional(val railLocalY: Float) : TapSlot
}

private sealed interface NavScrollCommand {
    val token: Long
    val conversationId: Uuid
    val generation: Long
    val replyPathKey: String

    data class ToRow(
        override val token: Long,
        override val conversationId: Uuid,
        override val generation: Long,
        override val replyPathKey: String,
        val rowIndex: Int,
        val rowKey: Any,
        val messageId: Uuid?,
        val offsetPx: Int,
    ) : NavScrollCommand

    data class ToTop(
        override val token: Long,
        override val conversationId: Uuid,
        override val generation: Long,
        override val replyPathKey: String,
    ) : NavScrollCommand

    data class PreviewBottom(
        override val token: Long,
        override val conversationId: Uuid,
        override val generation: Long,
        override val replyPathKey: String,
    ) : NavScrollCommand

    data class CommitBottom(
        override val token: Long,
        override val conversationId: Uuid,
        override val generation: Long,
        override val replyPathKey: String,
    ) : NavScrollCommand
}

private class GestureSnapshot(
    val conversationId: Uuid,
    val generation: Long,
    val replyPathKey: String,
    val visibleHistory: List<MessageNode>,
    val displayProjection: ChatDisplayProjection?,
    val liveNodeId: Uuid?,
    val liveRowRef: LiveRow?,
    val totalRowCount: Int,
    val hasDecorativeRows: Boolean,
    val containerWidthPx: Float,
    val containerHeightPx: Float,
    val startRowIndex: Int,
    val startRowOffset: Int,
    val startedAtBottom: Boolean,
    val formattedTotal: String,
    val expandedOriginalParts: Map<Uuid, Set<Int>>,
    val expandedCollapsedRuns: Map<Uuid, Set<Int>>,
) {
    val labelCache: Array<RowLabel?> = arrayOfNulls(totalRowCount.coerceAtLeast(0))

    fun rowKeyAt(index: Int): Any? {
        if (index !in 0 until totalRowCount) return null
        val proj = displayProjection
        if (proj != null) {
            return if (index < proj.historyRows.size) proj.historyRows[index].key
            else if (proj.hasLiveRow && index == proj.historyRows.size) liveNodeId
            else null
        }
        return if (index < visibleHistory.size) visibleHistory[index].id
        else if (liveRowRef != null && index == visibleHistory.size) liveNodeId
        else null
    }

    fun messageNodeAt(index: Int): MessageNode? {
        if (index !in 0 until totalRowCount) return null
        val proj = displayProjection
        if (proj != null) {
            return if (index < proj.historyRows.size) {
                (proj.historyRows[index] as? ChatDisplayRow.Message)?.node
            } else if (proj.hasLiveRow && index == proj.historyRows.size) {
                liveRowRef?.state?.value
            } else null
        }
        return if (index < visibleHistory.size) visibleHistory[index]
        else if (liveRowRef != null && index == visibleHistory.size) liveRowRef.state.value
        else null
    }

    fun displayRowAt(index: Int): ChatDisplayRow? = displayProjection?.historyRows?.getOrNull(index)

    fun messageIdAt(index: Int): Uuid? = messageNodeAt(index)?.currentMessage?.id
}

private data class NavigatorPalette(
    val accent: Color,
    val accentPeak: Color,
    val tick: Color,
    val scrimBase: Color,
    val scrimAlphaScale: Float,
    val hotHalo: Color,
    val tooltipBg: Color,
    val tooltipPrimary: Color,
    val tooltipSecondary: Color,
    val tooltipAccent: Color,
    val tooltipBorder: BorderStroke?,
    val isRichBackdrop: Boolean,
)

private enum class TickDrawPass { HALO, BAR }

private data class RowLabel(val role: String, val snippet: String)

private data class MeasuredParagraphEntry(
    val topPx: Float,
    val part: Int,
    val start: Int,
    val lines: ReadingLines,
)

@Stable
private class NavigatorController(
    val listState: LazyListState,
    val context: Context,
    val scope: CoroutineScope,
    val haptic: HapticFeedback,
    var density: Density,
) {
    private val numberFormat: NumberFormat = NumberFormat.getIntegerInstance()
    private val useAsciiGrouping: Boolean = numberFormat.format(123456) == "123,456"
    private val counterSb: StringBuilder = StringBuilder(48)
    private var collapseJob: Job? = null
    private var snippetFlushJob: Job? = null
    var strings: NavigatorStrings = NavigatorStrings(context)

    // Live inputs updated from composition without restarting pointerInput
    var onLeft: Boolean = false
    var conversationId: Uuid = Uuid.NIL
    var conversationGeneration: Long = 0L
    var replyPathKey: String = ""
    var visibleHistory: List<MessageNode> = emptyList()
    var activeLiveRow: LiveRow? = null
    var displayProjection: ChatDisplayProjection? = null
    var totalRowCount: Int = 0
    var chatRows: ChatRows? = null
    var assistant: Assistant? = null
    var loading: Boolean = false
    var replyMessageId: Uuid? = null
    var reading: ChatReadingPosition? = null
    var coordinator: ChatDrawerCoordinator? = null
    var canShow: Boolean = false
    var overlayBlocked: Boolean = false
    var geometry: RailGeometry? = null
    var frozenGeometry by mutableStateOf<RailGeometry?>(null)
    var containerScreenOrigin: Offset = Offset.Zero
    var touchTargetPlacedTopPx: Float = Float.NaN
    var touchTargetPlacedHeightPx: Float = Float.NaN

    val activeGeometry: RailGeometry?
        get() = if (active || pointerDown) frozenGeometry ?: geometry else geometry

    // Reactive visual state (read in Canvas draw phase & standalone Tooltip)
    var expanded by mutableStateOf(false)
    var active by mutableStateOf(false)
    var pointerDown by mutableStateOf(false)
    var a11yFocused by mutableStateOf(false)
    var tipY by mutableFloatStateOf(0f)
    var stageIndex by mutableIntStateOf(0)
    var isPerItemStage by mutableStateOf(false)
    var inInternalMode by mutableStateOf(false)
    var tooltipMeta by mutableStateOf("")
    var tooltipSnippet by mutableStateOf("")
    var tooltipDepthLevel by mutableIntStateOf(1)
    var tooltipPlacedBelow: Boolean = false

    // Non-snapshot gesture state (zero Snapshot write overhead during 120Hz moves)
    var inwardDx: Float = 0f
    var targetRowIndex: Int = 0
    var targetToBottom: Boolean = false
    var snapshot: GestureSnapshot? = null
    var stages: List<ZoomStage> = emptyList()
    var anchorY: Float = 0f
    var anchorRowIndex: Int = 0
    var downY: Float = 0f
    var fromCurrent: Boolean = false
    var latched: Boolean = false
    var arrivedInwardDx: Float = 0f
    var currentRowOffset: Int = 0
    var takeoverDone: Boolean = false

    // Internal long-reply state
    var longModel: LongRowModel? = null
    var internalStopIndex: Int = 0
    var internalAnchorY: Float = 0f
    var internalAnchorStop: Int = 0
    var internalSubStage: Int = 0
    var internalReturnStage: Int = 0
    var internalEnterPx: Float = 0f
    var internalExitPx: Float = 0f
    var waitingLongLayoutForRow by mutableIntStateOf(-1)
    var waitingLongLayoutInwardDx: Float = 0f

    // Adaptive haptic engine & fast-scrub snippet throttle
    val hapticEngine: NavigatorHapticEngine = NavigatorHapticEngine()
    private var lastSnippetUpdateMs: Long = Long.MIN_VALUE / 4
    private var snippetPendingFlush: Boolean = false

    // Same-frame Choreographer coalescing + coroutine fallback for cross-frame pin/bottom paths
    val commandChannel = Channel<NavScrollCommand>(Channel.CONFLATED)
    var commandSeq: Long = 0L
    var latestCommand: NavScrollCommand? = null
    var lastDispatchedCommand: NavScrollCommand? = null
    var pendingReleaseFlush: Boolean = false
    private var pendingFastCommand: NavScrollCommand? = null
    private var frameCallbackScheduled: Boolean = false
    private var asyncFlushInFlight: Boolean = false

    private val scrollFrameCallback = Choreographer.FrameCallback {
        frameCallbackScheduled = false
        val cmd = pendingFastCommand ?: return@FrameCallback
        pendingFastCommand = null
        if (cmd != latestCommand || cmd == lastDispatchedCommand) return@FrameCallback
        if (cmd.conversationId != conversationId ||
            cmd.generation != conversationGeneration ||
            cmd.replyPathKey != replyPathKey
        ) {
            return@FrameCallback
        }
        val r = reading
        if (asyncFlushInFlight || pendingReleaseFlush || r?.hasPinPadding == true || cmd is NavScrollCommand.CommitBottom) {
            commandChannel.trySend(cmd)
            return@FrameCallback
        }
        when (cmd) {
            is NavScrollCommand.ToTop -> {
                r?.releaseBottomPin(suppressCurrentLayout = true)
                listState.requestScrollToItem(0, 0)
                lastDispatchedCommand = cmd
            }
            is NavScrollCommand.PreviewBottom -> {
                val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                listState.requestScrollToItem(target)
                lastDispatchedCommand = cmd
            }
            is NavScrollCommand.ToRow -> {
                val resolvedIdx = resolveValidatedRowIndex(
                    expectedIndex = cmd.rowIndex,
                    expectedKey = cmd.rowKey,
                    expectedMessageId = cmd.messageId,
                    visibleHistory = visibleHistory,
                    displayProjection = displayProjection,
                    activeLiveRow = activeLiveRow,
                )
                if (resolvedIdx >= 0) {
                    r?.releaseBottomPin(suppressCurrentLayout = true)
                    listState.requestScrollToItem(resolvedIdx, cmd.offsetPx)
                    lastDispatchedCommand = cmd
                } else if (active) {
                    abortActiveGesture(clearExpanded = false)
                }
            }
            is NavScrollCommand.CommitBottom -> {
                commandChannel.trySend(cmd)
            }
        }
    }

    fun cancelFastFrameCallback() {
        pendingFastCommand = null
        if (frameCallbackScheduled) {
            frameCallbackScheduled = false
            Choreographer.getInstance().removeFrameCallback(scrollFrameCallback)
        }
    }

    fun emitCommand(cmd: NavScrollCommand) {
        latestCommand = cmd
        val fastEligible = !asyncFlushInFlight &&
            !pendingReleaseFlush &&
            cmd !is NavScrollCommand.CommitBottom &&
            reading?.hasPinPadding != true
        if (fastEligible) {
            pendingFastCommand = cmd
            if (!frameCallbackScheduled) {
                frameCallbackScheduled = true
                Choreographer.getInstance().postFrameCallback(scrollFrameCallback)
            }
        } else {
            cancelFastFrameCallback()
            commandChannel.trySend(cmd)
        }
    }

    fun drainPendingCommands() {
        cancelFastFrameCallback()
        latestCommand = null
        lastDispatchedCommand = null
        pendingReleaseFlush = false
        while (commandChannel.tryReceive().isSuccess) {
            // Drain stale conflated command from a previous conversation or branch.
        }
        if (!active) {
            reading?.updateNavigatorDragging(false)
        }
    }

    fun cancelSnippetFlush() {
        snippetFlushJob?.cancel()
        snippetFlushJob = null
    }

    fun clearDragState() {
        cancelSnippetFlush()
        active = false
        pointerDown = false
        frozenGeometry = null
        stageIndex = 0
        isPerItemStage = false
        inInternalMode = false
        inwardDx = 0f
        tooltipMeta = ""
        tooltipSnippet = ""
        tooltipDepthLevel = 1
        snippetPendingFlush = false
        lastSnippetUpdateMs = Long.MIN_VALUE / 4
        snapshot = null
        stages = emptyList()
        longModel = null
        waitingLongLayoutForRow = -1
        takeoverDone = false
        fromCurrent = false
        latched = false
        targetToBottom = false
        hapticEngine.reset()
    }

    fun scheduleCollapse() {
        collapseJob?.cancel()
        collapseJob = scope.launch {
            delay(EXPAND_COLLAPSE_DELAY_MS)
            if (!active && !pointerDown && !a11yFocused) {
                expanded = false
            }
        }
    }

    fun cancelCollapse() {
        collapseJob?.cancel()
        collapseJob = null
    }

    fun abortActiveGesture(clearExpanded: Boolean = false) {
        val wasDragging = active || takeoverDone || pendingReleaseFlush
        cancelFastFrameCallback()
        pendingReleaseFlush = false
        latestCommand = null
        while (commandChannel.tryReceive().isSuccess) {
            // Drop any buffered command from the aborted gesture or discrete jump.
        }
        clearDragState()
        coordinator?.navigatorDragActive = false
        if (wasDragging) {
            reading?.updateNavigatorDragging(false)
        }
        if (clearExpanded || !a11yFocused) {
            cancelCollapse()
            expanded = false
        } else if (expanded) {
            scheduleCollapse()
        }
    }

    fun formatCount(value: Int): String {
        if (!useAsciiGrouping) return numberFormat.format(value)
        if (value in 0..999) return value.toString()
        val raw = value.toString()
        val len = raw.length
        counterSb.setLength(0)
        for (i in 0 until len) {
            if (i > 0 && (len - i) % 3 == 0) counterSb.append(',')
            counterSb.append(raw[i])
        }
        return counterSb.toString()
    }

    fun captureSnapshot(geom: RailGeometry, includeScrollPosition: Boolean = true): GestureSnapshot {
        val proj = displayProjection
        val hist = visibleHistory
        val live = activeLiveRow
        val count = totalRowCount
        val startIdx: Int
        val startOff: Int
        val atBottom: Boolean
        if (includeScrollPosition) {
            atBottom = (reading?.isEffectivelyAtBottom(listState) ?: listState.isAtChatBottom()) && listState.canScrollBackward
            startIdx = if (count <= 0) 0 else if (atBottom) {
                count - 1
            } else {
                listState.firstVisibleItemIndex.coerceIn(0, count - 1)
            }
            startOff = if (atBottom) 0 else listState.firstVisibleItemScrollOffset
        } else {
            atBottom = false
            startIdx = 0
            startOff = 0
        }
        val hasDecor = proj != null &&
            (proj.noteRowIndexById.isNotEmpty() || proj.collapsedGroupByNodeId.isNotEmpty())
        return GestureSnapshot(
            conversationId = conversationId,
            generation = conversationGeneration,
            replyPathKey = replyPathKey,
            visibleHistory = hist,
            displayProjection = proj,
            liveNodeId = live?.nodeId,
            liveRowRef = live,
            totalRowCount = count,
            hasDecorativeRows = hasDecor,
            containerWidthPx = geom.containerWidth,
            containerHeightPx = geom.containerHeight,
            startRowIndex = startIdx,
            startRowOffset = startOff,
            startedAtBottom = atBottom,
            formattedTotal = formatCount(count.coerceAtLeast(1)),
            expandedOriginalParts = chatRows?.expandedOriginalPartsByMsg ?: emptyMap(),
            expandedCollapsedRuns = chatRows?.expandedCollapsedRunsByMsg ?: emptyMap(),
        )
    }

    fun ensureTakeover() {
        if (takeoverDone) return
        takeoverDone = true
        val r = reading
        r?.updateNavigatorDragging(true)
        r?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
        if (listState.isScrollInProgress) {
            scope.launch {
                runCatching { listState.stopScroll(MutatePriority.UserInput) }
            }
        }
    }

    fun triggerStageHaptic(uptimeMs: Long, yPx: Float) {
        val type = hapticEngine.onStageShifted(uptimeMs, yPx / density.density)
        haptic.performHapticFeedback(type)
    }

    fun triggerStepHaptic(
        uptimeMs: Long,
        yDp: Float,
        targetKey: Int,
        unitStepDp: Float,
        isFinestPrecision: Boolean,
        frameStartNanos: Long,
    ) {
        val budgetExceeded = (System.nanoTime() - frameStartNanos) > HAPTIC_FRAME_BUDGET_ABORT_NS
        val type = hapticEngine.onStepChanged(
            uptimeMs = uptimeMs,
            yDp = yDp,
            targetKey = targetKey,
            unitStepDp = unitStepDp,
            isFinestPrecision = isFinestPrecision,
            frameBudgetExceeded = budgetExceeded,
        )
        if (type != null) {
            haptic.performHapticFeedback(type)
        }
    }

    private fun resolveCachedRowLabel(snap: GestureSnapshot, idx: Int): RowLabel {
        val cached = snap.labelCache.getOrNull(idx)
        if (cached != null) return cached
        val isLiveRow = snap.liveRowRef != null && idx == snap.totalRowCount - 1
        val label = resolveRowLabel(context, strings, snap, idx, assistant, loading, replyMessageId)
        if (!isLiveRow && !(loading && replyMessageId != null && snap.messageIdAt(idx) == replyMessageId)) {
            if (idx in snap.labelCache.indices) {
                snap.labelCache[idx] = label
            }
        }
        return label
    }

    fun updateTooltip(
        snap: GestureSnapshot,
        uptimeMs: Long = SystemClock.uptimeMillis(),
        forceSnippet: Boolean = false,
    ) {
        val n = snap.totalRowCount.coerceAtLeast(1)
        val idx = targetRowIndex.coerceIn(0, n - 1)
        val label = resolveCachedRowLabel(snap, idx)
        val formattedIdx = formatCount(idx + 1)
        val counter = if (snap.hasDecorativeRows) {
            context.getString(R.string.chat_nav_counter_items, formattedIdx, snap.formattedTotal)
        } else {
            "$formattedIdx / ${snap.formattedTotal}"
        }

        if (inInternalMode) {
            tooltipDepthLevel = 4
            val stop = longModel?.stops?.getOrNull(internalStopIndex)
            val sectionPart = when {
                stop == null -> counter
                stop.isParagraph -> context.getString(
                    R.string.chat_nav_stage_section,
                    stop.paragraphIndex,
                    stop.paragraphTotal,
                )
                else -> context.getString(R.string.chat_nav_stage_body_percent, stop.percent)
            }
            tooltipMeta = if (label.role.isNotEmpty()) "$sectionPart · ${label.role}" else sectionPart
            cancelSnippetFlush()
            tooltipSnippet = stop?.resolvePreview()?.takeIf { it.isNotEmpty() } ?: label.snippet
            lastSnippetUpdateMs = uptimeMs
            snippetPendingFlush = false
            return
        }

        val currentStage = stages.getOrNull(stageIndex)
        tooltipDepthLevel = when {
            targetToBottom -> 1
            currentStage?.isGlobal != false -> 1
            currentStage.isPerItem -> 3
            else -> 2
        }
        val stagePrefix = when {
            targetToBottom -> strings.atBottom
            currentStage?.isGlobal != false -> strings.stageAll
            currentStage.isPerItem -> strings.stageStep
            else -> {
                val span = currentStage.span
                val res = if (snap.hasDecorativeRows) R.string.chat_nav_stage_nearby_items else R.string.chat_nav_stage_nearby
                context.getString(res, formatCount(span))
            }
        }
        tooltipMeta = if (label.role.isNotEmpty()) {
            "$stagePrefix · $counter · ${label.role}"
        } else {
            "$stagePrefix · $counter"
        }

        val allowSnippetNow = forceSnippet ||
            !hapticEngine.isFastScrubbing ||
            (uptimeMs - lastSnippetUpdateMs >= TOOLTIP_FAST_SNIPPET_THROTTLE_MS)
        if (allowSnippetNow) {
            cancelSnippetFlush()
            tooltipSnippet = label.snippet
            lastSnippetUpdateMs = uptimeMs
            snippetPendingFlush = false
        } else {
            snippetPendingFlush = true
            if (snippetFlushJob?.isActive != true) {
                val waitMs = (TOOLTIP_FAST_SNIPPET_THROTTLE_MS - (uptimeMs - lastSnippetUpdateMs))
                    .coerceIn(1L, TOOLTIP_FAST_SNIPPET_THROTTLE_MS)
                snippetFlushJob = scope.launch {
                    delay(waitMs)
                    val curSnap = snapshot
                    if (active && snippetPendingFlush && curSnap != null) {
                        val curN = curSnap.totalRowCount.coerceAtLeast(1)
                        val curIdx = targetRowIndex.coerceIn(0, curN - 1)
                        tooltipSnippet = resolveCachedRowLabel(curSnap, curIdx).snippet
                        lastSnippetUpdateMs = SystemClock.uptimeMillis()
                        snippetPendingFlush = false
                    }
                }
            }
        }
    }

    fun flushDeferredSnippetIfNeeded(snap: GestureSnapshot, uptimeMs: Long) {
        if (!snippetPendingFlush) return
        if (!hapticEngine.isFastScrubbing || (uptimeMs - lastSnippetUpdateMs >= TOOLTIP_FAST_SNIPPET_THROTTLE_MS)) {
            cancelSnippetFlush()
            val n = snap.totalRowCount.coerceAtLeast(1)
            val idx = targetRowIndex.coerceIn(0, n - 1)
            tooltipSnippet = resolveCachedRowLabel(snap, idx).snippet
            lastSnippetUpdateMs = uptimeMs
            snippetPendingFlush = false
        }
    }

    fun queueRowScroll(
        snap: GestureSnapshot,
        rowIndex: Int,
        offsetPx: Int,
        toBottom: Boolean,
        commitBottom: Boolean = false,
    ) {
        val token = ++commandSeq
        if (toBottom) {
            emitCommand(
                if (commitBottom) {
                    NavScrollCommand.CommitBottom(token, snap.conversationId, snap.generation, snap.replyPathKey)
                } else {
                    NavScrollCommand.PreviewBottom(token, snap.conversationId, snap.generation, snap.replyPathKey)
                }
            )
        } else if (rowIndex <= 0 && offsetPx <= 0) {
            emitCommand(NavScrollCommand.ToTop(token, snap.conversationId, snap.generation, snap.replyPathKey))
        } else {
            val key = snap.rowKeyAt(rowIndex) ?: return
            emitCommand(
                NavScrollCommand.ToRow(
                    token = token,
                    conversationId = snap.conversationId,
                    generation = snap.generation,
                    replyPathKey = snap.replyPathKey,
                    rowIndex = rowIndex,
                    rowKey = key,
                    messageId = snap.messageIdAt(rowIndex),
                    offsetPx = offsetPx.coerceAtLeast(0),
                )
            )
        }
    }

    fun buildLongModelIfEligible(
        snap: GestureSnapshot,
        rowIndex: Int,
        geom: RailGeometry,
        requireLongThreshold: Boolean,
    ): LongRowModel? {
        val key = snap.rowKeyAt(rowIndex) ?: return null
        val info = listState.layoutInfo
        val visibleItem = info.visibleItemsInfo.firstOrNull { it.index == rowIndex && it.key == key }
            ?: return null
        val r = reading
        val realHeight = if (r != null && r.hasPinPadding && r.pinLastNodeRealKey == key && r.pinLastNodeRealHeight > 0) {
            r.pinLastNodeRealHeight
        } else {
            visibleItem.size
        }
        val viewportH = (info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding)
            .takeIf { it > 0 }?.toFloat() ?: geom.readableHeight
        if (requireLongThreshold && snap.totalRowCount > 1 && realHeight <= viewportH * LONG_ROW_VIEWPORT_RATIO) {
            return null
        }
        val maxOffset = (realHeight - viewportH).roundToInt().coerceAtLeast(0)
        if (maxOffset <= 0) return null

        val node = snap.messageNodeAt(rowIndex)
        val nodeId = node?.id
        val messageId = node?.currentMessage?.id
        val textLayout = if (r != null && nodeId != null && messageId != null) {
            r.rows[nodeId]?.takeIf { it.message == messageId && it.item?.isAttached == true }
        } else null

        val marginPx = with(density) { 12.dp.toPx() }
        val stops = buildInternalStops(r, textLayout, realHeight, viewportH, maxOffset, marginPx)
        if (stops.size <= 1) return null
        val trackedRevision = if (textLayout != null && textLayout.paragraphs.isNotEmpty()) {
            textLayout.revision
        } else null
        return LongRowModel(
            rowIndex = rowIndex,
            rowKey = key,
            nodeId = nodeId,
            messageId = messageId,
            layoutRevision = trackedRevision,
            realHeightPx = realHeight,
            maxOffsetPx = maxOffset,
            hasParagraphs = stops.any { it.isParagraph },
            stops = stops,
        )
    }

    fun enterInternalMode(
        snap: GestureSnapshot,
        model: LongRowModel,
        y: Float,
        returnStage: Int,
        enterPx: Float,
        exitPx: Float,
    ) {
        val visibleItem = listState.layoutInfo.visibleItemsInfo.firstOrNull {
            it.index == model.rowIndex && it.key == model.rowKey
        }
        val currentOffset = if (visibleItem != null) {
            (-visibleItem.offset).coerceIn(0, model.maxOffsetPx)
        } else {
            currentRowOffset.coerceIn(0, model.maxOffsetPx)
        }
        val nearestIdx = findNearestStopIndex(model.stops, currentOffset)
        longModel = model
        inInternalMode = true
        isPerItemStage = true
        internalStopIndex = nearestIdx
        internalAnchorY = y
        internalAnchorStop = nearestIdx
        internalSubStage = 0
        internalReturnStage = returnStage
        internalEnterPx = enterPx
        internalExitPx = exitPx
        currentRowOffset = currentOffset
        waitingLongLayoutForRow = -1
        updateTooltip(snap)
    }

    fun dispatchDiscreteNonBottomScroll(
        snap: GestureSnapshot,
        rowIndex: Int,
        offsetPx: Int,
    ) {
        val clampedOffset = offsetPx.coerceAtLeast(0)
        val isTop = rowIndex <= 0 && clampedOffset <= 0
        val key = if (isTop) null else (snap.rowKeyAt(rowIndex) ?: return)
        val r = reading
        r?.notifyNavigatorTakeover()
        r?.updateNavigatorDragging(true)
        r?.releaseScrollLocks(clearPin = true, suppressCurrentLayout = true)
        pendingReleaseFlush = true
        if (listState.isScrollInProgress) {
            scope.launch { runCatching { listState.stopScroll(MutatePriority.UserInput) } }
        }
        val token = ++commandSeq
        if (isTop) {
            emitCommand(NavScrollCommand.ToTop(token, snap.conversationId, snap.generation, snap.replyPathKey))
        } else {
            emitCommand(
                NavScrollCommand.ToRow(
                    token = token,
                    conversationId = snap.conversationId,
                    generation = snap.generation,
                    replyPathKey = snap.replyPathKey,
                    rowIndex = rowIndex,
                    rowKey = key!!,
                    messageId = snap.messageIdAt(rowIndex),
                    offsetPx = clampedOffset,
                )
            )
        }
    }

    fun executeDiscreteJump(action: TapSlot, geom: RailGeometry) {
        if (!canShow || overlayBlocked) return
        val snap = captureSnapshot(geom)
        val n = snap.totalRowCount
        if (n <= 0) return
        val r = reading

        if (action is TapSlot.Expand || action is TapSlot.Center) {
            r?.notifyNavigatorTakeover()
            expanded = true
            scheduleCollapse()
            return
        }

        if (n == 1) {
            val model = buildLongModelIfEligible(snap, 0, geom, requireLongThreshold = false)
            when (action) {
                TapSlot.Top -> dispatchDiscreteNonBottomScroll(snap, 0, 0)
                TapSlot.Bottom -> {
                    r?.notifyNavigatorTakeover()
                    if (listState.isScrollInProgress) {
                        scope.launch { runCatching { listState.stopScroll(MutatePriority.UserInput) } }
                    }
                    queueRowScroll(snap, 0, 0, toBottom = true, commitBottom = true)
                }
                TapSlot.Previous, TapSlot.Next -> {
                    val dir = if (action is TapSlot.Previous) -1 else 1
                    val nextOff = if (model != null) {
                        val visibleItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }
                        val curOff = visibleItem?.let { (-it.offset).coerceAtLeast(0) } ?: 0
                        val nextStop = (findNearestStopIndex(model.stops, curOff) + dir).coerceIn(0, model.stops.lastIndex)
                        model.stops[nextStop].offsetPx
                    } else {
                        val step = (geom.readableHeight * LONG_SECTION_VIEWPORT_RATIO).roundToInt()
                        (listState.firstVisibleItemScrollOffset + dir * step).coerceAtLeast(0)
                    }
                    dispatchDiscreteNonBottomScroll(snap, 0, nextOff)
                }
                is TapSlot.Proportional -> {
                    val frac = ((action.railLocalY - geom.endCapPx) / geom.trackHeight).coerceIn(0f, 1f)
                    val nextOff = if (model != null) {
                        val idx = (frac * model.stops.lastIndex).roundToInt().coerceIn(0, model.stops.lastIndex)
                        model.stops[idx].offsetPx
                    } else {
                        val itemSize = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }?.size ?: 0
                        val maxOff = (itemSize - geom.readableHeight.roundToInt()).coerceAtLeast(0)
                        (frac * maxOff).roundToInt()
                    }
                    dispatchDiscreteNonBottomScroll(snap, 0, nextOff)
                }
                TapSlot.Expand, TapSlot.Center -> Unit
            }
            expanded = true
            scheduleCollapse()
            return
        }

        val visibleFirst = listState.firstVisibleItemIndex.coerceIn(0, n - 1)
        when (action) {
            TapSlot.Top -> dispatchDiscreteNonBottomScroll(snap, 0, 0)
            TapSlot.Bottom -> {
                r?.notifyNavigatorTakeover()
                if (listState.isScrollInProgress) {
                    scope.launch { runCatching { listState.stopScroll(MutatePriority.UserInput) } }
                }
                queueRowScroll(snap, n - 1, 0, toBottom = true, commitBottom = true)
            }
            TapSlot.Previous -> {
                val target = if (visibleFirst == n - 1 && listState.firstVisibleItemScrollOffset > 0) {
                    n - 1
                } else {
                    (visibleFirst - 1).coerceAtLeast(0)
                }
                dispatchDiscreteNonBottomScroll(snap, target, 0)
            }
            TapSlot.Next -> {
                dispatchDiscreteNonBottomScroll(snap, (visibleFirst + 1).coerceAtMost(n - 1), 0)
            }
            is TapSlot.Proportional -> {
                val frac = ((action.railLocalY - geom.endCapPx) / geom.trackHeight).coerceIn(0f, 1f)
                val target = (frac * (n - 1)).roundToInt().coerceIn(0, n - 1)
                dispatchDiscreteNonBottomScroll(snap, target, 0)
            }
            TapSlot.Expand, TapSlot.Center -> Unit
        }
        expanded = true
        scheduleCollapse()
    }

    fun buildA11yStateDescription(currentDiscreteIndex: Int): String {
        val geom = activeGeometry ?: return ""
        val snap = captureSnapshot(geom, includeScrollPosition = false)
        if (snap.totalRowCount <= 0) return ""
        val clampedIdx = currentDiscreteIndex.coerceIn(0, snap.totalRowCount - 1)
        val label = resolveRowLabel(context, strings, snap, clampedIdx, assistant, loading, replyMessageId)
        val formattedIdx = formatCount(clampedIdx + 1)
        val counter = if (snap.hasDecorativeRows) {
            context.getString(R.string.chat_nav_counter_items, formattedIdx, snap.formattedTotal)
        } else {
            "$formattedIdx / ${snap.formattedTotal}"
        }
        return buildList {
            add(counter)
            if (label.role.isNotEmpty()) add(label.role)
            if (label.snippet.isNotEmpty()) add(label.snippet)
        }.joinToString(" · ")
    }

    fun stepSectionA11y(currentDiscreteIndex: Int, delta: Int): Boolean {
        if (!canShow || overlayBlocked) return false
        val geom = activeGeometry ?: return false
        val snap = captureSnapshot(geom)
        val model = buildLongModelIfEligible(snap, currentDiscreteIndex, geom, requireLongThreshold = false) ?: return false
        val visibleItem = listState.layoutInfo.visibleItemsInfo.firstOrNull {
            it.index == model.rowIndex && it.key == model.rowKey
        }
        val curOff = visibleItem?.let { (-it.offset).coerceAtLeast(0) } ?: 0
        val curStop = findNearestStopIndex(model.stops, curOff)
        val nextStop = (curStop + delta).coerceIn(0, model.stops.lastIndex)
        if (nextStop == curStop) return false
        dispatchDiscreteNonBottomScroll(snap, model.rowIndex, model.stops[nextStop].offsetPx)
        return true
    }

    fun publishCoordinatorRegion() {
        val coord = coordinator ?: return
        val geom = activeGeometry
        if (!canShow || overlayBlocked || geom == null) {
            coord.navigatorRegion = null
            if (!active) coord.navigatorDragActive = false
            return
        }
        val origin = containerScreenOrigin
        val left = origin.x + geom.railLeft
        val right = left + geom.touchWidth
        val showFullRail = expanded || active
        val railBounds = if (showFullRail) {
            Rect(left, origin.y + geom.railTop, right, origin.y + geom.railTop + geom.railHeight)
        } else {
            Rect(left, origin.y + geom.restTop, right, origin.y + geom.restTop + geom.restHeight)
        }
        val gripBounds = if (showFullRail && !active) {
            val frac = currentIdleProgressFraction(listState, reading, totalRowCount)
            val centerY = origin.y + geom.trackTop + frac * geom.trackHeight
            val halfBand = with(density) { CENTER_GRIP_HALF_HEIGHT.toPx() }
            val top = (centerY - halfBand).coerceAtLeast(railBounds.top)
            val bottom = (centerY + halfBand).coerceAtMost(railBounds.bottom)
            if (bottom > top) Rect(left = left, top = top, right = right, bottom = bottom) else Rect.Zero
        } else {
            railBounds
        }
        coord.navigatorRegion = ChatDrawerCoordinator.NavigatorTouchRegion(
            railBounds = railBounds,
            gripBounds = gripBounds,
            onLeft = onLeft,
            outerEdgeReservePx = geom.outerEdgeReservePx,
        )
    }

    fun checkLongLayoutUpdate(waitingRow: Int, revision: Int?, modelItemSize: Int) {
        val snap = snapshot ?: return
        val geom = activeGeometry ?: return
        if (waitingRow >= 0 && !inInternalMode && waitingRow == targetRowIndex) {
            val model = buildLongModelIfEligible(snap, waitingRow, geom, requireLongThreshold = true)
            if (model != null) {
                val enterPx = waitingLongLayoutInwardDx
                val exitPx = (enterPx - with(density) { 15.dp.toPx() }).coerceAtLeast(with(density) { 14.dp.toPx() })
                enterInternalMode(snap, model, tipY, stageIndex, enterPx, exitPx)
                triggerStageHaptic(SystemClock.uptimeMillis(), tipY)
            }
        } else if (inInternalMode) {
            val curModel = longModel ?: return
            // Streaming or unmeasured height-percentage mode stays frozen for the entire drag.
            if (curModel.layoutRevision == null) return
            val r = reading
            val effectiveItemHeight = if (
                r != null && r.hasPinPadding && r.pinLastNodeRealKey == curModel.rowKey && r.pinLastNodeRealHeight > 0
            ) {
                r.pinLastNodeRealHeight
            } else {
                modelItemSize
            }
            val revChanged = revision != null && revision != curModel.layoutRevision
            val heightChanged = effectiveItemHeight > 0 && abs(effectiveItemHeight - curModel.realHeightPx) > 2
            if (revChanged || heightChanged) {
                val rebuilt = buildLongModelIfEligible(snap, curModel.rowIndex, geom, requireLongThreshold = false)
                if (rebuilt != null &&
                    rebuilt.layoutRevision != null &&
                    rebuilt.rowKey == curModel.rowKey &&
                    rebuilt.messageId == curModel.messageId
                ) {
                    val visibleItem = listState.layoutInfo.visibleItemsInfo.firstOrNull {
                        it.index == rebuilt.rowIndex && it.key == rebuilt.rowKey
                    }
                    val currentOff = visibleItem?.let {
                        (-it.offset).coerceIn(0, rebuilt.maxOffsetPx)
                    } ?: currentRowOffset.coerceIn(0, rebuilt.maxOffsetPx)
                    val reanchoredStop = findNearestStopIndex(rebuilt.stops, currentOff)
                    longModel = rebuilt
                    internalStopIndex = reanchoredStop
                    internalAnchorStop = reanchoredStop
                    internalAnchorY = tipY
                    currentRowOffset = currentOff
                    updateTooltip(snap)
                }
            }
        }
    }

    suspend fun runScrollCommandLoop(
        expectedConvId: Uuid,
        expectedGen: Long,
        expectedPath: String,
    ) {
        try {
            while (true) {
                commandChannel.receive()
                withFrameNanos { }
                val cmd = latestCommand ?: run {
                    if (!active) {
                        pendingReleaseFlush = false
                        reading?.updateNavigatorDragging(false)
                    }
                    continue
                }
                if (cmd == lastDispatchedCommand) {
                    if (pendingReleaseFlush && !active) {
                        pendingReleaseFlush = false
                        reading?.updateNavigatorDragging(false)
                    }
                    continue
                }
                if (cmd.conversationId != expectedConvId ||
                    cmd.generation != expectedGen ||
                    cmd.replyPathKey != expectedPath ||
                    conversationId != expectedConvId ||
                    conversationGeneration != expectedGen ||
                    replyPathKey != expectedPath
                ) {
                    latestCommand = null
                    if (!active) {
                        pendingReleaseFlush = false
                        reading?.updateNavigatorDragging(false)
                    }
                    continue
                }

                val r = reading
                asyncFlushInFlight = true
                try {
                    when (cmd) {
                        is NavScrollCommand.ToTop -> {
                            if (r?.hasPinPadding == true) r.clearPinPadding()
                            r?.releaseBottomPin(suppressCurrentLayout = true)
                            listState.requestScrollToItem(0, 0)
                            lastDispatchedCommand = cmd
                        }
                        is NavScrollCommand.PreviewBottom -> {
                            if (r?.hasPinPadding == true) {
                                r.clearPinPadding()
                                withFrameNanos { }
                            }
                            val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                            listState.requestScrollToItem(target)
                            lastDispatchedCommand = cmd
                        }
                        is NavScrollCommand.CommitBottom -> {
                            if (r != null) {
                                val hadPadding = r.hasPinPadding
                                r.onUserTakeover?.invoke()
                                r.releaseActiveMessagePin()
                                r.clearPinPadding()
                                if (hadPadding) withFrameNanos { }
                                if (active || (latestCommand != null && latestCommand != cmd)) {
                                    lastDispatchedCommand = cmd
                                    continue
                                }
                                pendingReleaseFlush = false
                                r.updateNavigatorDragging(false)
                                val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                r.requestScrollToBottom(target)
                            } else {
                                if (pendingReleaseFlush && !active) pendingReleaseFlush = false
                                val target = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                listState.requestScrollToItem(target)
                            }
                            lastDispatchedCommand = cmd
                        }
                        is NavScrollCommand.ToRow -> {
                            val resolvedIdx = resolveValidatedRowIndex(
                                expectedIndex = cmd.rowIndex,
                                expectedKey = cmd.rowKey,
                                expectedMessageId = cmd.messageId,
                                visibleHistory = visibleHistory,
                                displayProjection = displayProjection,
                                activeLiveRow = activeLiveRow,
                            )
                            if (resolvedIdx >= 0) {
                                if (r?.hasPinPadding == true) {
                                    r.clearPinPadding()
                                    withFrameNanos { }
                                    val afterIdx = resolveValidatedRowIndex(
                                        expectedIndex = resolvedIdx,
                                        expectedKey = cmd.rowKey,
                                        expectedMessageId = cmd.messageId,
                                        visibleHistory = visibleHistory,
                                        displayProjection = displayProjection,
                                        activeLiveRow = activeLiveRow,
                                    )
                                    if (afterIdx >= 0) {
                                        r.releaseBottomPin(suppressCurrentLayout = true)
                                        listState.requestScrollToItem(afterIdx, cmd.offsetPx)
                                        lastDispatchedCommand = cmd
                                    }
                                } else {
                                    r?.releaseBottomPin(suppressCurrentLayout = true)
                                    listState.requestScrollToItem(resolvedIdx, cmd.offsetPx)
                                    lastDispatchedCommand = cmd
                                }
                            } else if (active) {
                                abortActiveGesture(clearExpanded = false)
                            }
                        }
                    }

                    if (pendingReleaseFlush && !active) {
                        withFrameNanos { }
                        if (!active && (latestCommand == null || latestCommand == cmd)) {
                            pendingReleaseFlush = false
                            if (cmd !is NavScrollCommand.CommitBottom) {
                                r?.releaseBottomPin(suppressCurrentLayout = true)
                            }
                            reading?.updateNavigatorDragging(false)
                        }
                    }
                } finally {
                    asyncFlushInFlight = false
                }
                val newest = latestCommand
                if (newest != null && newest != lastDispatchedCommand && newest != cmd) {
                    commandChannel.trySend(newest)
                }
            }
        } finally {
            asyncFlushInFlight = false
            if (!active) {
                pendingReleaseFlush = false
                reading?.updateNavigatorDragging(false)
            }
        }
    }

    fun beginDrag(
        geom: RailGeometry,
        downContainerY: Float,
        baselineY: Float,
        baselineUptimeMs: Long,
        initialY: Float,
        initialInward: Float,
        startUptimeMs: Long,
        startedOnGrip: Boolean,
        perItemStepPx: Float,
        bottomEndZoneBasePx: Float,
    ): Boolean {
        val snap = captureSnapshot(geom)
        if (snap.totalRowCount <= 0) return false

        pendingReleaseFlush = false
        tooltipPlacedBelow = false
        snapshot = snap
        stages = buildZoomStages(snap.totalRowCount, geom.trackHeight, perItemStepPx, geom.containerWidth, density)
        active = true
        expanded = true
        stageIndex = 0
        isPerItemStage = stages.firstOrNull()?.isPerItem == true
        inInternalMode = false
        longModel = null
        waitingLongLayoutForRow = -1
        downY = downContainerY
        tipY = initialY
        inwardDx = initialInward.coerceAtLeast(0f)
        arrivedInwardDx = inwardDx
        targetRowIndex = snap.startRowIndex
        currentRowOffset = snap.startRowOffset
        targetToBottom = false
        fromCurrent = startedOnGrip
        latched = startedOnGrip
        anchorY = downContainerY
        anchorRowIndex = snap.startRowIndex

        val densityPx = density.density
        hapticEngine.beginDrag(
            baselineYDp = baselineY / densityPx,
            baselineUptimeMs = baselineUptimeMs,
            startYDp = initialY / densityPx,
            startInwardDp = inwardDx / densityPx,
            startUptimeMs = startUptimeMs,
            startedAtTop = snap.startRowIndex == 0 && snap.startRowOffset == 0 && !snap.startedAtBottom,
            startedAtBottom = snap.startedAtBottom,
        )

        coordinator?.navigatorDragActive = true
        ensureTakeover()

        if (snap.totalRowCount == 1) {
            val model = buildLongModelIfEligible(snap, 0, geom, requireLongThreshold = false)
            if (model != null) {
                enterInternalMode(snap, model, downContainerY, returnStage = 0, enterPx = 0f, exitPx = -1f)
            } else {
                updateTooltip(snap, startUptimeMs, forceSnippet = true)
            }
        } else if (!startedOnGrip) {
            val bottomZone = min(bottomEndZoneBasePx, geom.trackHeight * 0.08f)
            val effH = (geom.trackHeight - bottomZone).coerceAtLeast(1f)
            val yFromTrack = (initialY - geom.trackTop).coerceIn(0f, effH)
            val idx = ((yFromTrack / effH) * (snap.totalRowCount - 1)).roundToInt().coerceIn(0, snap.totalRowCount - 1)
            targetRowIndex = idx
            anchorRowIndex = idx
            anchorY = initialY
            currentRowOffset = 0
            queueRowScroll(snap, idx, 0, toBottom = false)
            updateTooltip(snap, startUptimeMs, forceSnippet = true)
        } else {
            updateTooltip(snap, startUptimeMs, forceSnippet = true)
        }
        return true
    }

    fun handleDragMove(
        geom: RailGeometry,
        y: Float,
        inward: Float,
        uptimeMs: Long,
        frameStartNanos: Long,
        perItemStepPx: Float,
        minInwardFilterPx: Float,
        driftFilterInwardPx: Float,
        driftFilterVertPx: Float,
        bottomEndZoneBasePx: Float,
        extraBottomPushCapPx: Float,
        topCapTolerancePx: Float,
        paraExtraInwardPx: Float,
        paraHystPx: Float,
        minExitPx: Float,
        firstLongEnterFallbackPx: Float,
        subStageDeltaPx: Float,
        subStageHystPx: Float,
        internalMinStepPx: Float,
        internalMaxStepPx: Float,
    ): Boolean {
        val snap = snapshot ?: return false
        if (conversationId != snap.conversationId ||
            conversationGeneration != snap.generation ||
            replyPathKey != snap.replyPathKey ||
            overlayBlocked
        ) {
            return false
        }

        val densityPx = density.density
        val prevInward = inwardDx
        tipY = y
        inwardDx = inward.coerceIn(0f, geom.containerWidth)
        val yDp = y / densityPx
        hapticEngine.onPointerSample(yDp = yDp, inwardDp = inwardDx / densityPx, uptimeMs = uptimeMs)

        val n = snap.totalRowCount
        if (n == 1) {
            val model = longModel ?: buildLongModelIfEligible(snap, 0, geom, requireLongThreshold = false)?.also {
                enterInternalMode(snap, it, y, returnStage = 0, enterPx = 0f, exitPx = -1f)
            }
            if (model != null) {
                stepInternalSelection(
                    snap = snap,
                    model = model,
                    geom = geom,
                    y = y,
                    yDp = yDp,
                    inward = inwardDx,
                    uptimeMs = uptimeMs,
                    frameStartNanos = frameStartNanos,
                    perItemStepPx = perItemStepPx,
                    subStageDeltaPx = subStageDeltaPx,
                    subStageHystPx = subStageHystPx,
                    internalMinStepPx = internalMinStepPx,
                    internalMaxStepPx = internalMaxStepPx,
                )
            }
            return true
        }

        if (inInternalMode) {
            val model = longModel
            if (model == null || inwardDx < internalExitPx) {
                val returnStage = internalReturnStage.coerceIn(0, stages.lastIndex)
                inInternalMode = false
                longModel = null
                waitingLongLayoutForRow = -1
                stageIndex = returnStage
                isPerItemStage = stages.getOrNull(returnStage)?.isPerItem == true
                anchorY = y
                anchorRowIndex = targetRowIndex
                latched = true
                arrivedInwardDx = inwardDx
                triggerStageHaptic(uptimeMs, y)
                updateTooltip(snap, uptimeMs, forceSnippet = true)
                return true
            }
            stepInternalSelection(
                snap = snap,
                model = model,
                geom = geom,
                y = y,
                yDp = yDp,
                inward = inwardDx,
                uptimeMs = uptimeMs,
                frameStartNanos = frameStartNanos,
                perItemStepPx = perItemStepPx,
                subStageDeltaPx = subStageDeltaPx,
                subStageHystPx = subStageHystPx,
                internalMinStepPx = internalMinStepPx,
                internalMaxStepPx = internalMaxStepPx,
            )
            return true
        }

        // Check horizontal stage changes & long-reply entry (reusing candidateLongRow to avoid double build)
        val curStage = stageIndex.coerceIn(0, stages.lastIndex)
        var nextStage = curStage
        var candidateLongRow: LongRowModel? = null
        var paraEnterThreshold = 0f

        if (curStage > 0) {
            var s = curStage
            while (s > 0 && inwardDx < stages[s].exitPx) s--
            nextStage = s
        }

        if (nextStage == curStage && inwardDx >= prevInward - 0.5f) {
            val nextS = curStage + 1
            if (fromCurrent && curStage == 0) {
                val firstEnter = stages.getOrNull(1)?.enterPx ?: firstLongEnterFallbackPx
                if (inwardDx >= firstEnter) {
                    val found = buildLongModelIfEligible(snap, targetRowIndex, geom, true)
                    if (found != null) {
                        candidateLongRow = found
                        paraEnterThreshold = firstEnter
                    }
                }
            }
            if (candidateLongRow == null && nextS < stages.size && inwardDx >= stages[nextS].enterPx) {
                val pauseThreshold = max(stages[nextS].enterPx, arrivedInwardDx + paraExtraInwardPx)
                val pausedLong = if (curStage > 0 && inwardDx >= pauseThreshold && prevInward < pauseThreshold) {
                    buildLongModelIfEligible(snap, targetRowIndex, geom, true)
                } else null
                if (pausedLong != null) {
                    candidateLongRow = pausedLong
                    paraEnterThreshold = pauseThreshold
                } else {
                    var s = curStage
                    while (s + 1 < stages.size && inwardDx >= stages[s + 1].enterPx) s++
                    nextStage = s
                }
            } else if (candidateLongRow == null && curStage == stages.lastIndex) {
                val baseEnter = stages.last().enterPx
                val maxCap = (geom.containerWidth * 0.58f).coerceAtLeast(baseEnter + paraExtraInwardPx)
                val threshold = max(baseEnter + paraExtraInwardPx, arrivedInwardDx + paraExtraInwardPx).coerceAtMost(maxCap)
                if (inwardDx >= threshold) {
                    val found = buildLongModelIfEligible(snap, targetRowIndex, geom, true)
                    if (found != null) {
                        candidateLongRow = found
                        paraEnterThreshold = threshold
                    } else {
                        val targetKey = snap.rowKeyAt(targetRowIndex)
                        val laidOut = targetKey != null && listState.layoutInfo.visibleItemsInfo.any {
                            it.index == targetRowIndex && it.key == targetKey
                        }
                        if (!laidOut) {
                            waitingLongLayoutForRow = targetRowIndex
                            waitingLongLayoutInwardDx = threshold
                        }
                    }
                } else {
                    waitingLongLayoutForRow = -1
                }
            }
        }

        if (candidateLongRow != null) {
            val exitPx = (paraEnterThreshold - paraHystPx).coerceAtLeast(minExitPx)
            enterInternalMode(snap, candidateLongRow, y, curStage, paraEnterThreshold, exitPx)
            triggerStageHaptic(uptimeMs, y)
            return true
        }

        // Pure horizontal stage change: preserve target and re-anchor on this frame
        if (nextStage != curStage) {
            stageIndex = nextStage
            isPerItemStage = stages[nextStage].isPerItem
            anchorY = y
            anchorRowIndex = targetRowIndex
            latched = true
            fromCurrent = false
            targetToBottom = false
            waitingLongLayoutForRow = -1
            triggerStageHaptic(uptimeMs, y)
            updateTooltip(snap, uptimeMs, forceSnippet = true)
            return true
        }

        val activeStage = stages[curStage]
        if (activeStage.isGlobal) {
            val driftThreshold = if (inwardDx > minInwardFilterPx) driftFilterInwardPx else driftFilterVertPx
            if (fromCurrent && abs(y - downY) < driftThreshold) return true
            fromCurrent = false

            val bottomZone = min(bottomEndZoneBasePx, geom.trackHeight * 0.08f)
            val effH = (geom.trackHeight - bottomZone).coerceAtLeast(1f)
            val effBottom = geom.trackTop + effH
            val trackBottom = geom.trackTop + geom.trackHeight
            val bottomSnapBaseY = trackBottom - bottomZone * 0.35f

            val f: Float
            val hitTopSnap: Boolean
            val hitBottomSnap: Boolean
            val topSnapBoundaryY: Float
            val bottomSnapBoundaryY: Float
            val localStepPx: Float

            if (!latched) {
                topSnapBoundaryY = geom.trackTop + topCapTolerancePx
                bottomSnapBoundaryY = bottomSnapBaseY
                hitBottomSnap = y >= bottomSnapBoundaryY
                hitTopSnap = !hitBottomSnap && y <= topSnapBoundaryY
                f = ((y - geom.trackTop) / effH).coerceIn(0f, 1f)
                localStepPx = effH / (n - 1).coerceAtLeast(1)
            } else {
                val anchorRatio = anchorRowIndex.toFloat() / (n - 1).coerceAtLeast(1)
                val ay = anchorY
                val upSpan = max(perItemStepPx, ay - geom.trackTop)
                val downSpan = max(perItemStepPx, effBottom - ay)
                f = when {
                    y < ay -> anchorRatio * (1f - ((ay - y) / upSpan).coerceIn(0f, 1f))
                    y > ay -> anchorRatio + (1f - anchorRatio) * ((y - ay) / downSpan).coerceIn(0f, 1f)
                    else -> anchorRatio
                }
                val extraBottomPush = min(bottomZone * 0.65f, extraBottomPushCapPx)
                val reachLastRowY = if (anchorRowIndex >= n - 1) ay else ay + downSpan
                bottomSnapBoundaryY = max(bottomSnapBaseY, reachLastRowY + extraBottomPush)
                hitBottomSnap = y > ay && y >= bottomSnapBoundaryY

                topSnapBoundaryY = if (anchorRowIndex == 0) {
                    geom.trackTop + topCapTolerancePx
                } else {
                    (ay - upSpan) + topCapTolerancePx
                }
                hitTopSnap = !hitBottomSnap && (
                    (anchorRowIndex == 0 && y <= topSnapBoundaryY) ||
                        (y < ay && y <= topSnapBoundaryY)
                    )
                localStepPx = if (y < ay) {
                    upSpan / max(1, anchorRowIndex)
                } else {
                    downSpan / max(1, n - 1 - anchorRowIndex)
                }
            }

            hapticEngine.updateEndStopRearm(
                distFromTopDp = (y - topSnapBoundaryY) / densityPx,
                distFromBottomDp = (bottomSnapBoundaryY - y) / densityPx,
            )

            if (hitBottomSnap) {
                if (!targetToBottom || targetRowIndex != n - 1) {
                    targetRowIndex = n - 1
                    targetToBottom = true
                    currentRowOffset = 0
                    arrivedInwardDx = inwardDx
                    waitingLongLayoutForRow = -1
                    queueRowScroll(snap, n - 1, 0, toBottom = true, commitBottom = false)
                    updateTooltip(snap, uptimeMs, forceSnippet = true)
                }
                hapticEngine.onEndStopReached(isBottom = true, uptimeMs = uptimeMs, yDp = yDp)?.let {
                    haptic.performHapticFeedback(it)
                }
                return true
            }
            if (hitTopSnap) {
                if (targetToBottom || targetRowIndex != 0) {
                    targetRowIndex = 0
                    targetToBottom = false
                    currentRowOffset = 0
                    arrivedInwardDx = inwardDx
                    waitingLongLayoutForRow = -1
                    queueRowScroll(snap, 0, 0, toBottom = false)
                    updateTooltip(snap, uptimeMs, forceSnippet = true)
                }
                hapticEngine.onEndStopReached(isBottom = false, uptimeMs = uptimeMs, yDp = yDp)?.let {
                    haptic.performHapticFeedback(it)
                }
                return true
            }

            val target = (f * (n - 1)).roundToInt().coerceIn(0, n - 1)
            if (target != targetRowIndex || targetToBottom) {
                targetRowIndex = target
                targetToBottom = false
                currentRowOffset = 0
                arrivedInwardDx = inwardDx
                waitingLongLayoutForRow = -1
                queueRowScroll(snap, target, 0, toBottom = false)
                updateTooltip(snap, uptimeMs, forceSnippet = false)
                triggerStepHaptic(
                    uptimeMs = uptimeMs,
                    yDp = yDp,
                    targetKey = target,
                    unitStepDp = localStepPx / densityPx,
                    isFinestPrecision = activeStage.isPerItem,
                    frameStartNanos = frameStartNanos,
                )
            } else {
                flushDeferredSnippetIfNeeded(snap, uptimeMs)
            }
        } else {
            val exact = anchorRowIndex + (y - anchorY) * activeStage.span / geom.trackHeight
            val currentIdx = targetRowIndex
            val candidate = if (abs(exact - currentIdx) >= 0.58f) {
                exact.roundToInt().coerceIn(0, n - 1)
            } else {
                currentIdx
            }
            if (candidate != currentIdx || targetToBottom) {
                targetRowIndex = candidate
                targetToBottom = false
                currentRowOffset = 0
                arrivedInwardDx = inwardDx
                waitingLongLayoutForRow = -1
                queueRowScroll(snap, candidate, 0, toBottom = false)
                updateTooltip(snap, uptimeMs, forceSnippet = false)
                val stageStepDp = (geom.trackHeight / activeStage.span.coerceAtLeast(1)) / densityPx
                triggerStepHaptic(
                    uptimeMs = uptimeMs,
                    yDp = yDp,
                    targetKey = candidate,
                    unitStepDp = stageStepDp,
                    isFinestPrecision = activeStage.isPerItem,
                    frameStartNanos = frameStartNanos,
                )
            } else {
                flushDeferredSnippetIfNeeded(snap, uptimeMs)
            }
        }
        return true
    }

    private fun stepInternalSelection(
        snap: GestureSnapshot,
        model: LongRowModel,
        geom: RailGeometry,
        y: Float,
        yDp: Float,
        inward: Float,
        uptimeMs: Long,
        frameStartNanos: Long,
        perItemStepPx: Float,
        subStageDeltaPx: Float,
        subStageHystPx: Float,
        internalMinStepPx: Float,
        internalMaxStepPx: Float,
    ) {
        val stops = model.stops
        val count = stops.size
        if (count <= 1) return

        val fineSpan = max(1, (geom.trackHeight / perItemStepPx).roundToInt())
        if (count > 40 && count > fineSpan + 6) {
            val subEnter = internalEnterPx + subStageDeltaPx
            val subExit = (subEnter - subStageHystPx).coerceAtLeast(internalEnterPx + 4f)
            val nextSub = when {
                internalSubStage == 0 && inward >= subEnter -> 1
                internalSubStage == 1 && inward < subExit -> 0
                else -> internalSubStage
            }
            if (nextSub != internalSubStage) {
                internalSubStage = nextSub
                internalAnchorY = y
                internalAnchorStop = internalStopIndex
                triggerStageHaptic(uptimeMs, y)
                return
            }
        }

        val stepPx: Float
        val nextIdx: Int = if (internalSubStage == 1) {
            stepPx = geom.trackHeight / fineSpan
            val exact = internalAnchorStop + (y - internalAnchorY) * fineSpan / geom.trackHeight
            if (abs(exact - internalStopIndex) >= 0.58f) exact.roundToInt().coerceIn(0, count - 1) else internalStopIndex
        } else {
            val goingUp = y < internalAnchorY
            val availSpace = if (goingUp) {
                (internalAnchorY - geom.trackTop).coerceAtLeast(1f)
            } else {
                (geom.trackTop + geom.trackHeight - internalAnchorY).coerceAtLeast(1f)
            }
            val remainStops = if (goingUp) internalAnchorStop else (count - 1 - internalAnchorStop)
            stepPx = (availSpace / max(1, remainStops)).coerceIn(internalMinStepPx, internalMaxStepPx)
            val exact = internalAnchorStop + (y - internalAnchorY) / stepPx
            if (abs(exact - internalStopIndex) >= 0.55f) exact.roundToInt().coerceIn(0, count - 1) else internalStopIndex
        }

        if (nextIdx != internalStopIndex) {
            internalStopIndex = nextIdx
            val offsetPx = stops[nextIdx].offsetPx
            currentRowOffset = offsetPx
            queueRowScroll(snap, model.rowIndex, offsetPx, toBottom = false)
            updateTooltip(snap, uptimeMs, forceSnippet = true)
            triggerStepHaptic(
                uptimeMs = uptimeMs,
                yDp = yDp,
                targetKey = nextIdx,
                unitStepDp = (stepPx / density.density).coerceAtLeast(HAPTIC_ITEM_LOCK_MIN_STEP_DP),
                isFinestPrecision = true,
                frameStartNanos = frameStartNanos,
            )
        }
    }

    fun finishGesture(startedDrag: Boolean, cancelledByOther: Boolean) {
        pointerDown = false
        coordinator?.navigatorDragActive = false
        if (startedDrag) {
            if (cancelledByOther) {
                abortActiveGesture(clearExpanded = false)
            } else {
                val snap = snapshot
                val wasBottom = targetToBottom
                val hasPendingCmd = latestCommand != null && latestCommand != lastDispatchedCommand
                val hadTakeover = takeoverDone
                cancelFastFrameCallback()
                clearDragState()
                if (wasBottom && snap != null) {
                    pendingReleaseFlush = true
                    emitCommand(
                        NavScrollCommand.CommitBottom(
                            token = ++commandSeq,
                            conversationId = snap.conversationId,
                            generation = snap.generation,
                            replyPathKey = snap.replyPathKey,
                        )
                    )
                } else if (hasPendingCmd) {
                    pendingReleaseFlush = true
                    latestCommand?.let { commandChannel.trySend(it) }
                } else if (hadTakeover) {
                    scope.launch {
                        withFrameNanos { }
                        if (!active && !pendingReleaseFlush) {
                            reading?.updateNavigatorDragging(false)
                        }
                    }
                }
                cancelCollapse()
                if (!a11yFocused) {
                    expanded = false
                }
            }
        } else {
            if (!active) frozenGeometry = null
            if (expanded && !a11yFocused) {
                scheduleCollapse()
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.handleNavigatorGesture(
    controller: NavigatorController,
    touchSlop: Float,
) {
    val d = controller.density
    val densityPx = d.density
    val dragStartSlop = min(touchSlop, with(d) { 6.dp.toPx() })
    val perItemStepPx = with(d) { PER_ITEM_STEP.toPx() }
    val minInwardFilterPx = with(d) { 7.dp.toPx() }
    val driftFilterInwardPx = with(d) { 12.dp.toPx() }
    val driftFilterVertPx = with(d) { 5.dp.toPx() }
    val bottomEndZoneBasePx = with(d) { 14.dp.toPx() }
    val extraBottomPushCapPx = with(d) { 8.dp.toPx() }
    val topCapTolerancePx = with(d) { 2.dp.toPx() }
    val paraExtraInwardPx = with(d) { 28.dp.toPx() }
    val paraHystPx = with(d) { 15.dp.toPx() }
    val minExitPx = with(d) { 14.dp.toPx() }
    val firstLongEnterFallbackPx = with(d) { 34.dp.toPx() }
    val subStageDeltaPx = with(d) { 36.dp.toPx() }
    val subStageHystPx = with(d) { 15.dp.toPx() }
    val internalMinStepPx = with(d) { 2.dp.toPx() }
    val internalMaxStepPx = with(d) { 12.dp.toPx() }
    val endTapZonePx = with(d) { END_TAP_ZONE.toPx() }
    val centerTapHalfPx = with(d) { CENTER_GRIP_HALF_HEIGHT.toPx() }
    val adjacentTapHalfPx = with(d) { ADJACENT_TAP_HALF_HEIGHT.toPx() }
    val heightAbortThresholdPx = with(d) { IME_HEIGHT_ABORT_THRESHOLD.toPx() }

    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
    val geom = controller.geometry ?: return
    if (!controller.canShow || controller.overlayBlocked || down.isConsumed) return

    val placedTop = controller.touchTargetPlacedTopPx
    val placedHeight = controller.touchTargetPlacedHeightPx
    val wasExpanded = if (placedHeight.isFinite() && geom.railHeight > geom.restHeight + 4f) {
        placedHeight > (geom.restHeight + geom.railHeight) * 0.5f
    } else {
        controller.expanded
    }
    val startBoxTop = if (placedTop.isFinite()) placedTop
    else if (wasExpanded) geom.railTop else geom.restTop

    val sideOnLeft = controller.onLeft
    val downContainerY = startBoxTop + down.position.y
    val downRailLocalY = downContainerY - geom.railTop
    val downLocalX = down.position.x
    val inOuterEdgeReserve = if (sideOnLeft) {
        downLocalX <= geom.outerEdgeReservePx
    } else {
        downLocalX >= geom.touchWidth - geom.outerEdgeReservePx
    }

    val currentFrac = currentIdleProgressFraction(controller.listState, controller.reading, controller.totalRowCount)
    val currentIndicatorLocalY = geom.endCapPx + currentFrac * geom.trackHeight
    val lockedTapSlot: TapSlot = if (!wasExpanded) {
        TapSlot.Expand
    } else {
        resolveExpandedTapSlot(
            railLocalY = downRailLocalY,
            railHeight = geom.railHeight,
            currentIndicatorLocalY = currentIndicatorLocalY,
            endTapZonePx = endTapZonePx,
            centerTapHalfPx = centerTapHalfPx,
            adjacentTapHalfPx = adjacentTapHalfPx,
        )
    }
    val onCurrentIndicator = abs(downRailLocalY - currentIndicatorLocalY) < centerTapHalfPx
    val startedOnGrip = !wasExpanded || onCurrentIndicator
    val allowDirectInward = startedOnGrip && !inOuterEdgeReserve

    controller.frozenGeometry = geom
    controller.pointerDown = true
    controller.cancelCollapse()

    val pointerId = down.id
    var startedDrag = false
    var cancelledByOther = false
    var completedNormally = false
    var preDragBaselineY = downContainerY
    var preDragBaselineMs = down.uptimeMillis

    try {
        while (true) {
            if (!controller.canShow || controller.overlayBlocked || !controller.pointerDown) {
                cancelledByOther = true
                break
            }
            val event = awaitPointerEvent(PointerEventPass.Main)
            val frameStartNanos = System.nanoTime()
            if (!controller.canShow || controller.overlayBlocked || !controller.pointerDown) {
                cancelledByOther = true
                break
            }
            val change = event.changes.firstOrNull { it.id == pointerId }
            if (change == null) {
                cancelledByOther = true
                break
            }
            if (!change.pressed) {
                if (startedDrag) {
                    change.consume()
                } else if (!cancelledByOther && !change.isConsumed) {
                    change.consume()
                    controller.executeDiscreteJump(lockedTapSlot, geom)
                }
                if (!cancelledByOther) {
                    completedNormally = true
                }
                break
            }
            if (change.isConsumed) {
                cancelledByOther = true
                break
            }

            val liveGeom = controller.geometry
            if (liveGeom == null ||
                abs(liveGeom.containerWidth - geom.containerWidth) > 2f ||
                abs(liveGeom.containerHeight - geom.containerHeight) > heightAbortThresholdPx
            ) {
                cancelledByOther = true
                break
            }

            val currentBoxTop = controller.touchTargetPlacedTopPx.takeIf { it.isFinite() } ?: startBoxTop
            val containerY = currentBoxTop + change.position.y
            val dx = change.position.x - downLocalX
            val dy = containerY - downContainerY
            val inward = if (sideOnLeft) dx else -dx
            val uptimeMs = change.uptimeMillis

            if (!startedDrag) {
                val absX = abs(dx)
                val absY = abs(dy)
                // Refresh baseline only on true standstill (< 5.8 dp/s) so deliberate slow onset arms on frame 1.
                if (abs(containerY - preDragBaselineY) < 0.35f * densityPx && (uptimeMs - preDragBaselineMs) > 60L) {
                    preDragBaselineY = containerY
                    preDragBaselineMs = uptimeMs
                }
                if (allowDirectInward) {
                    if (hypot(absX, absY) >= dragStartSlop) {
                        if (!controller.beginDrag(
                                geom = geom,
                                downContainerY = downContainerY,
                                baselineY = preDragBaselineY,
                                baselineUptimeMs = preDragBaselineMs,
                                initialY = containerY,
                                initialInward = inward,
                                startUptimeMs = uptimeMs,
                                startedOnGrip = startedOnGrip,
                                perItemStepPx = perItemStepPx,
                                bottomEndZoneBasePx = bottomEndZoneBasePx,
                            )
                        ) {
                            cancelledByOther = true
                            break
                        }
                        startedDrag = true
                        change.consume()
                        if (!controller.handleDragMove(
                                geom = geom,
                                y = containerY,
                                inward = inward,
                                uptimeMs = uptimeMs,
                                frameStartNanos = frameStartNanos,
                                perItemStepPx = perItemStepPx,
                                minInwardFilterPx = minInwardFilterPx,
                                driftFilterInwardPx = driftFilterInwardPx,
                                driftFilterVertPx = driftFilterVertPx,
                                bottomEndZoneBasePx = bottomEndZoneBasePx,
                                extraBottomPushCapPx = extraBottomPushCapPx,
                                topCapTolerancePx = topCapTolerancePx,
                                paraExtraInwardPx = paraExtraInwardPx,
                                paraHystPx = paraHystPx,
                                minExitPx = minExitPx,
                                firstLongEnterFallbackPx = firstLongEnterFallbackPx,
                                subStageDeltaPx = subStageDeltaPx,
                                subStageHystPx = subStageHystPx,
                                internalMinStepPx = internalMinStepPx,
                                internalMaxStepPx = internalMaxStepPx,
                            )
                        ) {
                            cancelledByOther = true
                            break
                        }
                    }
                } else {
                    if (absX > touchSlop && absX > absY) {
                        cancelledByOther = true
                        break
                    }
                    if (absY > touchSlop && absY >= absX) {
                        if (!controller.beginDrag(
                                geom = geom,
                                downContainerY = downContainerY,
                                baselineY = preDragBaselineY,
                                baselineUptimeMs = preDragBaselineMs,
                                initialY = containerY,
                                initialInward = 0f,
                                startUptimeMs = uptimeMs,
                                startedOnGrip = startedOnGrip,
                                perItemStepPx = perItemStepPx,
                                bottomEndZoneBasePx = bottomEndZoneBasePx,
                            )
                        ) {
                            cancelledByOther = true
                            break
                        }
                        startedDrag = true
                        change.consume()
                        if (!controller.handleDragMove(
                                geom = geom,
                                y = containerY,
                                inward = 0f,
                                uptimeMs = uptimeMs,
                                frameStartNanos = frameStartNanos,
                                perItemStepPx = perItemStepPx,
                                minInwardFilterPx = minInwardFilterPx,
                                driftFilterInwardPx = driftFilterInwardPx,
                                driftFilterVertPx = driftFilterVertPx,
                                bottomEndZoneBasePx = bottomEndZoneBasePx,
                                extraBottomPushCapPx = extraBottomPushCapPx,
                                topCapTolerancePx = topCapTolerancePx,
                                paraExtraInwardPx = paraExtraInwardPx,
                                paraHystPx = paraHystPx,
                                minExitPx = minExitPx,
                                firstLongEnterFallbackPx = firstLongEnterFallbackPx,
                                subStageDeltaPx = subStageDeltaPx,
                                subStageHystPx = subStageHystPx,
                                internalMinStepPx = internalMinStepPx,
                                internalMaxStepPx = internalMaxStepPx,
                            )
                        ) {
                            cancelledByOther = true
                            break
                        }
                    }
                }
            } else {
                change.consume()
                val historical = change.historical
                for (i in 0 until historical.size) {
                    val h = historical[i]
                    val hContainerY = currentBoxTop + h.position.y
                    val hDx = h.position.x - downLocalX
                    val hInward = (if (sideOnLeft) hDx else -hDx).coerceIn(0f, geom.containerWidth)
                    controller.hapticEngine.onPointerSample(
                        yDp = hContainerY / densityPx,
                        inwardDp = hInward / densityPx,
                        uptimeMs = h.uptimeMillis,
                    )
                }
                if (!controller.handleDragMove(
                        geom = geom,
                        y = containerY,
                        inward = inward,
                        uptimeMs = uptimeMs,
                        frameStartNanos = frameStartNanos,
                        perItemStepPx = perItemStepPx,
                        minInwardFilterPx = minInwardFilterPx,
                        driftFilterInwardPx = driftFilterInwardPx,
                        driftFilterVertPx = driftFilterVertPx,
                        bottomEndZoneBasePx = bottomEndZoneBasePx,
                        extraBottomPushCapPx = extraBottomPushCapPx,
                        topCapTolerancePx = topCapTolerancePx,
                        paraExtraInwardPx = paraExtraInwardPx,
                        paraHystPx = paraHystPx,
                        minExitPx = minExitPx,
                        firstLongEnterFallbackPx = firstLongEnterFallbackPx,
                        subStageDeltaPx = subStageDeltaPx,
                        subStageHystPx = subStageHystPx,
                        internalMinStepPx = internalMinStepPx,
                        internalMaxStepPx = internalMaxStepPx,
                    )
                ) {
                    cancelledByOther = true
                    break
                }
            }
        }
    } finally {
        controller.finishGesture(startedDrag, cancelledByOther || !completedNormally)
    }
}

@Composable
internal fun BoxScope.ChatMessageNavigator(
    state: LazyListState,
    enabled: Boolean,
    onLeft: Boolean,
    conversationId: Uuid,
    conversationGeneration: Long,
    replyPathKey: String,
    visibleHistory: List<MessageNode>,
    activeLiveRow: LiveRow?,
    displayProjection: ChatDisplayProjection?,
    totalRowCount: Int,
    chatRows: ChatRows?,
    assistant: Assistant?,
    loading: Boolean,
    replyMessageId: Uuid?,
    hasTopOverlay: Boolean,
    bottomOverlayAvoidance: Dp,
    scrollActive: Boolean,
    findScrollToken: Int,
) {
    val reading = LocalChatReadingPosition.current
    val coordinator = LocalChatDrawerCoordinator.current
    val haptic = LocalHapticFeedback.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val strings = remember(context, configuration) { NavigatorStrings(context) }

    val isScrollable by remember(state) {
        derivedStateOf { state.canScrollForward || state.canScrollBackward }
    }
    val overlayBlocked = coordinator?.activeOwner?.let { it != DrawerOwner.None } == true ||
        coordinator?.boardOverlayActive == true ||
        reading?.hasTextSelection == true
    val canShow = enabled && scrollActive && totalRowCount > 0 && isScrollable

    val controller = remember(state) {
        NavigatorController(state, context, scope, haptic, density)
    }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var containerScreenOrigin by remember { mutableStateOf(Offset.Zero) }

    val avoidanceCache = remember { AvoidanceCache(bottomOverlayAvoidance) }
    val gestureHolding = controller.active || controller.pointerDown
    if (!gestureHolding) {
        avoidanceCache.bottomAvoidance = bottomOverlayAvoidance
    }
    val animatedBottomAvoidance by animateDpAsState(
        targetValue = avoidanceCache.bottomAvoidance,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "ChatNavigatorBottomAvoid",
    )

    val geometry = remember(containerSize, onLeft, hasTopOverlay, animatedBottomAvoidance, density) {
        if (containerSize.width <= 0 || containerSize.height <= 0) null
        else computeGeometry(
            width = containerSize.width.toFloat(),
            height = containerSize.height.toFloat(),
            onLeft = onLeft,
            hasTopOverlay = hasTopOverlay,
            bottomOverlayAvoidance = animatedBottomAvoidance,
            density = density,
        )
    }
    val effectiveGeometry = if (gestureHolding) controller.frozenGeometry ?: geometry else geometry

    controller.density = density
    controller.strings = strings
    controller.onLeft = onLeft
    controller.conversationId = conversationId
    controller.conversationGeneration = conversationGeneration
    controller.replyPathKey = replyPathKey
    controller.visibleHistory = visibleHistory
    controller.activeLiveRow = activeLiveRow
    controller.displayProjection = displayProjection
    controller.totalRowCount = totalRowCount
    controller.chatRows = chatRows
    controller.assistant = assistant
    controller.loading = loading
    controller.replyMessageId = replyMessageId
    controller.reading = reading
    controller.coordinator = coordinator
    controller.canShow = canShow
    controller.overlayBlocked = overlayBlocked
    controller.geometry = geometry
    controller.containerScreenOrigin = containerScreenOrigin

    val palette = rememberNavigatorPalette(hasCustomBackdrop = assistant?.hasReadingBackdrop == true)

    LaunchedEffect(conversationId, conversationGeneration, replyPathKey) {
        controller.drainPendingCommands()
    }

    LaunchedEffect(conversationId, conversationGeneration, replyPathKey, findScrollToken, canShow, overlayBlocked) {
        if (controller.active || controller.pointerDown || controller.pendingReleaseFlush) {
            controller.abortActiveGesture(clearExpanded = !canShow || overlayBlocked)
        } else if (!canShow || overlayBlocked) {
            controller.cancelCollapse()
            controller.expanded = false
        }
    }

    LaunchedEffect(containerSize, density) {
        val snap = controller.snapshot ?: return@LaunchedEffect
        if (containerSize.width <= 0 || containerSize.height <= 0) return@LaunchedEffect
        val widthChanged = abs(containerSize.width - snap.containerWidthPx) > 2f
        val heightJumped = abs(containerSize.height - snap.containerHeightPx) > with(density) {
            IME_HEIGHT_ABORT_THRESHOLD.toPx()
        }
        if (widthChanged || heightJumped) {
            controller.abortActiveGesture(clearExpanded = false)
        }
    }

    LaunchedEffect(state, canShow, overlayBlocked) {
        if (!canShow || overlayBlocked) {
            controller.cancelCollapse()
            controller.expanded = false
            return@LaunchedEffect
        }
        snapshotFlow { state.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling &&
                    controller.expanded &&
                    !controller.active &&
                    !controller.pointerDown &&
                    !controller.a11yFocused &&
                    !controller.pendingReleaseFlush
                ) {
                    controller.cancelCollapse()
                    controller.expanded = false
                }
            }
    }

    LaunchedEffect(state, controller.active) {
        if (!controller.active) return@LaunchedEffect
        snapshotFlow {
            val waitingRow = controller.waitingLongLayoutForRow
            val model = controller.longModel
            if (waitingRow < 0 && model == null) {
                return@snapshotFlow IDLE_LONG_LAYOUT_OBS
            }
            val info = state.layoutInfo
            val waitedItemSize = if (waitingRow >= 0) {
                info.visibleItemsInfo.firstOrNull { it.index == waitingRow }?.size ?: -1
            } else -1
            val modelItemSize = if (model != null) {
                info.visibleItemsInfo.firstOrNull { it.index == model.rowIndex && it.key == model.rowKey }?.size ?: -1
            } else -1
            val rev = model?.nodeId?.let { controller.reading?.rows?.get(it)?.revision }
            LongLayoutObservation(waitingRow, waitedItemSize, modelItemSize, rev)
        }.distinctUntilChanged().collect { obs ->
            if (obs != IDLE_LONG_LAYOUT_OBS) {
                controller.checkLongLayoutUpdate(obs.waitingRow, obs.revision, obs.modelItemSize)
            }
        }
    }

    LaunchedEffect(state, conversationId, conversationGeneration, replyPathKey) {
        controller.runScrollCommandLoop(conversationId, conversationGeneration, replyPathKey)
    }

    LaunchedEffect(
        canShow,
        overlayBlocked,
        effectiveGeometry,
        containerScreenOrigin,
        controller.expanded,
        controller.active,
        totalRowCount,
        coordinator,
        reading,
    ) {
        if (!canShow || overlayBlocked || effectiveGeometry == null) {
            controller.publishCoordinatorRegion()
            return@LaunchedEffect
        }
        if (controller.expanded && !controller.active) {
            snapshotFlow {
                val singleScrollBucket = if (totalRowCount == 1) state.firstVisibleItemScrollOffset / 32 else 0
                Triple(state.firstVisibleItemIndex, state.canScrollForward, singleScrollBucket)
            }
                .distinctUntilChanged()
                .collect { controller.publishCoordinatorRegion() }
        } else {
            controller.publishCoordinatorRegion()
        }
    }

    DisposableEffect(controller) {
        onDispose {
            controller.cancelCollapse()
            controller.cancelSnippetFlush()
            controller.cancelFastFrameCallback()
        }
    }

    DisposableEffect(coordinator) {
        onDispose {
            coordinator?.navigatorRegion = null
            coordinator?.navigatorDragActive = false
        }
    }

    DisposableEffect(reading) {
        onDispose {
            reading?.updateNavigatorDragging(false)
        }
    }

    Box(
        contentAlignment = AbsoluteAlignment.TopLeft,
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .onLayoutRectChanged(throttleMillis = 64L, debounceMillis = 0L) { bounds ->
                val p = bounds.positionInScreen
                val next = Offset(p.x.toFloat(), p.y.toFloat())
                if (next != containerScreenOrigin) {
                    containerScreenOrigin = next
                }
            },
    ) {
        if (!canShow || overlayBlocked || effectiveGeometry == null) return@Box

        NavigatorVisualLayer(
            controller = controller,
            geometry = effectiveGeometry,
            onLeft = onLeft,
            state = state,
            reading = reading,
            totalRowCount = totalRowCount,
            palette = palette,
        )

        NavigatorTooltip(
            controller = controller,
            geometry = effectiveGeometry,
            onLeft = onLeft,
            palette = palette,
        )

        NavigatorTouchTarget(
            controller = controller,
            geometry = effectiveGeometry,
            state = state,
            reading = reading,
            conversationId = conversationId,
            conversationGeneration = conversationGeneration,
            replyPathKey = replyPathKey,
            totalRowCount = totalRowCount,
            loading = loading,
            strings = strings,
        )
    }
}

@Composable
private fun NavigatorVisualLayer(
    controller: NavigatorController,
    geometry: RailGeometry,
    onLeft: Boolean,
    state: LazyListState,
    reading: ChatReadingPosition?,
    totalRowCount: Int,
    palette: NavigatorPalette,
) {
    val density = LocalDensity.current
    val isExpandedOrActive = controller.expanded || controller.active
    val expandProgressState = animateFloatAsState(
        targetValue = if (isExpandedOrActive) 1f else 0f,
        animationSpec = if (isExpandedOrActive) {
            spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = if (controller.active) 540f else 460f,
                visibilityThreshold = 0.002f,
            )
        } else {
            tween(durationMillis = 220, easing = FastOutSlowInEasing)
        },
        label = "ChatNavigatorExpand",
    )
    val activeProgressState = animateFloatAsState(
        targetValue = if (controller.active) 1f else 0f,
        animationSpec = spring(
            dampingRatio = 0.86f,
            stiffness = 560f,
            visibilityThreshold = 0.002f,
        ),
        label = "ChatNavigatorActive",
    )
    val idleActionProgressState = animateFloatAsState(
        targetValue = if (controller.expanded && !controller.active) 1f else 0f,
        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
        label = "ChatNavigatorIdleActions",
    )
    val fineGridProgressState = animateFloatAsState(
        targetValue = if (controller.active && controller.isPerItemStage) 1f else 0f,
        animationSpec = tween(durationMillis = 140, easing = FastOutSlowInEasing),
        label = "ChatNavigatorFineGrid",
    )
    val precisionDepthTarget = when {
        !controller.active -> 0f
        controller.inInternalMode -> 1f
        controller.isPerItemStage -> 0.78f
        controller.stageIndex > 0 -> 0.45f
        else -> 0f
    }
    val precisionDepthState = animateFloatAsState(
        targetValue = precisionDepthTarget,
        animationSpec = spring(
            dampingRatio = 0.88f,
            stiffness = 480f,
            visibilityThreshold = 0.002f,
        ),
        label = "ChatNavigatorPrecisionDepth",
    )

    NavigatorSoftFogScrim(
        geometry = geometry,
        onLeft = onLeft,
        palette = palette,
        activeProgressState = activeProgressState,
    )

    val canvasWidthPx = with(density) { TICK_CANVAS_WIDTH.toPx() }.coerceAtMost(geometry.containerWidth)
    val canvasLeftPx = if (onLeft) 0f else (geometry.containerWidth - canvasWidthPx).coerceAtLeast(0f)
    val vertPadPx = with(density) { TICK_CANVAS_VERTICAL_PAD.toPx() }
    val canvasTopPx = (min(geometry.railTop, geometry.restTop) - vertPadPx).coerceAtLeast(0f)
    val canvasBottomPx = (max(geometry.railTop + geometry.railHeight, geometry.restTop + geometry.restHeight) + vertPadPx)
        .coerceAtMost(geometry.containerHeight)
    val canvasHeightPx = (canvasBottomPx - canvasTopPx).coerceAtLeast(1f)

    Canvas(
        modifier = Modifier
            .absoluteOffset { IntOffset(canvasLeftPx.roundToInt(), canvasTopPx.roundToInt()) }
            .width(with(density) { canvasWidthPx.toDp() })
            .height(with(density) { canvasHeightPx.toDp() }),
    ) {
        drawNavigatorTicks(
            geom = geometry,
            canvasLeftPx = canvasLeftPx,
            canvasTopPx = canvasTopPx,
            onLeft = onLeft,
            controller = controller,
            expandProgress = expandProgressState.value.coerceIn(0f, 1f),
            activeProgress = activeProgressState.value.coerceIn(0f, 1f),
            idleActionProgress = idleActionProgressState.value.coerceIn(0f, 1f),
            fineGridProgress = fineGridProgressState.value.coerceIn(0f, 1f),
            precisionDepth = precisionDepthState.value.coerceIn(0f, 1f),
            state = state,
            reading = reading,
            totalRowCount = totalRowCount,
            palette = palette,
        )
    }
}

private fun sampleLinearStops(t: Float, stops: FloatArray, values: FloatArray): Float {
    if (t <= stops[0]) return values[0]
    val last = stops.lastIndex
    if (t >= stops[last]) return values[last]
    for (i in 0 until last) {
        val s0 = stops[i]
        val s1 = stops[i + 1]
        if (t <= s1) {
            val frac = ((t - s0) / (s1 - s0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
            return values[i] + (values[i + 1] - values[i]) * frac
        }
    }
    return values[last]
}

private fun buildSoftFogBitmap(onLeft: Boolean, base: Color, alphaScale: Float): ImageBitmap {
    val w = 64
    val h = 128
    val rgb = base.toArgb() and 0x00FFFFFF
    val hCurve = FloatArray(w) { x ->
        val u = x.toFloat() / (w - 1)
        sampleLinearStops(if (onLeft) u else 1f - u, FOG_H_STOPS, FOG_H_ALPHAS) * alphaScale
    }
    val pixels = IntArray(w * h)
    for (y in 0 until h) {
        val v = y.toFloat() / (h - 1)
        val vAlpha = sampleLinearStops(v, FOG_V_STOPS, FOG_V_ALPHAS)
        val rowOffset = y * w
        for (x in 0 until w) {
            val a = (hCurve[x] * vAlpha * 255f).roundToInt().coerceIn(0, 255)
            pixels[rowOffset + x] = (a shl 24) or rgb
        }
    }
    return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
}

@Composable
private fun NavigatorSoftFogScrim(
    geometry: RailGeometry,
    onLeft: Boolean,
    palette: NavigatorPalette,
    activeProgressState: State<Float>,
) {
    val visible by remember(activeProgressState) {
        derivedStateOf { activeProgressState.value > 0.005f }
    }
    if (!visible) return

    val density = LocalDensity.current
    val fogBitmap = remember(onLeft, palette.scrimBase, palette.scrimAlphaScale) {
        buildSoftFogBitmap(onLeft, palette.scrimBase, palette.scrimAlphaScale)
    }
    val bleedPx = with(density) { SCRIM_VERTICAL_BLEED.toPx() }
    val scrimWidthPx = with(density) { SCRIM_WIDTH.toPx() }.coerceAtMost(geometry.containerWidth * 0.4f)
    val scrimTopPx = (geometry.railTop - bleedPx).coerceAtLeast(0f)
    val scrimBottomPx = (geometry.railTop + geometry.railHeight + bleedPx).coerceAtMost(geometry.containerHeight)
    val scrimHeightPx = (scrimBottomPx - scrimTopPx).coerceAtLeast(1f)
    val scrimLeftPx = if (onLeft) 0f else (geometry.containerWidth - scrimWidthPx).coerceAtLeast(0f)

    Canvas(
        modifier = Modifier
            .absoluteOffset { IntOffset(scrimLeftPx.roundToInt(), scrimTopPx.roundToInt()) }
            .width(with(density) { scrimWidthPx.toDp() })
            .height(with(density) { scrimHeightPx.toDp() }),
    ) {
        drawImage(
            image = fogBitmap,
            dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1)),
            alpha = activeProgressState.value.coerceIn(0f, 1f),
            filterQuality = FilterQuality.Low,
        )
    }
}

private class AvoidanceCache(var bottomAvoidance: Dp)

private class TouchBoxCache(var topPx: Float, var heightPx: Float)

private data class A11ySettledState(
    val index: Int,
    val isLongItem: Boolean,
    val stateDescription: String = "",
)

private class TooltipDisplayCache {
    var meta: String = ""
    var snippet: String = ""
    var depthLevel: Int = 1
}

@Composable
private fun NavigatorTouchTarget(
    controller: NavigatorController,
    geometry: RailGeometry,
    state: LazyListState,
    reading: ChatReadingPosition?,
    conversationId: Uuid,
    conversationGeneration: Long,
    replyPathKey: String,
    totalRowCount: Int,
    loading: Boolean,
    strings: NavigatorStrings,
) {
    val boxCache = remember { TouchBoxCache(geometry.restTop, geometry.restHeight) }

    DisposableEffect(controller) {
        onDispose {
            controller.a11yFocused = false
            controller.touchTargetPlacedTopPx = Float.NaN
            controller.touchTargetPlacedHeightPx = Float.NaN
        }
    }

    var settledA11y by remember(state, conversationId) {
        mutableStateOf(
            A11ySettledState(
                index = if (totalRowCount <= 0) 0 else state.firstVisibleItemIndex.coerceIn(0, totalRowCount - 1),
                isLongItem = false,
            )
        )
    }
    LaunchedEffect(
        state,
        conversationId,
        conversationGeneration,
        replyPathKey,
        reading,
        totalRowCount,
        geometry.readableHeight,
        loading,
        strings,
    ) {
        snapshotFlow {
            if (controller.active || state.isScrollInProgress || reading?.navigatorDragging == true) {
                null
            } else {
                val idx = if (totalRowCount <= 0) {
                    0
                } else if ((reading?.isEffectivelyAtBottom(state) ?: state.isAtChatBottom()) && state.canScrollBackward) {
                    totalRowCount - 1
                } else {
                    state.firstVisibleItemIndex.coerceIn(0, totalRowCount - 1)
                }
                val curItem = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == idx }
                val effectiveSize = if (
                    curItem != null &&
                    reading != null &&
                    reading.hasPinPadding &&
                    reading.pinLastNodeRealKey == curItem.key &&
                    reading.pinLastNodeRealHeight > 0
                ) {
                    reading.pinLastNodeRealHeight
                } else {
                    curItem?.size ?: 0
                }
                idx to (effectiveSize > geometry.readableHeight * LONG_ROW_VIEWPORT_RATIO)
            }
        }
            .distinctUntilChanged()
            .collect { next ->
                if (next != null) {
                    val (idx, isLong) = next
                    settledA11y = A11ySettledState(
                        index = idx,
                        isLongItem = isLong,
                        stateDescription = controller.buildA11yStateDescription(idx),
                    )
                }
            }
    }
    val currentDiscreteIndex = settledA11y.index.coerceIn(0, (totalRowCount - 1).coerceAtLeast(0))
    val currentItemIsLong = settledA11y.isLongItem
    val cachedStateDesc = settledA11y.stateDescription

    Box(
        modifier = Modifier
            .absoluteOffset {
                if (!controller.pointerDown) {
                    if (controller.expanded || controller.active) {
                        boxCache.topPx = geometry.railTop
                        boxCache.heightPx = geometry.railHeight
                    } else {
                        boxCache.topPx = geometry.restTop
                        boxCache.heightPx = geometry.restHeight
                    }
                }
                IntOffset(geometry.railLeft.roundToInt(), boxCache.topPx.roundToInt())
            }
            .layout { measurable, _ ->
                if (!controller.pointerDown) {
                    if (controller.expanded || controller.active) {
                        boxCache.topPx = geometry.railTop
                        boxCache.heightPx = geometry.railHeight
                    } else {
                        boxCache.topPx = geometry.restTop
                        boxCache.heightPx = geometry.restHeight
                    }
                }
                val w = geometry.touchWidth.roundToInt().coerceAtLeast(1)
                val h = boxCache.heightPx.roundToInt().coerceAtLeast(1)
                val placeable = measurable.measure(Constraints.fixed(w, h))
                layout(w, h) { placeable.place(0, 0) }
            }
            .onPlaced { coords ->
                controller.touchTargetPlacedTopPx = coords.positionInParent().y
                controller.touchTargetPlacedHeightPx = coords.size.height.toFloat()
            }
            .onFocusChanged { focusState ->
                controller.a11yFocused = focusState.isFocused
                if (focusState.isFocused && controller.canShow && !controller.overlayBlocked) {
                    controller.cancelCollapse()
                    controller.expanded = true
                } else if (!controller.active && !controller.pointerDown) {
                    controller.scheduleCollapse()
                }
            }
            .focusable()
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown ||
                    !controller.a11yFocused ||
                    !controller.canShow ||
                    controller.overlayBlocked
                ) return@onKeyEvent false
                val geom = controller.activeGeometry ?: return@onKeyEvent false
                when (event.key) {
                    Key.DirectionUp -> { controller.executeDiscreteJump(TapSlot.Previous, geom); true }
                    Key.DirectionDown -> { controller.executeDiscreteJump(TapSlot.Next, geom); true }
                    Key.MoveHome -> { controller.executeDiscreteJump(TapSlot.Top, geom); true }
                    Key.MoveEnd -> { controller.executeDiscreteJump(TapSlot.Bottom, geom); true }
                    else -> false
                }
            }
            .semantics {
                contentDescription = strings.a11yLabel
                stateDescription = cachedStateDesc
                if (totalRowCount > 1) {
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        current = (currentDiscreteIndex + 1).toFloat(),
                        range = 1f..totalRowCount.toFloat(),
                        steps = (totalRowCount - 2).coerceAtLeast(0),
                    )
                    setProgress { value ->
                        if (!controller.canShow || controller.overlayBlocked) return@setProgress false
                        val geom = controller.activeGeometry ?: return@setProgress false
                        val snap = controller.captureSnapshot(geom)
                        if (snap.totalRowCount <= 0) return@setProgress false
                        val target = (value.roundToInt() - 1).coerceIn(0, snap.totalRowCount - 1)
                        controller.dispatchDiscreteNonBottomScroll(snap, target, 0)
                        true
                    }
                }
                val actions = mutableListOf(
                    CustomAccessibilityAction(strings.a11yTop) {
                        if (!controller.canShow || controller.overlayBlocked) return@CustomAccessibilityAction false
                        val geom = controller.activeGeometry ?: return@CustomAccessibilityAction false
                        controller.executeDiscreteJump(TapSlot.Top, geom)
                        true
                    },
                    CustomAccessibilityAction(strings.a11yPrev) {
                        if (!controller.canShow || controller.overlayBlocked) return@CustomAccessibilityAction false
                        val geom = controller.activeGeometry ?: return@CustomAccessibilityAction false
                        controller.executeDiscreteJump(TapSlot.Previous, geom)
                        true
                    },
                    CustomAccessibilityAction(strings.a11yNext) {
                        if (!controller.canShow || controller.overlayBlocked) return@CustomAccessibilityAction false
                        val geom = controller.activeGeometry ?: return@CustomAccessibilityAction false
                        controller.executeDiscreteJump(TapSlot.Next, geom)
                        true
                    },
                    CustomAccessibilityAction(strings.a11yBottom) {
                        if (!controller.canShow || controller.overlayBlocked) return@CustomAccessibilityAction false
                        val geom = controller.activeGeometry ?: return@CustomAccessibilityAction false
                        controller.executeDiscreteJump(TapSlot.Bottom, geom)
                        true
                    },
                )
                if (currentItemIsLong) {
                    actions += CustomAccessibilityAction(strings.a11yPrevSec) { controller.stepSectionA11y(currentDiscreteIndex, -1) }
                    actions += CustomAccessibilityAction(strings.a11yNextSec) { controller.stepSectionA11y(currentDiscreteIndex, 1) }
                }
                customActions = actions
            }
            .pointerInput(state, conversationId) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    handleNavigatorGesture(controller, slop)
                }
            },
    )
}

@Composable
private fun NavigatorTooltip(
    controller: NavigatorController,
    geometry: RailGeometry,
    onLeft: Boolean,
    palette: NavigatorPalette,
) {
    val hasLiveContent = controller.tooltipMeta.isNotEmpty() || controller.tooltipSnippet.isNotEmpty()
    val isShowing = controller.active && hasLiveContent

    val displayCache = remember { TooltipDisplayCache() }
    if (isShowing) {
        displayCache.meta = controller.tooltipMeta
        displayCache.snippet = controller.tooltipSnippet
        displayCache.depthLevel = controller.tooltipDepthLevel
    }
    val displayMeta = displayCache.meta
    val displaySnippet = displayCache.snippet
    val displayDepthLevel = displayCache.depthLevel

    val tooltipAlphaState = animateFloatAsState(
        targetValue = if (isShowing) 1f else 0f,
        animationSpec = tween(
            durationMillis = if (isShowing) 90 else 110,
            easing = FastOutSlowInEasing,
        ),
        label = "ChatNavigatorTooltipAlpha",
    )
    val tooltipScaleState = animateFloatAsState(
        targetValue = if (isShowing) 1f else 0.94f,
        animationSpec = if (isShowing) {
            spring(dampingRatio = 0.85f, stiffness = 620f)
        } else {
            tween(durationMillis = 110, easing = FastOutSlowInEasing)
        },
        label = "ChatNavigatorTooltipScale",
    )

    val mounted by remember(controller, tooltipAlphaState) {
        derivedStateOf {
            (controller.active && (controller.tooltipMeta.isNotEmpty() || controller.tooltipSnippet.isNotEmpty())) ||
                tooltipAlphaState.value > 0.005f
        }
    }
    if (!mounted) return
    if (displayMeta.isEmpty() && displaySnippet.isEmpty()) return

    val density = LocalDensity.current
    val typography = MaterialTheme.typography
    val metaTextStyle = remember(typography) {
        typography.labelSmall.copy(
            fontFeatureSettings = "tnum",
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.25.sp,
        )
    }
    val edgeGapPx = with(density) { 50.dp.toPx() }
    val fingerGapAbovePx = with(density) { 46.dp.toPx() }
    val fingerGapBelowPx = with(density) { 50.dp.toPx() }
    val flipHystPx = with(density) { 14.dp.toPx() }
    val marginPx = with(density) { 10.dp.toPx() }
    val slideDistancePx = with(density) { 6.dp.toPx() }
    // Fixed width & steady 2-line height prevent HWUI 3D shadow retessellation and horizontal jitter while scrubbing.
    val fixedWidthDp = (with(density) { geometry.containerWidth.toDp() } - 66.dp).coerceIn(144.dp, 236.dp)

    Box(
        modifier = Modifier
            .semantics { hideFromAccessibility() }
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val w = placeable.width
                val h = placeable.height
                layout(w, h) {
                    val rawX = if (onLeft) edgeGapPx else geometry.containerWidth - edgeGapPx - w
                    val x = rawX.coerceIn(marginPx, (geometry.containerWidth - w - marginPx).coerceAtLeast(marginPx))
                    val aboveY = controller.tipY - h - fingerGapAbovePx
                    val belowY = controller.tipY + fingerGapBelowPx
                    val topLimit = geometry.safeTop + 4f
                    val placedBelow = if (controller.tooltipPlacedBelow) {
                        aboveY < topLimit + flipHystPx
                    } else {
                        aboveY < topLimit
                    }
                    controller.tooltipPlacedBelow = placedBelow
                    val rawY = if (placedBelow) belowY else aboveY
                    val y = rawY.coerceIn(
                        topLimit,
                        (geometry.safeBottom - h - 4f).coerceAtLeast(topLimit),
                    )
                    placeable.place(x.roundToInt(), y.roundToInt())
                }
            }
            .graphicsLayer {
                val a = tooltipAlphaState.value
                val s = tooltipScaleState.value
                alpha = a
                scaleX = s
                scaleY = s
                transformOrigin = TransformOrigin(if (onLeft) 0f else 1f, 0.5f)
                translationX = (1f - a) * (if (onLeft) -slideDistancePx else slideDistancePx)
            }
            .width(fixedWidthDp),
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = palette.tooltipBg,
            border = palette.tooltipBorder,
            shadowElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PrecisionDepthDots(
                        depthLevel = displayDepthLevel,
                        activeColor = palette.tooltipAccent,
                        inactiveColor = palette.tooltipSecondary.copy(alpha = 0.28f),
                    )
                    Text(
                        text = displayMeta,
                        style = metaTextStyle,
                        color = palette.tooltipSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = displaySnippet.ifEmpty { " " },
                    style = typography.bodySmall,
                    color = palette.tooltipPrimary,
                    maxLines = 1,
                    minLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PrecisionDepthDots(
    depthLevel: Int,
    activeColor: Color,
    inactiveColor: Color,
) {
    Canvas(modifier = Modifier.size(width = 25.dp, height = 4.dp)) {
        val densityPx = density
        val dotSizePx = 3.5f * densityPx
        val pillWidthPx = 7f * densityPx
        val gapPx = 2.5f * densityPx
        val topY = (size.height - dotSizePx) * 0.5f
        val radius = CornerRadius(dotSizePx * 0.5f, dotSizePx * 0.5f)
        var x = 0f
        for (tier in 1..4) {
            val lit = tier <= depthLevel
            val w = if (tier == 4 && depthLevel >= 4) pillWidthPx else dotSizePx
            drawRoundRect(
                color = if (lit) activeColor else inactiveColor,
                topLeft = Offset(x, topY),
                size = Size(w, dotSizePx),
                cornerRadius = radius,
            )
            x += w + gapPx
        }
    }
}

@Composable
private fun rememberNavigatorPalette(hasCustomBackdrop: Boolean): NavigatorPalette {
    val reading = LocalReadingColors.current
    val amoledStrong = LocalAmoledStrong.current
    val darkMode = LocalDarkMode.current
    val colors = MaterialTheme.colorScheme

    return remember(reading, amoledStrong, darkMode, colors, hasCustomBackdrop) {
        val backdrop = when {
            amoledStrong -> Color.Black
            reading != null -> reading.bg
            else -> colors.surface
        }
        val activeCustomBackdrop = !amoledStrong && reading == null && hasCustomBackdrop
        val isRichBackdrop = (reading != null && (reading.bitmap != null || reading.strength > 0f)) || activeCustomBackdrop
        val rawAccent = reading?.link ?: reading?.caret ?: colors.primary
        val accent = when {
            amoledStrong -> rawAccent.readableOn(Color.Black, target = 4.5)
            reading != null -> rawAccent.readableOn(backdrop, target = if (isRichBackdrop) 3.8 else 3.4)
            activeCustomBackdrop -> rawAccent.readableOn(backdrop, target = 3.8)
            else -> rawAccent
        }
        val accentPeak = when {
            amoledStrong -> lerp(accent, Color.White, 0.28f)
            reading != null -> lerp(accent, if (reading.dark) Color.White else reading.ink, 0.22f)
            else -> lerp(accent, if (darkMode) Color.White else colors.onPrimaryContainer, 0.24f)
        }
        val tickBase = when {
            amoledStrong -> Color(0xFFA8A8A8).copy(alpha = 0.56f)
            reading != null -> reading.ink.copy(
                alpha = when {
                    reading.bitmap != null -> 0.64f
                    reading.strength > 0f -> 0.50f
                    else -> 0.46f
                }
            )
            activeCustomBackdrop -> colors.onSurface.copy(alpha = if (darkMode) 0.64f else 0.60f)
            else -> colors.onSurfaceVariant.copy(alpha = if (darkMode) 0.56f else 0.50f)
        }
        val tooltipBg: Color
        val tooltipPrimary: Color
        val tooltipSecondary: Color
        val tooltipAccent: Color
        val tooltipBorder: BorderStroke?
        when {
            amoledStrong -> {
                tooltipBg = Color(0xFF0A0A0A)
                tooltipPrimary = Color(0xFFEBEBEB)
                tooltipSecondary = lerp(Color(0xFFB5B5B5), accent, 0.42f)
                tooltipAccent = accent
                tooltipBorder = BorderStroke(1.dp, colors.outlineVariant)
            }
            reading != null -> {
                if (reading.dark) {
                    tooltipBg = lerp(reading.bg, Color.White, 0.11f).copy(alpha = 0.96f)
                    tooltipPrimary = reading.ink
                    tooltipSecondary = lerp(reading.ink, accent, 0.45f).copy(alpha = 0.88f)
                    tooltipAccent = accent
                    tooltipBorder = BorderStroke(0.75.dp, reading.ink.copy(alpha = 0.18f))
                } else {
                    tooltipBg = lerp(reading.ink, accent, 0.18f).copy(alpha = 0.96f)
                    tooltipPrimary = lerp(reading.bg, Color.White, 0.35f)
                    tooltipSecondary = lerp(reading.bg, Color.White, 0.50f).copy(alpha = 0.82f)
                    tooltipAccent = lerp(accent, Color.White, 0.48f)
                    tooltipBorder = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.12f))
                }
            }
            darkMode -> {
                tooltipBg = colors.surfaceContainerHigh.copy(alpha = 0.96f)
                tooltipPrimary = colors.onSurface
                tooltipSecondary = lerp(colors.onSurfaceVariant, accent, 0.35f)
                tooltipAccent = accent
                tooltipBorder = BorderStroke(0.75.dp, colors.outlineVariant.copy(alpha = 0.45f))
            }
            else -> {
                tooltipBg = lerp(colors.inverseSurface, colors.primary, 0.14f).copy(alpha = 0.95f)
                tooltipPrimary = colors.inverseOnSurface
                tooltipSecondary = lerp(colors.inverseOnSurface, colors.inversePrimary, 0.45f)
                tooltipAccent = colors.inversePrimary
                tooltipBorder = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.10f))
            }
        }
        NavigatorPalette(
            accent = accent,
            accentPeak = accentPeak,
            tick = tickBase,
            scrimBase = backdrop,
            scrimAlphaScale = if (activeCustomBackdrop) 0.80f else 1f,
            hotHalo = backdrop.copy(
                alpha = when {
                    amoledStrong -> 0.88f
                    reading?.bitmap != null || activeCustomBackdrop -> 0.88f
                    else -> 0.80f
                }
            ),
            tooltipBg = tooltipBg,
            tooltipPrimary = tooltipPrimary,
            tooltipSecondary = tooltipSecondary,
            tooltipAccent = tooltipAccent,
            tooltipBorder = tooltipBorder,
            isRichBackdrop = isRichBackdrop,
        )
    }
}

private fun DrawScope.drawNavigatorTicks(
    geom: RailGeometry,
    canvasLeftPx: Float,
    canvasTopPx: Float,
    onLeft: Boolean,
    controller: NavigatorController,
    expandProgress: Float,
    activeProgress: Float,
    idleActionProgress: Float,
    fineGridProgress: Float,
    precisionDepth: Float,
    state: LazyListState,
    reading: ChatReadingPosition?,
    totalRowCount: Int,
    palette: NavigatorPalette,
) {
    // 1. Resting watch-crown 5-line mark glides to the expanded edge inset and fades out by 0.28.
    if (expandProgress < 0.28f) {
        val restT = (expandProgress / 0.28f).coerceIn(0f, 1f)
        val restTransition = smoothstep(restT)
        val restFade = 1f - restTransition
        if (restFade > 0.005f) {
            drawRestCrown(
                geom = geom,
                canvasLeftPx = canvasLeftPx,
                canvasTopPx = canvasTopPx,
                onLeft = onLeft,
                palette = palette,
                fade = restFade,
                expandProgress = expandProgress,
                restTransition = restTransition,
                pressed = controller.pointerDown && !controller.active,
            )
        }
    }

    if (expandProgress <= 0.16f) return
    val gridExpandProgress = ((expandProgress - 0.16f) / (1f - 0.16f)).coerceIn(0f, 1f)

    val activeCenterFraction = ((controller.tipY - geom.trackTop) / geom.trackHeight).coerceIn(0f, 1f)
    val centerFraction = when {
        controller.active -> activeCenterFraction
        activeProgress > 0.005f -> lerpF(
            currentIdleProgressFraction(state, reading, totalRowCount),
            activeCenterFraction,
            activeProgress,
        )
        else -> currentIdleProgressFraction(state, reading, totalRowCount)
    }

    val coarseCount = (geom.trackHeight / TICK_SPACING_BASE.toPx()).roundToInt().coerceIn(11, 30)
    val baseFineCount = max(1, (geom.trackHeight / PER_ITEM_STEP.toPx()).roundToInt()).coerceIn(4, 24)
    val fineCount = if (!controller.inInternalMode && totalRowCount in 2..(baseFineCount + 1)) {
        (totalRowCount - 1).coerceAtLeast(1)
    } else {
        baseFineCount
    }

    fun drawGrid(count: Int, weight: Float, zoom: Float, pass: TickDrawPass) {
        drawTickGrid(
            geom = geom,
            canvasLeftPx = canvasLeftPx,
            canvasTopPx = canvasTopPx,
            onLeft = onLeft,
            tickCount = count,
            centerFraction = centerFraction,
            expandProgress = gridExpandProgress,
            activeProgress = activeProgress,
            idleActionProgress = idleActionProgress,
            precisionDepth = precisionDepth,
            gridWeight = weight,
            zoomScaleAroundCenter = zoom,
            palette = palette,
            pass = pass,
        )
    }

    when {
        coarseCount == fineCount || fineGridProgress <= 0.005f -> {
            drawGrid(coarseCount, 1f, 1f, TickDrawPass.HALO)
            drawGrid(coarseCount, 1f, 1f, TickDrawPass.BAR)
        }
        fineGridProgress >= 0.995f -> {
            drawGrid(fineCount, 1f, 1f, TickDrawPass.HALO)
            drawGrid(fineCount, 1f, 1f, TickDrawPass.BAR)
        }
        else -> {
            val coarseWeight = smoothstep(1f - fineGridProgress)
            val fineWeight = smoothstep(fineGridProgress)
            val coarseZoom = 1f + fineGridProgress * 0.06f
            val fineZoom = 1f - (1f - fineGridProgress) * 0.06f
            drawGrid(coarseCount, coarseWeight, coarseZoom, TickDrawPass.HALO)
            drawGrid(fineCount, fineWeight, fineZoom, TickDrawPass.HALO)
            drawGrid(coarseCount, coarseWeight, coarseZoom, TickDrawPass.BAR)
            drawGrid(fineCount, fineWeight, fineZoom, TickDrawPass.BAR)
        }
    }
}

private fun DrawScope.drawRestCrown(
    geom: RailGeometry,
    canvasLeftPx: Float,
    canvasTopPx: Float,
    onLeft: Boolean,
    palette: NavigatorPalette,
    fade: Float,
    expandProgress: Float,
    restTransition: Float,
    pressed: Boolean,
) {
    val densityPx = density
    val marginCapPx = (AppSpacing.sm.value - 0.5f) * densityPx
    val restEdgeInsetPx = 2.75f * densityPx
    val edgeInsetPx = lerpF(2.75f, 4f, restTransition) * densityPx
    val maxAvailPx = (marginCapPx - restEdgeInsetPx).coerceAtLeast(4f * densityPx)
    val baseScale = min(1f, maxAvailPx / (10f * densityPx))
    val alphas = if (palette.isRichBackdrop) REST_CROWN_ALPHAS_RICH else REST_CROWN_ALPHAS_BASE
    val pressBoost = if (pressed) 0.12f else 0f
    val gapPx = 3.05f * densityPx * (1f + expandProgress * 0.35f)
    val rightEdgeX = geom.containerWidth - canvasLeftPx - edgeInsetPx

    var totalH = (REST_CROWN_LENGTHS_DP.size - 1) * gapPx
    for (i in REST_CROWN_THICKNESS_DP.indices) {
        totalH += REST_CROWN_THICKNESS_DP[i] * densityPx
    }
    var curY = (geom.restCenterY - canvasTopPx) - totalH * 0.5f

    for (i in REST_CROWN_LENGTHS_DP.indices) {
        val lenPx = REST_CROWN_LENGTHS_DP[i] * densityPx * baseScale
        val thickPx = REST_CROWN_THICKNESS_DP[i] * densityPx
        val left = if (onLeft) edgeInsetPx - canvasLeftPx else rightEdgeX - lenPx
        val alpha = ((alphas[i] + pressBoost).coerceAtMost(1f)) * fade
        drawRoundRect(
            color = palette.accent.copy(alpha = alpha),
            topLeft = Offset(left, curY),
            size = Size(lenPx, thickPx),
            cornerRadius = CornerRadius(thickPx * 0.5f, thickPx * 0.5f),
        )
        curY += thickPx + gapPx
    }
}

private fun DrawScope.drawTickGrid(
    geom: RailGeometry,
    canvasLeftPx: Float,
    canvasTopPx: Float,
    onLeft: Boolean,
    tickCount: Int,
    centerFraction: Float,
    expandProgress: Float,
    activeProgress: Float,
    idleActionProgress: Float,
    precisionDepth: Float,
    gridWeight: Float,
    zoomScaleAroundCenter: Float,
    palette: NavigatorPalette,
    pass: TickDrawPass,
) {
    if (gridWeight <= 0.005f) return

    val densityPx = density
    val centerFloat = centerFraction * tickCount
    val centerIndex = centerFloat.roundToInt().coerceIn(0, tickCount)
    val edgeInsetPx = 4f * densityPx
    val leftEdgeX = edgeInsetPx - canvasLeftPx
    val rightEdgeX = geom.containerWidth - canvasLeftPx - edgeInsetPx
    val baseSigma = lerpF(3.0f, 5.2f, activeProgress)
    val sigma = if (tickCount < 10) {
        val scaled = tickCount * 0.36f
        min(baseSigma, (scaled * scaled).coerceAtLeast(0.28f))
    } else {
        baseSigma
    }
    val invSigma = 1f / sigma
    val peakTargetLenDp = lerpF(21.5f, 32.5f, activeProgress) + 2.8f * precisionDepth * activeProgress
    val peakHeightDp = lerpF(2.55f, 3.15f, activeProgress)
    val baseTrackAlpha = lerpF(0.54f, 0.78f, activeProgress)
    val trackHeightSafe = geom.trackHeight.coerceAtLeast(1f)
    val haloPadBasePx = lerpF(1.15f, 1.70f, activeProgress) * densityPx

    // HALO only has non-zero support for lift > 0.50 -> d < sqrt(5.2 * ln 2) < 1.90.
    val loopStart = if (pass == TickDrawPass.HALO) (centerFloat - 2f).toInt().coerceAtLeast(0) else 0
    val loopEnd = if (pass == TickDrawPass.HALO) (centerFloat + 2f).toInt().coerceAtMost(tickCount) else tickCount

    for (i in loopStart..loopEnd) {
        val rawFrac = i.toFloat() / tickCount
        val morphedFrac = centerFraction + (rawFrac - centerFraction) * zoomScaleAroundCenter
        if (morphedFrac < -0.02f || morphedFrac > 1.02f) continue

        val targetY = geom.trackTop + morphedFrac.coerceIn(0f, 1f) * geom.trackHeight
        val distFromOrigin = (abs(targetY - geom.restCenterY) / trackHeightSafe).coerceIn(0f, 1f)
        val stagger = distFromOrigin * 0.28f
        val tickReveal = smoothstep(((expandProgress - stagger) / (1f - stagger)).coerceIn(0f, 1f))
        if (tickReveal <= 0.005f) continue

        val originY = lerpF(targetY, geom.restCenterY, 0.22f)
        val y = lerpF(originY, targetY, tickReveal) - canvasTopPx

        val d = abs(i - centerFloat)
        val lift = if (d < 6f) exp(-(d * d) * invSigma) else 0f
        if (pass == TickDrawPass.HALO) {
            if (lift <= 0.50f) continue
            val haloWeight = smoothstep(((lift - 0.50f) / 0.50f).coerceIn(0f, 1f))
            if (haloWeight <= 0.01f) continue

            val major = if (tickCount < 10) (i == 0 || i == tickCount) else (i % 5 == 0)
            val isEndAction = (i == 0 || i == tickCount)
            val isAdjAction = !isEndAction && i in 2..(tickCount - 2) && abs(i - centerIndex) == 3
            val actionWeight = if (isEndAction || isAdjAction) idleActionProgress else 0f
            val restBaseLenDp = if (major) 11.5f else 5.8f
            val waveWidthDp = lerpF(restBaseLenDp, peakTargetLenDp, lift)
            val fullWidthDp = if (actionWeight > 0.001f) {
                lerpF(waveWidthDp, max(waveWidthDp, if (isEndAction) 17.5f else 17.0f), actionWeight)
            } else {
                waveWidthDp
            }
            val widthPx = fullWidthDp * densityPx * lerpF(0.45f, 1f, tickReveal)
            val baseHeightDp = if (major) 1.90f else 1.45f
            val actionHeightBonusDp = when {
                isEndAction -> 0.25f * actionWeight
                isAdjAction -> 0.20f * actionWeight
                else -> 0f
            }
            val heightPx = lerpF(baseHeightDp + actionHeightBonusDp, peakHeightDp, lift) * densityPx
            val left = if (onLeft) leftEdgeX else rightEdgeX - widthPx
            val top = y - heightPx * 0.5f
            val haloPad = haloPadBasePx * haloWeight
            val haloAlpha = palette.hotHalo.alpha * haloWeight * tickReveal * gridWeight
            val haloRadius = (heightPx + haloPad * 2f) * 0.5f
            drawRoundRect(
                color = palette.hotHalo.copy(alpha = haloAlpha),
                topLeft = Offset(left - haloPad, top - haloPad),
                size = Size(widthPx + haloPad * 2f, heightPx + haloPad * 2f),
                cornerRadius = CornerRadius(haloRadius, haloRadius),
            )
            continue
        }

        val major = if (tickCount < 10) (i == 0 || i == tickCount) else (i % 5 == 0)
        val isEndAction = (i == 0 || i == tickCount)
        val isAdjAction = !isEndAction && i in 2..(tickCount - 2) && abs(i - centerIndex) == 3
        val actionWeight = if (isEndAction || isAdjAction) idleActionProgress else 0f

        val restBaseLenDp = if (major) 11.5f else 5.8f
        val waveWidthDp = if (lift > 0f) lerpF(restBaseLenDp, peakTargetLenDp, lift) else restBaseLenDp
        val fullWidthDp = if (actionWeight > 0.001f) {
            lerpF(waveWidthDp, max(waveWidthDp, if (isEndAction) 17.5f else 17.0f), actionWeight)
        } else {
            waveWidthDp
        }
        val widthPx = fullWidthDp * densityPx * lerpF(0.45f, 1f, tickReveal)

        val baseHeightDp = if (major) 1.90f else 1.45f
        val actionHeightBonusDp = when {
            isEndAction -> 0.25f * actionWeight
            isAdjAction -> 0.20f * actionWeight
            else -> 0f
        }
        val heightPx = (if (lift > 0f) lerpF(baseHeightDp + actionHeightBonusDp, peakHeightDp, lift) else baseHeightDp + actionHeightBonusDp) * densityPx

        val left = if (onLeft) leftEdgeX else rightEdgeX - widthPx
        val top = y - heightPx * 0.5f

        val waveAlpha = min(1f, baseTrackAlpha + lift * 0.52f)
        val tickAlpha = if (actionWeight > 0.001f) {
            lerpF(waveAlpha, max(waveAlpha, 0.90f), actionWeight)
        } else {
            waveAlpha
        }
        val finalAlpha = tickAlpha * tickReveal * gridWeight
        val radius = CornerRadius(heightPx * 0.5f, heightPx * 0.5f)

        val waveColorBlend = if (lift > 0.08f) smoothstep(((lift - 0.08f) / 0.72f).coerceIn(0f, 1f)) else 0f
        val actionColorBlend = when {
            isEndAction -> 0.55f * actionWeight
            isAdjAction -> 0.72f * actionWeight
            else -> 0f
        }
        val colorBlend = max(waveColorBlend, actionColorBlend)
        val baseBarColor = if (colorBlend > 0.001f) lerp(palette.tick, palette.accent, colorBlend) else palette.tick
        val peakHighlightWeight = if (lift > 0.55f && precisionDepth > 0f && activeProgress > 0f) {
            precisionDepth * activeProgress * smoothstep(((lift - 0.55f) / 0.45f).coerceIn(0f, 1f)) * 0.55f
        } else 0f
        val barColor = if (peakHighlightWeight > 0.005f) {
            lerp(baseBarColor, palette.accentPeak, peakHighlightWeight)
        } else {
            baseBarColor
        }

        drawRoundRect(
            color = barColor.copy(alpha = finalAlpha),
            topLeft = Offset(left, top),
            size = Size(widthPx, heightPx),
            cornerRadius = radius,
        )
    }
}

private fun lerpF(start: Float, stop: Float, fraction: Float): Float = start + (stop - start) * fraction

private fun smoothstep(x: Float): Float {
    val t = x.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

private fun computeGeometry(
    width: Float,
    height: Float,
    onLeft: Boolean,
    hasTopOverlay: Boolean,
    bottomOverlayAvoidance: Dp,
    density: Density,
): RailGeometry = with(density) {
    val topAvoid = if (hasTopOverlay) 56.dp.toPx() else 8.dp.toPx()
    val bottomAvoid = bottomOverlayAvoidance.toPx().coerceAtLeast(8.dp.toPx())
    val minSafeH = 48.dp.toPx()
    val safeTop = topAvoid.coerceAtMost((height - minSafeH).coerceAtLeast(0f))
    val safeBottom = (height - bottomAvoid).coerceAtLeast((safeTop + minSafeH).coerceAtMost(height))
    val readableHeight = (safeBottom - safeTop).coerceAtLeast(1f)

    val railHeight = min(RAIL_MAX_HEIGHT.toPx(), readableHeight * 0.70f)
        .coerceAtLeast(min(readableHeight, 96.dp.toPx()))
    val endCapPx = min(RAIL_END_CAP.toPx(), railHeight * 0.12f)
    val trackHeight = (railHeight - 2f * endCapPx).coerceAtLeast(1f)

    val idealRestCenterY = safeTop + readableHeight * 0.75f
    val maxRailTop = (safeBottom - railHeight).coerceAtLeast(safeTop)
    val railTop = (idealRestCenterY - railHeight * 0.68f).coerceIn(safeTop, maxRailTop)

    val restHeight = min(REST_TOUCH_HEIGHT.toPx(), readableHeight)
    val halfRest = restHeight / 2f
    val restCenterY = (railTop + railHeight * 0.68f)
        .coerceIn(safeTop + halfRest, (safeBottom - halfRest).coerceAtLeast(safeTop + halfRest))
    val restTop = (restCenterY - halfRest).coerceIn(safeTop, (safeBottom - restHeight).coerceAtLeast(safeTop))

    val touchWidth = min(RAIL_TOUCH_WIDTH.toPx(), width * 0.25f)
    val railLeft = if (onLeft) 0f else (width - touchWidth).coerceAtLeast(0f)

    RailGeometry(
        containerWidth = width,
        containerHeight = height,
        safeTop = safeTop,
        safeBottom = safeBottom,
        readableHeight = readableHeight,
        railTop = railTop,
        railHeight = railHeight,
        endCapPx = endCapPx,
        trackTop = railTop + endCapPx,
        trackHeight = trackHeight,
        restCenterY = restCenterY,
        restTop = restTop,
        restHeight = restHeight,
        touchWidth = touchWidth,
        railLeft = railLeft,
        outerEdgeReservePx = OUTER_EDGE_RESERVE.toPx(),
    )
}

private fun buildZoomStages(
    totalRowCount: Int,
    trackHeightPx: Float,
    perItemStepPx: Float,
    containerWidthPx: Float,
    density: Density,
): List<ZoomStage> = with(density) {
    val totalIntervals = (totalRowCount - 1).coerceAtLeast(0)
    val finestSpan = max(1, (trackHeightPx / perItemStepPx).roundToInt())

    if (totalIntervals <= finestSpan) {
        return listOf(
            ZoomStage(
                span = totalIntervals.coerceAtLeast(1),
                enterPx = 0f,
                exitPx = 0f,
                isGlobal = true,
                isPerItem = true,
            )
        )
    }

    val zoomSpans = mutableListOf<Int>()
    var cur = totalIntervals
    while (cur > finestSpan) {
        if (cur.toFloat() / finestSpan <= 20f) {
            zoomSpans.add(finestSpan)
            break
        }
        val next = (cur / 20.0).roundToInt().coerceAtLeast(finestSpan)
        if (next <= finestSpan) {
            zoomSpans.add(finestSpan)
            break
        }
        zoomSpans.add(next)
        cur = next
    }
    if (zoomSpans.isEmpty() || zoomSpans.last() != finestSpan) {
        zoomSpans.add(finestSpan)
    }

    if (zoomSpans.size >= 2) {
        val lastIdx = zoomSpans.lastIndex
        val prevSpan = if (lastIdx - 2 >= 0) zoomSpans[lastIdx - 2] else totalIntervals
        val secondLast = zoomSpans[lastIdx - 1]
        if (prevSpan.toFloat() / finestSpan <= 20f) {
            zoomSpans.removeAt(lastIdx - 1)
        } else if (secondLast.toFloat() / finestSpan < 2.2f) {
            val balanced = sqrt(prevSpan.toDouble() * finestSpan).roundToInt()
                .coerceIn(finestSpan + 1, (prevSpan - 1).coerceAtLeast(finestSpan + 1))
            zoomSpans[lastIdx - 1] = balanced
        }
    }

    val k = zoomSpans.size
    val enterThresholds = FloatArray(k)
    val exitThresholds = FloatArray(k)
    when (k) {
        1 -> {
            enterThresholds[0] = 34.dp.toPx()
            exitThresholds[0] = 19.dp.toPx()
        }
        2 -> {
            enterThresholds[0] = 34.dp.toPx()
            exitThresholds[0] = 19.dp.toPx()
            enterThresholds[1] = 82.dp.toPx()
            exitThresholds[1] = 67.dp.toPx()
        }
        else -> {
            val minEnter = 32.dp.toPx()
            val maxEnter = min(112.dp.toPx(), (containerWidthPx * 0.45f).coerceAtLeast(64.dp.toPx()))
            val step = ((maxEnter - minEnter) / (k - 1)).coerceAtLeast(16.dp.toPx())
            val hyst = min(15.dp.toPx(), step * 0.42f)
            for (i in 0 until k) {
                enterThresholds[i] = minEnter + step * i
                exitThresholds[i] = (enterThresholds[i] - hyst).coerceAtLeast(14.dp.toPx())
            }
        }
    }

    buildList(k + 1) {
        add(ZoomStage(span = totalIntervals, enterPx = 0f, exitPx = 0f, isGlobal = true, isPerItem = false))
        zoomSpans.forEachIndexed { idx, span ->
            add(
                ZoomStage(
                    span = span,
                    enterPx = enterThresholds[idx],
                    exitPx = exitThresholds[idx],
                    isGlobal = false,
                    isPerItem = idx == k - 1,
                )
            )
        }
    }
}

private fun resolveExpandedTapSlot(
    railLocalY: Float,
    railHeight: Float,
    currentIndicatorLocalY: Float,
    endTapZonePx: Float,
    centerTapHalfPx: Float,
    adjacentTapHalfPx: Float,
): TapSlot {
    if (railLocalY <= endTapZonePx) return TapSlot.Top
    if (railLocalY >= railHeight - endTapZonePx) return TapSlot.Bottom
    val delta = railLocalY - currentIndicatorLocalY
    if (abs(delta) < centerTapHalfPx) return TapSlot.Center
    if (abs(delta) <= adjacentTapHalfPx) {
        return if (delta < 0f) TapSlot.Previous else TapSlot.Next
    }
    return TapSlot.Proportional(railLocalY)
}

private fun currentIdleProgressFraction(
    state: LazyListState,
    reading: ChatReadingPosition?,
    totalRowCount: Int,
): Float {
    if (totalRowCount <= 0) return 0f
    val atBottom = reading?.isEffectivelyAtBottom(state) ?: state.isAtChatBottom()
    if (atBottom && state.canScrollBackward) return 1f
    if (totalRowCount == 1) {
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == 0 } ?: return 0f
        val viewportH = (info.viewportSize.height - info.beforeContentPadding - info.afterContentPadding)
            .coerceAtLeast(1)
        val scrollable = (item.size - viewportH).coerceAtLeast(1)
        val scrolled = (-item.offset).coerceIn(0, scrollable)
        return (scrolled.toFloat() / scrollable).coerceIn(0f, 1f)
    }
    val idx = state.firstVisibleItemIndex.coerceIn(0, totalRowCount - 1)
    return (idx.toFloat() / (totalRowCount - 1)).coerceIn(0f, 1f)
}

private fun resolveValidatedRowIndex(
    expectedIndex: Int,
    expectedKey: Any,
    expectedMessageId: Uuid?,
    visibleHistory: List<MessageNode>,
    displayProjection: ChatDisplayProjection?,
    activeLiveRow: LiveRow?,
): Int {
    val proj = displayProjection
    if (proj != null) {
        val atExpected = proj.historyRows.getOrNull(expectedIndex)
        if (atExpected != null && atExpected.key == expectedKey) {
            return if (expectedMessageId == null ||
                (atExpected as? ChatDisplayRow.Message)?.node?.currentMessage?.id == expectedMessageId
            ) expectedIndex else -1
        }
        if (proj.hasLiveRow && expectedIndex == proj.historyRows.size && activeLiveRow?.nodeId == expectedKey) {
            return if (expectedMessageId == null || activeLiveRow.state.value.currentMessage.id == expectedMessageId) {
                expectedIndex
            } else -1
        }
        if (expectedKey is Uuid) {
            val relocated = proj.rowIndexByNodeId[expectedKey] ?: return -1
            val node = proj.nodeAtRowIndex(relocated, activeLiveRow?.state?.value) ?: return -1
            return if (expectedMessageId == null || node.currentMessage.id == expectedMessageId) relocated else -1
        }
        if (expectedKey is String) {
            if (expectedKey.startsWith(CONTEXT_NOTE_ROW_KEY_PREFIX)) {
                return proj.noteRowIndexById[expectedKey.removePrefix(CONTEXT_NOTE_ROW_KEY_PREFIX)] ?: -1
            }
            if (expectedKey.startsWith(CONTEXT_COLLAPSED_ROW_KEY_PREFIX)) {
                val anchorId = Uuid.parseOrNull(expectedKey.removePrefix(CONTEXT_COLLAPSED_ROW_KEY_PREFIX)) ?: return -1
                val rowIdx = proj.rowIndexByNodeId[anchorId] ?: return -1
                if (proj.historyRows.getOrNull(rowIdx)?.key == expectedKey) return rowIdx
            }
        }
        return -1
    }

    if (expectedIndex in visibleHistory.indices && visibleHistory[expectedIndex].id == expectedKey) {
        return if (expectedMessageId == null || visibleHistory[expectedIndex].currentMessage.id == expectedMessageId) {
            expectedIndex
        } else -1
    }
    if (activeLiveRow != null && expectedIndex == visibleHistory.size && activeLiveRow.nodeId == expectedKey) {
        return if (expectedMessageId == null || activeLiveRow.state.value.currentMessage.id == expectedMessageId) {
            expectedIndex
        } else -1
    }
    val relocated = visibleHistory.indexOfFirst { it.id == expectedKey }
    if (relocated >= 0) {
        return if (expectedMessageId == null || visibleHistory[relocated].currentMessage.id == expectedMessageId) {
            relocated
        } else -1
    }
    if (activeLiveRow != null && activeLiveRow.nodeId == expectedKey) {
        return if (expectedMessageId == null || activeLiveRow.state.value.currentMessage.id == expectedMessageId) {
            visibleHistory.size
        } else -1
    }
    return -1
}

private fun appendGapStopsTo(
    stops: MutableList<InternalStop>,
    fromY: Float,
    toY: Float,
    gapThresholdPx: Float,
    chunkPx: Float,
    readingMarginPx: Float,
    maxOffsetPx: Int,
) {
    val span = toY - fromY
    if (span <= gapThresholdPx) return
    val steps = (span / chunkPx).roundToInt().coerceAtLeast(2)
    for (s in 1 until steps) {
        val gapY = fromY + span * (s.toFloat() / steps)
        val off = (gapY - readingMarginPx).roundToInt().coerceIn(0, maxOffsetPx)
        if (stops.isEmpty() || off > stops.last().offsetPx + 8) {
            val pct = ((off.toFloat() / maxOffsetPx.coerceAtLeast(1)) * 100f).roundToInt().coerceIn(0, 100)
            stops.add(InternalStop(off, isParagraph = false, paragraphIndex = 0, paragraphTotal = 0, percent = pct, initialPreview = ""))
        }
    }
}

private fun buildInternalStops(
    reading: ChatReadingPosition?,
    textLayout: MessageTextLayout?,
    realHeightPx: Int,
    viewportHeightPx: Float,
    maxOffsetPx: Int,
    readingMarginPx: Float,
): List<InternalStop> {
    val chunkPx = (viewportHeightPx * LONG_SECTION_VIEWPORT_RATIO).coerceAtLeast(120f)
    val gapThresholdPx = (viewportHeightPx * 1.2f).coerceAtLeast(160f)

    val measured: List<MeasuredParagraphEntry> = if (reading != null && textLayout != null) {
        textLayout.paragraphs.mapNotNull { p ->
            val lines = p.lines ?: return@mapNotNull null
            val top = with(reading) { textLayout.topOf(p) } ?: return@mapNotNull null
            if (lines.lineCount <= 0 || lines.height <= 0) return@mapNotNull null
            MeasuredParagraphEntry(topPx = top, part = p.part, start = p.start, lines = lines)
        }.sortedWith(compareBy<MeasuredParagraphEntry> { it.topPx }.thenBy { it.part }.thenBy { it.start })
    } else emptyList()

    if (measured.isEmpty()) {
        val count = max(2, (maxOffsetPx / chunkPx).roundToInt() + 1).coerceAtMost(100)
        return List(count) { i ->
            val frac = i.toFloat() / (count - 1)
            val off = (frac * maxOffsetPx).roundToInt().coerceIn(0, maxOffsetPx)
            InternalStop(
                offsetPx = off,
                isParagraph = false,
                paragraphIndex = 0,
                paragraphTotal = 0,
                percent = (frac * 100f).roundToInt().coerceIn(0, 100),
                initialPreview = "",
            )
        }
    }

    val deduped = ArrayList<MeasuredParagraphEntry>(measured.size)
    for (entry in measured) {
        if (deduped.isEmpty() || abs(entry.topPx - deduped.last().topPx) >= 2f) {
            deduped.add(entry)
        }
    }

    if (deduped.size == 1) {
        val only = deduped[0]
        val stops = mutableListOf<InternalStop>()
        var y = 0f
        while (y < only.lines.height) {
            val line = only.lines.getLineForVerticalPosition(y)
            val lineTop = only.topPx + only.lines.getLineTop(line)
            val off = (lineTop - readingMarginPx).roundToInt().coerceIn(0, maxOffsetPx)
            if (stops.isEmpty() || off > stops.last().offsetPx + 4) {
                val pct = ((off.toFloat() / maxOffsetPx.coerceAtLeast(1)) * 100f).roundToInt().coerceIn(0, 100)
                val lineStart = only.lines.getLineStart(line).coerceIn(0, only.lines.text.length)
                stops.add(InternalStop(off, isParagraph = false, paragraphIndex = 0, paragraphTotal = 0, percent = pct, linesRef = only.lines, previewStart = lineStart))
            }
            if (off >= maxOffsetPx) break
            y += chunkPx
        }
        if (stops.isEmpty() || stops.last().offsetPx < maxOffsetPx - 8) {
            stops.add(InternalStop(maxOffsetPx, isParagraph = false, paragraphIndex = 0, paragraphTotal = 0, percent = 100, initialPreview = ""))
        }
        return stops
    }

    val totalParagraphs = deduped.size
    val stops = ArrayList<InternalStop>(totalParagraphs + 4)

    if (deduped.first().topPx > readingMarginPx * 2f) {
        stops.add(InternalStop(0, isParagraph = false, paragraphIndex = 0, paragraphTotal = 0, percent = 0, initialPreview = ""))
        if (deduped.first().topPx > gapThresholdPx) {
            appendGapStopsTo(stops, 0f, deduped.first().topPx, gapThresholdPx, chunkPx, readingMarginPx, maxOffsetPx)
        }
    }

    var prevBottomY = 0f
    deduped.forEachIndexed { idx, entry ->
        if (idx > 0) {
            appendGapStopsTo(stops, prevBottomY, entry.topPx, gapThresholdPx, chunkPx, readingMarginPx, maxOffsetPx)
        }
        val baseOff = (entry.topPx - readingMarginPx).roundToInt().coerceIn(0, maxOffsetPx)
        val basePct = ((baseOff.toFloat() / maxOffsetPx.coerceAtLeast(1)) * 100f).roundToInt().coerceIn(0, 100)
        stops.add(
            InternalStop(
                offsetPx = baseOff,
                isParagraph = true,
                paragraphIndex = idx + 1,
                paragraphTotal = totalParagraphs,
                percent = basePct,
                linesRef = entry.lines,
                previewStart = 0,
            )
        )
        if (entry.lines.height > viewportHeightPx * LONG_ROW_VIEWPORT_RATIO) {
            var subY = chunkPx
            while (subY < entry.lines.height - viewportHeightPx * 0.25f) {
                val line = entry.lines.getLineForVerticalPosition(subY)
                val lineTop = entry.topPx + entry.lines.getLineTop(line)
                val off = (lineTop - readingMarginPx).roundToInt().coerceIn(0, maxOffsetPx)
                if (off > stops.last().offsetPx + 12) {
                    val pct = ((off.toFloat() / maxOffsetPx.coerceAtLeast(1)) * 100f).roundToInt().coerceIn(0, 100)
                    val lineStart = entry.lines.getLineStart(line).coerceIn(0, entry.lines.text.length)
                    stops.add(
                        InternalStop(
                            offsetPx = off,
                            isParagraph = false,
                            paragraphIndex = idx + 1,
                            paragraphTotal = totalParagraphs,
                            percent = pct,
                            linesRef = entry.lines,
                            previewStart = lineStart,
                        )
                    )
                }
                subY += chunkPx
            }
        }
        prevBottomY = entry.topPx + entry.lines.height
    }

    if (realHeightPx - prevBottomY > gapThresholdPx) {
        appendGapStopsTo(stops, prevBottomY, realHeightPx.toFloat(), gapThresholdPx, chunkPx, readingMarginPx, maxOffsetPx)
    }
    val tailStartOff = stops.last().offsetPx
    if (tailStartOff < maxOffsetPx - 12) {
        val remainingPx = (maxOffsetPx - tailStartOff).toFloat()
        if (remainingPx > chunkPx * 1.15f) {
            val steps = (remainingPx / chunkPx).roundToInt().coerceAtLeast(2)
            for (s in 1 until steps) {
                val off = (tailStartOff + remainingPx * (s.toFloat() / steps)).roundToInt().coerceIn(0, maxOffsetPx)
                if (off > stops.last().offsetPx + 12 && off < maxOffsetPx - 12) {
                    val pct = ((off.toFloat() / maxOffsetPx.coerceAtLeast(1)) * 100f).roundToInt().coerceIn(0, 100)
                    stops.add(InternalStop(off, isParagraph = false, paragraphIndex = 0, paragraphTotal = 0, percent = pct, initialPreview = ""))
                }
            }
        }
        stops.add(InternalStop(maxOffsetPx, isParagraph = false, paragraphIndex = 0, paragraphTotal = 0, percent = 100, initialPreview = ""))
    }

    return stops
}

private fun findNearestStopIndex(stops: List<InternalStop>, currentOffsetPx: Int): Int {
    val size = stops.size
    if (size <= 1) return 0
    if (currentOffsetPx <= stops[0].offsetPx) return 0
    if (currentOffsetPx >= stops[size - 1].offsetPx) return size - 1
    var lo = 0
    var hi = size - 1
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (stops[mid].offsetPx < currentOffsetPx) {
            lo = mid + 1
        } else {
            hi = mid
        }
    }
    val prev = (lo - 1).coerceAtLeast(0)
    return if (abs(stops[prev].offsetPx - currentOffsetPx) <= abs(stops[lo].offsetPx - currentOffsetPx)) prev else lo
}

private fun resolveRowLabel(
    context: Context,
    strings: NavigatorStrings,
    snap: GestureSnapshot,
    rowIndex: Int,
    assistant: Assistant?,
    loading: Boolean,
    replyMessageId: Uuid?,
): RowLabel {
    val displayRow = snap.displayRowAt(rowIndex)
    if (displayRow != null) {
        return when (displayRow) {
            is ChatDisplayRow.CollapsedGroupHeader -> RowLabel(
                role = context.resources.getQuantityString(
                    R.plurals.chat_context_collapsed_messages,
                    displayRow.count,
                    displayRow.count,
                ),
                snippet = "",
            )
            is ChatDisplayRow.Note -> RowLabel(
                role = strings.noteTitle,
                snippet = extractFirstVisibleLine(displayRow.note.text),
            )
            is ChatDisplayRow.Message -> resolveMessageRowLabel(
                strings = strings,
                node = displayRow.node,
                partMarks = displayRow.partMarks,
                expandedOriginalParts = snap.expandedOriginalParts[displayRow.node.currentMessage.id].orEmpty(),
                expandedCollapsedRuns = snap.expandedCollapsedRuns[displayRow.node.currentMessage.id].orEmpty(),
                assistant = assistant,
                isStreamingThis = loading && isMessageNodeLoading(loading, replyMessageId, displayRow.node),
            )
        }
    }
    val node = snap.messageNodeAt(rowIndex) ?: return RowLabel("", "")
    return resolveMessageRowLabel(
        strings = strings,
        node = node,
        partMarks = null,
        expandedOriginalParts = emptySet(),
        expandedCollapsedRuns = emptySet(),
        assistant = assistant,
        isStreamingThis = loading && isMessageNodeLoading(loading, replyMessageId, node),
    )
}

private fun resolveMessageRowLabel(
    strings: NavigatorStrings,
    node: MessageNode,
    partMarks: List<ContextDisplay.Part>?,
    expandedOriginalParts: Set<Int>,
    expandedCollapsedRuns: Set<Int>,
    assistant: Assistant?,
    isStreamingThis: Boolean,
): RowLabel {
    val message = node.currentMessage
    val roleLabel = when (message.role) {
        MessageRole.USER -> strings.roleMe
        MessageRole.ASSISTANT -> assistant?.name?.takeIf { it.isNotBlank() } ?: strings.roleAssistantFallback
        MessageRole.SYSTEM -> strings.roleSystem
        MessageRole.TOOL -> strings.roleTool
    }

    val titleSnippet = message.title?.let { extractFirstVisibleLine(it) }.orEmpty()
    if (titleSnippet.isNotEmpty()) {
        return RowLabel(roleLabel, titleSnippet)
    }

    val isAssistant = message.role == MessageRole.ASSISTANT
    var fallbackType: String? = null
    var sawCollapsedOnly = false
    var collapseRunStart = -1

    message.parts.forEachIndexed { index, part ->
        if (part is UIMessagePart.Notice) return@forEachIndexed
        if (part is UIMessagePart.Tool && PseudoIo.isRead(part)) return@forEachIndexed

        val mark = partMarks?.getOrNull(index)
        if (mark?.kind == ContextDisplay.Kind.COLLAPSE) {
            if (collapseRunStart < 0) collapseRunStart = index
            if (collapseRunStart !in expandedCollapsedRuns) {
                sawCollapsedOnly = true
                return@forEachIndexed
            }
        } else {
            collapseRunStart = -1
        }

        @Suppress("DEPRECATION")
        when (part) {
            is UIMessagePart.Text -> {
                val rawText = if (mark?.kind == ContextDisplay.Kind.TEXT && index !in expandedOriginalParts) {
                    mark.text.orEmpty()
                } else {
                    part.text
                }
                val line = extractNavigatorPreview(rawText, stripTitleTag = isAssistant)
                if (line.isNotEmpty()) {
                    return RowLabel(roleLabel, line)
                }
            }
            is UIMessagePart.Image -> if (fallbackType == null) fallbackType = strings.typeImage
            is UIMessagePart.Video -> if (fallbackType == null) fallbackType = strings.typeVideo
            is UIMessagePart.Audio -> if (fallbackType == null) fallbackType = strings.typeAudio
            is UIMessagePart.Document -> if (fallbackType == null) {
                fallbackType = part.fileName.takeIf { it.isNotBlank() } ?: strings.typeDocument
            }
            is UIMessagePart.Tool, is UIMessagePart.ServerTool, is UIMessagePart.ToolCall, is UIMessagePart.ToolResult -> {
                if (fallbackType == null) fallbackType = strings.typeTool
            }
            is UIMessagePart.Reasoning -> if (fallbackType == null) fallbackType = strings.typeThinking
            is UIMessagePart.Notice, UIMessagePart.Search -> Unit
        }
    }

    val finalSnippet = when {
        isStreamingThis -> strings.typeReplying
        fallbackType != null -> fallbackType
        sawCollapsedOnly -> strings.collapsedPart
        else -> ""
    }
    return RowLabel(roleLabel, finalSnippet)
}

/**
 * Bounded O(MAX_SNIPPET_SCAN_CHARS) preview extraction that matches [stripMessageTitle]
 * without scanning or copying multi-hundred-KB assistant replies when extracting the first line.
 */
internal fun extractNavigatorPreview(text: String, stripTitleTag: Boolean): String {
    if (text.isEmpty()) return ""
    if (!stripTitleTag) return extractFirstVisibleLine(text)
    if (text.length <= MAX_SNIPPET_SCAN_CHARS) {
        return extractFirstVisibleLine(text.stripMessageTitle())
    }
    val end = MAX_SNIPPET_SCAN_CHARS
    var i = 0
    while (i < end) {
        var lineEnd = i
        while (lineEnd < end && text[lineEnd] != '\n' && text[lineEnd] != '\r') {
            lineEnd++
        }
        val cleaned = cleanPreviewSlice(text, i, lineEnd)
        if (cleaned.isNotEmpty()) {
            // Only a trailing <rk-title>...</rk-title> on the final line of the message is stripped;
            // bounded scan within [i, lineEnd) avoids O(N) search on multi-hundred-KB replies.
            if (lineEnd < end &&
                containsInRange(text, MESSAGE_TITLE_OPEN, i, lineEnd) &&
                containsInRange(text, MESSAGE_TITLE_CLOSE, i, lineEnd) &&
                isOnlyWhitespaceAfter(text, lineEnd)
            ) {
                val strippedLine = text.substring(i, lineEnd).stripMessageTitle()
                val strippedClean = cleanPreviewSlice(strippedLine, 0, strippedLine.length)
                if (strippedClean.isNotEmpty()) return strippedClean
            } else {
                return cleaned
            }
        }
        i = lineEnd + 1
    }
    return ""
}

private fun containsInRange(text: String, needle: String, start: Int, end: Int): Boolean {
    val nLen = needle.length
    if (nLen == 0) return true
    val maxStart = end - nLen
    if (maxStart < start) return false
    val first = needle[0]
    for (idx in start..maxStart) {
        if (text[idx] == first && text.regionMatches(idx, needle, 0, nLen)) {
            return true
        }
    }
    return false
}

private fun isOnlyWhitespaceAfter(text: String, start: Int): Boolean {
    for (k in start until text.length) {
        if (!text[k].isWhitespace()) return false
    }
    return true
}

private fun extractFirstVisibleLine(text: String, startAt: Int = 0): String {
    if (text.isEmpty() || startAt >= text.length) return ""
    val end = min(text.length, startAt + MAX_SNIPPET_SCAN_CHARS)
    var i = startAt
    while (i < end) {
        var lineEnd = i
        while (lineEnd < end && text[lineEnd] != '\n' && text[lineEnd] != '\r') {
            lineEnd++
        }
        val cleaned = cleanPreviewSlice(text, i, lineEnd)
        if (cleaned.isNotEmpty()) return cleaned
        i = lineEnd + 1
    }
    return ""
}

private fun cleanPreviewSlice(source: String, start: Int, end: Int): String {
    var s = start
    var e = end
    while (s < e && source[s].isWhitespace()) s++
    while (e > s && source[e - 1].isWhitespace()) e--
    if (s >= e) return ""

    if (e - s >= 3 && source[s] == '`' && source[s + 1] == '`' && source[s + 2] == '`') return ""
    if (e - s >= 3 && (source[s] == '-' || source[s] == '*' || source[s] == '_')) {
        var allRule = true
        for (k in s until e) {
            val c = source[k]
            if (c != '-' && c != '*' && c != '_' && !c.isWhitespace()) {
                allRule = false
                break
            }
        }
        if (allRule) return ""
    }

    while (s < e) {
        val c = source[s]
        if (c == '#' || c == '>' || c == '-' || c == '*' || c == '+' || c.isWhitespace()) s++
        else break
    }
    if (s >= e) return ""

    val sb = StringBuilder(min(MAX_SNIPPET_LENGTH, e - s))
    var prevSpace = false
    for (k in s until e) {
        val c = source[k]
        if (c == '*' || c == '`' || c == '~') continue
        if (c.isWhitespace()) {
            if (!prevSpace && sb.isNotEmpty()) {
                sb.append(' ')
                prevSpace = true
            }
        } else {
            sb.append(c)
            prevSpace = false
        }
        if (sb.length >= MAX_SNIPPET_LENGTH) break
    }
    return sb.toString().trim()
}
